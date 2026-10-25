package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.ServerRegistryStore
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId

/**
 * A lightweight address for a server-owned screen. It is a lookup request only: it contains no
 * Connection, URL, token, actor, content, or lane, and resolving it never restores write authority.
 */
internal data class ServerNavigationEnvelope(
    val serverId: ServerId,
    val target: NavigationTarget,
    /** Present only when recovery must remain bound to the credential incarnation that created it. */
    val expectedCredentialIncarnation: String? = null,
    val restoreMode: NavigationRestoreMode = NavigationRestoreMode.ADDRESS_ONLY,
    val dashboardReturn: DashboardReturn? = null,
) {
    init {
        require(expectedCredentialIncarnation == null || validIncarnation(expectedCredentialIncarnation))
        require(restoreMode != NavigationRestoreMode.RECOVERY || expectedCredentialIncarnation != null) {
            "Recovery restoration requires its original credential incarnation"
        }
        require(target.kind !in INCARNATION_BOUND_TARGETS || expectedCredentialIncarnation != null) {
            "Callback and notification recovery need their original credential incarnation"
        }
        require(target.kind != NavigationTargetKind.WAIT || target.resourceId == null ||
            restoreMode == NavigationRestoreMode.RECOVERY && expectedCredentialIncarnation != null) {
            "An existing wait ID requires exact-incarnation recovery"
        }
    }

    fun toBundle(): Bundle = Bundle().apply {
        putInt(KEY_VERSION, VERSION)
        putString(KEY_SERVER_ID, serverId.value)
        putString(KEY_KIND, target.kind.wireValue)
        putString(KEY_HOST, target.scope.host)
        putString(KEY_SESSION, target.scope.session)
        putBoolean(KEY_VIEW_ALL, target.scope.viewAll)
        putString(KEY_SUBJECT, target.subjectId)
        putString(KEY_WORKSPACE, target.workspaceId)
        putString(KEY_TAB, target.tabId)
        putString(KEY_RESOURCE, target.resourceId)
        putString(KEY_EXPECTED_INCARNATION, expectedCredentialIncarnation)
        putString(KEY_RESTORE_MODE, restoreMode.wireValue)
        dashboardReturn?.let { back ->
            putString(KEY_RETURN_SELECTION, when (val selection = back.selection) {
                DashboardSelection.AllServers -> RETURN_ALL
                is DashboardSelection.OneServer -> selection.serverId.value
            })
            putInt(KEY_RETURN_POSITION, back.position)
        }
    }

    fun putOn(intent: Intent): Intent = intent.putExtra(EXTRA_SERVER_NAVIGATION, toBundle())

    /** A destination address carries no actor; callers must resolve again and allocate a fresh lane. */
    fun resolve(registry: ServerRegistryStore): DestinationResolution = resolve(registry::find)

    /** Test seam for a committed lookup; production callers use the [ServerRegistryStore] overload. */
    internal fun resolve(findCommitted: (ServerId) -> ServerRegistryRecord?): DestinationResolution {
        val record = findCommitted(serverId)
            ?: return DestinationResolution.Refused(DestinationRefusal.UnknownOrRemovedServer)
        if (record.serverId != serverId) return DestinationResolution.Refused(DestinationRefusal.RecordIdentityMismatch)
        val currentIncarnation = record.credentialIncarnationId
        if (expectedCredentialIncarnation != null && expectedCredentialIncarnation != currentIncarnation) {
            return DestinationResolution.Refused(DestinationRefusal.CredentialReplaced)
        }
        // A metadata row can remain after credential clear. It is not a routable connection even
        // when the envelope is only an address; callers may separately show an unavailable row.
        if (record.activeConnection == null) {
            return DestinationResolution.Refused(DestinationRefusal.CredentialUnavailable)
        }
        val safeReturn = dashboardReturn?.let { back ->
            val selectedId = (back.selection as? DashboardSelection.OneServer)?.serverId
            if (selectedId != null && findCommitted(selectedId)?.serverId != selectedId) {
                DashboardReturn(DashboardSelection.AllServers, position = 0)
            } else back
        }
        return DestinationResolution.Resolved(
            ResolvedServerDestination(
                serverId = serverId,
                target = target,
                dashboardReturn = safeReturn,
                currentCredentialIncarnation = currentIncarnation,
                restoreMode = restoreMode,
                expectedIncarnationMatched = expectedCredentialIncarnation != null,
            ),
        )
    }

    companion object {
        const val EXTRA_SERVER_NAVIGATION = "com.lateapex.collie.extra.SERVER_NAVIGATION_V1"
        private const val VERSION = 1
        private const val KEY_VERSION = "version"
        private const val KEY_SERVER_ID = "server_id"
        private const val KEY_KIND = "kind"
        private const val KEY_HOST = "host"
        private const val KEY_SESSION = "session"
        private const val KEY_VIEW_ALL = "view_all"
        private const val KEY_SUBJECT = "subject"
        private const val KEY_WORKSPACE = "workspace"
        private const val KEY_TAB = "tab"
        private const val KEY_RESOURCE = "resource"
        private const val KEY_EXPECTED_INCARNATION = "expected_incarnation"
        private const val KEY_RESTORE_MODE = "restore_mode"
        private const val KEY_RETURN_SELECTION = "return_selection"
        private const val KEY_RETURN_POSITION = "return_position"
        private const val RETURN_ALL = "all-servers"
        private val OPTIONAL_STRING_KEYS = setOf(
            KEY_HOST,
            KEY_SESSION,
            KEY_SUBJECT,
            KEY_WORKSPACE,
            KEY_TAB,
            KEY_RESOURCE,
            KEY_EXPECTED_INCARNATION,
        )
        private val INCARNATION_BOUND_TARGETS = setOf(NavigationTargetKind.PROXY_CALLBACK, NavigationTargetKind.PUSH_TAP)

        fun fromIntent(intent: Intent?): NavigationDecodeResult {
            if (intent == null || !intent.hasExtra(EXTRA_SERVER_NAVIGATION)) {
                return NavigationDecodeResult.Refused(NavigationDecodeRefusal.MissingEnvelope)
            }
            val raw = runCatching { intent.getBundleExtra(EXTRA_SERVER_NAVIGATION) }.getOrNull()
                ?: return NavigationDecodeResult.Refused(NavigationDecodeRefusal.InvalidEnvelope)
            return fromBundle(raw)
        }

        fun fromBundle(bundle: Bundle?): NavigationDecodeResult {
            if (bundle == null) return NavigationDecodeResult.Refused(NavigationDecodeRefusal.MissingEnvelope)
            return try {
                val version = bundle.intValue(KEY_VERSION) ?: return invalid()
                if (version != VERSION) return NavigationDecodeResult.Refused(NavigationDecodeRefusal.UnsupportedVersion)
                val idText = bundle.stringValue(KEY_SERVER_ID) ?: return invalid()
                val serverId = runCatching { ServerId.parse(idText) }.getOrNull()
                    ?: return NavigationDecodeResult.Refused(NavigationDecodeRefusal.InvalidServerId)
                val kindText = bundle.stringValue(KEY_KIND) ?: return invalid()
                val kind = NavigationTargetKind.fromWire(kindText)
                    ?: return NavigationDecodeResult.Refused(NavigationDecodeRefusal.InvalidTarget)
                if (OPTIONAL_STRING_KEYS.any { !bundle.hasValidOptionalString(it) }) return invalid()
                val host = bundle.optionalString(KEY_HOST)
                val session = bundle.optionalString(KEY_SESSION)
                val viewAll = bundle.booleanValue(KEY_VIEW_ALL) ?: return invalid()
                val subject = bundle.optionalString(KEY_SUBJECT)
                val workspace = bundle.optionalString(KEY_WORKSPACE)
                val tab = bundle.optionalString(KEY_TAB)
                val resource = bundle.optionalString(KEY_RESOURCE)
                val expectedIncarnation = bundle.optionalString(KEY_EXPECTED_INCARNATION)
                val restoreModeText = bundle.stringValue(KEY_RESTORE_MODE) ?: return invalid()
                val restoreMode = NavigationRestoreMode.fromWire(restoreModeText)
                    ?: return NavigationDecodeResult.Refused(NavigationDecodeRefusal.InvalidTarget)
                if ((restoreMode == NavigationRestoreMode.RECOVERY || kind in INCARNATION_BOUND_TARGETS) && expectedIncarnation == null) {
                    return NavigationDecodeResult.Refused(NavigationDecodeRefusal.MissingRecoveryIncarnation)
                }
                val target = runCatching { NavigationTarget(kind, Scope(host, session, viewAll), subject, workspace, tab, resource) }
                    .getOrNull() ?: return NavigationDecodeResult.Refused(NavigationDecodeRefusal.InvalidTarget)
                if (expectedIncarnation != null && !validIncarnation(expectedIncarnation)) return invalid()
                val dashboardReturn = decodeDashboardReturn(bundle)
                    ?: if (bundle.containsKey(KEY_RETURN_SELECTION) || bundle.containsKey(KEY_RETURN_POSITION)) return invalid() else null
                NavigationDecodeResult.Valid(ServerNavigationEnvelope(serverId, target, expectedIncarnation, restoreMode, dashboardReturn))
            } catch (_: RuntimeException) {
                NavigationDecodeResult.Refused(NavigationDecodeRefusal.InvalidEnvelope)
            }
        }

        private fun decodeDashboardReturn(bundle: Bundle): DashboardReturn? {
            if (!bundle.containsKey(KEY_RETURN_SELECTION) && !bundle.containsKey(KEY_RETURN_POSITION)) return null
            val selectionText = bundle.stringValue(KEY_RETURN_SELECTION) ?: return null
            val position = bundle.intValue(KEY_RETURN_POSITION)?.takeIf { it >= 0 } ?: return null
            val selection = if (selectionText == RETURN_ALL) DashboardSelection.AllServers else {
                val server = runCatching { ServerId.parse(selectionText) }.getOrNull() ?: return null
                DashboardSelection.OneServer(server)
            }
            return DashboardReturn(selection, position)
        }

        private fun invalid() = NavigationDecodeResult.Refused(NavigationDecodeRefusal.InvalidEnvelope)

        private fun validIncarnation(value: String): Boolean =
            value.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
    }
}

