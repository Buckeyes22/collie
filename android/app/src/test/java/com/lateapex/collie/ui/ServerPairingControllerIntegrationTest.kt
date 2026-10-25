package com.lateapex.collie.ui

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.R
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.DashboardNavigationStore
import com.lateapex.collie.data.EncryptedServerRegistryStore
import com.lateapex.collie.data.IsolatedServerPairingService
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.data.PairingAttemptMarkerStore
import com.lateapex.collie.data.PairingBootstrapTransport
import com.lateapex.collie.data.PairingNavigationReceipt
import com.lateapex.collie.data.PairingSelectionCompletion
import com.lateapex.collie.data.PairingSelectionResult
import com.lateapex.collie.data.PairingVerificationResult
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.network.PairResult
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** The visible recovery control drives the real encrypted pairing service and exact retry handle. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ServerPairingControllerIntegrationTest {
    @Test fun localSaveFailureShowsOneExplicitRecoveryTapWithoutRepeatingBootstrapPair() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val namespace = "pairing-controller-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getNoBackupFilesDir(): File = File(base.noBackupFilesDir, namespace).apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) =
                base.getSharedPreferences("$namespace-$name", mode)
            override fun getApplicationContext(): Context = this
        }
        val cipher = AgentFixtureCipher()
        val validator = OriginValidator()
        val navigation = DashboardNavigationStore(context, cipher).also {
            it.initializeIfAbsent(UUID.randomUUID().toString(), null, Scope())
        }
        val registry = EncryptedServerRegistryStore(context, cipher, Json, validator)
        val markers = PairingAttemptMarkerStore(context, cipher)
        val writes = AtomicInteger()
        val failedReceiptWrite = AtomicInteger()
        markers.beforeCommitForTesting = {
            if (writes.incrementAndGet() == 3 && failedReceiptWrite.compareAndSet(0, 1)) {
                error("controlled prepared-add journal failure")
            }
        }
        val bootstrapCalls = AtomicInteger()
        val service = IsolatedServerPairingService(
            registry = registry,
            markers = markers,
            originValidator = validator,
            bootstrap = PairingBootstrapTransport { _, _, label ->
                bootstrapCalls.incrementAndGet()
                ApiResult.Success(PairResult.Paired("fixture-local-token", label), 200)
            },
            isReady = { true },
            completeSelection = { receipt ->
                when (val result = navigation.select(receipt.expectedNavigationRevision,
                    DashboardSelection.OneServer(receipt.serverId))) {
                    is NavigationMutationResult.Committed -> PairingSelectionResult(
                        PairingSelectionCompletion.ACKNOWLEDGED,
                        PairingNavigationReceipt(receipt.attemptId, receipt.expectedNavigationRevision,
                            result.capture.revision, requireNotNull(result.capture.selection)),
                    )
                    is NavigationMutationResult.Conflict -> PairingSelectionResult(PairingSelectionCompletion.SUPERSEDED)
                }
            },
            verifySaved = { _, _ -> PairingVerificationResult.VERIFIED },
        )
        val activityController = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = activityController.get()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var form: ServerPairingForm? = null
        var saved: com.lateapex.collie.data.PairingSaveResult.Saved? = null
        lateinit var controller: ServerPairingController
        controller = ServerPairingController(
            service = service,
            scope = scope,
            lifecycle = activity.lifecycle,
            originalNavigationRevision = navigation.capture().revision,
            mode = PairingFormMode.Add,
            repairSnapshot = null,
            isReady = { true },
            renderState = { stamp, sequence, state -> form?.render(stamp, sequence, state) },
            onUncertain = { fail("unexpected uncertain pairing") },
            onOpenExisting = { _, _ -> fail("unexpected duplicate") },
            onSaved = { saved = it },
            onClose = {},
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        val view = ServerPairingForm(
            context = activity,
            openerTicket = PairingFormOpenerTicket("controller-integration-opener"),
            mode = PairingFormMode.Add,
            callbacks = controller,
            originValidator = validator,
            limits = service.limits.let {
                PairingFormLimits(it.maxOriginCharacters, it.maxFriendlyNameCharacters,
                    it.maxDeviceLabelCharacters, it.maxPairingCodeCharacters)
            },
        )
        form = view
        val host = ServerPairingFormHost(activity, activity.lifecycle, view)
        host.attach()
        activity.setContentView(view)
        try {
            view.findViewWithTag<EditText>("server-name").setText("Local fixture")
            view.findViewWithTag<EditText>("server-origin").setText("https://pair.fixture/collie/")
            view.findViewWithTag<EditText>("device-label").setText("phone")
            view.findViewWithTag<EditText>("pairing-code").setText("one-time-code")
            view.findViewWithTag<MaterialButton>("submit").performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, bootstrapCalls.get())
            assertEquals(1, failedReceiptWrite.get())
            val recovery = requireNotNull(view.findViewWithTag<MaterialButton>("recovery")) {
                "real local failure must expose the recovery button"
            }
            assertEquals(activity.getString(R.string.server_pairing_local_save_failed),
                view.findViewWithTag<android.widget.TextView>("status").text.toString())

            markers.beforeCommitForTesting = { writes.incrementAndGet() }
            recovery.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("explicit local recovery must not replay remote pairing", 1, bootstrapCalls.get())
            val row = registry.capture().records.single()
            assertEquals("Local fixture", row.savedServer.friendlyName)
            assertEquals("phone", row.connection?.label)
            assertEquals(row.credentialIncarnationId, saved?.credentialIncarnation)
            assertNotNull(saved?.navigationReceipt)
            assertTrue(markers.snapshot().isEmpty())
            assertEquals(DashboardSelection.OneServer(row.serverId), navigation.capture().selection)
        } finally {
            host.close()
            controller.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            activityController.pause().stop().destroy()
            context.noBackupFilesDir.deleteRecursively()
        }
    }
}
