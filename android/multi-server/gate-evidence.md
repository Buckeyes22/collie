# Waves 0–1 gate evidence

Candidate: uncommitted working tree over `0d49fe63c504e338a6cd86d023c482b63904f1c5`.
Scope is foundations only. No multi-server registry/runtime production composition is activated.

All component tests below passed in the 152-test integrated targeted run. Complete XML and Gradle output:
[android/validation/multi-server-waves-0-1/targeted/](android/validation/multi-server-waves-0-1/targeted/).
Full unit/lint/build gates pass: 1,627 executed JVM tests (zero failures/errors/skips), debug/release lint zero errors, debug/instrumented/unsigned release assemblies successful. Final Gradle output, JUnit archive, lint XML, source and artifact hashes are retained in `android/validation/multi-server-waves-0-1/full/`.

| Item | Authoritative completion evidence | Component disposition |
| --- | --- | --- |
| MS-001 | Checked consumer ledger and semantic inventory; detector PASS 187 source files/40 manifest declarations, including APK FileProvider; planted unexplained source failed before removal; every Activity/entry has disposition/downstream owner. | Verified; final source checker PASS |
| MS-002 | ADR 0106 transition tables/ordering; independent Sol consistency review with MS005/006/007/009. Explicit refinements: absent active credentials retain metadata; inert publication stamps may persist but never restore live lanes. | Verified |
| MS-003 | MultiServerFixtureSupportTest 8/8: actual HTTPS/API routing, real config flags, held responses, dropped one-shot mutation reply, typed pairing/gateway provenance, cipher/persistence/migration fault seams, deterministic clocks. Capability correction independently re-reviewed by other Sol. | Verified |
| MS-004 | Dependent-store owner mapping, null-incarnation preservation, ownerless quarantine, shared budgets/keys; separate source/JVM/instrumented/device/live evidence; concrete ntfy implementation vs stale absence prose identified. | Verified |
| MS-005 | SavedServerTest 8/8: names/IDs, same-host mounts, canonical duplicate URL, remove/re-add keys, nullable/Unicode framed key collisions and redacted diagnostics. | Verified |
| MS-006 | ServerRegistryContractTest 16/16: stable A Connection/capture through A/B metadata, record-local and compatibility CAS races, stale A vs successor, callbacks outside locks, legacy and cleared read refusal, metadata vs credential revisions, canonical incarnation validation. Test reference registry only, no encrypted production persistence. | Verified |
| MS-007 | LaneIdentityContractTest 7/7 and ProxyLanePublicationTest 8/8: equal generations cannot transfer actors/publication/retirement, owner routing and exact ACK, different lane counters, successor cleanup, real lost-read vs gateway denial, original sibling proxy leases, unstamped legacy refusal, browser callback custody. Existing OwnedProxyRetirementJoinTest 7/7 plus custody/repository regressions pass. Both Sol implementations/fixes independently re-reviewed. | Verified |
| MS-008 | RepositoryDisposalTest 7/7: repeated observations close; sibling held read survives; callbacks outside admission lock; post-close refusal; cancellation-resistant late read; one dispatched terminal write; exact frozen launch UNKNOWN persists; delayed saved-copy settlement cannot republish. | Verified |
| MS-009 | ServerNavigationEnvelopeTest 11/11: native Intent/Bundle roundtrip, missing/invalid/unknown/removed/replaced/cleared refusal, no ambient fallback/restored authority, nullable fields, recovery incarnation, structural Back, collection/detail targets. Conversion map covers all 36 Activities; simultaneous tasks allocate fresh lanes later MS017. | Verified |
| MS-010 | OverviewContractsTest 13/13: unknown vs zero, paused/offline, current/stale/saved, monotonic vs restored wall time, known/unobserved roster, host-bounded widening, contributor health, cross-server/session collisions, unknown vs normalized primary metadata provenance, overflow-safe freshness and scheduling inputs. | Verified |

## Gates

G0: **satisfied**. Component evidence is complete, consistent and reconciled against final source and the passing inventory checker.

