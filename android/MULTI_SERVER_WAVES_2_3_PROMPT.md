# Execution prompt: multi-server Waves 2 and 3

Implement Waves 2 and 3 of the Collie Android multi-server implementation plan. Execute the code, tests, documentation, integration, corrections, and reviews. Do not stop at proposing another plan.

Repository:

- ${REPO_ROOT}

## Read first and preserve the completed foundations

Read:

- AGENTS.md
- CLAUDE.md
- android/MULTI_SERVER_DESIGN_SPEC.md
- android/MULTI_SERVER_IMPLEMENTATION_PLAN.md
- android/MULTI_SERVER_EXECUTION_STATUS.md
- .adr/0106-direct-android-servers-keep-owner-and-lane-identity.md
- android/multi-server/gate-evidence.md
- android/multi-server/review-record.md

Consult the foundation contracts, source, inventories, and fixture documentation under:

- android/multi-server/
- android/app/src/test/java/com/lateapex/collie/multiserver/

Waves 0–1 are complete according to the current execution status, with G0 and G1 satisfied. Begin from their implemented types, contracts, fixtures, and accepted ADR refinements. Check that this handoff matches the actual working tree, but do not repeat those waves or rerun their entire historical audit before making progress. Reopen a completed item only for a concrete regression or incompatibility exposed by current work.

The prior candidate is an uncommitted working tree over `0d49fe63c504e338a6cd86d023c482b63904f1c5`. Inspect the current branch and diff; do not assume that baseline is still HEAD. Preserve all existing work, including untracked production files, tests, plans, ADRs, and evidence. Do not reset, clean, or stash away the completed foundation as a shortcut.

The implementation plan defines item scope and completion criteria. The design spec defines behavior, with explicit accepted refinements recorded by ADR 0106 and the completed foundation contracts. Resolve actual discrepancies explicitly; do not silently revert reviewed fixes to match an older sketch.

## Scope and stopping point

Complete MS-011 through MS-019 and gates G2 and G3.

Wave 2:

- MS-011, D5: encrypted registry and crash-safe legacy import machinery.
- MS-012, D5: server-bound connection projections and atomic CAS.
- MS-013, D5: owner-wide admission and lane coordination.
- MS-014, D5: owner-partitioned proxy identity and publication leases.
- MS-015, D5: retention and recovery ownership primitives.
- MS-016, D4: owner-indexed native push enrollment storage.
- MS-017, D4: explicit destination resolution.
- MS-018, D4: immutable-owner transport policy and cancellation.

Wave 3:

- MS-019, D5: compose and reconcile per-server runtimes.

Implement concrete behavior and meaningful failure/race tests; interfaces, diagrams, or inventories alone do not complete these items.

Stop after G2 and G3 are satisfied and reviewed. Do not implement Wave 4 consumer migrations, Wave 5 startup migration/cutover, new multi-server management UI, or simultaneous monitoring. Read later items to preserve compatible interfaces and handoffs.

MS-011 delivers migration machinery and tests. It does not authorize activating the production startup import assigned to MS-027. MS-019 must integrate runtime composition with one-server compatibility while retaining that activation boundary. Resolve existing callers through safe compatibility wiring with captured owners; do not use a mutable global credential swap, invent durable legacy authority, or declare consumer migration complete.

## Model routing

I explicitly authorize native subagent delegation and these model overrides:

- First implementation attempt for every work item: `gpt-6-luna`, reasoning `high`.
- Escalation and critical review: `gpt-6.1-sol`, reasoning `high`.

Inspect actual delegation capabilities before spawning. Use explicit model selection. Where model overrides require fresh context, use `fork_turns="none"` and provide a self-contained brief.

Do not label an inherited-model agent Luna. Record requested models and whatever confirmation the tools actually provide; do not invent model attestation. If exact models or overrides are unavailable, disclose the limitation without silently substituting a different model.

You are the coordinator. Keep first implementation attempts Luna-first rather than doing all implementation yourself. Assign bounded work, integrate results, run coordinated checks, and ensure review corrections are applied.

## Escalation and review

Let Luna attempt each work item, including D5 items. Escalate to Sol when:

