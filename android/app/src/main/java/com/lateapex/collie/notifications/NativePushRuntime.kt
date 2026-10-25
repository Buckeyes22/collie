package com.lateapex.collie.notifications

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lateapex.collie.AppContainer
import com.lateapex.collie.R
import com.lateapex.collie.data.CredentialPublicationFence
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.ui.NavigationTarget
import com.lateapex.collie.ui.NavigationTargetKind
import com.lateapex.collie.ui.ServerNavigationEnvelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import java.security.MessageDigest
import java.util.UUID

/** Multi-owner push delivery. Every server operation is routed through its fixed background lane. */
class NativePushRuntime(private val context: Context, private val container: AppContainer) {
    private val tasks = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registry = container.nativePushRegistry
    private val lock = Any()
    private val mutableStatusChanges = MutableStateFlow(0L)
    val statusChanges: StateFlow<Long> = mutableStatusChanges.asStateFlow()
    private fun statusChanged() { mutableStatusChanges.value += 1 }
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    init {
        container.serverRegistry.beforeCredentialRetirement { witness ->
            val connection = witness.connection
            val incarnation = witness.credentialIncarnationId
            if (connection != null && incarnation != null) {
                val owner = NativePushOwner(witness.serverId, incarnation, connection.origin.value, credentialHash(connection))
                // No runtime/repository/coordinator lock here: authoritative denial can invoke
                // credential CAS while holding repository admission. Durable retirement precedes
                // cancellation and the registry commit; a failed retirement refuses that CAS.
                val retired = registry.retire(owner)
                cancelOwner(owner)
                retired?.let { UnifiedPush.unregister(context, instance = it.instance) }
            }
        }
    }

    /** Hold immediately before final publication in deterministic retirement race fixtures. */
    @Volatile internal var beforeDisplayForTesting: () -> Unit = {}
    @Volatile internal var beforeNotifyForTesting: () -> Unit = {}
    @Volatile internal var beforeDisableRetirementForTesting: () -> Unit = {}
    @Volatile internal var displayClockForTesting: () -> Long = System::currentTimeMillis

    /** Resume only records whose exact saved owner and committed incarnation are still present. */
    fun resume() = synchronized(lock) {
        if (!container.serverOwnedEntryPointsEnabled) return@synchronized
        val runtimes = container.serverRuntimeManager.all().associateBy { it.owner.serverId }
        registry.enrollments().forEach { (owner, state) ->
            val runtime = runtimes[owner.serverId]
            val lane = runtime?.background
            val actor = lane?.repository?.readContext()
            val live = state.takeIf { !it.retired && lane != null && actor != null && current(lane, actor, owner, it) }
            if (live != null) {
                if (UnifiedPush.getAckDistributor(context) != null) {
                    UnifiedPush.register(context, instance = live.instance, messageForDistributor = "Collie")
                }
            } else {
                retireLocal(owner, state)
            }
        }
    }

