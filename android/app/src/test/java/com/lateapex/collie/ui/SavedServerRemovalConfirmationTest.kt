package com.lateapex.collie.ui

import android.app.Activity
import android.content.DialogInterface
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.lateapex.collie.R
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SavedServerRemovalConfirmationTest {
    @Test
    fun confirmationNamesCapturedDestinationAndExplainsLocalOnlyRetirement() {
        val activity = activity()
        val record = record("https://collie.fixture/phone/")
        var removed: ServerRegistryRecord? = null
        var kept = false

        val dialog = SavedServerRemovalConfirmation.show(activity, record,
            onKeep = { kept = true }, onRemoveLocally = { removed = it })
        dialog.show()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals("Remove saved server?", dialog.context.getString(R.string.ms030_remove_title))
        val message = dialog.context.getString(
            R.string.ms030_remove_message,
            "Fixture at https://collie.fixture/phone/",
        )
        assertTrue(message.contains("Remove Fixture at https://collie.fixture/phone/ from this app?"))
        assertTrue(message.contains("remove this saved connection, its cached content and drafts, and its local notifications"))
        assertTrue(message.contains("An action already sent to the server may still finish"))
        assertTrue(message.contains("cannot undo that action or send it again"))
        assertTrue(message.contains("device pairing remains active; revoke it separately"))
        assertTrue(message.contains("If local cleanup fails, Collie will explain what needs your retry"))
        assertFalse(message.contains("UNKNOWN"))
        val destinationText = descendants(dialog.window!!.decorView).filterIsInstance<TextView>()
            .map { it.text.toString() }
        assertTrue(destinationText.any { it.contains("Fixture at https://collie.fixture/phone/") })
        assertEquals(
            "Remove Fixture at https://collie.fixture/phone/ from this app only",
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).contentDescription,
        )
        assertFalse(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text.contains("revoke", ignoreCase = true))

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(kept)
        assertEquals(null, removed)
    }

    @Test
    fun confirmationReturnsTheExactCapturedRecordWithoutClaimingRetirement() {
        val activity = activity()
        val captured = record("https://collie.fixture/a/")
        var current = captured
        var callbackRecord: ServerRegistryRecord? = null
        val dialog = SavedServerRemovalConfirmation.show(activity, captured,
            onRemoveLocally = { callbackRecord = it })
        dialog.show()
        current = captured.copy(
            credentialRevision = captured.credentialRevision + 1,
            credentialIncarnationId = "22345678-1234-1234-1234-123456789abc",
        )

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue(current.credentialIncarnationId != captured.credentialIncarnationId)
        assertSame(captured, callbackRecord)
    }

    @Test
    fun heldOnShowAndRemoveCallbacksCannotRestoreOrPublishAfterDismissal() {
        val activity = activity()
        val captured = record("https://collie.fixture/a/")
        val current = AtomicBoolean(true)
        var callbackRecord: ServerRegistryRecord? = null
        val dialog = SavedServerRemovalConfirmation.show(
            activity,
            captured,
            isPresentationCurrent = current::get,
            onRemoveLocally = { callbackRecord = it },
        )
        // Dialog.setOnShowListener stores its callback in a Message. Retain that listener before
        // show() sends the exact message through Android's main handler.
        val queuedShow = requireNotNull(findShowMessage(dialog))
        val heldOnShow = requireNotNull(queuedShow.obj as? DialogInterface.OnShowListener)
        dialog.show()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val remove = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        assertTrue(remove.contentDescription.isNotEmpty())

        current.set(false)
        dialog.dismiss()
        // Parent teardown scrubs the detached copy; this simulates an already-posted Android callback.
        remove.contentDescription = null
        heldOnShow.onShow(dialog)
        remove.performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(null, remove.contentDescription)
        assertEquals(null, callbackRecord)
    }

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get().apply {
        setTheme(R.style.Theme_Collie)
    }

    private fun record(url: String): ServerRegistryRecord {
        val connection = Connection(OriginValidator().requireValid(url), "Fixture phone", "opaque-fixture-token")
        val saved = SavedServer(ServerId.random(), "Fixture", connection)
        return ServerRegistryRecord(saved, 0, 0, "12345678-1234-1234-1234-123456789abc", connection)
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun findShowMessage(target: Any): Message? {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            for (field: Field in type.declaredFields) {
                if (!Message::class.java.isAssignableFrom(field.type) ||
                    !field.name.contains("show", ignoreCase = true)) continue
                field.isAccessible = true
                val value = field.get(target) as? Message ?: continue
                return value
            }
            type = type.superclass
        }
        return null
    }
}
