package com.lateapex.collie.domain

/** Per-owner connection health. It is independent from snapshot freshness. */
enum class OverviewConnectionStatus { UNKNOWN, REACHABLE, UNREACHABLE, PAUSED }

/** Snapshot age/authority for presentation; restored copies are never promoted to CURRENT. */
enum class OverviewFreshness { UNKNOWN, CURRENT, PARTIAL, STALE, SAVED }

enum class OverviewReachability { REACHABLE, UNREACHABLE, UNKNOWN }

enum class OverviewScopeResolution { RESOLVED, UNKNOWN }

/** Host/session values plus explicit evidence that they identify the original accepted scope. */
data class OverviewScopeKey(
    val host: String?,
    val session: String?,
    /** Unknown is the safe default, including when both normalized address fields are null. */
    val resolution: OverviewScopeResolution = OverviewScopeResolution.UNKNOWN,
) {
    companion object {
        /** Use only after the source snapshot's host/session has been normalized and confirmed. */
        fun resolved(host: String?, session: String?): OverviewScopeKey =
            OverviewScopeKey(host, session, OverviewScopeResolution.RESOLVED)
    }
}

/** Stable local pane owner key; the wire pane ID remains an inner target, not an owner. */
data class OverviewPaneKey(
    val serverId: ServerId,
    val scope: OverviewScopeKey,
    val paneId: String,
) {
    init {
        require(paneId.isNotBlank())
    }

    val address: OwnedPaneAddress
        get() = OwnedPaneAddress(serverId, PaneAddress(Scope(scope.host, scope.session), paneId))

    val canonicalKey: String get() = "${address.canonicalKey}|scope=${scope.resolution.name}"
}

/** Stable local workspace owner key, including the session that owns the workspace ID. */
data class OverviewWorkspaceKey(
    val serverId: ServerId,
    val scope: OverviewScopeKey,
    val workspaceId: String,
) {
    init {
        require(workspaceId.isNotBlank())
    }

    val address: OwnedWorkspaceAddress
        get() = OwnedWorkspaceAddress(serverId, Scope(scope.host, scope.session), workspaceId)

    val canonicalKey: String get() = "${address.canonicalKey}|scope=${scope.resolution.name}"
}

/** Pane-carried workspace/tab IDs are scoped; same strings in another session are different rows. */
data class OverviewPaneIdentity(
    val key: OverviewPaneKey,
    val workspaceId: String,
    val tabId: String,
)

/** Existing workspace/tab wire metadata is ambient-scope-only and has no session discriminator. */
data class OverviewAmbientMetadataIdentity(
    val serverId: ServerId,
    val scope: OverviewScopeKey,
    val workspaceIds: Set<String>,
    val tabIdsByWorkspace: Map<String, Set<String>>,
)

/** A widened pane may reuse workspace/tab metadata only from the exact same known host/session. */
fun OverviewPaneIdentity.canReuseAmbientMetadata(metadata: OverviewAmbientMetadataIdentity): Boolean =
    key.serverId == metadata.serverId &&
        key.scope.resolution == OverviewScopeResolution.RESOLVED &&
        metadata.scope.resolution == OverviewScopeResolution.RESOLVED &&
        key.scope.host == metadata.scope.host &&
        key.scope.session == metadata.scope.session &&
        workspaceId in metadata.workspaceIds &&
        tabId in metadata.tabIdsByWorkspace[workspaceId].orEmpty()

/** Counts are projected once from the accepted pane triage model; session summary totals are excluded. */
data class OverviewPaneCounts(
    val attention: Int = 0,
    val working: Int = 0,
) {
    init {
        require(attention >= 0 && working >= 0)
    }
}

/** A monotonic acceptance time is process-local; wall time exists only for restored last-seen UI. */
data class OverviewSnapshotEvidence(
    val acceptedAtElapsedMillis: Long?,
    val capturedAtWallMillis: Long?,
    val restoredFromDisk: Boolean = false,
) {
    init {
        require(acceptedAtElapsedMillis == null || acceptedAtElapsedMillis >= 0)
        require(capturedAtWallMillis == null || capturedAtWallMillis >= 0)
        if (restoredFromDisk) require(acceptedAtElapsedMillis == null)
    }
}

