package com.lateapex.collie.notifications

import android.content.Context
import android.provider.Settings
import android.widget.Button
import android.view.ViewGroup
import androidx.core.view.descendants
import com.lateapex.collie.R
import com.lateapex.collie.ui.NativeNotificationsActivity
import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.AppContainer
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.SavedServerRemovalReceipt
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.data.SavedServerRemovalStatus
import com.lateapex.collie.data.ScopedCustodyOwner
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.data.removalOriginalOwner
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.ui.NavigationTargetKind
import com.lateapex.collie.ui.NavigationDecodeResult
import com.lateapex.collie.ui.ServerNavigationEnvelope
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.data.NavigationMutationResult
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.Robolectric
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class NativePushRuntimeRoutingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun disableButtonRetiresOnlyTheChosenPendingEnrollment() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val a = insert(app, "https://disable-a-$suffix.example/", "a-$suffix")
        val b = insert(app, "https://disable-b-$suffix.example/", "b-$suffix")
        val one = "first_$suffix"
        val two = "second_$suffix"
        registry.write(owner(a), enrollment(owner(a), one, "pending_a_$suffix", key).copy(registrationId = null))
        registry.write(owner(b), enrollment(owner(b), two, "pending_b_$suffix", key).copy(registrationId = null))
        val controller = Robolectric.buildActivity(NativeNotificationsActivity::class.java).create().start().resume()
        try {
            val activity = controller.get()
            val action = activity.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<Button>().single {
                it.text == activity.getString(R.string.native_notifications_disable) &&
                    it.contentDescription.contains("disable-a-$suffix")
            }
            assertTrue(action.performClick())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (registry.readInstance(owner(a), one)?.retired != true && System.nanoTime() < deadline) {
                shadowOf(activity.mainLooper).idle()
                Thread.sleep(5)
            }
            assertTrue(registry.readInstance(owner(a), one)!!.retired)
            assertFalse(registry.readInstance(owner(b), two)!!.retired)
        } finally { controller.pause().stop().destroy() }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun firstNotificationSetupOffersBothActionsAndAppSettingsBeforeChannelCreation() {
        val (app, _) = appFixture()
        val record = insert(app, "https://alerts.example/", "fixture-alerts")
        val controller = Robolectric.buildActivity(NativeNotificationsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            fun button(id: Int) = root.descendants.filterIsInstance<Button>().first { it.text == activity.getString(id) }
            val enable = button(R.string.native_notifications_enable)
            val disable = button(R.string.native_notifications_disable)
            assertTrue(enable.contentDescription.contains(record.savedServer.friendlyName))
            assertTrue(disable.contentDescription.contains(record.savedServer.friendlyName))
            val actions = enable.parent as ViewGroup
            val width = (280 * activity.resources.displayMetrics.density).toInt()
            actions.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY), 0)
            actions.layout(0, 0, width, actions.measuredHeight)
            assertTrue(disable.top >= enable.bottom && disable.width > 0)
            button(R.string.native_notifications_channel_settings).performClick()
            val settings = shadowOf(activity).nextStartedActivity
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, settings.action)
            assertEquals(activity.packageName, settings.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun pendingPermissionRestoresTheTappedServerAndCredentialAfterRecreation() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://permission-a-$suffix.example/", "permission-a-$suffix")
        val b = insert(app, "https://permission-b-$suffix.example/", "permission-b-$suffix")
        val beforeSelection = app.dashboardNavigation.capture()
        assertTrue(app.dashboardNavigation.select(beforeSelection.revision, DashboardSelection.OneServer(b.serverId))
            is NavigationMutationResult.Committed)

        val first = Robolectric.buildActivity(NativeNotificationsActivity::class.java).setup()
        val activity = first.get()
        fun enableButton(ownerName: String): Button =
            activity.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<Button>().single {
                it.text == activity.getString(R.string.native_notifications_enable) &&
                    it.contentDescription.toString().endsWith(" · $ownerName")
            }

        try {
            assertEquals("These saved servers share their display name", a.savedServer.friendlyName, b.savedServer.friendlyName)
            val clicked = enableButton(a.normalizedBaseUrl.value)
            assertNotEquals(clicked.contentDescription, enableButton(b.normalizedBaseUrl.value).contentDescription)
            assertTrue("A's paired server has an enabled enrollment control", clicked.isEnabled)
            assertTrue(clicked.performClick())
            val request = requireNotNull(shadowOf(activity).lastRequestedPermission)

            val saved = Bundle()
            first.pause().saveInstanceState(saved)
            assertEquals("The pending target is the tapped A row, despite B being selected",
                a.serverId.value, saved.getString("pendingServerId"))
            assertEquals(a.credentialIncarnationId, saved.getString("pendingServerIncarnation"))
            assertNull("The permission prompt does not enroll before the OS result", registry.read(owner(a)))
            first.stop().destroy()

            val restored = Robolectric.buildActivity(NativeNotificationsActivity::class.java).create(saved).start().resume()
            try {
                val next = Bundle()
                restored.pause().saveInstanceState(next)
                assertEquals(a.serverId.value, next.getString("pendingServerId"))
                assertEquals(a.credentialIncarnationId, next.getString("pendingServerIncarnation"))
                assertEquals(DashboardSelection.OneServer(b.serverId), app.dashboardNavigation.capture().selection)
                assertNull("B never receives A's permission-pending registration", registry.read(owner(b)))
                restored.resume()
                assertTrue(restored.get().activityResultRegistry.dispatchResult(request.requestCode, false))
                val denied = Bundle()
                restored.pause().saveInstanceState(denied)
                assertNull(denied.getString("pendingServerId"))
                assertNull(denied.getString("pendingServerIncarnation"))
                assertNull(registry.read(owner(a)))
                assertNull(registry.read(owner(b)))
            } finally { restored.stop().destroy() }
        } finally {
            if (!first.get().isDestroyed) first.pause().stop().destroy()
        }
    }

    @Test fun sameSlotTapReturnsTheExactSavedOwnerAndRejectsItsReplacedIncarnation() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://push-a-$suffix.example/", "token-a-$suffix")
        val b = insert(app, "https://push-b-$suffix.example/", "token-b-$suffix")
        val ownerA = owner(a)
        val ownerB = owner(b)
        val instanceA = "instance_a_$suffix"
        val instanceB = "instance_b_$suffix"
        val registrationA = "registration_${suffix.take(24)}"
        val registrationB = "registration_${suffix.take(23)}b"
        registry.write(ownerA, enrollment(ownerA, instanceA, registrationA).copy(sequences = mapOf("same-slot" to 3L)))
        registry.write(ownerB, enrollment(ownerB, instanceB, registrationB).copy(sequences = mapOf("same-slot" to 3L)))

        val payloadA = payload(registrationA, "same-slot", "pane-a", 3)
        val payloadB = payload(registrationB, "same-slot", "pane-b", 3)
        val destinationA = app.nativePush.tap(instanceA, a.serverId.value, a.credentialIncarnationId, payloadA)
        val destinationB = app.nativePush.tap(instanceB, b.serverId.value, b.credentialIncarnationId, payloadB)

        assertNotNull(destinationA)
        assertNotNull(destinationB)
        assertEquals(a.serverId, destinationA!!.serverId)
        assertEquals(a.credentialIncarnationId, destinationA.expectedCredentialIncarnation)
        assertEquals(NavigationTargetKind.PUSH_TAP, destinationA.target.kind)
        assertEquals("pane-a", destinationA.target.subjectId)
        assertEquals(b.serverId, destinationB!!.serverId)
        assertEquals("pane-b", destinationB.target.subjectId)

        val replacement = Connection(a.normalizedBaseUrl, "phone", "new-token-$suffix")
        val witness = ServerConnectionWitness(a.serverId, a.credentialRevision, a.credentialIncarnationId, a.activeConnection)
        assertEquals(RegistryMutationResult.Committed::class, app.serverRegistry.replaceCredential(witness, replacement)::class)
        assertNull(app.nativePush.tap(instanceA, a.serverId.value, a.credentialIncarnationId, payloadA))
        assertNotNull(app.nativePush.tap(instanceB, b.serverId.value, b.credentialIncarnationId, payloadB))
    }

    @Test fun signedSameSlotDeliveryCreatesSeparateOwnerNotificationsAndClearIsOwnerLocal() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://delivery-a-$suffix.example/", "token-a-$suffix")
        val b = insert(app, "https://delivery-b-$suffix.example/", "token-b-$suffix")
        val ownerA = owner(a)
        val ownerB = owner(b)
        val keyA = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val keyB = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val instanceA = "delivery_a_$suffix"
        val instanceB = "delivery_b_$suffix"
        val registrationA = "registration_${suffix.take(24)}"
        val registrationB = "registration_${suffix.take(23)}b"
        registry.write(ownerA, enrollment(ownerA, instanceA, registrationA, keyA))
        registry.write(ownerB, enrollment(ownerB, instanceB, registrationB, keyB))
        shadowOf(context.applicationContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val payloadA = payload(registrationA, "same-slot", "shared-pane", 1)
        val payloadB = payload(registrationB, "same-slot", "shared-pane", 1)
        app.nativePush.receive(signed(keyA, payloadA), decrypted = true, instance = instanceA)
        app.nativePush.receive(signed(keyB, payloadB), decrypted = true, instance = instanceB)

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val displayed = shadowOf(notificationManager).allNotifications
        assertEquals(2, displayed.size)
        assertNotEquals(displayed[0].contentIntent, displayed[1].contentIntent)
        assertEquals(1L, registry.read(ownerA)?.sequences?.get("same-slot"))
        assertEquals(1L, registry.read(ownerB)?.sequences?.get("same-slot"))

        val clearA = buildJsonObject {
            put("schemaVersion", 1); put("registrationId", registrationA); put("slot", "same-slot")
            put("sequence", 2); put("expiresAt", System.currentTimeMillis() + 60_000); put("kind", "clear")
        }.toString()
        app.nativePush.receive(signed(keyA, clearA), decrypted = true, instance = instanceA)
        assertEquals(1, shadowOf(notificationManager).allNotifications.size)
        assertEquals(2L, registry.read(ownerA)?.sequences?.get("same-slot"))
        assertEquals(1L, registry.read(ownerB)?.sequences?.get("same-slot"))
        app.nativePush.receive(signed(keyA, payloadA), decrypted = true, instance = instanceA)
        assertEquals(1, shadowOf(notificationManager).allNotifications.size)

        // Consume the actual immutable PendingIntent produced by signed A delivery while the
        // unrelated saved B owner is selected. The notification route remains A's original owner.
        val routedPayloadA = payload(registrationA, "same-slot", "shared-pane", 3,
            host = "push-owner-a", session = "push-session-a")
        app.nativePush.receive(signed(keyA, routedPayloadA), decrypted = true, instance = instanceA)
        val routedNotifications = shadowOf(notificationManager).allNotifications
        assertEquals(2, routedNotifications.size)
        val aNotification = routedNotifications.single {
            shadowOf(requireNotNull(it.contentIntent)).savedIntent.getStringExtra(NativePushRuntime.EXTRA_SERVER_ID) == a.serverId.value
        }
        val actualPendingIntent = requireNotNull(aNotification.contentIntent)
        val savedAIntent = shadowOf(actualPendingIntent).savedIntent
        assertEquals(NativePushTapActivity::class.java.name, savedAIntent.component?.className)
        assertEquals(a.serverId.value, savedAIntent.getStringExtra(NativePushRuntime.EXTRA_SERVER_ID))
        assertEquals(a.credentialIncarnationId, savedAIntent.getStringExtra(NativePushRuntime.EXTRA_INCARNATION))
        assertEquals(instanceA, savedAIntent.getStringExtra(NativePushRuntime.EXTRA_INSTANCE))
        assertEquals(routedPayloadA, savedAIntent.getStringExtra(NativePushRuntime.EXTRA_PAYLOAD))

        val bBeforeTap = requireNotNull(app.serverRegistry.find(b.serverId))
        val bEnrollmentBeforeTap = requireNotNull(registry.read(ownerB))
        val beforeSelectB = app.dashboardNavigation.capture()
        assertTrue(app.dashboardNavigation.select(beforeSelectB.revision, DashboardSelection.OneServer(b.serverId))
            is NavigationMutationResult.Committed)
        assertEquals(DashboardSelection.OneServer(b.serverId), app.dashboardNavigation.capture().selection)
        val originalBRuntime = requireNotNull(app.serverRuntimeManager.find(b.serverId))
        val originalBLanes = originalBRuntime.lanes()
        val originalBScope = Scope("push-owner-b", "push-session-b")
        val originalBActor = requireNotNull(originalBRuntime.interactive.repository.readContext(originalBScope))
        assertTrue(originalBRuntime.interactive.repository.isCurrent(originalBActor))

        actualPendingIntent.send()
        val emittedTapIntent = requireNotNull(shadowOf(context.applicationContext as Application).nextStartedActivity)
        assertEquals(NativePushTapActivity::class.java.name, emittedTapIntent.component?.className)
        assertEquals(a.serverId.value, emittedTapIntent.getStringExtra(NativePushRuntime.EXTRA_SERVER_ID))
        assertEquals(a.credentialIncarnationId, emittedTapIntent.getStringExtra(NativePushRuntime.EXTRA_INCARNATION))
        val routed = Robolectric.buildActivity(NativePushTapActivity::class.java, emittedTapIntent).create()
        try {
            val pane = requireNotNull(shadowOf(routed.get()).nextStartedActivity)
            assertEquals(com.lateapex.collie.ui.PaneActivity::class.java.name, pane.component?.className)
            assertEquals("shared-pane", pane.getStringExtra(com.lateapex.collie.ui.PaneActivity.EXTRA_PANE_ID))
            val address = (ServerNavigationEnvelope.fromIntent(pane) as NavigationDecodeResult.Valid).envelope
            assertEquals(a.serverId, address.serverId)
            assertEquals(a.credentialIncarnationId, address.expectedCredentialIncarnation)
            assertEquals(NavigationTargetKind.PUSH_TAP, address.target.kind)
            assertEquals("shared-pane", address.target.subjectId)
            assertEquals(Scope("push-owner-a", "push-session-a"), address.target.scope)
        } finally { routed.pause().stop().destroy() }

        joinOriginalSiblingFrontier(app, originalBLanes)
        assertEquals(DashboardSelection.OneServer(b.serverId), app.dashboardNavigation.capture().selection)
        assertSame(originalBRuntime, app.serverRuntimeManager.find(b.serverId))
        assertTrue("The same B actor remains current after A's emitted push tap", originalBRuntime.interactive.repository.isCurrent(originalBActor))
        assertEquals(bBeforeTap.activeConnection, app.serverRegistry.find(b.serverId)?.activeConnection)
        assertEquals(bBeforeTap.credentialIncarnationId, app.serverRegistry.find(b.serverId)?.credentialIncarnationId)
        assertEquals(bEnrollmentBeforeTap, registry.read(ownerB))
        assertEquals(3L, registry.read(ownerA)?.sequences?.get("same-slot"))
        assertEquals(1L, registry.read(ownerB)?.sequences?.get("same-slot"))

        // A replay after exact A credential replacement is refused by the same actual emitted
        // route. It cannot switch to or mutate B.
        val originalARecord = requireNotNull(app.serverRegistry.find(a.serverId))
        val originalARuntime = requireNotNull(app.serverRuntimeManager.find(a.serverId))
        val originalALanes = originalARuntime.lanes()
        assertEquals("Capture all three canonical A lanes before repair", 3, originalALanes.size)
        val oldAConnection = requireNotNull(originalARecord.activeConnection)
        val originalAOwner = removalOriginalOwner(oldAConnection, originalARecord.credentialIncarnationId)
        val originalAScope = Scope("push-owner-a", "push-session-a")
        val originalAActor = requireNotNull(originalARuntime.interactive.repository.readContext(originalAScope))
        assertTrue(originalARuntime.interactive.repository.isCurrent(originalAActor))
        val replacement = Connection(oldAConnection.origin, "replacement phone", "replacement-token-$suffix")
        val repairDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val repairWorker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "push-original-a-repair").apply { isDaemon = true } }
        val repairedA = try {
            awaitMain(repairWorker.submit<com.lateapex.collie.data.SavedCredentialReplacementResult> { app.serverRemovalCoordinator.replaceCredential(witness(originalARecord), replacement) },
                repairDeadline, "Exact A repair must return inside the captured five-second bound")
        } finally { repairWorker.shutdownNow() }
        assertTrue(repairedA.mutation is RegistryMutationResult.Committed)
        val repairStatus = requireNotNull(repairedA.retirement) { "Committed A repair must retain its exact cleanup receipt" }
        val repairedRecord = requireNotNull(app.serverRegistry.find(a.serverId))
        assertNotEquals(a.credentialIncarnationId, repairedRecord.credentialIncarnationId)
        assertSame(replacement, repairedRecord.activeConnection)
        val repairedOwner = removalOriginalOwner(requireNotNull(repairedRecord.activeConnection), repairedRecord.credentialIncarnationId)
        finishRepairCleanup(app, repairStatus, originalARecord, originalAOwner, repairedRecord,
            repairedOwner, originalALanes, originalAActor, repairDeadline)
        assertFalse("The exact original A actor is retired after repair", originalARuntime.interactive.repository.isCurrent(originalAActor))
        assertTrue(originalALanes.all { it.repository.disposalComplete })
        joinOriginalSiblingFrontier(app, originalBLanes, repairDeadline)
        val replay = Robolectric.buildActivity(NativePushTapActivity::class.java, emittedTapIntent).create()
        try {
            assertTrue(replay.get().isFinishing)
            assertNull(shadowOf(replay.get()).nextStartedActivity)
            assertEquals(DashboardSelection.OneServer(b.serverId), app.dashboardNavigation.capture().selection)
            assertSame(originalBRuntime, app.serverRuntimeManager.find(b.serverId))
            assertTrue("The pre-transition B actor survives exact A replacement", originalBRuntime.interactive.repository.isCurrent(originalBActor))
            assertEquals(bBeforeTap.activeConnection, app.serverRegistry.find(b.serverId)?.activeConnection)
            assertEquals(bBeforeTap.credentialIncarnationId, app.serverRegistry.find(b.serverId)?.credentialIncarnationId)
            assertEquals(bEnrollmentBeforeTap, registry.read(ownerB))
        } finally { replay.pause().stop().destroy() }

        val ownedLanes = app.serverRuntimeManager.all().flatMap { it.lanes() }
        app.serverRuntimeManager.close()
        ownedLanes.forEach { assertTrue(it.repository.disposalComplete) }
    }

    @Test fun heldSignedDisplayAfterCredentialClearCannotPublishAndSiblingSurvives() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://race.example/a-$suffix/", "token-a-$suffix")
        val b = insert(app, "https://race.example/b-$suffix/", "token-b-$suffix")
        val key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val ownerA = owner(a)
        val ownerB = owner(b)
        val instanceA = "held_a_$suffix"
        val instanceB = "held_b_$suffix"
        val registrationA = "registration_a_$suffix"
        val registrationB = "registration_b_$suffix"
        registry.write(ownerA, enrollment(ownerA, instanceA, registrationA, key))
        registry.write(ownerB, enrollment(ownerB, instanceB, registrationB, key))
        shadowOf(context.applicationContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.nativePush.receive(signed(key, payload(registrationB, "same-slot", "shared-pane", 1)), true, instanceB)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        app.nativePush.beforeDisplayForTesting = { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
        val worker = Thread {
            try { app.nativePush.receive(signed(key, payload(registrationA, "same-slot", "shared-pane", 1)), true, instanceA) }
            catch (problem: Throwable) { failure.set(problem) }
        }
        worker.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            // The projection clear is also the path used by authoritative repository retirement.
            val lane = app.serverRuntimeManager.find(a.serverId)!!.background
            assertTrue(lane.connectionStore.compareAndSetServer(lane.connectionStore.captureServerCommitted(), null))
            assertTrue(registry.read(ownerA)!!.retired)
            assertFalse(registry.read(ownerB)!!.retired)
        } finally { release.countDown(); worker.join(10_000); app.nativePush.beforeDisplayForTesting = {} }
        assertFalse(worker.isAlive)
        assertNull(failure.get())
        assertEquals(1, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
    }

    @Test fun credentialReplacementWaitsForFinalNotifyThenCancelsOriginalOwner() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://notify-$suffix.example/", "token-a-$suffix")
        val ownerA = owner(a)
        val key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val instance = "notify_$suffix"
        val registration = "registration_$suffix"
        registry.write(ownerA, enrollment(ownerA, instance, registration, key))
        shadowOf(context.applicationContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mutating = CountDownLatch(1)
        val mutationDone = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        app.nativePush.beforeNotifyForTesting = { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
        val display = Thread {
            try { app.nativePush.receive(signed(key, payload(registration, "same-slot", "same-pane", 1)), true, instance) }
            catch (problem: Throwable) { failure.set(problem) }
        }
        val replacement = Connection(a.normalizedBaseUrl, "phone", "replacement-token")
        val mutation = Thread {
            mutating.countDown()
            try { app.serverRegistry.replaceCredential(witness(a), replacement) }
            catch (problem: Throwable) { failure.set(problem) }
            finally { mutationDone.countDown() }
        }
        display.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            mutation.start()
            assertTrue(mutating.await(10, TimeUnit.SECONDS))
            assertFalse(mutationDone.await(100, TimeUnit.MILLISECONDS))
            assertSame(a.activeConnection, app.serverRegistry.find(a.serverId)!!.activeConnection)
        } finally { release.countDown(); display.join(10_000); mutation.join(10_000); app.nativePush.beforeNotifyForTesting = {} }
        assertFalse(display.isAlive)
        assertFalse(mutation.isAlive)
        assertNull(failure.get())
        assertTrue(registry.read(ownerA)!!.retired)
        assertSame(replacement, app.serverRegistry.find(a.serverId)!!.activeConnection)
        assertEquals(0, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
    }

    @Test fun bindingRetirementClearsOriginalVisibleSlotsAfterSameInstanceRotatesAndKeepsSuccessor() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://binding-$suffix.example/", "token-a-$suffix")
        val ownerA = owner(a)
        val key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val instance = "binding_$suffix"
        val registration = "registration_$suffix"
        val oldBinding = "oldbinding_${suffix.take(20)}"
        val newBinding = "newbinding_${suffix.take(20)}"
        val state = enrollment(ownerA, instance, registration, key).copy(bindingId = oldBinding, bindingRevision = 1)
        registry.write(ownerA, state)
        shadowOf(context.applicationContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.nativePush.receive(signed(key, payload(registration, "old-slot", "pane", 1)), true, instance)
        val prior = registry.read(ownerA)!!
        val newRegistration = "successor_$suffix"
        assertTrue(registry.compareAndSet(ownerA, prior, prior.copy(registrationId = newRegistration,
            bindingId = newBinding, bindingRevision = 2, sequences = emptyMap())))
        app.nativePush.receive(signed(key, payload(newRegistration, "new-slot", "pane", 1)), true, instance)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals(2, shadowOf(manager).allNotifications.size)
        val lane = app.serverRuntimeManager.find(a.serverId)!!.background
        lane.proxyCoordinator.bindingLifecycle.publish(com.lateapex.collie.auth.ProxyBindingRetirement(
            oldBinding, 1, a.serverId.value, a.credentialIncarnationId,
        ))
        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertEquals(newBinding, shadowOf(manager).allNotifications.single().extras.getString(NativePushRuntime.EXTRA_BINDING_ID))
        assertFalse(registry.read(ownerA)!!.retired)
        assertEquals(newRegistration, registry.read(ownerA)!!.registrationId)
        lane.proxyCoordinator.bindingLifecycle.publish(com.lateapex.collie.auth.ProxyBindingRetirement(
            newBinding, 2, a.serverId.value, a.credentialIncarnationId,
        ))
        assertEquals(0, shadowOf(manager).allNotifications.size)
        assertTrue(registry.read(ownerA)!!.retired)
    }

    @Test fun signedDisplayThatExpiresWhileWaitingCannotCreateAnUntimedNotification() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://expiry-$suffix.example/", "token-a-$suffix")
        val ownerA = owner(a)
        val key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val instance = "expiry_$suffix"
        val registration = "registration_$suffix"
        registry.write(ownerA, enrollment(ownerA, instance, registration, key))
        shadowOf(context.applicationContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.nativePush.beforeDisplayForTesting = {
            app.nativePush.displayClockForTesting = { System.currentTimeMillis() + 120_000 }
        }
        try { app.nativePush.receive(signed(key, payload(registration, "same-slot", "pane", 1)), true, instance) }
        finally { app.nativePush.beforeDisplayForTesting = {}; app.nativePush.displayClockForTesting = System::currentTimeMillis }
        assertEquals(1L, registry.read(ownerA)!!.sequences["same-slot"])
        assertEquals(0, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
    }

    @Test fun delayedDisableRetiresOnlyCapturedInstanceAndPreservesAlreadyEnabledSuccessor() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://disable-$suffix.example/", "token-a-$suffix")
        val ownerA = owner(a)
        val key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val oldInstance = "disable_old_$suffix"
        val successorInstance = "disable_new_$suffix"
        val successorRegistration = "registration_$suffix"
        // Awaiting distributor enrollment has no remote registration to deregister in this test.
        registry.write(ownerA, enrollment(ownerA, oldInstance, "pending_$suffix", key).copy(registrationId = null))
        shadowOf(context.applicationContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val captured = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        app.nativePush.beforeDisableRetirementForTesting = {
            captured.countDown(); check(release.await(10, TimeUnit.SECONDS))
        }
        val disable = Thread {
            try { kotlinx.coroutines.runBlocking { app.nativePush.disable(a.serverId, a.credentialIncarnationId) } }
            catch (problem: Throwable) { failure.set(problem) }
        }
        disable.start()
        try {
            assertTrue(captured.await(10, TimeUnit.SECONDS))
            assertNotNull(registry.retireInstance(ownerA, oldInstance))
            registry.write(ownerA, enrollment(ownerA, successorInstance, successorRegistration, key))
            app.nativePush.receive(signed(key, payload(successorRegistration, "same-slot", "pane", 1)), true, successorInstance)
            assertEquals(1, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
        } finally {
            release.countDown(); disable.join(10_000)
            app.nativePush.beforeDisableRetirementForTesting = {}
        }
        assertFalse(disable.isAlive)
        assertNull(failure.get())
        assertTrue(registry.readInstance(ownerA, oldInstance)!!.retired)
        assertFalse(registry.readInstance(ownerA, successorInstance)!!.retired)
        assertEquals(successorInstance, registry.read(ownerA)!!.instance)
        assertEquals(1L, registry.read(ownerA)!!.sequences["same-slot"])
        assertEquals(1, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
        assertNotNull(app.nativePush.tap(successorInstance, a.serverId.value, a.credentialIncarnationId,
            payload(successorRegistration, "same-slot", "pane", 1)))
    }

    @Test fun startupCleanupOfHistoricalTombstonePreservesSameOwnerSuccessorInstance() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://resume-$suffix.example/", "token-a-$suffix")
        val ownerA = owner(a)
        val key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val oldInstance = "resume_old_$suffix"
        val successorInstance = "resume_new_$suffix"
        val registration = "registration_$suffix"
        registry.write(ownerA, enrollment(ownerA, oldInstance, "oldregistration_$suffix", key))
        registry.retireInstance(ownerA, oldInstance)
        registry.write(ownerA, enrollment(ownerA, successorInstance, registration, key))
        shadowOf(context.applicationContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.nativePush.receive(signed(key, payload(registration, "same-slot", "pane", 1)), true, successorInstance)
        app.nativePush.resume()
        assertTrue(registry.readInstance(ownerA, oldInstance)!!.retired)
        assertFalse(registry.readInstance(ownerA, successorInstance)!!.retired)
        assertEquals(successorInstance, registry.read(ownerA)!!.instance)
        assertEquals(1, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
    }

    @Test fun failedPushRetirementRefusesCredentialReplacementAndRetainsExactOwner() {
        val (app, registry) = appFixture()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val a = insert(app, "https://failure-$suffix.example/", "token-a-$suffix")
        val ownerA = owner(a)
        registry.write(ownerA, enrollment(ownerA, "failure_$suffix", "registration_$suffix"))
        registry.beforeCommitForTesting = { error("held push persistence failure") }
        try {
            assertThrows(IllegalStateException::class.java) {
                app.serverRegistry.replaceCredential(witness(a), Connection(a.normalizedBaseUrl, "phone", "replacement"))
            }
        } finally { registry.beforeCommitForTesting = {} }
        assertSame(a.activeConnection, app.serverRegistry.find(a.serverId)!!.activeConnection)
        assertEquals(a.credentialIncarnationId, app.serverRegistry.find(a.serverId)!!.credentialIncarnationId)
        assertFalse(registry.read(ownerA)!!.retired)
    }

    private fun witness(record: com.lateapex.collie.data.ServerRegistryRecord) = ServerConnectionWitness(
        record.serverId, record.credentialRevision, record.credentialIncarnationId, record.activeConnection,
    )

    /** Real composition and encrypted production files, with JVM AES-GCM replacing hardware keys. */
    private fun appFixture(): Pair<AppContainer, NativePushRegistry> {
        val app = (context.applicationContext as com.lateapex.collie.CollieApplication).container
        // The Ready Application configured its real JVM cipher before startup. Never mutate
        // cipher fields after durable startup proofs or runtime lanes have been published.
        val factoryRegistry = AppContainer::class.java.getDeclaredField("nativePushRegistry").run {
            isAccessible = true; get(app) as NativePushRegistry
        }
        val runtimeRegistry = NativePushRuntime::class.java.getDeclaredField("registry").run {
            isAccessible = true; get(app.nativePush) as NativePushRegistry
        }
        assertSame("Factory and delivery must share the actual owner registry", factoryRegistry, runtimeRegistry)
        return app to runtimeRegistry
    }

    private fun insert(app: AppContainer, origin: String, token: String): com.lateapex.collie.data.ServerRegistryRecord {
        val record = (app.serverRegistry.insert(
            SavedServer(ServerId.random(), "push-${token.takeLast(4)}", Connection(CollieOrigin(OriginValidator().requireValid(origin).value), "phone", token)),
        ) as RegistryMutationResult.Committed).capture.records.last { it.savedServer.connection.token == token }
        app.serverRuntimeManager.reconcileNow()
        app.serverRuntimeManager.awaitQueuedReconciliationForTesting()
        assertEquals(record.credentialIncarnationId, app.serverRuntimeManager.find(record.serverId)?.owner?.credentialIncarnation)
        return record
    }

    private fun owner(record: com.lateapex.collie.data.ServerRegistryRecord): NativePushOwner {
        val connection = requireNotNull(record.activeConnection)
        val hash = MessageDigest.getInstance("SHA-256")
            .digest((connection.origin.value + "\u0000" + connection.token.orEmpty()).encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return NativePushOwner(record.serverId, requireNotNull(record.credentialIncarnationId), connection.origin.value, hash)
    }

    private fun enrollment(
        owner: NativePushOwner,
        instance: String,
        registration: String,
        key: java.security.KeyPair? = null,
    ) = PushEnrollment(
        instance = instance, origin = owner.origin, incarnation = owner.credentialIncarnation,
        credentialHash = owner.credentialHash, registrationId = registration,
        signingPublicKey = key?.let { java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it.public.encoded) },
        sequences = emptyMap(),
    )

    private fun payload(registration: String, slot: String, pane: String, sequence: Int,
        host: String? = null, session: String? = null) = buildJsonObject {
        put("schemaVersion", 1); put("registrationId", registration); put("slot", slot); put("sequence", sequence)
        put("expiresAt", System.currentTimeMillis() + 60_000); put("kind", "blocked"); put("title", "Blocked"); put("body", "Needs input")
        putJsonObject("target") {
            put("screen", "pane"); put("paneId", pane)
            host?.let { put("host", it) }; session?.let { put("session", it) }
        }
    }.toString()

    private fun joinOriginalSiblingFrontier(
        app: AppContainer,
        lanes: List<com.lateapex.collie.ServerRuntimeLane>,
        deadline: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
    ) {
        val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "push-sibling-frontier").apply { isDaemon = true } }
        try {
            val future = worker.submit {
                app.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                lanes.forEach { it.connectionStore.awaitPublicationForTesting() }
            }
            while (!future.isDone && System.nanoTime() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue("The original B manager and projection frontiers join within the fixed bound", future.isDone && System.nanoTime() < deadline)
            future.get(0, TimeUnit.SECONDS)
        } finally { worker.shutdownNow() }
    }

    private fun assertRepairReceipt(
        app: AppContainer,
        status: SavedServerRemovalStatus,
        original: ServerRegistryRecord,
        originalOwner: ScopedCustodyOwner,
        replacement: ServerRegistryRecord,
        replacementOwner: ScopedCustodyOwner,
    ): SavedServerRemovalReceipt {
        assertEquals(original.serverId, status.serverId)
        assertEquals("repair", status.kind)
        val receipt = app.serverRegistry.removalReceipts().single { it.operationId == status.operationId }
        assertEquals(original.serverId.value, receipt.serverId)
        assertEquals(original.credentialRevision, receipt.credentialRevision)
        assertEquals(original.credentialIncarnationId, receipt.credentialIncarnation)
        assertEquals(requireNotNull(original.activeConnection).origin.value, receipt.origin)
        assertEquals(originalOwner, receipt.originalOwner)
        assertEquals("repair", receipt.kind)
        assertEquals(replacement.credentialIncarnationId, receipt.replacementIncarnation)
        assertEquals(replacementOwner, receipt.replacementOwner)
        assertEquals(status.complete, receipt.complete)
        return receipt
    }

    private fun finishRepairCleanup(
        app: AppContainer,
        initial: SavedServerRemovalStatus,
        original: ServerRegistryRecord,
        originalOwner: ScopedCustodyOwner,
        replacement: ServerRegistryRecord,
        replacementOwner: ScopedCustodyOwner,
        originalLanes: List<com.lateapex.collie.ServerRuntimeLane>,
        originalActor: com.lateapex.collie.data.ScopedReadContext,
        deadline: Long,
    ): SavedServerRemovalStatus {
        assertRepairReceipt(app, initial, original, originalOwner, replacement, replacementOwner)
        assertEquals("The repair witness is the three captured original A lanes", 3, originalLanes.size)
        val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "push-repair-cleanup").apply { isDaemon = true } }
        try {
            val frontier = worker.submit {
                app.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                originalLanes.forEach { it.connectionStore.awaitPublicationForTesting() }
            }
            awaitMain(frontier, deadline, "Original A manager and all three projection frontiers ACK within the repair bound")
            val completed = if (initial.complete) {
                assertTrue(assertRepairReceipt(app, initial, original, originalOwner, replacement, replacementOwner).complete)
                assertTrue(app.serverRemovalCoordinator.pending().none { it.operationId == initial.operationId })
                initial
            } else {
                assertTrue("Only original A admission/runtime cleanup may remain: ${initial.pendingStep}",
                    initial.pendingStep in setOf("original-admission", "original-runtimes"))
                val pending = app.serverRemovalCoordinator.pending().single { it.operationId == initial.operationId }
                assertEquals(initial, pending)
                assertFalse(assertRepairReceipt(app, initial, original, originalOwner, replacement, replacementOwner).complete)
                assertTrue("One same-operation retry fits the original repair bound", System.nanoTime() < deadline)
                val retry = worker.submit<SavedServerRemovalResult> { app.serverRemovalCoordinator.retry(initial.operationId) }
                val result = awaitMain(retry, deadline, "One exact original A repair retry must return")
                assertTrue("Repair cleanup must return real Completed: $result", result is SavedServerRemovalResult.Completed)
                val status = (result as SavedServerRemovalResult.Completed).status
                assertEquals(initial.operationId, status.operationId)
                assertTrue(status.complete)
                status
            }
            val finalFrontier = worker.submit {
                app.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                originalLanes.forEach { it.connectionStore.awaitPublicationForTesting() }
            }
            awaitMain(finalFrontier, deadline, "Final original A manager and projection ACKs join before stale tap replay")
            assertTrue("Repair status is durably Completed before stale tap replay", completed.complete)
            assertTrue(assertRepairReceipt(app, completed, original, originalOwner, replacement, replacementOwner).complete)
            assertEquals(original.serverId, completed.serverId)
            assertEquals("repair", completed.kind)
            assertFalse("The original A actor is no longer admitted", originalLanes.single { it.kind == com.lateapex.collie.ServerRuntimeLaneKind.INTERACTIVE }
                .repository.isCurrent(originalActor))
            assertTrue(originalLanes.all { it.repository.disposalComplete })
            assertTrue(app.serverRemovalCoordinator.pending().none { it.operationId == initial.operationId })
            return completed
        } finally { worker.shutdownNow() }
    }

    private fun <T> awaitMain(future: Future<T>, deadline: Long, message: String): T {
        while (!future.isDone && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue(message, future.isDone && System.nanoTime() < deadline)
        return future.get(0, TimeUnit.SECONDS)
    }

    private fun signed(key: java.security.KeyPair, payload: String): ByteArray = buildJsonObject {
        put("payload", payload)
        put("signature", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.Signature.getInstance("Ed25519").run { initSign(key.private); update(payload.encodeToByteArray()); sign() },
        ))
    }.toString().encodeToByteArray()
}
