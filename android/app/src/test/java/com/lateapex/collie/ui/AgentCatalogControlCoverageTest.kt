package com.lateapex.collie.ui

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.AgentCapabilitiesResponse
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CollieApi
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class AgentCatalogControlCoverageTest {
    private lateinit var fixture: LegacyActivityFixture
    private lateinit var repository: CollieRepository
    private val reads = AtomicInteger()
    private val expectedScope = Scope(host = "peer", session = "project")

    @Before fun setUp() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        fixture = LegacyActivityFixture(app)
        val store = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(Connection(CollieOrigin("https://catalog-controls.fixture/"), "Fixture", "paired"))
            override fun save(connection: Connection) { this.connection.value = connection }
            override fun clear() { connection.value = null }
        }
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun agentCapabilities(connection: Connection, scope: Scope): ApiResult<AgentCapabilitiesResponse> {
                assertEquals(expectedScope, scope)
                val revision = reads.incrementAndGet()
                return ApiResult.Success(AgentCapabilitiesResponse(schema = 1, mux = "fixture-owner", note = "Catalog snapshot " + revision), 200)
            }
        }
        repository = CollieRepository(api, store, app.container.originValidator)
        fixture.installRepository(repository)
    }

    @After fun tearDown() { repository.dispose(); fixture.close() }

    @Test fun refreshButtonLoadsANewOwnerSnapshotAndKeepsTheActivityUsable() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val controller = Robolectric.buildActivity(AgentCatalogActivity::class.java,
            fixture.owner.envelope(NavigationTarget(NavigationTargetKind.CATALOG, expectedScope))
                .putOn(AgentCatalogActivity.intent(app, expectedScope))).create().start().resume()
        try {
            val activity = controller.get()
            shadowOf(activity.mainLooper).idle()
            assertEquals(1, reads.get())
            val refresh = descendants(activity.window.decorView).filterIsInstance<Button>()
                .single { it.text.toString() == activity.getString(com.lateapex.collie.R.string.agent_catalog_refresh) }
            fun revisions() = descendants(activity.window.decorView).filterIsInstance<android.widget.TextView>()
                .map { it.text.toString() }.filter { it.startsWith("Catalog snapshot ") }.toList()
            assertEquals(listOf("Catalog snapshot 1"), revisions())
            assertTrue(refresh.isEnabled)
            assertTrue(refresh.performClick())
            shadowOf(activity.mainLooper).idle()
            assertEquals(2, reads.get())
            assertEquals(listOf("Catalog snapshot 2"), revisions())
            assertTrue(refresh.isEnabled)
        } finally { controller.pause().stop().destroy() }
    }

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }
}
