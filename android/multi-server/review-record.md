# Waves 0–1 review and correction record

All initial work items were assigned explicitly to Luna/high in fresh contexts. MS006/MS007 escalated to explicitly selected Sol/high for architectural judgment. Native spawn accepted those overrides; independent model attestation is not exposed.

Sol `/root/registry_escalation` reviewed MS007 and integrated identity/store/navigation/overview/disposal consistency. Sol `/root/lane_escalation` re-reviewed corrections and independently reviewed the other Sol's config-capability fixture and registry-test corrections. Final integrated **source** disposition: no remaining source blockers. Final full validation evidence passes: 1,627 JVM tests, zero failures/errors/skips, debug/release lint zero errors, and all requested APK assemblies. Instrumented tests compiled only; no device/live acceptance is inferred.

The passing targeted evidence is 152 tests across 12 suites, including all regressions below. XML and output are in [android/validation/multi-server-waves-0-1/targeted/](android/validation/multi-server-waves-0-1/targeted/). Corrections are actual code/tests, not acceptance based on reviewer summaries.

| Finding | Implemented correction | Passing regression evidence |
| --- | --- | --- |
| Registry clear semantics could create unpaired active authority; original projection default-refused compatibility CAS. | [android/app/src/main/java/com/lateapex/collie/data/ServerRegistryStore.kt](android/app/src/main/java/com/lateapex/collie/data/ServerRegistryStore.kt): distinguish saved metadata from absent active credential; mandatory committed projection/atomic CAS. | `clearRetainsMetadataButRemovesActiveCredentialAndReadAdmissionUntilRepaired`; generic and server witness CAS races. |
| Credential and metadata revisions were conflated in a test; registry/navigation incarnation formats differed. | Canonical existing UUID validation; actual metadata edit creates stale metadata witness; credential replacement alone preserves metadata witness. | `registryAndWitnessRejectMalformedOrNoncanonicalIncarnationsWithoutCommit`; `credentialReplacementDoesNotInvalidateCurrentMetadataWitnessOrOverwriteItsCredential`. |
| Durable serialization and process-local lanes conflicted. | [.adr/0106-direct-android-servers-keep-owner-and-lane-identity.md](.adr/0106-direct-android-servers-keep-owner-and-lane-identity.md) explicitly distinguishes inert publication stamps from live nonserializable LaneId. | Lane actor/retirement/ACK tests; absent legacy incarnation/provenance never gains cross-process authority. |
| Owner-wide temporary retirement missed a lane with different counters. | [android/app/src/main/java/com/lateapex/collie/data/ScopedReadContext.kt](android/app/src/main/java/com/lateapex/collie/data/ScopedReadContext.kt): exact durable owner/incarnation/process, independent sibling counters. | `temporaryOwnerRetirementIgnoresSiblingCountersButRequiresOriginalProcessAndIncarnation`; `ownerFreezeInvalidatesSiblingPublicationWithDifferentConnectionCounter`. |
| Same-lane navigation changed shared proxy revision, invalidating a sibling lease. | [android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt](android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt): independent live publication map; no shared custody adoption on ordinary navigation. | Original sibling lease remains valid without recapture in `alternatingUnrelatedCountersDoNotAdoptBindingAndLocalCleanupCannotEraseSiblingTransaction`. |
| Empty-store leases and unstamped records could bypass retirement/provenance boundaries. | Retire live lease before absent-record return; refuse unstamped durable fallback, never guess process/incarnation/lane. | `emptyRecordPublicationLeaseRetiresBeforeDelayedProfileImportCanCommit`; 24-case unstamped legacy matrix. |
| Ordinary nonretiring transport failures shared ACCESS_FROZEN reason with genuine access denial. | `ownerWide` treats ACCESS_FROZEN as owner-wide only when it actually retires the read actor. | `realRepositoryNetworkFailureStaysLocalWhileForbiddenRefusalRoutesOwnerWide`; original sibling lease survives ordinary failure but genuine denial fans out. |
| Presentation suspension deleted browser transaction on Activity stop. | Exact live presentation lease revoked without deleting durable transaction or rotating shared revision. | Existing real Activity `sameActualProfileActivityFreshBEditorReviewAndBrowserTransactionSurviveLateAAndStillWipeOnStop` retained; `browserHandoffSuspendsOnlyPresentationAndPreservesPendingCallbackTransaction`. |
| Local persistence-failure fixture no longer reached a commit under the new local semantics. | Fixture creates a genuine same-lane pending transaction; original encryption/commit failure, disk and successor assertions preserved. | Existing `OwnedProxyRetirementJoinTest` 7/7. |
| Disposal needed actual lane view cleanup, central admission fence and late-settle protection. | [android/app/src/main/java/com/lateapex/collie/data/CollieRepository.kt](android/app/src/main/java/com/lateapex/collie/data/CollieRepository.kt): cleanup callbacks outside locks, exact owned observations/read jobs, central disposed check, no delayed settlement after close. | `RepositoryDisposalTest` 7/7: held sibling request, observers, late reads, one-shot terminal/pairing, exact journal UNKNOWN, delayed saved-copy settlement. |
| Nullable navigation fields were rejected; inventory screens/fresh waits required invented IDs. | [android/app/src/main/java/com/lateapex/collie/ui/ServerNavigationEnvelope.kt](android/app/src/main/java/com/lateapex/collie/ui/ServerNavigationEnvelope.kt): nullable codec, collection/detail separation, fresh wait vs incarnation-bound recovery, exact Activity fields. | `ServerNavigationEnvelopeTest` 11/11; 36/36 Activity conversion paths. |
| Overview metadata could join across servers or unknown nullable scope identities; counts/roster could imply false completeness. | [android/app/src/main/java/com/lateapex/collie/domain/ServerOverviewState.kt](android/app/src/main/java/com/lateapex/collie/domain/ServerOverviewState.kt): explicit metadata ServerId, resolved vs unknown scope, nullable counts, known/unobserved roster coverage. | `OverviewContractsTest` 13/13, including cross-server/session ID collisions and known primary vs unknown/null provenance. |
| Capability fixture differences used ignored test-only JSON. | Serialize actual `BridgeConfigResponse.control`, parse each endpoint through production `api.config`, assert opposite flags and exact mount/bearer dispatch. | `realConfigCapabilitiesRemainWithTheEndpointThatReportedThem`; other Sol independently re-reviewed correction. |
| Initial store inventory misread stale push documentation as provider absence; manifest inventory omitted APK provider. | Inspect concrete ntfy provider/wiring and record stale prose separately from live evidence; include FileProvider entry and explicit app-global disposition. | Source searches, final inventory PASS 187 files/40 declarations. |