/** One contributor is one distinct host/session snapshot, never a session-summary-plus-pane pair. */
data class OverviewScopeContribution(
    val scope: OverviewScopeKey,
    val reachability: OverviewReachability,
    val evidence: OverviewSnapshotEvidence?,
    /** Null means no accepted pane-triage total; a known empty snapshot carries (0, 0). */
    val paneCounts: OverviewPaneCounts? = null,
) {
    init {
        require(evidence != null || paneCounts == null)
    }

    fun freshness(nowElapsedMillis: Long, freshnessWindowMillis: Long): OverviewFreshness =
        overviewFreshness(evidence, reachability, nowElapsedMillis, freshnessWindowMillis)
}

/**
 * A server's owner-local state. A disconnected ambient scope cannot overwrite another contributor's
 * positive reachability; capabilities and control authority intentionally do not appear here.
 */
data class ServerOverviewState(
    val serverId: ServerId,
    val displayName: String,
    val connectionStatus: OverviewConnectionStatus,
    val contributors: List<OverviewScopeContribution>,
    val coverage: OverviewCoverage,
) {
    init {
        require(displayName.isNotBlank())
        require(contributors.map { it.scope }.toSet().size == contributors.size)
        require(coverage.observedScopes.all { scope -> contributors.any { it.scope == scope } })
        require(contributors.filter { it.evidence?.acceptedAtElapsedMillis != null }
            .all { it.scope in coverage.observedScopes })
    }

    val coverageBoundary: OverviewCoverageBoundary get() = coverage.boundary

    fun freshness(nowElapsedMillis: Long, freshnessWindowMillis: Long): OverviewFreshness {
        val states = contributors.map { it.freshness(nowElapsedMillis, freshnessWindowMillis) }
        return when {
            states.isEmpty() || states.all { it == OverviewFreshness.UNKNOWN } -> OverviewFreshness.UNKNOWN
            states.all { it == OverviewFreshness.CURRENT } -> OverviewFreshness.CURRENT
            states.any { it == OverviewFreshness.CURRENT } -> OverviewFreshness.PARTIAL
            states.all { it == OverviewFreshness.SAVED } -> OverviewFreshness.SAVED
            states.any { it == OverviewFreshness.STALE } -> OverviewFreshness.STALE
            states.any { it == OverviewFreshness.SAVED } -> OverviewFreshness.PARTIAL
            else -> OverviewFreshness.UNKNOWN
        }
    }

    fun currentContributors(nowElapsedMillis: Long, freshnessWindowMillis: Long): List<OverviewScopeContribution> =
        contributors.filter { it.freshness(nowElapsedMillis, freshnessWindowMillis) == OverviewFreshness.CURRENT }

    /** Count pane-derived triage once per current, positively reachable scope. */
    fun currentPaneCounts(nowElapsedMillis: Long, freshnessWindowMillis: Long): OverviewPaneCounts? {
        val current = currentContributors(nowElapsedMillis, freshnessWindowMillis)
        if (current.isEmpty() || current.any { it.paneCounts == null }) return null
        val accepted = current.mapNotNull(OverviewScopeContribution::paneCounts)
        return accepted.fold(OverviewPaneCounts()) { total, current ->
            OverviewPaneCounts(
                attention = Math.addExact(total.attention, current.attention),
                working = Math.addExact(total.working, current.working),
            )
        }
    }
}

/** `sessions=all` widens one multiplexer host, never all Crew hosts. */
enum class OverviewCoverageBoundary { AMBIENT_SNAPSHOT, REPORTED_HOST_SESSIONS }

enum class OverviewWideningSupport { SUPPORTED, LIMITED, UNKNOWN }

enum class OverviewCoverageStatus { COMPLETE_FOR_BOUNDARY, LIMITED, UNKNOWN }

/** Coverage is relative to one explicit boundary, never an assertion about every Crew host. */
data class OverviewCoverage(
    val boundary: OverviewCoverageBoundary,
    val wideningSupport: OverviewWideningSupport,
    /** Null means the host/session roster is unknown; an empty set means known to contain none. */
    val knownScopes: Set<OverviewScopeKey>?,
    /** Scopes with accepted live observations in this in-process overview state. */
    val observedScopes: Set<OverviewScopeKey>,
    /** The only scope from which workspace/tab metadata may be joined. */
    val ambientMetadataScope: OverviewScopeKey?,
) {
    init {
        require(knownScopes == null || observedScopes.all { it in knownScopes })
    }

    val unobservedKnownScopes: Set<OverviewScopeKey>
        get() = knownScopes.orEmpty() - observedScopes

    val status: OverviewCoverageStatus
        get() = when {
            wideningSupport == OverviewWideningSupport.UNKNOWN || knownScopes == null -> OverviewCoverageStatus.UNKNOWN
            wideningSupport == OverviewWideningSupport.LIMITED || unobservedKnownScopes.isNotEmpty() ->
                OverviewCoverageStatus.LIMITED
            else -> OverviewCoverageStatus.COMPLETE_FOR_BOUNDARY
        }

    fun canReuseAmbientMetadata(
        pane: OverviewPaneIdentity,
        metadata: OverviewAmbientMetadataIdentity,
    ): Boolean = ambientMetadataScope != null &&
        ambientMetadataScope.resolution == OverviewScopeResolution.RESOLVED &&
        metadata.serverId == pane.key.serverId &&
        metadata.scope == ambientMetadataScope &&
        pane.canReuseAmbientMetadata(metadata)
}

