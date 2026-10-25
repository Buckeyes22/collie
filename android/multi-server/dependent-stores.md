# Multi-server dependent-store inventory

**Baseline work item:** MS-004, inspected October 18, 2026. The first table preserves that
historical format inventory and its mapping requirements. Statements there about dormant or
future migration describe that baseline, not the current startup path.

**Current Waves4–5 state:** MS027 activates all fourteen production reconciliation bindings
before Ready; its local item acceptance is anchored to Run36. MS030 management retirement has
separate Run55 local acceptance. Their source, interruption and cleanup contracts are described
in the later activation and retirement sections below. Current MS031 ambient cutover and full
regression have independent local acceptance on Run89; MS032/G5 acceptance remains incomplete. Instrumented
compilation passed Run80; device execution remains unassessed. No physical
process-death, real Keystore, live service or signing result is implied.

The canonical original owner remains `ScopedCustodyOwner(origin, mount, pairedDeviceIdentity)`;
its storage identity is a framed digest. Current saved formats add `SavedServerCustodyRoute`
with the exact saved ID, original owner and credential incarnation. Missing incarnation stays
missing. Neither migration nor restoration can create authority from an ambiguous old record.
Absent-route APIs address legacy data; they are not a selected-server fallback.

Current plugin receipts specifically include the saved route in `PluginReceiptOwner` and in
its route/owner-hashed partition. An actual saved actor must carry that route and a publication
lease before receipt matching; the old paired-identity/scope-only format in the baseline table
is quarantined or mapped only by the exact startup proof. Current proxy and push stores are
owner-indexed, and dashboard inner scope is stored independently per saved server. Attachment
restoration uses the opaque original saved-owner/incarnation/scope binding introduced during
MS031; the older attachment-fingerprint description below is historical.

## Historical MS004 formats and mapping requirements

