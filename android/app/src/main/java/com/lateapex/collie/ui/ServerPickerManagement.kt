package com.lateapex.collie.ui

import android.content.Context
import android.content.DialogInterface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.R
import com.lateapex.collie.data.FieldUpdate
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerMetadataPatch
import com.lateapex.collie.data.ServerRegistryCapture
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.ServerRegistryStore
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.data.SavedServerRemovalStatus
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.ServerId
import java.net.URI
import java.util.concurrent.CompletionStage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Result boundary for a production selection controller; success means durable commit completed. */
internal data class PickerSelectionSnapshot(val selection: DashboardSelection, val revision: Long) {
    init { require(revision >= 0) }
}

internal sealed interface PickerSelectionCommit {
    data class Committed(val selection: DashboardSelection, val revision: Long) : PickerSelectionCommit
    data object Failed : PickerSelectionCommit
}

internal data class ServerRemovalUiOutcome(
    val retirement: SavedServerRemovalResult,
)

/**
 * Saved-server picker and metadata controls. Persistence and routing cross their durable store seams.
 */
internal class ServerPickerManagement(
    private val context: Context,
    private val registry: ServerRegistryStore,
    private val observeSelection: (observer: (PickerSelectionSnapshot) -> Unit) -> AutoCloseable,
    private val onSelectionRequested: (Long, DashboardSelection) -> CompletionStage<PickerSelectionCommit>,
    private val onSelectionCommitted: (DashboardSelection, Long) -> Unit = { _, _ -> },
    private val onAddServerRequested: (expectedNavigationRevision: Long) -> Unit,
    private val onRepairServerRequested: (record: ServerRegistryRecord, expectedNavigationRevision: Long) -> Unit,
    private val canMove: (expectedOrder: List<ServerId>, desiredOrder: List<ServerId>, registryRevision: Long) -> Boolean,
    private val onMoveRequested: (expectedOrder: List<ServerId>, desiredOrder: List<ServerId>, registryRevision: Long) -> com.lateapex.collie.data.RegistryOrderResult,
    private val readPendingRemovals: () -> List<SavedServerRemovalStatus> = { emptyList() },
    private val onRemovalConfirmed: (ServerRegistryRecord, Long) -> CompletionStage<ServerRemovalUiOutcome> = { record, _ ->
        CompletableFuture.completedFuture(ServerRemovalUiOutcome(SavedServerRemovalResult.StorageUnavailable(record.serverId)))
    },
    private val onRemovalRetry: (String) -> CompletionStage<ServerRemovalUiOutcome> = {
        CompletableFuture.completedFuture(ServerRemovalUiOutcome(SavedServerRemovalResult.StorageUnavailable(null)))
    },
    private val onRemovalPublished: (ServerRemovalUiOutcome) -> Unit = {},
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val mutations = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "collie-server-metadata").apply { isDaemon = true }
    }

    private var observer: AutoCloseable? = null
    private var selectionObserver: AutoCloseable? = null
    private var activeSheet: CollieBottomSheetDialog? = null
    private var activeChildDialog: AlertDialog? = null
    private var activeChildView: View? = null
    private var childGeneration = 0L
    private var activeRows: LinearLayout? = null
    private var presentationEpoch = 0L
    private var closed = false
    private var activeSelection: PickerSelectionSnapshot? = null
    private var selectionRevisionHighWater = -1L
    private var selectionAtHighWater: com.lateapex.collie.domain.DashboardSelection? = null
    private var selectionReadFailed = false
    private var capture: ServerRegistryCapture? = null
    private var captureFailed = false
    private var registryRevisionHighWater = -1L
    private val removalRequests = mutableSetOf<String>()

    fun showPicker() = openPresentation(manage = false)

    fun showManageServers() = openPresentation(manage = true)

    private fun openPresentation(manage: Boolean) {
        if (closed) return
        val epoch = nextPresentationEpoch()
        capture = null
        captureFailed = false
        selectionReadFailed = false
        activeSelection = null
        val list = column()
        activeRows = list

        val dialog = CollieBottomSheetDialog(
            context,
            context.getString(if (manage) R.string.ms029_manage_title else R.string.ms029_servers_title),
            initiallyExpanded = manage,
        )
        activeSheet = dialog
        dialog.setSheetContent(ScrollView(context).apply { isFillViewport = true; addView(list) })
        dialog.setOnDismissListener {
            scrubView(list)
            if (isCurrent(epoch) && activeSheet === dialog) {
                invalidatePresentation(epoch)
            }
        }
        render(list, epoch, manage, allowBeforeShow = true)
        dialog.show()
        startObserving(epoch, list, manage)
    }

    private fun nextPresentationEpoch(): Long {
        presentationEpoch++
        removalRequests.clear()
        val oldObserver = observer
        observer = null
        runCatching { oldObserver?.close() }
        runCatching { selectionObserver?.close() }
        selectionObserver = null
        dismissChildAndScrub()
        activeRows?.let(::scrubView)
        activeRows = null
        capture = null
        activeSelection = null
        val oldSheet = activeSheet
        activeSheet = null
        oldSheet?.dismiss()
        return presentationEpoch
    }

    private fun invalidatePresentation(epoch: Long) {
        if (!isCurrent(epoch)) return
        presentationEpoch++
        runCatching { observer?.close() }
        observer = null
        runCatching { selectionObserver?.close() }
        selectionObserver = null
        dismissChildAndScrub()
        activeRows?.let(::scrubView)
        activeRows = null
        capture = null
        activeSelection = null
        activeSheet = null
    }

    private fun startObserving(epoch: Long, list: LinearLayout, manage: Boolean) {
        if (!isLivePresentation(epoch)) return
        // Fail closed on an unreadable current capture. The store observer may later deliver a
        // committed value, but a fabricated/default selection is never inferred here.
        refreshCapture(epoch, list, manage)
        try {
            val navigationObserver = observeSelection { next ->
                main.post {
                    if (!isLivePresentation(epoch)) return@post
                    if (acceptSelection(next)) {
                        selectionReadFailed = false
                        render(list, epoch, manage)
                    }
                }
            }
            if (!isLivePresentation(epoch)) navigationObserver.close() else selectionObserver = navigationObserver
        } catch (_: Exception) {
            if (isLivePresentation(epoch)) { selectionReadFailed = true; render(list, epoch, manage) }
        }
        try {
            val registered = registry.observe { next ->
                main.post {
                    if (!isLivePresentation(epoch)) return@post
                    if (acceptCapture(next, allowSameRevision = false)) {
                        captureFailed = false
                        render(list, epoch, manage)
                    }
                }
            }
            if (!isLivePresentation(epoch)) registered.close() else observer = registered
        } catch (_: Exception) {
            if (isLivePresentation(epoch)) {
                captureFailed = true
                capture = null
                render(list, epoch, manage)
            }
        }
    }

    private fun refreshCapture(epoch: Long, list: LinearLayout, manage: Boolean) {
        if (!isLivePresentation(epoch)) return
        try {
            val next = registry.capture()
            if (acceptCapture(next, allowSameRevision = true)) {
                captureFailed = false
            } else {
                capture = null
                captureFailed = true
            }
        } catch (_: Exception) {
            capture = null
            captureFailed = true
        }
        render(list, epoch, manage)
    }

    private fun acceptSelection(next: PickerSelectionSnapshot): Boolean {
        if (next.revision < selectionRevisionHighWater) return false
        if (next.revision == selectionRevisionHighWater) {
            if (selectionAtHighWater != next.selection || activeSelection != null) return false
            // A new presentation clears its local snapshot but retains the revision fence. The
            // exact durable tuple may initialize that presentation once; later duplicates do
            // not repaint or dismiss its child controls.
            activeSelection = next
            return true
        }
        selectionRevisionHighWater = next.revision
        selectionAtHighWater = next.selection
        activeSelection = next
        return true
    }

    private fun confirmsCurrentSelection(next: PickerSelectionSnapshot): Boolean =
        next.revision == selectionRevisionHighWater &&
            selectionAtHighWater == next.selection &&
            activeSelection == next

    private fun acceptCapture(next: ServerRegistryCapture, allowSameRevision: Boolean): Boolean {
        if (next.registryRevision < registryRevisionHighWater) return false
        if (!allowSameRevision && next.registryRevision <= registryRevisionHighWater) return false
        if (allowSameRevision && next.registryRevision == registryRevisionHighWater && capture != null) {
            capture = next
            return true
        }
        capture = next
        registryRevisionHighWater = maxOf(registryRevisionHighWater, next.registryRevision)
        return true
    }

    private fun render(list: LinearLayout, epoch: Long, manage: Boolean, allowBeforeShow: Boolean = false) {
        if (!isCurrent(epoch) || !allowBeforeShow && !isLivePresentation(epoch)) return
        dismissChildAndScrub()
        clearChildren(list)
        if (captureFailed || capture == null) {
            list.addView(info(R.string.ms029_registry_unavailable))
            list.addView(button(R.string.ms029_retry, epoch) { refreshCapture(epoch, list, manage) }, fullWidth())
            return
        }
        if (manage) renderManagement(list, epoch) else renderPicker(list, epoch)
    }

    private fun renderPicker(list: LinearLayout, epoch: Long) {
        list.addView(info(R.string.ms029_picker_description))
        if (selectionReadFailed) list.addView(info(R.string.ms029_selection_read_failed))
        val current = activeSelection
        val allSelected = current?.selection == DashboardSelection.AllServers
        list.addView(action(
            title = context.getString(R.string.ms029_all_servers),
            detail = context.getString(R.string.ms029_overview_unavailable),
            description = context.getString(R.string.ms029_all_servers_a11y, context.getString(R.string.ms029_overview_unavailable)),
            selected = allSelected,
            colorKey = null,
        ) {
            requestSelection(epoch, DashboardSelection.AllServers, list)
        }, fullWidth())
        orderedRecords().forEach { record ->
            val server = record.savedServer
            val selected = current?.selection == DashboardSelection.OneServer(server.id)
            val status = statusLabel(record)
            val color = server.colorKey?.let(::colorLabel).orEmpty()
            val endpoint = endpointLabel(record)
            val detail = listOf(status, color, endpoint).filter(String::isNotEmpty).joinToString(" · ")
            val row = action(
                title = server.friendlyName,
                detail = detail,
                description = context.getString(R.string.ms029_server_row_a11y, server.friendlyName, status, color.ifEmpty { context.getString(R.string.ms029_no_color) }, endpoint),
                selected = selected,
                colorKey = server.colorKey,
            ) {
                requestSelection(epoch, DashboardSelection.OneServer(server.id), list)
            }
            list.addView(row, fullWidth())
        }
        if (capture?.records?.isEmpty() == true) list.addView(info(R.string.ms029_no_saved_servers))
        list.addView(button(R.string.ms029_add_server, epoch) {
            val navigationRevision = activeSelection?.revision
            if (navigationRevision == null) {
                message(epoch, R.string.ms029_selection_read_failed)
                return@button
            }
            try { onAddServerRequested(navigationRevision) }
            catch (_: Exception) { message(epoch, R.string.ms029_add_unavailable) }
        }, fullWidth())
        list.addView(button(R.string.ms029_manage_servers, epoch) { openPresentation(manage = true) }, fullWidth())
    }

    private fun requestSelection(epoch: Long, requested: DashboardSelection, list: LinearLayout) {
        if (!isLivePresentation(epoch)) return
        val future = try {
            val revision = activeSelection?.revision ?: run {
                message(epoch, R.string.ms029_selection_read_failed)
                return
            }
            onSelectionRequested(revision, requested).toCompletableFuture()
        } catch (_: Exception) {
            message(epoch, R.string.ms029_selection_failed)
            return
        }
        val once = AtomicBoolean(false)
        future.whenComplete { result, failure ->
            if (!once.compareAndSet(false, true)) return@whenComplete
            main.post {
                if (!isLivePresentation(epoch)) return@post
                if (failure == null && result is PickerSelectionCommit.Committed && result.revision >= 0) {
                    val committed = PickerSelectionSnapshot(result.selection, result.revision)
                    val wasPublishedByObserver = !acceptSelection(committed) && confirmsCurrentSelection(committed)
                    if (!wasPublishedByObserver && activeSelection != committed) return@post
                    selectionReadFailed = false
                    if (!wasPublishedByObserver) render(list, epoch, manage = false)
                    onSelectionCommitted(result.selection, result.revision)
                } else {
                    // Keep the prior committed selection highlighted; no optimistic retarget.
                    message(epoch, R.string.ms029_selection_failed)
                }
            }
        }
    }

    private fun renderManagement(list: LinearLayout, epoch: Long) {
        list.addView(info(R.string.ms029_manage_description))
        list.addView(info(R.string.ms029_monitoring_note))
        renderPendingRemovals(list, epoch)
        val rows = orderedRecords()
        val capturedOrder = rows.map { it.serverId }
        val capturedRegistryRevision = capture?.registryRevision ?: return
        rows.forEachIndexed { index, record ->
            val id = record.serverId
            val name = record.savedServer.friendlyName
            val endpoint = endpointLabel(record)
            val status = statusLabel(record)
            val color = record.savedServer.colorKey?.let(::colorLabel).orEmpty()
            val contextLabel = context.getString(R.string.ms029_action_context, name, endpoint)
            val row = column()
            row.addView(heading(name))
            row.addView(info(listOf(status, color, endpoint).filter(String::isNotEmpty).joinToString(" · ")))
            row.addView(info(context.getString(R.string.ms029_device_label, record.savedServer.connection.label)))
            row.addView(button(R.string.ms029_rename, epoch, contextLabel) { rename(record, epoch) })
            row.addView(button(R.string.ms029_color, epoch, contextLabel) { chooseColor(record, epoch) })
            row.addView(button(R.string.ms029_repair, epoch, contextLabel) {
                val navRevision = activeSelection?.revision
                if (navRevision == null) message(epoch, R.string.ms029_selection_read_failed)
                else try { onRepairServerRequested(record, navRevision) }
                catch (_: Exception) { message(epoch, R.string.ms029_add_unavailable) }
            })
            row.addView(button(R.string.ms030_remove_locally, epoch, contextLabel) {
                val navigationRevision = activeSelection?.revision
                if (navigationRevision == null) message(epoch, R.string.ms029_selection_read_failed)
                else confirmRemoval(record, epoch, navigationRevision)
            })
            row.addView(button(
                if (record.savedServer.monitoringEnabled) R.string.ms029_pause_monitoring else R.string.ms029_resume_monitoring,
                epoch,
                contextLabel,
            ) {
                update(epoch, id, record.metadataRevision, ServerMetadataPatch(
                    monitoringEnabled = FieldUpdate.Set(!record.savedServer.monitoringEnabled),
                ), list, manage = true)
            })
            val upOrder = capturedOrder.toMutableList().also { ids ->
                if (index > 0) { val moved = ids.removeAt(index); ids.add(index - 1, moved) }
            }
            val downOrder = capturedOrder.toMutableList().also { ids ->
                if (index < rows.lastIndex) { val moved = ids.removeAt(index); ids.add(index + 1, moved) }
            }
            row.addView(button(R.string.ms029_move_up, epoch, contextLabel) {
                reorder(epoch, capturedOrder, upOrder, capturedRegistryRevision, list)
            }.apply { isEnabled = index > 0 && runCatching { canMove(capturedOrder, upOrder, capturedRegistryRevision) }.getOrDefault(false) })
            row.addView(button(R.string.ms029_move_down, epoch, contextLabel) {
                reorder(epoch, capturedOrder, downOrder, capturedRegistryRevision, list)
            }.apply { isEnabled = index < rows.lastIndex && runCatching { canMove(capturedOrder, downOrder, capturedRegistryRevision) }.getOrDefault(false) })
            row.contentDescription = context.getString(R.string.ms029_management_card_a11y, name, status, color.ifEmpty { context.getString(R.string.ms029_no_color) }, endpoint)
            list.addView(row, fullWidth())
        }
        if (rows.isEmpty()) list.addView(info(R.string.ms029_no_saved_servers))
    }

    private fun renderPendingRemovals(list: LinearLayout, epoch: Long) {
        val pending = try { readPendingRemovals() }
        catch (_: Exception) { list.addView(info(R.string.ms030_cleanup_storage_unavailable)); return }
        pending.filterNot { it.complete }.forEach { status ->
            val label = context.getString(R.string.ms030_pending_destination, status.friendlyName, status.origin)
            list.addView(info(context.getString(
                if (status.kind == "repair") R.string.ms030_repair_cleanup_pending else R.string.ms030_remove_cleanup_pending,
                label)))
            list.addView(button(R.string.ms030_retry_cleanup, epoch, label) {
                requestRemoval(epoch, "retry:${status.operationId}") { onRemovalRetry(status.operationId) }
            }, fullWidth())
        }
    }

    private fun confirmRemoval(record: ServerRegistryRecord, epoch: Long, navigationRevision: Long) {
        if (!isLivePresentation(epoch)) return
        lateinit var dialog: AlertDialog
        var token = -1L
        dialog = SavedServerRemovalConfirmation.show(context, record,
            isPresentationCurrent = { isChildCurrent(epoch, token, dialog) }, onRemoveLocally = { original ->
            if (!isChildCurrent(epoch, token, dialog) || !retireChild(epoch, token, dialog)) return@show
            requestRemoval(epoch, "remove:${original.serverId.value}:${original.credentialRevision}") {
                onRemovalConfirmed(original, navigationRevision)
            }
        })
        token = ownChild(dialog, null)
        dialog.show()
    }

    private fun requestRemoval(epoch: Long, operation: String, request: () -> CompletionStage<ServerRemovalUiOutcome>) {
        if (!isLivePresentation(epoch)) return
        val key = "$epoch:$operation"
        if (!removalRequests.add(key)) return
        val future = try { request() }
        catch (_: Exception) {
            removalRequests.remove(key)
            message(epoch, R.string.ms030_cleanup_storage_unavailable)
            return
        }
        val delivered = AtomicBoolean(false)
        future.whenComplete { outcome, failure ->
            if (!delivered.compareAndSet(false, true)) return@whenComplete
            main.post {
                removalRequests.remove(key)
                if (!isLivePresentation(epoch)) return@post
                val rows = activeRows ?: return@post
                refreshCapture(epoch, rows, manage = true)
                if (failure != null || outcome == null) {
                    message(epoch, R.string.ms030_cleanup_storage_unavailable)
                    return@post
                }
                when (outcome.retirement) {
                    is SavedServerRemovalResult.Completed -> message(epoch, R.string.ms030_local_cleanup_complete)
                    is SavedServerRemovalResult.Pending -> message(epoch, R.string.ms030_cleanup_needs_retry)
                    is SavedServerRemovalResult.Conflict -> message(epoch, R.string.ms030_remove_changed)
                    is SavedServerRemovalResult.StorageUnavailable -> message(epoch, R.string.ms030_cleanup_storage_unavailable)
                }
                onRemovalPublished(outcome)
            }
        }
    }

    private fun reorder(epoch: Long, expected: List<ServerId>, desired: List<ServerId>, revision: Long, list: LinearLayout) {
        if (!isLivePresentation(epoch)) return
        try {
            mutations.execute {
                val result = try { onMoveRequested(expected, desired, revision) }
                catch (_: Exception) { null }
                main.post {
                    if (!isLivePresentation(epoch)) return@post
                    when (result) {
                        is com.lateapex.collie.data.RegistryOrderResult.Committed -> {
                            if (acceptCapture(result.capture, allowSameRevision = false)) {
                                captureFailed = false
                                render(list, epoch, manage = true)
                            } else refreshCapture(epoch, list, manage = true)
                        }
                        is com.lateapex.collie.data.RegistryOrderResult.Conflict -> {
                            refreshCapture(epoch, list, manage = true)
                            message(epoch, R.string.ms029_update_conflict)
                        }
                        null -> message(epoch, R.string.ms029_storage_failure)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            message(epoch, R.string.ms029_storage_failure)
        }
    }

    private fun rename(record: ServerRegistryRecord, epoch: Long) {
        if (!isLivePresentation(epoch)) return
        val input = EditText(context).apply {
            setText(record.savedServer.friendlyName)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 1
            hint = context.getString(R.string.ms029_name_hint)
            contentDescription = context.getString(R.string.ms029_name_label)
            isSaveEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.ms029_rename_title)
            .setMessage(context.getString(R.string.ms029_dialog_context, record.savedServer.friendlyName, endpointLabel(record)))
            .setView(input)
            .setNegativeButton(R.string.ms029_cancel, null)
            .setPositiveButton(R.string.ms029_save, null)
            .create()
        val token = ownChild(dialog, input)
        dialog.setOnShowListener {
            if (isChildCurrent(epoch, token, dialog)) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    if (!isChildCurrent(epoch, token, dialog)) return@setOnClickListener
                    val value = input.text.toString().trim()
                    if (value.isBlank() || value.length > 80) {
                        message(epoch, R.string.ms029_name_invalid)
                        return@setOnClickListener
                    }
                    if (!retireChild(epoch, token, dialog)) return@setOnClickListener
                    update(epoch, record.serverId, record.metadataRevision,
                        ServerMetadataPatch(friendlyName = FieldUpdate.Set(value)), activeRows, manage = true)
                }
            }
        }
        dialog.show()
    }

    private fun chooseColor(record: ServerRegistryRecord, epoch: Long) {
        if (!isLivePresentation(epoch)) return
        val labels = context.resources.getStringArray(R.array.ms029_color_labels)
        val values = context.resources.getStringArray(R.array.ms029_color_keys)
        var token = -1L
        lateinit var dialog: AlertDialog
        dialog = AlertDialog.Builder(context)
            // AlertController hides its item list when a message is also set. Keep the owner in
            // the title and leave the list unobstructed.
            .setTitle(context.getString(R.string.ms029_color_title, record.savedServer.friendlyName, endpointLabel(record)))
            .setItems(labels) { _, which ->
                if (!isChildCurrent(epoch, token, dialog)) return@setItems
                val value = values.getOrNull(which) ?: return@setItems
                if (!retireChild(epoch, token, dialog)) return@setItems
                update(epoch, record.serverId, record.metadataRevision, ServerMetadataPatch(
                    colorKey = FieldUpdate.Set(value.takeIf(String::isNotEmpty)),
                ), activeRows, manage = true)
            }
            .setNegativeButton(R.string.ms029_cancel, null)
            .create()
        token = ownChild(dialog, null)
        dialog.show()
    }

    private fun ownChild(dialog: AlertDialog, content: View?): Long {
        dismissChildAndScrub()
        val token = ++childGeneration
        activeChildDialog = dialog
        activeChildView = content
        dialog.setOnDismissListener {
            if (activeChildDialog === dialog && childGeneration == token) {
                childGeneration++
                activeChildDialog = null
                activeChildView = null
            }
            scrubAlertDialog(dialog, dismiss = false)
            content?.let(::scrubView)
        }
        return token
    }

    private fun isChildCurrent(epoch: Long, token: Long, dialog: AlertDialog): Boolean =
        // Native cancel/dismiss clears isShowing before its queued OnDismiss callback retires
        // the token. An already queued action cannot use that intervening dismissal window.
        isLivePresentation(epoch) && dialog.isShowing && childGeneration == token && activeChildDialog === dialog

    /** Invalidate the child token before clearing callbacks and dismissing its dialog. */
    private fun retireChild(epoch: Long, token: Long, dialog: AlertDialog): Boolean {
        if (!isChildCurrent(epoch, token, dialog)) return false
        childGeneration++
        activeChildDialog = null
        val content = activeChildView
        activeChildView = null
        scrubAlertDialog(dialog)
        content?.let(::scrubView)
        return true
    }

    private fun update(
        epoch: Long,
        id: ServerId,
        expectedRevision: Long,
        patch: ServerMetadataPatch,
        list: LinearLayout?,
        manage: Boolean,
    ) {
        if (!isLivePresentation(epoch)) return
        try {
            mutations.execute {
                // Once accepted by the executor, the durable operation completes even if its sheet
                // closes. Only its later presentation effects are fenced by epoch/closed state.
                val outcome = try {
                    UpdateOutcome.Result(registry.updateMetadata(id, expectedRevision, patch))
                } catch (_: Exception) {
                    UpdateOutcome.StorageFailure
                }
                main.post {
                    if (!isLivePresentation(epoch)) return@post
                    when (val result = outcome) {
                        is UpdateOutcome.Result -> when (val mutation = result.value) {
                            is RegistryMutationResult.Committed -> {
                                if (acceptCapture(mutation.capture, allowSameRevision = false)) {
                                    captureFailed = false
                                } else if (captureFailed) {
                                    list?.let { rows -> if (activeRows === rows) refreshCapture(epoch, rows, manage) }
                                }
                                list?.let { rows -> if (activeRows === rows) render(rows, epoch, manage) }
                                activeSheet?.window?.decorView?.announceForAccessibility(context.getString(R.string.ms029_saved))
                            }
                            is RegistryMutationResult.Conflict -> {
                                list?.let { rows ->
                                    if (activeRows === rows) {
                                        refreshCapture(epoch, rows, manage)
                                        message(epoch, if (mutation.current == null) R.string.ms029_record_unavailable else R.string.ms029_update_conflict)
                                    }
                                }
                            }
                            is RegistryMutationResult.DuplicateOrigin -> {
                                list?.let { rows -> if (activeRows === rows) refreshCapture(epoch, rows, manage) }
                                message(epoch, R.string.ms029_metadata_conflict)
                            }
                        }
                        UpdateOutcome.StorageFailure -> {
                            captureFailed = true
                            message(epoch, R.string.ms029_storage_failure)
                            list?.let { rows -> if (activeRows === rows) render(rows, epoch, manage) }
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            if (isLivePresentation(epoch)) message(epoch, R.string.ms029_storage_failure)
        }
    }

    private sealed interface UpdateOutcome {
        data class Result(val value: RegistryMutationResult) : UpdateOutcome
        data object StorageFailure : UpdateOutcome
    }

    private fun orderedRecords(): List<ServerRegistryRecord> = capture?.records.orEmpty().sortedWith(
        compareBy<ServerRegistryRecord> { it.savedServer.sortOrder }
            .thenBy { it.savedServer.id.value },
    )

    private fun statusLabel(record: ServerRegistryRecord): String = context.getString(
        if (record.savedServer.connection.isPaired) R.string.ms029_paired_status_unchecked else R.string.ms029_pairing_needed,
    )

    /** Host and mount only, from the validated origin; never the bearer or device label. */
    private fun endpointLabel(record: ServerRegistryRecord): String {
        val uri = URI(record.normalizedBaseUrl.value)
        val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
        val mount = uri.rawPath.orEmpty().trimEnd('/').ifEmpty { "" }
        return buildString {
            append(uri.host ?: context.getString(R.string.ms029_endpoint_unknown))
            append(port)
            if (mount.isNotEmpty()) append(mount)
        }
    }

    private fun colorHex(key: String): String = when (key) {
        "blue" -> "#4F8CFF"
        "green" -> "#2E9B69"
        "orange" -> "#D9822B"
        "purple" -> "#8B6CCF"
        "red" -> "#D45A5A"
        else -> "#777777"
    }

    private fun colorLabel(key: String): String {
        val keys = context.resources.getStringArray(R.array.ms029_color_keys)
        val labels = context.resources.getStringArray(R.array.ms029_color_labels)
        return labels.getOrNull(keys.indexOf(key))?.takeIf(String::isNotEmpty)
            ?: context.getString(R.string.ms029_custom_color)
    }

    private fun action(
        title: String,
        detail: String,
        description: String,
        selected: Boolean,
        colorKey: String?,
        onClick: () -> Unit,
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isClickable = true
        isFocusable = true
        isSelected = selected
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = context.getDrawable(if (selected) R.drawable.bg_pane_card else R.drawable.bg_settings_navigation_press)
        contentDescription = description
        ViewCompat.setStateDescription(this, if (selected) context.getString(R.string.ms029_selected) else context.getString(R.string.ms029_not_selected))
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            if (colorKey != null) {
                addView(View(context).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(android.graphics.Color.parseColor(colorHex(colorKey)))
                    }
                }, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(8) })
            }
            addView(heading(title))
        }
        addView(titleRow)
        addView(info(detail))
        setOnClickListener { onClick() }
    }

    private fun button(label: Int, epoch: Long, contextLabel: String? = null, onClick: () -> Unit) = MaterialButton(context).apply {
        setText(label)
        isAllCaps = false
        minHeight = dp(48)
        contentDescription = if (contextLabel == null) context.getString(label) else
            context.getString(R.string.ms029_control_a11y, context.getString(label), contextLabel)
        setOnClickListener { if (isLivePresentation(epoch)) onClick() }
    }

    private fun heading(text: CharSequence) = TextView(context).apply {
        this.text = text
        textSize = 16f
        setTextColor(context.getColor(R.color.collie_foreground))
        setPadding(0, dp(8), 0, dp(4))
        ViewCompat.setAccessibilityHeading(this, true)
    }

    private fun info(text: Int) = info(context.getString(text))
    private fun info(text: CharSequence) = TextView(context).apply {
        this.text = text
        textSize = 14f
        setTextColor(context.getColor(R.color.collie_muted))
        setPadding(dp(16), dp(6), dp(16), dp(6))
    }

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun fullWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    private fun message(epoch: Long, resource: Int) {
        if (isLivePresentation(epoch)) Toast.makeText(context, resource, Toast.LENGTH_SHORT).show()
    }

    private fun clearChildren(parent: ViewGroup) {
        for (index in 0 until parent.childCount) scrubView(parent.getChildAt(index))
        if (parent is android.widget.AdapterView<*>) parent.adapter = null
        else parent.removeAllViews()
    }

    private fun scrubView(view: View) {
        view.contentDescription = null
        if (view is android.widget.AdapterView<*>) {
            if (view !is android.widget.Spinner) view.onItemClickListener = null
            view.onItemLongClickListener = null
            view.onItemSelectedListener = null
        } else {
            view.setOnClickListener(null)
            view.setOnLongClickListener(null)
            view.setOnTouchListener(null)
        }
        if (view is EditText) view.text?.clear()
        if (view is TextView) {
            view.text = ""
            view.hint = ""
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) scrubView(view.getChildAt(index))
            if (view is android.widget.AdapterView<*>) view.adapter = null
            else view.removeAllViews()
        }
    }

    private fun dismissChildAndScrub() {
        val dialog = activeChildDialog
        val view = activeChildView
        childGeneration++
        activeChildDialog = null
        activeChildView = null
        dialog?.let(::scrubAlertDialog)
        view?.let(::scrubView)
    }

    /** Clear AlertController's stored values as well as the rendered, AdapterView-aware tree. */
    private fun scrubAlertDialog(dialog: AlertDialog, dismiss: Boolean = true) {
        dialog.listView?.let(::scrubView)
        dialog.window?.decorView?.let(::scrubView)
        dialog.listView?.adapter = null
        dialog.setTitle("")
        dialog.setMessage(null)
        dialog.setView(null)
        for (which in listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL)) {
            dialog.setButton(which, "", null as DialogInterface.OnClickListener?)
        }
        dialog.setOnCancelListener(null)
        dialog.setOnShowListener(null)
        dialog.setOnKeyListener(null)
        dialog.setOnDismissListener(null)
        if (dismiss) dialog.dismiss()
    }

    private fun isCurrent(epoch: Long) = !closed && epoch == presentationEpoch

    /** Native parent dismissal hides the window before queued OnDismiss retires its epoch.
     * Actions and result publication must refuse during that interval; setup/cleanup use isCurrent. */
    private fun isLivePresentation(epoch: Long) = isCurrent(epoch) && activeSheet?.isShowing == true

    override fun close() {
        if (closed) return
        closed = true
        presentationEpoch++
        runCatching { observer?.close() }
        observer = null
        runCatching { selectionObserver?.close() }
        selectionObserver = null
        dismissChildAndScrub()
        activeRows?.let(::scrubView)
        activeRows = null
        capture = null
        activeSelection = null
        val dialog = activeSheet
        activeSheet = null
        dialog?.dismiss()
        mutations.shutdown()
    }
}