- A substantive problem remains after two focused fix attempts.
- Architecture, concurrency, credential custody, migration, or compatibility requires judgment beyond a bounded repair.
- The proposed fix could weaken CAS, retirement ordering, proxy binding, copied-content custody, or mutation-delivery guarantees.
- Satisfying an item requires changing a shared contract or an accepted ADR decision.
- Review finds a cross-feature defect that Luna cannot resolve confidently.

Escalate immediately for a known architectural problem; do not spend two attempts implementing an unsafe approach.

Provide the item, unmet criterion, absolute source paths/symbols, current diff, failing evidence, prior attempts, specific question, and affected dependent items. Sol may diagnose and implement corrections. Return bounded follow-up work to Luna when appropriate.

Require Sol review of the final D5 implementations: MS-011, MS-012, MS-013, MS-014, MS-015, and MS-019. Include the owner-indexed push and destination/transport boundaries in integrated review even though their item difficulty is D4.

Final critical review must be independent of the author of the reviewed change. If a Sol agent implements a correction, have another Sol reviewer inspect that correction. The coordinator must resolve findings and obtain re-review of affected portions; a review summary is not proof that a defect was fixed.

Require integrated Sol review at G2 and G3, particularly registry projections → shared admission → proxy leases → runtime lifecycle. Review actual current source/diffs and evidence, not only agent reports.

## Dependency scheduling

Completed foundation prerequisites remain satisfied unless a concrete regression is identified. The only initially ready Wave 2 implementation item is MS-011.

Respect the plan's direct dependencies:

| Item | Requires |
| --- | --- |
| MS-011 | MS-006, MS-004, MS-003 |
| MS-012 | MS-011 |
| MS-013 | MS-007, MS-008, MS-012 |
| MS-014 | MS-007, MS-012, MS-013 |
| MS-015 | MS-007, MS-004, MS-012, MS-013 |
| MS-016 | MS-007, MS-004, MS-012, MS-013 |
| MS-017 | MS-009, MS-012, MS-013 |
| MS-018 | MS-007, MS-013, MS-014 |
| MS-019 | MS-008, MS-012, MS-013, MS-014, MS-015, MS-016, MS-017, MS-018 |

Prioritize MS-011 → MS-012 → MS-013. After MS-013, proxy, retention/recovery, push storage, and destination resolution can proceed independently where file ownership permits. MS-018 follows proxy readiness. Integrate MS-019 only after all listed foundations are complete.

Run independent ready work concurrently within the actual session limit. Read-only preparation for later items may overlap, but dependent implementation must not assume unfinished contracts are complete.

Assign file ownership before parallel edits, especially for the registry, repository, proxy store, and composition root. Serialize overlapping mutations. Coordinate shared interfaces rather than letting agents independently redesign them. Agents must not overwrite, revert, or erase one another's work.

Each fresh-context brief must include scope, prerequisites, accepted ADR refinements, relevant current symbols, file ownership, access rules, tests, escalation policy, and completion criteria.

## Foundation details that must survive

- Registry, metadata, and credential witnesses are distinct. Metadata edits on A or B do not rotate another current actor's credential identity.
- Atomic compatibility projection CAS is mandatory. Do not replace it with check-then-save or reject legitimate CAS merely because another record changed.
- Clearing an active credential can preserve saved metadata while active connection/incarnation become absent. Do not mint an unpaired replacement actor to represent retirement.
- Preserve missing legacy incarnation as null/missing; do not invent one during migration.
- Live `LaneId` has process-local reference identity and no parser/serializer. Inert serialized copied-content provenance can support exact cleanup but cannot restore a lane or grant read/write authority.
- Missing old provenance is a compatibility state, not a wildcard matching new lanes.
- Shared proxy binding validity and lane-local publication leases are separate. Sibling navigation counters cannot be ordered as a global sequence.
- Lane-local scope/saved-copy/disposal events cannot erase sibling binding, transaction, content, or operation state. Owner-wide retirement reaches every affected original lane.
- Ordinary nonretiring network failure remains local to the relevant lane; actual access denial closes affected owner admission under the existing provenance rules.
- Disposal remains idempotent and closes observations/read jobs outside callback locks. It cannot erase original unknown receipts, commit a delayed pairing result, or claim a dispatched mutation was undone.
- Browser/presentation stop can retire presentation without destroying a legitimate one-shot encrypted proxy callback transaction.
- Navigation IDs remain inert lookup keys; resolution requires exact committed owner and fresh admission. No fallback to the currently selected server is permitted.
- Overview metadata joins require explicit known source scope and server ownership, not ambiguous nulls or matching pane/workspace IDs alone.

