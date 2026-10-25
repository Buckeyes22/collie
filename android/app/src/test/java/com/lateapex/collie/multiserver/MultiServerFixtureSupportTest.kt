package com.lateapex.collie.multiserver

import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CollieApiClient
import com.lateapex.collie.network.FailureFactor
import com.lateapex.collie.network.FailureSource
import com.lateapex.collie.network.retiresPairing
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MultiServerFixtureSupportTest {
    @Test
    fun realConfigCapabilitiesRemainWithTheEndpointThatReportedThem() = runBlocking {
        MultiEndpointHttpsFixture().use { fixture ->
            val (a, b) = fixture.endpoints
            a.success(a.configResponse())
            b.success(b.configResponse())
            val api = CollieApiClient(fixture.client, kotlinx.serialization.json.Json { ignoreUnknownKeys = true })
            val configA = (api.config(connection(a)) as ApiResult.Success).value
            val configB = (api.config(connection(b)) as ApiResult.Success).value
            val flagsA = requireNotNull(configA.control)
            val flagsB = requireNotNull(configB.control)
            assertEquals(a.identity.capabilities, flagsA.capabilities.filterValues { it }.keys)
            assertEquals(b.identity.capabilities, flagsB.capabilities.filterValues { it }.keys)
            assertTrue(flagsA.supportsNew("paneLayout"))
            assertFalse(flagsB.supportsNew("paneLayout"))
            assertFalse(flagsA.supportsNew("guardedQueuedSend"))
            assertTrue(flagsB.supportsNew("guardedQueuedSend"))
            for (endpoint in listOf(a, b)) {
                val request = requireNotNull(endpoint.takeRequest())
                assertEquals(endpoint.identity.mount + "api/config", request.target)
                assertEquals("Bearer ${endpoint.identity.token}", request.headers["Authorization"])
                assertEquals(1, endpoint.server.requestCount)
            }
        }
    }

    @Test
    fun httpsEndpointsKeepIndependentIdentityAndProveWhichServerReceivedTheRequest() {
        MultiEndpointHttpsFixture().use { fixture ->
            val (a, b) = fixture.endpoints
            a.success(a.healthResponse())
            b.success(b.healthResponse())
            a.success(a.snapshotResponse())
            b.success(b.snapshotResponse())

            runBlocking {
                val api = CollieApiClient(fixture.client, kotlinx.serialization.json.Json { ignoreUnknownKeys = true })
                val responseA = api.health(connection(a)) as ApiResult.Success
                val responseB = api.health(connection(b)) as ApiResult.Success
                assertEquals(a.identity.build, responseA.value.version)
                assertEquals(b.identity.build, responseB.value.version)
                val snapshotA = api.snapshot(connection(a)) as ApiResult.Success
                val snapshotB = api.snapshot(connection(b)) as ApiResult.Success
                assertEquals(a.identity.marker, snapshotA.value.bridge)
                assertEquals(b.identity.marker, snapshotB.value.bridge)
            }

            val requestsA = listOf(a.takeRequest()!!, a.takeRequest()!!)
            val requestsB = listOf(b.takeRequest()!!, b.takeRequest()!!)
            assertEquals(listOf("/alpha/collie/api/health", "/alpha/collie/api/snapshot"), requestsA.map { it.target })
            assertEquals(listOf("/beta/collie/api/health", "/beta/collie/api/snapshot"), requestsB.map { it.target })
            assertTrue(requestsA.all { it.headers["Authorization"] == "Bearer ${a.identity.token}" })
            assertTrue(requestsB.all { it.headers["Authorization"] == "Bearer ${b.identity.token}" })
            assertEquals(2, a.server.requestCount)
            assertEquals(2, b.server.requestCount)
            assertEquals(a.identity.paneId, b.identity.paneId)
            assertEquals(a.identity.sessionId, b.identity.sessionId)
            assertFalse(a.identity.capabilities == b.identity.capabilities)
        }
    }

    @Test
    fun responseGateHoldsAndReleasesOneEndpointWithoutWallClockSleep() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val gate = DeterministicGate()
            endpoint.holdResponses(gate)
            val completed = CountDownLatch(1)
            val responseMarker = arrayOfNulls<String>(1)
            val call = fixture.client.newCall(request(endpoint))
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    completed.countDown()
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.use { responseMarker[0] = it.body.string() }
                    completed.countDown()
                }
            })

            assertTrue("request entered endpoint dispatcher", gate.awaitEntered())
            assertEquals("request reached only the chosen endpoint", 1, endpoint.server.requestCount)
            assertEquals("response remains held until explicit release", 1L, completed.count)
            gate.release()
            assertTrue("released response completes", completed.await(2, TimeUnit.SECONDS))
            assertEquals("held:${endpoint.identity.marker}", responseMarker[0])
            assertNull("other endpoint receives no request", fixture.endpoints[1].takeRequest(10, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun droppedMutationReplyIsObservableAsOneAcceptedRequestAndNoRetry() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            endpoint.dropNextReplyAfterMutation()
            val request = Request.Builder()
                .url(endpoint.baseUrl + "api/pane/workspace%3Ashared-pane/reply")
                .header("Authorization", "Bearer ${endpoint.identity.token}")
                .post("send once".toRequestBody())
                .build()

            assertThrows(IOException::class.java) { fixture.client.newCall(request).execute() }
            val recorded = endpoint.takeRequest()!!
            assertEquals("POST", recorded.method)
            assertEquals("send once", requireNotNull(recorded.body).utf8())
            assertEquals(1, endpoint.server.requestCount)
        }
    }

    @Test
    fun gatewayAndPairingRefusalsAreDistinguishedByTheProductionApiParser() = runBlocking {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            endpoint.gatewayForbidden()
            endpoint.pairingDenied()
            val api = CollieApiClient(fixture.client, kotlinx.serialization.json.Json { ignoreUnknownKeys = true })

            val gateway = api.health(connection(endpoint)) as ApiResult.Failure
            val gatewayError = gateway.error as ApiFailure.Http
            assertEquals(403, gatewayError.status)
            assertEquals(FailureSource.GATEWAY, gatewayError.source)
            assertFalse(gatewayError.retiresPairing())

            val pairing = api.health(connection(endpoint)) as ApiResult.Failure
            val pairingError = pairing.error as ApiFailure.Http
            assertEquals(401, pairingError.status)
            assertEquals(FailureSource.COLLIE, pairingError.source)
            assertEquals(FailureFactor.PAIRING, pairingError.factor)
            assertEquals("pairing.expired", pairingError.code)
            assertTrue(pairingError.retiresPairing())
            assertEquals(2, endpoint.server.requestCount)
        }
    }

    @Test
    fun coroutineGateAndInjectedSchedulersAdvanceOnlyWhenTheTestCommandsThem() = runTest {
        val gate = CoroutineGate()
        var resumed = false
        launch {
            gate.enterAndWait()
            resumed = true
        }
        runCurrent()
        gate.awaitEntered()
        assertFalse(resumed)
        gate.release()
        runCurrent()
        assertTrue(resumed)

        val time = FixtureCoroutineTime(testScheduler)
        assertEquals(0L, time.nowMillis)
        time.advanceBy(250)
        assertEquals(250L, time.nowMillis)
    }

    @Test
    fun persistenceAndMigrationFaultsFireOnceAtNamedBoundaries() {
        val faults = PersistenceFaults().apply { failOnceAt(PersistenceFaults.Point.BEFORE_COMMIT) }
        assertThrows(IOException::class.java) { faults.checkpoint(PersistenceFaults.Point.BEFORE_COMMIT) }
        faults.checkpoint(PersistenceFaults.Point.BEFORE_COMMIT)

        val crashes = MigrationCrashPoints().apply { crashOnceAt(MigrationCrashPoints.Point.AFTER_NEW_COMMIT) }
        val crash = assertThrows(SimulatedMigrationCrash::class.java) {
            crashes.checkpoint(MigrationCrashPoints.Point.AFTER_NEW_COMMIT)
        }
        assertEquals(MigrationCrashPoints.Point.AFTER_NEW_COMMIT, crash.point)
        crashes.checkpoint(MigrationCrashPoints.Point.AFTER_NEW_COMMIT)

        val order = mutableListOf<String>()
        val scheduler = FixtureClockScheduler(10)
        scheduler.schedule(30) { order += "later" }
        val cancelled = scheduler.schedule(10) { order += "cancelled" }
        cancelled.close()
        scheduler.schedule(10) { order += "first" }
        scheduler.advanceBy(10)
        assertEquals(listOf("first"), order)
        assertEquals(20L, scheduler.nowMillis)
        assertEquals(1, scheduler.pendingCount)
        scheduler.advanceBy(20)
        assertEquals(listOf("first", "later"), order)
    }

    @Test
    fun cipherFaultWrapperFailsOnlyTheRequestedOperationAndDoesNotRequireRealCredentials() {
        val delegate = object : SecretCipher {
            override fun encrypt(plaintext: ByteArray) = CipherEnvelope(byteArrayOf(1), plaintext.copyOf())
            override fun decrypt(envelope: CipherEnvelope) = envelope.ciphertext.copyOf()
        }
        val cipher = FaultInjectingSecretCipher(delegate)
        cipher.failNextEncrypt = true
        assertThrows(IOException::class.java) { cipher.encrypt("fixture".encodeToByteArray()) }
        val encrypted = cipher.encrypt("fixture".encodeToByteArray())
        assertEquals("fixture", cipher.decrypt(encrypted).decodeToString())
        cipher.failNextDecrypt = true
        assertThrows(IOException::class.java) { cipher.decrypt(encrypted) }
        assertNotNull(encrypted)
    }

    private fun request(endpoint: MultiEndpointHttpsFixture.Endpoint) = Request.Builder()
        .url(endpoint.baseUrl + "api/health")
        .header("Authorization", "Bearer ${endpoint.identity.token}")
        .build()

    private fun connection(endpoint: MultiEndpointHttpsFixture.Endpoint) = Connection(
        origin = CollieOrigin(endpoint.baseUrl),
        label = endpoint.identity.id,
        token = endpoint.identity.token,
    )
}
