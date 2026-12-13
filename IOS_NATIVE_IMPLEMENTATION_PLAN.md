# Collie for iOS implementation plan

**Status** — Proposed. No iOS implementation or Apple distribution enrollment is assumed.

**Reference build** — Collie for Android 1.6.1, commit `2bc116848d931800e92f9f6f800db3f56181cf4d`. Freeze this baseline for the first comparison and record later Android changes separately.

## Product goal

An operator can pair an iPhone with a self-hosted Collie bridge, find the right agent across multiple servers, understand what it needs, respond safely and follow the result. They can recover from a lost connection without resending a command or exposing another server’s data.

Build a native Swift client in this repository. Start with an iPhone vertical slice. Deliver iPad layouts and the full Android feature set in later milestones. Keep the existing Android client, bridge and web client independently buildable. Use the same HTTPS API wherever available. Record any required server change as a separately reviewable, backward-compatible addition.

**First demonstration** — Pair two servers with the same friendly name. Select a pane on A, type a draft, switch to B, then return to A. Show that only A has the draft. Answer a recognized prompt on A, interrupt the connection during submission and recover without duplicating input. Demonstrate a read-only server refusing the same action.

## 1. Establish the baseline before implementing screens

Use the following evidence at the reference commit. Paths here identify the Android source checkout on the current workstation.

| Input | How to use it |
|---|---|
| [Journey inventory](/home/chris/git/collie/android/acceptance/2026-12-13-journeys.md) | Give every journey a stable ID and an iOS destination. |
| [Control inventory](/home/chris/git/collie/android/acceptance/control-inventory.tsv) and [audit](/home/chris/git/collie/android/acceptance/controls.md) | Review all 1,064 source locations, including 593 callback sites. Carry forward the 57 fixes as regression expectations. |
| [Setup](/home/chris/git/collie/android/acceptance/controls-setup.md), [pane](/home/chris/git/collie/android/acceptance/controls-pane.md) and [workspace](/home/chris/git/collie/android/acceptance/controls-workspace.md) | Inventory buttons, selectable rows, menus, forms, gestures, hardware keys and disabled states. Expand shared handlers into distinct user actions. |
| [JVM results](/home/chris/git/collie/android/acceptance/control-test-results.tsv) and [device results](/home/chris/git/collie/android/acceptance/control-device-results.tsv) | Reuse behavioral assertions. Establish independent iOS evidence for the 75 physical or live cases Android could not verify. |
| [API compatibility](/home/chris/git/collie/android/UPSTREAM_API_COMPATIBILITY.md) and [Kotlin client](/home/chris/git/collie/android/app/src/main/java/com/lateapex/collie/network/CollieApiClient.kt) | Compare stock Herdr, durable adapters and optional extensions. Confirm current behavior against bridge handlers and fixtures. |
| [Native push contract](/home/chris/git/collie/android/NATIVE_PUSH_CONTRACT.md) | Preserve trusted registration, server identity, expiry, sequence checks and safe routing when designing Apple delivery. |

Create a version-controlled parity ledger under the proposed iOS project. Each row needs an Android reference, user intent, prerequisites, iOS control or gesture, expected visible and spoken result, expected network effect, failure behavior, test ID, build, device and evidence. Mark each row **planned**, **implemented**, **verified**, **blocked** or **platform replacement**. A replacement needs a verified equivalent outcome. A shared callback hit alone proves neither reachability nor correctness.

Create a second ledger for network operations. Record method, path relative to the configured mount, request and response schema, authorization, support flag, limits, caching, cancellation, retry policy and reconciliation method. Use sanitized JSON and HTTP fixtures shared with the Android and bridge tests. Keep unknown or unavailable capabilities explicit.

## 2. Proposed engineering decisions

| Area | Starting decision | Validation before committing to it |
|---|---|---|
| Devices | iOS and iPadOS 17 or later as a provisional deployment floor | Check target hardware, dependencies and the current App Store submission toolchain. Test the oldest supported OS and current stable OS. |
| UI | SwiftUI for navigation, lists, forms and sheets. UIKit and TextKit for the pane, selectable transcripts and precise input handling | Prototype large output, marked text, hardware keys, selection and VoiceOver before building every screen. |
| App structure | Xcode app and test targets, local Swift packages for domain logic, transport, persistence and rendering | Build on a clean Mac and in macOS CI. Keep domain fixtures runnable without UI or production credentials. |
| Concurrency | Swift concurrency, one isolated runtime per saved server, main-actor presentation models | Delay requests while switching accounts, credentials, panes and scenes. Confirm stale results cannot render or mutate. |
| Persistence | Keychain for secrets and key material. Protected, encrypted local storage for private drafts, receipts and optional offline data | Test lock, reboot, uninstall and reinstall, restore, migration interruption, key loss and deletion. |
| Delivery | Separate development, test and distribution identities. TestFlight before public distribution | Confirm Apple team, available bundle IDs, signing, distribution channel and device access. Never use the Android signing key. |

