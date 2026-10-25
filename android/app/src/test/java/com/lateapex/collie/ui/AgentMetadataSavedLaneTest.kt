package com.lateapex.collie.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.*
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Fresh production registry destination lane: no injected repository or seeded authorization. */
@RunWith(RobolectricTestRunner::class)
class AgentMetadataSavedLaneTest {
    private class Fixture(val authorized: Boolean) : AutoCloseable {
        val https = MultiEndpointHttpsFixture()
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val posts = AtomicInteger()
        val snapshots = AtomicInteger()
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        @Volatile var metadataSupported = true
        val owner: ServerRegistryRecord
        init {
            installControlReceiptFixtureCipher(app.container)
            val cipher = AgentFixtureCipher()
            listOf(app.container.serverRegistry, app.container.agentAutomationCustody, app.container.proxyIdentityStore,
                app.container.machineRuleAttemptStore, app.container.launchIntentStore).forEach { target ->
                target.javaClass.getDeclaredField("cipher").apply { isAccessible = true; set(target, cipher) }
            }
            val factory = runtimeFactoryForFixture(app.container)
            factory.javaClass.getDeclaredField("sharedHttpClient").apply { isAccessible = true; set(factory, https.client) }
            val endpoint = https.endpoints[0]
            endpoint.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    val body = when {
                        request.url.encodedPath.endsWith("/config") -> Json.encodeToString(BridgeConfigResponse.serializer(),
                            BridgeConfigResponse(mux = MuxConfigResponse("herdr", mapOf("agentMetadata" to metadataSupported, "agentIdentity" to true))))
                        request.url.encodedPath.endsWith("/snapshot") -> {
                            snapshots.incrementAndGet()
                            Json.encodeToString(SnapshotResponse.serializer(), SnapshotResponse("connected",
                                device = DeviceAuthorization(true, "phone", authorized), agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1))
                        }
                        request.url.encodedPath.endsWith("/agent") -> Json.encodeToString(AgentIdentityResponse.serializer(),
                            AgentIdentityResponse(true, "pane", "codex", AgentStatus.IDLE, stateAuthority = AgentStateAuthority(false)))
                        request.url.encodedPath.endsWith("/metadata") && request.method == "POST" -> {
                            posts.incrementAndGet()
                            val sent = Json.decodeFromString(PaneMetadataRequest.serializer(), requireNotNull(request.body).utf8())
                            Json.encodeToString(MetadataRouteResponse.serializer(), MetadataRouteResponse(true,
                                requestId = sent.requestId, source = "collie.native.fixture", receipt = true))
                        }
                        request.url.encodedPath.endsWith("/metadata") -> Json.encodeToString(MetadataRouteResponse.serializer(), MetadataRouteResponse(true, target = "pane"))
                        else -> "{}"
                    }
                    return MockResponse.Builder().code(200).body(body).build()
                }
            }
            val server = SavedServer(ServerId.random(), "Original server", Connection(app.container.originValidator.requireValid(endpoint.baseUrl), "phone", endpoint.identity.token))
            owner = (app.container.serverRegistry.insert(server) as RegistryMutationResult.Committed).capture.find(server.id)!!
        }
        fun open() = Robolectric.buildActivity(AgentMetadataActivity::class.java, ServerNavigationEnvelope(owner.serverId,
            NavigationTarget(NavigationTargetKind.AGENT, subjectId = "pane"), owner.credentialIncarnationId)
            .putOn(AgentMetadataActivity.intent(app, PaneAddress(Scope(), "pane")))).create().start().resume()
        override fun close() { app.container.serverRuntimeManager.close(); https.close() }
    }

    @Test fun freshSavedLaneObtainsItsOwnSnapshotGrantBeforeActualMetadataPost() {
        Fixture(true).use { f ->
            val controller = f.open()
            try {
                val activity = controller.get()
                await { activity.javaClass.getDeclaredField("freshReadReady").run { isAccessible = true; getBoolean(activity) } }
                assertTrue(f.snapshots.get() > 0)
                val destination = ActivityServerDestination.retain(activity, f.app.container)
                assertEquals(f.owner.serverId, destination.repository.readContext()!!.committedServerId)
                button(activity).performClick()
                await { f.posts.get() == 1 }
                assertTrue(f.requests.filter { it.method == "POST" }.all {
                    it.url.encodedPath.startsWith(f.https.endpoints[0].identity.mount) &&
                        it.headers["Authorization"] == "Bearer ${f.https.endpoints[0].identity.token}"
                })
                assertNull(f.https.endpoints[1].takeRequest(20, TimeUnit.MILLISECONDS))
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun actualReadOnlySnapshotNeverReservesOrPosts() = assertNoReservation(authorized = false)
    @Test fun laterUnsupportedNegotiationNeverReservesOrPosts() = assertNoReservation(authorized = true)

    private fun assertNoReservation(authorized: Boolean) {
        Fixture(authorized).use { f ->
            val controller = f.open()
            try {
                val activity = controller.get()
                await { descendants(activity.window.decorView).filterIsInstance<TextView>().any {
                    it.text.toString() == f.app.getString(R.string.agent_metadata_loaded, 0)
                } }
                if (authorized) {
                    await { activity.javaClass.getDeclaredField("freshReadReady").run { isAccessible = true; getBoolean(activity) } }
                    f.metadataSupported = false
                }
                val configsBefore = f.requests.count { it.url.encodedPath.endsWith("/config") }
                button(activity).performClick()
                if (authorized) await { f.requests.count { it.url.encodedPath.endsWith("/config") } > configsBefore &&
                    descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text.toString() == f.app.getString(R.string.agent_metadata_unsupported) }
                }
                shadowOf(Looper.getMainLooper()).idle()
                val actor = activity.javaClass.getDeclaredField("requestContext").run { isAccessible = true; get(activity) as ScopedReadContext }
                val owner = requireNotNull(ScopedControlReceiptOwner.from(actor, ScopedControlReceiptStore.PANE_METADATA))
                assertEquals(0, f.posts.get())
                assertTrue((f.app.container.scopedControlReceiptStore.pending(owner) as ScopedControlReceiptRead.Available).rows.isEmpty())
                assertNull(f.https.endpoints[1].takeRequest(20, TimeUnit.MILLISECONDS))
            } finally { controller.pause().stop().destroy() }
        }
    }

    private fun button(activity: android.app.Activity) = descendants(activity.window.decorView).filterIsInstance<TextView>()
        .first { it.text.toString() == activity.getString(R.string.agent_metadata_clear) }
    private fun descendants(view: View): Sequence<View> = sequence { yield(view); if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i))) }
    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!predicate() && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue("Actual saved-lane request/publication did not complete", predicate())
    }
}
