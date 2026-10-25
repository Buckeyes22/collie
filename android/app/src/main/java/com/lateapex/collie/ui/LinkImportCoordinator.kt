package com.lateapex.collie.ui

import androidx.appcompat.app.AppCompatActivity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.CommittedConnectionSnapshot
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidation
import com.lateapex.collie.network.OriginValidator
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.util.Locale
import java.util.UUID

/** Local parsing only. Importing a URL never configures a server or requests its contents. */
internal object LinkImportCoordinator {
    const val MAX_LINK_CHARS = 8192

    sealed interface Candidate {
        val origin: CollieOrigin
        class Navigation(override val origin: CollieOrigin, val target: CollieDeepLink) : Candidate
        class Pairing(override val origin: CollieOrigin, val code: String) : Candidate {
            override fun toString(): String = "Pairing(<redacted>)"
        }
    }

    /** Parse against a known endpoint, preserving the pre-import compatibility contract. */
    fun parse(raw: String, connection: Connection?): Candidate? = parse(
        raw,
        expectedOrigin = connection?.origin,
        allowUnknownNavigation = false,
        requirePairedNavigation = connection?.isPaired == true,
    )

    /** Parse an external URL structurally before looking up any local owner. */
    fun parseExternal(raw: String): Candidate? = parse(
        raw,
        expectedOrigin = null,
        allowUnknownNavigation = true,
        requirePairedNavigation = false,
    )

    private fun parse(
        raw: String,
        expectedOrigin: CollieOrigin?,
        allowUnknownNavigation: Boolean,
        requirePairedNavigation: Boolean,
    ): Candidate? {
        if (raw.length > MAX_LINK_CHARS) return null
        val text = raw.trim()
        if (text.isEmpty() || text.any { it <= ' ' || it == '\u007f' }) return null
        val lexical = runCatching { URI(text) }.getOrNull() ?: return null
        if (!lexical.scheme.equals("https", true) || lexical.rawUserInfo != null) return null
        val url = text.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        // Refuse path normalization and encoded separators before OkHttp resolves them.
        if (lexical.rawPath.orEmpty().contains(Regex("(?i)%2f|%5c")) || '\\' in lexical.rawPath.orEmpty()) return null
        val decodedSegments = Uri.parse(text).pathSegments
        if (decodedSegments.any { it == "." || it == ".." } || "//" in lexical.rawPath.orEmpty()) return null
        val names = url.queryParameterNames
        if (names.any { url.queryParameterValues(it).size != 1 }) return null
        if (url.fragment != null && url.fragment != "paired-devices") return null
        val pair = url.queryParameter("pair")
        if (pair != null) {
            if (names != setOf("pair") || url.pathSegments.lastOrNull() != "settings") return null
            val code = pair.uppercase(Locale.ROOT)
            if (!code.matches(Regex("[23456789ABCDEFGHJKMNPQRSTWXYZ]{4}-?[23456789ABCDEFGHJKMNPQRSTWXYZ]{4}"))) return null
            val origin = originBeforeRoute(url, routeSegments = url.pathSegments.size - 1) ?: return null
            if (expectedOrigin != null && expectedOrigin != origin) return null
            return Candidate.Pairing(origin, code)
        }
        // Protected routes are meaningful for a paired exact known endpoint. External import
        // review may parse the same address before local owner resolution, but it receives only a
        // structural target and a validated normalized base URL.
        if (names.any { it !in setOf("h", "s", "all") }) return null
        if (url.queryParameter("all")?.let { it != "1" } == true) return null
        if (listOfNotNull(url.queryParameter("h"), url.queryParameter("s")).any { !boundedId(it) }) return null
        if (!allowUnknownNavigation && !requirePairedNavigation) return null
        val origin = expectedOrigin ?: inferNavigationOrigin(url) ?: return null
        val target = CollieDeepLink.parse(Uri.parse(text), origin) ?: return null
        if (url.fragment != null && target !is CollieDeepLink.Settings) return null
        when (target) {
            is CollieDeepLink.Pane -> if (!boundedId(target.paneId)) return null
            is CollieDeepLink.Space -> if (!boundedId(target.workspaceId)) return null
            else -> Unit
        }
        return Candidate.Navigation(origin, target)
    }

    private fun inferNavigationOrigin(url: okhttp3.HttpUrl): CollieOrigin? {
        val segments = url.pathSegments
        val routeStart = when {
            segments.size >= 3 && segments[segments.lastIndex - 2] == "pane" && segments.last() == "history" -> segments.size - 3
            segments.size >= 2 && segments[segments.lastIndex - 1] in setOf("pane", "space") -> segments.size - 2
            segments.lastOrNull() == "settings" || segments.lastOrNull() == "pack" -> segments.size - 1
            segments.size >= 2 && segments[segments.lastIndex - 1] == "settings" && segments.last() == "updates" -> segments.size - 2
            else -> segments.size // A root/home destination uses the whole validated mount.
        }
        return originBeforeRoute(url, routeStart)
    }