No remaining source finding is deferred to Wave2 as a workaround. Deferred Wave2 items are the explicitly planned encrypted persistence, shared owner admission coordination, owner-indexed proxy/retention/push storage and production runtime/navigation composition. No physical/live acceptance is inferred from these source/JVM contracts.

Final lint correction: SuspiciousIndentation in `android/app/src/main/java/com/lateapex/collie/data/CollieRepository.kt` readTarget was corrected with whitespace only. Independent Sol focused re-review passed; all repository bytecode hashes remain identical, and the final successful complete Gradle command reused the passing full suite. No lint baseline or suppression was introduced.

# Waves 2–3 review record

MS-011 first attempt `/root/ms011` explicitly Luna/high. Critical reviewer/corrector
`/root/foundation_review` explicitly Sol/high. Independent correction reviewer
`/root/ms011_independent` explicitly Sol/high. Overrides accepted; no independent model attestation.
Both Sol turns temporarily hit capacity failures and resumed with the requested model, without substitution.

Findings corrected in actual source: ID tombstone typing, companion allocator qualification, callback
lock freedom, same-object nonnull incarnation stability, tokenless legacy preservation, precommit
label validation, false disk commit authority, missing-custody explicit save,256KiB bound, failed
import marker retry and ordinary-insert marker contamination. Final independent reviewer inspected
source hashes and actual XML/output: MS-011 accepted with no remaining local machinery blocker.
31 executed tests,0fail/errors/skips; source digests and reports archived under
`android/validation/multi-server-waves-2-3/ms011-passing/`.
Actual Keystore/device migration and full final native/G2/G3 checks remain separate.
MS-012 must serialize/coalesce callbacks; registry notifications are not authority.

MS-012: `/root/ms012_prep` Luna/high author, `/root/ms013_architecture` Sol/high independent
reviewer. Three findings corrected and re-reviewed: closed subscription retention race, constructor
reconciliation failure observation leak, and retained initial whole-registry credentials. Actual
same-object ABA, failed commit, constructor/disposal tests added. Reviewer independently accepted
source/test correction and41executed0failure final evidence. Artifacts:
`android/validation/multi-server-waves-2-3/ms012-passing/`.
No reviewer implementation; no unresolved MS012 blocker.

MS-013: Luna `/root/ms013_prep` first attempt; Sol `/root/ms013_contract_review` architect/corrector;
other Sol `/root/ms013_independent` final independent reviewer. Accepted actual corrected source,
reviewed hashes and49executed0failure final evidence. Findings corrected: stale coordinator state
adoption, duplicate registration, incomplete disposal ACK, missing shared explicit transitions,
false cleanup success, original refusal loss, overlapping/unstarted original cleanup, predecessor
history, pre-CAS denial dispatch window, concurrent disposal and released listener retention.
Real encrypted registry/projection/repository/HTTPS tests cover failure and race behavior. Final
retry test waits trailing production committed observer to establish previous callbacks complete;
no gate/assertion weakened. Source/test archive:
`android/validation/multi-server-waves-2-3/ms013-passing/`.
No remaining local MS013 blocker; integrated G2/G3 review/final whole-candidate checks pending.

## Waves 2–3 MS-014/MS-016 final correction review

Luna first attempts and focused corrections were followed by Sol production fixes.
Independent Sol /root/proxy_push_recheck inspected actual final source without edits
and reported no remaining blocking findings. Coordinator confirmed reviewed/tested
SHA-256 equality for ProxyIdentityStore, ProxyBindingLifecycle, ProxySignInCoordinator
and NativePushRegistry. Final targeted proxy24 and push21 executed tests pass.
The enclosing69-test run retained2 unrelated failures; neither G2 nor G3 is declared.
See validation/multi-server-waves-2-3/ms014-ms017-second-run/summary.json.

