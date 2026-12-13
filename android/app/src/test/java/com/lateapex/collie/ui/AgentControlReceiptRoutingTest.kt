package com.lateapex.collie.ui

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class AgentControlReceiptRoutingCipher : SecretCipher {
    private val delegate = AgentFixtureCipher()
    @Volatile var failEncrypt = false
    val failedEncryptions = java.util.concurrent.atomic.AtomicInteger()
    override fun encrypt(plaintext: ByteArray): CipherEnvelope {
        if (failEncrypt) {
            failedEncryptions.incrementAndGet()
            error("Controlled predispatch persistence refusal")
        }
        return delegate.encrypt(plaintext)
    }
    override fun decrypt(envelope: CipherEnvelope) = delegate.decrypt(envelope)
}

/** One actual Ready graph; the controlled cipher and transport exist before any store/runtime. */
class AgentControlReceiptRoutingApplication : com.lateapex.collie.LegacyCompatibilityTestApplication() {
    internal val receiptCipher by lazy { AgentControlReceiptRoutingCipher() }
    override fun createContainer() = com.lateapex.collie.AppContainer(this, receiptCipher,
        okhttp3.OkHttpClient.Builder().addInterceptor {
            throw java.io.IOException("Agent receipt response fixture never opens network connections")
        }.build())
}

