# Execution prompt: multi-server Waves 0 and 1

Implement Waves 0 and 1 of the Collie Android multi-server implementation plan. Execute the work, including code, tests, documentation, integration, corrections, and review. Do not stop at proposing another plan.

Repository:

- ${REPO_ROOT}

Read first:

- AGENTS.md
- CLAUDE.md
- android/MULTI_SERVER_DESIGN_SPEC.md
- android/MULTI_SERVER_IMPLEMENTATION_PLAN.md

The implementation plan defines the work and completion criteria. The design spec defines the intended behavior. Check both against current code before making changes. Preserve existing uncommitted work, including these documents.

## Scope

Complete MS-001 through MS-010 and gates G0 and G1:

Wave 0:

- MS-001: inventory ambient connection and cleanup consumers.
- MS-002: record identity, lane, and retirement decisions.
- MS-003: build multi-endpoint and deterministic-race fixtures.
- MS-004: inventory dependent stores and acceptance environments.

Wave 1:

- MS-005: saved-server and owned-destination domain types.
- MS-006: registry transactions and committed-witness contracts.
- MS-007: lane identity and retirement-routing contracts.
- MS-008: repository and observer disposal.
- MS-009: navigation and restoration envelopes.
- MS-010: overview coverage, freshness, and status contracts.

Implement the actual contracts, lifecycle changes, fixtures, and tests required by these items. Documentation alone does not complete a code item.

Do not activate multi-server production behavior or implement Wave 2 storage/runtime work prematurely. Read later items to design compatible interfaces, but stop this execution after Waves 0–1 are completed and reviewed.

## Model routing

I explicitly authorize native subagent delegation and these model overrides:

- First implementation attempt for every work item: `gpt-6-luna`, reasoning `high`.
- Escalation and critical review: `gpt-6.1-sol`, reasoning `high`.

Inspect the session’s actual delegation capabilities before spawning agents. Use explicit model selection. Where the spawn interface requires a fresh context for model overrides, use `fork_turns="none"` and provide a self-contained brief.

Do not silently run inherited-model agents and label them Luna. Record the requested model and any available confirmation of the selected model. If these exact models or model overrides are unavailable, report the specific limitation rather than substituting another model without disclosure.

You are the coordinator. Keep implementation Luna-first rather than quietly doing all implementation yourself.

## Escalation policy

Let Luna attempt each item, including MS-007.

Escalate to Sol when:

- A substantive correctness problem remains after two focused fix attempts.
- Luna identifies an unresolved architecture, authority, concurrency, migration, or compatibility question.
- A proposed change could weaken credential custody, retirement ordering, CAS semantics, or mutation-delivery guarantees.
- The item cannot satisfy its completion criteria without changing a shared contract.
- Review identifies a cross-feature defect that Luna cannot resolve confidently.

Escalate immediately when the issue needs architectural judgment; do not waste two attempts on a known design problem.

An escalation brief must include:

- Work item and unmet criterion.
- Relevant absolute file paths and symbols.
- Current diff and test evidence.
- Attempts already made.
- The precise question or requested repair.
- Other items affected by the proposed resolution.

Sol may diagnose, implement the correction, and review it. Hand bounded follow-up work back to Luna when appropriate.

Require Sol review of:

- MS-007’s final implementation and race tests.
- Consistency between MS-002, MS-005, MS-006, MS-007, and MS-009.
- The integrated Wave 1 diff before accepting G1.

Fix findings and re-review changed portions. A reviewer summary alone is not evidence that a defect was corrected.

## Dependency scheduling

Respect these prerequisites:

- MS-001: none.
- MS-002, MS-003, MS-004: MS-001.
- MS-005: MS-002.
- MS-006: MS-005.
- MS-007: MS-005 and MS-003.
- MS-008: MS-001 and MS-003.
- MS-009: MS-005.
- MS-010: MS-005 and MS-003.

Prioritize high-fan-out foundations. Run independent ready work concurrently within the actual session limit. Do not launch dependent tasks against unfinished interfaces.

Assign explicit file ownership before concurrent edits. Shared contract changes need coordinator integration. Agents must not overwrite or revert one another’s work.

Each fresh-context brief must contain the task, prerequisites, relevant spec sections, file ownership, existing access rules, required evidence, and escalation policy.

## Correctness requirements

Preserve these distinctions:

- Server selection versus credential replacement.
- Local server ID versus URL, pairing label, Crew host, and session.
- Metadata revision versus credential incarnation.
- Owner-wide retirement versus lane-local navigation retirement.
- Durable recovery ownership versus process-local lane identity.

Specifically verify:

- Equal numeric generations in separate lanes cannot cause cross-lane retirement.
- Owner-wide retirement reaches every affected lane.
- Unrelated server metadata edits do not invalidate another server’s witness.
- Proxy logic cannot order unrelated lane navigation counters as one sequence.
- Disposal closes observers/jobs without cancelling unrelated owners.
- Restored navigation never falls back to the currently selected server.
- Widened pane lists do not imply widened workspace/tab metadata.
- Missing legacy incarnation does not become invented authority.

Retain existing security and write gates. Do not bypass failing checks, remove protections, or automatically retry mutations to make tests pass.

## Validation and persistence

Run meaningful targeted tests for each item. Run repository-required checks appropriate to the integrated changes, including the native checker and relevant Android unit/lint/build checks.

Distinguish:

- Passing source/JVM tests.
- Compiled instrumented tests.
- Executed device tests.
- Live-service acceptance.

Unavailable physical devices, gateways, distributors, or machines do not block these local foundation waves. Record the actual limitation and continue unaffected work.

Keep durable progress in:

- android/MULTI_SERVER_EXECUTION_STATUS.md

Record per item:

- Status and implementing model.
- Changed files and delivered behavior.
- Tests and results.
- Escalations and resolutions.
- Review findings and corrections.
- Remaining limitations.

Store inventories and supporting notes under:

- android/multi-server/

Use existing repository conventions where they prescribe another location. Add required Android changelog entries for functional changes without bumping release versions.

Continue through integration, fixes, and re-review until G0 and G1 are actually satisfied. Do not ask for repeated approval for ordinary in-scope local work. Do not commit, push, publish, deploy, change infrastructure, or reset a real device.

## Final handoff

Report:

1. MS-001–MS-010 status individually.
2. G0 and G1 disposition.
3. Which items Luna completed and which escalated to Sol.
4. Tests/checks executed and their results.
5. Remaining risks or blocked evidence.
6. Exact next ready Wave 2 items.
7. Absolute paths to the progress record and supporting artifacts.

Do not mark incomplete work complete to produce a clean handoff.
