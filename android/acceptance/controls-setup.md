# Android setup and account controls audit · 13 December 2026

Scope: startup, pairing and proxy sign-in, proxy profile, imported links, saved-server controls,
Dashboard, Settings, licenses, notifications, server updates and Android app updates. This is the
control-level companion to [`2026-12-13-journeys.md`](2026-12-13-journeys.md). The audit follows each
visible action into its callback and state owner; an automated test proves only the fixture and
assertion it exercises.

## Startup and onboarding

| Control | Expected behavior and important states | Regression coverage |
|---|---|---|
| Launcher / incoming link | Normal launch resolves the durable selection; empty registry shows onboarding; existing unselected registry offers server choice; invalid registry or incomplete migration shows recovery. Incoming intent is parsed through the guarded handoff and never lets an unsupported payload take over startup. | `DefaultStartupActivationTest`, `StartupApplicationIntegrationTest`, `ExportedLauncherBoundaryTest`, `LinkImportEntryTest` |
| Onboarding add server | Opens the native pairing form. Successful save returns to the selected Dashboard owner; failed, cancelled or stale result leaves the user able to retry. | `ServerPairingControllerIntegrationTest`, `MainPairingReturnRoutingTest` |
| Choose server / recovery | Server choice is available only when registry access succeeds. Recovery offers Settings and Android app updates; server management is hidden if unavailable. Content remains scoped to the selected server. | `DashboardNavigationTest`, `SavedServerM1AcceptanceTest`, `SavedServerM1ContentIsolationTest` |
| Startup Settings / Updates shortcuts | Launch their respective local destinations and remain reachable with system bars and keyboard insets. | `SettingsActivityTest`, `AndroidAppUpdatesActivityTest`; large-text and TalkBack traversal not fully automated |

## Pairing and proxy sign-in

| Control | Expected behavior and important states | Regression coverage |
|---|---|---|
| Server name and origin fields | Add accepts a bounded valid origin and optional friendly name; malformed scheme, host, port, path, credentials and over-limit input produce inline validation without dispatch. Repair shows the captured server identity and does not allow origin editing. | `ServerPairingFormTest`, `IsolatedServerPairingServiceTest`, `OriginValidatorTest` |
| Pairing code | Required for pairing; bounded before submission. Imported values exceeding service limits are refused whole rather than length-clipped into a different reviewed origin. Sensitive form state is cleared on close/stop and is not written to saved instance state. | `ServerPairingFormTest`, `LinkImportPairingIntegrationTest`, `ServerPairingSavedCustodyTest` |
| Pair / Save button | Disabled while invalid or busy; submits one stamped attempt. Success stores the credential and returns; duplicate origin can open the existing server; failure preserves recoverable edits and offers retry. A stale form callback cannot mutate current state. | `ServerPairingControllerIntegrationTest`, `ServerPairingFormTest`, `ServerPairingSavedCustodyTest` |
| Cancel / Back | Closes current attempt without leaving the submit action live. An imported flow must still own its original import admission; cancellation does not silently complete pairing. | `ServerPairingFormTest`, `LegacyPairingReentryTest`, `LinkImportPairingIntegrationTest` |
| Uncertain prior-attempt review | Lists origin and remote/local phase, requires explicit acknowledgement for each unresolved receipt, disables stale review actions, reports failed acknowledgement and permits cancel. Long review content scrolls with safe insets. | `IsolatedServerPairingServiceTest`, `ServerPairingControllerIntegrationTest`; full TalkBack review traversal remains uncovered |
| Proxy sign-in / browser return | Starts only for a valid server/profile; validates state, issuer and callback before publishing identity. Cancel, malformed callback, expired challenge or changed owner cannot authenticate another lane. | `ProxySignInCoordinatorTest`, `ProxySignInActivityTest`, `ProxyCallbackActivityTest`, `ProxyCallbackHandoffTest`, `ProxyHttpsFixture` |
| Proxy profile selection and removal | Profile actions stay bound to the intended saved-server owner; removing/replacing a profile retires identity and pending copies before another owner can consume them. | `ProxyProfileScopesTest`, `OwnerIndexedProxyIdentityStoreTest`, `ProxyCustodyPublicationTest`, `SettingsControlCopyRetirementTest` |

## Imported links and QR