internal enum class NavigationTargetKind(val wireValue: String) {
    SERVER_HOME("server-home"), PANE("pane"), PANE_PROCESSES("pane-processes"), WORKSPACE("workspace"), TAB("tab"),
    HISTORY("history"), FILES("files"), CHANGES("changes"), LAYOUT("layout"),
    AGENT("agent"), WAIT("wait"), PLUGINS("plugins"), PLUGIN("plugin"), PLUGIN_CONFIG("plugin-config"),
    MACHINES("machines"), MACHINE("machine"),
    WORKSPACE_METADATA("workspace-metadata"),
    CREW("crew"), CATALOG("catalog"), INTEGRATIONS("integrations"), SERVER_SETTINGS("server-settings"), UPDATES("updates"),
    NOTIFICATION_ENROLLMENT("notification-enrollment"), NEW_LAUNCH("new-launch"), ORGANIZE("organize"), WORKTREE("worktree"),
    PROXY_CALLBACK("proxy-callback"), PUSH_TAP("push-tap");

    companion object { fun fromWire(value: String) = entries.firstOrNull { it.wireValue == value } }
}

internal enum class NavigationRestoreMode(val wireValue: String) {
    ADDRESS_ONLY("address-only"), RECOVERY("recovery");

    companion object { fun fromWire(value: String) = entries.firstOrNull { it.wireValue == value } }
}