/** Visible demand shapes scheduling; there is no WorkManager/background polling implication. */
enum class OverviewVisibleDemand { NONE, ALL_SERVERS_DASHBOARD, ONE_SERVER_DASHBOARD, OTHER_SERVER_SCREEN }

data class OverviewSchedulePolicy(
    val healthyIntervalMillis: Long,
    val reducedIntervalMillis: Long,
    val maxConcurrentReads: Int = 4,
    val startupStaggerUpperBoundMillis: Long = 1_000,
) {
    init {
        require(healthyIntervalMillis > 0)
        require(reducedIntervalMillis >= healthyIntervalMillis)
        require(maxConcurrentReads > 0)
        require(startupStaggerUpperBoundMillis >= 0)
    }

    /** Larger of 15 seconds or two healthy intervals, capped at 60 seconds without overflow. */
    val freshnessWindowMillis: Long
        get() = if (healthyIntervalMillis >= 30_000L) 60_000L
        else (healthyIntervalMillis * 2).coerceIn(MIN_FRESHNESS_MILLIS, MAX_FRESHNESS_MILLIS)

    companion object {
        const val MIN_FRESHNESS_MILLIS = 15_000L
        const val MAX_FRESHNESS_MILLIS = 60_000L
    }
}

data class OverviewScheduleInput(
    val serverId: ServerId,
    val selectedServerId: ServerId?,
    val appForeground: Boolean,
    val demand: OverviewVisibleDemand,
    val monitoringEnabled: Boolean,
    val paired: Boolean,
)

data class OverviewScheduleDecision(val enabled: Boolean, val intervalMillis: Long?)

fun OverviewSchedulePolicy.decide(input: OverviewScheduleInput): OverviewScheduleDecision {
    if (!input.appForeground || input.demand == OverviewVisibleDemand.NONE ||
        !input.monitoringEnabled || !input.paired
    ) return OverviewScheduleDecision(enabled = false, intervalMillis = null)

    val interval = when (input.demand) {
        OverviewVisibleDemand.NONE -> return OverviewScheduleDecision(false, null)
        OverviewVisibleDemand.ALL_SERVERS_DASHBOARD -> healthyIntervalMillis
        OverviewVisibleDemand.ONE_SERVER_DASHBOARD ->
            if (input.serverId == input.selectedServerId) healthyIntervalMillis else reducedIntervalMillis
        OverviewVisibleDemand.OTHER_SERVER_SCREEN -> reducedIntervalMillis
    }
    return OverviewScheduleDecision(enabled = true, intervalMillis = interval)
}

/** Evaluate only accepted, in-process monotonic evidence; wall-clock timestamps never make it current. */
fun overviewFreshness(
    evidence: OverviewSnapshotEvidence?,
    reachability: OverviewReachability,
    nowElapsedMillis: Long,
    freshnessWindowMillis: Long,
): OverviewFreshness {
    require(nowElapsedMillis >= 0)
    require(freshnessWindowMillis > 0)
    if (evidence == null) return OverviewFreshness.UNKNOWN
    if (evidence.restoredFromDisk) return OverviewFreshness.SAVED
    val acceptedAt = evidence.acceptedAtElapsedMillis ?: return OverviewFreshness.UNKNOWN
    if (reachability == OverviewReachability.UNKNOWN) return OverviewFreshness.UNKNOWN
    if (reachability == OverviewReachability.UNREACHABLE) return OverviewFreshness.STALE
    if (nowElapsedMillis < acceptedAt) return OverviewFreshness.STALE
    // Both values are nonnegative and now >= accepted, so subtraction cannot overflow.
    val age = nowElapsedMillis - acceptedAt
    return if (age <= freshnessWindowMillis) OverviewFreshness.CURRENT else OverviewFreshness.STALE
}
