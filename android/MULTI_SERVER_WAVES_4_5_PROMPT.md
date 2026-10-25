# Execution prompt: multi-server Waves 4 and 5

Implement Waves 4 and 5 of the Collie Android multi-server implementation plan. Execute code, tests, documentation, integration, corrections, and independent review. Do not stop at proposing another plan.

Repository:

- ${REPO_ROOT}

## Read first and preserve the accepted foundations

Read:

- AGENTS.md
- CLAUDE.md
- android/MULTI_SERVER_DESIGN_SPEC.md
- android/MULTI_SERVER_IMPLEMENTATION_PLAN.md
- android/MULTI_SERVER_EXECUTION_STATUS.md
- .adr/0106-direct-android-servers-keep-owner-and-lane-identity.md
- android/multi-server/gate-evidence.md
- android/multi-server/review-record.md
- android/multi-server/consumer-inventory.md
- android/multi-server/consumer-inventory.json
- android/multi-server/dependent-stores.md
- android/multi-server/navigation-conversion.md

Consult current source, accepted contracts, fixtures, and previous evidence under:

- android/multi-server/
- android/app/src/test/java/com/lateapex/collie/multiserver/
- android/validation/multi-server-waves-2-3/

The current handoff records MS-001–MS-019 and G0–G3 complete. Start from their actual implemented contracts and reviewed corrections. Check the current branch/diff and handoff consistency, but do not repeat the prior waves or perform their entire historical audit before making progress. Reopen completed work only for a concrete regression or integration incompatibility.

The last handoff described an uncommitted tree on `fix/busy-agent-replies` over `0d49fe63c504e338a6cd86d023c482b63904f1c5`. Inspect the actual state rather than assuming those identities remain current. Preserve tracked and untracked source, tests, plans, ADRs, inventories, and evidence. Do not reset, clean, or stash away completed work.

The implementation plan defines item scope and completion criteria. The design spec defines behavior, with accepted refinements in ADR 0106 and foundation contracts. Existing implementations use concrete names such as `RegistryServerConnectionStore`, `ServerRuntimeFactory`, `ServerRuntimeManager`, and `ServerDestinationResolver`; reuse them rather than creating parallel replacements from older proposed filenames.

## Scope and stopping point

Complete MS-020 through MS-032, G4, and G5 / M1.

Wave 4:

- MS-020, D4: migrate dashboard, pane, workspace, and read-content screens.
- MS-021, D5: migrate control operations and durable recovery consumers.
- MS-022, D5: migrate proxy sign-in and callback handoffs.
- MS-023, D5: migrate native push delivery, startup, and taps.
- MS-024, D4: migrate settings, server administration, and compatibility state.
- MS-025, D5: migrate New, launch plans, media, and asynchronous pickers.
- MS-026, D4: migrate imports, external entry points, workers, and multiwindow.

Wave 5:

- MS-027, D5: activate startup migration and dependent-store reconciliation.
- MS-028, D4: implement isolated Add server and re-pair flows.
- MS-029, D3: implement the server picker and Manage servers.
- MS-030, D5: implement removal, targeted cleanup, and management recovery.
- MS-031, D4: remove ambient compatibility paths and close the consumer audit.
- MS-032, D4: accept M1 saved-server behavior.

Deliver actual production consumer wiring and usable saved-server flows, not only types or demonstrations against fakes.

Stop after these waves are implemented, tested, corrected, and reviewed. Do not implement Wave 6 overview polling/scheduling, Wave 7 combined All servers dashboard, or later acceptance/release work. M1 provides safe saved connections and switching; it is not completion of simultaneous monitoring.

Preserve single-server compatibility while Wave 4 consumers migrate. Keep production startup import dormant until MS-027 prerequisites are satisfied. Temporary compatibility must capture the actual fixed legacy owner, never manufacture a saved identity or fallback to the currently selected server. Remove superseded production ambient routes in MS-031.

## Model routing, escalation, and review

I explicitly authorize native subagent delegation and these model overrides:

- First implementation attempt for every work item: `gpt-6-luna`, reasoning `high`.
- Escalation and critical review: `gpt-6.1-sol`, reasoning `high`.

Inspect actual delegation capabilities. Select models explicitly; where model overrides require fresh context, use `fork_turns="none"` and self-contained briefs. Record requested models and available confirmation without inventing provider/model attestation. Disclose unavailable models or overrides; do not silently substitute or label inherited agents Luna.

You are the coordinator. Keep first implementation attempts Luna-first, including D5 items. Delegate bounded work, integrate it, coordinate tests, and enforce dependency and review gates.

Escalate to Sol after two focused unsuccessful fixes, or immediately when architecture, concurrency, migration, or authority requires judgment. Escalate any proposal that could weaken credential custody, exact CAS, retirement ordering, unknown-outcome handling, or an accepted shared contract. Do not waste attempts on an approach already known to be unsafe.

Escalation briefs must include item/criterion, absolute paths and symbols, current diff, actual evidence, attempted corrections, precise question, and affected dependents. Sol may implement corrections; return bounded follow-up work to Luna when useful.

Require final independent Sol review for MS-021, MS-022, MS-023, MS-025, MS-027, and MS-030. Require integrated Sol review of G4 consumer closure and G5/M1 migration, pairing, selection, removal, and restoration. The final reviewer of a critical correction must not be its author; if Sol implements a fix, obtain review from another Sol agent.

Review real current source/diffs and evidence. Correct findings and re-review affected portions. Do not treat an agent report or an earlier passing gate as proof that newly changed code is correct.

## Dependency scheduling and edit ownership

MS-020–MS-025 are initially ready under the accepted handoff. MS-026 requires MS-022. Respect these direct dependencies:

| Item | Requires |
| --- | --- |
| MS-020 | MS-019, MS-017, MS-015 |
| MS-021 | MS-019, MS-015, MS-017, MS-018 |
| MS-022 | MS-019, MS-014, MS-017 |
| MS-023 | MS-019, MS-016, MS-017, MS-018 |
| MS-024 | MS-019, MS-017, MS-018 |
| MS-025 | MS-019, MS-015, MS-017, MS-018 |
| MS-026 | MS-019, MS-017, MS-022 |
| MS-027 | MS-011, MS-019, MS-020, MS-021, MS-022, MS-023, MS-024, MS-025, MS-026 |
| MS-028 | MS-027, MS-025, MS-022 |
| MS-029 | MS-027, MS-020, MS-024 |
| MS-030 | MS-028, MS-029, MS-021, MS-023 |
| MS-031 | MS-028, MS-029, MS-030 |
| MS-032 | MS-031, MS-003 |

Prioritize the Wave 4 consumer work that unlocks startup cutover. After MS-027, pairing and management UI may proceed independently where file ownership permits. UI preparation can start earlier against accepted contracts, but do not activate unfinished flows or count prerequisite work complete prematurely.

Use actual concurrency limits. Partition work by owned feature/files rather than having agents simultaneously edit the same Activity, repository, container, or shared navigation helper. In particular, coordinate MS-020/MS-021/MS-025 edits to pane/New flows and MS-022/MS-026 callback/import entry points. Serialize overlapping edits and reserve integration ownership for shared changes.

Each fresh-context brief needs the task, prerequisites, relevant spec sections, current symbols, accepted corrections, file ownership, access rules, required tests, and escalation policy. Workers must preserve others' changes and return a bounded diff/summary. Coordinate shared contract amendments explicitly.

## Consumer migration requirements

Use the checked inventory as the completion ledger, not a fixed historical count of files or Activities. Include indirect aliases, feature sessions, pooled/detached view rows, static handoffs, stopped/restored Activities, notification callbacks, workers, and multiple tasks.

Every server-owned route must resolve and capture its saved-server owner before asynchronous work starts. Selection is presentation/navigation state, not a mutable source of credentials. `ServerId`, URL/mount, pairing label, Crew host, session, subject, credential incarnation, and lane identity retain their distinct roles.

