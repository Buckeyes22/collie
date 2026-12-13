package com.lateapex.collie.ui

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiResult
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.hamcrest.Matchers.equalTo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual native HTTPS, isolated pairing service, saved registry, Dashboard and pane destination. */
@RunWith(AndroidJUnit4::class)
class NativeHttpsFixtureTest {
    @Test fun actualMountedHttpsPairingPaneAndDashboardUseProductionNativeTransport() {
        NativeInstrumentationGuard.requireOwnedHttpsFixture()
        val originText = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureOrigin"))
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val origin = com.lateapex.collie.network.OriginValidator().requireValid(originText)
        val cert = InstrumentationRegistry.getInstrumentation().context.assets.open("native-https-fixture-cert.pem").use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("owned-fixture", cert) }
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
        val trust = managers.trustManagers.single() as X509TrustManager
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val fixtureHost = requireNotNull(Uri.parse(origin.value).host)
        val fixtureClient = com.lateapex.collie.network.CollieApiClient.defaultHttpClient().newBuilder()
            .sslSocketFactory(tls.socketFactory, trust).proxy(java.net.Proxy.NO_PROXY)
            .dns(okhttp3.Dns { hostname ->
                if (hostname != fixtureHost) throw java.net.UnknownHostException("Outside the exact HTTPS fixture host")
                okhttp3.Dns.SYSTEM.lookup(hostname)
            }).build()
        var record: com.lateapex.collie.data.ServerRegistryRecord? = null
        try {
            val authority = requireNotNull(Uri.parse(origin.value).encodedAuthority)
            val bootstrap = "https://$authority/fixture-test/bootstrap"
            val code = fixtureClient.newCall(Request.Builder().url(bootstrap).build()).execute().use { response ->
                assertEquals(200, response.code)
                kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    .parseToJsonElement(requireNotNull(response.body).string())
                    .jsonObject.getValue("code").jsonPrimitive.content
            }
            val navigationRevision = app.container.dashboardNavigation.capture().revision
            val pairing = androidx.test.core.app.ActivityScenario.launchActivityForResult<ServerPairingActivity>(
                ServerPairingActivity.addIntent(app, navigationRevision),
            )
            val resultData = try {
                onView(withTagValue(equalTo("server-name"))).perform(replaceText("Owned HTTPS fixture"), closeSoftKeyboard())
                onView(withTagValue(equalTo("server-origin"))).perform(replaceText(origin.value), closeSoftKeyboard())
                onView(withTagValue(equalTo("device-label"))).perform(replaceText(fixtureDeviceLabel("Owned HTTPS phone")), closeSoftKeyboard())
                onView(withTagValue(equalTo("pairing-code"))).perform(replaceText(code), closeSoftKeyboard())
                onView(withTagValue(equalTo("submit"))).perform(scrollTo(), click())
                awaitNativePairingDone()
                onView(withTagValue(equalTo("cancel"))).perform(click())
                pairing.result.resultData
            } finally {
                pairing.close()
            }
            val saved = requireNotNull(ServerPairingActivity.parseResult(resultData))
            assertEquals(ServerPairingActivity.RESULT_SAVED_SERVER, saved.kind)
            val incarnation = requireNotNull(saved.credentialIncarnation)
            record = requireNotNull(app.container.serverRegistry.find(saved.serverId))
            assertEquals(saved.serverId, record!!.serverId)
            assertEquals(incarnation, record!!.credentialIncarnationId)
            assertTrue("The actual pairing service must commit an encrypted paired credential", record!!.activeConnection?.isPaired == true)

            val dashboardIntent = ServerNavigationEnvelope(
                saved.serverId,
                NavigationTarget(NavigationTargetKind.SERVER_HOME),
                incarnation,
            ).putOn(Intent(app, DashboardActivity::class.java))
            ActivityScenario.launch<DashboardActivity>(dashboardIntent).use { scenario ->
                val deadline = android.os.SystemClock.uptimeMillis() + 15_000L
                var rendered = false
                var actualDestination: ActivityServerDestination? = null
                var actualReadContext: com.lateapex.collie.data.ScopedReadContext? = null
                while ((!rendered || actualDestination == null || actualReadContext == null) && android.os.SystemClock.uptimeMillis() < deadline) {
                    Thread.sleep(100)
                    scenario.onActivity { activity ->
                        val retained = ActivityServerDestination.retain(activity, app.container)
                        if (retained.serverId == saved.serverId && retained.credentialIncarnation == incarnation && retained.hasLane) {
                            actualDestination = retained
                            actualReadContext = retained.repository.readContext()
                        }
                        val rows = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.pane_list)
                        rendered = (rows.adapter?.itemCount ?: 0) > 0
                    }
                }
                assertTrue("Actual HTTPS snapshot did not reach the exact saved-server Dashboard", rendered)
                val retained = requireNotNull(actualDestination)
                val actor = requireNotNull(actualReadContext)
                val config = runBlocking { retained.repository.config(expectedContext = actor) }
                assertTrue("Actual mounted HTTPS config did not reach the retained Dashboard lane", config is ApiResult.Success)
                val snapshot = runBlocking { retained.repository.snapshot(expectedContext = actor) }
                assertTrue("Actual mounted HTTPS snapshot did not reach the retained Dashboard lane", snapshot is ApiResult.Success)
                assertTrue("The retained saved-server lane must permit paired writes", retained.repository.writesAllowed())
                assertTrue("Production encrypted pairing must persist a bearer", record!!.activeConnection?.token?.isNotBlank() == true)
            }