Resolved findings include live-lease-dependent retirement, transaction missing-custody
wildcard, exact-owner and legacy encrypted-outbox/record isolation, observer rollback,
registration-history replay after rotation/retirement, and compatibility with actual
bridge registration sequence resets via bounded per-registration archived ledgers.

## MS-017 final acceptance

Production Luna implementation independently inspected by Sol /root/ms017_review and
subsequently /root/ms015_review and /root/g2_final_review. Final8 tests freshly pass in
validation/multi-server-waves-2-3/ms015-ms018-first-run. Fixture corrections preserved
real authority behavior: successful denial clears credential; failed cipher persistence
leaves original credential unchanged but shared admission permanently closed; original
failed cleanup callback is retried; both sibling and refused fresh lane finish disposal.
No production resolver correction was needed. MS019 retains concrete factory obligations.

## Independent integrated G2 acceptance

/root/g2_integrated_independent (requested gpt-6.1-sol/high, no implementation authorship)
reviewed registry/projection/shared admission/proxy/retention/push/resolver/transport, and
re-reviewed bounded durable tombstone quota, canonical legacy UUID preservation and
final network owner admission. Source/test corrections preserve unknown outcomes,
original cleanup identity and shared resource isolation. Current final source hashes
match executed evidence;291-test coverage is combined broad+fixture-only rerun as
recorded in gate-evidence. Explicit final verdict: G2 satisfied, MS015/MS018 accepted,
MS019 may begin. G3 pending. No device/live-service result implied.

## MS-019 integrated source review and correction history

First implementation author /root/ms019_impl and shared-image slice author
/root/ms019_image_budget were explicitly requested gpt-6-luna/high. Architecture escalation
/root/g3_independent_review implemented factory/manager/AppContainer/fixed-owner repository
corrections; /root/ms019_custody_routes implemented exact automation/handoff cleanup. Both were
requested gpt-6.1-sol/high. These authors did not provide final independent acceptance.
Different Sol /root/g3_final_recheck inspected the actual corrected source and tests, independently
verified 468 Kotlin hashes against g3-final-source.json, and found no source-level blocker.
Requests were accepted by delegation tools; no independent provider/model attestation is claimed.

Corrected findings: successor adoption through raw projection; stale callback reconciliation;
destination open/close and externally disposed repository cleanup; partial-construction original
observer/projection release; cleanup loop interruption; aggregate image local-LRU regression and
resident charge release before recycle; missing saved-route automation fence/handoff identity.
Actual shared-coordinator test proves both original lane fences with unequal counters and fresh
same-process recovery. Proposed broad persistent temporary owner fence was withdrawn because it
would deny legitimate newly admitted actors after reopening; exact original lane events and ACKs
remain authoritative. No new publication epoch or durable lane identity was introduced.

Targeted recovery run freshly executed94 tests:93pass, sole failure was unsupported journal
fixture action/body before disposal. A test-only supported send payload repair preserves exact
original request/body assertions; independent reviewer accepted it. No production changed after
that run. Compile-failed attempts and failing XML remain archived. Required full-native run is
recorded separately before final unconditional G3 acceptance.

## Final independent G2/G3 verdict

/root/g3_final_recheck explicitly accepted MS-019, G2 affected integration revalidation
and G3 after independently inspecting actual final source, XML, logs and artifact hashes.
No remaining blocking findings; reviewer authored no source/test/doc files. Verified
209 suites / 1,780 fresh JVM tests0 failures/errors/skips, required full Gradle success in 15m 32s,
all 468 current Kotlin hashes and all 3 APK sizes/hashes, native/inventory 206/40 passes.
Both lint variants0 errors / 320 warnings; net 4 over G0/G1 are preference API suggestions
including intentionally synchronous encrypted commit, no material security/lifecycle
warning. No baseline/suppression or gate bypass added. Instrumentation compiled only,
release unsigned; no device/live/push-provider acceptance implied.

The concrete corrected issues and failed attempts above remain part of the review trail.
G0/G1 accepted invariants survive; no broad temporary-owner persistent fence, new context
epoch, synthetic legacy authority or mutable credential swap was introduced. Production
startup import, consumer migration, UI and simultaneous monitoring remain later work.

# Waves 4–5 review checkpoints

Luna/high first attempts: `/root/ms020` (MS-020, MS-024, plugin portion of MS-021),
`/root/ms022` (MS-022 architecture incompatibility, no edits), `/root/ms023`
(MS-023), `/root/ms021_controls` (remaining MS-021, then MS-026), and
`/root/ms025_media_launch` (MS-025). Native tools accepted explicit model requests;
independent provider/model attestation is unavailable.

