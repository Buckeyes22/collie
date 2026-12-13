package com.lateapex.collie.ui

import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import android.widget.TextView
import android.text.Spanned
import android.text.style.ClickableSpan
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.data.ScopedImageLoader
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.annotation.GraphicsMode
import okhttp3.Protocol
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.Dispatcher
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import kotlinx.serialization.json.Json

@RunWith(RobolectricTestRunner::class)
class FilesActivityTest {
    private var fixture: LegacyActivityFixture? = null
    private val legacyActivityFixture: LegacyActivityFixture
        get() = checkNotNull(fixture) { "This test uses a controlled HTTPS application without the response adapter" }
    @org.junit.Before fun installLegacyActivityDestinationFixture() {
        val app = ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>()
        if (app is com.lateapex.collie.LegacyCompatibilityTestApplication) fixture = LegacyActivityFixture(app)
    }
    @org.junit.After fun releaseLegacyActivityDestinationFixture() { fixture?.close() }

    @Test @org.robolectric.annotation.Config(application = ControlledHttpsFixtureApplication::class)
    fun mountedHttpsFilesReadFlowsThroughApiRepositoryViewModelAndVisibleActivity() {
        val app = ApplicationProvider.getApplicationContext<ControlledHttpsFixtureApplication>()
        val endpoint = app.https.endpoints[0]
        val connection = Connection(CollieOrigin(endpoint.baseUrl), endpoint.identity.id, endpoint.identity.token)
        val owner = LegacyFixtureDependencies.captureOwner(app.container, connection)
        val scope = Scope("peer", "work")
        val intent = FilesActivity.intent(app, FilesTarget.Pane("w1:p1"), scope, path = "src/Main.kt")
        owner.envelope(NavigationTarget(NavigationTargetKind.FILES, scope, subjectId = "w1:p1")).putOn(intent)
        val sourceText = "mounted-native-source-content"
        endpoint.success("""{"paneId":"w1:p1","available":true,"root":"/repo","path":"src/Main.kt","size":${sourceText.length},"mtimeMs":12.5,"binary":false,"truncated":false,"text":"$sourceText"}""")
        val controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
        try {
            val activity = controller.get()
            waitForMain { activity.findViewById<View>(R.id.files_source_scroll).visibility == View.VISIBLE }
            assertTrue(activity.findViewById<ViewGroup>(R.id.files_source_content).descendants().filterIsInstance<TextView>().any { it.text.toString().contains(sourceText) })
            val request = endpoint.takeRequest()!!
            assertEquals("GET", request.method)
            assertEquals("/alpha/collie/api/pane/w1%3Ap1/files?path=src%2FMain.kt&host=peer&session=work", request.target)
            assertEquals("Bearer ${endpoint.identity.token}", request.headers["Authorization"])
            assertNull(request.headers["Origin"])
        } finally {
            controller.pause().stop().destroy()
            app.https.close()
            owner.remove()
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @org.robolectric.annotation.Config(application = ControlledHttpsFixtureApplication::class)
    fun actualPreviewRendersNativeBlocksAndLocalImageThenRetiresCopiesAndRetries() {
        val app = ApplicationProvider.getApplicationContext<ControlledHttpsFixtureApplication>()
        val endpoint = app.https.endpoints[0]
        val connection = Connection(CollieOrigin(endpoint.baseUrl), endpoint.identity.id, endpoint.identity.token)
        val owner = LegacyFixtureDependencies.captureOwner(app.container, connection)
        val png = ByteArrayOutputStream().also { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val fileCalls = java.util.concurrent.atomic.AtomicInteger()
        val imageCalls = java.util.concurrent.atomic.AtomicInteger()
        val failNextRead = java.util.concurrent.atomic.AtomicBoolean(false)
        endpoint.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.target.contains("/files/image?")) {
                    imageCalls.incrementAndGet()
                    return MockResponse.Builder().setHeader("Content-Type", "image/png")
                        .setHeader("X-Collie-File-Size", png.size).setHeader("X-Collie-File-Mtime", "8.0")
                        .body(okio.Buffer().write(png)).build()
                }
                if (request.target.endsWith("/files/exist")) {
                    val payload = Json.parseToJsonElement(requireNotNull(request.body).utf8()) as kotlinx.serialization.json.JsonObject
                    val requested = payload.getValue("paths") as kotlinx.serialization.json.JsonArray
                    val existing = requested.filter { value ->
                        (value as? kotlinx.serialization.json.JsonPrimitive)?.content in
                            setOf("docs/images/a diagram.bin", "src/Main.kt")
                    }
                    // The production Files wire parser refuses extra unrequested paths. Link and
                    // image existence are separate real requests, each with its own exact bound.
                    val body = kotlinx.serialization.json.JsonObject(mapOf(
                        "exists" to kotlinx.serialization.json.JsonArray(existing),
                    )).toString()
                    return MockResponse.Builder().setHeader("Content-Type", "application/json")
                        .body(body).build()
                }
                fileCalls.incrementAndGet()
                if (failNextRead.compareAndSet(true, false)) return MockResponse.Builder().code(403)
                    .setHeader("Content-Type", "application/json")
                    .setHeader("X-Collie-Error-Source", "collie")
                    .setHeader("X-Collie-Error-Code", "device.not_authorised")
                    .setHeader("X-Collie-Error-Factor", "device")
                    .body("""{"error":"proxy factor required","code":"device.not_authorised"}""").build()
                return MockResponse.Builder().setHeader("Content-Type", "application/json")
                    .body("""{"paneId":"w1:p1","available":true,"root":"/repo","path":"docs/readme.md","size":150,"mtimeMs":7.0,"binary":false,"truncated":false,"text":"# Guide\n\nA paragraph. [Source](../src/Main.kt#part)\n\n| key | value |\n| --- | --- |\n| a | b |\n\n![diagram](images/a diagram.bin)"}""").build()
            }
        }
        val scope = Scope()
        val intent = FilesActivity.intent(app, FilesTarget.Pane("w1:p1"), scope, path = "docs/readme.md")
        owner.envelope(NavigationTarget(NavigationTargetKind.FILES, scope, subjectId = "w1:p1")).putOn(intent)
        val controller = Robolectric.buildActivity(
            FilesActivity::class.java,
            intent,
        ).create().start().resume().visible()
        val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, controller.get())
        try {
            var activity = controller.get()
            val destination = ActivityServerDestination.retain(activity, app.container)
            assertEquals(owner.serverId, destination.serverId)
            assertEquals(owner.credentialIncarnation, destination.credentialIncarnation)
            waitForMain { activity.findViewById<View>(R.id.files_source_scroll).visibility == View.VISIBLE }
            val sourceContent = activity.findViewById<ViewGroup>(R.id.files_source_content)
            assertTrue(sourceContent.descendants().filterIsInstance<TextView>().any { it.text.toString().contains("# Guide") })
            activity.findViewById<View>(R.id.files_preview).performClick()
            waitForMain { sourceContent.descendants().filterIsInstance<TextView>().any { it.text.toString() == "Guide" } }
            assertTrue("the live preview renders the heading as a native view", sourceContent.descendants().filterIsInstance<TextView>().any { it.tag == "files.heading" })
            assertTrue("the live preview renders table cells as native views", sourceContent.descendants().filterIsInstance<TextView>().any { it.text.toString() == "key" })
            measureAndLayoutWindow(activity)
            waitForMain(diagnostic = {
                "imageCalls=${imageCalls.get()}; cards=" + sourceContent.descendants()
                    .filterIsInstance<AuthenticatedImageView>().map { card ->
                        "attached=${card.isAttachedToWindow}; children=" + card.descendants()
                            .filterIsInstance<TextView>().map { it.text.toString() }
                    }
            }) {
                sourceContent.descendants().filterIsInstance<AuthenticatedImageView>().any { card ->
                    card.descendants().filterIsInstance<android.widget.ImageView>().any { it.visibility == View.VISIBLE && it.drawable != null }
                }
            }
            assertEquals("response byte sniff admits an extensionless-looking local image reference", 1, imageCalls.get())
            var imageRequest: RecordedRequest? = null
            repeat(8) {
                val request = endpoint.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS) ?: return@repeat
                if (request.target.contains("/files/image?")) imageRequest = request
            }
            val actualImageRequest = requireNotNull(imageRequest)
            assertEquals("actual mounted HTTPS bytes reach the attached decoder", "/alpha/collie/api/pane/w1%3Ap1/files/image?path=docs%2Fimages%2Fa%20diagram.bin", actualImageRequest.target)
            assertEquals("Bearer ${endpoint.identity.token}", actualImageRequest.headers["Authorization"])
            assertEquals("markdown image path is resolved relative to the source file", 1, sourceContent.descendants().filterIsInstance<AuthenticatedImageView>().size)
            val imageCard = sourceContent.descendants().filterIsInstance<AuthenticatedImageView>().single()
            assertTrue("attached ready card opens its native viewer", imageCard.performClick())
            val imageDialog = ShadowDialog.getLatestDialog()
            assertTrue(imageDialog.isShowing)
            imageDialog.dismiss()
            waitForMain { sourceContent.descendants().filterIsInstance<android.widget.Button>().any { it.text.toString().contains("Source") } }
            val sourceLink = sourceContent.descendants().filterIsInstance<android.widget.Button>().single { it.text.toString().contains("Source") }
            sourceLink.performClick()
            var pendingLinkIntent: android.content.Intent? = null
            waitForMain {
                if (pendingLinkIntent == null) pendingLinkIntent = shadowOf(activity).nextStartedActivity
                pendingLinkIntent != null
            }
            val linkIntent = requireNotNull(pendingLinkIntent)
            assertEquals("src/Main.kt", linkIntent.getStringExtra("files_path"))
            assertEquals("part", linkIntent.getStringExtra("files_anchor"))
            val child = (ServerNavigationEnvelope.fromIntent(linkIntent) as NavigationDecodeResult.Valid).envelope
            assertEquals(owner.serverId, child.serverId)
            assertEquals(owner.credentialIncarnation, child.expectedCredentialIncarnation)
            assertEquals(NavigationTargetKind.FILES, child.target.kind)
            assertEquals("src/Main.kt", child.target.resourceId)

