package com.lateapex.collie.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.text.InputFilter
import android.text.InputType
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.IdRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.lateapex.collie.R
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.DeviceRecord
import com.lateapex.collie.network.DevicesResponse
import com.lateapex.collie.network.NotifyPreferences
import com.lateapex.collie.network.NotifyPreferencesPatch
import com.lateapex.collie.network.CacheWatchListResponse
import com.lateapex.collie.network.CrewStatusResponse
import com.lateapex.collie.network.UpdateCheckResponse
import java.text.DateFormat
import java.util.Date
import java.util.WeakHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal data class SettingsConnectionPresentation(
    val bridge: String,
    val connected: Boolean,
    val deviceAccess: String?,
    val serverBuild: String?,
)

internal object SettingsConnectionModel {
    fun bridgeConnected(snapshotBridge: String?): Boolean = snapshotBridge == "connected"
}

/** One global in-flight gate for the server-mutating controls on Settings. The remembered value is
 * each control's legitimate baseline, so leaving busy never enables a capability-gated control. */
internal class SettingsMutationControlGate {
    private val controls = WeakHashMap<View, Boolean>()
    var busy: Boolean = false
        private set

    fun <T : View> register(view: T, enabled: Boolean): T {
        controls[view] = enabled
        view.isEnabled = enabled && !busy
        return view
    }

    fun setBusy(value: Boolean) {
        busy = value
        controls.entries.forEach { (view, enabled) -> view.isEnabled = enabled && !value }
    }

    fun clear() { controls.clear(); busy = false }
}

/** A server switch is controlled state: a tap dispatches the proposed value but paints the last
 * server value until refresh confirms it. */
internal object SettingsControlledSwitch {
    fun handleChange(
        button: CompoundButton,
        renderedValue: Boolean,
        mutationsBusy: Boolean,
        onChange: (Boolean) -> Unit,
    ) {
        val proposed = button.isChecked
        if (proposed == renderedValue) return
        button.isChecked = renderedValue
        if (!mutationsBusy && button.isEnabled) onChange(proposed)
    }
}

