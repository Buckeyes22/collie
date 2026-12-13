package com.lateapex.collie

import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.data.StartupMigrationState
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.ui.ActivityServerDestination
import com.lateapex.collie.ui.DashboardActivity
import com.lateapex.collie.ui.NavigationDecodeResult
import com.lateapex.collie.ui.NavigationTargetKind
import com.lateapex.collie.ui.ServerNavigationEnvelope
import java.io.File
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Production startup dispatch, not an initializer override or a substitute step list. */
@RunWith(RobolectricTestRunner::class)
@Config(application = DefaultStartupApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DefaultStartupActivationTest {
    @Test fun defaultApplicationInitializerActivatesActualProductionSteps() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val graph = app.container
        assertTrue(graph.startupState is StartupMigrationState.Ready)
        val record = graph.serverRegistry.capture().records.single()
        assertEquals(app.originalIncarnation, record.credentialIncarnationId)
        assertEquals("default startup fixture", record.connection!!.label)
        assertEquals("default-fixture-token", record.connection!!.token)
        assertTrue(graph.startupState !is StartupMigrationState.Dormant)
        assertNull(graph.legacyMigrationSource.captureCommitted()!!.connection)
        assertEquals(DashboardSelection.OneServer(record.serverId), graph.dashboardNavigation.capture().selection)
        assertEquals(Scope("original-host", "original-session"), graph.dashboardNavigation.capture().scopes[record.serverId])
        assertEquals(listOf(record.serverId), graph.serverRuntimeManager.all().map { it.owner.serverId })
    }

    @Test fun bareMainResolvesCommittedImportedIdIncarnationAndInnerScopeBeforeStarted() {
        val app = ApplicationProvider.getApplicationContext<DefaultStartupApplication>()
        val graph = app.container
        val navigation = graph.dashboardNavigation.capture()
        val importedId = (navigation.selection as DashboardSelection.OneServer).serverId
        val record = graph.serverRegistry.find(importedId)!!
        val controller = Robolectric.buildActivity(DashboardActivity::class.java)
        assertFalse(controller.get().intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
        controller.create() // Never STARTED: no dashboard polling or network request is admitted.
        try {
            val activity = controller.get()
            assertEquals(androidx.lifecycle.Lifecycle.State.CREATED, activity.lifecycle.currentState)
            val envelope = (ServerNavigationEnvelope.fromIntent(activity.intent) as NavigationDecodeResult.Valid).envelope
            assertEquals(importedId, envelope.serverId)
            assertEquals(record.credentialIncarnationId, envelope.expectedCredentialIncarnation)
            assertEquals(NavigationTargetKind.SERVER_HOME, envelope.target.kind)
            assertEquals(Scope("original-host", "original-session"), envelope.target.scope)
            val destination = ActivityServerDestination.retain(activity, graph)
            assertTrue(destination.available)
            assertEquals(importedId, destination.serverId)
            assertEquals(record.credentialIncarnationId, destination.credentialIncarnation)
            assertEquals(envelope.target, destination.target)
            assertEquals(envelope.target.scope, destination.repository.selectedScope.value)
            val actor = destination.repository.readContext(envelope.target.scope)!!
            assertEquals(importedId, actor.committedServerId)
            assertEquals(record.credentialIncarnationId, actor.connectionIncarnation)
            assertEquals(navigation, graph.dashboardNavigation.capture())
        } finally { controller.destroy() }
    }

    @Test
    @Config(application = EmptyDefaultStartupApplication::class)
    fun emptySourceDefaultInitializerCompletesAllAbsentOwnerStepsAndShowsLocalOnboarding() {
        val app = ApplicationProvider.getApplicationContext<EmptyDefaultStartupApplication>()
        val graph = app.container
        assertTrue(graph.startupState is StartupMigrationState.Ready)
        assertNull(graph.legacyMigrationSource.captureCommitted()!!.connection)
        assertTrue(graph.serverRegistry.capture().records.isEmpty())
        assertTrue(graph.serverRuntimeManager.all().isEmpty())
        assertTrue(graph.startupState !is StartupMigrationState.Dormant)
        val navigation = graph.dashboardNavigation.capture()
        assertNotNull(navigation.initializationId)
        assertEquals(DashboardSelection.AllServers, navigation.selection)
        assertTrue(navigation.scopes.isEmpty())
        val controller = Robolectric.buildActivity(DashboardActivity::class.java).create()
        try {
            val activity = controller.get()
            assertEquals(androidx.lifecycle.Lifecycle.State.CREATED, activity.lifecycle.currentState)
            assertTrue(text(activity.findViewById(android.R.id.content)).contains(activity.getString(R.string.startup_servers_onboarding)))
            assertFalse(activity.intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
            assertNull(DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }.get(activity))
            assertTrue(graph.serverRuntimeManager.all().isEmpty())
            assertEquals(navigation, graph.dashboardNavigation.capture())
        } finally { controller.destroy() }
    }

    @Test
    @Config(application = EmptyDefaultStartupApplication::class)
    fun restoringFirstLaunchWithoutServersKeepsOnboardingReachable() {
        val controller = Robolectric.buildActivity(DashboardActivity::class.java).create(android.os.Bundle())
        try {
            val activity = controller.get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            assertTrue(root is android.widget.ScrollView)
            assertTrue(text(root).contains(activity.getString(R.string.startup_servers_onboarding)))
            assertTrue(text(root).contains(activity.getString(R.string.ms029_servers_title)))
            assertFalse(text(root).contains(activity.getString(R.string.startup_servers_choose)))
            assertFalse(activity.intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
        } finally { controller.destroy() }
    }

    private fun text(view: View): String = when (view) {
        is TextView -> view.text.toString()
        is ViewGroup -> (0 until view.childCount).joinToString(" ") { text(view.getChildAt(it)) }
        else -> ""
    }
}

/** Only storage crypto/source are injected; inherited onCreate/initializer/services are production. */
open class DefaultStartupApplication : CollieApplication() {
    private val name = "default-startup-${UUID.randomUUID()}"
    internal var originalIncarnation: String? = null
        private set
    protected val cipher = object : SecretCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 41).toByte() }, "AES")
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key); CipherEnvelope(iv, doFinal(plaintext))
        }
        override fun decrypt(envelope: CipherEnvelope): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv)); doFinal(envelope.ciphertext)
        }
    }
    override fun getNoBackupFilesDir(): File = File(super.getNoBackupFilesDir(), name).apply { mkdirs() }
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = super.getSharedPreferences("${this.name}-$name", mode)
    override fun createContainer(): AppContainer = AppContainer(this, cipher).also { graph ->
        graph.legacyMigrationSource.save(Connection(OriginValidator().requireValid("https://default-startup.fixture/mount/"),
            "default startup fixture", "default-fixture-token"))
        originalIncarnation = graph.legacyMigrationSource.captureCommitted()!!.incarnationId
        graph.nativePreferences.dashboardScope = Scope("original-host", "original-session")
    }
}

/** No source credentials are synthesized; the actual production initializer handles absence. */
class EmptyDefaultStartupApplication : DefaultStartupApplication() {
    override fun createContainer(): AppContainer = AppContainer(this, cipher)
}
