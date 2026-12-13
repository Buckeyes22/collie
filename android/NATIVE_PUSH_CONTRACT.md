# Native push payload contract

The bridge and Android share the version 1 payload format. The decoder validates the
message. Registration, delivery and notification display are separate runtime steps.

## Current implementation

- The [bridge registration store](../bridge/native-push.ts) persists registrations,
  signs payloads and retries deferred delivery. The [ntfy provider](../bridge/native-push-provider.ts)
  uses the operator's self-hosted ntfy origin. The bridge enables this integration when
  `COLLIE_NATIVE_PUSH_ORIGIN` is configured. Browser Web Push remains separate.
- The [Android runtime](app/src/main/java/com/lateapex/collie/notifications/NativePushRuntime.kt)
  registers through UnifiedPush. In server Settings, **Background notifications** offers
  separate controls for each paired server. Android permission and an available distributor
  are required. When the channel is missing or app notifications are disabled, the settings
  shortcut opens app notification settings.
- The [bridge decoder](../bridge/native-push-contract.ts) and
  [Android decoder](app/src/main/java/com/lateapex/collie/notifications/NativePushPayload.kt)
  share a [fixture corpus](app/src/test/resources/native-push-v1.fixtures.json).
  Both reject unknown payload and target fields.

The decoder requires the caller to supply the expected `registrationId`, current time in epoch
milliseconds, and the last accepted sequence for that registration and slot. The caller must treat
the supplied registration ID as trusted local context. The decoder checks the incoming identifier,
expiry, and sequence against those values; it does not authenticate the provider, store the
high-water sequence, or create a notification. Provider authentication at the transport boundary
is indispensable and must happen before decoding. Matching the payload's `registrationId` to a
trusted local ID is a binding check, not authentication.

## Version 1 fields

Every payload has exactly these required fields. Unknown fields are rejected.

| Field | Type and rule |
| --- | --- |
| `schemaVersion` | Integer exactly `1`. |
| `registrationId` | Opaque-format identifier matching `[A-Za-z0-9_-]{1,128}`; must equal the caller-supplied expected ID. |
| `slot` | Per-notification-stream identifier matching `[A-Za-z0-9_-]{1,128}`. |
| `sequence` | Positive safe integer, strictly greater than the caller-supplied last sequence for this registration and slot. |
| `expiresAt` | Future safe integer Unix time in milliseconds; it must be greater than `nowMs` and no more than 24 hours after it. |
| `kind` | Exactly `blocked`, `done`, `update`, or `clear`. |

The entire UTF-8 JSON payload is limited to 4096 bytes. Kotlin also rejects strings longer than
4096 UTF-16 code units before allocating the UTF-8 byte copy, then enforces the byte limit. Text
field limits use the string length reported by JavaScript and Kotlin (UTF-16 code units). Numeric
values must be integral safe integers no greater than `9007199254740991`. The receiver's `nowMs`
and `lastSequence` inputs must also be nonnegative safe integers.

For `blocked`, `done`, and `update`, the payload also requires `title`, `body`, and `target`.
`title` is nonblank text of at most 160 characters; `body` is nonblank text of at most 512
characters. Neither may contain C0 control characters or DEL. `renotify` is an optional Boolean;
when absent, both decoders normalize it to `false`.

For `clear`, `title`, `body`, `renotify`, and `target` must all be absent. The decoder only returns
the validated clear; it does not persist it. Future integration must persist the monotonic sequence
high-water mark server-side for each `(registrationId, slot)` across restarts. The receiver must
also persist slot state and keep a clear tombstone until that registration is retired, so a delayed
older notification cannot resurrect a cleared slot after process restart.

## Targets

Targets are internal Collie navigation identities. They have no URL or executable command field.
Unknown target fields are rejected.

| Notification kind | Allowed target |
| --- | --- |
| `blocked`, `done` | `{"screen":"home"}` with optional `host` and `session`, or `{"screen":"pane","paneId":"…"}` with optional `host` and `session`. |
| `update` | Exactly `{"screen":"updates"}`. |
| `clear` | No target. |

`paneId` is required for a `pane` target and forbidden for `home`. `host`, `session`, and `paneId`
must be nonblank text of at most 256 characters and contain no C0 control characters or DEL.
Scope values identify a Collie host/session; they are not origins. An update target accepts no scope
or additional fields.

The payload has no field for an origin, provider credential, bearer token, pairing code, or command.
Targets encode Collie screen and scope identity, not an external URL; an external destination
cannot be supplied through a target.

## Registration and delivery requirements

- Registration must be authorized as the paired device that owns it. The transport boundary must
  authenticate delivery before the decoder runs; a matching `registrationId` alone is not proof.
- The server should mint an opaque registration generation ID for the installation. That ID is a
  routing/version identifier, not a secret or credential. Store it with that paired device's
  registration state.
- Replacing an installation's registration should replace only that installation on the paired
  device. It must not replace registrations belonging to another paired device.
- Revoking the paired device, unpairing it, or disconnecting it must suppress future delivery and
  clear its registration state.
- Native provider records and delivery must be additive to the existing browser Web Push flow; keep
  existing Web Push subscriptions and behavior intact.
- Persist and compare each `(registrationId, slot)` sequence high-water mark. A `clear` advances the
  server-side monotonic sequence across restarts. The receiver retains its slot tombstone until
  that registration is retired. Expired, duplicate, and out-of-order payloads must not be acted on.
- A notification tap may navigate to the decoded Collie target only. It never grants device-write
  authority or triggers a terminal command.

Android omits the title and body from the payload's `toString()` to avoid exposing display text
in incidental logs. See the [journey audit](acceptance/2026-12-13-journeys.md) for the
distinction between local signature and routing tests and live distributor delivery.

## Original decoder checks

The bridge and Android tests consume the same 48-case fixture file. It covers accepted targets,
expiry, duplicates, reordering, field limits, Unicode whitespace and prohibited fields. Separate
tests reject malformed JSON, oversized input and invalid receiver context.

Validation passed 49 Bun contract tests and 3 Android JUnit tests, including the shared corpus.
The Kotlin tests used the cached Kotlin 2.0.21 compiler and JUnit directly because Gradle could
not start its local daemon socket in this session. These results establish decoder behavior;
they did not exercise a device or a live distributor.
