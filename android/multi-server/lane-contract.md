# MS-007 lane identity and retirement routing

The architectural resolution is recorded in [.adr/0106-direct-android-servers-keep-owner-and-lane-identity.md](.adr/0106-direct-android-servers-keep-owner-and-lane-identity.md). This foundation introduces identity and routing contracts; it does not construct a multi-server runtime or activate owner coordination.

## Live actors and copied content

[android/app/src/main/java/com/lateapex/collie/data/LaneIdentity.kt](android/app/src/main/java/com/lateapex/collie/data/LaneIdentity.kt) defines a nonserializable, unparseable `LaneId`. Each repository allocates one before registering its committed-store observer. Contexts and request keys carry it; repository admission requires exact lane identity as well as all existing connection, committed-witness, generation, lead, subject and pending-transition checks. Offline selections also require the repository's provenance and current process, so equal numeric counters cannot install another lane's saved copy.

`ScopedCustodyVersion` remains durable copied-content ownership, with an optional inert `publicationLaneStamp`. A serialized copy retains its original stamp, allowing `affectsCustody` to distinguish same-owner, same-generation copies produced by two live lanes. Deserializing this field does not allocate a lane or actor. An omitted stamp remains null, and cannot match a newly allocated lane's nonnull stamp. The internal compatibility lane used by older manually constructed contexts has a null stamp; production repository contexts always use freshly allocated lanes.

`ScopedReadContext.publicationLease()` exports a nonauthorizing live routing snapshot only when an actual incarnation and original supported committed witness are present. The repository captures the server ID from its immutable connection projection when it creates the actor; callers cannot relabel an actor with another server ID. Callers must still validate the original actor before dispatch. The pre-registry single-store path and legacy missing incarnation export no lease.

## Retirement and acknowledgements

| Event | Routing |
| --- | --- |
| Scope, subject, saved-copy transition | Exact original lane and connection generation, up to its captured navigation generation |
| Access freeze, lead/control authority change | Owner-wide live routing; copied custody still requires matching process for temporary events |
| Credential replacement, pairing retirement, disconnect/removal | Exact durable owner/incarnation, independent of any lane's numeric counters |
| Legacy missing incarnation | Conservative same-process/original-connection routing; never cross-process authority |

`RetirementRoute.Owner` reaches every captured lease for the exact `ServerId` and incarnation. `RetirementRoute.Lane` never compares sibling counters. `LaneRetirementBatch` freezes the exact recipients, allocates a unique event ID and accepts an ACK only for that ID and the exact original lease. Duplicate, wrong-lane, old-event and successor-incarnation ACKs fail. A new lane/incarnation never joins a predecessor's pending batch.

MS-013 must atomically close owner admission at the committed witness transition, then snapshot these recipients and deliver cancellation/cleanup outside mutation locks. These contracts do not claim that one repository's access freeze already fences every other repository: production still constructs one repository. Existing repository pending cleanup remains lane-owned, and a delayed old-generation cleanup cannot clear a successor's admission fence.

## Proxy boundary

[android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt](android/app/src/main/java/com/lateapex/collie/data/ProxyIdentityStore.kt) tracks live publication versions and unique lease IDs per lane in memory. It compares generation counters only within that lane. Capturing a sibling with a smaller counter neither rejects that actor nor adopts its stamp onto the shared binding. The durable binding/transaction still uses the existing exact record-revision CAS.

View-local retirement invalidates only matching live publication leases, including a pending import into an empty store. It cannot remove a shared binding or clear a transaction copied from another lane. Advancing the lane that originally stamped the binding changes only its live lease, preserving sibling leases and the unchanged shared binding revision. Suspending an old presentation cannot invalidate its same-lane successor; recapturing an identical actor after suspension creates a new lease ID, so a retired lease never revives. Owner-wide retirement routes to all matching live leases regardless of sibling generation counters and retains durable binding-retirement acknowledgement behavior. Temporary owner-wide copied-custody retirement still requires the original process. Coordinator default actor checks now include lane identity.

Full owner-indexed proxy persistence and owner-level admission orchestration remain MS-014 and MS-013. They must integrate these contracts without weakening the current single-owner persistence, transport and one-shot mutation checks.

## Evidence

The coordinator owns Gradle execution and records actual outcomes in [android/MULTI_SERVER_EXECUTION_STATUS.md](android/MULTI_SERVER_EXECUTION_STATUS.md). Targeted suites:

- `com.lateapex.collie.multiserver.LaneIdentityContractTest`: real repositories over a shared committed registry projection and TLS fixtures; equal numeric actor rejection; zero dispatch for sibling actor; held response/publication race; durable stamp round-trip; saved-copy isolation; owner fan-out; exact event/lane/incarnation ACKs; held old cleanup with admitted successor; legacy missing-incarnation refusal.
- `com.lateapex.collie.auth.ProxyLanePublicationTest`: actual encrypted proxy store and coordinator; alternating large/small counters; unchanged binding on sibling capture; local cleanup preserves sibling transaction; owner retirement; stale presentation ACK; retired lease never revives; default coordinator lane rejection.
- Existing `OwnedProxyRetirementJoinTest`, `AgentAutomationCustodyTest`, `CollieRepositoryTest` and `OwnedRetirementBoundaryTest` remain regression evidence for copied custody, committed owner transitions and mutation safety.

These are local source/JVM tests with controlled TLS services. They do not constitute executed device tests or live identity-provider acceptance.

## MS-013 production shared admission

`android/app/src/main/java/com/lateapex/collie/data/OwnerAdmissionCoordinator.kt`
now conjuncts exact synchronous committed ServerId/Connection reference/incarnation with shared
owner admission. Local navigation generations remain lane-owned; no context epoch or durable
LaneId was added. Registration precedes capture, and close/capture serialize. Genuine denial,
proxy freeze and control changes close original-owner admission before callbacks; authoritative
pairing denial closes before credential persistence, including a persistence failure. Ordinary
network/unsupported failure remains local.

Callbacks/cancellation/cleanup/ACK run outside originating repository, coordinator and registry
locks. Every original close batch remains pending until its exact event and original lane lease
ACK; a newer batch cannot erase failed or unstarted original cleanup. Predecessor cleanup history
is separate from successor admission. Temporary read reopening waits for all required original
ACKs; writes/sensitive reads still need fresh local authorization. Permanent retirement does not
reopen old authority. Shared control baseline includes lanes without prior local observations.

Sanitized original status/source/factor/code survive delivery; response messages/bodies do not.
Final local evidence/review: `android/validation/multi-server-waves-2-3/ms013-passing/`.
Runtime factory/composition remains MS-019; optional legacy construction behavior is preserved.

## MS-019 concrete composition boundary

Factory composition now supplies the shared coordinator to each saved-server repository and
qualifies automation/handoff cleanup with the original event's inert SavedServerCustodyRoute.
A missing route remains legacy-only. Temporary owner closure delivers every original lane event;
all original per-lane fences must persist before ACK/reopening. A broad persistent owner fence
for temporary closure would incorrectly block newly admitted same-process actors and is not used.
The actual-runtime test covers different A1/A2 counters, late original A2 rejection and fresh
advanced-navigation recovery after all original deliveries.

Shared phone image decode/resident/cache accounting includes the legacy runtime and saved
lanes. Closing a loader cannot release resident bytes still held by a view lease; charge ends
with physical recycle. Local LRU policy remains intact before aggregate cache admission.
The legacy AppContainer aliases retain the actual EncryptedConnectionStore through the common
factory. There is no synthetic legacy ServerId, token mirroring, startup import or selected-server
credential swap. Saved registry composition is available for later explicit consumer migrations.
