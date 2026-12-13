package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Local import preview. Only an explicit Continue produces a guarded native navigation handoff. */
class LinkImportActivity : AppCompatActivity() {
    private val app get() = application as CollieApplication
    private var owner: LinkImportOwner? = null
    private var prepared: LinkImportHandoff.Prepared? = null
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var continueButton: MaterialButton
    private var retirements = emptyList<AutoCloseable>()
    private var decodeJob: Job? = null
    private var generation = 0L
    private var qrRequestActive = false
    private var clearingInput = false
    private var confirmationTransferred = false
    private var restoredWithoutProcessWitness = false
    @androidx.annotation.VisibleForTesting internal var qrDecoderForTests: (suspend (android.net.Uri) -> String)? = null
    private val qrPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val admitted = qrRequestActive && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        qrRequestActive = false
        if (uri != null && admitted) {
            val ticket = ++generation
            status.setText(R.string.link_import_loading_qr)
            decodeJob?.cancel()
            decodeJob = lifecycleScope.launch {
                val raw = try {
                    val testDecoder = qrDecoderForTests
                    if (testDecoder != null) testDecoder(uri) else LinkImportQr.read(contentResolver, uri)
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                if (ticket == generation && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    if (raw == null) refuse() else review(raw)
                }
            }
        } else if (uri != null) expire()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Never allow incoming raw data/extras to enter view state or a recreation bundle.
        intent.data = null
        intent.clipData = null
        val incoming = LinkImportHandoff.consumePreview(intent, app, taskId)
        intent.replaceExtras(Bundle())
        restoredWithoutProcessWitness = savedInstanceState != null && incoming == null
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.prepareEdgeToEdgeContent()
        owner = incoming?.owner
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dp(16); setPadding(padding, padding, padding, padding)
        }
        root.addView(TextView(this).apply { setText(R.string.link_import_title); textSize = 22f })
        input = EditText(this).apply {
            id = R.id.link_import_input; isSaveEnabled = false
            setHint(R.string.link_import_input_hint); contentDescription = getString(R.string.link_import_input_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            filters = arrayOf(android.text.InputFilter.LengthFilter(LinkImportCoordinator.MAX_LINK_CHARS))
            minHeight = dp(48)
        }
        root.addView(input, row())
        status = TextView(this).apply { id = R.id.link_import_status; isSaveEnabled = false; accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE }
        root.addView(status, row())
        root.addView(button(R.string.link_import_paste_review, R.id.link_import_review) { review(input.text.toString()) }, row())
        root.addView(button(R.string.link_import_choose_qr, R.id.link_import_qr) {
            ++generation
            decodeJob?.cancel()
            releaseOwner()
            clearPreview()
            status.text = ""
            qrRequestActive = true
            qrPicker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
        }, row())
        continueButton = button(R.string.link_import_continue, R.id.link_import_continue, ::continueImport).apply { isEnabled = false }
        input.doAfterTextChanged {
            if (!clearingInput) {
                ++generation; decodeJob?.cancel(); prepared = null
                releaseOwner()
                continueButton.isEnabled = false; status.text = ""
            }
        }
        root.addView(continueButton, row())
        root.addView(button(R.string.link_import_cancel, android.R.id.button2) { clearPreview(); finish() }, row())
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        window.applySafeContentInsets(scroll)
        root.applyAppTypeface()
        if (savedInstanceState == null && incoming != null) {
            val original = incoming.owner ?: LinkImportOwner.captureFor(app, incoming.candidate, this)
            if (original == null) refuse()
            else {
                owner = original
                watchOwner(original)
                present(LinkImportHandoff.Prepared(incoming.candidate, original))
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (restoredWithoutProcessWitness) {
            restoredWithoutProcessWitness = false
            expire()
        } else owner?.let { if (!it.current(app, taskId)) expire() }
    }

    private fun review(raw: String) {
        releaseOwner()
        clearPreview()
        val candidate = LinkImportCoordinator.parseExternal(raw)
        if (candidate == null) { refuse(); return }
        val captured = LinkImportOwner.captureFor(app, candidate, this)
        if (captured == null) { refuse(); return }
        owner = captured
        watchOwner(captured)
        present(LinkImportHandoff.Prepared(candidate, captured))
    }

    private fun present(value: LinkImportHandoff.Prepared) {
        val original = value.owner
        if (original == null || !original.current(app, taskId)) { expire(); return }
        prepared = value
        status.text = when {
            original.isUnknownEndpoint && value.candidate is LinkImportCoordinator.Candidate.Navigation ->
                getString(R.string.link_import_unknown_navigation, value.candidate.origin.value)
            original.isUnknownEndpoint && value.candidate is LinkImportCoordinator.Candidate.Pairing ->
                getString(R.string.link_import_unknown_pairing, value.candidate.origin.value)
            !original.routableSavedOwner -> getString(
                R.string.link_import_unavailable_owner,
                original.displayName ?: getString(R.string.link_import_saved_server_fallback),
                value.candidate.origin.value,
            )
            else -> getString(when (value.candidate) {
                is LinkImportCoordinator.Candidate.Pairing -> R.string.link_import_ready_pairing
                is LinkImportCoordinator.Candidate.Navigation -> R.string.link_import_ready_navigation
            }, original.displayName?.let { "$it · ${value.candidate.origin.value}" } ?: value.candidate.origin.value)
        }
        continueButton.isEnabled = true
    }

    private fun continueImport() {
        val value = prepared ?: return
        val original = value.owner
        if (original == null || !original.current(app, taskId)) { expire(); return }
        // Pairing/save navigation must retain the exact state observed when the user confirms.
        // A later DashboardActivity or pairing Activity must never sample another task's selection.
        val navigationRevision = if (app.container.savedServerManagementEnabled) {
            runCatching { app.container.dashboardNavigation.capture() }
                .getOrNull()?.takeIf { it.initializationId != null && it.revision >= 1 }?.revision
        } else null
        if (app.container.savedServerManagementEnabled && navigationRevision == null) { expire(); return }
        confirmationTransferred = true
        val id = LinkImportHandoff.putConfirmed(
            LinkImportHandoff.Prepared(value.candidate, original, navigationRevision), taskId)
        clearPreview()
        try { startActivity(Intent(this, DashboardActivity::class.java).putExtra(LinkImportHandoff.EXTRA_ID, id)); finish() }
        catch (_: RuntimeException) { confirmationTransferred = false; LinkImportHandoff.remove(id); expire() }
    }

    private fun clearPreview() {
        prepared = null
        if (::input.isInitialized) {
            clearingInput = true
            try { input.text.clear() } finally { clearingInput = false }
        }
        if (::continueButton.isInitialized) continueButton.isEnabled = false
    }
    private fun refuse() { clearPreview(); status.setText(R.string.link_import_refused) }
    private fun watchOwner(value: LinkImportOwner) {
        retirements.forEach { runCatching { it.close() } }
        retirements = value.observeRetirement(app) {
            // The committed publisher may be retiring a stopped window. Acknowledge the
            // original copy's wipe before its retirement callback returns, and recheck the
            // owner on Main so a queued A cleanup cannot erase a newly reviewed B preview.
            withMainCustodyAck { if (owner === value) { qrRequestActive = false; expire() } }
        }
    }
    private fun releaseOwner() {
        owner?.release(); owner = null
        retirements.forEach { runCatching { it.close() } }
        retirements = emptyList()
    }
    private fun expire() { ++generation; decodeJob?.cancel(); clearPreview(); releaseOwner(); if (::status.isInitialized) status.setText(R.string.link_import_expired) }

    override fun onStop() {
        ++generation; decodeJob?.cancel(); clearPreview()
        if (!confirmationTransferred && !qrRequestActive) releaseOwner()
        super.onStop()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // A pasted link may contain a one-time pairing code. Its preview is process-only custody.
        outState.clear()
    }
    override fun onDestroy() {
        qrRequestActive = false; retirements.forEach { runCatching { it.close() } }; retirements = emptyList(); decodeJob?.cancel(); clearPreview()
        if (!confirmationTransferred) releaseOwner()
        super.onDestroy()
    }

    private fun button(text: Int, viewId: Int, action: () -> Unit) = MaterialButton(this).apply {
        id = viewId; setText(text); isAllCaps = false; minHeight = dp(48); setOnClickListener { action() }
    }
    private fun row() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object { fun intent(context: Context) = Intent(context, LinkImportActivity::class.java) }
}
