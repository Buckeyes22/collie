# Native Android API compatibility

The fixed server parity target is official AltanS/collie v1.21.0 at
`b55b9d2f2aaa7426d7b97dbfdd2c6b196e58082f` (2026-10-13), reconciled from the
1.19.0 base `632a2bf784045b1e2576da112d89ed21fecc9eeb`. The fork retains native
Kotlin screens, independent APK versioning, TLS verification, encrypted bearer storage,
English-only UI and conservative terminal write gates. Speech source is preserved; speech
input, transcription and model setup are excluded from this completion goal.

Ordinary dashboard, pane replies/keys, launch/worktrees, Files/Changes and Collie updates
use stock Herdr v0.9.4 (`7e26bad94044eba205033111a0ce8033ede7e24f`). They require no
private producer flag. Earlier custom agent automation, metadata/view editors, plugin owner
operations, host administration and recorder source remain preserved optional extensions;
the historical producer requirements below are not native release prerequisites. A missing
custom capability never grants terminal authorization or disables ordinary stock workflows.

The bridge adds the official durable adapter, receipt-backed asks and controls, starters,
bridge-owned durable history, and fixed journal discovery/readers including OpenClaw.
The Android-used workspace worktree list/create/open endpoints remain supported fork
compatibility routes, even though upstream retired their PWA callers in 1.20.0. No claimed
local runtime witness is vendor atomic compare-and-set.

Herdr's exact `pi` agent name covers stock Pi and OmO/Senpi. Native single-question
actions read the observed footer key contract and bind an OmO side-panel question to its
display columns through optional `expected_columns`. Pi free-text sends require a recognized
empty editor, type once, read back the complete Unicode draft, submit once, and positively
observe consumption. Panel composer writes also bind their exact frame and columns; unknown
dialogs, pickers, inline answer editors, partial drafts and uncertain outcomes preserve the
phone draft. Each phase retains the original pane actor rather than acquiring a replacement.

| Durable HTTP contract | Native consumer requirement |
| --- | --- |
| Pane `asks` and `turnId` | Optional, passed whole across Crew. Presence names data from a screenless adapter; do not synthesize terminal controls. |
| `POST /api/pane/:id/answer` | UUID `requestId`, exact `askId`/`revision`/`optionId`, optional note. Read typed taken, too-late, stale, refused, unknown and maybe-applied results. |
| `POST /api/pane/:id/send` and `/abort` | UUID `requestId`, exactly one observed `turnId` or `askId`; sends contain 1–32768 UTF-8 bytes and optional steer. A 409 stale/refused result is not a transport failure. |
| Ambiguous durable outcomes | Keep the original intent and request identity. Never automatically replay, redirect a write, or mint a fresh ID to conceal uncertainty. Receipts live on the member owning the pane. |
| `GET /api/launchers`, `POST /api/launch` | Starter rows have `kind=starter`; launch with `starter` ID and requestId. Starters accept no folder or branch. |
| `POST …/reply` and `/keys` | A screenless adapter refuses these raw terminal routes with unsupported; durable send/abort stay separate. |

Fixed upstream sources and fetch hashes are recorded in
`/home/chris/git/collie/.project-docs/course-correction-20261013/upstream-v1.21.0/reference-manifest.json`.
This source reconciliation and its local tests do not establish live Pixel, provider or signed
release acceptance; those results belong in the existing acceptance records.

Native font choices include System, Space Grotesk and Aldrich. Operator WOFF2 rows come from
paired config reads and are fetched only from the same mounted origin after revalidation. Android's
API 37 font builder rejected WOFF2 in the physical compatibility probe; the app therefore uses the
pinned native WOFF2 decoder and builds a platform face from its decoded SFNT. Table-directory and
transformed-stream admission is bounded to 16 MiB, the decoder's native output cap remains 128 MiB,
and accepted decoded files are limited to 16 MiB. Font collections and unsupported transforms are
refused visibly. Selection and reloads preserve original actor and latest-choice custody.

## Current Android support

The supported platforms are Android 16 / API 36 and newer. Compile SDK 37.2,
minimum API 36 and target API 37 and the age-eligible stable toolchain are recorded in
[TOOLCHAIN.md](TOOLCHAIN.md). Historical older-platform and older-vendor evidence remains
archived; it is not a fresh acceptance matrix. Raising these pins does not establish native,
shared-custody, issuer, Crew or vendor acceptance; original functional and security requirements
remain in scope. SDK-specific implementation cleanup is a separately reviewed phase.

## Existing native calls

The audit covers every method in `CollieApi`; additive fields remain optional for mixed-version
servers. The bridge's `bridge/types.ts`, routes in `bridge/server.ts`, and PWA `web/src/lib/api.ts`
are the contract sources. Unknown JSON fields are ignored, but missing required response evidence
is refused. A mutation is attempted once; transport redirects and automatic write retries remain off.

Snapshot, failure and leader observations commit against the captured connection and navigation
generation under the native admission lock. Retirement closes admission before changing authority;
cancellation, sensitive-view retirement and the main-thread wipe acknowledgement run outside that
lock. An authoritative pairing refusal conditionally removes only its original credential incarnation
through the encrypted store's atomic durable compare-and-set, before retirement callbacks run.
Concurrent replacement pairing is retained. Other `ConnectionStore` implementations must supply
the same atomic compare-and-set contract to remove credentials; the default refuses replacement
and keeps writes frozen rather than performing an unsafe check followed by a save.