| Store / state | Baseline source owner and evidence | Required legacy-to-ServerId mapping and disposition |
| --- | --- | --- |
| Retained dashboard, pane mirror, transcript and drafts | `OfflineContentStore` stores `RetainedReadScope(owner, incarnation, host, session, subject, viewAll)`; `RetainedReadDatabase` indexes encrypted rows and retirement epochs by owner digest, target digest and kind. Drafts additionally carry owner and target. | Map only when stored origin/mount/paired identity equals the imported credential owner; preserve incarnation as stored and scope as display provenance. Keep read/draft budgets shared. No matching owner means unavailable/quarantined or explicit discard, never current-selection attachment. |
| Legacy volatile/SharedPreferences drafts | `NativePreferences` has RAM drafts plus old origin/pane keys and owner/target companion keys; `LocalDraftCustody` derives the legacy key from origin, paired identity, host, session and pane. | Adopt only when the recorded owner matches. Unstamped/ambiguous legacy values stay local legacy data and are not surfaced in a server lane; offer explicit discard. Draft text is not authority or a write opt-in. |
| Dashboard scope and selection | `NativePreferences.dashboardScope` persists host/session/view-all only. `MainViewModel` and `ScopeBackStack` retain UI navigation state; these values have no server identity. | Treat legacy scope as a presentation hint for the sole imported server, then validate against that server's roster before restoring. New outer selection is `ServerId`; never use it to infer ownership of other records. Invalid/unknown scope resets to that server's safe dashboard scope, not another server. |
| Pinned panes | `NativePanePins` now keys saved rows by exact saved ID/incarnation/owner and complete publication lease plus inner host/session/pane/workspace; legacy namespace remains separate. It refuses absent committed incarnation or incomplete saved proof. | MS-027 must invoke dormant `reconcileLegacyPins` only with the actual original owner/incarnation and imported exact saved route. The before/mapped journal preserves legacy reads while staged, blocks normal writes, validates exact retry, and requires target commit/read-back before cleanup. Failed disk commit restores memory and preserves recovery evidence. Retain dormant pins for absent panes; no selected-owner attachment. Local namespace/staging tests pass in run20; production activation remains gated. |
| Queued-send attempt receipts | `EncryptedQueuedSendAttemptStore` persists pane/action digests and outcome only (max 64); source does not store the server owner or incarnation. The digest cannot be reverse-mapped to prove a server. | A legacy record has no independently verifiable owner mapping. Quarantine it from all server lanes or require explicit discard; do not assign to selected server or clear it to permit a repeat send. New receipt keys include server owner/incarnation and preserve unknown outcomes. |
| Durable chat send/answer/abort journal | `DurableIntentJournal` uses per-file digest of `DurableIntentOwner(origin, credentialHash, host, session, pane)` and an encrypted exact request. The credential hash is origin plus bearer, but no incarnation is stored. | Match the imported connection by exact origin and credential hash, then attach to its `ServerId` while preserving scope/action/request ID. If credential identity or incarnation semantics cannot be proved, retain only as quarantined recovery or explicit user discard; never replay as a fresh operation. |
| Launch, launcher, worktree and machine-rule intents | `LaunchIntentStore` stores encrypted `FrozenLaunchIntent` with origin, mount, paired-device identity, capture-time connection generation, lead epoch, host/session/subject, operation and exact body; pending becomes unknown after restart. Worktree evidence is private in the record. `MachineRuleAttemptStore` stores owner digest and a required connection-incarnation field, machine ID/incarnation, rules revision, attempt ID and pending/unknown state; request bodies are excluded. | Map launch records by exact origin/mount/paired identity; preserve their frozen scope, generation, receipt mode and unknown status. Map machine-rule attempts only when both stored owner digest and incarnation match the imported credential; a missing legacy incarnation cannot match. Never infer authority from machine ID. Unknown remains unknown and is not auto-retried. |
| Pane layout and tab-transfer recovery | `PaneLayoutIntentStore` stores `PaneLayoutIntentOwner(origin, deviceIdentity, host, session, subject, pane)` and `PaneTransferOwner(origin, deviceIdentity, host, session, subject, workspace, tab)`, plus plan/action and transfer evidence in one encrypted journal. Generation/lead epoch are operation fences. | Match exact stored origin/device identity to the legacy credential, then preserve pane/workspace/tab scope and unresolved state. Missing owner proof is quarantined/explicit-discard only. A selected server cannot repair an ambiguous intent. |
| Agent automation custody and saved wait | `AgentAutomationCustody` persists action owner `ScopedCustodyVersion` (owner, nullable incarnation, process/connection/navigation generations), pane address, witness/body hash and pending/unknown/terminal state. Original repository actor admission gates reservation and terminal changes. Ordinary read retirement disarms matching existing rows to UNKNOWN without accumulating lane history; explicit saved-route removal tombstones remain separate. `AgentAutomationViewModel.SavedAgentWait` stores owner storage identity, incarnation and witness. | Match original owner and exact incarnation when present. A missing incarnation remains quarantined/inert: new reservation requires an actual committed incarnation; reconnect cannot confer authority on an unmatched old row. Preserve uncertainty; no restore to a different owner or selected lane. Process-local waits without a durable valid incarnation expire rather than being adopted. |
| Metadata and view configuration receipt custody (MS-021 addition) | `ScopedControlReceiptStore` encrypts bounded rows with exact optional saved route, original owner and required actual incarnation, full scope/subject/kind, request ID, typed-body SHA-256 and capture custody version. It persists no private body or bearer. Pending reconstructs as UNKNOWN. Reserve and terminal/abandon compare-and-set require current original repository actor admission before the store monitor. Retirement commits affected rows as UNKNOWN; no historical process/lane UUID tombstones accumulate. | MS-027 must reconcile only exact legacy owner **and actual incarnation** into the imported saved route, preserving request ID/body hash/scope/subject/kind/UNKNOWN and unresolved-row barriers. Missing or ambiguous proof stays quarantined and must never become a fresh request or selected-owner attachment. This new mapping is required work; migration is not yet implemented. |
| Authenticated chat mutation journal | `DurableChatActivity` uses `DurableIntentJournal` for authenticated send/answer/abort receipts, with `DurableIntentOwner` keyed to origin, credential hash and pane address. It is distinct from transcript/read retention. | Apply the durable-chat rule above; receipt recovery must resolve through the same saved server credential and exact pane. Keep remote outcome unknown if proof is unavailable. |
| Plugin operation receipts | `PluginReceiptStore` keys pending receipt request IDs/kinds by `PluginReceiptOwner(pairedIdentity, Scope)`; `PluginActivitySession` requires a committed matching actor to resume receipt reads. It has no incarnation or origin in the persisted owner key. | Server mapping is safe only if the paired identity and exact old scope match the imported server; preserve receipt kind including `LEGACY_UNKNOWN`, and require committed matching credentials before GET. If more than one server can match or incarnation cannot be established, quarantine; never resolve against selection. |
| Proxy identity, pending callback and binding-retirement outbox | `ProxyIdentityStore` has one encrypted record with origin, connection identity, profile, tokens, pending transaction and binding witness. Transaction carries connection/process fences; record custody is optional for legacy records. Pending binding retirements are separately persisted in the same preferences. `NativePushRuntime` consumes/acknowledges proxy binding lifecycle events. | Map the identity and transaction only to the exact origin + paired identity, and incarnation where recorded. Keep pending callback's captured owner/lane; callback cannot follow selection changes. Preserve outbox rows until acknowledged. A legacy unstamped record proves at most its durable origin/device owner, never a newer lane. Partition every record and outbox row by ServerId without deleting a shared encryption key used by another server. |
| Native push enrollment, replay sequences, tombstones and retirement outbox | `NativePushStore` has one encrypted `PushEnrollment(instance, origin, incarnation, credentialHash, endpoint, keys, registrationId, bindingId/revision, sequences, retired)` plus a separate encrypted retirement list. The legacy path compares it with its original committed connection; current saved paths use the owner-indexed registry and fixed background lane. Sequences are registration-bound, and retirement clears endpoint/keys/sequences before unregistering. `NativePushReceiverCustody` commits sequence before display. | Import enrollment only on exact origin, credential hash and incarnation match; no enrollment when incarnation is absent. Convert sequences/tombstones/outbox to per-server custody and retain replay high-water marks for the same registration. Retired records remain retired; never revive by selection. Remote deregistration is a separate best-effort service action and is not required for local owner retirement. |
| Machine alerts and notification taps | Machine-rule attempts use exact owner digest/incarnation plus machine incarnation/revision; legacy native push payloads carry pane/scope and require the original committed process witness. Current saved tap paths validate exact saved owner/incarnation/enrollment/slot and carry typed PANE or UPDATES destinations. `NativePushTapActivity` is the navigation consumer; no selected-server fallback exists. | Keep rules/alerts under the server credential owner and machine incarnation. Notification destination includes explicit saved-server owner after migration; retired/unknown owner is refused. No current-server fallback. |
| Worktree UI leases and operation confirmations | `WorktreeUiLease` in dashboard interactions and launch-intent receipts freeze the repository/server actor and operation scope; UI leases are process-local, durable request evidence is in `LaunchIntentStore`. | Process leases expire on recreation; durable intents map by exact original owner and preserve their frozen target. Do not persist a lease as if it were a credential witness. |
| Typeface preference and generated font cache | Shipped UI typeface and font sizes are device-local (`NativePreferences`). Operator font choice stores family, basename and `ownerFingerprint` (`ScopedCustodyOwner.storageIdentity`); `OperatorTypefaceRestorer` checks that fingerprint against the actor. Fetched font/cache state is process presentation state, not credential custody. | Shipped font/size remains global. Keep operator font choice bound to the matched original server owner; if no owner match, clear/ignore the selection and use local shipped preference. Do not let an ambient cache or current selection change provenance. |
| Attachment selection, upload spools and launch picker state | `DocumentAttachment` creates `collie-upload-*.part` files in app cache and owns them through a single selection/dispatch lifetime; prior-process spools are deleted at startup. `PaneActivity` saved state has an attachment custody fingerprint from paired identity + host/session/pane. Picker and upload jobs hold process-local actor context. | These are temporary lane-owned resources, not durable server data. Bind picker result, spool and upload to the actor captured at start; switching/retirement cancels and deletes that actor's spool. Startup cleanup may delete abandoned temp files. Never transfer a spool to whichever server is selected later. |
| In-memory image/read caches and retained view copies | `ScopedImageLoader`, repository pane cache and `MainViewModel` saved-copy provenance bind entries to original actor/context and retirement generation. They are process-local, bounded caches. | Keep shared memory budgets separate from per-server identity. Partition keys by server owner/incarnation and inner scope; invalidate only affected owner. A cross-server hit is forbidden. |
| Diagnostics and Android app-update artifacts | Diagnostics consent is device-local; Android APK download/installer work in `AndroidReleaseRepository`/`ApkDownloadWorker` is fixed-origin Android release state, independent of Collie server. | Remain app-global. They do not map to ServerId and must not be accidentally cleared or attributed during server removal. |

