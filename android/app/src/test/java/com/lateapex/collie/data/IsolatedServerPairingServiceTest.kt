package com.lateapex.collie.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.*
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class IsolatedServerPairingServiceTest {
    private class Fixture : AutoCloseable {
        private val base = ApplicationProvider.getApplicationContext<Context>()
        private val name = "isolated-pairing-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getNoBackupFilesDir() = File(base.noBackupFilesDir, name).apply { mkdirs() }
            override fun getSharedPreferences(key: String, mode: Int) = base.getSharedPreferences("$name-$key", mode)
            override fun getApplicationContext(): Context = this
        }
        val cipher = AesCipher()
        val preferences = FaultPreferences(context.getSharedPreferences("registry", Context.MODE_PRIVATE))
        val validator = OriginValidator()
        val registry = EncryptedServerRegistryStore(context, cipher, Json, validator, preferences)
        val markers = PairingAttemptMarkerStore(context, cipher)
        val navigation = DashboardNavigationStore(context, cipher).also { it.initializeIfAbsent(UUID.randomUUID().toString(), null, Scope()) }
        val calls = AtomicInteger()
        var ready = true
        var failSelection = false
        var answer: suspend (CollieOrigin, String, String) -> ApiResult<PairResult> = { _, _, label -> ApiResult.Success(PairResult.Paired("new-token", label), 200) }
        val verifications = mutableListOf<Pair<ServerId, String>>()
        fun service(store: PairingAttemptMarkerStore = markers) = IsolatedServerPairingService(registry, store, validator,
            PairingBootstrapTransport { origin, code, label -> calls.incrementAndGet(); answer(origin, code, label) },
            isReady = { ready }, completeSelection = { receipt ->
                if (failSelection) throw IllegalStateException("Controlled navigation failure")
                val selection = when (receipt.priorRecordCount) {
                    0 -> DashboardSelection.OneServer(receipt.serverId)
                    1 -> DashboardSelection.AllServers
                    else -> null
                }
                if (selection == null) PairingSelectionResult(PairingSelectionCompletion.NOT_REQUESTED) else when (val result = navigation.select(receipt.expectedNavigationRevision, selection)) {
                    is NavigationMutationResult.Committed -> PairingSelectionResult(PairingSelectionCompletion.ACKNOWLEDGED,
                        PairingNavigationReceipt(receipt.attemptId, receipt.expectedNavigationRevision, result.capture.revision, selection))
                    is NavigationMutationResult.Conflict -> PairingSelectionResult(PairingSelectionCompletion.SUPERSEDED)
                }
            }, verifySaved = { id, incarnation -> verifications += id to incarnation; PairingVerificationResult.VERIFIED })
        fun input(origin: String = "https://new.fixture/mount/", name: String = "Same name") =
            ServerPairingInput(ServerPairingMode.Add(ServerId.random(), name), origin, "phone", "one-time-code")
        fun prepare(service: IsolatedServerPairingService, input: ServerPairingInput, repair: RepairPairingSnapshot? = null) =
            (service.prepare(input, { true }, navigation.capture().revision, repair) as PairingPrepareResult.Ready).prepared
        fun insert(origin: String = "https://old.fixture/mount/", name: String = "Same name"): ServerRegistryRecord {
            val saved = SavedServer(ServerId.random(), name, Connection(validator.requireValid(origin), "old phone", "old-token"))
            return (registry.insert(saved) as RegistryMutationResult.Committed).capture.find(saved.id)!!
        }
        override fun close() { context.noBackupFilesDir.deleteRecursively() }
    }

    @Test fun realHttpsSecondAddPreservesSiblingAndUsesOriginalSelectionCasAndExactVerification() = runBlocking {
        Fixture().use { f -> MultiEndpointHttpsFixture().use { https ->
            val old = f.insert(https.endpoints[0].baseUrl)
            val oldWitness = ServerConnectionWitness(old.serverId, old.credentialRevision, old.credentialIncarnationId, old.connection)
            f.navigation.select(f.navigation.capture().revision, DashboardSelection.OneServer(old.serverId))
            val api = CollieApiClient(https.client.newBuilder().addInterceptor(NativeBootstrapInterceptor()).build(), Json)
            f.answer = { origin, code, label -> api.pair(origin, code, label) }
            https.endpoints[1].success("""{"token":"new-https-token","label":"phone"}""")
            val service = f.service(); val input = f.input(https.endpoints[1].baseUrl); val prepared = f.prepare(service, input)
            assertEquals(PairingNetworkResult.Paired, service.pair(prepared, input) { true })
            val saved = service.commit(prepared) { true } as PairingSaveResult.Saved
            assertEquals(PairingSelectionCompletion.ACKNOWLEDGED, saved.selectionCompletion)
            assertEquals(DashboardSelection.AllServers, f.navigation.capture().selection)
            assertEquals(oldWitness, ServerConnectionWitness(old.serverId, f.registry.find(old.serverId)!!.credentialRevision,
                f.registry.find(old.serverId)!!.credentialIncarnationId, f.registry.find(old.serverId)!!.connection))
            assertSame(old.connection, f.registry.find(old.serverId)!!.connection)
            assertEquals(PairingVerificationResult.VERIFIED, service.verify(saved))
            assertEquals(listOf(saved.serverId to saved.credentialIncarnation), f.verifications)
            assertTrue(f.markers.snapshot().isEmpty())
            val request = https.endpoints[1].takeRequest()!!
            assertEquals(https.identities[1].mount + "api/pair", request.url.encodedPath)
            assertNull(request.headers["Authorization"]); assertNull(request.headers["Collie-Proxy-Authorization"])
            assertNull(request.headers["DPoP"]); assertNull(request.headers["Cookie"])
            assertNotNull(request.headers["X-Collie-Native-Request-Id"])
            assertEquals(0, https.endpoints[0].server.requestCount)
        } }
    }

    @Test fun duplicateNormalizedOriginStopsBeforeNetworkAndDifferentMountsRemainIndependent() {
        Fixture().use { f ->
            val old = f.insert("https://same.fixture:443/mount/")
            val service = f.service()
            assertTrue(service.prepare(f.input("https://SAME.fixture/mount"), { true }, f.navigation.capture().revision) is PairingPrepareResult.Duplicate)
            val other = f.input("https://same.fixture/other/")
            assertTrue(service.prepare(other, { true }, f.navigation.capture().revision) is PairingPrepareResult.Ready)
            assertEquals(0, f.calls.get()); assertSame(old.connection, f.registry.find(old.serverId)!!.connection)
        }
    }

    @Test fun originalRepairOpeningWitnessCannotBeReacquiredAtSubmitOrAfterRemoteReply() = runBlocking {
        Fixture().use { f ->
            val old = f.insert(); val service = f.service(); val snapshot = service.captureRepair(old.serverId)!!
            val input = ServerPairingInput(ServerPairingMode.Repair(old.serverId), old.normalizedBaseUrl.value, "phone", "code")
            val prepared = f.prepare(service, input, snapshot)
            assertEquals(PairingNetworkResult.Paired, service.pair(prepared, input) { true })
            val replacement = Connection(old.normalizedBaseUrl, "successor", "successor-token")
            f.registry.replaceCredential(snapshot.witness, replacement)
            assertTrue(service.commit(prepared) { true } is PairingSaveResult.Conflict)
            assertSame(replacement, f.registry.find(old.serverId)!!.connection)
            assertTrue(service.prepare(input, { true }, f.navigation.capture().revision, snapshot) is PairingPrepareResult.Uncertain)
            assertTrue(service.acknowledgeUncertain(service.uncertainAttempts().single()))
            assertEquals(PairingPrepareResult.Stale, service.prepare(input, { true }, f.navigation.capture().revision, snapshot))
            assertEquals(1, f.calls.get())
        }
    }

    @Test fun repairCaptureRequiresExactRevisionAndExplicitNullableIncarnationFromOneRegistryCapture() {
        Fixture().use { f ->
            val id = ServerId.random()
            val origin = f.validator.requireValid("https://legacy.fixture/mount/")
            val saved = SavedServer(id, "Legacy", Connection(origin, "phone", "legacy-token"))
            val row = (f.registry.insert(saved, credentialIncarnationId = null) as RegistryMutationResult.Committed)
                .capture.find(id)!!
            val service = f.service()
            assertNotNull(service.captureRepair(id, row.credentialRevision, null))
            assertNull(service.captureRepair(id, row.credentialRevision, UUID.randomUUID().toString()))
            assertNull(service.captureRepair(id, row.credentialRevision + 1, null))

            val captured = service.captureRepair(id, row.credentialRevision, null)!!
            f.registry.replaceCredential(captured.witness, Connection(origin, "phone", "successor-token"))
            val successor = f.registry.find(id)!!
            assertNotEquals(row.credentialRevision, successor.credentialRevision)
            assertNull(service.captureRepair(id, row.credentialRevision, null))
            assertNotNull(service.captureRepair(id, successor.credentialRevision, successor.credentialIncarnationId))
        }
    }

    @Test fun staleUncertaintyReviewCannotAcknowledgeTheMarkerAfterRemotePhaseAdvances() = runBlocking {
        Fixture().use { f ->
            val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            val displayed = service.uncertainAttempts().single()
            assertEquals(PairingNetworkResult.Paired, service.pair(prepared, input) { true })
            val current = service.uncertainAttempts().single()
            assertNotEquals(displayed.phase, current.phase)
            val afterProcessLoss = f.service(f.markers)
            assertFalse(afterProcessLoss.acknowledgeUncertain(displayed))
            assertEquals(listOf(current), afterProcessLoss.uncertainAttempts())
            assertTrue(afterProcessLoss.acknowledgeUncertain(current))
            assertTrue(afterProcessLoss.uncertainAttempts().isEmpty())
            assertEquals(1, f.calls.get())
        }
    }

    @Test fun successfulRepairPreservesIdMetadataAndSiblingWhileRotatingOnlyOriginalIncarnation() = runBlocking {
        Fixture().use { f ->
            val old = f.insert(); val sibling = f.insert("https://sibling.fixture/")
            val service = f.service(); val original = service.captureRepair(old.serverId)!!
            f.registry.updateMetadata(old.serverId, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Renamed")))
            val input = ServerPairingInput(ServerPairingMode.Repair(old.serverId), old.normalizedBaseUrl.value, "phone", "code")
            val prepared = f.prepare(service, input, original)
            assertEquals(PairingNetworkResult.Paired, service.pair(prepared, input) { true })
            val result = service.commit(prepared) { true } as PairingSaveResult.Saved
            assertEquals(old.serverId, result.serverId); assertEquals("Renamed", result.friendlyName)
            assertNotEquals(old.credentialIncarnationId, result.credentialIncarnation)
            assertSame(sibling.connection, f.registry.find(sibling.serverId)!!.connection)
            assertEquals(PairingSelectionCompletion.NOT_REQUESTED, result.selectionCompletion)
        }
    }

    @Test fun stoppedOrEditedCandidateDiscardsLateTokenAndKeepsDurableUncertaintyWithoutReplay() = runBlocking {
        Fixture().use { f ->
            val reply = CompletableDeferred<ApiResult<PairResult>>()
            f.answer = { _, _, _ -> reply.await() }
            val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            var admitted = true
            val request = async(start = CoroutineStart.UNDISPATCHED) { service.pair(prepared, input) { admitted } }
            admitted = false; service.cancel(prepared)
            reply.complete(ApiResult.Success(PairResult.Paired("late-token", "phone"), 200))
            assertEquals(PairingNetworkResult.Stale, request.await())
            assertEquals(PairingSaveResult.Stale, service.commit(prepared) { true })
            assertTrue(f.registry.capture().records.isEmpty())
            val cold = f.service(PairingAttemptMarkerStore(f.context, f.cipher))
            assertTrue(cold.prepare(f.input(), { true }, f.navigation.capture().revision) is PairingPrepareResult.Uncertain)
            assertEquals(1, f.calls.get())
            assertTrue(cold.acknowledgeUncertain(cold.uncertainAttempts().single()))
            assertTrue(cold.uncertainAttempts().isEmpty())
        }
    }

    @Test fun falseAndThrowingAppliedRegistryCommitsPermitOneExplicitLocalRetryWithStableIdentity() = runBlocking {
        for (throwing in listOf(false, true)) Fixture().use { f ->
            val sibling = f.insert(); val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            service.pair(prepared, input) { true }
            f.preferences.failure = if (throwing) 2 else 1
            val failed = service.commit(prepared) { true } as PairingSaveResult.LocalSaveFailed
            val receipt = f.markers.snapshot().single().addition!!
            assertEquals((input.mode as ServerPairingMode.Add).serverId, receipt.serverId)
            assertNull(f.registry.find(receipt.serverId)); assertSame(sibling.connection, f.registry.find(sibling.serverId)!!.connection)
            val saved = service.recover(prepared, failed.recovery.actionId) { true } as PairingSaveResult.Saved
            assertEquals(receipt.serverId, saved.serverId); assertEquals(receipt.credentialIncarnation, saved.credentialIncarnation)
            assertEquals(1, f.calls.get())
            assertEquals(PairingSaveResult.Stale, service.recover(prepared, failed.recovery.actionId) { true })
            assertEquals(2, f.registry.capture().records.size)
        }
    }

    @Test fun repeatedLocalFailureExhaustsOfferAndNeverPairsOrMintsAnotherRecoveryAction() = runBlocking {
        Fixture().use { f ->
            val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            service.pair(prepared, input) { true }; f.preferences.failure = 1
            val failed = service.commit(prepared) { true } as PairingSaveResult.LocalSaveFailed
            f.preferences.failure = 2
            assertTrue(service.recover(prepared, failed.recovery.actionId) { true } is PairingSaveResult.Uncertain)
            assertEquals(PairingSaveResult.Stale, service.recover(prepared, failed.recovery.actionId) { true })
            assertEquals(1, f.calls.get()); assertTrue(f.registry.capture().records.isEmpty())
        }
    }

    @Test fun preparedReceiptSurvivesTargetCommitBeforeSecondaryAckAndColdSelectionUsesOriginalRevision() = runBlocking {
        Fixture().use { f ->
            val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            service.pair(prepared, input) { true }
            var writes = 0
            f.markers.beforeCommitForTesting = { if (++writes == 2) error("Lost local receipt ACK") }
            f.failSelection = true
            val result = service.commit(prepared) { true } as PairingSaveResult.Saved
            assertEquals(PairingSelectionCompletion.STORAGE_FAILED, result.selectionCompletion)
            val coldMarkers = PairingAttemptMarkerStore(f.context, f.cipher)
            assertEquals(PairingAttemptMarker.Phase.PREPARED_ADD, coldMarkers.snapshot().single().phase)
            assertEquals(1, f.registry.capture().records.size)
            f.failSelection = false
            val cold = f.service(coldMarkers)
            assertEquals(listOf(PairingSelectionCompletion.ACKNOWLEDGED), cold.reconcilePendingSelections())
            assertEquals(DashboardSelection.OneServer(result.serverId), f.navigation.capture().selection)
            assertTrue(coldMarkers.snapshot().isEmpty()); assertEquals(1, f.calls.get())
        }
    }

    @Test fun laterExplicitSelectionWinsOverDelayedAdditionCompletionAndScopeSiblingIsPreserved() = runBlocking {
        Fixture().use { f ->
            val old = f.insert(); val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            service.pair(prepared, input) { true }; f.failSelection = true
            service.commit(prepared) { true }
            val revision = f.navigation.capture().revision
            f.navigation.rememberScope(revision, old.serverId, Scope("old-host", "same-session"))
            f.navigation.select(f.navigation.capture().revision, DashboardSelection.OneServer(old.serverId))
            f.failSelection = false
            assertEquals(listOf(PairingSelectionCompletion.SUPERSEDED), f.service().reconcilePendingSelections())
            assertEquals(DashboardSelection.OneServer(old.serverId), f.navigation.capture().selection)
            assertEquals(Scope("old-host", "same-session"), f.navigation.capture().scopes[old.serverId])
            assertEquals(1, f.calls.get())
        }
    }

    @Test fun markerFailureBeforeDispatchIsReadbackSafeAndNeverSendsPair() {
        Fixture().use { f ->
            f.markers.beforeCommitForTesting = { error("controlled disk refusal") }
            assertEquals(PairingPrepareResult.Refused(PairingServiceFailure.LOCAL_STORAGE),
                f.service().prepare(f.input(), { true }, f.navigation.capture().revision))
            assertTrue(PairingAttemptMarkerStore(f.context, f.cipher).snapshot().isEmpty())
            assertEquals(0, f.calls.get())
        }
    }

    @Test fun strictReadinessChangedAfterRemoteSuccessFencesOriginalHandleAndKeepsMarker() = runBlocking {
        Fixture().use { f ->
            val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            service.pair(prepared, input) { true }; f.ready = false
            assertEquals(PairingSaveResult.Stale, service.commit(prepared) { true })
            f.ready = true
            assertEquals(PairingSaveResult.Stale, service.commit(prepared) { true })
            assertTrue(f.registry.capture().records.isEmpty()); assertEquals(1, f.markers.snapshot().size)
            assertEquals(1, f.calls.get())
        }
    }

    @Test fun changedFrozenInputAndFullRegistryRefuseBeforeAnyNetworkOrCredentialMutation() = runBlocking {
        Fixture().use { f ->
            val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            assertEquals(PairingNetworkResult.Stale, service.pair(prepared, input.copy(pairingCode = "changed-code")) { true })
            service.cancel(prepared)
            assertTrue(f.markers.snapshot().isEmpty())
            for (index in 0 until EncryptedServerRegistryStore.MAX_SERVERS) f.insert("https://capacity-$index.fixture/")
            assertEquals(PairingPrepareResult.Refused(PairingServiceFailure.UNAVAILABLE),
                service.prepare(f.input(), { true }, f.navigation.capture().revision))
            assertEquals(PairingPrepareResult.Refused(PairingServiceFailure.INVALID_RESPONSE),
                service.prepare(f.input().copy(pairingCode = "c".repeat(65)), { true }, f.navigation.capture().revision))
            assertEquals(0, f.calls.get()); assertEquals(EncryptedServerRegistryStore.MAX_SERVERS, f.registry.capture().records.size)
        }
    }

    @Test fun concurrentDuplicateAfterRemoteSuccessCannotReplaceOrBorrowExistingRecord() = runBlocking {
        Fixture().use { f ->
            val service = f.service(); val input = f.input(); val prepared = f.prepare(service, input)
            service.pair(prepared, input) { true }
            val concurrent = f.insert(input.rawOrigin, "Other owner")
            val result = service.commit(prepared) { true } as PairingSaveResult.Conflict
            assertEquals(concurrent.serverId, result.existingServerId)
            assertSame(concurrent.connection, f.registry.find(concurrent.serverId)!!.connection)
            assertEquals(1, f.registry.capture().records.size); assertEquals(1, f.calls.get())
            assertEquals(DashboardSelection.AllServers, f.navigation.capture().selection)
            assertTrue(f.service().prepare(f.input(), { true }, f.navigation.capture().revision) is PairingPrepareResult.Uncertain)
        }
    }

    @Test fun lostMarkerReadbackAckPersistsOnlyNonsecretUncertaintyAndNeverDispatches() {
        Fixture().use { f ->
            f.markers.beforeCommitForTesting = { f.markers.beforeCommitForTesting = {}; f.cipher.failNextDecrypt = true }
            val input = f.input()
            assertEquals(PairingPrepareResult.Refused(PairingServiceFailure.LOCAL_STORAGE),
                f.service().prepare(input, { true }, f.navigation.capture().revision))
            val cold = PairingAttemptMarkerStore(f.context, f.cipher)
            assertEquals(1, cold.snapshot().size)
            assertNull(cold.snapshot().single().credentialHash)
            assertEquals(0, f.calls.get())
            val bytes = File(f.context.noBackupFilesDir, "pairing-attempts-v1").readText()
            assertFalse(bytes.contains(input.pairingCode)); assertFalse(bytes.contains(input.rawOrigin))
            assertFalse(input.toString().contains(input.pairingCode))
            assertTrue(f.service(cold).prepare(input, { true }, f.navigation.capture().revision) is PairingPrepareResult.Uncertain)
        }
    }

    @Test fun actualBootstrapRetainsCorrelatedGatewayRefusalWithoutBorrowingSavedIdentity() = runBlocking {
        Fixture().use { f -> MultiEndpointHttpsFixture().use { https ->
            val sibling = f.insert(https.endpoints[0].baseUrl)
            val endpoint = https.endpoints[1]
            endpoint.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val id = request.headers["X-Collie-Native-Request-Id"]!!
                    return MockResponse.Builder().code(403).setHeader("X-Collie-Response-Source", "native_gateway")
                        .setHeader("X-Collie-Error-Source", "native_gateway").setHeader("X-Collie-Error-Factor", "identity")
                        .setHeader("X-Collie-Error-Code", "identity.required").setHeader("X-Collie-Native-Request-Id", id)
                        .body("""{"source":"native_gateway","factor":"identity","code":"identity.required","requestId":"$id"}""").build()
                }
            }
            val api = CollieApiClient(https.client.newBuilder().addInterceptor(NativeBootstrapInterceptor()).build(), Json)
            var decoded: ApiFailure.Http? = null
            f.answer = { origin, code, label -> api.pair(origin, code, label).also { decoded = (it as ApiResult.Failure).error as ApiFailure.Http } }
            val service = f.service(); val input = f.input(endpoint.baseUrl); val prepared = f.prepare(service, input)
            assertTrue(service.pair(prepared, input) { true } is PairingNetworkResult.Failed)
            assertEquals(FailureSource.GATEWAY, decoded!!.source); assertEquals(FailureFactor.IDENTITY, decoded!!.factor)
            assertSame(sibling.connection, f.registry.find(sibling.serverId)!!.connection)
            assertEquals(0, https.endpoints[0].server.requestCount); assertEquals(1, endpoint.server.requestCount)
            val request = endpoint.takeRequest()!!
            listOf("Authorization", "Collie-Proxy-Authorization", "DPoP", "Cookie").forEach { assertNull(request.headers[it]) }
        } }
    }

    private class AesCipher : SecretCipher {
        var failNextDecrypt = false
        private val key = SecretKeySpec(ByteArray(32) { (it + 9).toByte() }, "AES")
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key); CipherEnvelope(iv, doFinal(plaintext))
        }
        override fun decrypt(envelope: CipherEnvelope): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            if (failNextDecrypt) { failNextDecrypt = false; error("controlled lost read-back ACK") }
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv)); doFinal(envelope.ciphertext)
        }
    }
    private class FaultPreferences(private val actual: SharedPreferences) : SharedPreferences by actual {
        var failure = 0
        override fun edit(): SharedPreferences.Editor {
            val editor = actual.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putString(key: String, value: String?): SharedPreferences.Editor { editor.putString(key, value); return this }
                override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { editor.putBoolean(key, value); return this }
                override fun remove(key: String): SharedPreferences.Editor { editor.remove(key); return this }
                override fun commit(): Boolean {
                    val accepted = editor.commit()
                    val current = failure; failure = 0
                    if (current == 2) error("controlled lost registry ACK")
                    return current != 1 && accepted
                }
            }
        }
    }
}
