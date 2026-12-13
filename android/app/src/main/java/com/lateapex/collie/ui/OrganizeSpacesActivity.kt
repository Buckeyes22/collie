package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.custodyOwner
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OrganizationAction
import com.lateapex.collie.network.OrganizationPlanResponse
import com.lateapex.collie.network.SnapshotResponse
import com.lateapex.collie.network.WorkspaceSummary
import com.lateapex.collie.network.validFor
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Native, owner-scoped workspace/tab organization; focus is only changed by an explicit Focus row. */
class OrganizeSpacesActivity : AppCompatActivity() {
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private val repository: CollieRepository get() = destination.repository
    private lateinit var scope: Scope
    private lateinit var rows: LinearLayout
    private lateinit var notice: TextView
    private var context: ScopedReadContext? = null
    private var snapshot: SnapshotResponse? = null
    private var capabilities: Map<String, Boolean> = emptyMap()
    private var expandedWorkspaceId: String? = null
    private var busy = false
    private var uncertainRequestId: String? = null
    private var uncertainOwnerIdentity: String? = null
    private data class UncertainOwner(val serverId: String?, val incarnation: String?, val scope: Scope, val identity: String)
    private var uncertainOwner: UncertainOwner? = null
    private fun uncertainOwner(actor: ScopedReadContext) = UncertainOwner(actor.committedServerId?.value,
        actor.connectionIncarnation, actor.requestScope, actor.custodyOwner.storageIdentity)
    private fun rememberUncertain(requestId: String, actor: ScopedReadContext) {
        uncertainRequestId = requestId; uncertainOwnerIdentity = actor.custodyOwner.storageIdentity
        uncertainOwner = uncertainOwner(actor)
    }
    private fun clearUncertain() { uncertainRequestId = null; uncertainOwnerIdentity = null; uncertainOwner = null }
    private var authorityRegistration: AutoCloseable? = null
    private var ownerRetired = false
    private var presentationGeneration = 0L
    private var presentationActive = true
    private var startedOnce = false
    private var modalLease: WorktreeUiLease? = null
    private var modalDialog: AlertDialog? = null
    private data class PlanActor(val actor: ScopedReadContext, val generation: Long)
    private val planActors = linkedMapOf<String, PlanActor>()

    private fun presentationCurrent(generation: Long, actor: ScopedReadContext?): Boolean =
        presentationActive && generation == presentationGeneration && actor != null && context === actor && repository.isCurrent(actor)