The mapping rule is intentionally stricter than “this was the only server before upgrade”: source
records need an owner witness with semantics adequate for their data. Records whose legacy format
does not contain one are not silently assigned. Preserve explicit discard and unknown-outcome
recovery; never delete shared keys to erase one server.

## Native-push source/document discrepancy

The repository contains native-push client and provider paths. Android `NativePushRuntime` enrolls,
accepts UnifiedPush endpoints, submits endpoint registration through `CollieRepository.nativePush`,
checks registration/sequence/expiry/signature custody, displays notifications and handles taps. The
bridge's `bridge/native-push.ts` defines durable enrollment, signing, queued
delivery and retirement; `bridge/native-push-provider.ts` implements
`NtfyNativePushProvider`. `bridge/index.ts` constructs it with
`NativePush.configured` and wires sends/retirement flushes. Configuration requires
`COLLIE_NATIVE_PUSH_ORIGIN`; optional `COLLIE_NATIVE_PUSH_TOKEN` is used for the ntfy request. The
`/api/native-push` 503 branch proves only that a process without configured `opts.nativePush` refuses
registration; it does not prove no concrete provider exists. None of these source facts establish
that a deployed process has the configuration, a reachable distributor, a valid registration, or
successful end-to-end delivery.

The documentation contains stale absence wording: `CLAUDE.md` and ADR 0036
say native background push is absent / the first native slice shipped without it. The Android README
says delivery is pending a provider and registration contract. The prepared
`android/NATIVE_PUSH_CONTRACT.md` says no concrete provider implements its
abstract `NativePushProvider` seam. Current source has a concrete `NtfyNativePushProvider`, so these
statements no longer describe the checkout's implementation. Separately, the README's note that
signed-push runtime acceptance remains unperformed is still a valid evidence limit. Keep the
historical ADR intact and record the stale implementation wording for planned MS-051 reconciliation.
No source-only finding establishes live delivery.

