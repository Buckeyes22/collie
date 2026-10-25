# MS-005 saved-server domain contract

Implemented in [android/app/src/main/java/com/lateapex/collie/domain/SavedServer.kt](android/app/src/main/java/com/lateapex/collie/domain/SavedServer.kt), consistent with [ADR 0106](.adr/0106-direct-android-servers-keep-owner-and-lane-identity.md) and design spec §4.

```kotlin
@JvmInline
value class ServerId private constructor(val value: String) {
    companion object { fun random(): ServerId; fun parse(value: String): ServerId }
}

data class SavedServer(
    val id: ServerId,
    val friendlyName: String,
    val connection: Connection,
    val colorKey: String? = null,
    val monitoringEnabled: Boolean = true,
    val sortOrder: Int = 0,
)

sealed interface DashboardSelection {
    data object AllServers : DashboardSelection
    data class OneServer(val serverId: ServerId) : DashboardSelection
}

data class OwnedPaneAddress(val serverId: ServerId, val address: PaneAddress) {
    val canonicalKey: String
}

data class OwnedWorkspaceAddress(val serverId: ServerId, val scope: Scope, val workspaceId: String) {
    val canonicalKey: String
}
```

`ServerId.random()` allocates a canonical UUIDv4 independently of server name, origin and connection credentials. `SavedServer.connection.label` remains the existing device/pairing label; `friendlyName` is local display metadata. `normalizedBaseUrl` and `hasSameNormalizedBaseUrl` operate on `CollieOrigin` values obtained at the existing `OriginValidator` boundary. That validator already normalizes scheme/host/default port/root slash and mount trailing slash, while retaining distinct mounts. Registry insertion must reject another record with the same normalized origin; same-host different-mount origins are distinct records.

`OwnedPaneAddress.canonicalKey` and `OwnedWorkspaceAddress.canonicalKey` include the server ID plus the complete existing inner scope and target. The versioned tuple encoding is injective over JVM strings and distinguishes null from empty, delimiter-containing values, composed versus precomposed Unicode, and supplementary UTF-16 values. Keys are local lookup identities only; they do not authorize requests. The types leave `Scope`, `PaneAddress`, API parameters and server response models unchanged.

`SavedServer` supplies local metadata but intentionally does not define registry revisions or credential incarnation; those belong to MS-006's committed-record witness. It is a data class for immutable metadata ergonomics with a custom redacted `toString()` that omits the entire `Connection`. Server-owned destinations also do not carry a lane ID; MS-007 keeps lane identity process-local and MS-009 re-resolves saved IDs into a fresh lane on restoration.
