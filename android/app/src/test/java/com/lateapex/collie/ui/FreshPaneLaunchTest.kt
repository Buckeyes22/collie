package com.lateapex.collie.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.network.CreatedPane
import com.lateapex.collie.network.WorkspaceSummary
import com.lateapex.collie.domain.Scope
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class FreshPaneLaunchTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val created = CreatedPane("w1:p2", "w1", "Project", "w1:t2", "/repo")

    @Test
    fun everyCreatedPaneLaunchMarksTheOptimisticFreshBootstrap() {
        val app = context.applicationContext as com.lateapex.collie.CollieApplication
        val store = object : com.lateapex.collie.data.ConnectionStore {
            override val connection = kotlinx.coroutines.flow.MutableStateFlow<com.lateapex.collie.domain.Connection?>(
                com.lateapex.collie.domain.Connection(com.lateapex.collie.domain.CollieOrigin("https://fresh.fixture.invalid/"), "Fixture", "fixture-token"))
            override fun save(connection: com.lateapex.collie.domain.Connection) { error("No pairing in navigation fixture") }
            override fun clear() { connection.value = null }
        }
        val api = com.lateapex.collie.network.CollieApi::class.java.cast(java.lang.reflect.Proxy.newProxyInstance(
            com.lateapex.collie.network.CollieApi::class.java.classLoader, arrayOf(com.lateapex.collie.network.CollieApi::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "toString" -> "FreshPaneNavigationFixtureApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> com.lateapex.collie.network.ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("Controlled navigation fixture"))
            }
        })
        val repository = com.lateapex.collie.data.CollieRepository(api, store, app.container.originValidator)
        val destinations = LegacyActivityFixture(app).apply { installRepository(repository) }
        val cleanup = mutableListOf<() -> Unit>()
        try {
        val mainController = Robolectric.buildActivity(DashboardActivity::class.java).create()
        cleanup += { mainController.destroy() }
        val main = mainController.get()
        invokeOpenCreatedPane(main)
        assertTrue(shadowOf(main).nextStartedActivity.getBooleanExtra(PaneActivity.EXTRA_FRESH_PANE, false))

        val workspace = WorkspaceSummary("w1", 1, "Project", true, "w1:t1", 1, 1)
        val spaceController = Robolectric.buildActivity(
            SpaceActivity::class.java,
            SpaceActivity.intent(context, workspace, null),
        ).create()
        cleanup += { spaceController.destroy() }
        val space = spaceController.get()
        invokeOpenCreatedPane(space)
        assertTrue(shadowOf(space).nextStartedActivity.getBooleanExtra(PaneActivity.EXTRA_FRESH_PANE, false))

        val paneController = Robolectric.buildActivity(
            PaneActivity::class.java,
            android.content.Intent(context, PaneActivity::class.java)
                .putExtra(PaneActivity.EXTRA_PANE_ID, "w1:p1"),
        ).create()
        cleanup += { paneController.destroy() }
        val pane = paneController.get()
        invokeOpenCreatedPane(pane)
        assertTrue(shadowOf(pane).nextStartedActivity.getBooleanExtra(PaneActivity.EXTRA_FRESH_PANE, false))
        } finally { cleanup.asReversed().forEach { it() }; destinations.close(); repository.dispose() }
    }

    private fun invokeOpenCreatedPane(activity: Any) {
        val parameterTypes = if (activity is DashboardActivity) {
            arrayOf(CreatedPane::class.java, Scope::class.java)
        } else {
            arrayOf(CreatedPane::class.java)
        }
        activity.javaClass.getDeclaredMethod("openCreatedPane", *parameterTypes).apply {
            isAccessible = true
            if (activity is DashboardActivity) invoke(activity, created, Scope()) else invoke(activity, created)
        }
    }
}
