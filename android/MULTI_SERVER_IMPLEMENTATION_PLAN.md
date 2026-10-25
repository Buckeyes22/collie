# Multi-server Android implementation plan

Use this plan to implement simultaneous monitoring and control of independent Collie servers from the native Android app, following the dependency order and acceptance gates below.

| Field | Value |
| --- | --- |
| Status | Planned; implementation has not started under this plan |
| Prepared | October 18, 2026 |
| Inspected code baseline | `0d49fe63c504e338a6cd86d023c482b63904f1c5` |
| Design authority | [android/MULTI_SERVER_DESIGN_SPEC.md](android/MULTI_SERVER_DESIGN_SPEC.md) |
| Scope | Independent Collie HTTPS URLs on separate machines; native Android changes |
| Delivery | M1, several safely saved connections; M2, simultaneous monitoring. Both are required for completion. |

The plan contains 53 work items in 10 integration waves. Each item has a difficulty rating, explicit prerequisites, implementation scope, and completion evidence. All items begin **Not started**. Nothing in this document establishes a completed code change, passing runtime test, working deployment, or live device acceptance.

## Contents

- [1. How to execute the plan](#1-how-to-execute-the-plan)
- [2. Difficulty and dependency notation](#2-difficulty-and-dependency-notation)
- [3. Wave overview and gates](#3-wave-overview-and-gates)
- [4. Wave 0: establish the change boundary](#4-wave-0-establish-the-change-boundary)
- [5. Wave 1: define shared identity and lifecycle contracts](#5-wave-1-define-shared-identity-and-lifecycle-contracts)
- [6. Wave 2: implement storage and authority foundations](#6-wave-2-implement-storage-and-authority-foundations)
- [7. Wave 3: compose owner-bound runtimes](#7-wave-3-compose-owner-bound-runtimes)
- [8. Wave 4: migrate every server-owned consumer](#8-wave-4-migrate-every-server-owned-consumer)
- [9. Wave 5: complete saved-server flows and M1](#9-wave-5-complete-saved-server-flows-and-m1)
- [10. Wave 6: implement simultaneous read acquisition and projection](#10-wave-6-implement-simultaneous-read-acquisition-and-projection)
- [11. Wave 7: integrate the combined experience](#11-wave-7-integrate-the-combined-experience)
- [12. Wave 8: complete cross-feature acceptance](#12-wave-8-complete-cross-feature-acceptance)
- [13. Wave 9: reconcile documentation and prepare delivery](#13-wave-9-reconcile-documentation-and-prepare-delivery)
- [14. Requirements and test traceability](#14-requirements-and-test-traceability)
- [15. Scheduling and integration rules](#15-scheduling-and-integration-rules)
- [16. Validation commands and evidence](#16-validation-commands-and-evidence)
- [17. Risks and response](#17-risks-and-response)
- [18. File and source map](#18-file-and-source-map)
- [19. Completion checklist](#19-completion-checklist)

## 1. How to execute the plan

Prioritize work that unblocks the most downstream items, while satisfying every prerequisite before integrating dependent behavior.

“Most dependencies earliest” has two meanings. A foundation with many **dependents** belongs early because many other tasks need it. An integration item with many **prerequisites** can finish only after those prerequisites; start its fixtures, interface review, and evidence preparation early, then integrate it at the first safe point.

The wave numbers are integration targets, not mandatory idle periods. An item may start before its target wave when its listed prerequisites are complete. For example, the pure overview coverage model can start after shared identity and fixtures exist; it need not wait for M1 UI acceptance. Gates restrict activation or milestone acceptance, not unrelated design, fixtures, or pure-model work.

### 1.1 Execution prerequisites

- Read the repository working agreement and design spec before implementation.
- Recheck the actual branch, working tree, dependency pins, and baseline tests. The spec is currently a local file; do not assume it has been committed or published.
- Preserve unrelated changes and maintain a reviewable sequence of changes.
- Use the existing native Views, ViewBinding, repository, coroutine, and StateFlow stack.
- Keep base URLs validated, credentials encrypted, redirects refused, and mutations owner-bound.
- Keep bridge/PWA changes outside the default implementation. Record a concrete contract gap if one is discovered.
- Prepare deterministic fake endpoints and storage faults early. Real accounts, machines, distributor delivery, production signing, or external publication are not prerequisites for local implementation progress.

This plan authorizes no infrastructure change or remote communication by itself. If later asked to implement it, normal in-scope local implementation and validation can proceed without treating every gate as a request for renewed user approval. Record external evidence limitations while continuing every independent item.

### 1.2 Highest-priority foundations

The dependency graph concentrates downstream work around these items:

| Priority | Foundation | Why it comes first |
| --- | --- | --- |
| 1 | MS-001 and MS-002: inventory and ADR | Establish what owns each state and which transitions may retire it |
| 2 | MS-005 and MS-006: identities and committed store contract | Used by persistence, navigation, migration, and every runtime |
| 3 | MS-007: lane isolation | Prevents overview polling from invalidating panes and proxy actors |
| 4 | MS-011 and MS-012: encrypted registry and projections | Provide real owner-bound credentials without swapping a global record |
| 5 | MS-013: owner-wide authority coordination | Makes denial, replacement, and cleanup safe across all lanes |
| 6 | MS-019: runtime composition | Enables the consumer migrations, pairing flows, and concurrent readers |

MS-003 establishes the fixture support needed to test those foundations. Proxy, retention/recovery, and push ownership are foundation integrations, so they precede visible multi-server activation rather than becoming late cleanup work.

## 2. Difficulty and dependency notation

Rate difficulty by reasoning, concurrency risk, and breadth of change rather than line count or elapsed time.

| Level | Name | Typical work | Expected review emphasis |
| --- | --- | --- | --- |
| D1 | Small | Bounded docs/resource change with established behavior | Accuracy and scope |
| D2 | Moderate | Local feature or UI change with clear interfaces | Behavior and regression coverage |
| D3 | Substantial | Several cooperating classes, migrations of consumers, or nontrivial pure models | Ownership and integration |
| D4 | Complex | Broad feature integration, persistence edge cases, asynchronous handoffs, or scheduler behavior | Failure paths, compatibility, and deterministic tests |
| D5 | Critical | Credential custody, cross-lane authority, irreversible local retirement, or ambiguous mutation delivery | Race analysis, durable ordering, and independent re-review of the final diff |

Difficulty is not a time estimate or staffing recommendation. D5 items should be split into reviewable changes while retaining one accountable completion condition. A review gate can be satisfied by a careful recorded review; it does not require spawning agents or contacting an external reviewer.

**Requires** lists direct prerequisites; all transitive prerequisites also apply. A source-area identifier such as S03 resolves to full paths in section 18. Spec references such as §10 and AT07 refer to the design spec, not new API versions.

Every item’s **Done** condition includes appropriate targeted verification. Wave 8 adds combined acceptance; it does not defer component tests until the end.

## 3. Wave overview and gates

Integrate the high-risk shared contracts before consumer/UI activation, then add concurrent monitoring and complete acceptance.

| Wave | Items | Main result | Exit gate |
| --- | --- | --- | --- |
| 0 | MS-001–MS-004 | Inventory, decisions, fixtures, evidence requirements | G0: scope and ownership inventory recorded |
| 1 | MS-005–MS-010 | Shared types, committed-store semantics, lane/navigation/disposal contracts | G1: contracts are consistent and testable |
| 2 | MS-011–MS-018 | Encrypted registry, projections, authority, proxy, retention, push, routing, transport | G2: owner isolation passes foundation tests |
| 3 | MS-019 | Runtime manager and native composition | G3: one-server behavior runs through owner-bound infrastructure |
| 4 | MS-020–MS-026 | All feature consumers and entry points routed explicitly | G4: consumer inventory has no unexplained ambient route |
| 5 | MS-027–MS-032 | Migration activation, pairing, management, safe cutover | G5 / M1: several saved connections work safely |
| 6 | MS-033–MS-039 | Overview lanes, demand, fairness, refresh, coverage, projection, budgets | G6: acquisition and models work independently of final UI |
| 7 | MS-040–MS-044 | All servers dashboard, contextual control, settings, notifications | G7 / M2 candidate: simultaneous behavior integrated |
| 8 | MS-045–MS-050 | Race, protocol, resource, device, and regression evidence | G8: acceptance complete or limitations explicitly recorded |
| 9 | MS-051–MS-053 | Accurate docs, release preparation, final reconciliation | G9: implementation completion report |

```mermaid
flowchart TD
    W0[Wave 0: inventory, ADR, fixtures] --> W1[Wave 1: contracts]
    W1 --> Store[Wave 2: registry and connection projections]
    W1 --> Isolation[Wave 2: authority and lane integration]
    Store --> Runtime[Wave 3: runtime composition]
    Isolation --> Runtime
    Runtime --> Consumers[Wave 4: feature consumers]
    Consumers --> M1[Wave 5: saved servers and M1 gate]
    Runtime --> Reads[Wave 6: overview acquisition]
    W1 --> Models[Wave 6: pure coverage and aggregation models]
    Reads --> UI[Wave 7: combined dashboard]
    Models --> UI
    M1 --> UI
    UI --> Accept[Wave 8: combined acceptance]
    Accept --> Finish[Wave 9: docs and completion evidence]
```

The diagram summarizes workstreams. The item-level Requires fields are authoritative for individual dependencies. In particular, registry projections precede authority integration, and proxy integration precedes authenticated shared transport composition.

## 4. Wave 0: establish the change boundary

Identify every current owner and build the evidence scaffolding before changing persistence or runtime behavior.

### MS-001 — Inventory ambient connection and cleanup consumers

**Difficulty:** D3. **Requires:** None. **Areas:** S01, S03–S14. **Spec:** §2, §14, §16.3.

**Work:** Create a checked inventory of production and test references to the container repository/store, connection flows, selected scope/subject, static handoffs, observers, receivers, workers, and cleanup listeners. Classify each as app-global, server-owned, lane-owned, immutable, or legacy-to-remove. Record a task owner for each row. Include every Activity and entry point, not only the dashboard.

The preparation search found 41 production source files referencing the ambient container repository or connection store. Treat that as a dated search result, not a fixed completion count. Broader searches will find additional consumers through indirect access.

**Done:** Each discovered route has a planned disposition and downstream item. Existing global clears and default-to-current lookups are identified; the inventory can detect newly added unexplained consumers.

### MS-002 — Record identity, lane, and retirement decisions

**Difficulty:** D4. **Requires:** MS-001. **Areas:** S01, S02, S03. **Spec:** §4, §6.3, §10.

**Work:** Add the next available ADR for direct multi-server Android connections. Define local server ID versus base URL versus pairing label, durable incarnation versus metadata revision, owner-wide versus lane-local retirement, and selection versus credential replacement. Record that Crew host/session remain inner wire dimensions. Resolve the lane-identity and shared proxy navigation-counter questions before dependent code lands.

**Done:** The ADR includes transition tables and durable-ordering expectations. The spec remains the behavior authority; any necessary amendment is explicit and justified. No existing historical ADR is rewritten to conceal a changed decision.

### MS-003 — Build multi-endpoint and deterministic-race fixture support

**Difficulty:** D4. **Requires:** MS-001. **Areas:** S13. **Spec:** §18.

**Work:** Extend existing HTTPS MockWebServer, cipher/store, latch/barrier, and coroutine test helpers. Provide distinct tokens, mounts, server markers, build/capability sets, and identical inner pane/session IDs. Add controllable delayed reads, dropped mutation replies, gateway versus pairing errors, persistence faults, migration crash points, and an injected clock/scheduler. Reuse existing fixtures where they already establish the contract.

**Done:** A fixture can prove which endpoint received a request and hold/release a response deterministically. No real credentials, live endpoints, main-thread sleeps, or destructive device reset are needed for local correctness tests.

### MS-004 — Inventory dependent stores and acceptance environments

**Difficulty:** D3. **Requires:** MS-001. **Areas:** S06–S14. **Spec:** §7.4, §18.5, §20.

**Work:** List dependent content/operation stores: retained content, drafts, queued send, launch/worktree, layout, machine alerts, and agent automation. Include proxy identity/outbox, push enrollment/sequences/tombstones, dashboard selection, fonts, and attachment spools. Define how each maps from the legacy owner to a saved server. Record local versus physical-device versus live-service evidence requirements, including existing push-documentation discrepancies.

**Done:** No dependent store is left implicitly assigned to the selected server. Acceptance environments have explicit availability/disposition fields; unavailable live evidence does not hold up unrelated local work.

**G0:** MS-001–MS-004 are recorded and consistent. High-risk implementation can now reference concrete consumers, stores, and fixtures.

## 5. Wave 1: define shared identity and lifecycle contracts

Establish the contracts used by the largest number of downstream tasks without activating multiple connections yet.

### MS-005 — Add saved-server and owned-destination domain types

**Difficulty:** D3. **Requires:** MS-002. **Areas:** S02. **Spec:** §4, §5.2.

**Work:** Define `ServerId`, local server metadata, dashboard selection, and owner-wrapped pane/workspace destinations. Separate friendly name from existing device/pairing label. Define canonical composite keys and normalized-base-URL duplicate rules. Preserve current `Scope`, `PaneAddress`, API query parameters, and server response models.

**Done:** Domain tests cover name/ID separation, same-host distinct mounts, duplicate normalized URLs, remove/re-add identity, and composite-key collision resistance. Types do not expose tokens through generated diagnostic methods.

### MS-006 — Define registry transactions and per-server committed witnesses

**Difficulty:** D4. **Requires:** MS-005. **Areas:** S03. **Spec:** §7.1–§7.2.

**Work:** Define registry capture, observation, metadata update, insert, conditional credential replacement/removal, and server-bound projection interfaces. Separate whole-registry, record-metadata, and credential revisions. Specify stable `Connection`/committed witness publication for unchanged owners and compare-and-set behavior under unrelated edits.

**Done:** Contract fixtures prove that renaming/reordering B cannot invalidate A’s actor, and an old A witness cannot clear a newly paired A. An implementation cannot satisfy removal through an unsafe check-then-save fallback.

### MS-007 — Add explicit lane identity and retirement routing contracts

**Difficulty:** D5. **Requires:** MS-005, MS-003. **Areas:** S04, S06. **Spec:** §6.3, §10; AT07, AT08, AT17, AT18.

**Work:** Introduce lane identity or equivalent isolation in live read contexts, actor validation, retirement events, publication leases, and acknowledgement routing. Keep durable owner identity intact. Separate owner-wide denial/replacement from lane-local subject/saved-copy transitions. Define how proxy leases avoid comparing unrelated lanes’ navigation counters.

**Done:** Two actors with identical owner and numeric generations but different lanes cannot retire or publish into one another. Owner-wide retirement affects both. Old-lane cleanup cannot acknowledge a new lane or incarnation. Add these tests before constructing concurrent repositories.

### MS-008 — Add repository and observer disposal

**Difficulty:** D3. **Requires:** MS-001, MS-003. **Areas:** S03, S04. **Spec:** §6.4.

**Work:** Give repository instances an explicit, idempotent close/dispose contract. Close committed-store observations and feature listeners, cancel owned read jobs, and release lane-local resources. Define post-disposal admission refusal. Keep callback/UI acknowledgement work outside mutation locks.

**Done:** Repeated create/dispose cycles do not accumulate observers or jobs. Disposing one repository cannot cancel another owner’s requests. A dispatched mutation is not reported as undone by disposal.

### MS-009 — Define navigation and restoration envelopes

**Difficulty:** D4. **Requires:** MS-005. **Areas:** S05, S11. **Spec:** §10.1, §10.5–§10.6.

**Work:** Define internal extras/handoffs with server ID and existing target fields, plus optional original incarnation where current recovery requires it. Define exact lookup/refusal behavior for missing, removed, replaced, or unknown destinations. Specify Back/return state and multiple-task ownership. Keep URLs, tokens, actors, and content out of new saved-state payloads.

**Done:** Contract tests refuse ambient-selected fallback and guessed/unknown IDs. Restoring an address cannot restore write authority. Every Activity family in the inventory has a conversion path.

### MS-010 — Define overview coverage, freshness, and status contracts

**Difficulty:** D4. **Requires:** MS-005, MS-003. **Areas:** S07, S08. **Spec:** §8–§9.

**Work:** Define per-server overview state, current/stale/saved/unknown status, host/session coverage, schedule policy inputs, and stable grouping keys. Explicitly model widened pane lists versus ambient workspace/tab metadata and bridge status. Define monotonic in-process age and wall-clock restored presentation. Keep capabilities and authority out of global unions.

**Done:** Fixtures distinguish unknown from zero, paused from offline, and current contributing sessions from a disconnected ambient session. These pure contracts can be used by model/UI work before the scheduler exists.

**G1:** Shared identity, store, navigation, lane, and overview contracts agree. Any unresolved contract issue has an assigned foundation item; no concurrent multi-server activation occurs through a temporary authority bypass.

## 6. Wave 2: implement storage and authority foundations

Implement durable credentials and cross-feature owner isolation before creating the production runtime manager.

### MS-011 — Implement encrypted registry and crash-safe legacy import

**Difficulty:** D5. **Requires:** MS-006, MS-004, MS-003. **Areas:** S03, S06, S12. **Spec:** §7; ST01–ST04, ST07, ST10, ST14.

**Work:** Implement bounded versioned encrypted registry persistence, format validation, atomic commits, migration marker, and legacy import. Preserve URL, token, pairing label, and legitimate incarnation. Preserve missing legacy incarnation as missing. Validate read-back before legacy cleanup. Implement corruption/recovery and downgrade behavior without automatic legacy credential resurrection.

**Done:** Fault injection covers every migration boundary and encryption/commit failure. Duplicate import is impossible after restart. Sensitive metadata remains encrypted and excluded from backup. This item implements import machinery; production startup cutover waits for MS-027.

### MS-012 — Implement server-bound connection projections and CAS

**Difficulty:** D5. **Requires:** MS-011. **Areas:** S03. **Spec:** §7.1, §10.2; ST05, ST06, ST08, ST09, ST11.

**Work:** Project one registry record through existing connection-store semantics. Keep unchanged owners’ object/witness identity stable across unrelated registry writes. Implement atomic per-record credential CAS, committed-value/replay behavior, coalesced notifications, duplicate URL prevention, and new incarnation allocation on credential replacement.

**Done:** Adapt the existing committed-publication/ABA tests to multiple records. Concurrent A retirement and B edits preserve B. A removed/re-added at the same URL cannot inherit the retired witness. Metadata-only edits do not masquerade as a credential replacement.

### MS-013 — Implement owner-wide admission and lane coordination

**Difficulty:** D5. **Requires:** MS-007, MS-008, MS-012. **Areas:** S04. **Spec:** §6.3, §10–§11; AT04–AT08, AT16, AT17.

**Work:** Add the shared owner-level fence used by all lanes for a saved credential. Coordinate authoritative pairing denial, access freeze, replacement, removal, and control-authority transitions. Preserve per-lane scope/subject generations and cleanup acknowledgement identity. Ensure closure is observable before another lane can dispatch.

**Done:** Deterministic races prove owner-wide closure across overview/interactive lanes and isolation between A and B. Late original callbacks cannot freeze a successor. No lock is held across network, view cleanup, or acknowledgement callbacks.

### MS-014 — Partition proxy identity and publication leases

**Difficulty:** D5. **Requires:** MS-007, MS-012, MS-013. **Areas:** S06, S09. **Spec:** §6.3, §11.2; AT10, AT18.

**Work:** Index proxy records, pending transactions, binding state, retirement outbox, and leases by exact saved-server credential owner. Separate shared binding validity from lane-local currentness. Remove ambient selection from credential lookup. Plan the migration of the legacy record using MS-004 ownership mapping.

**Done:** Interleaved requests from two lanes and two servers do not overwrite proxy credentials or reject a valid actor through unrelated navigation counters. Replacement and retirement affect only original bindings. Callback UI integration follows in MS-022.

### MS-015 — Adapt retention and recovery ownership primitives

**Difficulty:** D5. **Requires:** MS-007, MS-004, MS-012, MS-013. **Areas:** S06. **Spec:** §7.4–§7.5, §12; ST12, ST13, AT03, AT09, AT16.

**Work:** Add saved-server routing mappings to retained content, drafts, opaque operation recovery, and targeted retirement. Preserve existing origin/incarnation authority and expiry/wipe semantics. Reconcile process-global listeners and per-lane custody versions. Keep global storage budgets shared and prevent key deletion from invalidating another record.

**Done:** Existing owner-specific retirement tests still pass under two servers. Old/unmapped records cannot attach to current selection. A clear/remove on A neither erases B nor allows A’s late callback to republish sensitive content. Consumer-specific action paths follow in MS-020 and MS-021.

### MS-016 — Convert native push storage to an owner-indexed enrollment registry

**Difficulty:** D4. **Requires:** MS-007, MS-004, MS-012, MS-013. **Areas:** S10. **Spec:** §13; ST12, ST13.

**Work:** Support independent enrollment instances, bindings, signing keys, sequence ledgers, tombstones, and retirement outbox entries. Preserve existing legacy enrollment only through an unambiguous original-owner mapping. Keep distributor choice phone-local and registration state owner-specific.

**Done:** Two registrations with identical slot names remain independent. Restart preserves replay watermarks and retirement. Removing A leaves B’s enrollment intact. Existing source implementation is retained; old “push absent” prose is not used as a reason to delete it.

### MS-017 — Implement explicit destination resolution

**Difficulty:** D4. **Requires:** MS-009, MS-012, MS-013. **Areas:** S05, S11. **Spec:** §10.

**Work:** Implement registry lookup and owner/lane validation for owned destinations. Resolve before work starts; provide safe unavailable results for missing or retired IDs. Support structural return destinations and explicit lane allocation for simultaneous tasks. Keep the resolver independent of the mutable outer picker.

**Done:** Restored/late navigation cannot resolve a replacement by label or URL. Two same-ID inner panes resolve to different saved servers. The resolver returns a bound context or refusal, never a borrowed current connection.

### MS-018 — Bind transport policy and cancellation to immutable owners

**Difficulty:** D4. **Requires:** MS-007, MS-013, MS-014. **Areas:** S08, S09. **Spec:** §11.3–§11.4; AT09, AT11, AT12.

**Work:** Preserve actor-tagged requests, mount-aware URL construction, TLS, redirects, Origin, pairing redaction, timeouts, response bounds, and mutation retry refusal. Add owner/lane tagging for read cancellation and coalescing as needed. Decide shared versus derived clients from verified pinned-library behavior; use the local client policy as the baseline.

**Done:** A’s token, proxy identity, ETag, cancellation, and capability state cannot affect B. Removing A does not globally cancel/shut down shared HTTP resources. Record authoritative pinned OkHttp documentation/source before changing pool/dispatcher behavior; unresolved documentation access does not block unrelated store/model work.

**G2:** Storage, projection, lane, authority, proxy, retention, notification-storage, and request-boundary tests pass. No production runtime is activated through a global selected-credential swap.

## 7. Wave 3: compose owner-bound runtimes

Use the finished foundations to build the runtime manager and replace the composition root’s single effective connection.

### MS-019 — Compose and reconcile per-server runtimes

**Difficulty:** D5. **Requires:** MS-008, MS-012, MS-013, MS-014, MS-015, MS-016, MS-017, MS-018. **Areas:** S03–S10, S12. **Spec:** §6.

**Work:** Build runtime creation/reconciliation keyed by local server ID and committed credential incarnation. Assemble owner-bound store projection, API/proxy dependencies, repository factory, image loading, capability state, and independent overview/interactive/background-registration contexts. Keep phone-local services shared. Add explicit disposal for removed/replaced owners and owner-filtered retirement fan-out.

Land this as reviewable slices: factory/lifecycle, runtime reconciliation, then application composition. Keep one-server compatibility until consumer migration is complete. A temporary selected-runtime presentation adapter may support existing screens, but network/control entry points must capture an explicit owner.

**Done:** A one-server fixture works through the new composition without behavior loss. Adding B constructs B without retiring A; metadata changes do not reconstruct authority unnecessarily. Removing/re-pairing A disposes only A. Repeated reconciliation leaks no observers, Activities, or jobs.

**G3:** Per-server composition is available to all consumer migrations. Production migration/cutover remains pending MS-027–MS-031.

## 8. Wave 4: migrate every server-owned consumer

Route existing features explicitly before exposing multiple saved connections to users.

These workstreams can proceed independently after MS-019 where their listed prerequisites allow. Coordinate edits to shared container/navigation interfaces; do not mix unrelated feature migrations into one unreviewable change.

### MS-020 — Migrate dashboard, pane, workspace, and read-content screens

**Difficulty:** D4. **Requires:** MS-019, MS-017, MS-015. **Areas:** S05, S06, S07, S11. **Spec:** §5, §10, §12.

**Work:** Convert dashboard, pane, space, history, Files, Changes, previews, image/font reads, tab strips, and read handoffs to explicit server-owned contexts. Partition cache/ETag/draft identities. Preserve exact host/session navigation, Back behavior, retained-copy presentation, and lazy body loading.

**Done:** A and B with identical inner IDs cannot mix content. Restored screens for removed A refuse safely. Existing single-server content and retirement tests remain valid. Mark each migrated inventory row complete.

### MS-021 — Migrate control operations and durable recovery consumers

**Difficulty:** D5. **Requires:** MS-019, MS-015, MS-017, MS-018. **Areas:** S04–S06, S11. **Spec:** §10.3–§10.4, §12.3.

**Work:** Cover reply/keys/send modes, queued-send barriers, layout/organization/transfer plans, plugin and host operations, machine-rule attempts, worktree operations, durable programs, and named-agent actions/waits. Bind confirmations, request IDs, plans, witnesses, result publication, reconciliation, and abandon-tracking to the original server/incarnation/lane.

**Done:** Switch/re-pair/removal races cannot retarget or replay a mutation. Lost replies preserve original opaque unknown state and existing explicit recovery rules. An operation’s result cannot create fresh authority or affect another server’s recovery barrier.

### MS-022 — Migrate proxy sign-in and callback handoffs

**Difficulty:** D5. **Requires:** MS-019, MS-014, MS-017. **Areas:** S09, S11. **Spec:** §11.2, §13.5.

**Work:** Route sign-in UI, transaction creation, callbacks, binding lifecycle, and retirement acknowledgement through exact saved-server owner metadata. Preserve existing supported external identity behavior and callback consumption. Discard stale responses without acquiring successor credentials.

**Done:** A sign-in started before selecting B can affect only still-valid A. A replaced or removed transaction cannot revive authority. Same-origin different-mount servers cannot borrow pairing/proxy credentials through current selection.

### MS-023 — Migrate native push delivery, startup, and taps

**Difficulty:** D5. **Requires:** MS-019, MS-016, MS-017, MS-018. **Areas:** S10, S12. **Spec:** §13.

**Work:** Route distributor callbacks, registration requests, startup resume, verification, display, tap destinations, and local disable/retirement by enrollment owner. Make notification/PendingIntent identity distinct per owner/enrollment/slot. Return an owned destination from tap validation, rather than a bare pane target later attached to current selection.

**Done:** Two enrollment streams with the same slots do not collide. Tapping A while B is selected navigates to A without mutation. Retired enrollment callbacks are inert. Distributor unavailability does not break foreground reads. Live delivery acceptance is separate from fixture success.

### MS-024 — Migrate settings, server administration, and compatibility state

**Difficulty:** D4. **Requires:** MS-019, MS-017, MS-018. **Areas:** S11, S12. **Spec:** §14.

**Work:** Route server updates, Crew/deputy controls, devices/revoke, notifications/snooze, machine resources/rules, plugins/integrations, agent catalog, and server config to explicit owners. Keep app updates, diagnostics consent, built-in appearance, and retention policy phone-local. Preserve operator-font provenance and per-owner capability/build caches.

**Done:** A-only settings never alter B; app-update workers remain independent of server selection. A capability cannot enable a B control. All servers settings either select a destination explicitly or present an owner list.

### MS-025 — Migrate New, launch plans, media, and asynchronous pickers

**Difficulty:** D5. **Requires:** MS-019, MS-015, MS-017, MS-018. **Areas:** S05, S06, S11. **Spec:** §5.7, §10.4.

**Work:** Bind New forms, launchers, folders, existing shells, worktrees, recipe/one-off plans, image/document selection, audio recording, dictation, upload, and result application to captured destination ownership. Expire incompatible inputs and plans when destination changes. Preserve temporary-file cleanup and no-retry semantics.

**Done:** A delayed picker/upload/STT result cannot fill B’s composer or launch plan. No request ID, folder, shell, or launcher selection crosses destinations. Not-yet-dispatched stale actions refuse; delivered actions retain correct unknown-outcome state.

### MS-026 — Migrate imports, external entry points, workers, and multiwindow

**Difficulty:** D4. **Requires:** MS-019, MS-017, MS-022. **Areas:** S09–S12. **Spec:** §10.6, §13.5.

**Work:** Finish QR/link import review, exported link handlers, task restoration, background receiver/worker routing, and simultaneous visible-task ownership. Unknown URLs go through explicit review and isolated Add server, not credential installation. Preserve exported/nonexported component boundaries. Audit global handoff singletons and listener registries.

**Done:** No entry point falls back to the current server when ownership is absent. Two visible screens cannot silently retarget one another’s subject. Stopped/restored Activities cannot regain retired authority. Every inventory row has implementation or a justified app-global disposition.

**G4:** Consumer migration is complete. Remaining temporary ambient adapters are presentation-only, documented, and removed before MS-031 accepts production cutover.

## 9. Wave 5: complete saved-server flows and M1

Activate migration and user-visible multiple saved connections only after dependent custody consumers are ready.

### MS-027 — Activate startup migration and dependent-store reconciliation

**Difficulty:** D5. **Requires:** MS-011, MS-019, MS-020, MS-021, MS-022, MS-023, MS-024, MS-025, MS-026. **Areas:** S03, S06, S09–S12. **Spec:** §7.

**Work:** Connect the import machinery to app startup and reconcile every MS-004 dependent store. Preserve the original connection’s permitted draft/cache/recovery/proxy/push state only when its owner matches. Commit migration source-of-truth markers before retiring legacy data. Start runtimes from committed new state.

**Done:** Upgrade fixtures preserve the legitimate owner without forced pairing solely for registry format. Crash points cannot duplicate entries or resurrect old credentials. Missing-incarnation and unmatched records remain unavailable/inert under existing policy.

### MS-028 — Implement isolated Add server and re-pair service flows

**Difficulty:** D4. **Requires:** MS-027, MS-025, MS-022. **Areas:** S03, S07, S09, S11. **Spec:** §5.3, §11.

**Work:** Add candidate/bootstrap ownership independent of saved entries. Validate URL, duplicate detection, friendly name, pairing label, code, cancellation, and stale-result admission. Persist a successful pair atomically before activating a saved runtime. Handle remote pairing success/local save failure without automatic revoke/re-pair.

**Done:** Pairing B cannot replace A. Changing candidate URL or cancelling prevents a late response from being applied. Re-pair at the same base URL retires only that record’s old incarnation. Pairing bodies remain absent from diagnostics.

### MS-029 — Implement server picker and Manage servers

**Difficulty:** D3. **Requires:** MS-027, MS-020, MS-024. **Areas:** S07, S11. **Spec:** §5.1–§5.2, §5.8.

**Work:** Build native server list/picker and management UI for name, optional color, order, monitoring preference, details, and explicit server selection. Persist outer selection separately from credentials and per-server inner scope. Implement empty/migrated/restored/offline/removed selection rules. Initially keep unfinished All servers behavior unavailable until its real projection lands.

**Done:** Switching never writes a replacement credential. Rename/reorder preserves actors and pairing. Selection stays on an offline server. Duplicate names remain distinguishable. Single-server users retain their migrated dashboard.

### MS-030 — Implement removal, targeted cleanup, and management recovery

**Difficulty:** D5. **Requires:** MS-028, MS-029, MS-021, MS-023. **Areas:** S03, S06, S10, S11. **Spec:** §5.8, §7.5, §12.4.

**Work:** Connect removal and re-pair confirmations to owner-specific tombstones, admission closure, runtime disposal, sensitive-content cleanup, notification retirement, and unresolved-operation explanation. Separate local removal from remote device revoke. Expose storage/cleanup failure and deliberate retry without reporting false success.

**Done:** Removal interrupted by process death stays retired on restart. B remains functional throughout A cleanup. Shared keys/resources remain available to B. Re-adding A’s URL creates a new ID/incarnation and cannot recover retired action authority.

### MS-031 — Remove ambient compatibility paths and close the consumer audit

**Difficulty:** D4. **Requires:** MS-028, MS-029, MS-030. **Areas:** S03–S14. **Spec:** §6.2, §16.3.

**Work:** Remove temporary mutable-current repository/store paths from request, control, worker, receiver, callback, and restoration flows. Re-run MS-001 searches and inspect indirect aliases. Retain only justified app-global state or explicitly captured immutable owners. Add a lightweight boundary check if it can detect real forbidden use without policing harmless identifiers.

**Done:** The inventory has no unexplained row. A production path cannot route through ambient selection after asynchronous work starts. The app still passes single-server regression checks through the new architecture.

### MS-032 — Accept M1 saved-server behavior

**Difficulty:** D4. **Requires:** MS-031, MS-003. **Areas:** S13, S14. **Spec:** FR01–FR06, FR11–FR14; §17.2.

**Work:** Run upgrade, add/switch/re-pair/remove, process-death, same-ID content, proxy callback, notification-tap, and unknown-outcome scenarios with multiple controlled endpoints. Confirm sensitive dependent-store migration. Record unresolved live-service evidence separately.

**Done:** Several paired servers persist and can be selected safely; removal/re-pair is owner-specific. M1 is accepted as a milestone, without claiming simultaneous monitoring. A build with incomplete concurrent overview must not be described as the complete requested feature.

**G5 / M1 gate:** Multiple saved connections are safe and usable. Work on ready Wave 6 models/readers may already be underway, but combined production behavior still requires M2 integration.

## 10. Wave 6: implement simultaneous read acquisition and projection

Build concurrent reads and pure projection independently so scheduler and UI work can proceed without waiting on one another.

### MS-033 — Extract per-server overview polling controllers

**Difficulty:** D4. **Requires:** MS-019, MS-007, MS-018, MS-003. **Areas:** S04, S07, S08. **Spec:** §6.3, §8.1, §8.5.

**Work:** Move reusable dashboard acquisition out of the single `MainViewModel` loop into owner/lane-bound controllers. Preserve read admission, config gating, adaptive interval, in-flight protection, backoff, snapshot acceptance, saved-copy provenance, and capability scope. Overview APIs expose no mutations and perform no eager pane/history/file hydration.

**Done:** A overview refresh cannot change A’s interactive subject or invalidate its confirmation. Slow/failing A does not cancel B. Late old-incarnation results cannot publish into successor overview state.

### MS-034 — Implement foreground demand and lifecycle coordination

**Difficulty:** D4. **Requires:** MS-033, MS-019. **Areas:** S07, S12. **Spec:** §6.4, §8.3.

**Work:** Aggregate demand from All servers, one-server dashboards, pane/detail screens, multiple Activities/tasks, and paused-server manual views. Apply normal versus reduced cadence; stop overview work with no foreground demand. Preserve legitimate existing push/update worker paths. Deduplicate subscriptions and lifecycle restarts.

**Done:** Rotation and repeated start/stop do not duplicate loops. A visible pane on A can coexist with reduced overview monitoring on B. Backgrounding stops foreground snapshot polling; a saved runtime alone creates no polling demand.

### MS-035 — Implement fair scheduling, limits, and read coalescing

**Difficulty:** D4. **Requires:** MS-034, MS-018. **Areas:** S07, S08. **Spec:** §8.2–§8.4.

**Work:** Add bounded global overview concurrency, one in-flight read per exact owner/lane/scope, fair due-server scheduling, bounded jitter/stagger, and priority/allowance for user-requested reads. Coalesce duplicates using full ownership keys. Keep mutation dispatch outside any read-retry mechanism.

**Done:** A hanging endpoint cannot starve healthy due endpoints or an active pane. Pausing/removing A removes only A demand. Requests stay within configured limits under cold start, reconnect, and repeated refresh.

### MS-036 — Implement global refresh with partial progress

**Difficulty:** D3. **Requires:** MS-035, MS-033. **Areas:** S04, S07, S08. **Spec:** §8.4.

**Work:** Fan out manual refresh through existing owner-scoped refresh/read behavior and supported legacy fallback. Publish each result when accepted. Track per-server completion and global progress without waiting to render every successful result. Coalesce manual and automatic read demand.

**Done:** Fast B updates while A remains pending. Cancel stops outstanding local reads without discarding accepted results or claiming remote mutation cancellation. Removed/re-paired owners cannot complete new-selection progress incorrectly.

### MS-037 — Implement coverage and freshness projection

**Difficulty:** D4. **Requires:** MS-010, MS-003. **Areas:** S07, S08. **Spec:** §9.1–§9.2, §9.4.

**Work:** Implement pure coverage/freshness logic for widened pane lists, ambient workspace/tab metadata and bridge status, and per-session reachability. Cover optional Crew summaries, older-server omissions, never-loaded/paused/saved/expired state, and local age policy. Avoid inventing global all-session/all-host completeness.

**Done:** A primary session failure does not erase a positively reachable secondary session; stale contributors do not become current because a response timestamp is new. Workspace/tab metadata cannot join a different session solely by ID. This item is ready early after Wave 1 and should be pulled forward when capacity is available.

### MS-038 — Implement stable grouped dashboard and count models

**Difficulty:** D3. **Requires:** MS-037, MS-005. **Areas:** S07. **Spec:** §5.4, §9.3–§9.5.

**Work:** Build pure server → host/session/workspace → pane projection with full owned keys. Reuse existing triage semantics, preserve saved order, and label stale/limited observations. Count each observation once; keep never-loaded unknown. Represent overlapping direct/Crew routes as separate saved-connection views without identity guessing.

**Done:** Equal names/IDs across machines or sessions remain separate. Status/count changes do not reorder groups. Current totals, monitored denominator, paused entries, and coverage wording agree. This item can follow MS-037 before runtime/UI M1 completion.

### MS-039 — Enforce global memory, storage, and decode budgets

**Difficulty:** D4. **Requires:** MS-033, MS-015, MS-035. **Areas:** S06–S08. **Spec:** §7.1, §8.2, §12.1.

**Work:** Enforce proposed saved-server, registry-size, overview concurrency, and pane-cache limits. Coordinate global pane/image/font/transcript memory and retained-storage budgets above per-runtime allowances. Keep lazy loading and bounded body parsing. Define eviction and over-limit errors without authority retirement.

**Done:** Saving 20 records cannot allocate 20 independent full cache/retention allowances. Malformed registry/body fixtures fail within intended bounds. Record actual measurements later in MS-047 before finalizing proposed tuning values.

**G6:** Controllers, lifecycle demand, scheduler, refresh, pure models, and budgets pass their tests. The final UI can consume stable state instead of implementing its own network loops.

## 11. Wave 7: integrate the combined experience

Connect independent state to native UI and preserve visible action destinations throughout concurrent monitoring.

### MS-040 — Integrate All servers dashboard and outer selection

**Difficulty:** D4. **Requires:** MS-032, MS-034, MS-035, MS-036, MS-038. **Areas:** S07, S11. **Spec:** §5.1–§5.5, §9.

**Work:** Connect the server picker, All servers groups, per-server status/counts, progress, collapse state, stable RecyclerView keys, and saved scroll/selection behavior. Enable the specified second-server default to All servers. Keep inner Crew/session pickers within a selected saved server. Render offline and partial coverage locally.

**Done:** Healthy groups update independently, failed groups retain only permitted stale state, and no error obscures unrelated healthy content. Returning from a pane restores selection/position. UI observation creates no duplicate polling loops.

### MS-041 — Integrate visible destination context and New selection

**Difficulty:** D3. **Requires:** MS-040, MS-020, MS-021, MS-025. **Areas:** S05, S07, S11. **Spec:** §5.6–§5.7, §10.

**Work:** Add consistent server/host/session context to pane/workspace headers, relevant accessible names, action sheets, and destructive confirmations. From All servers, require a destination before loading server-owned New options. From one-server mode, show the default explicitly. Switching destinations expires incompatible plans and forms.

**Done:** A user can determine the destination before ordinary Send without a new mandatory send confirmation. Structural confirmations name the target. New cannot silently pick the last server or reuse another server’s folder/launcher/request ID.

### MS-042 — Integrate settings and per-server operational status

**Difficulty:** D3. **Requires:** MS-040, MS-024, MS-030. **Areas:** S07, S11. **Spec:** §5.8, §14–§15.

**Work:** Present Manage servers, paused/resumed monitoring, server-specific retry/sign-in/re-pair, local versus all-content clearing, update/build/capability details, and explicit server choice for controls entered from All servers. Keep phone-local settings separate. Explain local removal versus device revoke and unknown-outcome tracking.

**Done:** All operational actions have an owner or an explicit app-global scope. Pausing polling does not silently disable native push. Unavailable/limited/legacy capability states remain distinct.

### MS-043 — Integrate multi-server notification controls and concurrent enrollment

**Difficulty:** D4. **Requires:** MS-040, MS-023, MS-024. **Areas:** S10, S11. **Spec:** §13–§14.

**Work:** Expose enable/disable/status for the selected saved-server owner and resume eligible independent registrations. Show server provenance and enrollment-specific errors. Preserve independent sequence/retirement state and notification permission behavior. Define explicit limitation text if an integration lacks required live support.

**Done:** Enrolling B cannot silently replace A. Selection changes no registration. Fixture-based receive/tap behavior passes for both simultaneously. Any unavailable live-delivery acceptance remains recorded and cannot be described as completed notification support.

### MS-044 — Complete accessibility and mixed-state presentation

**Difficulty:** D3. **Requires:** MS-040, MS-041, MS-042, MS-043. **Areas:** S07, S11. **Spec:** §5.9, §15.

**Work:** Review English resources, duplicate/long names, font scaling, dark/light contrast, color-independent identity, touch targets, TalkBack order/status announcements, tablet layout, multiwindow, and all-offline/partially-current/paused states. Reuse current native primitives and resource conventions.

**Done:** UI tests cover meaningful state transitions and destination labels. Polling does not announce every tick or move accessibility focus. No color-only distinction or unstable group ordering is required to understand the dashboard.

**G7 / M2 candidate gate:** M1 plus simultaneous foreground monitoring is integrated. Component tests pass; the next wave establishes combined runtime, resource, and physical acceptance.

## 12. Wave 8: complete cross-feature acceptance

Exercise the integrated implementation under races, compatibility differences, and real lifecycle conditions; retain per-feature evidence limits.

### MS-045 — Run integrated ownership, migration, and mutation race acceptance

**Difficulty:** D5. **Requires:** MS-044, MS-039, MS-027, MS-003. **Areas:** S13. **Spec:** ST01–ST14, AT01–AT18.

**Work:** Extend foundation tests into integrated runtime/UI paths. Exercise old/new incarnation callbacks, selected-server changes, scope transitions, loss of replies after dispatch, paused/removed servers, shared-lane numeric collisions, proxy handoffs, recovery, targeted clear, and startup migration. Re-run all existing owned-publication/retirement suites affected by changes.

**Done:** Every ST/AT case has a passing test or a documented reason its evidence requires the device/live environment. No known failed ownership requirement is waived as a cosmetic issue. Fix failures in their owning items and rerun affected tests.

### MS-046 — Run protocol, capability, session, and Crew coverage acceptance

**Difficulty:** D4. **Requires:** MS-044, MS-037, MS-003. **Areas:** S08, S13. **Spec:** FR13–FR14; §9, §14, §18.3.

**Work:** Combine old/new server responses, absent capabilities, authoritative/ambiguous errors, redirects, and distinct mounts. Include disconnected primary and reachable named sessions, ambient metadata collisions, optional Crew shapes, and direct/Crew duplicate routes. Verify request routing and displayed coverage against current API semantics.

**Done:** UI cannot borrow capabilities, workspace metadata, health, or control authority from another route. Limited coverage is visible. If actual Crew runtime evidence is unavailable, preserve fixture coverage and record the specific live gap rather than dropping the branch.

### MS-047 — Profile scheduling, resource bounds, and cold-start behavior

**Difficulty:** D4. **Requires:** MS-044, MS-039, MS-035. **Areas:** S07, S08, S13. **Spec:** §8.2, §18.3.

**Work:** Measure representative one-, three-, and maximum-record scenarios, including four fast endpoints plus one hanging endpoint. Record request concurrency/cadence, active-pane latency, observer/job counts, memory/cache growth, retained-storage usage, decode bounds, reconnect bursts, and background network inactivity. Use controlled metadata counts separately from expensive pane bodies.

**Done:** Proposed limits have measured justification or a documented adjusted value. No automatic read saturation starves user navigation; no background snapshot loop remains. Repeated add/remove/rotation/reconnect stays bounded.

### MS-048 — Run notification and external-entry acceptance

**Difficulty:** D4. **Requires:** MS-044, MS-023, MS-026. **Areas:** S09–S13. **Spec:** §18.4.

**Work:** Exercise concurrent enrollment instances, identical slots, replay/expiry/clear, retirement, startup, and wrong/unknown registration. Test A tap while B is selected, callbacks after replacement, link review, unknown URL add flow, and missing permission/distributor. Where configured, test signed live delivery through the supported distributor and gateway routes.

**Done:** Every path either navigates to its exact surviving owner or refuses safely. No notification/import triggers a terminal action. Report decoder/JVM, controlled integration, and actual live-delivery evidence separately; unavailable delivery remains an explicit limitation.

### MS-049 — Perform physical-device multi-machine acceptance

**Difficulty:** D4. **Requires:** MS-045, MS-046, MS-047, MS-048. **Areas:** S13, S14. **Spec:** §18.5.

**Work:** Test separately paired controlled Collie URLs on separate machines with a physical Android device. Cover upgrade preserving app data, three-server persistence, partial outages, pane return state, New destination, and picker/recording/confirmation switches. Include process death, background/foreground, rotation, multiwindow, owner-specific removal/re-pair, real Keystore, TalkBack, fonts, and tablet where available.

**Done:** Record exact app/server builds, capabilities, device identity, times, observations, and failed/unavailable cases. Avoid reinstall/reset procedures that erase the state under test. If environments are unavailable, prepare the full runnable checklist and continue remaining local work; full physical acceptance remains outstanding.

### MS-050 — Complete regression and build validation

**Difficulty:** D3. **Requires:** MS-045, MS-046, MS-047, MS-048, MS-044. **Areas:** S13, S14. **Spec:** §18.6.

**Work:** Run required native checker, unit tests, lint, debug/instrumented test compilation, and release build checks appropriate to the final diff. Include release lint from the Android release guide. Validate backup/privacy boundaries, default empty origin, immutable receiver routing, and no token-bearing saved state/log output. Run affected bridge/web checks only if those surfaces changed.

**Done:** Required local checks pass on the actual candidate. Distinguish built test APKs from executed device tests and unsigned release output from a signed distributable. Repeat checks after substantive fixes, not after unrelated unchanged evidence.

**G8:** All locally verifiable acceptance passes. Full product acceptance requires MS-049 evidence and a disposition for every live integration. A prepared checklist or blocked live case is not a passing runtime result.

## 13. Wave 9: reconcile documentation and prepare delivery

Leave a reviewable implementation, accurate documentation, and an evidence-based completion report without publishing an unrequested release.

### MS-051 — Update documentation, ADR, and operator troubleshooting

**Difficulty:** D2. **Requires:** MS-044, MS-046, MS-048. **Areas:** S01, S14. **Spec:** §17.4, §19–§20.

**Work:** Update Android setup, multi-server management, scope terminology, migration/downgrade notes, pause versus notifications, partial freshness, unknown outcomes, duplicate direct/Crew routes, and feature limitations. Reconcile stale native-push descriptions with final actual behavior. Update the ADR/spec if implementation required an explicit design refinement.

**Done:** Docs describe what shipped in code and what remains unverified. They do not call M1 complete multi-server monitoring or imply all-session workspace inventory from widened panes. Functional Android work has appropriate Unreleased changelog entries without premature version bumps.

### MS-052 — Prepare Android delivery metadata and rollback guidance

**Difficulty:** D2. **Requires:** MS-050, MS-051. **Areas:** S14. **Spec:** §7.6, §17.4.

**Work:** Prepare the candidate review description, migration/rollback warning, verification instructions, and list of required signing/release evidence. Confirm Android-only versioning scope and unchanged application/signing identity requirements. Identify any unavailable production signing evidence without exposing secrets or changing trust anchors.

**Done:** A later authorized release can follow the existing release guide with concrete evidence and known limitations. This item does not bump release versions, create tags, publish artifacts, deploy servers, or contact users on its own.

### MS-053 — Reconcile the plan and report final implementation status

**Difficulty:** D2. **Requires:** MS-049, MS-050, MS-051, MS-052. **Areas:** S14. **Spec:** §18.7.

**Work:** Reconcile each task, FR requirement, ST/AT case, consumer inventory row, gate, resource measurement, and physical/live evidence entry. Record corrections and re-review D5 changes after final integration. Produce a final report naming implemented behavior, passing checks, measured limits, remaining evidence, and deferred features.

**Done:** M1 and M2 are complete only when their actual criteria are satisfied. Any unavailable physical/live acceptance has an explicit blocked/outstanding disposition and is not counted as achieved. A status report may still be issued when evidence is unavailable; it must not mark this item or the overall feature complete prematurely.

**G9:** Required implementation and acceptance are complete with no unexplained inventory item, failing requirement, or concealed evidence gap. External release/publication remains a separate action unless explicitly requested.

## 14. Requirements and test traceability

Use this mapping to prevent early foundation work or late UI changes from dropping a requirement.

| Spec requirement | Principal implementation items | Acceptance items |
| --- | --- | --- |
| FR01: add independent pairings | MS-011–MS-014, MS-019, MS-028 | MS-032, MS-045, MS-049 |
| FR02: persistence/process restoration | MS-011, MS-012, MS-017, MS-027 | MS-032, MS-045, MS-049 |
| FR03: switching without retirement | MS-007, MS-013, MS-017, MS-019, MS-029 | MS-032, MS-045 |
| FR04: management/removal | MS-012, MS-015, MS-029, MS-030 | MS-032, MS-045, MS-049 |
| FR05: owned screen navigation | MS-009, MS-017, MS-020–MS-026, MS-031 | MS-045, MS-048, MS-049 |
| FR06: legacy migration | MS-004, MS-011, MS-015, MS-016, MS-027 | MS-032, MS-045, MS-049 |
| FR07: simultaneous monitoring | MS-033–MS-036, MS-040 | MS-045, MS-047, MS-049 |
| FR08: aggregation/freshness | MS-010, MS-037, MS-038, MS-040 | MS-046, MS-047, MS-049 |
| FR09: isolated failures | MS-013, MS-018, MS-019, MS-033, MS-035 | MS-045, MS-046, MS-047 |
| FR10: bounded resources | MS-008, MS-011, MS-035, MS-039 | MS-047, MS-050 |
| FR11: proxy/push ownership | MS-014, MS-016, MS-022, MS-023, MS-043 | MS-045, MS-048, MS-049 |
| FR12: exact action destination | MS-007, MS-013, MS-017, MS-021, MS-025, MS-041 | MS-045, MS-048, MS-049 |
| FR13: mixed releases | MS-018, MS-024, MS-037, MS-042 | MS-046 |
| FR14: Crew/session dimensions | MS-005, MS-010, MS-020, MS-037, MS-038 | MS-046, MS-049 |

### 14.1 Storage acceptance ownership

| Spec tests | First implementation evidence | Integrated evidence |
| --- | --- | --- |
| ST01–ST04 | MS-011 | MS-027, MS-045 |
| ST05–ST06 | MS-012 | MS-030, MS-045 |
| ST07 | MS-011–MS-012 | MS-028, MS-030, MS-045 |
| ST08–ST09 | MS-005, MS-012 | MS-028, MS-045 |
| ST10 | MS-011, MS-039 | MS-045, MS-047 |
| ST11 | MS-012, MS-013 | MS-030, MS-045 |
| ST12–ST13 | MS-015–MS-016 | MS-027, MS-030, MS-045 |
| ST14 | MS-011 | MS-027, MS-045, MS-051 |

### 14.2 Authority acceptance ownership

| Spec tests | First implementation evidence | Integrated evidence |
| --- | --- | --- |
| AT01–AT02 | MS-017–MS-021 | MS-040, MS-045 |
| AT03 | MS-015, MS-021 | MS-045, MS-049 |
| AT04–AT06 | MS-012–MS-014 | MS-028, MS-030, MS-045 |
| AT07–AT08 | MS-007, MS-013, MS-033 | MS-045 |
| AT09 | MS-015, MS-018, MS-020 | MS-045, MS-046 |
| AT10 | MS-014, MS-022 | MS-045, MS-048 |
| AT11 | MS-008, MS-018, MS-019 | MS-035, MS-045, MS-047 |
| AT12 | MS-018, MS-024 | MS-046 |
| AT13 | MS-025 | MS-041, MS-045, MS-049 |
| AT14–AT15 | MS-009, MS-017, MS-026 | MS-045, MS-049 |
| AT16 | MS-007, MS-013, MS-015 | MS-045 |
| AT17–AT18 | MS-007, MS-013, MS-014 | MS-045 |

Pure-model, polling, notification, physical-device, and validation requirements in spec §18.3–§18.6 are assigned to MS-033–MS-050. Keep the original spec checklists alongside these item mappings; mapping a requirement does not satisfy it.

## 15. Scheduling and integration rules

Schedule ready work by downstream impact and risk, then use gates to prevent incomplete ownership from reaching activated multi-server behavior.

### 15.1 Ready-first order

1. Finish MS-001 and its ADR/fixture/store inventories.
2. Establish MS-005, then the store, lane, navigation, and overview contracts.
3. Prioritize MS-011 → MS-012 → MS-013, then the foundation integrations needed by MS-019.
4. Integrate MS-019 as soon as its foundations pass, because it unblocks almost every remaining production path.
5. Start consumer migrations independently where their prerequisites are satisfied.
6. Pull MS-037 → MS-038 forward after MS-010; they need fixtures/contracts rather than production M1 UI.
7. Start MS-033 → MS-034 → MS-035 after MS-019 while safe consumer work continues.
8. Accept M1 before enabling the final combined production dashboard.
9. Run combined acceptance after integration, then reconcile documentation and evidence.

The two scheduler/model branches should converge before MS-040. Do not make pure projection depend on network scheduling or make the scheduler depend on final RecyclerView implementation.

### 15.2 Critical dependency chains

These are dependency chains, not elapsed-time forecasts. Actual critical duration depends on implementation effort and available environments.

```text
MS-001 → MS-002 → MS-005 → MS-006 → MS-011 → MS-012
       → MS-013 → MS-014 → MS-018 → MS-019

MS-019 → feature consumers → MS-027 → MS-028/MS-029
       → MS-030 → MS-031 → MS-032

MS-019 → MS-033 → MS-034 → MS-035 → MS-036
MS-005/MS-003 → MS-010 → MS-037 → MS-038

MS-032 + read/model branches → MS-040 → MS-041/MS-042/MS-043
       → MS-044 → MS-045/MS-046/MS-047/MS-048
       → MS-049 + MS-050 → MS-051/MS-052 → MS-053
```

The final chain is schematic: MS-051 can begin after its own dependencies rather than waiting on MS-049. Always use the individual Requires fields to decide readiness.

### 15.3 Change ownership and review boundaries

| Shared area | Integration rule |
| --- | --- |
| Domain/custody/store contracts | Stabilize before consumer migrations; document refinements in the ADR and affected tests |
| Composition root | Integrate runtime factory/lifecycle before many Activities switch to it |
| Proxy identity and read lanes | Review together; separate lane counters must not become a shared total order |
| Retention/recovery stores | Preserve durable witness formats where possible; migrate exact originals only |
| Activity extras and handoffs | Use common owned destination helpers; no bespoke current-server fallback |
| Dashboard state | Model layer owns freshness/grouping; UI does not reconstruct authority or run network loops |
| Changelogs/docs | Add Android functional entries with changes; defer release version bumps to release work |

Large items can be split into several changes. Every intermediate change must compile, retain existing behavior, and leave unsupported multi-server activation unavailable until its dependencies land. Do not introduce a temporary protection bypass or silent global credential swap to make an intermediate demo run.

### 15.4 Evidence limitations and recovery

Use statuses: Not started, Ready, In progress, In review, Complete, or Blocked with reason. A dependency is satisfied only by Complete. Mark a live-environment subcase Blocked rather than pretending its parent acceptance item passed.

If one issuer/distributor/device/Crew environment is unavailable, finish the fixture, local, documentation, and unaffected feature branches. Keep the blocked evidence case in scope with its exact missing route and next action. If asked to implement the full plan, do not stop merely because many items or review corrections remain.

The plan’s G0–G9 and milestone gates are technical acceptance criteria. They are not requests for repeated permission to perform already authorized implementation work.

## 16. Validation commands and evidence

Use the repository’s native checks and preserve the distinction between source checks, compiled artifacts, executed tests, and physical/live acceptance.

### 16.1 Native checker

```bash
cd ${REPO_ROOT}
bun run check:android
```

The checker must pass against the final source. If its current assumptions encode a single connection, update the checks and fixtures to enforce the new invariant rather than deleting the protection.

### 16.2 Native build and test checks

```bash
cd android
./gradlew --no-daemon testDebugUnitTest lintDebug lintRelease assembleDebug assembleDebugAndroidTest assembleRelease
```

Run targeted tests for each item first. Complete the required native checks for the final implementation. Build failures introduced by changed contracts must be fixed rather than accepted because a narrower suite passed.

No command above establishes physical-device execution, live distributor delivery, vendor-side atomicity, or a signed releasable APK. Use the existing Android acceptance and release documentation for those separate stages.

### 16.3 Evidence record

Each acceptance record should contain:

- Work item, requirement/test ID, and exact candidate commit.
- Test/build command or manual scenario and relevant fixture configuration.
- Device/emulator/server build identity where used.
- Expected result, actual result, and pass/fail/blocked disposition.
- Safe request counts/owner markers and race ordering when relevant.
- Resource measurements and configured limits where relevant.
- Corrections made and the specific checks repeated afterward.
- Remaining evidence and the smallest concrete action needed to obtain it.

Keep tokens, pairing bodies, proxy credentials, sensitive terminal content, and private endpoint secrets out of evidence output. Retain detailed local acceptance records under the established Android validation/acceptance conventions rather than inventing a parallel evidence system.

## 17. Risks and response

Address the failures that would invalidate the architecture early, and keep presentation improvements from masking ownership defects.

| Risk | Early owner | Required response |
| --- | --- | --- |
| Global picker implemented as credential replacement | MS-002, MS-006 | Separate selection storage; test metadata/selection without incarnation rotation |
| Lane-local event retires sibling lane | MS-007, MS-013 | Explicit lane identity and owner-wide event routing |
| Shared proxy state orders unrelated navigation generations | MS-007, MS-014 | Separate binding validity from lane publication leases |
| Registry metadata edit invalidates unrelated actor | MS-006, MS-012 | Stable per-owner committed projections and exact CAS |
| Old formats revive retired credentials after crash/downgrade | MS-011, MS-027 | Atomic migration marker, explicit recovery, no automatic legacy resurrection |
| One hidden screen still uses ambient repository | MS-001, MS-031 | Inventory closure and explicit destination resolution |
| Unknown mutation outcome becomes automatic resend | MS-015, MS-021 | Preserve original opaque receipt and existing explicit reconciliation |
| All sessions joins ambient metadata to another session | MS-010, MS-037 | Pane-owned grouping and exact-scope navigation reads |
| Fresh response timestamp marks stale contributors current | MS-037 | Contributor reachability/coverage plus local freshness policy |
| Offline server monopolizes read slots | MS-035 | Fair bounded queue, timeouts, independent results, active-read allowance |
| Runtime count multiplies memory/storage allowances | MS-039 | Global budgets and measured maximum-record acceptance |
| Push enrollment A overwritten by B | MS-016, MS-023 | Owner-indexed enrollment and immutable callback routing |
| User cannot tell where New/close/send acts | MS-041 | Visible provenance, explicit New selection, contextual confirmations |
| Test installation erases migration evidence | MS-049 | Upgrade-preserving test path and controlled package/data |
| Broad passing test claim hides missing live evidence | MS-004, MS-053 | Separate source/JVM/integration/device/live dispositions |

## 18. File and source map

Use these areas to locate current code and proposed changes; the design spec contains the fuller 34-entry source index and official documentation consulted for the architecture.

All paths are absolute. Proposed components named in the work items are new responsibilities, not claims that those files already exist.

| Area | Existing paths | Main work |
| --- | --- | --- |
| S01: working agreement and decisions | [CLAUDE.md](CLAUDE.md), [.adr/README.md](.adr/README.md), [.adr](.adr) | Scope, ADR, acceptance and release rules |
| S02: domain | [android/app/src/main/java/com/lateapex/collie/domain/Connection.kt](android/app/src/main/java/com/lateapex/collie/domain/Connection.kt) | SavedServer/ServerId/owned destination additions |
| S03: store and composition | [android/app/src/main/java/com/lateapex/collie/data/ConnectionStore.kt](android/app/src/main/java/com/lateapex/collie/data/ConnectionStore.kt), [android/app/src/main/java/com/lateapex/collie/AppContainer.kt](android/app/src/main/java/com/lateapex/collie/AppContainer.kt) | Registry, projections, runtime manager |
| S04: authority | [android/app/src/main/java/com/lateapex/collie/data/CollieRepository.kt](android/app/src/main/java/com/lateapex/collie/data/CollieRepository.kt), [android/app/src/main/java/com/lateapex/collie/data/ScopedReadContext.kt](android/app/src/main/java/com/lateapex/collie/data/ScopedReadContext.kt), [android/app/src/main/java/com/lateapex/collie/data/ScopedRequestKey.kt](android/app/src/main/java/com/lateapex/collie/data/ScopedRequestKey.kt) | Lane identity, admission, lifecycle, retirement |
| S05: pane navigation | [android/app/src/main/java/com/lateapex/collie/ui/PaneNavigationModels.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneNavigationModels.kt), [android/app/src/main/java/com/lateapex/collie/ui/PaneActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneActivity.kt) | Owner-wrapped navigation and control context |
| S06: retention and recovery | [android/app/src/main/java/com/lateapex/collie/data](android/app/src/main/java/com/lateapex/collie/data), [android/app/src/main/java/com/lateapex/collie/ui/NativePreferences.kt](android/app/src/main/java/com/lateapex/collie/ui/NativePreferences.kt) | OfflineContentStore, RetainedReadDatabase, LaunchIntentStore, PaneLayoutIntentStore, QueuedSendAttemptStore, MachineRuleAttemptStore, AgentAutomationCustody, draft/font ownership |
| S07: dashboard and polling | [android/app/src/main/java/com/lateapex/collie/ui/MainViewModel.kt](android/app/src/main/java/com/lateapex/collie/ui/MainViewModel.kt), [android/app/src/main/java/com/lateapex/collie/ui/MainActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/MainActivity.kt), [android/app/src/main/java/com/lateapex/collie/ui/PaneAdapter.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneAdapter.kt), [android/app/src/main/java/com/lateapex/collie/domain/PollingBackoff.kt](android/app/src/main/java/com/lateapex/collie/domain/PollingBackoff.kt) | Overview controller, demand coordinator, pure models, server picker/groups |
| S08: network and wire models | [android/app/src/main/java/com/lateapex/collie/network/CollieApiClient.kt](android/app/src/main/java/com/lateapex/collie/network/CollieApiClient.kt), [android/app/src/main/java/com/lateapex/collie/network/WireModels.kt](android/app/src/main/java/com/lateapex/collie/network/WireModels.kt), [android/app/src/main/java/com/lateapex/collie/network/OriginValidator.kt](android/app/src/main/java/com/lateapex/collie/network/OriginValidator.kt) | Explicit connection/actor routing and existing wire compatibility |
| S09: proxy identity | [android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt](android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt), [android/app/src/main/java/com/lateapex/collie/auth](android/app/src/main/java/com/lateapex/collie/auth), [android/app/src/main/java/com/lateapex/collie/network/ProxyIdentityInterceptor.kt](android/app/src/main/java/com/lateapex/collie/network/ProxyIdentityInterceptor.kt) | Owner-indexed proxy credentials, callbacks, leases |
| S10: notifications | [android/app/src/main/java/com/lateapex/collie/notifications](android/app/src/main/java/com/lateapex/collie/notifications) | Multi-enrollment store, runtime, receiver custody, taps |
| S11: existing feature screens | [android/app/src/main/java/com/lateapex/collie/ui](android/app/src/main/java/com/lateapex/collie/ui) | All Activities, ViewModels, handoffs, settings, New, operations |
| S12: application and Android boundaries | [android/app/src/main/java/com/lateapex/collie/CollieApplication.kt](android/app/src/main/java/com/lateapex/collie/CollieApplication.kt), [android/app/src/main/AndroidManifest.xml](android/app/src/main/AndroidManifest.xml), [android/app/src/main/res/xml/data_extraction_rules.xml](android/app/src/main/res/xml/data_extraction_rules.xml) | Startup, component boundaries, backup exclusions |
| S13: test and acceptance locations | [android/app/src/test/java/com/lateapex/collie](android/app/src/test/java/com/lateapex/collie), [android/app/src/androidTest/java/com/lateapex/collie](android/app/src/androidTest/java/com/lateapex/collie), [android/acceptance](android/acceptance), [android/validation](android/validation) | Contract, race, lifecycle, fixture, device, and evidence work |
| S14: native docs and release checks | [android/README.md](android/README.md), [android/UPSTREAM_API_COMPATIBILITY.md](android/UPSTREAM_API_COMPATIBILITY.md), [android/NATIVE_PUSH_CONTRACT.md](android/NATIVE_PUSH_CONTRACT.md), [android/RELEASING.md](android/RELEASING.md), [ANDROID_CHANGELOG.md](ANDROID_CHANGELOG.md), [scripts/check-android-native.ts](scripts/check-android-native.ts) | Documentation, changelog, candidate validation and delivery readiness |

Official platform rationale and its consultation dates remain in the design spec’s §20. This plan introduces no new external API or library requirement. Recheck authoritative pinned-library evidence when changing a dependency-sensitive behavior.

## 19. Completion checklist

Track implementation and evidence separately until both milestones satisfy their actual acceptance criteria.

- [ ] MS-001–MS-004: inventory, ADR, fixtures, and dependent-store/evidence map complete.
- [ ] MS-005–MS-010: shared identity, store, lane, disposal, navigation, and overview contracts complete.
- [ ] MS-011–MS-018: registry, projections, authority, proxy, retention, push storage, routing, and transport complete.
- [ ] MS-019: production runtime composition and one-server compatibility verified.
- [ ] MS-020–MS-026: every consumer and entry point migrated with inventory closure.
- [ ] MS-027–MS-032: migration, pairing, management, cutover, and M1 accepted.
- [ ] MS-033–MS-039: overview acquisition, scheduling, refresh, models, and global budgets complete.
- [ ] MS-040–MS-044: combined dashboard and contextual native UI integrated.
- [ ] MS-045–MS-050: race, compatibility, resource, notification/entry, device, and build evidence reconciled.
- [ ] MS-051–MS-053: docs, delivery preparation, and final completion report complete.
- [ ] FR01–FR14 and ST01–ST14/AT01–AT18 have explicit evidence dispositions.
- [ ] All design invariants remain true; no ambient selected-server authority path remains.
- [ ] M1 and M2 are both satisfied; any unverified physical/live behavior is explicitly outstanding.
- [ ] No release/publication/deployment is claimed merely because this plan or a candidate build exists.