## Reproducible source evidence

The inspected checkout paths and symbols are listed above. Useful searches are:

```sh
rg --files android/app/src/main/java/com/lateapex/collie | rg '(Store|Journal|Custody|DocumentAttachment|Typeface|Push)'
rg -n 'storageIdentity|connectionIncarnation|ownerDigest|credentialHash|ownerFingerprint|sequences|retired|collie-upload-' android/app/src/main/java/com/lateapex/collie
rg -n -i 'native background push|background notifications|native push|signed-push' CLAUDE.md .adr/0036-the-android-app-is-a-native-rest-client.md android/NATIVE_PUSH_CONTRACT.md android/README.md bridge/server.ts
```

The principal source paths are:

- Ownership and registry baseline: [android/app/src/main/java/com/lateapex/collie/data/ScopedReadContext.kt](android/app/src/main/java/com/lateapex/collie/data/ScopedReadContext.kt), [android/app/src/main/java/com/lateapex/collie/data/ConnectionStore.kt](android/app/src/main/java/com/lateapex/collie/data/ConnectionStore.kt), [android/app/src/main/java/com/lateapex/collie/AppContainer.kt](android/app/src/main/java/com/lateapex/collie/AppContainer.kt).
- Retention and drafts: [android/app/src/main/java/com/lateapex/collie/data/OfflineContentStore.kt](android/app/src/main/java/com/lateapex/collie/data/OfflineContentStore.kt), [android/app/src/main/java/com/lateapex/collie/data/RetainedReadDatabase.kt](android/app/src/main/java/com/lateapex/collie/data/RetainedReadDatabase.kt), [android/app/src/main/java/com/lateapex/collie/ui/NativePreferences.kt](android/app/src/main/java/com/lateapex/collie/ui/NativePreferences.kt), [android/app/src/main/java/com/lateapex/collie/ui/MainViewModel.kt](android/app/src/main/java/com/lateapex/collie/ui/MainViewModel.kt).
- Mutation and recovery custody: [android/app/src/main/java/com/lateapex/collie/data/QueuedSendAttemptStore.kt](android/app/src/main/java/com/lateapex/collie/data/QueuedSendAttemptStore.kt), [android/app/src/main/java/com/lateapex/collie/data/DurableIntentJournal.kt](android/app/src/main/java/com/lateapex/collie/data/DurableIntentJournal.kt), [android/app/src/main/java/com/lateapex/collie/data/LaunchIntentStore.kt](android/app/src/main/java/com/lateapex/collie/data/LaunchIntentStore.kt), [android/app/src/main/java/com/lateapex/collie/data/MachineRuleAttemptStore.kt](android/app/src/main/java/com/lateapex/collie/data/MachineRuleAttemptStore.kt), [android/app/src/main/java/com/lateapex/collie/data/PaneLayoutIntentStore.kt](android/app/src/main/java/com/lateapex/collie/data/PaneLayoutIntentStore.kt), [android/app/src/main/java/com/lateapex/collie/data/AgentAutomationCustody.kt](android/app/src/main/java/com/lateapex/collie/data/AgentAutomationCustody.kt), [android/app/src/main/java/com/lateapex/collie/ui/AgentAutomationViewModel.kt](android/app/src/main/java/com/lateapex/collie/ui/AgentAutomationViewModel.kt), [android/app/src/main/java/com/lateapex/collie/ui/DurableChatActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/DurableChatActivity.kt), [android/app/src/main/java/com/lateapex/collie/ui/PluginReceiptStore.kt](android/app/src/main/java/com/lateapex/collie/ui/PluginReceiptStore.kt), [android/app/src/main/java/com/lateapex/collie/ui/PluginActivitySession.kt](android/app/src/main/java/com/lateapex/collie/ui/PluginActivitySession.kt).
- Proxy and native push: [android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt](android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt), [android/app/src/main/java/com/lateapex/collie/notifications/NativePushStore.kt](android/app/src/main/java/com/lateapex/collie/notifications/NativePushStore.kt), [android/app/src/main/java/com/lateapex/collie/notifications/NativePushRuntime.kt](android/app/src/main/java/com/lateapex/collie/notifications/NativePushRuntime.kt), [android/app/src/main/java/com/lateapex/collie/notifications/NativePushReceiverCustody.kt](android/app/src/main/java/com/lateapex/collie/notifications/NativePushReceiverCustody.kt), [android/app/src/main/java/com/lateapex/collie/notifications/NativePushTapActivity.kt](android/app/src/main/java/com/lateapex/collie/notifications/NativePushTapActivity.kt), [bridge/native-push.ts](bridge/native-push.ts), [bridge/native-push-provider.ts](bridge/native-push-provider.ts), [bridge/index.ts](bridge/index.ts), [bridge/server.ts](bridge/server.ts).
- UI and temporary resources: [android/app/src/main/java/com/lateapex/collie/ui/NativePanePins.kt](android/app/src/main/java/com/lateapex/collie/ui/NativePanePins.kt), [android/app/src/main/java/com/lateapex/collie/ui/OperatorTypefaceRestorer.kt](android/app/src/main/java/com/lateapex/collie/ui/OperatorTypefaceRestorer.kt), [android/app/src/main/java/com/lateapex/collie/ui/DocumentAttachment.kt](android/app/src/main/java/com/lateapex/collie/ui/DocumentAttachment.kt), [android/app/src/main/java/com/lateapex/collie/ui/PaneActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneActivity.kt), [android/app/src/main/java/com/lateapex/collie/data/ScopedImageLoader.kt](android/app/src/main/java/com/lateapex/collie/data/ScopedImageLoader.kt).
- Native-push documentation compared: [CLAUDE.md](CLAUDE.md), [.adr/0036-the-android-app-is-a-native-rest-client.md](.adr/0036-the-android-app-is-a-native-rest-client.md), [android/NATIVE_PUSH_CONTRACT.md](android/NATIVE_PUSH_CONTRACT.md), [android/README.md](android/README.md).