An exception or unsupported current-owner compare-and-set retires local read/write authority even
when encrypted credential removal cannot be persisted. The original credential remains stored;
native identity and self-revoke Settings show a retained-storage explanation. That exact in-memory
credential stays inert until replacement or disconnection; an old owner's failure never applies its
freeze to a replacement. Process recreation starts with unverified authority, not an assumed removal.

The encrypted store's versioned atomic current value advances only after a durable commit. Its
`connection.value` and replay projection read that committed incarnation immediately. One shared
publisher thread and at most one queued drain per store deliver conflated current-owner notifications
outside mutation locks; obsolete queued versions cannot republish an earlier credential. The store
does not depend on an Android Looper. Canonical retirement events and captured-owner checks still
retire private custody even when intermediate connection notifications are conflated. The small
StateFlow projection explicitly opts into the pinned kotlinx.coroutines 1.11.0 inheritance contract;
dependency upgrades require its notification/conflation/current-value regression checks.

`isActorRetired` describes a permanent captured connection/navigation/lead change independently of
temporary admission closure. It grants no read or write authority. Recipes uses it to retain the
in-flight completion token for a same-owner Network/Protocol/503 UNKNOWN acknowledgement while
the pending fence closes all admission. A 401/403 or permanent target change still discards old UI
results; neither settlement nor notification automatically retries a POST.

