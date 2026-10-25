# 0106: Direct Android servers keep owner and lane identity

- **Status:** Accepted for the user-approved Waves 0–1 foundation
- **Date:** 2026-10-18
- **Trail:** The [user-approved multi-server execution request](../android/MULTI_SERVER_WAVES_0_1_PROMPT.md) chooses several independent Collie HTTPS servers and rejects a global selected-connection swap as the implementation road. Reaches the [design spec](../android/MULTI_SERVER_DESIGN_SPEC.md) and [implementation plan](../android/MULTI_SERVER_IMPLEMENTATION_PLAN.md).
- **Relates to:** [ADR 0086](./0086-reads-need-the-pairing-token.md), [ADR 0096](./0096-control-authority-is-scoped-and-positive.md), [ADR 0105](./0105-offline-content-is-encrypted-display-custody.md).

## Context

The Android client currently composes one encrypted `ConnectionStore` and one `CollieRepository`. The repository combines connection admission with selected scope and subject, navigation generations, read jobs, retained content and cleanup callbacks. Replacing its current connection when the operator picks another server would run credential-change retirement and could erase proxy state or retained content. A list of URLs over the same mutable repository would leave delayed work, Activities, notifications and restored navigation attached to whichever server became current later.

The approved design adds independent direct Collie HTTPS connections while retaining Crew host and local multiplexer session as dimensions inside each connection. Its spec is the behavior authority: §§4, 6.3–6.4 and 10. This record resolves the identity and transition rules those sections require without changing their feature scope.

## Decision

### Identity layers

Keep these identities distinct:

| Identity | Lifetime and meaning | It is not |
| --- | --- | --- |
| `ServerId` | Random opaque local ID for one saved-server record; stable through rename, reorder, pause/resume and re-pair at the same validated base URL | A URL, friendly name, pairing/device label, credential, Crew host, session or pane ID |
| Normalized base URL | Validated HTTPS destination, including its optional mount; duplicate detection and network routing boundary | A stable local record ID or proof that two routes are equivalent |
| `Connection.label` | Existing device/pairing label with its current validation and server-side meaning | The new user-editable friendly server name |
| Server name/metadata | Local presentation and monitoring fields, such as name, color, order and paused state | Credential authority or a reason to invalidate a live actor |
| Credential incarnation | Opaque durable identity of one committed credential instance for one `ServerId`; replaced on successful credential replacement/re-pair and never inferred from display fields | Registry revision, metadata revision, URL alone or a process generation |
| Lane ID | Opaque process-local identity for one independent execution/navigation context belonging to a saved server | Durable owner identity, navigation counter, selection, or something serialized as restored authority |
| Host/session/subject/pane/workspace | Existing inner Collie/Crew/local navigation dimensions | A direct server identity |

A different validated base URL is a new saved-server record. Remove-and-add allocates a new `ServerId`, even at the same URL. A same-URL re-pair retains the `ServerId` and commits a new credential incarnation. The local friendly name may equal another server's name; the picker disambiguates with validated host/mount detail. Do not infer equivalence between DNS names, mounts, direct routes and Crew routes.

Keep `ServerId` outside `Scope`, `PaneAddress`, API parameters and server response models. Use typed keys or canonical length-framed serialization for compound local keys; never use an ambiguous delimiter join of user-controlled fields. A destination ID is only a lookup key. A resolved committed record and a fresh admitted actor are still required for reads or writes.

### Revisions and witness semantics

Maintain three separate notions of change:

1. A registry revision orders durable registry transactions and observer publication.
2. A record metadata revision orders edits to one record's local name, color, display order and monitoring preference.
3. A credential incarnation/witness identifies the committed connection and its authority. Credential replacement or removal changes it; metadata edits do not.

A registry-wide revision is not an actor's validity condition. Rename or reorder of B must not invalidate A's committed witness. Registry mutation APIs update only their intended fields against the latest committed record. Metadata updates cannot write a stale copied credential over a newer one; credential compare-and-set cannot reject an otherwise current A solely because B changed. Removal/replacement compares an exact record ID and committed credential witness atomically. There is no check-then-save fallback. Re-adding a removed endpoint gets a new ID/incarnation, so an old witness cannot clear or authorize it.

### Selection and transition table

Outer dashboard selection is local UI state, stored separately from credential records. Selecting a server changes what the dashboard displays and which destination a new user action starts from. It does not save/replace credentials, clear records, rotate incarnation, issue remote pairing/revocation, or broadcast credential retirement. Switching a visible lane may end that lane's view-bound actor through normal navigation/lifecycle rules; it does not end another lane for the same owner.

| Event | Record and credential effect | Lane/runtime effect | Cleanup scope |
| --- | --- | --- | --- |
| Select server B / return to All servers | No record or credential change | Outer selection changes. Existing lane state is not relabeled as B; a newly opened destination resolves B explicitly | No owner retirement. Screen destruction may dispose only its own lane resources |
| Rename, recolor or reorder A | Metadata revision only; preserve `ServerId`, `Connection` and credential incarnation | Existing actors and runtime remain valid | No credential or content cleanup |
| Pause/resume monitoring A | Metadata/demand preference only | Start/stop A's overview demand; an explicitly opened screen can still read under its own lane | Cancel only A's automatic overview reads |
| Re-pair A at the same normalized URL | Commit replacement credentials under same `ServerId` with a fresh incarnation; do not make the new incarnation equal to the old | Fence old-owner admission; rebuild only the A runtime after committed state is visible | Old A incarnation is owner-wide retired across all A lanes; B is untouched |
| Authoritative pairing rejection for A | Preserve the distinction between rejected pairing and ambiguous gateway/proxy refusal; only existing authoritative provenance may retire credentials | Close/freeze admission for every affected A lane before another A dispatch | Owner-wide event; ambiguous refusal freezes A access without deleting credentials |
| Remove A | Durably record removal/tombstone before reporting removal or running cleanup; old `ServerId` is never reused | Close A admission and dispose only A runtimes/lanes after commit | Owner-wide A cleanup and exact-lane acknowledgements; never B or a same-name re-add |
| Change interactive scope/subject in A | No registry, credential or durable owner change | Advance only that lane's navigation/subject generations | Lane-local content and publication cleanup only |
| Replace/select saved copy in A | No credential mutation | Lane-local display-state change; does not create a new read/control actor | Affected lane only; never broadcast credential retirement |