Preserve these properties throughout the conversion:

- Exact owned pane/workspace navigation, tab strips, Files/Changes, history, image/font reads, drafts, ETags, cached content, and Back/return behavior.
- Original action owner, incarnation, lane, subject, screen/plan witness, request ID, and receipt through preparation, confirmation, dispatch, publication, reconciliation, and cleanup.
- No automatic replay after a lost mutation reply, cancellation, switching, or disposal. UNKNOWN tracking stays original-owner bound; abandoning it does not undo remote work.
- Photo/document picker, microphone/STT, upload, layout/launcher plan, and sign-in callbacks cannot apply to a replacement pane or selected server.
- Proxy binding remains owner-scoped while presentation leases remain lane-local. Activity stop cannot destroy a legitimate one-shot callback transaction.
- Push startup, registration, verification, slot sequences, tombstones, visible tags, PendingIntent identity, and taps remain enrollment/owner-scoped. A tap returns an owned destination and never executes input.
- Phone-local appearance, diagnostics, app updates, distributor choice, and global budgets remain phone-local; server controls/capabilities never become globally unioned.
- Same-origin different-mount endpoints and equal inner pane/workspace IDs remain distinct.
- Unknown URLs and imported links use explicit review and isolated pairing. Until the later pairing flow is integrated, use a safe explicit unavailable/handoff state rather than prematurely implementing a selected-server fallback.
- Multiple visible tasks have independent explicit owners/lanes or safe fencing; one task cannot retarget another.

Keep all existing TLS, HTTPS/mount validation, redirect refusal, response bounds, pairing redaction, Files containment, actor admission, and write protections. Do not add suppressions, weaken tests, or bypass checks to make a partially migrated feature appear functional.

## Startup migration and M1 behavior

Activate import only at MS-027 after all listed consumer prerequisites are complete. Map each dependent store through exact old-owner evidence. Preserve the legitimate URL, token, device label, incarnation, and permitted content/recovery/proxy/push state. Missing incarnation remains missing. Do not invent authority for unmatched, ownerless, or ambiguous legacy records.

Use durable migration/source-of-truth markers and read-back before legacy cleanup. Process death must not duplicate import, resurrect retired credentials, or leave consumers partly attached to incompatible stores. Test interruption before/after each meaningful commit and cleanup boundary.

Implement Add server with isolated candidate/bootstrap admission. Validate and normalize URL, reject duplicate normalized endpoints before pairing, separate friendly name from device label, and ignore stale/cancelled candidate results. Remote pairing success followed by local persistence failure must not trigger automatic pairing repetition or remote revoke.

Implement native server picker/management with saved order, friendly name, optional color, paused monitoring preference, and independent per-server inner scope. Metadata/selection changes do not replace credentials. Keep unfinished All servers functionality unavailable; implement no fake combined view or premature background polling.

Re-pair the same URL under the same local ID with a fresh credential incarnation. Local removal uses owner-specific durable retirement before success/cleanup. Preserve sibling and successor state, shared keys/resources, UNKNOWN receipts under their existing policy, and explicit storage failure recovery. Remove-and-add gets a new saved ID/incarnation.

Local removal and remote device revoke remain separate actions. Do not perform real pairing, revocation, or service writes to test these flows; controlled fixtures exercise them locally.

MS-031 closes every inventory row with explicit owner routing or a justified app-global disposition. Temporary legacy adapters cannot survive as ambient request/control/worker/receiver/restoration fallbacks after cutover.

## Validation, evidence, and persistence

Extend existing fixtures to exercise production Activities, ViewModels, runtime/resolver/store classes, and callback paths. A fake that repeats the desired logic is insufficient evidence for real wiring.

Required scenarios include:

- Equal IDs/names on A and B with unique response markers; no body, cache, ETag, draft, capability, or receipt leakage.
- Select B during A read, confirmation, send preparation, dispatched mutation, picker, recording, upload, proxy callback, or push tap.
- Remove/re-pair A during stopped/restored Activity work and pending cleanup; original callbacks cannot touch B or the new A.
- Independent task lanes, saved-copy expiry, exact original retirement ACK/retry, and retained UNKNOWN outcomes.
- Upgrade and interrupted startup migration across all mapped dependent stores; legacy missing-incarnation and unmatched records remain safe.
- Add/cancel/re-pair, duplicate URL, same host/different mounts, persistence failure after remote pairing, rename/reorder, offline selection, pause preference, owner-only removal, and process recreation.
- Push enrollment collisions/replay/clear/retirement, tap-to-exact-owner, and absent permission/distributor without breaking foreground reads.
- Native UI accessibility and destination context for new/changed management and confirmation surfaces.

Run targeted tests while implementing. Coordinate Gradle centrally rather than having agents run overlapping full suites. Validate the integrated final candidate with:

```bash
cd ${REPO_ROOT}
bun run check:android
```

```bash
cd android
./gradlew --no-daemon testDebugUnitTest lintDebug lintRelease assembleDebug assembleDebugAndroidTest assembleRelease
```

Update and run the consumer inventory checker:

```bash
python3 android/multi-server/check-consumer-inventory.py
```

Record the real candidate identity and final source/evidence relationship. Keep passing/failing historical runs, distinguish executed tests from reused task results, and distinguish compiled instrumented APKs from executed device tests. Unsigned APK assembly is not a signed release or device acceptance.

Append an identifiable Waves 4–5 section to the existing status record without deleting prior gate/evidence history:

- android/MULTI_SERVER_EXECUTION_STATUS.md

Record per-item state/model, actual changed behavior, tests, escalations, independent review/corrections, G4 and G5/M1 dispositions, remaining evidence, and next ready tasks. Coordinate edits to this shared record.

Store new evidence separately:

- android/validation/multi-server-waves-4-5/

Extend existing contracts, consumer/dependent-store ledgers, gate evidence, and review records under:

- android/multi-server/

Add required Android Unreleased entries for functional changes. Do not bump release versions, replace signing identity, or change bridge/PWA versioning.

Physical-device lifecycle/Keystore, separate machines, live identity gateways/distributors, and production signing have distinct evidence requirements. Record not assessed versus attempted/unavailable accurately. Lack of live evidence does not stop unaffected local implementation; it also cannot be counted as a passing device/live result. Use controlled process-recreation fixtures for local evidence without claiming they prove physical process-death behavior.

Carry existing access rules into delegated briefs. If a live read-only route becomes necessary, first use documented existing access and read the fleet reference before homelab probes. Do not probe/change real services merely because the product supports them.

Continue through code integration, fixes, appropriate tests, and independent re-review. Do not ask for renewed approval for ordinary authorized local work. Do not commit, push, publish, deploy, change infrastructure, pair/revoke a real service, uninstall/reset a real device, or erase operator app data.

## Final handoff

Report:

1. MS-020–MS-032 status and actual completion criteria individually.
2. G4 and G5/M1 dispositions with exact supporting evidence and explicit outstanding requirements.
3. Luna first attempts, Sol escalations, independent reviews, and corrections.
4. Consumer inventory closure, startup cutover/dependent-store mapping, and removal of ambient routing.
5. Tests/checks and their relationship to final source; distinguish local/JVM, instrumented compilation, and device/live acceptance.
6. Preserved G0–G3 invariants and concrete integration regressions corrected.
7. Remaining risks/evidence limitations without presenting a prepared checklist as a passing result.
8. Explicit statement that M1 saved connections do not yet provide simultaneous monitoring.
9. Next ready Wave 6 items from the dependency graph, without executing them.
10. Absolute paths to status, inventories, review records, and new evidence.

Do not mark an item, G4, G5/M1, or the overall feature complete when its required work remains. Issue an honest partial/evidence-limited disposition if necessary while completing every safe unaffected branch.
