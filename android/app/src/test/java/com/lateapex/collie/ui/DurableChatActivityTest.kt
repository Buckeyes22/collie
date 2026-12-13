package com.lateapex.collie.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.AgentStatus
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.BridgeConfigResponse
import com.lateapex.collie.network.ChatAfter
import com.lateapex.collie.network.ChatBefore
import com.lateapex.collie.network.CollieApi
import com.lateapex.collie.network.DeviceAuthorization
import com.lateapex.collie.network.DurableAsk
import com.lateapex.collie.network.DurableAskOption
import com.lateapex.collie.network.DurableAnswerRequest
import com.lateapex.collie.network.DurableControlRequest
import com.lateapex.collie.network.DurableOutcome
import com.lateapex.collie.network.MuxConfigResponse
import com.lateapex.collie.network.PaneChatResponse
import com.lateapex.collie.network.PaneSummary
import com.lateapex.collie.network.ServerSummary
import com.lateapex.collie.network.SnapshotResponse
import com.lateapex.collie.network.UnavailableFixtureApi
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class DurableChatActivityTest {
    @Test fun savedChatPollsTheImplicitLeadAndPreservesEditsWhileSendIsPending() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val address = PaneAddress(Scope(), "pane")
        val api = ChatApi()
        LegacyActivityFixture(app).use {
            val connection = Connection(CollieOrigin("https://chat.fixture.invalid/"), "Chat fixture", "fixture-token")
            val owner = LegacyFixtureDependencies.captureOwner(app.container, connection, api)
            val target = NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = address.paneId)
            val intent = owner.envelope(target).putOn(DurableChatActivity.intent(app, address, "Chat"))
            val controller = Robolectric.buildActivity(DurableChatActivity::class.java, intent).create()
            val activity = controller.get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            fun labels() = root.descendants.filterIsInstance<TextView>()
            fun label(id: Int) = labels().first { it.text.toString() == app.getString(id) }
            fun option() = labels().first { it.text.toString() == "Allow once" }
            fun retry() = labels().singleOrNull {
                it.text.toString() == app.getString(R.string.durable_chat_retry) && it.visibility == View.VISIBLE
            }
            fun poll() = shadowOf(Looper.getMainLooper()).idleFor(2600, TimeUnit.MILLISECONDS)
            val history = label(R.string.pane_action_history)
            val send = label(R.string.durable_chat_send)
            val stop = label(R.string.durable_chat_stop)
            val composer = labels().filterIsInstance<EditText>().single()
            val steer = labels().filterIsInstance<CheckBox>().single()
            assertFalse(history.isEnabled)
            controller.start().resume()
            try {
                awaitUi("initial read-only state") { labels().any { it.text.toString() == app.getString(R.string.settings_access_read_only) } }
                assertTrue(history.isEnabled)
                composer.setText("first message")
                assertFalse(send.isEnabled)
                assertFalse(stop.isEnabled)
                assertFalse(option().isEnabled)

                api.authorized = true
                poll()
                awaitUi("authorized send enabled") { send.isEnabled }
                assertTrue(stop.isEnabled)
                assertEquals("working turn exposes the steer toggle", android.view.View.VISIBLE, steer.visibility)
                steer.performClick()
                assertTrue(steer.isChecked)
                assertTrue(option().isEnabled)
                assertTrue(send.performClick())
                awaitUi("send request received") { api.sent != null }
                assertEquals("first message", api.sent?.text)
                assertEquals("turn", api.sent?.turnId)
                assertEquals(true, api.sent?.steer)
                assertFalse(option().isEnabled)
                composer.setText("next message")
                api.accept.complete(Unit)
                awaitUi("send receipt accepted") { send.isEnabled }
                assertEquals("next message", composer.text.toString())
                assertTrue(option().isEnabled)
                assertTrue(option().performClick())
                awaitUi("timed-out answer exposes a disabled card retry") { retry()?.isEnabled == false }
                assertEquals(1, api.answerRequests.size)
                poll()
                awaitUi("fresh authorization enables card retry") { retry()?.isEnabled == true }
                assertEquals("polling cannot replay an answer", 1, api.answerRequests.size)
                assertTrue(checkNotNull(retry()).performClick())
                awaitUi("answer retry settles") { stop.isEnabled && retry() == null }
                assertEquals(2, api.answerRequests.size)
                assertEquals("ask", api.answerRequests.first().askId)
                assertEquals("once", api.answerRequests.first().optionId)
                assertEquals("answer retry reuses its exact request ID", api.answerRequests[0], api.answerRequests[1])

                assertTrue(stop.performClick())
                awaitUi("timed-out stop exposes disabled retry") { retry()?.isEnabled == false }
                assertEquals("turn", api.abortRequests.single().turnId)
                assertTrue(api.abortRequests.single().valid(send = false))
                poll()
                awaitUi("fresh authorization enables stop retry") { retry()?.isEnabled == true }
                assertEquals("polling cannot replay a stop", 1, api.abortRequests.size)
                assertTrue(checkNotNull(retry()).performClick())
                awaitUi("stop retry settles") { stop.isEnabled && retry() == null }
                assertEquals(2, api.abortRequests.size)
                assertEquals("stop retry reuses the exact intent", api.abortRequests[0], api.abortRequests[1])

                assertTrue(stop.performClick())
                awaitUi("possibly applied stop offers review") { retry()?.isEnabled == true }
                assertEquals(3, api.abortRequests.size)
                assertTrue(api.abortRequests.last().requestId != api.abortRequests.first().requestId)
                api.authorized = false
                poll()
                awaitUi("new snapshot revokes retry authority") { retry()?.isEnabled == false }
                assertFalse(option().isEnabled)
                assertFalse(send.isEnabled)
                val resolve = label(R.string.durable_chat_resolve_unknown)
                assertTrue(resolve.isEnabled && resolve.visibility == View.VISIBLE)
                assertTrue(resolve.performClick())
                val cancelled = ShadowDialog.getLatestDialog() as AlertDialog
                cancelled.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                awaitUi("cancelling resolution preserves the pending receipt") { !cancelled.isShowing && retry() != null }
                assertTrue(resolve.performClick())
                val resolution = ShadowDialog.getLatestDialog() as AlertDialog
                resolution.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                awaitUi("explicit resolution clears retry controls") { retry() == null && resolve.visibility == View.GONE }
                assertEquals("resolution cannot submit another stop", 3, api.abortRequests.size)
                assertTrue("read-only access keeps history available", history.isEnabled)
                assertTrue("History button opens the native transcript reader", history.performClick())
                assertEquals(HistoryActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
                label(R.string.navigate_back).performClick()
                assertTrue("header back finishes the chat screen", activity.isFinishing)
                controller.pause().stop()
                assertFalse(history.isEnabled)
                assertFalse(send.isEnabled)
            } finally {
                controller.destroy()
            }
        }
    }

    private fun awaitUi(description: String, check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!check() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(description, check())
    }

    private class ChatApi : CollieApi by UnavailableFixtureApi {
        @Volatile var authorized = false
        @Volatile var sent: DurableControlRequest? = null
        val answerRequests = java.util.concurrent.CopyOnWriteArrayList<DurableAnswerRequest>()
        val abortRequests = java.util.concurrent.CopyOnWriteArrayList<DurableControlRequest>()
        val accept = CompletableDeferred<Unit>()
        private val ask = DurableAsk("ask", "permission", "tool", 1, "Continue?", "item",
            listOf(DurableAskOption("once", "Allow once", "allow")))
        private val pane = PaneSummary("pane", "workspace", "Workspace", 1, "tab", "durable",
            AgentStatus.WORKING, "/", true, host = "lead", turnId = "turn", asks = listOf(ask))

        override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(
            SnapshotResponse("bridge", device = DeviceAuthorization(true, authorized = authorized),
                agents = listOf(pane), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(),
                servers = listOf(ServerSummary("lead", "Lead", true, true, "ok", lastSeenAt = 1L)), ts = 1L), 200)

        override suspend fun config(connection: Connection, scope: Scope) =
            ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse("durable")), 200)

        override suspend fun chat(connection: Connection, address: PaneAddress, limit: Int,
            after: ChatAfter?, before: ChatBefore?, etag: String?) =
            ApiResult.Success(PaneChatResponse(address.paneId, true, page = "live", gen = 1, rev = 1), 200)

        override suspend fun durableSend(connection: Connection, address: PaneAddress, request: DurableControlRequest): ApiResult<DurableOutcome> {
            sent = request
            accept.await()
            return ApiResult.Success(DurableOutcome(true, "ok"), 200)
        }

        override suspend fun durableAbort(connection: Connection, address: PaneAddress, request: DurableControlRequest): ApiResult<DurableOutcome> {
            abortRequests += request
            return when (abortRequests.size) {
                1 -> ApiResult.Failure(ApiFailure.Timeout)
                2 -> ApiResult.Success(DurableOutcome(true, "ok"), 200)
                else -> ApiResult.Success(DurableOutcome(false, "maybe-applied"), 200)
            }
        }

        override suspend fun answerAsk(connection: Connection, address: PaneAddress, request: DurableAnswerRequest): ApiResult<DurableOutcome> {
            answerRequests += request
            if (answerRequests.size == 1) return ApiResult.Failure(ApiFailure.Timeout)
            return ApiResult.Success(DurableOutcome(true, "taken"), 200)
        }
    }
}
