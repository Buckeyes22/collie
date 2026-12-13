package com.lateapex.collie.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.VelocityTracker
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.URLSpan
import android.text.method.LinkMovementMethod
import android.widget.EditText
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.core.view.updatePadding
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.content.ContextCompat
import androidx.core.text.PrecomputedTextCompat
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.databinding.ActivityPaneBinding
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.MuxKeyGrammar
import com.lateapex.collie.network.AgentStatus
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ActionResponse
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CreatedPane
import com.lateapex.collie.network.Launcher
import com.lateapex.collie.network.PaneSummary
import com.lateapex.collie.network.TabSummary
import com.lateapex.collie.ui.terminal.AnsiParser
import com.lateapex.collie.ui.terminal.AgentSemanticParser
import com.lateapex.collie.ui.terminal.ClaudeChromeFilter
import com.lateapex.collie.ui.terminal.NativeSemanticModel
import com.lateapex.collie.ui.terminal.NoteState
import com.lateapex.collie.ui.terminal.SemanticKind
import com.lateapex.collie.ui.terminal.SemanticIntent
import com.lateapex.collie.ui.terminal.SemanticSurface
import com.lateapex.collie.ui.terminal.SemanticTerminalProjection
import com.lateapex.collie.ui.terminal.StableTerminalDraft
import com.lateapex.collie.ui.terminal.TerminalComposerSemantics
import com.lateapex.collie.ui.terminal.TerminalColourSpace
import com.lateapex.collie.ui.terminal.TerminalDraft
import com.lateapex.collie.ui.terminal.TerminalLinks
import com.lateapex.collie.ui.terminal.TerminalRenderWindow
import com.lateapex.collie.ui.terminal.TerminalTableRuns
import androidx.annotation.VisibleForTesting
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

