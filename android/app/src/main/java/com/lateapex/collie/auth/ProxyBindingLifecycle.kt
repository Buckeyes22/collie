package com.lateapex.collie.auth

import com.lateapex.collie.data.ProxyIdentityStore
import com.lateapex.collie.data.LaneOwner
import kotlinx.serialization.Serializable

/** Exact authenticated enrollment retirement. B22 must acknowledge only after its durable signed
 * consumer/tombstone commits; merely observing an event never acknowledges it. */
@Serializable
data class ProxyBindingRetirement(
    val bindingId: String,
    val revision: Long,
    val serverId: String? = null,
    val credentialIncarnation: String? = null,
) {
    init {
        require(bindingId.matches(Regex("[A-Za-z0-9_-]{16,64}")) && revision > 0)
        require((serverId == null) == (credentialIncarnation == null))
        if (serverId != null) {
            com.lateapex.collie.domain.ServerId.parse(serverId)
            require(credentialIncarnation!!.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
        }
    }
    override fun toString(): String = "ProxyBindingRetirement(bindingId=<redacted>, revision=$revision, ownerQualified=${serverId != null})"

    companion object {
        internal fun forActor(bindingId: String, revision: Long, actor: com.lateapex.collie.data.ScopedReadContext): ProxyBindingRetirement {
            val serverId = actor.committedServerId
            val incarnation = actor.connectionIncarnation
            if (serverId == null) return ProxyBindingRetirement(bindingId, revision)
            require(incarnation != null) { "Committed credential incarnation required" }
            return ProxyBindingRetirement(bindingId, revision, serverId.value, incarnation)
        }
    }
}
class ProxyBindingLifecycle internal constructor(private val store: ProxyIdentityStore? = null) {
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(ProxyBindingRetirement) -> Unit>()
    private data class OwnerListener(val serverId: String, val incarnation: String, val callback: (ProxyBindingRetirement) -> Unit)
    private val ownerListeners = java.util.concurrent.CopyOnWriteArrayList<OwnerListener>()
    fun observe(listener: (ProxyBindingRetirement) -> Unit): AutoCloseable {
        listeners.add(listener)
        try { pendingLegacy().forEach(listener) }
        catch (failure: Throwable) { listeners.remove(listener); throw failure }
        return AutoCloseable { listeners.remove(listener) }
    }
    fun observeOwner(serverId: String, credentialIncarnation: String, listener: (ProxyBindingRetirement) -> Unit): AutoCloseable {
        com.lateapex.collie.domain.ServerId.parse(serverId)
        require(credentialIncarnation.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
        val owner = OwnerListener(serverId, credentialIncarnation, listener)
        ownerListeners.add(owner)
        try { pending(LaneOwner(com.lateapex.collie.domain.ServerId.parse(serverId), credentialIncarnation)).forEach(listener) }
        catch (failure: Throwable) { ownerListeners.remove(owner); throw failure }
        return AutoCloseable { ownerListeners.remove(owner) }
    }
    fun pending(): List<ProxyBindingRetirement> = store?.pendingRetirements() ?: emptyList()
    internal fun pendingLegacy(): List<ProxyBindingRetirement> = store?.pendingLegacyRetirements() ?: emptyList()
    internal fun pending(owner: LaneOwner): List<ProxyBindingRetirement> = store?.pendingRetirements(owner) ?: emptyList()
    fun acknowledge(event: ProxyBindingRetirement) { store?.acknowledgeRetirement(event) }
    internal fun publish(event: ProxyBindingRetirement) {
        if (event.serverId == null) listeners.forEach { it(event) }
        else ownerListeners.filter { it.serverId == event.serverId && it.incarnation == event.credentialIncarnation }
            .forEach { it.callback(event) }
    }
    internal fun retire(bindingId: String, revision: Long) {
        require(bindingId.matches(Regex("[A-Za-z0-9_-]{16,64}")) && revision > 0)
        publish(ProxyBindingRetirement(bindingId, revision))
    }
}
