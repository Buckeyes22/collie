package com.lateapex.collie.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverviewContractsTest {
    @Test
    fun neverObservedIsUnknownWhileAcceptedEmptySnapshotIsCurrentZero() {
        val never = contribution("host-a", "primary", OverviewReachability.REACHABLE, evidence = null)
        val acceptedEmpty = contribution(
            "host-a",
            "primary",
            OverviewReachability.REACHABLE,
            evidence = OverviewSnapshotEvidence(acceptedAtElapsedMillis = 20_000, capturedAtWallMillis = 9_000_000),
            paneCounts = OverviewPaneCounts(),
        )

        assertEquals(OverviewFreshness.UNKNOWN, never.freshness(21_000, 15_000))
        assertEquals(OverviewFreshness.CURRENT, acceptedEmpty.freshness(21_000, 15_000))
        assertEquals(null, never.paneCounts)
        assertEquals(OverviewPaneCounts(), acceptedEmpty.paneCounts)
    }

    @Test
    fun pausedIsNotOfflineAndOfflineObservationCannotBecomeCurrent() {
        val paused = ServerOverviewState(
            ServerId.random(), "Paused server", OverviewConnectionStatus.PAUSED, emptyList(),
            coverage(OverviewCoverageBoundary.AMBIENT_SNAPSHOT, knownScopes = emptySet()),
        )
        val offlineObservation = contribution(
            "host-a", "primary", OverviewReachability.UNREACHABLE,
            OverviewSnapshotEvidence(acceptedAtElapsedMillis = 50_000, capturedAtWallMillis = 5_000_000),
            paneCounts = OverviewPaneCounts(attention = 2),
        )

        assertEquals(OverviewConnectionStatus.PAUSED, paused.connectionStatus)
        assertEquals(OverviewFreshness.UNKNOWN, paused.freshness(50_000, 15_000))
        assertEquals(OverviewFreshness.STALE, offlineObservation.freshness(50_000, 15_000))
    }

    @Test
    fun disconnectedAmbientDoesNotHideFreshPositiveSecondaryContributor() {
        val state = ServerOverviewState(
            serverId = ServerId.random(),
            displayName = "Crew lead",
            connectionStatus = OverviewConnectionStatus.REACHABLE,
            contributors = listOf(
                contribution(
                    "host-a", "ambient", OverviewReachability.UNREACHABLE,
                    OverviewSnapshotEvidence(10_000, 100_000), paneCounts = OverviewPaneCounts(9, 4),
                ),
                contribution(
                    "host-b", "worker", OverviewReachability.REACHABLE,
                    OverviewSnapshotEvidence(19_000, 100_000), paneCounts = OverviewPaneCounts(2, 3),
                ),
            ),
            coverage = coverage(
                OverviewCoverageBoundary.REPORTED_HOST_SESSIONS,
                wideningSupport = OverviewWideningSupport.SUPPORTED,
                knownScopes = setOf(OverviewScopeKey("host-a", "ambient"), OverviewScopeKey("host-b", "worker")),
                observedScopes = setOf(OverviewScopeKey("host-a", "ambient"), OverviewScopeKey("host-b", "worker")),
                ambientMetadataScope = OverviewScopeKey("host-a", "ambient"),
            ),
        )

        assertEquals(OverviewFreshness.PARTIAL, state.freshness(20_000, 15_000))
        assertEquals(listOf(OverviewScopeKey("host-b", "worker")),
            state.currentContributors(20_000, 15_000).map { it.scope })
        assertEquals(OverviewPaneCounts(attention = 2, working = 3), state.currentPaneCounts(20_000, 15_000))
    }

    @Test
    fun unknownReachabilityAndStaleEvidenceAreExcludedFromCurrentCounts() {
        val state = ServerOverviewState(
            ServerId.random(), "Server", OverviewConnectionStatus.REACHABLE,
            listOf(
                contribution("h", "known", OverviewReachability.UNKNOWN, OverviewSnapshotEvidence(19_000, 100_000), OverviewPaneCounts(3)),
                contribution("h", "old", OverviewReachability.REACHABLE, OverviewSnapshotEvidence(1_000, 80_000), OverviewPaneCounts(4)),
            ),
            coverage(
                OverviewCoverageBoundary.REPORTED_HOST_SESSIONS,
                wideningSupport = OverviewWideningSupport.UNKNOWN,
                knownScopes = null,
                observedScopes = setOf(OverviewScopeKey("h", "known"), OverviewScopeKey("h", "old")),
            ),
        )

        assertEquals(OverviewFreshness.UNKNOWN, state.contributors[0].freshness(20_000, 15_000))
        assertEquals(OverviewFreshness.STALE, state.contributors[1].freshness(20_000, 15_000))
        assertEquals(null, state.currentPaneCounts(20_000, 15_000))
        assertEquals(OverviewCoverageStatus.UNKNOWN, state.coverage.status)
    }

    @Test
    fun restoredWallClockEvidenceRemainsSavedAndNeverCurrentAfterRestart() {
        val restored = OverviewSnapshotEvidence(
            acceptedAtElapsedMillis = null,
            capturedAtWallMillis = 9_999_999_999,
            restoredFromDisk = true,
        )

        assertEquals(
            OverviewFreshness.SAVED,
            overviewFreshness(restored, OverviewReachability.REACHABLE, nowElapsedMillis = 30_000, freshnessWindowMillis = 60_000),
        )
        assertEquals(
            OverviewFreshness.SAVED,
            overviewFreshness(restored, OverviewReachability.UNREACHABLE, nowElapsedMillis = 30_000, freshnessWindowMillis = 60_000),
        )
    }

    @Test
    fun keyIdentityIncludesServerHostSessionAndTarget() {
        val serverA = ServerId.random()
        val serverB = ServerId.random()
        val aPane = OverviewPaneKey(serverA, OverviewScopeKey("host-a", "same"), "pane-1")
        val otherSession = OverviewPaneKey(serverA, OverviewScopeKey("host-a", "other"), "pane-1")
        val otherHost = OverviewPaneKey(serverA, OverviewScopeKey("host-b", "same"), "pane-1")
        val otherServer = OverviewPaneKey(serverB, OverviewScopeKey("host-a", "same"), "pane-1")
        val workspaceA = OverviewWorkspaceKey(serverA, OverviewScopeKey("host-a", "same"), "workspace-1")
        val workspaceOtherSession = OverviewWorkspaceKey(serverA, OverviewScopeKey("host-a", "other"), "workspace-1")

        assertEquals(aPane.canonicalKey, aPane.copy().canonicalKey)
        assertNotEquals(aPane.canonicalKey, otherSession.canonicalKey)
        assertNotEquals(aPane.canonicalKey, otherHost.canonicalKey)
        assertNotEquals(aPane.canonicalKey, otherServer.canonicalKey)
        assertNotEquals(workspaceA.canonicalKey, workspaceOtherSession.canonicalKey)
        assertNotEquals(aPane.canonicalKey, workspaceA.canonicalKey)
    }

    @Test
    fun widenedPaneCannotBorrowAmbientWorkspaceOrTabMetadataByCollidingIds() {
        val server = ServerId.random()
        val ambient = OverviewScopeKey.resolved("host-a", "primary")
        val widened = OverviewScopeKey.resolved("host-a", "secondary")
        val metadata = OverviewAmbientMetadataIdentity(
            serverId = server,
            scope = ambient,
            workspaceIds = setOf("workspace-7"),
            tabIdsByWorkspace = mapOf("workspace-7" to setOf("tab-2")),
        )
        val ambientPane = OverviewPaneIdentity(
            OverviewPaneKey(server, ambient, "pane-a"), "workspace-7", "tab-2",
        )
        val secondaryPaneSameIds = OverviewPaneIdentity(
            OverviewPaneKey(server, widened, "pane-b"), "workspace-7", "tab-2",
        )

        assertTrue(ambientPane.canReuseAmbientMetadata(metadata))
        assertFalse(secondaryPaneSameIds.canReuseAmbientMetadata(metadata))
        assertNotEquals(ambientPane.key.canonicalKey, secondaryPaneSameIds.key.canonicalKey)
        assertEquals(ambientPane.key.scope.host, secondaryPaneSameIds.key.scope.host)
        assertNotEquals(ambientPane.key.scope.session, secondaryPaneSameIds.key.scope.session)
        val coverage = coverage(
            OverviewCoverageBoundary.REPORTED_HOST_SESSIONS,
            wideningSupport = OverviewWideningSupport.SUPPORTED,
            knownScopes = setOf(ambient, widened),
            observedScopes = setOf(ambient, widened),
            ambientMetadataScope = ambient,
        )
        assertTrue(coverage.canReuseAmbientMetadata(ambientPane, metadata))
        assertFalse(coverage.canReuseAmbientMetadata(secondaryPaneSameIds, metadata))

        val otherServerMetadata = metadata.copy(serverId = ServerId.random())
        assertFalse(coverage.canReuseAmbientMetadata(ambientPane, otherServerMetadata))
    }

    @Test
    fun unknownUntaggedScopeCannotJoinButExplicitNormalizedPrimaryCan() {
        val server = ServerId.random()
        val unknownScope = OverviewScopeKey(null, null)
        val unknownPane = OverviewPaneIdentity(
            OverviewPaneKey(server, unknownScope, "pane-1"), "workspace-1", "tab-1",
        )
        val unknownMetadata = OverviewAmbientMetadataIdentity(
            serverId = server,
            scope = unknownScope,
            workspaceIds = setOf("workspace-1"),
            tabIdsByWorkspace = mapOf("workspace-1" to setOf("tab-1")),
        )
        val unknownCoverage = coverage(
            OverviewCoverageBoundary.AMBIENT_SNAPSHOT,
            knownScopes = null,
            ambientMetadataScope = unknownScope,
        )

        assertFalse(unknownPane.canReuseAmbientMetadata(unknownMetadata))
        assertFalse(unknownCoverage.canReuseAmbientMetadata(unknownPane, unknownMetadata))

        val normalizedPrimary = OverviewScopeKey.resolved(host = null, session = null)
        val normalizedPane = unknownPane.copy(key = unknownPane.key.copy(scope = normalizedPrimary))
        val normalizedMetadata = unknownMetadata.copy(scope = normalizedPrimary)
        val normalizedCoverage = unknownCoverage.copy(
            knownScopes = setOf(normalizedPrimary),
            observedScopes = setOf(normalizedPrimary),
            ambientMetadataScope = normalizedPrimary,
        )

        assertTrue(normalizedCoverage.canReuseAmbientMetadata(normalizedPane, normalizedMetadata))
        assertNotEquals(unknownPane.key.canonicalKey, normalizedPane.key.canonicalKey)
    }

    @Test
    fun sessionsAllCoverageIsBoundToReportedHostAndDoesNotClaimCrewWideCoverage() {
        val state = ServerOverviewState(
            ServerId.random(), "Crew entry", OverviewConnectionStatus.REACHABLE,
            listOf(contribution("lead-host", "primary", OverviewReachability.REACHABLE, OverviewSnapshotEvidence(10, 10))),
            coverage(
                OverviewCoverageBoundary.REPORTED_HOST_SESSIONS,
                wideningSupport = OverviewWideningSupport.SUPPORTED,
                knownScopes = setOf(OverviewScopeKey("lead-host", "primary")),
                observedScopes = setOf(OverviewScopeKey("lead-host", "primary")),
            ),
        )

        assertEquals("lead-host", state.contributors.single().scope.host)
        assertEquals(OverviewCoverageBoundary.REPORTED_HOST_SESSIONS, state.coverage.boundary)
        assertEquals(OverviewCoverageStatus.COMPLETE_FOR_BOUNDARY, state.coverage.status)
    }

    @Test
    fun knownLimitedRosterReportsUnobservedScopeWithoutClaimingCompleteness() {
        val ambient = OverviewScopeKey("host-a", "primary")
        val secondary = OverviewScopeKey("host-a", "secondary")
        val state = ServerOverviewState(
            ServerId.random(), "Older server", OverviewConnectionStatus.REACHABLE,
            listOf(contribution(
                "host-a", "primary", OverviewReachability.REACHABLE,
                OverviewSnapshotEvidence(10_000, 50_000), OverviewPaneCounts(),
            )),
            coverage(
                OverviewCoverageBoundary.AMBIENT_SNAPSHOT,
                wideningSupport = OverviewWideningSupport.LIMITED,
                knownScopes = setOf(ambient, secondary),
                observedScopes = setOf(ambient),
                ambientMetadataScope = ambient,
            ),
        )

        assertEquals(setOf(secondary), state.coverage.unobservedKnownScopes)
        assertEquals(OverviewCoverageStatus.LIMITED, state.coverage.status)
        assertEquals(OverviewPaneCounts(), state.currentPaneCounts(10_500, 15_000))
    }

    @Test
    fun aCurrentScopeWithUnknownPaneTotalDoesNotBecomeAnAcceptedZero() {
        val state = ServerOverviewState(
            ServerId.random(), "Server", OverviewConnectionStatus.REACHABLE,
            listOf(
                contribution("host-a", "primary", OverviewReachability.REACHABLE,
                    OverviewSnapshotEvidence(10_000, 50_000), paneCounts = OverviewPaneCounts(2, 1)),
                contribution("host-a", "secondary", OverviewReachability.REACHABLE,
                    OverviewSnapshotEvidence(10_000, 50_000)),
            ),
            coverage(
                OverviewCoverageBoundary.REPORTED_HOST_SESSIONS,
                wideningSupport = OverviewWideningSupport.SUPPORTED,
                knownScopes = setOf(OverviewScopeKey("host-a", "primary"), OverviewScopeKey("host-a", "secondary")),
                observedScopes = setOf(OverviewScopeKey("host-a", "primary"), OverviewScopeKey("host-a", "secondary")),
            ),
        )

        assertEquals(OverviewFreshness.CURRENT, state.freshness(10_500, 15_000))
        assertEquals(null, state.currentPaneCounts(10_500, 15_000))
    }

    @Test
    fun freshnessWindowClampsAndDoublesWithoutOverflow() {
        assertEquals(15_000L, OverviewSchedulePolicy(1, 1).freshnessWindowMillis)
        assertEquals(30_000L, OverviewSchedulePolicy(15_000, 15_000).freshnessWindowMillis)
        assertEquals(60_000L, OverviewSchedulePolicy(30_000, 30_000).freshnessWindowMillis)
        assertEquals(Long.MAX_VALUE, OverviewSchedulePolicy(Long.MAX_VALUE, Long.MAX_VALUE).healthyIntervalMillis)
        assertEquals(60_000L, OverviewSchedulePolicy(Long.MAX_VALUE, Long.MAX_VALUE).freshnessWindowMillis)
    }

    @Test
    fun scheduleKeepsOfflineMonitoredServersRetryableAndPausedServersQuiet() {
        val a = ServerId.random()
        val b = ServerId.random()
        val policy = OverviewSchedulePolicy(15_000, 60_000)
        val selected = policy.decide(OverviewScheduleInput(
            serverId = a, selectedServerId = a, appForeground = true,
            demand = OverviewVisibleDemand.ONE_SERVER_DASHBOARD, monitoringEnabled = true, paired = true,
        ))
        val other = policy.decide(OverviewScheduleInput(
            serverId = b, selectedServerId = a, appForeground = true,
            demand = OverviewVisibleDemand.ONE_SERVER_DASHBOARD, monitoringEnabled = true, paired = true,
        ))
        val paused = policy.decide(OverviewScheduleInput(
            serverId = b, selectedServerId = a, appForeground = true,
            demand = OverviewVisibleDemand.OTHER_SERVER_SCREEN, monitoringEnabled = false, paired = true,
        ))
        val offlineRetry = policy.decide(OverviewScheduleInput(
            serverId = b, selectedServerId = null, appForeground = true,
            demand = OverviewVisibleDemand.ALL_SERVERS_DASHBOARD, monitoringEnabled = true, paired = true,
        ))

        assertEquals(15_000L, selected.intervalMillis)
        assertEquals(60_000L, other.intervalMillis)
        assertFalse(paused.enabled)
        assertEquals(null, paused.intervalMillis)
        assertTrue(offlineRetry.enabled)
    }

    private fun contribution(
        host: String?,
        session: String?,
        reachability: OverviewReachability,
        evidence: OverviewSnapshotEvidence?,
        paneCounts: OverviewPaneCounts? = null,
    ) = OverviewScopeContribution(
        OverviewScopeKey(host, session), reachability, evidence, paneCounts,
    )

    private fun coverage(
        boundary: OverviewCoverageBoundary,
        wideningSupport: OverviewWideningSupport = OverviewWideningSupport.LIMITED,
        knownScopes: Set<OverviewScopeKey>? = emptySet(),
        observedScopes: Set<OverviewScopeKey> = emptySet(),
        ambientMetadataScope: OverviewScopeKey? = null,
    ) = OverviewCoverage(boundary, wideningSupport, knownScopes, observedScopes, ambientMetadataScope)
}