**Suggested module boundaries**

- **CollieCore** owns server identity, scopes, capabilities, guarded actions, receipts and recovery state machines.
- **CollieTransport** owns URL construction, URLSession, JSON decoding, request proofs, timeouts and cancellation.
- **CollieStorage** owns the saved-server registry, Keychain access, migrations and bounded private caches.
- **CollieTerminal** owns styled text, semantic recognition, history rendering, keyboard composition and selection.
- **CollieApp** owns navigation, feature screens, system pickers, accessibility, lifecycle and notification routing.
- **CollieTestSupport** supplies a fake clock, scripted bridge, deterministic response delays and disposable identities. Exclude it from distribution builds.

Keep credentials behind the runtime boundary. Pass stable destination identifiers between views. Each scene owns its navigation and draft presentation. All scenes observe permanent server retirement.

## 3. Safety and compatibility requirements

1. **Pair deliberately.** Start with an empty HTTPS field. Accept mounted origins without dropping their base path. Validate links, reject unsafe redirects and use normal TLS trust. Support direct private-network access and explain local-network or VPN availability. Pairing codes are transient. A link can prefill a form, but only an explicit confirmation can pair.
2. **Bind every request.** Capture the saved server ID, credential generation, host, session, target and current navigation context. Keep bearer tokens, proxy proofs, cookies, cache validators and cancellation isolated. Match the bridge’s required Origin and authorization headers. Check ownership again before publishing a response or applying a reviewed action.
3. **Require current permission.** A successful read, cached snapshot or recognized prompt cannot grant write access. Recheck the exact actor and advertised capability. After revocation, disable writes immediately, clear private copies and dismiss affected sheets. A failed cleanup remains retryable against the original owner.
4. **Handle ambiguity explicitly.** Persist the exact request ID and reviewed body before dispatch where durable receipts are supported. Treat a lost response as unknown. Query the original receipt before offering any permitted retry. For raw keys or other operations without reconciliation, show the uncertainty and require a fresh inspection. Never automatically repeat a write on reconnect, scene activation or process restart.
5. **Protect local content.** Use a [device-only Keychain accessibility class](https://developer.apple.com/documentation/security/ksecattraccessiblewhenunlockedthisdeviceonly) for interactive secrets. Exclude sensitive files from backups, redact app-switcher snapshots and remove temporary exports. Default diagnostics to off. Exclude tokens, pairing bodies, terminal content and attachment bytes from logs. Verify deletion without disturbing sibling servers.
6. **Keep reads bounded.** Pause foreground polling when inactive. Resume with a fresh snapshot and conditional reads. Enforce response size, page, decompression and decoded-image limits. Label retained data with its owner and freshness and disable stale actions. Use measured retry backoff for eligible reads only.

## 4. Journey and screen map

The Android column lists all 38 manifest activities with the Activity suffix omitted. Multiple entries may share an iOS screen. Each row includes a release test.

| Milestone | Android surfaces | iOS experience and acceptance test |
|---|---|---|
| M1 | Main, Dashboard | Startup, recovery, server picker, monitoring, host/session selectors, agent triage, refresh and offline state. Reorder two same-name servers and remove one while a read is pending. Verify the survivor stays usable. |
| M1 | OpenLink, LinkImport, ServerPairing, ProxySignIn | Paste, share or scan a QR image, review the destination, pair or repair, complete optional browser sign-in. Cancel a replacement QR selection while the first decode is pending. No stale preview or automatic pairing may appear. |
| M2 | Space, Pane | Navigate workspaces, tabs and panes. Offer raw and semantic output, switching, pins, rename, close, find, wrap, pan, scrollback and focus. A drag pauses following, return to bottom shows the latest output and cancelling Rename restores actions. |
| M2 | History, DurableChat | Browse turns, tool details and images, load older pages, search and highlight. Support ask, answer, steer, stop and recovery. Preserve a newer edit when the earlier send completes. |
| M3 | OrganizeSpaces, TabTransfer | Reorder, rename, focus, move and close. Preview members and effects. Transfer one process per explicit confirmation. A lost response blocks later moves until reconciled. |
| M3 | New, LaunchRecipe | Choose folders, edit favourites, create spaces and tabs, launch agents, review one-off commands and recipes, plan worktree creation or removal. A dirty checkout requires fresh permission and separate force review. |
| M3 | Layout, LayoutRecipes | Show topology, split, swap, resize, import, export and apply. Display the reviewed split path, reject invalid nodes, keep retry reachable and invalidate obsolete plans. |
| M3 | Changes, Files | Browse read-only diffs, pinned commit history, folders, ignored paths, text, anchors and image previews. Open current source only from a valid current diff. Verify the 30-second handoff expires and deleted or historical paths stay diff-only. |
| M4 | PaneProcesses, CacheWatch, AgentIdentity, AgentMetadata, AgentView | Inspect process and identity facts, watches and metadata. Preview filters locally before applying. Hide private details after retirement. Missing capabilities must leave ordinary pane access usable. |
| M4 | AgentControl, Waits, AgentCatalog | Discover supported agents, review named actions and inputs, observe events and reconcile timeouts. Distinguish ending observation from stopping remote work. |
| M4 | Integrations, Plugins, PluginDetails, PluginConfig | Inspect trust and capabilities, review host changes and edit configuration. Test missing directories, unavailable manifests and timed-out plans. Never execute downloaded plugin code on the phone. |
| M4 | Pack, Machines | Present Crew membership, health, deputy status, takeover review, charts and alert rules. Provide a list alternative to the formation diagram. Confirm a lost takeover response never triggers a second takeover. |
| M4 | Settings, Licenses | Distinguish device settings from server settings. Cover theme, fonts, size, retention, drafts, diagnostics, export, revoke, disconnect and licenses. Verify a cancelled share removes temporary data. |
| M4 | Updates, AndroidAppUpdates | Retain server update review, cancellation and outcome checks. Route phone updates through the selected Apple distribution channel. Show installed version and build independently from bridge version. |
| M5 | NativeNotifications, NativePushTap | Per-server permission, enrollment, snooze, disable, receipt and tap routing. Deny permission, rotate the token, remove A, then open an old alert for A while B is selected. No content or action may cross servers. |

### Pane interaction requirements

Treat the pane as the highest-risk feature. Prototype these behaviors during M0.

- Render the bridge’s grid as inert styled text. Preserve ANSI colors, Unicode widths, grapheme clusters and selection. Undecodable output must remain readable in raw mode. Avoid executing escape sequences or automatically opening printed paths.
- Share representative Android prompt fixtures across agent families. Verify menus, checkbox review, multiselect, wizard navigation, submit, escape and interruption. Require matching prompt signature and dimensions where the contract supplies them. Unknown screens must never acquire guessed actions.
- Separate normal replies, quick replies, slash commands, direct typing and staged keys. Commit marked text once. Test predictive input, dictation, emoji, CJK composition, paste, hardware modifiers, Backspace and Return. Never transmit provisional marked text. Confirm discard before leaving a staged queue.
- Use system photo and document pickers. Validate type and byte limits, handle cancellation, clean partial uploads and bind results to the original pane. Restore attachment state only for the same owner. Test zoom followed by one-finger drag in raster and SVG previews.
- Track speech separately because the compatibility baseline excludes it from mandatory stock coverage. Where the server supports transcription, request microphone permission on demand, keep Stop reachable, block competing submissions and require transcript review before Send. Document a blocked result if physical recording remains untested.

## 5. iOS-specific dependencies

### Authentication and links

Use [ASWebAuthenticationSession](https://developer.apple.com/documentation/authenticationservices/aswebauthenticationsession) for optional proxy authentication. Confirm an iOS client registration, allowed redirect URI, transaction state, PKCE and the gateway’s DPoP proof requirements before claiming compatibility. Validate replay, cancellation, timeout and a server switch during the callback. Keep direct pairing independent of this integration.

Use [Universal Links](https://developer.apple.com/documentation/xcode/supporting-associated-domains) for domains with an established app association. Operators can supply arbitrary private origins, so retain paste, QR image import and a share extension for other hosts. Let the extension stage a short-lived, protected handoff for review in the app. Do not give the extension server credentials. Reject stale, ambiguous or mismatched targets.

### Background notifications

The Android implementation uses UnifiedPush and ntfy. The proposed iOS path requires a trusted [APNs provider](https://developer.apple.com/documentation/usernotifications/setting-up-a-remote-notification-server). Decide who operates that provider before promising notification parity.

| Option | Operational consequence |
|---|---|
| Publisher-operated relay for the distributed app | The publisher holds APNs signing credentials. Define authenticated enrollment, opaque routing IDs, rate limits, privacy disclosures, retention and deletion. Review the trust model with self-hosting users. |
| Operator-managed provider for a separately signed deployment | The operator supplies an Apple team, signing identity and matching APNs configuration. Document maintenance and revocation. Keep publisher signing credentials out of self-hosted bridges. |

Start with a prototype using a controlled bridge and real iPhone. Use generic lock-screen text by default. Validate the registration, signature, expiry, sequence and owner before opening private content. Fetch fresh authorized state on tap. Handle revoked permission, token changes, duplicate alerts, delayed delivery, snooze and server removal. Test development and production environments independently. Apple describes [background delivery limitations](https://developer.apple.com/documentation/usernotifications/pushing-background-updates-to-your-app). Foreground refresh must recover missed updates. If the provider is unavailable, explicitly label the build foreground-only and keep notification parity open.

### Distribution and review

Review [Apple’s App Review Guidelines](https://developer.apple.com/app-store/review/guidelines/) early for remote commands, host-managed plugins, account handling and permission use. Prepare an isolated demonstration server with synthetic output and review instructions. Keep remote execution on the operator’s host. Document data flows, privacy declarations, required usage descriptions, export compliance, dependency licenses and signing ownership. Prefer TestFlight for pilots. Do not promise App Store acceptance or implement an APK-style updater.

## 6. Delivery sequence and exit criteria

| Phase | Deliverables | Exit evidence |
|---|---|---|
| M0 · Feasibility | Confirm Mac, Xcode, Apple team, supported devices and test bridge. Create the two ledgers. Prototype rendering, input, sign-in and push. | A clean simulator build, a physical-device test plan, fixture playback and recorded decisions for any gateway or provider work. |
| M1 · Connect and browse | Runtime isolation, Keychain, pairing, import, server management, settings shell, Dashboard and read-only pane. | Pair two disposable servers, survive restart, revoke A during a read and prove B is unaffected. Test both root and mounted origins. |
| M2 · Operator beta | Pane interaction, composer, attachments, History, durable Chat and safe recovery. | Complete the first demonstration and all pane checks above. Compare bridge request bodies and counts with the Android reference. |
| M3 · Workspace beta | Organization, launchers, worktrees, transfer, layouts, Files and Changes. | Use disposable repositories and workspaces. Verify preview, cancel, confirmation, partial success, stale targets and recovery for each mutation. |
| M4 · Operations | Agent tools, Crew, Machines, extensions, settings and server updates. | Run against stock and extension-enabled fixtures. Document every unsupported state. Confirm older servers retain ordinary workflows. |
| M5 · Device beta | Complete APNs delivery, accessibility, iPad layout, privacy and distribution preparation. | TestFlight evidence from real phones and tablets, notification lifecycle tests, VoiceOver traversal and upgrade with retained credentials. |
| M6 · Release decision | Reconcile both ledgers, review outstanding limitations and publish support and rollback instructions. | No unmapped journeys, unreviewed controls or unresolved high-impact defects. Every claimed outcome has passing evidence on the release candidate. |

Begin provider and gateway investigation in M0 while the client team builds the core. After M1, workspace and terminal development can proceed independently against the same fixtures. Estimate staffing and dates after measuring the M0 prototypes. A foreground beta can ship earlier with a documented capability list. Reserve the full parity claim for verified outcomes.

## 7. Verification and release checklist

- [ ] Run Swift unit tests for parsers, request encoding, authorization, cache identity, receipts, input composition and notification validation on every change.
- [ ] Run a local HTTPS integration suite with synthetic owners. Inject delayed responses, malformed payloads, expired credentials, read-only transitions, unavailable capabilities, duplicate events and connection loss before and after dispatch.
- [ ] Use XCUITest to walk every ledger action through the visible UI. Assert the resulting screen and exact bridge effects. Verify zero writes for Cancel, denied actions and stale confirmations. Repeat sensitive transitions after app suspension, termination and restoration.
- [ ] Compare sanitized screenshots in light and dark appearance, large Dynamic Type, compact and large phones, landscape and iPad split view. Check keyboard obstruction, VoiceOver labels and focus order, Switch Control, hardware keyboard access, contrast, motion preferences and alternatives to gestures.
- [ ] On physical hardware verify private-network access, browser callbacks, QR and file pickers, microphone interruptions, notifications while locked and after relaunch, biometric or passcode changes where applicable, and signed upgrades. Record device, OS, build, fixture revision and evidence for each run.
- [ ] Measure cold launch, first readable pane, scroll responsiveness, peak memory, battery use and network traffic with representative long sessions. Establish budgets from M0 measurements and gate regressions on the same devices.
- [ ] Require macOS CI to build and test a clean checkout. Isolate signing from pull-request builds. Verify the distribution archive, entitlement set, privacy manifest and absence of secrets, debug endpoints and fixture assets.
- [ ] Exercise upgrades from the previous beta, failed migration recovery, server removal and re-pairing. Keep schema changes recoverable. Prepare a forward-fix build and a way to disable a failing optional server feature without losing local drafts.
- [ ] Publish setup, compatibility, notification provider, troubleshooting, privacy, accessibility and release notes alongside a dated parity report. Keep blocked cases visible with an owner, dependency and next test.

## First implementation pull request

Create the native project, macOS CI build, fixture reader and parity ledgers. Implement a single read-only route from manual HTTPS setup through pairing and Dashboard to a pane. Demonstrate a mounted origin, an invalid certificate, a read-only server and a delayed response after switching servers. Include the test evidence and an architecture decision record. Defer write controls until the ownership and recovery tests pass.
