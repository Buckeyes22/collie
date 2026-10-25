# Multi-server acceptance environments

**Work item:** MS-004 · **Baseline inspected:** 2026-10-18 · **Status:** requirements and evidence dispositions recorded.

This matrix separates source and local automated evidence from physical-device and live-service
evidence. MS-004 performed source inspection only. No Android device, distributor, Collie URL,
Herdr process, gateway, or remote service was probed. `Not run` and `not assessed` mean exactly
that; they do not claim the environment is unavailable. Local foundations can proceed without
those later acceptance stages.

| Environment / availability | Evidence it can establish | Required evidence and acceptance disposition |
| --- | --- | --- |
| **Local source inspection — available; inspected for MS-004** | Current owner keys, storage boundaries, retirement behavior, manifest/navigation consumers, native-push implementation and documentation discrepancies. | The exact source paths/symbols and reproducible `rg` commands are in [android/multi-server/dependent-stores.md](android/multi-server/dependent-stores.md). This does not prove runtime correctness or deployment support. |
| **Local JVM/unit fixtures — foundation available; MS-003 pending at this baseline** | Deterministic mapping, legacy migration, isolated endpoint routing, stale callback rejection, concurrent retirement, lost mutation replies, corrupt/unavailable storage, replay and unknown outcomes. | Use multi-endpoint fixtures with distinct origins/credentials/mounts/markers and identical inner pane/session IDs; exercise exact owner and incarnation mappings, null-incarnation legacy rows, unmatched/ownerless records, server A removal while B remains, and registration-bound push sequences. Preserve assertion output and fixture IDs. Do not use real credentials or live URLs. |
| **Local Android build/lint/instrumented-test target — available in repository; not run for MS-004** | Compilation and native lifecycle/manifest behavior; instrumented persistence/Keystore checks only where emulator/device environment supports them. | Future implementation validation follows the design reference `cd android && ./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest assembleRelease`. Record command, result, JDK/Gradle/SDK and emulator identity. Passing build/JVM fixtures do not substitute for physical acceptance. |
| **Controlled physical Android device — not assessed; no device action performed** | Real Android Keystore and filesystem behavior, process death/relaunch, lifecycle/task restoration, notification permission/channel, distributor callback behavior, TalkBack, large fonts, themes, tablet layouts, reconnect load and user-visible identity. | Use a controlled test package/data set and separately paired HTTPS test endpoints. Execute the twelve checks in design spec §18.5: upgrade; three saved servers across relaunch; one-down independent health; dashboard restoration; duplicate/long labels; explicit New destination; picker/confirmation/dispatch retarget races; lifecycle/rotation/multiwindow; owner-only removal/re-pair and push; accessibility/layout; startup/reconnect load; real Keystore/persistence failure. Record device/build, Android/API, endpoint builds/capabilities, time, observed requests and limitations. Do not uninstall or clear an operator install as a fixture. |
| **Separate-machine physical acceptance — not assessed; intentionally deferred** | Routing failure and partial availability across Desktop, GPU workstation and Laptop; confirms the intended product across distinct machines, not merely multiple processes on one host. | Final physical acceptance requires separately paired, independently addressed machines. A multi-endpoint local HTTPS fixture is useful first evidence, but cannot satisfy this row. Record which machine was unavailable and show healthy peers continued. |
| **Live Collie / gateway / Crew service — not assessed; not probed** | Actual deployed route/runtime/capability behavior, remote mutation receipts and any producer-side support. | Keep separate from local fixture evidence. Before asserting a live capability, record sanitized endpoint identity, server build/capabilities, time, and observed requests/results; never include credentials. If credentials/access are absent, mark this row `blocked for this evidence only`, state the attempted authorized routes and missing evidence, and continue local/physical work that does not depend on it. |
| **Live UnifiedPush distributor and signed-push path — not assessed; not probed** | Distributor registration/endpoint callback, server-side enrollment, signing, delivery, sequence/tombstone behavior and tap routing end to end. | Concrete `NativePush` + `NtfyNativePushProvider` implementations are present in bridge source and are constructed only when `COLLIE_NATIVE_PUSH_ORIGIN` is configured. This source evidence does not establish configuration or reachability in any deployment. When authorized test services are available, capture provider/distributor version, registration state, server build, permission/channel state, delivered/cleared sequence observations and tap owner. Report each layer separately. Absence of live push evidence does not hold unrelated server-storage work. |

## Required local scenarios

The local suite should use the MS-003 fixture facility once delivered and record a disposition for
each scenario below. This list closes the ownership and environment gaps found in the source
inventory; it does not claim these tests already exist.

| Scenario | Expected evidence |
| --- | --- |
| Import the old connection | One new `ServerId`; origin, mount, paired identity and bearer are preserved by the committed registry; existing incarnation is preserved exactly, including null. |
| Map every dependent row | A source-owner match maps to the imported ID; wrong owner, ownerless, or ambiguous-format records remain quarantined/explicit-discard only. No row consults current selection to infer its owner. |
| Duplicate inner identifiers | Two servers with equal host/session/pane/workspace/plugin/machine labels keep separate retained content, drafts, action receipts, layout/launch/automation records and alert state. |
| Remove A with B present | A tombstone and local cleanup do not remove B's credentials, encryption key, proxy identity, push registration, sequence, outbox, drafts, caches or recovery records. A late A callback cannot republish or attach to B. |
| Null/missing incarnation | No dependent receipt gains an invented incarnation. Unknown operations stay non-replayable and ownerless legacy data does not attach to the selected server. |
| Process death around dispatch/migration | Exact durable owner is restored as pending/unknown according to existing rules; migration commit/marker recovery does not duplicate import or authorize repeat mutations. |
| Picker and attachment handoff | A file/photo result and upload spool remain bound to the start actor; switch or retirement cancels/cleans that spool and cannot send it to another server. |
| Push registration change | Sequence watermarks apply only to the same registration; retirement is durable before accepting later callback/tap work; no old registration can route through a successor server. |

These requirements follow design spec §7.4, §18.5 and §20. Section 20's official-platform
references support mechanisms and process choices, while checkout source establishes Collie
behavior. Current bridge source includes a concrete ntfy provider; old absence wording in
`CLAUDE.md`, ADR 0036, the Android README and the prepared push contract needs later documentation
reconciliation. A documentation consultation date or provider implementation is not evidence for
the exact deployed configuration or runtime. No source-only, JVM, build, physical-device,
live-service, or push end-to-end result is interchanged with another category.
