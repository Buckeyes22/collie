# Identity decisions for MS-005 through MS-009

Source of truth: [ADR 0106](.adr/0106-direct-android-servers-keep-owner-and-lane-identity.md). Behavior authority remains [android/MULTI_SERVER_DESIGN_SPEC.md](android/MULTI_SERVER_DESIGN_SPEC.md) §§4, 6.3–6.4, 10. No production multi-server behavior is enabled by this contract.

| Implementing item | Required contract |
| --- | --- |
| MS-005 | Opaque `ServerId`; separate friendly name from `Connection.label`; same validated URL re-pair retains ID, replacement rotates credential incarnation; a different URL and remove/add use new ID; wrap pane/workspace addresses without changing `Scope` or wire models. |
| MS-006 | Global registry revision is transaction order only; per-record metadata revision is separate from committed credential witness/incarnation. B metadata edits cannot invalidate A. Field writes merge against latest record; credential replace/remove are atomic record CAS. |
| MS-007 | Live actor, retirement event and publication lease carry an opaque process-local lane ID. Owner-wide fence fans out to all lanes. Scope/subject/saved-copy transitions remain lane-local. No cross-lane comparison of numeric navigation generations. Encrypted copied-content custody may retain an inert publication provenance stamp for exact cleanup only; it cannot restore a `LaneId` or confer admission. Missing provenance is never a wildcard for new lanes. |
| MS-008 | Disposal closes only observers/jobs/resources owned by that repository/lane. It cannot retire another lane or report an already-dispatched mutation as undone. |
| MS-009 | Persist local server ID plus existing target fields, not URL/token/actor/lane. Resolve against committed registry on every restored entry; unknown/removed IDs refuse rather than borrow outer selection. Allocate a fresh lane and actor after restoration. |
| Legacy compatibility | Assign a stable server ID to an imported record but preserve absent credential incarnation as absent. Do not synthesize an incarnation or lane. Durable records require exact unique legacy owner evidence; unmatched records stay inert/unavailable under existing policy. |

Retirement ordering: admission and the exact committed owner witness serialize replacement/removal; durable state commits before success is reported; owner-wide closure is published before local cancellation and cleanup ACK work; callbacks/ACKs run outside mutation locks and carry the exact owner, lane and event. A failed commit cannot be presented as a successful replacement/removal. Proxy binding validity is owner-scoped; publication permission is lane-scoped.
