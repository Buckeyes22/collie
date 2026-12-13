package com.lateapex.collie.ui

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.DefaultStartupApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.FieldUpdate
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerMetadataPatch
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Positive native management wiring through Main, rather than direct metadata-store calls. */
@RunWith(RobolectricTestRunner::class)
@Config(application = DefaultStartupApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerManagementCompositionTest {
    @Test fun nativeRenameColorPauseAndReorderPreserveBothCredentialsAndOriginalActor() {
        val graph = ApplicationProvider.getApplicationContext<DefaultStartupApplication>().container
        val registry = graph.serverRegistry
        val imported = registry.capture().records.single()
        registry.updateMetadata(imported.serverId, imported.metadataRevision,
            ServerMetadataPatch(friendlyName = FieldUpdate.Set("Same name")))
        val sibling = SavedServer(ServerId.random(), "Same name", Connection(
            OriginValidator().requireValid("https://default-startup.fixture/second/"), "sibling phone", "sibling-token"), sortOrder = 1)
        assertTrue(registry.insert(sibling) is RegistryMutationResult.Committed)
        val a = registry.find(imported.serverId)!!
        val b = registry.find(sibling.id)!!
        val navigation = graph.dashboardNavigation.capture()
        val intent = ServerNavigationEnvelope(a.serverId,
            NavigationTarget(NavigationTargetKind.SERVER_HOME, navigation.scopes[a.serverId]!!),
            expectedCredentialIncarnation = a.credentialIncarnationId).putOn(Intent(
                ApplicationProvider.getApplicationContext(), DashboardActivity::class.java))
        val activityController = Robolectric.buildActivity(DashboardActivity::class.java, intent).create()
        val activity = activityController.get()
        try {
            val destination = ActivityServerDestination.retain(activity, graph)
            val actor = requireNotNull(destination.repository.readContext(requireNotNull(destination.target).scope))
            val render = DashboardActivity::class.java.getDeclaredMethod("render", MainUiState::class.java)
                .apply { isAccessible = true }
            render.invoke(activity, MainUiState(configured = true, pairingRequired = true))
            assertTrue(activity.findViewById<View>(R.id.setup_settings_button).performClick())
            assertEquals(SettingsActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
            assertTrue(activity.findViewById<View>(R.id.saved_pairing_review_button).performClick())
            assertTrue(org.robolectric.shadows.ShadowDialog.getLatestDialog().isShowing)
            org.robolectric.shadows.ShadowDialog.getLatestDialog().dismiss()
            idle()
            render.invoke(activity, MainUiState(configured = true, paired = true))
            assertTrue(activity.findViewById<View>(R.id.dashboard_servers_button).performClick())
            val picker = DashboardActivity::class.java.getDeclaredField("serverPicker").apply { isAccessible = true }
                .get(activity) as ServerPickerManagement
            val mutations = ServerPickerManagement::class.java.getDeclaredField("mutations").apply { isAccessible = true }
                .get(picker) as java.util.concurrent.ExecutorService
            fun settled(condition: () -> Boolean) {
                await(condition)
                mutations.submit {}.get(3, java.util.concurrent.TimeUnit.SECONDS)
                idle()
            }
            fun rows() = ServerPickerManagement::class.java.getDeclaredField("activeRows").apply { isAccessible = true }
                .get(picker) as LinearLayout
            idle()
            // Render an unavailable capture without damaging the real fixture registry.
            val type = ServerPickerManagement::class.java
            type.getDeclaredField("captureFailed").apply { isAccessible = true }.setBoolean(picker, true)
            val epoch = type.getDeclaredField("presentationEpoch").apply { isAccessible = true }.getLong(picker)
            type.getDeclaredMethod("render", LinearLayout::class.java, Long::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                .invoke(picker, rows(), epoch, false, false)
            val retry = descendants(rows()).filterIsInstance<TextView>()
                .single { it.text.toString() == activity.getString(R.string.ms029_retry) }
            assertTrue(retry.performClick())
            assertFalse(retry.isAttachedToWindow)
            val add = descendants(rows()).filterIsInstance<TextView>()
                .single { it.text.toString() == activity.getString(R.string.ms029_add_server) }
            assertTrue(add.performClick())
            val pairing = requireNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(ServerPairingActivity::class.java.name, pairing.component?.className)
            assertEquals(navigation.revision, graph.dashboardNavigation.capture().revision)
            picker.showManageServers()
            idle()
            fun card(mount: String): ViewGroup = descendants(rows()).filterIsInstance<ViewGroup>()
                .first { it.contentDescription?.contains(mount) == true }
            fun action(resource: Int): View = descendants(card("/mount")).filterIsInstance<TextView>()
                .first { it.text.toString() == activity.getString(resource) }
            fun child() = ServerPickerManagement::class.java.getDeclaredField("activeChildDialog").apply { isAccessible = true }
                .get(picker) as AlertDialog
            assertNotEquals(card("/mount").contentDescription, card("/second").contentDescription)

            action(R.string.ms029_rename).performClick()
            idle() // Deliver the native dialog's OnShow callback that installs Save admission.
            val rename = child()
            val input = descendants(rename.window!!.decorView).filterIsInstance<EditText>().single()
            input.setText("Renamed A")
            rename.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            settled { registry.find(a.serverId)?.savedServer?.friendlyName == "Renamed A" }
            assertTrue(input.text.isNullOrEmpty())

            action(R.string.ms029_color).performClick()
            idle()
            val color = child()
            val keys = activity.resources.getStringArray(R.array.ms029_color_keys)
            val index = keys.indexOfFirst { it.isNotEmpty() }
            assertTrue(index >= 0)
            val list = color.listView
            list.performItemClick(list.adapter.getView(index, null, list), index, index.toLong())
            settled { registry.find(a.serverId)?.savedServer?.colorKey == keys[index] }

            action(R.string.ms029_pause_monitoring).performClick()
            settled { registry.find(a.serverId)?.savedServer?.monitoringEnabled == false }
            val move = action(R.string.ms029_move_down)
            assertTrue(move.isEnabled)
            move.performClick()
            settled { registry.capture().records.sortedBy { it.savedServer.sortOrder }.map { it.serverId } == listOf(b.serverId, a.serverId) }

            val up = action(R.string.ms029_move_up)
            assertTrue(up.isEnabled)
            assertTrue(up.performClick())
            settled { registry.capture().records.sortedBy { it.savedServer.sortOrder }.map { it.serverId } == listOf(a.serverId, b.serverId) }

            for (original in listOf(a, b)) {
                val current = requireNotNull(registry.find(original.serverId))
                assertSame(original.connection, current.connection)
                assertEquals(original.credentialRevision, current.credentialRevision)
                assertEquals(original.credentialIncarnationId, current.credentialIncarnationId)
            }
            assertEquals(listOf(0, 1), registry.capture().records.map { it.savedServer.sortOrder }.sorted())
            assertTrue(destination.repository.isCurrent(actor))
            assertEquals(navigation, graph.dashboardNavigation.capture())
            assertEquals("Renamed A", activity.findViewById<TextView>(R.id.dashboard_servers_button).text.toString())
        } finally { activityController.destroy() }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
    private fun idle() { shadowOf(Looper.getMainLooper()).idle() }
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!condition() && System.nanoTime() < deadline) { idle(); Thread.sleep(5) }
        idle()
        assertTrue("native management action must commit its intended metadata", condition())
    }
}