MS-022 author/corrector `/root/routing_architecture` was explicitly Sol/high.
Different Sol/high `/root/push_authority_review` independently accepted its local
implementation and required local evidence after inspecting actual current source and
matching hashes for helper, fixed legacy store, transaction session, callback ViewModel,
proxy Activity, exported callback branch and coordinator against sixth-run archive.
Executed ProxySignInActivity5/5 and ProxyCallbackHandoff4/4 pass in
`android/validation/multi-server-waves-4-5/sixth-corrected-run/`.
Eighth-run runtime15/15 and actual saved Files/Changes handoff2/2 pass; current
factory/manager/helper hashes matched that archive during review. Missing process
callback transactions refuse; no fresh actor can adopt the original transaction.
No live gateway or physical-device acceptance is claimed. MS-026 may proceed.

MS-023 critical correction author `/root/push_authority_review` was explicitly
Sol/high. Different Sol/high `/root/routing_architecture` independently accepted
the bounded authority correction slice after matching runtime, push registry,
credential-publication fence, encrypted registry and runtime factory hashes to sixth-run
archive. Runtime7/7 and push-registry18/18 executed tests pass, zero skips/errors.
Reviewer-found defects corrected: expired final publication, binding-only visible
notification cleanup preserving same-instance successor, and StateFlow callbacks under
publication fence. This accepts the reviewed local correction slice; complete consumer
integration, G4 and physical/distributor evidence are separate dispositions.

MS-025 review found microphone-permission actor recapture and stale recipe/catalog
confirmations under newly sampled contexts. Sol corrections and different-author
final review remain pending. MS-024 font publication/restoration had an ambient legacy
repository check; Sol is implementing exact persisted-owner provenance and closeable
restoration/loaded-face subscriptions. Neither item is accepted yet.

### Waves 4–5 bounded corrections after run13/run14

Independent Sol review (`/root/g4_integrated_review`, read-only) found concrete Settings ambient ownership, legacy restoration, plugin copied-window, push disable-instance, missing caller-envelope and retained Main re-entry defects. These findings reopened G4; no blanket acceptance followed prior fixture passes. Root and Sol authors corrected the bounded slices. Different Sol (`/root/routing_architecture`) accepted exact-instance MS023 correction against thirteenth executed runtime9+registry18 reports and matching source/test hashes. It preserves successor visible/tappable enrollment after delayed disable and historical startup tombstone cleanup. Different-author review found no source blocker in root exact-actor disconnect CAS or saved legacy witness, but no physical process-death claim is made. Run14 executes SavedStateRegistry restoration fixture locally.

Fourteenth actual reports: plugin-copy4, plugin-receipt4, font-loader2, font-owner5, preferred-typeface10, Worktree11 and legacy-restoration1 pass; saved-read6 has one failure exposing missing Pane subject in a Settings cache-watch wrapper. Typed full target correction landed afterward. This is 43 tests, 1 failure, no skips. Plugin and New saved-copy corrections received different-author bounded source review; latest New exact saved-ID/scope provenance correction awaits execution/review. SettingsControls and stopped administration copied-view cleanup remain active findings, and fixed legacy ordinary pairing requires exact committed CAS integration. G4/G5 acceptance remains withheld.

### Waves 4–5 post17 independent review (G4 OPEN)

Fresh nonauthor Sol `/root/g4_final_independent` accepted the bounded source changes for Main leased plain forms/recovery, Changes/History copied-view retirement, exact saved push-tap refusal/original legacy witness, and the New exact-scope restoration correction; corrected-source execution is still required. Reviewer and author also independently inspected manager FIFO fixture joins, QR asynchronous commit ACK, and original-owner positive entry refinements. No provider attestation beyond accepted explicit Sol/high native override is claimed.

New must-fix findings remain: receipt retirement's 128 historical distinct-lane/process fence limit; fresh saved-lane write authorization snapshots missing from Metadata, Machines, Integrations and three plugin Activities; Metadata/View reservation before final mutation dispatch may fabricate UNKNOWN on a provably local negotiation/refusal; New machine/session and form callbacks lack original presentation epoch; NativePanePins omits saved ID from durable namespace. Each is assigned for bounded correction and separate-author re-review. No source-review statement here establishes execution or G4 acceptance. Run18 has a frozen 774-file candidate and is executing targeted tests; its snapshot predates these newly requested corrections.

Post18 nonauthor Sol re-review (source only): actor-admitted receipt reserve/ACK/abandon closes distinct-lane fence exhaustion and monitor-to-repository inversion; old journal rows reconstruct UNKNOWN without historical UUID accumulation. Metadata's own snapshot and final API beforeDispatch hooks close preflight phantom UNKNOWN. Typed body is frozen before await, exact digest/request ID reserve occurs under original admission immediately before mutation. This bounded source finding is closed; corrected-source compilation/execution and other G4 findings remain open.

Post18 second critical New/pins review: nonauthor Sol accepts New opening epoch/original actor+scope guards and separate editable-form restoration. Reviewer reopened pin migration for SharedPreferences memory-before-failed-disk semantics; author added explicit before/mapped recovery journal, source-only reads while pending, blocked normal saves, exact-provenance retry, staged target/readback then cleanup, rollback/no revision on failure. Distinct Sol re-review accepts exact source a805fb52e4fc58c9f983bee88935c633a9e962cbb64ad1fae0804a3d2b680215 and test b4095114a6fb79703cd34a0bfc7cbdc665660eff6824f56701a2d87c03847d0d. New regression applies memory before reporting commit failure and checks reopened/repeated-failure/positive retry. Execution is still pending; dormant mapping has no production startup caller.

