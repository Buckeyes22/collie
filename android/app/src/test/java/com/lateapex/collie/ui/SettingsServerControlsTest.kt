package com.lateapex.collie.ui

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.materialswitch.MaterialSwitch
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CacheWatchEntry
import com.lateapex.collie.network.CacheWatchListResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SettingsServerControlsTest {
    @Test
    fun mutationGateDisablesEveryControlAndRestoresOnlyItsBaseline() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().get()
        val gate = SettingsMutationControlGate()
        val enabled = gate.register(View(activity), enabled = true)
        val capabilityBlocked = gate.register(View(activity), enabled = false)

        gate.setBusy(true)
        val addedWhileBusy = gate.register(View(activity), enabled = true)
        assertFalse(enabled.isEnabled)
        assertFalse(capabilityBlocked.isEnabled)
        assertFalse(addedWhileBusy.isEnabled)

        gate.setBusy(false)
        assertTrue(enabled.isEnabled)
        assertFalse(capabilityBlocked.isEnabled)
        assertTrue(addedWhileBusy.isEnabled)
    }

    @Test
    fun controlledSwitchDispatchesProposalWithoutPaintingItOptimistically() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().get()
        val control = MaterialSwitch(activity).apply {
            isEnabled = true
            isChecked = true
        }
        var proposal: Boolean? = null

        SettingsControlledSwitch.handleChange(control, renderedValue = false, mutationsBusy = false) {
            proposal = it
        }

        assertFalse(control.isChecked)
        assertEquals(true, proposal)

        control.isChecked = true
        SettingsControlledSwitch.handleChange(control, renderedValue = false, mutationsBusy = true) {
            proposal = false
        }
        assertFalse(control.isChecked)
        assertEquals(true, proposal)
    }

    @Test
    fun unpairedEntryRevealsIsolatedRepairCardWithoutCollectingPairingSecrets() {
        val application = ApplicationProvider.getApplicationContext<CollieApplication>()
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().get()
        val reveals = mutableListOf<Pair<View, View?>>()
        val parent = LinearLayout(activity)
        val controls = SettingsServerControls(
            activity = activity,
            repository = unpairedRepository(application),
            onConnection = {},
            onSpeechCapability = {},
            focusDevices = true,
            onRevealDevices = { card, target -> reveals += card to target },
        )

        controls.bind(parent)

        assertEquals(1, reveals.size)
        assertEquals(R.id.settings_parity_pairing_card, reveals.single().first.id)
        assertSame(reveals.single().first, reveals.single().second)
        assertNull(parent.findViewById<EditText>(R.id.settings_pair_label))
        assertNull(parent.findViewById<EditText>(R.id.settings_pair_code))
        assertTrue(parent.findViewById<View>(R.id.settings_pair_button) != null)

    }

    @Test
    fun settingsExposeSharedMachineAndCacheSwitchesAndTheLeadOwnedWatchList() {
        val application = ApplicationProvider.getApplicationContext<CollieApplication>()
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().get()
        val parent = LinearLayout(activity)
        val controls = SettingsServerControls(activity, unpairedRepository(application), {}, {})

        controls.bind(parent)

        assertTrue(parent.findViewById<View>(R.id.settings_notify_machines_switch) != null)
        assertTrue(parent.findViewById<View>(R.id.settings_notify_cache_switch) != null)
        assertTrue(parent.findViewById<View>(R.id.settings_cache_watch_card) != null)
    }

    @Test
    fun orphanedWatchIsNonlinkableAndOffersOnlyForget() {
        val application = ApplicationProvider.getApplicationContext<CollieApplication>()
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().get()
        val parent = LinearLayout(activity)
        val controls = SettingsServerControls(activity, unpairedRepository(application), {}, {})
        controls.bind(parent)

        controls.renderCacheWatchList(ApiResult.Success(
            CacheWatchListResponse(listOf(CacheWatchEntry(id = "opaque-id", label = "orphaned agent"))),
            200,
        ))

        val card = parent.findViewById<ViewGroup>(R.id.settings_cache_watch_card)
        val buttons = findButtons(card)
        assertEquals(1, buttons.size)
        assertEquals("Forget watch", buttons.single().text.toString())
        assertTrue(findText(card, "orphaned agent")?.text.toString().contains("cannot be opened"))
    }

    private fun findButtons(root: View): List<com.google.android.material.button.MaterialButton> {
        val found = mutableListOf<com.google.android.material.button.MaterialButton>()
        if (root is com.google.android.material.button.MaterialButton) found += root
        if (root is ViewGroup) for (index in 0 until root.childCount) found += findButtons(root.getChildAt(index))
        return found
    }

    private fun findText(root: View, phrase: String): TextView? {
        if (root is TextView && root.text.toString().contains(phrase)) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) findText(root.getChildAt(index), phrase)?.let { return it }
        return null
    }

    /** Direct control-view unit input, never an Activity/runtime injection or wire fixture. */
    private fun unpairedRepository(application: CollieApplication): com.lateapex.collie.data.CollieRepository {
        val configured = com.lateapex.collie.domain.Connection(
            com.lateapex.collie.domain.CollieOrigin("https://collie.example.com/"), "S25U-native", null,
        )
        val store = object : com.lateapex.collie.data.ConnectionStore {
            override val connection = kotlinx.coroutines.flow.MutableStateFlow<com.lateapex.collie.domain.Connection?>(configured)
            override fun save(connection: com.lateapex.collie.domain.Connection) { error("Unit view does not pair") }
            override fun clear() { connection.value = null }
        }
        return com.lateapex.collie.data.CollieRepository(
            com.lateapex.collie.network.UnavailableFixtureApi, store, application.container.originValidator,
        )
    }
}