G1: **satisfied**. Component contracts/tests, required Sol reviews and corrected-portion re-reviews, final native checker, full unit suite, debug/release lint, debug/release assembly, instrumented compilation and current-source audit all pass. The whitespace-only lint correction preserved bytecode and received focused Sol re-review; Gradle correctly reused the passing full test result.

## Scope and evidence limits

Owner admission coordination (MS013), owner-indexed proxy persistence (MS014), encrypted registry/import (MS011), runtime manager and navigation activation are not implemented by these waves. The tests establish live identity and routing/ACK contracts, not a production concurrent runtime. Missing legacy incarnation never becomes invented authority.

No physical device tests, live service acceptance, distributor delivery, production signing or publication are claimed. Instrumented APK compilation is distinct from execution. These later acceptance environments do not block local foundation gates.

Terminal independent Sol evidence audit confirms G0/G1 satisfied against actual reports/artifact hashes; no remaining required foundation work.

# Waves 2–3 evidence (candidate in progress)

MS-011 local machinery: **Complete**, independent Sol accepted final source +31 executed passing
JVM tests with zero failures/errors/skips. Production source
`android/app/src/main/java/com/lateapex/collie/data/EncryptedServerRegistryStore.kt`.
Production-backed tests: EncryptedServerRegistryStoreTest8 and EncryptedServerRegistryBoundaryTest23.
Archive/source hashes: `android/validation/multi-server-waves-2-3/ms011-passing/summary.json`.
Covers exact/missing legacy preservation, commit/encryption/readback/cleanup faults, dirty-memory
commit failure, versions/markers/corruption, duplicate mounts/count/size/tombstone bounds, remove/restart
no resurrection and callback lock freedom. Import activation remains MS-027.

MS-012 in progress. MS-013 preparation only. MS-014–MS-019 not started. G2/G3 **pending**.

MS-012: **Complete**, independent Sol D5 acceptance after10projection+31registry executed tests,
zero failures/errors/skips. Covers stable metadata identity A/B, exact atomic compatibility CAS,
competing/removal races, same-object ABA, no old-ID resurrection, current value/replay during held
publication, reentrant coalesced notifications, failure preservation and lifecycle cleanup.
Archive/source hashes: `android/validation/multi-server-waves-2-3/ms012-passing/summary.json`.
MS-013 now in implementation; MS-014 read-only prep. G2/G3 remain pending.

MS-013: **Complete**, other independent Sol accepted final49test run across6suites: coordinator8,
production encrypted-registry/projection/repository HTTPS races13, disposal7, lane7, owned
retirement4, projection10. Zero failures/errors/skips, actual main/test compilation and execution.
Pre-persistence held transaction test proves no sibling dispatch; same-owner refusal/control
fanout and A/B failure isolation, exact multiple batch/predecessor cleanup, failed persistence,
Boolean cleanup refusal, concurrent/reentrant disposal and listener release established.
Archive/source hashes: `android/validation/multi-server-waves-2-3/ms013-passing/summary.json`.
MS-014/MS-016 in implementation; MS-015 shared schema review before edits. G2/G3 pending.

## Waves 2–3 proxy/push acceptance checkpoint

MS-01424tests and MS-01621tests freshly execute with0failures/errors/skips;
independent final Sol source review and tested/reviewed hashes agree. Enclosing
69-test run had2 other-item failures, preserved rather than misreported as a pass.
G2 remains pending MS-015, MS-017 final rerun, MS-018 and integrated review.
G3 remains pending MS-019. Native checker passes at this checkpoint in
validation/multi-server-waves-2-3/native-ms014-ms017-checkpoint.log.

## MS-017 executed destination boundary

Eight fresh actual-backed destination tests pass, source independently reviewed. Broader
113-test checkpoint has112pass1transportfixturefailure; its XML, summary, source snapshot
and failed log are preserved. This is not overall G2 acceptance.

## G2 satisfied — final local foundation disposition

Independent Sol /root/g2_integrated_independent accepts actual current integrated source.
MS011–MS018 complete. Final291-test coverage combines267 unaffected passing tests from
broad run with24 freshly passing tests from fixture-only rerun (Launch21, transport3).
Only those test files changed; production SHA-256 snapshot is unchanged. Earlier failures
remain retained, not presented as green. Native checker and inventory201/40 pass.
See validation/multi-server-waves-2-3/ms015-ms018-second-run and
ms015-ms018-fixture-passing summaries, associated logs and exact source snapshots.
G3 remains pending MS019 actual composition and independent review.