| Control | Expected behavior and important states | Regression coverage |
|---|---|---|
| Paste/review input | Accepts bounded text; each edit invalidates the prior preview and releases its owner. Invalid or unsupported link clears Continue and gives refusal status. Review does not navigate by itself. | `LinkImportTest`, `LinkImportEntryTest` |
| Choose QR image | Opening the document picker clears the previous preview and stops any previous decode. Cancel leaves Continue disabled until a fresh review. Only a current, started request can present a preview. Unreadable images are refused. | `LinkImportTest`; external document-provider and physical camera behavior are not covered (this flow imports an image, not camera capture) |
| Preview status | Names the matched owner/origin and whether it routes or is unavailable/unknown. Pairing codes are not rendered in preview, copied into saved state, or retained after stop. Owner retirement expires the preview. | `LinkImportSavedOwnerRoutingTest`, `LinkImportTest` |
| Continue | Requires a current prepared preview and explicit tap. Captures navigation revision and transfers a one-time handoff; failed launch removes ticket and expires preview. Stale owner or missing navigation witness refuses. | `LinkImportSavedOwnerRoutingTest`, `LinkImportPairingIntegrationTest` |
| Cancel | Clears preview and returns without pairing or navigation side effect. | `LinkImportEntryTest`, `LinkImportTest` |

## Dashboard and saved-server management

| Control | Expected behavior and important states | Regression coverage |
|---|---|---|
| Settings, Changes, Machines, Organize, New | Each opens a destination carrying the current server/scope; unavailable or retired owner does not borrow the currently selected server. | `DashboardNavigationTest`, `MainDashboardScopeConcurrencyTest`, `DashboardShellActivityTest` |
| Servers button / picker | Lists saved servers, marks current server, supports select, reorder and rename. Selecting updates durable navigation; management unavailable if storage is unavailable. | `ServerManagementCompositionTest`, `DashboardNavigationTest`, `DashboardShellActivityTest` |
| Forget server | Confirmation names the server and distinguishes the selected record; cancel has no effect. Confirm retires its content/credential and handles partial cleanup as a recoverable pending removal. | `SavedServerRemovalConfirmationTest`, `SavedServerRemovalStartupRecoveryTest`, `ServerRepairRemovalPendingTest`, `SavedServerM1ContentIsolationTest` |
| Host switcher | Shows hosts from current snapshot; choosing host refreshes/resolves its sessions and avoids stale scope results. | `DashboardShellActivityTest`, `DashboardModelTest`, `MainDashboardScopeConcurrencyTest` |
| Session switcher | Selects a current session; missing or replaced session reconciles rather than applying a stale destination. | `DashboardShellActivityTest`, `DashboardModelTest`, `OfflineSelectedServerRestorationTest` |
| Retry / reload / resume | Retry refreshes failed connection; reload recreates the presentation; resume requests catch-up after idle. Busy and unavailable states do not dispatch duplicate actions. | `DashboardHostHealthTest`, `DashboardShellActivityTest`, `HardeningLifecyclePollingTest` |
| Read-only / error banners | Read-only state is announced and write actions remain unavailable. Error details are inspectable without turning arbitrary error text into an action. | `DashboardShellPresentationTest`, `DashboardHostHealthTest` |
| Space and launcher rows | Row click targets the represented space/launcher and respect current owner and write capability; an unavailable or stale launcher cannot launch. | `DashboardShellActivityTest`, `LaunchRecipeActivityTest`, `NewLaunchActivityRoutingTest` |
| Folder chooser / favourite | Choose a listed folder or use the manual path field; favourite mutation reports failure inside the active sheet, keeps selection coherent and is scope-guarded. | `WorktreeUiAuthorityTest`, `DashboardShellActivityTest`, `NewActivityFlowTest` |

## Settings and licenses

| Control | Expected behavior and important states | Regression coverage |
|---|---|---|
| Back | Returns to the captured Dashboard/server destination; does not select a different server after scope changes. | `SettingsRoutesTest`, `SettingsActivityTest` |
| Theme, typeface and text size | Local settings apply immediately and persist. Selecting a bundled face cancels a pending operator download. Operator fonts need an admitted catalog for the current owner. | `SettingsActivityTest`, `NativePreferencesTest`, `PreferredTypefaceTest`, `OperatorTypefaceOwnerRoutingTest`, `OperatorTypefaceLoaderFenceTest` |
| Haptics switch | Visible only when hardware reports a vibrator; persists the toggle without requiring a server. | `SettingsActivityTest`, `NativePreferencesTest`; physical vibration sensation is not established by JVM tests |
| Retention and behavior preferences | Local values update only after valid selection and remain local; drafts survive rotation. | `SettingsActivityTest`, `NativePreferencesTest` |
| Server connection / retry / pairing controls | Reflect current connection; retry refreshes; add, repair, disconnect and device revocation are scoped to this server and require their confirmation where destructive. Stale presentation cannot submit. | `SettingsServerControlsTest`, `SettingsActivityTest`, `SettingsControlCopyRetirementTest`, `ServerPairingControllerIntegrationTest` |
| Import link / launchers / app updates / notifications / agent catalog | Each opens the named function with current server destination when server-scoped. Phone-only Settings still exposes local app updates and hides server controls. | `SettingsRoutesTest`, `SettingsActivityTest`, `LinkImportEntryTest`, `AndroidAppUpdatesActivityTest`, `NativePushRuntimeRoutingTest` |
| Diagnostics send | The confirmation opens the Android chooser with a read-only ZIP. Returning from the chooser removes the exported archive. Pairing requests and response bodies stay out of the bundle. | `DiagnosticsExportTest`, `DiagnosticsRecorderTest`, `SettingsActivityTest` |
| Licenses | Back closes; fixed notices render in a scrollable, selectable monospaced text view and do not inherit the app display face. | `LicensesActivityTest`; very large notice navigation with TalkBack is not separately asserted |