### Owner and lane retirement

Durable owner identity is the saved `ServerId` plus its committed credential incarnation (or the explicit legacy-missing state below). Live actor identity adds a process-local lane ID and the lane's own connection/navigation/subject generations. Two lanes may have identical numeric generations and the same durable owner; lane identity still makes their actors and cleanup distinct.

Owner-wide denial, credential replacement, removal and control-authority retirement close admission for every lane under that owner. Scope/subject changes and view-local saved-copy transitions retire only the originating lane. A lane-local `SCOPE_CHANGED` event is never promoted to global credential retirement.

An owner transition is serialized with admission against its exact committed witness. A replacement/removal becomes authoritative only when the durable transaction commits; the committed witness check must make the old owner inadmissible at that boundary. Then publish the owner-wide closure/retirement event, cancel locally owned reads, and perform view cleanup and acknowledgements outside mutation locks. Cleanup ACKs echo the exact owner, lane and retirement event/lease they handled; an old lane cannot ACK a successor incarnation or another lane's navigation event. Failed persistence does not report success or silently replace/revoke the committed record. A dispatched mutation remains an unknown outcome if its reply is lost or local work is cancelled; disposal/selection never means that it was undone or authorizes a retry.

### Proxy binding and publication

Shared proxy binding validity belongs to the durable owner and the proxy binding's own committed revision. A lane's permission to publish UI or callback results is a separate lease carrying that lane ID and its local generations. Validate lane generations only within that lane; never compare navigation counters from unrelated lanes as a shared sequence. Owner-wide proxy retirement fans out to every affected lane. A stale lane publication/cleanup acknowledgement cannot invalidate a valid binding or acknowledge a new lane's lease. MS-007 therefore keeps live proxy publication versions and unique lease IDs in memory per `LaneId`. Capturing a sibling lane does not order its navigation counter against the binding's copied stamp or adopt that stamp. A same-lane navigation change invalidates that lane's publication lease. View-local cleanup cannot remove the shared binding and cannot clear a sibling transaction. Binding/transaction commits retain the existing exact durable revision CAS; full owner-indexed proxy storage and the shared admission coordinator remain MS-014/MS-013.

### Legacy fields and restoration

Migration assigns a stable `ServerId` to the exact imported legacy record, but preserves an absent credential incarnation as absent. Represent it as a legacy-missing state, never as a UUID, zero revision, URL-derived incarnation or wildcard that matches any later credential. Preserve the exact old connection and existing admission behavior. Existing durable content or operations may attach only through the pre-existing exact owner evidence and a unique migration mapping; records whose owner cannot be proven remain unavailable/inert under their current expiry/retirement policy. A later successful re-pair commits a real new incarnation and cannot inherit ambiguous legacy authority.

Live `LaneId` values have reference identity, no parser and no serializer. Never persist or restore them in credentials, durable recovery records, Activity bundles or navigation envelopes. Encrypted copied-content custody may persist an **inert publication provenance stamp** alongside its existing process and numeric generation facts. This is an explicit refinement of the original blanket ban on persisted lane-derived facts: durable feature journals deserialize custody before cleanup, so an unstamped numeric tuple cannot distinguish two copies made by sibling lanes. The stamp permits only exact copied-content cleanup matching; it cannot become a `LaneId`, resolve a destination, admit a read/control actor, or acknowledge a new live lease. A missing stamp is the old single-lane compatibility state, never a wildcard matching a newly allocated lane. Owner-wide durable cleanup still uses the exact existing credential owner/incarnation, and a missing incarnation never gains cross-process authority. A restored Activity resolves its persisted `ServerId` and target against committed state, then allocates a new lane and fresh actor. Legacy state with no lane field therefore means “no prior live lane to restore,” not “use the selected lane.” A server-owned destination without a known ID is refused; no fallback to current selection is added for compatibility. Selection state can be restored independently, but it cannot repair an incomplete destination.

## Consequences

MS-005 uses `ServerId` and owner-wrapped destinations without changing wire models. MS-006 separates registry, metadata and credential witnesses and performs record-local CAS. MS-007 adds lane identity to live actor, publication and retirement routing. MS-009 serializes only local IDs and target fields, then re-resolves on restoration. These foundations do not activate multiple production connections or implement encrypted registry storage.

Metadata edits require field-specific transactions rather than a whole-registry stale-value save. Runtime coordination must serialize a committed owner transition with new admission and dispatch preflight. A saved-screen restoration can fail when its owner is gone, and legacy records with no credential incarnation do not gain new authority from migration. Those are deliberate costs of retaining exact ownership. Revisit this decision only with a design that preserves these identity boundaries and atomic retirement guarantees.
