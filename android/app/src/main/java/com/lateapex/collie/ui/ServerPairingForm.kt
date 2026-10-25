package com.lateapex.collie.ui

import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.os.Looper
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.R
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.DeviceLabel
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.network.OriginValidation
import com.lateapex.collie.network.OriginValidator
import java.util.UUID

/** Issued by the opening screen; it routes callbacks back to that exact presentation owner. */
data class PairingFormOpenerTicket(val value: String) {
    init { require(value.isNotBlank()) }
}

/** One frozen form attempt. It is transient UI correlation, never saved-state authority. */
data class PairingFormTicket(val formId: String, val revision: Long)

data class PairingFormActionStamp(
    val openerTicket: PairingFormOpenerTicket,
    val attemptTicket: PairingFormTicket?,
    val presentationEpoch: Long,
)

sealed interface PairingFormMode {
    data object Add : PairingFormMode

    /** The opening row's exact credential witness is retained and compared by the service. */
    data class Repair(val serverId: ServerId) : PairingFormMode
}

/** Actual limits must come from the accepted pairing service contract; the form does not guess. */
data class PairingFormLimits(
    val maxOriginCharacters: Int,
    val maxFriendlyNameCharacters: Int,
    val maxDeviceLabelCharacters: Int,
    val maxPairingCodeCharacters: Int,
) {
    init {
        require(maxOriginCharacters > 0)
        require(maxFriendlyNameCharacters in 1..SavedServer.MAX_FRIENDLY_NAME_LENGTH)
        require(maxDeviceLabelCharacters in 1..DeviceLabel.MAX_CHARS)
        require(maxPairingCodeCharacters > 0)
    }
}

/** One frozen submit event. `pairingCode` is transient and redacted from diagnostics. */
data class PairingCandidate(
    val ticket: PairingFormTicket,
    val mode: PairingFormMode,
    val normalizedOrigin: CollieOrigin,
    val friendlyName: String?,
    val deviceLabel: String,
    val pairingCode: String,
) {
    override fun toString(): String =
        "PairingCandidate(ticket=$ticket, mode=${mode.javaClass.simpleName}, fields=<redacted>)"
}

/** The controller publishes only states backed by the real registry/pairing service. */
sealed interface PairingFormState {
    data object Editing : PairingFormState
    data object Checking : PairingFormState
    data object Pairing : PairingFormState
    data object SavingOnThisPhone : PairingFormState
    data class Duplicate(val existingServerId: ServerId, val existingFriendlyName: String) : PairingFormState
    data class Saved(
        val serverId: ServerId,
        val friendlyName: String,
        val outcome: PairingFormSavedOutcome = PairingFormSavedOutcome.READY,
        val previousCleanupPending: Boolean = false,
    ) : PairingFormState
    data class RemotePairedLocalConflict(val existingServerId: ServerId? = null) : PairingFormState
    data object RemoteOutcomeUncertain : PairingFormState
    data object Refused : PairingFormState
    data class Failed(val kind: PairingFormFailure) : PairingFormState

    /** Remote pairing succeeded, but local commit failed. Recovery is supplied by the service. */
    data class RemotePairedLocalSaveFailed(val recovery: RecoveryOffer) : PairingFormState
}

enum class PairingFormSavedOutcome { READY, VERIFICATION_PENDING, NAVIGATION_SUPERSEDED, NAVIGATION_FAILED }

enum class PairingFormFailure { NETWORK, UNAVAILABLE, INVALID_RESPONSE, LOCAL_STORAGE }

data class RecoveryOffer(
    val actionId: String,
    @StringRes val buttonLabelRes: Int,
    @StringRes val explanationRes: Int,
) {
    init { require(actionId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) }
}

data class RepairDisplay(val friendlyName: String, val normalizedOrigin: CollieOrigin)

/**
 * Callback seam for a controller backed by the production candidate/bootstrap and registry services.
 * This view owns input, presentation lifetime, and stale-display admission only. The controller
 * must independently enforce its candidate generation and current registry witness.
 */
interface ServerPairingFormCallbacks {
    fun submit(stamp: PairingFormActionStamp, candidate: PairingCandidate)

