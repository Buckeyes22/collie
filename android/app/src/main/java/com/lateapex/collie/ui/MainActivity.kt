package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/** Stable exported launcher component. External/restored input never chooses a saved owner. */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val entry = sanitize(intent, restored = savedInstanceState != null)
        // An old exported task's private view/owner state is not restored into this dispatcher.
        super.onCreate(null)
        dispatch(entry)
    }

    override fun onNewIntent(intent: Intent) {
        val entry = sanitize(intent, restored = false)
        super.onNewIntent(intent)
        setIntent(intent)
        dispatch(entry)
    }

    private data class Entry(val candidate: LinkImportCoordinator.Candidate?, val localOnly: Boolean)

    private fun sanitize(incoming: Intent, restored: Boolean): Entry {
        val hasExtras = runCatching { incoming.extras?.isEmpty == false }.getOrDefault(true)
        val raw = runCatching { incoming.dataString?.takeIf { it.length <= LinkImportCoordinator.MAX_LINK_CHARS } }.getOrNull()
        val shared = if (incoming.action == Intent.ACTION_SEND && incoming.type == "text/plain")
            runCatching { incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.takeIf { it.length <= LinkImportCoordinator.MAX_LINK_CHARS }?.toString() }.getOrNull()
            else null
        val hadData = incoming.data != null
        val unsupportedPayload = incoming.clipData != null || incoming.selector != null || incoming.type != null
        incoming.replaceExtras(Bundle())
        incoming.setDataAndType(null, null)
        incoming.clipData = null
        incoming.selector = null
        incoming.action = null
        incoming.categories?.toList()?.forEach(incoming::removeCategory)
        incoming.flags = 0
        val candidate = if (restored) null else (raw ?: shared)?.let(LinkImportCoordinator::parseExternal)
        return Entry(candidate, restored || hasExtras || hadData || unsupportedPayload)
    }

    private fun dispatch(entry: Entry) {
        val candidate = entry.candidate
        if (candidate != null) {
            val ticket = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, null))
            try { startActivity(LinkImportActivity.intent(this).putExtra(LinkImportHandoff.EXTRA_ID, ticket)) }
            catch (_: RuntimeException) { LinkImportHandoff.remove(ticket) }
        } else {
            // Only a structurally empty fresh entry reaches the legitimate durable default.
            // Stripping an unsupported A payload must never silently attach that task to B.
            val next = Intent(this, DashboardActivity::class.java)
            if (entry.localOnly) next.putExtra(DashboardActivity.EXTRA_LOCAL_HOME, true)
            startActivity(next)
        }
        finish()
    }
}
