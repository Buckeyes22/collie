package com.lateapex.collie.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.FixtureCipher
import com.lateapex.collie.data.OfflineContentStore
import com.lateapex.collie.data.RetainedReadDatabase
import com.lateapex.collie.data.SavedServerCustodyRoute
import com.lateapex.collie.data.ScopedCustodyOwner
import com.lateapex.collie.domain.ServerId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

/** Actual preference cleanup plus encrypted route retirement; faults model applied memory. */
@RunWith(RobolectricTestRunner::class)
class NativePreferencesRemovalTest {
    @Test fun exactColdFontCleanupKeepsBuiltInAppearanceAndPhonePreferences() = Fixture().use { f ->
        val route = route()
        val preferences = f.preferences()
        preferences.uiTypeface = NativePreferences.UiTypeface.ALDRICH
        preferences.hapticsEnabled = false
        preferences.themeMode = NativePreferences.ThemeMode.DARK
        assertTrue(select(preferences, route))
        assertTrue(preferences.retireSavedServerPresentation(route))
        val cold = f.preferences(f.disk.restart())
        assertNull(cold.operatorTypefaceSelection)
        assertEquals(NativePreferences.UiTypeface.ALDRICH, cold.uiTypeface)
        assertFalse(cold.hapticsEnabled)
        assertEquals(NativePreferences.ThemeMode.DARK, cold.themeMode)
    }

    @Test fun oldCleanupPreservesSiblingAndSameIdSuccessorWithIdenticalFontLabels() = Fixture().use { f ->
        val old = route()
        val sibling = route()
        val successor = route(old.serverId)
        val preferences = f.preferences()
        for (current in listOf(sibling, successor)) {
            assertTrue(select(preferences, current))
            val before = preferences.operatorTypefaceSelection
            assertTrue(preferences.retireSavedServerPresentation(old))
            assertEquals(before, preferences.operatorTypefaceSelection)
            assertEquals(before, f.preferences(f.disk.restart()).operatorTypefaceSelection)
        }
    }

    @Test fun appliedMemoryFailureCannotAcknowledgeCleanupOrEraseAChangedSelection() {
        for (throws in listOf(false, true)) Fixture().use { f ->
            val old = route()
            val sibling = route()
            val preferences = f.preferences()
            assertTrue(select(preferences, old))
            f.disk.failCommit = f.disk.commits + 2 // Draft preference ACK, then font retirement.
            f.disk.throwFailure = throws
            assertFalse(preferences.retireSavedServerPresentation(old))
            assertNull("Failed commit already changed the memory view", preferences.operatorTypefaceSelection)
            assertNotNull("Disk still holds the old font until real recovery", f.preferences(f.disk.restart()).operatorTypefaceSelection)
            assertTrue(select(preferences, sibling))
            val selected = preferences.operatorTypefaceSelection
            assertTrue(preferences.retireSavedServerPresentation(old))
            assertEquals(selected, f.preferences(f.disk.restart()).operatorTypefaceSelection)
        }
    }

    @Test fun warmRetryWithAbsentMemoryKeysStillCommitsTheOriginalDiskRemoval() = Fixture().use { f ->
        val old = route()
        val preferences = f.preferences()
        assertTrue(select(preferences, old))
        f.disk.failCommit = f.disk.commits + 2
        assertFalse(preferences.retireSavedServerPresentation(old))
        assertNull(preferences.operatorTypefaceSelection)
        assertNotNull(f.preferences(f.disk.restart()).operatorTypefaceSelection)
        assertTrue(preferences.retireSavedServerPresentation(old))
        assertNull("Absent memory is insufficient: a fresh durable ACK must remove the old disk copy",
            f.preferences(f.disk.restart()).operatorTypefaceSelection)
    }

    private fun route(id: ServerId = ServerId.random()) = SavedServerCustodyRoute(id,
        UUID.randomUUID().toString(), ScopedCustodyOwner("https://font.fixture/mount/",
            "https://font.fixture/mount/", UUID.randomUUID().toString()))

    private fun select(preferences: NativePreferences, route: SavedServerCustodyRoute) =
        preferences.selectOperatorTypeface("Same font", "same.woff2", route.ownerHash,
            route.serverId.value, route.credentialIncarnation)

    private class Fixture : AutoCloseable {
        private val base: Context = ApplicationProvider.getApplicationContext()
        private val directory = File(base.noBackupFilesDir, "presentation-retirement-${UUID.randomUUID()}")
        private val cipher = FixtureCipher()
        val disk = FaultPreferences()
        fun preferences(storage: FaultPreferences = disk): NativePreferences {
            val context = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                    if (name == NativePreferences.PREFERENCES) storage else base.getSharedPreferences(name, mode)
            }
            return NativePreferences(context, OfflineContentStore(RetainedReadDatabase(base, cipher,
                directory = directory)), cipher)
        }
        override fun close() { directory.deleteRecursively() }
    }

    private class FaultPreferences(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        private val memory = initial.toMutableMap()
        private var durable = initial.toMap()
        var commits = 0
        var failCommit = -1
        var throwFailure = false
        fun restart() = FaultPreferences(durable)
        override fun getAll(): MutableMap<String, *> = memory.toMutableMap()
        override fun getString(key: String, defValue: String?) = memory[key] as String? ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (memory[key] as? Set<*>)?.map { it as String }?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int) = memory[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long) = memory[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float) = memory[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = memory[key] as Boolean? ?: defValue
        override fun contains(key: String) = memory.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun edit(): SharedPreferences.Editor = Editor()
        private inner class Editor : SharedPreferences.Editor {
            private val changes = mutableMapOf<String, Any?>()
            private var clear = false
            override fun putString(key: String, value: String?) = apply { changes[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { changes[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { changes[key] = value }
            override fun putLong(key: String, value: Long) = apply { changes[key] = value }
            override fun putFloat(key: String, value: Float) = apply { changes[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value }
            override fun remove(key: String) = apply { changes[key] = null }
            override fun clear() = apply { clear = true }
            override fun apply() { commit() }
            override fun commit(): Boolean {
                if (clear) memory.clear()
                changes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                commits++
                if (commits == failCommit) {
                    if (throwFailure) throw IllegalStateException("Controlled failure after memory publication")
                    return false
                }
                durable = memory.toMap()
                return true
            }
        }
    }
}
