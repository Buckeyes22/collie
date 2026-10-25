package com.lateapex.collie.data

import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.ServerId
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable

/** Non-authorizing original-owner evidence; stored atomically with the registry tombstone. */
@Serializable
internal data class SavedServerRemovalReceipt(
    val operationId: String,
    val serverId: String,
    val credentialRevision: Long,
    val credentialIncarnation: String?,
    val origin: String,
    val friendlyName: String,
    val originalOwner: ScopedCustodyOwner?,
    val requiredSteps: List<String>,
    val kind: String = "remove",
    val replacementIncarnation: String? = null,
    val replacementOwner: ScopedCustodyOwner? = null,
    val completedSteps: List<String> = emptyList(),
    val originalPushCredentialHash: String? = null,
    val originalNavigationRevision: Long? = null,
) {
    val id: ServerId get() = ServerId.parse(serverId)
    val route: SavedServerCustodyRoute? get() = credentialIncarnation?.let { incarnation ->
        originalOwner?.let { SavedServerCustodyRoute(id, incarnation, it) }
    }
    val complete: Boolean get() = completedSteps.toSet() == requiredSteps.toSet()
    internal fun validate() {
        require(UUID.fromString(operationId).toString() == operationId)
        ServerId.parse(serverId)
        require(kind in setOf("remove", "repair"))
        require((kind == "repair") == (replacementIncarnation != null && replacementOwner != null))
        replacementIncarnation?.let { require(UUID.fromString(it).toString() == it && it != credentialIncarnation) }
        require(originalNavigationRevision == null || kind == "remove" && originalNavigationRevision >= 0)
        require(replacementOwner == null || replacementOwner.origin == origin && replacementOwner.mount == origin &&
            replacementOwner.pairedDeviceIdentity.matches(Regex("[a-f0-9]{64}")))
        require(credentialRevision >= 0 && origin.length in 1..2048 && friendlyName.length in 1..80)
        require(credentialIncarnation == null || UUID.fromString(credentialIncarnation).toString() == credentialIncarnation)
        require(originalOwner == null || originalOwner.origin == origin && originalOwner.mount == origin &&
            originalOwner.pairedDeviceIdentity.matches(Regex("[a-f0-9]{64}")))
        require(credentialIncarnation == null || originalOwner != null)
        require(originalPushCredentialHash == null || originalPushCredentialHash.matches(Regex("[a-f0-9]{64}")))
        require((originalOwner == null) == (originalPushCredentialHash == null))
        require(requiredSteps.size in 1..32 && requiredSteps.distinct() == requiredSteps)
        require(requiredSteps.all { it.matches(Regex("[a-z][a-z0-9-]{0,63}")) })
        require(completedSteps.distinct() == completedSteps && completedSteps.all { it in requiredSteps })
    }
    override fun toString() = "SavedServerRemovalReceipt(operationId=$operationId, completed=${completedSteps.size}/${requiredSteps.size})"
}

/** Exactly the existing CollieRepository custody identity, never a restorable actor. */
internal fun removalOriginalOwner(connection: Connection, incarnation: String?): ScopedCustodyOwner {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("collie.native.custody.v1\u0000".encodeToByteArray())
    (listOf(connection.origin.value, connection.token.orEmpty()) + listOfNotNull(incarnation)).forEach {
        val bytes = it.encodeToByteArray()
        digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array()); digest.update(bytes)
    }
    return ScopedCustodyOwner(connection.origin.value, connection.origin.value,
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
}

internal class DeferredServerRemoval internal constructor(
    val receipt: SavedServerRemovalReceipt?,
    val conflict: ServerRegistryRecord?,
    val committed: Boolean,
    val capture: ServerRegistryCapture? = null,
    private val notify: () -> Unit,
) {
    private val published = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Must follow synchronous original-owner admission closure outside the credential fence. */
    fun publish() { if (published.compareAndSet(false, true)) notify() }
}

internal fun removalPushCredentialHash(connection: Connection): String = MessageDigest.getInstance("SHA-256")
    .digest((connection.origin.value + "\u0000" + connection.token.orEmpty()).encodeToByteArray())
    .joinToString("") { "%02x".format(it.toInt() and 255) }