Keep read/write admission, Files containment, TLS verification, HTTPS/mount validation, pairing/body redaction, response bounds, redirect refusal, and one-shot mutation behavior intact. Do not weaken tests, add suppression/baselines, bypass a gate, or retry mutations to obtain a green run.

Before altering shared OkHttp pool/dispatcher behavior, retrieve authoritative evidence for the pinned release. If that route is unavailable, record the exact limitation and continue unaffected work without treating an unverified redirect as official documentation.

## Validation and progress records

Use the existing multi-endpoint fixtures and extend them to exercise actual production classes. A fake that copies intended production logic does not establish correctness of the real implementation.

For registry/migration, cover exact legacy preservation, missing incarnation, crash/commit boundaries, duplicate import prevention, corruption, and size limits. Test failure ordering, independent metadata/credential races, stale witness/ABA, remove/re-add, and no legacy resurrection.

For authority/runtime integration, cover equal lane counters, owner-wide closure before dispatch, late cleanup and exact ACKs, successor protection, and independent proxy bindings. Test A-only content/push retirement, equal inner pane IDs, scoped cancellation, runtime reconciliation, repeated disposal, and no observer/job leaks.

Run meaningful targeted checks while implementing, then the required final native checks:

```bash
cd ${REPO_ROOT}
bun run check:android
```

```bash
cd android
./gradlew --no-daemon testDebugUnitTest lintDebug lintRelease assembleDebug assembleDebugAndroidTest assembleRelease
```

Update and run the existing consumer inventory checker after source/component changes:

```bash
python3 android/multi-server/check-consumer-inventory.py
```

Coordinate Gradle execution centrally to avoid competing agents launching redundant full builds. Re-run affected checks after corrections and validate the final candidate. Distinguish passing executed tests, reused task results, test-APK compilation, device execution, and unsigned release output. Do not claim a fresh executed suite from cached results without disclosure.

Extend, rather than replace, the historical status record:

- android/MULTI_SERVER_EXECUTION_STATUS.md

Keep Wave 0–1 results and limits intact. Add an identifiable Waves 2–3 section with current candidate identity, per-item status/model, artifacts, tests, escalations, review findings/corrections, G2/G3 dispositions, and next ready tasks. Avoid rewriting all prior sections in parallel.

Store new evidence separately:

- android/validation/multi-server-waves-2-3/

Extend supporting inventories/contracts/review records under:

- android/multi-server/

Record test evidence against the actual final source/candidate, preserving failed runs where they explain a correction. Add required Android Unreleased changelog entries for functional changes without bumping release versions.

Physical devices, live gateways, separate machines, push distributors, and production signing are not prerequisites for local G2/G3. Distinguish not assessed from unavailable. Record specific external limitations and continue every unaffected branch. Use existing authorized access routes first if live read-only evidence is actually needed; carry the standing access rules into agent briefs. Do not probe or change homelab services merely because the product supports several machines.

Continue integration, corrections, tests, and independent re-review until G2 and G3 are satisfied. Do not ask for renewed approval for ordinary in-scope local work. Do not commit, push, publish, deploy, change infrastructure, pair a real service, or reset a real device.

## Final handoff

Report:

1. MS-011–MS-019 status individually, including unmet criteria if any.
2. G2 and G3 dispositions, with evidence.
3. Luna first attempts, Sol escalations, and independent review outcomes.
4. Actual checks/results and their relation to the final source.
5. Preserved G0/G1 invariants and any concrete regressions corrected.
6. Remaining risks or blocked evidence, separated from implemented local behavior.
7. Explicit confirmation that production startup migration, Wave 4 consumers, and multi-server UI/monitoring remain outside this batch.
8. Next ready work items from the dependency graph, without executing later waves.
9. Absolute paths to progress records, review records, and new evidence.

Do not mark incomplete work complete to produce a clean handoff. A partial implementation or prepared checklist does not satisfy G2/G3.
