# Android regression coverage update · 13 December 2026

This map links the [journey audit](2026-12-13-journeys.md) to regression tests. The audit
records which cases ran, which needed reruns and which still need live validation.

The [control audit](controls.md) extends this map with callback evidence, device results and
the follow-up findings. Its test ledgers supersede the earlier run totals.

## Current regression map

| Behavior guarded | Regression coverage |
| --- | --- |
| First launch after recreation stays actionable when there are no saved servers | `DefaultStartupActivationTest.restoringFirstLaunchWithoutServersKeepsOnboardingReachable` checks the scrollable onboarding screen and absence of a stale server destination. |
| Notification setup remains usable on narrow layouts and Android settings can be opened before a notification channel exists | `NativePushRuntimeRoutingTest.firstNotificationSetupOffersBothActionsAndAppSettingsBeforeChannelCreation` checks stacked actions, owner-specific descriptions and the app notification settings intent. |
| Folder-star failures are visible and retryable in the same sheet. Stopped workspace forms cannot dispatch captured clicks | `WorktreeUiAuthorityTest.folderStarFailureStaysVisibleInTheOpenSheetAndClearsOnRetry` and `spaceWorkspaceFormStopsWithItsOriginalSpaceAndCannotDispatchSavedClicks` exercise failure/retry, lifecycle stop, stale callbacks and a fresh successful create. |
| Durable Chat opens the selected saved pane and preserves edits during a pending send | `DurableChatActivityTest.savedChatPollsTheImplicitLeadAndPreservesEditsWhileSendIsPending` checks history, read-only and busy controls, and draft retention. |
| Failed linked reads retry the original reference | `FilesViewModelTest.failedReferenceRetryClassifiesTheOriginalPathInsteadOfOpeningItsParent` checks the lookup target. |
| Recording keeps Stop available during text editing and prevents competing submission paths | `PaneActivityTest.recordingKeepsStopReachableWhenTypingAndBlocksCompetingSubmissions` checks Stop, disabled competing controls and no pending reply from Ctrl+Enter. It uses Robolectric's recorder shadow and does not request microphone permission. |
| File navigation and search recover correctly | `FilesActivityTest.backFromFailedFileReadReturnsToItsFolder` checks Back after a failed source read; `unsupportedAnchorOpensSearchableSourceAndFindHighlightsEachMatch` checks fallback to source search, cycling highlights and no-match feedback. |
| History's selected search result survives a queued scroll jump after the transcript children are rebuilt | `HistoryActivityTest` verifies the current match range and drains the queued scroll action after a render. |
| Layout flows recover interrupted reads, reject invalid node data before planning and retain safe insets | `LayoutRecipesPresentationTest.resumedScreenRefreshesInterruptedCapabilityReadAndRejectsInvalidNodeWithoutPlanning`, plus `LayoutActivityTest` inset coverage. |
| Pairing content remains scrollable above system bars and the IME | `ServerPairingFormTest` dispatches system-bar and IME insets and checks the last controls remain reachable. |
| Cleanup and navigation fixtures wait for asynchronous owner retirement. Device fixtures open a pane through a saved owner and wait for authorization/readiness | `LinkImportTest`, `NativeInteractionTest`, `NativeHttpsFixtureTest`, `PaneComposerDeviceTest` and `SystemBarInsetsDeviceTest`. Device fixture labels are made unique per run. HTTPS pane readiness waits for both rendered output and the write-authorizing snapshot. |
| Commit history presents a readable date instead of the raw epoch | `ChangesActivityTest` asserts a formatted year and rejects the numeric timestamp. |
| Starting another QR import discards stale status and prevents an earlier decode from publishing | `LinkImportTest` checks both cancellation and delayed completion. |
| Results return to the correct screen without dispatching stale work | `OrganizeSpacesActivityTest` checks both transfer and layout results. `PaneActivityTest` rejects a move returned with cancellation. `NativePushRuntimeRoutingTest` delivers denial after recreation. |
| Diagnostics and typeface changes release previous work | `SettingsActivityTest` checks cleanup after the chooser and invalidation of a pending operator font. |
| Touch input preserves the reader’s position and updates idle tracking | `TranscriptBodyViewTest`, `DashboardShellActivityTest` and `PaneActivityTest` compare user gestures with automatic scrolling. |

The composer and inset device tests create a synthetic saved server and open the pane with
its navigation envelope. Bare pane intents could land on the unavailable-server screen.
The HTTPS test separately uses a local bridge and Android's production network client.

## Repeating the checks

Run the local checks from the Android project directory.

```bash
cd /home/chris/git/collie/android
./gradlew testDebugUnitTest lintDebug assembleDebug
```

For the isolated device walks, use a disposable emulator and a controlled HTTPS fixture.
Build both APKs from the same source with a matching run ID. For example, in a temporary
copy with the fixture certificate available to the test APK, run

```bash
./gradlew -PcollieCompletionAcceptance=true -PcollieFixtureRunId=journey assembleDebug assembleDebugAndroidTest
```

Use a new run ID for each full interaction pass. The example above uses `journey`.
The fixture creates and removes a saved owner for each test. The encrypted registry
retains up to 128 removed server IDs per installation. Reinstalling with the same ID
and keeping app data preserves those records. At capacity, fixture cleanup and later
owner creation can fail before a screen is tested.

Install both APKs on that emulator only. Use `IsolatedCollieAndroidJUnitRunner` with
`collieFixtureMode=owned-https`, the same `collieFixtureRunId` and a reachable
`fixtureOrigin`. Select the intended test classes explicitly. Keep fixture credentials,
private keys and temporary trust material outside the tracked source tree. The ordinary
connected test task can replace debug app data and does not set up this HTTPS environment.
Use API 37 for the launch-intent and proxy identity storage tests. See the audit for the
separate large-text and TalkBack checks.
