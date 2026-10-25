# Repository disposal contract (MS-008)

`CollieRepository` is a lane-owned resource and implements `AutoCloseable`. Calling `dispose()` or
`close()` retires that repository once. The operation is idempotent and local to its `LaneId`.
It closes the constructor's committed-connection observation and every feature observation returned
by `onCommittedConnectionChanged`, cancels repository-admitted reads and probes, completes shared
refresh waiters with a stale-scope result, clears pane cache and transient scope/device authorization,
and prevents further admission. Callers must discard the repository after disposal.

Disposal publishes one `SCOPE_CHANGED` retirement carrying the retiring lane identity. Feature
listeners receive this event outside repository locks so their lane-local image, draft, and copied
read custody can release themselves. Its lane stamp cannot retire another repository's custody.
Disposal does not clear or retire the shared connection store, credentials, owner-wide offline content,
or another repository's listeners and jobs. Cleanup is best-effort across all owned handles; the
internal `disposalComplete` flag is true only when all registered cleanup callbacks and handles close
successfully.

Reads admitted by `withConnectionOfTarget` (including device-owned reads), probes, and repository
refresh waiters belong to this lane and may be canceled or completed when it closes. A late result
must still pass the ordinary current-actor check before publication, even when a transport ignores
cancellation.

Writes and pairing calls are never added to the repository's cancellable read-job set. Disposal
refuses new dispatch and prevents a late pairing result from committing local connection state. A
write already dispatched is not treated as undone or retried; callers receive the existing
conservative stale-scope result if its reply arrives after retirement. Existing durable mutation
receipts and exact unknown outcomes remain available for recovery. Bounded local receipt custody
acknowledgements are serialized against disposal; finalization that preserves an already-dispatched
write's unknown outcome remains allowed.

The deterministic checks live in
`android/app/src/test/java/com/lateapex/collie/data/RepositoryDisposalTest.kt`.
They cover repeated close and observer release, lane-local retirement with a shared credential,
cancellation-resistant late read publication, and one dispatched pairing request whose delayed reply
cannot commit or trigger a retry. Gradle validation is run by the coordinating agent.

## MS-013 shared-owner cleanup refinement

Successful disposal remains idempotent and lane-local. An incomplete disposal can be explicitly
retried; concurrent/reentrant attempts are serialized by a callback-free atomic guard. A local
SCOPE_CHANGED cleanup never substitutes for an earlier original owner-wide obligation. The
repository retains and retries exact original cleanup (including refusal provenance), and the
coordinator retains every original pending batch across overlaps and successor adoption.
Boolean persistence failure also blocks ACK. Registration closes only after every original
obligation for that lane is acknowledged. Successful disposal releases its saved listener snapshot;
failed cleanup retains only the original retry custody. No dispatched mutation is retried/undone.

Production encrypted registry/projection/repository/HTTPS and affected historical regressions
pass in the49-test MS013 acceptance run, independently reviewed by a different Sol from the
corrector. Evidence: `android/validation/multi-server-waves-2-3/ms013-passing/summary.json`.

## Waves 2–3 indexed identity and push retirement

MS-014 saved-owner callers carry the captured LaneOwner into retirement. Legacy
compatibility calls retire only the legacy slot; global encrypted-row enumeration
is not required for normal legacy or owner-qualified observation/retirement. Initial
observer failure rolls back registration. Binding retirement identities include the
exact original server ID and credential incarnation for saved records, or both
absent for legacy; exact ACK never routes an ownerless event to a saved owner.

MS-016 keeps tombstones and historical registration reservations after retirement.
Slot replay ledgers are archived per registration ID. Fresh registration IDs may
start at zero as the existing bridge does; returning to an old ID cannot lower its
archived ledger. Retirement cannot erase these ledgers or reservation history.
Capacity and commit failures refuse publication without dropping earlier history.

## MS-019 runtime ownership refinement

The factory owns all lane resources, including destination lanes and repositories already
externally disposed. Repository disposal must complete before releasing its original cleanup
observer handles, image loader and registry projection. Partial construction retains the same
objects in pending cleanup; failed teardown of one opened lane does not prevent sibling attempts.
Repeated manager close retries these original obligations. Registry notifications trigger a
fresh authoritative capture; callback payloads cannot replace newer authority.

The runtime repository receives a fixed captured-owner facade. The actual projection remains
available to transport, resolution and eventual cleanup, but any credential drift latches the
old repository absent: it cannot expose or adopt a successor. Metadata-only edits preserve the
existing runtime and lanes. A runtime has independent overview, interactive and background lanes;
the overview facade exposes explicit scoped reads without mutation methods.
