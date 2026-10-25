package com.lateapex.collie.ui

import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.withStarted
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.ScopedControlReceipt
import com.lateapex.collie.data.ScopedControlReceiptStore
import com.lateapex.collie.network.validFor
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.mutationOutcomeUnknown
import com.lateapex.collie.network.PaneMetadataRequest
import com.lateapex.collie.network.WorkspaceMetadataRequest
import kotlinx.coroutines.launch
import java.util.UUID

/** Bounded, per-device pane annotations. These values never assert lifecycle state. */
class AgentMetadataActivity : AppCompatActivity() {
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private val repository get() = destination.repository
    private var address: PaneAddress? = null
    private var workspaceId: String? = null
    private lateinit var scope: Scope
    private lateinit var status: TextView
    private lateinit var titleInput: EditText
    private lateinit var displayInput: EditText
    private lateinit var tokenNameInput: EditText
    private lateinit var tokenValueInput: EditText
    private lateinit var ttlInput: EditText
    private var currentAgent: String? = null
    private var requestContext: com.lateapex.collie.data.ScopedReadContext? = null
    private var reconciliationRequired = false
    private var pendingRequestId: String? = null
    private var retirement: AutoCloseable? = null
    private var presentationGeneration = 0L
    private var presentationActive = false
    private var freshReadReady = false
    private lateinit var actions: LinearLayout
    private lateinit var custody: ScopedControlReceiptCustody
    private val json get() = (application as CollieApplication).container.json

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!destination.available) { destination.showUnavailable(this); return }
        val addressed = destination.target
        if (addressed != null && addressed.kind !in setOf(NavigationTargetKind.AGENT, NavigationTargetKind.WORKSPACE_METADATA)) { destination.showUnavailable(this); return }
        window.prepareEdgeToEdgeContent()
        val pane = if (addressed != null) addressed.subjectId else intent.getStringExtra(PaneActivity.EXTRA_PANE_ID)?.takeIf(String::isNotBlank)
        workspaceId = if (addressed != null) addressed.workspaceId else intent.getStringExtra(EXTRA_WORKSPACE_ID)?.takeIf(String::isNotBlank)
        if ((pane == null) == (workspaceId == null)) { finish(); return }
        scope = addressed?.scope ?: Scope(
            intent.getStringExtra(PaneActivity.EXTRA_HOST)?.takeIf(String::isNotBlank),
            intent.getStringExtra(PaneActivity.EXTRA_SESSION)?.takeIf(String::isNotBlank),
        )
        address = pane?.let { PaneAddress(scope, it) }
        requestContext = repository.readContext(scope, pane ?: workspaceId)
        if (requestContext == null || !repository.isCurrent(requestContext!!)) { destination.showUnavailable(this); return }
        custody = ScopedControlReceiptCustody((application as CollieApplication).container.scopedControlReceiptStore,
            requestContext!!, if (pane == null) ScopedControlReceiptStore.WORKSPACE_METADATA else ScopedControlReceiptStore.PANE_METADATA,
            json, "metadata.receipt", savedInstanceState, STATE_RECONCILIATION_REQUIRED, STATE_PENDING_REQUEST_ID)
        if (custody.refusedRestoration) { destination.showUnavailable(this); return }
        syncPending()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(20)) }
        val scroll = ScrollView(this).apply { addView(column) }
        setContentView(scroll)
        window.applySafeContentInsets(scroll)
        column.addView(TextView(this).apply { text = destination.ownerDisplayName?.let { "${getString(if (pane == null) R.string.workspace_metadata_title else R.string.agent_metadata_title)} · $it" } ?: getString(if (pane == null) R.string.workspace_metadata_title else R.string.agent_metadata_title); textSize = 22f })
        column.addView(TextView(this).apply { text = getString(if (pane == null) R.string.workspace_metadata_explainer else R.string.agent_metadata_explainer); textSize = 15f })
        status = TextView(this)
        column.addView(status)
        titleInput = input(getString(R.string.agent_metadata_title_hint)).also(column::addView)
        displayInput = input(getString(R.string.agent_metadata_display_hint)).also(column::addView)
        if (pane == null) { titleInput.visibility = android.view.View.GONE; displayInput.visibility = android.view.View.GONE }
        tokenNameInput = input(getString(R.string.agent_metadata_token_name_hint)).also(column::addView)
        tokenValueInput = input(getString(R.string.agent_metadata_token_value_hint)).also(column::addView)
        ttlInput = input(getString(R.string.agent_metadata_ttl_hint), "86400").also(column::addView)
        actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(column::addView)
        retirement = repository.onReadContextRetired { event ->
            if (!event.retiresReadActor) return@onReadContextRetired
            withRetirementOnMain(event, { requestContext }) {
                invalidatePresentation()
                requestContext = null
                status.text = getString(R.string.agent_metadata_unavailable)
            }
        }
    }

    private fun syncPending() { reconciliationRequired = custody.blocked; pendingRequestId = custody.pending?.requestId }
    private fun presentationCurrent(generation: Long, captured: com.lateapex.collie.data.ScopedReadContext): Boolean =
        presentationActive && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && generation == presentationGeneration &&
            requestContext === captured && repository.isCurrent(captured)
    private fun launchPresentation(block: suspend (Long, com.lateapex.collie.data.ScopedReadContext) -> Unit): kotlinx.coroutines.Job {
        val generation = presentationGeneration
        val captured = requestContext
        return lifecycleScope.launch {
            lifecycle.withStarted { Unit }
            if (captured != null && presentationCurrent(generation, captured)) block(generation, captured)
        }
    }
    private fun buildActions() {
        wipePluginViews(actions)
        actions.addView(button(getString(R.string.agent_metadata_refresh)) { refresh() })
        actions.addView(button(getString(R.string.agent_metadata_save)) { write(clear = false) })
        actions.addView(button(getString(R.string.agent_metadata_clear)) { write(clear = true) })
    }
    private fun invalidatePresentation() {
        presentationActive = false; presentationGeneration++; freshReadReady = false; currentAgent = null
        if (::custody.isInitialized) { custody.markUnknown(); syncPending() }
        clearPrivateInputs()
        if (::actions.isInitialized) wipePluginViews(actions)
        if (::status.isInitialized) status.text = ""
    }

    private fun clearPrivateInputs() {
        if (::titleInput.isInitialized) {
            titleInput.text.clear(); displayInput.text.clear(); tokenNameInput.text.clear()
            tokenValueInput.text.clear(); ttlInput.text.clear()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::actions.isInitialized || requestContext?.let(repository::isCurrent) != true) return
        presentationActive = true; freshReadReady = false
        buildActions(); refresh()
    }
    override fun onDestroy() { retirement?.close(); retirement = null; invalidatePresentation(); super.onDestroy() }

    override fun onStop() {
        invalidatePresentation()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_RECONCILIATION_REQUIRED, reconciliationRequired)
        pendingRequestId?.let { outState.putString(STATE_PENDING_REQUEST_ID, it) }
        if (::custody.isInitialized) custody.save(outState)
        super.onSaveInstanceState(outState)
    }

    private fun refresh() = launchPresentation { presentation, captured ->
        status.text = getString(R.string.agent_metadata_loading)
        freshReadReady = false
        custody.reload(); syncPending()
        val pending = custody.pending
        val snapshot = repository.snapshot(scope, captured)
        if (!presentationCurrent(presentation, captured)) return@launchPresentation
        val target = address
        if (target != null) {
            val identity = repository.paneAgentIdentity(target, captured)
            if (!presentationCurrent(presentation, captured)) return@launchPresentation
            currentAgent = (identity as? ApiResult.Success)?.value?.takeIf { it.ok && it.paneId == target.paneId }?.agent
        }
        if (target != null && currentAgent == null && pending == null) {
            status.text = getString(R.string.agent_metadata_identity_unavailable)
            return@launchPresentation
        }
        val result = if (target != null) repository.paneMetadata(target, captured, pending?.requestId) else repository.workspaceMetadata(scope, workspaceId!!, captured, pending?.requestId)
        if (!presentationCurrent(presentation, captured)) return@launchPresentation
        when (result) {
            is ApiResult.Success -> {
                val operation = result.value.operation
                if (pending != null && operation != null && operation.validFor(pending.requestId) && operation.capability == "agentMetadata" &&
                    operation.state in setOf("succeeded", "refused")) custody.acknowledge(repository, pending)
                syncPending()
                freshReadReady = snapshot is ApiResult.Success && repository.writesAllowed(scope, captured.key.subjectIdentity) && (target == null || currentAgent != null)
                status.text = if (reconciliationRequired) getString(R.string.agent_metadata_unknown) else getString(R.string.agent_metadata_loaded, result.value.contributions.size)
            }
            is ApiResult.Failure -> status.text = problem(result.error)
            is ApiResult.NotModified -> status.text = getString(R.string.agent_metadata_unavailable)
        }
    }

    private fun write(clear: Boolean) = launchPresentation { presentation, captured ->
        custody.reload(); syncPending()
        if (reconciliationRequired) { status.text = getString(R.string.agent_metadata_unknown); return@launchPresentation }
        if (!freshReadReady || !repository.writesAllowed(scope, captured.key.subjectIdentity)) { status.text = getString(R.string.agent_metadata_identity_unavailable); return@launchPresentation }
        val target = address
        val owner = currentAgent
        if (target != null && owner == null) { status.text = getString(R.string.agent_metadata_identity_unavailable); return@launchPresentation }
        val title = titleInput.text.toString().trim().takeIf(String::isNotEmpty)
        val display = displayInput.text.toString().trim().takeIf(String::isNotEmpty)
        val tokenKey = tokenNameInput.text.toString().trim()
        val tokenValue = tokenValueInput.text.toString().takeIf { tokenKey.isNotEmpty() }
        val ttlSeconds = ttlInput.text.toString().toLongOrNull()
        if ((!clear && (ttlSeconds == null || ttlSeconds !in 1L..86400L)) ||
            tokenKey.isNotEmpty() && !tokenKey.matches(Regex("[A-Za-z0-9_-]{1,32}")) ||
            (tokenValue?.length ?: 0) > 80 || listOf(title, display).any { it != null && it.length > 80 }) {
            status.text = getString(R.string.agent_metadata_invalid)
            return@launchPresentation
        }
        status.text = getString(R.string.agent_metadata_sending)
        val requestId = UUID.randomUUID().toString().replace('-', '_')
        val paneBody = if (target != null) PaneMetadataRequest(
                requestId = requestId, agent = owner!!, ttlMs = if (clear) 1 else ttlSeconds!! * 1000,
                tokens = if (clear) tokenKey.takeIf(String::isNotBlank)?.let { mapOf(it to null) } ?: emptyMap() else tokenKey.takeIf(String::isNotBlank)?.let { mapOf(it to tokenValue) } ?: emptyMap(),
                title = if (clear) null else title, displayAgent = if (clear) null else display,
                clearTitle = clear, clearDisplayAgent = clear, clearStateLabels = clear,
            ) else null
        val workspaceBody = if (target == null) WorkspaceMetadataRequest(
                requestId = requestId, ttlMs = if (clear) 1 else ttlSeconds!! * 1000,
                tokens = if (clear) tokenKey.takeIf(String::isNotBlank)?.let { mapOf(it to null) } ?: emptyMap() else tokenKey.takeIf(String::isNotBlank)?.let { mapOf(it to tokenValue) } ?: emptyMap(),
            ) else null
        val wire = if (paneBody != null) json.encodeToString(PaneMetadataRequest.serializer(), paneBody)
            else json.encodeToString(WorkspaceMetadataRequest.serializer(), requireNotNull(workspaceBody))
        var reserved: ScopedControlReceipt? = null
        val beforeDispatch = {
            if (!presentationCurrent(presentation, captured) || !repository.writesAllowed(scope, captured.key.subjectIdentity)) false
            else { reserved = custody.reserve(repository, requestId, wire.encodeToByteArray()); syncPending(); reserved != null }
        }
        val result = custody.dispatch {
            if (target != null) repository.writePaneMetadata(target, requireNotNull(paneBody), captured, beforeDispatch = beforeDispatch)
            else repository.writeWorkspaceMetadata(scope, workspaceId!!, requireNotNull(workspaceBody), captured, beforeDispatch = beforeDispatch)
        }
        if (!presentationCurrent(presentation, captured)) return@launchPresentation
        val original = reserved ?: run {
            syncPending()
            status.text = if (result is ApiResult.Failure) problem(result.error) else getString(R.string.agent_metadata_unavailable)
            return@launchPresentation
        }
        when (result) {
            is ApiResult.Success -> if (result.value.ok && result.value.requestId == requestId && result.value.receipt &&
                result.value.source?.startsWith("collie.native.") == true && custody.acknowledge(repository, original)) {
                syncPending()
                status.text = getString(R.string.agent_metadata_saved); titleInput.text.clear(); displayInput.text.clear(); tokenValueInput.text.clear()
            } else {
                custody.markUnknown(); syncPending()
                status.text = getString(R.string.agent_metadata_unknown)
                refresh()
            }
            is ApiResult.Failure -> if (!result.error.definiteScopedControlRefusal()) {
                custody.markUnknown(); syncPending()
                status.text = getString(R.string.agent_metadata_unknown)
            } else { custody.acknowledge(repository, original); syncPending(); status.text = problem(result.error) }
            is ApiResult.NotModified -> {
                custody.markUnknown(); syncPending()
                status.text = getString(R.string.agent_metadata_unknown)
            }
        }
    }

    private fun problem(error: com.lateapex.collie.network.ApiFailure): String = when (error) {
        is com.lateapex.collie.network.ApiFailure.Http -> when (error.code) {
            "capability.unsupported", "metadata.token_occupant_guard_unavailable" -> getString(R.string.agent_metadata_unsupported)
            "metadata.agent_mismatch", "metadata.target_changed", "metadata.target_gone" -> getString(R.string.agent_metadata_wrong_pane)
            else -> getString(R.string.agent_metadata_refused, error.code ?: error.status.toString())
        }
        else -> getString(R.string.agent_metadata_unavailable)
    }

    private fun input(hintText: String, value: String = ""): EditText = EditText(this).apply { hint = hintText; setText(value); maxLines = 1; isSaveEnabled = false; importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO }
    private fun button(label: String, action: () -> Unit): Button = Button(this).apply {
        val generation = presentationGeneration
        val captured = requestContext
        text = label; setOnClickListener { if (captured != null && presentationCurrent(generation, captured)) action() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val STATE_RECONCILIATION_REQUIRED = "metadata_reconciliation_required"
        private const val STATE_PENDING_REQUEST_ID = "metadata_pending_request_id"
        const val EXTRA_WORKSPACE_ID = "workspace_id"
        fun intent(context: Context, address: PaneAddress): Intent = Intent(context, AgentMetadataActivity::class.java).apply {
            putExtra(PaneActivity.EXTRA_PANE_ID, address.paneId)
            putExtra(PaneActivity.EXTRA_HOST, address.scope.host)
            putExtra(PaneActivity.EXTRA_SESSION, address.scope.session)
        }
        fun intentForWorkspace(context: Context, workspaceId: String, scope: Scope): Intent = Intent(context, AgentMetadataActivity::class.java).apply {
            putExtra(EXTRA_WORKSPACE_ID, workspaceId)
            putExtra(PaneActivity.EXTRA_HOST, scope.host)
            putExtra(PaneActivity.EXTRA_SESSION, scope.session)
        }
    }
}