| Contract | Native adaptation |
| --- | --- |
| `/api/health`, `/api/pair` | Direct Collie health remains the open connectivity probe. Exact candidate-bound health/pair calls carry no borrowed credentials; a configured DPoP gateway authenticates both and returns its typed refusal. Pairing must precede explicit gateway enrollment through an already supported route; fresh gateway-only first pairing is unsupported. Pairing request and response bodies stay excluded from diagnostics. |
| All other `/api/*` reads and writes | Send the paired bearer and `X-Requested-With`; only a typed authoritative Collie/pairing refusal with a known expired/revoked/unpaired code clears the credential and sensitive custody. Bare or proxy-origin 401/403 freezes writes and retains pairing. Upstream now requires pairing for reads too. |
| Mounted deployment URLs | Preserve the HTTPS mount when constructing routes. Write `Origin` names only scheme and authority. Reject ambiguous paths, embedded credentials, query strings and fragments. |
| `/api/config` | Request the pane or space's actual host/session. Decode upload limits, allowed extensions, redact and STT capabilities alongside operator commands, keys and replies. |
| `/api/snapshot`, `/api/refresh` | Retain session names from narrow requests because upstream omits their row tags. Widened snapshots retain the server's tags. Pane checks resolve the implicit local lead without remapping peers or explicit host requests. Decode folder, tab placement, sole-tab name, git/cache and model metadata. |
| `/api/pane/:id` | Preserve scoped ETags, exact requested line windows, seen headers and optional link text. |
| `/api/pane/:id/processes` | Fetch sensitive diagnostics only from a runtime that positively declares `paneProcesses`; older peers and unsupported adapters remain explicit failures. Redact before clipping; cap aggregate text at 220 Ki UTF-16 units and raw JSON at 1,000,000 UTF-8 bytes on the owner, Crew lead and Android reader. Android streams the body through the byte ceiling before JSON decoding. |
| `/api/pane/:id/agent` and `/api/pane/:id/agent/*` | The B18 bridge brackets keyed `agent.get(target=paneId)` with bounded `pane.get` reads and requires an exact pane/terminal occupant and matching agent/status/session. It preserves native session source separately from lifecycle authority, which is explicitly unknown when not exposed. `agentLifecycleWrites` remains false for Herdr 0.9.3: `pane.report_agent` and `pane.report_agent_session` have no atomic expected-occupant/sequence condition, and omitted-source authority clear is global. The native screen is diagnostic only; no state/session/release/resume mutation is sent. |
| `/api/pane/:id/metadata`, `/api/workspace/:id/metadata`, `/api/host/agent-view` | Native metadata writes require positive `mux.agentMetadata`; host view writes require positive `hostControl.agentViews`. The bridge derives a per-device source, validates bounded tokens/TTL/filter definitions, and binds one-shot writes to current target evidence. GET responses are local receipts only (`authoritative=false`, `reconcileRequired=true`); Android never treats a receipt as proof of Herdr's current projection. Metadata is display-only and cannot assert lifecycle authority. Agent-view changes affect Herdr's terminal projection only; the native screen keeps its local preview separate and explicitly asks before applying or clearing that projection. |
| `/api/pane/:id/reply`, `/keys` | Accept the current 32 KiB prompt-binding limit. Codex typing and submission remain separate, verified operations. An ambiguous delivery keeps the phone draft and never triggers an automatic resend. |
| `/api/pane/:id/chat` | Live polls use `after=gen:rev` and ETag; older reads use `before=seq:uuid` without ETag. Generation changes replace the thread. Whole-turn upserts replace partial text/results, abandoned turns are hidden, queued messages are displayed separately, stale older pages are discarded. Structured call details, question choices and answers are shown as inert transcript data; denials remain distinct from execution failures. A legacy 404 falls back to history. |
| `/api/pane/:id/history` | Existing full history/search remains supported with UUID pagination. History merging replaces updated turns. Structured calls and read-only historic question cards retain supported fields; malformed or unknown calls stay bounded text. The fork's conditional JSON response remains available for legacy polls. |
| `/api/blobs/:sha256` | Read only the exact mounted 64-hex Collie route with the transcript's captured host/session. Reject redirects and arbitrary origins; stream at most 10 MiB, accept sniffed PNG/JPEG/GIF/WebP raster bytes, cap source/decode at 16 million pixels, downsample to the card viewport, and cap total decoded residency at 24 MiB (8 MiB unpinned cache target). Authority retirement clears drawables before releasing their counted leases. |
| `/api/pane/:id/reply`, `/keys` | Accept the current 32 KiB prompt-binding limit. Codex typing and submission remain separate, verified operations. The guarded queued-send form requires the additive `guardedQueuedSend` mux declaration and carries only the declared keys, prompt expectation, generation/revision and opaque queue/occupant digests—never queued text. An ambiguous delivery stays latched and is never automatically retried. |
| `/api/pane/:id/chat` | Live polls use `after=gen:rev` and ETag; older reads use `before=seq:uuid` without ETag. Generation changes replace the thread. Whole-turn upserts replace partial text/results, abandoned turns are hidden, queued messages are displayed separately, and the optional Send now recipe is shown only when the owner supplies a current guarded action. Stale older pages are discarded. A legacy 404 falls back to history. |
| `/api/pane/:id/history` | Existing full history/search remains supported with UUID pagination. History merging replaces updated turns. The fork's conditional JSON response remains available for legacy polls. |
| `/api/pane/:id/changes`, `/api/workspace/:id/changes` | Native Changes uses only bridge-listed repositories and paths for status and diffs. It displays a bounded first-parent commit history in pages pinned to the initial HEAD, then reads the selected commit and its listed file diffs. Page size and the 10,000-row history window are checked at both ends; only a terminal cap page may claim truncation. Subject/author display bounds (500/1,024 characters) and a 1 MiB server page envelope compose with the unchanged 5 MiB native streaming ceiling; delayed results are discarded after scope changes. Older peers that lack the history response are reported as unsupported. This is a paired ordinary read and does not use Files' device-read capability. |
| `/api/{pane|workspace}/:id/files`, `/files/image`, `/files/exist` | Browse only the server-selected Files root with relative validated paths, a 2,000-entry cap and bounded source reads. Files and image reads use device-read admission; images are streamed to 16 MiB, sniffed and decoded through the shared actor-bound loader with a 16M-pixel limit. File image caching is disabled unless source and byte-response `size` plus exact `mtimeMs` agree. The existence POST carries at most 64 relative paths, stays device-read on Crew lead and peer, and never grants authority to read an unconfirmed path. |
| Pane/tab close, focus and rename; tab/workspace create | Existing route/body contracts remain compatible, with scoped identities and write authorization retained. |
| `/api/crew` | Use the renamed endpoint and `crew` field. A legacy 404 permits one `/api/pack` read fallback; a current `crew.not_lead` refusal does not. Legacy response aliases remain decodable. Native labels say Crew. |
| `GET /api/machines?spark=1..60` and `GET /api/machines/:id/history?since=<epoch-ms>` | Native Machines uses the existing paired, lead-owned aggregate reads. It never forwards a selected machine read through Crew or treats a machine ID as an origin. Each raw response is bounded to 1 MiB before JSON decoding; the census retains all producer rows and pages them in the native list, while absent samples/optional platform metrics stay unavailable. History accepts the established six-value tuple with no disk field and the current seven-value tuple, oldest-first, bounded to 1,440 minute points at or after `since`. The native screen merges only samples in the latest response's 24-hour window and labels leading, internal, and trailing gaps across a fixed 1,440-minute chart/table. Peers retain `crew.not_lead`, removed members retain `host.unknown`, and malformed, duplicate, out-of-order, below-`since`, or out-of-window data is refused. Known Collie pairing and gateway identity/device factors retain separate messages; unknown provenance stays neutral. |
| `POST /api/machines/:id/alerts` | Native rule editing is available only when the census supplies a canonical `rulesRevision` and SHA-256 `machineIncarnation`. It sends one complete CPU/memory/disk replacement with both values, a fresh request ID, and the exact opaque `extensions` object from that row; no automatic retry follows timeout or transport loss. A 409 `machine.rules_conflict` installs the returned current snapshot for review and never resubmits. Attempts persist only encrypted owner, connection, machine, incarnation, revision and local attempt metadata. If same-process contention leaves the durable row PENDING after dispatch ends, the store projects effective UNKNOWN with an explicit durability warning; a fresh authorized census plus explicit review may clear only that inactive exact tuple. Older bridges without conditional replacement remain read-only for this control. The paired bearer, Origin and existing independent device-write factor are required; rules are lead-owned and are never forwarded to a peer. |
| `/api/devices`, `/api/devices/revoke` | Decode expiry fields and retain the existing confirmed revocation flow. |
| `/api/launchers`, `/api/launch` | Decode harness discovery, richer launcher items, availability and recent runs. Existing command launchers remain supported. A legacy launch remains a one-shot initial request; ambiguous legacy outcomes do not gain a retry action. Owner-bound launch intents require the owning host's positive `receiptContextBound` declaration and retain the exact encrypted POST body/request ID for deliberate replay. Native confirmation is required for launchers marked `noPrompts`. |
| `/api/launch/check`, `/api/launch`, `/api/launch/recent/*`, `/api/launchers/added/*` | The native Recipes/Run screens use the existing read, run, history and phone-owned launcher routes. `adding.run`, `adding.adds` and `adding.freeText` must be positively declared; old peers fail closed for those actions. A syntax check does not probe PATH or run policy. Run and add requests retain their exact body/request ID in the B02 encrypted owner-bound journal; unknown results never trigger a new automatic request. Recent rows only fill the editor, and no-prompts options require acknowledgement frozen with the request. |
| `/api/folders`, `/api/folders/star` | Read recent and favourite folder strings from the selected machine/session. Star writes address a folder already supplied by that host; recent/favourite collections remain machine-owned and manual remote-folder entry remains available when an older bridge lacks these routes. |
| Workspace worktree list/create/open | Decode default branch, launcher result and replay metadata. Carry a request ID on create. Allow the server's longer worktree execution budget. Workspace creation uses the same frozen owner-bound intent and positive capability gate when available; old/mixed servers permit only the legacy initial attempt, with no same-ID recovery retry after uncertainty. |
| `/api/worktree/plan`, `/api/worktree` | Add scoped plan/create transport and repository methods. Encode `base.kind=default` or `ref` with its ref; encode `folder.kind=default` or `parent` with its parent. Folder worktree requests and retries preserve the exact caller-held request ID and frozen POST body, and deliberate replay is available only when the owning host positively declares bound receipts. |
| `/api/workspace/:id/worktree/remove-plan`, `/remove` | Add a separate explicitly named owner-runtime removal contract. Crew forwards only the closed removal plan/read and `{ requestId, planToken, force }` write. The owner resolves a linked checkout from current discovery, checks canonical repo/path/branch/Git status/pane identity, then repeats checks before dispatch. Clean removal is default; dirty status requires a distinct explicit force confirmation. A saved operation result is reconciled with the same request ID. Herdr has no atomic expected-state condition, so these pre-dispatch checks are advisory against a narrow race; no trust flag, arbitrary path, branch deletion or main-checkout removal is exposed. |
| Pane upload and `/api/stt` | Existing multipart image/audio contracts and draft insertion remain compatible. Generic documents use the same pane multipart endpoint and upload-capability type/byte policy. Android streams SAF content through a cancellable owned descriptor into private storage, enforcing `min(server maxBytes, 10 MiB)` even for unknown-length/nonseekable providers; advertised extensions are the policy boundary and provider MIME is advisory. Each POST is one-shot; 400/413/415 refusals are surfaced without automatic replay. Photo Picker image behavior and normal mounted-HTTPS/TLS/bearer handling remain unchanged. |
| `GET /api/agents/capabilities` | Schema `1` returns the 24 canonical harness kinds and separate launch, detection, session, journal, web semantic/composer and media states for the requested owning host/session. Registered binaries may receive a fixed `--version` probe with a 1.5-second timeout and 4 KiB output ceiling in a minimal environment; only a parsed semantic version is returned. Per-kind detection/session counts come from exact identities and session references in the current owner-runtime snapshot; generic mux declarations alone do not establish a per-kind result. The paired read is owner-scoped and forwarded through Crew; an older peer's 404 is surfaced as unsupported, not synthesized as all-supported. Unknown additive fields are ignored; an unsupported schema is refused by the native decoder and shown as unsupported by Settings. |
| Harness transcript journal | Gemini CLI's current JSONL session record format is read from the owner-configured `GEMINI_CLI_HOME/.gemini/tmp` root, with exact UUID verification, bounded path discovery and contained reads. Message order/removal updates reset the live chat generation because UUID upserts alone cannot move/delete a turn. It does not advertise media or interactive parity; no live Gemini session canary was available for this source change. |
| Notification preferences and snooze | Preserve existing patches; decode machine/cache preference fields without overwriting them when editing older switches. Background delivery additionally requires [native push](NATIVE_PUSH_CONTRACT.md) support on the bridge and enrollment on the phone. |
| Update check/state/start/snooze and standby status | Decode Crew census, top-level peer-only progress, package-manager instructions, restart requirements, urgent/link metadata and settled times. Active peer legs block duplicate starts. Packaged installs show their package command and cannot invoke the source updater. Packaged peers do not count as source-update retry targets. |
| `/api/update/dismiss` | Paired-read POST sends the exact displayed version with `scope=offer` or `scope=crew`. Decode server-persisted `dismissedVersion` and `dismissedCrewVersion`; hide only the acknowledged version/scope. Reconcile an uncertain response through a state read without repeating the POST. Active update progress and newer versions remain visible. Digest snooze is separate. |

