package com.lateapex.collie.data

import com.lateapex.collie.domain.ServerId
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Inert route provenance for local custody. This copies a saved-server destination; it is not a
 * connection, lane, credential, or permission to recover or dispatch an operation.
 */
@Serializable(with = SavedServerCustodyRouteSerializer::class)
data class SavedServerCustodyRoute(
    val serverId: ServerId,
    val credentialIncarnation: String,
    val originalScopedCustodyOwner: ScopedCustodyOwner,
) {
    init {
        require(runCatching { java.util.UUID.fromString(credentialIncarnation).toString() == credentialIncarnation }
            .getOrDefault(false))
    }

    /** Stable routing selector only. The original owner is independently checked in SQL/envelope. */
    val routeHash: String get() = digest("saved-server-route-v1", serverId.value, credentialIncarnation)

    /** Non-bearer owner witness for SQL predicates and envelope validation. */
    val ownerHash: String get() = originalScopedCustodyOwner.storageIdentity

    override fun toString(): String = "SavedServerCustodyRoute(<redacted>)"

    companion object {
        private fun digest(vararg parts: String): String {
            val sha = MessageDigest.getInstance("SHA-256")
            parts.forEach { part ->
                val bytes = part.encodeToByteArray()
                sha.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                sha.update(bytes)
            }
            return sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}

/** Copies routing and the exact original owner from one committed actor snapshot. */
internal fun ScopedReadContext.savedServerCustodyRoute(): SavedServerCustodyRoute? {
    if (!committedStore) return null
    val serverId = committedServerId ?: return null
    val incarnation = connectionIncarnation ?: return null
    return SavedServerCustodyRoute(serverId, incarnation, custodyOwner)
}

/** ServerId stays outside foundation serialization; only this local DTO stores its string value. */
@Serializable
private data class SavedServerCustodyRouteDto(
    val serverId: String,
    val credentialIncarnation: String,
    val originalScopedCustodyOwner: ScopedCustodyOwner,
)

internal object SavedServerCustodyRouteSerializer : KSerializer<SavedServerCustodyRoute> {
    private val delegate = SavedServerCustodyRouteDto.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: SavedServerCustodyRoute) {
        val jsonEncoder = encoder as? JsonEncoder ?: throw SerializationException("Saved-server route requires local JSON custody")
        jsonEncoder.encodeJsonElement(Json.encodeToJsonElement(delegate, SavedServerCustodyRouteDto(
            value.serverId.value, value.credentialIncarnation, value.originalScopedCustodyOwner,
        )))
    }

    override fun deserialize(decoder: Decoder): SavedServerCustodyRoute {
        val jsonDecoder = decoder as? JsonDecoder ?: throw SerializationException("Saved-server route requires local JSON custody")
        val dto = jsonDecoder.decodeJsonElement().let { Json.decodeFromJsonElement(delegate, it) }
        return SavedServerCustodyRoute(
            ServerId.parse(dto.serverId), dto.credentialIncarnation, dto.originalScopedCustodyOwner,
        )
    }
}