Luna fresh-lane authorization batch received separate Sol review: original actor snapshot/grants and host-only scopes accepted, PluginConfig PLAN does not create a bridge operation row, so plan-only phantom receipt removed. Concrete child resourceId and explicit-null-host bugs corrected with owner-labeled dialogs. Queued plugin modal callbacks borrowing a resumed grant remain the current source-open item; author is adding opener epoch guards and actual saved-lane callback regressions before re-review. No G4 acceptance.

Frozen20 integrated G4 review completed across recorded production consumers/manifest categories. Two concrete integration source groups remain: AgentAutomationCustody distinct-lane retirement fence exhaustion via every-saved-lane hooks, and Main legacy bootstrap/import continuations. No additional actual saved-owner fallback found in injected Activity/ViewModel, proxy one-shot callback, native push/taps, Files/media handoff, Android update worker/receiver or phone-global preferences paths. Temporary fixed-legacy compatibility is explicitly pre-cutover; default unused factories remain MS031 debt. Main child intents are now separately reviewed exact-owner, but bootstrap retained parent can still restart app-global B polling after stopped A commit/B replacement; author is adding a persistent read-inert setup boundary plus stopped-parent regression. Neither group is accepted until corrected source review and execution.

Post20 AgentAutomation custody independent review: different-author Sol /root/g4_final_independent verified production custody SHA256 15dad2fbba16af46247e6e1a04baf10abe20831f88ac51ad2991764c7a84cd9d and VM 219613206ee58c9317da1ee777efe9fede02e2e16147a5dd6f62e63f6d61e783, plus tests 330515b205de700439b080c10ba737ba80e46cadfce89f145233f082946c74ee and 285ad73596bee1ed11970af2cf11b89e8d2fb2eae8ccf076637f8eee5a683db3. Bounded source review CLEAR: original actor ACK precedes store monitor, reserve requires exact custody version/committed owner/incarnation/full route/scope/pane; stale disarm only preserves UNKNOWN; no zero-row fence accumulation; old schema1 history never grants authority; exact cancellation cleanup survives the IO-result assignment gap. All 14 custody tests and actual factory 260-lane regression reviewed, not executed by reviewer. Run21 central execution pending.

Main child provenance correction was independently reviewed and exposed a second stopped-parent escape: onStart could poll/render replacement B before rejecting the queued original A handoff. Author /root/main_form_correction added immutable setupOnly to Main/MainViewModel and two parent-isolation tests, preserving four original child tests. Different-author Sol rereview is pending against main-persistent-setup-fence-correction-source.json; no G4 acceptance is claimed.

Main persistent setup rereview found a P2 positive configuration-recreation gap: after A commits while setup is stopped, onCreate recomputes bootstrap from nonempty ambient store, returns unavailable, and never collects retained exact A completion. B read/adoption escape is closed, but legitimate A completion must survive recreation through an inert retained setup mode and exact witness only. Author is correcting and adding A-success/B-refusal recreation cases. Run21 did not execute tests because of a protected lifecycle helper compile error; source remained frozen through terminal.

Root post21 precommit finding: original empty setup retained no empty committed revision through health/pair preparation, so late A success could overwrite B; pair submission could also capture current global B from the old empty form. Sol architecture/repository and MainVM owners are implementing explicit original-empty committed-snapshot compare-and-set. Original configured legacy pairing CAS remains required. Separate-author final review and controlled A/B/empty-ABA tests are required before acceptance.

Post21 original-empty bootstrap correction independently CLEAR: nonauthor Sol /root/g4_final_independent verified all five production/test hashes against run22 frozen manifest; exact record android/validation/multi-server-waves-4-5/twenty-second-bootstrap-independent-review.json. Original empty revision CAS rejects replacement B and empty ABA, stale pair refuses before HTTP, successful remote/local-failed pair remains uncertain without callback/replay/revoke, configured original legacy CAS remains intact. Main setup remains read-inert and exact-witness-only through recreation. Six new repository tests and thirteen actual TLS Main tests reviewed, not executed by reviewer. G4 still OPEN pending central execution and formal ledger closure.

Run24→25 independent fixture/source precheck CLEAR by nonauthor Sol /root/g4_final_independent: all783 current frozen inputs match; only LinkImportEntryTest/PaneLayoutTest changed from the archived full24 candidate. Exact inert-extra whitelist/private-code/custody/prefill/no-autopair checks and actual Activity bundled-font identity checks remain intact. No production/manifest change, transport authority or suppression added. Verified230 suites/1909 tests/2fail/0error/0skip in archived full24; full25 required pipeline still executing. Detailed hash proof android/validation/multi-server-waves-4-5/twenty-fifth-fixture-independent-review.json. G4 remains OPEN until terminal validation and final ledger closure.

### G4 final independent local acceptance