/** Scope and local target IDs only. resourceId is a bounded route-specific ID/path, never a URL. */
internal data class NavigationTarget(
    val kind: NavigationTargetKind,
    val scope: Scope = Scope(),
    val subjectId: String? = null,
    val workspaceId: String? = null,
    val tabId: String? = null,
    val resourceId: String? = null,
) {
    init {
        require(listOf(subjectId, workspaceId, tabId).all(::validIdentifier))
        require(resourceId == null || validText(resourceId, 4096) && "://" !in resourceId) {
            "Navigation resource must be a local ID or path, not a URL"
        }
        require(kind !in REQUIRED_SUBJECT_TARGETS || subjectId != null)
        require(kind !in REQUIRED_WORKSPACE_TARGETS || workspaceId != null)
        require(kind != NavigationTargetKind.TAB || tabId != null)
        require(kind !in REQUIRED_RESOURCE_TARGETS || resourceId != null)
        require(kind !in PANE_OR_WORKSPACE_TARGETS || (subjectId != null) xor (workspaceId != null))
        require(kind !in PANE_TARGETS || subjectId != null)
    }

    companion object {
        private val REQUIRED_SUBJECT_TARGETS = setOf(
            NavigationTargetKind.PANE,
            NavigationTargetKind.PANE_PROCESSES,
            NavigationTargetKind.HISTORY,
            NavigationTargetKind.AGENT,
            NavigationTargetKind.LAYOUT,
            NavigationTargetKind.PUSH_TAP,
        )
        private val REQUIRED_WORKSPACE_TARGETS = setOf(
            NavigationTargetKind.WORKSPACE,
            NavigationTargetKind.TAB,
            NavigationTargetKind.WORKSPACE_METADATA,
        )
        private val REQUIRED_RESOURCE_TARGETS = setOf(
            NavigationTargetKind.PLUGIN,
            NavigationTargetKind.PLUGIN_CONFIG,
            NavigationTargetKind.MACHINE,
            NavigationTargetKind.WORKTREE,
        )
        private val PANE_OR_WORKSPACE_TARGETS = setOf(NavigationTargetKind.FILES, NavigationTargetKind.CHANGES)
        private val PANE_TARGETS = setOf(
            NavigationTargetKind.PANE,
            NavigationTargetKind.PANE_PROCESSES,
            NavigationTargetKind.HISTORY,
            NavigationTargetKind.AGENT,
            NavigationTargetKind.WAIT,
            NavigationTargetKind.LAYOUT,
            NavigationTargetKind.PUSH_TAP,
        )

        private fun validIdentifier(value: String?): Boolean = value == null || validText(value, 512)
        private fun validText(value: String, max: Int): Boolean =
            value.isNotBlank() && value.length <= max && value.none(Char::isISOControl)
    }
}