    private fun originBeforeRoute(url: okhttp3.HttpUrl, routeSegments: Int): CollieOrigin? {
        // OkHttp's pathSegments do not contain an extra leading empty item for the initial `/`.
        // Taking directly preserves every mount segment before the parsed route.
        val encoded = url.encodedPathSegments.filter(String::isNotEmpty).take(routeSegments)
        val mount = if (encoded.isEmpty()) "/" else encoded.joinToString("/", prefix = "/", postfix = "/")
        val base = url.newBuilder().encodedPath(mount).query(null).fragment(null).build().toString()
        return (OriginValidator().validate(base) as? OriginValidation.Valid)?.origin
    }

    private fun boundedId(value: String) = value.matches(Regex("[A-Za-z0-9:._-]{1,128}"))
}

/** Process-only exact source witness. It is never serialized into an Intent or saved state. */
internal class LinkImportOwner private constructor(
    val origin: CollieOrigin,
    val connection: Connection?,
    val serverId: ServerId?,
    val credentialRevision: Long?,
    val credentialIncarnationId: String?,
    val displayName: String?,
    private val registryOwned: Boolean,
    private val capturedRegistryRevision: Long?,
) {
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
    val isUnknownEndpoint: Boolean get() = serverId == null && !registryOwned
    val routableSavedOwner: Boolean get() = registryOwned && serverId != null && connection != null && credentialIncarnationId != null

    fun current(app: CollieApplication, taskId: Int? = null): Boolean {
        if (released.get()) return false
        if (registryOwned) {
            val actual = runCatching { app.container.serverRegistry.find(requireNotNull(serverId)) }.getOrNull() ?: return false
            return actual.serverId == serverId && actual.credentialRevision == credentialRevision &&
                actual.credentialIncarnationId == credentialIncarnationId && actual.activeConnection === connection &&
                actual.normalizedBaseUrl == origin
        }
        // The preview remains unknown; a later matching saved row requires fresh review.
        val rows = runCatching { app.container.serverRegistry.capture().records }.getOrNull() ?: return false
        if (rows.any { it.normalizedBaseUrl == origin }) return false
        return true
    }

    fun observeRetirement(app: CollieApplication, retired: () -> Unit): List<AutoCloseable> =
        listOf(app.container.serverRegistry.observe { if (!current(app)) retired() })

    fun release() { released.set(true) }

    companion object {
        /** Resolve only after strict URL validation; a known URL is matched by normalized base URL, including mount. */
        fun captureFor(app: CollieApplication, candidate: LinkImportCoordinator.Candidate, activity: AppCompatActivity): LinkImportOwner? {
            val registry = runCatching { app.container.serverRegistry.capture() }.getOrNull() ?: return null
            val matching = registry.records.singleOrNull { it.normalizedBaseUrl == candidate.origin }
            if (matching != null) return LinkImportOwner(
                origin = matching.normalizedBaseUrl,
                connection = matching.activeConnection,
                serverId = matching.serverId,
                credentialRevision = matching.credentialRevision,
                credentialIncarnationId = matching.credentialIncarnationId,
                displayName = matching.savedServer.friendlyName,
                registryOwned = true,
                capturedRegistryRevision = registry.registryRevision,
            )

            return LinkImportOwner(candidate.origin, null, null, null, null, null,
                registryOwned = false, capturedRegistryRevision = registry.registryRevision)
        }
    }
}

internal object LinkImportHandoff {
    const val EXTRA_ID = "com.lateapex.collie.LINK_IMPORT_ID"
    class Prepared(
        val candidate: LinkImportCoordinator.Candidate,
        val owner: LinkImportOwner?,
        /** Captured at the user's Continue action; never sampled by a later Activity. */
        val originalNavigationRevision: Long? = null,
    )
    internal sealed interface PairingRoute {
        val navigationRevision: Long
        data class Add(override val navigationRevision: Long) : PairingRoute
        data class Repair(
            override val navigationRevision: Long,
            val serverId: ServerId,
            val credentialRevision: Long,
            val credentialIncarnation: String?,
        ) : PairingRoute
    }
    internal data class PairingLaunch(val ticketId: String, val route: PairingRoute)
    /** Contains only prefill data and its process-local owner; never put this object in Android state. */
    internal class PairingPayload(
        val route: PairingRoute,
        val owner: LinkImportOwner,
        val origin: CollieOrigin,
        val code: String?,
        val taskId: Int,
    ) {
        override fun toString() = "PairingPayload(route=${route.javaClass.simpleName}, code=<redacted>)"
    }
    private class Entry(val prepared: Prepared, val confirmed: Boolean, val deadline: Long, val taskId: Int?)
    private class PairingEntry(val payload: PairingPayload, val deadline: Long)
    private val pending = LinkedHashMap<String, Entry>()
    private val pairingPending = LinkedHashMap<String, PairingEntry>()
    private val expiryHandler = Handler(Looper.getMainLooper())

