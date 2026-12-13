package com.lateapex.collie.ui

import android.content.Intent
import android.widget.Button
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.auth.*
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import mockwebserver3.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ProxySignInActivityTest {
    private data class Sibling(
        val record: ServerRegistryRecord,
        val runtime: com.lateapex.collie.ServerRuntime,
        val actor: ScopedReadContext,
    )

    private class Store(initial: Connection) : ConnectionStore {
        private val state = MutableStateFlow<Connection?>(initial)
        override val connection: StateFlow<Connection?> = state
        override fun save(connection: Connection) { state.value = connection }
        override fun clear() { state.value = null }
    }
    private class Fixture : java.io.Closeable {
        val https = ProxyHttpsFixture()
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val factory = runtimeFactoryForFixture(app.container) as com.lateapex.collie.ServerRuntimeFactory
        private val priorHook = factory.beforeLanePublicationForTesting
        private val priorKey = factory.javaClass.getDeclaredField("proxySigningKey").run {
            isAccessible = true; get(factory)
        }
        val owner: SavedFixtureOwner
        private var capturedDestination: ActivityServerDestination? = null
        private var inspectionActor: ScopedReadContext? = null
        var publishedDestinations = 0
            private set
        val repository get() = requireNotNull(capturedDestination).repository
        val coordinator get() = requireNotNull(capturedDestination).proxyCoordinator
        init {
            // The generic issuer fixture's legacy record is source data only; never copy its
            // record/actor into saved custody. Import the explicit reviewed profile afresh.
            https.store.clear()
            factory.javaClass.getDeclaredField("proxySigningKey").apply { isAccessible = true; set(factory, https.key) }
            factory.beforeLanePublicationForTesting = { lane ->
                priorHook(lane)
                lane.proxyCoordinator.javaClass.getDeclaredField("credentialClient").apply {
                    isAccessible = true; set(lane.proxyCoordinator, https.client)
                }
                if (lane.kind == com.lateapex.collie.ServerRuntimeLaneKind.DESTINATION) publishedDestinations++
            }
            owner = LegacyFixtureDependencies.captureOwner(app.container, https.connection)
            val initial = requireNotNull(app.container.serverRuntimeManager.open(owner.record))
            try {
                requireNotNull(initial.proxyCoordinator).importProfile(https.rawProfile, requireNotNull(initial.repository.readContext()))
            } finally { app.container.serverRuntimeManager.dispose(initial) }
        }
        // Read-only custody inspection keeps the originally captured owner after session disposal;
        // this actor is never reused to authorize work or create a lane.
        fun record() = app.container.proxyIdentityStore.record(requireNotNull(repository.readContext() ?: inspectionActor))
        fun activityLane(activity: ProxySignInActivity): OwnedDestinationLane {
            val destinationDelegate = activity.javaClass.getDeclaredField("destination\$delegate")
                .apply { isAccessible = true }.get(activity) as Lazy<*>
            val destination = requireNotNull(destinationDelegate.value)
            val resolved = destination.javaClass.getDeclaredField("resolved").apply { isAccessible = true }.get(destination)
                as? ServerDestinationResolution.Resolved
            return requireNotNull(resolved).lane
        }
        fun screen(): org.robolectric.android.controller.ActivityController<ProxySignInActivity> {
            val intent = owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_SETTINGS))
                .putOn(Intent(app, ProxySignInActivity::class.java))
            val controller = Robolectric.buildActivity(ProxySignInActivity::class.java, intent).create()
            capturedDestination = ActivityServerDestination.retain(controller.get(), app.container)
            inspectionActor = requireNotNull(repository.readContext())
            return controller.start().resume().visible()
        }
        override fun close() {
            app.container.serverRuntimeManager.close()
            factory.beforeLanePublicationForTesting = priorHook
            factory.javaClass.getDeclaredField("proxySigningKey").apply { isAccessible = true; set(factory, priorKey) }
            https.close()
        }
    }
    private inline fun <reified T> field(target: Any, name: String): T {
        val value = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
        return value as T // Reified, checked test-only inspection of exact private custody.
    }
    private fun repositoryActor(f: Fixture) = f.repository.readContext()!!
    private fun insertUnrelatedSibling(f: Fixture, suffix: String): Sibling {
        val connection = Connection(
            OriginValidator().requireValid("https://proxy-sibling-$suffix.example/mount/"),
            "independent B",
            "independent-b-token-$suffix",
        )
        val saved = SavedServer(ServerId.random(), "independent B", connection)
        val committed = f.app.container.serverRegistry.insert(saved) as RegistryMutationResult.Committed
        val record = requireNotNull(committed.capture.find(saved.id))
        val frontierDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        joinManagerFrontier(f, frontierDeadline)
        val runtime = requireNotNull(f.app.container.serverRuntimeManager.find(record.serverId))
        joinRuntimeFrontier(f, runtime, frontierDeadline)
        return Sibling(record, runtime, requireNotNull(runtime.interactive.repository.readContext(Scope("sibling-host", "sibling-session"))))
    }
    private fun selectSibling(f: Fixture, sibling: Sibling): Sibling {
        val before = f.app.container.dashboardNavigation.capture()
        assertTrue(f.app.container.dashboardNavigation.select(before.revision, DashboardSelection.OneServer(sibling.record.serverId))
            is NavigationMutationResult.Committed)
        assertEquals(DashboardSelection.OneServer(sibling.record.serverId), f.app.container.dashboardNavigation.capture().selection)
        assertEquals(sibling.record.serverId, sibling.actor.committedServerId)
        assertTrue("The pre-captured B actor remains current through selection", sibling.runtime.interactive.repository.isCurrent(sibling.actor))
        return sibling
    }
    private fun joinSiblingFrontier(
        f: Fixture,
        sibling: Sibling,
        deadline: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
    ) {
        joinRuntimeFrontier(f, sibling.runtime, deadline)
        assertTrue("The original B actor remains current", sibling.runtime.interactive.repository.isCurrent(sibling.actor))
    }
    private fun joinRuntimeFrontier(
        f: Fixture,
        runtime: com.lateapex.collie.ServerRuntime,
        deadline: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
    ) {
        val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "proxy-sibling-frontier").apply { isDaemon = true } }
        try {
            val future = worker.submit {
                f.app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                runtime.lanes().forEach { it.connectionStore.awaitPublicationForTesting() }
            }
            while (!future.isDone && System.nanoTime() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue("Original selected B runtime and projections join within the shared finite bound", future.isDone && System.nanoTime() < deadline)
            future.get(0, TimeUnit.SECONDS)
        } finally { worker.shutdownNow() }
        assertSame(runtime, f.app.container.serverRuntimeManager.find(runtime.owner.serverId))
    }
    private fun joinManagerFrontier(f: Fixture, deadline: Long) {
        val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "proxy-manager-frontier").apply { isDaemon = true } }
        try {
            val future = worker.submit { f.app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting() }
            awaitMain(future, deadline, "The actual manager reconciliation frontier joins before B lookup")
        } finally { worker.shutdownNow() }
    }
    private fun <T> awaitMain(future: java.util.concurrent.Future<T>, deadline: Long, message: String): T {
        while (!future.isDone && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue(message, future.isDone && System.nanoTime() < deadline)
        return future.get(0, TimeUnit.SECONDS)
    }
    private fun originalRemovalReceipt(f: Fixture, record: ServerRegistryRecord, operationId: String) =
        f.app.container.serverRegistry.removalReceipts().single { it.operationId == operationId }.also {
            assertEquals(record.serverId.value, it.serverId)
            assertEquals("remove", it.kind)
            assertEquals(record.credentialRevision, it.credentialRevision)
            assertEquals(record.credentialIncarnationId, it.credentialIncarnation)
            assertEquals(com.lateapex.collie.data.removalOriginalOwner(requireNotNull(record.activeConnection), record.credentialIncarnationId), it.originalOwner)
        }
    private fun joinRetiredAFrontier(
        f: Fixture,
        original: ServerRegistryRecord,
        canonical: List<com.lateapex.collie.ServerRuntimeLane>,
        activityLane: OwnedDestinationLane,
        operationId: String,
        initial: SavedServerRemovalResult,
        deadline: Long,
    ): SavedServerRemovalResult {
        val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "proxy-retired-owner-frontier").apply { isDaemon = true } }
        try {
            val frontier = worker.submit {
                f.app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                canonical.forEach { it.connectionStore.awaitPublicationForTesting() }
                activityLane.connectionStore.awaitPublicationForTesting()
            }
            awaitMain(frontier, deadline, "All captured original A runtime and Activity projections must ACK")
            if (initial is SavedServerRemovalResult.Completed) {
                assertTrue("The actual durable original A receipt is complete", originalRemovalReceipt(f, original, operationId).complete)
                return initial
            }
            val current = f.app.container.serverRemovalCoordinator.pending().singleOrNull { it.operationId == operationId }
                ?: throw AssertionError("Pending original A cleanup must retain its exact durable receipt")
            assertEquals(original.serverId, current.serverId)
            assertEquals("remove", current.kind)
            assertFalse(current.complete)
            assertTrue("Only the original admission or runtime fence may remain: ${current.pendingStep}",
                current.pendingStep in setOf("original-admission", "original-runtimes"))
            assertTrue("One retry remains inside the original shared bound", System.nanoTime() < deadline)
            val retry = worker.submit<SavedServerRemovalResult> { f.app.container.serverRemovalCoordinator.retry(operationId) }
            return awaitMain(retry, deadline, "One retry of this exact durable original A receipt must complete")
        } finally { worker.shutdownNow() }
    }
    private fun awaitMain(check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!check() && System.nanoTime() < deadline) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.yield() }
        assertTrue("Actual main-thread continuation must settle within the fixture deadline", check())
    }
    @Test fun copyKeyPlacesOnlyTheCurrentDeviceThumbprintOnTheClipboard() {
        Fixture().use { f ->
            val controller = f.screen()
            try {
                val activity = controller.get()
                val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
                val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
                val matches = arrayListOf<android.view.View>()
                root.findViewsWithText(matches, activity.getString(com.lateapex.collie.R.string.proxy_identity_copy_key),
                    android.view.View.FIND_VIEWS_WITH_TEXT)
                val actor = requireNotNull(f.repository.readContext())
                val expected = f.coordinator.deviceKeyThumbprint(actor)
                assertTrue(matches.single().performClick())
                val clip = requireNotNull(clipboard.primaryClip)
                assertEquals(1, clip.itemCount)
                assertEquals(expected, clip.getItemAt(0).text.toString())
                assertNull(shadowOf(activity).nextStartedActivity)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun stoppedActualReviewWipesCopiedJsonAndOldPositiveCannotImportThenCurrentReviewWorks() {
        Fixture().use { f ->
            val controller = f.screen()
            try {
                val activity = controller.get(); val editor = field<EditText>(activity, "profile")
                val import = field<Button>(activity, "import")
                editor.setText(f.https.rawProfile); assertTrue(import.performClick())
                val dialog = field<AlertDialog>(activity, "review"); val oldPositive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                val copied = field<Any>(activity, "reviewed"); val characters = field<CharArray>(copied, "raw")
                assertTrue(dialog.isShowing); assertTrue(characters.any { it != '\u0000' })
                controller.pause().stop()
                val stoppedRevision = f.record()!!.revision
                assertFalse(dialog.isShowing); assertEquals("", editor.text.toString()); assertTrue(characters.all { it == '\u0000' })
                oldPositive.performClick(); shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals(stoppedRevision, f.record()!!.revision); assertNull(shadowOf(activity).nextStartedActivity)
                controller.start().resume(); editor.setText(f.https.rawProfile); import.performClick()
                field<AlertDialog>(activity, "review").getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertNotEquals(stoppedRevision, f.record()!!.revision); assertEquals(f.https.rawProfile, f.record()!!.profile)
            } finally { controller.pause().stop().destroy() }
        }
    }
    @Test fun offMainRetirementWaitsForActualPrivateViewAndModalWipeWithoutHoldingCustodyLock() {
        Fixture().use { f ->
            val controller = f.screen()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val activity = controller.get(); val editor = field<EditText>(activity, "profile")
                editor.setText(f.https.rawProfile); field<Button>(activity, "import").performClick()
                val dialog = field<AlertDialog>(activity, "review"); editor.setText("private-unreviewed-copy")
                val version = field<java.util.concurrent.atomic.AtomicLong>(activity, "actorVersion"); val before = version.get()
                val laterListener = java.util.concurrent.atomic.AtomicBoolean(false)
                f.repository.onReadContextInvalidated { laterListener.set(true) }
                val old = executor.submit { f.repository.selectSubject(Scope(host = "new-host"), "new-pane") }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (version.get() == before && System.nanoTime() < deadline) Thread.yield()
                assertTrue(version.get() > before); assertFalse(old.isDone); assertFalse(laterListener.get())
                assertEquals("private-unreviewed-copy", editor.text.toString())
                // actorVersion advances before the worker posts its main-thread wipe. Keep
                // draining within the original deadline until that actual ACK settles.
                while (!old.isDone && System.nanoTime() < deadline) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.yield() }
                assertTrue("Actual Activity ACK must complete within the original deadline", old.isDone)
                old.get(5, TimeUnit.SECONDS)
                assertTrue(laterListener.get()); assertEquals("", editor.text.toString()); assertFalse(dialog.isShowing)
            } finally { shadowOf(android.os.Looper.getMainLooper()).idle(); executor.shutdownNow(); controller.pause().stop().destroy() }
        }
    }
    @Test fun oldPublicationReleasedAfterActualRepositoryAndActivityAckCannotReplaceCustody() {
        Fixture().use { f ->
            val controller = f.screen()
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val original = f.repository.readContext()!!
                f.coordinator.beforePublicationForTesting = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                val publication = executor.submit<Boolean> { runCatching { f.coordinator.importProfile(f.https.rawProfile, original) }.isSuccess }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val retirement = executor.submit { f.repository.selectSubject(Scope(host = "replacement-host"), "replacement-pane") }
                val version = field<java.util.concurrent.atomic.AtomicLong>(controller.get(), "actorVersion")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (version.get() == 0L && System.nanoTime() < deadline) Thread.yield()
                assertTrue(version.get() > 0L); assertFalse(retirement.isDone)
                while (!retirement.isDone && System.nanoTime() < deadline) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.yield() }
                assertTrue("Actual Activity ACK must complete while publication remains held", retirement.isDone)
                assertEquals(1L, release.count)
                assertFalse(publication.isDone)
                retirement.get(5, TimeUnit.SECONDS)
                val acknowledged = f.record()!!.revision
                release.countDown(); assertFalse(publication.get(5, TimeUnit.SECONDS))
                assertEquals(acknowledged, f.record()!!.revision)
                assertEquals("", field<EditText>(controller.get(), "profile").text.toString())
                f.coordinator.beforePublicationForTesting = {}
                f.coordinator.importProfile(f.https.rawProfile, f.repository.readContext()!!)
                assertNotEquals(acknowledged, f.record()!!.revision)
            } finally { release.countDown(); shadowOf(android.os.Looper.getMainLooper()).idle(); executor.shutdownNow(); controller.pause().stop().destroy() }
        }
    }
    @Test fun stoppedHeldDiscoveryCannotLaunchBrowserButFreshExternalBrowserStopAndCallbackStillComplete() {
        Fixture().use { f ->
            val controller = f.screen()
            var returned: org.robolectric.android.controller.ActivityController<ProxySignInActivity>? = null
            var dispatcher: org.robolectric.android.controller.ActivityController<OpenLinkActivity>? = null
            var originalDestroyed = false
            val release = CountDownLatch(1)
            try {
                f.https.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse { check(release.await(5, TimeUnit.SECONDS)); return MockResponse.Builder().body(f.https.discovery()).build() }
                }
                field<Button>(controller.get(), "signIn").performClick()
                assertNotNull(f.https.server.takeRequest(5, TimeUnit.SECONDS)); controller.pause().stop(); release.countDown()
                val calls = field<MutableSet<okhttp3.Call>>(f.coordinator, "credentialCalls")
                awaitMain { calls.isEmpty() }
                assertEquals(1, f.https.server.requestCount); assertNull(shadowOf(controller.get()).nextStartedActivity); assertNull(f.record()!!.transaction)
                f.https.server.dispatcher = QueueDispatcher()
                f.https.server.enqueue(MockResponse.Builder().body(f.https.discovery()).build()); f.https.server.enqueue(MockResponse.Builder().body(f.https.jwks()).build())
                controller.start().resume(); field<Button>(controller.get(), "signIn").performClick()
                assertNotNull(f.https.server.takeRequest(5, TimeUnit.SECONDS)); assertNotNull(f.https.server.takeRequest(5, TimeUnit.SECONDS))
                var browser: Intent? = null
                awaitMain { if (browser == null) browser = shadowOf(controller.get()).nextStartedActivity; browser != null }
                assertEquals(Intent.ACTION_VIEW, browser!!.action)
                val transaction = f.record()!!.transaction!!
                controller.pause().stop(); assertEquals(transaction.state, f.record()!!.transaction!!.state)
                val raw = ProxyProfile.REDIRECT + "?state=" + transaction.state + "&code=owned-code&iss=" + java.net.URLEncoder.encode(f.https.server.url("/").toString(), "UTF-8")
                val sibling = selectSibling(f, insertUnrelatedSibling(f, UUID.randomUUID().toString().replace("-", "")))
                val siblingConnection = sibling.record.activeConnection
                val siblingIncarnation = sibling.record.credentialIncarnationId
                controller.destroy(); originalDestroyed = true
                f.https.server.enqueue(MockResponse.Builder().body(f.https.tokens(transaction.nonce)).build())
                dispatcher = Robolectric.buildActivity(OpenLinkActivity::class.java,
                    Intent(Intent.ACTION_VIEW, android.net.Uri.parse(raw))).create()
                val callbackHandoffIntent = requireNotNull(shadowOf(dispatcher!!.get()).nextStartedActivity)
                assertEquals(ProxySignInActivity::class.java.name, callbackHandoffIntent.component?.className)
                assertNull(callbackHandoffIntent.data)
                assertTrue(callbackHandoffIntent.hasExtra(ProxySignInActivity.EXTRA_CALLBACK_ID))
                val callbackAddress = (ServerNavigationEnvelope.fromIntent(callbackHandoffIntent) as NavigationDecodeResult.Valid).envelope
                assertEquals(f.owner.serverId, callbackAddress.serverId)
                assertEquals(f.owner.credentialIncarnation, callbackAddress.expectedCredentialIncarnation)
                returned = Robolectric.buildActivity(ProxySignInActivity::class.java, callbackHandoffIntent).setup()
                val tokenRequest = requireNotNull(f.https.server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("/token", tokenRequest.url.encodedPath)
                assertTrue(requireNotNull(tokenRequest.body).utf8().contains("grant_type=authorization_code"))
                awaitMain { f.record()?.tokens != null }
                assertNull(f.record()!!.transaction); assertEquals("pairing-secret", f.owner.connection.token)
                assertEquals(DashboardSelection.OneServer(sibling.record.serverId), f.app.container.dashboardNavigation.capture().selection)
                assertEquals(siblingConnection, f.app.container.serverRegistry.find(sibling.record.serverId)?.activeConnection)
                assertEquals(siblingIncarnation, f.app.container.serverRegistry.find(sibling.record.serverId)?.credentialIncarnationId)
                assertTrue(sibling.runtime.interactive.repository.isCurrent(sibling.actor))
                joinSiblingFrontier(f, sibling)
                val dispatched = f.https.server.requestCount
                assertEquals("The held discovery plus fresh discovery, JWKS, and A's one authorization-code exchange occur", 4, dispatched)
                returned!!.recreate()
                awaitMain { field<android.widget.TextView>(returned!!.get(), "status").text == returned!!.get().getString(com.lateapex.collie.R.string.proxy_identity_complete) }
                assertEquals(dispatched, f.https.server.requestCount)
                assertNull(shadowOf(returned!!.get()).nextStartedActivity); assertFalse(f.coordinator.consumeCallback(raw))
                joinSiblingFrontier(f, sibling)
                assertEquals(DashboardSelection.OneServer(sibling.record.serverId), f.app.container.dashboardNavigation.capture().selection)
                assertEquals(siblingConnection, f.app.container.serverRegistry.find(sibling.record.serverId)?.activeConnection)
                assertEquals(siblingIncarnation, f.app.container.serverRegistry.find(sibling.record.serverId)?.credentialIncarnationId)
            } finally { release.countDown(); returned?.pause()?.stop()?.destroy(); dispatcher?.pause()?.stop()?.destroy(); if (!originalDestroyed) controller.destroy() }
        }
    }

    @Test fun actualProxyCallbackAfterOriginalARemovalRefusesBeforeTokenExchangeAndPreservesSelectedB() {
        Fixture().use { f ->
            val controller = f.screen()
            var originalDestroyed = false
            var callbackDispatcher: org.robolectric.android.controller.ActivityController<OpenLinkActivity>? = null
            val removalWorker = Executors.newSingleThreadExecutor()
            try {
                f.https.server.dispatcher = QueueDispatcher()
                f.https.server.enqueue(MockResponse.Builder().body(f.https.discovery()).build())
                f.https.server.enqueue(MockResponse.Builder().body(f.https.jwks()).build())
                field<Button>(controller.get(), "signIn").performClick()
                assertNotNull(f.https.server.takeRequest(5, TimeUnit.SECONDS))
                assertNotNull(f.https.server.takeRequest(5, TimeUnit.SECONDS))
                var browser: Intent? = null
                awaitMain { if (browser == null) browser = shadowOf(controller.get()).nextStartedActivity; browser != null }
                assertEquals(Intent.ACTION_VIEW, browser!!.action)
                val transaction = requireNotNull(f.record()?.transaction)
                val raw = ProxyProfile.REDIRECT + "?state=" + transaction.state + "&code=retired-code&iss=" +
                    java.net.URLEncoder.encode(f.https.server.url("/").toString(), "UTF-8")
                val originalActor = repositoryActor(f)
                val originalRecord = f.owner.record
                val originalRuntime = requireNotNull(f.app.container.serverRuntimeManager.find(originalRecord.serverId))
                val originalCanonicalLanes = originalRuntime.lanes()
                val originalActivityLane = f.activityLane(controller.get())
                assertEquals(originalRecord.serverId, originalActor.committedServerId)
                assertTrue(f.repository.isCurrent(originalActor))
                val sibling = selectSibling(f, insertUnrelatedSibling(f, UUID.randomUUID().toString().replace("-", "")))
                val siblingConnection = sibling.record.activeConnection
                val siblingIncarnation = sibling.record.credentialIncarnationId
                val originalSiblingActor = sibling.actor
                controller.pause().stop().destroy()
                originalDestroyed = true

                val retirementDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                val removal = removalWorker.submit<com.lateapex.collie.data.SavedServerRemovalResult> { f.owner.remove() }
                val retired = awaitMain(removal, retirementDeadline, "Exact A removal must return inside one shared cleanup budget")
                val retirementStatus = when (retired) {
                    is SavedServerRemovalResult.Completed -> retired.status
                    is SavedServerRemovalResult.Pending -> retired.status
                    else -> throw AssertionError("A exact-owner removal must commit before callback return: $retired")
                }
                val operationId = retirementStatus.operationId
                val receipt = originalRemovalReceipt(f, originalRecord, operationId)
                assertEquals(f.owner.serverId, retirementStatus.serverId)
                assertEquals(originalRecord.credentialRevision, receipt.credentialRevision)
                assertEquals(originalRecord.credentialIncarnationId, receipt.credentialIncarnation)
                assertEquals(com.lateapex.collie.data.removalOriginalOwner(requireNotNull(originalRecord.activeConnection), originalRecord.credentialIncarnationId), receipt.originalOwner)
                assertEquals("remove", retirementStatus.kind)
                if (retired is SavedServerRemovalResult.Pending) {
                    assertFalse(retirementStatus.complete)
                    assertTrue("Pending is limited to original admission or runtime ACK: ${retirementStatus.pendingStep}",
                        retirementStatus.pendingStep in setOf("original-admission", "original-runtimes"))
                }
                assertNull(f.app.container.serverRegistry.find(f.owner.serverId))
                assertEquals(DashboardSelection.OneServer(sibling.record.serverId), f.app.container.dashboardNavigation.capture().selection)

                val requestsBeforeReturn = f.https.server.requestCount
                callbackDispatcher = Robolectric.buildActivity(OpenLinkActivity::class.java,
                    Intent(Intent.ACTION_VIEW, android.net.Uri.parse(raw))).create()
                assertNull("Retired A's real external dispatcher must refuse instead of making a callback Activity",
                    shadowOf(callbackDispatcher!!.get()).nextStartedActivity)
                assertTrue(callbackDispatcher!!.get().isFinishing)
                assertEquals("No issuer token POST is allowed after A retirement", requestsBeforeReturn, f.https.server.requestCount)
                assertEquals(2, requestsBeforeReturn)
                assertEquals(DashboardSelection.OneServer(sibling.record.serverId), f.app.container.dashboardNavigation.capture().selection)
                assertEquals(siblingConnection, f.app.container.serverRegistry.find(sibling.record.serverId)?.activeConnection)
                assertEquals(siblingIncarnation, f.app.container.serverRegistry.find(sibling.record.serverId)?.credentialIncarnationId)
                assertSame(sibling.runtime, f.app.container.serverRuntimeManager.find(sibling.record.serverId))
                joinSiblingFrontier(f, sibling, retirementDeadline)
                assertTrue(sibling.runtime.interactive.repository.isCurrent(originalSiblingActor))
                assertEquals(f.owner.credentialIncarnation, originalActor.connectionIncarnation)
                assertFalse("The exact original A actor is retired", f.repository.isCurrent(originalActor))
                val finalRemoval = joinRetiredAFrontier(f, originalRecord, originalCanonicalLanes,
                    originalActivityLane, operationId, retired, retirementDeadline)
                assertTrue("Cleanup must finish as the actual Completed result", finalRemoval is SavedServerRemovalResult.Completed)
                val completeStatus = (finalRemoval as SavedServerRemovalResult.Completed).status
                assertEquals(operationId, completeStatus.operationId)
                assertEquals(originalRecord.serverId, completeStatus.serverId)
                assertEquals("remove", completeStatus.kind)
                assertTrue(completeStatus.complete)
                assertNull("The retired A runtime is absent after its exact cleanup", f.app.container.serverRuntimeManager.find(originalRecord.serverId))
                assertTrue(f.app.container.serverRegistry.removalReceipts().single { it.operationId == operationId }.complete)
                assertTrue(originalCanonicalLanes.all { it.repository.disposalComplete })
                assertTrue(originalActivityLane.repository.disposalComplete)
                assertTrue(f.app.container.serverRemovalCoordinator.pending().none { it.operationId == operationId })
            } finally {
                callbackDispatcher?.pause()?.stop()?.destroy()
                if (!originalDestroyed) controller.pause().stop().destroy()
                removalWorker.shutdownNow()
            }
        }
    }

    @Test fun unownedCallbackShowsRefusalAndSurvivesActualLifecycleWithoutOpeningAmbientDestination() {
        Fixture().use { f ->
            val openedBefore = f.publishedDestinations
            val id = ProxyCallbackHandoff.put("com.lateapex.collie:/oauth2redirect?state=unknown&code=unused")
            val controller = Robolectric.buildActivity(ProxySignInActivity::class.java,
                Intent().putExtra(ProxySignInActivity.EXTRA_CALLBACK_ID, id)).setup()
            controller.recreate()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(controller.get().getString(com.lateapex.collie.R.string.proxy_identity_refused),
                field<android.widget.TextView>(controller.get(), "status").text)
            controller.pause().stop().destroy()
            assertEquals(openedBefore, f.publishedDestinations)
            assertEquals(0, f.https.server.requestCount)
        }
    }

}
