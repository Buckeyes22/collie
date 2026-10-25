# Registry and projection contract (MS-006)

This foundation defines interfaces and a test-only in-memory reference. It does not activate a
production registry, encrypted persistence, migration, or a runtime manager. MS-011 and MS-012
implement those later boundaries.

`ServerRegistryStore` owns committed registry transactions. `registryRevision` orders complete
registry commits; `metadataRevision` protects local presentation edits; `credentialRevision`,
`credentialIncarnationId`, and exact `Connection` identity fence one server's credential. A field
patch never carries a copied credential. Updating either A's or B's metadata preserves A's exact
Connection and projected committed capture. An implementation must compare and commit the target
record under one transaction while retaining current unrelated records.

`ServerRegistryRecord.savedServer` retains the destination and local presentation metadata.
`activeConnection` (also exposed as nullable `connection`) is the only connection projected into
repository admission. With an active connection, it is the same object as the descriptor's
Connection. After retirement, the descriptor retains origin and device label with a null token;
active connection and incarnation are null. Record construction rejects an absent active
connection with a retained bearer or incarnation.

There are three distinct states:

| State | Saved record | Active connection | Incarnation | Read admission |
| --- | --- | --- | --- | --- |
| Paired/configured | Present | Present | Present | Existing repository gates apply |
| Supported legacy missing custody | Present | Original imported connection | Null | Refused until legitimate committed replacement |
| Active credential cleared | Present, bearer removed | Null | Null | Refused |

An unsupported `ConnectionStore.captureCommitted()` returning null is a fourth compatibility
condition, never a registry projection result. Reading or editing a legacy record does not mint an
incarnation. A legitimate non-null credential replacement commits a new incarnation; saving the
same active object retains its existing non-null incarnation, matching the current single-store
compatibility behavior. Credential revision still advances, so an earlier exact CAS cannot replay.

Every `ServerConnectionStore` has one immutable local server ID and normalized origin. It never
tracks dashboard selection. `captureCommitted`, `observeCommitted`, both compatibility CAS forms,
`save`, and `clear` work through the same server-bound exact atomic CAS. A failed conditional save
reports conflict; it never falls back to unconditional save or retries the mutation automatically.
Saving another origin is rejected. `clear` and CAS with a null replacement clear active credentials
while preserving the saved record, without manufacturing a tokenless active Connection or new
incarnation. A fresh pairing can replace the explicit absent credential witness for that record.

`remove` is separate: it removes the saved record conditionally on the exact credential witness.
The reference retains a process-local revision tombstone and forbids reuse of removed server IDs.
Adding the same URL requires a new ID. A stale witness cannot clear a successor or re-add a removed
record. Durable cleanup/tombstones remain MS-011 and later removal work; the fixture makes no
crash-recovery claim.

Captures and StateFlow value/replay read committed authority synchronously. Observer callbacks run
outside registry mutation locks, may re-enter the store, and cannot roll back a committed mutation
by throwing. The reference refreshes captures before publication and does not lend its notification
buffer as current authority. Production coalesced delivery and persistence failure tests remain
MS-012 work.

The contract tests cover unrelated metadata edits, stable object/capture identity, stale and
competing CAS, duplicate normalized origins, legacy missing incarnation, metadata retention and
bearer removal on clear, repository read refusal after clear, explicit removal, observer re-entry
and exceptions, and redacted capture diagnostics. The reference lives at
`android/app/src/test/java/com/lateapex/collie/multiserver/ContractServerRegistry.kt`.

## MS-011 production machinery (Waves 2–3 candidate)

`android/app/src/main/java/com/lateapex/collie/data/EncryptedServerRegistryStore.kt`
implements the registry contract behind a versioned encrypted envelope. Its constructor does not
import legacy state. `importLegacyIfNeeded` is explicit machinery; production startup activation
remains MS-027. The imported original URL, bearer, device label and nullable incarnation are
preserved. Passive import/read never allocates a missing incarnation; an explicit credential save
may establish one under the existing committed-store semantics.

