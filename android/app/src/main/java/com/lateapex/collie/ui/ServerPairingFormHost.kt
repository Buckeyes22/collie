package com.lateapex.collie.ui

import android.app.Activity
import android.view.WindowManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/** Applies the pairing form's window and lifecycle rules before its view is presented. */
class ServerPairingFormHost(
    private val activity: Activity,
    private val lifecycle: Lifecycle,
    val form: ServerPairingForm,
) : DefaultLifecycleObserver, AutoCloseable {
    private val originalFlags = activity.window.attributes.flags
    private val originalSoftInputMode = activity.window.attributes.softInputMode
    private var attached = false
    private var closed = false

    /** Call before adding [form] to the Activity's content or presenting its container. */
    fun attach() {
        check(!closed) { "Pairing form host is closed" }
        if (attached) return
        attached = true
        // The one-time code is sensitive input. Apply this before the containing UI becomes visible.
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        lifecycle.addObserver(this)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) form.onHostStart()
    }

    override fun onStart(owner: LifecycleOwner) {
        if (!closed) form.onHostStart()
    }

    override fun onStop(owner: LifecycleOwner) {
        if (!closed) form.onHostStop()
        restoreWindowPolicy()
    }

    override fun onDestroy(owner: LifecycleOwner) = close()

    override fun close() {
        if (closed) return
        closed = true
        if (attached) lifecycle.removeObserver(this)
        form.onHostStop()
        restoreWindowPolicy()
    }

    private fun restoreWindowPolicy() {
        val window = activity.window
        val currentlySecure = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        val originallySecure = originalFlags and WindowManager.LayoutParams.FLAG_SECURE != 0
        if (originallySecure && !currentlySecure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!originallySecure && currentlySecure) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setSoftInputMode(originalSoftInputMode)
        // setSoftInputMode(0) is treated as a no-op by the platform. Reapply the full window
        // attributes so an original SOFT_INPUT_STATE_UNSPECIFIED value is restored exactly.
        val attributes = window.attributes
        if (attributes.softInputMode != originalSoftInputMode) {
            attributes.softInputMode = originalSoftInputMode
            window.attributes = attributes
        }
    }
}
