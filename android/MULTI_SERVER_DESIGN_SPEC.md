# Multiple independent Collie servers in the Android app

This specification defines how Collie for Android can pair with independent Collie servers on different machines, monitor them simultaneously, and keep every action attached to its original destination.

**Status:** proposed implementation design, grounded in the current checkout.  
**Prepared:** October 18, 2026.  
**Code baseline:** `0d49fe63c504e338a6cd86d023c482b63904f1c5`.  
**Product:** the native Kotlin Android client.  
**Delivery:** two milestones; both are required to satisfy simultaneous multi-server use.

The user’s target topology is several independent Herdr installations on separate machines, each already reachable through its own Collie HTTPS URL. The Android app connects to those URLs directly. The machines do not need to connect to one another or appoint a Crew lead.

This is a design document, not a report that the feature is implemented. Proposed types, defaults, limits, screens, and test cases below are requirements for future work unless explicitly identified as existing behavior. Example server names and data are illustrative; no live installations were inspected.

## Contents

- [1. Scope and architecture decision](#1-scope-and-architecture-decision)
- [2. Evidence and existing behavior](#2-evidence-and-existing-behavior)
- [3. Requirements and completion criteria](#3-requirements-and-completion-criteria)
- [4. Terms and identity](#4-terms-and-identity)
- [5. User experience](#5-user-experience)
- [6. Runtime architecture](#6-runtime-architecture)
- [7. Persistence and migration](#7-persistence-and-migration)
- [8. Polling and resource budgets](#8-polling-and-resource-budgets)
- [9. Aggregation and freshness](#9-aggregation-and-freshness)
- [10. Navigation and action ownership](#10-navigation-and-action-ownership)
- [11. Authentication and transport](#11-authentication-and-transport)
- [12. Cached content and recovery](#12-cached-content-and-recovery)
- [13. Notifications and external entry points](#13-notifications-and-external-entry-points)
- [14. Settings and feature compatibility](#14-settings-and-feature-compatibility)
- [15. Failure behavior](#15-failure-behavior)
- [16. Implementation map](#16-implementation-map)
- [17. Delivery sequence](#17-delivery-sequence)
- [18. Validation and acceptance](#18-validation-and-acceptance)
- [19. Deferred features and follow-up decisions](#19-deferred-features-and-follow-up-decisions)
- [20. Official documentation and evidence limits](#20-official-documentation-and-evidence-limits)
- [21. Repository source index](#21-repository-source-index)

## 1. Scope and architecture decision

Implement a client-side registry of paired servers and a combined dashboard above independent per-server runtimes.

```mermaid
flowchart TB
    UI[Native Android screens]
    Dashboard[Dashboard projection and server selection]
    Registry[Encrypted server registry]
    Manager[Runtime manager keyed by local server ID]
    A[Desktop runtime]
    B[GPU workstation runtime]
    C[Laptop runtime]
    APIA[Desktop Collie HTTPS API]
    APIB[GPU workstation Collie HTTPS API]
    APIC[Laptop Collie HTTPS API]
    HA[Local Herdr installation]
    HB[Local Herdr installation]
    HC[Local Herdr installation]
    UI --> Dashboard
    Dashboard --> Manager
    Registry --> Manager
    Manager --> A
    Manager --> B
    Manager --> C
    A --> APIA --> HA
    B --> APIB --> HB
    C --> APIC --> HC
```

Each Collie bridge continues to own access to its local multiplexer. The phone uses the Collie HTTP API; it never dials a Herdr socket or translates native requests into Herdr RPC. Existing native-client and Crew boundaries remain applicable (sources C01, C02, C24, C25).

### 1.1 Alternatives considered

| Approach | What it provides | Fit for this request |
| --- | --- | --- |
| Multiple direct Android connections | Independent URLs, pairing, status, failure handling, and deployment; aggregation on the phone | Selected approach |
| Broader local endpoint discovery in one bridge | One URL fronts more local Herdr endpoints | Useful for a different topology; does not provide independent cross-machine pairing |
| Crew aggregation through one lead | A lead fronts its peers through the existing Crew protocol | Remains supported within a saved connection; requiring Crew would add infrastructure the user did not request |
| Save several URLs but connect to only one at a time | Easier switching | Necessary first milestone, insufficient final behavior |
| Add a new proxy or hosted aggregation service | Another aggregation location | Adds deployment and credential handling without a demonstrated need |

### 1.2 Included behavior

- Save, pair, rename, reorder, pause monitoring, re-pair, and remove independent servers.
- Monitor all enabled paired servers while the relevant app UI is in the foreground.
- Present an All servers dashboard with stable groups, attention counts, freshness, and partial failures.
- Filter to a server and retain that server’s existing host/session navigation.
- Open any pane with an explicit server owner.
- Preserve current TLS, pairing, proxy identity, capability, read-authority, and write-authority checks.
- Adapt existing notification and recovery integrations so adding or selecting another server cannot redirect or retire the wrong owner.
- Migrate the existing saved connection without requiring a fresh pair solely because the app adds this feature.

### 1.3 Boundaries

The initial feature does not introduce cross-machine bulk mutations, agent migration between machines, or automatic terminal input. Credential synchronization between phones, a hosted account system, network scanning, and a new server federation protocol are also outside this feature. Cross-server search and an attention-only dashboard are later conveniences.

The PWA is unchanged. No WebView, browser-backed client, new Android-only CORS exception, Herdr protocol change, or mandatory bridge upgrade is part of the basic design. If implementation discovers a missing server capability, document the exact gap and design an additive capability separately.

## 2. Evidence and existing behavior

The repository already models several dimensions below the independent connection that this design adds.

### 2.1 What is already present

| Area | Observed code behavior | Design implication | Sources |
| --- | --- | --- | --- |
| Composition root | `AppContainer` builds one connection store, repository, proxy coordinator, interceptor, API client, image loader, and native push runtime | A URL list alone cannot make these dependencies independent | C03 |
| Connection persistence | `EncryptedConnectionStore` stores one encrypted origin/label/token record with a durable incarnation, revision, compare-and-set operations, and committed observers | Preserve committed-witness semantics while adding a registry | C04 |
| Domain addressing | `Connection` contains base URL, label, and token; `Scope` contains optional Crew host, session, and dashboard breadth; `PaneAddress` contains scope and pane ID | Add a local connection dimension outside the wire scope | C05 |
| Repository authority | `CollieRepository` owns connection/navigation generations, selected scope and subject, lead authority, access state, cancellation, retained-content selection, and pane cache | Isolate mutable authority per server and execution lane | C06, C07 |
| Dashboard polling | `MainViewModel` owns a polling job, in-flight gate, adaptive delay, backoff, snapshot publication, saved-copy restoration, and selected-scope persistence | Extract reusable polling and projection responsibilities | C08, C09 |
| Native session UI | `MainActivity` has host and session switchers, including All sessions | Preserve these beneath each saved server | C10 |
| Bridge sessions | `SessionRegistry` creates a runtime per discovered local session and widens pane lists with session tags | Existing local multi-session support is different from this feature | C11 |
| Herdr discovery | The Herdr adapter discovers default and named session sockets beneath the configured root | It does not discover arbitrary machines or unrelated roots | C12 |
| Multi-session default | Configuration defaults `COLLIE_MULTI_SESSION` to true | A direct connection may already contain several sessions | C13 |
| HTTP surface | API methods accept an explicit `Connection`; snapshot scope sends `sessions=all` when requested; writes use the connection’s Origin header | Most server calls can be reused with owner-bound routing | C14 |
| Wire models | Snapshot contains agents, shell panes, workspaces, tabs, sessions, optional Crew `servers`, and control authority | Do not flatten independent connections into the existing Crew field | C15 |
| Sensitive retention | Offline content, drafts, and recovery records already have owner and incarnation semantics | Extend identity without discarding existing protections | C16, C17, C18, C19 |
| Native UI | Activities, Android Views, ViewBinding, RecyclerView, coroutines, and StateFlow are present | Implement with the existing native stack | C10, C20 |

### 2.2 Important corrections to the brainstorming baseline

Earlier brainstorming said native background notifications were absent. That statement is too broad for this checkout. `NativePushRuntime`, `NativePushStore`, `ColliePushService`, verification/custody code, notification tap handling, and a UnifiedPush dependency are present; the bridge also contains native-push handling (sources C03, C20, C21, C22, C23).

Some older documentation, including the prepared payload contract and portions of the native-client introduction, still describes provider integration as deferred. The implementation must use the actual source baseline and reconcile those documents when changing the feature. Source presence establishes implementation paths, not successful live delivery or device acceptance. This specification makes neither claim.

The existing `Connection.label` participates in pairing flows and validation. A new friendly server name should be a separate local field rather than a silent reinterpretation of the existing label. Otherwise “rename Desktop” could accidentally become a credential replacement or change the device-label concept.

### 2.3 Baseline and documentation prerequisites

Before implementation, re-read the working agreement, native-client ADR, Android implementation/compatibility documents, and the custody-related tests in the source index. Record a multi-server ADR before changing identity or retirement semantics. The ADR should reference this specification and explicitly distinguish selection from credential replacement.

Read platform guidance as constraints and supporting rationale. The component layout, scheduling numbers, limits, and UI defaults below are design choices for Collie, not requirements imposed by Android or Kotlin.

## 3. Requirements and completion criteria

The feature is complete only when several independent saved servers remain observable at once and every action retains its exact original owner.

### 3.1 Functional requirements

| ID | Requirement | Milestone |
| --- | --- | --- |
| FR01 | Pair an additional HTTPS server without replacing an existing record | M1 |
| FR02 | Restore all saved server records after process death | M1 |
| FR03 | Switch server views without retiring another server’s pairing or durable content | M1 |
| FR04 | Rename, reorder, and remove individual records | M1 |
| FR05 | Navigate every existing server-owned screen with an explicit local server ID | M1 |
| FR06 | Migrate the current encrypted connection safely and idempotently | M1 |
| FR07 | Monitor all enabled paired servers independently while the dashboard is foregrounded | M2 |
| FR08 | Show a combined dashboard and counts with explicit freshness and coverage | M2 |
| FR09 | Isolate network, authentication, protocol, and multiplexer failures | M2 |
| FR10 | Coalesce reads and bound concurrency, memory, and storage | M2 |
| FR11 | Keep existing proxy and native-push ownership correct across saved servers | M1 foundation; M2 concurrent acceptance |
| FR12 | Preserve exact destination for launch, uploads, control, structural actions, receipts, and restored navigation | M1 and M2 |
| FR13 | Work with different server releases through existing capability negotiation | M1 and M2 |
| FR14 | Preserve Crew and local session dimensions underneath a direct connection | M1 and M2 |

### 3.2 Invariants

1. Display selection is not a credential mutation.
2. A local server ID never becomes a request origin supplied by incoming content.
3. A server’s token, proxy identity, authorization state, ETags, and action receipts stay within that server’s exact owner/incarnation.
4. Labels, colors, pane IDs, session names, and Crew host IDs are insufficient authority by themselves.
5. Background overview reads never change the selected scope or subject of an interactive pane.
6. A late result may update its still-current server runtime, but cannot paint another server’s screen or authorize a replacement actor.
7. Removing or re-pairing A cannot clear B’s pairing, retained content, push registration, or pending operation.
8. Cancellation and timeout do not prove that a mutation was not delivered.
9. Saved content may be displayed under its existing policy but cannot grant write permission.
10. Global dashboard counts never imply that stale or unobserved servers are healthy or empty.
11. Each mutation is admitted through the existing owner-bound repository path and dispatched at most once by the client unless an existing explicit receipt-recovery contract permits otherwise.
12. Monitoring is governed by foreground demand; saving many servers does not authorize a perpetual polling service.

### 3.3 User-visible success scenario

With Desktop, GPU workstation, and Laptop saved, the app displays each independently. Desktop and GPU workstation update even when Laptop is unreachable. Opening a GPU workstation pane shows its owner. Returning to All servers retains order and scroll position.

Removing Laptop changes only Laptop. Re-pairing Desktop invalidates Desktop’s old actors without affecting GPU workstation.

## 4. Terms and identity

Use “server” for a saved direct Collie connection and retain host/session terminology for dimensions inside that connection.

| Term | Meaning | Authority role |
| --- | --- | --- |
| Saved server | A local registry entry for one normalized Collie base URL | Stable local routing identity |
| Server ID | Random local UUID allocated when an entry is created | Selects one registry entry; not a credential |
| Base URL | Validated HTTPS endpoint including optional mount | Network and credential boundary |
| Server name | User-editable local display name, such as Desktop | Presentation only |
| Device label | Label used by the existing pairing/device model | Retains its existing server-side meaning |
| Connection incarnation | Durable identity of a committed credential instance | Fences replacement credentials and restored operations |
| Connection generation | Process-local authority generation | Fences live callbacks and transitions |
| Navigation generation | Process-local screen/scope generation | Fences view-bound content and actions |
| Crew host | Existing host selector inside one server’s Crew | Never identifies an independent direct connection |
| Session | Existing local multiplexer-session selector within a host | Never identifies an independent direct connection |
| Pane ID | Existing public pane identifier within a scope | Must be combined with all owning dimensions |
| Overview lane | Read-only dashboard execution context for one server | Separate from interactive navigation |
| Interactive lane | Owner-bound scope/subject context used by existing screens | Controls one foreground navigation context |

### 4.1 Proposed address model

The following Kotlin is a design sketch, not current API or a drop-in patch:

```kotlin
@JvmInline
value class ServerId(val value: String)

sealed interface DashboardSelection {
    data object AllServers : DashboardSelection
    data class OneServer(val serverId: ServerId) : DashboardSelection
}

data class OwnedPaneAddress(
    val serverId: ServerId,
    val address: PaneAddress,
)

data class OwnedWorkspaceAddress(
    val serverId: ServerId,
    val scope: Scope,
    val workspaceId: String,
)
```

Keep `ServerId` out of `Scope`, API query parameters, and bridge wire models. It identifies a local saved connection. Existing `host`, `session`, and `sessions=all` remain unchanged on the wire. Wrap local destinations rather than placing client-specific fields into the server’s response models.

Every owner-bound operation also captures its committed incarnation and existing request/custody witness. An `OwnedPaneAddress` locates a pane; it does not authorize control.

### 4.2 Identity rules

- Allocate server IDs independently of URL, name, sort order, and token.
- Preserve the ID across local rename, color change, reorder, pause/resume, and re-pair of the same base URL.
- Rotate credential incarnation on replacement; metadata-only edits must not rotate it.
- Treat a different base URL as a new connection in the initial feature. Do not offer an in-place URL edit that carries credentials to a different destination.
- Treat remove-and-add as a new server ID and incarnation, even when the URL is identical.
- Reject duplicate normalized base URLs in the initial feature. Select the existing record or offer an explicit re-pair flow.
- Allow duplicate display names, but disambiguate picker and confirmation text with a validated host/mount description.
- Do not infer equivalence between different URLs, DNS aliases, or direct and Crew routes.
- Use typed tuples or canonical length-prefixed serialization for composite keys. Avoid ambiguous delimiter concatenation of user-controlled IDs.

The current origin validator accepts a restricted optional mount and rejects user info, query strings, fragments, and ambiguous path segments (source C26). Preserve this exact validation instead of reducing identity to a hostname.

## 5. User experience

Expose the server boundary wherever it affects browsing or the destination of an action.

### 5.1 Server picker

The dashboard header opens a native bottom sheet containing:

- All servers, with current attention count and coverage.
- One row per saved server, in user-controlled order.
- Server name, optional color marker, status text, and current agent counts.
- Add server.
- Manage servers.

Color is supplementary. Screen readers and monochrome presentation must still convey identity and status. Reuse current native row, sheet, typography, spacing, and status patterns rather than adding web UI components.

The existing host and session pickers remain available in One server mode. Label the outer picker Servers and preserve the existing Crew-specific wording within that server. Do not show a single list that mixes saved URLs with Crew hosts.

### 5.2 Initial and restored selection

| Situation | Selection |
| --- | --- |
| First install with no records | Add server onboarding |
| Existing installation migrated with one record | That server, preserving the familiar dashboard |
| First successful addition of a second server | All servers |
| Later app launches | Last valid dashboard selection |
| Selected server is offline | Keep that selection and show its failure state |
| Selected server was removed | All servers if records remain; otherwise onboarding |
| Notification or explicit internal navigation | Exact owning server and destination; preserve return destination |

Selection persistence stores an opaque local ID or All servers marker. An offline selected server must not silently switch the app to another machine.

### 5.3 Add and pair

1. Open Add server.
2. Enter the server’s HTTPS base URL.
3. Validate and normalize it with the existing validator.
4. Enter a friendly local server name.
5. Complete existing device-label and pairing-code requirements for that URL.
6. Commit the new server entry after successful pairing and durable local storage.
7. Start its runtime and perform an authenticated snapshot read.

Pairing uses a candidate/bootstrap context isolated from all existing server records. Cancelling or failing this flow leaves current records and selection intact. A pairing response for one candidate cannot be applied after its URL, candidate generation, or user intent changes.

If pairing succeeds remotely but local persistence fails, say that the server may now list a paired device, retain existing connections unchanged, and offer a deliberate retry/recovery path. Do not silently revoke the remote device or automatically repeat pairing. Never log the pairing request, response body, token, or code.

Local naming and device labeling need separate inputs or explicit labels distinguishing them. A server name is editable later without changing remote device identity.

### 5.4 All servers dashboard

An illustrative phone layout:

```text
All servers                         3 need attention
                                    2 of 3 current

Desktop                             Connected
  collie        1 needs attention · 2 working

GPU workstation                     Connected
  experiments   2 need attention · 1 working

Laptop                              Offline
  Last seen 12m ago                  Saved copy
  personal      Last known: 1 working
```

Top-level groups follow saved server order. Within each group, use the existing workspace/card model and sorting rules. Preserve provenance through host and session distinctions. The same workspace name on two machines produces two separate groups or rows.

An incoming snapshot must not reorder server groups or collapse them. Persist collapse state per server ID. Preserve scroll position using stable item keys rather than current list indices.

Opening a workspace or pane captures the row’s server ID. It must not sample the currently selected server after an asynchronous click handler, animation, or sheet dismissal.

### 5.5 One server view

Reuse the existing dashboard and its host/session behavior beneath the server header. Preserve each server’s last dashboard scope independently. Returning to Desktop must not restore Laptop’s session selection because both use the same session name.

The All servers overview uses a defined read scope independent of the interactive selection. Filtering into one server restores that server’s previously selected scope; it does not mutate all other runtimes.

### 5.6 Pane and action destination

Pane and workspace headers show server name plus applicable host/session context. Use the full destination in destructive or structural confirmations, including workspace/pane label when available. A generic confirmation such as “Close pane?” is insufficient when the app can address several machines.

Existing ordinary Send behavior need not acquire a new confirmation dialog. Its destination must remain visible, immutable for the attempt, and checked by the existing guards. A server switch closes or invalidates a view-bound confirmation; a new review is required to continue.

### 5.7 New agent destination

In One server mode, default New to that server and show the destination. In All servers mode, require an explicit server choice before loading server-owned folders, launchers, worktrees, or existing shells. Do not silently use the most recently active server.

After the server is selected, reuse the existing host/session/capability flows. Changing destination clears incompatible selections and expires any plan or confirmation. It never carries a launcher ID, folder, existing shell, plan token, or request ID into another server.

### 5.8 Manage servers

| Action | Behavior |
| --- | --- |
| Rename | Local metadata update; keeps pairing, actor incarnation, and pending-operation ownership |
| Change color | Optional local presentation metadata; text identity remains visible |
| Reorder | Stable saved order; independent of online state and agent counts |
| Pause monitoring | Stops automatic overview polling for this server; retains saved pairing and content under existing policy |
| Resume monitoring | Starts fresh reads when foreground demand exists |
| Re-pair | Explicit replacement at the same validated base URL; retires only that server’s old credential owner |
| Remove from app | Confirmed local retirement and cleanup; does not imply remote device revocation |
| Revoke paired device | Existing explicitly named server-side action, scoped to the chosen server |

Pausing foreground monitoring does not silently disable native notifications. Show those as separate controls. Opening a paused server permits user-requested reads and interactive screen polling while that screen is visible.

Removal confirmation identifies the server and explains the effect on local cached content, drafts, notifications, and unresolved operation tracking. If an operation may already have been delivered, removing local tracking does not undo it.

### 5.9 Accessibility and layout

Keep native English resources, touch-target conventions, font choices, and TalkBack navigation. Announce transitions such as “Laptop unavailable” without announcing every polling tick. Include the server in accessible pane/card names when All servers makes an otherwise identical label ambiguous.

Long server names truncate visually where necessary but retain a complete accessible name and a detail view. Use status text/icons as well as color. On tablets, use available width for provenance and counts within the existing navigation structure.

## 6. Runtime architecture

Own credentials and network state per server, and keep dashboard reads separate from interactive navigation state.

Android recommends repositories, observable state, and constructor-injected dependencies; Collie can apply that guidance with its existing manual dependency container and Android Views. A toolkit migration or Hilt adoption is unnecessary for this feature. [Android architecture recommendations](https://developer.android.com/topic/architecture/recommendations).

### 6.1 Proposed components

| Component | Responsibility |
| --- | --- |
| `ServerRegistryStore` | Durable encrypted registry, per-record compare-and-set, migration, tombstones, and selection metadata |
| `ServerConnectionStore` | A server-ID-bound projection implementing existing committed connection semantics for one record |
| `ServerRuntimeManager` | Reconciles committed registry records into runtimes; creates, updates, pauses, and disposes only affected owners |
| `ServerRuntime` | Owns one record’s connection projection, API dependencies, proxy context, capabilities, overview state, and foreground execution contexts |
| `ServerRepositoryFactory` | Builds existing repository logic against a particular server store and execution lane |
| `ServerOverviewController` | Performs read-only dashboard polling, scope coverage, backoff, and snapshot publication for one owner |
| `ForegroundReadCoordinator` | Tracks visible demand and schedules bounded independent overview work |
| `MultiServerDashboardModel` | Pure projection from per-server states into grouped rows, counts, coverage, and selection |
| `ServerNavigationResolver` | Validates an explicit saved-server destination and obtains its correct runtime and interactive context |
| `MultiServerPushCoordinator` | Routes existing per-registration notification work to the original saved-server owner |

These are proposed responsibility boundaries. Implementers may consolidate small classes, but must preserve the identity, authority, and lifecycle separation.

### 6.2 Composition root changes

Replace the single effective runtime assembled by `AppContainer` with a registry and runtime manager. App-wide services remain app-wide where their state is local: diagnostics preferences, app theme, application update release reader, and retention policy.

Scope repository authority, connection projection, proxy identity selection, request admission, and snapshot/cache state. Image loading, native-push enrollment, server update state, and server-owned typeface restoration also need explicit owner routing.

An internal compatibility facade may ease refactoring of the many `container.repository` call sites, but it must not remain an ambient mutable “current repository” used by network requests or restored screens. A screen resolves and retains its owner-bound runtime before work starts.

### 6.3 Overview versus interactive execution

The existing repository’s `selectScope` and `selectSubject` invalidate scope/subject actors. Calling those methods from a background dashboard poll would invalidate an open pane or plan (source C06). A separate map entry per server does not solve this same-server conflict.

Provide separate execution lanes:

- **Overview:** owns dashboard-only scopes and read state; exposes no terminal/structural mutation API.
- **Interactive:** retains the existing screen-oriented scope and subject checks.
- **Push/background registration:** uses explicit enrollment-owned admission and must not borrow an interactive pane’s subject or the outer picker selection.

A practical first implementation can construct separate `CollieRepository` instances for overview and interactive use over the same server-bound connection projection, with a restricted read-only facade for overview. Existing repository logic still performs read admission. Introduce this separation behind a factory and test it before extracting shared internals.

This requires an explicit lane identity in live actor validation and retirement routing. Current request/custody versions distinguish process, connection, navigation, and subject but have no repository-lane ID. Two repository instances could otherwise emit indistinguishable generation values for the same owner and retire one another’s content. Add a runtime/lane identity to live contexts and lane-local retirement events, or an equivalent isolation mechanism, before introducing concurrent instances. Preserve the original durable credential owner for owner-wide retirement and on-disk recovery; a lane identifier must not replace it.

For shared proxy state, do not compare navigation counters from unrelated lanes as though they form one monotonic sequence. Separate durable binding validity from lane-local publication leases, and map owner-wide binding retirement to every affected lane. Review `ProxyIdentityStore.captureOwned` and shared cleanup acknowledgements specifically for this transition (source C27).

Do not create overview requests by bypassing `OriginalReadActor`, proxy admission, committed witnesses, or response validation. Creating a second repository is not permission to weaken those boundaries. If an overview needs several scope reads, serialize them within its own lane or provide independently admitted read contexts.

Credential replacement, authoritative pairing retirement, and control-authority transitions must reach every lane for that server. A pairing freeze discovered by one lane must not leave another lane able to write. Introduce an owner-level admission fence coordinated by the runtime, while preserving each lane’s navigation generation and view cleanup. Test ordering between durable store change, fence publication, cancellation, and cleanup acknowledgements.

Do not broadcast a lane-local `SCOPE_CHANGED` or saved-copy transition as global credential retirement. Background overview publication can update server overview state without making the interactive lane current.

### 6.4 Lifecycle and cleanup

The runtime manager is process-scoped; foreground polling is demand-scoped. Register store, authority, proxy, and push observers with explicit ownership and close them on runtime disposal. The current repository retains a committed-store observation, so add an explicit disposal contract before creating many short-lived repository instances.

Use an injected coroutine scope with supervised children for independent servers, and explicit exception-to-state conversion. Kotlin’s `SupervisorJob` permits children to fail independently; it does not handle exceptions for the application or establish action ownership. [Kotlin SupervisorJob reference](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-supervisor-job.html).

Lifecycle-aware UI collection should use the existing Views-compatible `repeatOnLifecycle` pattern. Runtime ownership across screens follows Android’s guidance for work scoped beyond a single caller, with injected scopes and dispatchers for testing. [Lifecycle-aware coroutines for Views](https://developer.android.com/topic/libraries/architecture/views/coroutines-views), [Android coroutine guidance](https://developer.android.com/kotlin/coroutines/coroutines-best-practices).

Do not retain an Activity in a server runtime. Release images, observers, pending read jobs, and view-bound content when their demand ends. Disposing a runtime cancels local work; it never claims to cancel a remote mutation that may already have committed.

## 7. Persistence and migration

Extend the current durable encrypted connection model without weakening replacement, publication, or cleanup guarantees.

### 7.1 Proposed registry representation

Prefer one versioned encrypted registry envelope initially, with bounded record count and size. It can be stored using the same platform preferences mechanism and synchronous durable commit semantics as the existing connection store. This avoids a new persistence library solely for a small registry.

The encrypted payload contains:

| Field | Meaning |
| --- | --- |
| `schemaVersion` | New registry format version |
| `registryRevision` | Durable registry transaction revision |
| `servers[]` | Ordered server records |
| `serverId` | Stable local UUID |
| `displayName` | Friendly local name |
| `colorKey` | Optional bounded palette key |
| `monitoringEnabled` | Automatic foreground overview preference |
| `normalizedBaseUrl` | Existing validated `CollieOrigin` value |
| `pairingLabel` | Existing connection/device-label value |
| `credential` | Existing paired bearer, encrypted and never printable |
| `credentialIncarnation` | Existing or newly committed durable incarnation |
| `recordRevision` | Per-entry revision for conditional metadata/credential changes |
| `lastDashboardScope` | Server-specific scope selection, treated as untrusted until validated against a fresh snapshot |
| `dashboardSelection` | All servers or one local ID |
| `retirementState` | Bounded removal/replacement cleanup metadata sufficient to resume after process death |
| `migrationState` | Format and legacy-import completion marker |

A record revision and a credential incarnation serve different purposes. Renaming A may change registry and metadata revisions without invalidating actors on A or any other server. Per-server `captureCommitted()` must not change its authority witness merely because B was reordered.

A whole-envelope transaction does not mean whole-registry compare-and-set for asynchronous pairing retirement. A conditional update checks the exact target record ID and credential witness, then preserves the latest unrelated entries under the registry lock.

### 7.2 Encryption and privacy

Encrypt names and URLs with tokens, as the current connection store already does. Treat registry metadata as private network information. Keep cryptographic operations and storage work off the UI thread where possible while maintaining synchronous admission closure around committed changes.

Use the existing AES-GCM/Android Keystore approach and versioned associated data. Bind the registry format to its envelope. If storage later becomes per-record, bind each ciphertext to its intended record ID and schema so ciphertext cannot be swapped between records unnoticed. Android Keystore protects non-exportable key material; it does not prove live device acceptance of the implementation. [Android Keystore documentation](https://developer.android.com/privacy-and-security/keystore).

Preserve backup exclusion for the registry, tokens, proxy records, push registrations, drafts, and recovery stores. The manifest already disables backup and supplies extraction exclusions. Adding files or preferences must not create an unreviewed transfer path. [Android backup security guidance](https://developer.android.com/privacy-and-security/risks/backup-best-practices).

Do not add generated `toString()`/copy behavior that prints credentials. The current `Connection` intentionally avoids being a data class. Keep credentials out of Intents, Bundles, saved instance state, diagnostics, analytics, filenames, and clipboard flows.

### 7.3 Migration algorithm

Migration is local and must not call the network.

1. Check for a valid committed new-format registry and its migration marker.
2. If absent, read the existing encrypted legacy record through its existing decoder.
3. Build a single server entry with a newly allocated local server ID.
4. Preserve the exact normalized URL, bearer, pairing label, and existing credential incarnation.
5. Preserve compatible dashboard scope and ownership mappings without treating saved scope as fresh authority.
6. Commit the new encrypted envelope and migration marker atomically.
7. Read back and validate the committed registry.
8. Retire the legacy record only after the new source of truth is durable.
9. Start runtimes from the committed new registry.

If killed before the new commit, the old record remains the source. If killed after commit but before legacy cleanup, the new marker prevents duplicate import. If the new registry is corrupt but the old record remains, do not silently resurrect stale credentials; surface a storage recovery state and use a deliberate recovery policy.

Preserving the current incarnation avoids invalidating legitimate custody solely because storage gained a registry. Old records with a missing incarnation remain missing; migration must not manufacture authority for old operation receipts. Such a record follows the existing legacy/reconnect behavior until a legitimate committed replacement establishes an incarnation.

### 7.4 Dependent-store migration

Migration must inventory all dependent identity stores as well as the connection envelope:

- Draft and retained-read owner keys.
- Launch, worktree, layout, queued-send, machine-rule, and named-agent recovery records.
- Proxy identity records and pending callback handoffs.
- Native push enrollment, sequence ledgers, tombstones, and retirement outbox.
- Server-specific dashboard scope and typeface provenance.
- Any saved navigation or temporary attachment ownership.

Prefer preserving current origin/incarnation-based owner keys when their semantics remain correct, with a committed server-ID mapping above them. New formats may add a server ID for routing, but must not drop the original credential and incarnation checks.

Migrate a legacy record only when its original owner unambiguously matches the imported server. Unknown or unmatched ownership never becomes permission to attach it to the selected server. Existing explicit-discard and unknown-outcome behavior must remain available.

### 7.5 Removal and crash recovery

Commit an owner-specific retirement/tombstone before dropping sensitive data or publishing success. Close admission for that owner, cancel its jobs, retire relevant stores, unregister local notification state, and clear affected views outside locks. A failed cleanup remains visible and retryable; it must not allow another saved server to reuse the retired actor.

Remote push deregistration or device revocation is a separate network action. Removal from the phone can finish locally while a remote deregistration attempt remains unavailable; local retirement must prevent late delivery from being accepted.

If shared encryption keys protect all records, removing A must not delete a key still needed by B. Record deletion and durable retirement provide the boundary. Do not promise physical secure erasure of flash storage.

### 7.6 Rollback expectations

Do not dual-write a mutable “selected server” into the old single-connection key to support old APKs. That would make selection look like credential replacement and could expose the wrong server after downgrade.

Document that an old APK cannot read the new multi-server registry. A downgrade may require pairing again in that old app. Never automatically resurrect retired legacy credentials. Keep a fixture and a recovery note for this format boundary.

## 8. Polling and resource budgets

Simultaneous monitoring means independent foreground progress with bounded work, rather than an unbounded request loop for every saved URL.

### 8.1 Existing behavior to preserve

`MainViewModel` currently polls snapshots, fetches configuration, avoids overlapping loads, and derives its base interval from dashboard host health. `PollingBackoff` doubles delay over up to four failures and caps it at 60 seconds (sources C08, C09). Reuse these behaviors rather than inventing a second unrelated retry policy.

The HTTP client currently disables redirects and connection-failure retries. Existing timeout and response-size rules remain in force (source C14). Overview scheduling may retry reads; it must never automatically repeat a mutation.

### 8.2 Proposed initial budgets

These are implementation starting points to validate on a physical device, not measurements or existing limits.

| Resource | Proposed default | Reason |
| --- | --- | --- |
| Saved server records | Maximum 20 | Bounded storage/UI/runtime footprint; validate at the boundary |
| Concurrent overview snapshot calls | Maximum 4 globally | Independent progress without a reconnect burst |
| In-flight overview load | One per server and exact read scope | Prevent overlap and result reordering |
| Overview scheduling | Fair round-robin among due servers | An offline server cannot monopolize the queue |
| Startup/reconnect spread | Random 0–1 second stagger | Avoid synchronized cold-start requests |
| Read retry delay | Existing backoff policy, with bounded jitter | Preserve familiar behavior and spread failures |
| Inactive-server foreground monitoring | Slower overview cadence, initially 15 seconds minimum | Maintain attention visibility while a pane is open elsewhere |
| Global in-memory pane bodies | Initial cap of 40 entries, plus existing response bounds | Avoid multiplying the existing 20-entry cache by every runtime |
| Registry encrypted payload | Maximum 256 KiB before allocation/decode acceptance | Bound malformed or oversized local state |

Keep active pane polling responsive. Overview concurrency must not occupy every available read permit and starve user-requested navigation. Use a foreground read priority or a separate bounded interactive allowance. Existing mutation admission is separate; a saturated read queue must not cause a control operation to be silently replayed.

Changing these values after profiling is allowed if acceptance tests retain bounds and fairness. Do not claim support for arbitrarily many saved servers.

### 8.3 Foreground demand policy

| App state | Required work |
| --- | --- |
| All servers visible | Poll all monitoring-enabled paired servers at their adaptive overview cadence |
| One server dashboard visible | Poll the selected server at normal cadence; other enabled servers at reduced foreground cadence |
| Pane/history/files/server screen visible | Keep its owner’s existing screen polling; maintain reduced overview reads for enabled servers |
| Server paused but explicitly opened | Permit that screen’s reads; no unrelated automatic overview polling for the paused server |
| App backgrounded | Stop foreground overview polling; retain existing explicitly supported push/worker behavior |
| No visible demand and no background integration work | No snapshot polling |

Use a demand coordinator rather than independent Activities starting duplicate overview loops. Screen ownership and visibility are distinct from whether an application-scoped runtime object exists.

Periodic WorkManager requests have a 15-minute minimum interval and are inexact. They are not a substitute for this foreground monitoring loop. Keep the app’s existing update workers separate. [Android work-request documentation](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work).

### 8.4 Refresh semantics

Pull-to-refresh in All servers schedules owner-bound refresh/read work for each eligible server. Publish each result as it settles; do not wait for the slowest server before showing successful updates. Track aggregate refresh progress and per-server errors.

Use existing scoped `POST refresh` semantics and legacy fallback only as currently supported. A refresh on A cannot alter B’s selected scope or mark B current. Coalesce duplicate manual and automatic reads for the same owner, incarnation, lane, and scope.

Cancelling the global refresh stops outstanding local reads. It does not erase already accepted results. A server added midway joins the next refresh cycle; a removed server’s queued work is discarded through owner checks.

### 8.5 No automatic bulk pane hydration

Overview reads fetch snapshots and bounded configuration/summary metadata. Do not load every pane body, history, file tree, machine-history graph, plugin log, image, or speech configuration for every server on each tick. These remain lazy, destination-specific reads.

## 9. Aggregation and freshness

Aggregate independent state containers without fabricating one server-shaped snapshot or one shared authorization state.

### 9.1 Proposed state shape

```kotlin
data class ServerOverviewState(
    val serverId: ServerId,
    val displayName: String,
    val status: ServerConnectionStatus,
    val snapshot: SnapshotResponse?,
    val lastSuccessAt: Long?,
    val freshness: SnapshotFreshness,
    val coverage: OverviewCoverage,
)

data class AllServersDashboardState(
    val groups: List<ServerDashboardGroup>,
    val currentAttentionCount: Int,
    val currentServers: Int,
    val monitoredServers: Int,
    val refreshing: Boolean,
)
```

Status, freshness, and coverage are separate concepts. A reachable HTTPS bridge can report its multiplexer disconnected. A current primary-session snapshot can still omit other sessions. A saved copy can be useful without being current.

### 9.2 Overview scope and completeness

For a standalone Herdr-backed server, request the existing All sessions snapshot through `Scope(viewAll = true)` when the endpoint supports it. This overview choice is independent of the interactive server’s last session selection.

The current `sessions=all` contract widens sessions on one machine; it must not be described as all sessions on every Crew host (sources C11, C14, C24). If a saved connection fronts a Crew, preserve the actual response coverage. Additional host-specific widened reads are optional future work unless required to meet explicitly displayed coverage.

Widening also applies only to `agents` and `shellPanes`. The bridge explicitly keeps `workspaces`, `tabs`, and top-level `bridge` tied to the ambient selected session. Native `WorkspaceSummary` and `TabSummary` have no session discriminator (sources C15, C23). Consequently, an overview cannot join every widened pane to the returned workspace/tab arrays by ID: a different session can reuse those IDs.

Build overview groups from pane-owned host/session/workspace identity. Reuse only metadata whose source scope is known to match; use pane-carried labels or neutral identifiers for other groups. Full workspace/tab navigation resolves the exact owning scope and loads its ordinary snapshot before rendering or enabling actions. An empty workspace outside the ambient snapshot is not discovered by widened pane lists; do not claim a complete cross-session workspace inventory. If future UI requires that inventory, add bounded per-session reads through the overview lane rather than fabricating associations.

Never label an incomplete overview “all agents” without qualification. Prefer “Current attention” with coverage text. Older servers without widening support retain their supported snapshot view and display a limited-coverage indication. Capability absence must not cause invented coverage.

### 9.3 Stable identity and ordering

Use `(serverId, host, session, workspaceId)` and `(serverId, host, session, paneId)` for grouping and lookup. Preserve existing default/primary-session normalization when resolving untagged single-scope responses. Never use an unscoped pane match across combined snapshots.

Server order follows the registry. Workspace/card order follows the existing dashboard model within its owning group. Status changes do not move servers around automatically. Attention count changes do not steal focus or scroll position.

The existing `ServerSummary` type names Crew peers. Introduce a distinct local summary type such as `SavedServerSummary`; reusing `ServerSummary` would merge two different address spaces.

### 9.4 Counts and stale data

Current attention and working totals include only successfully accepted, sufficiently fresh observations for the covered scopes. Reuse the existing pane status/triage model rather than deriving a new definition of “needs attention.” Do not sum session summaries and pane lists together, since they may describe the same agents.

For widened responses, evaluate reachability by the contributing session/host when those summaries are available. The ambient session’s disconnected `bridge` field does not make another positively reachable session disconnected. Conversely, a recent response timestamp cannot make an unreachable contributor’s cached panes current. Expose unknown contributor health as limited coverage rather than inferring health from the ambient session.

Display stale counts inside the server group as last known. A server that has never loaded is unknown, not zero. A paused server is paused, not offline. A fresh response that says the multiplexer is disconnected does not refresh the freshness of old agent observations.

Proposed freshness window: a server’s overview remains current for the larger of 15 seconds or twice its scheduled healthy interval, capped at 60 seconds. Use a monotonic clock for in-process age and deadlines; retain wall-clock capture times for process-restored “last seen” presentation. Treat this as a product policy to validate, not a server protocol fact.

When one server is unavailable, show coverage such as “2 of 3 current.” If paused entries exist, make the denominator clear, for example “2 of 2 monitored current; 1 paused.” Retention expiry removes saved content even if it would make the dashboard more complete.

### 9.5 Multiple routes to the same machine

An operator could save both a Crew lead and a direct URL to one of its peers. The first version treats these as distinct saved connections and does not deduplicate by hostname, labels, pane IDs, or apparent machine names. Counts describe saved-connection views and may overlap in this configuration.

Explain this in server details and the implementation documentation. Automatic cross-route identity deduplication requires a separate trusted equivalence design; it must not redirect actions between routes.

## 10. Navigation and action ownership

Resolve the destination before starting work and retain it through every asynchronous boundary.

### 10.1 Internal navigation envelope

Every server-owned Activity and handoff carries a local server ID plus its existing host/session/subject fields. Resolve that ID against the committed registry, obtain the correct runtime, and validate any restored incarnation or navigation witness before creating an actor.

An ID in an Intent is a lookup key, not authority. Reject unknown or retired IDs. Do not accept arbitrary URLs or bearer credentials through new Activity extras. Do not fallback to whichever server happens to be selected.

Activity restoration uses lightweight identifiers and then revalidates against durable app state. Sensitive content and actor objects remain outside Bundles. Android distinguishes saved UI state from persistent application data; restore an ID, not a live permission to control a terminal. [Android saved-state guidance](https://developer.android.com/topic/libraries/architecture/saving-states).

### 10.2 Selection versus retirement

| Event | Effect on owner A | Effect on owner B |
| --- | --- | --- |
| Select B in dashboard | A’s view-bound actor may end; A’s pairing and durable records remain | Restore/open B’s own navigation context |
| Rename A | Update presentation; no credential replacement | None |
| Pause A monitoring | Cancel A’s automatic overview demand | None |
| Re-pair A | Retire old A incarnation and dependent authority | None |
| Authoritative pairing rejection on A | Retire/fence A according to existing failure provenance | None |
| Ambiguous proxy denial on A | Freeze A’s affected access; preserve pairing | None |
| Remove A | Durable local retirement and A-only cleanup | None |
| Clear all saved content | Explicit app-wide content action | Affects every owner only because the action says all |

Current `CONNECTION_CHANGED` cleanup can erase sensitive content and proxy state (source C03). Switching the outer server picker must not be implemented by replacing a global connection store and triggering that path.

### 10.3 Operation envelope

At admission capture:

- Local server ID.
- Committed normalized base URL and credential incarnation.
- Existing connection and navigation generation.
- Crew host and session.
- Subject/pane/workspace identity.
- Existing lead/control-authority witness where relevant.
- Plan, expected screen, request ID, and durable receipt identity required by the operation.

Carry the captured original context through preparation, reads, upload, confirmation, dispatch, result publication, and cleanup. The existing repository and transport perform the final checks; the UI’s server chip is explanatory, not the guard.

### 10.4 Switching during work

For a pending confirmation or not-yet-dispatched mutation, switching away invalidates the view-bound attempt. It cannot continue by looking up a fresh actor. The user can return and review a new attempt.

For a dispatched mutation, switching does not undo delivery. Retain any existing opaque unknown-outcome receipt under A. A late result may settle A’s tracking if the original owner remains valid, but cannot create a new action or toast containing A’s sensitive output on B’s screen.

For an image picker, document picker, microphone recording, dictation, layout editor, launcher plan, or proxy callback, use the original captured owner at callback entry and before application. Cancelled or stale callbacks discard only their own temporary content. Never apply them to the newly selected server’s pane.

### 10.5 Back and return behavior

Opening a pane from All servers records that structural return destination. Back returns to the same dashboard selection and position. Returning from a server-specific settings or detail screen stays within its server unless an explicit outer navigation action changes it.

If the original server is removed while a screen is stopped, clear that screen’s sensitive state and return to a safe dashboard state. An identically named replacement server is not its successor for navigation authority.

### 10.6 Multiwindow and multiple tasks

Do not assume one globally resumed Activity. Each visible task/screen needs its own explicit owner and view generation. Multiple consumers may share a server runtime and deduplicated reads, but they must not share a mutable subject slot that lets one window silently retarget another.

The initial UI need not add a split-pane mode. Existing Android multiwindow or restored task behavior still needs safe admission: either allocate a separate interactive lane per simultaneous navigation owner or explicitly fence conflicting contexts with clear unavailable state. Never weaken actor checks to make concurrent screens appear to work.

## 11. Authentication and transport

Use existing validated URLs and per-request credentials, with no ambient server selection in the transport path.

### 11.1 Pairing and capability state

Each server pairs independently and can revoke its device independently. Store device authorization, server build, capabilities, and access failure per owner/incarnation. A valid paired snapshot from A provides no authority on B.

Preserve the distinction between an authoritative Collie pairing rejection and an unknown/gateway 401 or 403. Exact pairing provenance may retire the affected credential; an ambiguous gateway failure freezes relevant access without erasing pairing. Never clear all saved connections because one request failed.

Legacy servers may allow tokenless reads under existing behavior. Do not advertise new read-only support beyond that behavior. A tokenless saved connection remains ineligible for terminal writes and may be unable to read a modern server at all.

### 11.2 Proxy identity

`AppContainer` currently wires proxy code to one store and repository. `ProxyIdentityStore` and proxy callback custody must become server/owner indexed or be wrapped by per-server instances with correctly partitioned persistence (source C03 and C27).

A request’s immutable actor and connection tag determine which proxy credential is eligible. Do not sample the server picker inside an interceptor. Two servers behind the same gateway still have separate Collie credentials and mount-bound authority. Do not infer that a gateway session for one base URL authorizes another.

Proxy sign-in callbacks resolve a registered pending transaction containing server ID and original binding/incarnation. Late callbacks for A cannot update B or revive A after replacement. Retirement events and acknowledgement handling remain scoped to the original binding and owner.

### 11.3 HTTP-client sharing

Logical API ownership does not require a dedicated connection pool per saved URL. A shared base OkHttp transport with runtime-specific clients/interceptors is acceptable if every credential lookup uses immutable request ownership and resources are bounded.

Retain existing TLS verification, HTTPS-only URLs, redirect refusal, explicit Origin generation, pairing redaction, response bounds, and one-shot mutation policy. Do not add a global Authorization interceptor or cookie fallback keyed only to current selection.

Cancel requests by their captured owner/lane. Never call a shared dispatcher’s global cancellation operation when pausing or removing one server. A shared pool cannot be globally evicted or shut down as routine per-server cleanup.

### 11.4 URL changes and duplicate candidates

Show the normalized URL before pairing. On duplicate detection, stop before making a pairing request and navigate to the existing entry’s explicit details/re-pair flow.

Different mounts on the same HTTPS origin are distinct base URLs under the current contract. An origin-level Origin header does not collapse their credential/storage identity. Never reuse a bearer by stripping its mount or following a redirect to a new URL.

No network scanning, certificate bypass, browser session fabrication, or automatic infrastructure configuration is needed for this feature.

## 12. Cached content and recovery

Keep local content and ambiguous operations attached to their original saved-server owner across selection changes and process death.

### 12.1 Cache partitioning

In-memory snapshot and pane caches are partitioned by server ID, original credential/incarnation, scope, subject, and relevant read identity. ETags belong to the exact resource and owner that produced them. Never send A’s ETag for B’s identically numbered pane.

Retained encrypted reads already use owner- and target-bound storage, expiry, clear revisions, and wipe intents (sources C16, C17). Preserve those mechanisms and their global budget. Do not instantiate an unbounded new database and full retention allowance for every server.

Add a global memory budget above per-runtime caches. Shared image caches, operator-font bytes, transcript windows, and file previews need the same owner partitioning and bounded eviction. Eviction removes local content; it does not retire pairing.

### 12.2 Drafts and sensitive forms

Drafts keep server, original credential owner, host, session, pane, and current custody semantics. Returning to a still-valid server can restore its own permitted draft. Switching cannot copy text into another server’s composer.

Password/no-echo detection retains its existing draft-retirement behavior. A password detected on one owner/target cannot erase unrelated drafts on another server. Conversely, a late callback cannot republish a retired password draft after switching back.

Do not globally wipe drafts merely because the outer selection changed. View copies can be cleared while encrypted owner-bound copies remain under existing consent and expiry policy.

### 12.3 Unknown-outcome tracking

Inventory launch, worktree, layout, organization, plugin, machine-alert, queued-send, and named-agent operation stores. Route reconciliation to the same saved server, incarnation, scope, and receipt contract that admitted the operation.

When the owner is unavailable, show that the outcome is unknown and leave the record inert. When the original record is removed or replaced, retain only whatever opaque retirement/recovery metadata the existing policy permits. Never replay it against a new pairing or new server ID.

An explicit abandon-tracking action states that it does not undo remote work. A timeout, transport cancellation, app background transition, or server switch never becomes an implicit safe retry.

### 12.4 Global and local cleanup

Expose Clear saved content for this server separately from Clear all saved content. Both require the existing appropriate confirmation and durable wipe behavior. Device-local theme and app preferences remain after a server is removed unless the user explicitly resets the whole app.

Audit existing process-global listeners in `NativePreferences` and feature handoff objects. Shared listeners are acceptable only if they carry and filter exact owner metadata. An A-only retirement must not invalidate B’s current forms or acknowledge B’s cleanup obligations.

## 13. Notifications and external entry points

Adapt the existing native-push implementation to multiple owners rather than treating push as wholly absent.

### 13.1 Existing implementation boundary

Current push enrollment checks the single committed connection, origin, incarnation, and credential hash; startup resumes that enrollment. Notification tags include enrollment instance and slot. Tap handling validates the enrollment and then opens existing screens (sources C21, C22).

These paths need registry-aware routing. The old prepared contract remains useful for payload concepts but is not a complete description of the current implementation (source C23).

### 13.2 Multi-server enrollment

Maintain an independent enrollment instance for each saved-server credential owner. UnifiedPush explicitly calls for separate registration instances/endpoints for separate accounts; use the same principle for independent paired servers. The application can keep a common selected distributor. [UnifiedPush multi-account guidance](https://unifiedpush.org/developers/ux/), [UnifiedPush registration API](https://unifiedpush.org/kdoc/connector/org.unifiedpush.android.connector/-unified-push/register.html).

Key enrollment, signing key, binding revision, sequence high-water marks, retirement outbox, and tombstones by original server/registration ownership. Startup resumes eligible committed enrollments without sampling the selected server. Registration callbacks look up their opaque instance in the local registry mapping.

Disabling notifications for A unregisters only A. Changing dashboard selection does not unregister anything. Pairing retirement or removal of A locally rejects subsequent A delivery and clears A’s visible notification slots without cancelling B.

### 13.3 Notification display and taps

Show the local server name in notification provenance. Keep existing signed payload, expiry, sequence, and binding checks. Notification tags and PendingIntent identity must distinguish server/enrollment/slot even if several servers use identical payload slot names.

A tap resolves its enrollment to a saved-server ID and original incarnation, then opens that exact destination. It does not use the outer dashboard selection. A removed or re-paired enrollment falls back to a safe dashboard message without fetching from a replacement credential or sending input.

Notification taps navigate only. They never grant write authority or execute terminal actions. Missing POST_NOTIFICATIONS permission affects delivery presentation, not foreground monitoring.

### 13.4 Delivery sequencing

Multi-server foreground monitoring does not require enabling push on any server or installing a new provider. Existing enrollment and receiver behavior must remain safe in M1. Concurrent per-server enrollment and delivery belong in M2 acceptance if notifications are exposed for multiple servers.

If multi-server notification delivery cannot be completed in the initial implementation, expose an explicit per-server limitation while preserving existing enrollment safely. Do not silently replace an enrolled A with B or claim that all-server notifications work. Foreground monitoring acceptance remains independent of a live distributor, but feature completeness must report the notification limitation.

### 13.5 External links and imports

Existing `OpenLinkActivity`, `LinkImportActivity`, proxy callbacks, and QR handoffs already have deliberate preview/custody behavior (source C28). Preserve it.

For an imported destination, resolve a matching saved base URL only after current validation and user review. Unknown URLs offer Add server through the isolated pairing flow; incoming content cannot install credentials, select arbitrary authority, or bypass import confirmation. Local server UUIDs are not portable identifiers for shared links.

Keep unexported native destination Activities unexported. Restored or external data cannot invoke internal owner-bound routes by supplying a guessed local UUID.

## 14. Settings and feature compatibility

Every setting or feature must state whether it belongs to the phone, a saved server, or a host/session within that server.

| Feature | Scope and required adaptation |
| --- | --- |
| Theme, built-in typeface, terminal sizing | Phone-local preferences |
| Operator-provided typeface | Phone-local selection with original server/font provenance; unrelated server removal must not erase it; unavailable font falls back safely |
| Diagnostics consent | Phone-local, remains opt-in for new installs |
| Offline retention policy | Existing phone-local policy and global resource allowance; records remain owner-partitioned |
| Server name/color/order | Local registry metadata |
| Pairing and proxy sign-in | Exact saved server and credential/binding incarnation |
| Notification preferences and snooze | Selected saved server; existing host/session semantics retained |
| Native push enrollment | Saved server plus credential owner; distributor selection may remain phone-wide |
| Paired-device list and revocation | Explicit saved server, with destructive confirmation naming it |
| Crew management and deputy takeover | Within one saved connection; existing trust/control-authority rules retained |
| Server updates | Explicit saved connection and its existing Crew update behavior |
| Android app updates | App-wide release channel and install behavior; not tied to a selected Collie server |
| Machine resources and alert rules | Saved connection plus returned machine identity/incarnation |
| Agent catalog and commands | Owning server/runtime capability and operator catalogs |
| New, launchers, worktrees, folders | Exact chosen server and host/session; no cross-server plan reuse |
| Files, Changes, images, terminal links | Original destination and existing filesystem containment contract |
| Plugins, integrations, durable programs | Exact server/runtime and positive capabilities |
| Layout, organization, transfers | Existing scoped operation semantics; no new cross-machine transfer behavior |
| Agent automation and waits | Original server/runtime/pane witnesses and bounded receipt/observer semantics |
| Speech and attachments | Captured owner through recording/picking/upload/result application |

Where All servers cannot meaningfully answer a settings request, prompt for a server within that flow or show an explicit list of server entries. Do not silently fall back to the last used server.

A server running an older release remains browseable to the extent its API permits. Capabilities are cached per owner and owning runtime, never globally unioned. A feature advertised by Desktop cannot enable a control on Laptop.

The base registry/aggregation feature should use current API routes without requiring bridge wire changes. Crew wire changes, if later needed, still follow the repository’s protocol decision rules. Android-only work follows Android changelog and release conventions rather than bumping bridge/plugin versions (source C01).

## 15. Failure behavior

Expose the failing owner and preserve useful progress from every unaffected server.

| Condition | UI behavior | Authority and recovery behavior |
| --- | --- | --- |
| URL fails validation | Inline Add server error | No candidate request or saved-record change |
| Duplicate normalized URL | Open existing entry or explicit re-pair choice | No duplicate record and no automatic pairing request |
| DNS/network timeout on A | A unavailable with last-success age; B continues | Retain A credential; retry reads with backoff |
| TLS verification failure | A connection error with safe explanation | No insecure fallback or token forwarding |
| Redirect response | A access error | Preserve redirect refusal; no credential follow |
| Authoritative pairing rejection | A requires pairing | Retire/fence only A’s exact rejected owner |
| Unknown/gateway 401 or 403 | A access frozen/sign-in needed | Preserve pairing; do not misclassify remote revocation |
| HTTPS succeeds but Herdr is down | A multiplexer disconnected | Do not label stale agent state current |
| Protocol/decode failure | A incompatible/unavailable with retry/details | Preserve other server data; no invented empty snapshot |
| Older server lacks feature | Feature unavailable for that owner | No capability borrowing |
| A removed while read queued | Remove A group; retain other results | Reject queued/late A publication |
| A re-paired during request | New A waits for fresh accepted state | Old incarnation cannot populate new A |
| Persistence fails while adding | Explain local save failure | Existing records unchanged; remote pairing outcome handled explicitly |
| Persistence fails while retiring | Storage failure, owner remains inert | No false cleanup success or reuse of retired authority |
| Process dies during migration | Resume from committed migration source | No duplicate import or automatic credential resurrection |
| Process dies after mutation dispatch | Show existing recovery/unknown state | No automatic resend |
| Saved content expires | Remove expired copy; show unavailable | Never use expired content as action evidence |
| All servers unavailable | Dashboard groups and per-server recovery remain | No global credential clear |
| Server monitoring paused | Paused status | Pairing and separately enabled notifications remain |
| Distributor unavailable | Per-server notification state explains limitation | Foreground overview remains usable |
| Same machine visible through two URLs | Separate connection groups | No inferred authority equivalence or silent deduplication |

Error messages must not include bearer tokens, pairing bodies, raw proxy credentials, or unbounded remote error content. Global banners should summarize coverage and link to affected groups; they must not obscure a healthy server with one unrelated failure.

## 16. Implementation map

Change the current single-connection composition and ownership call sites before adding concurrent aggregation.

### 16.1 Existing code areas

| Area | Required change | Sources |
| --- | --- | --- |
| Application/container | Build registry/runtime manager; scope proxy, push, image, and repository dependencies; retain app-wide services | C03, C29 |
| Connection store/domain | Add registry and saved-server types; preserve exact committed replacement semantics | C04, C05 |
| Repository/read custody | Add disposal; bind server projection and lane; coordinate owner-level retirement without global subject mutation | C06, C07 |
| API request execution | Keep explicit connection/actor routing; add local owner tags if needed for cancellation; retain exact existing wire surface | C14 |
| Main dashboard | Separate per-server overview acquisition from pure aggregation; add server picker and stable grouped rows | C08, C10, C30 |
| Pane/workspace navigation | Introduce owned destinations and explicit runtime resolution across Activities | C05, C10, C31 |
| Settings | Split phone-local and server-owned actions; add Manage servers | C32 |
| Retention/drafts | Partition by mapped original owner; preserve global budgets, expiry, and targeted wipe behavior | C16, C17, C18 |
| Recovery | Include local route identity while preserving original durable credential witness | C19 |
| Proxy identity | Index identities/transactions by original server owner; remove ambient current-connection lookup | C03, C27 |
| Native push | Multi-enrollment registry, receiver routing, notification/tap identity, and owner-only retirement | C21, C22 |
| Compatibility docs | Describe existing source paths accurately, including push discrepancy and capability limitations | C02, C23, C33 |
| Bridge | Expected unchanged for basic direct multi-server support | C11–C15, C24 |

### 16.2 Proposed new files

These paths are proposed; they do not exist merely because this document names them.

| Proposed path | Responsibility |
| --- | --- |
| `android/app/src/main/java/com/lateapex/collie/domain/SavedServer.kt` | Local server identity, metadata, selection, and owned destinations |
| `android/app/src/main/java/com/lateapex/collie/data/ServerRegistryStore.kt` | Store contract and committed registry witnesses |
| `android/app/src/main/java/com/lateapex/collie/data/EncryptedServerRegistryStore.kt` | Encrypted registry persistence and migration |
| `android/app/src/main/java/com/lateapex/collie/data/ServerConnectionStore.kt` | Existing connection-store interface projected onto one registry record |
| `android/app/src/main/java/com/lateapex/collie/data/ServerRuntimeManager.kt` | Runtime lifecycle and owner-level admission coordination |
| `android/app/src/main/java/com/lateapex/collie/data/ServerOverviewController.kt` | Scoped overview reads, publication, and failure state |
| `android/app/src/main/java/com/lateapex/collie/data/ForegroundReadCoordinator.kt` | Demand, fairness, coalescing, and bounded concurrency |
| `android/app/src/main/java/com/lateapex/collie/ui/MultiServerDashboardModel.kt` | Pure grouping, freshness, and count projection |
| `android/app/src/main/java/com/lateapex/collie/ui/ServerNavigationResolver.kt` | Explicit owner resolution and safe restoration |
| `android/app/src/main/java/com/lateapex/collie/ui/ServersActivity.kt` | Manage saved servers |

Choose the new ADR number by inspecting the current ADR directory when implementing. Do not reserve a number in this spec or silently rewrite an accepted ADR into a different historical decision.

### 16.3 Call-site audit

Search the entire Android tree for `container.repository`, `container.connectionStore`, `connection.value`, `selectedScope`, `selectSubject`, Activity extras, global singleton handoffs, and receiver/worker entry points. Every occurrence needs an explicit disposition: app-global, server-owned, lane-owned, or safely immutable.

Include Activities not visible on the main navigation path: proxy callbacks, notification taps, link imports, layout recipes, plugin config editors, machine rules, agent observations, and update workers. A green dashboard test does not establish safe routing for these surfaces.

## 17. Delivery sequence

Deliver safe multiple saved connections first, then simultaneous overview monitoring on top of those ownership boundaries.

### 17.1 Foundation and decision record

- Record the independent-connection architecture and selection/retirement distinction in an ADR.
- Inventory all single-connection and global cleanup consumers.
- Define server ID, owned navigation, registry witnesses, and migration fixtures.
- Add repository disposal and execution-lane boundaries with existing behavior preserved.
- Identify actual capability/documentation discrepancies without claiming live acceptance.

Exit condition: the design of owner identity and retirement is consistent across pairing, proxy identity, retention, recovery, push, and navigation. The implementation has no plan to swap a global credential record on ordinary selection.

### 17.2 M1: multiple saved servers

- Implement encrypted registry, server-bound store projections, and idempotent legacy migration.
- Add isolated Add server/pair flows and local management UI.
- Build runtime lookup and owner-specific lifecycle cleanup.
- Route every existing server-owned screen and external/internal handoff by saved-server ID.
- Partition or multiplex proxy and notification ownership safely.
- Preserve one-server behavior and update Android documentation/changelog for functional work.

Exit condition: the operator can save Desktop, GPU workstation, and Laptop, switch without re-pairing, restore after process death, and remove/re-pair one without affecting another. M1 alone is not completion of simultaneous monitoring.

### 17.3 M2: simultaneous monitoring

- Extract overview polling into independent server lanes.
- Add foreground demand coordination, fair concurrency, and read coalescing.
- Implement All servers grouping, scope coverage, freshness, and stable list identity.
- Maintain reduced overview monitoring while individual server screens are open.
- Add per-owner notification concurrency support where exposed.
- Validate resource budgets and cold-start behavior with multiple endpoints.

Exit condition: several servers update concurrently, outages remain local, and overview polling cannot invalidate interactive authority or leak content between servers. All acceptance requirements below have evidence or an explicit outstanding limitation.

### 17.4 Documentation and release preparation

Update native setup, settings, troubleshooting, migration, and compatibility descriptions. Reconcile push documentation against current implementation. Add Android Unreleased changelog entries for implementation changes; this specification alone needs no version bump or functional changelog entry.

Follow existing Android release/version/checker rules when shipping. Do not bump bridge/plugin versions, publish PWA assets, deploy servers, pair real devices, or perform live mutations merely to publish this design.

## 18. Validation and acceptance

Use deterministic ownership/race tests and controlled multi-endpoint fixtures before physical-device acceptance.

### 18.1 Registry and migration tests

| ID | Case | Required evidence |
| --- | --- | --- |
| ST01 | Import one valid legacy connection | Exact URL/token/label/incarnation preserved; one new ID |
| ST02 | Kill/fail before new commit | Legacy source remains usable; no partial registry |
| ST03 | Kill after commit before cleanup | New marker wins; no duplicate import |
| ST04 | Legacy incarnation absent | No invented authority for recovery records |
| ST05 | Rename/color/reorder A | No credential rotation and no B witness change |
| ST06 | Concurrent A retirement and B edit | B edit preserved; conditional A operation checks exact owner |
| ST07 | Encryption or persistence failure | Previous committed registry unchanged; no false success |
| ST08 | Duplicate canonical URL | No network pairing or duplicate record |
| ST09 | Same host with distinct permitted mounts | Separate destinations and credentials |
| ST10 | Oversized/corrupt registry | Bounded decode failure and clear storage recovery behavior |
| ST11 | Remove/re-add same URL | New ID/incarnation; old actors remain retired |
| ST12 | Dependent legacy record mismatch | No attachment to selected or similarly named server |
| ST13 | Removal cleanup interrupted | Tombstone closes admission across restart |
| ST14 | Downgrade/rollback fixture | No automatic resurrection of obsolete legacy bearer |

### 18.2 Transport and authority tests

Use distinct HTTPS MockWebServer fixtures with different tokens, mounts, capabilities, and identical pane/session IDs. Give each server unique response markers so cross-owner publication is observable.

| ID | Race or scenario | Required outcome |
| --- | --- | --- |
| AT01 | Delay A snapshot, select B, release A | A may update its overview; B’s screen remains B |
| AT02 | Delay A send preparation, select B before dispatch | No B request and no replacement A actor |
| AT03 | A mutation dispatched, response lost, switch to B | A unknown receipt retained; no automatic replay |
| AT04 | Re-pair A while old read/mutation response pending | Old result cannot authorize/populate successor |
| AT05 | A exact pairing denial while B loading | Only A retires; B proceeds |
| AT06 | A gateway 403 | A freezes; bearer retained; B unaffected |
| AT07 | A overview read while A pane selected | Interactive scope/subject/confirmation remains valid |
| AT08 | A overview discovers owner-level access retirement | A interactive lane closes admission before further dispatch |
| AT09 | A and B identical IDs and ETags | Exact server-scoped cache/request behavior |
| AT10 | A proxy callback after B selected | Original A transaction only, or refusal if A retired |
| AT11 | Pause/remove A with shared HTTP resources | B calls continue; no global cancellation |
| AT12 | Capability only present on A | B control remains unavailable |
| AT13 | Picker/upload/dictation callback after switch | No attachment or text applied to B |
| AT14 | Restore Activity for removed server | Safe refusal; no ambient-selected fallback |
| AT15 | Two visible tasks address same server/different panes | Separate actors or explicit safe fencing; no silent retarget |
| AT16 | A stale cleanup callback after B or new A commit | Cannot wipe successor content or acknowledge successor custody |
| AT17 | Overview and interactive lanes share owner and numeric generations | Lane-local retirement cannot affect the other lane; owner-level retirement reaches both |
| AT18 | Proxy requests alternate between independent lanes | No false navigation-order rejection or binding adoption across unrelated lane counters |

Retain and extend existing committed-publication, owned-retirement, proxy-admission, retained-content, recovery, and lifecycle tests (source C34). Do not replace them with tests that only mirror new registry getters.

### 18.3 Polling and aggregation tests

- Four fast endpoints and one hanging endpoint demonstrate bounded concurrency and fair progress.
- A child read failure does not cancel sibling server loops.
- Backgrounding stops overview requests; foregrounding coalesces restart demand.
- Repeated lifecycle start/stop and rotation do not leak observers or duplicate poll loops.
- Backoff resets per server and cannot slow another server.
- Manual global refresh publishes partial success without a slowest-server barrier.
- Paused entries are excluded from automatic demand and correctly labeled.
- Never-loaded, fresh, stale, disconnected-multiplexer, limited-coverage, and expired-copy states have distinct projections.
- All sessions uses existing scope semantics; Crew host coverage is not overclaimed.
- Identical workspace/tab IDs in different widened sessions do not borrow ambient metadata; navigation loads the exact scope.
- Ambient primary-session failure does not erase positively reachable secondary-session observations or make stale contributors current.
- Server order and stable row identity survive status changes and collapse/expand.
- A name collision produces separate groups and exact owned navigation.
- Counts reuse triage semantics and do not double-count session summaries plus panes.
- Memory and retained-storage allowances remain globally bounded at the proposed maximum saved-server count.

### 18.4 Notification and entry-point tests

- Two enrollment instances receive the same slot name without replacing one another.
- Sequence replay/clear/expiry checks remain independent per registration.
- A notification tap while B is selected opens A, without a terminal action.
- Removing/re-pairing A rejects old A payloads and leaves B enrollment current.
- Startup resumes eligible registrations without changing selection.
- Unknown enrollment instance, guessed local ID, stale imported link, and retired proxy callback cannot acquire another owner.
- Missing distributor/notification permission does not break foreground monitoring.
- Live distributor delivery is recorded separately from decoder/JVM fixture success.

### 18.5 Physical-device acceptance

Use controlled, separately paired Collie HTTPS endpoints representing Desktop, GPU workstation, and Laptop. A useful first fixture can run multiple controlled HTTPS servers on test infrastructure; it must still preserve independent URLs and credentials. Final acceptance must include separate machines because routing failure and partial availability are part of the requested product behavior.

Validate:

1. Existing-user upgrade preserves the original connection and expected allowed retained content.
2. Three independently paired servers remain saved after process death and relaunch.
3. All servers updates healthy groups while one endpoint is unavailable.
4. Returning from a pane restores dashboard selection and list position.
5. Server identity remains clear with identical workspace/pane labels and long names.
6. New requires an explicit destination from All servers.
7. Switching during a picker, confirmation, recording, or dispatched action cannot retarget it.
8. Background/foreground, rotation, multiwindow, and task restoration respect ownership.
9. Removing/re-pairing one server affects only that owner, including cached data and push if enabled.
10. TalkBack, large fonts, light/dark themes, and tablet layouts remain usable.
11. Cold start and repeated reconnect do not create an excessive request burst or UI stall.
12. Real Android Keystore and persistence failure behavior are assessed separately from JVM cipher fixtures.

Record device/build identity, test-server builds, capabilities, test time, observed requests, and any limitations. Do not claim vendor-side atomicity or end-to-end push based on source inspection alone.

### 18.6 Repository checks for implementation

These existing commands are references for future implementation validation; they were not run to establish this design’s runtime correctness.

```bash
cd ${REPO_ROOT}
bun run check:android
```

```bash
cd android
./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest assembleRelease
```

Run targeted new tests during development, then the required native checks and affected suites. If bridge or web code changes become necessary, run the corresponding repository-prescribed checks as well. Existing device acceptance instructions may uninstall a debug APK and erase pairing; do not use that destructive path on the operator’s installation casually. Prefer controlled test package/data or upgrade-preserving installation for migration acceptance.

### 18.7 Terminal acceptance condition

The feature can be called complete when M1 and M2 behavior works, owner/race tests pass, native checks pass, resource limits have measured evidence, and physical-device multi-machine acceptance is recorded. Any unavailable live push, gateway, Crew, or producer-extension evidence is reported explicitly for that feature branch; it is not replaced with a claim that unit tests prove deployment behavior.

## 19. Deferred features and follow-up decisions

Keep later conveniences separate from the core ownership and monitoring work.

| Feature or decision | Initial disposition | Revisit when |
| --- | --- | --- |
| Needs attention across servers | Counts and grouped provenance now; dedicated filtered screen later | Core aggregation is stable |
| Cross-server search | Deferred; current per-pane/history search remains | Search scope, retained content, and loading budget are specified |
| Cross-machine bulk actions | Deferred | Explicit destination preview, partial failure, receipts, and cancellation semantics are designed |
| Moving agents/workspaces between machines | Deferred | A real portable execution/state contract exists |
| Multiple pairings to the same normalized URL | Reject duplicates initially | A demonstrated multiple-identity use case needs it |
| Automatically merging direct and Crew routes | Deferred | Trusted machine identity and authority equivalence are available |
| Editing a saved base URL in place | Add a new server initially | Credential transfer and operation-retirement semantics are separately designed |
| Native push across every server | Adapt existing implementation; require explicit evidence where exposed | Distributor and server configuration permit acceptance |
| Crew-wide all-session completeness | Show actual coverage initially | Host-specific widening can be added without disrupting pane actors |
| More than 20 saved servers | Proposed initial bound | Device profiling and fair scheduling justify raising it |
| Server favorites or pinning | Reorder/collapse sufficient initially | The server picker becomes difficult to scan |
| Continuous background polling | Outside initial feature | A distinct Android lifecycle/battery/user contract is justified |
| Backup/export of pairings | Outside initial feature | A separate secure transfer design is requested |
| PWA multi-origin connections | Outside this Android design | Browser storage, CORS, and origin trust are separately designed |

Implementation review should confirm the proposed scheduling/cache numbers with measurements, choose precise resource strings and compact header layout, and resolve any remaining legacy identity-store migration edge cases. These are bounded implementation decisions; they do not require changing the independent-server architecture.

## 20. Official documentation and evidence limits

Official references support platform mechanisms; Collie-specific facts come from the inspected repository baseline.

All external pages below were consulted on October 18, 2026. This is a consultation date, not a statement that the page describes the checkout’s exact pinned library release. Recheck version-specific signatures against the pinned build before implementation.

| Reference | Relevant guidance | Application in this design |
| --- | --- | --- |
| [Android architecture recommendations](https://developer.android.com/topic/architecture/recommendations) | Repositories, observable state, clear layer responsibilities, dependency scoping | Registry/runtime/model separation using existing manual injection |
| [Lifecycle-aware coroutines for Views](https://developer.android.com/topic/libraries/architecture/views/coroutines-views) | Lifecycle-bound collection and coroutine work | Foreground demand and UI observation |
| [Android coroutine guidance](https://developer.android.com/kotlin/coroutines/coroutines-best-practices) | Scope ownership, injected dispatchers, cancellation and testability | Shared runtime with explicitly scoped independent tasks |
| [Kotlin SupervisorJob](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-supervisor-job.html) | Child failures can be independent | Failure isolation between server read loops |
| [Android Keystore](https://developer.android.com/privacy-and-security/keystore) | Non-exportable key material and cryptographic operations | Existing encryption approach; no unsupported hardware claims |
| [Android backup security](https://developer.android.com/privacy-and-security/risks/backup-best-practices) | Excluding sensitive data from backup/transfer | Preserve existing registry/content exclusion boundary |
| [Android saved UI state](https://developer.android.com/topic/libraries/architecture/saving-states) | Distinguish UI restoration from persistent application data | Restore destination IDs, then revalidate authority |
| [Android work requests](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work) | Periodic work constraints and minimum interval | Foreground polling remains separate from WorkManager |
| [UnifiedPush multi-account guidance](https://unifiedpush.org/developers/ux/) | Separate registration instances/endpoints per account | Separate enrollment for each saved-server credential owner |
| [UnifiedPush registration API](https://unifiedpush.org/kdoc/connector/org.unifiedpush.android.connector/-unified-push/register.html) | `instance` supports multiple registrations | Owner-bound callback and enrollment routing |

The historical Square-hosted OkHttp documentation URLs did not resolve through the research tool during preparation, and attempted repository URLs redirected. No claims here depend on treating that redirect as verified official documentation. Transport behavior is grounded in Collie’s current `CollieApiClient` and composition root instead. Before changing shared dispatcher/pool behavior, retrieve the authoritative documentation or source for the pinned OkHttp release and record that evidence.

No live Collie URLs, Herdr processes, machines, gateways, credentials, distributor registrations, or remote service state were probed. The specification does not assert that any current deployment supports a particular capability merely because that path exists in source.

## 21. Repository source index

The following existing files were inspected to establish the design baseline; source identifiers above refer to these entries.

Paths are absolute to this workstation as requested. The baseline commit above identifies the inspected revision. Paths under proposed-new-files are deliberately excluded from the existing-source checks.

| ID | Existing source | Evidence used |
| --- | --- | --- |
| C01 | [CLAUDE.md](CLAUDE.md) | Native-client scope, security, Crew boundary, release and validation rules |
| C02 | [.adr/0036-the-android-app-is-a-native-rest-client.md](.adr/0036-the-android-app-is-a-native-rest-client.md) | Native HTTPS API client, pairing, redirects, platform separation |
| C03 | [android/app/src/main/java/com/lateapex/collie/AppContainer.kt](android/app/src/main/java/com/lateapex/collie/AppContainer.kt) | Single-runtime composition and retirement fan-out |
| C04 | [android/app/src/main/java/com/lateapex/collie/data/ConnectionStore.kt](android/app/src/main/java/com/lateapex/collie/data/ConnectionStore.kt) | Encrypted record, committed witness, CAS, incarnation, and publication |
| C05 | [android/app/src/main/java/com/lateapex/collie/domain/Connection.kt](android/app/src/main/java/com/lateapex/collie/domain/Connection.kt) | Connection, base URL, Scope, PaneAddress |
| C06 | [android/app/src/main/java/com/lateapex/collie/data/CollieRepository.kt](android/app/src/main/java/com/lateapex/collie/data/CollieRepository.kt) | Authority, selection, publication, cache, recovery, and retention |
| C07 | [android/app/src/main/java/com/lateapex/collie/data/ScopedReadContext.kt](android/app/src/main/java/com/lateapex/collie/data/ScopedReadContext.kt), [android/app/src/main/java/com/lateapex/collie/data/ScopedRequestKey.kt](android/app/src/main/java/com/lateapex/collie/data/ScopedRequestKey.kt) | Immutable original owner and generation/retirement semantics |
| C08 | [android/app/src/main/java/com/lateapex/collie/ui/MainViewModel.kt](android/app/src/main/java/com/lateapex/collie/ui/MainViewModel.kt) | Dashboard lifecycle, polling, scope persistence, and saved-copy publication |
| C09 | [android/app/src/main/java/com/lateapex/collie/domain/PollingBackoff.kt](android/app/src/main/java/com/lateapex/collie/domain/PollingBackoff.kt) | Bounded exponential read backoff |
| C10 | [android/app/src/main/java/com/lateapex/collie/ui/MainActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/MainActivity.kt) | Native dashboard, host/session sheets, All sessions |
| C11 | [bridge/sessions.ts](bridge/sessions.ts) | Runtime registry, session selection, widened panes |
| C12 | [bridge/mux/herdr/sessions.ts](bridge/mux/herdr/sessions.ts) | Same-root local Herdr session discovery |
| C13 | [bridge/config.ts](bridge/config.ts), [docs/configure.md](docs/configure.md) | Multi-session default and documented exposure |
| C14 | [android/app/src/main/java/com/lateapex/collie/network/CollieApiClient.kt](android/app/src/main/java/com/lateapex/collie/network/CollieApiClient.kt) | Explicit connections, snapshot queries, actor tags, Origin, timeouts, retries, redirects |
| C15 | [android/app/src/main/java/com/lateapex/collie/network/WireModels.kt](android/app/src/main/java/com/lateapex/collie/network/WireModels.kt) | Snapshot, session, Crew server, and authority models |
| C16 | [android/app/src/main/java/com/lateapex/collie/data/OfflineContentStore.kt](android/app/src/main/java/com/lateapex/collie/data/OfflineContentStore.kt) | Owner-bound saved content, drafts, expiry, and clear revisions |
| C17 | [android/app/src/main/java/com/lateapex/collie/data/RetainedReadDatabase.kt](android/app/src/main/java/com/lateapex/collie/data/RetainedReadDatabase.kt) | Bounded encrypted records, no-backup storage, wipe intents |
| C18 | [android/app/src/main/java/com/lateapex/collie/ui/NativePreferences.kt](android/app/src/main/java/com/lateapex/collie/ui/NativePreferences.kt) | Local settings, typeface provenance, drafts, targeted retirement |
| C19 | [android/README.md](android/README.md), [android/AGENT_AUTOMATION.md](android/AGENT_AUTOMATION.md) | Existing recovery/custody, supported surfaces, validation limits |
| C20 | [android/app/build.gradle.kts](android/app/build.gradle.kts) | Native stack, pinned dependencies, UnifiedPush, version/build setup |
| C21 | [android/app/src/main/java/com/lateapex/collie/notifications/NativePushRuntime.kt](android/app/src/main/java/com/lateapex/collie/notifications/NativePushRuntime.kt), [android/app/src/main/java/com/lateapex/collie/notifications/NativePushStore.kt](android/app/src/main/java/com/lateapex/collie/notifications/NativePushStore.kt) | Existing enrollment, ownership, delivery, sequence, and retirement integration |
| C22 | [android/app/src/main/java/com/lateapex/collie/notifications/NativePushTapActivity.kt](android/app/src/main/java/com/lateapex/collie/notifications/NativePushTapActivity.kt) | Current notification navigation and single-container dependency |
| C23 | [android/NATIVE_PUSH_CONTRACT.md](android/NATIVE_PUSH_CONTRACT.md), [bridge/server.ts](bridge/server.ts) | Prepared contract versus current native-push route presence |
| C24 | [ARCHITECTURE.md](ARCHITECTURE.md), [CREW_PROTOCOL.md](CREW_PROTOCOL.md) | Mux/Crew seams and host/session view dimensions |
| C25 | [.adr/0011-the-pack-protocol-is-the-mux-driver-seam.md](.adr/0011-the-pack-protocol-is-the-mux-driver-seam.md) | No cross-machine Herdr sockets; peer boundary is Collie |
| C26 | [android/app/src/main/java/com/lateapex/collie/network/OriginValidator.kt](android/app/src/main/java/com/lateapex/collie/network/OriginValidator.kt) | HTTPS base URL and optional mount validation |
| C27 | [android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt](android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt) | Bound encrypted proxy record and callback transaction identity |
| C28 | [android/app/src/main/java/com/lateapex/collie/ui/LinkImportActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/LinkImportActivity.kt), [android/app/src/main/java/com/lateapex/collie/ui/OpenLinkActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/OpenLinkActivity.kt) | External preview, callback, and import handoff ownership |
| C29 | [android/app/src/main/java/com/lateapex/collie/CollieApplication.kt](android/app/src/main/java/com/lateapex/collie/CollieApplication.kt) | Application startup, push resume, diagnostics, and typeface restorer |
| C30 | [android/app/src/main/java/com/lateapex/collie/ui/PaneAdapter.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneAdapter.kt) | Existing pane presentation and scoped selection |
| C31 | [android/app/src/main/java/com/lateapex/collie/ui/PaneActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneActivity.kt), [android/app/src/main/java/com/lateapex/collie/ui/PaneNavigationModels.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneNavigationModels.kt) | Pane actors, callback fences, tabs, and structural navigation |
| C32 | [android/app/src/main/AndroidManifest.xml](android/app/src/main/AndroidManifest.xml), [android/app/src/main/res/xml/data_extraction_rules.xml](android/app/src/main/res/xml/data_extraction_rules.xml) | Existing server-feature Activities, exported boundaries, backup rules |
| C33 | [ANDROID_NATIVE_IMPLEMENTATION_PLAN.md](ANDROID_NATIVE_IMPLEMENTATION_PLAN.md), [android/UPSTREAM_API_COMPATIBILITY.md](android/UPSTREAM_API_COMPATIBILITY.md) | Native implementation and compatibility references for follow-up implementation |
| C34 | [android/app/src/test/java/com/lateapex/collie](android/app/src/test/java/com/lateapex/collie) | Existing ownership, publication, proxy, notification, retention, and lifecycle test locations |
