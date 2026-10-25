package com.lateapex.collie.notifications

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.ui.DashboardActivity
import com.lateapex.collie.ui.NavigationTargetKind
import com.lateapex.collie.ui.PaneActivity

/** Notification taps are explicit owned navigation addresses and never perform a terminal action. */
class NativePushTapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as CollieApplication).container
        val intent = intent
        val runtime = container.nativePush
        val savedShape = intent.hasExtra(NativePushRuntime.EXTRA_SERVER_ID) || intent.hasExtra(NativePushRuntime.EXTRA_INCARNATION)
        val destination = if (savedShape) runtime.tap(
            intent.getStringExtra(NativePushRuntime.EXTRA_INSTANCE),
            intent.getStringExtra(NativePushRuntime.EXTRA_SERVER_ID),
            intent.getStringExtra(NativePushRuntime.EXTRA_INCARNATION),
            intent.getStringExtra(NativePushRuntime.EXTRA_PAYLOAD),
        ) else null
        if (savedShape && destination == null) { finish(); return }
        if (!savedShape) { finish(); return }
        val next = run {
            val owned = requireNotNull(destination)
            val target = owned.target
            if (target.kind == NavigationTargetKind.PUSH_TAP) {
                owned.putOn(Intent(this, PaneActivity::class.java)
                    .putExtra(PaneActivity.EXTRA_PANE_ID, target.subjectId)
                    .putExtra(PaneActivity.EXTRA_HOST, target.scope.host)
                    .putExtra(PaneActivity.EXTRA_SESSION, target.scope.session))
            } else if (target.kind == NavigationTargetKind.UPDATES) {
                owned.putOn(Intent(this, com.lateapex.collie.ui.UpdatesActivity::class.java))
            } else {
                owned.putOn(Intent(this, DashboardActivity::class.java))
            }
        }
        startActivity(next)
        finish()
    }

}