            val expectedNodes = InstrumentationRegistry.getArguments().getString("fixtureExpectedNodes")
            if (expectedNodes == "3") {
                val crewIntent = ServerNavigationEnvelope(saved.serverId,
                    NavigationTarget(NavigationTargetKind.CREW), incarnation).putOn(Intent(app, PackActivity::class.java))
                ActivityScenario.launch<PackActivity>(crewIntent).use { crewScenario ->
                    val deadline = android.os.SystemClock.uptimeMillis() + 15_000L
                    var verified = false
                    while (!verified && android.os.SystemClock.uptimeMillis() < deadline) {
                        Thread.sleep(100)
                        crewScenario.onActivity { activity ->
                            val nodes = activity.findViewById<PackFormationView>(R.id.pack_formation).laidOutNodes
                            verified = nodes.size == 3 && nodes.count { it.member.health == "reachable" } == 3 &&
                                nodes.count { it.role == PackFormationRole.LEAD } == 1
                        }
                    }
                    assertTrue("The actual HTTPS Crew snapshot must retain three reachable members and one lead", verified)
                }
            }
            val expectedPanes = if (expectedNodes == "3") listOf(
                Triple("crew-peer-a", "fixture:peer-a", "actual HTTPS Crew peer A"),
                Triple("crew-peer-b", "fixture:peer-b", "actual HTTPS Crew peer B"),
            ) else emptyList()
            for ((host, paneId, expectedText) in expectedPanes + listOf(Triple(null, "fixture:pane", "actual HTTPS native fixture"))) {
                val scope = Scope(host = host)
                val paneIntent = Intent(app, PaneActivity::class.java)
                    .putExtra(PaneActivity.EXTRA_PANE_ID, paneId)
                    .putExtra(PaneActivity.EXTRA_AGENT, "shell")
                ServerNavigationEnvelope(saved.serverId,
                    NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = paneId), incarnation).putOn(paneIntent)
                ActivityScenario.launch<PaneActivity>(paneIntent).use { scenario ->
                    val deadline = android.os.SystemClock.uptimeMillis() + 15_000L
                    var visible = false
                    // Pane text and the authorizing snapshot arrive independently.
                    var writable = false
                    while ((!visible || !writable) && android.os.SystemClock.uptimeMillis() < deadline) {
                        Thread.sleep(100)
                        scenario.onActivity { activity ->
                            fun walk(view: android.view.View): Boolean {
                                if (view is android.widget.TextView && view.text?.contains(expectedText) == true && view.isShown) return true
                                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) if (walk(view.getChildAt(i))) return true
                                return false
                            }
                            visible = walk(activity.window.decorView)
                            writable = activity.findViewById<android.view.View>(R.id.send_button)?.isEnabled == true
                        }
                    }
                    assertTrue("Actual mounted HTTPS pane read did not render for ${host ?: "lead"}", visible)
                    onView(withId(R.id.send_button)).check(matches(isEnabled()))
                }
            }

            // Installing the fixture CA must not relax hostname verification or platform trust.
            val base = java.net.URI(origin.value)
            val wrong = fixtureClient.newBuilder().dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }).build()
            var mismatch = false
            try {
                wrong.newCall(Request.Builder().url("https://wrong-fixture.invalid:${base.port}/fixture/api/health").build())
                    .execute().close()
            } catch (_: SSLPeerUnverifiedException) { mismatch = true }
            assertTrue("Fixture client bypassed hostname verification", mismatch)
            var untrusted = false
            try { OkHttpClient().newCall(Request.Builder().url(origin.value + "api/health").build()).execute().close() }
            catch (_: SSLHandshakeException) { untrusted = true }
            assertTrue("Platform defaults must not trust the fixture CA", untrusted)
        } finally {
            record?.let { captured ->
                val current = app.container.serverRegistry.find(captured.serverId)
                if (current != null && current.credentialIncarnationId == captured.credentialIncarnationId &&
                    current.activeConnection === captured.activeConnection) {
                    app.container.serverRemovalCoordinator.remove(captured)
                }
            }
            fixtureClient.dispatcher.executorService.shutdown()
            fixtureClient.connectionPool.evictAll()
        }
    }
}
