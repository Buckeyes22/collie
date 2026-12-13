package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.whenStarted
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.R
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.HostPluginConfigApplyRequest
import com.lateapex.collie.network.HostPluginConfigFileRequest
import com.lateapex.collie.network.HostPluginConfigPrepareRequest
import com.lateapex.collie.network.mutationOutcomeUnknown
import java.util.UUID
import kotlinx.coroutines.launch

/** Bounded JSON editor. Directory creation and edits each require a fresh disclosed plan. */
class PluginConfigActivity : AppCompatActivity() {
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private val repository get() = destination.repository
    private lateinit var content: LinearLayout
    private lateinit var scope: Scope
    private lateinit var presentation: PluginUiPresentation
    private lateinit var session: PluginActivitySession
    private lateinit var pluginId: String
    private var busy = false
    private var writeAuthorityAvailable = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!destination.available) { destination.showUnavailable(this); return }
        window.prepareEdgeToEdgeContent()
        pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
        val addressed = destination.target
        scope = when {
            addressed == null -> Scope(host = intent.getStringExtra(EXTRA_HOST))
            addressed.kind == NavigationTargetKind.PLUGIN_CONFIG -> Scope(host = addressed.scope.host)
            else -> { destination.showUnavailable(this); return }
        }
        if (pluginId.isBlank() || (addressed != null && (addressed.subjectId != pluginId || addressed.resourceId != pluginId)) ||
            (addressed != null && intent.getStringExtra(EXTRA_HOST)?.takeIf(String::isNotBlank)?.let { it != scope.host } == true)) {
            destination.showUnavailable(this); return
        }
        val route = pluginReceiptRoute(destination, repository, scope)
        if (destination.serverId != null && route == null) { destination.showUnavailable(this); return }
        session = restorePluginActivitySession(lastCustomNonConfigurationInstance, savedInstanceState, repository, scope, PluginReceiptStore(applicationContext), route)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.TOP; setPadding(dp(20), dp(12), dp(20), dp(24)) }
        root.addView(MaterialButton(this).apply { setText(R.string.plugin_back); setOnClickListener { finish() } })
        root.addView(TextView(this).apply { text = listOfNotNull(destination.ownerDisplayName, getString(R.string.plugin_config_title, pluginId)).joinToString(" · "); textSize = 20f; setPadding(0, dp(12), 0, dp(12)) })
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        presentation = PluginUiPresentation(this, repository, session.actor ?: session.receiptContext(repository)) {
            busy = false; writeAuthorityAvailable = false; wipePluginViews(content)
        }
        setContentView(root); root.applyAppTypeface(); window.applySafeContentInsets(root)
    }

    override fun onRetainCustomNonConfigurationInstance(): Any? = if (::session.isInitialized) session else null
    override fun onSaveInstanceState(outState: Bundle) { if (::session.isInitialized) session.save(outState); super.onSaveInstanceState(outState) }
    override fun onResume() { super.onResume(); if (::session.isInitialized) loadFiles() }

    private fun loadFiles() {
        if (busy) return
        if (!isCurrent()) { stale(); return }
        writeAuthorityAvailable = false
        busy = true; wipePluginViews(content); message(getString(R.string.plugin_config_reading))
        launchPresentation { generation ->
            val actor = session.actor ?: return@launchPresentation stale()
            val result = repository.hostPluginConfigFiles(pluginId, scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) return@launchPresentation stale()
            // A missing config directory is an expected read failure. It invalidates any
            // earlier write grant, so verify this same actor after reading the listing.
            val authority = repository.snapshot(scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { busy = false; stale(); return@launchPresentation }
            writeAuthorityAvailable = authority is ApiResult.Success && repository.writesAllowed(scope, null)
            wipePluginViews(content)
            when (result) {
                is ApiResult.Success -> {
                    message(getString(R.string.plugin_config_files_description))
                    result.value.files.forEach { file -> button("${file.id} · ${file.bytes} bytes") { editFile(file.id) } }
                    if (result.value.files.isEmpty()) message(getString(R.string.plugin_config_files_empty))
                }
                is ApiResult.Failure -> {
                    message(result.error.pluginMessage ?: "Plugin config is not available.")
                    if (result.error.pluginCode == "plugin_config_prepare_required" || result.error.pluginCode == "host.capability_unsupported") {
                        button(getString(R.string.plugin_config_prepare_dirs)) { planPreparation() }.isEnabled = canWrite(actor)
                    }
                }
                is ApiResult.NotModified -> message(getString(R.string.plugin_config_listing_unchanged))
            }
            renderPendingReceipts()
            busy = false
        }
    }

    private fun planPreparation() {
        if (busy || !canWrite()) { stale(); return }
        val actor = session.actor ?: return stale()
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { busy = false; stale(); return@launchPresentation }
            val result = repository.planHostPluginConfigPrepare(pluginId, scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent() || !canWrite(actor)) { busy = false; return@launchPresentation stale() }
            when (result) {
                is ApiResult.Success -> {
                    val plan = result.value.plan
                    val reviewEpoch = presentation.generation
                    AlertDialog.Builder(this@PluginConfigActivity).setTitle(R.string.plugin_config_prepare_title)
                        .setMessage(listOfNotNull(destination.ownerDisplayName, plan.effect).joinToString("\n")).setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.plugin_prepare) { _, _ ->
                            if (!presentation.current(reviewEpoch)) return@setPositiveButton
                            if (canWrite(actor)) confirmPreparation(plan.token, actor) else stale()
                        }.showOwned()
                }
                is ApiResult.Failure -> message(result.error.pluginMessage ?: getString(R.string.plugin_config_plan_failed))
                is ApiResult.NotModified -> message(getString(R.string.plugin_config_prepare_unchanged))
            }
            busy = false
        }
    }

    private fun confirmPreparation(token: String, actor: ScopedReadContext) {
        if (!canWrite(actor)) { stale(); return }
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { busy = false; stale(); return@launchPresentation }
            val requestId = "config-prepare-${UUID.randomUUID()}"
            if (!session.track(requestId, PluginReceiptKind.CONTROL_OPERATION)) {
                busy = false
                message(getString(R.string.plugin_receipt_retain_failed, getString(R.string.plugin_preparation)))
                return@launchPresentation
            }
            if (!canWrite(actor)) { session.reconcile(requestId); busy = false; stale(); return@launchPresentation }
            val result = repository.applyHostPluginConfigPrepare(pluginId, HostPluginConfigPrepareRequest(requestId, token), scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { busy = false; return@launchPresentation stale() }
            when (result) {
                is ApiResult.Success -> {
                    val op = result.value.operation
                    if (op.state == "succeeded") { session.reconcile(requestId); busy = false; loadFiles() }
                    else offerReceipt(requestId, getString(R.string.plugin_operation_state, getString(R.string.plugin_preparation), op.state, op.code?.let { getString(R.string.plugin_code_suffix, it) }.orEmpty()))
                }
                is ApiResult.Failure -> if (result.error.mutationOutcomeUnknown()) offerReceipt(requestId, getString(R.string.plugin_preparation_uncertain)) else {
                    session.reconcile(requestId)
                    message(result.error.pluginMessage ?: getString(R.string.plugin_preparation_failed))
                }
                is ApiResult.NotModified -> offerReceipt(requestId, getString(R.string.plugin_preparation_not_returned))
            }
            busy = false
        }
    }

    private fun editFile(fileId: String) {
        if (busy || !isCurrent()) { stale(); return }
        val actor = session.actor ?: return stale()
        busy = true
        launchPresentation { generation ->
            val result = repository.hostPluginConfig(pluginId, fileId, scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { busy = false; return@launchPresentation stale() }
            when (result) {
                is ApiResult.Success -> showEditor(fileId, result.value.file.content, actor)
                is ApiResult.Failure -> message(result.error.pluginMessage ?: getString(R.string.plugin_config_file_read_failed))
                is ApiResult.NotModified -> message(getString(R.string.plugin_config_file_unchanged))
            }
            busy = false
        }
    }

    private fun showEditor(fileId: String, original: String, actor: ScopedReadContext) {
        val editor = EditText(this).apply {
            setText(original); minLines = 12; maxLines = 24; gravity = Gravity.TOP; setTextIsSelectable(true)
            isSaveEnabled = false; importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            typeface = android.graphics.Typeface.MONOSPACE; setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, dp(20), 0); addView(editor) }
        val editorEpoch = presentation.generation
        val dialog = AlertDialog.Builder(this).setTitle(fileId).setView(box).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.plugin_review_save) { _, _ ->
                if (!presentation.current(editorEpoch)) return@setPositiveButton
                if (canWrite(actor)) planEdit(fileId, editor.text.toString(), actor) else stale()
            }.showOwned(box)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = canWrite(actor)
    }

    private fun planEdit(fileId: String, text: String, actor: ScopedReadContext) {
        if (text.toByteArray(Charsets.UTF_8).size > 65_536) { message(getString(R.string.plugin_config_too_large)); return }
        if (!canWrite(actor)) { stale(); return }
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { busy = false; stale(); return@launchPresentation }
            val requestId = "config-edit-${UUID.randomUUID()}"
            val result = repository.planHostPluginConfigEdit(pluginId, HostPluginConfigFileRequest(requestId, fileId, text), scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent() || !canWrite(actor)) { busy = false; return@launchPresentation stale() }
            when (result) {
                is ApiResult.Success -> {
                    val plan = result.value.plan
                    val reviewEpoch = presentation.generation
                    AlertDialog.Builder(this@PluginConfigActivity).setTitle(R.string.plugin_config_apply_title)
                        .setMessage(listOfNotNull(destination.ownerDisplayName, getString(R.string.plugin_config_apply_message, plan.effect, fileId)).joinToString("\n"))
                        .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.plugin_apply) { _, _ ->
                            if (!presentation.current(reviewEpoch)) return@setPositiveButton
                            if (canWrite(actor)) applyEdit(fileId, text, plan.token, actor) else stale()
                        }.showOwned()
                }
                is ApiResult.Failure -> message(result.error.pluginMessage ?: getString(R.string.plugin_config_edit_plan_failed))
                is ApiResult.NotModified -> message(getString(R.string.plugin_config_edit_plan_unchanged))
            }
            busy = false
        }
    }

    private fun applyEdit(fileId: String, text: String, token: String, actor: ScopedReadContext) {
        if (!canWrite(actor)) { stale(); return }
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { busy = false; stale(); return@launchPresentation }
            val requestId = "config-edit-${UUID.randomUUID()}"
            if (!session.track(requestId, PluginReceiptKind.CONTROL_OPERATION)) {
                busy = false
                message(getString(R.string.plugin_receipt_retain_failed, getString(R.string.plugin_config_edit)))
                return@launchPresentation
            }
            if (!canWrite(actor)) { session.reconcile(requestId); busy = false; stale(); return@launchPresentation }
            val result = repository.applyHostPluginConfigEdit(pluginId, HostPluginConfigApplyRequest(requestId, token, fileId, text), scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { busy = false; return@launchPresentation stale() }
            when (result) {
                is ApiResult.Success -> {
                    val op = result.value.operation
                    if (op.state == "succeeded") { session.reconcile(requestId); busy = false; loadFiles() }
                    else offerReceipt(requestId, getString(R.string.plugin_operation_state, getString(R.string.plugin_config_edit), op.state, op.code?.let { getString(R.string.plugin_code_suffix, it) }.orEmpty()))
                }
                is ApiResult.Failure -> if (result.error.mutationOutcomeUnknown()) offerReceipt(requestId, getString(R.string.plugin_config_edit_uncertain)) else {
                    session.reconcile(requestId)
                    message(result.error.pluginMessage ?: getString(R.string.plugin_config_edit_failed))
                }
                is ApiResult.NotModified -> offerReceipt(requestId, getString(R.string.plugin_config_edit_not_returned))
            }
            busy = false
        }
    }

    private fun offerReceipt(requestId: String, label: String) {
        busy = false
        wipePluginViews(content)
        message(getString(R.string.plugin_receipt_do_not_repeat, label))
        button(getString(R.string.plugin_check_operation_receipt, requestId)) { checkReceipt(requestId) }
    }

    private fun checkReceipt(requestId: String) {
        if (busy) return
        val actor = session.receiptContext(repository) ?: return stale()
        busy = true
        launchPresentation { generation ->
            val result = repository.readPluginReceipt(requestId, scope, actor, session.kind(requestId) ?: PluginReceiptKind.LEGACY_UNKNOWN)
            if (!presentation.current(generation)) return@launchPresentation
            if (session.receiptContext(repository) !== actor) { busy = false; return@launchPresentation stale() }
            when (result) {
                is PluginReceiptRead.Success -> {
                    val operation = result
                    if (operation.state == "succeeded" || operation.state == "refused") session.reconcile(requestId)
                    wipePluginViews(content)
                    message(if (operation.code == null) getString(R.string.plugin_operation_receipt, operation.state) else getString(R.string.plugin_operation_receipt_code, operation.state, operation.code))
                    if (operation.state == "pending" || operation.state == "running" || operation.state == "unknown") {
                        button(getString(R.string.plugin_check_operation_receipt, requestId)) { checkReceipt(requestId) }
                    } else renderPendingReceipts()
                    if (operation.state == "succeeded") button(getString(R.string.plugin_refresh_config)) { loadFiles() }
                }
                is PluginReceiptRead.Failure -> offerReceipt(requestId, result.message ?: getString(R.string.plugin_operation_receipt_unavailable))
                PluginReceiptRead.NotModified -> offerReceipt(requestId, getString(R.string.plugin_operation_receipt_unchanged))
            }
            busy = false
        }
    }

    private fun isCurrent(): Boolean = presentation.current() && session.isWriteCurrent(repository)
    private fun canWrite(actor: ScopedReadContext? = session.actor): Boolean = actor != null && writeAuthorityAvailable &&
        isCurrent() && repository.isCurrent(actor) && repository.writesAllowed(scope, null)
    private fun stale() {
        if (!presentation.current()) { wipePluginViews(content); return }
        busy = false; wipePluginViews(content)
        message(getString(R.string.plugin_original_connection_stale))
        renderPendingReceipts()
    }
    private fun renderPendingReceipts() {
        if (session.receiptContext(repository) != null) {
            session.pendingReceipts.keys.forEach { id -> button(getString(R.string.plugin_check_operation_receipt, id)) { checkReceipt(id) } }
        } else if (session.pendingReceipts.isNotEmpty()) {
            content.addView(TextView(this).apply {
                text = getString(R.string.plugin_receipt_profile_unavailable, session.pendingReceipts.keys.joinToString())
                textSize = 15f; setPadding(0, dp(12), 0, dp(12))
            })
        }
    }
    private fun message(value: String) { wipePluginViews(content); content.addView(TextView(this).apply { text = value; textSize = 15f; setPadding(0, dp(12), 0, dp(12)) }) }
    private fun button(label: String, action: () -> Unit): MaterialButton = MaterialButton(this).apply { text = label; isAllCaps = false; minHeight = dp(48); setOnClickListener { action() } }.also(content::addView)
    private fun launchPresentation(block: suspend (Long) -> Unit) {
        val generation = presentation.generation
        lifecycleScope.launch { lifecycle.whenStarted { if (presentation.current(generation)) block(generation) } }
    }
    private fun AlertDialog.Builder.showOwned(body: android.view.View? = null): AlertDialog = create().also { presentation.show(it, body) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    companion object {
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PLUGIN_ID = "plugin_id"
        fun intent(context: Context, scope: Scope, pluginId: String) = Intent(context, PluginConfigActivity::class.java).apply {
            putExtra(EXTRA_HOST, scope.host); putExtra(EXTRA_PLUGIN_ID, pluginId)
        }
    }
}
