# Multi-server fixture support

MS-003 adds JVM test support under
`android/app/src/test/java/com/lateapex/collie/multiserver/`.
The fixtures use generated localhost TLS certificates and disposable `MockWebServer` instances;
they do not contact a real service or contain production credentials.

`MultiEndpointHttpsFixture` supplies two independent HTTPS origins with distinct mount paths,
bearer tokens, response markers, build IDs, and capability sets. The default endpoints deliberately
expose different real `BridgeConfigResponse.control.capabilities` flags through `configResponse`,
with explicit false values for features available only on the sibling. The production API parser
test verifies those owner-specific flags and their exact config-request destination; unknown
fixture-only JSON fields do not stand in for capability evidence. The endpoints deliberately
share the same pane and session IDs. Each endpoint records its own requests, so a test can assert
which origin received a request and that the other endpoint received none. Its helpers create
success, gateway-denial, pairing-denial, held-response, and dropped-mutation-reply behavior. The
dropped reply closes the response socket after the server accepts the request; fixture clients have
automatic retries disabled.

`DeterministicGate` holds MockWebServer or worker-thread callbacks until the test releases a latch.
`CoroutineGate` does the same for coroutine tasks through `CompletableDeferred`. Both expose entry
signals so tests can prove a task reached the boundary before asserting that it remains held; no
sleep is needed. Keep waits bounded so a failed assertion cannot strand a test worker.

`FaultInjectingSecretCipher` consumes one requested encrypt/decrypt fault. `PersistenceFaults`
provides named durable-operation checkpoints, and `MigrationCrashPoints` provides before-commit,
after-commit, and before-legacy-cleanup crash boundaries. These helpers are intentionally seams for
future storage and migration tests: the owning storage transaction calls `checkpoint` at the exact
boundary it wants to exercise, and tests then reopen the real test store to inspect the durable
state. They do not claim that future migration transactions have already been implemented.

`FixtureCoroutineTime` wraps the repository's pinned `TestCoroutineScheduler`; advance it explicitly
and run current tasks to control coroutine time. `FixtureClockScheduler` offers a small ordered
callback scheduler for consumers that accept a clock/scheduling seam. Use these instead of wall
clock sleeps or `Thread.sleep` in multi-server tests.

The fixture helper tests are in
`MultiServerFixtureSupportTest`. The targeted Gradle filter is
`--tests com.lateapex.collie.multiserver.MultiServerFixtureSupportTest`. The suite checks HTTPS
routing and identity, held response release, a single accepted mutation with a lost reply, distinct
gateway and pairing evidence, explicit coroutine/clock advancement, one-shot persistence and
migration faults, and one-shot cipher failures. Existing `ProxyHttpsFixture` and committed-store
tests remain the reference patterns for proxy HTTPS setup and durable-witness/failure assertions.
