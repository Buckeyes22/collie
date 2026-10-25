package com.lateapex.collie.ui

import android.os.Handler
import android.os.Looper
import com.lateapex.collie.auth.ProxySignInCoordinator
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ScopedReadContext
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

/** Bounded process-only routing for a transaction's original actor and coordinator, never selection. */
internal object ProxyAuthorizationSessions {
    internal class Session(
        val actor: ScopedReadContext,
        val repository: CollieRepository,
        val coordinator: ProxySignInCoordinator,
        val envelope: ServerNavigationEnvelope?,
        private val retention: AutoCloseable,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        fun current(): Boolean = !closed.get() && repository.isCurrent(actor)
        override fun close() { if (closed.compareAndSet(false, true)) retention.close() }
    }
    private val pending = linkedMapOf<String, Session>()
    private val handler = Handler(Looper.getMainLooper())

    fun register(url: String, actor: ScopedReadContext, destination: ActivityServerDestination) {
        check(destination.repository.isCurrent(actor))
        val state = state(url) ?: error("Authorization state unavailable")
        val envelope = destination.serverId?.let { server -> ServerNavigationEnvelope(server,
            NavigationTarget(NavigationTargetKind.PROXY_CALLBACK, actor.requestScope),
            actor.connectionIncarnation, dashboardReturn = destination.dashboardReturn) }
        val session = Session(actor, destination.repository, destination.proxyCoordinator, envelope, destination.retainTransaction())
        val retired = synchronized(pending) {
            val removed = mutableListOf<Session>()
            pending.remove(state)?.let(removed::add)
            while (pending.size >= 4) pending.remove(pending.keys.first())?.let(removed::add)
            pending[state] = session
            removed
        }
        retired.forEach(Session::close)
        handler.postDelayed({
            synchronized(pending) { pending.remove(state, session) }
            session.close()
        }, 5 * 60_000L)
    }

    /** Claim by unpredictable state only; the encrypted transaction performs the authoritative CAS. */
    fun claim(callback: String): Session? {
        val state = state(callback) ?: return null
        val session = synchronized(pending) { pending.remove(state) } ?: return null
        if (!session.current()) { session.close(); return null }
        return session
    }

    private fun state(url: String): String? = runCatching {
        val parts = URI(url).rawQuery?.split('&') ?: return null
        val states = parts.map { it.split('=', limit = 2) }.filter { it.size == 2 && it[0] == "state" }
        if (states.size != 1) return null
        URLDecoder.decode(states.single()[1], "UTF-8").takeIf { it.length in 1..2048 }
    }.getOrNull()
}