## Additive upstream features

This sync imports all upstream bridge, CLI and PWA features. Native parity includes the read-only
Changes browser and scoped folder favorites/recents through the native New, workspace and worktree
folder picker. Files browsers, machine resource charts and alerts, and PWA push retain separate
parity work. These APIs do not replace existing native calls.
Native launch and worktree flows use frozen, owner-bound intents when the owning host advertises
`receiptContextBound: true`; the receipt mode is saved with each intent and cannot be upgraded by a
later config read. Old/mixed servers retain one-shot legacy initial creation without an ambiguous
retry action. Native Recipes/Run management uses the owning host's declared switches, exact existing
API routes and the same encrypted receipt journal; it does not invent a receipt GET route or infer
executable availability from a syntax check.

Unknown terminal dialogs remain readable as raw terminal content. Current upstream captures are
explicitly classified in the native fixture tests; incomplete footers and unproven selection
recipes do not become automated key sequences.

## Regression evidence

Files uses native views only: Markdown is projected through the existing bounded parser, JSON is
depth/node/output limited before projection, HTML uses pinned jsoup 1.23.2 with an explicit
Safelist and native block projection, CSV uses bounded rows/cells, and SVG uses pinned AndroidSVG
1.4 after a strict streaming preflight that refuses active/external/entity constructs. The reviewed
renderer preserves ordinary viewBox, transform and inherited paint behavior on Canvas. Unsupported
or hostile content remains available in Source; see [Files preview security](FILES_PREVIEW_SECURITY.md).
No preview opens remote image or document content. Relative Markdown raster references are capped
at 20 and must pass the same scoped Files/exist request before the shared `ScopedImageLoader` reads
them.

