package com.lateapex.collie.ui

import androidx.test.core.app.ApplicationProvider
import android.widget.FrameLayout
import android.view.ContextThemeWrapper
import com.lateapex.collie.R
import com.lateapex.collie.network.AgentStatus
import com.lateapex.collie.network.PaneSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class PaneAdapterControlTest {
    @Test fun paneRowClickAndLongClickDispatchTheExactPaneToTheirCallbacks() {
        val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<android.content.Context>(), R.style.Theme_Collie)
        val pane = PaneSummary(
            paneId = "w2:p4", workspaceId = "w2", workspaceLabel = "fixture", workspaceNumber = 2,
            tabId = "w2:t1", agent = "claude", status = AgentStatus.WORKING, cwd = "/repo", focused = false,
        )
        var opened: PaneSummary? = null
        var pinned: PaneSummary? = null
        val adapter = DashboardAdapter(onPane = { opened = it }, onSpace = {}, onPin = { pinned = it })
        val recycler = FrameLayout(context)
        adapter.submitList(listOf(DashboardItem.PaneSection(
            TriageBucket.WORKING,
            listOf(PaneRow(pane, "fixture", "Claude", null)),
        )))
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val holder = adapter.createViewHolder(recycler, adapter.getItemViewType(0))
        adapter.bindViewHolder(holder, 0)
        val row = holder.itemView.findViewById<android.view.ViewGroup>(R.id.section_rows).getChildAt(0)
        assertTrue(row.performClick())
        assertEquals("click opens the bound pane", pane, opened)
        assertTrue(row.performLongClick())
        assertEquals("long click pins the same pane", pane, pinned)
    }

    @Test fun recentSortCollapseLauncherExpansionAndSpaceFilteringDispatchDistinctActions() {
        val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<android.content.Context>(), R.style.Theme_Collie)
        val actions = mutableListOf<String>()
        val adapter = DashboardAdapter(onPane = {}, onSpace = {},
            onRecentOpen = { actions += "recent $it" }, onRecentSort = { actions += "sort" },
            onLaunchOpen = { actions += "launch $it" }, onSpaceQuery = { actions += "search $it" })
        val recycler = FrameLayout(context)
        adapter.submitList(listOf(
            DashboardItem.PaneSection(TriageBucket.RECENT, emptyList()),
            DashboardItem.Launchers(emptyList(), open = false),
            DashboardItem.Spaces(emptyList(), total = 12),
        ))
        fun bind(index: Int): android.view.View {
            val holder = adapter.createViewHolder(recycler, adapter.getItemViewType(index))
            adapter.bindViewHolder(holder, index)
            return holder.itemView
        }
        val recent = bind(0)
        assertTrue(recent.findViewById<android.view.View>(R.id.section_sort).performClick())
        assertTrue(recent.findViewById<android.view.View>(R.id.section_toggle).performClick())
        assertTrue(bind(1).findViewById<android.view.View>(R.id.launch_toggle).performClick())
        bind(2).findViewById<android.widget.EditText>(R.id.space_filter).setText("work")
        assertEquals(listOf("sort", "recent false", "launch true", "search work"), actions)
    }

    @Test fun packFooterActionDispatchesOnlyForAnAvailablePack() {
        val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<android.content.Context>(), R.style.Theme_Collie)
        var packClicks = 0
        val adapter = DashboardAdapter(onPane = {}, onSpace = {}, onPack = { packClicks++ })
        val recycler = FrameLayout(context)
        adapter.submitList(listOf(DashboardItem.Footer("fixture", PackFooterSummary(machines = 3, reachable = 2))))
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val holder = adapter.createViewHolder(recycler, adapter.getItemViewType(0))
        adapter.bindViewHolder(holder, 0)
        val link = holder.itemView.findViewById<android.view.View>(R.id.dashboard_pack_link)
        assertTrue(link.isClickable)
        assertTrue(link.performClick())
        assertEquals("visible pack footer launches its destination callback", 1, packClicks)
    }
}
