# Navigation and restoration conversion checkpoint

**Source audit:** 2026-10-19, Waves 4–5. **G4 local consumer closure accepted for run25; MS-027 startup import is still dormant at that candidate.**

Production Activity callers now use the accepted MS-009 address contract and the retained lane helper in [android/app/src/main/java/com/lateapex/collie/ui/ActivityServerDestination.kt](android/app/src/main/java/com/lateapex/collie/ui/ActivityServerDestination.kt). The per-file/source-hash/manifest dispositions and open corrections are recorded in [android/multi-server/consumer-inventory.json](android/multi-server/consumer-inventory.json). Each ledger row now links the matching run25 frozen source, full executed test/build evidence and independent G4 acceptance; physical/live evidence remains separate.

A saved entry resolves its exact committed ID/incarnation and full inner target before work. The retained ViewModel exposes the repository, image loader and proxy coordinator from that same factory-owned lane across configuration. Child routes carry the captured owner/incarnation, while each saved child obtains independent fresh read authority. A refused explicit envelope never falls back to selection or legacy.

Temporary pre-cutover compatibility pins the actual legacy Connection/incarnation and one task's shared lane; another legacy task refuses. Process-only legacy destination witnesses survive configuration but cannot restore authority after process loss or credential replacement. Exact local pairing CAS permits a deliberately witnessed fresh legacy successor Activity; it does not make the old Activity adopt successor credentials. MS-027 must use a durable cutover marker, and MS-031 must remove this compatibility.

Cross-lane Files source handoff consumes the original one-shot proof, verifies the original source actor before/after, and admits a fresh child actor only for the same saved ID/actual Connection/incarnation/scope/target. Proxy callback routing instead retains the transaction's original actor/repository/coordinator and independent lane lease; a newly created callback actor cannot inherit that transaction. Missing original process session safely refuses.

The spec's §10.1 envelope is implemented as a versioned `Bundle` codec in
[android/app/src/main/java/com/lateapex/collie/ui/ServerNavigationEnvelope.kt](android/app/src/main/java/com/lateapex/collie/ui/ServerNavigationEnvelope.kt).
It serializes a canonical `ServerId`, an allow-listed target kind, existing `Scope` dimensions,
optional subject/workspace/tab/resource IDs, optional original credential incarnation for exact
recovery, and optional structural dashboard return selection/position. It contains no `Connection`,
URL, bearer, actor, screen content, or lane ID. Target values are bounded local IDs or paths; URL
schemes are rejected. The decoded destination is only an address to resolve again. It never grants
read/write authority or creates a lane.

## Registry lookup and refusal

Production resolution accepts `ServerRegistryStore.find(ServerId)`, whose contract returns only
committed records. `ServerRegistryRecord.activeConnection` is the current-credential routability
witness. The small record lookup is inert routing evidence; it is not a runtime, projection,
connection actor, or permission object. A caller must obtain a fresh runtime and actor after
resolution, and existing transport/repository admission remains responsible for the final check.

The codec rejects absent/malformed envelopes, unsupported versions, noncanonical IDs, malformed
target fields, and missing recovery witnesses. Lookup refuses unknown/removed IDs, a record whose
returned ID does not equal the requested ID, a cleared record with no current credential, and any
present expected incarnation that differs from the committed record (including a current null
incarnation). An absent expected incarnation means **address-only restoration**; it is never a
wildcard and does not resume operation recovery. Recovery mode requires a non-null original
incarnation and then still only yields an inert address. A legacy record with a real saved
connection but missing incarnation can be located for a display-only address; it acquires no new
recovery or write authority. A record whose `activeConnection` is null is refused by envelope
resolution, even if its metadata row remains visible in server management; management may still
show that row as unavailable without opening a server-owned destination.

Proxy callback and notification-tap targets require an original incarnation in the envelope.
`ProxySignInActivity` still consumes its one-shot callback handoff and stored pending transaction;
the OAuth code, verifier and token remain outside the envelope. `NativePushTapActivity` first
validates the exact local registration and sequence, then routes using the enrollment's server ID
and incarnation. A stale callback/tap is refused after replacement or removal.

## Return and simultaneous-task behavior

`DashboardReturn` stores the structural selection (`AllServers` or one exact `ServerId`) plus a
nonnegative list position. It preserves the dashboard that launched a child screen, not an actor.
The accepted contract restores that selection and scroll position only after its screen context is resolved; this does not assert that the later picker/AllServers UI is implemented. If the
return server has been removed, resolution falls back to `AllServers` at position zero; a
same-named replacement is never substituted. Server details/settings return within their exact
server unless an explicit outer-navigation action changes selection.

