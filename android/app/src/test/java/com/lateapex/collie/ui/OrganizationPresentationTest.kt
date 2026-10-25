package com.lateapex.collie.ui

import android.os.Looper
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Actual Activities and repository admission; held planners are completed after stop/resume. */
@RunWith(RobolectricTestRunner::class)
class OrganizationPresentationTest {
    private class Fixture : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val connection = Connection(CollieOrigin("https://organize-presentation.fixture/"), "phone", "fixture-token")
        val workspace = WorkspaceSummary("space-a", 1, "private workspace", true, "tab-a", 1, 1)
        val state = SnapshotResponse("connected", device = DeviceAuthorization(false, null, true), agents = emptyList(), shellPanes = emptyList(),
            workspaces = listOf(workspace, WorkspaceSummary("space-b", 2, "private destination", false, "tab-b", 1, 1)),
            tabs = listOf(TabSummary("tab-a", "space-a", 1, "private tab", true, 0)), ts = 1)
        private val incarnation = UUID.randomUUID().toString()
        private val store = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(this@Fixture.connection)
            override fun captureCommitted() = CommittedConnectionSnapshot(1, incarnation, connection.value)
            override fun save(connection: Connection) { error("No pairing") }
            override fun clear() { connection.value = null }
        }
        var holdPlans = false
        var holdApply = false
        var holdNextSnapshot = false
        var plans = 0
        var applies = 0
        private val planReplies = LinkedBlockingQueue<Pair<Any, OrganizationAction>>()
        private val applyReplies = LinkedBlockingQueue<Pair<Any, Pair<String, OrganizationAction>>>()
        private val snapshotReplies = LinkedBlockingQueue<Any>()
        private val api = requireNotNull(CollieApi::class.java.cast(Proxy.newProxyInstance(
            CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "toString" -> "OrganizationPresentationFixtureApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "snapshot" -> if (holdNextSnapshot) {
                    holdNextSnapshot = false; snapshotReplies.add(requireNotNull(args?.last()))
                    kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                } else ApiResult.Success(state, 200)
                "config" -> ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse("herdr", mapOf(
                    "workspaceRename" to true, "workspaceClose" to true, "workspaceFocus" to true,
                    "workspaceMoveBlock" to true, "paneLayout" to true, "paneMove" to true, "tabTransfer" to true,
                )), control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200)
                "planOrganization" -> {
                    plans++
                    val action = args!![2] as OrganizationAction
                    if (holdPlans) {
                        planReplies.add(requireNotNull(args.last()) to action)
                        kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                    } else plan(action)
                }
                "applyOrganization" -> {
                    applies++
                    val id = args!![2] as String
                    val action = args[4] as OrganizationAction
                    if (holdApply) {
                        applyReplies.add(requireNotNull(args.last()) to (id to action))
                        kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                    } else operation(id, action)
                }
                else -> ApiResult.Failure(ApiFailure.Network("Controlled organization read unavailable"))
            }
        }))
        private val responseFixture = CollieRepository(api, store, OriginValidator())
        private val legacy = LegacyActivityFixture(app)
        val owner = legacy.installRepository(responseFixture)
        init {
            responseFixture.dispose()
        }
        fun organizeIntent(scope: Scope) = owner.envelope(NavigationTarget(NavigationTargetKind.ORGANIZE, scope))
            .putOn(OrganizeSpacesActivity.intent(app, scope))
        fun repository(activity: OrganizeSpacesActivity): CollieRepository {
            val destination = ActivityServerDestination.retain(activity, app.container)
            check(destination.serverId == owner.serverId && destination.credentialIncarnation == owner.credentialIncarnation) {
                "OrganizeSpacesActivity did not retain the exact presentation fixture owner"
            }
            return destination.repository
        }
        fun replyPlan() { val (continuation, action) = requireNotNull(planReplies.poll(5, TimeUnit.SECONDS)); reply(continuation, plan(action)) }
        fun replyApply() { val (continuation, request) = requireNotNull(applyReplies.poll(5, TimeUnit.SECONDS)); reply(continuation, operation(request.first, request.second)) }
        fun replySnapshot() = reply(requireNotNull(snapshotReplies.poll(5, TimeUnit.SECONDS)), ApiResult.Success(state, 200))
        private fun reply(continuation: Any, response: Any) {
            continuation.javaClass.getMethod("resumeWith", Any::class.java).apply { isAccessible = true }.invoke(continuation, response)
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun retire(activity: OrganizeSpacesActivity) { repository(activity).selectScope(Scope(host = "other-host")); shadowOf(Looper.getMainLooper()).idle() }
        override fun close() { legacy.close() }
        private fun plan(action: OrganizationAction): ApiResult<OrganizationPlanResponse> {
            val effects = if (action is OrganizationAction.CloseWorkspace) buildJsonObject {
                put("kind", "close"); put("workspaceIds", buildJsonArray { add(action.workspaceId) })
                put("workspaceLabels", buildJsonArray { add("private workspace") }); put("panes", JsonArray(emptyList()))
                put("groupPreviewIds", buildJsonArray { add(action.workspaceId) }); put("groupCloseRequired", false); put("deletesCheckouts", false)
            } else JsonObject(emptyMap())
            val expectedAction = buildJsonObject {
                put("kind", action.kind)
                when (action) {
                    is OrganizationAction.CloseWorkspace -> { put("workspaceId", action.workspaceId); put("closeGroup", action.closeGroup) }
                    is OrganizationAction.FocusWorkspace -> put("workspaceId", action.workspaceId)
                    else -> error("Unexpected organization fixture action")
                }
            }
            return ApiResult.Success(OrganizationPlanResponse(true, "plan-1", System.currentTimeMillis() + 30_000,
                expectedAction, effects), 200)
        }
        private fun operation(id: String, action: OrganizationAction): ApiResult<OrganizationOperationResponse> {
            val now = System.currentTimeMillis()
            return ApiResult.Success(OrganizationOperationResponse(true, operation = ControlOperation(1, id, "succeeded", action.capability, "a".repeat(64), now, now)), 200)
        }
    }

    @Test fun organizeHeldClosePlanCannotOpenReviewAfterStopAndResume() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, f.organizeIntent(Scope())).create().start().resume()
            try {
                f.holdPlans = true
                call(controller.get(), "planCloseWorkspace", WorkspaceSummary::class.java, f.workspace)
                assertEquals(1, f.plans)
                controller.pause().stop().start().resume()
                f.replyPlan()
                assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
                assertEquals(0, f.applies)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun organizeCopiedRenameAndDetachedRowsAreScrubbedOnStopAndOriginalRetirement() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, f.organizeIntent(Scope())).create().start().resume()
            try {
                val activity = controller.get()
                val row = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.contains("private workspace") }
                descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.toString() == activity.getString(R.string.organization_rename) }.performClick()
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                val editor = descendants(dialog.window!!.decorView).filterIsInstance<EditText>().single()
                val positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                assertEquals("private workspace", editor.text.toString())
                controller.pause().stop()
                assertFalse(dialog.isShowing); assertEquals("", editor.text.toString()); assertEquals("", row.text.toString())
                controller.start().resume()
                positive.performClick(); shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, f.plans)
                val replacementRow = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.contains("private workspace") }
                f.retire(activity)
                assertEquals("", replacementRow.text.toString())
                assertFalse(descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text.contains("private workspace") })
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun stoppedDispatchedOrganizationKeepsUnknownAndNeverReplaysHeldSuccess() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, f.organizeIntent(Scope())).create().start().resume()
            try {
                f.holdApply = true
                call(controller.get(), "runAction", OrganizationAction::class.java, OrganizationAction.FocusWorkspace("space-a"))
                assertEquals(1, f.applies)
                controller.pause().stop().start().resume()
                f.replyApply()
                assertNotNull(field(controller.get(), "uncertainRequestId"))
                assertEquals(1, f.applies)
                assertTrue(descendants(controller.get().window.decorView).filterIsInstance<TextView>().any {
                    it.text.toString() == controller.get().getString(R.string.organization_check_outcome)
                })
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun transferHeldWorkspacePickerCannotPublishReviewAfterStopAndResume() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(TabTransferActivity::class.java,
                f.owner.envelope(NavigationTarget(NavigationTargetKind.TAB, Scope(), workspaceId = "space-a", tabId = "tab-a"))
                    .putOn(TabTransferActivity.intent(f.app, Scope(), "tab-a", "space-a"))).create().start().resume()
            try {
                f.holdNextSnapshot = true
                TabTransferActivity::class.java.getDeclaredMethod("chooseWorkspace").apply { isAccessible = true }.invoke(controller.get())
                controller.pause().stop().start().resume()
                f.replySnapshot()
                assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
                assertNull(field(controller.get(), "parent"))
                assertEquals(0, f.applies)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun restoredUnknownReceiptCannotBorrowAnotherSavedIdOrScopeWithTheSameCredentialWitness() {
        Fixture().use { f ->
            val original = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, f.organizeIntent(Scope())).create().start().resume()
            val saved = Bundle()
            f.holdApply = true
            call(original.get(), "runAction", OrganizationAction::class.java, OrganizationAction.FocusWorkspace("space-a"))
            assertEquals(1, f.applies)
            original.saveInstanceState(saved)
            assertNotNull(saved.getString("organization_uncertain_request"))
            original.pause().stop().destroy()
            f.replyApply()
            for ((key, value) in listOf("organization_uncertain_server" to ServerId.random().value,
                "organization_uncertain_host" to "different-host")) {
                val tampered = Bundle(saved).apply { putString(key, value) }
                val restored = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, f.organizeIntent(Scope()))
                    .create(tampered).start().resume()
                try {
                    assertNull(field(restored.get(), "uncertainRequestId"))
                    assertFalse(descendants(restored.get().window.decorView).filterIsInstance<TextView>().any {
                        it.text.toString() == restored.get().getString(R.string.organization_check_outcome)
                    })
                    assertEquals(1, f.applies)
                } finally { restored.pause().stop().destroy() }
            }
        }
    }

    private fun call(target: Any, name: String, type: Class<*>, argument: Any) = target.javaClass.getDeclaredMethod(name, type).run {
        isAccessible = true; invoke(target, argument)
    }
    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).run { isAccessible = true; get(target) }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