Native tests cover mounted URL/header construction, scoped session/lead identity, expiry versus
unrelated forbidden reads, live and older chat cursors, whole-turn replacement, queue clearing,
stale generations, Crew aliases, worktree choices and request IDs, packaged updates and peer-only
progress. Published Codex terminal captures cover current composer/status shapes and verified sends.
`ShippedAgentCommandsTest` compares the complete native command catalog with the merged PWA catalog.

Verified locally on 2026-10-10: 576 native unit tests; Android lint, debug/release APK builds and
instrumentation APK compilation; both TypeScript checks and full-tree lint; 20,634 passing web tests
(with 33 upstream expected failures and 44 todos); 254 browser checks (96 conditional skips); and
66 Crew integration checks. The server/CLI and shell guard suites are also run, including the
large-merge staged-path regression. No check is disabled for this sync. Installing and exercising the APK against real Codex threads still requires an attached
Android device; no device was attached during this sync. Server code is built in an isolated worktree
so validation does not replace the running deployment's assets.


## Scoped control compatibility

Cache/model/Git fields decode as optional typed snapshot facts. The owning bridge carries a bounded
sourced rule label with a cache reading. The native detail screen uses the snapshot's server timestamp
for cache timing and shows confidence/reset/provenance without deriving model identity from terminal
text or billing savings. `/api/cache-rules` is fetched only for a local lead pane and uses its ETag;
peer catalog provenance is reported unavailable while the peer-carried label/confidence/override flag
stay visible. Cache-watch query
preferences keep the exact pane/host/session selectors but remain lead-owned, and the Settings list
never links an entry without a current pane ID. Machine/cache switches preserve the other server
preference fields. These preferences do not enroll the phone. Use **Background notifications** in server Settings for per-server UnifiedPush enrollment.

New control support requires a positive declaration in `/api/config.control.capabilities`; legacy mux absent-field compatibility applies only to existing actions. Crew negotiates the peer's independent `hello.controlCapabilities` and `hello.hostControlCapabilities`. Host integrations use a separate typed provider: Herdr integration inventory/status/install/removal and manifest status/reload are available only after a matching 0.9.3+ protocol-22 handshake; experimental Letta stays on its fixed-argument CLI path. Other providers explicitly report unsupported. Install, removal, reload and network refresh are separately planned and confirmed, backed by owner-bound one-shot receipts.

Native request contexts bind the HTTPS origin including its mount, credential and leader generation, host/session and subject. Space Look now uses the owning session's read-gated POST refresh before snapshot; older 404 peers get a labeled ordinary reload. Captured media scope is checked before upload and before applying its result. Saved copies never authorize terminal or structural actions. Unknown/gateway 401/403 freezes actions while retaining pairing; only exact authoritative Collie pairing provenance retires it.

Control-operation receipts use GET `/api/control/operations/<id>` and never return secret
payload/evidence. Pending after restart is unknown, with no automatic repeat dispatch. Launch,
worktree, and launcher-add receipt reconciliation deliberately replays the exact original POST only
for an intent frozen in owner-bound mode and only after a positive capability read from the actual
owning host. A legacy-mode intent stays one-shot even if later configuration changes; an uncertain
legacy outcome requires operator inspection and explicit duplicate-risk abandonment. No receipt GET
is assumed for those existing routes. The bridge health adapter retains its existing Herdr ping
mapping; source/schema fixtures do not prove a live vendor handshake.

See [scoped control authority decision](../.adr/0096-control-authority-is-scoped-and-positive.md). Joint B02/B03 and live vendor/device acceptance are tracked in the B01 handoff.

New receipt ownership requires the stable opaque pairing incarnation, independent of a mutable device label. The B01 isolated seam advertises `controlOperations:false` until the joint B02 local and admitted Crew identity producer is integrated; missing identity refuses. Primitive injected-owner fixtures establish the shared store/reader seam, not final runtime support.

Document preparation admits the picker-captured scope/credential actor for config reads and upload writes. A two-slot provider budget keeps timeout/caller interruption bounded even when provider cancel or close stalls; private spool ownership is retired before provider cleanup, and Ready files are retained through the cancellable IO handoff until consumption/disposal. Document chips include sanitized filename, detected MIME, and actual bytes; process recreation restores only existing credential-bound staged-path metadata, never a URI grant or read/upload job.

## Pane layout control (B12)