This is source inspection only. The physical-device and live-service evidence dispositions are
recorded separately in
[android/multi-server/acceptance-environments.md](android/multi-server/acceptance-environments.md).

## MS015 implemented local routing primitives (G2)

Additive SavedServerCustodyRoute copies ServerId/incarnation/original scoped owner as
inert provenance. Retained DB/RAM draft, queued-send, durable-chat, launch/worktree,
machine-rule, pane layout/tab-transfer, agent automation/saved wait and plugin receipt
formats expose exact route-aware APIs. Absent-route APIs address untagged legacy data
only; unresolved legacy receipts remain quarantine barriers rather than replay permission.
Shared budgets remain global. Route wipes/tombstones fence late publication including
zero-row retirement/restart; exact original-owner conjunct is retained in keys/envelopes.
Operation destructive retirement is explicit server/credential cleanup, never ordinary
lane disposal or selection. Pins/typeface/temporary attachments and feature handoff
consumer wiring remain at their later consumer ownership tasks; no mutable selection
adoption or startup dependent-store migration is activated by these primitives.

### Waves 4–5 mapping amendments before MS-027

The Metadata/View receipt journal and saved pin namespace above were added or corrected during consumer integration. Both are mandatory startup reconciliation inputs, not optional later cleanup. Agent automation now requires original repository actor admission for reserve/terminal/abandon and preserves UNKNOWN without read-retirement fence accumulation. MS-027 must preserve unresolved original-owner records across exact-route mapping; it must not call ordinary retirement as a substitute for migration or clear unmapped queued-send barriers to enable repetition. Startup import is still dormant at this checkpoint.

