package com.lateapex.collie

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.ui.ActivityServerDestination
import com.lateapex.collie.ui.DurableChatActivity
import com.lateapex.collie.ui.NavigationTarget
import com.lateapex.collie.ui.NavigationTargetKind
import com.lateapex.collie.ui.ServerNavigationEnvelope
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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

/** Runs the real Application/container protocol and all fourteen production store bindings. */
@RunWith(RobolectricTestRunner::class)
@Config(application = ControlledStartupApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StartupApplicationIntegrationTest {
    @Test fun upgradedApplicationStartsOnlyCommittedImportedIdAndAllActualStoreProofs() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        var original: CommittedConnectionSnapshot? = null
        app.bootstrap { graph ->
            seed(graph)
            original = graph.legacyMigrationSource.captureCommitted()
            graph.nativePreferences.dashboardScope = Scope("owner-host", "owner-session")
        }
        val graph = app.container
        assertTrue(graph.startupState is StartupMigrationState.Ready)
        assertEquals(StartupMigrationCoordinator.REQUIRED_STEP_IDS, app.lastStepIds.toSet())
        assertEquals(14, app.lastStepIds.size)
        assertTrue(graph.startupState !is StartupMigrationState.Dormant)
        val saved = graph.serverRegistry.capture().records.single()
        assertEquals(original!!.incarnationId, saved.credentialIncarnationId)
        assertEquals("fixture-token", saved.connection!!.token)
        assertEquals("fixture phone", saved.connection!!.label)
        assertNull(graph.legacyMigrationSource.captureCommitted()!!.connection)
        assertEquals(listOf(saved.serverId), graph.serverRuntimeManager.all().map { it.owner.serverId })
        val navigation = graph.dashboardNavigation.capture()
        assertEquals(DashboardSelection.OneServer(saved.serverId), navigation.selection)
        assertEquals(Scope("owner-host", "owner-session"), navigation.scopes[saved.serverId])
        val cold = AppContainer(app, app.cipher)
        assertTrue(cold.initializeStartupMigration(buildStartupMigrationSteps(cold)) is StartupMigrationState.Ready)
        assertEquals(saved.serverId, cold.serverRegistry.capture().records.single().serverId)
        assertEquals(navigation, cold.dashboardNavigation.capture())
        assertNull(cold.legacyMigrationSource.captureCommitted()!!.connection)
    }

    @Test fun localRetryReconstitutesPoisonedRealStoresAndPermanentlyFencesOldGraph() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.failLaunchOnce.set(true)
        app.bootstrap(::seed)
        val failed = app.container
        assertTrue(failed.startupState is StartupMigrationState.RecoveryRequired)
        assertFalse(failed.serverOwnedEntryPointsEnabled)
        assertFalse(failed.serverOwnedEntryPointsEnabled)
        val importedId = failed.serverRegistry.capture().records.single().serverId
        assertNotNull(failed.legacyMigrationSource.captureCommitted()!!.connection)
        assertTrue(app.retryServerStartup() is StartupMigrationState.Ready)
        assertNotSame(failed, app.container)
        assertFalse(failed.serverOwnedEntryPointsEnabled)
        assertFalse(failed.serverOwnedEntryPointsEnabled)
        assertTrue(runCatching { failed.initializeStartupMigration(buildStartupMigrationSteps(failed)) }.isFailure)
        assertEquals(importedId, app.container.serverRegistry.capture().records.single().serverId)
        assertNull(app.container.legacyMigrationSource.captureCommitted()!!.connection)
        assertEquals(DashboardSelection.OneServer(importedId), app.container.dashboardNavigation.capture().selection)
    }

    @Test fun incompleteActualBindingSetStaysInLocalRecoveryWithoutLegacyOrSavedLanes() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.omittedStep = "presentation"
        app.bootstrap(::seed)
        val graph = app.container
        assertTrue(graph.startupState is StartupMigrationState.RecoveryRequired)
        assertFalse(graph.serverOwnedEntryPointsEnabled)
        assertTrue(graph.startupState !is StartupMigrationState.Dormant)
        assertTrue(runCatching { graph.serverRuntimeManager.all() }.isFailure)
        assertNotNull(graph.legacyMigrationSource.captureCommitted()!!.connection)
        assertNull(graph.dashboardNavigation.capture().initializationId)
        val main = Robolectric.buildActivity(com.lateapex.collie.ui.DashboardActivity::class.java).create().get()
        assertFalse(ActivityServerDestination.retain(main, graph).hasLane)
        val root = main.findViewById<android.widget.FrameLayout>(android.R.id.content)
        assertTrue(root.getChildAt(0) is android.widget.ScrollView)
        assertTrue(text(root).contains(main.getString(R.string.startup_storage_recovery_title)))
        assertTrue(text(root).contains(main.getString(R.string.startup_storage_recovery_retry)))
        assertTrue(text(root).contains(main.getString(R.string.startup_storage_recovery_settings)))
        assertTrue(text(root).contains(main.getString(R.string.startup_storage_recovery_updates)))
        assertFalse(text(root).contains(main.getString(R.string.ms029_servers_title)))
        fun buttons(view: android.view.View): List<android.widget.Button> = when (view) {
            is android.widget.Button -> listOf(view)
            is android.view.ViewGroup -> (0 until view.childCount).flatMap { buttons(view.getChildAt(it)) }
            else -> emptyList()
        }
        val retry = buttons(root).single { it.text == main.getString(R.string.startup_storage_recovery_retry) }
        assertTrue(retry.performClick())
        assertFalse(retry.isEnabled)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (!retry.isEnabled && System.nanoTime() < deadline) {
            org.robolectric.Shadows.shadowOf(main.mainLooper).idle()
            Thread.sleep(5)
        }
        assertTrue(retry.isEnabled)
        assertTrue(app.container.startupState is StartupMigrationState.RecoveryRequired)
        assertFalse(app.container.serverOwnedEntryPointsEnabled)
        main.finish()
    }

    @Test fun importedSavedChatActivityReadsAndResolvesItsRouteQualifiedOriginalUnknownReceipt() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        val address = PaneAddress(Scope(), "fixture-pane")
        val requestId = UUID.randomUUID().toString()
        val body = """{"requestId":"$requestId","turnId":"turn","text":"private original fixture"}"""
        lateinit var journalOwner: DurableIntentOwner
        app.bootstrap { graph ->
            seed(graph)
            val connection = graph.legacyMigrationSource.captureCommitted()!!.connection!!
            journalOwner = DurableIntentOwner.from(connection, address)
            assertTrue(DurableIntentJournal(app, app.cipher).reserve(journalOwner, "send", requestId, body))
        }
        val record = app.container.serverRegistry.capture().records.single()
        val intent = ServerNavigationEnvelope(record.serverId,
            NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = address.paneId), record.credentialIncarnationId)
            .putOn(Intent(app, DurableChatActivity::class.java))
        // CREATED keeps the polling coroutine below STARTED: the test performs no HTTP requests.
        val controller = Robolectric.buildActivity(DurableChatActivity::class.java, intent).create()
        val activity = controller.get()
        val destination = ActivityServerDestination.retain(activity, app.container)
        val actor = destination.repository.readContext(address.scope, address.paneId)!!
        invoke(activity, "recoverJournal", actor)
        val recovered = field(activity, "recoveredIntent") as DurableIntentRecord
        assertEquals(record.serverId, recovered.savedServerRoute!!.serverId)
        assertEquals(requestId, recovered.requestId)
        assertEquals(body, recovered.requestJson)
        assertFalse(field(activity, "journalUnreadable") as Boolean)
        activity.javaClass.getDeclaredMethod("settled", ScopedReadContext::class.java, DurableIntentRecord::class.java)
            .apply { isAccessible = true }.invoke(activity, actor, recovered)
        assertNull(field(activity, "recoveredIntent"))
        val journal = DurableIntentJournal(app, app.cipher)
        assertEquals(DurableIntentJournal.Lookup.Empty, journal.read(actor.savedServerCustodyRoute()!!, journalOwner))
        val nextId = UUID.randomUUID().toString()
        val nextBody = """{"requestId":"$nextId","turnId":"turn","text":"new routed fixture"}"""
        val reserved = activity.javaClass.getDeclaredMethod("reserveJournal", ScopedReadContext::class.java,
            String::class.java, String::class.java, String::class.java).apply { isAccessible = true }
            .invoke(activity, actor, "send", nextId, nextBody)
        assertEquals(true, reserved)
        val nextRecord = (journal.read(actor.savedServerCustodyRoute()!!, journalOwner) as DurableIntentJournal.Lookup.Pending).record
        assertEquals(nextId, nextRecord.requestId)
        destination.repository.selectSubject(Scope("changed-host"), "changed-pane")
        assertEquals(false, activity.javaClass.getDeclaredMethod("clearJournal", ScopedReadContext::class.java, DurableIntentRecord::class.java)
            .apply { isAccessible = true }.invoke(activity, actor, nextRecord))
        assertEquals(nextId, (journal.read(actor.savedServerCustodyRoute()!!, journalOwner) as DurableIntentJournal.Lookup.Pending).record.requestId)
        controller.destroy()
    }

    @Test fun heldChatResolveListenersCannotAcknowledgeNewUnknownOrSurviveStop() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        val address = PaneAddress(Scope(), "fixture-pane")
        val firstId = UUID.randomUUID().toString()
        fun body(id: String) = """{"requestId":"$id","turnId":"turn","text":"held modal fixture"}"""
        lateinit var owner: DurableIntentOwner
        app.bootstrap { graph ->
            seed(graph)
            owner = DurableIntentOwner.from(graph.legacyMigrationSource.captureCommitted()!!.connection!!, address)
            assertTrue(DurableIntentJournal(app, app.cipher).reserve(owner, "send", firstId, body(firstId)))
        }
        val record = app.container.serverRegistry.capture().records.single()
        val intent = ServerNavigationEnvelope(record.serverId,
            NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = address.paneId), record.credentialIncarnationId)
            .putOn(Intent(app, DurableChatActivity::class.java))
        val controller = Robolectric.buildActivity(DurableChatActivity::class.java, intent).create()
        val activity = controller.get()
        val lane = ActivityServerDestination.retain(activity, app.container)
        val actor = lane.repository.readContext(address.scope, address.paneId)!!
        // Retain real actor/store/dialog behavior while keeping the polling loop inert and local.
        setField(activity, "originalActor", null)
        controller.start().resume()
        setField(activity, "currentActor", actor)
        setField(activity, "liveReadReady", true)
        invoke(activity, "recoverJournal", actor)
        fun open(): androidx.appcompat.app.AlertDialog {
            activity.javaClass.getDeclaredMethod("showResolutionDialog").apply { isAccessible = true }.invoke(activity)
            return field(activity, "resolutionDialog") as androidx.appcompat.app.AlertDialog
        }
        fun heldPositive(dialog: androidx.appcompat.app.AlertDialog): android.content.DialogInterface.OnClickListener {
            val alert = field(dialog, "mAlert")!!
            return (field(alert, "mButtonPositiveMessage") as android.os.Message).obj as android.content.DialogInterface.OnClickListener
        }
        val firstDialog = open()
        val firstListener = heldPositive(firstDialog)
        assertSame(firstDialog, open()) // One tracked confirmation at a time.
        firstListener.onClick(firstDialog, android.content.DialogInterface.BUTTON_POSITIVE)
        firstDialog.dismiss()
        val journal = DurableIntentJournal(app, app.cipher)
        val route = actor.savedServerCustodyRoute()!!
        assertEquals(DurableIntentJournal.Lookup.Empty, journal.read(route, owner))
        val nextId = UUID.randomUUID().toString()
        assertTrue(journal.reserve(route, owner, "send", nextId, body(nextId)))
        invoke(activity, "recoverJournal", actor)
        firstListener.onClick(firstDialog, android.content.DialogInterface.BUTTON_POSITIVE)
        assertEquals(nextId, (journal.read(route, owner) as DurableIntentJournal.Lookup.Pending).record.requestId)
        val stoppedDialog = open()
        val stoppedListener = heldPositive(stoppedDialog)
        controller.pause().stop()
        assertFalse(stoppedDialog.isShowing)
        assertNull(field(activity, "resolutionCapture"))
        assertFalse(text(stoppedDialog.window!!.decorView).contains("fixture phone"))
        controller.restart().start().resume()
        setField(activity, "currentActor", actor)
        setField(activity, "liveReadReady", true)
        stoppedListener.onClick(stoppedDialog, android.content.DialogInterface.BUTTON_POSITIVE)
        assertEquals(nextId, (journal.read(route, owner) as DurableIntentJournal.Lookup.Pending).record.requestId)
        controller.pause().stop().destroy()
    }

    private fun seed(graph: AppContainer) {
        graph.legacyMigrationSource.save(Connection(OriginValidator().requireValid("https://startup-app.fixture/mount/"), "fixture phone", "fixture-token"))
    }
    private fun text(view: android.view.View): String = when (view) {
        is android.widget.TextView -> view.text.toString()
        is android.view.ViewGroup -> (0 until view.childCount).joinToString(" ") { text(view.getChildAt(it)) }
        else -> ""
    }
    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
    private fun setField(target: Any, name: String, value: Any?) { target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value) }
    private fun invoke(activity: DurableChatActivity, name: String, actor: ScopedReadContext, requestId: String? = null): Any? {
        val types = if (requestId == null) arrayOf(ScopedReadContext::class.java) else arrayOf(ScopedReadContext::class.java, String::class.java)
        val args = if (requestId == null) arrayOf<Any>(actor) else arrayOf<Any>(actor, requestId)
        return activity.javaClass.getDeclaredMethod(name, *types).apply { isAccessible = true }.invoke(activity, *args)
    }
}

