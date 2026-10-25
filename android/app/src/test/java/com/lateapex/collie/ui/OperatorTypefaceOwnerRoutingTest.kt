package com.lateapex.collie.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.CollieApiClient
import com.lateapex.collie.network.OperatorFontRow
import com.lateapex.collie.network.OriginValidator
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class OperatorTypefaceOwnerRoutingTest {
    private class Fixture : AutoCloseable {
        val context = ApplicationProvider.getApplicationContext<CollieApplication>()
        val preferences = NativePreferences(context)
        val https = MultiEndpointHttpsFixture()
        val registry = EncryptedServerRegistryStore(context, AgentFixtureCipher(), Json, OriginValidator(),
            context.getSharedPreferences("font-owner-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        val admission = OwnerAdmissionCoordinator()
        val opened = mutableListOf<OwnedDestinationLane>()
        val factory = object : OwnedDestinationLaneFactory {
            override fun open(record: ServerRegistryRecord): OwnedDestinationLane {
                val projection = RegistryServerConnectionStore(registry, record.serverId)
                return OwnedDestinationLane(CollieRepository(CollieApiClient(https.client, Json { ignoreUnknownKeys = true }),
                    RuntimeOwnerConnectionStore(projection, projection.captureServerCommitted()), OriginValidator(),
                    ownerAdmissionCoordinator = admission), projection).also(opened::add)
            }
            override fun dispose(lane: OwnedDestinationLane): LaneCleanupResult {
                lane.repository.dispose()
                if (!lane.repository.disposalComplete) return LaneCleanupResult.Pending
                lane.connectionStore.close()
                return LaneCleanupResult.Complete
            }
        }
        init {
            context.container.operatorTypefaceRestorer.close()
            preferences.clearOperatorTypeface()
            PreferredTypeface.clearLoadedOperator()
        }
        fun insert(index: Int): ServerRegistryRecord {
            val endpoint = https.endpoints[index]
            val server = SavedServer(ServerId.random(), "same name", Connection(CollieOrigin(endpoint.baseUrl), "phone", endpoint.identity.token))
            check(registry.insert(server, UUID.randomUUID().toString()) is RegistryMutationResult.Committed)
            return registry.find(server.id)!!
        }
        override fun close() {
            preferences.clearOperatorTypeface()
            PreferredTypeface.clearLoadedOperator()
            opened.forEach { factory.dispose(it) }
            https.close()
        }
    }
    private fun witness(record: ServerRegistryRecord) = ServerConnectionWitness(record.serverId,
        record.credentialRevision, record.credentialIncarnationId, record.activeConnection)
    private fun awaitMain(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
        assertTrue(condition())
    }

    @Test fun actualSavedLanePublishesWithoutAmbientRepositoryAndUnrelatedOwnerCannotClearItsFace() {
        Fixture().use { f ->
            val a = f.insert(0); val b = f.insert(1)
            val laneA = f.factory.open(a)!!; val laneB = f.factory.open(b)!!
            val actorA = laneA.repository.readContext()!!; val actorB = laneB.repository.readContext()!!
            val row = OperatorFontRow("Original font", "original.woff2")
            assertFalse(laneB.repository.isCurrent(actorA))
            assertTrue(PreferredTypeface.publishOperator(f.context, laneA.repository, row, actorA, Typeface.SERIF))
            assertEquals(a.serverId.value, f.preferences.operatorTypefaceSelection!!.serverId)
            assertEquals(a.credentialIncarnationId, f.preferences.operatorTypefaceSelection!!.credentialIncarnation)
            assertSame(Typeface.SERIF, PreferredTypeface.current(f.context))
            laneB.repository.proxyIdentityChanged()
            PreferredTypeface.clearLoadedOperatorFor(laneB.repository)
            assertSame(Typeface.SERIF, PreferredTypeface.current(f.context))
            assertFalse(PreferredTypeface.publishOperator(f.context, laneB.repository, row, actorA, Typeface.MONOSPACE))
            assertTrue(f.registry.updateMetadata(a.serverId, null, ServerMetadataPatch(friendlyName = FieldUpdate.Set("renamed"))) is RegistryMutationResult.Committed)
            assertSame(Typeface.SERIF, PreferredTypeface.current(f.context))
            assertTrue(f.registry.replaceCredential(witness(a), Connection(a.normalizedBaseUrl, "replacement", "new-token")) is RegistryMutationResult.Committed)
            assertFalse(PreferredTypeface.publishOperator(f.context, laneA.repository, row, actorA, Typeface.MONOSPACE))
            assertNotSame(Typeface.SERIF, PreferredTypeface.current(f.context))
            assertFalse(actorB.connection === actorA.connection)
        }
    }

    @Test fun startupRestorationResolvesOnlyPersistedSavedOwnerAndCloseReleasesLaneAndListeners() {
        Fixture().use { f ->
            val a = f.insert(0); val b = f.insert(1)
            val original = f.factory.open(a)!!
            val actor = original.repository.readContext()!!
            val row = OperatorFontRow("Original font", "original.woff2")
            assertTrue(PreferredTypeface.publishOperator(f.context, original.repository, row, actor, Typeface.SERIF))
            f.factory.dispose(original)
            val legacyOther = f.factory.open(b)!!
            f.https.endpoints[0].server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest) =
                    mockwebserver3.MockResponse.Builder().body(f.https.endpoints[0].configResponse()).build()
            }
            val restorer = OperatorTypefaceRestorer(f.context, f.registry, f.factory)
            restorer.start(); restorer.start()
            awaitMain { f.https.endpoints[0].server.requestCount > 0 }
            assertEquals(0, f.https.endpoints[1].server.requestCount)
            assertSame(a.activeConnection, f.opened.last().repository.readContext()!!.connection)
            val restorationLane = f.opened.last()
            restorer.close(); restorer.close()
            assertTrue(restorationLane.repository.disposalComplete)
            val count = f.opened.size
            f.preferences.selectOperatorTypeface("Different font", "different.woff2", actor.custodyOwner.storageIdentity,
                a.serverId.value, a.credentialIncarnationId)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(count, f.opened.size)
        }
    }

    @Test fun missingSavedProvenanceDoesNotMatchAndClosedInvalidationSubscriptionDoesNotLeak() {
        Fixture().use { f ->
            val a = f.insert(0); val lane = f.factory.open(a)!!; val actor = lane.repository.readContext()!!
            val row = OperatorFontRow("Original font", "original.woff2")
            assertTrue(f.preferences.selectOperatorTypeface(row.family, row.basename, actor.custodyOwner.storageIdentity))
            assertFalse(f.preferences.operatorTypefaceSelection!!.matches(actor))
            var signals = 0
            val subscription = PreferredTypeface.observeInvalidation { signals++ }
            assertTrue(PreferredTypeface.publishOperator(f.context, lane.repository, row, actor, Typeface.SERIF))
            subscription.close()
            PreferredTypeface.clearLoadedOperator()
            assertEquals(0, signals)
        }
    }
    @Test fun persistentAccessRefusalSettlesWithoutAutomaticRestorationLoop() {
        Fixture().use { f ->
            val a = f.insert(0); val original = f.factory.open(a)!!
            val actor = original.repository.readContext()!!
            assertTrue(PreferredTypeface.publishOperator(f.context, original.repository,
                OperatorFontRow("Original font", "original.woff2"), actor, Typeface.SERIF))
            f.factory.dispose(original)
            f.https.endpoints[0].server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest) = mockwebserver3.MockResponse.Builder()
                    .code(403).body("{\"error\":\"access refused\"}").build()
            }
            val restorer = OperatorTypefaceRestorer(f.context, f.registry, f.factory)
            try {
                restorer.start()
                awaitMain { f.https.endpoints[0].server.requestCount > 0 && !restorer.restoringForTesting }
                repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
                assertTrue("startup notifications are finite; own refusal cannot schedule retries",
                    f.https.endpoints[0].server.requestCount <= 2)
                assertSame(a.activeConnection, f.registry.find(a.serverId)!!.activeConnection)
            } finally { restorer.close() }
        }
    }

    @Test fun failedStartRollsBackPreferenceAndFontSubscriptions() {
        Fixture().use { f ->
            val a = f.insert(0); val original = f.factory.open(a)!!
            val failing = object : ServerRegistryStore by f.registry {
                override fun observe(observer: (ServerRegistryCapture) -> Unit): AutoCloseable = error("observation unavailable")
            }
            val restorer = OperatorTypefaceRestorer(f.context, failing, f.factory)
            assertThrows(IllegalStateException::class.java) { restorer.start() }
            restorer.close()
            val count = f.opened.size
            val actor = original.repository.readContext()!!
            f.preferences.selectOperatorTypeface("Original font", "original.woff2", actor.custodyOwner.storageIdentity,
                a.serverId.value, a.credentialIncarnationId)
            PreferredTypeface.clearLoadedOperator()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(count, f.opened.size)
        }
    }

}
