package com.lateapex.collie.domain

import java.util.Base64
import java.util.UUID

/** Stable local lookup identity for one saved Collie server. It is never a URL or credential. */
@JvmInline
value class ServerId private constructor(val value: String) {
    override fun toString(): String = value

    companion object {
        /** Allocate a fresh canonical random UUID for a newly inserted server record. */
        fun random(): ServerId = ServerId(UUID.randomUUID().toString())

        /** Parse only canonical lower-case UUIDv4 values created for local server records. */
        fun parse(value: String): ServerId {
            require(CANONICAL_UUID.matches(value)) { "Server ID must be a canonical UUID" }
            val uuid = UUID.fromString(value)
            require(uuid.version() == 4 && uuid.variant() == 2) { "Server ID must be a random UUIDv4" }
            return ServerId(value)
        }

        private val CANONICAL_UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    }
}

/**
 * One saved direct connection and its local presentation/monitoring metadata.
 * `friendlyName` is phone-local; `connection.label` remains the existing pairing/device label.
 * This is deliberately not a generated data-class diagnostic because it holds a credential.
 */
data class SavedServer(
    val id: ServerId,
    val friendlyName: String,
    val connection: Connection,
    val colorKey: String? = null,
    val monitoringEnabled: Boolean = true,
    val sortOrder: Int = 0,
) {
    init {
        require(friendlyName.isNotBlank() && friendlyName.length <= MAX_FRIENDLY_NAME_LENGTH) {
            "Friendly server name must contain 1..$MAX_FRIENDLY_NAME_LENGTH characters"
        }
        require(colorKey == null || COLOR_KEY.matches(colorKey)) { "Invalid server color key" }
        require(sortOrder >= 0) { "Server sort order cannot be negative" }
    }

    /** `connection.origin` must come from the existing OriginValidator boundary. */
    val normalizedBaseUrl: CollieOrigin get() = connection.origin

    /** Origins are compared after the existing validator has normalized HTTPS host, port and mount. */
    fun hasSameNormalizedBaseUrl(other: SavedServer): Boolean = normalizedBaseUrl == other.normalizedBaseUrl

    override fun toString(): String =
        "SavedServer(id=$id, friendlyName=$friendlyName, connection=<redacted>, colorKey=$colorKey, monitoringEnabled=$monitoringEnabled, sortOrder=$sortOrder)"

    companion object {
        const val MAX_FRIENDLY_NAME_LENGTH = 80
        private val COLOR_KEY = Regex("[a-z0-9_-]{1,32}")
    }
}

/** The dashboard's outer selection; Crew host/session selection remains inside one server. */
sealed interface DashboardSelection {
    data object AllServers : DashboardSelection
    data class OneServer(val serverId: ServerId) : DashboardSelection
}

/** A pane address nested under its saved direct server. This locates a pane; it grants no authority. */
data class OwnedPaneAddress(
    val serverId: ServerId,
    val address: PaneAddress,
) {
    /** Stable, unambiguous local key including server, host, session, dashboard breadth and pane. */
    val canonicalKey: String
        get() = CanonicalOwnedKey.encode(
            "pane",
            listOf(
                serverId.value,
                address.scope.host,
                address.scope.session,
                address.scope.viewAll.toString(),
                address.paneId,
            ),
        )
}

/** A workspace destination nested under its saved direct server and existing inner scope. */
data class OwnedWorkspaceAddress(
    val serverId: ServerId,
    val scope: Scope,
    val workspaceId: String,
) {
    init {
        require(workspaceId.isNotBlank()) { "Workspace ID cannot be blank" }
    }

    /** Stable, unambiguous local key including server, host, session, breadth and workspace. */
    val canonicalKey: String
        get() = CanonicalOwnedKey.encode(
            "workspace",
            listOf(serverId.value, scope.host, scope.session, scope.viewAll.toString(), workspaceId),
        )
}

/** Versioned, injective encoding for local owner/destination tuples, including nullable fields. */
internal object CanonicalOwnedKey {
    fun encode(namespace: String, fields: List<String?>): String = buildString {
        append("owned-key-v1|")
        append(encodeString(namespace))
        append(fields.size)
        append('|')
        fields.forEach { field ->
            if (field == null) {
                append("N;")
            } else {
                append(encodeString(field))
            }
        }
    }

    /** UTF-16 code-unit bytes preserve every JVM String, including combining and supplementary text. */
    private fun encodeString(value: String): String {
        val bytes = ByteArray(value.length * 2)
        value.forEachIndexed { index, char ->
            bytes[index * 2] = (char.code ushr 8).toByte()
            bytes[index * 2 + 1] = char.code.toByte()
        }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        return "S${value.length}:$encoded;"
    }
}