Independent Sol /root/g4_final_independent accepts MS020–026/G4 for the frozen run25 candidate after inspecting actual final source, archived full230-suite1909-test pass, both lint reports, native/inventory logs and original/archived APK sizes/SHA256. No remaining P1/P2 production blocker, no source/test/doc authorship by reviewer. All783 inputs stable; all103 production and38 local manifest hashes match, plus2 justified library/removed entries. Final review android/validation/multi-server-waves-4-5/g4-final-independent-review.json and validation android/validation/multi-server-waves-4-5/twenty-fifth-full-run/validation-summary.json. Net8 lint warnings are nonblocking; CacheWatch PaneAddress API cleanup is explicit MS031 work. No suppression. G5/M1 remains unaccepted, startup dormant at reviewed candidate; TMP drafts have separate unfinished integration. Physical/device/live/signing NOT ASSESSED, instrumented APK compiled only, release unsigned. Historical failed/partial runs remain preserved.

### MS027 final independent local acceptance

Independent nonauthor Sol `/root/g4_final_independent` accepts exact frozenRun36 after actual source/reports/tar/current797-input verification:236suites1991tests0fail/error/skip; all14 production bindings and actual default startup execute. Reviewed source corrections including stale-handle raw fencing, imported-only UNKNOWN barriers and retained Main setup are closed. Formal criteria/limits: `android/validation/multi-server-waves-4-5/ms027-final-independent-review.json`. Prior failed/partial runs stay intact. This does not accept MS028–032 or G5/M1; physical/live/signing remain NOT ASSESSED.

### MS028/MS029 integrated source corrections and remaining closure

Nonauthor Sol /root/g4_final_independent independently found and source-reviewed original repair tap provenance, AllServers result key sets, full-marker uncertainty review/lifecycle fencing, Manage navigation initialization, observer-before-completion switching, stopped management scrubbing, exact soft-input window restoration and faithful fixture corrections. Run42 actual15suites164tests passed with812 frozen inputs unchanged. Broader review then kept item acceptance open for confirmed import loss after default startup selection and the expired unknown-import unavailable exception, plus MainViewModel queued scope revision rebase. Run43 actual16suites172tests passed with813 inputs unchanged for the first scope correction; original credential/actor retirement admission was separately found missing and remains under Sol correction. Luna imports and different-author Sol scope work have nonoverlapping ownership. Root's new positive actual metadata UI test is source-clear but not executed yet.

The same reviewer confirmed a precise exported Main boundary defect for mandatory MS031/G5 closure; ordinary trusted address semantics remain accepted. No guessed UUID should select an internal saved-owner lane through an untrusted exported entry. Stable launcher compatibility, sanitized external dispatch and unexported internal dashboard routing require implementation and tests after MS030 dependencies; no caller/referrer/action heuristic is accepted. These are OPEN dispositions, not passing checklists. Review records and exact hashes remain under android/validation/multi-server-waves-4-5/.

### Wave 5 current executed correction checkpoint — Run47

Frozen817-input Run47 executes23suites213tests207pass6fail0error0skip. Actual original-authority scope14, positive native metadata controls1 and existing one-shot import12 pass; different-author Sol verified the archive and all817 source tar hashes (manifest SHA2568b0d5607cccc35842ed927820240c100e670f674cd63181546f5f5648fa3f5f4). The ordinary non-retiring transport-failure scope bug is corrected; prior failures remain separate. Native graphics preserves real SDK37 visible Activity flows and avoids the diagnosed legacy renderer spin without skipping methods.

MS028/MS029 remain OPEN: explicit local recovery can publish the new recovery-action presentation epoch rather than its exact original attempt stamp, leaving the visible result stale; Sol corrects this without relaxing Form.render. Remaining fixture proof corrections concern exact saved verification-lane disposal, retained detached private view references, legitimate owned Pane reads, and offline/restoration phase isolation. No removal/ambient closure/M1/full-pipeline/device/live acceptance follows. Current archive `android/validation/multi-server-waves-4-5/forty-seventh-integrated-pairing-scope-run`; independent record `android/validation/multi-server-waves-4-5/ms028-first-critical-independent-review.json`.

### MS029 local prerequisite accepted — frozen Run49

Different-author Sol independently accepts actual native picker/Manage metadata and independent scope/selection behavior at817-input Run49 manifestSHA2561b904bdef3995089d85e5be8e64501f8d3d44e42325d03a6a1041edbbc602b03. Scope14, metadata1, offline1, picker/return7, navigation6/default3 and relevant encrypted registry cases pass. Actual STARTED selectedB scoped503 keeps B selection and credentials; fresh A/B reuse each durable host/session hint with matching inner IDs and exact mounted endpoint/bearer/actor. Metadata keeps both credential identities/incarnations and original actor; All remains honestly unavailable. Exact source hashes and item-by-item acceptance `android/validation/multi-server-waves-4-5/ms029-final-independent-review.json`.

Overall Run49 remains FAILED213tests/3MS028failures; MS028 recovery/verification cleanup stays open and MS030 still waits that prerequisite. No G5/M1/full final pipeline/device/live/signing or simultaneous monitoring acceptance follows. Later changes to accepted common source require bounded re-review and current regression.