### MS027 current activation candidate after Run32

The preceding dormant statements describe their historical checkpoints. The current hook installs all fourteen production reconciliations before publishing Ready or resuming runtimes, fonts and push. Run32 freshly executes111 tests across11 suites with zero failures/errors/skips against796 unchanged inputs, including three inherited default Application cases and five actual all-store Application cases. Full current Run36 passes1991tests and independent nonauthor Sol accepts MS027 locally. Evidence: `android/validation/multi-server-waves-4-5/thirty-second-startup-run/summary.json` and `android/validation/multi-server-waves-4-5/thirty-second-source-release.json`.

| Dependent state | Implemented current mapping and refusal behavior |
| --- | --- |
| Retained content and drafts | Exact original owner/scope/incarnation and canonical payload/keys; atomic SQLite target+receipt+source retirement. Prospective actual ciphertext byte/count admission quarantines overflow/collision without eviction. Plaintext import requires consent plus proven original owner/scope, retains expiry and never overwrites an unproven encrypted target. |
| Queued-send | Durable encrypted receipt and exact owner route; ownerless digest barriers stay phone-wide UNKNOWN barriers, never cleared to permit repetition. |
| Durable chat | Full original owner and canonical filename/body proof; body-free bounded active/resolved index plus per-record encrypted bodies supports legal aggregate capacity. Missing/corrupt old source cannot erase adopted UNKNOWN; exact resolved marker precedes body cleanup. Actual saved Activity captures original actor/full row or unreadable witness for acknowledgement. |
| Launch/worktree, layout/tab, machine rule and agent custody | Atomic adopted encrypted authority files bind exact source/full payload/receipt. Missing operation incarnation remains missing; inert routing provenance never admits a new actor. Subsequent actual consumers use routed APIs. Exact source cleanup preserves changed successors. |
| Metadata/View control receipts | Mandatory encrypted staged full source/target journal, exact original owner/version/incarnation and fresh durable ACK/readback before cleanup; UNKNOWN preserved. Finite512KiB clear/768KiB envelope accepts staged legal near-old-limit records with unchanged64-row/64-staged/8-history limits. |
| Pane pins | Mandatory exact saved route partition plus durable PREPARED/COMPLETE migration journal. Interrupted cached target requires fresh successful mapped-record/stage-removal ACK/readback before COMPLETE. No ordinary saved-route legacy fallback. |
| Plugin receipts | Known scope keys map only with original paired identity and host/session evidence; opaque unknown keys remain quarantined outside active routed owner index. Durable fingerprint partition proof and fresh ACK/readback precede exact-source cleanup. |
| Proxy identity | Exact canonical origin, paired identity and recorded custody/incarnation preserve permitted binding and process transaction. Encrypted fingerprint-only proof follows fresh target ACK/readback; duplicate private original tokens/outbox are cleaned exactly. No actor or foreign outbox adoption. |
| Native push | Exact original enrollment origin/credential/incarnation imports replay/sequence/tombstone state; binding-only outbox requires independently matched enrollment proof. Ownerless/foreign state remains inert. Legacy source files retained as migration evidence need owner-specific treatment during MS030 cleanup. No network deregistration occurs during migration. |
| Dashboard and presentation | Durable imported-ID/per-server scope seed is read back before Ready; repeat startup never overwrites later selection. Typeface provenance maps only exact original owner/scope and requires fresh ACK even after interrupted tagging. Phone-global appearance remains phone-global. |