/** Server-backed Settings cards. Reads are parallel; every mutation has one visible busy owner. */
internal class SettingsServerControls(
    private val activity: SettingsActivity,
    private val repository: CollieRepository,
    private val onConnection: (SettingsConnectionPresentation) -> Unit,
    private val onSpeechCapability: (Boolean) -> Unit,
    focusDevices: Boolean = false,
    private val onRevealDevices: (card: View, focusTarget: View?) -> Unit = { _, _ -> },
) : DefaultLifecycleObserver {
    private lateinit var parent: LinearLayout
    private lateinit var devicesCard: LinearLayout
    private lateinit var devicesDescription: TextView
    private var pairingCard: LinearLayout? = null
    private var pairingHost: LinearLayout? = null
    private var bridgeSaysUnpaired = false
    private lateinit var notifyCard: LinearLayout
    private lateinit var snoozeCard: LinearLayout
    private lateinit var cacheWatchCard: LinearLayout
    private lateinit var cacheWatchRows: LinearLayout
    private lateinit var updateSummary: TextView
    private lateinit var packCard: LinearLayout
    private lateinit var packSummary: TextView
    private lateinit var status: TextView
    private val mutationGate = SettingsMutationControlGate()
    private var importedRetirement: AutoCloseable? = null
    private var revokeConfirming: String? = null
    private var devicesRevealPending = focusDevices
    private var refreshing = false
    private var presentationActor: ScopedReadContext? = null
    private var presentationCaptured = false
    private var presentationGeneration = 0L
    private var presentationActive = true
    private var needsRebind = false
    private var destroyed = false

    private fun presentationCurrent(generation: Long = presentationGeneration,
        actor: ScopedReadContext? = presentationActor): Boolean = !destroyed && presentationActive &&
        generation == presentationGeneration && actor != null && actor === presentationActor && repository.isCurrent(actor)

    private fun scrubView(view: View) {
        view.contentDescription = null
        view.setOnClickListener(null)
        if (view is CompoundButton) view.setOnCheckedChangeListener(null)
        if (view is TextView) { view.text = ""; view.hint = "" }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) scrubView(view.getChildAt(index))
            view.removeAllViews()
        }
    }

    private fun clearChildren(view: ViewGroup) {
        for (index in 0 until view.childCount) scrubView(view.getChildAt(index))
        view.removeAllViews()
    }

    /** GUI acknowledgment runs after repository admission has been released. Scrub detached rows
     * too, so a retained old button or EditText cannot keep private copies or callbacks. */
    private fun clearPrivateCopies() {
        presentationGeneration++
        presentationActive = false
        refreshing = false
        parent.removeCallbacks(poll)
        scrubView(parent)
        pairingHost?.takeIf { it !== parent }?.let(::scrubView)
        revokeConfirming = null; pairingCard = null
        bridgeSaysUnpaired = false; devicesRevealPending = false
        mutationGate.clear()
        onConnection(SettingsConnectionPresentation(text(R.string.settings_parity_bridge_connecting), false,
            text(R.string.settings_parity_unknown), null))
        onSpeechCapability(false)
    }
    private val poll = object : Runnable {
        override fun run() {
            refresh()
            schedulePollIfConnected()
        }
    }

    /**
     * [pairingHost] sits above every other card: an unpaired phone's next step is the code
     * field, not a scroll past Appearance, Text size and Haptics (A.9; S25 Ultra 2026-09-10).
     */
    fun bind(parent: LinearLayout, pairingHost: LinearLayout = parent) {
        this.parent = parent
        if (!presentationCaptured) {
            presentationCaptured = true
            presentationActor = repository.readContext()
        }
        clearChildren(parent)
        if (pairingHost !== parent) clearChildren(pairingHost)
        this.pairingHost = pairingHost
        pairingCard = null
        if (needsPairing()) {
            ensurePairingCard()
            if (devicesRevealPending) {
                onRevealDevices(pairingCard!!, pairingCard)
                devicesRevealPending = false
            }
        }
        notifyCard = card().also {
            it.id = R.id.settings_parity_notify_card
            it.addView(header(
                text(R.string.settings_notify_title),
                text(R.string.settings_notify_description),
                R.drawable.ic_composer_quick,
            ))
            addNotifyRows(it, null)
            parent.addView(it)
        }
        cacheWatchCard = card().also {
            it.id = R.id.settings_cache_watch_card
            it.addView(header(
                text(R.string.settings_cache_watches_title),
                text(R.string.settings_cache_watches_description),
                R.drawable.ic_history_info,
            ))
            cacheWatchRows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            it.addView(divider())
            it.addView(cacheWatchRows)
            renderCacheWatchList(null)
            parent.addView(it)
        }
        snoozeCard = card().also {
            it.id = R.id.settings_parity_snooze_card
            it.addView(header(
                text(R.string.settings_snooze_title),
                text(R.string.settings_snooze_description),
                R.drawable.ic_history_info,
            ))
            renderSnooze(it, null)
            parent.addView(it)
        }
        parent.addView(navigationCard(
            title = text(R.string.updates_title),
            description = text(R.string.settings_updates_description),
            buttonId = R.id.settings_updates_button,
            activityClass = UpdatesActivity::class.java,
        ).also {
            it.id = R.id.settings_parity_updates_card
            updateSummary = it.findViewWithTag(SUMMARY_TAG)
        })
        devicesCard = card().also {
            it.id = R.id.settings_parity_devices_card
            it.isFocusable = true
            it.isFocusableInTouchMode = true
            val heading = header(
                text(R.string.settings_devices_title),
                text(R.string.settings_devices_description),
                R.drawable.ic_history_user,
            )
            devicesDescription = (heading.getChildAt(1) as LinearLayout).getChildAt(1) as TextView
            it.addView(heading)
            // An empty setup lane still presents the inert device-list surface. Rendering a
            // fetched result replaces it; its presence grants no read or mutation actor.
            it.addView(LinearLayout(activity).apply {
                id = R.id.settings_devices_list
                orientation = LinearLayout.VERTICAL
            })
            parent.addView(it)
        }
        if (devicesRevealPending) {
            // A QR arrival scrolls now but the pair form's name field only exists when the phone is
            // unpaired; a read-only-banner arrival focuses the devices card itself, matching the web
            // fragment route.
            onRevealDevices(devicesCard, devicesCard)
            devicesRevealPending = false
        }
        packCard = navigationCard(
            title = text(R.string.settings_pack_title),
            description = text(R.string.settings_pack_description),
            buttonId = R.id.settings_pack_button,
            activityClass = PackActivity::class.java,
        ).also { packSummary = it.findViewWithTag(SUMMARY_TAG) }
        packCard.id = R.id.settings_parity_pack_card
        packCard.visibility = View.GONE
        parent.addView(packCard)
        status = TextView(activity).apply {
            textSize = 12f
            setTextColor(color(R.color.collie_muted))
            setPadding(dp(4), dp(8), dp(4), 0)
            isVisible = false
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        parent.addView(status)
        if (importedRetirement == null) importedRetirement = presentationActor?.let { actor ->
            repository.onFilesActorRetired(actor) { withMainCustodyAck { clearPrivateCopies() } }
        }
        activity.lifecycle.addObserver(this)
    }

    fun refresh() {
        activity.lifecycleScope.launch { refreshNow() }
    }

    override fun onStart(owner: LifecycleOwner) {
        if (destroyed) return
        if (presentationActor == null || presentationActor?.let(repository::isCurrent) == true) {
            presentationActive = true
            if (needsRebind) { needsRebind = false; bind(parent, pairingHost ?: parent) }
        } else if (presentationActor != null) {
            clearPrivateCopies()
            return
        }
        needsRebind = false
        parent.removeCallbacks(poll)
        refresh()
        schedulePollIfConnected()
    }

    override fun onStop(owner: LifecycleOwner) {
        clearPrivateCopies()
        needsRebind = true
    }

    override fun onDestroy(owner: LifecycleOwner) {
        importedRetirement?.close()
        importedRetirement = null
        destroyed = true
        clearPrivateCopies()
        owner.lifecycle.removeObserver(this)
    }

    private suspend fun refreshNow() {
        val actor = presentationActor ?: return
        val generation = presentationGeneration
        if (refreshing || !presentationCurrent(generation, actor)) return
        refreshing = true
        try {
            showStatus(text(R.string.settings_refreshing))
            coroutineScope {
                val devices = async { repository.devices(actor) }
                val prefs = async { repository.notificationPreferences(actor) }
                val cacheWatches = async { repository.cacheWatchList(actor) }
                val snapshot = async { repository.snapshot(actor.requestScope, actor) }
                val update = async { repository.updateState(actor) }
                val pack = async { repository.crew(actor) }
                val config = async { repository.config(actor.requestScope, actor) }
                val health = async { repository.health(actor) }
                val snapshotResult = snapshot.await()
                val devicesResult = devices.await()
                val prefsResult = prefs.await()
                val watchesResult = cacheWatches.await()
                val updateResult = update.await()
                val packResult = pack.await()
                val configResult = config.await()
                val healthResult = health.await()
                if (!presentationCurrent(generation, actor)) return@coroutineScope
                renderDevices(devicesResult, repository.writesAllowed())
                renderNotify(prefsResult)
                renderCacheWatchList(watchesResult)
                val snoozedUntil = (snapshotResult as? ApiResult.Success)?.value?.notifications?.snoozedUntil
                renderSnooze(snoozeCard, snoozedUntil)
                renderUpdate(updateResult)
                renderPack(packResult)
                val snapshotValue = (snapshotResult as? ApiResult.Success)?.value
                val device = snapshotValue?.device
                val access = device?.let {
                    when {
                        !it.enforced -> text(R.string.settings_parity_access_not_enforced)
                        it.authorized && it.device != null -> text(R.string.settings_parity_access_full_named, it.device)
                        it.authorized -> text(R.string.settings_parity_access_full_local)
                        it.device != null -> text(R.string.settings_parity_access_read_only_named, it.device)
                        else -> text(R.string.settings_parity_access_read_only)
                    }
                }
                val healthValue = (healthResult as? ApiResult.Success)?.value
                val bridgeConnected = SettingsConnectionModel.bridgeConnected(snapshotValue?.bridge)
                onConnection(SettingsConnectionPresentation(
                    bridge = when {
                        bridgeConnected -> text(R.string.settings_parity_bridge_connected)
                        repository.connection.value != null -> text(R.string.settings_parity_bridge_offline)
                        else -> text(R.string.settings_parity_bridge_connecting)
                    },
                    connected = bridgeConnected,
                    deviceAccess = access,
                    serverBuild = (snapshotResult as? ApiResult.Success)?.buildId
                        ?: (healthResult as? ApiResult.Success)?.buildId
                        ?: healthValue?.version,
                ))
                onSpeechCapability((configResult as? ApiResult.Success)?.value?.stt != null)
                showStatus(null)
            }
        } finally {
            if (generation == presentationGeneration) refreshing = false
        }
    }

    private fun unpaired(): Boolean = repository.connection.value?.isPaired == false

    private fun addNotifyRows(card: LinearLayout, prefs: NotifyPreferences?) {
        while (card.childCount > 1) {
            scrubView(card.getChildAt(card.childCount - 1)); card.removeViewAt(card.childCount - 1)
        }
        val rows = listOf(
            Triple(R.id.settings_notify_blocked_switch, text(R.string.settings_notify_needs_input), prefs?.blocked),
            Triple(R.id.settings_notify_done_switch, text(R.string.settings_notify_finished), prefs?.done),
            Triple(R.id.settings_notify_updates_switch, text(R.string.settings_notify_updates), prefs?.updates),
            Triple(R.id.settings_notify_machines_switch, text(R.string.settings_notify_machines), prefs?.machines),
            Triple(R.id.settings_notify_cache_switch, text(R.string.settings_notify_cache), prefs?.cache),
        )
        rows.forEachIndexed { index, (id, label, checked) ->
            if (index == 0) card.addView(divider())
            card.addView(switchRow(id, label, checked ?: false, prefs != null) { next ->
                val patch = when (id) {
                    R.id.settings_notify_blocked_switch -> NotifyPreferencesPatch(blocked = next)
                    R.id.settings_notify_done_switch -> NotifyPreferencesPatch(done = next)
                    R.id.settings_notify_updates_switch -> NotifyPreferencesPatch(updates = next)
                    R.id.settings_notify_machines_switch -> NotifyPreferencesPatch(machines = next)
                    else -> NotifyPreferencesPatch(cache = next)
                }
                mutate(text(R.string.settings_notify_updating)) { actor -> repository.setNotificationPreferences(patch, actor) }
            })
            if (index < rows.lastIndex) card.addView(divider())
        }
    }

    private fun renderNotify(result: ApiResult<NotifyPreferences>) {
        val serverOff = result is ApiResult.Failure && result.error is ApiFailure.Http && result.error.status == 404
        notifyCard.isVisible = !serverOff
        snoozeCard.isVisible = !serverOff
        addNotifyRows(notifyCard, (result as? ApiResult.Success)?.value)
        if (result is ApiResult.Failure) {
            showStatus(errorText(text(R.string.settings_notify_subject), result.error), error = true)
        }
    }

    internal fun renderCacheWatchList(result: ApiResult<CacheWatchListResponse>?) {
        clearChildren(cacheWatchRows)
        when (result) {
            null -> cacheWatchRows.addView(message(text(R.string.settings_cache_watches_loading)))
            is ApiResult.Failure -> {
                val http = result.error as? ApiFailure.Http
                cacheWatchRows.addView(message(text(if (http?.status == 404) {
                    R.string.settings_cache_watches_unsupported
                } else R.string.settings_cache_watches_failed)))
            }
            is ApiResult.NotModified -> cacheWatchRows.addView(message(text(R.string.settings_cache_watches_failed)))
            is ApiResult.Success -> {
                val entries = result.value.entries
                if (entries.isEmpty()) {
                    cacheWatchRows.addView(message(text(R.string.settings_cache_watches_empty)))
                } else entries.forEach { entry ->
                    val address = CacheWatchListPresenter.address(entry)
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(6), dp(12), dp(6))
                    }
                    if (address != null) {
                        val target = listOfNotNull(entry.host, entry.session).joinToString(" · ")
                        row.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                            text = listOf(entry.label, target).filter(String::isNotBlank).joinToString(" · ")
                            isAllCaps = false
                            minHeight = dp(48)
                            contentDescription = text(R.string.settings_cache_watches_open, entry.label)
                            setOnClickListener {
                                if (!presentationCurrent()) return@setOnClickListener
                                activity.startActivity(activity.putOnServerDestination(Intent(activity, PaneActivity::class.java).apply {
                                    putExtra(PaneActivity.EXTRA_PANE_ID, address.paneId)
                                    putExtra(PaneActivity.EXTRA_HOST, address.scope.host)
                                    putExtra(PaneActivity.EXTRA_SESSION, address.scope.session)
                                    putExtra(PaneActivity.EXTRA_TITLE, entry.label)
                                }, NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = address.paneId)))
                            }
                        })
                    } else {
                        row.addView(message(text(R.string.settings_cache_watches_orphan, entry.label)))
                    }
                    row.addView(actionButton(
                        View.generateViewId(),
                        text(R.string.settings_cache_watches_forget),
                    ) {
                        mutate(
                            progress = text(R.string.settings_cache_watches_forgetting),
                            target = status,
                            onSuccess = { refresh() },
                            action = { actor -> repository.forgetCacheWatch(entry.id, actor) },
                        )
                    })
                    cacheWatchRows.addView(row)
                    if (entry != entries.last()) cacheWatchRows.addView(divider())
                }
            }
        }
    }

    private fun renderSnooze(card: LinearLayout, until: Long?) {
        while (card.childCount > 1) {
            scrubView(card.getChildAt(card.childCount - 1)); card.removeViewAt(card.childCount - 1)
        }
        card.addView(divider())
        val active = until != null && until > System.currentTimeMillis()
        card.addView(TextView(activity).apply {
            text = if (active) {
                text(R.string.settings_snoozed_until, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(until!!)))
            } else {
                text(R.string.settings_notifications_active)
            }
            textSize = 12f
            setTextColor(color(R.color.collie_muted))
            setPadding(dp(16), dp(10), dp(16), dp(6))
        })
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), 0, dp(12), dp(12))
        }
        if (active) {
            actions.addView(actionButton(R.id.settings_snooze_resume, text(R.string.settings_snooze_resume)) {
                mutate(text(R.string.settings_snooze_resuming)) { actor -> repository.setNotificationSnooze(null, actor) }
            })
        } else {
            listOf(
                Triple(R.id.settings_snooze_30, text(R.string.settings_snooze_30), 30L),
                Triple(R.id.settings_snooze_60, text(R.string.settings_snooze_60), 60L),
                Triple(R.id.settings_snooze_240, text(R.string.settings_snooze_240), 240L),
            ).forEach { (id, label, minutes) ->
                actions.addView(actionButton(id, label) {
                    mutate(text(R.string.settings_snoozing_notifications)) { actor ->
                        repository.setNotificationSnooze(System.currentTimeMillis() + minutes * 60_000, actor)
                    }
                }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
            }
        }
        card.addView(actions)
    }

    /**
     * The phone needs pairing when it holds no token, or when the bridge's device list names no
     * current device for it: a token revoked from the CLI is still stored on the phone, and the
     * pre-plan Settings offered the form in that case too (NativeInteractionTest, 2026-09-10).
     */
    private fun needsPairing(): Boolean = unpaired() || bridgeSaysUnpaired

    /** Builds the pairing card at the top of the page the first time it is needed. */
    private fun ensurePairingCard(): View {
        pairingCard?.let { return it }
        val view = card().also {
            it.id = R.id.settings_parity_pairing_card
            it.addView(header(text(R.string.settings_pair_phone), text(R.string.settings_phone_not_paired), R.drawable.ic_history_user))
            it.addView(divider())
            it.addView(actionButton(R.id.settings_pair_button, text(R.string.ms029_repair), primary = true) {
                activity.openSavedPairingReview()
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12)
            })
        }
        pairingCard = view
        (pairingHost ?: parent).addView(view, 0,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = activity.resources.getDimensionPixelSize(R.dimen.collie_card_gap)
            })
        return view
    }

    internal fun renderDevices(result: ApiResult<DevicesResponse>, writesAllowed: Boolean) {
        if (result is ApiResult.Success) bridgeSaysUnpaired = result.value.enforced && result.value.current == null
        if (needsPairing()) ensurePairingCard()
        pairingCard?.isVisible = needsPairing()
        while (devicesCard.childCount > 1) {
            scrubView(devicesCard.getChildAt(devicesCard.childCount - 1)); devicesCard.removeViewAt(devicesCard.childCount - 1)
        }
        devicesCard.addView(divider())
        val list = LinearLayout(activity).apply {
            id = R.id.settings_devices_list
            orientation = LinearLayout.VERTICAL
        }
        if (result !is ApiResult.Success) {
            devicesCard.addView(message(text(R.string.settings_devices_load_failed)))
            devicesCard.addView(list)
            return
        }
        val data = result.value
        devicesDescription.text = text(
            if (data.enforced) R.string.settings_parity_devices_enforced else R.string.settings_parity_devices_open,
        )
        devicesCard.addView(message(if (data.enforced) {
            data.current?.let { text(R.string.settings_paired_as, it) } ?: text(R.string.settings_phone_not_paired)
        } else {
            text(R.string.settings_enforcement_off)
        }))
        data.devices.forEach { device ->
            list.addView(deviceRow(device, writesAllowed))
            list.addView(divider())
        }
        devicesCard.addView(list)
    }

    private fun deviceRow(device: DeviceRecord, writesAllowed: Boolean): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(10), dp(8))
        }
        val meta = TextView(activity).apply {
            text = buildString {
                append(device.label)
                if (device.current) append(text(R.string.settings_this_device_suffix))
                append('\n').append(text(
                    R.string.settings_parity_device_meta,
                    relativeTime(device.createdAt),
                    relativeTime(device.lastSeenAt),
                ))
            }
            textSize = 13f
            setTextColor(color(R.color.collie_foreground))
        }
        row.addView(AppCompatImageView(activity).apply {
            setImageResource(R.drawable.ic_history_user)
            imageTintList = ColorStateList.valueOf(color(R.color.collie_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        row.addView(meta, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun revoke() {
            mutate(
                progress = text(R.string.settings_revoking, device.label),
                onSuccess = {
                    if (device.current && repository.credentialRetirementFailure != null) {
                        showStatus(text(R.string.pairing_storage_retained), error = true)
                    } else if (device.current) {
                        activity.startActivity(
                            Intent(activity, DashboardActivity::class.java).putExtra(DashboardActivity.EXTRA_LOCAL_HOME, true),
                        )
                        activity.finish()
                    } else {
                        refresh()
                    }
                },
            ) { actor -> repository.revokeDevice(device.label, actor) }
        }
        // The card is rebuilt on every refresh, so the row's confirm state is remembered by label:
        // a rebuilt row comes back still asking, instead of snapping back to "Revoke" a second
        // after the tap (S25 Ultra, 2026-09-10).
        fun renderChoice(confirming: Boolean) {
            revokeConfirming = if (confirming) device.label else revokeConfirming?.takeIf { it != device.label }
            clearChildren(controls)
            if (confirming) {
                controls.addView(actionButton(View.generateViewId(), text(R.string.settings_cancel)) { renderChoice(false) })
                controls.addView(actionButton(View.generateViewId(), text(
                    if (device.current) R.string.settings_unpair else R.string.settings_revoke,
                )) { revokeConfirming = null; revoke() }.apply { setTextColor(color(R.color.collie_destructive)) })
            } else {
                controls.addView(actionButton(
                    if (device.current) R.id.settings_device_current_action else View.generateViewId(),
                    text(if (device.current) R.string.settings_unpair else R.string.settings_revoke),
                    enabled = writesAllowed,
                ) { renderChoice(true) }.apply {
                    contentDescription = if (device.current) {
                        text(R.string.settings_unpair_title)
                    } else {
                        text(R.string.settings_revoke_title, device.label)
                    }
                })
            }
        }
        renderChoice(revokeConfirming == device.label)
        row.addView(controls)
        return row
    }

    private fun renderUpdate(result: ApiResult<UpdateCheckResponse>) {
        updateSummary.text = when (result) {
            is ApiResult.Success -> when {
                UpdateNativePresentation.hasActiveRun(result.value) -> text(R.string.settings_update_running)
                UpdateNativePresentation.dismissibleOfferVersion(result.value)?.let {
                    result.value.dismissedVersion == it
                } == true -> text(
                    R.string.settings_update_offer_dismissed,
                    UpdateNativePresentation.dismissibleOfferVersion(result.value).orEmpty(),
                )
                UpdateNativePresentation.dismissibleCrewVersion(result.value)?.let {
                    result.value.dismissedCrewVersion == it
                } == true -> text(
                    R.string.settings_update_crew_dismissed,
                    UpdateNativePresentation.dismissibleCrewVersion(result.value).orEmpty(),
                )
                UpdateNativePresentation.peersBehind(result.value) > 0 -> {
                    val count = UpdateNativePresentation.peersBehind(result.value)
                    activity.resources.getQuantityString(R.plurals.settings_update_peers_behind, count, count)
                }
                result.value.bridgeStale -> text(R.string.settings_update_restart_needed)
                result.value.releaseAvailable -> text(R.string.settings_update_available_short, result.value.latest.orEmpty())
                result.value.majorAvailable != null -> text(R.string.settings_update_available_short, result.value.majorAvailable)
                else -> text(R.string.updates_up_to_date)
            }
            else -> text(R.string.settings_update_unavailable)
        }
    }

    private fun renderPack(result: ApiResult<CrewStatusResponse>) {
        packCard.isVisible = result is ApiResult.Success
        packSummary.text = when (result) {
            is ApiResult.Success -> text(R.string.settings_pack_machines, result.value.crew.name, result.value.members.size)
            is ApiResult.Failure -> if (result.error is ApiFailure.Http && result.error.status == 404) {
                text(R.string.settings_pack_solo)
            } else {
                text(R.string.settings_pack_status_unavailable)
            }
            is ApiResult.NotModified -> text(R.string.settings_pack_unchanged)
        }
    }

    private fun navigationCard(
        title: String,
        description: String,
        @IdRes buttonId: Int,
        activityClass: Class<*>,
    ): LinearLayout = card().apply {
        val card = this
        val row = LinearLayout(activity).apply {
            id = buttonId
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            setPadding(dp(16), dp(12), dp(12), dp(12))
            setBackgroundResource(R.drawable.bg_settings_navigation_press)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (!presentationCurrent()) return@setOnClickListener
                val kind = if (activityClass == UpdatesActivity::class.java) NavigationTargetKind.SERVER_SETTINGS else NavigationTargetKind.CREW
                activity.startActivity(activity.putOnServerDestination(Intent(activity, activityClass), kind))
            }
        }
        row.addView(AppCompatImageView(activity).apply {
            setImageResource(
                if (activityClass == UpdatesActivity::class.java) R.drawable.ic_dashboard_update else R.drawable.ic_pack_network,
            )
            imageTintList = ColorStateList.valueOf(color(R.color.collie_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        row.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(activity).apply {
                text = title
                textSize = 16f
                setTextColor(color(R.color.collie_foreground))
            })
            addView(TextView(activity).apply {
                tag = SUMMARY_TAG
                text = description
                textSize = 14f
                setTextColor(color(R.color.collie_muted))
            })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(AppCompatImageView(activity).apply {
            setImageResource(R.drawable.ic_history_chevron_right)
            imageTintList = ColorStateList.valueOf(color(R.color.collie_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) })
        card.addView(row)
    }

    private fun <T> mutate(
        progress: String,
        target: TextView = status,
        onFailure: ((String) -> Unit)? = null,
        onSuccess: suspend (T) -> Unit = { refresh() },
        action: suspend (ScopedReadContext) -> ApiResult<T>,
    ) {
        val actor = presentationActor ?: return
        val generation = presentationGeneration
        if (mutationGate.busy || !presentationCurrent(generation, actor)) return
        mutationGate.setBusy(true)
        showStatus(progress, target = target)
        activity.lifecycleScope.launch {
            val result = try {
                if (!presentationCurrent(generation, actor)) return@launch
                action(actor)
            } finally {
                if (generation == presentationGeneration) mutationGate.setBusy(false)
            }
            if (!presentationCurrent(generation, actor)) return@launch
            when (result) {
                is ApiResult.Success -> onSuccess(result.value)
                is ApiResult.Failure -> {
                    val message = errorText(text(R.string.settings_change), result.error)
                    if (onFailure != null) onFailure(message) else showStatus(message, error = true, target = target)
                }
                is ApiResult.NotModified -> refresh()
            }
        }
    }

    private fun switchRow(@IdRes id: Int, label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(6), dp(12), dp(6))
        }
        row.addView(TextView(activity).apply {
            text = label
            textSize = 14f
            setTextColor(color(R.color.collie_foreground))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(mutationGate.register(MaterialSwitch(activity).apply {
            this.id = id
            isChecked = checked
            contentDescription = label
            // Server preferences are controlled state. Keep the rendered value until the refresh
            // following a successful mutation; this prevents a rejected request looking applied.
            setOnCheckedChangeListener { button, _ ->
                SettingsControlledSwitch.handleChange(button, checked, mutationGate.busy, onChange)
            }
        }, enabled))
        return row
    }

    private fun card() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_pane_card)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
        }
    }

    private fun header(title: String, description: String, iconRes: Int) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.TOP
        setPadding(dp(16), dp(14), dp(16), dp(12))
        addView(AppCompatImageView(activity).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(color(R.color.collie_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CollieHeadingTextView(activity).apply {
                text = title
                textSize = 16f
                setTextColor(color(R.color.collie_foreground))
            })
            addView(TextView(activity).apply {
                text = description
                textSize = 14f
                setTextColor(color(R.color.collie_muted))
            })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun message(value: String) = TextView(activity).apply {
        text = value
        textSize = 12f
        setTextColor(color(R.color.collie_muted))
        setPadding(dp(16), dp(10), dp(16), dp(10))
    }

    /**
     * [primary] draws the theme's filled button: the one the setup screen uses for "Pair and
     * connect", so the same action looks the same in both places (B.4; S25 Ultra 2026-09-10).
     */
    private fun actionButton(
        @IdRes id: Int,
        label: String,
        enabled: Boolean = true,
        primary: Boolean = false,
        action: () -> Unit,
    ) =
        mutationGate.register((
            if (primary) MaterialButton(activity)
            else MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        ).apply {
            this.id = id
            text = label
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { if (!mutationGate.busy && presentationCurrent()) action() }
        }, enabled)

    private fun divider() = View(activity).apply {
        setBackgroundColor(color(R.color.collie_border))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun showStatus(message: String?, error: Boolean = false, target: TextView = status) {
        target.text = message.orEmpty()
        target.isVisible = message != null
        target.setTextColor(color(if (error) R.color.collie_error else R.color.collie_muted))
    }

    private fun errorText(subject: String, failure: ApiFailure) = activity.getString(
        R.string.error_subject,
        subject,
        MainViewModel.describe(activity.resources, failure),
    )
    private fun color(id: Int) = ContextCompat.getColor(activity, id)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private fun text(@androidx.annotation.StringRes resource: Int, vararg args: Any): String =
        activity.getString(resource, *args)
    private fun relativeTime(value: Long): String = DateUtils.getRelativeTimeSpanString(
        value,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()

    private fun schedulePollIfConnected() {
        if (presentationCurrent()) parent.postDelayed(poll, SETTINGS_POLL_MS)
    }

    private companion object {
        const val SUMMARY_TAG = "settings-summary"
        const val SETTINGS_POLL_MS = 5_000L
    }
}