Each independently opened saved screen/task receives its own disposable lane from the runtime
coordinator. The envelope does not carry a lane, navigation generation, or shared mutable subject.
Two simultaneous panes for one server retain separate lane subjects even when they have equal
generation counters. A refused modern entry shows unavailable; temporary legacy tasks follow the separately fenced
compatibility policy above. No envelope serializes or restores a live lane.

## Historical Run25 Activity conversion inventory

This table preserves the Run25 conversion map for its 36 manifest Activities. Its legacy,
onboarding and pending-management descriptions apply to that historical candidate. The current
MS031 checkpoint below and the authority-aware JSON ledger describe later source; this table
does not establish current execution or final gate acceptance.

| Activity / source | Conversion path |
| --- | --- |
| `.notifications.NativePushTapActivity` — [android/app/src/main/java/com/lateapex/collie/notifications/NativePushTapActivity.kt](android/app/src/main/java/com/lateapex/collie/notifications/NativePushTapActivity.kt) | After exact enrollment/sequence validation, pane taps use `PUSH_TAP` with explicit saved ID/incarnation and payload scope/subject; update taps use typed `UPDATES` and open UpdatesActivity, home taps use `SERVER_HOME`. Fresh actor required before reads; stale/retired or malformed saved identity refuses with no legacy fallback. |
| `.ui.AndroidAppUpdatesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/AndroidAppUpdatesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/AndroidAppUpdatesActivity.kt) | App-global fixed-origin update flow; no server envelope. |
| `.ui.NativeNotificationsActivity` — [android/app/src/main/java/com/lateapex/collie/ui/NativeNotificationsActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/NativeNotificationsActivity.kt) | Provider/phone permission remains app-global. Current screen enumerates explicit saved rows and captures ID/incarnation for enable/disable and permission result; separate legacy row captures actual committed Connection/incarnation. It does not borrow selected-server credentials. |
| `.ui.DurableChatActivity` — [android/app/src/main/java/com/lateapex/collie/ui/DurableChatActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/DurableChatActivity.kt) | Use `PANE` with server ID, exact scope and pane subject. Recovery-only entry carries the original incarnation and `RECOVERY`; absent legacy incarnation remains inert/unrecoverable. Existing durable request journal remains the receipt authority. |
| `.ui.ProxySignInActivity` — [android/app/src/main/java/com/lateapex/collie/ui/ProxySignInActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/ProxySignInActivity.kt) | Consume `ProxyCallbackHandoff`'s opaque one-shot ID, then use `PROXY_CALLBACK` with exact server ID/incarnation from the stored pending transaction. Never serialize callback code, verifier, tokens, or transaction actor. |
| `.ui.LinkImportActivity` — [android/app/src/main/java/com/lateapex/collie/ui/LinkImportActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/LinkImportActivity.kt) | External links first become validated preview/import transactions. A known saved server may be selected explicitly; an unknown URL currently reaches an explicit unavailable Add-server handoff pending isolated MS-028 implementation. Never turn a URL into a server ID or use current selection to import/pair. |
| `.ui.OpenLinkActivity` — [android/app/src/main/java/com/lateapex/collie/ui/OpenLinkActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/OpenLinkActivity.kt) | Exported dispatcher validates branch first. Callback uses existing internal handoff; navigation/import uses its captured explicit destination; unknown external endpoint goes to preview. No arbitrary URI, token, or raw callback is copied into the server envelope. |
| `.ui.MainActivity` — [android/app/src/main/java/com/lateapex/collie/ui/MainActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/MainActivity.kt) | Current saved `SERVER_HOME` resolves exact owner/scope and child routes retain it. Paired legacy home is fixed task-owned; initially empty onboarding stays persistently read-inert and retains only setup presentation across recreation. Explicit health/pair commits require the original supported empty committed revision CAS, and child reentry requires the exact committed process witness. `DashboardSelection`/`DashboardReturn` are inert contracts; later picker/management and combined AllServers UI are not activated. |
| `.ui.PaneActivity` — [android/app/src/main/java/com/lateapex/collie/ui/PaneActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneActivity.kt) | `PANE`: server ID + existing host/session scope + pane subject. Attachment/picker callbacks keep original lane only in process memory; saved envelope contains no picker result or body. |
| `.ui.LayoutActivity` — [android/app/src/main/java/com/lateapex/collie/ui/LayoutActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/LayoutActivity.kt) | `LAYOUT`: server ID, pane subject and host/session scope. Pending structural mutation re-entry uses exact incarnation plus existing durable receipt, never the selected server. |
| `.ui.LayoutRecipesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/LayoutRecipesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/LayoutRecipesActivity.kt) | `LAYOUT`: explicit owner, pane subject and host/session scope. Recovery uses the exact original incarnation; plan/action content stays in the existing encrypted journal. |
| `.ui.HistoryActivity` — [android/app/src/main/java/com/lateapex/collie/ui/HistoryActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/HistoryActivity.kt) | `HISTORY`: explicit server + host/session + pane subject, with dashboard return envelope. |
| `.ui.PaneProcessesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/PaneProcessesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PaneProcessesActivity.kt) | `PANE_PROCESSES`: server + exact pane address; screen allocates its own lane. |
| `.ui.CacheWatchActivity` — [android/app/src/main/java/com/lateapex/collie/ui/CacheWatchActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/CacheWatchActivity.kt) | `PANE`: this Activity requires the exact pane subject plus its host/session scope. Observe only that lane/owner. |
| `.ui.AgentControlActivity` — [android/app/src/main/java/com/lateapex/collie/ui/AgentControlActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/AgentControlActivity.kt) | `AGENT`: server + scope + pane subject. Address restoration is display-only; each action acquires a fresh admitted actor and retains current write gates. |
| `.ui.WaitsActivity` — [android/app/src/main/java/com/lateapex/collie/ui/WaitsActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/WaitsActivity.kt) | Fresh `WAIT` carries explicit server/pane/scope and no wait ID because the screen creates a new wait. An optional existing wait ID is address-only recovery metadata; resuming/canceling still requires the durable wait record's exact owner and current actor. |
| `.ui.AgentIdentityActivity` — [android/app/src/main/java/com/lateapex/collie/ui/AgentIdentityActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/AgentIdentityActivity.kt) | `AGENT`: server + pane/scope; retain actor and occupant checks at fresh operation admission. |
| `.ui.AgentMetadataActivity` — [android/app/src/main/java/com/lateapex/collie/ui/AgentMetadataActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/AgentMetadataActivity.kt) | `AGENT` with pane subject or `WORKSPACE_METADATA` with workspace ID, plus host/session scope. Confirmation is lane-local ephemeral state, not serialized authority. |
| `.ui.AgentViewActivity` — [android/app/src/main/java/com/lateapex/collie/ui/AgentViewActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/AgentViewActivity.kt) | `AGENT`: explicit server and pane subject; re-fetch live view through a newly admitted actor. |
| `.ui.ChangesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/ChangesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/ChangesActivity.kt) | `CHANGES`: explicit server, scope and exactly one pane subject or workspace ID. Existing read-only repository/path policy remains intact. |
| `.ui.FilesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/FilesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/FilesActivity.kt) | `FILES`: server, scope, exactly one pane subject or workspace ID, and optional bounded relative path. No device file URI or file contents enter the envelope; existing device-read gate remains. |
| `.ui.SettingsActivity` — [android/app/src/main/java/com/lateapex/collie/ui/SettingsActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/SettingsActivity.kt) | Split route: phone preferences/typeface base settings are app-global; an action inspecting or changing one Collie server uses `SERVER_SETTINGS` and explicit ID. |
| `.ui.AgentCatalogActivity` — [android/app/src/main/java/com/lateapex/collie/ui/AgentCatalogActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/AgentCatalogActivity.kt) | `CATALOG`: explicit server ID. Catalog capability state is never unioned across servers. |
| `.ui.IntegrationsActivity` — [android/app/src/main/java/com/lateapex/collie/ui/IntegrationsActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/IntegrationsActivity.kt) | `INTEGRATIONS`: explicit server ID; action plan/confirmation captures the fresh actor separately. |
| `.ui.PluginsActivity` — [android/app/src/main/java/com/lateapex/collie/ui/PluginsActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PluginsActivity.kt) | `PLUGINS`: explicit server and the screen's host scope; inventory starts without a plugin ID. Each selected detail route carries the returned plugin ID separately. |
| `.ui.PluginDetailsActivity` — [android/app/src/main/java/com/lateapex/collie/ui/PluginDetailsActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PluginDetailsActivity.kt) | `PLUGIN`: server ID + plugin instance resource ID; never resolve a receipt against a selected replacement. |
| `.ui.PluginConfigActivity` — [android/app/src/main/java/com/lateapex/collie/ui/PluginConfigActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PluginConfigActivity.kt) | `PLUGIN_CONFIG`: explicit server/plugin ID. Config content and pending operation remain outside Bundle; action requires fresh owner actor. |
| `.ui.UpdatesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/UpdatesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/UpdatesActivity.kt) | Server-owned Collie update/control UI: `UPDATES` or `SERVER_SETTINGS` exact owner/incarnation and original `expectedContext` across check/standby/start/snooze/dismiss. Android app release UI is the separate `AndroidAppUpdatesActivity`. |
| `.ui.LicensesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/LicensesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/LicensesActivity.kt) | Immutable app-global screen; no server envelope. |
| `.ui.PackActivity` — [android/app/src/main/java/com/lateapex/collie/ui/PackActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/PackActivity.kt) | `CREW`: explicit server ID plus existing host/session scope. Preserve current Crew authority boundaries. |
| `.ui.MachinesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/MachinesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/MachinesActivity.kt) | `MACHINES`: server-wide machine census has no machine ID. A specific `MACHINE` detail route requires the machine ID; machine incarnation/revision remains operation evidence, not inferred from the address. |
| `.ui.SpaceActivity` — [android/app/src/main/java/com/lateapex/collie/ui/SpaceActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/SpaceActivity.kt) | `WORKSPACE`: explicit server, workspace and scope. A widened pane list does not widen workspace/tab metadata. |
| `.ui.OrganizeSpacesActivity` — [android/app/src/main/java/com/lateapex/collie/ui/OrganizeSpacesActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/OrganizeSpacesActivity.kt) | `ORGANIZE`: server plus its actual host/session/view-all scope; this screen has no workspace ID extra. Unknown structural operation remains exact-owner recovery only. |
| `.ui.TabTransferActivity` — [android/app/src/main/java/com/lateapex/collie/ui/TabTransferActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/TabTransferActivity.kt) | `TAB`: same explicit server for source and destination, with workspace/tab IDs and exact recovery incarnation when resuming a pending transfer. |
| `.ui.NewActivity` — [android/app/src/main/java/com/lateapex/collie/ui/NewActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/NewActivity.kt) | `NEW_LAUNCH`: exact owner and full-scope editable-form witness; machine/session/folder/named-pane/recipe dialogs and start/star/run callbacks retain their opening actor and epoch. Valid exact-owner editable rotation is preserved; stop/replacement expires incompatible callbacks and plans. |
| `.ui.LaunchRecipeActivity` — [android/app/src/main/java/com/lateapex/collie/ui/LaunchRecipeActivity.kt](android/app/src/main/java/com/lateapex/collie/ui/LaunchRecipeActivity.kt) | `NEW_LAUNCH`: server + explicit launch destination. Recipe bodies and attachment contents are not envelope fields; result publication checks the original lane. |

