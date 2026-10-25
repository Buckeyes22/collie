package com.lateapex.collie.ui

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class ControlsRetirementLifecycleTest {
    private class Fixture : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val connection = Connection(CollieOrigin("https://controls-retire.fixture/mount/"), "Retirement owner", "fixture-token")
        private val incarnation = UUID.randomUUID().toString()
        private val store = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(this@Fixture.connection)
            override fun captureCommitted() = CommittedConnectionSnapshot(1, incarnation, connection.value)
            override fun save(connection: Connection) { error("No pairing in fixture") }
            override fun clear() { connection.value = null }
        }
        private val api = CollieApi::class.java.cast(Proxy.newProxyInstance(CollieApi::class.java.classLoader,
            arrayOf(CollieApi::class.java)) { proxy, method, args ->
            when (method.name) {
                "toString" -> "ControlRetirementFixtureApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "config" -> ApiResult.Success(BridgeConfigResponse(), 200)
                else -> ApiResult.Failure(ApiFailure.Network("Controlled fixture response unavailable"))
            }
        })
        private val responseRepository = CollieRepository(api, store, OriginValidator())
        private val legacy = LegacyActivityFixture(app).apply { installRepository(responseRepository) }
        private var destination: ActivityServerDestination? = null
        val repository get() = requireNotNull(destination).repository
        fun intent(type: Class<out androidx.appcompat.app.AppCompatActivity>, kind: NavigationTargetKind,
            scope: Scope = Scope()): Intent = legacy.owner.envelope(NavigationTarget(kind, scope))
                .putOn(Intent(app, type))
        fun bind(activity: androidx.appcompat.app.AppCompatActivity) {
            val actual = ActivityServerDestination.retain(activity, app.container)
            check(actual.serverId == legacy.owner.serverId && actual.credentialIncarnation == legacy.owner.credentialIncarnation)
            destination = actual
        }
        fun retire() {
            repository.selectScope(Scope(host = "replacement-host"))
            shadowOf(Looper.getMainLooper()).idle()
        }
        override fun close() { responseRepository.dispose(); legacy.close() }
    }

    @Test fun updatesRetirementScrubsHeldRunPeerAndConfirmationCopies() {
        Fixture().use { fixture ->
            val controller = Robolectric.buildActivity(UpdatesActivity::class.java, fixture.intent(UpdatesActivity::class.java, NavigationTargetKind.UPDATES))
                .create().also { fixture.bind(it.get()) }.start().resume()
            try {
                shadowOf(Looper.getMainLooper()).idle()
                val activity = controller.get()
                activity.renderForTest(UpdateCheckResponse(
                    current = "detached old version", latest = "detached old target", latestUrl = null,
                    releaseAvailable = true, majorAvailable = null, majorUrl = null, bridgeStale = false,
                    checkedAt = 1, crew = listOf(UpdateCrewMember("detached old peer", "1.0", "red", emptyList(), 1)),
                ))
                val peers = UpdatesActivity::class.java.getDeclaredField("peers").run { isAccessible = true; get(activity) as ViewGroup }
                val detachedPeer = descendants(peers).filterIsInstance<TextView>().first { it.text.contains("detached old peer") }
                val run = UpdateRun(1, "stuck", "1.0", "2.0", 1, 2, 3, 1,
                    reason = "private run reason", logTail = "private run log", recovery = "private recovery text")
                activity.renderForTest(UpdateCheckResponse(
                    current = "private current version", latest = "private latest version", latestUrl = null,
                    releaseAvailable = true, majorAvailable = null, majorUrl = null, bridgeStale = false,
                    checkedAt = 1, run = run,
                    crew = listOf(UpdateCrewMember("private peer row", "1.0", "red", listOf("private peer reason"), 1)),
                ))
                assertEquals("", detachedPeer.text.toString())
                activity.showConfirmation("private target", "private confirmation body", "Confirm") { fail("Retired confirmation ran") }
                val held = descendants(activity.window.decorView).filterIsInstance<TextView>()
                assertTrue(held.any { it.text.contains("private recovery text") })
                assertTrue(held.any { it.text.contains("private peer row") })
                fixture.retire()
                assertNull(UpdatesActivity::class.java.getDeclaredField("latestState").run { isAccessible = true; get(activity) })
                assertNull(UpdatesActivity::class.java.getDeclaredField("standbyRun").run { isAccessible = true; get(activity) })
                assertTrue(held.none { it.text.contains("private") })
                assertEquals("", activity.findViewById<TextView>(com.lateapex.collie.R.id.updates_native_confirmation_body).text.toString())
                assertNull(UpdatesActivity::class.java.getDeclaredField("confirmationAction").run { isAccessible = true; get(activity) })
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun updatesSameOwnerResumeAcceptsFreshPresentationAfterClearingStoppedCopies() {
        Fixture().use { fixture ->
            val controller = Robolectric.buildActivity(UpdatesActivity::class.java, fixture.intent(UpdatesActivity::class.java, NavigationTargetKind.UPDATES))
                .create().also { fixture.bind(it.get()) }.start().resume()
            try {
                shadowOf(Looper.getMainLooper()).idle()
                val activity = controller.get()
                activity.renderForTest(UpdateCheckResponse(
                    current = "old private version", latest = "old private target", latestUrl = null,
                    releaseAvailable = true, majorAvailable = null, majorUrl = null, bridgeStale = false, checkedAt = 1,
                ))
                val status = activity.findViewById<TextView>(com.lateapex.collie.R.id.updates_native_summary)
                controller.pause().stop()
                assertFalse(status.text.contains("old private"))
                controller.start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                activity.renderForTest(UpdateCheckResponse(
                    current = "fresh current", latest = "fresh target", latestUrl = null,
                    releaseAvailable = true, majorAvailable = null, majorUrl = null, bridgeStale = false, checkedAt = 2,
                ))
                assertTrue(status.text.contains("fresh current"))
                assertFalse(status.text.contains("old private"))
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun integrationsStopScrubsDetachedConfigurationRowsAndPlanText() {
        Fixture().use { fixture ->
            val controller = Robolectric.buildActivity(IntegrationsActivity::class.java,
                fixture.intent(IntegrationsActivity::class.java, NavigationTargetKind.INTEGRATIONS, Scope(host = "host-a")))
                .create().also { fixture.bind(it.get()) }.start().resume()
            try {
                shadowOf(Looper.getMainLooper()).idle()
                val activity = controller.get()
                IntegrationsActivity::class.java.getDeclaredMethod("text", String::class.java)
                    .apply { isAccessible = true }.invoke(activity, "private integration configuration")
                val content = IntegrationsActivity::class.java.getDeclaredField("content").run { isAccessible = true; get(activity) as ViewGroup }
                val held = descendants(content).filterIsInstance<TextView>().first { it.text.contains("private integration configuration") }
                IntegrationsActivity::class.java.getDeclaredMethod("load").apply { isAccessible = true }.invoke(activity)
                assertEquals("", held.text.toString())
                shadowOf(Looper.getMainLooper()).idle()
                IntegrationsActivity::class.java.getDeclaredMethod("text", String::class.java)
                    .apply { isAccessible = true }.invoke(activity, "private integration configuration")
                val currentCopy = descendants(content).filterIsInstance<TextView>().first { it.text.contains("private integration configuration") }
                val dialog = androidx.appcompat.app.AlertDialog.Builder(activity).setMessage("private plan token/effect").create().apply { show() }
                IntegrationsActivity::class.java.getDeclaredField("activeDialog").run { isAccessible = true; set(activity, dialog) }
                controller.pause().stop()
                assertEquals("", held.text.toString())
                assertEquals("", currentCopy.text.toString())
                assertFalse(dialog.isShowing)
            } finally { controller.destroy() }
        }
    }

    @Test fun machinesStopScrubsDetachedRowsAndClosesEditorCopies() {
        Fixture().use { fixture ->
            val controller = Robolectric.buildActivity(MachinesActivity::class.java, fixture.intent(MachinesActivity::class.java, NavigationTargetKind.MACHINES))
                .create().also { fixture.bind(it.get()) }.start().resume()
            try {
                shadowOf(Looper.getMainLooper()).idle()
                val activity = controller.get()
                val actor = checkNotNull(fixture.repository.machineReadContext())
                MachinesActivity::class.java.getDeclaredField("activityActor").run { isAccessible = true; set(activity, actor) }
                val row = MachineRow("lead", "detached old machine row", true, "reachable")
                val content = MachinesActivity::class.java.getDeclaredField("content").run { isAccessible = true; get(activity) as ViewGroup }
                val render = MachinesActivity::class.java.getDeclaredMethod("render", MachinesScreenState::class.java).apply { isAccessible = true }
                render.invoke(activity, MachinesScreenState(response = MachinesResponse(120_000, listOf(row)), selectedMachineId = row.id, actor = actor))
                val held = descendants(content).filterIsInstance<TextView>().first { it.text.contains("detached old machine row") }
                render.invoke(activity, MachinesScreenState(response = MachinesResponse(180_000, listOf(row.copy(name = "private machine row"))), selectedMachineId = row.id, actor = actor))
                assertEquals("", held.text.toString())
                val currentRow = descendants(content).filterIsInstance<TextView>().first { it.text.contains("private machine row") }
                controller.pause().stop()
                assertEquals("", held.text.toString())
                assertEquals("", currentRow.text.toString())
                assertEquals(0, content.childCount)
            } finally { controller.destroy() }
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