### MS028 local prerequisite accepted — frozen Run50

Different-author Sol independently accepts actual isolated/manual and reviewed-import Add/Repair at817-input Run50 manifestSHA2569662ce1d7e6761349356bc3bb7007a2a19ebbfbbe442bde8f0cc7b9075002962. Personally verified all817current/tar hashes, terminalstable source, actualunitexecution23suites213tests0fail/error/skip, same-manifest native/inventory271/41/diffstatic checks. Explicit visible local recovery preserves original requeststamp and uses one live offered-action transition; noPAIRreplay/revoke. Heldverification keeps exactownsaved credential through metadata, refuses successor/removal/stop, scrubs original copies and completes exact original-lane cleanup under its retained-ACK/finite-retry contract. Manual/import/diagnostics and MS029offline/scope/metadata cases allpass. Formal `android/validation/multi-server-waves-4-5/ms028-final-independent-review.json`; MS029 acceptance reconfirmed unchangedsource.

Both prerequisites now unlock MS030. Fresh native Luna/high `/root/ms030_removal_recovery` begins actual first implementation in new removal files, with accepted override/provider attestation unavailable; immediate Sol escalation for durable retirement/authority/concurrency after real bounded attempt. Root owns AppContainer/Main/picker/sharedledgers; no overlapping Gradle. MS030–032/G5/fullpipeline and separate physical/live/Keystore/signing evidence remain incomplete. This accepts local saved pairing/selection prerequisites, not simultaneous monitoring or overall feature completion.

### MS030 coherent830-source review and first execution

The actual Luna confirmation/native UI first attempt was escalated to Sol for atomic receipt,
owner closure, runtime disposal and durable scoped recovery. Separate nonauthor Sol review
verified the22-file core checkpoint/current/tar hashes and reviewed all production bindings.
Two initial P2 findings (nonselected scope orphaning/capacity and queued OnShow private-copy
resurrection) have bounded source corrections, with full executed confirmation proof pending.
Root independently identified, and reviewer confirmed, a further P2: the new cached-store source
CAS helper also affects stateless DurableIntentJournal index reads, permanently staling an open
handle after another handle's index write. Its narrow fresh authenticated index/CAS correction
must preserve stale payload-cache write refusal elsewhere. Actual cold production startup resume
is a separate required proof gap; current journal reconstruction/manual ACK is insufficient.

Run53 independently counted41suites387tests4fail0error/skip,830inputs unchanged. The actual
Manage5/Repair1/newcore22/NAV4/font4 pass; confirmation3 fixture failures and one original
verification cleanup frontier/ACK failure remain. Neither narrow passing groups nor full source
review constitutes MS030/G5 acceptance. Exact details and unfrozen/candidate hash relationships
are retained in `android/validation/multi-server-waves-4-5/ms030-first-critical-independent-review.json`.

### MS030 independent final local acceptance — Run55

Formal nonauthor Sol acceptance at
`android/validation/multi-server-waves-4-5/ms030-final-independent-review.json`
contains10 actual Work/Done/spec criteria PASS,831 current/tar hash comparisons, actual45suites/
446executed JVMtestcases0failure/error/skip, terminal unchangedsource and samefreeze native/
inventory298/41/diff checks. IR1 durable nonselectedhintcleanup, IR2 queuedprivateOnShow, IR3 shared
chatindexstaleness, IR4 concurrentruntime snapshot and PROOF1 actualcoldstartup all close. No
production/test source was authored by final reviewer. Model override/provider attestation limits
are explicit. MS031 exportedentry/ambientclosure and MS032/G5/fullfinalpipeline remain separate.


### MS031 current JVM ports independent review — Run61 integration

Nonauthor Sol/high review at `android/validation/multi-server-waves-4-5/ms031-current-jvm-ports-independent-review.json` byte-matched835 current inputs to Run60/Run61 and main production source to Run57. Bounded production review found no new defect, while actual test-port source had three P2 defects: accessing destination repositories before Activity lane publication, reusing immutable fixture ownership across distinct fault-loop connections, and an unpaired History fixture supplied to saved-owner capture. Corrections and re-review remain open. Source-justified proposed direct-store isolation, initialize-before-insert startup provenance, and owner-wide proxy/lead retirement assertions still require actual corrected-source and execution evidence. Run60 targeted39tests pass is separate from the live unfiltered Run61; no MS031/G5 acceptance follows.


## MS031 late cutover corrections and nonauthor review

Fresh Luna/high staged attempts `/root/ms031_run77_changes_fix` and
`/root/ms031_run77_agent_layout_fix` addressed actual source ports and full-run failures. Sol/high
escalation `/root/ms031_next_independent` handled cleanup concurrency and exact result/receipt
protocols after focused unsuccessful fixes. Independent Sol/high
`/root/ms027_startup/ms027_sol_arch` reviewed every critical final correction. Native tooling
accepted the requested model selections; no independent provider/model attestation is available.

