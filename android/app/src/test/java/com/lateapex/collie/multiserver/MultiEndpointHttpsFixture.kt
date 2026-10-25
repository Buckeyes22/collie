package com.lateapex.collie.multiserver

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.Closeable
import java.util.concurrent.TimeUnit
import com.lateapex.collie.network.BridgeConfigResponse
import com.lateapex.collie.network.ControlCapabilityResponse
import kotlinx.serialization.json.Json

/** A disposable endpoint identity. Pane and session IDs intentionally match across servers. */
internal data class FixtureServerIdentity(
    val id: String,
    val mount: String,
    val token: String,
    val marker: String,
    val build: String,
    val capabilities: Set<String>,
    val paneId: String = "workspace:shared-pane",
    val sessionId: String = "shared-session",
) {
    override fun toString(): String =
        "FixtureServerIdentity(id=$id, mount=$mount, token=<redacted>, marker=$marker, build=$build, capabilities=$capabilities, paneId=$paneId, sessionId=$sessionId)"
}

/** Two independently addressed HTTPS endpoints with a shared test-only trust anchor. */
internal class MultiEndpointHttpsFixture(
    val identities: List<FixtureServerIdentity> = listOf(
        FixtureServerIdentity("server-a", "/alpha/collie/", "fixture-token-a", "marker-a", "build-a", setOf("controlOperations", "paneLayout")),
        FixtureServerIdentity("server-b", "/beta/collie/", "fixture-token-b", "marker-b", "build-b", setOf("controlOperations", "guardedQueuedSend")),
    ),
) : Closeable {
    init {
        require(identities.size >= 2)
        require(identities.map { it.id }.toSet().size == identities.size)
        require(identities.map { it.token }.toSet().size == identities.size)
        require(identities.map { it.mount }.toSet().size == identities.size)
        require(identities.all { it.mount.startsWith('/') && it.mount.endsWith('/') })
        require(identities.map { it.paneId }.distinct().size == 1)
        require(identities.map { it.sessionId }.distinct().size == 1)
    }

    private val certificate = HeldCertificate.Builder()
        .commonName("localhost")
        .addSubjectAlternativeName("localhost")
        .build()
    private val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
    private val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    val client: OkHttpClient = OkHttpClient.Builder()
        .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    val endpoints: List<Endpoint> = identities.map { identity ->
        val server = MockWebServer().apply {
            useHttps(serverTls.sslSocketFactory())
            start()
        }
        Endpoint(identity, server)
    }

    inner class Endpoint internal constructor(
        val identity: FixtureServerIdentity,
        val server: MockWebServer,
    ) {
        val baseUrl: String get() = server.url(identity.mount).toString()

        fun success(body: String = "{}") {
            server.enqueue(MockResponse.Builder()
                .setHeader("Content-Type", "application/json")
                .setHeader("X-Collie-Fixture-Server", identity.marker)
                .setHeader("X-Collie-Fixture-Build", identity.build)
                .body(body)
                .build())
        }

        fun healthResponse() =
            """{"ok":true,"version":"${identity.build}","deposed":false,"mode":"solo"}"""

        fun snapshotResponse(timestamp: Long = 1L) =
            """{"bridge":"${identity.marker}","agents":[],"shellPanes":[],"workspaces":[],"tabs":[],"sessions":[],"ts":$timestamp}"""

        /** Real API flags, including explicit false for features supported only by another owner. */
        fun configResponse(): String = Json.encodeToString(BridgeConfigResponse.serializer(),
            BridgeConfigResponse(control = ControlCapabilityResponse(
                identities.flatMap { it.capabilities }.toSortedSet().associateWith { it in identity.capabilities },
            )))

        fun gatewayForbidden() = errorResponse(403, "gateway", "access.denied")

        fun pairingDenied() = errorResponse(401, "collie", "pairing.expired", "pairing")

        fun errorResponse(status: Int, source: String, code: String, factor: String? = null) {
            val builder = MockResponse.Builder()
                .code(status)
                .setHeader("Content-Type", "application/json")
                .setHeader("X-Collie-Error-Source", source)
                .setHeader("X-Collie-Response-Source", source)
                .setHeader("X-Collie-Error-Code", code)
            factor?.let { builder.setHeader("X-Collie-Error-Factor", it) }
            server.enqueue(builder.body("""{"error":"fixture refusal","code":"$code"}""").build())
        }

        /** Holds a response on the server worker until the test explicitly releases it. */
        fun holdResponses(gate: DeterministicGate) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    gate.enterAndWait()
                    return MockResponse.Builder()
                        .setHeader("X-Collie-Fixture-Server", identity.marker)
                        .body("held:${identity.marker}")
                        .build()
                }
            }
        }

        /** The server accepts the mutation and drops its reply; callers must not infer it was unsent. */
        fun dropNextReplyAfterMutation() {
            server.enqueue(MockResponse.Builder()
                .onResponseStart(mockwebserver3.SocketEffect.CloseSocket())
                .build())
        }

        fun takeRequest(timeout: Long = 2, unit: TimeUnit = TimeUnit.SECONDS): RecordedRequest? =
            server.takeRequest(timeout, unit)
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        endpoints.forEach { it.server.close() }
    }
}
