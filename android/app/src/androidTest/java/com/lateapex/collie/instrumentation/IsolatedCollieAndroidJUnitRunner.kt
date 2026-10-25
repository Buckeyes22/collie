package com.lateapex.collie.instrumentation

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner

/** Selects the test APK's Application before the target process calls Application.onCreate(). */
class IsolatedCollieAndroidJUnitRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, InstrumentedCollieApplication::class.java.name, context)
}
