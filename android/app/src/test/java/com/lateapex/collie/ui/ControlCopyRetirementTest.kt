package com.lateapex.collie.ui

import android.app.Activity
import android.os.Looper
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.lang.reflect.Proxy
import java.util.UUID

/** Real control screens and journal; no service or Android hardware key is used. */
@RunWith(RobolectricTestRunner::class)
class ControlCopyRetirementTest {
    private class Fixture : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val connection = Connection(CollieOrigin("https://control-copy.fixture/mount/"), "phone", "fixture-token")
        val incarnation = UUID.randomUUID().toString()
        val store = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(this@Fixture.connection)
            override fun captureCommitted() = CommittedConnectionSnapshot(1, incarnation, connection.value)
            override fun save(connection: Connection) { error("No pairing in this fixture") }
            override fun clear() { connection.value = null }
        }
        private val api = CollieApi::class.java.cast(Proxy.newProxyInstance(CollieApi::class.java.classLoader,
            arrayOf(CollieApi::class.java)) { proxy, method, args ->
            when (method.name) {
                "toString" -> "ControlCopyFixtureApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "config" -> ApiResult.Success(BridgeConfigResponse(), 200)
                else -> ApiResult.Failure(ApiFailure.Network("Controlled read unavailable"))
            }
        })
        private val responseRepository = CollieRepository(api, store, OriginValidator())
        private val legacy = LegacyActivityFixture(app).apply { installRepository(responseRepository) }
        fun owned(intent: android.content.Intent, target: NavigationTarget) = legacy.owner.envelope(target).putOn(intent)
        fun retire() {
            val replacement = Connection(connection.origin, connection.label, "replacement-control-copy-token")
            val result = legacy.owner.replaceCredential(replacement)
            assertTrue(result.mutation is RegistryMutationResult.Committed)
            LegacyFixtureDependencies.captureCommittedSuccessor(app.container, legacy.owner, result, replacement)
            shadowOf(Looper.getMainLooper()).idle()
        }
        override fun close() { responseRepository.dispose(); legacy.close(); app.container.serverRuntimeManager.close() }

    }

    @Test fun portableImportDialogWipesOnRetirementAndOldPositiveCannotReopenReview() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(LayoutRecipesActivity::class.java,
                f.owned(android.content.Intent(f.app, LayoutRecipesActivity::class.java).putExtra(LayoutRecipesActivity.EXTRA_PANE_ID, "pane"), NavigationTarget(NavigationTargetKind.LAYOUT, subjectId = "pane")))
                .create().start().resume()
            try {
                val activity = controller.get()
                LayoutRecipesActivity::class.java.getDeclaredMethod("importDialog").apply { isAccessible = true }.invoke(activity)
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                val editor = descendants(dialog.window!!.decorView).filterIsInstance<EditText>().single()
                editor.setText("private portable layout command")
                val positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                f.retire()
                assertFalse(dialog.isShowing)
                assertEquals("", editor.text.toString())
                positive.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(dialog.isShowing)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun retiredPortableActorCannotReserveNewJournalCustody() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(LayoutRecipesActivity::class.java,
                f.owned(android.content.Intent(f.app, LayoutRecipesActivity::class.java).putExtra(LayoutRecipesActivity.EXTRA_PANE_ID, "pane"), NavigationTarget(NavigationTargetKind.LAYOUT, subjectId = "pane")))
                .create().start().resume()
            try {
                val activity = controller.get()
                val actor = LayoutRecipesActivity::class.java.getDeclaredField("actor").run {
                    isAccessible = true; get(activity) as ScopedReadContext
                }
                val owner = PaneLayoutIntentOwner.from(actor, "pane", actor.savedServerCustodyRoute())
                val intent = PaneLayoutIntent(owner, actor.key.connectionGeneration, actor.key.leadEpoch,
                    UUID.randomUUID().toString(), "plan-token", "{}", "tab", "workspace")
                f.retire()
                val result = LayoutRecipesActivity::class.java.getDeclaredMethod("reserve", ScopedReadContext::class.java, PaneLayoutIntent::class.java)
                    .apply { isAccessible = true }.invoke(activity, actor, intent)
                assertEquals(PaneLayoutReservation.Unavailable, result)
                assertNull(f.app.container.paneLayoutIntentStore.unresolved(owner))
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun stoppedTransferReviewWipesCopiedWorkspaceAndDisarmsOldPositive() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(TabTransferActivity::class.java,
                f.owned(TabTransferActivity.intent(f.app, Scope(), "tab", "workspace"), NavigationTarget(NavigationTargetKind.TAB, workspaceId = "workspace", tabId = "tab"))).create().start().resume()
            try {
                val activity = controller.get()
                shadowOf(Looper.getMainLooper()).idle()
                TabTransferActivity::class.java.getDeclaredMethod("promptNewWorkspace").apply { isAccessible = true }.invoke(activity)
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                assertTrue(dialog.isShowing)
                val editor = descendants(dialog.window!!.decorView).filterIsInstance<EditText>().single()
                editor.setText("private original workspace name")
                val positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                controller.pause().stop()
                assertFalse(dialog.isShowing)
                assertEquals("", editor.text.toString())
                positive.performClick()
                assertFalse(positive.hasOnClickListeners())
            } finally { controller.destroy() }
        }
    }

    @Test fun metadataAndAgentViewCopiesAreClearedWhenTheirOriginalActorRetires() {
        Fixture().use { f ->
            val metadata = Robolectric.buildActivity(AgentMetadataActivity::class.java,
                f.owned(AgentMetadataActivity.intent(f.app, PaneAddress(Scope(), "pane")), NavigationTarget(NavigationTargetKind.AGENT, subjectId = "pane"))).create().start().resume()
            val view = Robolectric.buildActivity(AgentViewActivity::class.java,
                f.owned(AgentViewActivity.intent(f.app, PaneAddress(Scope(), "pane")), NavigationTarget(NavigationTargetKind.AGENT, subjectId = "pane"))).create().start().resume()
            try {
                val metadataInputs = descendants(metadata.get().window.decorView).filterIsInstance<EditText>()
                val viewInputs = descendants(view.get().window.decorView).filterIsInstance<EditText>()
                assertTrue("Actual metadata form must have private input copies", metadataInputs.isNotEmpty())
                assertTrue("Actual agent-view form must have private input copies", viewInputs.isNotEmpty())
                val inputs = metadataInputs + viewInputs
                inputs.forEach { it.setText("private original owner input") }
                f.retire()
                assertTrue(inputs.all { it.text.isEmpty() })
                val preview = AgentViewActivity::class.java.getDeclaredMethod("previewLocally").apply { isAccessible = true }
                preview.invoke(view.get())
                val cached = AgentViewActivity::class.java.getDeclaredField("paneRows").run { isAccessible = true; get(view.get()) as List<*> }
                assertTrue(cached.isEmpty())
            } finally { metadata.pause().stop().destroy(); view.pause().stop().destroy() }
        }
    }

    private fun descendants(root: android.view.View): List<android.view.View> = buildList {
        add(root)
        if (root is android.view.ViewGroup) for (i in 0 until root.childCount) addAll(descendants(root.getChildAt(i)))
    }
}
