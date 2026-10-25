package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ServerNavigationEnvelopeTest {
    private fun record(
        id: ServerId,
        incarnation: String? = INCARNATION,
        active: Boolean = true,
    ): ServerRegistryRecord {
        val saved = SavedServer(
            id,
            "Fixture server",
            Connection(
                CollieOrigin("https://fixture.example/"),
                "phone",
                if (active) "fixture-token" else null,
            ),
        )
        return ServerRegistryRecord(
            saved,
            metadataRevision = 3,
            credentialRevision = 7,
            credentialIncarnationId = incarnation,
            activeConnection = if (active) saved.connection else null,
        )
    }

    private fun envelope(
        id: ServerId = ServerId.random(),
        expectedIncarnation: String? = null,
        restoreMode: NavigationRestoreMode = NavigationRestoreMode.ADDRESS_ONLY,
        dashboardReturn: DashboardReturn? = null,
    ) = ServerNavigationEnvelope(
        serverId = id,
        target = NavigationTarget(
            NavigationTargetKind.TAB,
            Scope(host = "peer", session = "work"),
            workspaceId = "workspace:1",
            tabId = "tab:1",
        ),
        expectedCredentialIncarnation = expectedIncarnation,
        restoreMode = restoreMode,
        dashboardReturn = dashboardReturn,
    )

    @Test fun intentRoundTripKeepsExplicitOwnerTargetAndDashboardReturnWithoutAuthority() {
        val server = ServerId.random()
        val back = DashboardReturn(DashboardSelection.AllServers, position = 23)
        val original = envelope(server, INCARNATION, NavigationRestoreMode.RECOVERY, back)
        val intent = original.putOn(Intent())

        val decoded = ServerNavigationEnvelope.fromIntent(intent) as NavigationDecodeResult.Valid
        assertEquals(original, decoded.envelope)
        val resolved = decoded.envelope.resolve { requested -> record(requested) } as DestinationResolution.Resolved
        assertEquals(server, resolved.destination.serverId)
        assertEquals(NavigationTargetKind.TAB, resolved.destination.target.kind)
        assertEquals("peer", resolved.destination.target.scope.host)
        assertEquals("workspace:1", resolved.destination.target.workspaceId)
        assertEquals("tab:1", resolved.destination.target.tabId)
        assertEquals(back, resolved.destination.dashboardReturn)
        assertTrue(resolved.destination.expectedIncarnationMatched)
        assertFalse(resolved.destination.grantsAuthority)
    }

    @Test fun nullableScopeAndAbsentTargetFieldsRoundTripAsAddressOnly() {
        val original = ServerNavigationEnvelope(
            ServerId.random(),
            NavigationTarget(NavigationTargetKind.SERVER_HOME),
        )

        val decoded = ServerNavigationEnvelope.fromBundle(original.toBundle()) as NavigationDecodeResult.Valid
        assertEquals(original, decoded.envelope)
        assertNull(decoded.envelope.target.scope.host)
        assertNull(decoded.envelope.target.scope.session)
        assertNull(decoded.envelope.target.subjectId)
        assertNull(decoded.envelope.target.resourceId)
    }

    @Test fun absentLegacyIncarnationResolvesOnlyAnAddressAndCannotRestoreRecovery() {
        val server = ServerId.random()
        val decoded = ServerNavigationEnvelope.fromBundle(envelope(server).toBundle()) as NavigationDecodeResult.Valid
        val resolved = decoded.envelope.resolve { requested -> record(requested, incarnation = null) } as DestinationResolution.Resolved

        assertNull(resolved.destination.currentCredentialIncarnation)
        assertFalse(resolved.destination.expectedIncarnationMatched)
        assertFalse(resolved.destination.grantsAuthority)
        val recovery = runCatching { envelope(server, expectedIncarnation = null, restoreMode = NavigationRestoreMode.RECOVERY) }
        assertTrue(recovery.isFailure)
    }

    @Test fun clearedCredentialRowIsNotRoutableEvenForAddressOnlyNavigation() {
        val server = ServerId.random()
        val result = envelope(server).resolve { requested -> record(requested, incarnation = null, active = false) }

        assertEquals(DestinationRefusal.CredentialUnavailable, (result as DestinationResolution.Refused).reason)
    }

    @Test fun missingInvalidUnknownRemovedAndReplacedDestinationsAreRefusedWithoutFallback() {
        var lookups = 0
        assertEquals(
            NavigationDecodeRefusal.MissingEnvelope,
            (ServerNavigationEnvelope.fromIntent(Intent()) as NavigationDecodeResult.Refused).reason,
        )
        val wrongId = envelope().toBundle().apply { putString("server_id", "not-a-server-id") }
        assertEquals(
            NavigationDecodeRefusal.InvalidServerId,
            (ServerNavigationEnvelope.fromBundle(wrongId) as NavigationDecodeResult.Refused).reason,
        )

        val requested = envelope()
        val absent = requested.resolve { lookups++; null }
        assertEquals(DestinationRefusal.UnknownOrRemovedServer, (absent as DestinationResolution.Refused).reason)
        assertEquals(1, lookups)

        val wrongOwner = requested.resolve { record(ServerId.random()) }
        assertEquals(DestinationRefusal.RecordIdentityMismatch, (wrongOwner as DestinationResolution.Refused).reason)

        val replacedByNewIncarnation = envelope(requested.serverId, expectedIncarnation = INCARNATION)
            .resolve { record(it, incarnation = OTHER_INCARNATION) }
        assertEquals(DestinationRefusal.CredentialReplaced, (replacedByNewIncarnation as DestinationResolution.Refused).reason)

        val replacedByLegacyMissing = envelope(requested.serverId, expectedIncarnation = INCARNATION)
            .resolve { record(it, incarnation = null) }
        assertEquals(DestinationRefusal.CredentialReplaced, (replacedByLegacyMissing as DestinationResolution.Refused).reason)
    }

    @Test fun removedDashboardReturnFallsBackToAllServersAtSafePosition() {
        val target = ServerId.random()
        val removedSelection = ServerId.random()
        val routed = envelope(target, dashboardReturn = DashboardReturn(DashboardSelection.OneServer(removedSelection), 90))
        val resolved = routed.resolve { requested -> if (requested == target) record(target) else null }
            as DestinationResolution.Resolved

        assertEquals(DashboardSelection.AllServers, resolved.destination.dashboardReturn?.selection)
        assertEquals(0, resolved.destination.dashboardReturn?.position)
    }

    @Test fun callbackAndPushTargetsRequireAnExactIncarnationWitness() {
        for (kind in listOf(NavigationTargetKind.PROXY_CALLBACK, NavigationTargetKind.PUSH_TAP)) {
            val target = NavigationTarget(
                kind,
                subjectId = if (kind == NavigationTargetKind.PUSH_TAP) "pane-1" else null,
            )
            assertTrue(runCatching {
                ServerNavigationEnvelope(ServerId.random(), target)
            }.isFailure)
            val recovery = ServerNavigationEnvelope(
                ServerId.random(), target, INCARNATION, NavigationRestoreMode.RECOVERY,
            )
            assertTrue(ServerNavigationEnvelope.fromBundle(recovery.toBundle()) is NavigationDecodeResult.Valid)
        }
    }

    @Test fun requiredTargetIdentifiersAndWrongOptionalTypesFailClosed() {
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.PANE) }.isFailure)
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.TAB, workspaceId = "workspace-1") }.isFailure)
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.FILES) }.isFailure)
        assertTrue(runCatching {
            NavigationTarget(NavigationTargetKind.CHANGES, subjectId = "pane-1", workspaceId = "workspace-1")
        }.isFailure)
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.ORGANIZE) }.isSuccess)
        assertTrue(runCatching {
            NavigationTarget(NavigationTargetKind.WORKSPACE_METADATA, workspaceId = "workspace-1")
        }.isSuccess)

        val missingPaneSubject = envelope().toBundle().apply {
            putString("kind", NavigationTargetKind.PANE.wireValue)
            putString("workspace", null)
            putString("tab", null)
        }
        assertEquals(
            NavigationDecodeRefusal.InvalidTarget,
            (ServerNavigationEnvelope.fromBundle(missingPaneSubject) as NavigationDecodeResult.Refused).reason,
        )
        val wrongOptionalType = ServerNavigationEnvelope(
            ServerId.random(), NavigationTarget(NavigationTargetKind.SERVER_HOME),
        ).toBundle().apply { putInt("subject", 9) }
        assertEquals(
            NavigationDecodeRefusal.InvalidEnvelope,
            (ServerNavigationEnvelope.fromBundle(wrongOptionalType) as NavigationDecodeResult.Refused).reason,
        )
    }

    @Test fun inventoryScreensAndFreshWaitRoundTripWithoutInventedDetailIds() {
        val targets = listOf(
            NavigationTarget(NavigationTargetKind.PLUGINS, Scope(host = "host-a")),
            NavigationTarget(NavigationTargetKind.MACHINES),
            NavigationTarget(NavigationTargetKind.WAIT, Scope(host = "host-a", session = "work"), subjectId = "pane-1"),
        )
        targets.forEach { target ->
            val original = ServerNavigationEnvelope(ServerId.random(), target)
            val decoded = ServerNavigationEnvelope.fromBundle(original.toBundle()) as NavigationDecodeResult.Valid
            assertEquals("inventory and fresh wait retain the exact supplied address", original, decoded.envelope)
        }
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.PLUGIN) }.isFailure)
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.PLUGIN, resourceId = "plugin-1") }.isSuccess)
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.MACHINE) }.isFailure)
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.MACHINE, resourceId = "machine-1") }.isSuccess)
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.WAIT) }.isFailure)
        assertTrue(runCatching { NavigationTarget(NavigationTargetKind.WAIT, subjectId = "pane-1") }.isSuccess)
        val existingWait = NavigationTarget(NavigationTargetKind.WAIT, subjectId = "pane-1", resourceId = "wait-1")
        assertTrue(runCatching { ServerNavigationEnvelope(ServerId.random(), existingWait) }.isFailure)
        assertTrue(runCatching {
            ServerNavigationEnvelope(ServerId.random(), existingWait, INCARNATION, NavigationRestoreMode.RECOVERY)
        }.isSuccess)
    }

    @Test fun envelopeBundleContainsOnlyLocalAddressWitnessAndReturnFields() {
        val bundle = envelope(expectedIncarnation = INCARNATION).toBundle()
        assertEquals(
            setOf("version", "server_id", "kind", "host", "session", "view_all", "subject", "workspace", "tab", "resource", "expected_incarnation", "restore_mode"),
            bundle.keySet(),
        )
        val values = bundle.keySet().mapNotNull(bundle::get).joinToString("|")
        for (forbidden in listOf("fixture-token", "https://fixture.example", "Fixture server", "lane")) {
            assertFalse(values.contains(forbidden))
        }
    }

    @Test fun malformedExtrasAndUnsupportedVersionsFailClosed() {
        val wrongType = envelope().toBundle().apply { putBoolean("view_all", true); putString("view_all", "yes") }
        assertTrue(ServerNavigationEnvelope.fromBundle(wrongType) is NavigationDecodeResult.Refused)
        val version = envelope().toBundle().apply { putInt("version", 99) }
        assertEquals(
            NavigationDecodeRefusal.UnsupportedVersion,
            (ServerNavigationEnvelope.fromBundle(version) as NavigationDecodeResult.Refused).reason,
        )
        val missingRecoveryWitness = envelope().toBundle().apply { putString("restore_mode", "recovery") }
        assertEquals(
            NavigationDecodeRefusal.MissingRecoveryIncarnation,
            (ServerNavigationEnvelope.fromBundle(missingRecoveryWitness) as NavigationDecodeResult.Refused).reason,
        )
    }

    companion object {
        private const val INCARNATION = "12345678-1234-1234-1234-123456789abc"
        private const val OTHER_INCARNATION = "87654321-4321-4321-4321-cba987654321"
    }
}