/** Position belongs to the structural dashboard we return to, not to any restored actor. */
internal data class DashboardReturn(val selection: DashboardSelection, val position: Int) {
    init { require(position >= 0) }
}

internal data class ResolvedServerDestination(
    val serverId: ServerId,
    val target: NavigationTarget,
    val dashboardReturn: DashboardReturn?,
    val currentCredentialIncarnation: String?,
    val restoreMode: NavigationRestoreMode,
    /** This only says an incarnation was compared; callers still require a fresh actor for any I/O. */
    val expectedIncarnationMatched: Boolean,
) {
    val grantsAuthority: Boolean get() = false
}

internal sealed interface DestinationResolution {
    data class Resolved(val destination: ResolvedServerDestination) : DestinationResolution
    data class Refused(val reason: DestinationRefusal) : DestinationResolution
}

internal enum class DestinationRefusal {
    UnknownOrRemovedServer,
    CredentialReplaced,
    CredentialUnavailable,
    RecordIdentityMismatch,
}

internal sealed interface NavigationDecodeResult {
    data class Valid(val envelope: ServerNavigationEnvelope) : NavigationDecodeResult
    data class Refused(val reason: NavigationDecodeRefusal) : NavigationDecodeResult
}

internal enum class NavigationDecodeRefusal { MissingEnvelope, InvalidEnvelope, UnsupportedVersion, InvalidServerId, InvalidTarget, MissingRecoveryIncarnation }

private fun Bundle.intValue(key: String): Int? = if (!containsKey(key)) null else get(key) as? Int
private fun Bundle.booleanValue(key: String): Boolean? = if (!containsKey(key)) null else get(key) as? Boolean
private fun Bundle.stringValue(key: String): String? = get(key) as? String
private fun Bundle.hasValidOptionalString(key: String): Boolean = !containsKey(key) || get(key) == null || get(key) is String
private fun Bundle.optionalString(key: String): String? = get(key) as? String
