package com.lateapex.collie.instrumentation

import androidx.test.platform.app.InstrumentationRegistry
import com.lateapex.collie.AppContainer
import com.lateapex.collie.CollieApplication
import java.io.IOException
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Dns

/**
 * The instrumentation runner substitutes this Application before target Application.onCreate.
 * With no fixture mode it preserves the ordinary production graph and startup behavior. Fixture
 * modes are explicit and may run only under the already-isolated completion package.
 */
class InstrumentedCollieApplication : CollieApplication() {
    @Volatile private var fixtureMode: String? = null
    @Volatile private var ownedHttpsClient: OkHttpClient? = null

    override fun onCreate() {
        val args = InstrumentationRegistry.getArguments()
        val requestedMode = args.getString(ARG_FIXTURE_MODE)
        if (requestedMode != null) {
            check(packageName.startsWith(FIXTURE_PACKAGE_PREFIX)) {
                "Instrumentation fixtures require the isolated completion package"
            }
            check(requestedMode in SUPPORTED_FIXTURE_MODES) {
                "Unknown instrumentation fixture mode"
            }
            val runId = packageName.removePrefix(FIXTURE_PACKAGE_PREFIX)
            check(RUN_ID.matches(runId) && args.getString(ARG_FIXTURE_RUN_ID) == runId) {
                "Instrumentation fixture package and run ID must match"
            }
            if (requestedMode == MODE_OWNED_HTTPS) {
                // Fail closed before AppContainer construction, Keystore access or client creation.
                val origin = com.lateapex.collie.network.OriginValidator().requireValid(
                    requireNotNull(args.getString(ARG_FIXTURE_ORIGIN)) { "Owned HTTPS fixture origin is required" },
                )
                check(origin.value.startsWith("https://")) { "Owned HTTPS fixtures require HTTPS" }
                val cert = InstrumentationRegistry.getInstrumentation().context.assets.open(FIXTURE_CA_ASSET).use {
                    CertificateFactory.getInstance("X.509").generateCertificate(it)
                }
                val keys = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply {
                    load(null); setCertificateEntry("owned-fixture", cert)
                }
                val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
                val trust = managers.trustManagers.single() as X509TrustManager
                val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
                val fixtureHost = requireNotNull(origin.value.toHttpUrlOrNull()).host
                ownedHttpsClient = com.lateapex.collie.network.CollieApiClient.defaultHttpClient().newBuilder()
                    .sslSocketFactory(tls.socketFactory, trust)
                    .proxy(java.net.Proxy.NO_PROXY)
                    .dns(Dns { hostname ->
                        if (hostname != fixtureHost) throw java.net.UnknownHostException("Outside the exact HTTPS fixture host")
                        Dns.SYSTEM.lookup(hostname)
                    })
                    .addInterceptor(ExactFixtureOriginInterceptor(origin.value))
                    .build()
            }
        } else {
            check(args.getString(ARG_FIXTURE_ORIGIN) == null) {
                "An owned HTTPS origin requires an explicit fixture mode"
            }
        }
        fixtureMode = requestedMode
        super.onCreate()
    }

    override fun createContainer(): AppContainer {
        val container = super.createContainer()
        if (fixtureMode == null) return container

        // Configure only the unused base-client lazy, before startup can initialize it or publish
        // a runtime. Stores, Keystore aliases, repositories, actors and projections remain the
        // actual production composition for this disposable target package.
        val delegateField = AppContainer::class.java.getDeclaredField("baseHttpClient\$delegate")
            .apply { isAccessible = true }
        val original = delegateField.get(container) as Lazy<*>
        check(!original.isInitialized()) { "The base HTTP client was initialized before fixture setup" }
        val client = when (fixtureMode) {
            MODE_UI_RESPONSES -> noEgressClient
            MODE_OWNED_HTTPS -> requireNotNull(ownedHttpsClient)
            else -> error("Unsupported instrumentation fixture mode")
        }
        delegateField.set(container, lazyOf(client))
        return container
    }

    companion object {
        const val ARG_FIXTURE_MODE = "collieFixtureMode"
        const val ARG_FIXTURE_RUN_ID = "collieFixtureRunId"
        const val MODE_UI_RESPONSES = "ui-responses"
        const val MODE_OWNED_HTTPS = "owned-https"
        const val ARG_FIXTURE_ORIGIN = "fixtureOrigin"
        private const val FIXTURE_CA_ASSET = "native-https-fixture-cert.pem"
        private fun originHost(origin: String): String = requireNotNull(origin.toHttpUrlOrNull()).host
        private const val FIXTURE_PACKAGE_PREFIX = "com.lateapex.collie.completiontest.fixture."
        private val RUN_ID = Regex("[a-z][a-z0-9_]{0,39}")
        private val SUPPORTED_FIXTURE_MODES = setOf(MODE_UI_RESPONSES, MODE_OWNED_HTTPS)

        private class ExactFixtureOriginInterceptor(expected: String) : Interceptor {
            private val expectedUrl = requireNotNull(expected.toHttpUrlOrNull())
            private val mountPath = expectedUrl.encodedPath.let { if (it.endsWith('/')) it else "$it/" }

            override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
                val request = chain.request()
                val url = request.url
                val sameOrigin = url.scheme == expectedUrl.scheme && url.host == expectedUrl.host && url.port == expectedUrl.port
                val withinMount = mountPath == "/" || url.encodedPath.startsWith(mountPath)
                check(sameOrigin && withinMount) { "Owned HTTPS fixture refused a request outside its exact origin" }
                return chain.proceed(request)
            }
        }

        private val noEgressClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            OkHttpClient.Builder().addInterceptor {
                throw IOException("Instrumentation fixture transport is not configured")
            }.build()
        }
    }
}