    /** Best-effort cancellation request. A sent pairing request may still have reached the server. */
    fun cancel(stamp: PairingFormActionStamp)

    fun openExisting(stamp: PairingFormActionStamp, serverId: ServerId)
    fun requestRecovery(stamp: PairingFormActionStamp, actionId: String)
    fun close(stamp: PairingFormActionStamp)
}

/**
 * Native add-server / re-pair form. The host calls
 * [onHostStart] from onStart and [onHostStop] synchronously from onStop. A stopped instance is
 * permanently closed; create a fresh form for a later presentation.
 */
class ServerPairingForm(
    context: Context,
    private val openerTicket: PairingFormOpenerTicket,
    private val mode: PairingFormMode,
    private val callbacks: ServerPairingFormCallbacks,
    private val originValidator: OriginValidator,
    private val limits: PairingFormLimits,
    repairDisplay: RepairDisplay? = null,
    initialOrigin: String? = null,
    initialPairingCode: String? = null,
    private val onImportedOriginEdited: () -> Unit = {},
) : ScrollView(context) {
    private val formId = UUID.randomUUID().toString()
    private var revision = 0L
    private var presentationEpoch = 0L
    private var currentTicket: PairingFormTicket? = null
    private var currentAttemptStamp: PairingFormActionStamp? = null
    private var lastControllerSequence = -1L
    private var currentState: PairingFormState = PairingFormState.Editing
    private var renderingState = false
    private var acceptedInput = false
    private var settled = false
    private var recoveryRequested = false
    private var started = false
    private var closed = false
    private var repairDisplay: RepairDisplay? = repairDisplay
    /** An imported one-time code is bound to the exact reviewed Add URL until that URL is edited. */
    private var importedCodeOrigin: String? = initialOrigin
    private val textWatchers = mutableListOf<Pair<EditText, TextWatcher>>()

    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val name = field(R.string.server_pairing_friendly_name, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, limits.maxFriendlyNameCharacters).apply { tag = "server-name" }
    private val origin = field(R.string.server_pairing_url_hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, limits.maxOriginCharacters).apply { tag = "server-origin" }
    private val label = field(R.string.server_pairing_device_label, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, limits.maxDeviceLabelCharacters).apply { tag = "device-label" }
    private val code = field(
        R.string.server_pairing_code,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        limits.maxPairingCodeCharacters,
    ).apply {
        tag = "pairing-code"
        imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }
    private val status = TextView(context).apply { tag = "status" }
    private val primary = MaterialButton(context).apply { tag = "submit" }
    private val cancelButton = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { tag = "cancel" }
    private var existingButton: MaterialButton? = null
    private var recoveryButton: MaterialButton? = null
    private val nameValue: String
        get() = name.text?.toString().orEmpty()
    private val originValue: String
        get() = origin.text?.toString().orEmpty()
    private val labelValue: String
        get() = label.text?.toString().orEmpty()
    private val codeValue: String
        get() = code.text?.toString().orEmpty()

    init {
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        content.importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isSaveEnabled = false
        isFillViewport = true
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        val padding = dp(20)
        content.setPadding(padding, padding, padding, padding)
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val heading = TextView(context).apply {
            text = context.getString(if (mode is PairingFormMode.Add) R.string.server_pairing_add_title else R.string.server_pairing_repair_title)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            ViewCompat.setAccessibilityHeading(this, true)
        }
        content.addView(heading, matchWrap())
        content.addView(text(context.getString(R.string.server_pairing_explanation)), matchWrap())

        when (mode) {
            PairingFormMode.Add -> {
                content.addView(text(context.getString(R.string.server_pairing_friendly_name)), matchWrap())
                content.addView(name, matchWrap())
                content.addView(text(context.getString(R.string.server_pairing_url_hint)), matchWrap())
                content.addView(origin, matchWrap())
            }
            is PairingFormMode.Repair -> {
                val target = requireNotNull(this.repairDisplay) { "Repair display is required" }
                val validatedDisplayOrigin = originValidator.requireValid(target.normalizedOrigin.value)
                require(validatedDisplayOrigin == target.normalizedOrigin) { "Repair display origin must already be normalized" }
                content.addView(text(context.getString(R.string.server_pairing_repair_target, safeDisplay(target.friendlyName))), matchWrap())
                content.addView(text(safeDisplay(validatedDisplayOrigin.value, limits.maxOriginCharacters)), matchWrap())
            }
        }
        content.addView(text(context.getString(R.string.server_pairing_device_label)), matchWrap())
        content.addView(label, matchWrap())
        content.addView(text(context.getString(R.string.server_pairing_device_label_note)), matchWrap())
        content.addView(text(context.getString(R.string.server_pairing_code)), matchWrap())
        content.addView(code, matchWrap())
        content.addView(status.apply {
            isVisible = false
            setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE)
        }, matchWrap())
        primary.text = context.getString(R.string.server_pairing_submit)
        content.addView(primary, matchWrap())
        cancelButton.text = context.getString(R.string.server_pairing_cancel)
        content.addView(cancelButton, matchWrap())

        if (mode is PairingFormMode.Repair) {
            val target = requireNotNull(this.repairDisplay)
            origin.setText(target.normalizedOrigin.value)
        } else {
            require(this.repairDisplay == null)
            initialOrigin?.let(origin::setText)
        }
        initialPairingCode?.let(code::setText)
        listOfNotNull(name.takeIf { mode == PairingFormMode.Add }, origin.takeIf { mode == PairingFormMode.Add }, label, code)
            .forEach(::watch)
        bindPrimaryAction()
        bindCancelAction()
    }

    /** The host invokes this on the UI thread from Activity.onStart. */
    fun onHostStart() {
        checkMainThread()
        if (closed || started) return
        started = true
        presentationEpoch++
        bindPrimaryAction()
        bindCancelAction()
    }

    /**
     * Synchronously disarms all actions, closes this presentation permanently, scrubs private view
     * copies, and then requests best-effort service cancellation for the exact in-flight ticket.
     */
    fun onHostStop() {
        checkMainThread()
        dispose()
    }

    /** Controller updates are accepted only for this exact opener, attempt, and live view. */
    fun render(
        stamp: PairingFormActionStamp,
        controllerSequence: Long,
        state: PairingFormState,
    ): Boolean {
        checkMainThread()
        if (!started || closed || stamp.openerTicket != openerTicket || stamp != currentAttemptStamp ||
            stamp.attemptTicket != currentTicket || controllerSequence <= lastControllerSequence || settled) return false
        lastControllerSequence = controllerSequence
        currentState = state
        settled = state != PairingFormState.Checking && state !is PairingFormState.Pairing && state !is PairingFormState.SavingOnThisPhone
        if (state is PairingFormState.Refused || state is PairingFormState.Failed) acceptedInput = false
        presentationEpoch++
        renderingState = true
        try {
            when (state) {
                PairingFormState.Editing -> showMessage(null, busy = false)
                PairingFormState.Checking -> showMessage(context.getString(R.string.server_pairing_checking), busy = true)
                PairingFormState.Pairing -> showMessage(context.getString(R.string.server_pairing_progress), busy = true)
                PairingFormState.SavingOnThisPhone -> showMessage(context.getString(R.string.server_pairing_saving), busy = true)
                is PairingFormState.Duplicate -> {
                    setInputsEnabled(false)
                    showMessage(context.getString(R.string.server_pairing_duplicate, safeDisplay(state.existingFriendlyName, limits.maxFriendlyNameCharacters)), busy = false)
                    ensureExistingButton().apply {
                        text = context.getString(R.string.server_pairing_open_existing)
                        visibility = VISIBLE
                        bindExistingAction(requireNotNull(stamp.attemptTicket), presentationEpoch, state.existingServerId)
                    }
                    primary.isEnabled = false
                }
                is PairingFormState.Saved -> {
                    setInputsEnabled(false)
                    val friendly = safeDisplay(state.friendlyName, limits.maxFriendlyNameCharacters)
                    val message = when (state.outcome) {
                        PairingFormSavedOutcome.READY -> context.getString(R.string.server_pairing_saved, friendly)
                        PairingFormSavedOutcome.VERIFICATION_PENDING -> context.getString(R.string.server_pairing_saved_verification_pending, friendly)
                        PairingFormSavedOutcome.NAVIGATION_SUPERSEDED -> context.getString(R.string.server_pairing_saved_navigation_superseded, friendly)
                        PairingFormSavedOutcome.NAVIGATION_FAILED -> context.getString(R.string.server_pairing_saved_navigation_failed, friendly)
                    }
                    showMessage(if (state.previousCleanupPending)
                        message + "\n" + context.getString(R.string.ms030_repair_cleanup_qualifier)
                    else message, busy = false)
                    primary.isEnabled = false
                    cancelButton.text = context.getString(R.string.server_pairing_done)
                }
                is PairingFormState.RemotePairedLocalConflict -> {
                    setInputsEnabled(false)
                    showMessage(context.getString(R.string.server_pairing_remote_local_conflict), busy = false)
                    primary.isEnabled = false
                }
                PairingFormState.RemoteOutcomeUncertain -> {
                    setInputsEnabled(false)
                    showMessage(context.getString(R.string.server_pairing_prior_attempt_explanation), busy = false)
                    primary.isEnabled = false
                }
                PairingFormState.Refused -> {
                    setInputsEnabled(true)
                    showMessage(context.getString(R.string.server_pairing_refused), busy = false)
                }
                is PairingFormState.Failed -> {
                    setInputsEnabled(true)
                    val message = when (state.kind) {
                        PairingFormFailure.NETWORK -> R.string.server_pairing_failure_network
                        PairingFormFailure.UNAVAILABLE -> R.string.server_pairing_failure_unavailable
                        PairingFormFailure.INVALID_RESPONSE -> R.string.server_pairing_failure_response
                        PairingFormFailure.LOCAL_STORAGE -> R.string.server_pairing_failure_storage
                    }
                    showMessage(context.getString(message), busy = false)
                }
                is PairingFormState.RemotePairedLocalSaveFailed -> {
                    setInputsEnabled(false)
                    showMessage(context.getString(R.string.server_pairing_local_save_failed), busy = false)
                    val offer = state.recovery
                    ensureRecoveryButton().apply {
                        text = context.getString(offer.buttonLabelRes)
                        contentDescription = safeDisplay(context.getString(offer.buttonLabelRes)) + ". " +
                            safeDisplay(context.getString(offer.explanationRes))
                        visibility = VISIBLE
                        bindRecoveryAction(requireNotNull(stamp.attemptTicket), presentationEpoch, offer.actionId)
                    }
                    primary.isEnabled = false
                }
            }
        } finally {
            renderingState = false
        }
        bindPrimaryAction()
        bindCancelAction()
        return true
    }

    /** Permanent, idempotent teardown. An old Activity cannot restart this form or reuse its actions. */
    fun dispose() {
        checkMainThread()
        if (closed) return
        val old = currentAttemptStamp
        val requestCancellation = started && !settled && old != null
        closed = true
        started = false
        presentationEpoch++
        currentTicket = null
        currentAttemptStamp = null
        lastControllerSequence = -1L
        acceptedInput = false
        settled = true
        recoveryRequested = false
        bindPrimaryAction()
        bindCancelAction()
        scrubPrivateViews()
        if (requestCancellation) requestCancellationBestEffort(requireNotNull(old))
    }

    private fun submit(expectedTicket: PairingFormTicket?, expectedEpoch: Long) {
        checkMainThread()
        if (!actionAllowed(openerTicket, expectedTicket, expectedEpoch) || acceptedInput ||
            currentState is PairingFormState.Duplicate || currentState is PairingFormState.Saved ||
            currentState is PairingFormState.RemotePairedLocalSaveFailed ||
            currentState is PairingFormState.RemotePairedLocalConflict ||
            currentState is PairingFormState.RemoteOutcomeUncertain) return
        val rawUrl = when (mode) {
            PairingFormMode.Add -> originValue
            is PairingFormMode.Repair -> requireNotNull(repairDisplay).normalizedOrigin.value
        }
        val normalized = when (val result = originValidator.validate(rawUrl)) {
            is OriginValidation.Valid -> result.origin
            is OriginValidation.Invalid -> {
                showMessage(context.getString(R.string.server_pairing_invalid_url, context.getString(reasonString(result.reason))), busy = false)
                focusAddressOrCode()
                return
            }
        }
        if (normalized.value.length > limits.maxOriginCharacters) {
            showMessage(context.getString(R.string.server_pairing_invalid_url, context.getString(R.string.server_pairing_url_too_long)), busy = false)
            focusAddressOrCode()
            return
        }
        val friendlyName = if (mode == PairingFormMode.Add) nameValue.trim() else null
        if (friendlyName != null && (friendlyName.isEmpty() || friendlyName.length > limits.maxFriendlyNameCharacters)) {
            showMessage(context.getString(R.string.server_pairing_invalid_name, limits.maxFriendlyNameCharacters), busy = false)
            name.requestFocus()
            return
        }
        val deviceLabel = DeviceLabel.normalize(labelValue)
        if (deviceLabel.isEmpty() || deviceLabel.length > limits.maxDeviceLabelCharacters) {
            showMessage(context.getString(R.string.server_pairing_invalid_device_label, limits.maxDeviceLabelCharacters), busy = false)
            label.requestFocus()
            return
        }
        val pairCode = codeValue.trim()
        if (pairCode.isEmpty() || pairCode.length > limits.maxPairingCodeCharacters) {
            showMessage(context.getString(R.string.server_pairing_invalid_code, limits.maxPairingCodeCharacters), busy = false)
            code.requestFocus()
            return
        }
        val ticket = PairingFormTicket(formId, ++revision)
        currentTicket = ticket
        lastControllerSequence = -1L
        currentState = PairingFormState.Checking
        acceptedInput = true
        settled = false
        recoveryRequested = false
        presentationEpoch++
        currentAttemptStamp = PairingFormActionStamp(openerTicket, ticket, presentationEpoch)
        renderingState = true
        try { code.text?.clear() } finally { renderingState = false }
        showMessage(context.getString(R.string.server_pairing_checking), busy = true)
        bindPrimaryAction()
        bindCancelAction()
        callbacks.submit(
            requireNotNull(currentAttemptStamp),
            PairingCandidate(ticket, mode, normalized, friendlyName, deviceLabel, pairCode),
        )
    }

    private fun onInputChanged() {
        checkMainThread()
        if (!started || closed || renderingState) return
        // This check intentionally precedes the attempt-ticket guard: editing the URL before the
        // first submit must permanently discard an imported code too.
        if (mode == PairingFormMode.Add && importedCodeOrigin != null && originValue != importedCodeOrigin) {
            importedCodeOrigin = null
            renderingState = true
            try { code.text?.clear() } finally { renderingState = false }
            onImportedOriginEdited()
        }
        if (currentTicket == null) return
        val stale = currentAttemptStamp
        presentationEpoch++
        currentTicket = null
        currentAttemptStamp = null
        lastControllerSequence = -1L
        acceptedInput = false
        settled = false
        recoveryRequested = false
        currentState = PairingFormState.Editing
        setInputsEnabled(true)
        existingButton?.let { scrubView(it); content.removeView(it) }
        recoveryButton?.let { scrubView(it); content.removeView(it) }
        existingButton = null
        recoveryButton = null
        renderingState = true
        try {
            code.text?.clear()
            label.text?.clear()
        } finally {
            renderingState = false
        }
        showMessage(null, busy = false)
        bindPrimaryAction()
        bindCancelAction()
        if (stale != null) requestCancellationBestEffort(stale)
    }

    /**
     * Cancellation only asks the controller to enqueue invalidation; it cannot establish that a
     * remote request was not delivered. Teardown/editing is already complete before this call, so
     * an enqueue failure must not reopen the form, escape a TextWatcher, or prevent explicit close.
     * Deliberately do not retry or revoke: the remote outcome may be uncertain.
     */
    private fun requestCancellationBestEffort(stamp: PairingFormActionStamp) {
        try {
            callbacks.cancel(stamp)
        } catch (_: Exception) {
            // Kotlin callbacks may throw checked Java failures such as IOException too. Keep
            // teardown complete without swallowing fatal Errors or retrying an uncertain action.
            // The controller must surface any uncertainty through its own state.
        }
    }

    private fun cancelFlow(stamp: PairingFormActionStamp) {
        if (!actionAllowed(stamp.openerTicket, stamp.attemptTicket, stamp.presentationEpoch)) return
        dispose()
        callbacks.close(stamp)
    }

    private fun actionAllowed(
        opener: PairingFormOpenerTicket,
        attemptTicket: PairingFormTicket?,
        expectedEpoch: Long,
    ): Boolean = started && !closed && opener == openerTicket && presentationEpoch == expectedEpoch && currentTicket == attemptTicket

    private fun bindPrimaryAction() {
        val boundEpoch = presentationEpoch
        val boundTicket = currentTicket
        primary.setOnClickListener { submit(boundTicket, boundEpoch) }
        primary.isEnabled = started && !closed && !acceptedInput && currentState !is PairingFormState.Duplicate &&
            currentState !is PairingFormState.Saved && currentState !is PairingFormState.RemotePairedLocalSaveFailed &&
            currentState !is PairingFormState.RemotePairedLocalConflict && currentState != PairingFormState.RemoteOutcomeUncertain
    }

    private fun bindCancelAction() {
        val stamp = PairingFormActionStamp(openerTicket, currentTicket, presentationEpoch)
        cancelButton.text = context.getString(when {
            currentState is PairingFormState.Saved -> R.string.server_pairing_done
            currentTicket != null && !settled -> R.string.server_pairing_stop_waiting
            else -> R.string.server_pairing_cancel
        })
        if (currentState is PairingFormState.Saved) {
            cancelButton.setOnClickListener {
                if (!actionAllowed(stamp.openerTicket, stamp.attemptTicket, stamp.presentationEpoch)) return@setOnClickListener
                dispose()
                callbacks.close(stamp)
            }
        } else cancelButton.setOnClickListener { cancelFlow(stamp) }
        cancelButton.isEnabled = started && !closed
    }

    private fun bindExistingAction(ticket: PairingFormTicket, epoch: Long, serverId: ServerId) {
        val stamp = PairingFormActionStamp(openerTicket, ticket, epoch)
        existingButton?.setOnClickListener {
            if (actionAllowed(stamp.openerTicket, stamp.attemptTicket, stamp.presentationEpoch))
                callbacks.openExisting(stamp, serverId)
        }
    }

    private fun bindRecoveryAction(ticket: PairingFormTicket, epoch: Long, actionId: String) {
        val stamp = PairingFormActionStamp(openerTicket, ticket, epoch)
        recoveryRequested = false
        recoveryButton?.setOnClickListener {
            if (!actionAllowed(stamp.openerTicket, stamp.attemptTicket, stamp.presentationEpoch) || recoveryRequested) return@setOnClickListener
            val offered = (currentState as? PairingFormState.RemotePairedLocalSaveFailed)?.recovery
                ?: return@setOnClickListener
            if (!settled || offered.actionId != actionId) return@setOnClickListener
            // Only this explicit, still-offered local action reopens the original attempt's
            // result channel. Other terminal states remain settled; no PAIR is submitted.
            recoveryRequested = true
            settled = false
            currentState = PairingFormState.SavingOnThisPhone
            presentationEpoch++
            recoveryButton?.apply { isEnabled = false; visibility = GONE }
            setInputsEnabled(false)
            showMessage(context.getString(R.string.server_pairing_saving), busy = true)
            bindPrimaryAction()
            bindCancelAction()
            callbacks.requestRecovery(stamp, actionId)
        }
    }

    private fun watch(editText: EditText) {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = onInputChanged()
        }
        textWatchers += editText to watcher
        editText.addTextChangedListener(watcher)
    }

    private fun field(hintRes: Int, type: Int, maxChars: Int) = EditText(context).apply {
        hint = context.getString(hintRes)
        contentDescription = context.getString(hintRes)
        inputType = type
        isSingleLine = true
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        filters = arrayOf(InputFilter.LengthFilter(maxChars))
        setPadding(0, dp(12), 0, dp(12))
    }

    private fun focusAddressOrCode() {
        if (mode == PairingFormMode.Add) origin.requestFocus() else code.requestFocus()
    }

    private fun setInputsEnabled(enabled: Boolean) {
        listOf(name, origin, label, code).forEach { it.isEnabled = enabled }
    }

    private fun showMessage(message: String?, busy: Boolean) {
        if (closed) return
        status.text = message.orEmpty()
        status.isVisible = !message.isNullOrBlank()
        primary.isEnabled = started && !closed && !busy && !acceptedInput && currentState !is PairingFormState.Duplicate &&
            currentState !is PairingFormState.Saved && currentState !is PairingFormState.RemotePairedLocalSaveFailed &&
            currentState !is PairingFormState.RemotePairedLocalConflict && currentState != PairingFormState.RemoteOutcomeUncertain
    }

    private fun safeDisplay(raw: String, maxChars: Int = DISPLAY_TEXT_MAX_CHARS): String {
        val sanitized = raw.filter { char ->
            char >= ' ' && char != '\u007f' && char !in '\u0080'..'\u009f' && char !in BIDI_CONTROLS
        }.trim()
        val codePoints = sanitized.codePointCount(0, sanitized.length)
        val end = sanitized.offsetByCodePoints(0, minOf(maxChars, codePoints))
        return sanitized.substring(0, end)
    }

    private fun scrubPrivateViews() {
        textWatchers.forEach { (editText, watcher) -> editText.removeTextChangedListener(watcher) }
        textWatchers.clear()
        // Repair keeps its address field detached from the visible tree; scrub every retained field.
        listOf(name, origin, label, code).forEach(::scrubView)
        scrubView(status)
        scrubView(primary)
        scrubView(cancelButton)
        existingButton?.let(::scrubView)
        recoveryButton?.let(::scrubView)
        scrubView(content)
        existingButton = null
        recoveryButton = null
        repairDisplay = null
        currentState = PairingFormState.Editing
        listOf(name, origin, label, code).forEach { it.clearFocus(); it.isEnabled = false }
        hideKeyboard()
        content.removeAllViews()
        isEnabled = false
    }

    private fun scrubView(view: View) {
        view.setOnClickListener(null)
        view.setOnLongClickListener(null)
        view.setOnFocusChangeListener(null)
        view.setOnKeyListener(null)
        view.setOnTouchListener(null)
        ViewCompat.setAccessibilityDelegate(view, null)
        view.contentDescription = null
        view.isEnabled = false
        if (view is TextView) {
            view.text = ""
            view.hint = ""
            view.isSaveEnabled = false
            view.setOnEditorActionListener(null)
        }
        view.tag = null
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) scrubView(view.getChildAt(index))
            view.removeAllViews()
        }
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }

    private fun reasonString(reason: OriginValidation.Reason): Int = when (reason) {
        OriginValidation.Reason.EMPTY -> R.string.server_pairing_url_empty
        OriginValidation.Reason.NOT_HTTPS -> R.string.server_pairing_url_https
        OriginValidation.Reason.MISSING_HOST -> R.string.server_pairing_url_host
        OriginValidation.Reason.USER_INFO -> R.string.server_pairing_url_credentials
        OriginValidation.Reason.NON_ROOT_PATH -> R.string.server_pairing_url_mount
        OriginValidation.Reason.QUERY -> R.string.server_pairing_url_query
        OriginValidation.Reason.FRAGMENT -> R.string.server_pairing_url_fragment
        OriginValidation.Reason.MALFORMED -> R.string.server_pairing_url_malformed
    }

    private fun ensureExistingButton() = existingButton ?: MaterialButton(context).also {
        it.tag = "open-existing"
        existingButton = it
        content.addView(it, content.childCount - 2, matchWrap())
    }

    private fun ensureRecoveryButton() = recoveryButton ?: MaterialButton(context).also {
        it.tag = "recovery"
        recoveryButton = it
        content.addView(it, content.childCount - 2, matchWrap())
    }

    private fun text(value: String) = TextView(context).apply {
        text = value
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun matchWrap() = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun checkMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "ServerPairingForm must be accessed on the main thread" }
    }

    companion object {
        private const val DISPLAY_TEXT_MAX_CHARS = 240
        private val BIDI_CONTROLS = setOf('\u202a', '\u202b', '\u202c', '\u202d', '\u202e', '\u2066', '\u2067', '\u2068', '\u2069')
    }
}