    @Synchronized fun putPreview(prepared: Prepared): String = put(prepared, false)
    @Synchronized fun putConfirmed(prepared: Prepared, taskId: Int? = null): String {
        require(prepared.owner != null) { "A confirmed import needs its original reviewed owner witness" }
        return put(prepared, true, taskId)
    }
    private fun put(prepared: Prepared, confirmed: Boolean, taskId: Int? = null): String {
        val now = SystemClock.elapsedRealtime()
        pending.entries.filter { it.value.deadline <= now }.map { it.key }.forEach(::remove)
        while (pending.size >= 4) remove(pending.keys.first())
        val id = UUID.randomUUID().toString()
        val deadline = now + 60_000
        pending[id] = Entry(prepared, confirmed, deadline, taskId)
        expiryHandler.postDelayed({ synchronized(this) {
            val current = pending[id]
            if (current != null && current.deadline <= SystemClock.elapsedRealtime()) remove(id)
        } }, 60_000)
        return id
    }

    @Synchronized fun consumePreview(intent: Intent, app: CollieApplication, taskId: Int? = null): Prepared? = consume(intent, app, false, taskId)
    @Synchronized fun consumeConfirmed(intent: Intent, app: CollieApplication, taskId: Int? = null): Prepared? = consume(intent, app, true, taskId)
    private fun consume(intent: Intent, app: CollieApplication, confirmed: Boolean, taskId: Int?): Prepared? {
        val id = intent.getStringExtra(EXTRA_ID)
        intent.removeExtra(EXTRA_ID)
        if (id == null || id.length != 36) return null
        val entry = pending.remove(id) ?: return null
        val prepared = entry.prepared
        val owner = prepared.owner
        if (entry.confirmed != confirmed || entry.deadline <= SystemClock.elapsedRealtime() ||
            entry.taskId != null && entry.taskId != taskId ||
            owner != null && !owner.current(app, taskId)) {
            owner?.release()
            return null
        }
        return prepared
    }

    /**
     * Converts an already-confirmed import into a bounded child-Activity ticket. The candidate
     * stays in process memory; the returned Intent ABI receives only this opaque UUID and the
     * route's inert navigation/repair witness tuple.
     */
    @Synchronized fun putPairingContinuation(prepared: Prepared, taskId: Int, app: CollieApplication): PairingLaunch? {
        val owner = prepared.owner ?: return null
        val navigationRevision = prepared.originalNavigationRevision?.takeIf { it >= 1 } ?: return null
        if (!owner.current(app, taskId)) return null
        val route = when (val candidate = prepared.candidate) {
            is LinkImportCoordinator.Candidate.Navigation -> {
                if (!owner.isUnknownEndpoint) return null
                PairingRoute.Add(navigationRevision)
            }
            is LinkImportCoordinator.Candidate.Pairing -> when {
                owner.serverId == null && owner.isUnknownEndpoint -> PairingRoute.Add(navigationRevision)
                owner.serverId != null && owner.credentialRevision != null -> PairingRoute.Repair(
                    navigationRevision, owner.serverId, owner.credentialRevision, owner.credentialIncarnationId)
                else -> return null
            }
        }
        val origin = prepared.candidate.origin
        if (owner.origin != origin) return null
        val code = (prepared.candidate as? LinkImportCoordinator.Candidate.Pairing)?.code
        val payload = PairingPayload(route, owner, origin, code, taskId)
        val now = SystemClock.elapsedRealtime()
        pairingPending.entries.filter { it.value.deadline <= now }.map { it.key }.forEach(::removePairing)
        while (pairingPending.size >= 4) removePairing(pairingPending.keys.first())
        val id = UUID.randomUUID().toString()
        val deadline = now + 60_000
        pairingPending[id] = PairingEntry(payload, deadline)
        expiryHandler.postDelayed({ synchronized(this) {
            val current = pairingPending[id]
            if (current != null && current.deadline <= SystemClock.elapsedRealtime()) removePairing(id)
        } }, 60_000)
        return PairingLaunch(id, route)
    }

    /** Remove the one-shot ticket before validating any route fields or custody. */
    @Synchronized fun consumePairingContinuation(
        ticketId: String?,
        taskId: Int,
        route: PairingRoute,
        app: CollieApplication,
    ): PairingPayload? {
        if (ticketId == null || ticketId.length != 36) return null
        val entry = pairingPending.remove(ticketId) ?: return null
        val payload = entry.payload
        if (entry.deadline <= SystemClock.elapsedRealtime() || payload.taskId != taskId ||
            payload.route != route || payload.owner.origin != payload.origin || !payload.owner.current(app, taskId)) {
            payload.owner.release()
            return null
        }
        return payload
    }

    @Synchronized fun removePairingContinuation(ticketId: String) = removePairing(ticketId)

    private fun removePairing(id: String) { pairingPending.remove(id)?.payload?.owner?.release() }

    @Synchronized fun remove(id: String) { pending.remove(id)?.prepared?.owner?.release() }
}