The manifest non-Activity inventory is also explicit: `ColliePushService` remains app-global
and must resolve owner-indexed enrollment before server effects; `AndroidReleaseInstallReceiver`
remains app-global under its local install-session capability; the removed WorkManager diagnostics
receiver has no route. The phone-local FileProvider exposes only `cache/diagnostics-export/`; APK install uses PackageInstaller separately. None gets a selected-server fallback.

## Evidence and remaining closure

The codec/resolver, production Activity routing, Files child proof, original proxy callback, push, local imports and retained copy/operation lifetimes have dedicated tests under [android/app/src/test/java/com/lateapex/collie](android/app/src/test/java/com/lateapex/collie). Run25 freshly executes230 suites/1909 cases with zero failures/errors/skips against stable source; each ledger row links archived results and different-author review. Physical-device/Keystore/live-provider evidence remains separate.

Saved push Updates taps now retain typed `UPDATES` destination and open the exact owner UpdatesActivity. Native pins include exact saved ID/incarnation/owner and a staged exact-provenance legacy mapping journal; ordinary saved paths never fall back to legacy. New opening-epoch callbacks and exact editable rotation are independently source-reviewed. Run22 executes push taps4, pins14, New11 and Main setup13 successfully; run23 executes all12 corrected plugin cases successfully. Production source is identical across those runs. Full required run25 test/lint/assembly pipeline, native/inventory checks and independent local G4 acceptance now pass. Source/artifact proof is recorded in the validation summary; startup activation remains separate MS027 work.