/** Actual Activity gestures, admission and encrypted predispatch rows, with held API replies. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = AgentControlReceiptRoutingApplication::class)
class AgentControlReceiptRoutingTest {
    private class Fixture(val scope: Scope = Scope()) : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<AgentControlReceiptRoutingApplication>()
        private val routing = LegacyActivityFixture(app)
        private val connection = Connection(CollieOrigin("https://agent-receipt.fixture/"), "phone A", "fixture-token-a")
        var writes = 0
        var viewReads = 0
        val applied = mutableListOf<AgentViewRequest>()
        val wires = mutableListOf<ByteArray>()
        val metadataReads = mutableListOf<Pair<Connection, String?>>()
        val operationScopes = mutableListOf<Scope>()
        private val responses = LinkedBlockingQueue<Pair<Any, Any>>()
        private val api = requireNotNull(CollieApi::class.java.cast(Proxy.newProxyInstance(
            CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "toString" -> "AgentControlReceiptFixtureApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "config" -> ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse("herdr", mapOf("agentMetadata" to true, "agentIdentity" to true)),
                    hostControl = HostControlResponse("herdr", mapOf("agentViews" to true)),
                    control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200)
                "paneAgentIdentity" -> ApiResult.Success(AgentIdentityResponse(true, "pane", "codex", AgentStatus.IDLE,
                    stateAuthority = AgentStateAuthority(false)), 200)
                "snapshot" -> ApiResult.Success(SnapshotResponse("connected", device = DeviceAuthorization(false, null, true),
                    agents = listOf(PaneSummary("pane", "space", "private space", 1, "tab", "codex", AgentStatus.IDLE, "/private", true,
                        host = scope.host, session = scope.session)), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
                "paneMetadata" -> {
                    val id = args!![2] as String?
                    metadataReads += (args[0] as Connection) to id
                    ApiResult.Success(MetadataRouteResponse(true, target = "pane", operation = id?.let { operation(it, "agentMetadata") }), 200)
                }
                "agentView" -> {
                    viewReads++
                    ApiResult.Success(AgentViewRouteResponse(true, authoritative = true, reconcileRequired = false), 200)
                }
                "setAgentView" -> {
                    val request = args!![1] as AgentViewRequest
                    applied.add(request)
                    ApiResult.Success(AgentViewRouteResponse(true, requestId = request.requestId,
                        source = "collie.native.fixture", receipt = true), 200)
                }
                "controlOperation" -> {
                    operationScopes += args!![1] as Scope
                    ApiResult.Success(ControlOperationResponse(true, operation(args[2] as String, "agentViews")), 200)
                }
                "writePaneMetadata" -> {
                    writes++
                    val request = args!![2] as PaneMetadataRequest
                    wires += app.container.json.encodeToString(PaneMetadataRequest.serializer(), request).encodeToByteArray()
                    responses.add(requireNotNull(args.last()) to ApiResult.Success(MetadataRouteResponse(true,
                        requestId = request.requestId, source = "collie.native.fixture", receipt = true), 200))
                    kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                }
                "clearAgentView" -> {
                    writes++
                    val requestId = args!![1] as String
                    wires += app.container.json.encodeToString(MapSerializer(String.serializer(), String.serializer()), mapOf("requestId" to requestId)).encodeToByteArray()
                    responses.add(requireNotNull(args.last()) to ApiResult.Success(AgentViewRouteResponse(true,
                        requestId = requestId, source = "collie.native.fixture", receipt = true), 200))
                    kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                }
                else -> ApiResult.Failure(ApiFailure.Network("Controlled control route unavailable"))
            }
        }))
        val originalOwner = LegacyFixtureDependencies.captureOwner(app.container, connection, api)
        val store get() = app.container.scopedControlReceiptStore
        fun metadataIntent(owner: SavedFixtureOwner = originalOwner) = owner.envelope(
            NavigationTarget(NavigationTargetKind.AGENT, scope, subjectId = "pane"))
            .putOn(AgentMetadataActivity.intent(app, PaneAddress(scope, "pane")))
        fun viewIntent(owner: SavedFixtureOwner = originalOwner) = owner.envelope(
            NavigationTarget(NavigationTargetKind.AGENT, scope, subjectId = "pane"))
            .putOn(AgentViewActivity.intent(app, PaneAddress(scope, "pane")))
        fun assertActor(activity: androidx.appcompat.app.AppCompatActivity, expected: SavedFixtureOwner = originalOwner): ScopedReadContext {
            val destination = ActivityServerDestination.retain(activity, app.container)
            val actual = activity.javaClass.getDeclaredField("requestContext").run {
                isAccessible = true; get(activity) as ScopedReadContext
            }
            assertEquals(expected.serverId, destination.serverId)
            assertEquals(expected.credentialIncarnation, destination.credentialIncarnation)
            assertEquals(expected.serverId, actual.committedServerId)
            assertEquals(expected.credentialIncarnation, actual.connectionIncarnation)
            assertTrue(destination.repository.isCurrent(actual))
            return actual
        }
        fun releaseWrite() {
            val (continuation, response) = requireNotNull(responses.poll(5, TimeUnit.SECONDS))
            continuation.javaClass.getMethod("resumeWith", Any::class.java).apply { isAccessible = true }.invoke(continuation, response)
            shadowOf(Looper.getMainLooper()).idle()
        }
        // Cold readback only. All live Activity/repository callbacks retain the original graph store.
        fun reconstructStore() = ScopedControlReceiptStore(app, app.receiptCipher, app.container.json)
        fun replaceOwner(): SavedFixtureOwner {
            val replacement = Connection(connection.origin, "phone B", "fixture-token-b")
            val result = originalOwner.replaceCredential(replacement)
            val successor = LegacyFixtureDependencies.captureCommittedSuccessor(app.container, originalOwner, result, replacement, api)
            assertEquals(originalOwner.serverId, successor.serverId)
            assertNotEquals(originalOwner.credentialIncarnation, successor.credentialIncarnation)
            return successor
        }
        override fun close() {
            app.receiptCipher.failEncrypt = false
            routing.close()
        }
        private fun operation(id: String, capability: String): ControlOperation {
            val now = System.currentTimeMillis()
            return ControlOperation(1, id, "unknown", capability, "a".repeat(64), now, now)
        }
    }

    @Test fun metadataRefreshAndSaveValidateAndSubmitTheEditedValues() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(AgentMetadataActivity::class.java, f.metadataIntent()).create().start().resume()
            try {
                val activity = controller.get()
                f.assertActor(activity)
                val before = f.metadataReads.size
                assertTrue(button(activity, R.string.agent_metadata_refresh).performClick())
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(f.metadataReads.size > before)
                val fields = descendants(activity.window.decorView).filterIsInstance<android.widget.EditText>().toList()
                assertEquals(5, fields.size)
                listOf(" Review ", "Builder", "status", "ready", "0").forEachIndexed { i, text -> fields[i].setText(text) }
                assertTrue(button(activity, R.string.agent_metadata_save).performClick())
                assertEquals(0, f.writes)
                assertTrue(descendants(activity.window.decorView).filterIsInstance<TextView>().any {
                    it.text.toString() == activity.getString(R.string.agent_metadata_invalid)
                })
                fields.last().setText("90")
                assertTrue(button(activity, R.string.agent_metadata_save).performClick())
                assertEquals(1, f.writes)
                val sent = f.app.container.json.decodeFromString(PaneMetadataRequest.serializer(), f.wires.single().decodeToString())
                assertEquals("Review", sent.title)
                assertEquals("Builder", sent.displayAgent)
                assertEquals("codex", sent.agent)
                assertEquals(mapOf("status" to "ready"), sent.tokens)
                assertEquals(90_000L, sent.ttlMs)
                f.releaseWrite()
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun viewPreviewIsLocalAndOnlyAnExplicitApplyPostsTheReviewedFilter() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(AgentViewActivity::class.java, f.viewIntent()).create().start().resume()
            try {
                val activity = controller.get()
                f.assertActor(activity)
                val before = f.viewReads
                assertTrue(button(activity, R.string.agent_view_refresh).performClick())
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(f.viewReads > before)
                val fields = descendants(activity.window.decorView).filterIsInstance<android.widget.EditText>().toList()
                assertEquals(3, fields.size)
                fields[0].setText("invalid")
                assertTrue(button(activity, R.string.agent_view_preview_local).performClick())
                assertTrue(descendants(activity.window.decorView).filterIsInstance<TextView>().any {
                    it.text.toString() == activity.getString(R.string.agent_view_invalid)
                })
                val filter = """{"op":"eq","field":"agent","value":"codex"}"""
                fields[0].setText(filter)
                fields[1].setText("[]")
                fields[2].setText(" Local review ")
                assertTrue(button(activity, R.string.agent_view_preview_local).performClick())
                assertTrue(descendants(activity.window.decorView).filterIsInstance<TextView>().any {
                    it.text.toString() == activity.getString(R.string.agent_view_local_count, 1, 0)
                })
                assertTrue(f.applied.isEmpty())
                assertTrue(button(activity, R.string.agent_view_apply_terminal).performClick())
                val sent = f.applied.single()
                assertEquals(filter, sent.filter.toString())
                assertEquals("Local review", sent.label)
                assertTrue(sent.sort.isEmpty())
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun metadataHeldClearKeepsExactUnknownAfterStopAndStoreReconstructionWithoutSavedState() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(AgentMetadataActivity::class.java, f.metadataIntent())
                .create().start().resume()
            val actor = f.assertActor(controller.get())
            val owner = ScopedControlReceiptOwner.from(actor, ScopedControlReceiptStore.PANE_METADATA)!!
            button(controller.get(), R.string.agent_metadata_clear).performClick()
            assertEquals(1, f.writes)
            val row = (f.store.pending(owner) as ScopedControlReceiptRead.Available).rows.single()
            assertEquals(ScopedControlReceiptStore.bodySha256(f.wires.single()), row.bodySha256)
            assertEquals(f.originalOwner.serverId, row.owner.route!!.serverId)
            assertEquals(f.originalOwner.credentialIncarnation, row.owner.incarnation)
            controller.pause().stop().destroy() // Deliberately no onSaveInstanceState.
            val reconstructed = f.reconstructStore()
            assertEquals("unknown", (reconstructed.pending(owner) as ScopedControlReceiptRead.Available).rows.single().state)
            val next = Robolectric.buildActivity(AgentMetadataActivity::class.java, f.metadataIntent())
                .create().start().resume()
            try {
                f.releaseWrite()
                button(next.get(), R.string.agent_metadata_clear).performClick()
                assertEquals(1, f.writes)
                assertEquals(row.requestId, (f.store.pending(owner) as ScopedControlReceiptRead.Available).rows.single().requestId)
                assertEquals(row.requestId, (f.reconstructStore().pending(owner) as ScopedControlReceiptRead.Available).rows.single().requestId)
                assertTrue(f.metadataReads.any { it.second == row.requestId })
            } finally { next.pause().stop().destroy() }
        }
    }

    @Test fun viewHeldClearRemainsUnknownDespiteAuthoritativeUncorrelatedReadAndUsesOriginalHostOnlyReceiptScope() {
        Fixture(Scope(session = "original-session")).use { f ->
            val controller = Robolectric.buildActivity(AgentViewActivity::class.java, f.viewIntent())
                .create().start().resume()
            val owner = ScopedControlReceiptOwner.from(f.assertActor(controller.get()), ScopedControlReceiptStore.AGENT_VIEW)!!
            button(controller.get(), R.string.agent_view_clear_terminal).performClick()
            assertEquals(1, f.writes)
            val row = (f.store.pending(owner) as ScopedControlReceiptRead.Available).rows.single()
            assertEquals("original-session", row.owner.session)
            assertEquals(ScopedControlReceiptStore.bodySha256(f.wires.single()), row.bodySha256)
            controller.pause().stop().start().resume()
            try {
                f.releaseWrite()
                assertTrue(f.operationScopes.isNotEmpty())
                assertTrue(f.operationScopes.all { it == Scope() })
                button(controller.get(), R.string.agent_view_clear_terminal).performClick()
                assertEquals(1, f.writes)
                assertEquals("unknown", (f.store.pending(owner) as ScopedControlReceiptRead.Available).rows.single().state)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun predispatchStorageFailureBlocksActualMetadataWrite() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(AgentMetadataActivity::class.java, f.metadataIntent())
                .create().start().resume()
            try {
                f.assertActor(controller.get())
                val originalStore = f.store
                val clear = button(controller.get(), R.string.agent_metadata_clear)
                val failuresBefore = f.app.receiptCipher.failedEncryptions.get()
                f.app.receiptCipher.failEncrypt = true
                clear.performClick()
                assertEquals(failuresBefore + 1, f.app.receiptCipher.failedEncryptions.get())
                assertSame(originalStore, f.store)
                assertEquals(0, f.writes)
                assertTrue(f.wires.isEmpty())
            } finally { f.app.receiptCipher.failEncrypt = false; controller.pause().stop().destroy() }
        }
    }

    @Test fun restoredMetadataPendingBundleCannotReadOriginalRequestUsingReplacementOwner() {
        Fixture().use { f ->
            val originalIntent = f.metadataIntent()
            val controller = Robolectric.buildActivity(AgentMetadataActivity::class.java, originalIntent)
                .create().start().resume()
            val originalActor = f.assertActor(controller.get())
            val originalReceiptOwner = requireNotNull(ScopedControlReceiptOwner.from(originalActor, ScopedControlReceiptStore.PANE_METADATA))
            button(controller.get(), R.string.agent_metadata_clear).performClick()
            assertEquals(1, f.writes)
            val originalReceipt = (f.store.pending(originalReceiptOwner) as ScopedControlReceiptRead.Available).rows.single()
            val saved = Bundle()
            controller.saveInstanceState(saved).pause().stop().destroy()
            val successor = f.replaceOwner()
            val before = f.metadataReads.size
            val other = Robolectric.buildActivity(AgentMetadataActivity::class.java, android.content.Intent(originalIntent))
                .create(saved).start().resume()
            try {
                assertEquals(before, f.metadataReads.size)
                assertFalse(descendants(other.get().window.decorView).filterIsInstance<TextView>().any { it.text.toString() == f.app.getString(R.string.agent_metadata_clear) })
                assertEquals(1, f.writes)
                f.releaseWrite()
                assertEquals(before, f.metadataReads.size)
                assertEquals(1, f.writes)
                val retained = (f.store.pending(originalReceiptOwner) as ScopedControlReceiptRead.Available).rows.single()
                assertEquals(originalReceipt.requestId, retained.requestId)
                assertEquals(originalReceipt.bodySha256, retained.bodySha256)
                assertEquals("unknown", retained.state)
                val fresh = Robolectric.buildActivity(AgentMetadataActivity::class.java, f.metadataIntent(successor))
                    .create().start().resume()
                try {
                    val current = f.assertActor(fresh.get(), successor)
                    val currentOwner = requireNotNull(ScopedControlReceiptOwner.from(current, ScopedControlReceiptStore.PANE_METADATA))
                    assertTrue((f.store.pending(currentOwner) as ScopedControlReceiptRead.Available).rows.isEmpty())
                    button(fresh.get(), R.string.agent_metadata_clear).performClick()
                    assertEquals("Only B's explicit new gesture creates the second effect", 2, f.writes)
                    val newRow = (f.store.pending(currentOwner) as ScopedControlReceiptRead.Available).rows.single()
                    assertNotEquals(originalReceipt.requestId, newRow.requestId)
                    assertEquals(successor.credentialIncarnation, newRow.owner.incarnation)
                    assertEquals(successor.serverId, newRow.owner.route!!.serverId)
                    assertNotEquals(f.wires[0].decodeToString(), f.wires[1].decodeToString())
                    assertEquals(ScopedControlReceiptStore.bodySha256(f.wires[1]), newRow.bodySha256)
                    f.releaseWrite()
                } finally { fresh.pause().stop().destroy() }
            } finally { other.pause().stop().destroy() }
        }
    }

    @Test fun oldQueuedClearButtonsCannotBorrowResumedEpochInEitherActualScreen() {
        Fixture().use { f ->
            val metadata = Robolectric.buildActivity(AgentMetadataActivity::class.java, f.metadataIntent())
                .create().start().resume()
            f.assertActor(metadata.get())
            val old = button(metadata.get(), R.string.agent_metadata_clear)
            old.post { old.performClick() }
            metadata.pause().stop().start().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, f.writes)
            metadata.pause().stop().destroy()
            val view = Robolectric.buildActivity(AgentViewActivity::class.java, f.viewIntent())
                .create().start().resume()
            try {
                f.assertActor(view.get())
                val oldClear = button(view.get(), R.string.agent_view_clear_terminal)
                oldClear.post { oldClear.performClick() }
                view.pause().stop().start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, f.writes)
            } finally { view.pause().stop().destroy() }
        }
    }

    private fun actor(activity: Any) = activity.javaClass.getDeclaredField("requestContext").run { isAccessible = true; get(activity) as ScopedReadContext }
    private fun button(activity: android.app.Activity, label: Int): TextView {
        shadowOf(Looper.getMainLooper()).idle()
        return descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.toString() == activity.getString(label) }
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