Durable raw encrypted-source proof survives reconstruction without serializing process-local Connection snapshot revisions. PREPARED, staged registry, per-store receipts, navigation, READY, exact legacy cleanup and COMPLETE form the recovery sequence. A failed graph is permanently gated and deliberate Retry reconstructs actual stores; no automatic old-credential resurrection or remote action occurs. Missing mapper/corruption holds finite local storage recovery.

Run34 correction refinement: Agent custody stores at most64 exact actually-mapped unresolved record keys in the same encrypted adopted image as rows/receipt. Only those imported UNKNOWN records block a new absent-route legacy repeat; ordinary native saved/legacy namespaces retain their prior isolation. Terminal/removal writes prune this metadata, avoiding historical fence growth. Source ConnectionStore now checks actual prewrite bytes against its committed raw witness before every save/clear, and rolls back only the exact failed candidate on false/throw; stale handles cannot restore obsolete bytes over a successor. Registry cleanup refusal stays explicit until fresh ACK. New fault/restart/isolation cases passRun34; fullRun36 now passes1991tests and independent nonauthor Sol accepts MS027 locally.

MS027 final local proof: `android/validation/multi-server-waves-4-5/ms027-final-independent-review.json`. Run36 binds the current source to236suites1991passing JVM tests with797unchanged inputs; physical/live/signing remain NOT ASSESSED. Later management/removal/ambient closure remains required.

### MS030 management retirement integration — in progress, unaccepted

Removal and credential replacement now author an exact nonsecret retirement receipt in the
same encrypted registry image as row absence or the new credential. The coordinator closes
original admission and original runtime lanes before acknowledging each local cleanup step.
No cleanup retry pairs, revokes, restores a credential or adopts another saved owner.

The production binding includes all previously mapped dependent stores, exact font selection,
and dashboard hints. A remove-only navigation receipt retains the original tap revision:
cleanup removes only that permanently retired saved ID's hint; it clears outer selection only
when the original revision and ID still match. Repair retains that ID's hint, and newer choices
and sibling hints survive retry. Notification cleanup uses exact old enrollment proof and
preserves sibling registration metadata and shared encryption resources. Unproven legacy
routes remain inert rather than gaining an invented incarnation or deletion authority.

These are current implementation contracts, not executed acceptance. Real failed persistence
and intervening sibling writes are under correction using in-place shared committed-source
validation; rebuilding the whole runtime graph or blindly clearing unavailable flags is not
an accepted recovery mechanism. Frozen targeted execution and independent final MS030 review
remain required.

## MS030 accepted local protocol and current MS031 integration

The preceding in-progress MS030 implementation description is retained as history. Formal
nonauthor local item acceptance now exists for frozen Run55: 45 suites/446 tests passed with
831 unchanged source/build inputs, all sixteen exact retirement ACK phases, sibling/UNKNOWN
preservation, in-place fault recovery and actual reconstructed startup recovery. The exact
criterion audit, source hashes and limitations are in
[android/validation/multi-server-waves-4-5/ms030-final-independent-review.json](android/validation/multi-server-waves-4-5/ms030-final-independent-review.json).

MS031 removes the ambient consumers of those former legacy stores while retaining source
parsers, proven migration/cleanup and conservative unmatched/UNKNOWN barriers. Actual saved fixture migration and current execution were subsequently accepted for local MS031/G4 on exact Run89 by the final independent review at `android/validation/multi-server-waves-4-5/ms031-final-g4-independent-review.json`; full2142 JVM cases passed and838 inputs remained unchanged. MS032/G5 controlled acceptance remains separate. Settings Disconnect retires the exact
credential under the same saved metadata row; it does not claim saved-record removal or
completion of the separate durable management-removal receipt. Failed credential persistence
retains ciphertext and fences the old actor. Current tests must prove that behavior through
the real saved projection, separately from standalone source-store unit evidence. Physical
process death, Android Keystore, live services and signing remain distinct unassessed evidence.