`DashboardReturn` describes inert structural return selection/position. Current framework Back retains the original Activity owner; this contract does not prove unimplemented AllServers/picker restoration UI. MS-027 exact legacy import and durable source-of-truth marker, MS-028 isolated Add/re-pair, management/removal and MS-031 ambient compatibility deletion remain later work. No Wave 6 monitoring is activated.

## MS031 cutover draft after MS030 local acceptance

The stable exported launcher remains `MainActivity`; it sanitizes incoming payloads and opens
only a bounded import preview or a fresh internal/local dashboard entry. The full dashboard
is now the unexported `DashboardActivity`. Trusted child, return, parent and notification paths
name that internal component and carry the original typed owner address. Restored ownerless
dashboards remain local; a later default selection is not authority for that old task. ClipData,
selector and unsupported MIME payloads cannot be stripped into an empty default-owner launch.
Private imported codes and confirmations continue through the accepted process-only handoff;
the preserved handoff tail was independently compared byte-for-byte with accepted Run55.

The temporary legacy runtime/destination/pairing and ordinary push-tap compatibility routes
are deleted. `legacyMigrationSource` remains only as the composition root's startup source;
it is not a request repository. The generic explicit `ConnectionStore` repository constructor
remains useful for direct unit/source-custody contracts; production has one repository
construction site, the saved runtime factory with its immutable owner projection. No production
composition-root repository/API/image/proxy alias remains.

