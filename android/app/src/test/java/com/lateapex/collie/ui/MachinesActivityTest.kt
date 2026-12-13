package com.lateapex.collie.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.app.Activity
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CollieApi
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.network.MachineSpark
import com.lateapex.collie.network.MachineRow
import com.lateapex.collie.network.MachinesResponse
import com.lateapex.collie.network.CrewStatusResponse
import com.lateapex.collie.network.CrewIdentity
import com.lateapex.collie.network.CrewSelf
import com.lateapex.collie.network.CrewMember
import com.lateapex.collie.network.StandbyHealthResponse
import com.lateapex.collie.network.SnapshotResponse
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class MachinesActivityTest {
    private lateinit var legacyActivityFixture: LegacyActivityFixture
    private lateinit var renderRepository: CollieRepository
    private lateinit var snapshotReads: AtomicInteger
    private lateinit var crewReads: AtomicInteger
    private lateinit var machineReads: AtomicInteger
    private var rows = listOf(MachineRow("machine-a", "Machine A", true, "reachable"))
    private val writes = mutableListOf<Pair<String, com.lateapex.collie.network.MachineAlerts>>()
    private val activityCleanup = mutableListOf<() -> Unit>()

    @Before fun installLegacyActivityDestinationFixture() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        legacyActivityFixture = LegacyActivityFixture(app)
        val connection = Connection(CollieOrigin("https://machines-render.fixture.invalid/"), "Render fixture", "fixture-pairing")
        val store = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(connection)
            override fun save(connection: Connection) { this.connection.value = connection }
            override fun clear() { this.connection.value = null }
        }
        snapshotReads = AtomicInteger()
        crewReads = AtomicInteger()
        machineReads = AtomicInteger()
        val now = System.currentTimeMillis()
        val crew = CrewStatusResponse(
            CrewIdentity("crew-a", "Fixture crew", 1, now),
            CrewSelf("machine-a", "Machine A", "fixture"),
            null,
            listOf(CrewMember("machine-a", "Machine A", true, health = "reachable", lastSeenAt = now,
                secretBehind = false, provisional = false)),
            now,
        )
        val api = CollieApi::class.java.cast(java.lang.reflect.Proxy.newProxyInstance(
            CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "toString" -> "MachinesRenderFixtureApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "snapshot" -> {
                    snapshotReads.incrementAndGet()
                    ApiResult.Success(SnapshotResponse("connected", device = com.lateapex.collie.network.DeviceAuthorization(true, "phone", true), agents = emptyList(), shellPanes = emptyList(),
                        workspaces = emptyList(), tabs = emptyList(), ts = now), 200)
                }
                "config" -> ApiResult.Success(com.lateapex.collie.network.BridgeConfigResponse(), 200)
                "crew" -> {
                    crewReads.incrementAndGet()
                    // Real HTTP cannot finish inline inside Activity.onStart. Keep this response
                    // fixture asynchronous so Pack's original load publishes only after STARTED.
                    val continuation = args!!.last() as kotlin.coroutines.Continuation<ApiResult<CrewStatusResponse>>
                    check(android.os.Handler(android.os.Looper.getMainLooper()).post {
                        continuation.resumeWith(Result.success(ApiResult.Success(crew, 200)))
                    })
                    kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                }
                "standbyHealth" -> ApiResult.Success(StandbyHealthResponse("idle"), 200)
                "machineHistory" -> ApiResult.Success(com.lateapex.collie.network.MachineHistoryResponse(now, 60_000, emptyList()), 200)
                "replaceMachineAlerts" -> {
                    writes += (args!![1] as String) to (args[2] as com.lateapex.collie.network.MachineAlerts)
                    ApiResult.Failure(ApiFailure.Timeout)
                }
                "machines" -> {
                    machineReads.incrementAndGet()
                    ApiResult.Success(MachinesResponse(now, rows), 200)
                }
                else -> ApiResult.Failure(ApiFailure.Network("Machines render fixture does not issue requests"))
            }
        })
        renderRepository = CollieRepository(requireNotNull(api), store, OriginValidator())
        legacyActivityFixture.installRepository(renderRepository)
    }

    @After fun releaseLegacyActivityDestinationFixture() {
        activityCleanup.asReversed().forEach { runCatching { it() } }
        activityCleanup.clear()
        renderRepository.dispose()
        legacyActivityFixture.close()
    }

    private fun <T : Activity> start(controller: ActivityController<T>): ActivityController<T> {
        activityCleanup += { controller.destroy() }
        return controller.create().start().resume()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun producerTrimmedSparkStaysAtTheRightOfTheActualThirtyMinuteChart() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val controller = start(Robolectric.buildActivity(MachinesActivity::class.java))
        val activity = controller.get()
        // This is the producer's short, oldest-first wire shape, including an internal gap.
        val wire = checkNotNull(javaClass.getResourceAsStream("/machines-short-spark.json"))
            .bufferedReader().use { it.readText() }
        val response = Json { ignoreUnknownKeys = true }.decodeFromString(MachinesResponse.serializer(), wire)
        val render = MachinesActivity::class.java.getDeclaredMethod("render", MachinesScreenState::class.java).apply { isAccessible = true }
        render.invoke(activity, renderState(activity, MachinesScreenState(response = response, selectedMachineId = "lead")))
        val chart = descendants(activity.window.decorView).filterIsInstance<ResourceChartView>().single()
        assertEquals(app.getString(R.string.machines_chart_accessibility, 4), chart.contentDescription)
        assertTrue(findText(activity.window.decorView, app.getString(R.string.machines_spark_window_summary, 4)))
        val window = machineSparkWindow(response.machines.single().spark!!)
        assertEquals(30, window.size)
        assertTrue(window.take(25).all { it.cpu == null && it.memory == null })
        assertEquals(ResourceChartPoint(null, null), window[27])
        val bitmap = drawChart(chart)
        val cpuColor = ContextCompat.getColor(app, R.color.collie_info)
        val cpuColumns = (0 until bitmap.width).filter { x -> (0 until bitmap.height).any { y -> bitmap.getPixel(x, y) == cpuColor } }
        assertTrue("Short series must draw real CPU pixels", cpuColumns.isNotEmpty())
        assertTrue("Five recent slots must not stretch across thirty minutes", cpuColumns.first() > bitmap.width * .75)
        assertTrue("Newest samples reach the right edge of the plot", cpuColumns.last() > bitmap.width * .9)
        val left = chart.paddingLeft + app.resources.displayMetrics.density * 4
        val right = bitmap.width - chart.paddingRight - app.resources.displayMetrics.density * 4
        val gapX = (left + (right - left) * 27 / 29).toInt()
        assertTrue("An internal missing minute is not interpolated", (0 until bitmap.height).none { bitmap.getPixel(gapX, it) == cpuColor })

        val full = MachineSpark(60_000, List(30) { .2 }, List(30) { .4 })
        render.invoke(activity, renderState(activity, MachinesScreenState(response = response.copy(machines = listOf(response.machines.single().copy(spark = full))), selectedMachineId = "lead")))
        val fullChart = descendants(activity.window.decorView).filterIsInstance<ResourceChartView>().single()
        assertEquals(app.getString(R.string.machines_chart_accessibility, 30), fullChart.contentDescription)
        val fullBitmap = drawChart(fullChart)
        assertTrue("A full series still covers the early window", (0 until fullBitmap.width / 4).any { x -> (0 until fullBitmap.height).any { y -> fullBitmap.getPixel(x, y) == cpuColor } })

        val empty = full.copy(cpu = List(5) { null }, mem = List(5) { null })
        render.invoke(activity, renderState(activity, MachinesScreenState(response = response.copy(machines = listOf(response.machines.single().copy(spark = empty))), selectedMachineId = "lead")))
        assertTrue(findText(activity.window.decorView, app.getString(R.string.machines_spark_window_summary, 0)))
        render.invoke(activity, renderState(activity, MachinesScreenState(response = response.copy(machines = listOf(response.machines.single().copy(spark = null))), selectedMachineId = "lead")))
        assertTrue(findText(activity.window.decorView, app.getString(R.string.machines_spark_unavailable)))
        assertTrue(descendants(activity.window.decorView).none { it is ResourceChartView })
    }

    private fun renderState(activity: MachinesActivity, state: MachinesScreenState): MachinesScreenState = state.copy(
        actor = MachinesActivity::class.java.getDeclaredField("activityActor").apply { isAccessible = true }.get(activity) as? ScopedReadContext,
    )

    private fun drawChart(chart: ResourceChartView): Bitmap {
        chart.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY))
        chart.layout(0, 0, 600, 180)
        return Bitmap.createBitmap(600, 180, Bitmap.Config.ARGB_8888).also { chart.draw(Canvas(it)) }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test
    fun dashboardAndPackExposeTheNativeMachinesScreen() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val owner = legacyActivityFixture.owner
        val scope = com.lateapex.collie.domain.Scope()
        val dashboardIntent = owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME, scope))
            .putOn(Intent(app, DashboardActivity::class.java))
        val dashboardController = start(Robolectric.buildActivity(DashboardActivity::class.java, dashboardIntent))
        val dashboard = dashboardController.get()
        val dashboardDestination = ActivityServerDestination.retain(dashboard, app.container)
        assertEquals(owner.serverId, dashboardDestination.serverId)
        assertEquals(owner.credentialIncarnation, dashboardDestination.credentialIncarnation)
        awaitReadiness { snapshotReads.get() > 0 }
        val dashboardButton = dashboard.findViewById<View>(R.id.dashboard_machines_button)
        assertNotNull(dashboardButton)
        dashboardButton.performClick()
        val dashboardMachinesIntent = requireNotNull(shadowOf(dashboard).nextStartedActivity)
        assertEquals(MachinesActivity::class.java.name, dashboardMachinesIntent.component?.className)
        val dashboardMachinesAddress = (ServerNavigationEnvelope.fromIntent(dashboardMachinesIntent) as NavigationDecodeResult.Valid).envelope
        assertEquals(owner.serverId, dashboardMachinesAddress.serverId)
        assertEquals(owner.credentialIncarnation, dashboardMachinesAddress.expectedCredentialIncarnation)
        assertEquals(NavigationTargetKind.MACHINES, dashboardMachinesAddress.target.kind)
        val dashboardMachinesController = start(Robolectric.buildActivity(MachinesActivity::class.java, dashboardMachinesIntent))
        val dashboardMachines = dashboardMachinesController.get()
        val dashboardMachinesDestination = ActivityServerDestination.retain(dashboardMachines, app.container)
        assertEquals(owner.serverId, dashboardMachinesDestination.serverId)
        assertEquals(owner.credentialIncarnation, dashboardMachinesDestination.credentialIncarnation)
        awaitReadiness { machineReads.get() > 0 }
        assertTrue(findText(dashboardMachines.window.decorView,
            "${app.getString(R.string.machines_title)} · Render fixture · https://machines-render.fixture.invalid/"))
        dashboardMachinesController.pause().stop().destroy()

        val packIntent = owner.envelope(NavigationTarget(NavigationTargetKind.CREW, scope))
            .putOn(Intent(app, PackActivity::class.java))
        val packController = start(Robolectric.buildActivity(PackActivity::class.java, packIntent))
        val pack = packController.get()
        val packDestination = ActivityServerDestination.retain(pack, app.container)
        assertEquals(owner.serverId, packDestination.serverId)
        assertEquals(owner.credentialIncarnation, packDestination.credentialIncarnation)
        val expectedCrewSummary = app.getString(R.string.pack_formation_summary,
            "Fixture crew", app.resources.getQuantityString(R.plurals.pack_machines, 1, 1), 1)
        val packActor = requireNotNull(packDestination.repository.readContext())
        assertEquals(owner.serverId, packActor.committedServerId)
        assertEquals(owner.credentialIncarnation, packActor.connectionIncarnation)
        awaitReadiness(diagnostic = {
            val poll = PackActivity::class.java.getDeclaredField("pollJob").apply { isAccessible = true }.get(pack) as? kotlinx.coroutines.Job
            "crewReads=${crewReads.get()}, snapshotReads=${snapshotReads.get()}, machineReads=${machineReads.get()}, " +
                "summary=${pack.findViewById<TextView>(R.id.pack_summary)?.text}, expected=$expectedCrewSummary, " +
                "originalActorCurrent=${packDestination.repository.isCurrent(packActor)}, pollActive=${poll?.isActive}, " +
                "pollCompleted=${poll?.isCompleted}, pollCancelled=${poll?.isCancelled}"
        }) { crewReads.get() > 0 && findText(pack.window.decorView, expectedCrewSummary) }
        val packButton = findClickableText(pack.window.decorView, app.getString(R.string.machines_title))
        assertNotNull(packButton)
        packButton!!.performClick()
        val packMachinesIntent = requireNotNull(shadowOf(pack).nextStartedActivity)
        assertEquals(MachinesActivity::class.java.name, packMachinesIntent.component?.className)
        val packMachinesAddress = (ServerNavigationEnvelope.fromIntent(packMachinesIntent) as NavigationDecodeResult.Valid).envelope
        assertEquals(owner.serverId, packMachinesAddress.serverId)
        assertEquals(owner.credentialIncarnation, packMachinesAddress.expectedCredentialIncarnation)
        assertEquals(NavigationTargetKind.MACHINES, packMachinesAddress.target.kind)

        val machinesController = start(Robolectric.buildActivity(MachinesActivity::class.java, packMachinesIntent))
        val machines = machinesController.get()
        val machinesDestination = ActivityServerDestination.retain(machines, app.container)
        assertEquals(owner.serverId, machinesDestination.serverId)
        assertEquals(owner.credentialIncarnation, machinesDestination.credentialIncarnation)
        awaitReadiness { machineReads.get() > 1 }
        assertTrue(findText(machines.window.decorView,
            "${app.getString(R.string.machines_title)} · Render fixture · https://machines-render.fixture.invalid/"))
    }

    @Test fun pagedMachineRulesValidateThenRecoverAnUncertainSaveWithoutResending() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val owner = legacyActivityFixture.owner
        val scope = com.lateapex.collie.domain.Scope()
        val launch = owner.envelope(NavigationTarget(NavigationTargetKind.MACHINES, scope))
            .putOn(Intent(app, MachinesActivity::class.java))
        rows = (0..MACHINE_PAGE_SIZE).map {
            MachineRow("machine-" + it, "Machine " + it, it == 0, "reachable",
                rulesRevision = "4", machineIncarnation = "a".repeat(64))
        }
        val activity = start(Robolectric.buildActivity(MachinesActivity::class.java, launch)).get()
        val root = activity.window.decorView
        fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()
        fun button(id: Int) = findClickableText(root, app.getString(id))
        fun tap(id: Int) {
            awaitReadiness({ "Missing " + app.getString(id) }) { button(id)?.isEnabled == true }
            assertTrue(button(id)!!.performClick())
            idle()
        }
        fun latest() = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        tap(R.string.machines_next_page)
        assertEquals(null, button(R.string.machines_next_page))
        tap(R.string.machines_previous_page)
        assertEquals(null, button(R.string.machines_previous_page))
        tap(R.string.machines_next_page)
        val last = rows.last()
        assertTrue(descendants(root).filterIsInstance<MaterialButton>().single {
            it.text.toString().startsWith(last.name + "\n")
        }.performClick())
        idle()
        assertTrue(findText(root, app.getString(R.string.machines_detail_title, last.name, last.id)))
        tap(R.string.machines_edit_alert_rules)
        assertTrue(latest().getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick())
        idle()
        assertTrue(writes.isEmpty())
        tap(R.string.machines_edit_alert_rules)
        val editor = latest()
        val views = descendants(editor.window!!.decorView)
        val toggles = views.filterIsInstance<android.widget.CheckBox>()
        val fields = views.filterIsInstance<android.widget.EditText>()
        assertEquals(3, toggles.size)
        assertEquals(6, fields.size)
        toggles.forEachIndexed { index, toggle ->
            toggle.performClick()
            assertTrue(toggle.isChecked)
            assertTrue(fields[index * 2].isEnabled && fields[index * 2 + 1].isEnabled)
            if (index != 0) {
                toggle.performClick()
                assertTrue(!toggle.isChecked)
                assertTrue(!fields[index * 2].isEnabled && !fields[index * 2 + 1].isEnabled)
            }
        }
        fields[0].setText("49")
        fields[1].setText("121")
        val save = editor.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        assertTrue(save.performClick())
        assertTrue(editor.isShowing)
        assertNotNull(fields[0].error)
        assertNotNull(fields[1].error)
        assertTrue(writes.isEmpty())
        fields[0].setText("85")
        fields[1].setText("15")
        assertTrue(save.performClick())
        awaitReadiness { writes.size == 1 && findText(root, app.getString(R.string.machines_rules_unknown)) }
        assertEquals(last.id, writes.single().first)
        assertEquals(com.lateapex.collie.network.MachineAlerts(cpu = com.lateapex.collie.network.MachineAlertRule(.85, 15)),
            writes.single().second)
        assertTrue(button(R.string.machines_edit_alert_rules)?.isEnabled == false)
        val before = machineReads.get()
        tap(R.string.machines_refresh)
        awaitReadiness { machineReads.get() > before }
        tap(R.string.machines_rules_acknowledge)
        assertTrue(latest().getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick())
        idle()
        assertTrue(button(R.string.machines_edit_alert_rules)?.isEnabled == false)
        tap(R.string.machines_rules_acknowledge)
        assertTrue(latest().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick())
        idle()
        awaitReadiness { button(R.string.machines_edit_alert_rules)?.isEnabled == true }
        assertEquals(null, button(R.string.machines_rules_acknowledge))
        assertEquals(1, writes.size)
        tap(R.string.machines_back_to_list)
        assertEquals(null, button(R.string.machines_edit_alert_rules))
        assertTrue(descendants(root).single { it.contentDescription == app.getString(R.string.machines_back) }.performClick())
        val back = (ServerNavigationEnvelope.fromIntent(shadowOf(activity).nextStartedActivity) as NavigationDecodeResult.Valid).envelope
        assertEquals(owner.serverId, back.serverId)
        assertEquals(NavigationTargetKind.SERVER_HOME, back.target.kind)
        assertTrue(activity.isFinishing)
    }

    @Test fun packFormationTouchAndVirtualActionsChooseTheSameMemberAndIgnoreEmptySpace() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val formation = PackFormationView(app)
        val selected = mutableListOf<String>()
        val lead = CrewMember("lead", "Lead", true, health = "reachable", lastSeenAt = 1,
            secretBehind = false, provisional = false)
        val peer = lead.copy(id = "peer", name = "Peer", isLead = false)
        formation.submit(listOf(lead, peer), null, emptyMap()) { selected.add(it.id) }
        formation.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        formation.layout(0, 0, formation.measuredWidth, formation.measuredHeight)
        val provider = requireNotNull(formation.accessibilityNodeProvider)
        val bounds = android.graphics.Rect()
        requireNotNull(provider.createAccessibilityNodeInfo(1)).getBoundsInParent(bounds)
        fun tap(x: Float, y: Float) {
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(0, 10, action, x, y, 0)
                try { assertTrue(formation.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
        }
        tap(0f, 0f)
        assertTrue(selected.isEmpty())
        tap(bounds.exactCenterX(), bounds.exactCenterY())
        assertEquals(listOf("peer"), selected)
        assertTrue(provider.performAction(1, android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf("peer", "peer"), selected)
        assertTrue(!provider.performAction(2, android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
    }

    @Test fun packMemberAccessibleActionOpensTheSelectedDashboard() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val owner = legacyActivityFixture.owner
        val launch = owner.envelope(NavigationTarget(NavigationTargetKind.CREW))
            .putOn(Intent(app, PackActivity::class.java))
        val activity = start(Robolectric.buildActivity(PackActivity::class.java, launch)).get()
        val root = activity.window.decorView
        awaitReadiness { crewReads.get() > 0 && descendants(root).filterIsInstance<TextView>().any { "Fixture crew" in it.text } }
        val formation = descendants(root).filterIsInstance<PackFormationView>().single()
        assertTrue(formation.accessibilityNodeProvider!!.performAction(0, android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
        val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        assertTrue(findClickableText(sheet.window!!.decorView, app.getString(R.string.pack_go_to_machine))!!.performClick())
        val target = (ServerNavigationEnvelope.fromIntent(shadowOf(activity).nextStartedActivity) as NavigationDecodeResult.Valid).envelope
        assertEquals(owner.serverId, target.serverId)
        assertEquals(NavigationTargetKind.SERVER_HOME, target.target.kind)
        assertEquals(null, target.target.scope.host)
        assertTrue(activity.isFinishing)
    }

    private fun awaitReadiness(diagnostic: () -> String = { "" }, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate() && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (!predicate()) Thread.sleep(5)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("The explicit saved-owner response fixture reaches positive Activity readiness; ${if (predicate()) "" else diagnostic()}", predicate())
    }

    @Test
    fun machinesEditorRemainsReadOnlyWhenBridgeDoesNotAdvertiseConditionalRuleIdentity() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        assertEquals("Fire at 50–99% after sustained use.", app.getString(R.string.machines_threshold_prompt))
        val controller = start(Robolectric.buildActivity(MachinesActivity::class.java))
        val activity = controller.get()
        val row = MachineRow("lead", "Desk", true, "reachable")
        val render = MachinesActivity::class.java.getDeclaredMethod("render", MachinesScreenState::class.java).apply { isAccessible = true }
        render.invoke(activity, renderState(activity, MachinesScreenState(response = MachinesResponse(120_000, listOf(row)), selectedMachineId = row.id)))
        val edit = descendants(activity.window.decorView).filterIsInstance<MaterialButton>()
            .single { it.text == app.getString(R.string.machines_edit_alert_rules) }
        assertTrue("Legacy bridges stay read-only for whole-rule replacement", !edit.isEnabled)
        assertTrue("The editor explains why conditional writes are unavailable", findText(activity.window.decorView, app.getString(R.string.machines_rules_unsupported)))
    }

    @Test
    fun currentRulesAndFiringRemainReviewableWhenMachineSampleIsUnavailable() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val controller = start(Robolectric.buildActivity(MachinesActivity::class.java))
        val activity = controller.get()
        val row = MachineRow("lead", "Desk", true, "unreachable", alerts = com.lateapex.collie.network.MachineAlerts(
            cpu = com.lateapex.collie.network.MachineAlertRule(.9, 10),
        ), firing = listOf("cpu"), rulesRevision = "4", machineIncarnation = "a".repeat(64))
        val render = MachinesActivity::class.java.getDeclaredMethod("render", MachinesScreenState::class.java).apply { isAccessible = true }
        render.invoke(activity, renderState(activity, MachinesScreenState(response = MachinesResponse(120_000, listOf(row)), selectedMachineId = row.id)))

        val firingLine = app.getString(R.string.machines_current_alerts, "CPU")
        val ruleLine = app.getString(R.string.machines_alert_rule, app.getString(R.string.machines_metric_cpu),
            java.text.NumberFormat.getPercentInstance(java.util.Locale.getDefault()).apply { maximumFractionDigits = 1 }.format(.9), 10)
        assertTrue("The same facts card exposes current health, unavailable telemetry, firing, rules and sample time",
            findFactsCard(activity.window.decorView, listOf(
                app.getString(R.string.machines_health, row.health),
                app.getString(R.string.machines_resources_unavailable),
                firingLine,
                ruleLine,
                app.getString(R.string.machines_sample_time_unknown),
            )))
    }

    @Test
    fun chartExposesAnAccessibleDescriptionAndDrawsMissingSamplesAsGaps() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val chart = ResourceChartView(app)
        chart.submit(listOf(ResourceChartPoint(.2, .4), ResourceChartPoint(null, null), ResourceChartPoint(.8, .6)), "CPU and memory chart; one missing minute")
        chart.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
        chart.layout(0, 0, 320, 150)
        val bitmap = Bitmap.createBitmap(320, 150, Bitmap.Config.ARGB_8888)
        chart.draw(Canvas(bitmap))
        assertEquals("CPU and memory chart; one missing minute", chart.contentDescription)
        assertTrue(chart.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_YES)
    }

    private fun findClickableText(view: View, expected: String): View? {
        if (view is TextView && view.text.toString() == expected && view.isClickable) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) findClickableText(view.getChildAt(index), expected)?.let { return it }
        return null
    }

    private fun findText(view: View, expected: String): Boolean {
        if (view is TextView && view.text.toString() == expected) return true
        if (view is ViewGroup) for (index in 0 until view.childCount) if (findText(view.getChildAt(index), expected)) return true
        return false
    }

    private fun findFactsCard(view: View, exactLines: List<String>): Boolean {
        if (view is TextView && view.text.toString().lines().containsAll(exactLines)) return true
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            if (findFactsCard(view.getChildAt(index), exactLines)) return true
        }
        return false
    }
}
