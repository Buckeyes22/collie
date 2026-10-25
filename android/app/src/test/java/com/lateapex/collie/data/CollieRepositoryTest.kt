package com.lateapex.collie.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.network.BridgeConfigResponse
import com.lateapex.collie.network.HostControlResponse
import com.lateapex.collie.network.HostIntegrationsResponse
import com.lateapex.collie.network.AgentManifestStatusResponse
import com.lateapex.collie.network.AgentManifestSnapshot
import com.lateapex.collie.network.CreateResponse
import com.lateapex.collie.network.CreatedPane
import com.lateapex.collie.network.StartTarget
import com.lateapex.collie.network.WorktreeOpenResponse
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ActionResponse
import com.lateapex.collie.network.AddedLauncherResponse
import com.lateapex.collie.network.LaunchersResponse
import com.lateapex.collie.network.LaunchersAdding
import com.lateapex.collie.network.RecipeWire
import com.lateapex.collie.network.RecipeOptionWire
import com.lateapex.collie.network.LaunchCheckResponse
import com.lateapex.collie.network.AudioUpload
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CollieApi
import com.lateapex.collie.network.ChangesListAnswer
import com.lateapex.collie.network.ChangesListState
import com.lateapex.collie.network.ChangesLookup
import com.lateapex.collie.network.ChangesTarget
import com.lateapex.collie.network.DevicesResponse
import com.lateapex.collie.network.MuxConfigResponse
import com.lateapex.collie.network.MachineHistoryResponse
import com.lateapex.collie.network.MachineAlerts
import com.lateapex.collie.network.MachineRuleWriteResponse
import com.lateapex.collie.network.DeviceAuthorization
import com.lateapex.collie.network.HealthResponse
import com.lateapex.collie.network.NotificationState
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.network.PairResult
import com.lateapex.collie.network.PaneSummary
import com.lateapex.collie.network.AgentStatus
import com.lateapex.collie.network.ServerSummary
import com.lateapex.collie.network.PaneReadResponse
import com.lateapex.collie.network.PaneProcessesResponse
import com.lateapex.collie.network.SnapshotResponse
import com.lateapex.collie.network.SttResponse
import com.lateapex.collie.network.UpdateStartResponse
import com.lateapex.collie.network.UpdateDismissalScope
import com.lateapex.collie.network.UpdateInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class)
class CollieRepositoryTest {
    private val connection = Connection(CollieOrigin("https://collie.example/"), "phone", "token")
    private val store = FakeStore(connection)
    private val api = FakeApi()
    private val repository = CollieRepository(api, store, OriginValidator())

