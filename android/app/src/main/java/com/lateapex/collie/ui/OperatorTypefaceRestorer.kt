package com.lateapex.collie.ui

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ServerRegistryStore
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.ApiResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One process-owned restoration lane for the explicitly persisted font owner; no polling. */
internal class OperatorTypefaceRestorer(
    context: Context,
    private val registry: ServerRegistryStore,
    private val laneFactory: OwnedDestinationLaneFactory,
) : AutoCloseable {
    private val context = context.applicationContext
    private val preferences = NativePreferences(this.context)
    private val sharedPreferences = this.context.getSharedPreferences(NativePreferences.PREFERENCES, Context.MODE_PRIVATE)
    private val signals = MutableStateFlow(0L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val restoring = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private class Active(val selection: NativePreferences.OperatorTypefaceSelection, val lane: OwnedDestinationLane,
        val retirement: AutoCloseable)
    private val active = AtomicReference<Active?>()
    private var fontObservation: AutoCloseable? = null
    private var registryObservation: AutoCloseable? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in TYPEFACE_KEYS) signal()
    }
    // Preference/registry callbacks may originate under repository admission. Always enqueue.
    private fun signal() { handler.post { if (!closed.get()) signals.value++ } }
    // A refusal from our own restoration must settle, never enqueue an automatic retry.
    private fun signalRetirement() { if (!restoring.get()) signal() }

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        try {
            sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
            fontObservation = PreferredTypeface.observeInvalidation(::signalRetirement)
            registryObservation = registry.observe { signal() }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
        scope.launch {
            signals.collectLatest {
              restoring.set(true)
              try {
                val selected = preferences.operatorTypefaceSelection
                if (selected == null) { clearActive(); PreferredTypeface.clearLoadedOperator(); return@collectLatest }
                val repository = resolve(selected) ?: run {
                    PreferredTypeface.clearLoadedOperatorForSelection(selected)
                    return@collectLatest
                }
                val actor = repository.readContext(selected.scope, null) ?: return@collectLatest
                val epoch = selectionEpoch.get()
                val current = { !closed.get() && selectionEpoch.get() == epoch &&
                    preferences.operatorTypefaceSelection == selected && selected.matches(actor) && repository.isCurrent(actor) }
                if (!current()) return@collectLatest
                val config = repository.config(selected.scope, actor)
                if (!current()) return@collectLatest
                val row = (config as? ApiResult.Success)?.value?.operatorFonts?.firstOrNull {
                    it.valid() && it.family == selected.family && it.basename == selected.basename
                }
                if (row == null) { PreferredTypeface.clearLoadedOperatorForSelection(selected); return@collectLatest }
                OperatorTypefaceLoader(this@OperatorTypefaceRestorer.context, repository).select(row, actor, current)
              } finally { restoring.set(false) }
            }
        }
    }

    private fun resolve(selected: NativePreferences.OperatorTypefaceSelection): CollieRepository? {
        if (selected.serverId == null) { clearActive(); return null }
        val id = runCatching { ServerId.parse(selected.serverId) }.getOrNull() ?: return null
        val record = registry.find(id)
        if (record == null || record.credentialIncarnationId != selected.credentialIncarnation) { clearActive(); return null }
        active.get()?.let { existing ->
            if (existing.selection.serverId == selected.serverId &&
                existing.selection.credentialIncarnation == selected.credentialIncarnation && existing.selection.scope == selected.scope &&
                existing.lane.repository.readContext(selected.scope, null)?.let(selected::matches) == true) return existing.lane.repository
        }
        clearActive()
        val resolved = ServerDestinationResolver(registry, laneFactory).resolve(ServerNavigationEnvelope(id,
            NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, selected.scope), selected.credentialIncarnation).toBundle())
            as? ServerDestinationResolution.Resolved ?: return null
        if (!selected.matches(resolved.context) || closed.get()) { laneFactory.dispose(resolved.lane); return null }
        val observation = resolved.lane.repository.onReadContextRetired { signalRetirement() }
        val installed = Active(selected, resolved.lane, observation)
        active.getAndSet(installed)?.let(::dispose)
        if (closed.get()) { clearActive(); return null }
        return resolved.lane.repository
    }

    private fun dispose(value: Active) {
        value.retirement.close()
        laneFactory.dispose(value.lane) // Factory retains incomplete original cleanup for retry.
    }
    private fun clearActive() { active.getAndSet(null)?.let(::dispose) }

    @androidx.annotation.VisibleForTesting internal val restoringForTesting: Boolean get() = restoring.get()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener)
        fontObservation?.close(); fontObservation = null
        registryObservation?.close(); registryObservation = null
        scope.cancel()
        clearActive()
    }

    companion object {
        private val selectionEpoch = AtomicLong(0)
        fun supersede() { selectionEpoch.incrementAndGet() }
        fun selectionVersion(): Long = selectionEpoch.get()
        private val TYPEFACE_KEYS = setOf(NativePreferences.UI_TYPEFACE, NativePreferences.OPERATOR_TYPEFACE_FAMILY,
            NativePreferences.OPERATOR_TYPEFACE_BASENAME, NativePreferences.OPERATOR_TYPEFACE_OWNER,
            NativePreferences.OPERATOR_TYPEFACE_SERVER, NativePreferences.OPERATOR_TYPEFACE_INCARNATION,
            NativePreferences.OPERATOR_TYPEFACE_HOST, NativePreferences.OPERATOR_TYPEFACE_SESSION, NativePreferences.OPERATOR_TYPEFACE_VIEW_ALL)
    }
}