    suspend fun enable(activity: Activity, serverId: ServerId, expectedIncarnation: String? = null): Boolean {
        if (!container.serverOwnedEntryPointsEnabled) return false
        ensureChannel()
        val existingRoute = synchronized(lock) { enrollment(serverId) }
        if (hasPermission() && existingRoute != null &&
            (expectedIncarnation == null || existingRoute.owner.credentialIncarnation == expectedIncarnation) &&
            current(existingRoute.lane, existingRoute.actor, existingRoute.owner, existingRoute.state) &&
            UnifiedPush.getAckDistributor(context) != null) {
            registerOwner(serverId, existingRoute.state.instance)
            return true
        }
        val lane = container.serverRuntimeManager.find(serverId)?.background ?: return false
        val actor = lane.repository.readContext() ?: return false
        val committed = lane.connectionStore.captureServerCommitted()
        if (expectedIncarnation != null && committed.credentialIncarnationId != expectedIncarnation) return false
        val connection = actor.connection.takeIf { it.isPaired } ?: return false
        val incarnation = committed.credentialIncarnationId ?: return false
        val owner = NativePushOwner(serverId, incarnation, connection.origin.value, credentialHash(connection))
        if (!current(lane, actor, owner, null)) return false
        val configuration = request(lane, actor, "GET", null) ?: return false
        if ((configuration["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return false
        val signingPublicKey = configuration.string("signingPublicKey") ?: return false

        val instance = synchronized(lock) {
            if (!current(lane, actor, owner, null)) return@synchronized null
            val existing = lane.pushAccess.read(actor)
            if (existing != null && !existing.retired && current(lane, actor, owner, existing)) {
                existing.instance
            } else {
                val created = PushEnrollment(
                    instance = UUID.randomUUID().toString(), origin = owner.origin,
                    incarnation = owner.credentialIncarnation, credentialHash = owner.credentialHash,
                    signingPublicKey = signingPublicKey,
                )
                if (!lane.pushAccess.write(actor, created)) return@synchronized null
                statusChanged()
                created.instance
            }
        } ?: return false

        withContext(Dispatchers.Main) {
            UnifiedPush.tryUseCurrentOrDefaultDistributor(activity) { success ->
                if (success) registerOwner(serverId, instance)
            }
        }
        return true
    }

    fun enqueueEndpoint(endpoint: PushEndpoint, instance: String) {
        tasks.launch { acceptEndpoint(endpoint, instance) }
    }

    private suspend fun acceptEndpoint(endpoint: PushEndpoint, instance: String) {
        if (!container.serverOwnedEntryPointsEnabled) return
        if (endpoint.temporary || endpoint.pubKeySet == null) return
        val route = route(instance)
        if (route == null) return
        val (lane, actor, owner, state) = route
        if (!current(lane, actor, owner, state)) return
        val keys = endpoint.pubKeySet ?: return
        val body = buildJsonObject {
            put("installationId", instance); put("endpoint", endpoint.url)
            putJsonObject("keys") { put("p256dh", keys.pubKey); put("auth", keys.auth) }
        }
        val response = request(lane, actor, "POST", body) ?: return
        synchronized(lock) {
            if (!current(lane, actor, owner, null)) return
            val latest = lane.pushAccess.read(actor) ?: return
            if (latest.instance != instance || !current(lane, actor, owner, latest)) return
            val registration = response.string("registrationId")?.takeIf { Regex("[A-Za-z0-9_-]{16,128}").matches(it) } ?: return
            val key = response.string("signingPublicKey")?.takeIf { it == latest.signingPublicKey } ?: return
            val replacement = latest.copy(
                endpoint = endpoint.url, p256dh = keys.pubKey, auth = keys.auth,
                registrationId = registration, signingPublicKey = key,
                bindingId = response.string("bindingId"),
                bindingRevision = response["bindingRevision"]?.jsonPrimitive?.longOrNull,
                sequences = if (latest.registrationId == registration) latest.sequences
                    else registry.registrationWatermarks(owner, instance, registration).orEmpty(),
            )
            if (!lane.pushAccess.compareAndSet(actor, latest, replacement)) return
            statusChanged()
        }
    }

    fun receive(content: ByteArray, decrypted: Boolean, instance: String) = synchronized(lock) {
        if (!container.serverOwnedEntryPointsEnabled) return@synchronized
        val route = route(instance)
        if (route == null) return@synchronized
        val (lane, actor, owner, state) = route
        if (!current(lane, actor, owner, state)) return@synchronized
        val accepted = lane.pushAccess.accept(actor, content, decrypted, instance) ?: return@synchronized
        if (!stillCurrent(lane, actor, owner)) return@synchronized
        if (accepted is NativePushReceiverCustody.Accepted.Retired) {
            retireLocal(owner, accepted.enrollment)
            return@synchronized
        }
        val display = accepted as NativePushReceiverCustody.Accepted.Display
        val enrollment = display.enrollment
        val decoded = display.payload
        val tag = notificationTag(owner, enrollment.instance, decoded.slot)
        if (decoded.kind == "clear") { manager.cancel(tag, 0); return@synchronized }
        if (!hasPermission()) return@synchronized
        ensureChannel()
        val data = "collie-push://${owner.serverId.value}/${owner.credentialIncarnation}/${enrollment.instance}/${decoded.slot}"
        val tap = Intent(context, NativePushTapActivity::class.java)
            .putExtra(EXTRA_INSTANCE, enrollment.instance)
            .putExtra(EXTRA_SERVER_ID, owner.serverId.value)
            .putExtra(EXTRA_INCARNATION, owner.credentialIncarnation)
            .putExtra(EXTRA_PAYLOAD, display.rawPayload)
            .setData(android.net.Uri.parse(data))
        val pending = PendingIntent.getActivity(
            context, requestCode(owner, enrollment.instance, decoded.slot), tap,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val serverName = container.serverRegistry.find(owner.serverId)?.savedServer?.friendlyName ?: "Collie"
        val title = "${decoded.title.orEmpty()} · $serverName"
        beforeDisplayForTesting()
        CredentialPublicationFence.withLock {
            registry.withActiveEnrollment(owner, enrollment.instance) { latest ->
                beforeNotifyForTesting()
                val remainingLifetime = decoded.expiresAt - displayClockForTesting()
                if (remainingLifetime > 0 && latest.registrationId == enrollment.registrationId &&
                    latest.signingPublicKey == enrollment.signingPublicKey &&
                    latest.sequences[decoded.slot] == decoded.sequence && committedOwnerCurrent(owner, actor.connection)
                ) {
                    manager.notify(tag, 0, NotificationCompat.Builder(context, CHANNEL)
                        .addExtras(android.os.Bundle().apply {
                            putString(EXTRA_BINDING_ID, latest.bindingId)
                            latest.bindingRevision?.let { putLong(EXTRA_BINDING_REVISION, it) }
                            putString(EXTRA_REGISTRATION_ID, latest.registrationId)
                        })
                        .setSmallIcon(R.drawable.ic_notification_icon).setContentTitle(title).setContentText(decoded.body)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(decoded.body)).setContentIntent(pending)
                        .setAutoCancel(true).setOnlyAlertOnce(!decoded.renotify)
                        .setTimeoutAfter(remainingLifetime).build())
                }
            }
        }
    }

    /** A tap resolves to a server-owned address and carries the enrollment's original incarnation. */
    internal fun tap(instance: String?, serverId: String?, incarnation: String?, payload: String?): ServerNavigationEnvelope? = synchronized(lock) {
        if (!container.serverOwnedEntryPointsEnabled) return@synchronized null
        val parsedId = runCatching { serverId?.let(ServerId::parse) }.getOrNull() ?: return@synchronized null
        val owner = registry.ownerForInstance(instance ?: return@synchronized null) ?: return@synchronized null
        if (owner.serverId != parsedId || owner.credentialIncarnation != incarnation) return@synchronized null
        val record = container.serverRegistry.find(owner.serverId) ?: return@synchronized null
        val connection = record.activeConnection ?: return@synchronized null
        if (record.credentialIncarnationId != owner.credentialIncarnation || credentialHash(connection) != owner.credentialHash) return@synchronized null
        val state = registry.readInstance(owner, instance) ?: return@synchronized null
        if (state.retired || state.registrationId == null) return@synchronized null
        val decoded = NativePushPayload.decode(payload ?: return@synchronized null, state.registrationId, System.currentTimeMillis()) ?: return@synchronized null
        if (state.sequences[decoded.slot] != decoded.sequence || decoded.kind == "clear") return@synchronized null
        val target = when (val decodedTarget = decoded.target) {
            is NativePushPayload.Target.Home -> NavigationTarget(NavigationTargetKind.SERVER_HOME, scope = decodedTarget.scope)
            is NativePushPayload.Target.Pane -> NavigationTarget(NavigationTargetKind.PUSH_TAP, scope = decodedTarget.address.scope, subjectId = decodedTarget.address.paneId)
            NativePushPayload.Target.Updates -> NavigationTarget(NavigationTargetKind.UPDATES)
            null -> return@synchronized null
        }
        ServerNavigationEnvelope(owner.serverId, target, expectedCredentialIncarnation = owner.credentialIncarnation)
    }

    internal fun retireLocal(owner: NativePushOwner, state: PushEnrollment? = registry.read(owner)) = synchronized(lock) {
        val captured = state ?: return@synchronized
        val retired = registry.retireInstance(owner, captured.instance) ?: return@synchronized
        cancelRetiredEnrollment(owner, retired)
    }

    fun unregistered(instance: String) = synchronized(lock) {
        if (!container.serverOwnedEntryPointsEnabled) return@synchronized
        val owner = registry.ownerForInstance(instance) ?: return@synchronized
        val state = registry.readInstance(owner, instance) ?: return@synchronized
        if (!state.retired) retireLocal(owner, state)
    }

    suspend fun disable(serverId: ServerId, expectedIncarnation: String? = null) {
        val route = synchronized(lock) { enrollment(serverId) } ?: return
        val (lane, actor, owner, state) = route
        if (expectedIncarnation != null && owner.credentialIncarnation != expectedIncarnation) return
        if (state.retired) return
        val authorized = current(lane, actor, owner, state)
        beforeDisableRetirementForTesting()
        val retired = synchronized(lock) { registry.retireInstance(owner, state.instance) } ?: return
        // A newer same-owner instance may already be enabled by the time cleanup runs. Its tags,
        // PendingIntents and distributor registration are not part of this captured disable.
        cancelRetiredEnrollment(owner, retired)
        if (authorized && state.registrationId != null) {
            request(lane, actor, "DELETE", buildJsonObject { put("installationId", state.instance) })
        }
    }

    fun status(serverId: ServerId): String {
        if (!hasPermission()) return context.getString(R.string.native_notifications_permission)
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return context.getString(R.string.native_notifications_channel_off)
        val route = enrollment(serverId) ?: return context.getString(R.string.native_notifications_off)
        val (lane, actor, owner, state) = route
        return when {
            state.retired || !current(lane, actor, owner, state) -> context.getString(R.string.native_notifications_off)
            state.registrationId == null || UnifiedPush.getAckDistributor(context) == null -> context.getString(R.string.native_notifications_waiting)
            else -> context.getString(R.string.native_notifications_enrolled)
        }
    }

    fun statusChangesForUi(): StateFlow<Long> = statusChanges

    private fun registerOwner(serverId: ServerId, instance: String? = null) {
        val route = enrollment(serverId) ?: return
        val (lane, actor, owner, state) = route
        if ((instance != null && instance != state.instance) || !current(lane, actor, owner, state)) return
        UnifiedPush.register(context, instance = state.instance, messageForDistributor = "Collie")
    }

    private fun route(instance: String): PushRoute? {
        if (!container.serverOwnedEntryPointsEnabled) return null
        val owner = registry.ownerForInstance(instance) ?: return null
        val lane = container.serverRuntimeManager.find(owner.serverId)?.background ?: return null
        val actor = lane.repository.readContext() ?: return null
        val state = lane.pushAccess.read(actor)?.takeIf { it.instance == instance } ?: return null
        return PushRoute(lane, actor, owner, state)
    }

    private fun enrollment(serverId: ServerId): PushRoute? {
        if (!container.serverOwnedEntryPointsEnabled) return null
        val lane = container.serverRuntimeManager.find(serverId)?.background ?: return null
        val actor = lane.repository.readContext() ?: return null
        val owner = owner(lane, actor) ?: return null
        val state = lane.pushAccess.read(actor) ?: return null
        return PushRoute(lane, actor, owner, state)
    }

    private fun current(lane: com.lateapex.collie.ServerRuntimeLane, actor: ScopedReadContext, owner: NativePushOwner, state: PushEnrollment?): Boolean {
        if (state?.retired == true || actor.connection.isPaired.not() || !lane.repository.isCurrent(actor)) return false
        val committed = runCatching { lane.connectionStore.captureServerCommitted() }.getOrNull() ?: return false
        if (committed.serverId != owner.serverId || committed.connection !== actor.connection ||
            committed.credentialIncarnationId != owner.credentialIncarnation ||
            actor.connection.origin.value != owner.origin || credentialHash(actor.connection) != owner.credentialHash
        ) return false
        if (state != null && (!owner.matches(state) || registry.readInstance(owner, state.instance) != state)) return false
        val record = container.serverRegistry.find(owner.serverId) ?: return false
        return record.activeConnection === actor.connection && record.credentialIncarnationId == owner.credentialIncarnation
    }

    // Callback-free committed authority check for use under the publication fence. Never sample
    // a repository/coordinator here: a credential clear may hold that lock waiting for this fence.
    private fun committedOwnerCurrent(owner: NativePushOwner, connection: Connection): Boolean {
        val record = container.serverRegistry.find(owner.serverId) ?: return false
        return record.activeConnection === connection && record.credentialIncarnationId == owner.credentialIncarnation &&
            connection.origin.value == owner.origin && credentialHash(connection) == owner.credentialHash
    }

    private fun stillCurrent(lane: com.lateapex.collie.ServerRuntimeLane, actor: ScopedReadContext, owner: NativePushOwner) =
        lane.repository.isCurrent(actor) && runCatching { lane.connectionStore.captureServerCommitted() }.getOrNull()?.let {
            it.serverId == owner.serverId && it.connection === actor.connection && it.credentialIncarnationId == owner.credentialIncarnation
        } == true

    private fun owner(lane: com.lateapex.collie.ServerRuntimeLane, actor: ScopedReadContext): NativePushOwner? {
        val committed = runCatching { lane.connectionStore.captureServerCommitted() }.getOrNull() ?: return null
        val incarnation = committed.credentialIncarnationId ?: return null
        if (committed.serverId != lane.owner.serverId || incarnation != lane.owner.credentialIncarnation || actor.connection !== committed.connection) return null
        return NativePushOwner(lane.owner.serverId, incarnation, actor.connection.origin.value, credentialHash(actor.connection))
    }

    private suspend fun request(lane: com.lateapex.collie.ServerRuntimeLane, actor: ScopedReadContext, method: String, body: JsonObject?): JsonObject? {
        return when (val response = lane.repository.nativePush(method, body, actor)) {
            is com.lateapex.collie.network.ApiResult.Success -> response.value
            else -> null
        }
    }

    /** Called only after durable retirement; no repository/coordinator/runtime admission lock. */
    internal fun cancelRetiredEnrollment(owner: NativePushOwner, state: PushEnrollment) {
        CredentialPublicationFence.withLock {
        val prefix = "collie-push:${owner.serverId.value}:${owner.credentialIncarnation}:${state.instance}:"
        manager.activeNotifications.filter { it.tag?.startsWith(prefix) == true }.forEach { manager.cancel(it.tag, it.id) }
        UnifiedPush.unregister(context, instance = state.instance)
        }
        statusChanged()
    }

    /** Caller independently proved the exact inert private-source owner; never unregister it. */
    internal fun cancelRetiredLegacyNotifications(state: PushEnrollment) {
        val tags = state.sequences.keys.mapTo(hashSetOf()) { slot -> "collie-push:${state.instance}:$slot" }
        CredentialPublicationFence.withLock {
            manager.activeNotifications.filter { notification ->
                notification.id == 0 && notification.tag in tags &&
                    !notification.notification.extras.containsKey(EXTRA_REGISTRATION_ID) &&
                    !notification.notification.extras.containsKey(EXTRA_BINDING_ID) &&
                    !notification.notification.extras.containsKey(EXTRA_BINDING_REVISION)
            }.forEach { manager.cancel(it.tag, it.id) }
        }
        statusChanged()
    }

    /** Same enrollment instance can rotate bindings. Clear only the displayed original binding. */
    internal fun cancelRetiredBinding(event: com.lateapex.collie.auth.ProxyBindingRetirement) {
        CredentialPublicationFence.withLock {
        val serverId = event.serverId ?: return@withLock
        val incarnation = event.credentialIncarnation ?: return@withLock
        val prefix = "collie-push:$serverId:$incarnation:"
        // Hold the publication fence across inspect/cancel: a successor cannot replace this same
        // slot/tag after we inspect its predecessor's extras and before cancellation.
        manager.activeNotifications.filter {
            it.tag?.startsWith(prefix) == true && it.notification.extras.getString(EXTRA_BINDING_ID) == event.bindingId &&
                it.notification.extras.getLong(EXTRA_BINDING_REVISION, -1) == event.revision
        }.forEach { manager.cancel(it.tag, it.id) }
        }
        statusChanged()
    }

    private fun cancelOwner(owner: NativePushOwner) {
        val prefix = "collie-push:${owner.serverId.value}:${owner.credentialIncarnation}:"
        manager.activeNotifications.filter { it.tag?.startsWith(prefix) == true }.forEach { manager.cancel(it.tag, it.id) }
    }

    private fun notificationTag(owner: NativePushOwner, instance: String, slot: String) =
        "collie-push:${owner.serverId.value}:${owner.credentialIncarnation}:$instance:$slot"

    private fun requestCode(owner: NativePushOwner, instance: String, slot: String): Int =
        ("${owner.serverId.value}:${owner.credentialIncarnation}:$instance:$slot").hashCode()

    private fun ensureChannel() {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.native_notifications_channel), NotificationManager.IMPORTANCE_DEFAULT))
    }
    private fun hasPermission() = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun credentialHash(connection: Connection) = MessageDigest.getInstance("SHA-256")
        .digest((connection.origin.value + "\u0000" + connection.token.orEmpty()).encodeToByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private data class PushRoute(
        val lane: com.lateapex.collie.ServerRuntimeLane,
        val actor: ScopedReadContext,
        val owner: NativePushOwner,
        val state: PushEnrollment,
    )

    companion object {
        const val CHANNEL = "collie-native-v1"
        const val EXTRA_INSTANCE = "instance"
        const val EXTRA_SERVER_ID = "server_id"
        const val EXTRA_INCARNATION = "incarnation"
        const val EXTRA_PAYLOAD = "payload"
        internal const val EXTRA_BINDING_ID = "push_binding_id"
        internal const val EXTRA_BINDING_REVISION = "push_binding_revision"
        internal const val EXTRA_REGISTRATION_ID = "push_registration_id"
    }
}
