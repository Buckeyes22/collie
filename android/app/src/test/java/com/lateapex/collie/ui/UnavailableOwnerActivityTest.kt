package com.lateapex.collie.ui

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UnavailableOwnerActivityTest {
    private val scope = Scope(host = "missing-owner-host", session = "work")

    @Test
    fun refusedSavedOwnerActivitiesSurviveCreateStartStopAndDestroyWithoutOpeningAReadLane() {
        val context = ApplicationProvider.getApplicationContext<CollieApplication>()
        assertRefused(context, DashboardActivity::class.java, NavigationTarget(NavigationTargetKind.SERVER_HOME, scope))
        assertRefused(context, PaneActivity::class.java, NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = "pane"))
        assertRefused(context, SpaceActivity::class.java, NavigationTarget(NavigationTargetKind.WORKSPACE, scope, workspaceId = "workspace"))
        assertRefused(context, HistoryActivity::class.java, NavigationTarget(NavigationTargetKind.HISTORY, scope, subjectId = "pane"))
        assertRefused(context, FilesActivity::class.java, NavigationTarget(NavigationTargetKind.FILES, scope, subjectId = "pane"))
        assertRefused(context, ChangesActivity::class.java, NavigationTarget(NavigationTargetKind.CHANGES, scope, subjectId = "pane"))
        assertRefused(context, LayoutActivity::class.java, NavigationTarget(NavigationTargetKind.LAYOUT, scope, subjectId = "pane"))
        assertRefused(context, LayoutRecipesActivity::class.java, NavigationTarget(NavigationTargetKind.LAYOUT, scope, subjectId = "pane"))
        assertRefused(context, OrganizeSpacesActivity::class.java, NavigationTarget(NavigationTargetKind.ORGANIZE, scope))
        assertRefused(context, TabTransferActivity::class.java, NavigationTarget(NavigationTargetKind.TAB, scope, workspaceId = "workspace", tabId = "tab"))
        assertRefused(context, DurableChatActivity::class.java, NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = "pane"))
        assertRefused(context, AgentControlActivity::class.java, NavigationTarget(NavigationTargetKind.AGENT, scope, subjectId = "pane"))
        assertRefused(context, WaitsActivity::class.java, NavigationTarget(NavigationTargetKind.WAIT, scope, subjectId = "pane"))
        assertRefused(context, AgentIdentityActivity::class.java, NavigationTarget(NavigationTargetKind.AGENT, scope, subjectId = "pane"))
        assertRefused(context, AgentMetadataActivity::class.java, NavigationTarget(NavigationTargetKind.WORKSPACE_METADATA, scope, workspaceId = "workspace"))
        assertRefused(context, AgentViewActivity::class.java, NavigationTarget(NavigationTargetKind.AGENT, scope, subjectId = "pane"))
        assertRefused(context, PaneProcessesActivity::class.java, NavigationTarget(NavigationTargetKind.PANE_PROCESSES, scope, subjectId = "pane"))
        assertRefused(context, CacheWatchActivity::class.java, NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = "pane"))
        assertRefused(context, NewActivity::class.java, NavigationTarget(NavigationTargetKind.NEW_LAUNCH, scope))
        assertRefused(context, LaunchRecipeActivity::class.java, NavigationTarget(NavigationTargetKind.NEW_LAUNCH, scope))
    }

    private fun <T : AppCompatActivity> assertRefused(context: CollieApplication, activityClass: Class<T>, target: NavigationTarget) {
        val intent = Intent(context, activityClass).also { ServerNavigationEnvelope(ServerId.random(), target).putOn(it) }
        val controller = Robolectric.buildActivity(activityClass, intent).create()
        val content = controller.get().window.decorView.findViewById<ViewGroup>(android.R.id.content)
        assertTrue("${activityClass.simpleName} must show its saved-owner refusal",
            content.descendantViews().filterIsInstance<TextView>().any { it.text.toString().contains("destination is unavailable") })
        controller.start().resume().pause().stop().destroy()
    }

    private fun View.descendantViews(): Sequence<View> = sequence {
        yield(this@descendantViews)
        if (this@descendantViews is ViewGroup) {
            for (index in 0 until this@descendantViews.childCount) yieldAll(this@descendantViews.getChildAt(index).descendantViews())
        }
    }
}
