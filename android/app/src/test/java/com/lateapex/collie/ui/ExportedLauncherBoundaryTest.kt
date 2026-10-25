package com.lateapex.collie.ui

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.os.BadParcelableException
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.DefaultStartupApplication
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.domain.DashboardSelection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Real Ready graph and production exported dispatcher; no compatibility stamping adapter. */
@RunWith(RobolectricTestRunner::class)
@Config(application = DefaultStartupApplication::class)
class ExportedLauncherBoundaryTest {
    private val app get() = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()

    @Test fun freshEmptyLauncherUsesOnlyDurableDefaultInInternalDashboard() {
        val nav = app.container.dashboardNavigation.capture()
        val original = app.container.serverRegistry.capture().records.single()
        val launcher = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            assertTrue(launcher.get().isFinishing)
            val forwarded = requireNotNull(shadowOf(launcher.get()).nextStartedActivity)
            assertEquals(DashboardActivity::class.java.name, forwarded.component!!.className)
            assertTrue(forwarded.extras == null || forwarded.extras!!.isEmpty)
            val dashboard = Robolectric.buildActivity(DashboardActivity::class.java, forwarded).create()
            try {
                val destination = ActivityServerDestination.retain(dashboard.get(), app.container)
                assertTrue(destination.available)
                assertEquals(original.serverId, destination.serverId)
                assertEquals(original.credentialIncarnationId, destination.credentialIncarnation)
                assertEquals(nav, app.container.dashboardNavigation.capture())
            } finally { dashboard.destroy() }
        } finally { launcher.destroy() }
    }

    @Test fun constructedSavedUuidAndPrivatePayloadCannotAcquireEvenKnownDefaultOwner() {
        val original = app.container.serverRegistry.capture().records.single()
        val forged = ServerNavigationEnvelope(original.serverId,
            NavigationTarget(NavigationTargetKind.SERVER_HOME)).putOn(Intent(app, MainActivity::class.java))
            .putExtra("pair_code", "ABCD-EF23")
            .putExtra(LinkImportHandoff.EXTRA_ID, "not-a-confirmed-process-witness")
        forged.clipData = ClipData.newPlainText("private", "private imported value")
        forged.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        assertLocalOnlyForward(forged)
    }

    @Test fun wrongTypedPrivateEnvelopeAndUnsupportedUriStayInert() {
        assertLocalOnlyForward(Intent(app, MainActivity::class.java)
            .putExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION, 42))
        assertLocalOnlyForward(Intent(app, MainActivity::class.java)
            .setData(Uri.parse("file:///private/unsupported")))
    }

    @Test fun malformedLazyParcelableExtrasFailClosedWithoutResolvingSavedOwner() {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(Bundle().apply { putParcelable("private-malformed", RefusedParcelable()) })
            parcel.setDataPosition(0)
            val lazyExtras = requireNotNull(parcel.readBundle(RefusedParcelable::class.java.classLoader))
            assertLocalOnlyForward(Intent(app, MainActivity::class.java).replaceExtras(lazyExtras))
        } finally { parcel.recycle() }
    }

    @Test fun clipOnlyAndSelectorOnlyPayloadsCannotBecomeEmptyDefaultLaunches() {
        assertLocalOnlyForward(Intent(app, MainActivity::class.java).apply {
            clipData = ClipData.newPlainText("private", "unreviewed private share")
        })
        assertLocalOnlyForward(Intent(app, MainActivity::class.java).apply {
            selector = Intent(Intent.ACTION_VIEW, Uri.parse("https://unreviewed.fixture/"))
        })
        assertLocalOnlyForward(Intent(app, MainActivity::class.java).setType("application/private-owner"))
    }

    @Test fun restoredExportedTaskDoesNotSampleNewDefault() {
        assertLocalOnlyForward(Intent(app, MainActivity::class.java), Bundle().apply {
            putString("old-owner", "unavailable-task-owner")
        })
    }

    @Test fun onNewIntentAppliesSameSanitationAndDoesNotForwardCallerAuthority() {
        val launcher = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            assertNotNull(shadowOf(launcher.get()).nextStartedActivity)
            val incoming = Intent(app, MainActivity::class.java)
                .putExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION, Bundle())
                .putExtra("token", "private-fixture-token")
            launcher.newIntent(incoming)
            val forwarded = requireNotNull(shadowOf(launcher.get()).nextStartedActivity)
            assertEquals(DashboardActivity::class.java.name, forwarded.component!!.className)
            assertEquals(setOf(DashboardActivity.EXTRA_LOCAL_HOME), forwarded.extras!!.keySet())
            assertTrue(forwarded.getBooleanExtra(DashboardActivity.EXTRA_LOCAL_HOME, false))
            assertTrue(incoming.extras!!.isEmpty)
        } finally { launcher.destroy() }
    }

    @Test fun externalUrlAndSharedTextCanOnlyOpenImportPreviewBeforeContinue() {
        for (share in listOf(false, true)) {
            val raw = "https://unknown.launcher.fixture/mount/pane/shared-pane?h=peer&s=work"
            val incoming = Intent(app, MainActivity::class.java).apply {
                if (share) {
                    action = Intent.ACTION_SEND
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, raw)
                } else { action = Intent.ACTION_VIEW; data = Uri.parse(raw) }
            }
            val nav = app.container.dashboardNavigation.capture()
            val registry = app.container.serverRegistry.capture()
            val launcher = Robolectric.buildActivity(MainActivity::class.java, incoming).create()
            try {
                val previewIntent = requireNotNull(shadowOf(launcher.get()).nextStartedActivity)
                assertEquals(LinkImportActivity::class.java.name, previewIntent.component!!.className)
                assertEquals(setOf(LinkImportHandoff.EXTRA_ID), previewIntent.extras!!.keySet())
                assertNull(previewIntent.data)
                assertNull(previewIntent.clipData)
                assertFalse(previewIntent.extras.toString().contains(raw))
                val preview = Robolectric.buildActivity(LinkImportActivity::class.java, previewIntent).create()
                try {
                    assertNull(shadowOf(preview.get()).nextStartedActivity)
                    assertEquals(nav, app.container.dashboardNavigation.capture())
                    assertEquals(registry, app.container.serverRegistry.capture())
                } finally { preview.destroy() }
                assertTrue(incoming.extras!!.isEmpty)
                assertNull(incoming.data)
            } finally { launcher.destroy() }
        }
    }

    @Test fun restoredOwnerlessInternalTaskCannotBorrowSelectionMadeInAnotherTask() {
        val store = app.container.dashboardNavigation
        val initial = store.capture()
        assertTrue(store.select(initial.revision, DashboardSelection.AllServers) is NavigationMutationResult.Committed)
        val old = Robolectric.buildActivity(DashboardActivity::class.java).create()
        val saved = Bundle()
        old.saveInstanceState(saved)
        val originalIntent = Intent(old.get().intent)
        assertFalse(originalIntent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
        old.destroy()
        val id = app.container.serverRegistry.capture().records.single().serverId
        assertTrue(store.select(store.capture().revision, DashboardSelection.OneServer(id)) is NavigationMutationResult.Committed)
        val selectedElsewhere = store.capture()
        val restored = Robolectric.buildActivity(DashboardActivity::class.java, originalIntent).create(saved)
        try {
            val destination = ActivityServerDestination.retain(restored.get(), app.container)
            assertFalse("an ownerless restored task must remain unavailable", destination.hasLane)
            assertFalse(restored.get().intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
            assertNull(DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }.get(restored.get()))
            assertEquals(selectedElsewhere, store.capture())
        } finally { restored.destroy() }
    }

    class RefusedParcelable : Parcelable {
        override fun describeContents() = 0
        override fun writeToParcel(destination: Parcel, flags: Int) { destination.writeInt(1) }
        companion object {
            @JvmField val CREATOR = object : Parcelable.Creator<RefusedParcelable> {
                override fun createFromParcel(source: Parcel): RefusedParcelable =
                    throw BadParcelableException("Controlled invalid parcel fixture")
                override fun newArray(size: Int): Array<RefusedParcelable?> = arrayOfNulls(size)
            }
        }
    }

    private fun assertLocalOnlyForward(incoming: Intent, saved: Bundle? = null) {
        val nav = app.container.dashboardNavigation.capture()
        val registry = app.container.serverRegistry.capture()
        val launcher = Robolectric.buildActivity(MainActivity::class.java, incoming).create(saved)
        try {
            val forwarded = requireNotNull(shadowOf(launcher.get()).nextStartedActivity)
            assertEquals(DashboardActivity::class.java.name, forwarded.component!!.className)
            assertEquals(setOf(DashboardActivity.EXTRA_LOCAL_HOME), forwarded.extras!!.keySet())
            assertTrue(forwarded.getBooleanExtra(DashboardActivity.EXTRA_LOCAL_HOME, false))
            assertNull(forwarded.data)
            assertNull(forwarded.clipData)
            assertNull(forwarded.selector)
            assertEquals(0, forwarded.flags)
            val dashboard = Robolectric.buildActivity(DashboardActivity::class.java, forwarded).create()
            try {
                assertFalse(ActivityServerDestination.retain(dashboard.get(), app.container).hasLane)
                assertNull(DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }.get(dashboard.get()))
                assertEquals(nav, app.container.dashboardNavigation.capture())
                assertEquals(registry, app.container.serverRegistry.capture())
            } finally { dashboard.destroy() }
            assertTrue(incoming.extras!!.isEmpty)
            assertNull(incoming.data)
            assertNull(incoming.clipData)
            assertNull(incoming.selector)
            assertNull(incoming.action)
            assertEquals(0, incoming.flags)
        } finally { launcher.destroy() }
    }
}
