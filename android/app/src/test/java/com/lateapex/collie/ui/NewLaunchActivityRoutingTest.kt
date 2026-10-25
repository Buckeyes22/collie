package com.lateapex.collie.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/** Actual New and recipe Activities must keep their server owner through concurrent screen work. */
@RunWith(RobolectricTestRunner::class)
class NewLaunchActivityRoutingTest {
    private val scope = Scope(host = "peer", session = "same-session")

    @Test fun savedPrivateFormRequiresItsExactSavedServerAndScopeEvenWithMatchingCredentialProvenance() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val a = insert(app, https.endpoints[0])
            enqueueNewReplies(https.endpoints[0])
            val original = Robolectric.buildActivity(NewActivity::class.java,
                newIntent(app, a.serverId, checkNotNull(a.credentialIncarnationId))).create().start().resume()
            val saved = android.os.Bundle()
            try {
                await { original.get().window.decorView.descendantViews().filterIsInstance<TextView>()
                    .any { it.text == original.get().getString(com.lateapex.collie.R.string.new_empty) } }
                val cwd = NewActivity::class.java.getDeclaredField("cwd").apply { isAccessible = true }
                    .get(original.get()) as android.widget.EditText
                cwd.setText("/private-original-form")
                original.saveInstanceState(saved)
                assertEquals(a.serverId.value, saved.getString("new.formServerId"))
                for (differentServer in listOf(true, false)) {
                    val copied = android.os.Bundle(saved)
                    if (differentServer) copied.putString("new.formServerId", ServerId.random().value)
                    else copied.putBundle("new.formScope", android.os.Bundle().apply { putString("host", "other-host") })
                    enqueueNewReplies(https.endpoints[0])
                    val restored = Robolectric.buildActivity(NewActivity::class.java,
                        newIntent(app, a.serverId, checkNotNull(a.credentialIncarnationId))).create(copied)
                    try {
                        assertTrue("Mismatched inert form provenance must be scrubbed", copied.getString("new.cwd").isNullOrEmpty())
                        assertTrue(restored.get().window.decorView.descendantViews().filterIsInstance<TextView>()
                            .none { it.text.toString().contains("private-original-form") })
                    } finally { restored.destroy() }
                }
            } finally { original.pause().stop().destroy(); app.container.serverRuntimeManager.close() }
        }
    }

    @Test
    fun newAndRecipeRoutesKeepCapturedOwnerWhileAnotherServerScreenIsOpened() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val a = insert(app, https.endpoints[0])
            val b = insert(app, https.endpoints[1])
            enqueueNewReplies(https.endpoints[0])
            enqueueNewReplies(https.endpoints[1])

            val first = Robolectric.buildActivity(NewActivity::class.java, newIntent(app, a.serverId, checkNotNull(a.credentialIncarnationId)))
                .create().start().resume()
            var second: org.robolectric.android.controller.ActivityController<NewActivity>? = null
            try {
                await { first.get().window.decorView.descendantViews().filterIsInstance<TextView>().any { it.text == first.get().getString(com.lateapex.collie.R.string.new_empty) } }
                val openedSecond = Robolectric.buildActivity(NewActivity::class.java, newIntent(app, b.serverId, checkNotNull(b.credentialIncarnationId)))
                    .create().start().resume()
                second = openedSecond
                await { openedSecond.get().window.decorView.descendantViews().filterIsInstance<TextView>().any { it.text == openedSecond.get().getString(com.lateapex.collie.R.string.new_empty) } }

                val laneA = ActivityServerDestination.retain(first.get(), app.container)
                val laneB = ActivityServerDestination.retain(openedSecond.get(), app.container)
                assertNotSame(laneA.repository, laneB.repository)
                assertEquals(a.serverId, laneA.repository.readContext(scope, null)?.committedServerId)
                assertEquals(b.serverId, laneB.repository.readContext(scope, null)?.committedServerId)

                val recipes = first.get().window.decorView.descendantViews().filterIsInstance<MaterialButton>()
                    .single { it.text == first.get().getString(com.lateapex.collie.R.string.new_manage_recipes) }
                recipes.performClick()
                val childIntent = shadowOf(first.get()).nextStartedActivity
                val decoded = ServerNavigationEnvelope.fromIntent(childIntent) as NavigationDecodeResult.Valid
                assertEquals(a.serverId, decoded.envelope.serverId)
                assertEquals(a.credentialIncarnationId, decoded.envelope.expectedCredentialIncarnation)
                assertEquals(scope, decoded.envelope.target.scope)

                assertTrue(https.endpoints[0].server.requestCount >= 4)
                assertTrue(https.endpoints[1].server.requestCount >= 4)
                assertEquals("Bearer ${https.endpoints[0].identity.token}", https.endpoints[0].server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
                assertEquals("Bearer ${https.endpoints[1].identity.token}", https.endpoints[1].server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
            } finally {
                first.pause().stop().destroy()
                second?.pause()?.stop()?.destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    private fun newIntent(app: CollieApplication, id: ServerId, incarnation: String) =
        ServerNavigationEnvelope(id, NavigationTarget(NavigationTargetKind.NEW_LAUNCH, scope), incarnation)
            .putOn(NewActivity.intent(app, scope))

    private fun enqueueNewReplies(endpoint: MultiEndpointHttpsFixture.Endpoint) {
        endpoint.success(endpoint.snapshotResponse())
        endpoint.success(endpoint.snapshotResponse())
        endpoint.success("""{"launchers":[],"home":"/srv"}""")
        endpoint.success("""{"recent":[],"favourites":[],"home":"/srv"}""")
    }

    private fun configuredApplication(https: MultiEndpointHttpsFixture): CollieApplication {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        installControlReceiptFixtureCipher(app.container)
        app.container.serverRegistry.javaClass.getDeclaredField("cipher").apply {
            isAccessible = true
            set(app.container.serverRegistry, AgentFixtureCipher())
        }
        val factory = runtimeFactoryForFixture(app.container)
        factory.javaClass.getDeclaredField("sharedHttpClient").apply { isAccessible = true; set(factory, https.client) }
        return app
    }

    private fun insert(app: CollieApplication, endpoint: MultiEndpointHttpsFixture.Endpoint) =
        (app.container.serverRegistry.insert(SavedServer(ServerId.random(), "Same name", Connection(
            app.container.originValidator.requireValid(endpoint.baseUrl), "phone", endpoint.identity.token,
        ))) as RegistryMutationResult.Committed).capture.records.last()

    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < until)
        assertTrue("Expected production Activity route did not become ready", condition())
    }

    private fun View.descendantViews(): Sequence<View> = sequence {
        yield(this@descendantViews)
        if (this@descendantViews is ViewGroup) {
            for (index in 0 until this@descendantViews.childCount) {
                yieldAll(this@descendantViews.getChildAt(index).descendantViews())
            }
        }
    }
}
