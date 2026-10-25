package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/** One external dispatcher. The authority-free OAuth callback is a terminal, separate branch. */
class OpenLinkActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val action = intent.action
        val raw = intent.dataString
        val shared = if (action == Intent.ACTION_SEND && intent.type == "text/plain")
            runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.takeIf { it.length <= LinkImportCoordinator.MAX_LINK_CHARS }?.toString() }.getOrNull() else null
        intent.data = null
        intent.clipData = null
        intent.replaceExtras(Bundle())
        super.onCreate(savedInstanceState)
        if (action == Intent.ACTION_VIEW && raw != null && raw.length <= 8192 &&
            runCatching { java.net.URI(raw).let { it.scheme == "com.lateapex.collie" && it.rawAuthority == null && it.rawPath == "/oauth2redirect" && it.rawFragment == null } }.getOrDefault(false)) {
            val session = ProxyAuthorizationSessions.claim(raw)
            if (session == null) { finish(); return }
            val id = ProxyCallbackHandoff.put(raw, session.actor, session)
            // Remove private external data immediately; never forward a callback URI as an extra.
            intent.data = null
            val callbackIntent = Intent(this, ProxySignInActivity::class.java).putExtra(ProxySignInActivity.EXTRA_CALLBACK_ID, id)
            session.envelope?.putOn(callbackIntent)
            startActivity(callbackIntent)
        } else if (raw?.startsWith("com.lateapex.collie:", ignoreCase = true) != true) {
            val text = when (action) { Intent.ACTION_VIEW -> raw; Intent.ACTION_SEND -> shared; else -> null }
            val candidate = text?.let(LinkImportCoordinator::parseExternal)
            if (candidate != null) {
                // The external dispatcher stages only validated public structure. It does not
                // sample the current server; the review Activity resolves an exact saved owner.
                val id = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, null))
                try { startActivity(LinkImportActivity.intent(this).putExtra(LinkImportHandoff.EXTRA_ID, id)) }
                catch (_: RuntimeException) { LinkImportHandoff.remove(id) }
            }
        }
        finish()
    }
}
