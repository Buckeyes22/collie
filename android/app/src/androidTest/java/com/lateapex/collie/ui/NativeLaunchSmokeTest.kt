package com.lateapex.collie.ui

import android.content.Intent
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lateapex.collie.R
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the exported launcher relay without consulting or changing saved server state. */
@RunWith(AndroidJUnit4::class)
class NativeLaunchSmokeTest {
    @Test
    fun launcherWithUnsupportedPayloadShowsPhoneLocalSurfaceWithoutWebContent() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val unsupported = Intent(context, MainActivity::class.java)
            .putExtra("fixture.untrusted", "must not select or restore a server")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        // MainActivity intentionally finishes after relaying. Observe only the destination UI;
        // calling onActivity on the finished launcher would inspect the wrong lifecycle owner.
        context.startActivity(unsupported)
        onView(withText(R.string.ms030_local_home)).check(matches(isDisplayed()))
        onView(isAssignableFrom(WebView::class.java)).check(doesNotExist())
    }
}
