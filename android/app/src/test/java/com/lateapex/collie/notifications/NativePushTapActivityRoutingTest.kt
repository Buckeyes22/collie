package com.lateapex.collie.notifications

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.ui.ActivityServerDestination
import com.lateapex.collie.ui.PaneActivity
import com.lateapex.collie.ui.installControlReceiptFixtureCipher
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class NativePushTapActivityRoutingTest {
    private class Fixture {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        private val container = app.container
        private val cipher = container.legacyMigrationSource.javaClass.getDeclaredField("cipher")
            .run { isAccessible = true; get(container.legacyMigrationSource) as SecretCipher }
        val legacyInstance = "legacy_${UUID.randomUUID()}"
        private val registration = "registration_legacy"
        val legacyPayload = payload(registration)
        val registry = container.nativePushRegistry
        val siblingConnection = Connection(CollieOrigin("https://legacy-tap.fixture/"), "phone B", "legacy-token")
        val siblingId = ServerId.random()
        val legacySource = NativePushStore(app, cipher)
        init {
            assertTrue(container.serverOwnedEntryPointsEnabled)
            assertTrue(container.serverRegistry.insert(SavedServer(siblingId, "Saved B", siblingConnection)) is RegistryMutationResult.Committed)
            val sibling = requireNotNull(container.serverRegistry.find(siblingId))
            assertTrue(container.dashboardNavigation.select(container.dashboardNavigation.capture().revision,
                DashboardSelection.OneServer(siblingId)) is NavigationMutationResult.Committed)
            // A structurally valid, readable legacy enrollment remains source data only after Ready.
            legacySource.write(PushEnrollment(legacyInstance, siblingConnection.origin.value,
                requireNotNull(sibling.credentialIncarnationId), credentialHash(siblingConnection),
                registrationId = registration, sequences = mapOf("slot" to 1L)))
            assertEquals(legacyInstance, legacySource.read()!!.instance)
        }
        fun savedIntent(retired: Boolean = true, screen: String = "pane"): Intent {
            val server = SavedServer(ServerId.random(), "Saved A", Connection(CollieOrigin("https://saved-tap.fixture/"), "phone A", "saved-token"))
            val inserted = container.serverRegistry.insert(server) as RegistryMutationResult.Committed
            val record = inserted.capture.find(server.id)!!
            val owner = NativePushOwner(record.serverId, record.credentialIncarnationId!!, record.normalizedBaseUrl.value, credentialHash(record.activeConnection!!))
            registry.write(owner, PushEnrollment("saved_instance", owner.origin, owner.credentialIncarnation, owner.credentialHash,
                registrationId = "registration_saved", sequences = mapOf("slot" to 1L)))
            if (retired) requireNotNull(registry.retireInstance(owner, "saved_instance"))
            return Intent(app, NativePushTapActivity::class.java).putExtra("instance", "saved_instance")
                .putExtra("payload", payload("registration_saved", screen)).putExtra("server_id", server.id.value)
                .putExtra("incarnation", record.credentialIncarnationId)
        }
        fun legacyIntent() = Intent(app, NativePushTapActivity::class.java).putExtra("instance", legacyInstance).putExtra("payload", legacyPayload)
        companion object {
            private fun credentialHash(connection: Connection) = MessageDigest.getInstance("SHA-256")
                .digest((connection.origin.value + "\u0000" + connection.token.orEmpty()).encodeToByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            private fun payload(registration: String, screen: String = "pane") = buildJsonObject {
                put("schemaVersion", 1); put("registrationId", registration); put("slot", "slot"); put("sequence", 1)
                put("expiresAt", System.currentTimeMillis() + 60_000); put("kind", if (screen == "updates") "update" else "blocked"); put("title", "Blocked"); put("body", "Needs input")
                putJsonObject("target") { put("screen", screen); if (screen == "pane") put("paneId", "original-pane") }
            }.toString()
        }
    }

    @Test fun rejectedRetiredSavedTapDoesNotOpenSelectedSibling() {
        val fixture = Fixture()
        val controller = Robolectric.buildActivity(NativePushTapActivity::class.java, fixture.savedIntent()).create()
        try { assertTrue(controller.get().isFinishing); assertNull(shadowOf(controller.get()).nextStartedActivity) }
        finally { controller.destroy() }
    }

    @Test fun savedUpdatesTapOpensExactOriginalOwnersUpdatesScreen() {
        val fixture = Fixture()
        val incoming = fixture.savedIntent(retired = false, screen = "updates")
        val controller = Robolectric.buildActivity(NativePushTapActivity::class.java, incoming).create()
        try {
            val next = requireNotNull(shadowOf(controller.get()).nextStartedActivity)
            assertEquals(com.lateapex.collie.ui.UpdatesActivity::class.java.name, next.component!!.className)
            val decoded = com.lateapex.collie.ui.ServerNavigationEnvelope.fromIntent(next) as com.lateapex.collie.ui.NavigationDecodeResult.Valid
            assertEquals(incoming.getStringExtra("server_id"), decoded.envelope.serverId.value)
            assertEquals(incoming.getStringExtra("incarnation"), decoded.envelope.expectedCredentialIncarnation)
            assertEquals(com.lateapex.collie.ui.NavigationTargetKind.UPDATES, decoded.envelope.target.kind)
        } finally { controller.destroy() }
    }

    @Test fun partialSavedOwnerNeverBorrowsReadableLegacyEnrollmentOrSelectedSibling() {
        val fixture = Fixture()
        val incoming = fixture.legacyIntent().putExtra("server_id", ServerId.random().value)
        val controller = Robolectric.buildActivity(NativePushTapActivity::class.java, incoming).create()
        try { assertNull(shadowOf(controller.get()).nextStartedActivity) } finally { controller.destroy() }
    }

    @Test fun legacyTapWithoutSavedIdentityRemainsInertEvenWithReadableMatchingSourceAndSelectedSibling() {
        val fixture = Fixture()
        val nav = fixture.app.container.dashboardNavigation.capture()
        val original = requireNotNull(fixture.legacySource.read())
        val controller = Robolectric.buildActivity(NativePushTapActivity::class.java, fixture.legacyIntent()).create()
        try {
            assertTrue(controller.get().isFinishing)
            assertNull(shadowOf(controller.get()).nextStartedActivity)
            assertEquals(nav, fixture.app.container.dashboardNavigation.capture())
            assertEquals(original, fixture.legacySource.read())
            assertSame(fixture.siblingConnection, fixture.app.container.serverRegistry.find(fixture.siblingId)!!.activeConnection)
        } finally { controller.destroy() }
    }

    @Test fun savedTapChildRefusesOriginalOwnerReplacementBeforeDestinationCreateAndPreservesSibling() {
        val fixture = Fixture()
        val incoming = fixture.savedIntent(retired = false)
        val controller = Robolectric.buildActivity(NativePushTapActivity::class.java, incoming).create()
        val next = requireNotNull(shadowOf(controller.get()).nextStartedActivity)
        assertEquals(PaneActivity::class.java.name, next.component!!.className)
        assertFalse(next.extras.toString().contains("saved-token"))
        val id = ServerId.parse(requireNotNull(incoming.getStringExtra("server_id")))
        val original = requireNotNull(fixture.app.container.serverRegistry.find(id))
        val replacement = Connection(original.normalizedBaseUrl, "successor", "successor-token")
        val result = fixture.app.container.serverRemovalCoordinator.replaceCredential(ServerConnectionWitness(
            id, original.credentialRevision, original.credentialIncarnationId, original.activeConnection,
        ), replacement)
        assertTrue(result.mutation is RegistryMutationResult.Committed)
        val destination = Robolectric.buildActivity(PaneActivity::class.java, next).create()
        try {
            assertFalse(ActivityServerDestination.retain(destination.get(), fixture.app.container).hasLane)
            assertSame(replacement, fixture.app.container.serverRegistry.find(id)!!.activeConnection)
            assertSame(fixture.siblingConnection, fixture.app.container.serverRegistry.find(fixture.siblingId)!!.activeConnection)
            assertEquals(DashboardSelection.OneServer(fixture.siblingId), fixture.app.container.dashboardNavigation.capture().selection)
        } finally { destination.destroy(); controller.destroy() }
    }
}
