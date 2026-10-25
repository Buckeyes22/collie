package com.lateapex.collie.ui

import android.content.Context
import androidx.appcompat.app.AlertDialog
import com.lateapex.collie.R
import com.lateapex.collie.data.ServerRegistryRecord

/**
 * Explicit local-retirement confirmation for one captured saved-server record.
 * The callback is intentionally only a request seam; the caller must still report durable
 * retirement and cleanup outcomes before presenting success.
 */
internal object SavedServerRemovalConfirmation {
    fun show(
        context: Context,
        record: ServerRegistryRecord,
        onKeep: () -> Unit = {},
        isPresentationCurrent: () -> Boolean = { true },
        onRemoveLocally: (ServerRegistryRecord) -> Unit,
    ): AlertDialog {
        val saved = record.savedServer
        val destination = context.getString(
            R.string.ms030_remove_destination,
            saved.friendlyName,
            record.normalizedBaseUrl.value,
        )
        lateinit var dialog: AlertDialog
        dialog = AlertDialog.Builder(context)
            .setTitle(R.string.ms030_remove_title)
            .setMessage(context.getString(R.string.ms030_remove_message, destination))
            .setNegativeButton(R.string.ms030_keep_server) { _, _ -> onKeep() }
            .setPositiveButton(R.string.ms030_remove_locally) { _, _ ->
                if (dialog.isShowing && isPresentationCurrent()) onRemoveLocally(record)
            }
            .create()
            .also { dialog ->
                dialog.setOnShowListener {
                    if (dialog.isShowing && isPresentationCurrent()) {
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                            ?.contentDescription = context.getString(R.string.ms030_remove_locally_a11y, destination)
                    }
                }
            }
        return dialog
    }
}
