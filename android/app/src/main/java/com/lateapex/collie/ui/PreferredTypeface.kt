package com.lateapex.collie.ui

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.lateapex.collie.R
import com.lateapex.collie.data.AuthorityRetirement
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.custodyOwner
import com.lateapex.collie.network.OperatorFontRow

/**
 * Applies the selected device-local face to app chrome. Agent and operator content keeps its own
 * typeface; terminal-bound text stays monospace.
 */
fun View.applyAppTypeface() {
    PreferredTypeface.registerRoot(this)
    val face = PreferredTypeface.current(context)
    applyTypefaceTree(face)
    if (getTag(R.id.collie_typeface_listener) != null) return
    val listener = ViewTreeObserver.OnGlobalLayoutListener { applyTypefaceTree(PreferredTypeface.current(context)) }
    setTag(R.id.collie_typeface_listener, listener)
    viewTreeObserver.addOnGlobalLayoutListener(listener)
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit

        override fun onViewDetachedFromWindow(view: View) {
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnGlobalLayoutListener(listener)
            }
            view.setTag(R.id.collie_typeface_listener, null)
            view.removeOnAttachStateChangeListener(this)
        }
    })
}

/** The Android client's shipped chrome choices, stored beside its other device-local preferences. */
internal object PreferredTypeface {
    private data class LoadedOperatorFont(
        val row: OperatorFontRow,
        val selection: NativePreferences.OperatorTypefaceSelection,
        val repository: com.lateapex.collie.data.CollieRepository,
        val actor: ScopedReadContext,
        val typeface: Typeface,
        var retirement: AutoCloseable? = null,
    )

    private val roots = java.util.WeakHashMap<View, Boolean>()
    fun registerRoot(view: View) { synchronized(roots) { roots[view] = true } }
    private fun refreshRoots() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val current = synchronized(roots) { roots.keys.toList() }
            current.filter(View::isAttachedToWindow).forEach { it.applyAppTypeface() }
        }
    }
    private val invalidations = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun observeInvalidation(listener: () -> Unit): AutoCloseable {
        invalidations += listener
        return AutoCloseable { invalidations -= listener }
    }
    private val loadedOperator = java.util.concurrent.atomic.AtomicReference<LoadedOperatorFont?>()

    fun selected(context: Context): NativePreferences.UiTypeface = NativePreferences(context).uiTypeface

    fun select(context: Context, value: NativePreferences.UiTypeface) {
        NativePreferences(context).uiTypeface = value
    }

    fun current(context: Context): Typeface {
        currentOperator(context)?.let { return it }
        return when (selected(context)) {
            NativePreferences.UiTypeface.SYSTEM -> Typeface.create("sans-serif", Typeface.NORMAL)
            NativePreferences.UiTypeface.GROTESK -> ResourcesCompat.getFont(context, R.font.space_grotesk_regular)
                ?: Typeface.DEFAULT
            NativePreferences.UiTypeface.ALDRICH -> ResourcesCompat.getFont(context, R.font.collie_ui) ?: Typeface.DEFAULT
        }
    }


    private fun clear(loaded: LoadedOperatorFont) {
        if (loadedOperator.compareAndSet(loaded, null)) {
            loaded.retirement?.close()
            refreshRoots()
            invalidations.forEach { it() }
        }
    }

    fun clearLoadedOperatorFor(repository: com.lateapex.collie.data.CollieRepository) {
        loadedOperator.get()?.takeIf { it.repository === repository }?.let(::clear)
    }

    fun clearLoadedOperatorForSelection(selection: NativePreferences.OperatorTypefaceSelection) {
        loadedOperator.get()?.takeIf { it.selection == selection }?.let(::clear)
    }

    fun publishOperator(
        context: Context,
        repository: com.lateapex.collie.data.CollieRepository,
        row: OperatorFontRow,
        actor: ScopedReadContext,
        typeface: Typeface,
        isCurrentSelection: () -> Boolean = { true },
    ): Boolean {
        if (!row.valid() || !isCurrentSelection()) return false
        if (!repository.isCurrent(actor)) return false
        val ownerFingerprint = actor.custodyOwner.storageIdentity
        if (actor.committedServerId != null && actor.connectionIncarnation == null) return false
        val selection = NativePreferences.OperatorTypefaceSelection(row.family, row.basename, ownerFingerprint,
            actor.committedServerId?.value, actor.connectionIncarnation.takeIf { actor.committedServerId != null }, actor.requestScope)
        val persisted = repository.acknowledgeLocalCustody(actor) {
            isCurrentSelection() && NativePreferences(context).selectOperatorTypeface(row.family, row.basename, ownerFingerprint,
                selection.serverId, selection.credentialIncarnation, selection.scope)
        }
        if (!persisted || !isCurrentSelection() || !repository.isCurrent(actor)) return false
        val loaded = LoadedOperatorFont(row, selection, repository, actor, typeface)
        loaded.retirement = repository.onReadContextRetired { event -> if (event.affects(actor)) clear(loaded) }
        loadedOperator.getAndSet(loaded)?.retirement?.close()
        if (!isCurrentSelection() || !repository.isCurrent(actor) || NativePreferences(context).operatorTypefaceSelection != selection) {
            clear(loaded)
            return false
        }
        refreshRoots()
        return true
    }

    fun clearLoadedOperator() { loadedOperator.get()?.let(::clear) }

    private fun currentOperator(context: Context): Typeface? {
        val selection = NativePreferences(context).operatorTypefaceSelection ?: return null
        val loaded = loadedOperator.get() ?: return null
        if (loaded.selection != selection || !selection.matches(loaded.actor) || !loaded.repository.isCurrent(loaded.actor)) {
            clear(loaded)
            return null
        }
        return loaded.typeface
    }
}

private fun View.applyTypefaceTree(face: Typeface) {
    walkText { text ->
        // Aldrich ships one real weight. Asking Android for bold synthesises a distorted face
        // that the canonical web UI explicitly disables with font-synthesis:none.
        if (text.id == R.id.reply_input) {
            // AppCompat may finish an inherited font callback after inflation. Reassert the
            // terminal composer's face when that callback requests layout.
            if (text.typeface != Typeface.MONOSPACE) text.typeface = Typeface.MONOSPACE
        } else if (text.id !in TERMINAL_BOUND_IDS && text.getTag(R.id.collie_content_typeface) != true && !text.isTextSelectable) {
            text.typeface = Typeface.create(face, Typeface.NORMAL)
        }
    }
}

private fun View.walkText(block: (TextView) -> Unit) {
    if (this is TextView) block(this)
    if (this is ViewGroup) for (index in 0 until childCount) getChildAt(index).walkText(block)
}

private val TERMINAL_BOUND_IDS = setOf(
    R.id.terminal_text,
    R.id.reply_input,
    R.id.connection_origin_value,
)