    @Test fun removalKnownNoEffectReceiptIsRefusedWhileTransportAndChangedPlannedPathRemainUnknown(): Unit = runBlocking {
        val scope = Scope()
        val now = System.currentTimeMillis()
        val target = java.security.MessageDigest.getInstance("SHA-256").digest("worktree:space".toByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        for (scenario in listOf("refused", "transport", "path")) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
            val requestId = "bbbbbbbb-bbbb-4bbb-8bbb-${"%012d".format(listOf("refused", "transport", "path").indexOf(scenario) + 1)}"
            val nextId = "cccccccc-cccc-4ccc-8ccc-${"%012d".format(listOf("refused", "transport", "path").indexOf(scenario) + 1)}"
            var calls = 0
            val base = FakeApi().apply { snapshotDevice = DeviceAuthorization(true, "phone", true) }
            val removalApi = object : CollieApi by base {
                override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(receiptContextBound = true), 200)
                override suspend fun removeWorktree(connection: Connection, scope: Scope, workspaceId: String, request: com.lateapex.collie.network.WorktreeRemoveRequest): ApiResult<com.lateapex.collie.network.WorktreeRemoveResponse> {
                    calls++
                    if (scenario == "transport") return ApiResult.Failure(ApiFailure.Network("reply lost"))
                    val receipt = com.lateapex.collie.network.ControlOperation(1, request.requestId, if (scenario == "refused") "refused" else "succeeded", "worktreeRemove", target, now, now,
                        code = if (scenario == "refused") "worktree.stale_worktree_operation" else null,
                        result = if (scenario == "refused") null else com.lateapex.collie.network.WorktreeRemoveResult("worktree-remove", "space", "/repo/other", "topic", false))
                    return ApiResult.Success(com.lateapex.collie.network.WorktreeRemoveResponse(scenario != "refused", "worktree_removed", "space", if (scenario == "refused") null else "/repo/other", "topic", false, receipt,
                        code = receipt.code, error = if (scenario == "refused") "The target changed" else null), if (scenario == "refused") 409 else 200)
                }
            }
            val journal = LaunchIntentStore(context, TestCipher(), Json)
            val repo = CollieRepository(removalApi, FakeStore(connection), OriginValidator(), launchIntentStore = journal)
            assertTrue(repo.snapshot(scope) is ApiResult.Success)
            val actor = repo.readContext(scope)!!
            val plan = com.lateapex.collie.network.WorktreeRemovePlanResponse(true, 1, "space", "space", "/repo/topic", "/repo", "topic", 0, false, 0, "plan", now + 60_000, false)
            repo.removeWorktreeIntent("space", requestId, "plan", false, scope, actor, plan)
            assertEquals(1, calls)
            assertEquals(if (scenario == "refused") LaunchIntentState.refused else LaunchIntentState.unknown, journal.get(requestId)!!.state)
            assertEquals("/repo/topic", journal.get(requestId)!!.intent.plannedWorktreePath)
            val second = repo.removeWorktreeIntent("space", nextId, "plan", false, scope, actor, plan)
            if (scenario != "refused") { assertTrue(second is ApiResult.Failure); assertEquals(1, calls) }
            else { assertTrue(second is ApiResult.Success); assertEquals(2, calls); assertEquals(LaunchIntentState.refused, journal.get(nextId)!!.state) }
        }
    }

    @Test
    fun machineHistoryRejectsMalformedMemberIdsBeforeApiDispatch() = runBlocking {
        val context = repository.machineReadContext()!!
        val invalidIds = listOf("peer east", "peer_1", "Upper", "høst", "peer\nhost", "../peer", "a".repeat(64))

        invalidIds.forEach { id ->
            val result = repository.machineHistory(context, id)
            assertTrue("Invalid machine ID must be a local protocol refusal: $id", result is ApiResult.Failure)
            assertEquals(ApiFailure.Protocol("Machine history request is malformed"), (result as ApiResult.Failure).error)
        }
        assertEquals("Malformed history IDs must not reach the API", 0, api.machineHistoryCalls)

        val maximumId = "a" + "z".repeat(62)
        assertTrue(repository.machineHistory(context, maximumId, since = 0) is ApiResult.Success)
        assertEquals(listOf(maximumId), api.machineHistoryIds)
    }

    @Test fun savedMachineRuleUnknownAndAcknowledgementKeepExactServerRoute() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cipher = AgentFixtureCipher()
        val unique = java.util.UUID.randomUUID().toString()
        val registry = EncryptedServerRegistryStore(context, cipher, Json, OriginValidator(),
            context.getSharedPreferences("machine-registry-$unique", Context.MODE_PRIVATE))
        val saved = com.lateapex.collie.domain.SavedServer(com.lateapex.collie.domain.ServerId.random(), "A", connection)
        registry.insert(saved)
        val projection = RegistryServerConnectionStore(registry, saved.id)
        val attempts = EncryptedMachineRuleAttemptStore(context, cipher, Json,
            context.getSharedPreferences("machine-attempts-$unique", Context.MODE_PRIVATE))
        val repo = CollieRepository(api, projection, OriginValidator(), machineRuleAttemptStore = attempts)
        try {
            authorizeWrites(repo)
            val actor = repo.machineReadContext()!!
            val route = actor.savedServerCustodyRoute()!!
            // Deliberately equal credential/content metadata; only saved ID distinguishes B.
            val sibling = route.copy(serverId = com.lateapex.collie.domain.ServerId.random())
            val prior = MachineRuleAttempt("b".repeat(32), route.ownerHash, route.credentialIncarnation,
                "peer-east", "a".repeat(64), "5", savedServerRoute = sibling)
            assertEquals(MachineRuleAttemptReservation.Reserved, attempts.reserve(sibling, prior) { it() })
            assertTrue(attempts.finishLive(sibling, prior.attemptId))
            assertTrue(attempts.markUnknown(sibling, prior.attemptId))
            api.machineRuleResult = ApiResult.Failure(ApiFailure.Network("reply lost after dispatch"))
            assertTrue(repo.replaceMachineAlerts(actor, "peer-east", MachineAlerts(), "5", "a".repeat(64),
                "0123456789abcdef0123456789abcdef", "a".repeat(32), null) is ApiResult.Failure)
            assertEquals(1, api.machineRuleCalls)
            val owned = repo.machineRuleAttempts(actor)!!.single()
            assertEquals(route, owned.savedServerRoute)
            assertEquals(MachineRuleAttemptState.unknown, owned.state)
            assertFalse(repo.acknowledgeMachineRuleAttempt(actor, prior))
            assertFalse(repo.markMachineRuleAttemptUnknown(actor, prior.attemptId))
            assertTrue(repo.acknowledgeMachineRuleAttempt(actor, owned))
            assertTrue(repo.machineRuleAttempts(actor)!!.isEmpty())
            assertEquals(listOf(prior.attemptId), attempts.unresolved(sibling)!!.map { it.attemptId })
        } finally { repo.dispose(); projection.close() }
    }

    @Test
    fun machineRuleWriteUsesCurrentUnscopedPairedActorAndRefusesAfterReplacement() = runBlocking {
        val (rulesRepository, rulesStore) = machineRuleRepository()
        authorizeWrites(rulesRepository)
        val context = rulesRepository.machineReadContext()!!
        val extensionObject = Json.parseToJsonElement("""{"future":{"mode":"hold"}}""").jsonObject
        val success = MachineRuleWriteResponse(
            alerts = MachineAlerts(cpu = com.lateapex.collie.network.MachineAlertRule(.9, 10)),
            rulesRevision = "6", machineIncarnation = "a".repeat(64), extensions = extensionObject,
        )
        api.machineRuleResult = ApiResult.Success(success, 200)
        val result = rulesRepository.replaceMachineAlerts(
            context, "peer-east", success.alerts!!, "5", "a".repeat(64), "0123456789abcdef0123456789abcdef", "a".repeat(32), extensionObject,
        )
        assertTrue(result is ApiResult.Success)
        assertEquals(1, api.machineRuleCalls)
        assertEquals("peer-east", api.machineRuleMachineId)
        assertEquals("5", api.machineRuleRevision)
        assertEquals("a".repeat(64), api.machineRuleIncarnation)
        assertEquals(extensionObject, api.machineRuleExtensions)
        assertEquals("token", api.machineRuleToken)

        rulesStore.save(Connection(connection.origin, "replacement", "replacement-token"))
        val retired = rulesRepository.replaceMachineAlerts(
            context, "peer-east", MachineAlerts(), "6", "a".repeat(64), "1123456789abcdef0123456789abcdef", "b".repeat(32), extensionObject,
        )
        assertTrue(retired is ApiResult.Failure)
        assertEquals("Replacement actor cannot dispatch a stale rule write", 1, api.machineRuleCalls)
    }

    @Test
    fun machineRuleWriteRequiresWriteGateAndUnscopedCurrentReadActor() = runBlocking {
        val (rulesRepository, _) = machineRuleRepository()
        val unverified = rulesRepository.machineReadContext()!!
        val denied = rulesRepository.replaceMachineAlerts(
            unverified, "peer-east", MachineAlerts(), "1", "a".repeat(64), "0123456789abcdef0123456789abcdef", "a".repeat(32), null,
        )
        assertTrue(denied is ApiResult.Failure)
        assertEquals("Device write authority must be current before a rule POST", 0, api.machineRuleCalls)

        authorizeWrites(rulesRepository)
        rulesRepository.selectScope(Scope(host = "peer-east", session = "work"))
        val scoped = rulesRepository.readContext(Scope(host = "peer-east", session = "work"), null)!!
        val wrongScope = rulesRepository.replaceMachineAlerts(
            scoped, "peer-east", MachineAlerts(), "1", "a".repeat(64), "1123456789abcdef0123456789abcdef", "b".repeat(32), null,
        )
        assertTrue(wrongScope is ApiResult.Failure)
        assertEquals("Machine rules remain lead-owned and unscoped", 0, api.machineRuleCalls)
    }

    @Test
    fun machineRuleWriteRequiresDurableOriginalConnectionIncarnation() = runBlocking {
        api.snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
        val noDurableWitness = CollieRepository(api, FakeStore(connection), OriginValidator(),
            machineRuleAttemptStore = FakeMachineRuleAttemptStore())
        assertTrue(noDurableWitness.snapshot() is ApiResult.Success)
        val context = noDurableWitness.machineReadContext()!!
        val result = noDurableWitness.replaceMachineAlerts(
            context, "peer-east", MachineAlerts(), "1", "a".repeat(64),
            "0123456789abcdef0123456789abcdef", "a".repeat(32), null,
        )
        assertTrue("A volatile actor cannot reserve persistent one-shot custody", result is ApiResult.Failure)
        assertEquals(0, api.machineRuleCalls)
    }

    @Test
    fun uncertainRuleDeliveryRetainsOriginalAttemptAndDoesNotRetry() = runBlocking {
        val (rulesRepository, _, attempts) = machineRuleRepository()
        authorizeWrites(rulesRepository)
        val context = rulesRepository.machineReadContext()!!
        api.machineRuleResult = ApiResult.Failure(ApiFailure.Network("connection closed after delivery"))

        val result = rulesRepository.replaceMachineAlerts(
            context, "peer-east", MachineAlerts(), "5", "a".repeat(64),
            "0123456789abcdef0123456789abcdef", "a".repeat(32), null,
        )

        assertTrue(result is ApiResult.Failure)
        assertEquals(1, api.machineRuleCalls)
        val unresolved = attempts.unresolved(context.custodyOwner.storageIdentity, context.connectionIncarnation!!, "peer-east")!!
        assertEquals(1, unresolved.size)
        assertEquals(MachineRuleAttemptState.unknown, unresolved.single().state)
    }

    @Test
    fun invalidHttpSuccessCannotSettleOriginalRuleAttempt() = runBlocking {
        val (rulesRepository, _, attempts) = machineRuleRepository()
        authorizeWrites(rulesRepository)
        val context = rulesRepository.machineReadContext()!!
        val malformedSuccess = MachineRuleWriteResponse(
            alerts = MachineAlerts(cpu = com.lateapex.collie.network.MachineAlertRule(1.2, 10)),
            rulesRevision = "6",
            machineIncarnation = "a".repeat(64),
        )
        api.machineRuleResult = ApiResult.Success(malformedSuccess, 200)

        val result = rulesRepository.replaceMachineAlerts(
            context, "peer-east", MachineAlerts(), "5", "a".repeat(64),
            "0123456789abcdef0123456789abcdef", "a".repeat(32), null,
        )

        assertTrue("Repository preserves the malformed transport result for protocol handling", result is ApiResult.Success)
        assertEquals(1, api.machineRuleCalls)
        val unresolved = attempts.unresolved(context.custodyOwner.storageIdentity, context.connectionIncarnation!!, "peer-east")!!
        assertEquals("An invalid 200 response cannot clear the durable uncertainty marker", 1, unresolved.size)
        assertEquals(MachineRuleAttemptState.unknown, unresolved.single().state)
    }

    @Test
    fun machineRuleWriteHeldAcrossPairingReplacementCannotCertifyOrRetryOldActor() = runBlocking {
        val (rulesRepository, rulesStore) = machineRuleRepository()
        authorizeWrites(rulesRepository)
        val context = rulesRepository.machineReadContext()!!
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.machineRuleEntered = entered
        api.machineRuleGate = release
        val pending = async {
            rulesRepository.replaceMachineAlerts(
                context, "peer-east", MachineAlerts(), "5", "a".repeat(64), "0123456789abcdef0123456789abcdef", "a".repeat(32), null,
            )
        }
        entered.await()
        rulesStore.save(Connection(connection.origin, "replacement", "replacement-token"))
        release.complete(Unit)
        assertTrue(pending.await() is ApiResult.Failure)
        assertTrue(rulesRepository.isActorRetired(context))
        assertEquals("An in-flight old-owner response is not retried", 1, api.machineRuleCalls)
        assertEquals("token", api.machineRuleToken)
    }

    @Test
    fun processInspectionRequiresPositiveScopedMuxCapability() = runBlocking {
        val address = PaneAddress(Scope(host = "desk", session = "work"), "w1:p1")
        api.configResult = ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = emptyMap())), 200)
        val unsupported = repository.paneProcesses(address)
        assertTrue(unsupported is ApiResult.Failure)
        assertEquals(0, api.processCalls)

        api.configResult = ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("paneProcesses" to true))), 200)
        assertTrue(repository.paneProcesses(address) is ApiResult.Success)
        assertEquals(1, api.processCalls)
        assertEquals(address, api.processAddress)
    }

    @Test
    fun writeAuthorityCannotCarryOverToAnotherPairingOnTheSameServer() = runBlocking {
        authorizeWrites()
        assertTrue(repository.writesAllowed())
        store.save(Connection(connection.origin, "other phone", "different-token"))
        assertFalse(repository.writesAllowed())
        assertTrue(repository.reply(PaneAddress(paneId = "w1:p1"), "must not send") is ApiResult.Failure)
        assertEquals(0, api.replyCalls)
        repository.snapshot()
        assertTrue(repository.writesAllowed())
    }

    @Test fun guardedPairRefusesBeforeDispatchWithoutChangingOriginalProfile() = runBlocking {
        ExplicitSavedPairingFixture(api).use { f ->
            val original = f.insert(connection)
            val before = f.registry.capture()
            val input = f.input(connection, ServerPairingMode.Repair(original.serverId))
            val repair = f.service.captureRepair(original.serverId)!!
            assertEquals(PairingPrepareResult.Stale, f.prepare(input, repair) { false })
            assertEquals(0, api.pairCalls)
            assertEquals(before, f.registry.capture())
            assertSame(connection, f.registry.find(original.serverId)!!.connection)
        }
    }

    @Test fun guardedPairCommitsOnlyTheOriginalSnapshotAndDoesNotRejectItsOwnTransition() = runBlocking {
        ExplicitSavedPairingFixture(api).use { f ->
            val original = f.insert(connection)
            val repair = f.service.captureRepair(original.serverId)!!
            val input = f.input(connection, ServerPairingMode.Repair(original.serverId))
            val prepared = (f.prepare(input, repair) as PairingPrepareResult.Ready).prepared
            api.pairAction = { ApiResult.Success(PairResult.Paired("fresh-fixture-token", "fixture"), 200) }
            assertEquals(PairingNetworkResult.Paired, f.service.pair(prepared, input) { true })
            val result = f.service.commit(prepared) { true } as PairingSaveResult.Saved
            val current = f.registry.find(original.serverId)!!
            assertEquals(original.serverId, result.serverId)
            assertEquals(1, api.pairCalls)
            assertEquals("fresh-fixture-token", current.connection!!.token)
            assertEquals(original.credentialRevision + 1, current.credentialRevision)
            assertNotEquals(original.credentialIncarnationId, current.credentialIncarnationId)
        }
    }

    @Test fun guardedPairAdmissionRetiredDuringHttpCannotPersistOrClaimSuccess() = runBlocking {
        ExplicitSavedPairingFixture(api).use { f ->
            val original = f.insert(connection)
            val before = f.registry.capture()
            val input = f.input(connection, ServerPairingMode.Repair(original.serverId))
            val prepared = (f.prepare(input, f.service.captureRepair(original.serverId)) as PairingPrepareResult.Ready).prepared
            var admitted = true
            api.pairAction = { admitted = false; ApiResult.Success(PairResult.Paired("late-fixture-token", "fixture"), 200) }
            assertEquals(PairingNetworkResult.Stale, f.service.pair(prepared, input) { admitted })
            assertEquals(PairingSaveResult.Stale, f.service.commit(prepared) { admitted })
            assertEquals(1, api.pairCalls)
            assertEquals(before, f.registry.capture())
            assertSame(connection, f.registry.find(original.serverId)!!.connection)
            assertEquals(1, f.service.uncertainAttempts().size)
            assertEquals(0, api.revokeCalls)
        }
    }

    @Test fun guardedPairLateResponseCannotReplaceSuccessorOrClaimPairingSuccess() = runBlocking {
        ExplicitSavedPairingFixture(api).use { f ->
            val original = f.insert(connection)
            val input = f.input(connection, ServerPairingMode.Repair(original.serverId))
            val prepared = (f.prepare(input, f.service.captureRepair(original.serverId)) as PairingPrepareResult.Ready).prepared
            val successor = Connection(connection.origin, "successor", "successor-fixture-token")
            api.pairAction = {
                assertTrue(f.registry.replaceCredential(f.witness(original), successor) is RegistryMutationResult.Committed)
                ApiResult.Success(PairResult.Paired("late-fixture-token", "fixture"), 200)
            }
            assertEquals(PairingNetworkResult.Paired, f.service.pair(prepared, input) { true })
            assertTrue(f.service.commit(prepared) { true } is PairingSaveResult.Conflict)
            assertEquals(1, api.pairCalls)
            assertSame(successor, f.registry.find(original.serverId)!!.connection)
            assertEquals(original.credentialRevision + 1, f.registry.find(original.serverId)!!.credentialRevision)
        }
    }

    @Test fun heldCandidateHealthCannotReplaceCommittedBOrAnEmptyAbaRevision() = runBlocking {
        for (aba in listOf(false, true)) ExplicitSavedPairingFixture(api).use { f ->
            val before = f.registry.capture()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            var healthCalls = 0
            val heldApi = object : CollieApi by api {
                override suspend fun health(candidate: Connection): ApiResult<HealthResponse> {
                    healthCalls++; assertNull(candidate.token); entered.complete(Unit); release.await()
                    return ApiResult.Success(HealthResponse(true, "1.0", false, "bridge"), 200)
                }
            }
            val candidate = Connection(connection.origin, connection.label, null)
            val id = com.lateapex.collie.domain.ServerId.random()
            val pending = async {
                assertTrue(heldApi.health(candidate) is ApiResult.Success)
                f.registry.insertAtRevision(before.registryRevision, com.lateapex.collie.domain.SavedServer(id, "candidate", candidate))
            }
            try {
                entered.await()
                val b = f.insert(Connection(CollieOrigin("https://successor.example/"), "B", "B-private-token"))
                if (aba) assertTrue(f.registry.remove(f.witness(b)) is RegistryMutationResult.Committed)
                val current = f.registry.capture()
                assertTrue(current.registryRevision > before.registryRevision)
                release.complete(Unit)
                assertTrue(pending.await() is RegistryMutationResult.Conflict)
                assertEquals(1, healthCalls); assertEquals(0, api.pairCalls)
                assertEquals(current, f.registry.capture())
                assertNull(f.registry.find(id))
                if (aba) assertTrue(current.records.isEmpty()) else assertSame(b.connection, current.find(b.serverId)!!.connection)
            } finally { release.complete(Unit) }
        }
    }

    @Test fun preparingFreshCandidateDoesNotCreateReadOnlyRuntimeAuthority() {
        ExplicitSavedPairingFixture(api).use { f ->
            val before = f.registry.capture()
            val input = f.input(connection)
            val prepared = (f.prepare(input) as PairingPrepareResult.Ready).prepared
            assertEquals(before, f.registry.capture())
            assertTrue(f.registry.capture().records.isEmpty())
            assertEquals(0, api.pairCalls)
            f.service.cancel(prepared)
            assertEquals(PairingSaveResult.Stale, f.service.commit(prepared) { true })
            assertEquals(before, f.registry.capture())
        }
    }

    @Test fun emptySavedRegistryHeldPairRetainsUncertaintyWithoutReplayingAfterForeignCommit() = runBlocking {
        for (aba in listOf(false, true)) ExplicitSavedPairingFixture(api).use { f ->
            val originalRevision = f.registry.capture().registryRevision
            val admitted = { f.registry.capture().registryRevision == originalRevision }
            val input = f.input(connection)
            val prepared = (f.prepare(input) as PairingPrepareResult.Ready).prepared
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val beforeCalls = api.pairCalls
            api.pairAction = { entered.complete(Unit); release.await(); ApiResult.Success(PairResult.Paired("A-late-token", "phone"), 200) }
            val pending = async { f.service.pair(prepared, input, admitted) }
            try {
                entered.await()
                val b = f.insert(Connection(CollieOrigin("https://successor.example/"), "B", "B-private-token"))
                if (aba) f.registry.remove(f.witness(b))
                val current = f.registry.capture()
                release.complete(Unit)
                assertEquals(PairingNetworkResult.Stale, pending.await())
                assertEquals(PairingSaveResult.Stale, f.service.commit(prepared, admitted))
                assertEquals(1, f.service.uncertainAttempts().size)
                assertEquals(beforeCalls + 1, api.pairCalls)
                assertEquals(0, api.revokeCalls)
                assertEquals(current, f.registry.capture())
                assertTrue(f.service.commit(prepared) { true } !is PairingSaveResult.Saved)
                assertEquals(beforeCalls + 1, api.pairCalls)
            } finally { release.complete(Unit) }
        }
    }

    @Test fun staleAndUnsupportedPreparedPairingProofRefusesBeforeDispatch() = runBlocking {
        ExplicitSavedPairingFixture(api).use { f ->
            val input = f.input(connection)
            val prepared = (f.prepare(input) as PairingPrepareResult.Ready).prepared
            f.service.cancel(prepared)
            val stale = PreparedServerPairing(java.util.UUID.randomUUID().toString())
            assertEquals(PairingNetworkResult.Stale, f.service.pair(prepared, input) { true })
            assertEquals(PairingNetworkResult.Stale, f.service.pair(stale, input) { true })
            assertEquals(PairingSaveResult.Stale, f.service.commit(stale) { true })
            assertEquals(0, api.pairCalls)
            assertTrue(f.registry.capture().records.isEmpty())
        }
    }

    @Test fun emptySavedRegistryPairSuccessfulCasPublishesOnlyExactCommittedSuccessor() = runBlocking {
        ExplicitSavedPairingFixture(api).use { f ->
            val before = f.registry.capture()
            val input = f.input(connection)
            val prepared = (f.prepare(input) as PairingPrepareResult.Ready).prepared
            api.pairAction = { ApiResult.Success(PairResult.Paired("A-paired-token", "paired-A"), 200) }
            assertEquals(PairingNetworkResult.Paired, f.service.pair(prepared, input) { true })
            val result = f.service.commit(prepared) { true } as PairingSaveResult.Saved
            val current = f.registry.capture()
            assertEquals((input.mode as ServerPairingMode.Add).serverId, result.serverId)
            assertEquals("A-paired-token", current.find(result.serverId)!!.connection!!.token)
            assertEquals(before.registryRevision + 1, current.registryRevision)
            assertEquals(result.credentialIncarnation, current.find(result.serverId)!!.credentialIncarnationId)
            assertEquals(PairingSaveResult.Stale, f.service.commit(prepared) { true })
            assertEquals(1, api.pairCalls)
        }
    }

    @Test fun emptySavedRegistryPersistenceFailureKeepsOriginalEmptyAndNeverReplaysRegistration() = runBlocking {
        val delegate = AgentFixtureCipher()
        var fail = false
        val cipher = object : SecretCipher by delegate {
            override fun encrypt(plaintext: ByteArray): CipherEnvelope {
                check(!fail) { "controlled storage failure" }; return delegate.encrypt(plaintext)
            }
        }
        ExplicitSavedPairingFixture(api, cipher).use { f ->
            val before = f.registry.capture()
            val input = f.input(connection)
            val prepared = (f.prepare(input) as PairingPrepareResult.Ready).prepared
            api.pairAction = { fail = true; ApiResult.Success(PairResult.Paired("A-remote-token", "phone"), 200) }
            assertEquals(PairingNetworkResult.Paired, f.service.pair(prepared, input) { true })
            val result = f.service.commit(prepared) { true }
            assertTrue(result is PairingSaveResult.LocalSaveFailed)
            assertEquals(1, api.pairCalls)
            assertEquals(0, api.revokeCalls)
            assertEquals(before, f.registry.capture())
            assertTrue(f.registry.capture().records.isEmpty())
            assertEquals(1, f.service.uncertainAttempts().size)
        }
    }

    @Test fun oversizedDeviceLabelIsRejectedBeforePairing() {
        ExplicitSavedPairingFixture(api).use { f ->
            val input = f.input(connection).copy(deviceLabel = "x".repeat(49))
            assertTrue(f.prepare(input) is PairingPrepareResult.Refused)
            assertEquals(0, api.pairCalls)
            assertTrue(f.registry.capture().records.isEmpty())
        }
    }

    @Test
    fun etagAndBodyAreReusedOnlyForTheExactScopedPane() = runBlocking {
        val desk = PaneAddress(Scope(host = "desk", session = "work"), "w1:p1")
        val laptop = PaneAddress(Scope(host = "laptop", session = "work"), "w1:p1")

        val first = repository.readPane(desk) as ApiResult.Success
        val unchanged = repository.readPane(desk) as ApiResult.Success
        repository.readPane(laptop)

        assertFalse(first.value.notModified)
        assertTrue(unchanged.value.notModified)
        assertEquals("screen-desk", unchanged.value.pane.text)
        assertEquals(listOf(null, "\"desk\"", null), api.paneEtags)
    }

    @Test
    fun aConsumerCanRequireItsOwnFreshBodyFromAnExistingSharedPaneCache() = runBlocking {
        val pane = PaneAddress(paneId = "w1:p1")
        val first = repository.readPane(pane) as ApiResult.Success
        val cached = repository.readPane(pane) as ApiResult.Success
        val actor = requireNotNull(repository.readContext(pane.scope, pane.paneId))
        val fresh = repository.readPane(pane, conditional = false, expectedContext = actor) as ApiResult.Success
        assertFalse(first.value.notModified)
        assertTrue(cached.value.notModified)
        assertEquals(304, cached.status)
        assertFalse(fresh.value.notModified)
        assertEquals(200, fresh.status)
        assertEquals(first.value.pane, fresh.value.pane)
        assertEquals(listOf(null, "\"local\"", null), api.paneEtags)
        assertTrue(repository.isCurrent(actor))
    }

    @Test
    fun expectedPaneReadActorCannotBorrowAnotherAddressOrRetiredConnection() = runBlocking {
        val pane = PaneAddress(paneId = "w1:p1")
        repository.selectSubject(pane.scope, pane.paneId)
        val actor = requireNotNull(repository.readContext(pane.scope, pane.paneId))
        assertTrue(repository.readPane(PaneAddress(paneId = "w1:p2"), conditional = false, expectedContext = actor) is ApiResult.Failure)
        assertTrue(repository.readPane(PaneAddress(Scope(host = "other"), pane.paneId), conditional = false, expectedContext = actor) is ApiResult.Failure)
        assertTrue(repository.isCurrent(actor))
        assertTrue(api.paneEtags.isEmpty())
        store.save(Connection(connection.origin, "replacement", "replacement-token"))
        assertTrue(repository.readPane(pane, conditional = false, expectedContext = actor) is ApiResult.Failure)
        assertTrue(api.paneEtags.isEmpty())
    }

    @Test
    fun paneEtagIsNotReusedAcrossDifferentRequestedLineWindows() = runBlocking {
        val pane = PaneAddress(paneId = "w1:p1")

        repository.readPane(pane, lines = 600)
        repository.readPane(pane, lines = 1_000)
        repository.readPane(pane, lines = 1_000)

        assertEquals(listOf(600, 1_000, 1_000), api.paneLines)
        assertEquals(listOf(null, null, "\"local\""), api.paneEtags)
    }

    @Test
    fun hostileBoundedReadMetadataIsRejectedBeforeItCanGrowTheWindow() = runBlocking {
        api.paneValue = PaneReadResponse(
            "w1:p1", "two\nrows", false, 1,
            requestedLines = 600,
            servedLines = 601,
            readableLines = 1_000_000,
            limitReason = "future-unbounded",
        )

        val result = repository.readPane(PaneAddress(paneId = "w1:p1"), lines = 600)

        assertTrue(result is ApiResult.Failure)
        assertEquals(
            ApiFailure.Protocol("Pane read returned inconsistent bounded-read metadata"),
            (result as ApiResult.Failure).error,
        )
    }

    @Test
    fun ambiguousMutationFailureIsReturnedAfterExactlyOneAttempt() = runBlocking {
        authorizeWrites()
        api.replyResult = ApiResult.Failure(
            ApiFailure.Http(502, "submit failed", "reply.not_submitted", textDelivered = true),
        )

        val result = repository.reply(PaneAddress(paneId = "w1:p1"), "hello")

        assertTrue(result is ApiResult.Failure)
        assertEquals(1, api.replyCalls)
        assertTrue(((result as ApiResult.Failure).error as ApiFailure.Http).textDelivered)
    }

    @Test
    fun arbitraryTerminalKeysAreRejectedBeforeTransport() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                authorizeWrites()
                repository.keys(PaneAddress(paneId = "w1:p1"), listOf("raw-escape"))
            }
        }
        assertEquals(0, api.keysCalls)
    }

    @Test
    fun tokenlessConnectionCannotReachEitherWriteTransport() = runBlocking {
        val readOnlyApi = FakeApi()
        val readOnly = CollieRepository(
            readOnlyApi,
            FakeStore(Connection(CollieOrigin("https://collie.example/"), "phone", null)),
            OriginValidator(),
        )

        val reply = readOnly.reply(PaneAddress(paneId = "w1:p1"), "hello")
        val keys = readOnly.keys(PaneAddress(paneId = "w1:p1"), listOf("Enter"))
        val speech = readOnly.transcribe(AudioUpload("audio/mp4", byteArrayOf(1)))

        assertTrue(reply is ApiResult.Failure)
        assertTrue(keys is ApiResult.Failure)
        assertTrue(speech is ApiResult.Failure)
        assertEquals(0, readOnlyApi.replyCalls)
        assertEquals(0, readOnlyApi.keysCalls)
        assertEquals(0, readOnlyApi.transcribeCalls)
    }

    @Test
    fun promptBindingEvidenceReachesBothWriteCalls() = runBlocking {
        authorizeWrites()
        val address = PaneAddress(paneId = "w1:p1")

        repository.reply(address, "hello", expectedPrompt = "prompt region")
        repository.keys(address, listOf("Enter"), expectedPrompt = "prompt region")

        assertEquals("prompt region", api.replyExpectedPrompt)
        assertEquals("prompt region", api.keysExpectedPrompt)
    }

    @Test
    fun pairedTranscriptionCrossesTheWriteBoundaryExactlyOnce() = runBlocking {
        authorizeWrites()
        val result = repository.transcribe(AudioUpload("audio/mp4", byteArrayOf(1, 2)))

        assertEquals("draft", (result as ApiResult.Success).value.text)
        assertEquals(1, api.transcribeCalls)
    }

    @Test
    fun readLevelPreferencePostWorksWithoutTokenButUpdateAndRevokeDoNot() = runBlocking {
        val fake = FakeApi()
        val readOnly = CollieRepository(
            fake,
            FakeStore(Connection(CollieOrigin("https://collie.example/"), "phone", null)),
            OriginValidator(),
        )

        val snooze = readOnly.setNotificationSnooze(null)
        val update = readOnly.startUpdate("1.6.0", major = false)
        val revoke = readOnly.revokeDevice("old phone")

        assertTrue(snooze is ApiResult.Success)
        assertTrue(update is ApiResult.Failure)
        assertTrue(revoke is ApiResult.Failure)
        assertEquals(1, fake.snoozeCalls)
        assertEquals(0, fake.updateCalls)
        assertEquals(0, fake.revokeCalls)
    }

    @Test
    fun updateDismissalUsesPairedDeviceAdmissionAndPreservesExactScope() = runBlocking {
        val result = repository.dismissUpdate("1.8.0", UpdateDismissalScope.CREW)
        assertEquals("1.8.0", (result as ApiResult.Success).value.dismissedCrewVersion)
        assertEquals("1.8.0", api.dismissedVersion)
        assertEquals(UpdateDismissalScope.CREW, api.dismissedScope)
        assertEquals(1, api.dismissCalls)

        val unpairedApi = FakeApi()
        val unpaired = CollieRepository(
            unpairedApi,
            FakeStore(Connection(connection.origin, "phone", null)),
            OriginValidator(),
        )
        assertTrue(unpaired.dismissUpdate("1.8.0", UpdateDismissalScope.OFFER) is ApiResult.Failure)
        assertEquals(0, unpairedApi.dismissCalls)
    }

    @Test
    fun disconnectClearsCredentialScopeAndCachedBodies() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("disconnect-exact-${java.util.UUID.randomUUID()}", Context.MODE_PRIVATE)
        val cipher = TestCipher()
        val committed = EncryptedConnectionStore(context, cipher, Json, OriginValidator(), preferences)
        committed.save(connection)
        val repository = CollieRepository(api, committed, OriginValidator())
        repository.selectScope(Scope("desk", "work"))
        repository.readPane(PaneAddress(Scope("desk", "work"), "w1:p1"))
        val original = repository.readContext()!!
        assertTrue(repository.disconnect(original))
        assertNull(repository.connection.value)
        assertEquals(Scope(), repository.selectedScope.value)
        assertNull(committed.captureCommitted().connection)
        assertNull(EncryptedConnectionStore(context, cipher, Json, OriginValidator(), preferences).captureCommitted().connection)
        assertFalse(repository.isCurrent(original))
        assertEquals(DeviceWriteAuthorization.UNVERIFIED, repository.deviceWriteAuthorization.value)
    }

    @Test
    fun selfRevocationDemotesToReadOnlyWithoutForgettingTheOrigin() {
        repository.demoteToReadOnly()

        assertEquals("https://collie.example/", repository.connection.value?.origin?.value)
        assertEquals("phone", repository.connection.value?.label)
        assertNull(repository.connection.value?.token)
        assertFalse(store.cleared)
        assertEquals(DeviceWriteAuthorization.UNVERIFIED, repository.deviceWriteAuthorization.value)
    }

    @Test
    fun deviceWriteGateFreezesAfterAnUnsuccessfulSnapshot() = runBlocking {
        assertFalse(repository.writesAllowed())
        assertTrue(repository.reply(PaneAddress(paneId = "w1:p1"), "blocked") is ApiResult.Failure)
        assertEquals(0, api.replyCalls)

        api.snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
        repository.snapshot()
        assertEquals(DeviceWriteAuthorization.AUTHORIZED, repository.deviceWriteAuthorization.value)
        assertTrue(repository.writesAllowed())

        api.snapshotFailure = true
        repository.snapshot()
        assertEquals(DeviceWriteAuthorization.UNVERIFIED, repository.deviceWriteAuthorization.value)
        assertFalse(repository.writesAllowed())
    }

    @Test
    fun legacyAndNonEnforcedSnapshotsRemainCompatibleButEnforcedDenialFailsClosed() = runBlocking {
        repository.snapshot()
        assertEquals(DeviceWriteAuthorization.LEGACY_OR_NOT_ENFORCED, repository.deviceWriteAuthorization.value)
        assertTrue(repository.writesAllowed())

        api.snapshotDevice = DeviceAuthorization(enforced = false, device = null, authorized = false)
        repository.snapshot()
        assertTrue(repository.writesAllowed())

        api.snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = false)
        repository.snapshot()
        assertEquals(DeviceWriteAuthorization.DENIED, repository.deviceWriteAuthorization.value)
        assertFalse(repository.writesAllowed())
        assertTrue(repository.startUpdate("1.6.0", major = false) is ApiResult.Failure)
        assertEquals(0, api.updateCalls)
    }

    @Test
    fun pairedHostDiagnosticsUseDeviceReadAdmissionWithoutTerminalWriteAuthority() = runBlocking {
        val readApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = false)
            configResult = ApiResult.Success(BridgeConfigResponse(hostControl = HostControlResponse(capabilities = mapOf(
                "integrations" to true, "agentManifests" to true,
            ))), 200)
        }
        val readOnly = CollieRepository(readApi, FakeStore(connection), OriginValidator())
        assertTrue(readOnly.snapshot() is ApiResult.Success)
        assertFalse(readOnly.writesAllowed())

        assertTrue(readOnly.hostIntegrationStatus() is ApiResult.Success)
        assertTrue(readOnly.agentManifestStatus() is ApiResult.Success)
        assertEquals(1, readApi.integrationStatusCalls)
        assertEquals(1, readApi.manifestStatusCalls)

        val unpairedConnection = Connection(connection.origin, "unpaired", null)
        val unpairedApi = FakeApi().apply {
            configResult = ApiResult.Success(BridgeConfigResponse(hostControl = HostControlResponse(capabilities = mapOf(
                "integrations" to true, "agentManifests" to true,
            ))), 200)
        }
        val unpaired = CollieRepository(unpairedApi, FakeStore(unpairedConnection), OriginValidator())
        assertTrue(unpaired.snapshot() is ApiResult.Success)
        val integrationDenied = unpaired.hostIntegrationStatus() as ApiResult.Failure
        assertEquals("device.not_authorised", (integrationDenied.error as ApiFailure.Http).code)
        val manifestDenied = unpaired.agentManifestStatus() as ApiResult.Failure
        assertEquals("device.not_authorised", (manifestDenied.error as ApiFailure.Http).code)
        assertEquals(0, unpairedApi.integrationStatusCalls)
        assertEquals(0, unpairedApi.manifestStatusCalls)
    }

    @Test
    fun narrowSnapshotsRecoverOnlyTheRequestedSessionAndLocalLeadAlias() = runBlocking {
        val local = PaneSummary("p1", "w1", "work", 1, "t1", "codex", AgentStatus.IDLE, "/repo", false, host = "lead")
        val peer = local.copy(host = "peer", session = "other")
        api.snapshotValue = SnapshotResponse("1.19.0", agents = listOf(local, peer), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), servers = listOf(
            ServerSummary("lead", "Local", true, true, "ok", lastSeenAt = 1),
            ServerSummary("peer", "Peer", false, true, "ok", lastSeenAt = 1),
        ), ts = 1)
        val narrowed = (repository.paneSnapshot(Scope(session = "work")) as ApiResult.Success).value.agents
        assertEquals("work", narrowed[0].session)
        assertNull(narrowed[0].host)
        assertEquals("other", narrowed[1].session)
        assertEquals("peer", narrowed[1].host)
        val explicit = (repository.paneSnapshot(Scope(host = "lead", session = "work")) as ApiResult.Success).value.agents
        assertEquals("lead", explicit[0].host)
        val wide = (repository.snapshot(Scope(viewAll = true)) as ApiResult.Success).value.agents
        assertNull(wide[0].session)
    }

    @Test
    fun expiredReadRevokesLocalWriteAuthorityAndDropsCachedScreens() = runBlocking {
        authorizeWrites()
        val address = PaneAddress(paneId = "p1")
        repository.readPane(address)
        api.paneFailure = ApiFailure.Http(403, "device expired", "pairing.expired", source = com.lateapex.collie.network.FailureSource.COLLIE, factor = com.lateapex.collie.network.FailureFactor.PAIRING)
        assertTrue(repository.readPane(address) is ApiResult.Failure)
        assertFalse(repository.connection.value!!.isPaired)
        assertFalse(repository.writesAllowed())
        api.paneFailure = null
        repository.readPane(address)
        assertNull(api.paneEtags.last())
    }

    @Test
    fun unrelatedForbiddenReadDoesNotErasePairing() = runBlocking {
        authorizeWrites()
        api.paneFailure = ApiFailure.Http(403, "host not allowed", null)
        repository.readPane(PaneAddress(paneId = "p1"))
        assertTrue(repository.connection.value!!.isPaired)
        assertFalse(repository.writesAllowed())
    }

    @Test
    fun unknownServerOutcomeStaysUnknownUntilExplicitSameIdReceiptReplay() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            firstLaunchResponse = ApiResult.Success(
                CreateResponse(ok = false, error = "receipt write failed", code = OUTCOME_UNKNOWN_CODE),
                200,
            )
            replayLaunchResponse = ApiResult.Success(
                CreateResponse(
                    ok = true,
                    pane = CreatedPane("w1:p1", "w1", "repo", "w1:t1", "/repo"),
                ),
                200,
            )
        }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, FakeStore(connection), OriginValidator(), launchIntentStore = intentStore)
        intentRepository.snapshot()
        val requestId = "22222222-2222-4222-8222-222222222222"

        val first = intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)

        assertTrue(first is ApiResult.Success && first.value.code == OUTCOME_UNKNOWN_CODE)
        assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
        assertEquals(1, intentApi.launchCalls)
        assertEquals(1, intentApi.simulatedEffects)

        val replay = intentRepository.retryLaunchIntent(Scope(), requestId)

        assertTrue(replay is ApiResult.Success && replay.value.ok)
        assertEquals(LaunchIntentState.succeeded, intentStore.get(requestId)?.state)
        assertEquals(2, intentApi.launchCalls)
        assertEquals(1, intentApi.simulatedEffects)
        assertEquals(intentApi.launchBodies[0], intentApi.launchBodies[1])
    }

    @Test
    fun oneOffRunFreezesExactLineFolderAndSameIdAcrossUnknownRecovery() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            firstLaunchResponse = ApiResult.Failure(ApiFailure.Network("connection lost after dispatch"))
            replayLaunchResponse = ApiResult.Success(
                CreateResponse(ok = true, pane = CreatedPane("w1:p1", "w1", "repo", "w1:t1", "/work tree")),
                200,
            )
        }
        val store = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, FakeStore(connection), OriginValidator(), launchIntentStore = store)
        val scope = Scope(host = "builder", session = "review")
        intentRepository.selectScope(scope)
        assertTrue(intentRepository.snapshot(scope) is ApiResult.Success)
        val captured = intentRepository.readContext(scope)!!
        val requestId = "9d5ed678-9e2a-4c4b-8f6a-8a1a65c867e2"
        val exactLine = "printf '%s' \"${'$'}HOME/a b\""

        val first = intentRepository.startRunIntent(scope, exactLine, requestId, "/work tree", false, captured)

        assertTrue(first is ApiResult.Failure)
        val saved = store.get(requestId)!!
        assertEquals("launch.run", saved.intent.operation)
        assertEquals(scope.host, saved.intent.host)
        assertEquals(scope.session, saved.intent.session)
        assertEquals(LaunchIntentState.unknown, saved.state)
        assertEquals(exactLine, Json.parseToJsonElement(saved.intent.canonicalBody).jsonObject.getValue("run").jsonPrimitive.content)
        assertEquals("/work tree", Json.parseToJsonElement(saved.intent.canonicalBody).jsonObject.getValue("cwd").jsonPrimitive.content)
        assertEquals(1, intentApi.launchCalls)

        val restartedStore = LaunchIntentStore(context, TestCipher(), Json)
        val restartedRepository = CollieRepository(intentApi, FakeStore(connection), OriginValidator(), launchIntentStore = restartedStore)
        restartedRepository.selectScope(scope)
        assertTrue(restartedRepository.snapshot(scope) is ApiResult.Success)
        val replay = restartedRepository.retryLaunchIntent(scope, requestId)

        assertTrue(replay is ApiResult.Success && replay.value.ok)
        assertEquals(2, intentApi.launchCalls)
        assertEquals(intentApi.launchBodies[0], intentApi.launchBodies[1])
        assertEquals(1, intentApi.simulatedEffects)
        assertEquals(LaunchIntentState.succeeded, restartedStore.get(requestId)?.state)
    }

    @Test
    fun noPromptsRecipeCannotBeReservedUntilExplicitConfirmationIsFrozen() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            val noPromptRecipe = RecipeWire("claude", "Claude", "claude", listOf(RecipeOptionWire("skip", "Skip prompts", "--dangerously-skip-permissions", noPrompts = true)))
            launchersResult = ApiResult.Success(
                LaunchersResponse(
                    emptyList(), "/home/operator",
                    adding = LaunchersAdding(
                        adds = true, freeText = true, run = true, file = "launchers.toml", count = 0, max = 20,
                        recipes = listOf(noPromptRecipe),
                    ),
                ), 200,
            )
            reviewedRecipe = noPromptRecipe
        }
        val store = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, FakeStore(connection), OriginValidator(), launchIntentStore = store)
        assertTrue(intentRepository.snapshot() is ApiResult.Success)
        val id = "d2cb0f41-bf51-419e-8df2-7f85d9e25a4b"
        val body = """{"requestId":"$id","recipe":{"harness":"claude","options":["skip"]}}"""

        val unconfirmed = intentRepository.addLauncherIntent(Scope(), id, body, expectedRecipe = intentApi.reviewedRecipe)

        assertTrue(unconfirmed is ApiResult.Failure)
        assertNull(store.get(id))
        assertEquals(0, intentApi.launcherAddCalls)

        intentApi.launchersResult = ApiResult.Success(
            LaunchersResponse(
                emptyList(), "/home/operator",
                adding = LaunchersAdding(
                    adds = true, freeText = true, run = true, file = "launchers.toml", count = 0, max = 20,
                    recipes = listOf(intentApi.reviewedRecipe!!.copy(binary = "claude-next")),
                ),
            ), 200,
        )
        val changedRecipe = intentRepository.addLauncherIntent(Scope(), id, body, confirmedNoPrompts = true, expectedRecipe = intentApi.reviewedRecipe)
        assertTrue(changedRecipe is ApiResult.Failure)
        assertNull(store.get(id))

        intentApi.launchersResult = ApiResult.Success(
            LaunchersResponse(emptyList(), "/home/operator", adding = LaunchersAdding(
                true, true, true, "launchers.toml", 0, 20, listOf(intentApi.reviewedRecipe!!),
            )), 200,
        )
        val confirmed = intentRepository.addLauncherIntent(Scope(), id, body, confirmedNoPrompts = true, expectedRecipe = intentApi.reviewedRecipe)

        assertTrue(confirmed is ApiResult.Success && confirmed.value.ok)
        assertTrue(store.get(id)?.intent?.confirmedNoPrompts == true)
        assertEquals("launcher.add", store.get(id)?.intent?.operation)
        assertEquals(1, intentApi.launcherAddCalls)
    }

    @Test
    fun noPromptsRunRequiresFreshCheckAndStoresExplicitConsent() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            launchCheckResult = ApiResult.Success(LaunchCheckResponse(ok = true, noPrompts = true), 200)
            firstLaunchResponse = ApiResult.Success(
                CreateResponse(ok = true, pane = CreatedPane("w1:p1", "w1", "repo", "w1:t1", "/repo")), 200,
            )
        }
        val store = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, FakeStore(connection), OriginValidator(), launchIntentStore = store)
        assertTrue(intentRepository.snapshot() is ApiResult.Success)
        val id = "b45a2b12-8a76-4a14-9e1e-9903da62da0e"
        val run = "agent --dangerously-skip-permissions"

        val unconfirmed = intentRepository.startRunIntent(Scope(), run, id, confirmedNoPrompts = false)

        assertTrue(unconfirmed is ApiResult.Failure)
        assertNull(store.get(id))
        assertEquals(0, intentApi.launchCalls)

        val confirmed = intentRepository.startRunIntent(Scope(), run, id, confirmedNoPrompts = true)

        assertTrue(confirmed is ApiResult.Success && confirmed.value.ok)
        assertTrue(store.get(id)?.intent?.confirmedNoPrompts == true)
        assertEquals(1, intentApi.launchCalls)
    }

    @Test
    fun legacyLaunchLostResponseRemainsDurableUnknownAndCannotBeReplayedOrReplaced() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            legacyLaunchResponse = ApiResult.Failure(ApiFailure.Network("response lost after dispatch"))
        }
        val requestId = "91919191-9191-4191-8191-919191919191"
        val firstStore = LaunchIntentStore(context, TestCipher(), Json)
        val firstRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = firstStore)
        assertTrue(firstRepository.snapshot(Scope(host = "builder", session = "review")) is ApiResult.Success)

        val first = firstRepository.startLegacyLaunchInitial(
            Scope(host = "builder", session = "review"), "codex --resume", requestId, "/srv/repo", false,
        )

        assertTrue(first is ApiResult.Failure)
        assertEquals(1, intentApi.legacyLaunchCalls)
        assertEquals(listOf("codex --resume"), intentApi.legacyLaunchCommands)
        assertEquals(LaunchIntentState.unknown, firstStore.get(requestId)?.state)
        assertEquals(LaunchIntentReceiptMode.legacyInitialOnly, firstStore.get(requestId)?.intent?.receiptMode)

        val recreatedStore = LaunchIntentStore(context, TestCipher(), Json)
        val recreatedRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = recreatedStore)
        assertTrue(recreatedRepository.snapshot(Scope(host = "builder", session = "review")) is ApiResult.Success)
        assertEquals(1, recreatedRepository.unresolvedLaunchIntents(Scope(host = "builder", session = "review")).size)
        assertTrue(recreatedRepository.retryLaunchIntent(Scope(host = "builder", session = "review"), requestId) is ApiResult.Failure)
        assertTrue(recreatedRepository.startLegacyLaunchInitial(
            Scope(host = "builder", session = "review"), "codex --resume", "92929292-9292-4292-8292-929292929292", "/srv/repo", false,
        ) is ApiResult.Failure)
        assertEquals("The legacy endpoint is never retried with a new identity", 1, intentApi.legacyLaunchCalls)
    }

    @Test
    fun workspaceBranchIntentSurvivesRepositoryRecreationAndReplaysExactTargetBody() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            firstWorktreeResponse = ApiResult.Success(WorktreeOpenResponse(ok = false, code = OUTCOME_UNKNOWN_CODE), 200)
            replayWorktreeResponse = ApiResult.Success(WorktreeOpenResponse(ok = true, pane = CreatedPane("w1:p1", "w1", "repo", "w1:t1", "/repo")), 200)
        }
        val requestId = "66666666-6666-4666-8666-666666666666"
        val firstStore = LaunchIntentStore(context, TestCipher(), Json)
        val firstRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = firstStore)
        assertTrue(firstRepository.snapshot() is ApiResult.Success)

        val first = firstRepository.createWorkspaceWorktreeIntent(Scope(), "workspace-opaque-7", "feature/native", requestId)

        assertTrue(first is ApiResult.Success && first.value.code == OUTCOME_UNKNOWN_CODE)
        val uncertain = firstStore.get(requestId)!!
        assertEquals(LaunchIntentState.unknown, uncertain.state)
        assertEquals("worktree.create", uncertain.intent.operation)
        assertEquals("workspace-opaque-7", uncertain.intent.targetIdentity)
        assertEquals(ReserveIntentResult.Mismatch, firstStore.reserve(uncertain.intent.copy(targetIdentity = "workspace-other")))
        assertEquals(1, intentApi.worktreeCalls)
        assertEquals(1, intentApi.worktreeEffects)

        val restartedStore = LaunchIntentStore(context, TestCipher(), Json)
        val restartedRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = restartedStore)
        assertTrue(restartedRepository.snapshot() is ApiResult.Success)
        val replay = restartedRepository.retryWorktreeIntent(Scope(), requestId)

        assertTrue(replay is ApiResult.Success && replay.value.ok)
        assertEquals(2, intentApi.worktreeCalls)
        assertEquals(1, intentApi.worktreeEffects)
        assertEquals(listOf("workspace-opaque-7", "workspace-opaque-7"), intentApi.worktreeTargets)
        assertEquals(intentApi.worktreeBodies[0], intentApi.worktreeBodies[1])
        assertEquals(requestId, Json.parseToJsonElement(intentApi.worktreeBodies[1]).jsonObject.getValue("requestId").jsonPrimitive.content)
        assertEquals(LaunchIntentState.succeeded, restartedStore.get(requestId)?.state)
    }

    @Test(timeout = 30_000)
    fun rejectedReplayCannotResolveOriginalUnknownAcrossAllCreationRoutes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val actions = listOf("launch", "worktreeAt", "workspaceBranch", "launcherAdd")
        for ((index, action) in actions.withIndex()) {
            context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
            val requestId = "abababab-abab-4bab-8bab-${"%012d".format(index + 1)}"
            val refusalCode = when (action) {
                "launch" -> "launch.request_mismatch"
                "worktreeAt" -> "launch.not_allowlisted"
                "launcherAdd" -> "launcher.invalid_recipe"
                else -> "worktree.invalid_branch"
            }
            val refusal = ApiResult.Failure(ApiFailure.Http(
                409,
                "the deliberate retry was refused",
                refusalCode,
                source = com.lateapex.collie.network.FailureSource.COLLIE,
                factor = com.lateapex.collie.network.FailureFactor.UNKNOWN,
            ))
            val launchRefusal = ApiResult.Failure(ApiFailure.Http(
                409,
                "the deliberate retry was refused",
                refusalCode,
                source = com.lateapex.collie.network.FailureSource.COLLIE,
                factor = com.lateapex.collie.network.FailureFactor.UNKNOWN,
            ))
            val intentApi = FakeApi().apply {
                snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
                firstLaunchResponse = ApiResult.Failure(ApiFailure.Network("original response was lost"))
                replayLaunchResponse = launchRefusal
                firstWorktreeResponse = ApiResult.Failure(ApiFailure.Network("original response was lost"))
                replayWorktreeResponse = refusal
                firstWorktreeAtResponse = ApiResult.Failure(ApiFailure.Network("original response was lost"))
                replayWorktreeAtResponse = refusal
                firstLauncherAddResponse = ApiResult.Failure(ApiFailure.Network("original response was lost"))
                replayLauncherAddResponse = ApiResult.Failure(ApiFailure.Http(
                    409, "the deliberate retry was refused", refusalCode,
                    source = com.lateapex.collie.network.FailureSource.COLLIE,
                    factor = com.lateapex.collie.network.FailureFactor.UNKNOWN,
                ))
            }
            val intentStore = LaunchIntentStore(context, TestCipher(), Json)
            val repository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
            assertTrue(repository.snapshot() is ApiResult.Success)

            val first = when (action) {
                "launch" -> repository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
                "worktreeAt" -> repository.createWorktreeAtIntent(
                    Scope(), "/repo", "feature/retry", StartTarget(shell = true), requestId, confirmedNoPrompts = false,
                )
                "workspaceBranch" -> repository.createWorkspaceWorktreeIntent(Scope(), "workspace-retry", "feature/retry", requestId)
                else -> repository.addLauncherIntent(
                    Scope(), requestId,
                    "{\"requestId\":\"$requestId\",\"recipe\":{\"harness\":\"claude\",\"options\":[]}}",
                )
            }
            assertTrue("$action original request must have an ambiguous transport result", first is ApiResult.Failure)
            assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)

            val retry = when (action) {
                "launch" -> repository.retryLaunchIntent(Scope(), requestId)
                "launcherAdd" -> repository.retryAddedLauncherIntent(Scope(), requestId)
                else -> repository.retryWorktreeIntent(Scope(), requestId)
            }
            assertTrue("$action retry should report its refusal", retry is ApiResult.Failure)
            assertEquals(refusalCode, ((retry as ApiResult.Failure).error as ApiFailure.Http).code)
            assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)

            // The canonical response handler freezes writes after an HTTP refusal. Restore only
            // current read authority before asserting that the unresolved journal independently
            // blocks a replacement ID.
            assertTrue("$action current authority read should recover", repository.snapshot() is ApiResult.Success)
            assertTrue(repository.writesAllowed())

            val freshId = "bcbcbcbc-bcbc-4cbc-8cbc-${"%012d".format(index + 1)}"
            val fresh = when (action) {
                "launch" -> repository.startLaunchIntent(Scope(), StartTarget(shell = true), freshId, confirmedNoPrompts = false)
                "worktreeAt" -> repository.createWorktreeAtIntent(
                    Scope(), "/repo", "feature/fresh", StartTarget(shell = true), freshId, confirmedNoPrompts = false,
                )
                "workspaceBranch" -> repository.createWorkspaceWorktreeIntent(Scope(), "workspace-retry", "feature/fresh", freshId)
                else -> repository.addLauncherIntent(
                    Scope(), freshId,
                    "{\"requestId\":\"$freshId\",\"recipe\":{\"harness\":\"claude\",\"options\":[{\"name\":\"fresh\"}]}}",
                )
            }
            assertEquals("launch.unresolved_intent", ((fresh as ApiResult.Failure).error as ApiFailure.Http).code)
            assertNull(intentStore.get(freshId))
            assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
            when (action) {
                "launch" -> {
                    assertEquals(2, intentApi.launchCalls)
                    assertEquals(1, intentApi.simulatedEffects)
                }
                "worktreeAt" -> {
                    assertEquals(2, intentApi.worktreeAtCalls)
                    assertEquals(1, intentApi.worktreeAtEffects)
                }
                "launcherAdd" -> {
                    assertEquals(2, intentApi.launcherAddCalls)
                    assertEquals(1, intentApi.launcherAddEffects)
                }
                else -> {
                    assertEquals(2, intentApi.worktreeCalls)
                    assertEquals(1, intentApi.worktreeEffects)
                }
            }
        }
    }

    @Test
    fun malformedLauncherSuccessKeepsTheSameIntentUnknownUntilDeliberateReplay() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val api = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            firstLauncherAddResponse = ApiResult.Failure(ApiFailure.Protocol("Malformed launcher add response"))
        }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val repository = CollieRepository(api, store, OriginValidator(), launchIntentStore = intentStore)
        assertTrue(repository.snapshot() is ApiResult.Success)

        val requestId = "9a9a9a9a-9a9a-4a9a-8a9a-9a9a9a9a9a9a"
        val body = """{"requestId":"$requestId","recipe":{"harness":"claude","options":[]}}"""
        val first = repository.addLauncherIntent(Scope(), requestId, body)
        assertTrue(first is ApiResult.Failure && (first.error as ApiFailure.Protocol).message.contains("Malformed launcher"))
        assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
        assertEquals(1, api.launcherAddCalls)
        assertEquals(1, api.launcherAddEffects)

        // The malformed 200 freezes writes. An explicit fresh admitted read restores current authority,
        // but it cannot clear the uncertain request or authorize a new ID.
        assertTrue(repository.snapshot() is ApiResult.Success)

        val replacementId = "abababab-abab-4bab-8bab-abababababab"
        val replacement = repository.addLauncherIntent(
            Scope(), replacementId,
            """{"requestId":"$replacementId","recipe":{"harness":"claude","options":[]}}""",
        )
        assertEquals("launch.unresolved_intent", ((replacement as ApiResult.Failure).error as ApiFailure.Http).code)
        assertNull(intentStore.get(replacementId))
        assertEquals(1, api.launcherAddCalls)

        val retry = repository.retryAddedLauncherIntent(Scope(), requestId)
        assertTrue(retry is ApiResult.Success && retry.value.ok)
        assertEquals(2, api.launcherAddCalls)
        assertEquals(1, api.launcherAddEffects)
        assertEquals(LaunchIntentState.succeeded, intentStore.get(requestId)?.state)
    }

    @Test(timeout = 30_000)
    fun writeFreezeDuringUnknownRetryPreservesOriginalUnknownAcrossAllCreationRoutes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val actions = listOf("launch", "worktreeAt", "workspaceBranch", "launcherAdd")
        for ((index, action) in actions.withIndex()) {
            context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
            val requestId = "cdcdcdcd-cdcd-4dcd-8dcd-${"%012d".format(index + 1)}"
            val intentApi = FakeApi().apply {
                snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
                firstLaunchResponse = ApiResult.Failure(ApiFailure.Network("original response was lost"))
                firstWorktreeResponse = ApiResult.Failure(ApiFailure.Network("original response was lost"))
                firstWorktreeAtResponse = ApiResult.Failure(ApiFailure.Network("original response was lost"))
                firstLauncherAddResponse = ApiResult.Failure(ApiFailure.Network("original response was lost"))
            }
            val intentStore = LaunchIntentStore(context, TestCipher(), Json)
            val repository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
            assertTrue(repository.snapshot() is ApiResult.Success)
            when (action) {
                "launch" -> repository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
                "worktreeAt" -> repository.createWorktreeAtIntent(
                    Scope(), "/repo", "feature/retry", StartTarget(shell = true), requestId, confirmedNoPrompts = false,
                )
                "workspaceBranch" -> repository.createWorkspaceWorktreeIntent(Scope(), "workspace-freeze", "feature/retry", requestId)
                else -> repository.addLauncherIntent(
                    Scope(), requestId,
                    "{\"requestId\":\"$requestId\",\"recipe\":{\"harness\":\"claude\",\"options\":[]}}",
                )
            }
            assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)

            intentApi.configEntered = CompletableDeferred()
            intentApi.configGate = CompletableDeferred()
            val retry = async {
                when (action) {
                    "launch" -> repository.retryLaunchIntent(Scope(), requestId)
                    "launcherAdd" -> repository.retryAddedLauncherIntent(Scope(), requestId)
                    else -> repository.retryWorktreeIntent(Scope(), requestId)
                }
            }
            intentApi.configEntered!!.await()
            intentApi.paneFailure = ApiFailure.Http(
                503,
                "an unrelated ordinary read failed",
                "gateway.unknown",
                source = com.lateapex.collie.network.FailureSource.GATEWAY,
                factor = com.lateapex.collie.network.FailureFactor.UNKNOWN,
            )
            assertTrue(repository.readPane(PaneAddress(paneId = "p1")) is ApiResult.Failure)
            intentApi.configGate!!.complete(Unit)
            assertTrue("$action retry must be refused before another POST", retry.await() is ApiResult.Failure)
            assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
            when (action) {
                "launch" -> assertEquals(1, intentApi.launchCalls)
                "worktreeAt" -> assertEquals(1, intentApi.worktreeAtCalls)
                "launcherAdd" -> assertEquals(1, intentApi.launcherAddCalls)
                else -> assertEquals(1, intentApi.worktreeCalls)
            }

            intentApi.paneFailure = null
            assertTrue(repository.snapshot() is ApiResult.Success)
            val freshId = "dededede-dede-4ede-8ede-${"%012d".format(index + 1)}"
            val fresh = when (action) {
                "launch" -> repository.startLaunchIntent(Scope(), StartTarget(shell = true), freshId, confirmedNoPrompts = false)
                "worktreeAt" -> repository.createWorktreeAtIntent(
                    Scope(), "/repo", "feature/fresh", StartTarget(shell = true), freshId, confirmedNoPrompts = false,
                )
                "workspaceBranch" -> repository.createWorkspaceWorktreeIntent(Scope(), "workspace-freeze", "feature/fresh", freshId)
                else -> repository.addLauncherIntent(
                    Scope(), freshId,
                    "{\"requestId\":\"$freshId\",\"recipe\":{\"harness\":\"claude\",\"options\":[{\"name\":\"fresh\"}]}}",
                )
            }
            assertEquals("launch.unresolved_intent", ((fresh as ApiResult.Failure).error as ApiFailure.Http).code)
            assertNull(intentStore.get(freshId))
            assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
            when (action) {
                "launch" -> assertEquals(1, intentApi.launchCalls)
                "worktreeAt" -> assertEquals(1, intentApi.worktreeAtCalls)
                "launcherAdd" -> assertEquals(1, intentApi.launcherAddCalls)
                else -> assertEquals(1, intentApi.worktreeCalls)
            }
        }
    }

    @Test(timeout = 15_000)
    fun pairingChangeDuringReceiptReadinessStopsBeforeReservationOrWrite() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            configEntered = CompletableDeferred()
            configGate = CompletableDeferred()
        }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
        assertTrue(intentRepository.snapshot() is ApiResult.Success)
        val requestId = "33333333-3333-4333-8333-333333333333"
        val write = async {
            intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
        }

        intentApi.configEntered!!.await()
        store.save(Connection(connection.origin, "replacement phone", "replacement-token"))
        intentApi.configGate!!.complete(Unit)
        val result = write.await()

        assertTrue(result is ApiResult.Failure && result.error is ApiFailure.Protocol)
        assertEquals(0, intentApi.launchCalls)
        assertNull(intentStore.get(requestId))
    }

    @Test(timeout = 15_000)
    fun ordinaryReadFailureDuringReceiptReadinessBlocksTheFrozenPostAtDispatch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            configEntered = CompletableDeferred()
            configGate = CompletableDeferred()
        }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
        assertTrue(intentRepository.snapshot() is ApiResult.Success)
        val captured = intentRepository.readContext(Scope())!!
        val requestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val write = async {
            intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
        }
        intentApi.configEntered!!.await()

        intentApi.paneFailure = ApiFailure.Http(
            503, "temporary pane read failure", "gateway.unknown",
            source = com.lateapex.collie.network.FailureSource.GATEWAY,
            factor = com.lateapex.collie.network.FailureFactor.UNKNOWN,
        )
        assertTrue(intentRepository.readPane(PaneAddress(paneId = "p1")) is ApiResult.Failure)
        assertTrue("the read actor remains current while write admission freezes", intentRepository.isCurrent(captured))
        assertFalse(intentRepository.writesAllowed())

        intentApi.configGate!!.complete(Unit)
        val result = write.await()

        assertTrue(result is ApiResult.Failure)
        assertEquals(0, intentApi.launchCalls)
        assertEquals(LaunchIntentState.refused, intentStore.get(requestId)?.state)
    }

    @Test(timeout = 30_000)
    fun everyIntentCreationRechecksAtomicAdmissionAfterDelayedReadiness() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val blockedIds = listOf(
            "77777777-7777-4777-8777-777777777777",
            "88888888-8888-4888-8888-888888888888",
            "99999999-9999-4999-8999-999999999999",
        )
        for ((index, action) in listOf("launch", "worktreeAt", "workspaceBranch").withIndex()) {
            context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
            val intentApi = FakeApi().apply {
                snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
                firstLaunchResponse = ApiResult.Success(
                    CreateResponse(ok = false, code = OUTCOME_UNKNOWN_CODE),
                    200,
                )
                launchEntered = CompletableDeferred()
                launchGate = CompletableDeferred()
            }
            val intentStore = LaunchIntentStore(context, TestCipher(), Json)
            val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
            assertTrue(intentRepository.snapshot() is ApiResult.Success)
            val firstId = "11111111-1111-4111-8111-${"%012d".format(index + 1)}"
            val first = async {
                intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), firstId, confirmedNoPrompts = false)
            }
            intentApi.launchEntered!!.await()

            // The second creation crosses its initial unresolved check, then waits for readiness.
            intentApi.configEntered = CompletableDeferred()
            intentApi.configGate = CompletableDeferred()
            val secondId = blockedIds[index]
            val second = async {
                when (action) {
                    "launch" -> intentRepository.startLaunchIntent(
                        Scope(), StartTarget(shell = true), secondId, confirmedNoPrompts = false,
                    )
                    "worktreeAt" -> intentRepository.createWorktreeAtIntent(
                        Scope(), "/repo", "feature/second", StartTarget(shell = true), secondId,
                        confirmedNoPrompts = false,
                    )
                    else -> intentRepository.createWorkspaceWorktreeIntent(
                        Scope(), "workspace-7", "feature/second", secondId,
                    )
                }
            }
            intentApi.configEntered!!.await()
            intentApi.launchGate!!.complete(Unit)
            assertTrue(first.await() is ApiResult.Success)
            assertEquals(LaunchIntentState.unknown, intentStore.get(firstId)?.state)
            intentApi.configGate!!.complete(Unit)
            val result = second.await()

            assertTrue("$action must refuse the overlapping request", result is ApiResult.Failure)
            assertEquals(
                "launch.unresolved_intent",
                (result as ApiResult.Failure).error.let { (it as ApiFailure.Http).code },
            )
            assertNull(intentStore.get(secondId))
            assertEquals(listOf(firstId), intentStore.all().map { it.intent.requestId })
            assertEquals(1, intentApi.launchCalls)
            assertEquals(1, intentApi.simulatedEffects)
            assertEquals(0, intentApi.worktreeCalls)
            assertEquals(0, intentApi.worktreeAtCalls)
        }
    }

    @Test(timeout = 30_000)
    fun cancellationAfterDispatchBecomesReachableUnknownAndOnlySameIdCanReplay() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val actions = listOf("launch", "worktreeAt", "workspaceBranch", "launcherAdd")
        for ((index, action) in actions.withIndex()) {
            context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
            val intentApi = FakeApi().apply {
                snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
                when (action) {
                    "launch" -> { launchEntered = CompletableDeferred(); launchGate = CompletableDeferred() }
                    "worktreeAt" -> { worktreeAtEntered = CompletableDeferred(); worktreeAtGate = CompletableDeferred() }
                    "workspaceBranch" -> { worktreeEntered = CompletableDeferred(); worktreeGate = CompletableDeferred() }
                    else -> { launcherAddEntered = CompletableDeferred(); launcherAddGate = CompletableDeferred() }
                }
            }
            val intentStore = LaunchIntentStore(context, TestCipher(), Json)
            val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
            assertTrue(intentRepository.snapshot() is ApiResult.Success)
            val requestId = "cccccccc-cccc-4ccc-8ccc-${"%012d".format(index + 1)}"
            val actionJob = async {
                when (action) {
                    "launch" -> intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
                    "worktreeAt" -> intentRepository.createWorktreeAtIntent(Scope(), "/repo", "feature/cancel", StartTarget(shell = true), requestId, confirmedNoPrompts = false)
                    "workspaceBranch" -> intentRepository.createWorkspaceWorktreeIntent(Scope(), "workspace-7", "feature/cancel", requestId)
                    else -> intentRepository.addLauncherIntent(Scope(), requestId, "{\"requestId\":\"$requestId\",\"recipe\":{\"harness\":\"claude\",\"options\":[]}}")
                }
            }
            when (action) {
                "launch" -> intentApi.launchEntered!!.await()
                "worktreeAt" -> intentApi.worktreeAtEntered!!.await()
                "workspaceBranch" -> intentApi.worktreeEntered!!.await()
                else -> intentApi.launcherAddEntered!!.await()
            }
            actionJob.cancel()
            try { actionJob.await() } catch (_: kotlinx.coroutines.CancellationException) { }
            assertEquals("dispatched effect is counted once", 1, intentApi.simulatedEffects + intentApi.worktreeAtEffects + intentApi.worktreeEffects + intentApi.launcherAddEffects)
            assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)

            // Recreate only the repository/store owner; this models Activity recreation without process death.
            val recreatedStore = LaunchIntentStore(context, TestCipher(), Json)
            val recreatedRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = recreatedStore)
            assertTrue(recreatedRepository.snapshot() is ApiResult.Success)
            assertEquals(requestId, recreatedRepository.unresolvedLaunchIntents().single().intent.requestId)
            val replacementId = "dddddddd-dddd-4ddd-8ddd-${"%012d".format(index + 1)}"
            val replacement = when (action) {
                "launch" -> recreatedRepository.startLaunchIntent(Scope(), StartTarget(shell = true), replacementId, confirmedNoPrompts = false)
                "worktreeAt" -> recreatedRepository.createWorktreeAtIntent(Scope(), "/repo", "feature/replacement", StartTarget(shell = true), replacementId, confirmedNoPrompts = false)
                "workspaceBranch" -> recreatedRepository.createWorkspaceWorktreeIntent(Scope(), "workspace-7", "feature/replacement", replacementId)
                else -> recreatedRepository.addLauncherIntent(Scope(), replacementId, "{\"requestId\":\"$replacementId\",\"recipe\":{\"harness\":\"claude\",\"options\":[]}}")
            }
            assertEquals("launch.unresolved_intent", ((replacement as ApiResult.Failure).error as ApiFailure.Http).code)
            assertNull(recreatedStore.get(replacementId))

            intentApi.launchGate = null
            intentApi.worktreeAtGate = null
            intentApi.worktreeGate = null
            intentApi.launcherAddGate = null
            val replay = when (action) {
                "launch" -> recreatedRepository.retryLaunchIntent(Scope(), requestId)
                "launcherAdd" -> recreatedRepository.retryAddedLauncherIntent(Scope(), requestId)
                else -> recreatedRepository.retryWorktreeIntent(Scope(), requestId)
            }
            assertTrue("explicit replay settles the saved request", replay is ApiResult.Success)
            assertEquals(1, intentApi.simulatedEffects + intentApi.worktreeAtEffects + intentApi.worktreeEffects + intentApi.launcherAddEffects)
        }
    }

    @Test
    fun legacyWorktreeCapabilityFalseAllowsOneInitialCreateButNeverOffersSameIdReplay() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            configResult = ApiResult.Success(BridgeConfigResponse(receiptContextBound = false), 200)
            firstWorktreeResponse = ApiResult.Failure(ApiFailure.Network("reply lost"))
        }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
        assertTrue(intentRepository.snapshot() is ApiResult.Success)
        val requestId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"

        intentRepository.createWorkspaceWorktreeLegacyInitial(Scope(), "workspace-7", "feature/legacy", requestId)

        assertEquals(1, intentApi.worktreeCalls)
        assertEquals(1, intentApi.worktreeEffects)
        assertEquals(LaunchIntentReceiptMode.legacyInitialOnly, intentStore.get(requestId)?.intent?.receiptMode)
        assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
        val retry = intentRepository.retryWorktreeIntent(Scope(), requestId)
        assertTrue(retry is ApiResult.Failure)
        assertEquals(1, intentApi.worktreeCalls)
    }

    @Test
    fun frozenWritesUseCanonicalPairingRetirementAndGenericFailureHandling() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val actions = listOf("launch", "worktreeAt", "workspaceBranch", "launcherAdd")
        for ((index, action) in actions.withIndex()) {
            context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
            val intentApi = FakeApi().apply { snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true) }
            val intentStore = LaunchIntentStore(context, TestCipher(), Json)
            val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
            assertTrue(intentRepository.snapshot() is ApiResult.Success)
            val requestId = "abababab-abab-4aba-8aba-${"%012d".format(index + 1)}"
            fun setResponse(failure: ApiFailure) {
                when (action) {
                    "launch" -> { intentApi.firstLaunchResponse = ApiResult.Failure(failure); intentApi.replayLaunchResponse = ApiResult.Failure(failure) }
                    "worktreeAt" -> { intentApi.firstWorktreeAtResponse = ApiResult.Failure(failure); intentApi.replayWorktreeAtResponse = ApiResult.Failure(failure) }
                    "workspaceBranch" -> { intentApi.firstWorktreeResponse = ApiResult.Failure(failure); intentApi.replayWorktreeResponse = ApiResult.Failure(failure) }
                    else -> { intentApi.firstLauncherAddResponse = ApiResult.Failure(failure); intentApi.replayLauncherAddResponse = ApiResult.Failure(failure) }
                }
            }
            suspend fun dispatch(): ApiResult<*> = when (action) {
                "launch" -> intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
                "worktreeAt" -> intentRepository.createWorktreeAtIntent(Scope(), "/repo", "feature/failure", StartTarget(shell = true), requestId, confirmedNoPrompts = false)
                "workspaceBranch" -> intentRepository.createWorkspaceWorktreeIntent(Scope(), "workspace-7", "feature/failure", requestId)
                else -> intentRepository.addLauncherIntent(Scope(), requestId, "{\"requestId\":\"$requestId\",\"recipe\":{\"harness\":\"claude\",\"options\":[]}}")
            }

            setResponse(ApiFailure.Http(
                401, "authoritative pairing retired", "pairing.expired",
                source = com.lateapex.collie.network.FailureSource.COLLIE,
                factor = com.lateapex.collie.network.FailureFactor.PAIRING,
            ))
            dispatch()
            assertNull("$action pairing must be retired synchronously", intentRepository.connection.value?.token)
            assertTrue("$action pairing retirement clears local intent custody", intentStore.all().isEmpty())

            // Re-pair a synthetic replacement only to exercise untrusted gateway denial separately.
            store.save(Connection(connection.origin, "phone", "token"))
            intentApi.snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            intentRepository.snapshot()
            val gatewayId = "cdcdcdcd-cdcd-4dcd-8dcd-${"%012d".format(index + 1)}"
            setResponse(ApiFailure.Http(
                403, "proxy refused", "gateway.forbidden",
                source = com.lateapex.collie.network.FailureSource.GATEWAY,
                factor = com.lateapex.collie.network.FailureFactor.IDENTITY,
            ))
            when (action) {
                "launch" -> intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), gatewayId, confirmedNoPrompts = false)
                "worktreeAt" -> intentRepository.createWorktreeAtIntent(Scope(), "/repo", "feature/gateway", StartTarget(shell = true), gatewayId, confirmedNoPrompts = false)
                "workspaceBranch" -> intentRepository.createWorkspaceWorktreeIntent(Scope(), "workspace-7", "feature/gateway", gatewayId)
                else -> intentRepository.addLauncherIntent(Scope(), gatewayId, "{\"requestId\":\"$gatewayId\",\"recipe\":{\"harness\":\"claude\",\"options\":[]}}")
            }
            assertFalse("$action generic gateway denial freezes writes", intentRepository.writesAllowed())
            assertEquals(LaunchIntentState.unknown, intentStore.get(gatewayId)?.state)
            val callsAfterFreeze = intentApi.launchCalls + intentApi.worktreeAtCalls + intentApi.worktreeCalls + intentApi.launcherAddCalls
            intentRepository.startLaunch(Scope(), StartTarget(shell = true), "fefefefe-fefe-4fef-8fef-${"%012d".format(index + 1)}")
            assertEquals("$action frozen access prevents every subsequent write", callsAfterFreeze,
                intentApi.launchCalls + intentApi.worktreeAtCalls + intentApi.worktreeCalls + intentApi.launcherAddCalls)
        }
    }

    @Test
    fun frozenSuccessFromAChangedAuthenticatedLeadIsNotShownAsCurrentSuccess() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val actions = listOf("launch", "worktreeAt", "workspaceBranch", "launcherAdd")
        for ((index, action) in actions.withIndex()) {
            context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
            val intentApi = FakeApi().apply {
                snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
                snapshotValue = SnapshotResponse(
                    bridge = "1.5.0", device = snapshotDevice, agents = emptyList(), shellPanes = emptyList(),
                    workspaces = emptyList(), tabs = emptyList(), ts = 1,
                    controlAuthority = com.lateapex.collie.network.ControlAuthority("lead-1", "epoch-1"),
                )
                val nextAuthority = com.lateapex.collie.network.ControlAuthority("lead-2", "epoch-2")
                firstLaunchResponse = ApiResult.Success(CreateResponse(ok = true), 200, controlAuthority = nextAuthority)
                firstWorktreeAtResponse = ApiResult.Success(WorktreeOpenResponse(ok = true), 200, controlAuthority = nextAuthority)
                firstWorktreeResponse = ApiResult.Success(WorktreeOpenResponse(ok = true), 200, controlAuthority = nextAuthority)
                firstLauncherAddAuthority = nextAuthority
            }
            val intentStore = LaunchIntentStore(context, TestCipher(), Json)
            val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
            assertTrue(intentRepository.snapshot() is ApiResult.Success)
            val requestId = "efefefef-efef-4fef-8fef-${"%012d".format(index + 1)}"
            val result: ApiResult<*> = when (action) {
                "launch" -> intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
                "worktreeAt" -> intentRepository.createWorktreeAtIntent(Scope(), "/repo", "feature/lead", StartTarget(shell = true), requestId, confirmedNoPrompts = false)
                "workspaceBranch" -> intentRepository.createWorkspaceWorktreeIntent(Scope(), "workspace-7", "feature/lead", requestId)
                else -> intentRepository.addLauncherIntent(Scope(), requestId, "{\"requestId\":\"$requestId\",\"recipe\":{\"harness\":\"claude\",\"options\":[]}}")
            }
            assertTrue("$action changed authority returns stale failure", result is ApiResult.Failure)
            assertFalse("$action changed authority freezes writes", intentRepository.writesAllowed())
            assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
            assertEquals(1, intentApi.simulatedEffects + intentApi.worktreeAtEffects + intentApi.worktreeEffects + intentApi.launcherAddEffects)
        }
    }

    @Test(timeout = 15_000)
    fun pairingChangeDuringLaunchKeepsOriginalRecordUnknownAndReturnsStaleScope() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            launchEntered = CompletableDeferred()
            launchGate = CompletableDeferred()
        }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
        assertTrue(intentRepository.snapshot() is ApiResult.Success)
        val requestId = "44444444-4444-4444-8444-444444444444"
        val write = async {
            intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
        }

        intentApi.launchEntered!!.await()
        store.save(Connection(connection.origin, "replacement phone", "replacement-token"))
        intentApi.launchGate!!.complete(Unit)
        val result = write.await()

        assertTrue(result is ApiResult.Failure && result.error is ApiFailure.Protocol)
        assertEquals(1, intentApi.launchCalls)
        assertEquals(listOf("token"), intentApi.launchTokens)
        assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
    }

    @Test
    fun pairingRetirementPurgesIntentsButGatewayFailureAndOtherDeviceRevokeDoNot() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            firstLaunchResponse = ApiResult.Failure(
                ApiFailure.Http(502, "ambiguous response", "gateway.unknown", source = com.lateapex.collie.network.FailureSource.GATEWAY,
                    factor = com.lateapex.collie.network.FailureFactor.IDENTITY),
            )
            revokeResult = ApiResult.Success(DevicesResponse(enforced = true, current = "phone", devices = emptyList()), 200)
        }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
        intentRepository.snapshot()
        val requestId = "55555555-5555-4555-8555-555555555555"
        intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
        assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)

        intentRepository.revokeDevice("another phone")
        assertNotNull(intentStore.get(requestId))

        intentApi.snapshotApiFailure = ApiFailure.Http(
            401, "untrusted gateway sign-in expired", "pairing.expired",
            source = com.lateapex.collie.network.FailureSource.GATEWAY,
            factor = com.lateapex.collie.network.FailureFactor.IDENTITY,
        )
        intentRepository.snapshot()
        assertNotNull(intentStore.get(requestId))

        intentApi.snapshotApiFailure = ApiFailure.Http(
            401, "pairing expired", "pairing.expired",
            source = com.lateapex.collie.network.FailureSource.COLLIE,
            factor = com.lateapex.collie.network.FailureFactor.PAIRING,
        )
        intentRepository.snapshot()

        assertNull(intentStore.get(requestId))
        assertTrue(intentStore.all().isEmpty())
    }

    @Test
    fun recoveredIntentSurvivesProcessLocalGenerationAndLeadEpochResetForSameOwner() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply { snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true) }
        val firstStore = LaunchIntentStore(context, TestCipher(), Json)
        val firstRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = firstStore)
        val scope = Scope(host = "build-host", session = "compile")
        val captured = firstRepository.readContext(scope)!!
        val requestId = "66666666-6666-4666-8666-666666666666"
        val body = "{\"requestId\":\"$requestId\",\"shell\":true}"
        val intent = FrozenLaunchIntent(
            requestId = requestId,
            origin = captured.key.origin,
            mount = captured.key.origin,
            connectionGeneration = captured.key.connectionGeneration + 8,
            pairedDeviceIdentity = captured.key.pairedDeviceIdentity,
            leadEpoch = captured.key.leadEpoch + 4,
            host = scope.host,
            session = scope.session,
            subjectIdentity = captured.key.subjectIdentity,
            operation = "launch",
            confirmedNoPrompts = false,
            canonicalBody = body,
        )
        firstStore.reserve(intent)

        val restartedStore = LaunchIntentStore(context, TestCipher(), Json)
        val restartedRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = restartedStore)
        val replay = restartedRepository.retryLaunchIntent(scope, requestId)

        assertTrue(replay is ApiResult.Success && replay.value.ok)
        assertEquals(1, intentApi.launchCalls)
        assertEquals(body, intentApi.launchBodies.single())
        assertEquals(LaunchIntentState.succeeded, restartedStore.get(requestId)?.state)
    }

    @Test
    fun recoveredIntentCannotCrossHostSessionOrPairingIdentity() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply { snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true) }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val initialRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
        val scope = Scope(host = "build-host", session = "compile")
        val owner = initialRepository.readContext(scope)!!
        val requestId = "77777777-7777-4777-8777-777777777777"
        val body = "{\"requestId\":\"$requestId\",\"shell\":true}"
        val intent = FrozenLaunchIntent(
            requestId = requestId,
            origin = owner.key.origin,
            mount = owner.key.origin,
            connectionGeneration = owner.key.connectionGeneration,
            pairedDeviceIdentity = owner.key.pairedDeviceIdentity,
            leadEpoch = owner.key.leadEpoch,
            host = scope.host,
            session = scope.session,
            subjectIdentity = owner.key.subjectIdentity,
            operation = "launch",
            confirmedNoPrompts = false,
            canonicalBody = body,
        )
        intentStore.reserve(intent)
        intentStore.transition(requestId, intent.bodySha256, LaunchIntentState.unknown)

        val wrongHost = initialRepository.retryLaunchIntent(Scope(host = "other-host", session = "compile"), requestId)
        val wrongSession = initialRepository.retryLaunchIntent(Scope(host = "build-host", session = "other-session"), requestId)
        store.save(Connection(connection.origin, "replacement phone", "replacement-token"))
        val wrongOwner = initialRepository.retryLaunchIntent(scope, requestId)

        assertTrue(wrongHost is ApiResult.Failure)
        assertTrue(wrongSession is ApiResult.Failure)
        assertTrue(wrongOwner is ApiResult.Failure)
        assertEquals(0, intentApi.launchCalls)
        assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
    }

    @Test
    fun successfulSelfRevokeSignalPurgesJournalAndDemotesPairing() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
        val intentApi = FakeApi().apply {
            snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
            firstLaunchResponse = ApiResult.Failure(ApiFailure.Network("ambiguous launch response"))
            revokeResult = ApiResult.Success(
                DevicesResponse(enforced = true, current = "phone", devices = emptyList(), currentExpired = true),
                200,
            )
        }
        val intentStore = LaunchIntentStore(context, TestCipher(), Json)
        val intentRepository = CollieRepository(intentApi, store, OriginValidator(), launchIntentStore = intentStore)
        intentRepository.snapshot()
        val requestId = "88888888-8888-4888-8888-888888888888"
        intentRepository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false)
        assertEquals(LaunchIntentState.unknown, intentStore.get(requestId)?.state)
        assertFalse("an ambiguous transport failure freezes writes until a current read restores authority", intentRepository.writesAllowed())

        assertTrue("a positive current snapshot restores write authority without resolving the intent", intentRepository.snapshot() is ApiResult.Success)
        assertTrue(intentRepository.writesAllowed())

        val revoked = intentRepository.revokeDevice("phone")

        assertTrue(revoked is ApiResult.Success)
        assertNull(intentStore.get(requestId))
        assertNull(intentRepository.connection.value?.token)
    }

    @Test
    fun changesReadsUseOrdinaryScopedAdmissionRatherThanDeviceOwnedOrWriteGate(): Unit = runBlocking {
        val target = ChangesTarget.Workspace("w1")
        val scope = Scope(host = "peer", session = "work")

        val result = repository.changes(target, scope, ChangesLookup())

        assertTrue(result is ApiResult.Success)
        assertEquals(target, api.lastChangesTarget)
        assertEquals(scope, api.lastChangesScope)
        assertEquals(1, api.changesCalls)
        assertFalse(repository.writesAllowed(scope, target.id))
    }

    @Test
    fun changesUnauthorizedReadFreezesWritesWithoutRetiringThePairing(): Unit = runBlocking {
        val scope = Scope(host = "peer", session = "work")
        api.snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
        repository.snapshot(scope)
        assertTrue(repository.writesAllowed(scope))
        api.changesFailure = ApiFailure.Http(403, "device denied", "device.denied")

        val result = repository.changes(ChangesTarget.Pane("p1"), scope, ChangesLookup())

        assertTrue(result is ApiResult.Failure)
        assertTrue(repository.connection.value!!.isPaired)
        assertFalse(repository.writesAllowed(scope, "p1"))
        assertEquals(1, api.changesCalls)
    }

    private suspend fun authorizeWrites(target: CollieRepository = repository) {
        api.snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true)
        target.snapshot()
    }

    private fun machineRuleRepository(): Triple<CollieRepository, FakeStore, FakeMachineRuleAttemptStore> {
        val durableStore = FakeStore(connection, "11111111-2222-3333-4444-555555555555")
        val attempts = FakeMachineRuleAttemptStore()
        val result = CollieRepository(
            api, durableStore, OriginValidator(),
            machineRuleAttemptStore = attempts,
        )
        return Triple(result, durableStore, attempts)
    }

    private class FakeStore(initial: Connection?, private val durableIncarnation: String? = null) : ConnectionStore {
        private val mutable = MutableStateFlow(initial)
        override val connection: StateFlow<Connection?> = mutable
        var cleared = false

        override fun captureCommitted(): CommittedConnectionSnapshot? =
            durableIncarnation?.let { CommittedConnectionSnapshot(1, it, mutable.value) }

        override fun compareAndSet(expected: Connection, replacement: Connection): Boolean =
            mutable.compareAndSet(expected, replacement)

        override fun save(connection: Connection) {
            mutable.value = connection
        }

        override fun clear() {
            cleared = true
            mutable.value = null
        }
    }

    @Test(timeout = 30_000)
    fun actualEncryptedJournalRejectsLateOriginalReservationAfterDisconnectAndPairRetirementAndKeepsFreshBUnknown(): Unit = runBlocking {
        val android = ApplicationProvider.getApplicationContext<Context>()
        for (pairedRefusal in listOf(false, true)) {
            android.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().clear().commit()
            android.getSharedPreferences(EncryptedConnectionStore.PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
            val encrypted = EncryptedConnectionStore(android, TestCipher(), Json, OriginValidator())
            val original = Connection(connection.origin, "original", "same-fixture-token")
            encrypted.save(original)
            val api = FakeApi().apply { snapshotDevice = DeviceAuthorization(enforced = true, device = "phone", authorized = true) }
            val journalCipher = AuthenticatedLaunchIntentFixtureCipher()
            val journal = LaunchIntentStore(android, journalCipher, Json)
            val repo = CollieRepository(api, encrypted, OriginValidator(), launchIntentStore = journal)
            assertTrue(repo.snapshot() is ApiResult.Success)
            val actor = repo.readContext(Scope(), null)!!
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            journal.beforeReserveForTesting = { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            val oldId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            val old = async(kotlinx.coroutines.Dispatchers.IO) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    repo.createWorktreeAtIntent(Scope(), "/private-original-repository", "private-original-branch", StartTarget(shell = true), oldId, confirmedNoPrompts = false, expectedContext = actor)
                }
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            try {
                if (pairedRefusal) {
                    api.paneFailure = ApiFailure.Http(401, "fixture authoritative retirement", "pairing.expired", source = com.lateapex.collie.network.FailureSource.COLLIE, factor = com.lateapex.collie.network.FailureFactor.PAIRING)
                    assertTrue(repo.readPane(PaneAddress(paneId = "p1")) is ApiResult.Failure)
                } else assertTrue(repo.disconnect(actor))
                assertTrue(journal.all().isEmpty()) // Retirement recorded even though no row existed.
                assertFalse(repo.isCurrent(actor))
            } finally { release.countDown() }
            assertTrue(kotlinx.coroutines.withTimeout(5_000) { old.await() } is ApiResult.Failure)
            assertNull(journal.get(oldId)); assertEquals(0, api.worktreeAtCalls)
            assertTrue(LaunchIntentStore(android, journalCipher, Json).all().isEmpty())
            journal.beforeReserveForTesting = {}
            api.paneFailure = null
            encrypted.save(Connection(original.origin, "fresh replacement", original.token))
            assertTrue(repo.snapshot() is ApiResult.Success)
            val fresh = repo.readContext(Scope(), null)!!
            assertNotEquals(actor.connectionIncarnation, fresh.connectionIncarnation)
            assertNotEquals(actor.key.pairedDeviceIdentity, fresh.key.pairedDeviceIdentity)
            api.firstWorktreeAtResponse = ApiResult.Failure(ApiFailure.Network("controlled uncertain current dispatch"))
            val freshId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
            assertTrue(repo.createWorktreeAtIntent(Scope(), "/current-repository", "current-branch", StartTarget(shell = true), freshId, confirmedNoPrompts = false, expectedContext = fresh) is ApiResult.Failure)
            assertEquals(1, api.worktreeAtCalls)
            assertEquals(LaunchIntentState.unknown, journal.get(freshId)!!.state)
            encrypted.save(encrypted.connection.value!!)
            assertEquals(LaunchIntentState.unknown, LaunchIntentStore(android, journalCipher, Json).get(freshId)!!.state)
            assertTrue(repo.isCurrent(fresh))
            assertNull(journal.get(oldId))
        }
    }

    private class BlockingMachineRuleCipher : SecretCipher {
        @Volatile var blockNextEmptyCandidate = false
        val encryptEntered = CountDownLatch(1)
        val releaseEncrypt = CountDownLatch(1)

        override fun encrypt(plaintext: ByteArray): CipherEnvelope {
            if (blockNextEmptyCandidate && plaintext.decodeToString().contains("\"rows\":[]")) {
                blockNextEmptyCandidate = false
                encryptEntered.countDown()
                check(releaseEncrypt.await(5, TimeUnit.SECONDS)) { "Test did not release held encryption" }
            }
            return CipherEnvelope(ByteArray(12) { it.toByte() }, plaintext.copyOf())
        }

        override fun decrypt(envelope: CipherEnvelope): ByteArray = envelope.ciphertext.copyOf()
    }

    private class FakeMachineRuleAttemptStore : MachineRuleAttemptStore {
        private val rows = linkedMapOf<String, MachineRuleAttempt>()
        private val live = mutableSetOf<String>()
        private val usedIds = mutableSetOf<String>()
        override fun unresolved(ownerDigest: String, connectionIncarnation: String): List<MachineRuleAttempt> = rows.values.filter {
            it.ownerDigest == ownerDigest && it.connectionIncarnation == connectionIncarnation
        }.map(::project)
        override fun unresolved(ownerDigest: String, connectionIncarnation: String, machineId: String): List<MachineRuleAttempt> = unresolved(ownerDigest, connectionIncarnation).filter { it.machineId == machineId }
        override fun reserve(attempt: MachineRuleAttempt, finalCommit: MachineRuleAttemptFinalCommit): MachineRuleAttemptReservation {
            if (rows.values.any { it.ownerDigest == attempt.ownerDigest && it.connectionIncarnation == attempt.connectionIncarnation && it.machineId == attempt.machineId }) return MachineRuleAttemptReservation.Unresolved
            if (rows.containsKey(attempt.attemptId) || attempt.attemptId in usedIds) return MachineRuleAttemptReservation.Unavailable
            var reserved = false
            finalCommit {
                rows[attempt.attemptId] = attempt.copy(state = MachineRuleAttemptState.pending)
                live.add(attempt.attemptId)
                usedIds.add(attempt.attemptId)
                reserved = true
                true
            }
            return if (reserved) MachineRuleAttemptReservation.Reserved else MachineRuleAttemptReservation.Retired
        }
        override fun markUnknown(ownerDigest: String, connectionIncarnation: String, attemptId: String): Boolean {
            if (attemptId in live) return false
            val row = rows[attemptId]?.takeIf { it.ownerDigest == ownerDigest && it.connectionIncarnation == connectionIncarnation } ?: return false
            rows[attemptId] = row.copy(state = MachineRuleAttemptState.unknown)
            return true
        }
        override fun finishLive(ownerDigest: String, connectionIncarnation: String, attemptId: String): Boolean {
            val row = rows[attemptId]?.takeIf { it.ownerDigest == ownerDigest && it.connectionIncarnation == connectionIncarnation } ?: return false
            return live.remove(row.attemptId)
        }
        override fun settleKnown(ownerDigest: String, connectionIncarnation: String, attemptId: String, finalCommit: MachineRuleAttemptFinalCommit): Boolean {
            if (rows[attemptId]?.let { it.ownerDigest == ownerDigest && it.connectionIncarnation == connectionIncarnation } != true) return false
            return finalCommit {
                val row = rows[attemptId]
                if (row != null && row.ownerDigest == ownerDigest && row.connectionIncarnation == connectionIncarnation && attemptId in live) {
                    rows.remove(row.attemptId)
                    live.remove(row.attemptId)
                    true
                } else false
            }
        }
        override fun acknowledgeReviewed(ownerDigest: String, connectionIncarnation: String, attemptId: String, finalCommit: MachineRuleAttemptFinalCommit): Boolean {
            val candidate = rows[attemptId]
            if (candidate == null || candidate.ownerDigest != ownerDigest || candidate.connectionIncarnation != connectionIncarnation ||
                attemptId in live || candidate.state !in setOf(MachineRuleAttemptState.unknown, MachineRuleAttemptState.pending)) return false
            return finalCommit {
                val row = rows[attemptId]
                if (row != null && row.ownerDigest == ownerDigest && row.connectionIncarnation == connectionIncarnation && attemptId !in live &&
                    (row.state == MachineRuleAttemptState.unknown || row.state == MachineRuleAttemptState.pending)) {
                    rows.remove(row.attemptId)
                    true
                } else false
            }
        }
        private fun project(row: MachineRuleAttempt): MachineRuleAttempt = when {
            row.attemptId in live -> row.copy(state = MachineRuleAttemptState.pending)
            row.state == MachineRuleAttemptState.pending -> row.copy(state = MachineRuleAttemptState.unknown, durablePendingWarning = true)
            else -> row.copy()
        }
    }

    private class FakeApi : CollieApi {
        var pairCalls = 0
        var pairAction: suspend () -> ApiResult<PairResult> = { error("unused") }
        var integrationStatusCalls = 0
        var manifestStatusCalls = 0
        var machineHistoryCalls = 0
        val machineHistoryIds = mutableListOf<String>()
        var machineRuleCalls = 0
        var machineRuleMachineId: String? = null
        var machineRuleRevision: String? = null
        var machineRuleIncarnation: String? = null
        var machineRuleExtensions: kotlinx.serialization.json.JsonObject? = null
        var machineRuleToken: String? = null
        var machineRuleResult: ApiResult<MachineRuleWriteResponse> = ApiResult.Failure(ApiFailure.Network("unused"))
        var machineRuleEntered: CompletableDeferred<Unit>? = null
        var machineRuleGate: CompletableDeferred<Unit>? = null
        val paneEtags = mutableListOf<String?>()
        val paneLines = mutableListOf<Int>()
        var replyCalls = 0
        var keysCalls = 0
        var replyExpectedPrompt: String? = null
        var keysExpectedPrompt: String? = null
        var snoozeCalls = 0
        var dismissCalls = 0
        var dismissedVersion: String? = null
        var dismissedScope: UpdateDismissalScope? = null
        var updateCalls = 0
        var revokeCalls = 0
        var transcribeCalls = 0
        var replyResult: ApiResult<ActionResponse> = ApiResult.Success(ActionResponse(true), 200)
        var snapshotDevice: DeviceAuthorization? = null
        var snapshotFailure = false
        var snapshotApiFailure: ApiFailure? = null
        var snapshotValue: SnapshotResponse? = null
        var paneFailure: ApiFailure? = null
        var paneValue: PaneReadResponse? = null
        var configResult: ApiResult<BridgeConfigResponse> = ApiResult.Success(BridgeConfigResponse(receiptContextBound = true), 200)
        var launchersResult: ApiResult<LaunchersResponse> = ApiResult.Success(
            LaunchersResponse(
                launchers = emptyList(), home = "/home/operator",
                adding = LaunchersAdding(
                    adds = true, freeText = true, run = true, file = "launchers.toml", count = 0, max = 20,
                    recipes = listOf(RecipeWire("claude", "Claude", "claude", emptyList())),
                ),
            ), 200,
        )
        var launchCheckResult: ApiResult<LaunchCheckResponse> = ApiResult.Success(LaunchCheckResponse(ok = true, noPrompts = false), 200)
        var reviewedRecipe: RecipeWire? = null
        var firstLaunchResponse: ApiResult<CreateResponse> = ApiResult.Success(CreateResponse(ok = true), 200)
        var replayLaunchResponse: ApiResult<CreateResponse> = ApiResult.Success(CreateResponse(ok = true), 200)
        var firstWorktreeResponse: ApiResult<WorktreeOpenResponse> = ApiResult.Success(WorktreeOpenResponse(ok = true), 200)
        var replayWorktreeResponse: ApiResult<WorktreeOpenResponse> = ApiResult.Success(WorktreeOpenResponse(ok = true), 200)
        var firstWorktreeAtResponse: ApiResult<WorktreeOpenResponse> = ApiResult.Success(WorktreeOpenResponse(ok = true), 200)
        var replayWorktreeAtResponse: ApiResult<WorktreeOpenResponse> = ApiResult.Success(WorktreeOpenResponse(ok = true), 200)
        var firstLauncherAddResponse: ApiResult<AddedLauncherResponse>? = null
        var replayLauncherAddResponse: ApiResult<AddedLauncherResponse>? = null
        var firstLauncherAddAuthority: com.lateapex.collie.network.ControlAuthority? = null
        var launchCalls = 0
        var simulatedEffects = 0
        val launchBodies = mutableListOf<String>()
        val launchTokens = mutableListOf<String?>()
        var legacyLaunchCalls = 0
        var legacyLaunchResponse: ApiResult<CreateResponse> = ApiResult.Failure(ApiFailure.Network("unused"))
        val legacyLaunchCommands = mutableListOf<String>()
        var worktreeCalls = 0
        var worktreeAtCalls = 0
        var worktreeAtEffects = 0
        var worktreeEffects = 0
        var launcherAddCalls = 0
        var launcherAddEffects = 0
        val worktreeBodies = mutableListOf<String>()
        val worktreeTargets = mutableListOf<String>()
        var configEntered: CompletableDeferred<Unit>? = null
        var configGate: CompletableDeferred<Unit>? = null
        var launchEntered: CompletableDeferred<Unit>? = null
        var launchGate: CompletableDeferred<Unit>? = null
        var worktreeAtEntered: CompletableDeferred<Unit>? = null
        var worktreeAtGate: CompletableDeferred<Unit>? = null
        var worktreeEntered: CompletableDeferred<Unit>? = null
        var worktreeGate: CompletableDeferred<Unit>? = null
        var launcherAddEntered: CompletableDeferred<Unit>? = null
        var launcherAddGate: CompletableDeferred<Unit>? = null
        var revokeResult: ApiResult<DevicesResponse> = ApiResult.Failure(ApiFailure.Network("unused"))
        private val launchedIds = mutableSetOf<String>()

        override suspend fun config(connection: Connection, scope: Scope): ApiResult<BridgeConfigResponse> {
            configEntered?.complete(Unit)
            configGate?.await()
            return configResult
        }
        override suspend fun hostIntegrationStatus(connection: Connection, scope: Scope): ApiResult<HostIntegrationsResponse> {
            integrationStatusCalls++
            return ApiResult.Success(HostIntegrationsResponse(true, emptyList(), "authoritative"), 200)
        }
        override suspend fun agentManifestStatus(connection: Connection, scope: Scope): ApiResult<AgentManifestStatusResponse> {
            manifestStatusCalls++
            return ApiResult.Success(AgentManifestStatusResponse(true, AgentManifestSnapshot(emptyList())), 200)
        }
        override suspend fun machineHistory(
            connection: Connection,
            machineId: String,
            since: Long?,
        ): ApiResult<MachineHistoryResponse> {
            machineHistoryCalls++
            machineHistoryIds += machineId
            return ApiResult.Success(MachineHistoryResponse(0, 60_000, emptyList()), 200)
        }
        override suspend fun replaceMachineAlerts(
            connection: Connection,
            machineId: String,
            alerts: MachineAlerts,
            rulesRevision: String,
            machineIncarnation: String,
            requestId: String,
            extensions: kotlinx.serialization.json.JsonObject?,
        ): ApiResult<MachineRuleWriteResponse> {
            machineRuleCalls++
            machineRuleMachineId = machineId
            machineRuleRevision = rulesRevision
            machineRuleIncarnation = machineIncarnation
            machineRuleExtensions = extensions
            machineRuleToken = connection.token
            machineRuleEntered?.complete(Unit)
            machineRuleGate?.await()
            return machineRuleResult
        }
        override suspend fun launchers(connection: Connection, scope: Scope): ApiResult<LaunchersResponse> = launchersResult
        override suspend fun checkRun(connection: Connection, scope: Scope, run: String): ApiResult<LaunchCheckResponse> = launchCheckResult
        override suspend fun startLaunchFrozen(connection: Connection, scope: Scope, canonicalBody: String): ApiResult<CreateResponse> {
            launchCalls++
            launchTokens += connection.token
            launchBodies += canonicalBody
            val requestId = Json.parseToJsonElement(canonicalBody).jsonObject.getValue("requestId").jsonPrimitive.content
            if (launchedIds.add(requestId)) simulatedEffects++
            launchEntered?.complete(Unit)
            launchGate?.await()
            return if (launchCalls == 1) firstLaunchResponse else replayLaunchResponse
        }
        override suspend fun startRunFrozen(connection: Connection, scope: Scope, canonicalBody: String): ApiResult<CreateResponse> =
            startLaunchFrozen(connection, scope, canonicalBody)
        override suspend fun launch(connection: Connection, scope: Scope, command: String, besidePaneId: String?): ApiResult<CreateResponse> {
            legacyLaunchCalls++
            legacyLaunchCommands += command
            return legacyLaunchResponse
        }
        override suspend fun addLauncherFrozen(connection: Connection, scope: Scope, canonicalBody: String): ApiResult<AddedLauncherResponse> {
            launcherAddCalls++
            val requestId = Json.parseToJsonElement(canonicalBody).jsonObject.getValue("requestId").jsonPrimitive.content
            if (launchedIds.add(requestId)) launcherAddEffects++
            launcherAddEntered?.complete(Unit)
            launcherAddGate?.await()
            val configured = if (launcherAddCalls == 1) firstLauncherAddResponse else replayLauncherAddResponse
            return configured ?: launcherAddSuccess(
                canonicalBody,
                replayed = launcherAddCalls > 1,
                authority = if (launcherAddCalls == 1) firstLauncherAddAuthority else null,
            )
        }

        private fun launcherAddSuccess(
            canonicalBody: String,
            replayed: Boolean,
            authority: com.lateapex.collie.network.ControlAuthority? = null,
        ): ApiResult<AddedLauncherResponse> {
            val request = Json.parseToJsonElement(canonicalBody).jsonObject
            val requestId = request.getValue("requestId").jsonPrimitive.content
            val recipe = request["recipe"]?.jsonObject
            val addedAs = if (recipe != null) "recipe" else "text"
            val harness = recipe?.get("harness")?.jsonPrimitive?.content
                ?: request["harness"]?.jsonPrimitive?.content
            val kind = when {
                recipe != null -> "agent"
                request["kind"]?.jsonPrimitive?.content == "agent" -> "agent"
                else -> "command"
            }
            val recipeBinaries = mapOf(
                "claude" to "claude", "codex" to "codex", "opencode" to "opencode",
                "pi" to "pi", "omp" to "omp", "grok" to "grok", "hermes" to "hermes",
                "muse" to "muse", "agy" to "agy",
            )
            val recipeLabels = mapOf(
                "claude" to "Claude Code", "codex" to "Codex", "grok" to "Grok",
                "hermes" to "Hermes", "muse" to "Muse", "agy" to "Antigravity",
            )
            val command = if (recipe != null) recipeBinaries[harness].orEmpty() else request["text"]?.jsonPrimitive?.content.orEmpty()
            val label = if (recipe != null) recipeLabels[harness] ?: harness.orEmpty() else command.substringBefore(' ')
            val row = Json.parseToJsonElement(
                """{"source":"added","id":"$requestId","kind":"$kind","command":"$command","label":"$label","noPrompts":false,"addedBy":"phone","addedAt":1700000000000,"addedAs":"$addedAs"${harness?.let { ",\"harness\":\"$it\"" }.orEmpty()}}""",
            ).jsonObject
            return ApiResult.Success(
                AddedLauncherResponse(ok = true, row = row, replayed = replayed.takeIf { it }),
                200,
                controlAuthority = authority,
            )
        }
        override suspend fun createWorktreeAtFrozen(connection: Connection, scope: Scope, canonicalBody: String): ApiResult<WorktreeOpenResponse> {
            worktreeAtCalls++
            val requestId = kotlinx.serialization.json.Json.parseToJsonElement(canonicalBody)
                .jsonObject.getValue("requestId").jsonPrimitive.content
            if (launchedIds.add(requestId)) worktreeAtEffects++
            worktreeAtEntered?.complete(Unit)
            worktreeAtGate?.await()
            return if (worktreeAtCalls == 1) firstWorktreeAtResponse else replayWorktreeAtResponse
        }
        override suspend fun createWorktreeFrozen(connection: Connection, scope: Scope, workspaceId: String, canonicalBody: String): ApiResult<WorktreeOpenResponse> {
            worktreeCalls++
            worktreeTargets += workspaceId
            worktreeBodies += canonicalBody
            val requestId = Json.parseToJsonElement(canonicalBody).jsonObject.getValue("requestId").jsonPrimitive.content
            if (launchedIds.add(requestId)) worktreeEffects++
            worktreeEntered?.complete(Unit)
            worktreeGate?.await()
            return if (worktreeCalls == 1) firstWorktreeResponse else replayWorktreeResponse
        }
        var processCalls = 0
        var processAddress: PaneAddress? = null
        override suspend fun paneProcesses(connection: Connection, address: PaneAddress): ApiResult<PaneProcessesResponse> {
            processCalls++
            processAddress = address
            return ApiResult.Success(PaneProcessesResponse(true, address.paneId), 200)
        }

        var changesCalls = 0
        var lastChangesTarget: ChangesTarget? = null
        var lastChangesScope: Scope? = null
        var changesFailure: ApiFailure? = null

        override suspend fun changes(
            connection: Connection,
            target: ChangesTarget,
            scope: Scope,
            lookup: ChangesLookup,
        ): ApiResult<ChangesListAnswer> {
            changesCalls++
            lastChangesTarget = target
            lastChangesScope = scope
            changesFailure?.let { return ApiResult.Failure(it) }
            return ApiResult.Success(ChangesListAnswer(target, null, null, ChangesListState.Unavailable("no-git")), 200)
        }

        override suspend fun pane(
            connection: Connection,
            address: PaneAddress,
            lines: Int,
            etag: String?,
            markSeen: Boolean,
        ): ApiResult<PaneReadResponse> {
            paneLines += lines
            paneEtags += etag
            paneFailure?.let { return ApiResult.Failure(it) }
            paneValue?.let { return ApiResult.Success(it, status = 200, etag = "\"bounded\"") }
            if (etag != null) return ApiResult.NotModified(etag)
            val host = address.scope.host ?: "local"
            return ApiResult.Success(
                PaneReadResponse(address.paneId, "screen-$host", false, 1),
                status = 200,
                etag = "\"$host\"",
            )
        }

        override suspend fun reply(
            connection: Connection,
            address: PaneAddress,
            text: String,
            submit: Boolean,
            expectedPrompt: String?,
        ): ApiResult<ActionResponse> {
            replyCalls += 1
            replyExpectedPrompt = expectedPrompt
            return replyResult
        }

        override suspend fun health(connection: Connection): ApiResult<HealthResponse> = error("unused")
        override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> {
            snapshotApiFailure?.let { return ApiResult.Failure(it) }
            if (snapshotFailure) return ApiResult.Failure(ApiFailure.Network("offline"))
            snapshotValue?.let { return ApiResult.Success(it, 200) }
            return ApiResult.Success(
                SnapshotResponse(
                    bridge = "1.5.0",
                    device = snapshotDevice,
                    agents = emptyList(),
                    shellPanes = emptyList(),
                    workspaces = emptyList(),
                    tabs = emptyList(),
                    ts = 1,
                ),
                200,
            )
        }
        override suspend fun refresh(connection: Connection, scope: Scope): ApiResult<ActionResponse> = error("unused")
        override suspend fun pair(origin: CollieOrigin, code: String, label: String): ApiResult<PairResult> { pairCalls++; return pairAction() }
        override suspend fun devices(connection: Connection): ApiResult<DevicesResponse> = error("unused")
        override suspend fun revokeDevice(connection: Connection, label: String): ApiResult<DevicesResponse> {
            revokeCalls += 1
            return revokeResult
        }
        override suspend fun setNotificationSnooze(
            connection: Connection,
            snoozedUntil: Long?,
        ): ApiResult<NotificationState> {
            snoozeCalls += 1
            return ApiResult.Success(NotificationState(snoozedUntil), 200)
        }
        override suspend fun dismissUpdate(
            connection: Connection,
            version: String,
            scope: UpdateDismissalScope,
        ): ApiResult<UpdateInfo> {
            dismissCalls += 1
            dismissedVersion = version
            dismissedScope = scope
            return ApiResult.Success(
                UpdateInfo(
                    current = "1.5.0", latest = "1.8.0", latestUrl = null, releaseAvailable = true,
                    majorAvailable = null, majorUrl = null, bridgeStale = false, checkedAt = 1,
                    dismissedVersion = version.takeIf { scope == UpdateDismissalScope.OFFER },
                    dismissedCrewVersion = version.takeIf { scope == UpdateDismissalScope.CREW },
                ),
                200,
            )
        }
        override suspend fun startUpdate(
            connection: Connection,
            target: String,
            major: Boolean,
            peersOnly: Boolean,
        ): ApiResult<UpdateStartResponse> {
            updateCalls += 1
            return error("unused")
        }
        override suspend fun keys(
            connection: Connection,
            address: PaneAddress,
            keys: List<String>,
            expectedPrompt: String?,
        ): ApiResult<ActionResponse> {
            keysCalls += 1
            keysExpectedPrompt = expectedPrompt
            return ApiResult.Success(ActionResponse(true), 200)
        }

        override suspend fun transcribe(
            connection: Connection,
            audio: AudioUpload,
        ): ApiResult<SttResponse> {
            transcribeCalls += 1
            return ApiResult.Success(SttResponse(ok = true, text = "draft"), 200)
        }
    }

    private class TestCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = CipherEnvelope(
            ByteArray(12) { 3 }, plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray(),
        )
        override fun decrypt(envelope: CipherEnvelope): ByteArray =
            envelope.ciphertext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private companion object {
        const val OUTCOME_UNKNOWN_CODE = "launch.outcome_unknown"
    }
}
