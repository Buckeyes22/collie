package com.lateapex.collie.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.R
import com.lateapex.collie.SavedPairingCompositionApplication
import com.lateapex.collie.data.AgentFixtureCipher
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
class NativePushRemovalCleanupTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()
    @After fun closeFixture() { app.https.close() }

    @Test fun legacyNotificationCleanupUsesExactSlotsAndCannotCancelCollidingSavedOwnerFormat() {
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = "removal-fixture"
        manager.createNotificationChannel(NotificationChannel(channel, "Fixture", NotificationManager.IMPORTANCE_DEFAULT))
        val serverId = UUID.randomUUID().toString()
        val incarnation = UUID.randomUUID().toString()
        val instance = UUID.randomUUID().toString()
        val collisionSlot = "$incarnation:$instance:blocked"
        val legacy = PushEnrollment(serverId, "https://legacy.fixture/", UUID.randomUUID().toString(), "a".repeat(64),
            registrationId = "registration_fixture", sequences = mapOf("blocked" to 1L, collisionSlot to 2L))
        val legacyTag = "collie-push:$serverId:blocked"
        val savedTag = "collie-push:$serverId:$incarnation:$instance:blocked"
        val unrelatedTag = "collie-push:$serverId:another-slot"
        fun notification(extras: Bundle = Bundle()) = Notification.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_notification_icon).setContentTitle("Fixture").addExtras(extras).build()
        manager.notify(legacyTag, 0, notification())
        manager.notify(savedTag, 0, notification(Bundle().apply {
            putString(NativePushRuntime.EXTRA_REGISTRATION_ID, "saved_registration")
            putString(NativePushRuntime.EXTRA_BINDING_ID, "saved_binding")
            putLong(NativePushRuntime.EXTRA_BINDING_REVISION, 1L)
        }))
        manager.notify(unrelatedTag, 0, notification())
        app.container.nativePush.cancelRetiredLegacyNotifications(legacy)
        val tags = manager.activeNotifications.map { it.tag }.toSet()
        assertFalse(tags.contains(legacyTag))
        assertTrue("Saved-format metadata wins even an exact synthesized legacy tag collision", tags.contains(savedTag))
        assertTrue("Unknown legacy slots are not part of this captured cleanup", tags.contains(unrelatedTag))
        assertEquals(0, app.https.endpoints.sumOf { it.server.requestCount })
    }

    @Test fun privateSourceCleanupDeletesOnlyExactOriginalAndPreservesChangedSuccessor() {
        val cipher = AgentFixtureCipher()
        val store = NativePushStore(app, cipher)
        val original = PushEnrollment(UUID.randomUUID().toString(), "https://legacy.fixture/",
            UUID.randomUUID().toString(), "a".repeat(64), endpoint = "https://push.fixture/original", auth = "original-secret")
        store.write(original)
        val successor = original.copy(instance = UUID.randomUUID().toString(), credentialHash = "b".repeat(64), auth = "successor-secret")
        store.write(successor)
        assertTrue(store.retireLegacyExact(original.origin, original.incarnation, original.credentialHash))
        assertEquals(successor, store.captureForMigration().enrollment)
        assertTrue(store.retireLegacyExact(successor.origin, successor.incarnation, successor.credentialHash))
        assertNull(store.captureForMigration().enrollment)
        assertTrue(store.retireLegacyExact(successor.origin, successor.incarnation, successor.credentialHash))
    }
}