The native client adds bounded layout, neighbor and edge reads plus a dedicated layout screen. New layout actions require positive mux declarations and `controlOperations` durable receipt readiness. Actions use the mounted Collie HTTP API with exact scoped targets, a plan token and caller-held request ID; the client never calls a mux socket or forwards vendor RPC. Unknown mutation outcomes remain visible for operation inspection and are not automatically repeated. A successful move returns a new pane ID; native navigation discards the old pane state before opening the new ID. Unsupported/mixed-version peers hide the actions or return a typed unavailable result.

## Portable layouts and recipes (B29)

The native client uses `GET /api/tab/:id/layout/export`, `POST /api/layout/plan`, `POST /api/layout/apply`, and `POST /api/tab/:id/layout/split-ratio`. JSON is bounded and closed; ratio paths remain boolean arrays. Plan/apply requires positive `portableLayouts` plus durable `controlOperations`; commands must match a current host-declared launcher, workspace directories are containment-checked, and focus remains off. Existing Herdr schema 22 names the matching `layout.export`, `layout.apply`, and `layout.set_split_ratio` operations, but this source mapping does not prove a live server's exact behavior. Plugin-backed recipe commands are withheld pending B32 resolver acceptance. Native compilation, local/Crew runtime behavior and physical Pixel round trips remain separate acceptance gates.
B20 watch authority correction: peer watch keys bind the advertised host/session/pane. An older
untagged snapshot proves only a unique default pane or its single advertised session; ambiguous
selectors refuse. Previously unscoped peer watches remain nonlinkable with Forget available,
without guessed migration. Catalog validators and cached rules belong to the admitted read actor
and clear with retirement. Cache details wipe copied facts on stop and acknowledge an authority
wipe on the main thread before its listener returns.

Cache details also observe the real connection store: replacing a credential retires their
private actor, catalog and copied facts without waiting for another API read. A delayed old
connection notification cannot retire an actor already admitted for the current connection.


Automatic printed Files links require positive owning `control.capabilities.filesDiscovery` config and `filesReadReady=true` on an accepted pane body under the same scoped actor. Missing, false or stale facts leave mirror/transcript paths plain with no automatic Files/exist reads; explicit Files navigation remains a deliberate read through existing device-read gates. Crew support comes from the owning hello, and the pane verdict comes from that peer’s own device policy, not the lead’s merged snapshot.
Withdrawal retires mirror confirmations without reading Files. Transcript callbacks retain the admission generation that installed them, so restored same-owner access needs fresh confirmation while the existing turn-batch path quota remains unchanged.
Native scoped read admission is unavailable while a target, connection or lead transition awaits retirement acknowledgements. The selected target is published inside that closed admission window. A concurrent or reentrant selection cannot overwrite it; a deliberate retry may reselect its screen target after the transition settles. Repository/admission locks are released across job cancellation and UI wipe acknowledgements. This local custody rule supplies no vendor mutation CAS.

Implicit native repository reads and actions resolve their selected host/session/subject together with the navigation generation under the canonical admission lock. The same capture supplies the API request scope, including dashboard `viewAll` breadth; an already captured actor is refused after replacement. Explicit scoped reads and deliberate reselection remain supported.

## Optional configured native identity ingress

The original canonical read actor, including explicit null/viewAll scope dimensions and subject,
is copied into immutable API request tags across child dispatchers, issuer refresh and nonce waits.
Configuration and folder helpers retain that actor’s original subject, including explicit null;
only reads without an expected actor resolve the selected defaults. An explicitly supplied different
subject or retired navigation generation still fails before transport.
The interceptor validates that captured actor before the single protected dispatch; it never
samples a replacement default scope to manufacture authority. The current B18 canonical transition settlement is retained by this source join;
fresh combined gates, independent review and actual acceptance remain required.

`Authorization` remains Collie pairing. `Collie-Proxy-Authorization` and DPoP end at the configured
gateway; neither tokens nor private ingress stamps cross Crew. Collie verifies a MAC over the
original native mount, full stripped path/query, method, bearer hash, profile, exact binding/revision,
request correlation and a bounded integer seconds lease no later than verified access expiry.
Final named adapter/Crew dispatch rechecks that lease and current pairing, binding, role and gate
after observable preflight awaits. This does not assert an upstream atomic compare-and-send API.

Only `X-Collie-Seen: 1` on pane/history/chat GETs is reconstructed as existing read intent. Spoofed
identity/device/native/provenance/Crew headers are removed. Correlated gateway identity refusal
preserves pairing; only authoritative Collie pairing refusal retires it. Same-identity refresh and
expiry retain a stable enrollment witness. Exact authenticated enrollment retirement commits the
encrypted outbox with custody publication; a listener alone is not a durable B22 ACK. All genuine
issuer/device/Windows/Crew and B22/B23 consumer acceptance remains open.

Native connection custody now carries an encrypted durable incarnation ID alongside the existing bearer envelope. Original read actors, Files handoffs and shared image work compare that witness after awaits and at final transport dispatch, so a coalesced same-object clear/re-save cannot revive retired custody. Store callbacks remain bounded and run outside mutation/admission/UI locks; same-live-instance recommits keep their ID. Production lifecycle CAS requires a committed snapshot; the original reference-only API remains test compatibility and is not a production fallback. Legacy envelopes without ID require deliberate reconnect. This local change adds no HTTP/Crew field, permission or vendor mutation CAS. Fresh canonical joined review and actual acceptance remain open; it does not close full B18 H11/R1.