## G3 satisfied — Waves 2–3 final candidate

Independent read-only Sol /root/g3_final_recheck accepts MS-019, affected G2 integration
revalidation and G3. Complete current-candidate source review has no blocking findings.
All 468 Kotlin hashes in g3-final-source.json match current source; independently checked
all 3 APK byte sizes/SHA256 against g3-final-run/validation-summary.json.

Required full Gradle invocation BUILD SUCCESSFUL in 15m 32s:209 suites / 1,780 freshly executed
JVM tests,0 failures/errors/skips; debug/release lint 0 errors (320 warnings each), all APK
assemblies pass.40 tasks executed / 113 up-to-date; debug main compile reused, test/release
compile executed. Instrumentation compiled only; release unsigned. Native policy checker,
inventory 206/40 and diff whitespace pass. No suppressions/baselines/gate weakening.

Final artifacts under android/validation/multi-server-waves-2-3/:
g3-final-native.log, g3-final-source.json, g3-final-run/summary.json,
g3-final-run/validation-summary.json, archived full JVM XML/lint reports,
native-g3-final.log and inventory-g3-final.log. Earlier failure evidence remains separate.
No device/live-service acceptance, startup import, Wave4 migration or UI/monitoring claim.

## G4 — local consumer migration accepted (2026-10-19)

MS020–026 complete for the accepted local gate. Frozen783 source/build inputs and terminal unchanged proof: android/validation/multi-server-waves-4-5/twenty-fifth-frozen-source.json and twenty-fifth-source-release.json. Full required Gradle pipeline succeeds17m59s;230 suites1909 freshly executed JVM tests0fail/error/skip; both lint variants328warnings0errors, native merged manifest/inventory244sources40entries/diffcheck pass. Exact logs, XML, lint, archived APK sizes/hash evidence: android/validation/multi-server-waves-4-5/twenty-fifth-full-run/validation-summary.json. Independent nonauthor Sol acceptance: android/validation/multi-server-waves-4-5/g4-final-independent-review.json. Per-row consumer proof is in consumer-inventory.json. Actual fixed legacy compatibility remains until reviewed MS027 migration and MS031 removal. CacheWatch address-holder constructor cleanup is required MS031 debt.

G5/M1 not accepted; startup import dormant at this source. Device/Keystore/process death/live services/separate machines/signing NOT ASSESSED, instrumented APK compiled only, release unsigned. No simultaneous monitoring is delivered by this gate.

## MS027 local startup cutover accepted

FrozenRun36 full236suites1991JVMtests0fail/error/skip and797unchanged inputs satisfy local startup/import/dependent-store criteria with different-author Sol final acceptance. Actual default initialization3 and all-store Application5 are part of this full run. Exact evidence `android/validation/multi-server-waves-4-5/ms027-final-independent-review.json`; no current lint/assembly/device/live inference. G5/M1 remains pending MS028–032 and final required pipeline.

### Current Wave 5 integration audit after Run43

G5/M1 is OPEN. Manual pairing/repair and picker flows have local targeted passing Run42 (15suites164tests) and first scope-ordering candidate Run43 (16suites172tests); all source inputs were frozen unchanged through each terminal. These passes do not close newly identified requirements: actual reviewed READY import handoff into isolated Add/Repair, original actor/credential admission on queued scope persistence, owner-specific removal/cleanup recovery, ambient adapter removal, and the exported entry-point boundary. The final full unit/lint/debug/instrumented/release pipeline remains required.

Exact targeted evidence: android/validation/multi-server-waves-4-5/forty-second-validation-summary.json and android/validation/multi-server-waves-4-5/forty-third-validation-summary.json. Independent current findings: android/validation/multi-server-waves-4-5/ms028-first-critical-independent-review.json and android/validation/multi-server-waves-4-5/ms031-exported-entry-independent-review.json. Historical accepted G4/Run36 remain separately anchored to their exact prior sources; no current full-feature or device/live/signing pass is inferred.

