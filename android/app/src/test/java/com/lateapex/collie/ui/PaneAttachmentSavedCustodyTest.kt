package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.chip.Chip
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.UnavailableFixtureApi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** Actual saved destinations and encrypted registry; no server request or send is needed. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaneAttachmentSavedCustodyTest {
    private val app = ApplicationProvider.getApplicationContext<CollieApplication>()
    private val connection = Connection(CollieOrigin("https://attachment-custody.fixture/"), "fixture", "attachment-token")
    private val scope = Scope("host", "session")
    private val path = "/fixture/accepted-document.txt"
    private fun owner() = LegacyFixtureDependencies.captureOwner(app.container, connection, UnavailableFixtureApi)
    private fun intent(owner: SavedFixtureOwner, scope: Scope = this.scope, pane: String = "pane") =
        owner.envelope(NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = pane))
            .putOn(Intent(app, PaneActivity::class.java).putExtra(PaneActivity.EXTRA_PANE_ID, pane))
    private fun save(owner: SavedFixtureOwner, scope: Scope = this.scope): Bundle {
        val controller = Robolectric.buildActivity(PaneActivity::class.java, intent(owner, scope)).create()
        try {
            val activity = controller.get()
            val repository = ActivityServerDestination.retain(activity, app.container).repository
            val actor = requireNotNull(repository.readContext(scope, "pane"))
            assertEquals(owner.serverId, actor.committedServerId)
            assertEquals(owner.credentialIncarnation, actor.connectionIncarnation)
            activity.acceptDocumentUpload(path, "notes.txt", "text/plain", 37L)
            return Bundle().also { saved ->
                controller.saveInstanceState(saved)
                assertEquals(connection.origin.value, saved.getString("attachment_origin"))
                assertTrue(saved.getString("attachment_custody")!!.matches(Regex("v2:[0-9a-f]{64}")))
                assertFalse(saved.toString().contains(connection.token!!))
            }
        } finally { controller.destroy() }
    }
    private fun checkRestored(owner: SavedFixtureOwner, saved: Bundle, accepted: Boolean,
        scope: Scope = this.scope, pane: String = "pane") {
        val controller = Robolectric.buildActivity(PaneActivity::class.java, intent(owner, scope, pane)).create(saved)
        try {
            val activity = controller.get()
            val chip = activity.findViewById<Chip>(R.id.composer_attachment_chip)
            if (accepted) {
                val details = activity.getString(R.string.pane_attachment_details, "notes.txt", "text/plain", 37L)
                assertEquals(View.VISIBLE, chip.visibility)
                assertEquals(details, chip.text.toString())
                assertEquals(details, chip.contentDescription.toString())
                assertEquals(activity.getString(R.string.pane_attachment_remove, details), chip.closeIconContentDescription.toString())
                assertEquals("$path\ndraft", activity.outgoingReplyForTest("draft"))
            } else {
                assertEquals(View.GONE, chip.visibility)
                assertEquals("draft", activity.outgoingReplyForTest("draft"))
            }
        } finally { controller.destroy() }
    }
    @Test fun sameSavedOwnerRestoresDocumentPathAndAccessibleMetadata() {
        try { val original = owner(); checkRestored(original, save(original), true) }
        finally { LegacyFixtureDependencies.close(app.container) }
    }
    @Test fun sameIdCredentialReplacementCannotRestoreOriginalAttachment() {
        try {
            val original = owner()
            val saved = save(original)
            val replacement = Connection(connection.origin, "replacement", "replacement-token")
            val result = original.replaceCredential(replacement)
            val successor = LegacyFixtureDependencies.captureCommittedSuccessor(app.container, original, result, replacement, UnavailableFixtureApi)
            assertNotEquals(original.credentialIncarnation, successor.credentialIncarnation)
            checkRestored(successor, saved, false)
        } finally { LegacyFixtureDependencies.close(app.container) }
    }
    @Test fun removedIdReaddCannotRestoreAttachmentEvenWhenOriginalConnectionAndIncarnationAreEqual() {
        try {
            val original = owner()
            val saved = save(original)
            original.remove()
            // Registry-level collision proof: production pairing normally mints a fresh incarnation.
            // Even this independently admitted new ID with an identical credential tuple is distinct.
            val id = ServerId.random()
            val mutation = app.container.serverRegistry.insert(SavedServer(id, "new saved ID", connection,
                sortOrder = app.container.serverRegistry.capture().records.size), original.credentialIncarnation)
            val record = requireNotNull((mutation as RegistryMutationResult.Committed).capture.find(id))
            val readded = SavedFixtureOwner.committed(app.container, record)
            assertNotEquals(original.serverId, readded.serverId)
            assertSame(original.connection, readded.connection)
            assertEquals(original.credentialIncarnation, readded.credentialIncarnation)
            try { checkRestored(readded, saved, false) } finally { readded.remove() }
        } finally { LegacyFixtureDependencies.close(app.container) }
    }
    @Test fun framedScopeAndPaneIdentityCannotCrossRestoreTheOriginalAttachment() {
        try {
            val original = owner()
            val saved = save(original, Scope("a|b", "c"))
            checkRestored(original, Bundle(saved), false, Scope("a", "b|c"))
            checkRestored(original, Bundle(saved), false, Scope("a|b", "c"), "different-pane")
        } finally { LegacyFixtureDependencies.close(app.container) }
    }
}