The local committed-incarnation admission fence belongs to the generation being retired,
not to a subsequently configured successor. Genuine same-generation and unsupported-store
pending acknowledgements refuse new actor capture; held original custody remains temporarily
fenced. A distinct committed successor is detected first and remains independently admissible.
Original-owner retirement events and atomic selective encrypted-journal cleanup preserve B
state and its uncertain-operation barrier while delayed A callbacks are acknowledged.
The final HTTP gate also carries the original declared operation predicate, including current
write authority for terminal/structural mutations and the existing paired-read exception for
device-owned preferences. This changes no HTTP route, Crew classification, permission or retry
contract. Fresh native and independent whole validation and the canonical B18/B22/B23/B24
shared-source join remain required; B18 H11/R1 and actual acceptance remain OPEN.

### Joined native retirement ownership (B10 corrective26)

The joined repository retains both the original request tag (`RequestActorCustody`) and the declared-operation final dispatch predicate (`OriginalReadActor`). A delayed request cannot acquire a replacement connection or send a mutation after its original write verdict is withdrawn. Device-owned paired read preferences keep their declared exception. A genuine same-incarnation pending acknowledgement refuses new actors; a distinct committed incarnation can be admitted independently of old cleanup.

Proxy identity custody adds optional encrypted local ownership metadata: durable owner/incarnation, process identity, and connection/navigation generation. These are not profile fields, headers, bearer grants, or server protocol changes. Only admission of the original current actor may promote a same-owner record to its current process/navigation. An older same-process actor cannot downgrade that stamp. A nonpermanent event from another/unknown process cannot erase a known freshly adopted copy; permanent retirement selects the exact durable original incarnation. Legacy unstamped copies grant no new authority and retain their existing closed origin/identity checks. Exact-owner removal persists the bounded binding-retirement journal in the same commit before callbacks run outside its monitor. Failed persistence preserves disk bytes and makes the live journal unavailable.

Actual AppContainer, identity coordinator, interceptor, callback handoff and profile Activity carry copied original owners. Issuer calls and protected requests cancel outside all custody/store/admission locks. Nonce entries retain their original actor, stay capped at 16, and an old response cannot remove a fresh entry with the same key. Four callback entries, 60-second expiry and the 8,192-character bound remain unchanged; the browser transaction remains encrypted and one-shot. Scope cleanup compares its original navigation and cannot globally retire an admitted successor. Stopping the profile Activity still wipes private editor/review text while retaining its owned encrypted browser transaction.

Local acknowledged terminal input is neither vendor transcript nor an automatic resend queue. Production caches key the committed incarnation and selectively erase retired entries, including same-object ABA; harmless current-instance recommits preserve acknowledgements. Unsupported stores retain the established in-memory origin/pairing-token fallback, with explicit disconnection/pairing retirement still selective. No acknowledgement enters persistent storage, Bundle state, logs, or dispatch authority.

The original corrective26 checkpoint2 native attempt remains failed (1,156 tests, three failures) and immutable. Two new read-only consumer fixtures lacked explicit snapshot/device authority; their setup now obtains a successful B snapshot before the no-extra-read baseline, preserving every assertion and deadline. The original acknowledged-input test remains byte-identical. New tests exercise actual encrypted connection/store transitions, a preexisting container/profile Activity, pinned HTTPS counted nonce/mutation traffic, durable failed-persistence behavior, process-stamp recreation, and original-owner cleanup. They are source fixtures until ROOT runs the joined native gates. Prior isolated B10/B24 approvals do not approve this combined source. Joined native, independent whole review, B18 H11/R1, B22/B23/B26 reconciliation and actual platform/device/vendor acceptance remain OPEN.

### Worktree final dispatch and bounded native reviews (B15 corrective6)

The neutral adapter adds optional original-runtime admission predicates to text/keys and an
original target preparation callback to legacy worktree Open. Production beacon and hint
decorators forward these exact functions without recapture or early invocation. These are
host-local function arguments, not Crew fields or raw vendor RPC. Herdr validates its original
runtime immediately before the named dispatch; absent runtime proof refuses rather than silently
borrowing another runtime. A successful create remains a known checkout when post-create
persistence/readiness loses authority, with launcherStarted=false and stable-ID recovery.

Native Open is one-shot per review. A bounded lease owns one Activity flow and four private
copies; explicit modal handoffs preserve the original context, while invalid/cancelled/completed
flows release callbacks and copied text. Genuine pairing/disconnect cleanup atomically commits
exact-owner retirement metadata and body removal even when no body existed. Durable production
incarnations use owner-wide hashes; unsupported legacy test stores additionally bind their
capture-time generation so a deliberate re-pair remains distinct. Every production reserve
passes its immutable original actor predicate under the journal monitor. Cleanup and GUI ACK
run outside repository/admission locks; no journal callback performs HTTP or ACK. The separate
4,096-hash encrypted metadata envelope is bounded to 512 KiB and does not reduce the existing
body journal's 128 rows, 512 KiB or reserved resolution headroom. Hash eviction never substitutes
for current original-actor admission. Real vendor CAS, Crew and native accessibility acceptance
remain separate requirements.

### Final Herdr transport and retained New form custody (B15 corrective8)

An immutable original runtime identity and original admission predicate accompany protected
worktree.create/open/remove and pane.send_text/send_keys calls into HerdrClient. The actual
post-dial continuation and each Bun-managed remainder check the same witness immediately before
writing; no current replacement is recaptured. Zero accepted bytes gives a typed refusal. Any
accepted prefix stays uncertain; Node’s full queued write is one admitted payload, not a new
application retry, and later failure does not prove no effect. Timeouts close only the owned
pending socket. These host-local callbacks add no vendor RPC fields or inferred vendor CAS.