Concrete corrected fixtures include Activity construction before published-lane access; exact
TAB scope before initial actor capture; cold readers using the actual installed cipher and
production JSON null policy; event loops with distinct saved owners; explicit typed Callable
results rather than discarded Runnable results; private-body markers distinct from saved server
metadata captions; actual AppCompat queued positive-callback delivery; and captured original
runtime/projection ACK frontiers with at most one exact local-cleanup receipt retry. Original
Completed requirements, scope/owner/incarnation, sibling/private-body/no-extra-read assertions
and existing two-/ten-second budgets remain mandatory.

Final critical source reviews and actual scoped execution are recorded in
`ms031-run84-owned-retirement-independent-review.json`, Run85 Owned9PASS,
`ms031-run83-critical-corrections-independent-review.json`, and Run84 Management5PASS.
Physical21/75 source corrections were authored by Sol `/root/ms031_physical_sol_correction`
and reviewed by a different Sol. Run78's17 remaining compiler diagnostics led to exact declared
API/typed ActivityScenario corrections; Run80 compiled the instrumented APK without device execution.

The staged-only Luna author briefly wrote two actual JVM test files during Run77. Root stopped
writes, retained drafts, restored exact archived inputs and recorded the incident explicitly.
An empty terminal changed-files list is not treated as proof of an uninterrupted freeze for that run.

Fresh nonauthor Sol `/root/ms031_final_g4_source_review` has authored no source and independently
reviews all122 production rows,185 test/helper rows and43 manifest identities. Its current audit is
source-only, bound through Run85. Full Run86, all XML/helper joins, lint/APK artifacts and actual
source hashes remain required before final MS031/G4 acceptance. MS032/G5 acceptance remains open.


### MS031 Run86–87 continuation — gate remains open

Run86 full candidate executed258suites/2142actualJVMtestcases with2failures,0errors,0skips;838inputhashes remained unchanged. Unit failure prevented lint/APK tasks. Actual terminal proof is `android/validation/multi-server-waves-4-5/eighty-sixth-validation-summary.json`; fresh nonauthor Sol independently rejected that candidate in `android/validation/multi-server-waves-4-5/ms031-run86-g4-failed-candidate-review.json`. No prior lint/APK is promoted to this run.

Legacy restoration correction8b56315d42c7199ee8926ebb26d937d8678b4bf431be661eb208092295482c38 received different-author Sol source review, then actual Run87 targeted1PASS16s/838unchanged/freshXML. It requires actual original4lane cleanup and durable Completed before stale restoration checks. MainChild frontier/teardown correction awaits independent review and actual execution. Neither scoped pass nor complete per-row source audit accepts G4/MS031 without a coherent passing full pipeline. MS032/G5 remain pending.


### MS031 / G4 local final acceptance — Run89

Independent nonauthor Sol `/root/ms031_final_g4_source_review` accepts exact Run89 consumer closure:122production+185test/helper rows and43individualmanifest declarations explained. Actual full258suites/2142JVMcases allPASS;1327inventoriedJVMmethods join actual execution;139instrumentedmethods compile-only,13helpers retain named consumers. Required native/inventory/diff/lintDebug/lintRelease/debug/AndroidTest/unsignedrelease assembly passed;0lintError/Fatal,368warnings pervariant. Frozen/current/tar/static/release all838 inputs agree; report summary is explicitly832 appinputs, notmisrepresented838. Final review `android/validation/multi-server-waves-4-5/ms031-final-g4-independent-review.json` SHA9a9260a975b2dd62ff72247fa71fed2ed77d9a23b83797a1d74867d50922277d; actualpipeline `android/validation/multi-server-waves-4-5/eighty-ninth-validation-summary.json`. Exact307row/43declaration proposals were applied with allpreimages checked; priorsemanticfields/historyretained andinventorychecker stillPASS. Historical failed runs/freezeincident remain.

MS032 now starts with fresh explicit `gpt-6-luna`/high `/root/ms032_luna_first`; native tool accepted requested override, provider attestation unavailable. It stages new controlled three-saved-endpoint/true shared-origin different-mount acceptance and criterion mapping without changing production or running Gradle. Root coordinates integration/validation, final independent Sol G5 review required. G5/M1 remains unaccepted. No device/live/signing/simultaneous-monitoring claim.


## Local M1 acceptance reconciled — Run95

Run95 completed the full JVM, debug/release lint, debug APK, instrumented APK and unsigned
release APK pipeline successfully. Its actual JVM execution contains 2,145 tests across
260 suites, with zero failures, errors or skips. Independent final G5 review accepts local
controlled M1 composition with no open findings or execution requirements:
`android/validation/multi-server-waves-4-5/ms032-final-g5-independent-review.json`.
All 840 frozen source/build inputs still match the current checkout, verified during
consolidation on October 25, 2026. This closes the pending Run95 disposition above;
historical failed candidates retain their original outcomes.

Acceptance covers saved-server migration, pairing, selection, restoration, removal and exact
owner isolation, including the controlled shared-origin mounts and signed-push/proxy callback
compositions. Device execution, real Keystore/process death, live gateways/distributors,
production signing, physical accessibility and simultaneous monitoring remain unassessed.
