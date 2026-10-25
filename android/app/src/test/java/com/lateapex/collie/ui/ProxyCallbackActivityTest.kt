package com.lateapex.collie.ui

import android.content.Intent
import android.net.Uri
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.auth.ProxyHttpsFixture
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.custodyVersion
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ProxyCallbackActivityTest {
    @Test fun manifestResolvesTheFixedAuthorityFreeCallbackToTheExportedDispatcher() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val callback = Intent(Intent.ACTION_VIEW, Uri.parse("com.lateapex.collie:/oauth2redirect?state=fixture-state&code=private-code"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .setPackage(context.packageName)
        val resolved = context.packageManager.resolveActivity(callback, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        assertNotNull("Registered fixed callback must resolve through the actual manifest", resolved)
        assertEquals(OpenLinkActivity::class.java.name, resolved!!.activityInfo.name)
        assertTrue(resolved.activityInfo.exported)
    }

    @Test fun fixedCallbackRoutesOnlyAnInternalOneShotIdAndDestroysExternalIntentData() {
        ProxyHttpsFixture().use { issuer ->
            val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<CollieApplication>()
            // Discard the generic issuer fixture's legacy source record; import the reviewed
            // profile only into the actual saved lane's encrypted owner-indexed custody.
            issuer.store.clear()
            val factory = runtimeFactoryForFixture(app.container) as com.lateapex.collie.ServerRuntimeFactory
            set(factory, "proxySigningKey", issuer.key)
            factory.beforeLanePublicationForTesting = { lane ->
                set(lane.proxyCoordinator, "credentialClient", issuer.client)
            }
            val owner = LegacyFixtureDependencies.captureOwner(app.container, issuer.connection)
            issuer.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().body(
                    if (request.url.encodedPath.endsWith("openid-configuration")) issuer.discovery() else issuer.jwks(),
                ).build()
            }
            val originalIntent = owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_SETTINGS))
                .putOn(Intent(app, ProxySignInActivity::class.java))
            val original = Robolectric.buildActivity(ProxySignInActivity::class.java, originalIntent).create().start().resume()
            var claimed: ProxyCallbackHandoff.OwnedCallback? = null
            try {
                val destination = ActivityServerDestination.retain(original.get(), app.container)
                val actor = destination.repository.readContext()!!
                set(destination.proxyCoordinator, "credentialClient", issuer.client)
                destination.proxyCoordinator.importProfile(issuer.rawProfile, actor)
                val authorization = destination.proxyCoordinator.begin(actor)
                assertEquals(actor.custodyVersion, app.container.proxyIdentityStore.record(actor)!!.transaction!!.custody)
                ProxyAuthorizationSessions.register(authorization, actor, destination)
                val state = Uri.parse(authorization).getQueryParameter("state")!!
                val raw = Uri.Builder().scheme("com.lateapex.collie").path("/oauth2redirect")
                    .appendQueryParameter("state", state).appendQueryParameter("code", "private-code")
                    .appendQueryParameter("iss", issuer.issuer).build().toString()
                val controller = Robolectric.buildActivity(OpenLinkActivity::class.java, Intent(Intent.ACTION_VIEW, Uri.parse(raw))).create()
                try {
                    val activity = controller.get()
                    val next = shadowOf(activity).nextStartedActivity
                    assertNotNull(next)
                    assertEquals(ProxySignInActivity::class.java.name, next.component!!.className)
                    assertNull(next.data); assertNull(activity.intent.data)
                    assertEquals(setOf(ProxySignInActivity.EXTRA_CALLBACK_ID, ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION), next.extras!!.keySet())
                    val routed = (ServerNavigationEnvelope.fromIntent(next) as NavigationDecodeResult.Valid).envelope
                    assertEquals(owner.serverId, routed.serverId)
                    assertEquals(owner.credentialIncarnation, routed.expectedCredentialIncarnation)
                    val id = next.getStringExtra(ProxySignInActivity.EXTRA_CALLBACK_ID)!!
                    assertFalse(id.contains("private-code"))
                    val handoff = ProxyCallbackHandoff.consumeOwned(id)!!
                    claimed = handoff
                    assertEquals(raw, handoff.callback)
                    assertSame(actor, handoff.actor)
                    assertSame(destination.repository, handoff.session!!.repository)
                    assertSame(destination.proxyCoordinator, handoff.session!!.coordinator)
                    assertNull(ProxyCallbackHandoff.consume(id))
                    assertTrue(activity.isFinishing)
                    // The original session was claimed, so replaying even the same external
                    // callback cannot create a second internal handoff or acquire new authority.
                    val replay = Robolectric.buildActivity(OpenLinkActivity::class.java, Intent(Intent.ACTION_VIEW, Uri.parse(raw))).create()
                    try {
                        assertNull(shadowOf(replay.get()).nextStartedActivity)
                        assertNull(replay.get().intent.data)
                        assertTrue(replay.get().isFinishing)
                    } finally { replay.destroy() }
                } finally { controller.destroy() }
            } finally {
                original.pause().stop()
                claimed?.session?.close()
                original.destroy()
                factory.beforeLanePublicationForTesting = {}
            }
        }
    }

    @Test fun fixedCallbackWithoutOriginalSessionIsRefusedAndErasesExternalData() {
        val input = Intent(Intent.ACTION_VIEW, Uri.parse("com.lateapex.collie:/oauth2redirect?state=missing-original-session&code=private-code"))
        val controller = Robolectric.buildActivity(OpenLinkActivity::class.java, input).create()
        try {
            assertNull(shadowOf(controller.get()).nextStartedActivity)
            assertNull(controller.get().intent.data)
            assertTrue(controller.get().isFinishing)
        } finally { controller.destroy() }
    }
    @Test fun foreignAuthorityPathFragmentActionAndArbitraryHttpLinksNeverReachSignIn() {
        for(raw in listOf("com.lateapex.collie://evil/oauth2redirect?code=x","com.lateapex.collie:/other?code=x","com.lateapex.collie:/oauth2redirect?code=x#fragment","https://issuer.example/oauth2redirect?code=x")) {
            val controller=Robolectric.buildActivity(OpenLinkActivity::class.java,Intent(Intent.ACTION_VIEW,Uri.parse(raw))).create()
            assertNull(shadowOf(controller.get()).nextStartedActivity);assertNull(controller.get().intent.data);controller.destroy()
        }
        val controller=Robolectric.buildActivity(OpenLinkActivity::class.java,Intent(Intent.ACTION_SEND,Uri.parse("com.lateapex.collie:/oauth2redirect?code=x"))).create()
        assertNull(shadowOf(controller.get()).nextStartedActivity);controller.destroy()
    }

    private fun set(owner: Any, name: String, value: Any) {
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value)
    }
}
