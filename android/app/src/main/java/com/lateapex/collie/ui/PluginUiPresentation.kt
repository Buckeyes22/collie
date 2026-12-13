package com.lateapex.collie.ui

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ScopedReadContext
import java.util.concurrent.CountDownLatch

/** Activity copies share the original plugin actor; stopped reads cannot repaint after resume. */
internal class PluginUiPresentation(
    private val activity: AppCompatActivity,
    private val repository: CollieRepository,
    private val actor: ScopedReadContext?,
    private val scrub: () -> Unit,
) : DefaultLifecycleObserver, AutoCloseable {
    var generation = 0L
        private set
    private var active = true
    private var lease: WorktreeUiLease? = null
    private var lastDialog: AlertDialog? = null
    private var retirement: AutoCloseable? = null

    init {
        activity.lifecycle.addObserver(this)
        retirement = actor?.let { repository.onFilesActorRetired(it) { wipeOnMain() } }
    }

    fun current(expected: Long = generation): Boolean = active && expected == generation

    fun show(dialog: AlertDialog, body: View? = null): Boolean {
        val custody = lease?.takeIf { it.current() } ?: WorktreeUiLease(activity, repository, actor).also { lease = it }
        if (!current() || actor == null || !repository.isCurrent(actor)) custody.close()
        lastDialog?.takeIf { it.isShowing }?.let(custody::handoff)
        if (!custody.bind(dialog, body)) return false
        lastDialog = dialog
        dialog.show()
        return true
    }

    override fun onStart(owner: LifecycleOwner) { active = true }
    override fun onStop(owner: LifecycleOwner) { wipeOnMain() }
    override fun onDestroy(owner: LifecycleOwner) { close() }

    private fun wipeOnMain() {
        val wipe = {
            generation++
            active = false
            lease?.close(); lease = null; lastDialog = null
            scrub()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) wipe() else {
            val done = CountDownLatch(1)
            check(Handler(Looper.getMainLooper()).post { try { wipe() } finally { done.countDown() } })
            var interrupted = false
            while (true) { try { done.await(); break } catch (_: InterruptedException) { interrupted = true } }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        retirement?.close(); retirement = null
        wipeOnMain()
        activity.lifecycle.removeObserver(this)
    }
}

internal fun wipePluginViews(view: View) {
    // Authenticated previews own requests, leases and private references in addition to
    // their visible pixels. Normal detachment must dispose that custody as well.
    if (view is RetirableFilePreview) view.disposePreview()
    view.contentDescription = null
    if (view is android.widget.AdapterView<*>) {
        if (view !is android.widget.Spinner) view.onItemClickListener = null
        view.onItemLongClickListener = null
        view.onItemSelectedListener = null
    } else {
        view.setOnClickListener(null)
        view.setOnLongClickListener(null)
        view.setOnTouchListener(null)
        // Android enables these flags even when the listener argument is null.
        // Reused row containers must not expose blank actions to accessibility services.
        view.isClickable = false
        view.isLongClickable = false
    }
    if (view is TextView) { view.text = ""; view.hint = "" }
    if (view is android.widget.ImageView) view.setImageDrawable(null)
    if (view is ViewGroup) {
        for (index in 0 until view.childCount) wipePluginViews(view.getChildAt(index))
        if (view is android.widget.AdapterView<*>) view.adapter = null
        else view.removeAllViews()
    }
}