### Wave 5 current executed correction checkpoint — Run47

Frozen817-input Run47 executes23suites213tests207pass6fail0error0skip. Actual original-authority scope14, positive native metadata controls1 and existing one-shot import12 pass; different-author Sol verified the archive and all817 source tar hashes (manifest SHA2568b0d5607cccc35842ed927820240c100e670f674cd63181546f5f5648fa3f5f4). The ordinary non-retiring transport-failure scope bug is corrected; prior failures remain separate. Native graphics preserves real SDK37 visible Activity flows and avoids the diagnosed legacy renderer spin without skipping methods.

MS028/MS029 remain OPEN: explicit local recovery can publish the new recovery-action presentation epoch rather than its exact original attempt stamp, leaving the visible result stale; Sol corrects this without relaxing Form.render. Remaining fixture proof corrections concern exact saved verification-lane disposal, retained detached private view references, legitimate owned Pane reads, and offline/restoration phase isolation. No removal/ambient closure/M1/full-pipeline/device/live acceptance follows. Current archive `android/validation/multi-server-waves-4-5/forty-seventh-integrated-pairing-scope-run`; independent record `android/validation/multi-server-waves-4-5/ms028-first-critical-independent-review.json`.

### MS029 local prerequisite accepted — frozen Run49

Different-author Sol independently accepts actual native picker/Manage metadata and independent scope/selection behavior at817-input Run49 manifestSHA2561b904bdef3995089d85e5be8e64501f8d3d44e42325d03a6a1041edbbc602b03. Scope14, metadata1, offline1, picker/return7, navigation6/default3 and relevant encrypted registry cases pass. Actual STARTED selectedB scoped503 keeps B selection and credentials; fresh A/B reuse each durable host/session hint with matching inner IDs and exact mounted endpoint/bearer/actor. Metadata keeps both credential identities/incarnations and original actor; All remains honestly unavailable. Exact source hashes and item-by-item acceptance `android/validation/multi-server-waves-4-5/ms029-final-independent-review.json`.

Overall Run49 remains FAILED213tests/3MS028failures; MS028 recovery/verification cleanup stays open and MS030 still waits that prerequisite. No G5/M1/full final pipeline/device/live/signing or simultaneous monitoring acceptance follows. Later changes to accepted common source require bounded re-review and current regression.

### MS028 local prerequisite accepted — frozen Run50

Different-author Sol independently accepts actual isolated/manual and reviewed-import Add/Repair at817-input Run50 manifestSHA2569662ce1d7e6761349356bc3bb7007a2a19ebbfbbe442bde8f0cc7b9075002962. Personally verified all817current/tar hashes, terminalstable source, actualunitexecution23suites213tests0fail/error/skip, same-manifest native/inventory271/41/diffstatic checks. Explicit visible local recovery preserves original requeststamp and uses one live offered-action transition; noPAIRreplay/revoke. Heldverification keeps exactownsaved credential through metadata, refuses successor/removal/stop, scrubs original copies and completes exact original-lane cleanup under its retained-ACK/finite-retry contract. Manual/import/diagnostics and MS029offline/scope/metadata cases allpass. Formal `android/validation/multi-server-waves-4-5/ms028-final-independent-review.json`; MS029 acceptance reconfirmed unchangedsource.

Both prerequisites now unlock MS030. Fresh native Luna/high `/root/ms030_removal_recovery` begins actual first implementation in new removal files, with accepted override/provider attestation unavailable; immediate Sol escalation for durable retirement/authority/concurrency after real bounded attempt. Root owns AppContainer/Main/picker/sharedledgers; no overlapping Gradle. MS030–032/G5/fullpipeline and separate physical/live/Keystore/signing evidence remain incomplete. This accepts local saved pairing/selection prerequisites, not simultaneous monitoring or overall feature completion.

### MS030 first integrated execution — Run53 remains unaccepted

The coherent830-input candidate executes41suites387JVMtests:383pass,4fail,0error/skip,
with all source/build inputs unchanged. Production and test Kotlin compile. The22 new
atomic journal/production removal/real write-failure/native notification tests, four NAV
cleanup tests, four presentation-store tests, five actual Manage removal cases and actual
Repair pending-cleanup case pass. Exact archive and summary:
`android/validation/multi-server-waves-4-5/fifty-third-removal-run` and
`android/validation/multi-server-waves-4-5/fifty-third-validation-summary.json`.

