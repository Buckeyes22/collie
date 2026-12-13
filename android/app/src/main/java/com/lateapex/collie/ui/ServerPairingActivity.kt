package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.RepairPairingSnapshot
import com.lateapex.collie.data.PairingNavigationReceipt
import com.lateapex.collie.data.PairingSaveResult
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator

/** Isolated native Add/re-pair presentation. Its Intent carries only inert route provenance. */
class ServerPairingActivity : AppCompatActivity() {
    private val app get() = application as CollieApplication
    private var form: ServerPairingForm? = null
    private var formHost: ServerPairingFormHost? = null
    private var controller: ServerPairingController? = null
    private var repairSnapshot: RepairPairingSnapshot? = null
    private var launch: PairingLaunch? = null
    private var presentationWasOpened = false
    private var reopenAfterStop = false
    private var activityStarted = false
    private var reviewEpoch = 0L
    private var reviewRoot: FrameLayout? = null
    private var reviewMarkers: List<com.lateapex.collie.data.PairingAttemptMarker> = emptyList()
    private var reviewSensitiveViews: List<TextView> = emptyList()
    private var reviewButtons: List<MaterialButton> = emptyList()
    private var importAdmission: ImportAdmission? = null
    private var importRegistryObserver: AutoCloseable? = null
    private var importOwnerRetirements = emptyList<AutoCloseable>()
    private var importCommitInProgress: PairingFormActionStamp? = null
    private var savedAdmission: SavedAdmission? = null
    private var importRegistryChangedDuringCommit = false
    private var importAdmissionInvalid = false
    private var importedFlow = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val requested = parseLaunch(intent)
        val imported = if (requested?.importTicketId != null) {
            LinkImportHandoff.consumePairingContinuation(
                requested.importTicketId,
                taskId,
                requested.route(),
                app,
            )
        } else null
        intent.removeExtra(EXTRA_IMPORT_TICKET)
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        if (requested == null || requested.importTicketId != null && imported == null) {
            showUnavailable()
            return
        }
        launch = requested
        importedFlow = imported != null
        if (imported != null) {
            importAdmission = ImportAdmission(imported.owner, imported.origin, imported.taskId, imported.route)
            observeImportedOwner()
        }
        openPresentation(requested, imported)
    }

    private fun openPresentation(requested: PairingLaunch, imported: LinkImportHandoff.PairingPayload? = null) {
        if (isFinishing || isDestroyed) return
        val container = app.container
        if (!container.savedServerManagementEnabled || !originalImportAdmissionOpen()) {
            showUnavailable()
            return
        }
        val service = try { container.serverPairingService } catch (_: Exception) {
            showUnavailable()
            return
        }
        // The external-link grammar is intentionally broader than the pairing service's input
        // bound. Validate the complete imported value before EditText's LengthFilter can clip it
        // into a different server origin while retaining the reviewed one-time code.
        if (imported != null && (imported.origin.value.length > service.limits.maxOriginCharacters ||
                imported.code?.length?.let { it > service.limits.maxPairingCodeCharacters } == true)) {
            closeCustodyObservers()
            importAdmission?.owner?.release(); importAdmission = null
            importedFlow = false
            showUnavailable()
            return
        }
        if (requested.mode is PairingFormMode.Repair) {
            val repair = requested.mode as PairingFormMode.Repair
            val expectedCredentialRevision = requested.expectedCredentialRevision
            if (expectedCredentialRevision == null) {
                showUnavailable()
                return
            }
            repairSnapshot = try {
                service.captureRepair(repair.serverId, expectedCredentialRevision,
                    requested.expectedCredentialIncarnation)
            } catch (_: Exception) { null }
            if (repairSnapshot == null) {
                showUnavailable()
                return
            }
        }
        val markers = try {
            service.uncertainAttempts()
        } catch (_: Exception) {
            showUnavailable()
            return
        }
        presentationWasOpened = true
        if (markers.isNotEmpty()) showUncertaintyReview(markers, requested, service)
        else showForm(requested, service, imported?.origin?.value, imported?.code)
        // Do not retain the payload (which may contain the pairing code) on the Activity.
    }

    private fun showForm(
        requested: PairingLaunch,
        service: com.lateapex.collie.data.IsolatedServerPairingService,
        initialOrigin: String? = null,
        initialCode: String? = null,
    ) {
        if (!app.container.savedServerManagementEnabled || !originalImportAdmissionOpen() || isFinishing || isDestroyed) return
        disarmReview()
        val navigationRevision = requested.navigationRevision
        val capturedRepairSnapshot: RepairPairingSnapshot? = repairSnapshot
        if (requested.mode is PairingFormMode.Repair && capturedRepairSnapshot == null) {
            showUnavailable()
            return
        }
        val opener = PairingFormOpenerTicket(java.util.UUID.randomUUID().toString())
        var currentForm: ServerPairingForm? = null
        lateinit var pairingController: ServerPairingController
        pairingController = ServerPairingController(
            service = service,
            scope = lifecycleScope,
            lifecycle = lifecycle,
            originalNavigationRevision = navigationRevision,
            mode = requested.mode,
            repairSnapshot = capturedRepairSnapshot,
            isReady = { app.container.savedServerManagementEnabled },
            isOriginalAdmissionOpen = ::originalImportAdmissionOpen,
            renderState = { stamp, sequence, state ->
                if (state is PairingFormState.Failed && importRegistryChangedDuringCommit) {
                    importAdmission?.let(::invalidateImportedPresentation)
                }
                currentForm?.render(stamp, sequence, state)
            },
            onUncertain = { marker ->
                formHost?.close()
                formHost = null
                form = null
                controller?.close()
                controller = null
                showUncertaintyReview(listOf(marker), requested, service)
            },
            onOpenExisting = { _, serverId ->
                setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT_KIND, RESULT_OPEN_SERVER)
                    .putExtra(EXTRA_RESULT_SERVER_ID, serverId.value))
                finish()
            },
            onSaved = { saved ->
                if (controller !== pairingController || !savedAdmissionCurrent(saved)) return@ServerPairingController
                setResult(RESULT_OK, savedResultIntent(saved))
            },
            onClose = { finish() },
            onCommitStarted = { stamp ->
                if (controller === pairingController && originalImportAdmissionOpen()) {
                    importCommitInProgress = stamp
                    importRegistryChangedDuringCommit = false
                }
            },
            onCommitReturned = { stamp, result ->
                if (controller === pairingController && importCommitInProgress == stamp) {
                    // Transfer only this exact operation's committed credential before verify can
                    // suspend. Original-request admission is never reused for another attempt.
                    if (result is PairingSaveResult.Saved) acceptOwnedSave(pairingController, stamp, result)
                    importCommitInProgress = null
                    if (result !is PairingSaveResult.Saved && importRegistryChangedDuringCommit) {
                        importAdmission?.let(::invalidateImportedPresentation)
                    }
                }
            },
            isSavedAdmissionOpen = { stamp, saved ->
                controller === pairingController && savedAdmission?.stamp == stamp && savedAdmissionCurrent(saved)
            },
        )
        controller = pairingController
        val display = capturedRepairSnapshot?.let { RepairDisplay(it.friendlyName, it.origin) }
        val formView = ServerPairingForm(
            context = this,
            openerTicket = opener,
            mode = requested.mode,
            callbacks = pairingController,
            originValidator = OriginValidator(),
            limits = service.limits.toFormLimits(),
            repairDisplay = display,
            initialOrigin = if (requested.mode == PairingFormMode.Add) initialOrigin else null,
            initialPairingCode = initialCode,
            onImportedOriginEdited = {
                if (controller === pairingController) transitionToManualCandidate(pairingController)
            },
        )
        currentForm = formView
        form = formView
        val host = ServerPairingFormHost(this, lifecycle, formView)
        formHost = host
        host.attach()
        // ScrollView uses its full height when revealing a focused descendant. Keep
        // the keyboard and system bars outside that viewport, including at large font sizes.
        setSafeContentView(FrameLayout(this).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            addView(formView)
        })
    }

    private fun showUncertaintyReview(
        markers: List<com.lateapex.collie.data.PairingAttemptMarker>,
        requested: PairingLaunch,
        service: com.lateapex.collie.data.IsolatedServerPairingService,
        failedAttemptId: String? = null,
    ) {
        disarmReview()
        val epoch = reviewEpoch
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val scroll = ScrollView(this).apply { addView(body) }
        val root = FrameLayout(this).apply { addView(scroll) }
        body.addView(TextView(this).apply {
            setText(R.string.server_pairing_prior_attempt_title)
            textSize = 22f
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        }, row())
        body.addView(TextView(this).apply {
            setText(R.string.server_pairing_prior_attempt_explanation)
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, row())
        val sensitive = mutableListOf<TextView>()
        val buttons = mutableListOf<MaterialButton>()
        markers.forEach { marker ->
            val markerLabel = TextView(this).apply {
                val status = getString(when (marker.phase) {
                    com.lateapex.collie.data.PairingAttemptMarker.Phase.REMOTE_PAIRED -> R.string.server_pairing_prior_attempt_remote_paired
                    com.lateapex.collie.data.PairingAttemptMarker.Phase.PREPARED_ADD -> R.string.server_pairing_prior_attempt_prepared_add
                    com.lateapex.collie.data.PairingAttemptMarker.Phase.LOCAL_COMMITTED -> R.string.server_pairing_prior_attempt_local_committed
                    else -> R.string.server_pairing_prior_attempt_dispatched
                })
                text = "${marker.origin}\n$status"
                contentDescription = getString(R.string.server_pairing_uncertain_origin, marker.origin) + ". " + status
                sensitive += this
            }
            body.addView(markerLabel, row())
            if (failedAttemptId == marker.attemptId) body.addView(TextView(this).apply {
                setText(R.string.server_pairing_uncertain_ack_failed)
                accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, row())
            body.addView(MaterialButton(this).apply {
                setText(R.string.server_pairing_review_acknowledge)
                buttons += this
                setOnClickListener {
                    if (!isCurrentReview(root, epoch, marker)) return@setOnClickListener
                    isEnabled = false
                    val acknowledged = try { service.acknowledgeUncertain(marker) } catch (_: Exception) { false }
                    if (!isCurrentReview(root, epoch, marker)) return@setOnClickListener
                    if (!app.container.savedServerManagementEnabled) {
                        showUnavailable()
                    } else if (!acknowledged) {
                        val current = try { service.uncertainAttempts() } catch (_: Exception) { null }
                        if (current == null) showUnavailable()
                        else if (current.isEmpty()) showForm(requested, service)
                        else showUncertaintyReview(current, requested, service, marker.attemptId)
                    } else {
                        val remaining = try { service.uncertainAttempts() } catch (_: Exception) { null }
                        if (remaining == null) showUnavailable()
                        else if (remaining.isEmpty()) showForm(requested, service)
                        else showUncertaintyReview(remaining, requested, service)
                    }
                }
            }, row())
        }
        body.addView(MaterialButton(this).apply {
            setText(R.string.server_pairing_cancel)
            buttons += this
            setOnClickListener { if (isCurrentReview(root, epoch)) finish() }
        }, row())
        reviewRoot = root
        reviewMarkers = markers.toList()
        reviewSensitiveViews = sensitive
        reviewButtons = buttons
        setSafeContentView(root)
    }

    private fun isCurrentReview(
        root: FrameLayout,
        epoch: Long,
        marker: com.lateapex.collie.data.PairingAttemptMarker? = null,
    ): Boolean = activityStarted && !isFinishing && !isDestroyed && reviewRoot === root &&
        reviewEpoch == epoch && (marker == null || reviewMarkers.any { it === marker }) &&
        root.parent === findViewById<ViewGroup>(android.R.id.content)

    private fun disarmReview() {
        reviewEpoch++
        reviewButtons.forEach { it.setOnClickListener(null); it.isEnabled = false }
        reviewSensitiveViews.forEach { it.text = ""; it.contentDescription = null }
        reviewRoot = null
        reviewMarkers = emptyList()
        reviewSensitiveViews = emptyList()
        reviewButtons = emptyList()
    }

    private fun showUnavailable() {
        disarmReview()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        root.addView(TextView(this).apply {
            setText(R.string.server_pairing_failure_unavailable)
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, row())
        root.addView(MaterialButton(this).apply {
            setText(R.string.server_pairing_cancel)
            setOnClickListener { finish() }
        }, row())
        setSafeContentView(root)
    }

    private fun closeCustodyObservers() {
        importRegistryObserver?.close(); importRegistryObserver = null
        val original = importOwnerRetirements
        importOwnerRetirements = emptyList()
        original.forEach { it.close() }
    }

    private fun observeImportedOwner() {
        closeCustodyObservers()
        val original = importAdmission
        val saved = savedAdmission
        try {
            if (original != null) {
                val registrations = original.owner.observeRetirement(app) {
                    // Retirement is outside publication locks; ACK the exact original private
                    // copies on Main. Commit and recovery use only their own guarded stamp.
                    withMainCustodyAck {
                        if (importAdmission !== original || importAdmissionInvalid) return@withMainCustodyAck
                        if (importCommitInProgress != null) importRegistryChangedDuringCommit = true
                        else invalidateImportedPresentation(original)
                    }
                }
                if (importAdmission === original && !importAdmissionInvalid) importOwnerRetirements = registrations
                else registrations.forEach { it.close() }
            } else if (saved != null) {
                val registration = app.container.serverRegistry.observe {
                    withMainCustodyAck {
                        if (savedAdmission === saved && !importAdmissionInvalid && !savedAdmissionCurrent(saved.saved)) {
                            invalidateSavedPresentation(saved)
                        }
                    }
                }
                if (savedAdmission === saved && !importAdmissionInvalid) importRegistryObserver = registration
                else registration.close()
            }
        } catch (_: Exception) {
            original?.let(::invalidateImportedPresentation)
            saved?.let(::invalidateSavedPresentation)
        }
    }

    private fun originalImportAdmissionOpen(): Boolean {
        if (savedAdmission != null) return false
        val admission = importAdmission ?: return !importAdmissionInvalid
        return !importAdmissionInvalid && admission.owner.current(app, admission.taskId)
    }

    /** An edit is an explicit abandonment of the reviewed URL and all of its imported custody. */
    private fun transitionToManualCandidate(expected: ServerPairingController) {
        val admission = importAdmission ?: return
        if (admission.route !is LinkImportHandoff.PairingRoute.Add || !originalImportAdmissionOpen()) {
            invalidateImportedPresentation(admission)
            return
        }
        expected.invalidateCandidate()
        closeCustodyObservers()
        importAdmission = null
        admission.owner.release()
        importCommitInProgress = null
        importRegistryChangedDuringCommit = false
        // The new manual generation retains only the original inert navigation CAS revision.
        // importedFlow stays true so stopping still permanently closes this imported presentation.
    }

    private fun invalidateImportedPresentation(expected: ImportAdmission) {
        if (importAdmission !== expected || importAdmissionInvalid) return
        importAdmissionInvalid = true
        retirePairingPresentation()
        expected.owner.release()
    }

    private fun invalidateSavedPresentation(expected: SavedAdmission) {
        if (savedAdmission !== expected || importAdmissionInvalid) return
        importAdmissionInvalid = true
        retirePairingPresentation()
    }

    private fun retirePairingPresentation() {
        setResult(RESULT_CANCELED)
        formHost?.close(); formHost = null
        controller?.close(); controller = null
        form = null
        savedAdmission = null
        closeCustodyObservers()
        if (!isFinishing && !isDestroyed) {
            if (activityStarted) showUnavailable() else finish()
        }
    }

    /** Only the exact Saved returned inside this controller's original commit guard may transfer custody. */
    private fun acceptOwnedSave(
        expectedController: ServerPairingController,
        stamp: PairingFormActionStamp,
        saved: PairingSaveResult.Saved,
    ) {
        val admission = importAdmission
        val repair = launch?.mode as? PairingFormMode.Repair
        val expectedRevision = if (repair == null) 0L else
            runCatching { Math.addExact(requireNotNull(repairSnapshot).witness.credentialRevision, 1L) }.getOrNull()
        val row = runCatching { app.container.serverRegistry.find(saved.serverId) }.getOrNull()
        val exact = !importAdmissionInvalid && controller === expectedController && expectedRevision != null &&
            row != null && row.serverId == saved.serverId && row.credentialRevision == expectedRevision &&
            row.credentialIncarnationId == saved.credentialIncarnation && row.activeConnection != null &&
            (repair == null || repair.serverId == saved.serverId) &&
            (admission == null || admission.route !is LinkImportHandoff.PairingRoute.Repair || row.normalizedBaseUrl == admission.origin)
        if (!exact) {
            if (admission != null) invalidateImportedPresentation(admission)
            else { importAdmissionInvalid = true; retirePairingPresentation() }
            return
        }
        val committed = requireNotNull(row)
        savedAdmission = SavedAdmission(stamp, saved, com.lateapex.collie.data.ServerConnectionWitness(
            committed.serverId, committed.credentialRevision, committed.credentialIncarnationId, committed.connection))
        closeCustodyObservers()
        importAdmission = null
        admission?.owner?.release()
        importRegistryChangedDuringCommit = false
        importCommitInProgress = null
        observeImportedOwner()
    }

    private fun savedAdmissionCurrent(saved: PairingSaveResult.Saved): Boolean {
        val admission = savedAdmission ?: return false
        if (importAdmissionInvalid || admission.saved != saved) return false
        val row = runCatching { app.container.serverRegistry.find(saved.serverId) }.getOrNull() ?: return false
        val witness = admission.witness
        return row.serverId == witness.serverId && row.credentialRevision == witness.credentialRevision &&
            row.credentialIncarnationId == witness.credentialIncarnationId && row.connection === witness.connection
    }

    private fun row() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = (12 * resources.displayMetrics.density).toInt()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.clear()
    }

    override fun onStart() {
        activityStarted = true
        super.onStart()
        if (reopenAfterStop) {
            reopenAfterStop = false
            launch?.let(::openPresentation)
        }
    }

    override fun onStop() {
        activityStarted = false
        reopenAfterStop = !importedFlow && presentationWasOpened && launch != null
        disarmReview()
        formHost?.close()
        controller?.close()
        form = null
        formHost = null
        controller = null
        repairSnapshot = null
        savedAdmission = null
        closeCustodyObservers()
        if (importedFlow) {
            closeCustodyObservers()
            importAdmission?.owner?.release()
            importAdmission = null
            importAdmissionInvalid = true
            finish()
        }
        super.onStop()
    }

    override fun onDestroy() {
        formHost?.close()
        controller?.close()
        form = null
        formHost = null
        controller = null
        repairSnapshot = null
        closeCustodyObservers()
        importAdmission?.owner?.release(); importAdmission = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MODE = "com.lateapex.collie.server_pairing.mode"
        const val EXTRA_SERVER_ID = "com.lateapex.collie.server_pairing.server_id"
        const val EXTRA_NAVIGATION_REVISION = "com.lateapex.collie.server_pairing.navigation_revision"
        const val EXTRA_EXPECTED_CREDENTIAL_REVISION = "com.lateapex.collie.server_pairing.expected_credential_revision"
        const val EXTRA_EXPECTED_CREDENTIAL_INCARNATION = "com.lateapex.collie.server_pairing.expected_credential_incarnation"
        const val EXTRA_IMPORT_TICKET = "com.lateapex.collie.server_pairing.import_ticket"
        const val EXTRA_RESULT_KIND = "com.lateapex.collie.server_pairing.result"
        const val EXTRA_RESULT_SERVER_ID = "com.lateapex.collie.server_pairing.result_server_id"
        const val EXTRA_RESULT_CREDENTIAL_INCARNATION = "com.lateapex.collie.server_pairing.result_credential_incarnation"
        const val EXTRA_RESULT_NAVIGATION_ATTEMPT_ID = "com.lateapex.collie.server_pairing.result_navigation_attempt_id"
        const val EXTRA_RESULT_NAVIGATION_EXPECTED_REVISION = "com.lateapex.collie.server_pairing.result_navigation_expected_revision"
        const val EXTRA_RESULT_NAVIGATION_COMMITTED_REVISION = "com.lateapex.collie.server_pairing.result_navigation_committed_revision"
        const val EXTRA_RESULT_NAVIGATION_SELECTION_KIND = "com.lateapex.collie.server_pairing.result_navigation_selection_kind"
        const val EXTRA_RESULT_NAVIGATION_SELECTION_SERVER_ID = "com.lateapex.collie.server_pairing.result_navigation_selection_server_id"
        const val RESULT_OPEN_SERVER = "open-server"
        const val RESULT_SAVED_SERVER = "saved-server"
        private const val MODE_ADD = "add"
        private const val MODE_REPAIR = "repair"
        private const val SELECTION_ALL = "all"
        private const val SELECTION_ONE = "one"

        fun parseResult(intent: Intent?): ServerPairingActivityResult? {
            return try {
                val value = requireNotNull(intent)
                if (value.data != null || value.clipData != null || value.selector != null || value.action != null ||
                    !value.categories.isNullOrEmpty()) return null
                val extras = value.extras ?: return null
                val keys = extras.keySet()
                val kind = value.getStringExtra(EXTRA_RESULT_KIND) ?: return null
                val id = ServerId.parse(requireNotNull(value.getStringExtra(EXTRA_RESULT_SERVER_ID)))
                when (kind) {
                RESULT_OPEN_SERVER -> {
                    if (keys != setOf(EXTRA_RESULT_KIND, EXTRA_RESULT_SERVER_ID)) return null
                    ServerPairingActivityResult(kind, id, null, null)
                }
                RESULT_SAVED_SERVER -> {
                    val incarnation = requireNotNull(value.getStringExtra(EXTRA_RESULT_CREDENTIAL_INCARNATION))
                    if (java.util.UUID.fromString(incarnation).toString() != incarnation) return null
                    val receiptKeys = setOf(EXTRA_RESULT_NAVIGATION_ATTEMPT_ID,
                        EXTRA_RESULT_NAVIGATION_EXPECTED_REVISION, EXTRA_RESULT_NAVIGATION_COMMITTED_REVISION,
                        EXTRA_RESULT_NAVIGATION_SELECTION_KIND)
                    val baseKeys = setOf(EXTRA_RESULT_KIND, EXTRA_RESULT_SERVER_ID, EXTRA_RESULT_CREDENTIAL_INCARNATION)
                    val hasReceipt = keys.any { it !in baseKeys }
                    if (!hasReceipt && keys != baseKeys) return null
                    if (hasReceipt && (!keys.containsAll(baseKeys + receiptKeys) ||
                            keys.any { it !in baseKeys + receiptKeys + EXTRA_RESULT_NAVIGATION_SELECTION_SERVER_ID })) return null
                    val receipt = if (hasReceipt) {
                        val attemptId = requireNotNull(value.getStringExtra(EXTRA_RESULT_NAVIGATION_ATTEMPT_ID))
                        if (java.util.UUID.fromString(attemptId).toString() != attemptId) return null
                        val expectedRevision = value.getLongExtra(EXTRA_RESULT_NAVIGATION_EXPECTED_REVISION, -1)
                        val committedRevision = value.getLongExtra(EXTRA_RESULT_NAVIGATION_COMMITTED_REVISION, -1)
                        if (expectedRevision < 1 || committedRevision < expectedRevision) return null
                        val selection = when (value.getStringExtra(EXTRA_RESULT_NAVIGATION_SELECTION_KIND)) {
                            SELECTION_ALL -> {
                                if (keys != baseKeys + receiptKeys) return null
                                DashboardSelection.AllServers
                            }
                            SELECTION_ONE -> {
                                if (keys != baseKeys + receiptKeys + EXTRA_RESULT_NAVIGATION_SELECTION_SERVER_ID) return null
                                val selectionId = ServerId.parse(requireNotNull(
                                    value.getStringExtra(EXTRA_RESULT_NAVIGATION_SELECTION_SERVER_ID)))
                                if (selectionId != id) return null
                                DashboardSelection.OneServer(selectionId)
                            }
                            else -> return null
                        }
                        PairingNavigationReceipt(attemptId, expectedRevision, committedRevision, selection)
                    } else null
                    ServerPairingActivityResult(kind, id, incarnation, receipt)
                }
                else -> null
                }
            } catch (_: Exception) { null }
        }

        private fun savedResultIntent(saved: PairingSaveResult.Saved): Intent {
            val intent = Intent().putExtra(EXTRA_RESULT_KIND, RESULT_SAVED_SERVER)
                .putExtra(EXTRA_RESULT_SERVER_ID, saved.serverId.value)
                .putExtra(EXTRA_RESULT_CREDENTIAL_INCARNATION, saved.credentialIncarnation)
            saved.navigationReceipt?.let { receipt ->
                intent.putExtra(EXTRA_RESULT_NAVIGATION_ATTEMPT_ID, receipt.attemptId)
                    .putExtra(EXTRA_RESULT_NAVIGATION_EXPECTED_REVISION, receipt.expectedNavigationRevision)
                    .putExtra(EXTRA_RESULT_NAVIGATION_COMMITTED_REVISION, receipt.committedNavigationRevision)
                when (val selection = receipt.selection) {
                    DashboardSelection.AllServers -> intent.putExtra(EXTRA_RESULT_NAVIGATION_SELECTION_KIND, SELECTION_ALL)
                    is DashboardSelection.OneServer -> intent.putExtra(EXTRA_RESULT_NAVIGATION_SELECTION_KIND, SELECTION_ONE)
                        .putExtra(EXTRA_RESULT_NAVIGATION_SELECTION_SERVER_ID, selection.serverId.value)
                }
            }
            return intent
        }

        fun addIntent(context: Context, originalNavigationRevision: Long): Intent {
            require(originalNavigationRevision >= 1)
            return Intent(context, ServerPairingActivity::class.java)
                .putExtra(EXTRA_MODE, MODE_ADD)
                .putExtra(EXTRA_NAVIGATION_REVISION, originalNavigationRevision)
        }

        fun repairIntent(
            context: Context,
            serverId: ServerId,
            originalNavigationRevision: Long,
            expectedCredentialRevision: Long,
            expectedCredentialIncarnationId: String?,
        ): Intent {
            require(originalNavigationRevision >= 1 && expectedCredentialRevision >= 0)
            require(expectedCredentialIncarnationId == null ||
                java.util.UUID.fromString(expectedCredentialIncarnationId).toString() == expectedCredentialIncarnationId)
            return Intent(context, ServerPairingActivity::class.java)
                .putExtra(EXTRA_MODE, MODE_REPAIR)
                .putExtra(EXTRA_SERVER_ID, serverId.value)
                .putExtra(EXTRA_NAVIGATION_REVISION, originalNavigationRevision)
                .putExtra(EXTRA_EXPECTED_CREDENTIAL_REVISION, expectedCredentialRevision)
                .putExtra(EXTRA_EXPECTED_CREDENTIAL_INCARNATION, expectedCredentialIncarnationId)
        }

        internal fun importedAddIntent(context: Context, launch: LinkImportHandoff.PairingLaunch): Intent {
            val route = launch.route as? LinkImportHandoff.PairingRoute.Add ?: error("Add continuation required")
            return addIntent(context, route.navigationRevision).putExtra(EXTRA_IMPORT_TICKET, launch.ticketId)
        }

        internal fun importedRepairIntent(context: Context, launch: LinkImportHandoff.PairingLaunch): Intent {
            val route = launch.route as? LinkImportHandoff.PairingRoute.Repair ?: error("Repair continuation required")
            return repairIntent(context, route.serverId, route.navigationRevision, route.credentialRevision,
                route.credentialIncarnation).putExtra(EXTRA_IMPORT_TICKET, launch.ticketId)
        }

        private fun parseLaunch(intent: Intent): PairingLaunch? {
            return try {
                if (intent.data != null || intent.clipData != null || intent.selector != null || intent.action != null ||
                    !intent.categories.isNullOrEmpty()) return null
                if (intent.component?.className != ServerPairingActivity::class.java.name) return null
                val revision = intent.getLongExtra(EXTRA_NAVIGATION_REVISION, -1L)
                if (revision < 1) null else {
                    val ticket = intent.getStringExtra(EXTRA_IMPORT_TICKET)
                    if (ticket != null && java.util.UUID.fromString(ticket).toString() != ticket) return null
                    val mode = when (intent.getStringExtra(EXTRA_MODE)) {
                        MODE_ADD -> {
                            val keys = intent.extras?.keySet()
                            if (keys != setOf(EXTRA_MODE, EXTRA_NAVIGATION_REVISION) &&
                                (ticket == null || keys != setOf(EXTRA_MODE, EXTRA_NAVIGATION_REVISION, EXTRA_IMPORT_TICKET))) null
                            else PairingFormMode.Add
                        }
                        MODE_REPAIR -> {
                            val keys = intent.extras?.keySet().orEmpty()
                            val allowed = setOf(EXTRA_MODE, EXTRA_SERVER_ID, EXTRA_NAVIGATION_REVISION,
                                EXTRA_EXPECTED_CREDENTIAL_REVISION, EXTRA_EXPECTED_CREDENTIAL_INCARNATION)
                            if (keys != allowed && (ticket == null || keys != allowed + EXTRA_IMPORT_TICKET)) null else {
                                val extras = requireNotNull(intent.extras)
                                val credentialRevision = intent.getLongExtra(EXTRA_EXPECTED_CREDENTIAL_REVISION, -1)
                                val incarnationRaw = extras.get(EXTRA_EXPECTED_CREDENTIAL_INCARNATION)
                                val incarnation = when (incarnationRaw) {
                                    null -> null
                                    is String -> incarnationRaw
                                    else -> return null
                                }
                                if (credentialRevision < 0 || (incarnation != null &&
                                        java.util.UUID.fromString(incarnation).toString() != incarnation)) return null
                                PairingFormMode.Repair(ServerId.parse(requireNotNull(intent.getStringExtra(EXTRA_SERVER_ID))))
                            }
                        }
                        else -> null
                    }
                    mode?.let {
                        val credentialRevision = if (it is PairingFormMode.Repair)
                            intent.getLongExtra(EXTRA_EXPECTED_CREDENTIAL_REVISION, -1) else null
                        val incarnation = if (it is PairingFormMode.Repair)
                            intent.extras?.get(EXTRA_EXPECTED_CREDENTIAL_INCARNATION) as? String else null
                        PairingLaunch(it, revision, credentialRevision, incarnation, ticket)
                    }
                }
            } catch (_: Exception) { null }
        }
    }
}

data class ServerPairingActivityResult(
    val kind: String,
    val serverId: ServerId,
    val credentialIncarnation: String?,
    val navigationReceipt: PairingNavigationReceipt?,
)

private data class PairingLaunch(
    val mode: PairingFormMode,
    val navigationRevision: Long,
    val expectedCredentialRevision: Long? = null,
    val expectedCredentialIncarnation: String? = null,
    val importTicketId: String? = null,
)

private data class ImportAdmission(
    val owner: LinkImportOwner,
    val origin: com.lateapex.collie.domain.CollieOrigin,
    val taskId: Int,
    val route: LinkImportHandoff.PairingRoute,
)

private fun PairingLaunch.route(): LinkImportHandoff.PairingRoute = when (val current = mode) {
    PairingFormMode.Add -> LinkImportHandoff.PairingRoute.Add(navigationRevision)
    is PairingFormMode.Repair -> LinkImportHandoff.PairingRoute.Repair(
        navigationRevision,
        current.serverId,
        requireNotNull(expectedCredentialRevision),
        expectedCredentialIncarnation,
    )
}

private fun com.lateapex.collie.data.ServerPairingLimits.toFormLimits() = PairingFormLimits(
    maxOriginCharacters = maxOriginCharacters,
    maxFriendlyNameCharacters = maxFriendlyNameCharacters,
    maxDeviceLabelCharacters = maxDeviceLabelCharacters,
    maxPairingCodeCharacters = maxPairingCodeCharacters,
)

private data class SavedAdmission(
    val stamp: PairingFormActionStamp,
    val saved: PairingSaveResult.Saved,
    val witness: com.lateapex.collie.data.ServerConnectionWitness,
)