Run57 compiled production but did not execute tests because the old test adapters no longer
compiled. Actual saved-owner fixture ports are in progress. Nonauthor critical source review
and the exact source/archive relationships are recorded in
[android/validation/multi-server-waves-4-5/ms031-run56-source-independent-review.json](android/validation/multi-server-waves-4-5/ms031-run56-source-independent-review.json).
Nine actual exported/restored entry tests are written; their assertions are source-reviewed,
with execution pending. This amendment describes current source, not MS031 or G5 acceptance.


## Current MS031 source and execution checkpoint

The historical table above describes the pre-cutover Run25 wiring. Current production startup
performs the accepted fourteen-step reconciliation before Ready; ordinary fixed-legacy task,
pairing, callback and push-tap request fallbacks have been removed. Unknown links can now enter
the isolated Add flow through actual preview and explicit Continue. A known saved endpoint
uses its exact ID/incarnation and mount; selection does not supply missing ownership.

The exported `MainActivity` remains the stable launcher and sanitizes external payloads. Internal
owned navigation names unexported `DashboardActivity`. A fresh empty launcher may resolve the
explicit durable dashboard default; an old ownerless restored task remains phone-local and
cannot adopt a selection made elsewhere. Phone-local home opens Settings without an invented
server envelope. A stale explicit saved address refuses rather than opening a selected sibling.

Configuration may retain the original destination ViewModel and repository after its authority
has expired. That retained object is inert: it cannot acquire a same-ID successor. A separate
cold resolution of the original stale incarnation allocates no destination lane. This distinction
is exercised by the actual MainChild15 tests in Run76. Current Worktree16 also distinguishes
producer-owned saved Bundle copies, which must wipe on retirement, from an independent real
Parcel snapshot, which preserves legitimate same-owner editable state and still refuses a
replacement incarnation.

Run60 executed nine exported-entry regressions. Run64 executed the four new exact saved
attachment restoration cases and Pane94. Run73 executed Files9, including mounted HTTPS image
bytes, native viewer and exact-owner confirmation-link navigation. Run76 executed MainChild15
and Worktree16 with no failures/errors/skips. Their frozen manifests and validation summaries
under `android/validation/multi-server-waves-4-5/` identify the source for
each result. The current unfiltered Run77 and remaining AndroidTest compilation/source corrections
are pending. These checkpoints do not accept final MS031/G4/G5 or claim device/live behavior.


## Run89 execution checkpoint

The preceding Run77-pending sentence is historical. Full Run86 later executed 2,142 cases with
two fixture failures and no errors or skips. The reviewed restoration correction passed Run87
(one test), and the reviewed handoff correction passed Run88 (all fifteen tests), each with fresh
XML and all 838 inputs unchanged. Run89 now runs the full required pipeline; current G4/MS031
acceptance remains pending. AndroidTest compilation passed Run80, without device execution.
No scoped test result establishes physical process death or simultaneous monitoring.


Run89 subsequently completed the required full pipeline successfully: 2,142 tests, zero failures,
errors or skips; lint zero Error/Fatal; all three APK variants assembled; 838 inputs unchanged.
The final independent review at `android/validation/multi-server-waves-4-5/ms031-final-g4-independent-review.json` accepts current local MS031/G4 navigation and consumer closure.
MS032/G5 and device/live behavior remain separate; no simultaneous monitoring is claimed.
