package com.lateapex.collie

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.StartupMigrationState
import com.lateapex.collie.ui.LegacyFixtureDependencies
import java.io.IOException
import okhttp3.OkHttpClient

/** Test-only host with real Ready startup, encrypted stores and no-egress controlled transport. */
open class LegacyCompatibilityTestApplication : CollieApplication(), Application.ActivityLifecycleCallbacks {
    override fun createContainer(): AppContainer = AppContainer(this, AgentFixtureCipher(), noEgressClient)

    override fun initializeServerStartup(container: AppContainer) {
        super.initializeServerStartup(container)
        check(container.startupState is StartupMigrationState.Ready) {
            "Saved-owner Activity fixtures require completed startup migration"
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (activity.application === this) {
            LegacyFixtureDependencies.onActivityPreCreated(container, activity, savedInstanceState)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        val noEgressClient = OkHttpClient.Builder().addInterceptor {
            throw IOException("LegacyCompatibilityTestApplication never opens network connections")
        }.build()
    }
}