## Notifications and updates

| Control | Expected behavior and important states | Regression coverage |
|---|---|---|
| Notifications back | Returns to originating server Settings. | `NativePushRuntimeRoutingTest` |
| Enable notifications | Shows the server address alongside its name and includes it in the action’s accessible label. Requests Android permission only when needed, then enrolls using the captured server and credential incarnation. Pending result survives recreation; denial offers Android settings route. Failed enrollment shows recoverable error. | `NativePushRuntimeRoutingTest`, `NativePushStartupMigrationTest`, `NativePushTapActivityRoutingTest`; real distributor and remote delivery remain unverified |
| Disable/remove registration | Requires correct owner and retires local registration; stale tap or credential incarnation cannot route into another server. | `NativePushRemovalCleanupTest`, `NativePushReceiverCustodyTest`, `NativePushTapActivityRoutingTest` |
| Server update check | Check button requests current status; busy state prevents repeat dispatch. Preflight rows and expandable details expose the reason a run is blocked. | `UpdatesActivityParityTest`, `UpdateNativePresentationTest` |
| Start / major update / dismiss / remind | Each action uses latest server state and current write authorization. Destructive update path presents confirmation; cancel makes no request. Dismissal and reminder are scoped and report failure. | `UpdatesActivityParityTest`, `UpdateNativePresentationTest` |
| Update run log / peer details | Expand/collapse without losing server authority; active run polls more often, settled run less often. Retirement or stop wipes sensitive presentation and disables controls. | `UpdatesActivityParityTest`, `UpdateNativePresentationTest` |
| Android app update check | Checks signed release metadata, displays current/up-to-date/error states and does not install an unverified artifact. | `AndroidAppUpdatesActivityTest`, `AndroidReleaseMetadataTest` |
| Download / cancel | Download is repeat-guarded; cancellation removes partial staging and leaves check available. | `AndroidAppUpdatesActivityTest`, `AndroidReleaseRepositoryTest` |
| Install / permission / result | Install action only uses verified staged package; package-installer permission routes to system settings and returns to a refreshed state; install result is communicated. | `AndroidAppUpdatesActivityTest`; actual signed install and upgrade/downgrade behavior on hardware is not verified |

## Follow-up regression checks

- `StartupApplicationIntegrationTest` retries an incomplete migration. While the local store remains
  unavailable, Retry returns to an enabled state and the app keeps server entry points closed.
- `ServerManagementCompositionTest` opens the picker from both pairing review and Dashboard,
  restores its rows after Retry, starts Add server at the current navigation revision, reorders
  in both directions and checks that both credentials survive.
- `WorktreeUiAuthorityTest` checks pull-to-refresh, the saved-copy banner, connection retry,
  workspace selection, pin and unpin, the host picker and worktree review. The refresh test
  invokes the installed Android listener. `DashboardShellActivityTest` checks the reload request,
  keyboard events, root Back and activation of scope rows.
- `SettingsActivityTest` exercises the three snooze durations and Resume against a synthetic server,
  checks local theme selection, routes each destination with its intended owner, and verifies
  maintenance actions. The diagnostics test inspects Android's share intent and simulates cancellation without sending the archive.
- `NativePushRuntimeRoutingTest` disables one pending enrollment while retaining its sibling. It also checks that denying permission after recreation clears both pending identifiers without enrolling either server.
  `AndroidAppUpdatesActivityTest` cancels queued work before download and checks that the worker
  never starts. These tests do not contact a distributor or install a package.

## Limits

See the [control audit](controls.md) for execution results. Physical haptics, complete TalkBack
traversal, OEM pickers, identity-provider callbacks, live notification delivery and signed installs
require additional evidence.