/** Deferred startup lets each test install its controlled source/cipher before production onCreate. */
class ControlledStartupApplication : CollieApplication() {
    val cipher: SecretCipher = object : SecretCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 19).toByte() }, "AES")
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key); CipherEnvelope(iv, doFinal(plaintext))
        }
        override fun decrypt(envelope: CipherEnvelope): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv)); doFinal(envelope.ciphertext)
        }
    }
    val failLaunchOnce = AtomicBoolean(false)
    var omittedStep: String? = null
    /** Optional controlled clean HTTP base for UI integration fixtures; unset in existing tests. */
    internal var httpClientOverride: okhttp3.OkHttpClient? = null
    internal var lastStepIds = emptyList<String>()
    private var seed: ((AppContainer) -> Unit)? = null
    private var seeded = false
    private var bootstrapped = false
    private val storageName = "startup-integration-${UUID.randomUUID()}"
    override fun getNoBackupFilesDir(): File = File(super.getNoBackupFilesDir(), storageName).apply { mkdirs() }
    override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
        super.getSharedPreferences("$storageName-$name", mode)
    override fun onCreate() = Unit
    internal fun bootstrap(seed: (AppContainer) -> Unit) {
        check(!bootstrapped); bootstrapped = true; this.seed = seed
        super.onCreate()
    }
    override fun createContainer(): AppContainer = httpClientOverride?.let { AppContainer(this, cipher, it) }
        ?: AppContainer(this, cipher)
    override fun initializeServerStartup(container: AppContainer) {
        if (!seeded) { seeded = true; seed?.invoke(container); seed = null }
        if (failLaunchOnce.get()) container.launchIntentStore.startupMigrationStateForTesting.beforeCommitForTesting = {
            if (failLaunchOnce.getAndSet(false)) error("controlled transient launch journal failure")
        }
        val steps = buildStartupMigrationSteps(container).filterNot { it.id == omittedStep }
        lastStepIds = steps.map { it.id }
        container.initializeStartupMigration(steps)
    }
}
