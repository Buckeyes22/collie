package com.lateapex.collie.data

/** Parse only the injective formats actually written by LocalDraftCustody. */
internal fun legacyDraftScope(key: String, source: StartupMigrationSource): RetainedReadScope? = try {
    require(key.length <= 4096)
    val fields: List<String>
    if (key.startsWith("draft:v2:")) {
        var offset = "draft:v2:".length
        fields = (0..4).map {
            val separator = key.indexOf(':', offset)
            require(separator > offset && separator - offset <= 4)
            val length = key.substring(offset, separator).toInt()
            require(length in 0..2048 && separator + 1 + length <= key.length)
            key.substring(separator + 1, separator + 1 + length).also { offset = separator + 1 + length }
        }
        require(key.substring(offset) == "0") // All-scope drafts are never persisted.
    } else {
        fields = key.split('|')
        require(fields.size == 5)
    }
    val owner = requireNotNull(source.originalOwner)
    require(fields[0] == owner.origin && fields[1] == owner.pairedDeviceIdentity && fields[4].isNotBlank())
    RetainedReadScope(owner, requireNotNull(source.originalIncarnation), fields[2].ifEmpty { null }, fields[3].ifEmpty { null }, fields[4])
} catch (_: Exception) { null }

/** Mirrors LocalDraftCustody.key followed by NativePreferences' stored custody prefix. */
internal fun migratedPaneDraftStorageKey(legacy: String, route: SavedServerCustodyRoute): String =
    "draft:server-route:v1:${route.routeHash}:${route.ownerHash}:draft:server-route:v1:${route.routeHash}:$legacy"