This is not MS030 acceptance. Three native confirmation fixture cases need queued Handler
callback delivery and exact Android OnShow Message listener capture. One existing verification
custody test reaches an active original CREDENTIAL_REPLACED cleanup delivery before the separate
projection publication frontier is drained; its mandatory exact ACK/disposalComplete proof stays.
Independent review additionally confirms the shared-helper stale chat index P2 and requires an
actual reconstructed production container startup resume test, beyond samegraph retry/manual ACK.
Sol corrects those bounded branches; Luna corrects only the confirmation fixture. Current review:
`android/validation/multi-server-waves-4-5/ms030-first-critical-independent-review.json`.

Run51/52 compile failures are preserved with zero executed tests and no old XML attribution.
MS031 ambient closure, MS032, final required full pipeline and G5 remain OPEN. Device/live/
Keystore/signing are not assessed; M1 saved switching does not provide simultaneous monitoring.

### MS030 local item accepted — frozen Run55

Different-author Sol formally accepts all10 MS030 local criteria against831source/build
inputs, manifestSHA2569c966ad408ec10b48cd7723812668e37faa864b56177694e034e332bf89624fd.
Actual45suites446JVMtests pass with no failures/errors/skips, unit task executed, BUILD SUCCESS4m9s.
Every current/tar byte independently matches, releaseexit0/no changed files. Samefreeze native
configuration, inventory298sources41components and diffcheck pass. The detector expansion
adds15indirect sensitive-store sources/tests with explicit pendingMS031closure dispositions;
coveragepass never substitutes for closure. Formal criterion record:
`android/validation/multi-server-waves-4-5/ms030-final-independent-review.json`.

All4 independent production findings and the actualcoldstartup proof gap are closed. Receipt+
canonicalabsence/replacement, originaladmission/runtime/construction+14store ACKs, exactfont/NAV/
push/proxy cleanup, unknown outcomes, siblingread preservation, nativeconfirmation/ManageRetry/
repairpending UI, freshdata/file/cipherfault recovery and coldproduction resume all have scoped
source/execution proof. A held constructor must leave runtimeACK Pending and originalactor refused;
release+exactfrontierjoin permits one deliberateoriginalretry and actualdisposalComplete. The
stronger boundarytest retains exactphase AND hookreached/unACK evidence. All prior failures remain.

MS031 now starts Luna-first actualCacheWatch owner-constructor removal, then immediateSol critical
exportedentry/ambientcutover. MS032/G5M1/fullunfilteredfinalpipeline/device/live/realKeystore/signing
remain OPEN or NOT ASSESSED. This acceptance does not provide simultaneous monitoring.


MS031 current integration: Run60 executed seven suites39 actual testcase nodes with zero failures/errors/skips and835 stable source/build inputs; all JVM test sources compile. `android/validation/multi-server-waves-4-5/sixtieth-validation-summary.json` records exact timestamps and source identity. Run61 full unfiltered suite is running; failures already expose test storage namespace and Activity lane setup defects under correction. Neither targeted execution nor structural inventory303sources/42components closes MS031 or G5. Instrumented ports/compilation, current full pipeline, semantic row closure and final independent review remain required.


## MS031 current cutover regression checkpoint — Run86 pending

This checkpoint is not MS031/G4/G5 acceptance. The final production cutover removes ordinary
ambient repository, task, pairing, callback, worker and push/restoration fallbacks; startup-only
legacy migration remains explicit. The structural ledger covers307 sources (122 production and
185 tests/helpers) and43 individual manifest declarations, including both FileProvider authorities
and path grants. Fresh independent final source review explains every row; final execution/source
reconciliation remains required.

Actual scoped corrections now pass on their recorded frozen candidates: Changes10 (Run79),
AgentAutomation5/Layout1/PairingForm23 (Run81), TabTransfer3/Machines5 (Run82), actual Manage
removal5 (Run84), and OwnedRetirementConsumers9 (Run85). These results preserve original owner,
incarnation, lane, private body, sibling and durable cleanup ACK oracles. Run77's full2142-test
execution had15 failures and an explicitly preserved temporary two-file freeze incident; it is
failed diagnostic evidence, not a passing gate. All later targeted source releases are stable.