class PaneActivity : AppCompatActivity() {
    private var layoutLaunchContext: com.lateapex.collie.data.ScopedReadContext? = null
    private val layoutLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        val moved = result.data?.getStringExtra(LayoutActivity.EXTRA_MOVED_PANE_ID)
        val captured = layoutLaunchContext
        layoutLaunchContext = null
        if (result.resultCode == RESULT_OK && !moved.isNullOrBlank() && moved != address.paneId && captured != null && repository.isCurrent(captured)) {
            lifecycleScope.launch {
                if (!repository.isCurrent(captured)) return@launch
                val fresh = repository.snapshot(address.scope, captured)
                if (!repository.isCurrent(captured)) return@launch
                val matches = (fresh as? ApiResult.Success)?.value?.let { snapshot ->
                    (snapshot.agents + snapshot.shellPanes).filter { it.paneId == moved && it.host == address.scope.host && it.session == address.scope.session }
                }.orEmpty()
                if (matches.size != 1) {
                    Toast.makeText(this@PaneActivity, getString(R.string.pane_layout_moved_refresh), Toast.LENGTH_LONG).show()
                    finish()
                    return@launch
                }
                val pane = matches.single()
                // The new pane ID has a different owner-bound draft and key target. Drop old
                // composition state before opening it so no old-pane input follows the move.
                persistPaneDraft("")
                binding.replyInput.text?.clear()
                paneKeyQueue.clear()
                stableTerminalDraft = null
                takenOverTerminalDraft = null
                analyzedTerminalDraft = null
                noEchoPrompt = null
                analyzedNoEchoPrompt = null
                semanticSurface = null
                analyzedSemanticSurface = null
                val next = destination.putOn(Intent(this@PaneActivity, PaneActivity::class.java).apply {
                    putExtra(EXTRA_PANE_ID, pane.paneId)
                    putExtra(EXTRA_HOST, address.scope.host)
                    putExtra(EXTRA_SESSION, address.scope.session)
                    putExtra(EXTRA_TITLE, pane.paneLabel ?: pane.workspaceLabel)
                    putExtra(EXTRA_AGENT, pane.agent)
                    putExtra(EXTRA_CWD, pane.cwd)
                    putExtra(EXTRA_TAB_LABEL, pane.tabLabel ?: pane.tabId)
                    putExtra(EXTRA_STATUS, pane.status.name.lowercase(Locale.ROOT))
                }, NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = pane.paneId))
                startActivity(next)
                finish()
            }
        }
    }
    private var authorityRegistration: AutoCloseable? = null
    private var draftClearRegistration: AutoCloseable? = null
    private var passwordDraftRegistration: AutoCloseable? = null
    private lateinit var binding: ActivityPaneBinding
    private lateinit var viewModel: PaneViewModel
    private lateinit var address: PaneAddress
    private var isClaudePane = false
    private val keysViewportListener = ViewTreeObserver.OnPreDrawListener { !constrainKeysViewport() }
    private var agentName = ""
    private var semanticSurface: SemanticSurface? = null
    private var noEchoPrompt: String? = null
    private var analyzedPaneRevision: Long? = null
    private var analyzedPaneText: String? = null
    private var analyzedSemanticSurface: SemanticSurface? = null
    private var analyzedNoEchoPrompt: String? = null
    private var analyzedTerminalDraft: TerminalDraft? = null
    private var dismissedNoEchoSignature: String? = null
    private var stableTerminalDraft: TerminalDraft? = null
    private var takenOverTerminalDraft: TerminalDraft? = null
    private val terminalDraftTracker = StableTerminalDraft(SystemClock::uptimeMillis)
    private var renderedRevision: Long? = null
    private var lastRawText = ""
    private var latestRawText = ""
    private var latestRevision: Long? = null
    private var followingOutput = true
    private var suppressScrollTracking = false
    private var terminalUserScrolling = false
    private val clearTerminalUserScrolling = Runnable { terminalUserScrolling = false }
    private var drawer = ComposerDrawer.NONE
    private var directTyping = false
    private var currentState = PaneUiState()
    private var renderedTerminalText: CharSequence = ""
    private var renderedStatusRows: List<String> = emptyList()
    private var bodyOverride: PaneBody? = null
    private var lastBodyReason: PaneBodyReason? = null
    private var showingTranscriptBody = false
    private var lastRenderedState: PaneUiState? = null
    private var pendingAttachment: String? = null
    private var pendingAttachmentLabel: String? = null
    private var pendingAttachmentMime: String? = null
    private var pendingAttachmentBytes: Long? = null
    @Volatile private var documentJob: Job? = null
    /** A thumbnail of the picked image; the chip shows it and the word "Image", never a file name. */
    private var pendingAttachmentThumb: android.graphics.Bitmap? = null
    private var pickedImageThumb: android.graphics.Bitmap? = null
    private val blockMonoTypeface: Typeface by lazy {
        androidx.core.content.res.ResourcesCompat.getFont(this, R.font.collie_mono) ?: Typeface.MONOSPACE
    }
    private var terminalRenderJob: Job? = null
    /** Instance-owned preparation dependency. Default is the actual Android text factory; its
     * captured result still requires the original render-generation/owner checks before drawing. */
    internal var precomputeTerminalText: (CharSequence, PrecomputedTextCompat.Params) -> PrecomputedTextCompat =
        { text, metrics -> PrecomputedTextCompat.create(text, metrics) }
    @Volatile private var terminalRenderGeneration = 0L
    private var pendingTerminalRevision: Long? = null
    // Herdr 0.7.x reports revision 0 for every pane (HERDR_API.md), so revision alone can never
    // tell a changed grid from a repeated one. The rendered/pending TEXT is the change key; the
    // revision rides along for the semantic guards that already compare both.
    private var pendingTerminalText: String? = null
    private var pendingKeyboardFocus: View? = null
    private var findMatches = emptyList<OutputFind.Match>()
    private var findCursor = -1
    private var lastFilesDiscoveryAllowed = false
    private var lastFilesAdmissionReady = false
    private var filesAdmissionGeneration = 0L
    private var printedLinkText: String? = null
    private var printedLinkContext: com.lateapex.collie.data.ScopedReadContext? = null
    private var printedLinkRefs: List<PrintedFileReference> = emptyList()
    private var printedLinkConfirmed: Set<String> = emptySet()
    private var printedLinkGeneration = 0L
    private var printedLinkRoot: String? = null
    private var printedLinkExpiresAt = 0L
    private var terminalOutputContext: com.lateapex.collie.data.ScopedReadContext? = null
    private var retiredOutputFingerprint: Pair<Long?, String>? = null
    private val transcriptLinkBudgetLock = Any()
    private val transcriptLinkPathsConfirmed = linkedSetOf<String>()
    private var transcriptLinkBudgetGeneration = 0L
    private var renderedTerminalBlocks = emptyList<RenderedTerminalBlock>()
    private var zenMode = false
    private var paneActionInFlight = false
    private val confirmHandler = Handler(Looper.getMainLooper())
    private val sendConfirmation = TimedConfirmation<String>(now = SystemClock::uptimeMillis)
    private var pendingDestructiveSend: PendingDestructiveSend? = null
    private var paneDraftKey = ""
    private var paneContentContext: com.lateapex.collie.data.ScopedReadContext? = null
    private var localDraftCustody: com.lateapex.collie.data.LocalDraftCustody? = null
    private var restoringDraft = false
    private var pendingQuickReply: String? = null
    private var pendingReplyAttempt: PendingReplyAttempt? = null
    private var pendingSent: PendingSent? = null
    private var quickReplyObservedSending = false
    private var quickSuccessVisible = false
    private val paneKeyQueue = PaneKeyQueue()
    private val keyQueueDiscardConfirmation = TimedConfirmation<String>(now = SystemClock::uptimeMillis)
    private val keyButtons = linkedMapOf<View, List<String>>()
    private val keyModifierButtons = linkedMapOf<PaneKeyModifier, MaterialButton>()
    private var keyQueueSend: MaterialButton? = null
    private var keyQueueContainer: View? = null
    private var keyQueueChips: LinearLayout? = null
    private var keyBaseInput: EditText? = null
    private var keyPresetSection: View? = null
    private var keyFunctionSection: View? = null
    private var keyPresetToggle: MaterialButton? = null
    private var keyFunctionToggle: MaterialButton? = null
    private var keysSegment = PaneKeysSegment.KEYS
    private var pendingDangerPreset: String? = null
    private var pendingKeyEcho: PendingKeyEcho? = null
    private var keyEchoReset: Runnable? = null
    private var renderedKeyQueue: Pair<List<String>, List<PaneKeyModifier>>? = null
    private var renderedKeyPresets: List<ComposerKeyPreset>? = null
    private var newOutputAvailable = false
    private var terminalTapBlocked = false
    private var bufferAffordance = PaneBufferAffordance(PaneBufferAction.NONE)
    private var pendingScrollbackTarget: Int? = null
    private var pendingScrollbackAnchor: PaneScrollAnchor? = null
    private val clearDestructiveConfirm = Runnable {
        sendConfirmation.reset()
        pendingDestructiveSend = null
        renderStatus(currentState)
    }
    private val clearKeyQueueDiscardConfirm = Runnable {
        keyQueueDiscardConfirmation.reset()
        renderStatus(currentState)
    }
    private val clearPendingSent = Runnable {
        pendingSent = null
        renderPendingSent()
    }
    private val displayPreferences by lazy { getSharedPreferences(DISPLAY_PREFERENCES, MODE_PRIVATE) }
    private val nativePreferences by lazy { NativePreferences(this) }
    private val panePins by lazy { NativePanePins(this) }
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private val repository get() = destination.repository
    private lateinit var composerMediaActions: ComposerMediaActions
    private lateinit var composerMediaText: ComposerMediaText
    private lateinit var speechRecorder: ComposerSpeechRecorder
    private var speechAvailability: SpeechAvailability = SpeechAvailability.Hidden
    private var composerMediaBusy = false
    private var composerMediaMessage: String? = null
    private val launchDuplicateLock = LaunchDuplicateLock()
    private var tabCreateInFlight = false
    private var renderedTabStrip: PaneTabStrip? = null
    private var keyboardStripFold: Boolean? = null
    private lateinit var panePresenceTracker: PanePresenceTracker
    private var closedPaneRedirected = false
    private var imagePickerContext: com.lateapex.collie.data.ScopedReadContext? = null
    private var microphonePermissionContext: com.lateapex.collie.data.ScopedReadContext? = null
    // External callbacks have one slot each. Keep this nonsecret ownership until the old result drains,
    // even when its sensitive actor context retires, so it cannot consume a replacement actor.
    private var imagePickerOutstanding = false
    private var documentPickerContext: com.lateapex.collie.data.ScopedReadContext? = null
    private var documentPickerOutstanding = false
    private var microphonePermissionOutstanding = false
    private var recordingContext: com.lateapex.collie.data.ScopedReadContext? = null
    private val imagePicker = registerForActivityResult(ActivityResultContracts.PickVisualMedia(), ::onImagePicked)
    private val documentPicker = registerForActivityResult(ActivityResultContracts.OpenDocument(), ::onDocumentPicked)
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission(), ::onMicrophonePermissionResult)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!destination.available) {
            destination.showUnavailable(this)
            return
        }
        // A restored pending result is discarded: no credential/content context is restored with it.
        imagePickerOutstanding = savedInstanceState?.getBoolean(STATE_IMAGE_PICKER_OUTSTANDING) == true
        documentPickerOutstanding = savedInstanceState?.getBoolean(STATE_DOCUMENT_PICKER_OUTSTANDING) == true
        microphonePermissionOutstanding = savedInstanceState?.getBoolean(STATE_MICROPHONE_PERMISSION_OUTSTANDING) == true
        window.prepareEdgeToEdgeContent()
        binding = ActivityPaneBinding.inflate(layoutInflater)
        setContentView(binding.root)
        configureResponsivePaneHeader()
        binding.root.isFocusableInTouchMode = true
        binding.root.requestFocus()
        window.applySafeContentInsets(binding.root)
        moveFindIntoHeaderSlot()

        val addressed = destination.target
        val paneId = (addressed?.subjectId ?: intent.getStringExtra(EXTRA_PANE_ID))?.takeIf(String::isNotBlank) ?: run {
            finish()
            return
        }
        val legacyScope = Scope(
            host = intent.getStringExtra(EXTRA_HOST)?.takeIf(String::isNotBlank),
            session = intent.getStringExtra(EXTRA_SESSION)?.takeIf(String::isNotBlank),
        )
        if (addressed != null && (addressed.kind !in setOf(NavigationTargetKind.PANE, NavigationTargetKind.PUSH_TAP) ||
                addressed.subjectId != paneId ||
                (intent.getStringExtra(EXTRA_HOST)?.takeIf(String::isNotBlank)?.let { it != addressed.scope.host } == true) ||
                (intent.getStringExtra(EXTRA_SESSION)?.takeIf(String::isNotBlank)?.let { it != addressed.scope.session } == true))) {
            destination.showUnavailable(this)
            return
        }
        address = PaneAddress(addressed?.scope ?: legacyScope, paneId)
        binding.filesButton.isEnabled = false
        binding.filesButton.setOnClickListener {
            val original = currentState.paneReadContext ?: return@setOnClickListener
            if (currentState.savedCopy != null || !filesDiscoveryAllowed(original)) return@setOnClickListener
            startActivity(destination.putOn(
                FilesActivity.intent(this, com.lateapex.collie.network.FilesTarget.Pane(paneId), address.scope),
                NavigationTarget(NavigationTargetKind.FILES, address.scope, subjectId = paneId),
            ))
        }
        panePresenceTracker = PanePresenceTracker(
            fresh = intent.getBooleanExtra(EXTRA_FRESH_PANE, false),
            seen = savedInstanceState?.getBoolean(STATE_FRESH_PANE_SEEN) == true,
        )
        val origin = repository.connection.value?.origin?.value.orEmpty()
        paneDraftKey = listOf(origin, address.scope.host.orEmpty(), address.scope.session.orEmpty(), paneId)
            .joinToString("|")
        viewModel = ViewModelProvider(
            this,
            PaneViewModel.Factory(application, address, intent.getStringExtra(EXTRA_AGENT), repository),
        )[PaneViewModel::class.java]
        paneContentContext = repository.readContext(address.scope, paneId)
        localDraftCustody = repository.localDraftCustody(address)
        paneDraftKey = localDraftCustody?.key ?: listOf(origin, paneContentContext?.key?.pairedDeviceIdentity.orEmpty(), address.scope.host.orEmpty(), address.scope.session.orEmpty(), paneId).joinToString("|")
        binding.transcriptBody.onLoadOlder = viewModel::loadOlderTranscript
        binding.transcriptBody.onSendQueuedNow = viewModel::sendQueuedNow
        binding.transcriptBody.onDisplayedFileReferences = ::decorateTranscriptFileReferences
        binding.transcriptBody.onFileReferenceBatchStarted = ::resetTranscriptLinkBudget
        binding.pendingCodexDismiss.setOnClickListener { viewModel.dismissAcceptedCodexReplies() }
        binding.transcriptBody.onPlaced = { fields ->
            (application as CollieApplication).container.diagnostics.record("transcriptPlacement", fields)
        }
        binding.transcriptBody.onUnrequestedJump = { fields ->
            (application as CollieApplication).container.diagnostics.record("transcriptJump", fields)
        }
        composerMediaText = AndroidComposerMediaText(this)
        composerMediaActions = ComposerMediaActions(
            config = repository::config,
            upload = { repository.upload(address, it) },
            transcribe = { repository.transcribe(it) },
            handsFreeEnabled = { nativePreferences.handsFreeEnabled },
            text = composerMediaText,
        )
        speechRecorder = ComposerSpeechRecorder(this) {
            runOnUiThread { if (speechRecorder.isRecording) stopSpeechRecording() }
        }

        bindIdentity(paneId)
        bindActions()
        bindExpandedKeys(ComposerActions.keyPresets(intent.getStringExtra(EXTRA_AGENT), emptyList()))
        binding.root.applyAppTypeface()
        bindBackNavigation()
        bindFind()
        binding.hideTabsButton.setOnClickListener {
            if (keyboardStripFold != null) keyboardStripFold = true
            else nativePreferences.paneStripsVisible = false
            renderedTabStrip = null
            renderPaneNavigation(currentState)
        }
        binding.showTabsButton.setOnClickListener {
            if (keyboardStripFold != null) keyboardStripFold = false
            else nativePreferences.paneStripsVisible = true
            renderedTabStrip = null
            renderPaneNavigation(currentState)
        }
        binding.newTabButton.setOnClickListener { createCurrentWorkspaceTab() }
        binding.replyInput.onDirectKeys = viewModel::sendDirectKeys
        binding.replyInput.onSendShortcut = ::sendReplyDraft
        restoringDraft = true
        passwordDraftRegistration = nativePreferences.onPasswordDraftsRetired { event ->
            val original = localDraftCustody ?: return@onPasswordDraftsRetired
            if (original.scope != event.scope) return@onPasswordDraftsRetired
            val key = paneDraftKey
            withMainCustodyAck {
                if (localDraftCustody !== original || paneDraftKey != key || nativePreferences.draftRevision(key) > event.cutoff) return@withMainCustodyAck
                sendConfirmation.reset(); pendingDestructiveSend = null; pendingReplyAttempt = null; pendingQuickReply = null; pendingSent = null
                restoringDraft = true; binding.replyInput.setText(""); restoringDraft = false
            }
        }
        draftClearRegistration = nativePreferences.onDraftsCleared { cutoff ->
            val original = paneContentContext
            val key = paneDraftKey
            val savedVersion = lastRenderedState?.savedCopyVersion
            withMainCustodyAck {
                if (paneContentContext !== original || paneDraftKey != key ||
                    lastRenderedState?.savedCopyVersion != savedVersion || nativePreferences.draftRevision(key) > cutoff) return@withMainCustodyAck
                sendConfirmation.reset(); pendingDestructiveSend = null
                pendingReplyAttempt = null; pendingQuickReply = null; pendingSent = null
                restoringDraft = true; binding.replyInput.setText(""); restoringDraft = false
            }
        }
        authorityRegistration = repository.onAuthorityRetired { event ->
            val editingAtEntry = localDraftCustody
            if (editingAtEntry != null && !repository.isLocalDraftOwnerCurrent(editingAtEntry)) {
                withMainCustodyAck {
                    if (localDraftCustody === editingAtEntry && !repository.isLocalDraftOwnerCurrent(editingAtEntry)) {
                        localDraftCustody = null
                        sendConfirmation.reset(); pendingDestructiveSend = null; pendingReplyAttempt = null; pendingQuickReply = null; pendingSent = null
                        restoringDraft = true; binding.replyInput.setText(""); restoringDraft = false
                    }
                }
            }
            withOfflineRetirementOnMain(event, { lastRenderedState?.savedCopyVersion }) {
                retireSensitiveCustody()
                restoringDraft = true; binding.replyInput.setText(""); restoringDraft = false
                binding.terminalText.text = ""; binding.terminalStatusline.text = ""
                binding.terminalBlockContent.removeAllViews()
                binding.transcriptBody.bind(agentName, emptyList(), false)
                binding.semanticActions.removeAllViews(); binding.semanticPanel.isVisible = false
                binding.errorText.text = ""
            }
            withRetirementOnMain(event, { paneContentContext }) {
                val reason = event.reason
                // This callback only removes authority; it must never initiate another Files read.
                if (terminalOutputContext?.let(repository::isActorRetired) != false) {
                    retirePrintedPathCustody()
                    terminalOutputContext = null
                    retiredOutputFingerprint = outputFingerprint(renderedRevision, lastRawText)
                    resetTranscriptLinkBudget()
                } else {
                    // A temporary admission fence removes tappable confirmations without retiring
                    // the in-flight lookup actor. Its refused reply can install the inert retry lease.
                    printedLinkRefs = emptyList()
                    printedLinkConfirmed = emptySet()
                    printedLinkRoot = null
                }
                val savedRender = lastRenderedState?.savedCopyVersion
                if (savedRender == null || event.retiresReadActor && event.affectsCustody(savedRender)) {
                    ++terminalRenderGeneration
                    terminalRenderJob?.cancel()
                    terminalRenderJob = null
                    pendingTerminalRevision = null
                    pendingTerminalText = null
                }
                // A supporting write/admission freeze does not cancel an unaffected saved-copy
                // draw. Links/media/actions are still disarmed below; real retirement wipes it.
                paneActionInFlight = false
                tabCreateInFlight = false
                composerMediaBusy = false
                pickedImageThumb = null
                imagePickerContext = null
                microphonePermissionContext = null
                documentPickerContext = null
                val retiredDocumentJob = documentJob
                documentJob = null
                retiredDocumentJob?.cancel()
                recordingContext = null
                if (::speechRecorder.isInitialized) speechRecorder.cancel()
                if (reason in setOf(com.lateapex.collie.data.AuthorityInvalidation.PAIRING_RETIRED,
                    com.lateapex.collie.data.AuthorityInvalidation.CONNECTION_CHANGED, com.lateapex.collie.data.AuthorityInvalidation.DISCONNECTED)) {
                    event.owner?.let(nativePreferences::retireSensitiveContent)
                    retireSensitiveCustody()
                    val retirementGeneration = terminalRenderGeneration
                    runOnUiThread {
                        if (retirementGeneration != terminalRenderGeneration) return@runOnUiThread
                        restoringDraft = true
                        binding.replyInput.setText("")
                        restoringDraft = false
                        pickedImageThumb = null
                        pendingDestructiveSend = null
                        pendingQuickReply = null
                        pendingReplyAttempt = null
                        pendingSent = null
                        paneKeyQueue.clear()
                        binding.terminalText.text = ""
                        binding.terminalBlockContent.removeAllViews()
                        binding.terminalStatusline.text = ""
                        binding.composerMediaStatus.text = ""
                        binding.composerMediaStatus.isVisible = false
                        binding.transcriptBody.bind(agentName, emptyList(), false)
                        binding.semanticActions.removeAllViews()
                        binding.semanticPanel.isVisible = false
                        renderAttachmentChip()
                        if (::speechRecorder.isInitialized) speechRecorder.cancel()
                    }
                } else {
                    runOnUiThread {
                        // Strip path spans immediately while preserving whatever content policy G2
                        // allows. The retained mirror alone cannot acquire a replacement actor.
                        renderTerminalContent(renderedTerminalText, confirmPrintedPaths = false)
                    }
                }
            }
        }
        val draftAtOpen = localDraftCustody
        binding.replyInput.setText(draftAtOpen?.let {
            nativePreferences.paneDraft(it.key, it.owner, it.scope, it.localIdentity)
        }.orEmpty())
        binding.replyInput.setSelection(binding.replyInput.text?.length ?: 0)
        val attachmentWitness = attachmentCustody()
        if (attachmentWitness != null && savedInstanceState?.getString(STATE_ATTACHMENT_ORIGIN) == origin &&
            savedInstanceState.getString(STATE_ATTACHMENT_CUSTODY) == attachmentWitness) {
            pendingAttachment = savedInstanceState.getString(STATE_ATTACHMENT_PATH)
            pendingAttachmentLabel = savedInstanceState.getString(STATE_ATTACHMENT_LABEL)
            pendingAttachmentMime = savedInstanceState.getString(STATE_ATTACHMENT_MIME)
            pendingAttachmentBytes = savedInstanceState.getLong(STATE_ATTACHMENT_BYTES).takeIf { it in 1..DocumentAttachment.NATIVE_MAX_BYTES }
            renderAttachmentChip()
        }
        restoringDraft = false
        binding.replyInput.addTextChangedListener(simpleTextWatcher { draft ->
            if (pendingDestructiveSend?.draft != draft) resetDestructiveConfirm()
            if (!restoringDraft && !directTyping && noEchoPrompt == null) {
                persistPaneDraft(draft)
            }
            binding.draftPersistenceWarning.isVisible =
                draft.isNotEmpty() && !nativePreferences.fitsPaneDraftStore(draft)
            renderComposerMediaControls()
        })
        binding.replyInput.setOnFocusChangeListener { _, focused ->
            binding.switcherHandle.isVisible = !focused && !directTyping && currentState.panes.isNotEmpty()
            if (focused) {
                keyboardStripFold = true
                renderedTabStrip = null
                renderPaneNavigation(currentState)
            }
        }
        bindDisplayPreferences()
        binding.root.viewTreeObserver.addOnPreDrawListener(keysViewportListener)
        showDrawer(ComposerDrawer.NONE)
        binding.newOutputButton.setText(R.string.pane_new_output)
        binding.newOutputButton.contentDescription = getString(R.string.pane_new_output_description)
        binding.newOutputButton.setOnClickListener {
            if (zenMode) {
                setZenMode(false)
            } else {
                resumeLatestOutput()
            }
        }
        binding.paneBufferAction.setOnClickListener {
            when (bufferAffordance.action) {
                PaneBufferAction.SHOW_HISTORY -> openHistory()
                PaneBufferAction.LOAD_OLDER -> loadOlderScrollback()
                PaneBufferAction.NONE -> Unit
            }
        }
        binding.terminalScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            if (suppressScrollTracking || renderedRevision == null) return@setOnScrollChangeListener
            if (terminalIsAtBottom()) {
                followingOutput = true
                if (latestRevision != renderedRevision || latestRawText != lastRawText) resumeLatestOutput()
                else setNewOutputAvailable(false)
            } else if (!binding.findBar.isVisible && terminalUserScrolling) {
                followingOutput = false
            }
        }
        binding.terminalScroll.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                // A selectable child can handle DOWN before ScrollView intercepts the drag.
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    confirmHandler.removeCallbacks(clearTerminalUserScrolling)
                    terminalUserScrolling = true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    confirmHandler.removeCallbacks(clearTerminalUserScrolling)
                    confirmHandler.postDelayed(clearTerminalUserScrolling, USER_SCROLL_SETTLE_MS)
                }
            }
            false
        }
        refreshSpeechAvailability()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.state.collect(::render) }
        }
    }

    internal fun configureResponsivePaneHeader(
        widthDp: Int = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt(),
        fontScale: Float = resources.configuration.fontScale,
    ) {
        val stacked = widthDp <= 360 || fontScale >= 1.5f
        binding.paneHeader.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        binding.paneHeaderTitleRow.layoutParams = LinearLayout.LayoutParams(
            if (stacked) ViewGroup.LayoutParams.MATCH_PARENT else 0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            if (stacked) 0f else 1f,
        )
        binding.paneHeaderActionsRow.layoutParams = LinearLayout.LayoutParams(
            if (stacked) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = if (stacked) Gravity.END else Gravity.CENTER_VERTICAL }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!::viewModel.isInitialized) { super.onSaveInstanceState(outState); return }
        outState.putString(STATE_ATTACHMENT_PATH, pendingAttachment)
        outState.putString(STATE_ATTACHMENT_LABEL, pendingAttachmentLabel)
        outState.putString(STATE_ATTACHMENT_MIME, pendingAttachmentMime)
        pendingAttachmentBytes?.let { outState.putLong(STATE_ATTACHMENT_BYTES, it) }
        outState.putBoolean(STATE_DOCUMENT_PICKER_OUTSTANDING, documentPickerOutstanding)
        outState.putString(STATE_ATTACHMENT_ORIGIN, localDraftCustody?.connection?.origin?.value)
        outState.putString(STATE_ATTACHMENT_CUSTODY, attachmentCustody())
        outState.putBoolean(STATE_IMAGE_PICKER_OUTSTANDING, imagePickerOutstanding)
        outState.putBoolean(STATE_MICROPHONE_PERMISSION_OUTSTANDING, microphonePermissionOutstanding)
        if (::panePresenceTracker.isInitialized) {
            outState.putBoolean(STATE_FRESH_PANE_SEEN, panePresenceTracker.wasSeen)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        if (!::viewModel.isInitialized) return
        applyTerminalPreferences()
        viewModel.startPolling()
    }

    override fun onStop() {
        if (!::viewModel.isInitialized) { super.onStop(); return }
        cancelActiveKeyRepeat?.invoke()
        cancelActiveKeyRepeat = null
        resetDestructiveConfirm(render = false)
        if (!directTyping && noEchoPrompt == null) {
            persistPaneDraft(binding.replyInput.text?.toString().orEmpty())
        }
        viewModel.endDirectTyping()
        setDirectTyping(false, announce = false)
        if (zenMode) setZenMode(false)
        if (::speechRecorder.isInitialized && speechRecorder.isRecording) {
            speechRecorder.cancel()
            showComposerMediaMessage(null)
        }
        viewModel.stopPolling()
        super.onStop()
    }

    override fun onDestroy() {
        val retiredDocumentJob = documentJob
        documentJob = null
        retiredDocumentJob?.cancel()
        authorityRegistration?.close()
        authorityRegistration = null
        draftClearRegistration?.close(); draftClearRegistration = null
        passwordDraftRegistration?.close(); passwordDraftRegistration = null
        if (::binding.isInitialized) binding.root.viewTreeObserver.removeOnPreDrawListener(keysViewportListener)
        terminalRenderJob?.cancel()
        confirmHandler.removeCallbacksAndMessages(null)
        if (::speechRecorder.isInitialized) speechRecorder.cancel()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_ESCAPE && zenMode) {
            setZenMode(false)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun bindBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (zenMode) {
                    setZenMode(false)
                    return
                }
                if (binding.findBar.isVisible) {
                    closeFind()
                    return
                }
                if (drawer != ComposerDrawer.NONE) {
                    showDrawer(ComposerDrawer.NONE)
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun bindIdentity(paneId: String) {
        val title = intent.nonBlankExtra(EXTRA_TITLE) ?: paneId
        val cwd = intent.nonBlankExtra(EXTRA_CWD) ?: intent.nonBlankExtra(EXTRA_META) ?: paneId
        val tabLabel = intent.nonBlankExtra(EXTRA_TAB_LABEL) ?: title
        val status = intent.nonBlankExtra(EXTRA_STATUS)?.lowercase(Locale.ROOT) ?: STATUS_UNKNOWN
        agentName = intent.nonBlankExtra(EXTRA_AGENT).orEmpty()
        isClaudePane = agentName.equals("claude", ignoreCase = true)
        binding.paneAgentIcon.setImageResource(agentIcon(agentName))
        binding.paneAgentIcon.contentDescription = getString(R.string.pane_agent_icon_description, agentName)
        binding.paneTitle.text = ownerQualifiedTitle(title)
        binding.paneTitle.contentDescription = ownerQualifiedTitle(title)
        binding.paneCwd.text = cwd
        applyHomeToHeader(cwd)
        binding.tabStrip.contentDescription = getString(R.string.pane_tab_strip_description, tabLabel, status)
        binding.paneStatus.text = PaneStatusVocabulary.label(resources, agentName, status)
        binding.paneStatus.setTextColor(PaneStatusVocabulary.colour(this, status))
        binding.paneStatusDot.isVisible = !agentName.equals("shell", ignoreCase = true)
        binding.paneStatusDot.backgroundTintList = ColorStateList.valueOf(PaneStatusVocabulary.colour(this, status))
    }

    /**
     * The header first shows the raw path; once the server reports its home the path is shortened.
     * A later render of the live pane replaces the text, so the shortened intent path applies only
     * while the header still shows the path it was computed from.
     */
    private fun applyHomeToHeader(cwd: String) {
        lifecycleScope.launch {
            val result = currentActorResult { repository.launchers(address.scope) } ?: return@launch
            if (result is ApiResult.Success && !isFinishing && binding.paneCwd.text.toString() == cwd) {
                binding.paneCwd.text = DisplayText.abbreviateHome(cwd, result.value.home)
            }
        }
    }

    /** Find is a full header-row takeover on the web route, not an extra row above the mirror. */
    private fun moveFindIntoHeaderSlot() {
        val parent = binding.paneHeader.parent as? ViewGroup ?: return
        val headerIndex = parent.indexOfChild(binding.paneHeader)
        (binding.findBar.parent as? ViewGroup)?.removeView(binding.findBar)
        parent.addView(binding.findBar, headerIndex)
    }

    private fun renderIdentity(state: PaneUiState) {
        state.savedCopy?.let {
            binding.paneStatus.setText(R.string.offline_saved_copy_status)
            binding.paneStatus.setTextColor(getColor(R.color.collie_muted))
            binding.paneStatusDot.isVisible = false
            return
        }
        val pane = currentPaneSummary() ?: run {
            binding.paneStatus.text = PaneStatusVocabulary.label(resources, agentName, STATUS_UNKNOWN)
            binding.paneStatus.setTextColor(PaneStatusVocabulary.colour(this, STATUS_UNKNOWN))
            binding.paneStatusDot.isVisible = false
            return
        }
        val tabPaneCount = state.panes.count {
            it.host == pane.host && it.session == pane.session &&
                it.workspaceId == pane.workspaceId && it.tabId == pane.tabId
        }
        val presentation = PaneHeaderPresenter.present(pane, tabPaneCount)
        agentName = presentation.agent
        isClaudePane = agentName.equals("claude", ignoreCase = true)
        binding.paneAgentIcon.setImageResource(agentIcon(agentName))
        binding.paneAgentIcon.contentDescription = getString(R.string.pane_agent_icon_description, agentName)
        binding.paneTitle.text = ownerQualifiedTitle(presentation.name)
        binding.paneTitle.contentDescription = ownerQualifiedTitle(presentation.name)
        binding.paneDiscriminator.text = presentation.discriminator.orEmpty()
        binding.paneDiscriminator.isVisible = presentation.discriminator != null
        binding.paneCwd.text = presentation.cwd.orEmpty()
        binding.paneCwd.isVisible = presentation.cwd != null
        val contextFacts = buildList {
            pane.cache?.let { cache ->
                val stateLabel = cache.state?.takeIf { it in setOf("warm", "expiring", "cold", "unknown") }
                    ?.let { when (it) {
                        "warm" -> getString(R.string.cache_state_warm)
                        "expiring" -> getString(R.string.cache_state_expiring)
                        "cold" -> getString(R.string.cache_state_cold)
                        else -> getString(R.string.cache_state_unknown)
                    } } ?: getString(R.string.cache_state_unknown)
                add(getString(R.string.cache_chip_cache, stateLabel))
            }
            pane.model?.takeIf(String::isNotBlank)?.let { add(getString(R.string.cache_chip_model, it)) }
            pane.gitHead?.let(CacheContextPresenter::gitFact)?.let { fact ->
                add(getString(if (fact.kind == "branch") R.string.cache_git_branch else R.string.cache_git_detached, fact.value))
            }
        }
        binding.paneContextChip.text = contextFacts.joinToString(" · ")
        binding.paneContextChip.contentDescription = getString(R.string.cache_chip_description)
        binding.paneContextChip.isVisible = contextFacts.isNotEmpty()
        binding.paneStatusDot.isVisible = !presentation.shell
        binding.paneStatusDot.backgroundTintList = ColorStateList.valueOf(PaneStatusVocabulary.colour(this, presentation.status))
        binding.paneStatus.text = PaneStatusVocabulary.label(resources, agentName, presentation.status)
        binding.paneStatus.setTextColor(PaneStatusVocabulary.colour(this, presentation.status))
        binding.tabStrip.contentDescription = getString(
            R.string.pane_tab_strip_description,
            pane.tabLabel.orEmpty(),
            presentation.status,
        )
    }

    private fun bindActions() = with(binding) {
        paneContextChip.setOnClickListener { startActivity(destination.putOn(
            CacheWatchActivity.intent(this@PaneActivity, address),
            NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = address.paneId))) }
        backButton.setOnClickListener {
            if (drawer != ComposerDrawer.NONE) showDrawer(ComposerDrawer.NONE) else finish()
        }
        refreshButton.setOnClickListener(::showPaneActions)
        sendButton.setOnClickListener {
            if (directTyping) {
                setDirectTyping(false)
                return@setOnClickListener
            }
            sendReplyDraft()
        }
        terminalDraftTakeOver.setOnClickListener { takeOverTerminalDraft() }
        noEchoType.setOnClickListener {
            if (noEchoPrompt == null || semanticSurface?.ownsKeyboard == true || composerMediaBusy || speechRecorder.isRecording) return@setOnClickListener
            replyInput.text?.clear()
            persistPaneDraft("")
            if (!showDrawer(ComposerDrawer.NONE)) return@setOnClickListener
            setDirectTyping(true)
        }
        noEchoDismiss.setOnClickListener {
            dismissedNoEchoSignature = noEchoSignature(currentState.pane, noEchoPrompt)
            noEchoPrompt = null
            render(currentState)
            replyInput.requestFocus()
        }
        attachImageButton.setOnClickListener { showAttachmentMenu() }
        speechButton.setOnClickListener { toggleSpeechRecording() }
        keysModeButton.setOnClickListener { toggleDrawer(ComposerDrawer.KEYS) }
        quickModeButton.setOnClickListener { toggleDrawer(ComposerDrawer.QUICK) }
        agentModeButton.setOnClickListener { showAgentPalette() }
        typeModeButton.setOnClickListener {
            if (directTyping) {
                setDirectTyping(false)
            } else if (replyInput.text?.isNotEmpty() == true) {
                showTransientMessage(getString(R.string.pane_direct_draft_refusal))
            } else {
                if (!showDrawer(ComposerDrawer.NONE)) return@setOnClickListener
                setDirectTyping(true)
            }
        }
        switcherHandle.setOnClickListener { showPaneSwitcher() }
        bindSwitcherPull()
        bindTerminalTap(terminalText)
        // Focus must never scroll the mirror; its own follow logic places the reader.
        terminalText.revealOnFocusHint = false
        mapOf(
            escapeButton to "Escape",
            tabButton to "Tab",
            upButton to "Up",
            downButton to "Down",
            leftButton to "Left",
            rightButton to "Right",
            enterButton to "Enter",
            ctrlCButton to "ctrl+c",
            spaceButton to "Space",
        ).forEach { (button, key) ->
            keyButtons[button] = listOf(key)
            button.setOnClickListener { pressPaneKeys(listOf(key), button) }
            if (key in REPEATABLE_KEYS) bindKeyRepeat(button, key)
        }
    }

    private fun persistPaneDraft(value: String) {
        val original = localDraftCustody ?: return
        val key = paneDraftKey
        // RAM continuity is independent of accepted reads. This witness never reaches transport.
        nativePreferences.savePaneDraft(key, value, original.owner, original.scope, original.localIdentity) {
            localDraftCustody === original && paneDraftKey == key && repository.isLocalDraftCurrent(original)
        }
    }

    /** Saved metadata belongs to the original local form, never to a freshly sampled actor. */
    private fun attachmentCustody(): String? {
        val original = localDraftCustody ?: return null
        if (!repository.isLocalDraftCurrent(original)) return null
        val route = original.scope?.savedServerRoute ?: return null
        val owner = original.owner ?: return null
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        listOf("pane-attachment-custody-v2", route.serverId.value, route.credentialIncarnation,
            owner.storageIdentity, original.connection?.origin?.value, original.address.scope.host,
            original.address.scope.session, original.address.scope.viewAll.toString(), original.address.paneId).forEach { value ->
            val bytes = value?.encodeToByteArray()
            sha.update(java.nio.ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
            if (bytes != null) sha.update(bytes)
        }
        return "v2:" + sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private suspend fun <T> currentActorResult(action: suspend () -> T): T? {
        val context = repository.readContext(address.scope, address.paneId) ?: return null
        val result = action()
        return result.takeIf { repository.isCurrent(context) }
    }

    /** Retire copied content before the next Flow/render dispatch can run. */
    private fun retireSensitiveCustody() {
        binding.filesButton.isEnabled = false
        retirePrintedPathCustody()
        resetTranscriptLinkBudget()
        terminalOutputContext = null
        ++terminalRenderGeneration
        terminalRenderJob?.cancel()
        terminalRenderJob = null
        pendingTerminalRevision = null
        pendingTerminalText = null
        lastRawText = ""
        latestRawText = ""
        latestRevision = null
        renderedRevision = null
        renderedTerminalText = ""
        renderedStatusRows = emptyList()
        renderedTerminalBlocks = emptyList()
        findMatches = emptyList()
        findCursor = -1
        currentState = PaneUiState()
        lastRenderedState = null
        analyzedPaneRevision = null
        analyzedPaneText = null
        analyzedSemanticSurface = null
        analyzedNoEchoPrompt = null
        analyzedTerminalDraft = null
        semanticSurface = null
        noEchoPrompt = null
        dismissedNoEchoSignature = null
        stableTerminalDraft = null
        takenOverTerminalDraft = null
        terminalDraftTracker.observe(null)
        pendingAttachment = null
        pendingAttachmentLabel = null
        pendingAttachmentMime = null
        pendingAttachmentBytes = null
        pendingAttachmentThumb = null
        pickedImageThumb = null
        pendingDestructiveSend = null
        pendingQuickReply = null
        pendingReplyAttempt = null
        pendingSent = null
        composerMediaBusy = false
        composerMediaMessage = null
        paneActionInFlight = false
        tabCreateInFlight = false
        speechAvailability = SpeechAvailability.Hidden
        paneKeyQueue.clear()
    }

    private fun refreshSpeechAvailability() {
        lifecycleScope.launch {
            val context = repository.readContext(address.scope, address.paneId) ?: return@launch
            val availability = composerMediaActions.speechAvailability { repository.config(address.scope, context) }
            if (!repository.isCurrent(context)) return@launch
            speechAvailability = availability
            if (speechAvailability is SpeechAvailability.Unavailable) {
                showComposerMediaMessage((speechAvailability as SpeechAvailability.Unavailable).reason)
            } else {
                renderComposerMediaControls()
            }
        }
    }

    private fun launchImagePicker() {
        if (imagePickerOutstanding) return
        val context = repository.readContext(address.scope, address.paneId) ?: return
        imagePickerContext = context
        imagePickerOutstanding = true
        try {
            imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: RuntimeException) {
            imagePickerContext = null
            imagePickerOutstanding = false
            if (repository.isCurrent(context)) showComposerMediaMessage(composerMediaText.imageUnreadable)
        }
    }

    private fun showAttachmentMenu() {
        if (!binding.attachImageButton.isEnabled) return
        PopupMenu(this, binding.attachImageButton).apply {
            menu.add(R.string.pane_attachment_choose_photo).setOnMenuItemClickListener { launchImagePicker(); true }
            menu.add(R.string.pane_attachment_choose_file).setOnMenuItemClickListener { launchDocumentPicker(); true }
            show()
        }
    }

    private fun launchDocumentPicker() {
        if (documentPickerOutstanding) return
        val context = repository.readContext(address.scope, address.paneId) ?: return
        documentPickerContext = context
        documentPickerOutstanding = true
        try {
            documentPicker.launch(arrayOf("*/*"))
        } catch (_: RuntimeException) {
            documentPickerContext = null
            documentPickerOutstanding = false
            if (repository.isCurrent(context)) showComposerMediaMessage(getString(R.string.pane_attachment_unreadable))
        }
    }

    private fun onDocumentPicked(uri: android.net.Uri?) {
        val context = documentPickerContext
        documentPickerContext = null
        documentPickerOutstanding = false
        if (uri != null && context != null && repository.isCurrent(context)) handleSelectedDocument(uri, context)
    }

    private fun handleSelectedDocument(uri: android.net.Uri, context: com.lateapex.collie.data.ScopedReadContext) {
        if (composerMediaBusy || speechRecorder.isRecording || currentState.sending || directTyping || terminalWriteBlock() != null || semanticSurface?.ownsKeyboard == true || noEchoPrompt != null) return
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext().job
            try {
                if (!repository.isCurrent(context)) return@launch
                setComposerMediaBusy(true)
                showComposerMediaMessage(getString(R.string.pane_attachment_preparing))
                val config = repository.config(address.scope, context)
                if (!repository.isCurrent(context)) return@launch
                val capability = (config as? ApiResult.Success)?.value?.upload
                if (capability == null) {
                    showComposerMediaMessage(getString(R.string.pane_attachment_policy_unavailable))
                    return@launch
                }
                DocumentAttachment.withSelection(read = {
                    DocumentAttachment.import(
                        contentResolver, uri, cacheDir, capability, "attachment",
                        getString(R.string.pane_attachment_unreadable),
                        getString(R.string.pane_attachment_unsupported),
                        getString(R.string.pane_attachment_too_large),
                        { sent, total -> runOnUiThread {
                            if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && repository.isCurrent(context)) {
                                showComposerMediaMessage(getString(R.string.pane_attachment_progress, sent, total))
                            }
                        } },
                    )
                }, consume = consume@{ selection ->
                    if (!repository.isCurrent(context)) return@consume
                    when (selection) {
                        is DocumentSelection.Rejected -> showComposerMediaMessage(selection.reason)
                        is DocumentSelection.Ready -> {
                            showComposerMediaMessage(getString(R.string.pane_attachment_uploading, selection.source.fileName))
                            val result = composerMediaActions.uploadDocument(selection.source) { repository.upload(address, it, context) }
                            if (!repository.isCurrent(context)) return@consume
                            when (result) {
                                is ComposerMediaResult.Draft -> {
                                    acceptDocumentUpload(result.insertion, selection.source.fileName, selection.source.contentType, selection.source.contentLength)
                                    showComposerMediaMessage(getString(R.string.pane_attachment_added, selection.source.fileName))
                                }
                                is ComposerMediaResult.Failure -> showComposerMediaMessage(result.message)
                                else -> showComposerMediaMessage(getString(R.string.pane_attachment_upload_failed))
                            }
                        }
                    }
                })
            } finally {
                if (documentJob === owner) {
                    documentJob = null
                    if (repository.isCurrent(context)) setComposerMediaBusy(false)
                }
            }
        }
        documentJob = job
        job.start()
    }

    @VisibleForTesting
    internal fun acceptDocumentUpload(path: String, filename: String, mime: String, bytes: Long) {
        require(bytes in 1..DocumentAttachment.NATIVE_MAX_BYTES && mime.length <= 128 && mime.none { it.code < 32 })
        pendingAttachment = path
        pendingAttachmentLabel = DocumentAttachment.safeName(filename)
        pendingAttachmentMime = mime
        pendingAttachmentBytes = bytes
        pendingAttachmentThumb = null
        renderAttachmentChip()
    }

    private fun onImagePicked(uri: android.net.Uri?) {
        if (!imagePickerOutstanding) return
        imagePickerOutstanding = false
        val context = imagePickerContext
        imagePickerContext = null
        if (uri != null && context != null && repository.isCurrent(context)) handleSelectedImage(uri, context)
    }

    private fun requestMicrophonePermission() {
        if (microphonePermissionOutstanding) return
        val context = repository.readContext(address.scope, address.paneId) ?: return
        microphonePermissionContext = context
        microphonePermissionOutstanding = true
        try {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        } catch (_: RuntimeException) {
            microphonePermissionContext = null
            microphonePermissionOutstanding = false
            if (repository.isCurrent(context)) showComposerMediaMessage(getString(R.string.pane_microphone_denied))
        }
    }

    private fun onMicrophonePermissionResult(granted: Boolean) {
        if (!microphonePermissionOutstanding) return
        microphonePermissionOutstanding = false
        val context = microphonePermissionContext
        microphonePermissionContext = null
        if (context != null && repository.isCurrent(context)) {
            if (granted) startSpeechRecording(context) else showComposerMediaMessage(getString(R.string.pane_microphone_denied))
        }
    }

    private fun handleSelectedImage(uri: android.net.Uri, context: com.lateapex.collie.data.ScopedReadContext) {
        if (composerMediaBusy || speechRecorder.isRecording || currentState.sending || directTyping || terminalWriteBlock() != null || semanticSurface?.ownsKeyboard == true ||
            noEchoPrompt != null) return
        lifecycleScope.launch {
            if (!repository.isCurrent(context)) return@launch
            setComposerMediaBusy(true)
            val selection = ComposerMedia.imageUpload(contentResolver, uri, composerMediaText)
            if (!repository.isCurrent(context)) return@launch
            val thumbnail = (selection as? ImageSelectionResult.Ready)?.upload?.bytes?.let {
                withContext(Dispatchers.Default) { ComposerMedia.thumbnail(it, dp(32)) }
            }
            if (!repository.isCurrent(context)) return@launch
            pickedImageThumb = thumbnail
            val result = when (selection) {
                is ImageSelectionResult.Ready -> composerMediaActions.uploadImage(selection.upload) { repository.upload(address, it, context) }
                is ImageSelectionResult.Rejected -> ComposerMediaResult.Failure(selection.reason)
            }
            if (!repository.isCurrent(context)) return@launch
            completeComposerMediaResult(result)
        }
    }

    private fun toggleSpeechRecording() {
        if (speechRecorder.isRecording) {
            stopSpeechRecording()
            return
        }
        val unavailable = speechAvailability as? SpeechAvailability.Unavailable
        if (unavailable != null) {
            showComposerMediaMessage(unavailable.reason)
            return
        }
        if (speechAvailability !is SpeechAvailability.Available || composerMediaBusy || directTyping ||
            terminalWriteBlock() != null || semanticSurface?.ownsKeyboard == true || noEchoPrompt != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startSpeechRecording()
        } else {
            requestMicrophonePermission()
        }
    }

    private fun startSpeechRecording() = startSpeechRecording(null)

    private fun startSpeechRecording(expectedContext: com.lateapex.collie.data.ScopedReadContext?) {
        if (speechAvailability !is SpeechAvailability.Available || composerMediaBusy || speechRecorder.isRecording ||
            pendingAttachment != null || !binding.replyInput.text.isNullOrBlank() || zenMode ||
            currentState.sending || directTyping || semanticSurface?.ownsKeyboard == true || noEchoPrompt != null ||
            terminalWriteBlock() != null
        ) return
        val context = expectedContext ?: repository.readContext(address.scope, address.paneId) ?: return
        if (!repository.isCurrent(context)) return
        recordingContext = context
        speechRecorder.start().fold(
            onSuccess = {
                showComposerMediaMessage(getString(R.string.pane_recording))
                renderComposerMediaControls()
            },
            onFailure = {
                showComposerMediaMessage(
                    getString(
                        R.string.pane_recording_start_failed,
                        getString(R.string.pane_microphone_unavailable),
                    ),
                )
            },
        )
    }

    private fun stopSpeechRecording() {
        if (!speechRecorder.isRecording || composerMediaBusy) return
        val context = recordingContext ?: return
        if (!repository.isCurrent(context)) { speechRecorder.cancel(); return }
        recordingContext = null
        val audio = speechRecorder.stop().getOrElse {
            showComposerMediaMessage(getString(R.string.pane_recording_unreadable))
            renderComposerMediaControls()
            return
        }
        lifecycleScope.launch {
            if (!repository.isCurrent(context)) return@launch
            setComposerMediaBusy(true)
            val result = try {
                composerMediaActions.transcribe(audio) { repository.transcribe(it, context) }
            } finally {
                if (repository.isCurrent(context)) setComposerMediaBusy(false)
            }
            if (!repository.isCurrent(context)) return@launch
            completeComposerMediaResult(result)
        }
    }

    private fun completeComposerMediaResult(result: ComposerMediaResult) {
        setComposerMediaBusy(false)
        applyComposerMediaResult(result)
    }

    private fun applyComposerMediaResult(result: ComposerMediaResult) {
        val guarded = ComposerMedia.enforceHandsFreeGuard(
            result,
            HandsFreeGuard(
                draftEmpty = pendingAttachment == null && binding.replyInput.text.isNullOrBlank(),
                composerReady = currentState.composerReady,
                canWrite = terminalWriteBlock() == null,
                sending = currentState.sending,
                directTyping = directTyping,
                overlayOpen = zenMode || drawer != ComposerDrawer.NONE || binding.findBar.isVisible || paneActionInFlight ||
                    semanticSurface?.ownsKeyboard == true || noEchoPrompt != null,
                activityHasFocus = hasWindowFocus(),
            ),
            composerMediaText,
        )
        when (guarded) {
            is ComposerMediaResult.Draft -> {
                if (guarded.message == getString(R.string.composer_media_image_added)) {
                    // The upload path is what the bridge needs on send; it is shown as a chip and
                    // never written into the draft (B.2).
                    pendingAttachment = guarded.insertion
                    pendingAttachmentLabel = null
                    pendingAttachmentMime = null
                    pendingAttachmentBytes = null
                    pendingAttachmentThumb = pickedImageThumb
                    pickedImageThumb = null
                    renderAttachmentChip()
                    return
                }
                val current = binding.replyInput.text?.toString().orEmpty()
                val insertion = if (guarded.atCaret) {
                    ComposerMedia.insertAtCaret(
                        current,
                        binding.replyInput.selectionStart,
                        binding.replyInput.selectionEnd,
                        guarded.insertion,
                    )
                } else {
                    val draft = ComposerMedia.appendToDraft(current, guarded.insertion)
                    DraftInsertion(draft, draft.length)
                }
                binding.replyInput.setText(insertion.text)
                binding.replyInput.setSelection(insertion.caret)
                showComposerMediaMessage(guarded.message)
            }
            is ComposerMediaResult.AutoSend -> {
                binding.replyInput.setText(guarded.transcript)
                binding.replyInput.setSelection(guarded.transcript.length)
                showComposerMediaMessage(getString(R.string.pane_sending_transcript))
                sendReplyWithConfirmation(guarded.transcript)
            }
            is ComposerMediaResult.Failure -> showComposerMediaMessage(guarded.message)
        }
    }

    private fun setComposerMediaBusy(busy: Boolean) {
        composerMediaBusy = busy
        renderComposerMediaControls()
    }

    private fun showComposerMediaMessage(message: String?) {
        composerMediaMessage = message
        binding.composerMediaStatus.text = message.orEmpty()
        binding.composerMediaStatus.isVisible = !message.isNullOrBlank()
        renderComposerMediaControls()
    }

    private fun renderComposerMediaControls() = with(binding) {
        if (!::speechRecorder.isInitialized) return@with
        val hasPane = currentState.pane != null
        val terminalWritable = terminalWriteBlock() == null
        val dialogPresent = semanticSurface?.ownsKeyboard == true
        val noEcho = noEchoPrompt != null
        // Editing a draft during capture must never replace the only Stop button with Send.
        val recording = speechRecorder.isRecording
        val mediaPending = recording || composerMediaBusy
        val micPrimary = recording || (pendingAttachment == null && speechAvailability !is SpeechAvailability.Hidden &&
            !directTyping && replyInput.text.isNullOrBlank())
        typeModeButton.isEnabled = terminalWritable && hasPane && (!currentState.sending || directTyping) &&
            !dialogPresent && !mediaPending
        noEchoType.isEnabled = noEcho && typeModeButton.isEnabled
        attachImageButton.isEnabled = terminalWritable && hasPane && !currentState.sending && !mediaPending &&
            !directTyping && !dialogPresent && !noEcho
        speechButton.isVisible = micPrimary
        sendButton.isVisible = !micPrimary
        if (!directTyping) {
            sendButton.isEnabled = terminalWritable && hasPane && !currentState.sending && !mediaPending &&
                (currentState.composerReady || takenOverTerminalDraft != null) && !dialogPresent && !noEcho
        }
        speechButton.isEnabled = speechRecorder.isRecording ||
            (speechAvailability is SpeechAvailability.Available && terminalWritable && hasPane &&
                !currentState.sending && !composerMediaBusy && !directTyping && !dialogPresent && !noEcho)
        speechButton.contentDescription = getString(
            if (speechRecorder.isRecording) R.string.pane_stop_recording else R.string.pane_record_speech,
        )
        speechButton.setBackgroundResource(
            if (speechRecorder.isRecording) R.drawable.bg_collie_control_on else R.drawable.bg_pane_send,
        )
        speechButton.imageTintList = ColorStateList.valueOf(
            getColor(if (speechRecorder.isRecording) R.color.collie_on_control_on else R.color.collie_on_primary),
        )
        val mediaStatus = composerMediaMessage
        composerMediaStatus.text = mediaStatus.orEmpty()
        composerMediaStatus.isVisible = !mediaStatus.isNullOrBlank()
    }

    private fun bindDisplayPreferences() {
        applyTerminalPreferences()
    }

    private fun bindExpandedKeys(presets: List<ComposerKeyPreset>) {
        val container = binding.keyPadContainer
        val primaryButtons = with(binding) {
            listOf(escapeButton, tabButton, upButton, downButton, leftButton, rightButton, enterButton)
        }
        // The interrupt and Space stay one tap away, at the head of the second row; only
        // Presets and F-keys go behind More (A.4).
        val rowTwoKeys = with(binding) { listOf(ctrlCButton, spaceButton) }
        keyButtons.keys.filterNot { it in primaryButtons || it in rowTwoKeys }.forEach(keyButtons::remove)
        keyModifierButtons.clear()
        container.removeAllViews()
        renderedKeyQueue = null
        keyQueueSend = null
        keyQueueContainer = null
        keyQueueChips = null
        keyBaseInput = null
        keyPresetSection = null
        keyFunctionSection = null
        keyPresetToggle = null
        keyFunctionToggle = null
        renderedKeyPresets = presets

        fun rowParams(button: View) = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginStart = dp(2)
            marginEnd = dp(2)
        }.also { button.layoutParams = it }

        fun gridParams(button: View, row: Int, column: Int, height: Int = 48) =
            GridLayout.LayoutParams(GridLayout.spec(row), GridLayout.spec(column, 1f)).apply {
                width = 0
                this.height = dp(height)
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }.also { button.layoutParams = it }

        fun keyButton(label: String, keys: List<String>): MaterialButton = outlinedButton(label).apply {
            minWidth = 0
            contentDescription = label
            keyButtons[this] = keys
            setOnClickListener { pressPaneKeys(keys, this) }
        }

        val segment = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val keysTab = outlinedButton(getString(R.string.pane_keys_segment_keys)).apply {
            id = R.id.pane_keys_segment_keys
            contentDescription = getString(R.string.pane_keys_segment_keys)
            setOnClickListener {
                resetKeyQueueDiscardConfirm()
                keysSegment = PaneKeysSegment.KEYS
                renderKeysSegment()
            }
        }
        val digitsTab = outlinedButton(getString(R.string.pane_keys_segment_digits)).apply {
            id = R.id.pane_keys_segment_digits
            contentDescription = getString(R.string.pane_keys_segment_digits)
            setOnClickListener {
                resetKeyQueueDiscardConfirm()
                keysSegment = PaneKeysSegment.DIGITS
                renderKeysSegment()
            }
        }
        segment.addView(keysTab, rowParams(keysTab))
        segment.addView(digitsTab, rowParams(digitsTab))
        container.addView(segment, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))

        val queuePanel = LinearLayout(this).apply {
            id = R.id.pane_keys_queue
            orientation = LinearLayout.VERTICAL
            isVisible = false
        }
        keyQueueContainer = queuePanel
        val chipScroll = HorizontalScrollView(this).apply {
            id = R.id.pane_key_queue_scroll
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        keyQueueChips = LinearLayout(this).apply {
            id = R.id.pane_keys_queue_chips
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), 0, dp(2), 0)
        }
        chipScroll.addView(
            keyQueueChips,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)),
        )
        queuePanel.addView(chipScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        val queueActions = LinearLayout(this).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
        }
        keyQueueSend = outlinedButton(getString(R.string.pane_key_send_staged)).apply {
            id = R.id.pane_keys_queue_send
            isVisible = false
            contentDescription = getString(R.string.pane_key_send_staged_description)
            setOnClickListener {
                resetKeyQueueDiscardConfirm()
                val keys = paneKeyQueue.take()
                renderKeyQueue()
                if (keys.isNotEmpty()) viewModel.sendKeySequence(keys)
            }
            // Sized by the label, never by a fixed dp: at the S25 Ultra's density "Send keys" wrapped
            // to two rows and "Clear" clipped to "Cl" inside fixed 92/68 dp boxes.
            isSingleLine = true
            minimumWidth = dp(92)
            queueActions.addView(
                this,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) },
            )
        }
        outlinedButton(getString(R.string.pane_key_clear)).apply {
            id = R.id.pane_keys_queue_clear
            contentDescription = getString(R.string.pane_key_clear_description)
            setOnClickListener {
                resetKeyQueueDiscardConfirm()
                paneKeyQueue.clear()
                renderKeyQueue()
            }
            tag = KEY_QUEUE_CLEAR_TAG
            isSingleLine = true
            minimumWidth = dp(68)
            queueActions.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        }
        queuePanel.addView(queueActions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        container.addView(
            queuePanel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        // Keep the primary keys and modifiers compact, wrapping on narrow phones so every
        // control retains Android's 48dp touch target. Presets and F-keys stay in More.
        val keysContent = CollieKeyRow(this).apply {
            id = R.id.pane_keys_primary
        }
        primaryButtons.forEachIndexed { index, button ->
            (button.parent as? ViewGroup)?.removeView(button)
            button.minWidth = 0
            keysContent.addView(button, rowParams(button))
        }
        container.addView(
            keysContent,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val modifiers = CollieKeyRow(this).apply {
            id = R.id.pane_keys_modifiers
        }
        rowTwoKeys.forEach { key ->
            (key.parent as? ViewGroup)?.removeView(key)
            key.minWidth = 0
            modifiers.addView(key, rowParams(key))
        }
        PaneKeyModifier.entries.forEach { modifier ->
            val label = getString(modifier.labelRes)
            val button = outlinedButton(label).apply {
                minWidth = 0
                isCheckable = true
                maxLines = 1
                isSingleLine = true
                setPaddingRelative(dp(4), 0, dp(4), 0)
                strokeWidth = dp(2)
                strokeColor = ColorStateList.valueOf(getColor(R.color.collie_accent))
                contentDescription = getString(R.string.pane_key_modifier_description, label)
                tag = modifier
                setOnClickListener {
                    resetKeyQueueDiscardConfirm()
                    paneKeyQueue.cycle(modifier)
                    renderKeyQueue()
                    if (paneKeyQueue.composing) binding.keyRow.smoothScrollTo(0, 0)
                }
            }
            keyModifierButtons[modifier] = button
            modifiers.addView(button, rowParams(button))
        }
        val moreButton = outlinedButton(getString(R.string.pane_keys_more)).apply {
            id = R.id.pane_keys_more
            minWidth = 0
            maxLines = 1
            setPaddingRelative(dp(4), 0, dp(4), 0)
            setOnClickListener {
                resetKeyQueueDiscardConfirm()
                showMoreKeysSheet()
            }
        }
        modifiers.addView(moreButton, rowParams(moreButton))
        container.addView(
            modifiers,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val digits = GridLayout(this).apply {
            id = R.id.pane_keys_digits
            columnCount = 3
            rowCount = 3
        }
        (1..9).forEach { digit ->
            val button = keyButton(getString(R.string.pane_key_digit, digit), listOf(digit.toString())).apply {
                textSize = 18f
            }
            digits.addView(button, gridParams(button, (digit - 1) / 3, (digit - 1) % 3, height = 48))
        }
        container.addView(digits, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(156)))
        renderKeysSegment()
        renderKeyQueue()
    }

    /** A.5: presets and function keys live in one sheet so they leave zero drawer rows. */
    private fun showMoreKeysSheet() {
        val presets = renderedKeyPresets ?: emptyList()
        val dialog = CollieBottomSheetDialog(this, getString(R.string.pane_keys_more_title))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val presetGrid = GridLayout(this).apply {
            id = R.id.pane_keys_presets
            columnCount = 3
            rowCount = (presets.size + 2) / 3
        }
        presets.forEachIndexed { index, preset ->
            val button = outlinedButton(preset.label).apply {
                minWidth = 0
                keyButtons[this] = preset.keys
                contentDescription = getString(R.string.pane_key_preset_description, preset.label)
                setOnClickListener { pressPreset(this, preset) }
            }
            presetGrid.addView(
                button,
                GridLayout.LayoutParams(GridLayout.spec(index / 3), GridLayout.spec(index % 3, 1f)).apply {
                    width = 0
                    height = dp(48)
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                },
            )
        }
        keyPresetSection = presetGrid
        content.addView(
            presetGrid,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        val functionGrid = GridLayout(this).apply {
            id = R.id.pane_keys_functions
            columnCount = 4
            rowCount = 3
        }
        (1..12).forEach { number ->
            val button = outlinedButton(getString(R.string.pane_key_function, number)).apply {
                minWidth = 0
                keyButtons[this] = listOf("F$number")
                setOnClickListener { pressPaneKeys(listOf("F$number"), this) }
            }
            functionGrid.addView(
                button,
                GridLayout.LayoutParams(GridLayout.spec((number - 1) / 4), GridLayout.spec((number - 1) % 4, 1f)).apply {
                    width = 0
                    height = dp(48)
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                },
            )
        }
        keyFunctionSection = functionGrid
        content.addView(
            functionGrid,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        dialog.setSheetContent(content)
        dialog.setOnDismissListener { restorePaneFocus() }
        dialog.show()
    }

    @VisibleForTesting
    internal fun showMoreKeysSheetForTest() = showMoreKeysSheet()

    @VisibleForTesting
    internal fun showPaneActionsForTest() = showPaneActions(binding.keysModeButton)

    private fun constrainKeysViewport(): Boolean {
        if (drawer != ComposerDrawer.KEYS) return false
        val column = binding.composerChrome.parent as? ViewGroup ?: return false
        if (column.height == 0) return false
        fun occupiedHeight(view: View): Int {
            if (!view.isVisible) return 0
            val margins = view.layoutParams as? ViewGroup.MarginLayoutParams
            return view.height + (margins?.topMargin ?: 0) + (margins?.bottomMargin ?: 0)
        }
        val aboveComposer = column.children.filter {
            it !== binding.composerChrome && ((it.layoutParams as? LinearLayout.LayoutParams)?.weight ?: 0f) == 0f
        }.sumOf(::occupiedHeight)
        val outsideDock = binding.composerChrome.children.filter { it !== binding.composerDock }.sumOf(::occupiedHeight)
        val dockHeader = occupiedHeight(binding.composerDock.getChildAt(0))
        val available = (column.height - column.paddingTop - column.paddingBottom -
            aboveComposer - outsideDock - dockHeader).coerceAtLeast(dp(48))
        val content = binding.keyPadContainer.height + binding.keyRow.paddingTop + binding.keyRow.paddingBottom
        if (content == 0) return false
        val height = minOf(content, available)
        // wrap_content measured the entire expanded pad, leaving no scroll range even when
        // its lower rows were beyond the window. Constrain the viewport, not its content.
        if (binding.keyRow.layoutParams.height != height) {
            binding.keyRow.layoutParams = binding.keyRow.layoutParams.apply { this.height = height }
            // Do not present intermediate geometry while the next layout is pending.
            return true
        }
        return false
    }

    private fun renderKeysSegment() = with(binding) {
        val keysSelected = keysSegment == PaneKeysSegment.KEYS
        root.findViewById<View>(R.id.pane_keys_primary)?.isVisible = keysSelected
        root.findViewById<View>(R.id.pane_keys_digits)?.isVisible = !keysSelected
        root.findViewById<View>(R.id.pane_keys_segment_keys)?.let { setControlState(it, keysSelected) }
        root.findViewById<View>(R.id.pane_keys_segment_digits)?.let { setControlState(it, !keysSelected) }
    }

    private fun resetKeysTrayPresentation() {
        keysSegment = PaneKeysSegment.KEYS
        renderKeysSegment()
    }

    private fun pressPaneKeys(keys: List<String>, echoButton: MaterialButton? = null) {
        resetKeyQueueDiscardConfirm()
        val immediate = paneKeyQueue.press(keys)
        renderKeyQueue()
        if (immediate == null) binding.keyRow.smoothScrollTo(0, 0)
        if (immediate != null) {
            echoButton?.let { beginKeyEcho(it, immediate) }
            viewModel.sendKeySequence(immediate)
        }
    }

    private fun pressPreset(button: MaterialButton, preset: ComposerKeyPreset) {
        if (paneKeyQueue.composing) {
            pendingDangerPreset = null
            pressPaneKeys(preset.keys)
            return
        }
        if (preset.dangerous && pendingDangerPreset != preset.label) {
            pendingDangerPreset = preset.label
            button.setText(R.string.pane_key_confirm)
            confirmHandler.postDelayed({
                if (pendingDangerPreset == preset.label) {
                    pendingDangerPreset = null
                    button.text = preset.label
                }
            }, CONFIRM_TIMEOUT_MS)
            return
        }
        pendingDangerPreset = null
        button.text = preset.label
        pressPaneKeys(preset.keys, button)
    }

    private fun beginKeyEcho(button: MaterialButton, keys: List<String>) {
        clearKeyEcho()
        val echo = PendingKeyEcho(
            button = button,
            label = button.text,
            contentDescription = button.contentDescription,
            keys = keys,
        )
        pendingKeyEcho = echo
        button.text = getString(R.string.pane_key_pending, echo.label)
        keyEchoReset = Runnable {
            if (pendingKeyEcho === echo) {
                pendingKeyEcho = null
                restoreKeyEcho(echo)
            }
        }.also { confirmHandler.postDelayed(it, KEY_ECHO_TIMEOUT_MS) }
    }

    private fun renderKeyEcho(state: PaneUiState) {
        val echo = pendingKeyEcho ?: return
        val accepted = state.status == getString(R.string.pane_keys_sent, echo.keys.joinToString(" "))
        if (!accepted && state.mutationError == null && state.error == null) return
        if (accepted && echo.accepted) return
        keyEchoReset?.let(confirmHandler::removeCallbacks)
        keyEchoReset = null
        if (!accepted) {
            pendingKeyEcho = null
            restoreKeyEcho(echo)
            return
        }
        echo.accepted = true
        echo.button.setText(R.string.check_mark)
        echo.button.contentDescription = getString(R.string.pane_key_accepted, echo.label)
        keyEchoReset = Runnable {
            if (pendingKeyEcho === echo) {
                pendingKeyEcho = null
                restoreKeyEcho(echo)
            }
            keyEchoReset = null
        }.also { confirmHandler.postDelayed(it, KEY_ECHO_DONE_MS) }
    }

    private fun clearKeyEcho() {
        keyEchoReset?.let(confirmHandler::removeCallbacks)
        keyEchoReset = null
        pendingKeyEcho?.let(::restoreKeyEcho)
        pendingKeyEcho = null
    }

    private fun restoreKeyEcho(echo: PendingKeyEcho) {
        echo.button.text = echo.label
        echo.button.contentDescription = echo.contentDescription
    }

    private fun renderKeyQueue(restoreBaseFocus: Boolean = false) {
        val queuePanel = keyQueueContainer ?: return
        val chips = keyQueueChips ?: return
        val hadBaseFocus = restoreBaseFocus || keyBaseInput?.hasFocus() == true
        val staged = paneKeyQueue.staged
        val activeModifiers = paneKeyQueue.activeModifiers
        val composing = paneKeyQueue.composing
        queuePanel.isVisible = composing
        val contents = staged to activeModifiers
        // Polling changes availability, not the queue. Detaching the focused EditText here
        // invalidates the IME connection even if its replacement immediately requests focus.
        if (renderedKeyQueue != contents) {
            renderedKeyQueue = contents
            chips.removeAllViews()
            keyBaseInput = null

            staged.forEachIndexed { index, key ->
                val label = keyChipLabel(key)
                val chip = outlinedButton("$label  ×").apply {
                    minWidth = dp(48)
                    contentDescription = getString(R.string.pane_key_remove_staged, label)
                    if (isDangerKey(key)) setTextColor(getColor(R.color.collie_destructive))
                    setOnClickListener {
                        resetKeyQueueDiscardConfirm()
                        paneKeyQueue.removeAt(index)
                        renderKeyQueue()
                    }
                }
                chips.addView(
                    chip,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) },
                )
            }

            if (activeModifiers.isNotEmpty()) {
                val modifiers = activeModifiers.joinToString(" ") { modifierChipLabel(it) }
                chips.addView(TextView(this).apply {
                    text = "$modifiers + …"
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    setTextColor(getColor(R.color.collie_muted))
                    setPadding(dp(10), 0, dp(10), 0)
                    setBackgroundResource(R.drawable.bg_collie_control_off)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) })
                var handlingInput = false
                val input = EditText(this).apply {
                    id = R.id.pane_keys_base_input
                    hint = getString(R.string.pane_key_base_placeholder)
                    contentDescription = getString(R.string.pane_key_base_description)
                    isSingleLine = true
                    minHeight = dp(48)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    setTextColor(getColor(R.color.collie_foreground))
                    setHintTextColor(getColor(R.color.collie_muted))
                    setPadding(dp(8), 0, dp(8), 0)
                    addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(value: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(value: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(value: android.text.Editable?) {
                            if (handlingInput || value.isNullOrEmpty()) return
                            val raw = value.toString()
                            handlingInput = true
                            value.clear()
                            handlingInput = false
                            if (paneKeyQueue.pushBase(raw)) renderKeyQueue(restoreBaseFocus = true)
                        }
                    })
                }
                keyBaseInput = input
                chips.addView(input, LinearLayout.LayoutParams(dp(64), dp(48)))
            }
        }

        val terminalWritable = terminalWriteBlock() == null
        val danger = staged.any(::isDangerKey)
        keyQueueSend?.apply {
            isVisible = staged.isNotEmpty()
            isEnabled = staged.isNotEmpty() && terminalWritable && !currentState.sending
            strokeColor = ColorStateList.valueOf(getColor(if (danger) R.color.collie_destructive else R.color.collie_border))
            setTextColor(getColor(if (danger) R.color.collie_destructive else R.color.collie_foreground))
        }
        keyBaseInput?.isEnabled = terminalWritable && currentState.pane != null && !currentState.sending
        keyModifierButtons.forEach { (modifier, child) ->
            val mode = paneKeyQueue.mode(modifier)
            child.text = when (mode) {
                PaneModifierMode.OFF -> getString(modifier.labelRes)
                PaneModifierMode.ONCE -> getString(R.string.pane_key_modifier_once, getString(modifier.labelRes))
                PaneModifierMode.LOCKED -> getString(R.string.pane_key_modifier_lock, getString(modifier.labelRes))
            }
            setModifierState(child, mode != PaneModifierMode.OFF)
            child.isEnabled = terminalWritable && currentState.pane != null && !currentState.sending
        }
        if (hadBaseFocus) keyBaseInput?.requestFocus()
    }

    private fun modifierChipLabel(modifier: PaneKeyModifier): String = when (modifier) {
        PaneKeyModifier.CTRL -> getString(R.string.pane_key_ctrl)
        PaneKeyModifier.ALT -> getString(R.string.pane_key_alt)
        PaneKeyModifier.SHIFT -> "⇧"
    }

    private fun keyChipLabel(key: String): String {
        val parts = key.split('+')
        val labels = mutableListOf<String>()
        var index = 0
        while (index < parts.size) {
            val modifier = when (parts[index].lowercase(Locale.ROOT)) {
                "ctrl" -> getString(R.string.pane_key_ctrl)
                "alt" -> getString(R.string.pane_key_alt)
                "shift" -> "⇧"
                "cmd" -> "Cmd"
                "super" -> "Super"
                else -> null
            } ?: break
            labels += modifier
            index += 1
        }
        val base = parts.drop(index).joinToString("+")
        if (base.isNotEmpty() || labels.isEmpty()) {
            labels += when {
                base.equals("Escape", ignoreCase = true) -> getString(R.string.pane_key_escape)
                base.equals("Enter", ignoreCase = true) -> "⏎"
                base.length == 1 -> base.uppercase(Locale.ROOT)
                else -> base
            }
        }
        return labels.joinToString(" ")
    }

    private fun isDangerKey(key: String): Boolean = key.lowercase(Locale.ROOT) in DANGER_KEYS

    private fun ViewGroup.children(): Sequence<View> = sequence {
        repeat(childCount) { yield(getChildAt(it)) }
    }

    private var cancelActiveKeyRepeat: (() -> Unit)? = null

    private fun bindKeyRepeat(button: MaterialButton, key: String) {
        var active = false
        var engaged = false
        var repeats = 0
        var tick: Runnable? = null
        val engage = Runnable {
            engaged = true
            repeats = 1
            button.text = getString(R.string.pane_key_repeat_count, repeats)
            tick = object : Runnable {
                override fun run() {
                    if (!engaged || repeats >= MAX_REPEAT_KEYS) return
                    repeats += 1
                    button.text = getString(R.string.pane_key_repeat_count, repeats)
                    confirmHandler.postDelayed(this, REPEAT_INTERVAL_MS)
                }
            }
            tick?.let { confirmHandler.postDelayed(it, REPEAT_INTERVAL_MS) }
        }
        button.setOnTouchListener { view, event ->
            if (paneKeyQueue.composing) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelActiveKeyRepeat?.invoke()
                    active = true
                    engaged = false
                    repeats = 0
                    cancelActiveKeyRepeat = {
                        active = false
                        engaged = false
                        repeats = 0
                        confirmHandler.removeCallbacks(engage)
                        tick?.let(confirmHandler::removeCallbacks)
                        button.isPressed = false
                        button.text = keyDisplayLabel(key)
                    }
                    confirmHandler.postDelayed(engage, REPEAT_HOLD_MS)
                    view.isPressed = true
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!active) return@setOnTouchListener true
                    active = false
                    cancelActiveKeyRepeat = null
                    confirmHandler.removeCallbacks(engage)
                    tick?.let(confirmHandler::removeCallbacks)
                    view.isPressed = false
                    val commitRepeat = shouldCommitRepeatKeys(engaged, event.actionMasked)
                    if (engaged) {
                        val count = repeats
                        engaged = false
                        button.text = keyDisplayLabel(key)
                        if (count > 0 && commitRepeat) {
                            viewModel.sendKeySequence(List(count) { key })
                        }
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        view.performClick()
                    }
                    true
                }
                else -> true
            }
        }
    }

    private fun render(state: PaneUiState) = with(binding) {
        if (lastRenderedState?.savedCopyVersion != null && lastRenderedState?.savedCopyVersion != state.savedCopyVersion) {
            retireSensitiveCustody()
            terminalText.text = ""; terminalStatusline.text = ""; terminalBlockContent.removeAllViews()
            transcriptBody.bind(agentName, emptyList(), false)
        }
        val copied = state.paneReadContext ?: state.transcriptReadContext ?: state.filesConfigContext
        if (copied != null && repository.isCurrent(copied)) {
            if (paneContentContext != null && (paneContentContext?.connection !== copied.connection || paneContentContext?.connectionIncarnation != copied.connectionIncarnation)) {
                retireSensitiveCustody()
                restoringDraft = true
                replyInput.setText("")
                restoringDraft = false
            }
            paneContentContext = copied
            repository.localDraftCustody(address, copied)?.let { local -> localDraftCustody = local; paneDraftKey = local.key }
        }
        if (state.mux?.name == "durable") {
            startActivity(destination.putOn(DurableChatActivity.intent(this@PaneActivity, address, binding.paneTitle.text.toString()),
                NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = address.paneId)))
            finish()
            return@with
        }
        currentState = state
        lastRenderedState = state
        val paneActor = state.paneReadContext?.takeIf(repository::isCurrent)
        val paneBody = state.pane
        if (paneActor != null && paneBody != null && renderedRevision == paneBody.revision && lastRawText == paneBody.text &&
            terminalOutputContext?.let(repository::isCurrent) != true
        ) {
            // PaneViewModel attaches this actor only to a successful fresh pane read. That is the
            // sole event allowed to restore link admission after an authority retirement.
            terminalOutputContext = paneActor
            retiredOutputFingerprint = null
        }
        val filesAllowed = terminalOutputContext?.let(::filesDiscoveryAllowed) == true
        val filesAdmissionChanged = filesAllowed != lastFilesDiscoveryAllowed
        // Transcript admission follows the accepted pane/config facts. Installing the first
        // mirror body must not retire callbacks already installed for an accepted transcript.
        val filesAdmissionReady = paneActor?.let(::filesDiscoveryAllowed) == true
        if (filesAdmissionReady != lastFilesAdmissionReady) filesAdmissionGeneration++
        lastFilesAdmissionReady = filesAdmissionReady
        filesButton.isEnabled = state.savedCopy == null && filesAdmissionReady
        lastFilesDiscoveryAllowed = filesAllowed
        if (recoverFromClosedPane(state)) return@with
        pendingSent?.let { sent ->
            state.pane?.let { pane ->
                if (pane.revision != sent.revision || pane.text != sent.paneText) clearPendingSent.run()
            }
        }
        if (state.mutationError != null || state.error != null) pendingReplyAttempt = null
        renderIdentity(state)
        paneProgress.isVisible = state.loading && state.pane == null
        val hasPane = state.pane != null
        val writeBlock = PaneWriteGate.block(address, state)
        val terminalWritable = writeBlock == null
        val analysisPane = state.pane
        if (analysisPane == null) {
            analyzedPaneRevision = null
            analyzedPaneText = null
            analyzedSemanticSurface = null
            analyzedNoEchoPrompt = null
            analyzedTerminalDraft = null
        } else if (analysisPane.revision != analyzedPaneRevision || analysisPane.text != analyzedPaneText) {
            // Herdr 0.7.x reports revision 0 on every read (HERDR_API.md), so the revision alone
            // analysed a pane once and never again: a dialog that had been answered stayed on
            // screen with its buttons until the pane was reopened (S25 Ultra, 2026-09-10).
            analyzedPaneRevision = analysisPane.revision
            analyzedPaneText = analysisPane.text
            analyzedSemanticSurface = AgentSemanticParser.detect(agentName, analysisPane.text, analysisPane.revision)
            analyzedNoEchoPrompt = TerminalComposerSemantics.noEchoPrompt(analysisPane.text)
            analyzedTerminalDraft = if (analyzedSemanticSurface?.ownsKeyboard != true && analyzedNoEchoPrompt == null) {
                TerminalComposerSemantics.terminalDraft(agentName, analysisPane.text)
            } else {
                null
            }
        }
        val detectedSurface = analyzedSemanticSurface
        val detectedNoEchoPrompt = analyzedNoEchoPrompt
        val detectedNoEchoSignature = noEchoSignature(state.pane, detectedNoEchoPrompt)
        if (detectedNoEchoPrompt == null) dismissedNoEchoSignature = null
        val effectiveNoEchoPrompt = detectedNoEchoPrompt.takeUnless {
            detectedNoEchoSignature != null && detectedNoEchoSignature == dismissedNoEchoSignature
        }
        if (effectiveNoEchoPrompt != null && noEchoPrompt == null) {
            // The local field remains available for an explicit Type handoff, but a value refused
            // at a no-echo prompt must never survive activity/process recreation on disk.
            persistPaneDraft("")
        }
        noEchoPrompt = effectiveNoEchoPrompt
        val observedTerminalDraft = analyzedTerminalDraft.takeIf {
            detectedSurface?.ownsKeyboard != true && noEchoPrompt == null
        }
        takenOverTerminalDraft?.let { taken ->
            if (observedTerminalDraft == null ||
                StableTerminalDraft.normalize(observedTerminalDraft.text) != StableTerminalDraft.normalize(taken.text)
            ) {
                takenOverTerminalDraft = null
            }
        }
        stableTerminalDraft = terminalDraftTracker.observe(
            observedTerminalDraft,
        )
        if (detectedSurface != semanticSurface) {
            semanticSurface = detectedSurface
            renderSemanticSurface(detectedSurface, state)
        } else {
            updateSemanticActionState(state)
        }
        renderPaneBody(state)
        val dialogPresent = detectedSurface?.ownsKeyboard == true
        val ordinaryInputBlocked = dialogPresent || noEchoPrompt != null
        if (dialogPresent && directTyping) setDirectTyping(false, announce = false)
        if (dialogPresent && drawer == ComposerDrawer.QUICK) showDrawer(ComposerDrawer.NONE)
        sendButton.isEnabled = if (directTyping) {
            true
        } else {
            terminalWritable && (state.composerReady || takenOverTerminalDraft != null) &&
                !state.sending && hasPane && !ordinaryInputBlocked
        }
        replyInput.isEnabled = terminalWritable && (directTyping || !state.sending && !ordinaryInputBlocked)
        composerChrome.isVisible = !zenMode && (hasPane || !state.loading)
        keysModeButton.isEnabled = terminalWritable && !state.sending && hasPane
        quickModeButton.isEnabled = terminalWritable && !state.sending && hasPane && !ordinaryInputBlocked
        agentModeButton.isVisible = state.commands.isNotEmpty()
        agentModeButton.isEnabled = terminalWritable && !state.sending && hasPane && !ordinaryInputBlocked
        renderComposerMediaControls()
        renderComposerNotices()
        renderPaneNavigation(state)
        if (renderedKeyPresets != state.keyPresets) bindExpandedKeys(state.keyPresets)
        switcherHandle.isVisible = !replyInput.hasFocus() && !directTyping && state.panes.isNotEmpty()
        val unsupportedKeys = state.unsupportedKeys.map { it.lowercase(Locale.ROOT) }.toSet()
        keyButtons.forEach { (button, keys) ->
            button.isEnabled = terminalWritable && !state.sending && hasPane &&
                keys.all { key -> MuxKeyGrammar.isSupported(key, unsupportedKeys) }
        }
        renderKeyQueue()
        renderKeyEcho(state)
        renderStatus(state)
        updateQuickReplyState(state)
        if (directTyping && (state.mutationError != null || !terminalWritable || !hasPane)) {
            setDirectTyping(false, announce = false)
        }
        if (state.clearReplyDraft) {
            pendingReplyAttempt?.takeIf { agentName != "codex" }?.let { attempt ->
                pendingSent = PendingSent(
                    text = attempt.text,
                    revision = state.pane?.revision ?: attempt.revision,
                    paneText = state.pane?.text ?: attempt.paneText,
                )
                confirmHandler.removeCallbacks(clearPendingSent)
                confirmHandler.postDelayed(clearPendingSent, PENDING_SENT_TIMEOUT_MS)
            }
            pendingReplyAttempt = null
            takenOverTerminalDraft = null
            pendingAttachment = null
            pendingAttachmentLabel = null
            pendingAttachmentMime = null
            pendingAttachmentBytes = null
            pendingAttachmentThumb = null
            renderAttachmentChip()
            replyInput.text?.clear()
            persistPaneDraft("")
            viewModel.onReplyDraftCleared()
        }
        renderPendingSent()
        renderBufferAffordance(state)
        if (drawer == ComposerDrawer.QUICK) populateQuickActions(state.quickReplies)
        state.pane?.let { pane ->
            latestRawText = pane.text
            latestRevision = pane.revision
            val renderedOrPending =
                (renderedRevision == pane.revision && lastRawText == pane.text) ||
                    (pendingTerminalRevision == pane.revision && pendingTerminalText == pane.text)
            val changed = !renderedOrPending
            val grownTarget = pendingScrollbackTarget
            if (grownTarget != null && state.loadedLines >= grownTarget) {
                pendingScrollbackTarget = null
                showTerminalRevision(
                    pane.text,
                    pane.revision,
                    scrollToBottom = false,
                    afterRender = {
                        restoreScrollbackAnchor()
                        setNewOutputAvailable(false)
                    },
                    acceptedContext = state.paneReadContext,
                )
            } else if (grownTarget != null && !state.loadingOlder) {
                pendingScrollbackTarget = null
                if (state.loadedLines > 0) {
                    showTerminalRevision(
                        pane.text,
                        pane.revision,
                        scrollToBottom = false,
                        afterRender = { restoreScrollbackAnchor(); setNewOutputAvailable(false) },
                        acceptedContext = state.paneReadContext,
                    )
                } else pendingScrollbackAnchor = null
            } else if (changed && renderedRevision == null) {
                showTerminalRevision(pane.text, pane.revision, scrollToBottom = true, acceptedContext = state.paneReadContext)
            } else if (changed && !findBar.isVisible && followingOutput) {
                showTerminalRevision(pane.text, pane.revision, scrollToBottom = true, acceptedContext = state.paneReadContext)
            } else if (changed) {
                // Freeze the actual visible snapshot. Restoring only scrollY lets inserted/reflowed
                // rows move underneath the reader and is not the web route's freeze contract.
                setNewOutputAvailable(true)
            }
        }
        // Supporting config can arrive after the accepted unchanged body. Revisit only this
        // admission transition, using the body's original actor; never mint replacement custody.
        if (filesAdmissionChanged && renderedTerminalText.isNotEmpty()) {
            if (!filesAllowed) retirePrintedPathCustody()
            renderTerminalContent(renderedTerminalText, confirmPrintedPaths = filesAllowed)
        }
    }

    private fun renderBufferAffordance(state: PaneUiState) = with(binding) {
        // The web affordance is part of the rendered buffer, so it stays absent until that buffer
        // exists; the overflow History action below is independently available from topology data.
        val paneSummary = currentPaneSummary(state).takeIf { !state.pane?.text.isNullOrEmpty() }
        // Keep the action in-place as a disabled Loading row until the grown response lands. The
        // requested target advances immediately, but the screen still represents the loaded window.
        val representedLines = state.loadedLines.takeIf { state.loadingOlder && it > 0 } ?: state.requestedLines
        bufferAffordance = PaneBufferPolicy.resolve(
            paneSummary, state.mux, representedLines, state.pane.takeUnless { state.loadingOlder },
        )
        paneBufferAction.isVisible = bufferAffordance.action != PaneBufferAction.NONE
        paneBufferAction.isEnabled = bufferAffordance.action != PaneBufferAction.LOAD_OLDER || !state.loadingOlder
        when (bufferAffordance.action) {
            PaneBufferAction.SHOW_HISTORY -> {
                paneBufferAction.setText(R.string.pane_scrollback_show_history)
                paneBufferAction.setIconResource(R.drawable.ic_history_transcript)
            }
            PaneBufferAction.LOAD_OLDER -> {
                paneBufferAction.setText(
                    if (state.loadingOlder) R.string.pane_scrollback_loading else R.string.pane_scrollback_load_older,
                )
                paneBufferAction.setIconResource(R.drawable.ic_history_load_older)
            }
            PaneBufferAction.NONE -> paneBufferAction.icon = null
        }
        val capabilityExplanation = bufferAffordance.muxExplanation ?: bufferAffordance.missingSessionAgent?.let {
            getString(R.string.pane_scrollback_no_session, it)
        }
        val depthExplanation = PaneReadDepthPresentation.explanation(
            state.pane,
            state.desiredLines,
            PaneScrollbackWindow.maxLines(state.mux),
            adapterLimitDeclared = state.mux?.readLimits?.verifiedMaximum() != null,
        )
        val explanation = listOfNotNull(capabilityExplanation, depthExplanation).joinToString(" ").ifBlank { null }
        paneBufferExplanation.text = explanation.orEmpty()
        paneBufferExplanation.isVisible = explanation != null
    }

    private fun loadOlderScrollback() {
        val child = binding.terminalScroll.getChildAt(0)
        val anchor = child?.let { PaneScrollAnchor(it.height, binding.terminalScroll.scrollY) }
        val target = viewModel.loadOlderScrollback() ?: return
        pendingScrollbackAnchor = anchor
        pendingScrollbackTarget = target
        followingOutput = false
        binding.paneBufferAction.isEnabled = false
        binding.paneBufferAction.setText(R.string.pane_scrollback_loading)
    }

    private fun restoreScrollbackAnchor() {
        val anchor = pendingScrollbackAnchor.also { pendingScrollbackAnchor = null } ?: return
        suppressScrollTracking = true
        binding.terminalScroll.post {
            val height = binding.terminalScroll.getChildAt(0)?.height ?: anchor.height
            binding.terminalScroll.scrollTo(
                0,
                PaneScrollbackWindow.restoreTop(anchor.height, anchor.top, height),
            )
            followingOutput = false
            binding.terminalScroll.post { suppressScrollTracking = false }
        }
    }

    private fun showTerminalRevision(
        text: String,
        revision: Long,
        scrollToBottom: Boolean,
        afterRender: (() -> Unit)? = null,
        acceptedContext: com.lateapex.collie.data.ScopedReadContext? = lastRenderedState?.paneReadContext,
    ) {
        if (pendingTerminalRevision == revision && pendingTerminalText == text) return
        pendingTerminalRevision = revision
        pendingTerminalText = text
        val generation = ++terminalRenderGeneration
        val context = acceptedContext?.takeIf(repository::isCurrent)
        val lightTheme = isLightTheme()
        val rawMode = displayPreferences.getBoolean(PREF_RAW, false)
        val claudePane = isClaudePane
        val displayAgent = agentName
        val omittedMarker = getString(R.string.pane_terminal_output_omitted)
        if (Build.FINGERPRINT == "robolectric") {
            commitTerminalRender(
                text,
                revision,
                prepareTerminalText(text, revision, lightTheme, rawMode, claudePane, displayAgent, omittedMarker),
                scrollToBottom,
                afterRender,
                context,
            )
            return
        }
        val textMetrics = TextViewCompat.getTextMetricsParams(binding.terminalText)
        val precompute = precomputeTerminalText
        terminalRenderJob?.cancel()
        terminalRenderJob = lifecycleScope.launch {
            val prepared = withContext(Dispatchers.Default) {
                val projection = prepareTerminalText(
                    text,
                    revision,
                    lightTheme,
                    rawMode,
                    claudePane,
                    displayAgent,
                    omittedMarker,
                )
                projection.copy(text = precompute(projection.text, textMetrics))
            }
            if (generation != terminalRenderGeneration || (context != null && !repository.isCurrent(context)) || pendingTerminalRevision != revision ||
                pendingTerminalText != text
            ) {
                return@launch
            }
            commitTerminalRender(text, revision, prepared, scrollToBottom, afterRender, context)
        }
    }

    private fun commitTerminalRender(
        text: String,
        revision: Long,
        prepared: PreparedTerminalText,
        scrollToBottom: Boolean,
        afterRender: (() -> Unit)?,
        context: com.lateapex.collie.data.ScopedReadContext?,
    ) {
        pendingTerminalRevision = null
        pendingTerminalText = null
        lastRawText = text
        renderedRevision = revision
        renderedTerminalText = prepared.text
        val fingerprint = outputFingerprint(revision, text)
        terminalOutputContext = context?.takeIf(repository::isCurrent)
        // A current actor is supplied only by PaneViewModel for a successful fresh pane read. It
        // can safely admit the exact same text after reconnection; an old redraw has no actor.
        if (terminalOutputContext != null || fingerprint != retiredOutputFingerprint) retiredOutputFingerprint = null
        renderedStatusRows = prepared.statusRows
        applyFindHighlights(resetCursor = false)
        afterRender?.invoke()
        if (!scrollToBottom) return
        suppressScrollTracking = true
        binding.terminalScroll.post {
            scrollMirrorToBottom()
            followingOutput = true
            setNewOutputAvailable(false)
            binding.terminalScroll.post { suppressScrollTracking = false }
        }
    }

    /**
     * ScrollView.fullScroll(FOCUS_DOWN) also moves FOCUS to the last focusable view it reaches,
     * which is the selectable mirror: every re-render in Type mode pulled focus off the composer
     * and the operator had to tap the field again per letter (S25 Ultra, 2026-09-10). Scroll the
     * offset only.
     */
    private fun scrollMirrorToBottom() = with(binding.terminalScroll) {
        val child = getChildAt(0) ?: return@with
        scrollTo(0, (child.bottom + paddingBottom - height).coerceAtLeast(0))
    }

    private fun resumeLatestOutput() {
        val revision = latestRevision
        if (revision != null) showTerminalRevision(latestRawText, revision, scrollToBottom = true)
        else {
            followingOutput = true
            scrollMirrorToBottom()
            setNewOutputAvailable(false)
        }
    }

    private fun terminalIsAtBottom(): Boolean {
        val child = binding.terminalScroll.getChildAt(0) ?: return true
        val remaining = child.height - binding.terminalScroll.height - binding.terminalScroll.scrollY
        return remaining <= dp(24)
    }

    private fun currentPaneSummary(state: PaneUiState): PaneSummary? = state.panes.firstOrNull {
        it.paneId == address.paneId && it.host == address.scope.host && it.session == address.scope.session
    }

    private fun updateQuickReplyState(state: PaneUiState) {
        if (pendingQuickReply == null) return
        if (state.sending) {
            quickReplyObservedSending = true
            return
        }
        if (!quickReplyObservedSending) return
        if (state.mutationError != null || state.error != null) {
            pendingQuickReply = null
            quickReplyObservedSending = false
            quickSuccessVisible = false
            if (drawer == ComposerDrawer.QUICK) populateQuickActions(state.quickReplies)
            return
        }
        if (!quickSuccessVisible) {
            quickSuccessVisible = true
            if (drawer == ComposerDrawer.QUICK) populateQuickActions(state.quickReplies)
            confirmHandler.postDelayed({
                pendingQuickReply = null
                quickReplyObservedSending = false
                quickSuccessVisible = false
                if (drawer == ComposerDrawer.QUICK) showDrawer(ComposerDrawer.NONE)
            }, QUICK_SUCCESS_MS)
        }
    }

    private data class PreparedTerminalText(val text: CharSequence, val statusRows: List<String>)

    private fun prepareTerminalText(
        text: String,
        revision: Long,
        lightTheme: Boolean,
        rawMode: Boolean,
        claudePane: Boolean,
        displayAgent: String,
        omittedMarker: String,
    ): PreparedTerminalText {
        val boundedText = TerminalRenderWindow.limit(text, omittedMarker)
        val parsed = AnsiParser().parse(
            boundedText,
            colourTransform = if (lightTheme) TerminalColourSpace::invertHue else { colour -> colour },
        )
        // A safety-only claim (currently Grok's unprobed checkbox grammar) still owns the keyboard,
        // but has no complete native representation. Keep that region verbatim in the transcript;
        // removing it in favour of an empty card would destroy context rather than fail closed.
        val projected = SemanticTerminalProjection.project(
            parsed,
            AgentSemanticParser.detect(displayAgent, boundedText, revision)?.takeIf(::hasNativeSemanticPresentation),
            rawMode,
        )
        val prepared = if (claudePane && !rawMode) {
            val chrome = ClaudeChromeFilter().split(
                projected,
                reflow = displayPreferences.getBoolean(PREF_WRAP, true),
            )
            PreparedTerminalText(TerminalLinks.apply(chrome.body), chrome.statusRows.map { it.toString() })
        } else {
            PreparedTerminalText(TerminalLinks.apply(projected), emptyList())
        }
        return prepared
    }

    /** Synchronous one-shot path for display toggles and deterministic view tests. */
    private fun renderTerminal(text: String) {
        val prepared = prepareTerminalText(
            text,
            renderedRevision ?: latestRevision ?: 0L,
            isLightTheme(),
            displayPreferences.getBoolean(PREF_RAW, false),
            isClaudePane,
            agentName,
            getString(R.string.pane_terminal_output_omitted),
        )
        renderedTerminalText = prepared.text
        renderedStatusRows = prepared.statusRows
        applyFindHighlights(resetCursor = false)
    }

    private fun renderSemanticSurface(surface: SemanticSurface?, state: PaneUiState) = with(binding) {
        semanticPanel.isVisible = surface != null && hasNativeSemanticPresentation(surface) && !zenMode &&
            !displayPreferences.getBoolean(PREF_RAW, false)
        semanticActions.removeAllViews()
        if (surface == null) return@with
        semanticKind.text = when (surface.kind) {
            SemanticKind.PROMPT_SELECT -> getString(R.string.pane_semantic_prompt)
            SemanticKind.WIZARD -> getString(R.string.pane_semantic_wizard)
            SemanticKind.PREVIEW_SELECT -> getString(R.string.pane_semantic_preview)
            SemanticKind.MULTI_SELECT -> getString(R.string.pane_semantic_multi)
            SemanticKind.MENU -> getString(R.string.pane_semantic_menu)
            SemanticKind.AUTOCOMPLETE -> getString(R.string.pane_semantic_suggestions)
        }
        val model = surface.nativeModel
        if (model == null || !hasNativeSemanticPresentation(surface)) {
            // A claimed region without a typed projection is not safe to operate. Raw mode remains
            // available and shows the original terminal bytes.
            semanticPanel.isVisible = false
            return@with
        }
        semanticTitle.text = model.title
        semanticDetail.isVisible = false
        when (model) {
            is NativeSemanticModel.Prompt -> renderNativePrompt(surface, model)
            is NativeSemanticModel.Wizard -> renderNativeWizard(surface, model)
            is NativeSemanticModel.Preview -> renderNativePreview(surface, model)
            is NativeSemanticModel.Multi -> renderNativeMulti(surface, model)
            is NativeSemanticModel.Menu -> renderNativeMenu(surface, model)
            is NativeSemanticModel.Autocomplete -> renderNativeAutocomplete(model)
        }
        updateSemanticActionState(state)
    }

    private fun hasNativeSemanticPresentation(surface: SemanticSurface): Boolean = when (val model = surface.nativeModel) {
        is NativeSemanticModel.Prompt -> model.options.isNotEmpty() || model.feedback?.focused == true
        is NativeSemanticModel.Wizard -> model.review || model.options.isNotEmpty()
        is NativeSemanticModel.Preview -> model.options.isNotEmpty()
        is NativeSemanticModel.Multi -> model.review || model.options.isNotEmpty()
        is NativeSemanticModel.Menu -> model.rawLines.isNotEmpty()
        is NativeSemanticModel.Autocomplete -> model.entries.isNotEmpty()
        null -> false
    }

    private fun renderNativePrompt(surface: SemanticSurface, model: NativeSemanticModel.Prompt) {
        binding.semanticDetail.text = model.family
        binding.semanticDetail.isVisible = true
        if (model.family == "omp-note-editor") {
            val note = model.feedback
            if (note?.focused == true && note.text.isEmpty()) {
                addSemanticEditorOffer(
                    getString(R.string.semantic_add_note),
                    getString(R.string.semantic_note_title),
                    "",
                    240,
                    getString(R.string.semantic_save),
                ) { viewModel.sendSemanticIntent(surface, SemanticIntent.OmpNoteSubmit(it)) }
            } else {
                binding.semanticActions.addView(messageText(note?.text.orEmpty()))
            }
            addSemanticStaticAction(surface, "cancel", getString(R.string.semantic_cancel))
            return
        }
        model.options.forEach { option ->
            option.actionId?.let { id ->
                surface.actions.firstOrNull { it.id == id }?.let { action ->
                    addSemanticOption(option.numberedLabel(), option.description, option.pointed, option.chosen) {
                        val pointerWalk = action.keys.lastOrNull() == "Enter" &&
                            action.keys.dropLast(1).all { it == "Up" || it == "Down" }
                        viewModel.sendSemanticIntent(
                            surface,
                            if (pointerWalk) SemanticIntent.PointerSelect(action) else SemanticIntent.Static(action),
                        )
                    }
                }
            }
        }
        model.feedback?.let { feedback ->
            when {
                feedback.focused -> binding.semanticActions.addView(messageText(
                    getString(R.string.semantic_feedback_focused) +
                        feedback.text.takeIf(String::isNotBlank)?.let { " ($it)" }.orEmpty(),
                ))
                feedback.text.isNotBlank() -> binding.semanticActions.addView(messageText(feedback.text))
                feedback.offered -> addSemanticEditorOffer(
                    getString(R.string.semantic_feedback_offer),
                    getString(R.string.semantic_feedback_title),
                    "",
                    240,
                    getString(R.string.semantic_send_feedback),
                ) { viewModel.sendSemanticIntent(surface, SemanticIntent.PromptFeedback(feedback.key, it)) }
            }
        }
        if (surface.interactionLocked && model.feedback == null) {
            binding.semanticActions.addView(messageText(getString(R.string.semantic_controls_locked)))
        }
    }

    private fun renderNativeWizard(surface: SemanticSurface, model: NativeSemanticModel.Wizard) {
        addSemanticStepper(model.steps, surface)
        if (model.review) {
            binding.semanticActions.addView(messageText(getString(R.string.semantic_review_answers)))
            model.answers.forEach { answer ->
                binding.semanticActions.addView(messageText("${answer.question}\n${answer.answer}"))
            }
            if (model.incomplete) binding.semanticActions.addView(messageText(getString(R.string.semantic_incomplete)))
            addSemanticStaticAction(surface, "submit", getString(R.string.semantic_submit_answers))
            addSemanticStaticAction(surface, "cancel", getString(R.string.semantic_cancel))
            return
        }
        model.options.forEach { option ->
            val action = option.actionId?.let { id -> surface.actions.firstOrNull { it.id == id } } ?: return@forEach
            val escape = option.label.startsWith("Chat about this", true)
            addSemanticOption(
                if (escape) "${option.numberedLabel()} · ${getString(R.string.semantic_ends_questions)}" else option.numberedLabel(),
                option.description,
                option.pointed,
                option.chosen,
            ) { viewModel.sendSemanticIntent(surface, SemanticIntent.Static(action)) }
        }
    }

    private fun renderNativePreview(surface: SemanticSurface, model: NativeSemanticModel.Preview) {
        addSemanticStepper(model.steps, surface)
        model.options.forEach { option ->
            addSemanticOption(option.numberedLabel(), option.description, option.pointed, option.chosen) {
                option.number?.let { viewModel.sendSemanticIntent(surface, SemanticIntent.PreviewOption(it)) }
            }
        }
        if (model.preview.isNotEmpty()) {
            val pointed = model.options.firstOrNull { it.pointed }?.label.orEmpty()
            binding.semanticActions.addView(messageText(
                "${getString(R.string.semantic_current_preview, pointed)}\n${model.preview.joinToString("\n")}",
            ).apply { typeface = Typeface.MONOSPACE })
        }
        when (model.note.state) {
            NoteState.EDITING -> binding.semanticActions.addView(messageText(
                getString(R.string.semantic_note_focused) +
                    model.note.text.takeIf(String::isNotBlank)?.let { " ($it)" }.orEmpty(),
            ))
            NoteState.ATTACHED -> {
                binding.semanticActions.addView(messageText(model.note.text))
                addSemanticEditorOffer(
                    getString(R.string.semantic_edit_note), getString(R.string.semantic_note_title), model.note.text,
                    300, getString(R.string.semantic_save),
                ) { viewModel.sendSemanticIntent(surface, SemanticIntent.PreviewNote(it, replacing = true)) }
                addSemanticButton(getString(R.string.semantic_remove_note)) {
                    viewModel.sendSemanticIntent(surface, SemanticIntent.PreviewNote("", replacing = true))
                }
            }
            NoteState.NONE -> addSemanticEditorOffer(
                getString(R.string.semantic_add_note), getString(R.string.semantic_note_title), "",
                300, getString(R.string.semantic_save),
            ) { viewModel.sendSemanticIntent(surface, SemanticIntent.PreviewNote(it, replacing = false)) }
        }
    }

    private fun renderNativeMulti(surface: SemanticSurface, model: NativeSemanticModel.Multi) {
        addSemanticStepper(model.steps, surface)
        if (surface.interactionLocked) {
            binding.semanticActions.addView(messageText(getString(R.string.semantic_controls_locked)))
            return
        }
        if (model.review) {
            if (model.incomplete) binding.semanticActions.addView(messageText(getString(R.string.semantic_incomplete)))
            if (surface.detail != "muse-checkbox-review") {
                addSemanticStaticAction(surface, "submit", getString(R.string.semantic_submit_answers))
                addSemanticStaticAction(surface, "cancel", getString(R.string.semantic_cancel))
                return
            }
            model.reviewSummaries.forEach { summary -> binding.semanticActions.addView(messageText(summary)) }
            surface.actions.firstOrNull { it.id == "review-submit" }?.let { action ->
                addSemanticButton(getString(R.string.semantic_submit_answers), emphasized = true) {
                    viewModel.sendSemanticIntent(surface, SemanticIntent.MultiReviewSelect(action))
                }
            }
            surface.actions.firstOrNull { it.id == "review-interrupt" }?.let { action ->
                addSemanticButton(getString(R.string.semantic_interrupt_turn)) {
                    viewModel.sendSemanticIntent(surface, SemanticIntent.MultiReviewSelect(action))
                }
            }
            addSemanticStaticAction(surface, "review-back", getString(R.string.semantic_edit_answers))
            return
        }
        model.options.forEach { option ->
            val mark = if (option.checked == true) "☑" else "☐"
            val action = option.actionId?.let { id -> surface.actions.firstOrNull { it.id == id } }
            if (action == null && surface.detail == "omp-multi") {
                binding.semanticActions.addView(messageText("$mark  ${option.label} — ${option.description.orEmpty()}"))
                return@forEach
            }
            action ?: return@forEach
            addSemanticOption("$mark  ${option.numberedLabel()}", option.description, option.pointed, false) {
                val intent = if (surface.detail == "muse-pointer-checkbox") {
                    SemanticIntent.MultiToggle(action)
                } else if (surface.detail == "omp-multi") {
                    SemanticIntent.OmpMultiToggle(action)
                } else {
                    SemanticIntent.Static(action)
                }
                viewModel.sendSemanticIntent(surface, intent)
            }
        }
        model.advanceLabel?.let { label ->
            addSemanticButton(label, emphasized = true) {
                viewModel.sendSemanticIntent(surface, SemanticIntent.MultiAdvance)
            }
        }
        model.escape?.let { escape ->
            surface.actions.firstOrNull { it.id == "escape" }?.let { action ->
                addSemanticButton("${escape.label} · ${getString(R.string.semantic_ends_questions)}") {
                    viewModel.sendSemanticIntent(surface, SemanticIntent.Static(action))
                }
            }
        }
    }

    private fun renderNativeMenu(surface: SemanticSurface, model: NativeSemanticModel.Menu) {
        binding.semanticActions.addView(messageText(model.rawLines.joinToString("\n")).apply {
            typeface = Typeface.MONOSPACE
        })
        if (model.upDown) {
            addSemanticStaticAction(surface, "up", getString(R.string.semantic_move_up))
            addSemanticStaticAction(surface, "down", getString(R.string.semantic_move_down))
        }
        if (model.leftRight) {
            model.currentValue?.let { binding.semanticActions.addView(messageText(it)) }
            addSemanticStaticAction(surface, "left", getString(R.string.semantic_previous_value))
            addSemanticStaticAction(surface, "right", getString(R.string.semantic_next_value))
        }
        model.actions.filterNot { it.id in setOf("up", "down", "left", "right") }.forEach { action ->
            addSemanticButton(action.label) { viewModel.sendSemanticIntent(surface, SemanticIntent.Static(action)) }
        }
    }

    private fun renderNativeAutocomplete(model: NativeSemanticModel.Autocomplete) {
        model.entries.forEach { entry ->
            addSemanticOption(entry.name, entry.description.takeIf(String::isNotBlank), false, false, null)
        }
    }

    private fun addSemanticStepper(steps: List<com.lateapex.collie.ui.terminal.Step>, surface: SemanticSurface) {
        if (steps.isEmpty()) return
        val previous = surface.actions.firstOrNull { it.id == "previous" }
        val next = surface.actions.firstOrNull { it.id == "next" }
        previous?.let { addSemanticButton("← ${getString(R.string.semantic_previous)}") {
            viewModel.sendSemanticIntent(surface, SemanticIntent.Static(it))
        } }
        binding.semanticActions.addView(messageText(steps.joinToString("  ") {
            "${if (it.answered) "☑" else "☐"} ${it.label}"
        }))
        next?.let { addSemanticButton("${getString(R.string.semantic_next)} →") {
            viewModel.sendSemanticIntent(surface, SemanticIntent.Static(it))
        } }
    }

    private fun addSemanticStaticAction(surface: SemanticSurface, id: String, label: String) {
        surface.actions.firstOrNull { it.id == id }?.let { action ->
            addSemanticButton(label) { viewModel.sendSemanticIntent(surface, SemanticIntent.Static(action)) }
        }
    }

    private fun addSemanticOption(
        label: String,
        description: String?,
        pointed: Boolean,
        chosen: Boolean,
        action: (() -> Unit)?,
    ) {
        val prefix = buildString {
            if (pointed) append("› ")
            if (chosen) append("✓ ")
        }
        addSemanticButton(prefix + label + description?.let { "\n$it" }.orEmpty(), onClick = action)
    }

    private fun com.lateapex.collie.ui.terminal.Option.numberedLabel(): String =
        number?.let { "$it. $label" } ?: label

    private fun addSemanticButton(label: String, emphasized: Boolean = false, onClick: (() -> Unit)?): MaterialButton {
        val button = outlinedButton(label).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isEnabled = onClick != null
            if (emphasized) setControlState(this, true)
            onClick?.let { handler ->
                tag = SEMANTIC_CONTROL_TAG
                setOnClickListener { handler() }
            }
        }
        binding.semanticActions.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })
        return button
    }

    private fun addSemanticEditorOffer(
        offer: String,
        title: String,
        initial: String,
        maxLength: Int,
        submitLabel: String,
        onSubmit: (String) -> Unit,
    ) {
        lateinit var offerButton: MaterialButton
        offerButton = addSemanticButton(offer) {
            offerButton.isVisible = false
            val editor = EditText(this).apply {
                hint = title
                setText(initial)
                setSelection(text.length)
                filters = arrayOf(InputFilter.LengthFilter(maxLength))
                minLines = 2
                maxLines = 5
            }
            binding.semanticActions.addView(editor, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            lateinit var controls: LinearLayout
            controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            controls.addView(outlinedButton(getString(R.string.semantic_cancel)).apply {
                tag = SEMANTIC_CONTROL_TAG
                setOnClickListener {
                    binding.semanticActions.removeView(editor)
                    binding.semanticActions.removeView(controls)
                    offerButton.isVisible = true
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            controls.addView(outlinedButton(submitLabel).apply {
                tag = SEMANTIC_CONTROL_TAG
                setOnClickListener {
                    val value = editor.text?.toString()?.trim().orEmpty()
                    if (value.isNotEmpty()) onSubmit(value)
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            binding.semanticActions.addView(controls)
            editor.requestFocus()
        }
    }

    private fun renderComposerNotices() = with(binding) {
        val draft = stableTerminalDraft
        terminalDraftNotice.isVisible = draft != null && noEchoPrompt == null && semanticSurface?.ownsKeyboard != true
        terminalDraftText.text = draft?.let { getString(R.string.pane_terminal_draft, it.text) }.orEmpty()
        terminalDraftTakeOver.isVisible = draft != null && !draft.opaque
        terminalDraftTakeOver.isEnabled = draft != null && !draft.opaque

        val prompt = noEchoPrompt
        noEchoNotice.isVisible = prompt != null && !directTyping
        noEchoText.text = prompt?.let { getString(R.string.pane_no_echo_prompt, it) }.orEmpty()
        noEchoDismiss.isEnabled = prompt != null
    }

    private fun takeOverTerminalDraft() {
        val draft = stableTerminalDraft?.takeUnless(TerminalDraft::opaque) ?: return
        if (directTyping) setDirectTyping(false, announce = false)
        val local = binding.replyInput.text?.toString().orEmpty()
        val merged = if (local.trim().isEmpty()) draft.text else "${local.trimEnd()}\n${draft.text}"
        binding.replyInput.setText(merged)
        binding.replyInput.setSelection(merged.length)
        takenOverTerminalDraft = draft
        terminalDraftTracker.markHandled(draft)
        stableTerminalDraft = null
        render(currentState)
        binding.replyInput.requestFocus()
    }

    private fun updateSemanticActionState(state: PaneUiState) {
        val surface = semanticSurface ?: return
        val enabled = PaneWriteGate.block(address, state) == null && state.pane != null &&
            !state.sending && !surface.interactionLocked
        fun update(view: View) {
            if (view.tag == SEMANTIC_CONTROL_TAG) view.isEnabled = enabled
            if (view is ViewGroup) view.children().forEach(::update)
        }
        update(binding.semanticActions)
    }

    private fun sendReplyWithConfirmation(draft: String) {
        // Media results are rebased into this draft. Do not submit an earlier draft while a
        // pending upload or transcription can still add content that success would clear.
        if (composerMediaBusy || speechRecorder.isRecording) return
        if (semanticSurface?.ownsKeyboard == true) {
            showTransientMessage(getString(R.string.pane_dialog_owns_input))
            return
        }
        if (noEchoPrompt != null) {
            showTransientMessage(getString(R.string.pane_no_echo_prompt, noEchoPrompt))
            return
        }
        val reason = DestructiveInput.reason(draft)
        if (reason == null) {
            resetDestructiveConfirm(render = false)
            beginReplySend(draft)
            return
        }
        if (sendConfirmation.confirm(draft)) {
            resetDestructiveConfirm(render = false)
            beginReplySend(draft)
            return
        }
        pendingDestructiveSend = PendingDestructiveSend(draft, reason)
        confirmHandler.removeCallbacks(clearDestructiveConfirm)
        confirmHandler.postDelayed(clearDestructiveConfirm, CONFIRM_TIMEOUT_MS)
        renderStatus(currentState)
    }

    private fun sendReplyDraft() {
        val draft = binding.replyInput.text?.toString().orEmpty()
        if (draft.isNotBlank() || pendingAttachment != null) sendReplyWithConfirmation(draft)
    }

    private fun beginReplySend(text: String) {
        val pane = currentState.pane
        val outgoing = outgoingReply(text)
        pendingReplyAttempt = PendingReplyAttempt(outgoing, pane?.revision, pane?.text)
        viewModel.sendReply(outgoing, takenOverTerminalDraft)
    }

    private fun outgoingReply(text: String): String =
        pendingAttachment?.let { "$it\n$text" } ?: text

    /** The attached upload shows as a removable chip; the path joins the outgoing text on send. */
    private fun renderAttachmentChip(): Unit = with(binding) {
        val path = pendingAttachment
        composerAttachmentChip.isVisible = path != null
        if (path != null) {
            // The photo picker names a pick by its media id and the bridge renames the copy, so no
            // file name here means anything to the operator (S25 Ultra, 2026-09-10).
            composerAttachmentChip.text = getString(R.string.pane_attachment_image)
            val filename = pendingAttachmentLabel
            val mime = pendingAttachmentMime
            val bytes = pendingAttachmentBytes
            if (filename != null && mime != null && bytes != null) {
                composerAttachmentChip.text = getString(R.string.pane_attachment_details, filename, mime, bytes)
            }
            composerAttachmentChip.contentDescription = composerAttachmentChip.text
            composerAttachmentChip.closeIconContentDescription = getString(R.string.pane_attachment_remove, composerAttachmentChip.text)
            composerAttachmentChip.chipIcon = pendingAttachmentThumb
                ?.let { android.graphics.drawable.BitmapDrawable(resources, it) }
                ?: ContextCompat.getDrawable(this@PaneActivity, R.drawable.ic_pane_attach)
            composerAttachmentChip.isChipIconVisible = true
            composerAttachmentChip.setOnCloseIconClickListener {
                pendingAttachment = null
                pendingAttachmentLabel = null
                pendingAttachmentMime = null
                pendingAttachmentBytes = null
                pendingAttachmentThumb = null
                renderAttachmentChip()
            }
        } else {
            composerAttachmentChip.text = ""
            composerAttachmentChip.contentDescription = null
            composerAttachmentChip.closeIconContentDescription = null
            composerAttachmentChip.chipIcon = null
            composerAttachmentChip.setOnCloseIconClickListener(null)
        }
        renderComposerMediaControls()
    }

    @VisibleForTesting
    internal fun acceptUploadForTest(path: String, thumbnail: android.graphics.Bitmap? = null) {
        pendingAttachment = path
        pendingAttachmentLabel = null
        pendingAttachmentMime = null
        pendingAttachmentBytes = null
        pendingAttachmentThumb = thumbnail
        renderAttachmentChip()
    }

    @VisibleForTesting
    internal fun outgoingReplyForTest(text: String): String = outgoingReply(text)

    @VisibleForTesting
    internal fun setDirectTypingForTest(active: Boolean) = setDirectTyping(active, announce = false)

    private fun renderPendingSent() {
        if (!::binding.isInitialized) return
        val accepted = currentState.codexAcceptedReplies
        binding.pendingSendNotice.maxLines = if (accepted.isNotEmpty()) 5 else 1
        binding.pendingSendNotice.setTextIsSelectable(accepted.isNotEmpty())
        binding.pendingSendNotice.text = if (accepted.isNotEmpty()) {
            getString(R.string.pane_codex_waiting_history, accepted.joinToString("\n\n"))
        } else pendingSent?.text?.let { getString(R.string.pane_pending_sent, it) }.orEmpty()
        binding.pendingSendNotice.isVisible = (accepted.isNotEmpty() || pendingSent != null) && !directTyping
        binding.pendingCodexDismiss.isVisible = accepted.isNotEmpty() && !directTyping
    }

    private fun resetDestructiveConfirm(render: Boolean = true) {
        confirmHandler.removeCallbacks(clearDestructiveConfirm)
        sendConfirmation.reset()
        pendingDestructiveSend = null
        if (render && ::binding.isInitialized) renderStatus(currentState)
    }

    private fun renderStatus(state: PaneUiState) = with(binding.errorText) {
        val pending = pendingDestructiveSend?.takeIf { sendConfirmation.isPending(it.draft) }
        if (pending != null) {
            text = getString(R.string.pane_destructive_confirm, pending.reason)
            isVisible = true
            setTextColor(getColor(R.color.collie_destructive))
            return@with
        }
        if (keyQueueDiscardConfirmation.isPending(KEY_QUEUE_DISCARD_CONFIRMATION)) {
            text = getString(R.string.pane_agent_confirm, getString(R.string.pane_key_clear_description))
            isVisible = true
            setTextColor(getColor(R.color.collie_muted))
            return@with
        }
        val saved = state.savedCopy?.let(::savedCopyCaption)
        maxLines = if (saved != null) Int.MAX_VALUE else 4
        text = listOfNotNull(saved, state.mutationError ?: state.error ?: state.status).joinToString("\n")
        isVisible = saved != null || state.mutationError != null || state.error != null || state.status != null
        setTextColor(getColor(if (state.mutationError != null || state.error != null) R.color.collie_error else R.color.collie_muted))
    }

    private fun toggleDrawer(target: ComposerDrawer) {
        if (directTyping) {
            setDirectTyping(false)
        }
        showDrawer(if (drawer == target) ComposerDrawer.NONE else target)
    }

    private var drawerHeaderHost: View? = null

    private fun showDrawer(target: ComposerDrawer): Boolean {
        if (drawer == ComposerDrawer.KEYS && target != ComposerDrawer.KEYS && paneKeyQueue.staged.isNotEmpty()) {
            if (!keyQueueDiscardConfirmation.confirm(KEY_QUEUE_DISCARD_CONFIRMATION)) {
                confirmHandler.removeCallbacks(clearKeyQueueDiscardConfirm)
                confirmHandler.postDelayed(clearKeyQueueDiscardConfirm, CONFIRM_TIMEOUT_MS)
                renderStatus(currentState)
                return false
            }
        }
        resetKeyQueueDiscardConfirm()
        if (drawer == ComposerDrawer.KEYS && target != ComposerDrawer.KEYS) {
            paneKeyQueue.clear()
            renderKeyQueue()
            resetKeysTrayPresentation()
        }
        if (drawer != ComposerDrawer.KEYS && target == ComposerDrawer.KEYS) resetKeysTrayPresentation()
        with(binding) {
            drawer = target
            composerDock.isVisible = target != ComposerDrawer.NONE
            keyRow.isVisible = target == ComposerDrawer.KEYS
            quickActionsContainer.isVisible = target == ComposerDrawer.QUICK
            composerDock.removeView(drawerHeaderHost)
            if (target == ComposerDrawer.KEYS || target == ComposerDrawer.QUICK) {
                drawerHeaderHost = drawerHeader(
                    getString(if (target == ComposerDrawer.KEYS) R.string.pane_mode_keys else R.string.pane_mode_quick),
                ) { showDrawer(ComposerDrawer.NONE) }
                composerDock.addView(drawerHeaderHost, 0)
            } else {
                drawerHeaderHost = null
            }
            setControlState(keysModeButton, target == ComposerDrawer.KEYS)
            setControlState(quickModeButton, target == ComposerDrawer.QUICK)
            if (target == ComposerDrawer.QUICK) populateQuickActions(currentState.quickReplies)
        }
        return true
    }

    /** A.11: drawers and sheets share one header vocabulary — a title and a × close. */
    private fun drawerHeader(title: String, onClose: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), 0, 0, 0)
            addView(TextView(this@PaneActivity).apply {
                id = R.id.composer_dock_title
                text = title
                textSize = 13f
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@PaneActivity, R.font.collie_ui)
                setTextColor(getColor(R.color.collie_foreground))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(androidx.appcompat.widget.AppCompatButton(this@PaneActivity).apply {
                id = R.id.composer_dock_close
                background = null
                contentDescription = getString(R.string.pane_dock_close)
                minWidth = dp(48)
                minimumHeight = dp(48)
                text = getString(R.string.pane_close_symbol)
                setTextColor(getColor(R.color.collie_muted))
                textSize = 22f
                isAllCaps = false
                setOnClickListener { onClose() }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }

    private fun resetKeyQueueDiscardConfirm(render: Boolean = true) {
        confirmHandler.removeCallbacks(clearKeyQueueDiscardConfirm)
        keyQueueDiscardConfirmation.reset()
        if (render && ::binding.isInitialized) renderStatus(currentState)
    }

    private fun setDirectTyping(active: Boolean, announce: Boolean = true) {
        with(binding) {
            if (directTyping == active || active && (composerMediaBusy || speechRecorder.isRecording)) return
            resetDestructiveConfirm(render = false)
            if (active) {
                if (semanticSurface?.ownsKeyboard == true) {
                    showTransientMessage(getString(R.string.pane_dialog_owns_input))
                    return
                }
                if (!viewModel.beginDirectTyping()) {
                    showTransientMessage(getString(R.string.pane_direct_wait))
                    return
                }
                // Ordinary input is deliberately disabled for no-echo prompts. Explicit Type
                // mode owns this field, so re-enable it before arming the terminal IME bridge.
                replyInput.isEnabled = true
                replyInput.beginDirectTyping()
            } else {
                viewModel.endDirectTyping()
                replyInput.endDirectTyping()
            }
            directTyping = active
            setControlState(typeModeButton, active)
            replyInput.hint = getString(if (active) R.string.pane_direct_hint else R.string.pane_reply_hint)
            sendButton.setImageResource(if (active) R.drawable.ic_composer_stop else R.drawable.ic_pane_send)
            sendButton.isEnabled = active || terminalWriteBlock() == null &&
                (currentState.composerReady || takenOverTerminalDraft != null) && !currentState.sending
            sendButton.contentDescription = getString(if (active) R.string.pane_direct_stop else R.string.pane_send)
            if (active) {
                replyInput.requestFocus()
                replyInput.post {
                    if (directTyping && !isFinishing && !isDestroyed) {
                        replyInput.requestFocus()
                        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                            .showSoftInput(replyInput, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            } else {
                val terminalWritable = terminalWriteBlock() == null
                typeModeButton.isEnabled = terminalWritable && currentState.pane != null && !currentState.sending
                replyInput.isEnabled = terminalWritable && !currentState.sending
                replyInput.clearFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(replyInput.windowToken, 0)
            }
            renderComposerNotices()
            renderComposerMediaControls()
            renderPendingSent()
        }
    }

    /**
     * A sticky modifier is a button whether or not it is armed: the idle state keeps the
     * outline (A.4: "⇧ Shift Ctrl Alt" read as plain text until armed). [setControlState]
     * swaps the background drawable, which wiped the MaterialButton stroke.
     */
    private fun setModifierState(button: MaterialButton, armed: Boolean) {
        button.isChecked = armed
        button.strokeWidth = dp(if (armed) 2 else 1)
        button.strokeColor = ColorStateList.valueOf(getColor(if (armed) R.color.collie_accent else R.color.collie_muted))
        button.backgroundTintList = ColorStateList.valueOf(
            if (armed) androidx.core.graphics.ColorUtils.setAlphaComponent(getColor(R.color.collie_accent), 0x14) else 0,
        )
        button.setTextColor(getColor(if (armed) R.color.collie_accent else R.color.collie_foreground))
    }

    private fun setControlState(button: View, selected: Boolean) {
        button.setBackgroundResource(if (selected) R.drawable.bg_collie_control_on else R.drawable.bg_collie_control_off)
        if (button is TextView) button.setTextColor(getColor(if (selected) R.color.collie_on_control_on else R.color.collie_muted))
    }

    private fun populateQuickActions(groups: List<QuickReplyGroup>): Unit = with(binding.quickActionsContainer) {
        removeAllViews()
        if (!currentState.composerReady) {
            addView(messageText(getString(R.string.pane_reply_unavailable)))
        }
        groups.forEach { group ->
            addView(TextView(this@PaneActivity).apply {
                text = group.title
                setTextColor(getColor(R.color.collie_muted))
                textSize = 10f
                setPadding(0, dp(8), 0, dp(4))
            })
            group.items.chunked(2).forEach { pair ->
                val row = LinearLayout(this@PaneActivity).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEach { reply ->
                    val label = when {
                        pendingQuickReply != reply -> reply
                        quickSuccessVisible -> getString(R.string.pane_quick_sent, reply)
                        else -> getString(R.string.pane_quick_sending)
                    }
                    row.addView(outlinedButton(label).apply {
                        isEnabled = terminalWriteBlock() == null && currentState.composerReady && !currentState.sending
                            && pendingQuickReply == null
                        setOnClickListener {
                            pendingQuickReply = reply
                            quickReplyObservedSending = false
                            quickSuccessVisible = false
                            populateQuickActions(groups)
                            beginReplySend(reply)
                        }
                    }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
                }
                addView(row)
            }
        }
        if (groups.isEmpty()) addView(messageText(getString(R.string.pane_quick_unavailable)))
    }

    private fun showAgentPalette() {
        if (directTyping) {
            setDirectTyping(false)
        }
        if (!showDrawer(ComposerDrawer.NONE)) return
        val commands = currentState.commands
        if (commands.isEmpty()) return
        val dialog = CollieBottomSheetDialog(this, getString(R.string.pane_agent_commands))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val search = EditText(this).apply {
            hint = getString(R.string.pane_agent_search, commands.size)
            isSingleLine = true
        }
        root.addView(search, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val paletteConfirmation = TimedConfirmation<String>(now = SystemClock::uptimeMillis)
        var queryValue = ""
        var expiry: Runnable? = null
        fun rebuild(query: String) {
            queryValue = query
            list.removeAllViews()
            val commonCount = commands.count(AgentCommand::common)
            if (query.isBlank() && commands.size > commonCount) {
                list.addView(messageText(getString(R.string.pane_agent_common_hint, commands.size)))
            }
            filterAgentCommands(commands, query)
                .forEach { command ->
                    val armed = command.dangerous && paletteConfirmation.isPending(command.command)
                    val label = if (armed) {
                        getString(R.string.pane_agent_confirm, command.command)
                    } else {
                        "${command.command}${command.argumentHint.takeIf(String::isNotBlank)?.let { "  $it" }.orEmpty()}\n${command.description}"
                    }
                    list.addView(outlinedButton(label).apply {
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        typeface = Typeface.MONOSPACE
                        minHeight = dp(56)
                        isEnabled = terminalWriteBlock() == null && !currentState.sending &&
                            (command.takesArgument || currentState.composerReady)
                        setOnClickListener {
                            if (command.takesArgument) {
                                insertReply("${command.command} ")
                                dialog.dismiss()
                            } else if (command.dangerous && !paletteConfirmation.confirm(command.command)) {
                                expiry?.let(confirmHandler::removeCallbacks)
                                rebuild(queryValue)
                                expiry = Runnable {
                                    paletteConfirmation.reset()
                                    rebuild(queryValue)
                                }.also { confirmHandler.postDelayed(it, CONFIRM_TIMEOUT_MS) }
                            } else {
                                paletteConfirmation.reset()
                                beginReplySend(command.command)
                                dialog.dismiss()
                            }
                        }
                    }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
        }
        search.addTextChangedListener(simpleTextWatcher {
            paletteConfirmation.reset()
            expiry?.let(confirmHandler::removeCallbacks)
            rebuild(it)
        })
        rebuild("")
        dialog.setSheetContent(root)
        dialog.setOnDismissListener {
            val pendingExpiry = expiry
            if (pendingExpiry != null) confirmHandler.removeCallbacks(pendingExpiry)
            restorePaneFocus()
        }
        dialog.show()
    }

    private fun insertReply(value: String) = with(binding.replyInput) {
        if (directTyping) setDirectTyping(false)
        val updated = ComposerActions.appendArgumentCommand(text?.toString().orEmpty(), value.trimEnd())
        setText(updated)
        requestFocus()
        setSelection(updated.length)
    }

    private fun renderPaneNavigation(state: PaneUiState) = with(binding) {
        val model = PaneTabStripModel.build(
            current = address,
            allPanes = state.panes,
            allTabs = state.tabs,
            visiblePreference = keyboardStripFold?.not() ?: nativePreferences.paneStripsVisible,
            canWrite = state.canWrite,
            mux = state.mux,
            servers = state.servers,
        )
        if (model == renderedTabStrip) {
            newTabButton.isEnabled = model.canCreateTab && !tabCreateInFlight
            return@with
        }
        renderedTabStrip = model
        val hasStrips = model.tabs.isNotEmpty() || model.panes.size > 1
        tabStrip.isVisible = !zenMode && model.visible
        showTabsButton.isVisible = !zenMode && hasStrips && !model.visible
        showTabsButton.text = resources.getQuantityString(R.plurals.pane_tabs_collapsed_count, model.tabs.size, model.tabs.size)
        showTabsButton.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_history_chevron_down, 0)
        newTabButton.isVisible = model.canCreateTab
        newTabButton.isEnabled = model.canCreateTab && !tabCreateInFlight
        tabItems.removeAllViews()
        model.tabs.forEach { item ->
            val label = item.tab.label.ifBlank { "${item.tab.number}" }
            tabItems.addView(outlinedButton(label).apply {
                applySelectedState(item.active)
                setIconResource(R.drawable.bg_pane_status_dot)
                iconTint = ColorStateList.valueOf(triageColour(item.bucket))
                iconSize = dp(8)
                iconPadding = dp(7)
                contentDescription = getString(
                    if (item.active) R.string.pane_tab_current_description else R.string.pane_tab_description,
                    label,
                )
                setOnLongClickListener {
                    showStripTabActions(item)
                    true
                }
                setOnClickListener {
                    if (item.active) showStripTabActions(item)
                    else item.target?.let(::openPane)
                }
            }, stripButtonParams())
        }
        paneScroll.isVisible = model.panes.size > 1
        paneItems.removeAllViews()
        model.panes.forEach { item ->
            val name = displayAgentTitle(item.pane.agent, item.pane.paneLabel ?: item.pane.sessionName ?: item.pane.soleTabName)
                ?: item.pane.agent.ifBlank { item.pane.paneId }
            val tag = item.pane.paneId.substringAfterLast(':')
            val label = "$name  $tag"
            paneItems.addView(outlinedButton(label).apply {
                applySelectedState(item.active)
                if (item.pane.kind == "shell" || item.pane.agent.equals("shell", ignoreCase = true)) {
                    setIconResource(agentIcon(item.pane.agent))
                    iconTint = null
                    iconSize = dp(14)
                } else {
                    setIconResource(R.drawable.bg_pane_status_dot)
                    iconTint = ColorStateList.valueOf(statusColour(item.pane.status.name.lowercase(Locale.ROOT)))
                    iconSize = dp(8)
                }
                iconPadding = dp(7)
                contentDescription = getString(
                    if (item.active) R.string.pane_strip_current_description else R.string.pane_strip_description,
                    label,
                )
                setOnLongClickListener {
                    showStripPaneActions(item)
                    true
                }
                setOnClickListener {
                    if (item.active) showStripPaneActions(item) else openPane(item.pane)
                }
            }, stripButtonParams())
        }
    }

    private fun stripButtonParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    ).apply { marginEnd = dp(4) }

    private fun triageColour(bucket: TriageBucket): Int = statusColour(
        when (bucket) {
            TriageBucket.NEEDS_YOU -> "blocked"
            TriageBucket.READY_UNSEEN -> "done"
            TriageBucket.WORKING -> "working"
            TriageBucket.RECENT -> "idle"
        },
    )

    private fun keyDisplayLabel(key: String): String {
        val label = when (key) {
            "Up" -> R.string.pane_key_up
            "Down" -> R.string.pane_key_down
            "Left" -> R.string.pane_key_left
            "Right" -> R.string.pane_key_right
            else -> return key
        }
        return getString(label)
    }

    private fun showStripTabActions(item: PaneTabItem) {
        val rename = structuralGate("renameTab", address)
        val close = structuralGate("closeTab", address)
        val title = item.tab.label.ifBlank { getString(R.string.tab_default, item.tab.number) }
        if (!rename.visibleAndEnabled && !close.visibleAndEnabled) {
            showUnavailableStructuralActions(title, listOf(rename, close), R.string.tab_changes_unsupported)
            return
        }
        val dialog = CollieBottomSheetDialog(this, title)
        lateinit var renderActions: () -> Unit
        renderActions = {
            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            if (rename.visibleAndEnabled) {
                content.addView(sheetActionButton(getString(R.string.tab_action_rename)) {
                    showRenameStripTab(dialog, item, renderActions)
                })
            }
            if (close.visibleAndEnabled) {
                content.addView(armedCloseButton(
                    dialog = dialog,
                    label = getString(R.string.tab_action_close),
                    warning = tabCloseConfirmLabel(item.tab),
                    onConfirmed = { closeStripTab(item) },
                ))
            }
            content.addView(sheetActionButton(getString(R.string.pane_action_cancel)) { dialog.dismiss() })
            dialog.setSheetContent(content)
        }
        renderActions()
        dialog.setOnDismissListener { restorePaneFocus() }
        dialog.show()
    }

    private fun showStripPaneActions(item: PaneStripItem) {
        val target = item.pane.address()
        val rename = structuralGate("renamePane", target)
        val close = structuralGate("closePane", target)
        val title = displayAgentTitle(item.pane.agent, item.pane.paneLabel ?: item.pane.sessionName ?: item.pane.soleTabName)
            ?: item.pane.agent.ifBlank { item.pane.paneId }
        if (!rename.visibleAndEnabled && !close.visibleAndEnabled) {
            showUnavailableStructuralActions(title, listOf(rename, close), R.string.pane_changes_unsupported)
            return
        }
        val dialog = CollieBottomSheetDialog(this, title)
        lateinit var renderActions: () -> Unit
        renderActions = {
            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            if (rename.visibleAndEnabled) {
                content.addView(sheetActionButton(getString(R.string.pane_action_rename)) {
                    showRenameStripPane(dialog, item.pane, renderActions)
                })
            }
            if (close.visibleAndEnabled) {
                content.addView(armedCloseButton(
                    dialog = dialog,
                    label = getString(R.string.pane_action_close),
                    warning = getString(R.string.pane_close_again),
                    onConfirmed = { closeStripPane(item) },
                ))
            }
            content.addView(sheetActionButton(getString(R.string.pane_action_cancel)) { dialog.dismiss() })
            dialog.setSheetContent(content)
        }
        renderActions()
        dialog.setOnDismissListener { restorePaneFocus() }
        dialog.show()
    }

    private val StructuralActionGate.visibleAndEnabled: Boolean
        get() = visible && enabled

    private fun showUnavailableStructuralActions(
        title: String,
        gates: List<StructuralActionGate>,
        @androidx.annotation.StringRes unsupported: Int,
    ) {
        val message = gates.firstNotNullOfOrNull { it.refusal }?.let(::hostRefusalText)
            ?: getString(
                when {
                    !currentState.canWrite -> R.string.pane_action_read_only
                    paneActionInFlight -> R.string.pane_action_in_progress
                    else -> unsupported
                },
            )
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(messageText(message))
        }
        CollieBottomSheetDialog(this, title).apply {
            content.addView(sheetActionButton(getString(R.string.pane_action_cancel)) { dismiss() })
            setSheetContent(content)
            setOnDismissListener { restorePaneFocus() }
            show()
        }
    }

    private fun showRenameStripTab(
        dialog: CollieBottomSheetDialog,
        item: PaneTabItem,
        onBack: () -> Unit,
    ) {
        if (!canMutatePane("renameTab")) return
        val field = EditText(this).apply {
            hint = getString(R.string.tab_label_hint)
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(MAX_PANE_LABEL_CHARS))
            setText(item.tab.label)
            setSelection(text.length)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(field)
            addView(sheetActionButton(getString(R.string.tab_action_rename)) {
                val label = field.text?.toString()?.trim().orEmpty()
                if (label.isNotEmpty()) {
                    dialog.dismiss()
                    mutateStructural(
                        "renameTab",
                        address,
                        getString(R.string.tab_action_rename),
                        { repository.renameTab(address.scope, item.tab.tabId, label) },
                    ) {
                        renderedTabStrip = null
                        viewModel.refresh()
                    }
                }
            })
            addView(sheetActionButton(getString(R.string.pane_action_cancel)) {
                returnToSheetActions(dialog, field, onBack)
            })
        }
        dialog.setSheetContent(content)
        field.post { field.requestFocus() }
    }

    private fun closeStripTab(item: PaneTabItem) {
        val fallback = if (item.active) {
            renderedTabStrip?.let { TabCloseNavigation.fallback(it.tabs, item.tab.tabId) }
        } else {
            null
        }
        mutateStructural(
            "closeTab",
            address,
            getString(R.string.tab_action_close),
            { repository.closeTab(address.scope, item.tab.tabId) },
        ) {
            when {
                !item.active -> {
                    renderedTabStrip = null
                    viewModel.refresh()
                }
                fallback != null -> openPane(fallback)
                else -> finish()
            }
        }
    }

    private fun showRenameStripPane(
        dialog: CollieBottomSheetDialog,
        pane: PaneSummary,
        onBack: () -> Unit,
    ) {
        val target = pane.address()
        if (!canMutatePane("renamePane", target)) return
        val field = EditText(this).apply {
            hint = getString(R.string.pane_rename_hint)
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(MAX_PANE_LABEL_CHARS))
            setText(pane.paneLabel.orEmpty())
            setSelection(text.length)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(field)
            addView(sheetActionButton(getString(R.string.pane_rename_save)) {
                val label = field.text?.toString()?.trim().orEmpty()
                dialog.dismiss()
                mutateStructural(
                    "renamePane",
                    target,
                    getString(R.string.pane_action_rename),
                    { repository.renamePane(target, label) },
                ) {
                    if (target == address) {
                        val title = label.ifEmpty {
                            displayAgentTitle(pane.agent, pane.sessionName)
                                ?: pane.tabLabel?.takeIf(String::isNotBlank)
                                ?: pane.workspaceLabel.ifBlank { pane.paneId }
                        }
                        binding.paneTitle.text = ownerQualifiedTitle(title)
                        binding.paneTitle.contentDescription = ownerQualifiedTitle(title)
                    }
                    renderedTabStrip = null
                    viewModel.refresh()
                }
            })
            addView(sheetActionButton(getString(R.string.pane_action_cancel)) {
                returnToSheetActions(dialog, field, onBack)
            })
        }
        dialog.setSheetContent(content)
        field.post { field.requestFocus() }
    }

    private fun closeStripPane(item: PaneStripItem) {
        val target = item.pane.address()
        mutateStructural(
            "closePane",
            target,
            getString(R.string.pane_action_close),
            { repository.closePane(target) },
        ) {
            if (item.active) finish() else {
                renderedTabStrip = null
                viewModel.refresh()
            }
        }
    }

    private fun PaneSummary.address(): PaneAddress = PaneAddress(Scope(host, session), paneId)

    private fun structuralGate(capability: String, target: PaneAddress): StructuralActionGate =
        PaneStructuralGate.action(
            capability,
            target,
            currentState.canWrite,
            currentState.mux,
            currentState.servers,
            paneActionInFlight,
        )

    private fun createCurrentWorkspaceTab() {
        if (!showDrawer(ComposerDrawer.NONE)) return
        val pane = currentPaneSummary() ?: return
        val model = renderedTabStrip ?: return
        if (!model.canCreateTab || tabCreateInFlight) return
        tabCreateInFlight = true
        binding.newTabButton.isEnabled = false
        lifecycleScope.launch {
            when (val result = currentActorResult { repository.createTab(address.scope, pane.workspaceId) } ?: return@launch) {
                is ApiResult.Success -> if (result.value.ok) {
                    result.value.pane?.let(::openCreatedPane)
                        ?: showTransientMessage(getString(R.string.pane_new_tab_failed))
                } else {
                    showTransientMessage(result.value.error ?: getString(R.string.pane_new_tab_failed))
                }
                is ApiResult.Failure -> showTransientMessage(MainViewModel.describe(resources, result.error))
                is ApiResult.NotModified -> showTransientMessage(getString(R.string.pane_new_tab_failed))
            }
            tabCreateInFlight = false
            renderedTabStrip = null
            renderPaneNavigation(currentState)
        }
    }

    private fun showPaneSwitcher() {
        if (!showDrawer(ComposerDrawer.NONE)) return
        val panes = currentState.panes
        if (panes.isEmpty()) return
        val dialog = CollieBottomSheetDialog(this, getString(R.string.pane_switcher_title))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var launchers = emptyList<Launcher>()
        var launcherHome = ""
        fun rebuild() {
            list.removeAllViews()
            val sections = paneSwitcherSections(
                launchers = launchers,
                launcherHome = launcherHome,
                launching = launchDuplicateLock.snapshot(),
            )
            sections.forEach { section ->
                when (section) {
                    is PaneSwitcherSection.Pinned -> {
                        list.addView(switcherSectionLabel(getString(R.string.pane_pinned_title)))
                        section.rows.forEach { addSwitcherPaneRow(list, dialog, it) }
                    }
                    is PaneSwitcherSection.Agents -> {
                        val title = switcherBucketLabel(section.bucket)
                        // Recent keeps the plain heading Working has (A.6) but stays foldable: its
                        // rows follow the dashboard's Recent state, and without a toggle a
                        // collapsed dashboard left the switcher's Recent empty (2026-09-11).
                        if (section.bucket == TriageBucket.RECENT) {
                            list.addView(switcherToggleLabel(title, section.open) {
                                nativePreferences.dashboardRecentOpen = !section.open
                                rebuild()
                            })
                        } else {
                            list.addView(switcherSectionLabel(title))
                        }
                        if (section.open) section.rows.forEach { addSwitcherPaneRow(list, dialog, it) }
                    }
                    is PaneSwitcherSection.Shells -> {
                        val title = getString(R.string.pane_switcher_shells)
                        list.addView(switcherFoldHeader(title, section.open) {
                            nativePreferences.dashboardShellsOpen = !section.open
                            rebuild()
                        })
                        if (section.open) section.rows.forEach { addSwitcherPaneRow(list, dialog, it) }
                    }
                    is PaneSwitcherSection.Launch -> {
                        val title = getString(R.string.pane_switcher_launch)
                        list.addView(switcherFoldHeader(title, section.open) {
                            nativePreferences.dashboardLaunchOpen = !section.open
                            rebuild()
                        })
                        section.refusal?.let { list.addView(messageText(hostRefusalText(it))) }
                        if (section.open) section.rows.forEach { launcher ->
                            val cwd = launcher.cwd?.takeIf(String::isNotBlank)?.let {
                                PaneSwitcherModel.shortenHome(it, section.home)
                            }
                            val label = listOfNotNull(launcher.label, cwd).joinToString("\n")
                            list.addView(outlinedButton(label).apply {
                                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                                minHeight = dp(52)
                                isEnabled = section.refusal == null && launcher.command !in section.launching
                                setOnClickListener {
                                    if (!launchDuplicateLock.tryStart(launcher.command)) return@setOnClickListener
                                    rebuild()
                                    val launchConnection = repository.connection.value
                                    val launchContext = repository.readContext(address.scope, address.paneId) ?: return@setOnClickListener
                                    lifecycleScope.launch {
                                        try {
                                            if (!confirmLauncher(this@PaneActivity, launcher, address.scope.host ?: launchConnection?.origin?.value.orEmpty())) return@launch
                                            if (!repository.isCurrent(launchContext)) return@launch
                                            when (val result = currentActorResult { repository.launch(launcher.command, address.scope, address.paneId) } ?: return@launch) {
                                                is ApiResult.Success -> if (result.value.ok) {
                                                    result.value.pane?.let {
                                                        dialog.dismiss()
                                                        openCreatedPane(it)
                                                    } ?: showTransientMessage(getString(R.string.pane_launch_failed))
                                                } else {
                                                    showTransientMessage(result.value.error ?: getString(R.string.pane_launch_failed))
                                                }
                                                is ApiResult.Failure -> showTransientMessage(
                                                    MainViewModel.describe(resources, result.error),
                                                )
                                                is ApiResult.NotModified -> showTransientMessage(
                                                    getString(R.string.pane_launch_failed),
                                                )
                                            }
                                        } finally {
                                            launchDuplicateLock.finish(launcher.command)
                                            if (!isFinishing && repository.isCurrent(launchContext)) rebuild()
                                        }
                                    }
                                }
                            }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        }
                    }
                }
            }
        }
        rebuild()
        root.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.setSheetContent(root)
        dialog.setOnDismissListener { restorePaneFocus() }
        dialog.show()
        lifecycleScope.launch {
            when (val result = currentActorResult { repository.launchers(address.scope) } ?: return@launch) {
                is ApiResult.Success -> {
                    launchers = result.value.launchers
                    launcherHome = result.value.home
                    if (dialog.isShowing) rebuild()
                }
                is ApiResult.Failure, is ApiResult.NotModified -> Unit
            }
        }
        if (nativePreferences.hapticsEnabled) {
            binding.switcherHandle.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun paneSwitcherSections(
        launchers: List<Launcher> = emptyList(),
        launcherHome: String = "",
        launching: Set<String> = emptySet(),
    ) = PaneSwitcherModel.sections(
        panes = currentState.panes,
        current = address,
        recentOpen = nativePreferences.dashboardRecentOpen,
        recentNewest = nativePreferences.dashboardRecentNewest,
        shellsPreference = nativePreferences.dashboardShellsOpen,
        launchers = launchers,
        launcherHome = launcherHome,
        launchPreference = nativePreferences.dashboardLaunchOpen,
        writesAuthorized = currentState.canWrite,
        mux = currentState.mux,
        servers = currentState.servers,
        launching = launching,
        pinned = currentState.paneReadContext?.let { panePins.matcher(it, repository::isCurrent) } ?: { false },
    )

    private fun addSwitcherPaneRow(list: LinearLayout, dialog: CollieBottomSheetDialog, row: SwitcherPaneRow) {
        val label = switcherPaneLabel(row)
        val button = outlinedButton(label).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = dp(56)
            isActivated = row.active
            applySelectedState(row.active)
            contentDescription = getString(
                if (row.active) R.string.pane_switcher_current_description
                else R.string.pane_switcher_pane_description,
                label,
            )
            setCompoundDrawablesRelativeWithIntrinsicBounds(agentIcon(row.pane.agent), 0, 0, 0)
            compoundDrawablePadding = dp(10)
            setOnClickListener {
                dialog.dismiss()
                if (!row.active) openPane(row.pane)
            }
        }
        // A.6: the current pane carries a 3dp start bar in the accent colour.
        val rowLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (row.active) {
                addView(View(this@PaneActivity).apply {
                    setBackgroundColor(getColor(R.color.collie_accent))
                }, LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        rowLayout.addView(
            button,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        list.addView(rowLayout, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun switcherPaneLabel(row: SwitcherPaneRow): String {
        val title = displayAgentTitle(row.pane.agent, row.pane.paneLabel ?: row.pane.sessionName ?: row.pane.soleTabName)
            ?: row.pane.agent.ifBlank { row.pane.paneId }
        val secondary = displayAgentTitle(row.pane.agent, row.secondary)
        return buildString {
            append(row.project)
            row.tab?.let { append(" · ").append(it) }
            append("\n").append(title)
            secondary?.takeUnless { it == title }?.let { append(" · ").append(it) }
        }
    }

    /** Paints the real switcher snapshot for the drag preview without making it interactive/modal. */
    private fun populateSwitcherPeek() = with(binding.switcherPeekContent) {
        removeAllViews()
        paneSwitcherSections().forEach { section ->
            when (section) {
                is PaneSwitcherSection.Pinned -> {
                    addView(switcherPreviewSection(getString(R.string.pane_pinned_title), false, true))
                    section.rows.forEach { addView(switcherPreviewPaneRow(it)) }
                }
                is PaneSwitcherSection.Agents -> {
                    val title = switcherBucketLabel(section.bucket)
                    addView(switcherPreviewSection(title, section.bucket == TriageBucket.RECENT, section.open))
                    if (section.open) section.rows.forEach { addView(switcherPreviewPaneRow(it)) }
                }
                is PaneSwitcherSection.Shells -> {
                    addView(switcherPreviewSection(getString(R.string.pane_switcher_shells), true, section.open))
                    if (section.open) section.rows.forEach { addView(switcherPreviewPaneRow(it)) }
                }
                is PaneSwitcherSection.Launch -> {
                    addView(switcherPreviewSection(getString(R.string.pane_switcher_launch), true, section.open))
                }
            }
        }
    }

    private fun switcherPreviewSection(label: String, fold: Boolean, open: Boolean): View =
        if (fold) {
            outlinedButton(
                getString(
                    R.string.pane_switcher_fold_label,
                    getString(if (open) R.string.pane_fold_open_symbol else R.string.pane_fold_closed_symbol),
                    label,
                ),
            ).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                minHeight = dp(48)
                isClickable = false
                isFocusable = false
            }
        } else {
            switcherSectionLabel(label)
        }

    private fun switcherPreviewPaneRow(row: SwitcherPaneRow) = outlinedButton(switcherPaneLabel(row)).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minHeight = dp(56)
        applySelectedState(row.active)
        setCompoundDrawablesRelativeWithIntrinsicBounds(agentIcon(row.pane.agent), 0, 0, 0)
        compoundDrawablePadding = dp(10)
        isClickable = false
        isFocusable = false
    }

    private fun switcherSectionLabel(label: String) = TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(getColor(R.color.collie_muted))
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(4), dp(16), dp(4), dp(5))
    }

    /** A plain section heading with the dashboard's chevron, for a section that folds. */
    private fun switcherToggleLabel(label: String, open: Boolean, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        isClickable = true
        isFocusable = true
        background = ContextCompat.getDrawable(this@PaneActivity, android.R.drawable.list_selector_background)
        contentDescription = getString(if (open) R.string.collapse_recent else R.string.expand_recent)
        addView(switcherSectionLabel(label), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(android.widget.ImageView(this@PaneActivity).apply {
            setImageResource(if (open) R.drawable.ic_history_chevron_down else R.drawable.ic_history_chevron_right)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8); topMargin = dp(8) })
        setOnClickListener { onClick() }
    }

    private fun switcherFoldHeader(label: String, open: Boolean, onClick: () -> Unit) =
        outlinedButton(
            getString(
                R.string.pane_switcher_fold_label,
                getString(if (open) R.string.pane_fold_open_symbol else R.string.pane_fold_closed_symbol),
                label,
            ),
        ).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            contentDescription = getString(
                if (open) R.string.pane_switcher_collapse else R.string.pane_switcher_expand,
                label,
            )
            setOnClickListener { onClick() }
        }

    private fun switcherBucketLabel(bucket: TriageBucket): String = getString(
        when (bucket) {
            TriageBucket.NEEDS_YOU -> R.string.pane_switcher_needs
            TriageBucket.READY_UNSEEN -> R.string.pane_switcher_ready
            TriageBucket.WORKING -> R.string.pane_switcher_working
            TriageBucket.RECENT -> R.string.pane_switcher_recent
        },
    )

    private fun hostRefusalText(refusal: HostWriteRefusal): String = when (refusal) {
        is HostWriteRefusal.Incompatible -> refusal.detail?.let {
            getString(R.string.pane_host_incompatible_detail, refusal.serverName, it)
        } ?: getString(R.string.pane_host_incompatible, refusal.serverName)
        is HostWriteRefusal.Unreachable -> getString(R.string.pane_host_unreachable, refusal.serverName)
    }

    private fun bindSwitcherPull() {
        var startY = 0f
        var velocityTracker: VelocityTracker? = null
        val density = resources.displayMetrics.density
        val touchSlopPx = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        binding.switcherHandle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = event.rawY
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    view.parent.requestDisallowInterceptTouchEvent(true)
                    populateSwitcherPeek()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val pullPx = (startY - event.rawY).coerceIn(0f, dp(SWITCHER_PEEK_DP).toFloat())
                    binding.composerChrome.translationY = -pullPx
                    binding.switcherPeek.isVisible = pullPx > touchSlopPx
                    binding.switcherPeek.translationY = (dp(SWITCHER_PREVIEW_HEIGHT_DP) - pullPx)
                        .coerceAtLeast(0f)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1_000)
                    val pullDp = (startY - event.rawY) / resources.displayMetrics.density
                    val upwardVelocityDpPerSecond = -(velocityTracker?.yVelocity ?: 0f) / density
                    binding.composerChrome.animate().translationY(0f).setDuration(SWITCHER_SETTLE_MS).start()
                    settleSwitcherPeek()
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    velocityTracker?.recycle()
                    velocityTracker = null
                    when (PaneSwitcherPullDecision.decide(
                        travelDp = pullDp,
                        touchSlopDp = touchSlopPx / density,
                        upwardVelocityDpPerSecond = upwardVelocityDpPerSecond,
                    )) {
                        PaneSwitcherRelease.TAP -> view.performClick()
                        PaneSwitcherRelease.OPEN -> showPaneSwitcher()
                        PaneSwitcherRelease.CANCEL -> Unit
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    binding.composerChrome.animate().translationY(0f).setDuration(SWITCHER_SETTLE_MS).start()
                    settleSwitcherPeek()
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    velocityTracker?.recycle()
                    velocityTracker = null
                    true
                }
                else -> true
            }
        }
    }

    private fun settleSwitcherPeek() {
        binding.switcherPeek.animate()
            .translationY(dp(SWITCHER_PREVIEW_HEIGHT_DP).toFloat())
            .setDuration(SWITCHER_SETTLE_MS)
            .withEndAction { binding.switcherPeek.isVisible = false }
            .start()
    }

    private fun openPane(pane: PaneSummary) {
        if (!showDrawer(ComposerDrawer.NONE)) return
        val fallback = listOf(pane.workspaceLabel, pane.tabLabel).filterNotNull().filter(String::isNotBlank).joinToString(" › ")
        val title = displayAgentTitle(pane.agent, pane.paneLabel ?: pane.sessionName ?: pane.soleTabName) ?: fallback.ifBlank { pane.paneId }
        startActivity(destination.putOn(Intent(this, PaneActivity::class.java).apply {
            putExtra(EXTRA_PANE_ID, pane.paneId)
            putExtra(EXTRA_HOST, pane.host)
            putExtra(EXTRA_SESSION, pane.session)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_META, getString(R.string.pane_agent_workspace_meta, pane.agent, pane.workspaceLabel))
            putExtra(EXTRA_AGENT, pane.agent)
            putExtra(EXTRA_CWD, pane.cwd)
            putExtra(EXTRA_TAB_LABEL, pane.tabLabel)
            putExtra(EXTRA_STATUS, pane.status.name.lowercase(Locale.ROOT))
        }, NavigationTarget(NavigationTargetKind.PANE, Scope(pane.host, pane.session), subjectId = pane.paneId)))
        finish()
    }

    private fun openCreatedPane(pane: CreatedPane) {
        startActivity(destination.putOn(Intent(this, PaneActivity::class.java).apply {
            putExtra(EXTRA_PANE_ID, pane.paneId)
            putExtra(EXTRA_HOST, address.scope.host)
            putExtra(EXTRA_SESSION, address.scope.session)
            putExtra(EXTRA_TITLE, pane.workspaceLabel)
            putExtra(EXTRA_META, getString(R.string.pane_created_shell_meta, pane.workspaceLabel))
            putExtra(EXTRA_AGENT, "shell")
            putExtra(EXTRA_CWD, pane.cwd)
            putExtra(EXTRA_TAB_LABEL, pane.tabId)
            putExtra(EXTRA_STATUS, STATUS_UNKNOWN)
            putExtra(EXTRA_FRESH_PANE, true)
        }, NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = pane.paneId)))
        finish()
    }

    @Suppress("UNUSED_PARAMETER")
    private fun showPaneActions(anchor: View) {
        val paneSummary = currentPaneSummary(currentState)
        val historyAvailable = PaneBufferPolicy.resolve(
            paneSummary,
            currentState.mux,
            currentState.requestedLines,
        ).action == PaneBufferAction.SHOW_HISTORY
        val dialog = CollieBottomSheetDialog(this, getString(R.string.pane_actions))
        fun renderActions() {
            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            content.addView(messageText(
                TopologyStatus.describe(currentState.mux, currentState.lastSuccessAt, System.currentTimeMillis()),
            ).apply { contentDescription = text })

            fun closingRow(label: String, enabled: Boolean = true, action: () -> Unit) {
                content.addView(sheetActionButton(label) {
                    dialog.dismiss()
                    action()
                }.apply { isEnabled = enabled })
            }

            closingRow(getString(R.string.pane_refresh)) { viewModel.refresh() }
            val pinActor = currentState.paneReadContext
            if (paneSummary != null && pinActor != null && pinActor.connection.isPaired && currentState.savedCopy == null && repository.isCurrent(pinActor)) {
                val pinned = panePins.isPinned(paneSummary, pinActor, repository::isCurrent)
                closingRow(getString(if (pinned) R.string.pane_unpin else R.string.pane_pin)) {
                    val current = currentPaneSummary() ?: return@closingRow
                    if (currentState.savedCopy != null || !repository.isCurrent(pinActor) ||
                        current.paneId != paneSummary.paneId || current.host != paneSummary.host ||
                        current.session != paneSummary.session || current.workspaceId != paneSummary.workspaceId ||
                        current.workspaceLabel != paneSummary.workspaceLabel) return@closingRow
                    if (panePins.setPinned(current, !pinned, currentState.panes, pinActor, repository::isCurrent)) {
                        populateSwitcherPeek()
                        showTransientMessage(getString(if (pinned) R.string.pane_unpin_saved else R.string.pane_pin_saved))
                    }
                }
            }

            if (currentState.canWrite) {
                val focus = PaneStructuralGate.action(
                    "setFocus", address, true, currentState.mux, currentState.servers, paneActionInFlight,
                )
                val rename = PaneStructuralGate.action(
                    "renamePane", address, true, currentState.mux, currentState.servers, paneActionInFlight,
                )
                val close = PaneStructuralGate.action(
                    "closePane", address, true, currentState.mux, currentState.servers, paneActionInFlight,
                )
                if (focus.visible) {
                    closingRow(getString(R.string.pane_action_focus), focus.enabled, ::focusPane)
                }
                if (rename.visible) {
                    content.addView(sheetActionButton(getString(R.string.pane_action_rename)) {
                        showRenameCurrentPane(dialog) { showPaneActions(anchor) }
                    }.apply { isEnabled = rename.enabled })
                }
                if (close.visible) {
                    content.addView(
                        sheetActionButton(getString(R.string.pane_action_close)) {
                            dialog.dismiss()
                            showCloseConfirmSheet()
                        }.apply {
                            id = R.id.pane_action_close_button
                            isEnabled = close.enabled
                        },
                    )
                }
                listOfNotNull(focus.refusal, rename.refusal, close.refusal).firstOrNull()?.let { refusal ->
                    content.addView(sheetActionButton(hostRefusalText(refusal)) {}.apply { isEnabled = false })
                }
            } else {
                content.addView(
                    sheetActionButton(getString(R.string.pane_action_read_only)) {}.apply { isEnabled = false },
                )
            }

            fun switchRow(label: String, id: Int, checked: Boolean, onToggle: (Boolean) -> Unit) {
                content.addView(
                    com.google.android.material.materialswitch.MaterialSwitch(this).apply {
                        this.id = id
                        text = label
                        isChecked = checked
                        minHeight = dp(48)
                        setPadding(dp(12), 0, dp(12), 0)
                        setOnCheckedChangeListener { _, value -> onToggle(value) }
                    },
                )
            }

            switchRow(
                getString(R.string.pane_action_wrap),
                R.id.pane_action_wrap,
                displayPreferences.getBoolean(PREF_WRAP, true),
            ) { checked ->
                displayPreferences.edit().putBoolean(PREF_WRAP, checked).apply()
                applyTerminalPreferences()
            }
            switchRow(
                getString(R.string.pane_action_raw),
                R.id.pane_action_raw,
                displayPreferences.getBoolean(PREF_RAW, false),
            ) { checked ->
                displayPreferences.edit().putBoolean(PREF_RAW, checked).apply()
                renderSemanticSurface(semanticSurface, currentState)
                renderTerminal(lastRawText.ifEmpty { latestRawText })
            }
            closingRow(getString(R.string.pane_action_find), action = ::openFind)
            if (historyAvailable) {
                closingRow(getString(R.string.pane_action_history), action = ::openHistory)
            }
            closingRow(getString(R.string.pane_action_processes)) {
                startActivity(destination.putOn(PaneProcessesActivity.intent(this, address),
                    NavigationTarget(NavigationTargetKind.PANE_PROCESSES, address.scope, subjectId = address.paneId)))
            }
            closingRow(getString(R.string.pane_action_cache)) {
                startActivity(destination.putOn(CacheWatchActivity.intent(this@PaneActivity, address),
                    NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = address.paneId)))
            }
            if (currentState.mux?.supportsNew("agentAutomation") == true) {
                closingRow(getString(R.string.agent_control_title)) { startActivity(destination.putOn(AgentControlActivity.intent(this, address),
                    NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId))) }
            }
            if (currentState.mux?.supportsNew("agentWaits") == true) {
                closingRow(getString(R.string.agent_waits_title)) { startActivity(destination.putOn(WaitsActivity.intent(this, address),
                    NavigationTarget(NavigationTargetKind.WAIT, address.scope, subjectId = address.paneId))) }
            }
            closingRow(getString(R.string.pane_action_agent_identity)) {
                startActivity(destination.putOn(AgentIdentityActivity.intent(this, address),
                    NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)))
            }


            closingRow(getString(R.string.pane_action_changes)) {
                startActivity(destination.putOn(ChangesActivity.intentForPane(
                    this,
                    address.paneId,
                    address.scope,
                    binding.paneTitle.text?.toString(),
                ), NavigationTarget(NavigationTargetKind.CHANGES, address.scope, subjectId = address.paneId)))
            }
            run {
                val zenLabel = if (zenMode) {
                    "✓ ${getString(R.string.pane_action_zen)}"
                } else {
                    getString(R.string.pane_action_zen)
                }
                closingRow(zenLabel) { setZenMode(!zenMode) }
            }
            if (currentState.mux?.supportsNew("paneLayout") == true) {
                closingRow(getString(R.string.pane_layout_controls), action = {
                    val captured = repository.readContext(address.scope, address.paneId)
                    if (captured == null || !repository.isCurrent(captured)) {
                        Toast.makeText(this, getString(R.string.pane_layout_stale), Toast.LENGTH_LONG).show()
                        return@closingRow
                    }
                    layoutLaunchContext = captured
                    layoutLauncher.launch(destination.putOn(Intent(this, LayoutActivity::class.java).apply {
                        putExtra(LayoutActivity.EXTRA_PANE_ID, address.paneId)
                        putExtra(LayoutActivity.EXTRA_HOST, address.scope.host)
                        putExtra(LayoutActivity.EXTRA_SESSION, address.scope.session)
                    }, NavigationTarget(NavigationTargetKind.LAYOUT, address.scope, subjectId = address.paneId)))
                })
            }
            if (currentState.mux?.supportsNew("portableLayouts") == true) {
                closingRow(getString(R.string.portable_layout_title), action = {
                    val captured = repository.readContext(address.scope, address.paneId)
                    if (captured == null || !repository.isCurrent(captured)) {
                        Toast.makeText(this, getString(R.string.portable_layout_stale), Toast.LENGTH_LONG).show()
                        return@closingRow
                    }
                    startActivity(destination.putOn(Intent(this, LayoutRecipesActivity::class.java).apply {
                        putExtra(LayoutRecipesActivity.EXTRA_PANE_ID, address.paneId)
                        putExtra(LayoutRecipesActivity.EXTRA_HOST, address.scope.host)
                        putExtra(LayoutRecipesActivity.EXTRA_SESSION, address.scope.session)
                    }, NavigationTarget(NavigationTargetKind.LAYOUT, address.scope, subjectId = address.paneId)))
                })
            }
            dialog.setSheetContent(content)
        }
        renderActions()
        dialog.setOnDismissListener { restorePaneFocus() }
        dialog.show()
    }

    private fun bindFind() = with(binding) {
        findQuery.addTextChangedListener(simpleTextWatcher { applyFindHighlights(resetCursor = true) })
        findPrevious.setOnClickListener { stepFind(-1) }
        findNext.setOnClickListener { stepFind(1) }
        findClose.setOnClickListener { closeFind() }
        findQuery.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER
            if (actionId != EditorInfo.IME_ACTION_SEARCH && !enter) {
                false
            } else {
                stepFind(if (event?.isShiftPressed == true) -1 else 1)
                true
            }
        }
        findQuery.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_ESCAPE) {
                closeFind()
                true
            } else {
                false
            }
        }
    }

    private fun openFind() = with(binding) {
        if (directTyping) setDirectTyping(false)
        if (!showDrawer(ComposerDrawer.NONE)) return@with
        followingOutput = false
        paneHeader.isVisible = false
        findBar.isVisible = true
        applyFindHighlights(resetCursor = true)
        focusWithKeyboard(findQuery)
    }

    /**
     * Focus a field and raise the keyboard once this window can take it. "Find in output" is
     * chosen on the pane-actions sheet, whose window still holds focus while it dismisses, so a
     * direct showSoftInput there left the field unfocused and the keyboard closed (S25 Ultra,
     * 2026-09-10). The request waits for the activity window to regain focus when it must.
     */
    private fun focusWithKeyboard(view: View) {
        pendingKeyboardFocus = null
        view.requestFocus()
        if (hasWindowFocus()) {
            WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.ime())
        } else {
            pendingKeyboardFocus = view
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val view = pendingKeyboardFocus ?: return
        pendingKeyboardFocus = null
        view.requestFocus()
        WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.ime())
    }

    private fun closeFind() = with(binding) {
        findBar.isVisible = false
        paneHeader.isVisible = !zenMode
        findQuery.text?.clear()
        findMatches = emptyList()
        findCursor = -1
        renderTerminalContent(renderedTerminalText)
        restorePaneFocus()
    }

    private fun stepFind(delta: Int) {
        findCursor = OutputFind.step(findMatches.size, findCursor, delta)
        applyFindHighlights(resetCursor = false)
    }

    private fun applyFindHighlights(resetCursor: Boolean) = with(binding) {
        val query = findQuery.text?.toString().orEmpty()
        val matches = OutputFind.matches(renderedTerminalText, query)
        if (resetCursor || matches != findMatches) findCursor = if (matches.isEmpty()) -1 else 0
        findMatches = matches
        if (findCursor !in matches.indices) findCursor = if (matches.isEmpty()) -1 else 0
        findCount.text = if (findCursor < 0) {
            getString(R.string.pane_find_count_empty)
        } else {
            getString(R.string.pane_find_count, findCursor + 1, matches.size)
        }
        findPrevious.isEnabled = matches.isNotEmpty()
        findNext.isEnabled = matches.isNotEmpty()
        if (query.isEmpty()) {
            renderTerminalContent(renderedTerminalText)
            return@with
        }
        val highlighted = SpannableString(renderedTerminalText)
        matches.forEach { match ->
            highlighted.setSpan(
                BackgroundColorSpan(getColor(R.color.collie_find_match)),
                match.start,
                match.endExclusive,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        matches.getOrNull(findCursor)?.let { match ->
            highlighted.setSpan(
                BackgroundColorSpan(getColor(R.color.collie_find_current)),
                match.start,
                match.endExclusive,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        renderTerminalContent(highlighted)
        val selected = matches.getOrNull(findCursor) ?: return@with
        terminalText.post { scrollToCurrentFindMatch(selected) }
    }

    /** §4 item 2: one rule picks transcript or mirror; a one-tap override survives until the reason changes. */
    private fun renderPaneBody(state: PaneUiState): Unit = with(binding) {
        val decided = PaneBodyDecision.decide(
            analyzedSemanticSurface,
            state.transcriptAvailable,
            displayPreferences.getBoolean(PREF_RAW, false),
            agentName,
        )
        if (decided.reason != lastBodyReason) {
            (application as CollieApplication).container.diagnostics.record(
                "paneBodyDecision",
                mapOf(
                    "body" to decided.body.name,
                    "reason" to decided.reason.name,
                    "previousReason" to lastBodyReason?.name,
                ),
            )
            bodyOverride = null
            lastBodyReason = decided.reason
        }
        val body = bodyOverride ?: decided.body
        showingTranscriptBody = body == PaneBody.TRANSCRIPT
        renderBodyModeRow(decided, body)
        chatPromptContext.showPrompt(state.lastPrompt.takeIf { showingTranscriptBody && state.transcriptAvailable == true && state.savedCopy == null && state.transcriptReadContext?.let(repository::isCurrent) == true })
        transcriptBody.isVisible = showingTranscriptBody
        terminalScroll.isVisible = body == PaneBody.MIRROR
        terminalStatusline.isVisible = body == PaneBody.MIRROR &&
            renderedStatusRows.isNotEmpty() && !displayPreferences.getBoolean(PREF_RAW, false)
        if (showingTranscriptBody) {
            val container = (application as CollieApplication).container
            val queueAction = state.transcriptSendNow
            val occupant = state.panes.firstOrNull {
                it.paneId == address.paneId && it.host == address.scope.host && it.session == address.scope.session
            }
            val queueKeysSupported = queueAction?.keys?.let { keys ->
                keys.isNotEmpty() && keys.size <= 12 && keys.all { MuxKeyGrammar.isSupported(it, state.unsupportedKeys) }
            } == true
            // TranscriptBody owns the actual turn batch. Supporting-state renders and tool
            // rebuilds preserve its quota while every rebuilt path still needs fresh confirmation.
            transcriptBody.bind(
                agent = agentName,
                entries = state.transcript,
                hasMore = state.transcriptHasMore,
                queued = state.transcriptQueued,
                sendNow = queueAction,
                sendNowEnabled = queueAction != null && queueKeysSupported &&
                    state.mux?.supportsNew("guardedQueuedSend") == true && occupant?.status == AgentStatus.WORKING &&
                    terminalWriteBlock() == null && !state.sending && !state.transcriptSendPending &&
                    state.transcriptSendAttempt?.sameQueue(queueAction) != true &&
                    semanticSurface == null && noEchoPrompt == null,
                sendNowPending = state.transcriptSendPending,
                sendNowAttempted = queueAction?.let { action -> state.transcriptSendAttempt?.sameQueue(action) } == true,
                imageLoader = destination.imageLoader,
                readContext = state.transcriptReadContext,
                filesAdmissionReady = state.transcriptReadContext?.let(::filesDiscoveryAllowed) == true,
                filesAdmissionGeneration = filesAdmissionGeneration,
            )
            terminalScroll.updatePadding(bottom = 0)
        } else {
            // The pinned statusline overlaps the mirror's last row unless the scroller reserves
            // its height; the body-mode switch re-renders without a terminal commit, so the
            // padding belongs here, next to the decision that shows or hides the row.
            when {
                !terminalStatusline.isVisible -> terminalScroll.updatePadding(bottom = 0)
                terminalStatusline.height > 0 -> terminalScroll.updatePadding(bottom = terminalStatusline.height)
                else -> terminalStatusline.doOnLayout { terminalScroll.updatePadding(bottom = it.height) }
            }
        }
    }

    private fun renderBodyModeRow(decided: PaneBodyMode, body: PaneBody): Unit = with(binding) {
        bodyModeRow.isVisible = decided.reason != PaneBodyReason.NO_JOURNAL && decided.reason != PaneBodyReason.PENDING
        // The row is the last child of terminal_surface so it draws over both bodies and takes
        // the tap; the bodies pad under it so their first row is never covered (S25 Ultra,
        // 2026-09-10: declared first, it was painted over and "Show terminal" never fired).
        bodyModeRow.doOnLayout { row ->
            val inset = if (row.isVisible) row.height else 0
            transcriptBody.updatePadding(top = inset)
            terminalScroll.updatePadding(top = inset)
        }
        if (!bodyModeRow.isVisible) {
            transcriptBody.updatePadding(top = 0)
            terminalScroll.updatePadding(top = 0)
        }
        bodyModeLabel.text = when {
            body == PaneBody.TRANSCRIPT -> getString(R.string.pane_body_showing_transcript)
            decided.reason == PaneBodyReason.DIALOG -> getString(R.string.pane_body_showing_mirror_dialog)
            decided.reason == PaneBodyReason.RAW -> getString(R.string.pane_body_showing_mirror_raw)
            else -> getString(R.string.pane_body_showing_mirror_no_journal)
        }
        bodyModeSwitch.text = getString(
            if (body == PaneBody.TRANSCRIPT) R.string.pane_body_switch_to_mirror else R.string.pane_body_switch_to_transcript,
        )
        // No transcript yet (a new agent's first dialog comes before its session log): offer no
        // switch to an empty body (S25 Ultra, 2026-09-11).
        bodyModeSwitch.isVisible = body == PaneBody.TRANSCRIPT || currentState.transcriptAvailable == true
        bodyModeSwitch.setOnClickListener {
            bodyOverride = if (body == PaneBody.TRANSCRIPT) PaneBody.MIRROR else PaneBody.TRANSCRIPT
            lastRenderedState?.let { render(it) }
        }
        bodyModeLabel.setOnClickListener { if (body == PaneBody.TRANSCRIPT) openHistory() }
    }

    private fun renderTerminalContent(highlighted: CharSequence, confirmPrintedPaths: Boolean = true) = with(binding) {
        // The mirror is text-selectable, so replacing its text pulls focus onto it: every keystroke
        // in Type mode re-rendered the mirror and the operator had to tap the field again for the
        // next letter (S25 Ultra, 2026-09-10). Whatever owned focus before the render keeps it.
        val focusedBefore = currentFocus?.takeIf { it !== terminalText && it !== terminalBlockContent }
        if (confirmPrintedPaths) updatePrintedPathLinks(highlighted)
        val spanActor = printedLinkContext
        val spanGeneration = printedLinkGeneration
        val spanRoot = printedLinkRoot
        val spanExpiry = printedLinkExpiresAt
        val linked = PrintedPathLinks.confirmedText(highlighted, printedLinkRefs, printedLinkConfirmed) { reference ->
            openPrintedPath(reference, spanActor, spanGeneration, spanRoot, spanExpiry)
        }
        renderTerminalBlocks(linked)
        terminalStatusline.text = renderedStatusRows.joinToString(" · ")
        terminalStatusline.isVisible = !showingTranscriptBody && renderedStatusRows.isNotEmpty() &&
            !displayPreferences.getBoolean(PREF_RAW, false)
        if (focusedBefore != null && !focusedBefore.hasFocus()) focusedBefore.requestFocus()
    }

    private fun retirePrintedPathCustody() {
        printedLinkGeneration++
        printedLinkText = null
        printedLinkContext = null
        printedLinkRefs = emptyList()
        printedLinkConfirmed = emptySet()
        printedLinkRoot = null
        printedLinkExpiresAt = 0L
    }

    private fun resetTranscriptLinkBudget() {
        synchronized(transcriptLinkBudgetLock) {
            ++transcriptLinkBudgetGeneration
            transcriptLinkPathsConfirmed.clear()
        }
    }

    /** Opaque comparison only: never retain another plaintext copy after authority retirement. */
    private fun outputFingerprint(revision: Long?, text: String): Pair<Long?, String> {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return revision to digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** A candidate becomes tappable only after a scoped Files/exist read confirms it. */
    private fun filesDiscoveryAllowed(context: com.lateapex.collie.data.ScopedReadContext): Boolean {
        val configActor = currentState.filesConfigContext ?: return false
        val paneActor = currentState.paneReadContext ?: return false
        return currentState.pane?.filesReadReady == true && repository.isCurrent(context) &&
            repository.isCurrent(configActor) && repository.isCurrent(paneActor) &&
            configActor.connection === context.connection && paneActor.connection === context.connection &&
            configActor.key == context.key && paneActor.key == context.key &&
            configActor.navigationGeneration == context.navigationGeneration &&
            paneActor.navigationGeneration == context.navigationGeneration
    }

    private fun updatePrintedPathLinks(displayed: CharSequence) {
        val source = displayed.toString()
        val context = terminalOutputContext?.takeIf(repository::isCurrent)
        if (context == null || !filesDiscoveryAllowed(context)) {
            retirePrintedPathCustody()
            return
        }
        if (source == printedLinkText && context == printedLinkContext && android.os.SystemClock.uptimeMillis() < printedLinkExpiresAt) return
        printedLinkText = source
        printedLinkContext = context
        printedLinkRefs = emptyList()
        printedLinkConfirmed = emptySet()
        printedLinkRoot = null
        printedLinkExpiresAt = 0L
        val generation = ++printedLinkGeneration
        if (context == null) return
        lifecycleScope.launch {
            if (!filesDiscoveryAllowed(context)) return@launch
            val target = com.lateapex.collie.network.FilesTarget.Pane(address.paneId)
            val root = when (val answer = repository.files(
                target,
                address.scope,
                dir = com.lateapex.collie.network.RelativeFilePath.parse("", allowRoot = true)!!,
                expectedContext = context,
            )) {
                is com.lateapex.collie.network.ApiResult.Success -> (answer.value as? com.lateapex.collie.network.FilesAnswer.Listing)?.root
                else -> null
            }
            if (generation != printedLinkGeneration || printedLinkText != source || !filesDiscoveryAllowed(context)) return@launch
            if (root == null) {
                // Missing/refused Files support leaves plain text. Retain only a bounded inert
                // lookup lease so a redraw cannot turn a failed request into an immediate retry.
                printedLinkExpiresAt = android.os.SystemClock.uptimeMillis() + PRINTED_LINK_TTL_MS
                renderTerminalContent(renderedTerminalText, confirmPrintedPaths = false)
                return@launch
            }
            val refs = PrintedPathLinks.extract(source, root)
            printedLinkRefs = refs
            printedLinkRoot = root
            val paths = refs.map { it.path }.distinct()
            if (paths.isEmpty()) { printedLinkExpiresAt = android.os.SystemClock.uptimeMillis() + PRINTED_LINK_TTL_MS; renderTerminalContent(renderedTerminalText); return@launch }
            val result = repository.filesExist(target, address.scope, paths, context)
            if (generation != printedLinkGeneration || printedLinkText != source || !filesDiscoveryAllowed(context)) return@launch
            if (result is com.lateapex.collie.network.ApiResult.Success) {
                printedLinkConfirmed = result.value.exists
                printedLinkExpiresAt = android.os.SystemClock.uptimeMillis() + PRINTED_LINK_TTL_MS
                renderTerminalContent(renderedTerminalText)
            }
        }
    }

    private fun openPrintedPath(
        reference: PrintedFileReference,
        context: com.lateapex.collie.data.ScopedReadContext?,
        capturedGeneration: Long,
        expectedRoot: String?,
        capturedExpiry: Long,
    ) {
        if (context == null || expectedRoot == null || capturedGeneration != printedLinkGeneration ||
            context !== printedLinkContext || context !== terminalOutputContext || expectedRoot != printedLinkRoot ||
            capturedExpiry != printedLinkExpiresAt || !filesDiscoveryAllowed(context)
        ) return
        if (android.os.SystemClock.uptimeMillis() >= capturedExpiry) {
            updatePrintedPathLinks(renderedTerminalText)
            return
        }
        lifecycleScope.launch {
            if (capturedGeneration != printedLinkGeneration || !filesDiscoveryAllowed(context) || context !== printedLinkContext || context !== terminalOutputContext || expectedRoot != printedLinkRoot || capturedExpiry != printedLinkExpiresAt) return@launch
            val answer = repository.files(
                com.lateapex.collie.network.FilesTarget.Pane(address.paneId), address.scope,
                dir = com.lateapex.collie.network.RelativeFilePath.parse("", allowRoot = true)!!,
                expectedContext = context,
            )
            val currentRoot = (answer as? com.lateapex.collie.network.ApiResult.Success)?.value
                .let { it as? com.lateapex.collie.network.FilesAnswer.Listing }?.root
            // Old awaited callbacks must not clear or refresh a replacement body's confirmation.
            if (capturedGeneration != printedLinkGeneration || !filesDiscoveryAllowed(context) || context !== printedLinkContext || context !== terminalOutputContext || expectedRoot != printedLinkRoot || capturedExpiry != printedLinkExpiresAt) return@launch
            if (currentRoot != expectedRoot) {
                printedLinkRoot = null
                printedLinkConfirmed = emptySet()
                printedLinkExpiresAt = 0L
                updatePrintedPathLinks(renderedTerminalText)
                return@launch
            }
            startActivity(destination.putOn(FilesActivity.intent(
                this@PaneActivity,
                com.lateapex.collie.network.FilesTarget.Pane(address.paneId),
                address.scope,
                path = reference.path.value,
                line = reference.line,
                openReference = true,
            ), NavigationTarget(NavigationTargetKind.FILES, address.scope, subjectId = address.paneId)))
        }
    }

    private fun decorateTranscriptFileReferences(
        view: android.widget.TextView,
        displayed: CharSequence,
        context: com.lateapex.collie.data.ScopedReadContext,
    ) {
        val source = displayed.toString().take(PrintedPathLinks.MAX_SOURCE_CHARS)
        if (!filesDiscoveryAllowed(context)) {
            view.text = PrintedPathLinks.withoutConfirmedPaths(displayed)
            return
        }
        val batchGeneration = synchronized(transcriptLinkBudgetLock) { transcriptLinkBudgetGeneration }
        val admissionGeneration = filesAdmissionGeneration
        val unconfirmed = PrintedPathLinks.withoutConfirmedPaths(displayed)
        view.text = unconfirmed
        lifecycleScope.launch {
            if (admissionGeneration != filesAdmissionGeneration || !filesDiscoveryAllowed(context)) return@launch
            val target = com.lateapex.collie.network.FilesTarget.Pane(address.paneId)
            val rootAnswer = repository.files(
                target, address.scope,
                dir = com.lateapex.collie.network.RelativeFilePath.parse("", allowRoot = true)!!,
                expectedContext = context,
            )
            val root = (rootAnswer as? com.lateapex.collie.network.ApiResult.Success)?.value
                .let { it as? com.lateapex.collie.network.FilesAnswer.Listing }?.root ?: return@launch
            if (admissionGeneration != filesAdmissionGeneration || !filesDiscoveryAllowed(context) || view.parent == null || view.text.toString() != source) return@launch
            val refs = PrintedPathLinks.extract(source, root)
            val paths = synchronized(transcriptLinkBudgetLock) {
                if (batchGeneration != transcriptLinkBudgetGeneration || admissionGeneration != filesAdmissionGeneration || !filesDiscoveryAllowed(context)) return@launch
                refs.map { it.path }.distinct().filter { path ->
                    if (path.value in transcriptLinkPathsConfirmed) true
                    else if (transcriptLinkPathsConfirmed.size < 64) {
                        transcriptLinkPathsConfirmed += path.value
                        true
                    } else false
                }
            }
            if (paths.isEmpty()) return@launch
            val answer = repository.filesExist(target, address.scope, paths, context)
            val existing = (answer as? com.lateapex.collie.network.ApiResult.Success)?.value?.exists ?: return@launch
            val batchCurrent = synchronized(transcriptLinkBudgetLock) { batchGeneration == transcriptLinkBudgetGeneration }
            if (!batchCurrent || admissionGeneration != filesAdmissionGeneration || !filesDiscoveryAllowed(context) || view.parent == null || view.text.toString() != source) return@launch
            view.text = PrintedPathLinks.confirmedText(unconfirmed, refs, existing) { reference ->
                openTranscriptFile(reference, context, root, admissionGeneration)
            }
            view.movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }
    }

    private fun openTranscriptFile(
        reference: PrintedFileReference,
        context: com.lateapex.collie.data.ScopedReadContext,
        expectedRoot: String,
        admissionGeneration: Long,
    ) {
        if (admissionGeneration != filesAdmissionGeneration || !filesDiscoveryAllowed(context)) return
        lifecycleScope.launch {
            if (admissionGeneration != filesAdmissionGeneration || !filesDiscoveryAllowed(context)) return@launch
            val target = com.lateapex.collie.network.FilesTarget.Pane(address.paneId)
            val listing = repository.files(
                target, address.scope,
                dir = com.lateapex.collie.network.RelativeFilePath.parse("", allowRoot = true)!!,
                expectedContext = context,
            ) as? com.lateapex.collie.network.ApiResult.Success ?: return@launch
            if ((listing.value as? com.lateapex.collie.network.FilesAnswer.Listing)?.root != expectedRoot || admissionGeneration != filesAdmissionGeneration || !filesDiscoveryAllowed(context)) return@launch
            val confirmed = repository.filesExist(target, address.scope, listOf(reference.path), context)
            if ((confirmed as? com.lateapex.collie.network.ApiResult.Success)?.value?.exists?.contains(reference.path.value) != true || admissionGeneration != filesAdmissionGeneration || !filesDiscoveryAllowed(context)) return@launch
            startActivity(destination.putOn(FilesActivity.intent(
                this@PaneActivity, target, address.scope,
                path = reference.path.value, line = reference.line, openReference = true,
            ), NavigationTarget(NavigationTargetKind.FILES, address.scope,
                subjectId = address.paneId, resourceId = reference.path.value)))
        }
    }

    private fun renderTerminalBlocks(highlighted: CharSequence) = with(binding) {
        val wrap = displayPreferences.getBoolean(PREF_WRAP, true)
        // The newest tables retain independent horizontal panning. Bounding the split prevents a
        // large coding transcript from recreating dozens of nested scroll containers every poll.
        val runs = if (wrap) TerminalTableRuns.find(highlighted).takeLast(MAX_PANNABLE_TABLE_RUNS) else emptyList()
        terminalHorizontalScroll.isVisible = runs.isEmpty()
        terminalBlockContent.isVisible = runs.isNotEmpty()
        val previousPan = renderedTerminalBlocks.mapNotNull { block ->
            (block.host as? android.widget.HorizontalScrollView)?.let { block.text.text.toString() to it.scrollX }
        }.toMap()
        terminalBlockContent.removeAllViews()
        renderedTerminalBlocks = emptyList()
        if (runs.isEmpty()) {
            if (highlighted is PrecomputedTextCompat && highlighted.params == TextViewCompat.getTextMetricsParams(terminalText)) {
                TextViewCompat.setPrecomputedText(terminalText, highlighted)
            } else {
                // A precomputed layout whose parameters no longer match is still a Spannable: the
                // view re-lays it out rather than throwing.
                terminalText.text = if (highlighted is PrecomputedTextCompat) SpannableString(highlighted) else highlighted
            }
            terminalText.movementMethod = if (terminalText.text is Spanned && (terminalText.text as Spanned).getSpans(0, terminalText.text.length, android.text.style.ClickableSpan::class.java).isNotEmpty()) {
                LinkMovementMethod.getInstance()
            } else android.text.method.ArrowKeyMovementMethod.getInstance()
            return@with
        }
        // Visible split blocks own accessibility in this mode; avoid measuring the same full text
        // a second time in the hidden flat view.
        terminalText.text = ""

        val blocks = mutableListOf<RenderedTerminalBlock>()
        var cursor = 0
        fun addBlock(start: Int, end: Int, pans: Boolean) {
            if (start >= end) return
            val text = highlighted.subSequence(start, end)
            val output = terminalBlockText(text, pans)
            val host: View = if (pans) {
                android.widget.HorizontalScrollView(this@PaneActivity).apply {
                    isFillViewport = false
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                    addView(output)
                    previousPan[text.toString()]?.let { offset -> post { scrollTo(offset, 0) } }
                }
            } else {
                output
            }
            terminalBlockContent.addView(
                host,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            blocks += RenderedTerminalBlock(start, end, host, output)
        }
        runs.forEach { run ->
            addBlock(cursor, run.start, pans = false)
            addBlock(run.start, run.endExclusive, pans = true)
            cursor = run.endExclusive
        }
        addBlock(cursor, highlighted.length, pans = false)
        renderedTerminalBlocks = blocks
    }

    private fun terminalBlockText(text: CharSequence, pans: Boolean) = TextView(this).apply {
        layoutParams = ViewGroup.LayoutParams(
            if (pans) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        includeFontPadding = false
        // The constant is inlined; this does not load the API-29 class on older Android.
        breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
        hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
        setLineSpacing(0f, 1.25f)
        setHorizontallyScrolling(pans)
        typeface = blockMonoTypeface
        textSize = nativePreferences.terminalFontSize.toFloat()
        setTextColor(if (isLightTheme()) LIGHT_MIRROR_FOREGROUND else DARK_MIRROR_FOREGROUND)
        setTextIsSelectable(true)
        // Focus must never scroll the mirror; its own follow logic places the reader.
        revealOnFocusHint = false
        movementMethod = LinkMovementMethod.getInstance()
        highlightColor = Color.TRANSPARENT
        this.text = text
        movementMethod = if (text is Spanned && text.getSpans(0, text.length, android.text.style.ClickableSpan::class.java).isNotEmpty()) LinkMovementMethod.getInstance() else android.text.method.ArrowKeyMovementMethod.getInstance()
        bindTerminalTap(this)
    }

    private fun bindTerminalTap(view: TextView) {
        var downX = 0f
        var downY = 0f
        var downAt = 0L
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downAt = event.eventTime
                }
                MotionEvent.ACTION_UP -> {
                    val text = view.text
                    val offset = view.getOffsetForPosition(event.x, event.y).coerceIn(0, text.length)
                    val onLink = (text as? Spanned)?.getSpans(offset, offset, URLSpan::class.java)?.isNotEmpty() == true
                    terminalTapBlocked = onLink || view.selectionStart != view.selectionEnd
                    val tap = kotlin.math.abs(event.x - downX) < slop && kotlin.math.abs(event.y - downY) < slop &&
                        event.eventTime - downAt < ViewConfiguration.getLongPressTimeout()
                    // The mirror is selectable, so in touch mode an unfocused mirror spends the first
                    // tap on taking focus and never delivers the click: tap-to-type took two taps
                    // (S25 Ultra, 2026-09-11). Let the view finish its own tap (focus, press state,
                    // long-press timer), then open the composer; a focused mirror still clicks.
                    if (tap && !terminalTapBlocked && !view.isFocused) {
                        view.onTouchEvent(event)
                        view.performClick()
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }
        view.setOnClickListener {
            if (terminalTapBlocked || view.selectionStart != view.selectionEnd) {
                terminalTapBlocked = false
                return@setOnClickListener
            }
            tapToType(view)
        }
    }

    private fun tapToType(view: TextView) {
        if (view.selectionStart != view.selectionEnd) return
        if (terminalWriteBlock() == null && semanticSurface?.ownsKeyboard != true && noEchoPrompt == null) {
            binding.replyInput.requestFocus()
            WindowCompat.getInsetsController(window, binding.replyInput)
                .show(WindowInsetsCompat.Type.ime())
        }
    }

    private fun terminalWriteBlock(): PaneWriteBlock? =
        if (::address.isInitialized) PaneWriteGate.block(address, currentState) else PaneWriteBlock.ReadOnly

    private fun noEchoSignature(pane: com.lateapex.collie.network.PaneReadResponse?, prompt: String?): String? =
        if (pane == null || prompt == null) null else "${pane.revision}\u0000$prompt"

    private fun scrollToCurrentFindMatch(match: OutputFind.Match? = findMatches.getOrNull(findCursor)) {
        val selected = match ?: return
        renderedTerminalBlocks.firstOrNull { selected.start in it.start until it.endExclusive }?.let { block ->
            val layout = block.text.layout ?: return@let
            val line = layout.getLineForOffset(selected.start - block.start)
            binding.terminalScroll.smoothScrollTo(
                0,
                binding.terminalContent.top + binding.terminalBlockContent.paddingTop +
                    block.host.top + layout.getLineTop(line),
            )
            return
        }
        val layout = binding.terminalText.layout ?: return
        val line = layout.getLineForOffset(selected.start)
        binding.terminalScroll.smoothScrollTo(
            0,
            binding.terminalContent.top + layout.getLineTop(line).coerceAtLeast(0),
        )
    }

    private fun openHistory() {
        val historyIntent = destination.putOn(HistoryActivity.intent(
            this,
            address,
            binding.paneTitle.text?.toString(),
            intent.nonBlankExtra(EXTRA_AGENT),
        ), NavigationTarget(NavigationTargetKind.HISTORY, address.scope, subjectId = address.paneId))
        startActivity(historyIntent)
    }

    private fun setZenMode(active: Boolean) = with(binding) {
        if (active && speechRecorder.isRecording) {
            showTransientMessage(getString(R.string.pane_recording))
            return@with
        }
        zenMode = active
        if (active && findBar.isVisible) closeFind()
        paneHeader.isVisible = !active
        semanticPanel.isVisible = !active && semanticSurface != null
        renderedTabStrip = null
        renderPaneNavigation(currentState)
        composerChrome.isVisible = !active && (currentState.pane != null || !currentState.loading)
        newOutputButton.text = if (active) "× ${getString(R.string.pane_action_zen)}" else getString(R.string.pane_new_output)
        newOutputButton.contentDescription = if (active) {
            "${getString(R.string.navigate_back)}: ${getString(R.string.pane_action_zen)}"
        } else {
            getString(R.string.pane_new_output_description)
        }
        newOutputButton.isVisible = active || newOutputAvailable
    }

    private fun setNewOutputAvailable(available: Boolean) {
        newOutputAvailable = available
        if (!zenMode) binding.newOutputButton.isVisible = available
    }

    private fun focusPane() {
        mutatePane("setFocus", getString(R.string.pane_action_focus), { repository.focusPane(address) }) {
            showTransientMessage(getString(R.string.pane_focus_done))
            viewModel.refresh()
        }
    }

    /** B.3: rename is its own titled sheet, prefilled with the name the pane already shows. */
    private fun showRenameCurrentPane(
        dialog: CollieBottomSheetDialog,
        onBack: () -> Unit,
    ) {
        if (!canMutatePane("renamePane")) return
        val pane = currentPaneSummary()
        // The pane's own name: the operator's label, else the agent's title. Never the
        // "space › tab" composite the header shows for an unlabelled pane, which Save would
        // otherwise persist as the label (S25 Ultra, 2026-09-10).
        val shownName = pane?.let { dashboardPaneText(it).let { text -> if (it.paneLabel.isNullOrBlank()) text.secondary else text.primary } }.orEmpty()
        dialog.dismiss()
        val sheet = CollieBottomSheetDialog(this, getString(R.string.pane_rename_title))
        val field = EditText(this).apply {
            id = R.id.pane_rename_input
            hint = getString(R.string.pane_rename_hint)
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(MAX_PANE_LABEL_CHARS))
            setText(shownName)
            setSelection(text.length)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(field)
            addView(sheetActionButton(getString(R.string.pane_rename_save)) {
                val label = field.text?.toString()?.trim().orEmpty()
                val clearedTitle = if (pane == null) {
                    address.paneId
                } else {
                    displayAgentTitle(pane.agent, pane.sessionName)
                        ?: pane.tabLabel?.takeIf(String::isNotBlank)
                        ?: pane.workspaceLabel.takeIf(String::isNotBlank)
                        ?: address.paneId
                }
                sheet.dismiss()
                mutatePane(
                    "renamePane",
                    getString(R.string.pane_action_rename),
                    { repository.renamePane(address, label) },
                ) {
                    val title = label.ifEmpty { clearedTitle }
                    binding.paneTitle.text = ownerQualifiedTitle(title)
                    binding.paneTitle.contentDescription = ownerQualifiedTitle(title)
                    showTransientMessage(
                        getString(if (label.isEmpty()) R.string.pane_rename_cleared else R.string.pane_rename_done),
                    )
                    viewModel.refresh()
                }
            })
            addView(sheetActionButton(getString(R.string.pane_action_cancel)) {
                field.clearFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(field.windowToken, 0)
                sheet.dismiss()
                onBack()
            })
        }
        sheet.setSheetContent(content)
        sheet.setOnDismissListener { restorePaneFocus() }
        sheet.show()
        field.post { field.requestFocus() }
    }

    @VisibleForTesting
    internal fun showRenameForTest() = showRenameCurrentPane(
        CollieBottomSheetDialog(this, getString(R.string.pane_actions)),
        {},
    )

    private fun closeCurrentPane() {
        val pane = currentPaneSummary()
        val actor = currentState.paneReadContext
        mutatePane(
            "closePane",
            getString(R.string.pane_action_close),
            { repository.closePane(address) },
        ) {
            if (pane != null && actor != null) panePins.dropAfterConfirmedClose(pane, actor, repository::isCurrent)
            finish()
        }
    }

    /** B.3: the destructive confirm is its own sheet — one message, one red button. */
    private fun showCloseConfirmSheet() {
        val sheet = CollieBottomSheetDialog(this, getString(R.string.pane_close_title))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(this).apply {
            text = getString(R.string.pane_close_confirm_message)
            textSize = 13f
            setTextColor(getColor(R.color.collie_foreground))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        })
        content.addView(sheetActionButton(getString(R.string.pane_action_close)) {
            sheet.dismiss()
            closeCurrentPane()
        }.apply {
            id = R.id.pane_close_again
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.collie_destructive))
            setTextColor(getColor(R.color.collie_on_destructive))
        })
        sheet.setSheetContent(content)
        sheet.setOnDismissListener { restorePaneFocus() }
        sheet.show()
    }

    private fun currentPaneSummary(): PaneSummary? = currentState.panes.firstOrNull {
        it.paneId == address.paneId && it.host == address.scope.host && it.session == address.scope.session
    }

    private fun canMutatePane(capability: String, target: PaneAddress = address): Boolean {
        val gate = structuralGate(capability, target)
        if (gate.enabled) return true
        showTransientMessage(
            gate.refusal?.let(::hostRefusalText)
                ?: getString(if (currentState.canWrite) R.string.pane_action_failed else R.string.pane_action_read_only),
        )
        return false
    }

    private fun mutatePane(
        capability: String,
        action: String,
        request: suspend () -> ApiResult<ActionResponse>,
        onSuccess: () -> Unit,
    ) = mutateStructural(capability, address, action, request, onSuccess)

    private fun mutateStructural(
        capability: String,
        target: PaneAddress,
        action: String,
        request: suspend () -> ApiResult<ActionResponse>,
        onSuccess: () -> Unit,
    ) {
        if (!canMutatePane(capability, target)) return
        paneActionInFlight = true
        lifecycleScope.launch {
            when (val result = currentActorResult { request() } ?: return@launch) {
                is ApiResult.Success -> if (result.value.ok) {
                    onSuccess()
                } else {
                    showTransientMessage(result.value.error ?: getString(R.string.pane_action_failed))
                }
                is ApiResult.NotModified -> showTransientMessage(getString(R.string.pane_action_failed))
                is ApiResult.Failure -> {
                    val uncertain = result.error is ApiFailure.Timeout || result.error is ApiFailure.Network ||
                        result.error is ApiFailure.Protocol
                    showTransientMessage(
                        if (uncertain) getString(R.string.pane_action_uncertain)
                        else getString(R.string.action_error, action, MainViewModel.describe(resources, result.error)),
                    )
                }
            }
            paneActionInFlight = false
        }
    }

    private fun applyTerminalPreferences() {
        val wrap = displayPreferences.getBoolean(PREF_WRAP, true)
        if (!displayPreferences.getBoolean(PREF_FONT_MIGRATED, false)) {
            if (displayPreferences.contains(PREF_FONT_SIZE)) {
                nativePreferences.terminalFontSize = displayPreferences.getInt(PREF_FONT_SIZE, DEFAULT_FONT_SIZE)
            }
            displayPreferences.edit().putBoolean(PREF_FONT_MIGRATED, true).remove(PREF_FONT_SIZE).apply()
        }
        val size = nativePreferences.terminalFontSize
        binding.terminalHorizontalScroll.horizontalPanEnabled = !wrap
        binding.terminalHorizontalScroll.isFillViewport = wrap
        binding.terminalHorizontalScroll.isHorizontalScrollBarEnabled = !wrap
        binding.terminalHorizontalScroll.overScrollMode =
            if (wrap) View.OVER_SCROLL_NEVER else View.OVER_SCROLL_IF_CONTENT_SCROLLS
        binding.terminalText.layoutParams = binding.terminalText.layoutParams.apply {
            width = if (wrap) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        binding.terminalText.setHorizontallyScrolling(!wrap)
        binding.terminalText.movementMethod = LinkMovementMethod.getInstance()
        binding.terminalText.highlightColor = Color.TRANSPARENT
        binding.terminalSurface.setBackgroundColor(if (isLightTheme()) LIGHT_MIRROR_BACKGROUND else DARK_MIRROR_BACKGROUND)
        binding.terminalText.setTextColor(if (isLightTheme()) LIGHT_MIRROR_FOREGROUND else DARK_MIRROR_FOREGROUND)
        val mono = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.collie_mono) ?: Typeface.MONOSPACE
        binding.terminalText.typeface = mono
        binding.terminalStatusline.typeface = mono
        binding.terminalText.textSize = size.toFloat()
        binding.replyInput.textSize = nativePreferences.draftFontSize.toFloat()
        // The rendered text was precomputed for the previous size and typeface; setting it again
        // throws (PrecomputedText parameters must match the view), which crashed the pane on the
        // Display drawer's +/- (S25 Ultra, 2026-09-10). Lay it out afresh from the raw text.
        if (renderedTerminalText.isNotEmpty()) renderTerminal(lastRawText.ifEmpty { latestRawText })
    }

    private fun isLightTheme(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES

    private fun ownerQualifiedTitle(title: String): String =
        listOfNotNull(destination.ownerDisplayName, title.takeIf(String::isNotBlank)).joinToString(" · ")

    private fun showTransientMessage(message: String) {
        binding.errorText.text = message
        binding.errorText.setTextColor(getColor(R.color.collie_muted))
        binding.errorText.isVisible = true
    }

    private fun recoverFromClosedPane(state: PaneUiState): Boolean {
        if (closedPaneRedirected) return true
        val present = state.panes.any {
            it.paneId == address.paneId && it.host == address.scope.host && it.session == address.scope.session
        }
        if (!panePresenceTracker.shouldEvict(state.topologyKnown, present)) return false
        closedPaneRedirected = true
        Toast.makeText(this, R.string.pane_closed, Toast.LENGTH_SHORT).show()
        repository.selectScope(address.scope)
        startActivity(destination.putOn(Intent(this, DashboardActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }, NavigationTarget(NavigationTargetKind.SERVER_HOME, address.scope)))
        finish()
        return true
    }

    private fun restorePaneFocus() {
        binding.root.requestFocus()
        keyboardStripFold = null
        renderedTabStrip = null
        renderPaneNavigation(currentState)
        binding.switcherHandle.isVisible = !directTyping && currentState.panes.isNotEmpty()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
    }

    private fun outlinedButton(label: String) = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = label
        isAllCaps = false
        minHeight = dp(48)
        setTextColor(getColor(R.color.collie_foreground))
    }

    private fun sheetActionButton(label: String, action: () -> Unit) = outlinedButton(label).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setOnClickListener { action() }
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
    }

    /** A destructive sheet row arms in place; only the second tap crosses the guarded write path. */
    private fun armedCloseButton(
        dialog: CollieBottomSheetDialog,
        label: String,
        warning: String,
        onConfirmed: () -> Unit,
    ): MaterialButton {
        var armed = false
        lateinit var button: MaterialButton
        button = sheetActionButton(label) {
            if (!armed) {
                armed = true
                button.text = warning
                button.contentDescription = warning
                button.backgroundTintList = ColorStateList.valueOf(getColor(R.color.collie_destructive))
                button.setTextColor(getColor(R.color.collie_on_destructive))
            } else {
                dialog.dismiss()
                onConfirmed()
            }
        }
        return button
    }

    private fun tabCloseConfirmLabel(tab: TabSummary): String = if (tab.paneCount > 0) {
        resources.getQuantityString(R.plurals.tab_close_again, tab.paneCount, tab.paneCount)
    } else {
        getString(R.string.tab_close_again_plain)
    }

    private fun returnToSheetActions(
        dialog: CollieBottomSheetDialog,
        field: EditText,
        renderActions: () -> Unit,
    ) {
        field.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(field.windowToken, 0)
        renderActions()
        dialog.findViewById<View>(R.id.collie_sheet_content)?.requestFocus()
    }

    private fun MaterialButton.applySelectedState(selected: Boolean) {
        isSelected = selected
        if (selected) {
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.collie_primary))
            setTextColor(getColor(R.color.collie_on_primary))
        }
    }

    private fun messageText(label: String) = TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(getColor(R.color.collie_muted))
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun simpleTextWatcher(onChange: (String) -> Unit) = object : android.text.TextWatcher {
        override fun beforeTextChanged(value: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(value: CharSequence?, start: Int, before: Int, count: Int) = onChange(value?.toString().orEmpty())
        override fun afterTextChanged(value: android.text.Editable?) = Unit
    }

    private fun statusColour(status: String): Int = PaneStatusVocabulary.colour(this, status)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun Intent.nonBlankExtra(name: String): String? = getStringExtra(name)?.trim()?.takeIf(String::isNotEmpty)

    private enum class ComposerDrawer { NONE, KEYS, QUICK }

    private data class PendingDestructiveSend(val draft: String, val reason: String)
    private data class PendingReplyAttempt(val text: String, val revision: Long?, val paneText: String?)
    private data class PendingSent(val text: String, val revision: Long?, val paneText: String?)
    private data class PendingKeyEcho(
        val button: MaterialButton,
        val label: CharSequence,
        val contentDescription: CharSequence?,
        val keys: List<String>,
        var accepted: Boolean = false,
    )
    private data class PaneScrollAnchor(val height: Int, val top: Int)
    private data class RenderedTerminalBlock(
        val start: Int,
        val endExclusive: Int,
        val host: View,
        val text: TextView,
    )

    companion object {
        private const val MAX_PANNABLE_TABLE_RUNS = 1
        private const val PRINTED_LINK_TTL_MS = 60_000L
        private const val STATUS_UNKNOWN = "unknown"
        private const val DISPLAY_PREFERENCES = "collie_pane_display"
        private const val PREF_WRAP = "wrap_lines"
        private const val PREF_RAW = "raw_terminal"
        private const val PREF_FONT_SIZE = "terminal_font_size"
        private const val PREF_FONT_MIGRATED = "terminal_font_migrated_to_native"
        private const val DEFAULT_FONT_SIZE = 10
        private const val MAX_PANE_LABEL_CHARS = 120
        private const val SWITCHER_PEEK_DP = 120
        private const val SWITCHER_PREVIEW_HEIGHT_DP = 320
        private const val SWITCHER_SETTLE_MS = 140L
        private const val USER_SCROLL_SETTLE_MS = 650L
        private const val CONFIRM_TIMEOUT_MS = 3_000L
        private const val KEY_QUEUE_DISCARD_CONFIRMATION = "discard"
        private const val SEMANTIC_CONTROL_TAG = "semantic_control"
        private const val QUICK_SUCCESS_MS = 650L
        private const val PENDING_SENT_TIMEOUT_MS = 6_000L
        private const val REPEAT_HOLD_MS = 350L
        private const val REPEAT_INTERVAL_MS = 90L
        private const val MAX_REPEAT_KEYS = 25
        private const val KEY_ECHO_TIMEOUT_MS = 3_000L
        private const val KEY_ECHO_DONE_MS = 650L
        private const val KEY_QUEUE_CLEAR_TAG = "key_queue_clear"
        private val DARK_MIRROR_BACKGROUND = Color.rgb(10, 10, 10)
        private val DARK_MIRROR_FOREGROUND = Color.rgb(250, 250, 250)
        private val LIGHT_MIRROR_BACKGROUND = Color.rgb(245, 245, 245)
        private val LIGHT_MIRROR_FOREGROUND = Color.rgb(5, 5, 5)
        private val REPEATABLE_KEYS = setOf("Up", "Down", "Left", "Right")
        private val DANGER_KEYS = setOf("ctrl+c", "ctrl+d", "ctrl+z")
        const val EXTRA_PANE_ID = "pane_id"
        const val EXTRA_HOST = "host"
        const val EXTRA_SESSION = "session"
        const val EXTRA_TITLE = "title"
        const val EXTRA_META = "meta"
        const val EXTRA_AGENT = "agent"
        const val EXTRA_CWD = "cwd"
        const val EXTRA_TAB_LABEL = "tab_label"
        const val EXTRA_STATUS = "status"
        const val EXTRA_FRESH_PANE = "fresh_pane"
        private const val STATE_ATTACHMENT_PATH = "attachment_path"
        private const val STATE_ATTACHMENT_LABEL = "attachment_label"
        private const val STATE_ATTACHMENT_MIME = "attachment_mime"
        private const val STATE_ATTACHMENT_BYTES = "attachment_bytes"
        private const val STATE_DOCUMENT_PICKER_OUTSTANDING = "document_picker_outstanding"
        private const val STATE_ATTACHMENT_ORIGIN = "attachment_origin"
        private const val STATE_ATTACHMENT_CUSTODY = "attachment_custody"
        private const val STATE_IMAGE_PICKER_OUTSTANDING = "image_picker_outstanding"
        private const val STATE_MICROPHONE_PERMISSION_OUTSTANDING = "microphone_permission_outstanding"
        private const val STATE_FRESH_PANE_SEEN = "fresh_pane_seen"

        internal fun filterAgentCommands(commands: List<AgentCommand>, query: String): List<AgentCommand> {
            val normalized = query.trim()
            return if (normalized.isEmpty()) {
                commands.filter(AgentCommand::common)
            } else {
                commands.filter {
                    it.command.contains(normalized, ignoreCase = true) ||
                        it.description.contains(normalized, ignoreCase = true)
                }
            }
        }

        internal fun shouldCommitRepeatKeys(engaged: Boolean, actionMasked: Int): Boolean =
            engaged && actionMasked == MotionEvent.ACTION_UP
    }
}

