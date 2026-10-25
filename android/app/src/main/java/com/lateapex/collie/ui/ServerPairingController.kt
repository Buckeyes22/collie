package com.lateapex.collie.ui

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.lateapex.collie.R
import com.lateapex.collie.data.IsolatedServerPairingService
import com.lateapex.collie.data.PairingNetworkResult
import com.lateapex.collie.data.PairingAttemptMarker
import com.lateapex.collie.data.PairingPrepareResult
import com.lateapex.collie.data.PairingSaveResult
import com.lateapex.collie.data.PairingServiceFailure
import com.lateapex.collie.data.PreparedServerPairing
import com.lateapex.collie.data.RepairPairingSnapshot
import com.lateapex.collie.data.PairingSelectionCompletion
import com.lateapex.collie.data.PairingVerificationResult
import com.lateapex.collie.data.ServerPairingInput
import com.lateapex.collie.data.ServerPairingMode
import com.lateapex.collie.domain.ServerId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Owns one form's async work and fences every result to its original presentation. */
class ServerPairingController(
    private val service: IsolatedServerPairingService,
    private val scope: CoroutineScope,
    lifecycle: Lifecycle,
    private val originalNavigationRevision: Long,
    private val mode: PairingFormMode,
    private val repairSnapshot: RepairPairingSnapshot?,
    private val isReady: () -> Boolean,
    /** Original external-import owner gate; required through dispatch and local commit. */
    private val isOriginalAdmissionOpen: () -> Boolean = { true },
    private val renderState: (PairingFormActionStamp, Long, PairingFormState) -> Unit,
    private val onUncertain: (PairingAttemptMarker) -> Unit,
    private val onOpenExisting: (PairingFormActionStamp, ServerId) -> Unit,
    private val onSaved: (PairingSaveResult.Saved) -> Unit,
    private val onClose: (PairingFormActionStamp) -> Unit,
    private val onCommitStarted: (PairingFormActionStamp) -> Unit = {},
    private val onCommitReturned: (PairingFormActionStamp, PairingSaveResult) -> Unit = { _, _ -> },
    /** Exact own committed credential, independently fenced from pre-save request admission. */
    private val isSavedAdmissionOpen: (PairingFormActionStamp, PairingSaveResult.Saved) -> Boolean = { _, _ -> true },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ServerPairingFormCallbacks, DefaultLifecycleObserver, AutoCloseable {
    private val started = AtomicBoolean(false)
    private val activeStamp = AtomicReference<PairingFormActionStamp?>(null)
    private val sequence = AtomicLong(0)
    private val operation = AtomicReference<PreparedServerPairing?>(null)
    private val recoveryPending = AtomicBoolean(false)
    private val job = AtomicReference<Job?>(null)
    private val closed = AtomicBoolean(false)
    private val lifecycleRegistration = lifecycle.also { it.addObserver(this) }

    override fun onStart(owner: LifecycleOwner) {
        if (!closed.get()) started.set(true)
    }

    override fun onStop(owner: LifecycleOwner) {
        invalidateCurrent()
        started.set(false)
    }

    override fun submit(stamp: PairingFormActionStamp, candidate: PairingCandidate) {
        if (!isReady() || closed.get() || !started.get()) return
        invalidateCurrent()
        recoveryPending.set(false)
        activeStamp.set(stamp)
        sequence.set(0)
        val serverMode = when (val formMode = candidate.mode) {
            PairingFormMode.Add -> ServerPairingMode.Add(ServerId.random(), requireNotNull(candidate.friendlyName))
            is PairingFormMode.Repair -> ServerPairingMode.Repair(formMode.serverId)
        }
        val input = ServerPairingInput(
            mode = serverMode,
            rawOrigin = candidate.normalizedOrigin.value,
            deviceLabel = candidate.deviceLabel,
            pairingCode = candidate.pairingCode,
        )
        val attemptJob = scope.launch {
            try {
                val preparedResult = withContext(ioDispatcher) {
                    service.prepare(
                        input = input,
                        isAdmitted = { admitted(stamp) },
                        originalNavigationRevision = originalNavigationRevision,
                        repairSnapshot = repairSnapshot,
                    )
                }
                if (!admitted(stamp)) {
                    // prepare() may have durably opened a READY marker before this coroutine resumed.
                    // READY work has not crossed dispatch and can be closed without uncertainty.
                    (preparedResult as? PairingPrepareResult.Ready)?.let { service.cancel(it.prepared) }
                    return@launch
                }
                when (preparedResult) {
                    is PairingPrepareResult.Duplicate -> {
                        publish(stamp, PairingFormState.Duplicate(preparedResult.serverId, preparedResult.friendlyName))
                        return@launch
                    }
                    is PairingPrepareResult.Refused -> {
                        publish(stamp, PairingFormState.Failed(preparedResult.failure.toFormFailure()))
                        return@launch
                    }
                    is PairingPrepareResult.Uncertain -> {
                        if (admitted(stamp)) {
                            invalidateCurrent()
                            onUncertain(preparedResult.marker)
                        }
                        return@launch
                    }
                    PairingPrepareResult.Stale -> {
                        if (admitted(stamp)) publish(stamp, PairingFormState.Failed(PairingFormFailure.UNAVAILABLE))
                        return@launch
                    }
                    is PairingPrepareResult.Ready -> operation.set(preparedResult.prepared)
                }
                val prepared = operation.get() ?: return@launch
                publish(stamp, PairingFormState.Pairing)
                val network = withContext(ioDispatcher) { service.pair(prepared, input) { admitted(stamp) } }
                if (!admitted(stamp)) return@launch
                when (network) {
                    PairingNetworkResult.Paired -> {
                        publish(stamp, PairingFormState.SavingOnThisPhone)
                        onCommitStarted(stamp)
                        val saved = try {
                            service.commit(prepared) { admitted(stamp) }
                        } catch (failure: Throwable) {
                            onCommitReturned(stamp, PairingSaveResult.Stale)
                            throw failure
                        }
                        onCommitReturned(stamp, saved)
                        handleSave(stamp, prepared, saved)
                    }
                    PairingNetworkResult.Refused -> publish(stamp, PairingFormState.Refused)
                    PairingNetworkResult.Stale -> {
                        if (admitted(stamp)) publish(stamp, PairingFormState.Failed(PairingFormFailure.UNAVAILABLE))
                    }
                    is PairingNetworkResult.Failed -> publish(stamp, PairingFormState.Failed(network.failure.toFormFailure()))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (admitted(stamp)) publish(stamp, PairingFormState.Failed(PairingFormFailure.UNAVAILABLE))
            } finally {
                if (activeStamp.get() == stamp && !recoveryPending.get()) operation.set(null)
            }
        }
        job.set(attemptJob)
    }

    /** URL editing retires the imported candidate before any manual replacement can dispatch. */
    fun invalidateCandidate() { invalidateCurrent() }

    override fun cancel(stamp: PairingFormActionStamp) {
        if (activeStamp.get()?.matchesAttempt(stamp) != true) return
        invalidateCurrent()
    }

    override fun openExisting(stamp: PairingFormActionStamp, serverId: ServerId) {
        if (isCurrent(stamp)) onOpenExisting(stamp, serverId)
    }

    override fun requestRecovery(stamp: PairingFormActionStamp, actionId: String) {
        // The button carries its current display epoch. It is an action on the original
        // frozen request, not a replacement request/publication stamp.
        val requestStamp = activeStamp.get()?.takeIf { it.matchesAttempt(stamp) } ?: return
        val prepared = operation.get() ?: return
        val next = sequence.incrementAndGet()
        val recoveryJob = scope.launch {
            if (!admitted(requestStamp)) return@launch
            try {
                onCommitStarted(requestStamp)
                val result = service.recover(prepared, actionId) { admitted(requestStamp) }
                onCommitReturned(requestStamp, result)
                handleSave(requestStamp, prepared, result, next)
            } catch (cancelled: CancellationException) {
                onCommitReturned(requestStamp, PairingSaveResult.Stale)
                throw cancelled
            } catch (_: Exception) {
                onCommitReturned(requestStamp, PairingSaveResult.Stale)
                operation.getAndSet(null)?.let(service::cancel)
                recoveryPending.set(false)
                if (admitted(requestStamp)) publish(requestStamp, PairingFormState.RemotePairedLocalConflict(), next)
            }
        }
        job.set(recoveryJob)
    }

    override fun close(stamp: PairingFormActionStamp) {
        if (activeStamp.get() == null || activeStamp.get()?.matchesAttempt(stamp) == true) {
            invalidateCurrent()
            onClose(stamp)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        invalidateCurrent()
        lifecycleRegistration.removeObserver(this)
    }

    private suspend fun handleSave(
        stamp: PairingFormActionStamp,
        prepared: PreparedServerPairing,
        result: PairingSaveResult,
        explicitSequence: Long? = null,
    ) {
        when (result) {
            is PairingSaveResult.Saved -> {
                operation.compareAndSet(prepared, null)
                recoveryPending.set(false)
                if (!presentationAdmitted(stamp) || !isSavedAdmissionOpen(stamp, result)) return
                val verification = withContext(ioDispatcher) { service.verify(result) }
                // The operation's own committed Add/Repair necessarily changes its opener
                // witness. After that exact write, publication is governed by the original live
                // presentation plus service verification, never by admitting another attempt.
                if (!presentationAdmitted(stamp) || !isSavedAdmissionOpen(stamp, result)) return
                if (verification == PairingVerificationResult.SUPERSEDED) {
                    publishPresentation(stamp, PairingFormState.Failed(PairingFormFailure.UNAVAILABLE), explicitSequence)
                    return
                }
                val outcome = when {
                    verification != PairingVerificationResult.VERIFIED -> PairingFormSavedOutcome.VERIFICATION_PENDING
                    result.selectionCompletion == PairingSelectionCompletion.SUPERSEDED -> PairingFormSavedOutcome.NAVIGATION_SUPERSEDED
                    result.selectionCompletion == PairingSelectionCompletion.STORAGE_FAILED -> PairingFormSavedOutcome.NAVIGATION_FAILED
                    else -> PairingFormSavedOutcome.READY
                }
                publishPresentation(stamp, PairingFormState.Saved(result.serverId, result.friendlyName, outcome,
                    previousCleanupPending = result.retirement?.complete == false), explicitSequence)
                onSaved(result)
            }
            is PairingSaveResult.LocalSaveFailed -> {
                recoveryPending.set(true)
                publish(stamp, PairingFormState.RemotePairedLocalSaveFailed(
                    RecoveryOffer(result.recovery.actionId, R.string.server_pairing_recovery_continue,
                        R.string.server_pairing_recovery_explanation),
                ), explicitSequence)
            }
            is PairingSaveResult.Conflict -> {
                recoveryPending.set(false)
                operation.compareAndSet(prepared, null)
                publish(stamp, PairingFormState.RemotePairedLocalConflict(result.existingServerId), explicitSequence)
            }
            is PairingSaveResult.Uncertain -> {
                recoveryPending.set(false)
                operation.compareAndSet(prepared, null)
                publish(stamp, PairingFormState.RemoteOutcomeUncertain, explicitSequence)
            }
            PairingSaveResult.Stale -> {
                recoveryPending.set(false)
                operation.compareAndSet(prepared, null)
            }
        }
    }

    private fun publish(stamp: PairingFormActionStamp, state: PairingFormState, value: Long? = null) {
        if (!admitted(stamp)) return
        val next = value ?: sequence.incrementAndGet()
        renderState(stamp, next, state)
    }

    private fun publishPresentation(stamp: PairingFormActionStamp, state: PairingFormState, value: Long? = null) {
        if (!presentationAdmitted(stamp)) return
        val next = value ?: sequence.incrementAndGet()
        renderState(stamp, next, state)
    }

    private fun admitted(stamp: PairingFormActionStamp): Boolean =
        presentationAdmitted(stamp) && isOriginalAdmissionOpen()

    private fun presentationAdmitted(stamp: PairingFormActionStamp): Boolean =
        isReady() && started.get() && !closed.get() && isCurrent(stamp)

    private fun isCurrent(stamp: PairingFormActionStamp): Boolean = activeStamp.get()?.matchesAttempt(stamp) == true

    private fun invalidateCurrent() {
        val old = activeStamp.getAndSet(null)
        job.getAndSet(null)?.cancel()
        recoveryPending.set(false)
        operation.getAndSet(null)?.let(service::cancel)
        // A preparation still in flight sees the cleared stamp through its admission predicate.
        if (old == null) return
    }

    private fun PairingFormActionStamp.matchesAttempt(other: PairingFormActionStamp): Boolean =
        openerTicket == other.openerTicket && attemptTicket != null && attemptTicket == other.attemptTicket

    private fun PairingServiceFailure.toFormFailure(): PairingFormFailure = when (this) {
        PairingServiceFailure.NETWORK -> PairingFormFailure.NETWORK
        PairingServiceFailure.UNAVAILABLE -> PairingFormFailure.UNAVAILABLE
        PairingServiceFailure.INVALID_RESPONSE -> PairingFormFailure.INVALID_RESPONSE
        PairingServiceFailure.LOCAL_STORAGE -> PairingFormFailure.LOCAL_STORAGE
    }
}