Run80 actually compiled and assembled the instrumented APK; all21 physical source files/75 named
tests remain and the exact APK/hash is archived. Zero device tests ran. Physical lifecycle/Keystore,
real gateways/distributors, separate machines and production signing remain NOT ASSESSED.

Run86 now executes the exact required unfiltered unit/lint/debug/instrumented/unsigned-release
command on838 frozen source/build inputs. Fresh native/inventory/diff checks and their full838-file
map exactly match its freeze at
`android/validation/multi-server-waves-4-5/eighty-sixth-static-checks.json`.
Only terminal reports and final independent all-row review can establish current MS031/G4 acceptance.
MS032's three-controlled-endpoint M1 acceptance and G5 remain unstarted prerequisites after this gate.


### MS031 Run86–87 continuation — gate remains open

Run86 full candidate executed258suites/2142actualJVMtestcases with2failures,0errors,0skips;838inputhashes remained unchanged. Unit failure prevented lint/APK tasks. Actual terminal proof is `android/validation/multi-server-waves-4-5/eighty-sixth-validation-summary.json`; fresh nonauthor Sol independently rejected that candidate in `android/validation/multi-server-waves-4-5/ms031-run86-g4-failed-candidate-review.json`. No prior lint/APK is promoted to this run.

Legacy restoration correction8b56315d42c7199ee8926ebb26d937d8678b4bf431be661eb208092295482c38 received different-author Sol source review, then actual Run87 targeted1PASS16s/838unchanged/freshXML. It requires actual original4lane cleanup and durable Completed before stale restoration checks. MainChild frontier/teardown correction awaits independent review and actual execution. Neither scoped pass nor complete per-row source audit accepts G4/MS031 without a coherent passing full pipeline. MS032/G5 remain pending.


### MS031 / G4 local final acceptance — Run89

Independent nonauthor Sol `/root/ms031_final_g4_source_review` accepts exact Run89 consumer closure:122production+185test/helper rows and43individualmanifest declarations explained. Actual full258suites/2142JVMcases allPASS;1327inventoriedJVMmethods join actual execution;139instrumentedmethods compile-only,13helpers retain named consumers. Required native/inventory/diff/lintDebug/lintRelease/debug/AndroidTest/unsignedrelease assembly passed;0lintError/Fatal,368warnings pervariant. Frozen/current/tar/static/release all838 inputs agree; report summary is explicitly832 appinputs, notmisrepresented838. Final review `android/validation/multi-server-waves-4-5/ms031-final-g4-independent-review.json` SHA9a9260a975b2dd62ff72247fa71fed2ed77d9a23b83797a1d74867d50922277d; actualpipeline `android/validation/multi-server-waves-4-5/eighty-ninth-validation-summary.json`. Exact307row/43declaration proposals were applied with allpreimages checked; priorsemanticfields/historyretained andinventorychecker stillPASS. Historical failed runs/freezeincident remain.

MS032 now starts with fresh explicit `gpt-6-luna`/high `/root/ms032_luna_first`; native tool accepted requested override, provider attestation unavailable. It stages new controlled three-saved-endpoint/true shared-origin different-mount acceptance and criterion mapping without changing production or running Gradle. Root coordinates integration/validation, final independent Sol G5 review required. G5/M1 remains unaccepted. No device/live/signing/simultaneous-monitoring claim.


### MS032 scoped core result — G5 still open

Run90 actualcore1PASS15s839stable/freshXML has independent exactsource/execution join at `android/validation/multi-server-waves-4-5/ms032-run90-core-independent-execution-review.json`. This closes three-saved/shared-origin/cold/metadata/repair/remove/readd composition only. The G5 existing-evidence map retains exact component boundaries; real same-inner-ID cache/304/draft/receipt/capability and actualsignedpush/proxycallback paths withBselection remain under corrective source review. No current G5 acceptance or device/live/signing result is inferred.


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