internal enum class PaneKeyModifier(@androidx.annotation.StringRes val labelRes: Int, val wire: String) {
    SHIFT(R.string.pane_key_shift, "shift"),
    CTRL(R.string.pane_key_ctrl, "ctrl"),
    ALT(R.string.pane_key_alt, "alt"),
}

internal enum class PaneModifierMode { OFF, ONCE, LOCKED }

internal enum class PaneKeysSegment { KEYS, DIGITS }

/** Tracks the web fresh-pane bootstrap: unseen creates may lag one snapshot, seen panes may not. */
internal class PanePresenceTracker(
    private val fresh: Boolean,
    seen: Boolean = false,
) {
    var wasSeen: Boolean = seen
        private set

    fun shouldEvict(topologyKnown: Boolean, present: Boolean): Boolean {
        if (!topologyKnown) return false
        if (present) {
            wasSeen = true
            return false
        }
        return !fresh || wasSeen
    }
}

/** Local review queue; only [PaneViewModel.sendKeySequence] crosses the guarded write boundary. */
internal class PaneKeyQueue {
    private val queue = mutableListOf<String>()
    private val modifiers = PaneKeyModifier.entries.associateWith { PaneModifierMode.OFF }.toMutableMap()

    val staged: List<String> get() = queue.toList()
    val activeModifiers: List<PaneKeyModifier>
        get() = CANONICAL_MODIFIER_ORDER.filter { mode(it) != PaneModifierMode.OFF }
    val composing: Boolean get() = queue.isNotEmpty() || activeModifiers.isNotEmpty()