The retained New editor has independent original-owner custody after modal completion. Its
single saved copy contains bounded text plus a non-secret owner digest/durable incarnation,
never Connection or bearer data. Private editor platform state is disabled, and restoration
requires the original owner witness. Original retirement wipes the live editor and bounded
owned saved copy on Main outside custody/admission locks; delayed A never clears adopted B.
Current cancellation/rotation positives and temporary actor fencing remain distinct from true
retirement. Latest-version physical-Pixel acceptance remains required; historical legacy matrices
are preserved as history under the user’s updated scope.

## Opt-in local saved reads

B25 adds no bridge or Crew route. It retains bounded sanitized display data from existing admitted
Snapshot, pane and Chat/history reads, under the original committed origin/mount, credential, host,
session and pane. A cold retained copy never supplies capabilities, file/media actors, a prompt
binding or mutation permission. Fresh accepted responses remain mandatory before writes; a cached
304 cannot reauthorize content. Bare 401/403 and gateway refusals preserve owned ciphertext, while
exact declared Collie pairing retirement and original-owner connection retirement wipe it. Actual
Crew, current physical Pixel, lifecycle/accessibility and B22 provider-retirement integration remain
pending; local persistence is not a new peer capability or acceptance claim.

## B19 named agent actions and waits

The original `GET /api/pane/:id/agent` B18 identity contract is preserved. B19 adds `/agent/control` for its closed occupant/witness review rather than replacing that existing consumer. All paths carry one original host/session and retain its native read actor through credentials, callbacks and final transport admission. New capability absence fails closed; neither lead capability data nor replacement configuration supplies peer authority.

| Native/HTTP consumer | Exact Herdr method and envelope | Gate |
|---|---|---|
| `GET /api/agents/named` | `agent.list` → `agent_list.agents` | paired device-read |
| `GET /api/pane/:id/agent/control` | `agent.get` → `agent_info.agent`, joined to original `pane.get` and process roots | paired device-read |
| `/agent/read` | `agent.read` → `pane_read.read` | paired device-read |
| `/agent/explain` | `agent.explain` → `agent_explain.explain` | paired device-read |
| `/agent/start` | `agent.start` → `agent_started.agent/argv` | paired + independent current device write |
| `/agent/rename`, `/agent/focus` | `agent.rename`, `agent.focus` → `agent_info.agent` | write |
| `/agent/prompt` | `agent.prompt` → `agent_prompted.agent` | write + current composer |
| `/agent/keys`, `/agent/input` | `agent.send_keys`, `pane.send_input` → `ok`, then original postcondition | write + current composer |
| `POST /api/waits` lifecycle | `agent.wait` → `agent_info.agent` | paired device-read |
| output observation | `pane.wait_for_output` → `output_matched.read` | paired device-read |
| agent-status event observation | `events.wait` → `wait_matched.event.data` | paired device-read |
| other general event conditions | bounded `events.subscribe` → actual general event envelope; no raw event leaves the bridge | paired device-read |
| output revision change | bounded passive `pane.read` revision samples of the original occupant | paired device-read |
| `GET/DELETE /api/waits/:id` | exact bridge receipt poll / observer cancellation; no delivery replay | paired device-read |

Read and result bodies are bounded and checked for duplicate JSON keys, actual primitive types and exact closed shapes. Metadata sequences retain exact unsigned 64-bit decimal strings; missing sequence is unknown and revision zero is valid. Error codes display a closed safe vendor cause without private messages. A prompt wait needs observed activity before settled status; a pre-existing output match carries no delivery claim.

The bridge HMAC is original custody evidence, not vendor compare-and-set. Stock v0.9.3 resolves public pane/name targets inside its handler without an expected-terminal predicate. The actual resolver gap and closed-event removal proof remain required B18/H11/B19 joint work; unknown outcomes and safe refusal do not establish functional closure. Actual canonical/toolchain/Pixel, controlled vendor and Crew acceptance remain pending.

The stock `events.wait` implementation supports only `pane_agent_status_changed`, despite the larger schema enum. The consumer uses actual general subscription events for available equivalents and passive 200-line/32 KiB visible-content comparison for output change (which has no stock subscription variant and returns revision zero in stock v0.9.3). Each subscription has one original registration, no automatic reconnect, a 64 KiB frame, 256-frame and 1 MiB total budget, within the existing finite observation lease. `events_lost`, stream loss, invalid frames, wrong original scope and over-bound data cannot complete an observation. Public-ID-only removal envelopes still lack original terminal provenance; those are required producer branches, not a safe-refusal completion claim.


### B19 negotiated original-terminal source extension

The isolated v0.9.3 producer source implements `agent_original_input_v1` and `agent_observation_cursor_v1`; stock capability absence remains failclosed for the stronger contracts. Original dispatch tokens, runtime UUIDs and raw event before-tuples stay between the owning bridge and its producer. They never cross Crew/native as authorization. Exact pending/UNKNOWN IDs are not resent, and moved/closed/detected results grant only neutral observation metadata. See [the full protocol and limits](./AGENT_AUTOMATION.md#original-terminal-producer-extension). ROOT compilation, producer review, actual runtime and canonical shared-source acceptance remain open.