    private fun scrub(view: View) {
        view.contentDescription = null; view.setOnClickListener(null)
        if (view is TextView) { view.text = ""; view.hint = "" }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) scrub(view.getChildAt(index))
            view.removeAllViews()
        }
    }
    private fun clearRows() {
        if (!::rows.isInitialized) return
        for (index in 0 until rows.childCount) scrub(rows.getChildAt(index))
        rows.removeAllViews()
    }
    private fun clearPresentation() {
        presentationActive = false; presentationGeneration++
        modalLease?.close(); modalLease = null; modalDialog = null
        clearRows()
        if (::notice.isInitialized) notice.text = ""
        busy = false; snapshot = null; capabilities = emptyMap(); expandedWorkspaceId = null
        planActors.clear()
    }
    private val layoutLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) refresh()
    }
    private val transferLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val legacyLocalPresentation = destination.hasLane && !intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)
        if (!destination.available && !legacyLocalPresentation) { destination.showUnavailable(this); return }
        val addressed = destination.target
        if (addressed != null && (addressed.kind != NavigationTargetKind.ORGANIZE || addressed.scope.viewAll)) {
            destination.showUnavailable(this); return
        }
        window.prepareEdgeToEdgeContent()
        scope = addressed?.scope ?: Scope(
            host = intent.getStringExtra(EXTRA_HOST),
            session = intent.getStringExtra(EXTRA_SESSION),
            viewAll = intent.getBooleanExtra(EXTRA_VIEW_ALL, false),
        )
        if (!scope.viewAll) {
            context = repository.readContext(scope, addressed?.subjectId)
            if (context == null || !repository.isCurrent(context!!)) { destination.showUnavailable(this); return }
        }
        context?.let { actor ->
            val requestId = savedInstanceState?.getString(STATE_UNCERTAIN_ID)
            if (savedInstanceState != null && requestId != null && requestId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) {
                val expected = uncertainOwner(actor)
                val stamped = savedInstanceState.getBoolean(STATE_UNCERTAIN_STAMPED)
                val matches = if (stamped) expected == runCatching { UncertainOwner(
                    savedInstanceState.getString(STATE_UNCERTAIN_SERVER), savedInstanceState.getString(STATE_UNCERTAIN_INCARNATION),
                    Scope(savedInstanceState.getString(STATE_UNCERTAIN_HOST), savedInstanceState.getString(STATE_UNCERTAIN_SESSION),
                        savedInstanceState.getBoolean(STATE_UNCERTAIN_VIEW_ALL)), savedInstanceState.getString(STATE_UNCERTAIN_OWNER).orEmpty()) }.getOrNull()
                else actor.committedServerId == null && scope == Scope() &&
                    (savedInstanceState.getString(STATE_UNCERTAIN_OWNER) == expected.identity || !actor.committedStore &&
                        savedInstanceState.getString(STATE_UNCERTAIN_OWNER) == null)
                if (matches) rememberUncertain(requestId, actor)
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
            applyAppTypeface()
        }
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        window.applySafeContentInsets(scroll)
        root.addView(TextView(this).apply {
            text = destination.ownerDisplayName?.let { "${getString(R.string.organization_title)} · $it" } ?: getString(R.string.organization_title)
            textSize = 22f
            setTextColor(getColor(R.color.collie_on_background))
            contentDescription = text
        }, fullWidth())
        notice = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.collie_muted))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(notice, fullWidth())
        val controls = WorkspaceControlLayout.rows(this, listOf(
            button(R.string.organization_refresh) { refresh() },
            button(R.string.organization_reorder) { showReorderDialog() },
        ))
        root.addView(controls, fullWidth())
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(rows, fullWidth())
        root.addView(TextView(this).apply {
            text = getString(R.string.organization_cross_workspace_tab_limit)
            textSize = 12f
            setTextColor(getColor(R.color.collie_muted))
            setPadding(0, dp(16), 0, 0)
        }, fullWidth())
        authorityRegistration = repository.onReadContextRetired { event ->
            withRetirementOnMain(event, { context }) {
                    clearPresentation()
                    busy = false
                    if (event.reason in setOf(com.lateapex.collie.data.AuthorityInvalidation.CONNECTION_CHANGED,
                        com.lateapex.collie.data.AuthorityInvalidation.DISCONNECTED, com.lateapex.collie.data.AuthorityInvalidation.PAIRING_RETIRED) &&
                        uncertainOwnerIdentity == event.owner?.storageIdentity) {
                        clearUncertain()
                    }
                    context = null
                    ownerRetired = true
                    snapshot = null
                    capabilities = emptyMap()
                    planActors.clear()
                    notice.text = getString(R.string.organization_scope_changed)
                    render()
            }
        }
        if (scope.viewAll) {
            notice.text = getString(R.string.organization_select_session)
            render()
        } else refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        uncertainRequestId?.let { requestId -> uncertainOwner?.let { original ->
            outState.putString(STATE_UNCERTAIN_ID, requestId); outState.putString(STATE_UNCERTAIN_OWNER, original.identity)
            outState.putBoolean(STATE_UNCERTAIN_STAMPED, true)
            outState.putString(STATE_UNCERTAIN_SERVER, original.serverId); outState.putString(STATE_UNCERTAIN_INCARNATION, original.incarnation)
            outState.putString(STATE_UNCERTAIN_HOST, original.scope.host); outState.putString(STATE_UNCERTAIN_SESSION, original.scope.session)
            outState.putBoolean(STATE_UNCERTAIN_VIEW_ALL, original.scope.viewAll)
        } }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        clearPresentation()
        authorityRegistration?.close()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        if (!::rows.isInitialized || ownerRetired) return
        presentationActive = true
        if (startedOnce) refresh() else startedOnce = true
    }

    override fun onStop() { clearPresentation(); super.onStop() }

    private fun refresh() {
        if (!presentationActive) return
        if (ownerRetired) { notice.text = getString(R.string.organization_unavailable); render(); return }
        if (scope.viewAll) { notice.text = getString(R.string.organization_select_session); render(); return }
        if (busy) return
        busy = true
        notice.text = getString(R.string.organization_loading)
        render()
        val actor = context
        val generation = presentationGeneration
        lifecycleScope.launch {
            if (actor == null) {
                busy = false
                context = null
                snapshot = null
                capabilities = emptyMap()
                notice.text = getString(R.string.organization_unavailable)
                render()
                return@launch
            }
            if (context != null && (context?.connection !== actor.connection || context?.connectionIncarnation != actor.connectionIncarnation)) {
                snapshot = null; capabilities = emptyMap(); planActors.clear(); clearUncertain(); clearRows()
            }
            if (uncertainRequestId != null) {
                if (uncertainOwner != uncertainOwner(actor)) clearUncertain()
            }
            context = actor
            val response = repository.paneSnapshot(scope, actor)
            if (!presentationCurrent(generation, actor)) return@launch
            if (!repository.isCurrent(actor)) {
                context = null
                snapshot = null
                capabilities = emptyMap()
                busy = false
                notice.text = getString(R.string.organization_scope_changed)
                render()
                return@launch
            }
            when (response) {
                is ApiResult.Success -> {
                    snapshot = response.value
                    val config = repository.config(scope, actor)
                    if (!presentationCurrent(generation, actor)) return@launch
                    if (repository.isCurrent(actor)) capabilities = (config as? ApiResult.Success)?.value?.mux?.capabilities.orEmpty()
                    if (!presentationCurrent(generation, actor)) return@launch
                    if (!repository.isCurrent(actor)) {
                        context = null
                        snapshot = null
                        capabilities = emptyMap()
                        busy = false
                        notice.text = getString(R.string.organization_scope_changed)
                        render()
                        return@launch
                    }
                    notice.text = if (uncertainRequestId == null) getString(R.string.organization_ready)
                    else getString(R.string.organization_unknown_notice)
                }
                is ApiResult.Failure -> { snapshot = null; capabilities = emptyMap(); notice.text = getString(R.string.organization_unavailable) }
                is ApiResult.NotModified -> { snapshot = null; capabilities = emptyMap(); notice.text = getString(R.string.organization_unavailable) }
            }
            busy = false
            render()
        }
    }

    private fun render() {
        clearRows()
        if (!presentationActive) return
        renderStatusButton()
        val current = snapshot ?: return
        val workspaces = current.workspaces.filter { it.host == scope.host }.sortedBy(WorkspaceSummary::number)
        if (workspaces.isEmpty()) {
            rows.addView(TextView(this).apply { text = getString(R.string.organization_empty); textSize = 15f }, fullWidth())
            return
        }
        workspaces.forEachIndexed { index, workspace ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundResource(R.drawable.bg_pane_card)
            }
            card.addView(TextView(this).apply {
                text = getString(R.string.organization_workspace_summary, workspace.number, workspace.label, workspace.tabCount, workspace.paneCount)
                textSize = 16f
                setTextColor(getColor(R.color.collie_on_background))
                contentDescription = text
            }, fullWidth())
            val actions = WorkspaceControlLayout.rows(this, listOf(button(R.string.organization_open_tabs) {
                expandedWorkspaceId = if (expandedWorkspaceId == workspace.workspaceId) null else workspace.workspaceId
                render()
            }, button(R.string.organization_rename, "workspaceRename") { promptRename(workspace.label) { label -> runAction(OrganizationAction.RenameWorkspace(workspace.workspaceId, label)) } },
                button(R.string.organization_focus, "workspaceFocus") { runAction(OrganizationAction.FocusWorkspace(workspace.workspaceId)) },
                button(R.string.organization_close, "workspaceClose") { planCloseWorkspace(workspace) }))
            card.addView(actions, fullWidth())
            val order = WorkspaceControlLayout.rows(this, listOf(
                button(R.string.organization_move_up, "workspaceMove", disabled = index == 0) { runAction(OrganizationAction.MoveWorkspace(workspace.workspaceId, (index - 1).coerceAtLeast(0))) },
                button(R.string.organization_move_down, "workspaceMove", disabled = index == workspaces.lastIndex) { runAction(OrganizationAction.MoveWorkspace(workspace.workspaceId, index + 2)) },
            ))
            card.addView(order, fullWidth())
            if (expandedWorkspaceId == workspace.workspaceId) renderTabs(card, workspace, current)
            rows.addView(card, fullWidth().apply { topMargin = dp(8) })
        }
    }

    private fun renderTabs(card: LinearLayout, workspace: WorkspaceSummary, state: SnapshotResponse) {
        // Herdr preserves tab numbers while changing array order; render the wire order verbatim.
        val tabs = state.tabs.filter { it.workspaceId == workspace.workspaceId && it.host == scope.host }
        tabs.forEachIndexed { index, tab ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(4), dp(4)) }
            line.addView(TextView(this).apply {
                text = getString(R.string.organization_tab_summary, tab.number, tab.label, tab.paneCount)
                textSize = 14f
                setTextColor(getColor(R.color.collie_on_background))
            }, fullWidth())
            val actions = WorkspaceControlLayout.rows(this, listOf(
                button(R.string.organization_rename, "renameTab") { promptRename(tab.label) { label -> runAction(OrganizationAction.RenameTab(tab.tabId, label)) } },
                button(R.string.organization_focus, "tabFocus") { runAction(OrganizationAction.FocusTab(tab.tabId)) },
                button(R.string.organization_close, "closeTab") { planCloseTab(tab.tabId, tab.label, tab.paneCount) },
            ))
            line.addView(actions, fullWidth())
            if (capabilities["tabTransfer"] == true) {
                line.addView(button(R.string.tab_transfer_open, disabled = context?.let(repository::isCurrent) != true) openTransfer@{
                    val actor = context ?: return@openTransfer
                    if (context !== actor || !repository.isCurrent(actor)) return@openTransfer
                    val child = TabTransferActivity.intent(this, scope, tab.tabId, workspace.workspaceId)
                    transferLauncher.launch(destination.putOn(child, NavigationTarget(NavigationTargetKind.TAB, scope, workspaceId = workspace.workspaceId, tabId = tab.tabId)))
                }, fullWidth())
            }
            val move = WorkspaceControlLayout.rows(this, listOf(
                button(R.string.organization_move_up, "tabMove", disabled = index == 0) { runAction(OrganizationAction.MoveTab(tab.tabId, (index - 1).coerceAtLeast(0)) ) },
                button(R.string.organization_move_down, "tabMove", disabled = index == tabs.lastIndex) { runAction(OrganizationAction.MoveTab(tab.tabId, index + 2)) },
            ))
            line.addView(move, fullWidth())
            val paneRows = (state.agents + state.shellPanes).filter {
                it.tabId == tab.tabId && it.workspaceId == workspace.workspaceId &&
                    it.host == scope.host && it.session == scope.session
            }
            if (paneRows.isNotEmpty()) {
                line.addView(TextView(this).apply {
                    text = getString(R.string.organization_transfer_pane_guidance)
                    textSize = 12f
                    setTextColor(getColor(R.color.collie_muted))
                    contentDescription = text
                }, fullWidth())
                paneRows.forEach { pane ->
                    val paneLine = LinearLayout(this).apply {
                        orientation = if (WorkspaceControlLayout.isCompact(this@OrganizeSpacesActivity)) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                    }
                    val paneLabel = TextView(this).apply {
                        text = getString(R.string.organization_pane_summary, pane.paneLabel ?: pane.paneId, pane.paneId, pane.status.name.lowercase())
                        textSize = 13f
                        contentDescription = text
                    }
                    val paneAction = button(R.string.organization_move_pane, disabled = capabilities["paneMove"] != true || context?.let(repository::isCurrent) != true) openLayout@{
                        val actor = context ?: return@openLayout
                        if (context !== actor || !repository.isCurrent(actor)) return@openLayout
                        val child = android.content.Intent(this, LayoutActivity::class.java).apply {
                            putExtra(LayoutActivity.EXTRA_PANE_ID, pane.paneId)
                            putExtra(LayoutActivity.EXTRA_HOST, scope.host)
                            putExtra(LayoutActivity.EXTRA_SESSION, scope.session)
                        }
                        layoutLauncher.launch(destination.putOn(child, NavigationTarget(NavigationTargetKind.LAYOUT, scope, subjectId = pane.paneId)))
                    }
                    if (paneLine.orientation == LinearLayout.VERTICAL) {
                        paneLine.addView(paneLabel, fullWidth())
                        paneLine.addView(paneAction, fullWidth())
                    } else {
                        paneLine.addView(paneLabel, LinearLayout.LayoutParams(0, dp(48), 1f))
                        paneLine.addView(paneAction, weightWidth())
                    }
                    line.addView(paneLine, fullWidth())
                }
            }
            card.addView(line, fullWidth())
        }
    }

    private fun showReorderDialog() {
        val generation = presentationGeneration
        val actor = context ?: return
        if (!presentationCurrent(generation, actor)) return
        val items = snapshot?.workspaces?.filter { it.host == scope.host }?.sortedBy { it.number }.orEmpty()
        if (items.size < 2 || !supports("workspaceMoveBlock")) return
        val selected = BooleanArray(items.size)
        val labels = items.map { getString(R.string.organization_workspace_choice, it.number, it.label) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.organization_select_block)
            .setMultiChoiceItems(labels, selected) { _, which, checked -> selected[which] = checked }
            .setPositiveButton(R.string.organization_choose_anchor) { _, _ ->
                if (!presentationCurrent(generation, actor)) return@setPositiveButton
                val ids = items.filterIndexed { index, _ -> selected[index] }.map { it.workspaceId }
                if (ids.isEmpty()) return@setPositiveButton
                val remaining = items.filterNot { it.workspaceId in ids }
                val anchors = remaining.map { getString(R.string.organization_workspace_choice, it.number, it.label) }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle(R.string.organization_before_workspace)
                    .setItems(anchors + getString(R.string.organization_at_end)) { _, which ->
                        if (!presentationCurrent(generation, actor)) return@setItems
                        val before = if (which == remaining.size) null else remaining.getOrNull(which)?.workspaceId ?: return@setItems
                        runAction(OrganizationAction.ReorderWorkspaces(ids, before))
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .showOwned()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showOwned()
    }

    private fun planCloseWorkspace(workspace: WorkspaceSummary) {
        runPlan(OrganizationAction.CloseWorkspace(workspace.workspaceId, false)) { plan ->
            val generation = presentationGeneration
            val actor = context ?: return@runPlan
            val required = (plan.effects["groupCloseRequired"] as? JsonPrimitive)?.booleanOrNull == true
            if (required) {
                val names = stringArray(plan.effects["groupPreviewIds"]).map { id ->
                    snapshot?.workspaces?.firstOrNull { it.workspaceId == id }?.label ?: id
                }
                AlertDialog.Builder(this)
                    .setTitle(R.string.organization_group_close_title)
                    .setMessage(withOwner(getString(R.string.organization_group_close_message, names.joinToString("\n• "), paneEffectSummary(plan.effects))))
                    .setPositiveButton(R.string.organization_review_group_close) { _, _ ->
                        if (!presentationCurrent(generation, actor)) return@setPositiveButton
                        runPlan(OrganizationAction.CloseWorkspace(workspace.workspaceId, true)) { groupPlan -> confirmClose(groupPlan, workspace.label) }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .showOwned()
            } else confirmClose(plan, workspace.label)
        }
    }

    private fun planCloseTab(tabId: String, label: String, paneCount: Int) {
        runPlan(OrganizationAction.CloseTab(tabId)) { plan ->
            AlertDialog.Builder(this)
                .setTitle(R.string.organization_close_tab_title)
                .setMessage(withOwner(getString(R.string.organization_close_tab_message, label, paneEffectSummary(plan.effects, paneCount))))
                .setPositiveButton(R.string.organization_close_confirm) { _, _ -> applyPlan(OrganizationAction.CloseTab(tabId), plan) }
                .setNegativeButton(android.R.string.cancel, null)
                .showOwned()
        }
    }

    private fun confirmClose(plan: OrganizationPlanResponse, label: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.organization_close_title)
            .setMessage(withOwner(getString(R.string.organization_close_message, label, paneEffectSummary(plan.effects))))
            .setPositiveButton(R.string.organization_close_confirm) { _, _ ->
                val action = OrganizationAction.CloseWorkspace(
                    workspaceId = (plan.action["workspaceId"] as? JsonPrimitive)?.contentOrNull ?: return@setPositiveButton,
                    closeGroup = (plan.action["closeGroup"] as? JsonPrimitive)?.booleanOrNull == true,
                )
                applyPlan(action, plan)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showOwned()
    }

    private fun runAction(action: OrganizationAction) {
        runPlan(action) { plan -> applyPlan(action, plan) }
    }

    private fun runPlan(action: OrganizationAction, onReady: (OrganizationPlanResponse) -> Unit) {
        val generation = presentationGeneration
        val actor = context ?: return
        if (!presentationCurrent(generation, actor)) return
        if (busy || uncertainRequestId != null || !supports(action.capability) || !repository.writesAllowed(scope)) return
        busy = true
        notice.text = getString(R.string.organization_loading)
        render()
        lifecycleScope.launch {
            if (!presentationCurrent(generation, actor)) return@launch
            val result = repository.planOrganization(scope, action, actor)
            if (!presentationCurrent(generation, actor)) return@launch
            if (!repository.isCurrent(actor)) { busy = false; notice.text = getString(R.string.organization_scope_changed); return@launch }
            busy = false
            when (result) {
                is ApiResult.Success -> if (result.value.validFor(action)) {
                    planActors[result.value.planToken] = PlanActor(actor, generation)
                    while (planActors.size > 8) planActors.remove(planActors.keys.first())
                    onReady(result.value)
                } else notice.text = getString(R.string.organization_plan_invalid)
                is ApiResult.Failure -> notice.text = getString(R.string.organization_plan_failed)
                is ApiResult.NotModified -> notice.text = getString(R.string.organization_plan_failed)
            }
            render()
        }
    }

    private fun applyPlan(action: OrganizationAction, plan: OrganizationPlanResponse) {
        val witness = planActors.remove(plan.planToken) ?: return
        val actor = witness.actor
        val generation = witness.generation
        if (!presentationCurrent(generation, actor)) return
        if (busy || uncertainRequestId != null || context !== actor || !repository.isCurrent(actor) || !repository.writesAllowed(scope)) {
            notice.text = getString(R.string.organization_scope_changed)
            return
        }
        val requestId = java.util.UUID.randomUUID().toString()
        // Once dispatch may begin, a stopped presentation keeps this ID for explicit receipt
        // review. A late result never silently grants a fresh mutation gesture.
        rememberUncertain(requestId, actor)
        busy = true
        notice.text = getString(R.string.organization_sending)
        render()
        lifecycleScope.launch {
            if (!presentationCurrent(generation, actor)) return@launch
            val result = repository.applyOrganization(scope, action, requestId, plan.planToken, actor)
            if (!presentationCurrent(generation, actor)) return@launch
            if (!repository.isCurrent(actor)) { rememberUncertain(requestId, actor); busy = false; notice.text = getString(R.string.organization_unknown_notice); render(); return@launch }
            busy = false
            when (result) {
                is ApiResult.Success -> {
                    if (result.value.validFor(requestId, action) && result.value.ok) {
                        clearUncertain()
                        notice.text = getString(R.string.organization_succeeded)
                        refreshAfterMutation(actor, generation)
                    } else {
                        rememberUncertain(requestId, actor)
                        notice.text = getString(R.string.organization_unknown_notice)
                        render()
                    }
                }
                is ApiResult.Failure -> {
                    if (result.error is ApiFailure.Http && result.error.source == com.lateapex.collie.network.FailureSource.COLLIE && result.error.factor == com.lateapex.collie.network.FailureFactor.OPERATION && result.error.status in 400..499) {
                        clearUncertain()
                        notice.text = getString(R.string.organization_refused)
                        refresh()
                    } else {
                        rememberUncertain(requestId, actor)
                        notice.text = getString(R.string.organization_unknown_notice)
                        render()
                    }
                }
                is ApiResult.NotModified -> {
                    rememberUncertain(requestId, actor)
                    notice.text = getString(R.string.organization_unknown_notice)
                    render()
                }
            }
        }
    }

    private suspend fun refreshAfterMutation(actor: ScopedReadContext, generation: Long) {
        if (!presentationCurrent(generation, actor)) return
        val result = repository.paneSnapshot(scope, actor)
        if (!presentationCurrent(generation, actor)) return
        if (result is ApiResult.Success) snapshot = result.value
        render()
    }

    private fun reconcileUnknown() {
        val generation = presentationGeneration
        val requestId = uncertainRequestId ?: return
        if (busy) return
        val actor = context ?: return
        if (!presentationCurrent(generation, actor)) return
        busy = true
        render()
        lifecycleScope.launch {
            val receipt = repository.controlOperation(scope, requestId, actor)
            if (!presentationCurrent(generation, actor)) return@launch
            if (!repository.isCurrent(actor)) {
                busy = false
                notice.text = getString(R.string.organization_scope_changed)
                render()
                return@launch
            }
            when (receipt) {
                is ApiResult.Success -> {
                    when (receipt.value.operation.state) {
                        "succeeded", "refused" -> {
                            val state = receipt.value.operation.state
                            val refreshed = repository.paneSnapshot(scope, actor)
                            if (!presentationCurrent(generation, actor)) return@launch
                            if (!repository.isCurrent(actor)) {
                                busy = false
                                notice.text = getString(R.string.organization_scope_changed)
                                render()
                                return@launch
                            }
                            if (refreshed is ApiResult.Success) snapshot = refreshed.value
                            clearUncertain()
                            notice.text = getString(if (state == "succeeded") R.string.organization_succeeded else R.string.organization_refused)
                        }
                        else -> notice.text = getString(R.string.organization_unknown_notice)
                    }
                }
                is ApiResult.Failure -> showReconcileAcknowledgement()
                is ApiResult.NotModified -> notice.text = getString(R.string.organization_unknown_notice)
            }
            busy = false
            render()
        }
    }

    private fun showReconcileAcknowledgement() {
        val generation = presentationGeneration
        val actor = context ?: return
        val requestId = uncertainRequestId ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.organization_reconcile_title)
            .setMessage(withOwner(getString(R.string.organization_reconcile_message)))
            .setPositiveButton(R.string.organization_reconcile_done) { _, _ ->
                if (!presentationCurrent(generation, actor) || uncertainRequestId != requestId) return@setPositiveButton
                clearUncertain()
                notice.text = getString(R.string.organization_ready)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showOwned()
    }

    private fun paneEffectSummary(effects: JsonObject, fallbackCount: Int? = null): String {
        val panes = effects["panes"] as? JsonArray
        val labels = panes?.mapNotNull { (it as? JsonObject)?.get("label") as? JsonPrimitive }?.mapNotNull { it.contentOrNull }.orEmpty()
        val count = labels.size.takeIf { it > 0 } ?: fallbackCount ?: 0
        val names = labels.joinToString("\n• ")
        return if (names.isBlank()) getString(R.string.organization_process_count, count)
        else getString(R.string.organization_process_list, count, names)
    }

    private fun stringArray(value: kotlinx.serialization.json.JsonElement?): List<String> =
        (value as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    private fun capabilityAvailable(name: String): Boolean = capabilities[name] == true &&
        // These are legacy mux verbs too; the reviewed flow also needs the new runtime identity
        // witness, represented by the schema-gated organization capability.
        (name !in setOf("renameTab", "closeTab") || capabilities["workspaceRename"] == true)
    private fun supports(name: String): Boolean = capabilityAvailable(name) && uncertainRequestId == null
    private fun button(label: Int, capability: String? = null, disabled: Boolean = false, allowUnknown: Boolean = false, onClick: () -> Unit): MaterialButton =
        MaterialButton(this).apply {
            text = getString(label)
            textSize = 12f
            minHeight = dp(48)
            isAllCaps = false
            isEnabled = !busy && !disabled && (uncertainRequestId == null || allowUnknown) && (capability == null || capabilityAvailable(capability)) && (!allowUnknown || this@OrganizeSpacesActivity.context?.let(repository::isCurrent) == true)
            setOnClickListener { if (presentationActive) onClick() }
        }
    private fun promptRename(current: String, onSubmit: (String) -> Unit) {
        val generation = presentationGeneration
        val actor = context
        val input = EditText(this).apply {
            isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(current)
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(128))
            setSelection(text?.length ?: 0)
        }
        AlertDialog.Builder(this).setTitle(R.string.organization_rename_title).setView(input)
            .setPositiveButton(R.string.organization_save) { _, _ ->
                if (!presentationCurrent(generation, actor)) {
                    notice.text = getString(R.string.organization_scope_changed)
                } else input.text.toString().takeIf { it.isNotBlank() }?.let(onSubmit)
            }
            .setNegativeButton(android.R.string.cancel, null).showOwned(input)
    }

    private fun AlertDialog.Builder.showOwned(body: View? = null) {
        val dialog = create()
        val actor = this@OrganizeSpacesActivity.context
        val lease = modalLease?.takeIf { it.current() } ?: WorktreeUiLease(this@OrganizeSpacesActivity, repository, actor).also { modalLease = it }
        if (!presentationCurrent(presentationGeneration, actor)) lease.close()
        modalDialog?.takeIf { it.isShowing }?.let(lease::handoff)
        if (!lease.bind(dialog, body)) return
        modalDialog = dialog
        dialog.show()
    }

    private fun renderStatusButton() {
        if (uncertainRequestId == null) return
        val control = button(R.string.organization_check_outcome, allowUnknown = true, onClick = ::reconcileUnknown)
        rows.addView(control, fullWidth())
    }
    private fun fullWidth() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    private fun weightWidth() = LinearLayout.LayoutParams(0, dp(48), 1f).also { it.setMarginEnd(dp(4)) }
    private fun withOwner(message: String): String = destination.ownerDisplayName?.let { "$message\n\nServer: $it" } ?: message
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val EXTRA_HOST = "organization_host"
        private const val EXTRA_SESSION = "organization_session"
        private const val EXTRA_VIEW_ALL = "organization_view_all"
        private const val STATE_UNCERTAIN_ID = "organization_uncertain_request"
        private const val STATE_UNCERTAIN_OWNER = "organization_uncertain_owner"
        private const val STATE_UNCERTAIN_STAMPED = "organization_uncertain_stamped"
        private const val STATE_UNCERTAIN_SERVER = "organization_uncertain_server"
        private const val STATE_UNCERTAIN_INCARNATION = "organization_uncertain_incarnation"
        private const val STATE_UNCERTAIN_HOST = "organization_uncertain_host"
        private const val STATE_UNCERTAIN_SESSION = "organization_uncertain_session"
        private const val STATE_UNCERTAIN_VIEW_ALL = "organization_uncertain_view_all"
        fun intent(context: Context, scope: Scope): Intent = Intent(context, OrganizeSpacesActivity::class.java).apply {
            putExtra(EXTRA_HOST, scope.host)
            putExtra(EXTRA_SESSION, scope.session)
            putExtra(EXTRA_VIEW_ALL, scope.viewAll)
        }
    }
}
