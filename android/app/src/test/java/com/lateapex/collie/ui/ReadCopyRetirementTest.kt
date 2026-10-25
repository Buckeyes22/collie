package com.lateapex.collie.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.PaneHistoryResponse
import com.lateapex.collie.network.TranscriptEntry
import com.lateapex.collie.network.TranscriptPart
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/** Real retained Views, saved-owner lanes, registry retirement and mounted TLS API reads. */
@RunWith(RobolectricTestRunner::class)
class ReadCopyRetirementTest {
    private class Fixture : AutoCloseable {
        val https = MultiEndpointHttpsFixture()
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val owner: com.lateapex.collie.data.ServerRegistryRecord
        init {
            installControlReceiptFixtureCipher(app.container)
            app.container.serverRegistry.javaClass.getDeclaredField("cipher").apply { isAccessible = true; set(app.container.serverRegistry, AgentFixtureCipher()) }
            val factory = runtimeFactoryForFixture(app.container)
            factory.javaClass.getDeclaredField("sharedHttpClient").apply { isAccessible = true; set(factory, https.client) }
            fun insert(index: Int) = (app.container.serverRegistry.insert(SavedServer(ServerId.random(), "Equal name", Connection(
                app.container.originValidator.requireValid(https.endpoints[index].baseUrl), "phone", https.endpoints[index].identity.token)))
                as RegistryMutationResult.Committed).capture.records.last()
            owner = insert(0)
            insert(1)
            // Establish actual managed owners before opening destination-only lanes. No UI
            // retirement ACK exists yet, so joining the initial composition is safe on Main.
            app.container.serverRuntimeManager.reconcileNow()
            app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
            https.endpoints[0].server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = when {
                        request.url.encodedPath.endsWith("/changes") && request.url.queryParameter("path") != null ->
                            """{"paneId":"same-pane","workspaceLabel":"private workspace","available":true,"repo":".","path":"src/a.kt","status":"M","binary":false,"directory":false,"truncated":false,"diff":"+private diff body\n"}"""
                        request.url.encodedPath.endsWith("/changes") ->
                            """{"paneId":"same-pane","workspaceLabel":"private workspace","available":true,"root":"/repo","repos":[{"relPath":".","name":"private repo","files":[{"path":"src/a.kt","status":"M","added":1,"removed":0,"binary":false}]}],"truncated":false,"depthLimited":false,"clean":[]}"""
                        request.url.encodedPath.endsWith("/history") -> Json.encodeToString(PaneHistoryResponse.serializer(),
                            PaneHistoryResponse("same-pane", true, entries = listOf(TranscriptEntry("private-turn", "2026-01-01T00:00:00Z", "assistant",
                                listOf(TranscriptPart("text", text = "private transcript body"))))))
                        else -> "{}"
                    }
                    return MockResponse.Builder().code(200).body(body).build()
                }
            }
        }
        fun remove() {
            val current = app.container.serverRegistry.find(owner.serverId)!!
            assertTrue(app.container.serverRegistry.remove(ServerConnectionWitness(current.serverId, current.credentialRevision,
                current.credentialIncarnationId, current.activeConnection)) is RegistryMutationResult.Committed)
            val completed = java.util.concurrent.CountDownLatch(1)
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            Thread {
                try {
                    app.container.serverRuntimeManager.reconcileNow()
                    app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                } catch (error: Throwable) { failure.set(error) }
                finally { completed.countDown() }
            }.start()
            // Production reconciliation can wait for the Activity's synchronous Main wipe ACK;
            // keep pumping Main while joining that actual retirement, never bypass its callback.
            await { completed.count == 0L }
            failure.get()?.let { throw AssertionError("Original owner reconciliation failed", it) }
        }
        fun assertNoSiblingRequest() { assertNull(https.endpoints[1].takeRequest(20, TimeUnit.MILLISECONDS)) }
        override fun close() { app.container.serverRuntimeManager.close(); https.close() }
    }

    @Test fun changesNormalRerenderScrubsDetachedDiffAndStopRefusesRetainedCallbacks() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(ChangesActivity::class.java, ServerNavigationEnvelope(f.owner.serverId,
                NavigationTarget(NavigationTargetKind.CHANGES, subjectId = "same-pane"), f.owner.credentialIncarnationId)
                .putOn(ChangesActivity.intentForPane(f.app, "same-pane", Scope(), "original pane"))).create().start().resume()
            try {
                val activity = controller.get()
                await { descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text.startsWith("M  src/a.kt") } }
                descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.startsWith("M  src/a.kt") }.performClick()
                await { descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text.contains("private diff body") } }
                val old = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.contains("private diff body") }
                val model = ChangesActivity::class.java.getDeclaredField("viewModel").run { isAccessible = true; get(activity) as ChangesViewModel }
                ChangesActivity::class.java.getDeclaredMethod("render", ChangesScreenState::class.java).apply { isAccessible = true }.invoke(activity, model.state.value)
                assertEquals("A detached previous diff must lose its text", "", old.text.toString())
                val current = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.contains("private diff body") }
                val oldButton = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text == f.app.getString(com.lateapex.collie.R.string.changes_open_current_source) }
                controller.pause().stop()
                assertEquals("", current.text.toString())
                f.remove()
                oldButton.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(shadowOf(activity).nextStartedActivity)
                controller.start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text.contains("private diff body") })
                f.assertNoSiblingRequest()
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun historyNormalRerenderAndStoppedOwnerRetirementScrubRetainedTranscriptViews() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(HistoryActivity::class.java, ServerNavigationEnvelope(f.owner.serverId,
                NavigationTarget(NavigationTargetKind.HISTORY, subjectId = "same-pane"), f.owner.credentialIncarnationId)
                .putOn(HistoryActivity.intent(f.app, PaneAddress(Scope(), "same-pane"), "original pane", "codex"))).create().start().resume()
            try {
                val activity = controller.get()
                await { descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text.contains("private transcript body") } }
                val old = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.contains("private transcript body") }
                HistoryActivity::class.java.getDeclaredMethod("renderEntries").apply { isAccessible = true }.invoke(activity)
                assertEquals("A detached previous turn must lose its text", "", old.text.toString())
                val current = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.contains("private transcript body") }
                controller.pause().stop()
                f.remove()
                await { current.text.isEmpty() }
                assertEquals("", old.text.toString())
                assertTrue(activity.isFinishing)
                f.assertNoSiblingRequest()
            } finally { controller.destroy() }
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    private companion object {
        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            do { shadowOf(Looper.getMainLooper()).idle(); if (condition()) return; Thread.sleep(10) } while (System.nanoTime() < deadline)
            assertTrue("Expected production reader state did not arrive", condition())
        }
    }
}
