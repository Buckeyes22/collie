package com.lateapex.collie.ui

import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.whenStarted
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.HostPluginInstallRequest
import com.lateapex.collie.network.HostPluginLinkRequest
import java.util.UUID
import kotlinx.coroutines.launch

/** Native, host-scoped plugin inventory. Every callback retains the entry actor. */
class PluginsActivity : AppCompatActivity() {
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private val repository get() = destination.repository
    private lateinit var content: LinearLayout
    private lateinit var presentation: PluginUiPresentation
    private lateinit var session: PluginActivitySession
    private var loading = false
    private var writeAuthorityAvailable = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!destination.available) { destination.showUnavailable(this); return }
        val addressed = destination.target
        val scope = when {
            addressed == null -> Scope(host = repository.selectedScope.value.host)
            addressed.kind == NavigationTargetKind.PLUGINS -> Scope(host = addressed.scope.host)
            else -> { destination.showUnavailable(this); return }
        }
        val route = pluginReceiptRoute(destination, repository, scope)
        if (destination.serverId != null && route == null) { destination.showUnavailable(this); return }
        session = restorePluginActivitySession(lastCustomNonConfigurationInstance, savedInstanceState, repository, scope, PluginReceiptStore(applicationContext), route)
        window.prepareEdgeToEdgeContent()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(24)) }
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(MaterialButton(this).apply { setText(R.string.host_plugins_back); setOnClickListener { finish() } })
        bar.addView(TextView(this).apply { text = listOfNotNull(destination.ownerDisplayName, getString(R.string.host_plugins_title)).joinToString(" · "); textSize = 20f; setPadding(dp(12), 0, 0, 0) })
        root.addView(bar)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        presentation = PluginUiPresentation(this, repository, session.actor ?: session.receiptContext(repository)) {
            loading = false; writeAuthorityAvailable = false; wipePluginViews(content)
        }
        setContentView(root); root.applyAppTypeface(); window.applySafeContentInsets(root)
    }

    override fun onRetainCustomNonConfigurationInstance(): Any? = if (::session.isInitialized) session else null
    override fun onSaveInstanceState(outState: Bundle) { if (::session.isInitialized) session.save(outState); super.onSaveInstanceState(outState) }
    override fun onResume() { super.onResume(); if (::session.isInitialized) load() }

    private fun isCurrent(): Boolean = presentation.current() && session.isWriteCurrent(repository)
    private fun canWrite(actor: ScopedReadContext? = session.actor): Boolean = actor != null && writeAuthorityAvailable &&
        isCurrent() && repository.isCurrent(actor) && repository.writesAllowed(session.scope, null)

    private fun load() {
        if (loading) return
        if (!isCurrent()) { renderStale(); return }
        loading = true
        writeAuthorityAvailable = false
        wipePluginViews(content); message(getString(R.string.host_plugins_loading))
        launchPresentation { generation ->
            val actor = session.actor ?: return@launchPresentation renderStale()
            val authority = repository.snapshot(session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { loading = false; renderStale(); return@launchPresentation }
            writeAuthorityAvailable = authority is ApiResult.Success && repository.writesAllowed(session.scope, null)
            val result = repository.hostPlugins(session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { loading = false; renderStale(); return@launchPresentation }
            wipePluginViews(content)
            button(getString(R.string.plugin_install_from_github)) { promptInstall() }.isEnabled = canWrite(actor)
            button(getString(R.string.plugin_link_managed)) { chooseLink() }.isEnabled = canWrite(actor)
            when (result) {
                is ApiResult.Success -> {
                    if (result.value.plugins.isEmpty()) message(getString(R.string.host_plugins_empty))
                    result.value.plugins.forEach { plugin ->
                        button("${plugin.name} · ${plugin.version}${if (plugin.enabled) "" else " · ${getString(R.string.host_plugins_disabled)}"}") {
                            if (!isCurrent()) { renderStale(); return@button }
                            startActivity(destination.putOn(PluginDetailsActivity.intent(this@PluginsActivity, session.scope, plugin.id),
                                NavigationTarget(NavigationTargetKind.PLUGIN, session.scope, subjectId = plugin.id, resourceId = plugin.id)))
                        }
                    }
                }
                is ApiResult.Failure -> message(result.error.pluginMessage ?: getString(R.string.host_plugins_unavailable))
                is ApiResult.NotModified -> message(getString(R.string.host_plugins_stale))
            }
            renderPendingReceipts()
            loading = false
        }
    }

    private fun promptInstall() {
            if (!canWrite()) { renderStale(); return }
        val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val owner = EditText(this).apply { hint = getString(R.string.plugin_github_owner); setSingleLine(true) }
        val repo = EditText(this).apply { hint = getString(R.string.plugin_repository); setSingleLine(true) }
        val subdir = EditText(this).apply { hint = getString(R.string.plugin_subdirectory_optional); setSingleLine(true) }
        val ref = EditText(this).apply { hint = getString(R.string.plugin_revision_optional); setSingleLine(true) }
        fields.addView(owner); fields.addView(repo); fields.addView(subdir); fields.addView(ref)
        listOf(owner, repo, subdir, ref).forEach { it.isSaveEnabled = false; it.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO }
        val promptEpoch = presentation.generation
        AlertDialog.Builder(this).setTitle(listOfNotNull(destination.ownerDisplayName, getString(R.string.plugin_plan_install)).joinToString(" · ")).setView(fields)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.plugin_review) { _, _ ->
                if (!presentation.current(promptEpoch)) return@setPositiveButton
                if (!canWrite()) { renderStale(); return@setPositiveButton }
                launchPresentation { generation ->
                    val actor = session.actor ?: return@launchPresentation renderStale()
                    if (!canWrite(actor)) return@launchPresentation renderStale()
                    val planned = repository.planHostPluginInstall(owner.text.toString().trim(), repo.text.toString().trim(), subdir.text.toString().trim().ifEmpty { null }, ref.text.toString().trim().ifEmpty { null }, session.scope, actor)
                    if (!presentation.current(generation)) return@launchPresentation
                    if (!isCurrent() || !canWrite(actor)) { renderStale(); return@launchPresentation }
                    if (planned !is ApiResult.Success) { message((planned as? ApiResult.Failure)?.error?.pluginMessage ?: "Install plan unavailable"); return@launchPresentation }
                    val plan = planned.value.plan
                    val details = "${plan.plugin.name} ${plan.plugin.version}\n${plan.source.owner}/${plan.source.repo}${plan.source.subdir?.let { "/$it" }.orEmpty()}\nCommit ${plan.source.commit}\nSHA-256 ${plan.checksum}\n\n${plan.effects.joinToString("\n")}"
                    val reviewEpoch = presentation.generation
                    AlertDialog.Builder(this@PluginsActivity).setTitle(listOfNotNull(destination.ownerDisplayName, getString(R.string.plugin_review_installation)).joinToString(" · ")).setMessage(details)
                        .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.plugin_install) { _, _ ->
                            if (!presentation.current(reviewEpoch)) return@setPositiveButton
                            if (!canWrite(actor)) { renderStale(); return@setPositiveButton }
                            launchPresentation { generation ->
                                val requestId = UUID.randomUUID().toString()
                                if (!canWrite(actor)) { session.reconcile(requestId); renderStale(); return@launchPresentation }
                                if (!session.track(requestId, PluginReceiptKind.OWNER_OPERATION)) { message(getString(R.string.plugin_receipt_retain_failed, getString(R.string.plugin_install_operation))); return@launchPresentation }
                                renderPendingReceipts()
                                if (!canWrite(actor)) { renderStale(); return@launchPresentation }
                                val applied = repository.applyHostPluginInstall(HostPluginInstallRequest(requestId, plan.token, plan.checksum), session.scope, actor)
                                if (!presentation.current(generation)) return@launchPresentation
                                if (!isCurrent()) { renderStale(); return@launchPresentation }
                                if (applied is ApiResult.Success && applied.value.operation.state == "succeeded") {
                                    session.reconcile(requestId)
                                    message(getString(R.string.plugin_install_succeeded))
                                    load()
                                } else {
                                    retainForReceipt(requestId, if (applied is ApiResult.Success) "Install ${applied.value.operation.state}: ${applied.value.operation.code.orEmpty()}" else "Install result is not confirmed.")
                                }
                            }
                        }.showOwned()
                }
            }.showOwned(fields)
    }

    private fun chooseLink() {
        if (!canWrite()) { renderStale(); return }
        launchPresentation { generation ->
            val actor = session.actor ?: return@launchPresentation renderStale()
            val result = repository.hostPluginLinkSelections(session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { renderStale(); return@launchPresentation }
            if (result !is ApiResult.Success) { message((result as? ApiResult.Failure)?.error?.pluginMessage ?: getString(R.string.plugin_link_selections_unavailable)); return@launchPresentation }
            val rows = result.value.selections
            if (rows.isEmpty()) { message(getString(R.string.plugin_managed_folders_empty)); return@launchPresentation }
            val chooserEpoch = presentation.generation
            AlertDialog.Builder(this@PluginsActivity).setTitle(listOfNotNull(destination.ownerDisplayName, getString(R.string.plugin_choose_managed)).joinToString(" · "))
                .setItems(rows.map { "${it.name} ${it.version} · ${it.pluginId}" }.toTypedArray()) { _, index ->
                    if (!presentation.current(chooserEpoch)) return@setItems
                    if (!canWrite()) { renderStale(); return@setItems }
                    val selected = rows[index]
                    launchPresentation { generation ->
                        val actorAtPlan = session.actor ?: return@launchPresentation renderStale()
                        if (!canWrite(actorAtPlan)) return@launchPresentation renderStale()
                        val planned = repository.planHostPluginLink(selected.id, session.scope, actorAtPlan)
                        if (!presentation.current(generation)) return@launchPresentation
                        if (!isCurrent() || !canWrite(actorAtPlan)) { renderStale(); return@launchPresentation }
                        if (planned !is ApiResult.Success) { message((planned as? ApiResult.Failure)?.error?.pluginMessage ?: "Link plan unavailable"); return@launchPresentation }
                        val plan = planned.value.plan
                        val reviewEpoch = presentation.generation
                        AlertDialog.Builder(this@PluginsActivity).setTitle(listOfNotNull(destination.ownerDisplayName, getString(R.string.plugin_review_link)).joinToString(" · "))
                            .setMessage(listOfNotNull(destination.ownerDisplayName, "${plan.name} ${plan.version}\n${plan.effect}").joinToString("\n"))
                            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.plugin_link) { _, _ ->
                                    if (!presentation.current(reviewEpoch)) return@setPositiveButton
                                    if (!canWrite(actorAtPlan)) { renderStale(); return@setPositiveButton }
                                launchPresentation { generation ->
                                    val requestId = UUID.randomUUID().toString()
                                    if (!canWrite(actorAtPlan)) { session.reconcile(requestId); renderStale(); return@launchPresentation }
                                    if (!session.track(requestId, PluginReceiptKind.OWNER_OPERATION)) { message(getString(R.string.plugin_receipt_retain_failed, getString(R.string.plugin_link_operation))); return@launchPresentation }
                                    if (!canWrite(actorAtPlan)) { renderStale(); return@launchPresentation }
                                        val applied = repository.applyHostPluginLink(HostPluginLinkRequest(requestId, plan.token), session.scope, actorAtPlan)
                                        if (!presentation.current(generation)) return@launchPresentation
                                    if (!isCurrent()) { renderStale(); return@launchPresentation }
                                    if (applied is ApiResult.Success && applied.value.operation.state == "succeeded") {
                                        session.reconcile(requestId)
                                        message(getString(R.string.plugin_link_succeeded))
                                        load()
                                    } else retainForReceipt(requestId, if (applied is ApiResult.Success) "Link ${applied.value.operation.state}" else "Link result is not confirmed.")
                                }
                            }.showOwned()
                    }
                }.setNegativeButton(android.R.string.cancel, null).showOwned()
        }
    }

    private fun retainForReceipt(requestId: String, status: String) {
        wipePluginViews(content); message("$status Check this receipt before taking any further action.")
        button(getString(R.string.plugin_check_receipt, requestId)) { checkReceipt(requestId) }
    }

    private fun renderPendingReceipts() {
        if (session.receiptContext(repository) != null) {
            session.pendingReceipts.keys.forEach { requestId -> button(getString(R.string.plugin_check_receipt, requestId)) { checkReceipt(requestId) } }
        } else if (session.pendingReceipts.isNotEmpty()) {
            message(getString(R.string.plugin_receipt_profile_unavailable, session.pendingReceipts.keys.joinToString()))
        }
    }

    private fun checkReceipt(requestId: String) {
        val receiptActor = session.receiptContext(repository) ?: run { renderStale(); return }
        launchPresentation { generation ->
            val receipt = repository.readPluginReceipt(requestId, session.scope, receiptActor, session.kind(requestId) ?: PluginReceiptKind.LEGACY_UNKNOWN)
            if (!presentation.current(generation)) return@launchPresentation
            if (session.receiptContext(repository) !== receiptActor) { renderStale(); return@launchPresentation }
            when (receipt) {
                is PluginReceiptRead.Success -> {
                    val status = receipt
                    if (status.state == "succeeded" || status.state == "refused") session.reconcile(requestId)
                    wipePluginViews(content)
                    message(if (status.code == null) getString(R.string.plugin_operation_receipt, status.state) else getString(R.string.plugin_operation_receipt_code, status.state, status.code))
                    if (status.state == "running" || status.state == "pending" || status.state == "unknown") button(getString(R.string.plugin_check_receipt, requestId)) { checkReceipt(requestId) }
                    button(getString(R.string.plugin_refresh_plugins)) { load() }
                }
                is PluginReceiptRead.Failure -> retainForReceipt(requestId, receipt.message ?: "Receipt remains unavailable.")
                PluginReceiptRead.NotModified -> retainForReceipt(requestId, "Receipt remains unavailable.")
            }
        }
    }

    private fun renderStale() {
        if (!presentation.current()) { wipePluginViews(content); return }
        loading = false
        wipePluginViews(content)
        message(getString(R.string.host_plugins_stale))
        renderPendingReceipts()
    }

    private fun message(value: String) { content.addView(TextView(this).apply { text = value; textSize = 15f; setPadding(0, dp(12), 0, dp(12)) }) }
    private fun button(label: String, action: () -> Unit): MaterialButton = MaterialButton(this).apply { text = label; isAllCaps = false; minHeight = dp(48); setOnClickListener { action() } }.also(content::addView)
    private fun launchPresentation(block: suspend (Long) -> Unit) {
        val generation = presentation.generation
        lifecycleScope.launch {
        lifecycle.whenStarted { if (presentation.current(generation)) block(generation) }
        }
    }
    private fun AlertDialog.Builder.showOwned(body: android.view.View? = null): AlertDialog = create().also { presentation.show(it, body) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