            val wipedBeforeInvalidationReturned = java.util.concurrent.atomic.AtomicBoolean(false)
            val invalidationFinished = java.util.concurrent.atomic.AtomicBoolean(false)
            Thread {
                repository.setLeadEpoch(2)
                wipedBeforeInvalidationReturned.set(sourceContent.childCount == 0 &&
                    activity.findViewById<ViewGroup>(R.id.files_source_scroll).descendants().filterIsInstance<TextView>().none { it.text.toString().contains("Guide") })
                invalidationFinished.set(true)
            }.start()
            waitForMain { invalidationFinished.get() && activity.findViewById<View>(R.id.files_retry).visibility == View.VISIBLE }
            assertTrue("off-main authority retirement wipes the Activity copy before returning", wipedBeforeInvalidationReturned.get())
            assertTrue("retiring the page actor clears copied source and image views", sourceContent.childCount == 0)
            assertTrue("retiring the page actor erases the detached Source text", activity.findViewById<ViewGroup>(R.id.files_source_scroll).descendants().filterIsInstance<TextView>().none { it.text.toString().contains("Guide") })

            failNextRead.set(true)
            activity.findViewById<View>(R.id.files_retry).performClick()
            waitForMain { activity.findViewById<View>(R.id.files_retry).visibility == View.VISIBLE && fileCalls.get() >= 2 }
            assertFalse("refusal settles the progress state", activity.findViewById<View>(R.id.files_progress).visibility == View.VISIBLE)
            assertNotNull("refusal leaves an accessible retry button", activity.findViewById<View>(R.id.files_retry))
            val beforeRecovery = fileCalls.get()
            activity.findViewById<View>(R.id.files_retry).performClick()
            waitForMain { fileCalls.get() > beforeRecovery && activity.findViewById<View>(R.id.files_source_scroll).visibility == View.VISIBLE }
            assertTrue("fresh recovery retains the user's Preview mode", sourceContent.descendants().filterIsInstance<TextView>().any { it.tag == "files.heading" && it.text.toString() == "Guide" })
            assertTrue("the actual Source control restores raw text after current recovery", activity.findViewById<View>(R.id.files_source).performClick())
            assertTrue("a fresh authorized read restores the source page", sourceContent.descendants().filterIsInstance<TextView>().any { it.text.toString().contains("# Guide") })
        } finally {
            controller.pause().stop().destroy()
            owner.remove()
            app.https.close()
        }
    }

    @Test fun processRestoreReissuesTheCurrentFileReadWithoutSavingContentOrActor() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val store = TestStore(Connection(CollieOrigin("https://files.restore.fixture/"), "phone", "token"))
        val reads = mutableListOf<String>()
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun files(connection: Connection, target: FilesTarget, scope: Scope, path: RelativeFilePath?, dir: RelativeFilePath?, ignored: Boolean): ApiResult<FilesAnswer> {
                reads += path?.value ?: dir?.value.orEmpty()
                return if (path != null) ApiResult.Success(FilesAnswer.Source("/repo", path.value, 12, 2.0, false, false, "process restore content"), 200)
                else ApiResult.Success(FilesAnswer.Listing("/repo", dir?.value.orEmpty(),
                    if (dir?.value.isNullOrEmpty()) listOf(FileEntry("docs", FileEntryKind.DIRECTORY, null, false))
                    else listOf(FileEntry("Main.kt", FileEntryKind.FILE, 12, false)), false), 200)
            }
        }
        val responseFixture = CollieRepository(api, store, app.container.originValidator)
        val owner = legacyActivityFixture.installRepository(responseFixture)
        responseFixture.dispose()
        val activityIntent = FilesActivity.intent(app, FilesTarget.Pane("w1:p1"), Scope())
        var controller = Robolectric.buildActivity(FilesActivity::class.java, activityIntent).create().start().resume().visible()
        try {
            var activity = controller.get()
            measureAndLayoutWindow(activity)
            waitForMain { activity.findViewById<RecyclerView>(R.id.files_list).findViewHolderForAdapterPosition(0)?.itemView?.let { it is TextView && it.text.toString().contains("docs") } == true }
            clickVisibleFileRow(activity, 0)
            waitForMain { reads.lastOrNull() == "docs" && activity.findViewById<RecyclerView>(R.id.files_list).findViewHolderForAdapterPosition(0)?.itemView?.let { it is TextView && it.text.toString().contains("Main.kt") } == true }
            clickVisibleFileRow(activity, 0)
            waitForMain { activity.findViewById<View>(R.id.files_source_scroll).visibility == View.VISIBLE }
            val oldContext = FilesActivity::class.java.getDeclaredField("acceptedPageContext").apply { isAccessible = true }.get(activity)
            val saved = android.os.Bundle()
            controller.saveInstanceState(saved)
            val savedText = saved.keySet().joinToString(" ") { key -> "$key=${saved.get(key)}" }
            assertFalse("bundle does not contain document text", savedText.contains("process restore content"))
            assertFalse("bundle does not contain a token", savedText.contains("token"))
            assertFalse("bundle does not contain the accepted actor", saved.keySet().any { it.contains("context", ignoreCase = true) || it.contains("actor", ignoreCase = true) })
            assertEquals("docs/Main.kt", saved.getString("files.state.path"))

            controller.pause().stop().destroy()
            val previousReadCount = reads.size
            controller = Robolectric.buildActivity(FilesActivity::class.java, activityIntent).create(saved).start().resume().visible()
            activity = controller.get()
            measureAndLayoutWindow(activity)
            waitForMain { reads.size > previousReadCount && reads.lastOrNull() == "docs/Main.kt" && activity.findViewById<View>(R.id.files_source_scroll).visibility == View.VISIBLE }
            val newContext = FilesActivity::class.java.getDeclaredField("acceptedPageContext").apply { isAccessible = true }.get(activity)
            assertTrue("restored source uses a fresh admitted actor", newContext != null && newContext !== oldContext)
            assertTrue("current file content was freshly fetched", activity.findViewById<ViewGroup>(R.id.files_source_content).descendants().filterIsInstance<TextView>().any { it.text.toString().contains("process restore content") })
        } finally {
            runCatching { controller.pause().stop().destroy() }
        }
    }

    @Test fun retainedBreadcrumbCannotReadThroughReplacementCredentialsOrAnotherPage() {
        val fixture = FilesFixture()
        var successor: SavedFixtureOwner? = null
        val oldIntent = FilesActivity.intent(fixture.app, FilesTarget.Pane("w1:p1"), Scope(), directory = "docs/sub")
        fixture.owner.envelope(NavigationTarget(NavigationTargetKind.FILES, Scope(), subjectId = "w1:p1")).putOn(oldIntent)
        val controller = Robolectric.buildActivity(FilesActivity::class.java, oldIntent)
            .create().start().resume().visible()
        try {
            val activity = controller.get()
            waitForMain { activity.findViewById<TextView>(R.id.files_breadcrumb).text.toString() == "/docs/sub" }
            val breadcrumb = activity.findViewById<TextView>(R.id.files_breadcrumb)
            val old = (breadcrumb.text as Spanned).getSpans(0, breadcrumb.text.length, ClickableSpan::class.java).last()
            val replacement = Connection(fixture.owner.connection.origin, "phone", "replacement-token")
            val committed = fixture.owner.replaceCredential(replacement)
            successor = LegacyFixtureDependencies.captureCommittedSuccessor(
                fixture.app.container, fixture.owner, committed, replacement, fixture.api,
            )
            waitForMain { activity.findViewById<View>(R.id.files_retry).visibility == View.VISIBLE }
            val readsBeforeStaleClick = fixture.reads.size
            old.onClick(breadcrumb)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("a retired breadcrumb cannot read through the committed successor", readsBeforeStaleClick, fixture.reads.size)

            val successorIntent = FilesActivity.intent(fixture.app, FilesTarget.Pane("w1:p1"), Scope(), directory = "docs/sub")
            checkNotNull(successor).envelope(NavigationTarget(NavigationTargetKind.FILES, Scope(), subjectId = "w1:p1")).putOn(successorIntent)
            val successorController = Robolectric.buildActivity(FilesActivity::class.java, successorIntent)
                .create().start().resume().visible()
            try {
                val next = successorController.get()
                val destination = ActivityServerDestination.retain(next, fixture.app.container)
                assertEquals("a new explicit destination opens the exact committed successor incarnation",
                    checkNotNull(successor).credentialIncarnation, destination.credentialIncarnation)
                waitForMain { next.findViewById<TextView>(R.id.files_breadcrumb).text.toString() == "/docs/sub" &&
                    fixture.apiTokens.lastOrNull() == replacement.token }
                assertEquals("the successor lane response provider receives replacement credentials",
                    replacement.token, fixture.apiTokens.last())
                assertTrue("a stale owner cannot remove the committed successor", runCatching { fixture.owner.remove() }.isFailure)
                assertTrue("the exact successor remains committed after the stale remove refusal",
                    fixture.app.container.serverRegistry.find(checkNotNull(successor).serverId)?.activeConnection === replacement)
                val nextBreadcrumb = next.findViewById<TextView>(R.id.files_breadcrumb)
                val spans = (nextBreadcrumb.text as Spanned).getSpans(0, nextBreadcrumb.text.length, ClickableSpan::class.java)
                spans[1].onClick(nextBreadcrumb)
                waitForMain { next.findViewById<TextView>(R.id.files_breadcrumb).text.toString() == "/docs" }
                assertEquals("current breadcrumb navigation remains reachable", "dir:docs", fixture.reads.last())
                val afterPageChange = fixture.reads.size
                // Retain the old page span captured BEFORE navigation. Reading nextBreadcrumb.text
                // here would capture the newly rendered /docs page and invoke a legitimate action.
                spans.last().onClick(nextBreadcrumb)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("old page callbacks cannot navigate a newer page on the successor actor", afterPageChange, fixture.reads.size)
                val root = (nextBreadcrumb.text as Spanned).getSpans(0, 1, ClickableSpan::class.java).single()
                root.onClick(nextBreadcrumb)
                waitForMain { nextBreadcrumb.text.toString() == "/" && fixture.reads.lastOrNull() == "dir:" }
            } finally { successorController.pause().stop().destroy() }
        } finally {
            controller.pause().stop().destroy()
            runCatching { successor?.remove() }
            fixture.close()
        }
    }

    @Test fun delayedCrossDocumentReadPreservesPreviewAndAppliesTheNativeHeadingAfterLayout() {
        val fixture = FilesFixture()
        val pending = CompletableDeferred<ApiResult<FilesAnswer>>()
        fixture.sourceRead = { pending.await() }
        val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("w1:p1"), Scope(),
            path = "docs/guide.md", openReference = true, anchor = "part")
        var controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
        try {
            var activity = controller.get()
            waitForMain { fixture.reads.contains("path:docs/guide.md") }
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.files_progress).visibility)
            val text = "# First\n\n" + (1..50).joinToString("\n\n") { "Paragraph $it above the target." } + "\n\n# Part\n\nTarget paragraph."
            pending.complete(ApiResult.Success(FilesAnswer.Source("/repo", "docs/guide.md", text.length.toLong(), 1.0, false, false, text), 200))
            waitForMain { activity.findViewById<ViewGroup>(R.id.files_source_content).descendants().filterIsInstance<TextView>().any { it.tag == "files.heading" && it.text.toString() == "Part" } }
            measureAndLayoutWindow(activity)
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
            assertTrue("cross-document heading is reached by the actual native reader", activity.findViewById<android.widget.ScrollView>(R.id.files_source_scroll).scrollY > 0)
            val saved = android.os.Bundle()
            controller.saveInstanceState(saved)
            assertTrue("preview intent survives the suspended source read", saved.getBoolean("files.state.preview"))
            assertNull("a successfully applied anchor is consumed", saved.getString("files.state.anchor"))
            controller.pause().stop().destroy()

            val restored = CompletableDeferred<ApiResult<FilesAnswer>>()
            fixture.sourceRead = { restored.await() }
            val before = fixture.reads.size
            controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create(saved).start().resume().visible()
            activity = controller.get()
            waitForMain { fixture.reads.size > before }
            val waiting = android.os.Bundle()
            controller.saveInstanceState(waiting)
            assertTrue("restored Preview mode is retained during the fresh read", waiting.getBoolean("files.state.preview"))
            assertNull("restoration does not resurrect the consumed launch anchor", waiting.getString("files.state.anchor"))
            // ComponentActivity saves at CREATED. Resume the actual stopped reader before its
            // suspended fresh response completes; a saved, inactive screen must not render.
            controller.pause().stop().start().resume()
            assertEquals(androidx.lifecycle.Lifecycle.State.RESUMED, activity.lifecycle.currentState)
            restored.complete(ApiResult.Success(FilesAnswer.Source("/repo", "docs/guide.md", text.length.toLong(), 1.0, false, false, text), 200))
            waitForMain(diagnostic = { filesDiagnostic(activity, fixture) }) { activity.findViewById<ViewGroup>(R.id.files_source_content).descendants().filterIsInstance<TextView>().any { it.tag == "files.heading" } }
        } finally { controller.pause().stop().destroy(); fixture.close() }
    }

    @Test fun folderStateAfterFileIntentRestoresNullPathInsteadOfTheLaunchFile() {
        val fixture = FilesFixture()
        val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("w1:p1"), Scope(), path = "docs/Main.kt")
        var controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
        try {
            var activity = controller.get()
            waitForMain { activity.findViewById<View>(R.id.files_source_scroll).visibility == View.VISIBLE }
            activity.findViewById<View>(R.id.files_back).performClick()
            waitForMain { fixture.reads.lastOrNull() == "dir:docs" && activity.findViewById<View>(R.id.files_list).visibility == View.VISIBLE }
            val saved = android.os.Bundle()
            controller.saveInstanceState(saved)
            assertTrue("saved path presence is authoritative even when null", saved.containsKey("files.state.path"))
            assertNull(saved.getString("files.state.path"))
            controller.pause().stop().destroy()
            val previousReads = fixture.reads.size
            controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create(saved).start().resume().visible()
            activity = controller.get()
            waitForMain { fixture.reads.size > previousReads && activity.findViewById<View>(R.id.files_list).visibility == View.VISIBLE }
            assertEquals("folder recreation reissues the current canonical directory", "dir:docs", fixture.reads.last())
        } finally { controller.pause().stop().destroy(); fixture.close() }
    }

    @Test
    fun directReferenceToolbarAndSystemBackReturnToCallerWithoutReadingADirectory() {
        for (systemBack in listOf(false, true)) {
            legacyActivityFixture.close()
            fixture = LegacyActivityFixture(ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>())
            FilesFixture().use { fixture ->
                val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("p1"), Scope(),
                    path = "docs/guide.md", line = 3, openReference = true)
                val controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
                try {
                    val activity = controller.get()
                    waitForMain { activity.findViewById<View>(R.id.files_source_scroll).isShown }
                    assertEquals("phone · https://files.actor.fixture/ · guide.md", activity.findViewById<TextView>(R.id.files_title).text.toString())
                    val readsBeforeBack = fixture.reads.toList()
                    if (systemBack) activity.onBackPressedDispatcher.onBackPressed()
                    else activity.findViewById<View>(R.id.files_back).performClick()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertTrue("a direct source reference returns through the Android caller stack", activity.isFinishing)
                    assertEquals("Back must not replace the direct reference with an inferred listing", readsBeforeBack, fixture.reads)
                } finally { controller.pause().stop().destroy() }
            }
        }
    }

    @Test
    fun recreatedDirectReferenceKeepsReturnToOriginNavigationWithoutRestoringAuthority() {
        FilesFixture().use { fixture ->
            val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("p1"), Scope(),
                path = "docs/guide.md", openReference = true)
            var controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
            try {
                var activity = controller.get()
                waitForMain { activity.findViewById<View>(R.id.files_source_scroll).isShown }
                val saved = android.os.Bundle()
                controller.saveInstanceState(saved)
                assertTrue(saved.getBoolean("files.state.reference-return"))
                controller.pause().stop().destroy()
                val previousReads = fixture.reads.size
                controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create(saved).start().resume().visible()
                activity = controller.get()
                waitForMain { fixture.reads.size > previousReads && activity.findViewById<View>(R.id.files_source_scroll).isShown }
                assertEquals("path:docs/guide.md", fixture.reads.last())
                val readsBeforeBack = fixture.reads.toList()
                activity.onBackPressedDispatcher.onBackPressed()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(activity.isFinishing)
                assertEquals(readsBeforeBack, fixture.reads)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun backFromFailedFileReadReturnsToItsFolder() {
        FilesFixture().use { fixture ->
            fixture.sourceRead = { ApiResult.Failure(ApiFailure.Http(413, "large", null)) }
            val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("p1"), Scope(), path = "Main.kt")
            val controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
            try {
                val activity = controller.get()
                waitForMain { activity.findViewById<View>(R.id.files_retry).isShown }
                val beforeRetry = fixture.reads.size
                activity.findViewById<View>(R.id.files_retry).performClick()
                waitForMain { fixture.reads.size > beforeRetry && activity.findViewById<View>(R.id.files_retry).isShown }
                assertEquals("path:Main.kt", fixture.reads.last())
                activity.onBackPressedDispatcher.onBackPressed()
                waitForMain { fixture.reads.lastOrNull() == "dir:" && activity.findViewById<View>(R.id.files_list).isShown }
                assertFalse(activity.isFinishing)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun ignoredFileSwitchReloadsBothListingModes() {
        FilesFixture().use { fixture ->
            val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("p1"), Scope())
            val controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
            try {
                val toggle = controller.get().findViewById<android.widget.CompoundButton>(R.id.files_ignored)
                waitForMain { toggle.isShown && fixture.ignoredReads.isNotEmpty() }
                val initial = toggle.isChecked
                for (expected in listOf(!initial, initial)) {
                    toggle.performClick()
                    waitForMain { fixture.ignoredReads.last() == expected && toggle.isShown }
                    assertEquals(expected, toggle.isChecked)
                    assertEquals("dir:", fixture.reads.last())
                }
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun previewFoldsJsonAndRequiresConfirmationForExternalLinks() {
        FilesFixture().use { fixture ->
            for (path in listOf("config.json", "readme.md")) {
                val json = path.endsWith(".json")
                val source = if (json) """{"outer":{"inner":42}}""" else "Visit https://example.org/guide"
                fixture.sourceRead = { ApiResult.Success(FilesAnswer.Source("/repo", path, source.length.toLong(), 1.0, false, false, source), 200) }
                val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("p1"), Scope(), path = path)
                val controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
                try {
                    val activity = controller.get()
                    val preview = activity.findViewById<View>(R.id.files_preview)
                    waitForMain { preview.isShown }
                    preview.performClick()
                    val content = activity.findViewById<ViewGroup>(R.id.files_source_content)
                    fun rows() = content.descendants().filterIsInstance<TextView>()
                    if (json) {
                        val group = rows().single { it.text.contains("outer") }
                        val leaf = rows().single { it.text.contains("inner") }
                        val expandedDescription = group.contentDescription
                        group.performClick()
                        assertEquals(View.GONE, leaf.visibility)
                        assertFalse(group.contentDescription == expandedDescription)
                        group.performClick()
                        assertEquals(View.VISIBLE, leaf.visibility)
                        assertEquals(expandedDescription, group.contentDescription)
                    } else {
                        val link = rows().single { it.text.contains("https://example.org/guide") }
                        val text = link.text as Spanned
                        text.getSpans(0, text.length, android.text.style.ClickableSpan::class.java).single().onClick(link)
                        assertNull(shadowOf(activity).nextStartedActivity)
                        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                        shadowOf(Looper.getMainLooper()).idle()
                        val launched = requireNotNull(shadowOf(activity).nextStartedActivity)
                        assertEquals(android.content.Intent.ACTION_VIEW, launched.action)
                        assertEquals("https://example.org/guide", launched.dataString)
                    }
                } finally { controller.pause().stop().destroy() }
            }
        }
    }

    @Test fun unsupportedAnchorOpensSearchableSourceAndFindHighlightsEachMatch() {
        FilesFixture().use { fixture ->
            fixture.sourceRead = { path -> ApiResult.Success(FilesAnswer.Source("/repo", path, 9, 1.0, false, false, "Text\ntext"), 200) }
            val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("p1"), Scope(), path = "Main.kt", openReference = true, anchor = "part")
            val controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
            try {
                val activity = controller.get()
                waitForMain { activity.findViewById<View>(R.id.files_source_scroll).isShown }
                val field = activity.findViewById<android.widget.EditText>(R.id.files_find)
                assertTrue(field.isShown)
                val find = activity.findViewById<View>(R.id.files_find_next)
                val text = (activity.findViewById<ViewGroup>(R.id.files_source_content).getChildAt(0) as TextView).text as Spanned
                fun starts() = text.getSpans(0, text.length, android.text.style.BackgroundColorSpan::class.java).map { text.getSpanStart(it) }
                field.setText("text")
                for (position in listOf(0, 5, 0)) {
                    find.performClick()
                    assertEquals(listOf(position), starts())
                }
                field.setText("absent")
                find.performClick()
                assertTrue(starts().isEmpty())
                assertEquals(activity.getString(R.string.files_no_match), field.error.toString())
                activity.findViewById<android.widget.EditText>(R.id.files_line).setText("2")
                activity.findViewById<View>(R.id.files_go_line).performClick()
                val saved = android.os.Bundle()
                controller.saveInstanceState(saved)
                assertEquals(2, saved.getInt("files.state.line"))
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test
    fun deliberateReferenceBreadcrumbBrowsingKeepsNormalHierarchyAfterRecreation() {
        FilesFixture().use { fixture ->
            val intent = FilesActivity.intent(fixture.app, FilesTarget.Pane("p1"), Scope(),
                path = "docs/guide.md", openReference = true)
            fixture.owner.envelope(NavigationTarget(NavigationTargetKind.FILES, Scope(), subjectId = "p1", resourceId = "docs/guide.md")).putOn(intent)
            var controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume().visible()
            try {
                var activity = controller.get()
                waitForMain { activity.findViewById<View>(R.id.files_source_scroll).isShown }
                val breadcrumb = activity.findViewById<TextView>(R.id.files_breadcrumb)
                val spans = breadcrumb.text as Spanned
                val docsOffset = breadcrumb.text.toString().indexOf("docs")
                assertTrue(docsOffset >= 0)
                val currentDocs = spans.getSpans(docsOffset, docsOffset + 4, ClickableSpan::class.java).single()
                currentDocs.onClick(breadcrumb)
                waitForMain { fixture.reads.lastOrNull() == "dir:docs" && activity.findViewById<View>(R.id.files_list).isShown }
                assertFalse(activity.isFinishing)
                val saved = android.os.Bundle()
                controller.saveInstanceState(saved)
                assertFalse(saved.getBoolean("files.state.reference-return", true))
                controller.pause().stop().destroy()
                val previousReads = fixture.reads.size
                controller = Robolectric.buildActivity(FilesActivity::class.java, intent).create(saved).start().resume().visible()
                activity = controller.get()
                waitForMain { fixture.reads.size > previousReads && activity.findViewById<View>(R.id.files_list).isShown }
                assertEquals("dir:docs", fixture.reads.last())
                activity.findViewById<View>(R.id.files_back).performClick()
                waitForMain { fixture.reads.lastOrNull() == "dir:" && activity.findViewById<View>(R.id.files_list).isShown }
                assertFalse("ordinary nested-directory Back returns to its parent", activity.isFinishing)
                activity.findViewById<View>(R.id.files_back).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("the normal root listing still returns to its caller", activity.isFinishing)
            } finally { controller.pause().stop().destroy() }
        }
    }

    private class FilesFixture : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val store = TestStore(Connection(CollieOrigin("https://files.actor.fixture/"), "phone", "token"))
        val reads = mutableListOf<String>()
        val apiTokens = mutableListOf<String>()
        val ignoredReads = mutableListOf<Boolean>()
        var sourceRead: suspend (String) -> ApiResult<FilesAnswer> = { path ->
            ApiResult.Success(FilesAnswer.Source("/repo", path, 4, 1.0, false, false, "text"), 200)
        }
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun files(connection: Connection, target: FilesTarget, scope: Scope, path: RelativeFilePath?, dir: RelativeFilePath?, ignored: Boolean): ApiResult<FilesAnswer> {
                ignoredReads += ignored
                apiTokens.add(requireNotNull(connection.token))
                reads += if (path != null) "path:${path.value}" else "dir:${dir?.value.orEmpty()}"
                if (path != null) return sourceRead(path.value)
                val directory = dir?.value.orEmpty()
                return if (directory.endsWith(".md") || directory.endsWith(".kt")) ApiResult.Failure(ApiFailure.Http(404, "unknown-path", "unknown-path"))
                else ApiResult.Success(FilesAnswer.Listing("/repo", directory, emptyList(), false), 200)
            }
            override suspend fun filesExist(connection: Connection, target: FilesTarget, scope: Scope, paths: List<RelativeFilePath>) =
                ApiResult.Success(FilesExistAnswer(paths.map { it.value }.toSet()), 200)
        }
        private val responseFixture = CollieRepository(api, store, app.container.originValidator)
        val owner = LegacyFixtureDependencies.captureOwner(app.container, checkNotNull(store.connection.value), api)
        init {
            LegacyFixtureDependencies.installResponseProvider(app.container, owner, api)
            responseFixture.dispose()
        }
        override fun close() {
            // A test may have committed an exact same-ID successor. The immutable original owner
            // must refuse to remove it; teardown then leaves that successor to its own owner.
            runCatching { owner.remove() }
        }
    }

    private fun clickVisibleFileRow(activity: FilesActivity, position: Int) {
        val recycler = activity.findViewById<RecyclerView>(R.id.files_list)
        val holder = recycler.findViewHolderForAdapterPosition(position) ?: error("visible Files row has not attached after measured layout")
        assertTrue("the selected row is the actual attached screen control", holder.itemView.isAttachedToWindow)
        assertTrue("visible Files row handles selection", holder.itemView.performClick())
    }

    private fun measureAndLayoutWindow(activity: FilesActivity) {
        val decor = activity.window.decorView
        val metrics = activity.resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, width, height)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun filesDiagnostic(activity: FilesActivity, fixture: FilesFixture): String {
        val model = FilesActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }.get(activity) as FilesViewModel
        val state = model.state.value
        fun field(name: String) = FilesActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)
        val exactRepository = LegacyFixtureDependencies.activityBoundRepository(fixture.app.container, fixture.owner, activity)
        return "reads=${fixture.reads}; lifecycle=${activity.lifecycle.currentState}; loading=${state.loading}; error=${state.error}; path=${state.path}; answer=${state.answer?.javaClass?.simpleName}; accepted=${state.acceptedContext != null}; current=${state.acceptedContext?.let(exactRepository::isCurrent)}; sameActivityActor=${state.acceptedContext === field("acceptedPageContext")}; preview=${field("showPreview")}; anchor=${field("pendingAnchor")}; headings=${activity.findViewById<ViewGroup>(R.id.files_source_content).descendants().filterIsInstance<TextView>().filter { it.tag == "files.heading" }.map { it.text.toString() }}"
    }

    private fun waitForMain(diagnostic: () -> String = { "" }, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("UI condition completes before timeout: ${if (condition()) "" else diagnostic()}", condition())
    }

    private fun ViewGroup.descendants(): List<View> = buildList {
        fun visit(group: ViewGroup) {
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index)
                add(child)
                if (child is ViewGroup) visit(child)
            }
        }
        visit(this@descendants)
    }

    private class TestStore(initial: Connection) : ConnectionStore {
        override val connection = MutableStateFlow<Connection?>(initial)
        override fun save(connection: Connection) { this.connection.value = connection }
        override fun clear() { connection.value = null }
    }
}