Validated committed state is shared by store handles for the same process preference identity.
Android preference memory can change even when disk commit fails, so known failed memory values
are tracked separately and never become authority. Every full-envelope commit materializes its
migration marker. Successful commit followed by uncertain readback enters `RegistryRecoveryException`
recovery for every handle; new-process opening validates the persisted bytes again. Out-of-band
preference changes fail closed rather than being adopted as credentials.

The payload is bounded to 256 KiB ciphertext, with AES-GCM tag space reserved in the plaintext
limit; record count is 20 and retained removed-ID tombstones are bounded to 128. Exhaustion refuses
the transaction while preserving committed owners. Shared registry keys are not deleted on removal.
All preference domains remain excluded from backup/transfer by the existing manifest/extraction rules.

### Downgrade and recovery boundary

An old APK cannot read the new registry. A downgrade can require pairing again in that old APK.
The new implementation does not dual-write a selected credential to the legacy key and never
automatically restores legacy residue over a new-format marker, corruption or removed owner.
Keep corrupt bytes for deliberate recovery; do not clear the new format as a retry shortcut.
Legacy cleanup follows successful new commit and validated readback, using an exact snapshot CAS
outside registry locks. A concurrent legacy successor survives. Cleanup failure is retryable
without allocating another imported server. This machinery is locally tested separately from real
Android Keystore or physical-device upgrade behavior; neither device behavior nor startup cutover
is established by JVM tests.

Candidate verification and correction history are recorded under
`android/validation/multi-server-waves-2-3/`. MS-011 acceptance remains
pending its final combined tests and independent Sol correction review.

## MS-012 projection integration (candidate under review)

`android/app/src/main/java/com/lateapex/collie/data/RegistryServerConnectionStore.kt`
binds existing connection-store APIs to an immutable saved-server ID and normalized origin.
Authority reads reconcile against synchronous registry capture; delayed/reordered observer
notifications cannot become authority. Unchanged credentials keep exact projected witness and
committed-snapshot identity across either server's metadata edits. All conditional replacement
paths use the registry's atomic exact credential CAS.

Notifications are coalesced on a shared bounded publisher and delivered outside mutation locks.
A removed projection stays absent, including after the URL returns under another ID. Runtime
owners must close projections to release registry observation. Closed registration and construction
failure cleanup are independently reviewed and covered by passing production-backed tests.
MS-012 local implementation is independently accepted against the archived final41-test run.
MS-013 will conjunct synchronous committed capture with same-owner denial/control fences; it
must not turn projection observer timing into credential authority.

## MS-023 credential and notification publication ordering

Saved credential replacement, exact projection clears (including authoritative repository pairing
retirement), and removal enter `CredentialPublicationFence` before the committed registry backend.
The exact current witness is checked before pre-retirement work. The production push hook commits
that owner's enrollment tombstone and cancels its visible slots before credential commit. A push
retirement failure refuses the credential mutation. If credential persistence then fails, the prior
credential remains authoritative while push stays safely retired; retry never resurrects enrollment.
Metadata changes preserve credential authority and do not retire enrollment.

Final saved push display enters the same publication fence, then the encrypted push registry lock,
and checks the committed registry witness without entering a repository, coordinator, or runtime
admission lock. Final expiry is checked after waits. Pre-retirement hooks do not publish UI flows.
Registry observers run after leaving the backend and publication locks; callers can still hold
repository admission, so runtime reconciliation must be queued rather than synchronously disposing
sibling lanes from that observer.

Binding retirement retains exact binding ID/revision provenance in each visible notification.
Cancellation inspects and cancels that original binding under the publication fence before the source
outbox is acknowledged. A same-instance successor registration/binding remains enrolled and visible.
Binding-only retirement never unregisters an instance that could already hold a successor binding.
