package com.lateapex.collie.ui

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.PaneLayoutIntentOwner
import com.lateapex.collie.data.savedServerCustodyRoute
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.*
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Held real TLS reads retain their original gesture across stop/resume; no share/review replay. */
@RunWith(RobolectricTestRunner::class)
class LayoutRecipesPresentationTest {
    private val document = """{"workspaceId":"","tabId":"","focusedPaneId":"","zoomed":false,"root":{"type":"split","direction":"right","ratio":0.5,"first":{"type":"pane","label":"private first","command":["codex"]},"second":{"type":"pane","label":"private second","command":["claude"]}}}"""

    private inner class Fixture(private val heldSuffix: String, private val exported: String = document) : AutoCloseable {
        val https = MultiEndpointHttpsFixture()
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val heldCalls = AtomicInteger()
        val plans = AtomicInteger()
        val applied = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val controller: org.robolectric.android.controller.ActivityController<LayoutRecipesActivity>
        init {
            installControlReceiptFixtureCipher(app.container)
            app.container.serverRegistry.javaClass.getDeclaredField("cipher").apply { isAccessible = true; set(app.container.serverRegistry, AgentFixtureCipher()) }
            app.container.paneLayoutIntentStore.javaClass.getDeclaredField("cipher").apply { isAccessible = true; set(app.container.paneLayoutIntentStore, AgentFixtureCipher()) }
            val factory = runtimeFactoryForFixture(app.container)
            factory.javaClass.getDeclaredField("sharedHttpClient").apply { isAccessible = true; set(factory, https.client) }
            val endpoint = https.endpoints[0]
            endpoint.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    if (path.endsWith(heldSuffix) && heldCalls.incrementAndGet() == 1) {
                        entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
                    }
                    val body = when {
                        path.endsWith("/api/config") -> Json.encodeToString(BridgeConfigResponse.serializer(), BridgeConfigResponse(
                            mux = MuxConfigResponse(name = "herdr", capabilities = mapOf("portableLayouts" to true)),
                            control = ControlCapabilityResponse(mapOf("controlOperations" to true))))
                        path.endsWith("/api/snapshot") -> """{"bridge":"connected","agents":[{"paneId":"pane","workspaceId":"ws","workspaceLabel":"private workspace","workspaceNumber":1,"tabId":"tab","agent":"codex","status":"idle","cwd":"/private","focused":true}],"shellPanes":[],"workspaces":[],"tabs":[],"ts":42}"""
                        path.endsWith("/layout/export") -> """{"ok":true,"schema":1,"layout":$exported}"""
                        path.endsWith("/layout/split-ratio") -> {
                            applied += Json.parseToJsonElement(requireNotNull(request.body).utf8()) as JsonObject
                            return MockResponse.Builder().code(503).body("{}").build()
                        }
                        path.endsWith("/layout/plan") -> {
                            plans.incrementAndGet()
                            """{"ok":true,"planToken":"original-plan","expiresAt":${System.currentTimeMillis()+30_000},"workspaceId":"","effects":{"starts":[],"stops":[],"replacementClosesOldTabAfterCreation":false,"focusChanges":false}}"""
                        }
                        else -> "{}"
                    }
                    return MockResponse.Builder().code(200).body(body).build()
                }
            }
            val saved = SavedServer(ServerId.random(), "Layout owner", Connection(app.container.originValidator.requireValid(endpoint.baseUrl), "phone", endpoint.identity.token))
            val record = (app.container.serverRegistry.insert(saved) as RegistryMutationResult.Committed).capture.records.last()
            controller = Robolectric.buildActivity(LayoutRecipesActivity::class.java,
                ServerNavigationEnvelope(record.serverId, NavigationTarget(NavigationTargetKind.LAYOUT, subjectId = "pane"), record.credentialIncarnationId)
                    .putOn(Intent(app, LayoutRecipesActivity::class.java))).create().start().resume()
        }
        override fun close() {
            release.countDown(); controller.pause().stop().destroy(); app.container.serverRuntimeManager.close(); https.close()
        }
    }

    @Test fun resumedScreenRefreshesInterruptedCapabilityReadAndRejectsInvalidNodeWithoutPlanning() {
        Fixture("/api/config").use { f ->
            val activity = f.controller.get()
            val scroll = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as android.widget.ScrollView
            val content = scroll.getChildAt(0) as ViewGroup
            val notice = content.getChildAt(0) as android.widget.TextView
            val importButton = content.getChildAt(2)
            await { f.entered.count == 0L }
            assertFalse(importButton.isEnabled)
            f.controller.pause().stop().start().resume()
            f.release.countDown()
            await { importButton.isEnabled }
            assertEquals(activity.getString(com.lateapex.collie.R.string.portable_layout_intro), notice.text.toString())
            assertLayoutSafeInsets(scroll)
            assertTrue(importButton.performClick())
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            fun editor(view: View): EditText? = when (view) {
                is EditText -> view
                is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { editor(view.getChildAt(it)) }
                else -> null
            }
            requireNotNull(editor(requireNotNull(dialog.window).decorView)).setText(document.replace("\"split\"", "[]"))
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            await { notice.text.toString() == activity.getString(com.lateapex.collie.R.string.portable_layout_invalid) }
            assertEquals(0, f.plans.get())
        }
    }

    @Test fun exportAndRatioReviewUseVisibleControlsAndOnlyConfirmedRatioDispatches() =
        verifySplitPath(document, "", "[]")

    @Test fun nestedSplitReviewDisplaysTheEnteredDigitsAndSendsTheCorrespondingPath() {
        val nested = document.replace(
            """{"type":"pane","label":"private second","command":["claude"]}""",
            """{"type":"split","direction":"down","ratio":0.5,
                "first":{"type":"pane","label":"second","command":["claude"]},
                "second":{"type":"pane","label":"third","command":["codex"]}}""",
        )
        verifySplitPath(nested, " 1 ", "[true]")
    }

    private fun verifySplitPath(exported: String, path: String, expectedBits: String) {
        Fixture("/never-held", exported).use { f ->
            val activity = f.controller.get()
            val scroll = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as android.widget.ScrollView
            val content = scroll.getChildAt(0) as ViewGroup
            val ratio = content.getChildAt(3)
            await { ratio.isEnabled }
            content.getChildAt(1).performClick()
            var chooser: Intent? = null
            await { chooser = shadowOf(activity).nextStartedActivity; chooser != null }
            assertEquals(Intent.ACTION_CHOOSER, chooser!!.action)
            val share = requireNotNull(chooser!!.extras?.get(Intent.EXTRA_INTENT) as? Intent)
            assertEquals(Intent.ACTION_SEND, share.action)
            assertEquals("application/json", share.type)
            assertTrue(share.getStringExtra(Intent.EXTRA_TEXT)!!.contains("private first"))
            ratio.performClick()
            val form = ShadowDialog.getLatestDialog() as AlertDialog
            fun editors(view: View): List<EditText> = when (view) {
                is EditText -> listOf(view)
                is ViewGroup -> (0 until view.childCount).flatMap { editors(view.getChildAt(it)) }
                else -> emptyList()
            }
            editors(form.window!!.decorView).single { it.hint == activity.getString(R.string.portable_layout_path_hint) }.setText(path)
            editors(form.window!!.decorView).single { it.hint == "0.5" }.setText("0.4")
            form.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            await { f.plans.get() == 1 && ShadowDialog.getLatestDialog() !== form && ShadowDialog.getLatestDialog()?.isShowing == true }
            assertTrue(f.applied.isEmpty())
            val review = ShadowDialog.getLatestDialog() as AlertDialog
            val displayPath = path.trim().ifEmpty { activity.getString(R.string.portable_layout_root_path) }
            val message = review.findViewById<android.widget.TextView>(android.R.id.message)!!.text
            assertTrue(message.contains(activity.getString(R.string.portable_layout_ratio_effects, displayPath, 0.4)))
            review.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            await { f.applied.isNotEmpty() }
            val body = f.applied.single()
            assertEquals(Json.parseToJsonElement("0.4"), body["ratio"])
            assertEquals(Json.parseToJsonElement(expectedBits), body["path"])
            assertEquals(kotlinx.serialization.json.JsonPrimitive("original-plan"), body["planToken"])
        }
    }

    @Test fun heldExportCannotOpenShareChooserAfterStopAndResume() {
        Fixture("/layout/export").use { f ->
            val activity = f.controller.get()
            val job = Job::class.java.cast(LayoutRecipesActivity::class.java.getDeclaredMethod("export").apply { isAccessible = true }.invoke(activity))
            await { f.entered.count == 0L }
            f.controller.pause().stop().start().resume()
            f.release.countDown()
            await { job.isCompleted }
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(1, f.heldCalls.get())
        }
    }

    @Test fun heldImportPlanCannotOpenNewReviewAfterStopAndResume() {
        Fixture("/layout/plan").use { f ->
            val activity = f.controller.get()
            val actor = LayoutRecipesActivity::class.java.getDeclaredField("actor").run { isAccessible = true; ScopedReadContext::class.java.cast(get(activity)) }
            val job = Job::class.java.cast(LayoutRecipesActivity::class.java.getDeclaredMethod("planImport", String::class.java, ScopedReadContext::class.java)
                .apply { isAccessible = true }.invoke(activity, document, actor))
            await { f.entered.count == 0L }
            f.controller.pause().stop().start().resume()
            f.release.countDown()
            await { job.isCompleted }
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            assertEquals(1, f.plans.get())
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test fun heldRatioExportCannotContinueIntoPlanAfterStopAndResume() {
        Fixture("/layout/export").use { f ->
            val activity = f.controller.get()
            val actor = LayoutRecipesActivity::class.java.getDeclaredField("actor").run { isAccessible = true; ScopedReadContext::class.java.cast(get(activity)) }
            val job = Job::class.java.cast(LayoutRecipesActivity::class.java.getDeclaredMethod("planRatio", String::class.java, String::class.java, ScopedReadContext::class.java)
                .apply { isAccessible = true }.invoke(activity, "", "0.4", actor))
            await { f.entered.count == 0L }
            f.controller.pause().stop().start().resume()
            f.release.countDown()
            await { job.isCompleted }
            assertEquals(0, f.plans.get())
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
        }
    }

    @Test fun alreadyQueuedPositiveCannotBorrowResumedEpochToReserveOriginalPlan() {
        Fixture("/unused-held-route").use { f ->
            val activity = f.controller.get()
            val actor = LayoutRecipesActivity::class.java.getDeclaredField("actor").run { isAccessible = true; ScopedReadContext::class.java.cast(get(activity)) }
            val owner = PaneLayoutIntentOwner.from(actor, "pane", actor.savedServerCustodyRoute())
            val empty = JsonObject(emptyMap())
            LayoutRecipesActivity::class.java.getDeclaredMethod("showApplyConfirmation", ScopedReadContext::class.java,
                String::class.java, JsonObject::class.java, JsonObject::class.java, String::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(activity, actor, "queued-original-plan", empty, empty, "tab", "ws")
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.isShowing)
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            // AlertController has queued the original listener; clearing the Button cannot
            // retract that Message. Its captured gesture epoch must refuse after resuming.
            f.controller.pause().stop().start().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
            assertNull(f.app.container.paneLayoutIntentStore.unresolved(owner))
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do { shadowOf(Looper.getMainLooper()).idle(); if (condition()) return; Thread.sleep(10) } while (System.nanoTime() < deadline)
        assertTrue("Expected controlled layout request did not settle", condition())
    }
}