    fun mode(modifier: PaneKeyModifier): PaneModifierMode = modifiers.getValue(modifier)

    fun cycle(modifier: PaneKeyModifier) {
        modifiers[modifier] = when (mode(modifier)) {
            PaneModifierMode.OFF -> PaneModifierMode.ONCE
            PaneModifierMode.ONCE -> PaneModifierMode.LOCKED
            PaneModifierMode.LOCKED -> PaneModifierMode.OFF
        }
    }

    /** Returns keys to fire immediately, or null when they were staged for review. */
    fun press(keys: List<String>): List<String>? {
        if (!composing) return keys
        val active = activeModifiers.map(PaneKeyModifier::wire)
        queue += keys.map { key ->
            if (active.isEmpty() || '+' in key) key else "${active.joinToString("+")}+$key"
        }
        settleOnceModifiers()
        return null
    }

    fun take(): List<String> {
        val result = queue.toList()
        queue.clear()
        settleOnceModifiers()
        return result
    }

    fun removeAt(index: Int): Boolean {
        if (index !in queue.indices) return false
        queue.removeAt(index)
        return true
    }

    /** Stages the final printable non-space ASCII character, matching the web chord input. */
    fun pushBase(raw: String): Boolean {
        val base = raw.lastOrNull()?.lowercaseChar()?.takeIf { it.code in 0x21..0x7e } ?: return false
        val active = activeModifiers.map(PaneKeyModifier::wire)
        queue += if (active.isEmpty()) base.toString() else "${active.joinToString("+")}+$base"
        settleOnceModifiers()
        return true
    }

    fun clear() {
        queue.clear()
        PaneKeyModifier.entries.forEach { modifiers[it] = PaneModifierMode.OFF }
    }

    private fun settleOnceModifiers() {
        PaneKeyModifier.entries.forEach {
            if (mode(it) == PaneModifierMode.ONCE) modifiers[it] = PaneModifierMode.OFF
        }
    }

    private companion object {
        val CANONICAL_MODIFIER_ORDER = listOf(PaneKeyModifier.CTRL, PaneKeyModifier.ALT, PaneKeyModifier.SHIFT)
    }
}
