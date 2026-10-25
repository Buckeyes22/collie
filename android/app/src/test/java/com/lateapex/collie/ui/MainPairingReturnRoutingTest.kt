package com.lateapex.collie.ui

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.DefaultStartupApplication
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.data.PairingNavigationReceipt
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
@Config(application = DefaultStartupApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainPairingReturnRoutingTest {
    @Test fun actualPickerSwitchSurvivesObserverBeforeSelectionFutureCompletion() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val a = app.container.serverRegistry.capture().records.first { it.savedServer.friendlyName == "default startup fixture" }
        val b = insert(app, "https://b-switch.pair-return.fixture/", "B")
        val controller = createExplicitA(app, a.serverId, a.credentialIncarnationId)
        try {
            openServerPicker(controller.get())
            val row = findView(pickerRows(controller.get())) { view ->
                view.isClickable && view.contentDescription?.contains("B") == true
            } ?: throw AssertionError("saved server row B was not rendered")
            row.performClick()

            val deadline = System.currentTimeMillis() + 3_000L
            while (!controller.get().isFinishing && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue("committed selection must open a fresh B dashboard", controller.get().isFinishing)
            val opened = shadowOf(controller.get()).nextStartedActivity
            assertNotNull(opened)
            val envelope = (ServerNavigationEnvelope.fromIntent(opened!!) as NavigationDecodeResult.Valid).envelope
            assertEquals(b.serverId, envelope.serverId)
            assertEquals(DashboardSelection.OneServer(b.serverId), app.container.dashboardNavigation.capture().selection)
        } finally { controller.destroy() }
    }

    @Test fun pickerToManageSeedsExactSameRevisionAndLaunchesDisplayedRepairWitness() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val displayed = app.container.serverRegistry.capture().records.first { it.savedServer.friendlyName == "default startup fixture" }
        val nav = app.container.dashboardNavigation.capture()
        val controller = createExplicitA(app, displayed.serverId, displayed.credentialIncarnationId)
        try {
            openServerPicker(controller.get())
            val manage = findTextView(pickerRows(controller.get()), controller.get().getString(R.string.ms029_manage_servers))
                ?: throw AssertionError("Manage servers action was not rendered")
            manage.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val repair = findTextView(pickerRows(controller.get()), controller.get().getString(R.string.ms029_repair))
                ?: throw AssertionError("Manage repair action was not rendered after navigation observation")
            repair.performClick()

            val launched = shadowOf(controller.get()).nextStartedActivity
            assertNotNull("actual Manage repair action launches the isolated pairing host", launched)
            assertEquals(ServerPairingActivity::class.java.name, launched!!.component!!.className)
            assertEquals(displayed.serverId.value, launched.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
            assertEquals(nav.revision, launched.getLongExtra(ServerPairingActivity.EXTRA_NAVIGATION_REVISION, -1))
            assertEquals(displayed.credentialRevision,
                launched.getLongExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION, -1))
            assertEquals(displayed.credentialIncarnationId,
                launched.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
            assertEquals(setOf(ServerPairingActivity.EXTRA_MODE, ServerPairingActivity.EXTRA_SERVER_ID,
                ServerPairingActivity.EXTRA_NAVIGATION_REVISION, ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION,
                ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION), launched.extras!!.keySet())
        } finally { controller.destroy() }
    }

    @Test fun stoppedPickerRetiresHeldSelectionAndManagementButtonsAndScrubsRows() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val displayed = app.container.serverRegistry.capture().records.first { it.savedServer.friendlyName == "default startup fixture" }
        val navBefore = app.container.dashboardNavigation.capture()
        val controller = createExplicitA(app, displayed.serverId, displayed.credentialIncarnationId)
        try {
            openServerPicker(controller.get())
            val heldSelection = findView(pickerRows(controller.get())) {
                it.isClickable && it.contentDescription?.contains(displayed.savedServer.friendlyName) == true
            } ?: throw AssertionError("current server row was not rendered")
            findTextView(pickerRows(controller.get()), controller.get().getString(R.string.ms029_manage_servers))!!.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val heldRename = findTextView(pickerRows(controller.get()), controller.get().getString(R.string.ms029_rename))!!
            val heldRepair = findTextView(pickerRows(controller.get()), controller.get().getString(R.string.ms029_repair))!!
            val rows = pickerRows(controller.get())

            DashboardActivity::class.java.getDeclaredMethod("onStop").apply { isAccessible = true }.invoke(controller.get())
            heldSelection.performClick()
            heldRename.performClick()
            heldRepair.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(navBefore, app.container.dashboardNavigation.capture())
            val afterStop = app.container.serverRegistry.find(displayed.serverId)
            assertEquals(displayed.savedServer.friendlyName, afterStop?.savedServer?.friendlyName)
            assertEquals(displayed.credentialRevision, afterStop?.credentialRevision)
            assertEquals(displayed.credentialIncarnationId, afterStop?.credentialIncarnationId)
            assertNull(shadowOf(controller.get()).nextStartedActivity)
            assertEquals(0, rows.childCount)
            assertEquals("", (heldRename as TextView).text.toString())
        } finally { controller.destroy() }
    }

    @Test fun staleAddReceiptDoesNotMakeExplicitTaskAFollowOtherTasksSelectionC() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val a = app.container.serverRegistry.capture().records.first { it.savedServer.friendlyName == "default startup fixture" }
        val b = insert(app, "https://b.pair-return.fixture/", "B")
        val c = insert(app, "https://c.pair-return.fixture/", "C")
        val tapped = app.container.dashboardNavigation.capture()
        val receiptCapture = app.container.dashboardNavigation.select(
            tapped.revision, DashboardSelection.AllServers,
        ) as NavigationMutationResult.Committed
        val receipt = PairingNavigationReceipt(
            attemptId = "12345678-1234-4234-8234-123456789abc",
            expectedNavigationRevision = tapped.revision,
            committedNavigationRevision = receiptCapture.capture.revision,
            selection = DashboardSelection.AllServers,
        )
        val taskC = app.container.dashboardNavigation.select(
            receiptCapture.capture.revision, DashboardSelection.OneServer(c.serverId),
        ) as NavigationMutationResult.Committed
        val parent = createExplicitA(app, a.serverId, a.credentialIncarnationId)
        try {
            setPendingPairingReturn(parent, tapped.revision, epoch = 1L)
            deliverSavedResult(parent, b, receipt)

            assertNull("A stale Add acknowledgement cannot launch C", shadowOf(parent.get()).nextStartedActivity)
            assertFalse(parent.get().isFinishing)
            assertEquals(a.serverId, ActivityServerDestination.retain(parent.get(), app.container).serverId)
            assertEquals(DashboardSelection.OneServer(c.serverId), taskC.capture.selection)
            assertEquals(taskC.capture, app.container.dashboardNavigation.capture())
        } finally { parent.destroy() }
    }

    @Test fun currentExactAddReceiptRoutesOnlyToItsSavedServerAndIncarnation() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val a = app.container.serverRegistry.capture().records.first { it.savedServer.friendlyName == "default startup fixture" }
        val b = insert(app, "https://b-valid.pair-return.fixture/", "B")
        val tapped = app.container.dashboardNavigation.capture()
        val committed = app.container.dashboardNavigation.select(
            tapped.revision, DashboardSelection.OneServer(b.serverId),
        ) as NavigationMutationResult.Committed
        val receipt = PairingNavigationReceipt(
            attemptId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            expectedNavigationRevision = tapped.revision,
            committedNavigationRevision = committed.capture.revision,
            selection = DashboardSelection.OneServer(b.serverId),
        )
        val parent = createExplicitA(app, a.serverId, a.credentialIncarnationId)
        try {
            setPendingPairingReturn(parent, tapped.revision, epoch = 2L)
            deliverSavedResult(parent, b, receipt)

            assertTrue(parent.get().isFinishing)
            val opened = shadowOf(parent.get()).nextStartedActivity
            assertNotNull(opened)
            val envelope = (ServerNavigationEnvelope.fromIntent(opened!!) as NavigationDecodeResult.Valid).envelope
            assertEquals(b.serverId, envelope.serverId)
            assertEquals(b.credentialIncarnationId, envelope.expectedCredentialIncarnation)
            assertEquals(committed.capture.selection, app.container.dashboardNavigation.capture().selection)
        } finally { parent.destroy() }
    }

    @Test fun currentExactSecondAddAllReceiptReturnsToUnavailableAllWithoutServerEnvelope() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val a = app.container.serverRegistry.capture().records.first { it.savedServer.friendlyName == "default startup fixture" }
        val b = insert(app, "https://b-all.pair-return.fixture/", "B")
        val tapped = app.container.dashboardNavigation.capture()
        val committed = app.container.dashboardNavigation.select(
            tapped.revision, DashboardSelection.AllServers,
        ) as NavigationMutationResult.Committed
        val receipt = PairingNavigationReceipt(
            attemptId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            expectedNavigationRevision = tapped.revision,
            committedNavigationRevision = committed.capture.revision,
            selection = DashboardSelection.AllServers,
        )
        val parent = createExplicitA(app, a.serverId, a.credentialIncarnationId)
        try {
            setPendingPairingReturn(parent, tapped.revision, epoch = 3L)
            deliverSavedResult(parent, b, receipt)

            assertTrue(parent.get().isFinishing)
            val opened = shadowOf(parent.get()).nextStartedActivity
            assertNotNull(opened)
            assertNull(ServerNavigationEnvelope.fromIntent(opened!!).let { decoded ->
                (decoded as? NavigationDecodeResult.Valid)?.envelope
            })
            assertEquals(DashboardSelection.AllServers, app.container.dashboardNavigation.capture().selection)
            val unavailable = Robolectric.buildActivity(DashboardActivity::class.java, opened).create()
            try {
                val destinationField = DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }
                assertNull("AllServers remains on the local unavailable surface; it has no server ViewModel", destinationField.get(unavailable.get()))
            } finally { unavailable.destroy() }
        } finally { parent.destroy() }
    }

    @Test fun repairIntentCarriesDisplayedWitnessEvenWhenSameIDWasRepairedBeforeLaunch() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val displayed = app.container.serverRegistry.capture().records.first { it.savedServer.friendlyName == "default startup fixture" }
        val parent = createExplicitA(app, displayed.serverId, displayed.credentialIncarnationId)
        try {
            val tappedNavigationRevision = app.container.dashboardNavigation.capture().revision
            val current = app.container.serverRegistry.find(displayed.serverId)!!
            val oldWitness = ServerConnectionWitness(current.serverId, current.credentialRevision,
                current.credentialIncarnationId, current.connection)
            val replacement = Connection(current.normalizedBaseUrl, "replacement device", "replacement-token")
            assertTrue(app.container.serverRegistry.replaceCredential(oldWitness, replacement) is RegistryMutationResult.Committed)
            val successor = app.container.serverRegistry.find(displayed.serverId)!!
            assertTrue(successor.credentialRevision > displayed.credentialRevision)
            assertTrue(successor.credentialIncarnationId != displayed.credentialIncarnationId)

            val launch = parent.get().createRepairPairingIntent(displayed, tappedNavigationRevision)

            assertEquals(ServerPairingActivity::class.java.name, launch.component!!.className)
            assertEquals(setOf(
                ServerPairingActivity.EXTRA_MODE,
                ServerPairingActivity.EXTRA_SERVER_ID,
                ServerPairingActivity.EXTRA_NAVIGATION_REVISION,
                ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION,
                ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION,
            ), launch.extras!!.keySet())
            assertEquals(displayed.serverId.value, launch.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
            assertEquals(tappedNavigationRevision, launch.getLongExtra(ServerPairingActivity.EXTRA_NAVIGATION_REVISION, -1))
            assertEquals(displayed.credentialRevision, launch.getLongExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION, -1))
            assertEquals(displayed.credentialIncarnationId,
                launch.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
            assertFalse(launch.extras!!.keySet().any { it.contains("token", ignoreCase = true) || it.contains("connection", ignoreCase = true) })
            assertFalse(launch.extras.toString().contains("replacement-token"))
        } finally { parent.destroy() }
    }

    private fun openServerPicker(activity: DashboardActivity) {
        DashboardActivity::class.java.getDeclaredMethod("openServerPicker").apply { isAccessible = true }.invoke(activity)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun pickerRows(activity: DashboardActivity): ViewGroup {
        val picker = DashboardActivity::class.java.getDeclaredField("serverPicker").apply { isAccessible = true }.get(activity)
            ?: throw AssertionError("server picker was not opened")
        return picker.javaClass.getDeclaredField("activeRows").apply { isAccessible = true }.get(picker) as? ViewGroup
            ?: throw AssertionError("server picker rows were not created")
    }

    private fun findTextView(root: View, expected: String): TextView? = findView(root) { view ->
        view is TextView && view.text.toString() == expected
    } as? TextView

    private fun findView(root: View, predicate: (View) -> Boolean): View? {
        if (predicate(root)) return root
        if (root !is ViewGroup) return null
        for (index in 0 until root.childCount) findView(root.getChildAt(index), predicate)?.let { return it }
        return null
    }

    private fun createExplicitA(app: DefaultStartupApplication, id: ServerId, incarnation: String?): ActivityController<DashboardActivity> {
        val intent = ServerNavigationEnvelope(
            serverId = id,
            target = NavigationTarget(NavigationTargetKind.SERVER_HOME, Scope()),
            expectedCredentialIncarnation = incarnation,
        ).putOn(Intent(app, DashboardActivity::class.java))
        return Robolectric.buildActivity(DashboardActivity::class.java, intent).create()
    }

    private fun setPendingPairingReturn(controller: ActivityController<DashboardActivity>, revision: Long, epoch: Long) {
        val activity = controller.get()
        DashboardActivity::class.java.getDeclaredField("pendingPairingNavigationRevision").apply { isAccessible = true }
            .set(activity, revision)
        DashboardActivity::class.java.getDeclaredField("pendingPairingLaunchEpoch").apply { isAccessible = true }
            .set(activity, epoch)
        DashboardActivity::class.java.getDeclaredField("pairingLaunchEpoch").apply { isAccessible = true }
            .set(activity, epoch)
    }

    private fun deliverSavedResult(controller: ActivityController<DashboardActivity>, server: ServerRegistryRecord,
        receipt: PairingNavigationReceipt) {
        val activity = controller.get()
        val selection = receipt.selection
        val result = Intent()
            .putExtra(ServerPairingActivity.EXTRA_RESULT_KIND, ServerPairingActivity.RESULT_SAVED_SERVER)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_SERVER_ID, server.serverId.value)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_CREDENTIAL_INCARNATION, requireNotNull(server.credentialIncarnationId))
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_ATTEMPT_ID, receipt.attemptId)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_EXPECTED_REVISION, receipt.expectedNavigationRevision)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_COMMITTED_REVISION, receipt.committedNavigationRevision)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_SELECTION_KIND,
                if (selection == DashboardSelection.AllServers) "all" else "one")
        if (selection is DashboardSelection.OneServer) {
            result.putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_SELECTION_SERVER_ID, selection.serverId.value)
        }
        val callback = DashboardActivity::class.java.getDeclaredMethod(
            "onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java,
        ).apply { isAccessible = true }
        callback.invoke(activity, REQUEST_PAIRING, Activity.RESULT_OK, result)
    }

    private fun insert(app: CollieApplication, origin: String, name: String): ServerRegistryRecord {
        val server = SavedServer(
            ServerId.random(), name,
            Connection(OriginValidator().requireValid(origin), "test device", "$name-token"),
            sortOrder = app.container.serverRegistry.capture().records.size,
        )
        return (app.container.serverRegistry.insert(server) as RegistryMutationResult.Committed)
            .capture.find(server.id)!!
    }

    companion object { private const val REQUEST_PAIRING = 29029 }
}
