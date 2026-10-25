package com.lateapex.collie.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** JVM AES-GCM validates authenticated envelope custody; it is not Android Keystore evidence. */
internal class AgentFixtureCipher : SecretCipher {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val aad = "owned-agent-custody-fixture-v1".toByteArray()
    override fun encrypt(plaintext: ByteArray): CipherEnvelope = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key); updateAAD(aad); CipherEnvelope(iv, doFinal(plaintext))
    }
    override fun decrypt(envelope: CipherEnvelope): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv)); updateAAD(aad); doFinal(envelope.ciphertext)
    }
}
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class)
class AgentAutomationCustodyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = Scope("peer", "session")
    private fun prefs() = context.getSharedPreferences("agent-test-${UUID.randomUUID()}", Context.MODE_PRIVATE)
    private val api = com.lateapex.collie.network.CollieApi::class.java.cast(java.lang.reflect.Proxy.newProxyInstance(
        com.lateapex.collie.network.CollieApi::class.java.classLoader, arrayOf(com.lateapex.collie.network.CollieApi::class.java),
    ) { _, method, _ -> error("Custody fixture must not invoke transport: ${method.name}") })!!

    /** Real repository-issued actors and actual committed projection, never inert version authority. */
    private inner class Lane(
        val connection: Connection = Connection(CollieOrigin("https://agent.fixture/"), "A", "private-test-bearer"),
        val incarnation: String = UUID.randomUUID().toString(),
        val server: com.lateapex.collie.domain.ServerId? = com.lateapex.collie.domain.ServerId.random(),
    ) : AutoCloseable {
        private val snapshot = CommittedConnectionSnapshot(1, incarnation, connection)
        private val flow = kotlinx.coroutines.flow.MutableStateFlow<Connection?>(connection)
        private val source = if (server == null) object : ConnectionStore {
            override val connection = flow
            override fun captureCommitted() = snapshot
            override fun save(connection: Connection) = error("No credential writes in fixture")
            override fun clear() = error("No credential writes in fixture")
        } else object : ServerConnectionStore {
            override val serverId = checkNotNull(server)
            override val normalizedBaseUrl = this@Lane.connection.origin
            override val connection = flow
            override fun captureCommitted() = snapshot
            override fun captureServerCommitted() = ServerConnectionWitness(serverId, 1, incarnation, this@Lane.connection)
            override fun observeServerCommitted(observer: (ServerConnectionWitness) -> Unit) = AutoCloseable {}
            override fun observeCommitted(observer: (CommittedConnectionSnapshot) -> Unit) = AutoCloseable {}
            override fun compareAndSetServer(expected: ServerConnectionWitness, replacement: Connection?) = false
            override fun compareAndSet(expected: CommittedConnectionSnapshot, replacement: Connection?) = false
        }
        val repository = CollieRepository(api, source, com.lateapex.collie.network.OriginValidator())
        fun actor(pane: String = "w1:p1"): ScopedReadContext {
            repository.selectSubject(scope, pane)
            return repository.readContext(scope, pane)!!
        }
        override fun close() { repository.dispose() }
    }
    private fun record(actor: ScopedReadContext, id: String = UUID.randomUUID().toString()) = StoredAgentAction(
        id, actor.custodyVersion, actor.requestScope.host, actor.requestScope.session, actor.key.subjectIdentity!!,
        "terminal-A", "runtime-A", "a".repeat(64), "b".repeat(64), "prompt", "pending", actor.savedServerCustodyRoute())
    private fun retirement(actor: ScopedReadContext, reason: AuthorityInvalidation) = AuthorityRetirement(reason,
        actor.custodyOwner, true, actor.connection, actor.connectionIncarnation, actor.key.connectionGeneration,
        actor.navigationGeneration, actor.custodyProcessIdentity, laneId = actor.laneId)
    private fun retire(store: AgentAutomationCustody, lane: Lane, actor: ScopedReadContext,
        reason: AuthorityInvalidation = AuthorityInvalidation.SCOPE_CHANGED): Boolean {
        lane.close()
        return store.retire(retirement(actor, reason), actor.savedServerCustodyRoute())
    }

    @Test fun zeroRowRetirementRejectsDelayedAAfterRecreationWhileSameOwnerFreshIncarnationRemainsPositive() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane(server = null).use { a ->
            val old = a.actor(); assertTrue(retire(store, a, old, AuthorityInvalidation.DISCONNECTED))
            assertFalse(store.reserve(a.repository, old, record(old)))
            Lane(Connection(a.connection.origin, "B", "same-owner-new-credential"), server = null).use { b ->
                val fresh = b.actor(); val row = record(fresh)
                assertTrue(store.reserve(b.repository, fresh, row))
                val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
                assertFalse(restored.reserve(a.repository, old, record(old)))
                assertEquals("unknown", restored.get(row.id)?.state)
                assertFalse(restored.finish(a.repository, old, record(old, row.id), "succeeded"))
                assertTrue(restored.finish(b.repository, fresh, row, "succeeded"))
                val raw = preferences.getString("sealed", "")!!
                assertFalse(raw.contains("private-test-bearer")); assertFalse(raw.contains("runtime-A")); assertFalse(raw.contains("https://agent.fixture/"))
            }
        }
    }

    @Test fun savedServerAgentActionsPartitionEvenRepeatedIdsAndTombstoneOnlyOneRoute() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane().use { a -> Lane(a.connection, a.incarnation).use { b ->
            val aa = a.actor(); val bb = b.actor(); assertEquals(aa.custodyOwner, bb.custodyOwner)
            val rowA = record(aa, "same-request-id"); val rowB = record(bb, "same-request-id")
            assertTrue(store.reserve(a.repository, aa, rowA)); assertTrue(store.reserve(b.repository, bb, rowB))
            assertNull(store.get(rowA.id)); assertEquals(rowA, store.get(rowA.id, rowA.savedServerRoute)); assertEquals(rowB, store.get(rowB.id, rowB.savedServerRoute))
            assertEquals(listOf(rowA), store.owned(aa, PaneAddress(scope, aa.key.subjectIdentity!!), rowA.savedServerRoute))
            val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertEquals("unknown", restored.get(rowA.id, rowA.savedServerRoute)?.state)
            assertTrue(restored.finish(a.repository, aa, rowA, "succeeded"))
            assertTrue(restored.retireSavedServer(rowA.savedServerRoute!!))
            val after = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertNull(after.get(rowA.id, rowA.savedServerRoute)); assertEquals("unknown", after.get(rowB.id, rowB.savedServerRoute)?.state)
            assertFalse(after.reserve(a.repository, aa, record(aa)))
        } }
    }

    @Test fun routedRetirementKeepsSameOwnerOtherServerPendingAndOriginalRefusedAfterRestart() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane().use { a -> Lane(a.connection, a.incarnation).use { b ->
            val aa = a.actor(); val bb = b.actor(); val rowA = record(aa); val rowB = record(bb)
            assertTrue(store.reserve(a.repository, aa, rowA)); assertTrue(store.reserve(b.repository, bb, rowB))
            assertTrue(retirement(aa, AuthorityInvalidation.DISCONNECTED).affectsCustody(rowB.owner))
            assertTrue(retire(store, a, aa, AuthorityInvalidation.DISCONNECTED))
            assertEquals("unknown", store.get(rowA.id, rowA.savedServerRoute)?.state)
            assertEquals("pending", store.get(rowB.id, rowB.savedServerRoute)?.state)
            val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertFalse(restored.track(a.repository, aa, rowA.savedServerRoute)); assertTrue(restored.track(b.repository, bb, rowB.savedServerRoute))
            val nextB = b.actor("w1:p3")
            assertTrue(restored.reserve(b.repository, nextB, record(nextB)))
            assertEquals("unknown", restored.get(rowA.id, rowA.savedServerRoute)?.state)
            assertEquals("unknown", restored.get(rowB.id, rowB.savedServerRoute)?.state)
        } }
    }

    @Test fun zeroRowRoutedRetirementDoesNotFenceLegacyOrAnotherSavedId() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane().use { a -> Lane(a.connection, a.incarnation).use { b -> Lane(a.connection, a.incarnation, null).use { legacy ->
            val aa = a.actor(); assertTrue(retire(store, a, aa, AuthorityInvalidation.CONNECTION_CHANGED))
            val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertFalse(restored.reserve(a.repository, aa, record(aa)))
            val bb = b.actor(); assertTrue(restored.reserve(b.repository, bb, record(bb)))
            val ll = legacy.actor(); assertTrue(restored.reserve(legacy.repository, ll, record(ll)))
        } } }
    }

    @Test fun legacyRetirementAndOmittedRouteNeverRetireOrAdoptSavedCustody() {
        val store = AgentAutomationCustody(context, AgentFixtureCipher(), preferencesOverride = prefs())
        Lane().use { saved -> Lane(saved.connection, saved.incarnation, null).use { legacy ->
            val ss = saved.actor(); val ll = legacy.actor(); val rowS = record(ss); val rowL = record(ll)
            assertTrue(store.reserve(saved.repository, ss, rowS)); assertTrue(store.reserve(legacy.repository, ll, rowL))
            legacy.close(); assertTrue(store.retire(retirement(ll, AuthorityInvalidation.DISCONNECTED), null))
            assertEquals("unknown", store.get(rowL.id)?.state); assertEquals("pending", store.get(rowS.id, rowS.savedServerRoute)?.state)
            assertFalse(store.track(legacy.repository, ll)); assertTrue(store.track(saved.repository, ss, rowS.savedServerRoute))
            assertFalse("A saved actor cannot omit its route to reserve in legacy storage", store.reserve(saved.repository, ss, record(ss).copy(savedServerRoute = null)))
        } }
    }

    @Test fun localLaneRetirementKeepsSiblingLaneAndOtherSavedRouteExact() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane().use { a -> Lane(a.connection, a.incarnation, a.server).use { sibling -> Lane(a.connection, a.incarnation).use { b ->
            val aa = a.actor(); val other = sibling.actor(); val bb = b.actor()
            assertTrue(retire(store, a, aa))
            assertFalse(store.track(a.repository, aa, aa.savedServerCustodyRoute()))
            assertTrue(store.track(sibling.repository, other, other.savedServerCustodyRoute()))
            assertTrue(store.track(b.repository, bb, bb.savedServerCustodyRoute()))
            val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertFalse(restored.reserve(a.repository, aa, record(aa)))
            assertTrue(restored.reserve(sibling.repository, other, record(other)))
        } } }
    }

    @Test fun routedRetirementRejectsWrongRouteAndFailedCommitPreservesOriginalCiphertext() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); var fail = false
        val guarded = object : android.content.SharedPreferences by preferences {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor { editor.putString(key, value); return this }
                    override fun commit() = if (fail) false else editor.commit()
                }
            }
        }
        val store = AgentAutomationCustody(context, cipher, preferencesOverride = guarded)
        Lane().use { a ->
            val actor = a.actor(); val row = record(actor); val route = row.savedServerRoute!!
            assertTrue(store.reserve(a.repository, actor, row)); val raw = preferences.getString("sealed", null)
            assertFalse(store.retire(retirement(actor, AuthorityInvalidation.DISCONNECTED), route.copy(credentialIncarnation = UUID.randomUUID().toString())))
            assertFalse(store.retire(retirement(actor, AuthorityInvalidation.DISCONNECTED), route.copy(originalScopedCustodyOwner = actor.custodyOwner.copy(pairedDeviceIdentity = "other-owner"))))
            assertEquals(raw, preferences.getString("sealed", null)); assertEquals("pending", store.get(row.id, route)?.state)
            fail = true; a.close()
            assertFalse(store.retire(retirement(actor, AuthorityInvalidation.DISCONNECTED), route))
            assertFalse(store.track(a.repository, actor, route)); assertEquals(raw, preferences.getString("sealed", null))
            val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertEquals(row.copy(state = "unknown"), restored.get(row.id, route))
        }
    }

    @Test fun historicalLaneFencesLoadAsQuarantinedRowsWithoutBecomingNewAdmissionAuthority() {
        val preferences = prefs(); val cipher = AgentFixtureCipher()
        Lane().use { lane ->
            val actor = lane.actor(); val row = record(actor)
            val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertTrue(store.reserve(lane.repository, actor, row))
            // Modify the actual encrypted legacy journal shape, not a replacement implementation.
            val json = kotlinx.serialization.json.Json
            val envelope = json.parseToJsonElement(preferences.getString("sealed", null)!!).jsonObject
            val clear = cipher.decrypt(CipherEnvelope(android.util.Base64.decode(envelope.getValue("iv").jsonPrimitive.content, 2),
                android.util.Base64.decode(envelope.getValue("ciphertext").jsonPrimitive.content, 2)))
            val journal = json.parseToJsonElement(clear.decodeToString()).jsonObject
            val fence = kotlinx.serialization.json.buildJsonObject {
                put("version", json.encodeToJsonElement(ScopedCustodyVersion.serializer(), actor.custodyVersion))
                put("wholeIncarnation", kotlinx.serialization.json.JsonPrimitive(false))
                put("savedServerRoute", json.encodeToJsonElement(SavedServerCustodyRoute.serializer(), row.savedServerRoute!!))
            }
            val historical = kotlinx.serialization.json.JsonObject(journal + ("retired" to kotlinx.serialization.json.JsonArray(listOf(fence)))).toString()
            val sealed = cipher.encrypt(historical.encodeToByteArray())
            val encoded = kotlinx.serialization.json.buildJsonObject {
                put("schema", kotlinx.serialization.json.JsonPrimitive(1)); put("iv", kotlinx.serialization.json.JsonPrimitive(android.util.Base64.encodeToString(sealed.iv, 2)))
                put("ciphertext", kotlinx.serialization.json.JsonPrimitive(android.util.Base64.encodeToString(sealed.ciphertext, 2)))
            }.toString()
            preferences.edit().putString("sealed", encoded).commit()
            val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertEquals("unknown", restored.get(row.id, row.savedServerRoute)?.state)
            assertFalse(restored.reserve(lane.repository, actor, record(actor)))
            assertTrue(restored.finish(lane.repository, actor, row, "abandoned"))
            assertTrue(restored.reserve(lane.repository, actor, record(actor)))
        }
    }

    @Test fun legacyUnknownBlocksRoutedSamePaneWithoutBeingAdopted() {
        val store = AgentAutomationCustody(context, AgentFixtureCipher(), preferencesOverride = prefs())
        Lane(server = null).use { legacy -> Lane(legacy.connection, legacy.incarnation).use { saved ->
            val ll = legacy.actor(); val ss = saved.actor(); val row = record(ll)
            assertTrue(store.reserve(legacy.repository, ll, row)); assertTrue(store.markUnknown(row))
            assertFalse(store.reserve(saved.repository, ss, record(ss)))
            assertNull(store.get(row.id, ss.savedServerCustodyRoute()))
            assertEquals(row.copy(state = "unknown"), store.get(row.id))
            assertTrue(store.finish(legacy.repository, ll, row, "abandoned"))
            assertTrue(store.reserve(saved.repository, ss, record(ss)))
        } }
    }

    @Test fun localNavigationDisarmsOnlyOriginalActorAndFreshReadNeverReplaysPending() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane().use { lane ->
            val actor = lane.actor(); val row = record(actor); assertTrue(store.reserve(lane.repository, actor, row))
            val registration = lane.repository.onReadContextRetired { store.retire(it, row.savedServerRoute) }
            try {
                val fresh = lane.actor("w1:p2"); assertEquals("unknown", store.get(row.id, row.savedServerRoute)?.state)
                assertFalse(store.reserve(lane.repository, actor, record(actor)))
                val next = record(fresh); assertTrue(store.reserve(lane.repository, fresh, next))
                val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
                assertEquals("unknown", restored.get(next.id, next.savedServerRoute)?.state)
                assertFalse(restored.reserve(lane.repository, fresh, record(fresh)))
                assertTrue(restored.finish(lane.repository, fresh, next, "abandoned"))
                assertTrue(restored.clearSettled(lane.repository, fresh, PaneAddress(scope, "w1:p2"), next.savedServerRoute))
                assertTrue(restored.reserve(lane.repository, fresh, record(fresh)))
            } finally { registration.close() }
        }
    }

    @Test fun ordinaryFailureKeepsPendingAndAuthoritativeRetirementNeverManufacturesZeroEffect() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane().use { lane ->
            val actor = lane.actor(); val row = record(actor); assertTrue(store.reserve(lane.repository, actor, row))
            val ordinary = AuthorityRetirement(AuthorityInvalidation.ACCESS_FROZEN, actor.custodyOwner, false, actor.connection,
                actor.connectionIncarnation, actor.key.connectionGeneration, actor.navigationGeneration, actor.custodyProcessIdentity, laneId = actor.laneId)
            assertTrue(store.retire(ordinary, row.savedServerRoute)); assertEquals("pending", store.get(row.id, row.savedServerRoute)?.state)
            assertTrue(retire(store, lane, actor, AuthorityInvalidation.ACCESS_FROZEN))
            assertEquals("unknown", store.get(row.id, row.savedServerRoute)?.state)
            Lane(lane.connection, lane.incarnation, lane.server).use { next ->
                val fresh = next.actor(); val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
                assertFalse(restored.reserve(next.repository, fresh, record(fresh)))
                assertFalse(restored.finish(lane.repository, actor, row, "refused"))
                assertEquals("unknown", restored.get(row.id, row.savedServerRoute)?.state)
            }
        }
    }

    @Test fun wrongKeyAndFailedPersistencePreserveRawCustodyAndAdmitNoAction() {
        val preferences = prefs(); val cipher = AgentFixtureCipher(); val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane().use { lane ->
            val actor = lane.actor(); assertTrue(store.reserve(lane.repository, actor, record(actor)))
            val raw = preferences.getString("sealed", null)
            val wrong = AgentAutomationCustody(context, AgentFixtureCipher(), preferencesOverride = preferences)
            assertFalse(wrong.track(lane.repository, actor, actor.savedServerCustodyRoute())); assertEquals(raw, preferences.getString("sealed", null))
            val failed = object : android.content.SharedPreferences by preferences {
                override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor by preferences.edit() {
                    override fun putString(key: String?, value: String?) = this
                    override fun commit() = false
                }
            }
            val unreadable = AgentAutomationCustody(context, cipher, preferencesOverride = failed)
            assertFalse(unreadable.track(lane.repository, actor, actor.savedServerCustodyRoute())); assertEquals(raw, preferences.getString("sealed", null))
        }
    }

    @Test fun originalRepositoryAdmissionOrdersEncryptedReservationBeforeRetirementCleanup() {
        val preferences = prefs()
        val delegate = AgentFixtureCipher()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val cipher = object : SecretCipher by delegate {
            override fun encrypt(plaintext: ByteArray): CipherEnvelope {
                entered.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return delegate.encrypt(plaintext)
            }
        }
        val store = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        Lane().use { lane ->
            val actor = lane.actor(); val row = record(actor)
            val observer = lane.repository.onReadContextRetired { check(store.retire(it, row.savedServerRoute)) }
            val reserved = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
            val writer = Thread {
                try { reserved.set(store.reserve(lane.repository, actor, row)) }
                catch (problem: Throwable) { failure.set(problem) }
            }
            val closing = java.util.concurrent.CountDownLatch(1)
            val disposer = Thread {
                closing.countDown()
                try { lane.close() } catch (problem: Throwable) { failure.set(problem) }
            }
            try {
                writer.start(); assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                disposer.start(); assertTrue(closing.await(10, java.util.concurrent.TimeUnit.SECONDS))
            } finally { release.countDown() }
            writer.join(10_000); disposer.join(10_000)
            assertFalse(writer.isAlive); assertFalse(disposer.isAlive); assertNull(failure.get())
            assertEquals(true, reserved.get()); assertTrue(lane.repository.disposalComplete)
            assertEquals("unknown", store.get(row.id, row.savedServerRoute)?.state)
            assertFalse(store.reserve(lane.repository, actor, record(actor)))
            observer.close()
        }
    }

    @Test fun processDeadVersionAndWrongTargetCannotBorrowAnAdmittedFreshActor() {
        val store = AgentAutomationCustody(context, AgentFixtureCipher(), preferencesOverride = prefs())
        Lane().use { lane ->
            val actor = lane.actor(); val row = record(actor)
            val dead = row.copy(owner = row.owner.copy(processIdentity = UUID.randomUUID().toString(), publicationLaneStamp = UUID.randomUUID().toString()))
            assertFalse(store.reserve(lane.repository, actor, dead))
            assertFalse(store.reserve(lane.repository, actor, row.copy(paneId = "another-pane")))
            assertFalse(store.reserve(lane.repository, actor, row.copy(savedServerRoute = null)))
            assertTrue(store.reserve(lane.repository, actor, row))
            assertFalse(store.finish(lane.repository, actor, row.copy(runtimeIdentity = "replacement-runtime"), "succeeded"))
            assertFalse(store.finish(lane.repository, actor, row.copy(witness = "f".repeat(64)), "succeeded"))
            assertEquals("pending", store.get(row.id, row.savedServerRoute)?.state)
        }
    }
}
