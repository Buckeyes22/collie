# Android control audit · 13 December 2026

The [journey audit](2026-12-13-journeys.md) groups all 38 manifest activities. This follow-up tracks controls within those journeys. A screen opening successfully gives no assurance that every action works.

## What to check

- [Setup and account controls](controls-setup.md) covers startup, saved servers, Dashboard, Settings, links, pairing, notifications and updates.
- [Pane and agent controls](controls-pane.md) covers terminal gestures and keys, media, Chat, History, agent tools, waits and cache watches.
- [Workspace controls](controls-workspace.md) covers Space, organization and transfer, launchers, folders, worktrees, layout, files, changes, machines and extensions.

The maps give expected behavior and candidate tests. For each action, check its visible and spoken name, reachability and result. Repeat with input missing, authority withdrawn, a request pending or failed, and the screen restored where applicable. Confirm that Cancel or Back exits without a write and a delayed response cannot affect a different server.

## Reading the evidence

[Control inventory](control-inventory.tsv) is a source snapshot. Filter by source and line to locate an XML element, Kotlin constructor, listener or gesture override. Function names use the nearest declaration. Resource references point to possible tests by name only. One button can have several rows, and a single row can render many options. Dynamically created and system-owned controls can be absent.

Temporary probes recorded callback entry without keeping input values. JVM and emulator mean at least one entry, including automatic state changes, synthetic events, direct calls to a handler and entries during a failing test. A test name in the last column identifies a sampled stack frame, which can be a test helper. Resource references are static matches only. Use the test assertions for outcomes. The pane photo, document and microphone result registrations point to named functions. Their rows identify those handler definitions. XML, widget construction, dialog declarations and calls to the superclass have separate labels. These rows do not represent additional independent input handlers.

## 16 additional findings addressed

This count groups the same failure across related controls. It excludes test harness fixes, intermediate regressions such as the pairing wrapper and issues already listed in the [27 original findings](2026-12-13-journeys.md). These two reviews addressed 43 findings. The evidence column identifies the relevant check or review, which may cover only part of a row.

| # | Problem and change | Evidence |
|---|---|---|
| 1 | Dashboard actions squeezed the title into a column of letters. Give Changes, New and Settings a second row and put optional machine and session selectors on their own line. | DashboardShellActivityTest and phone screenshots |
| 2 | Large launcher labels broke across several partial words. Give each launcher a full row at larger font sizes. | Dashboard adapter review and narrow display walk |
| 3 | Theme choices and long Settings actions could lose their labels. Let the group and its buttons grow vertically. | SettingsActivityTest and measured button heights |
| 4 | Space, Organize and Tab Transfer actions competed for a single row. Stack crowded groups and keep their touch targets. | WorkspaceControlLayoutTest, OrganizeSpacesActivityTest and display walk |
| 5 | Pane header actions crowded the pane identity. Put the actions below the title on compact screens. | PaneActivityTest and display walk |
| 6 | Chat titles and side-by-side controls could crowd out the composer. Bound the title and stack Send and Stop. | DurableChatResponsiveLayoutTest |
| 7 | History navigation and find controls competed for the query width. Separate the action and text rows. | HistoryActivityTest and find screenshot |
| 8 | Launch or folder refresh failure could leave previous choices actionable. Clear them before the request. | NewActivityFlowTest |
| 9 | Launcher radio choices could be shorter than 48 dp. Set a minimum height. | View measurements and source review |
| 10 | Files errors could squeeze Retry out of its row. Give the status and action separate rows. | Files retry tap and error screenshot |
| 11 | A fixed Changes header could clip the subtitle. Let the header grow with its contents. | Changes display walk |
| 12 | Long owner labels crowded server-tool headers. Lead with the title, limit lines and stack competing actions on compact screens. | Pack, Machines, Cache Watch and plugin screen review |
| 13 | Update and dismissal buttons cut off the target version at large text sizes. Allow multiple lines and stack confirmations. | UpdatesActivityParityTest and offer screenshot |
| 14 | Same-name servers had indistinguishable notification actions. Include the address on screen and in accessibility labels. | NativePushRuntimeRoutingTest |
| 15 | Disabled themed buttons could appear active. Give disabled fills and labels their own states. | AccessibilityContrastTest and light/dark review |
| 16 | Cleared plugin views could advertise click or long-click actions. Clear the interaction flags with the listeners. | PluginCopyRetirementTest |

## 14 findings from the remaining control checks

Together with the two earlier reviews, this brings the total to **57 findings addressed**. Duplicate registrations, unused code, test fixes and evidence corrections are excluded.

| # | Problem and change | Regression coverage |
|---|---|---|
| 44 | Layout validation or a failed read left no way to retry. Keep Refresh available. | LayoutActivityHttpsTest |
| 45 | Layout confirmation repeated the target pane ID. Show it once. | LayoutActivityHttpsTest |
| 46 | Split review showed Boolean values or an empty path. Show the entered digits or the root label. | LayoutRecipesPresentationTest |
| 47 | Transfer sent malformed destinations. Send the expected fields for both new tabs and new workspaces. | TabTransferActivityTest |
| 48 | Invalid workspace names stopped transfer silently. Explain the error before planning. | TabTransferActivityTest |
| 49 | A dirty worktree refusal prevented force review. Recheck the original owner's permission before offering a separate confirmation. | WorktreeUiAuthorityTest |
| 50 | A missing plugin directory prevented preparation. Obtain fresh permission after the expected HTTP 428. | PluginCopyRetirementTest |
| 51 | An unavailable optional manifest prevented integration management. Refresh authorization before enabling actions. | PluginCopyRetirementTest |
| 52 | An integration plan timeout left stale actions. Replace them with recovery instructions. | PluginCopyRetirementTest |
| 53 | The initial image fit could race a zoom. Fit on layout once the viewer has dimensions. | AuthenticatedImageViewTest |
| 54 | Lifting a finger after pinching could jump the image. Reset the drag anchor in both viewers. | AuthenticatedImageViewTest and FilePreviewRendererTest |
| 55 | Selectable text could consume the first touch, letting new output interrupt a drag. Recognize a drag on movement and resume following at the bottom. | PaneActivityTest |
| 56 | Cancelling Rename could hide the action sheet. Reopen it for the current pane. | PaneActivityTest |
| 57 | Opening another QR picker left stale instructions and a pending decode. Clear the review and invalidate earlier work before launching. | LinkImportTest |

## Execution record

The [source inventory](control-inventory.tsv) contains 1,064 locations. All **593 indexed callback sites** have an entry observation. Of those, 509 were observed on the JVM alone, 36 on the emulator alone and 48 in both. The remaining 471 locations are 135 XML elements, 266 construction or helper declarations, 68 dialog declarations and two framework delegations.

The first pass recorded 245 of 511 callback sites. The follow-up reached 258 of the remaining 266 and removed eight obsolete listeners. Six were replaced before use in New and two belonged to an unused Settings helper. A second scan identified another 90 entries, including 74 sites previously listed only as declarations, two review-cancellation listeners and 14 touch, typeface and result handlers. Ten chained dialog calls were attributed to the positive action instead of the adjacent null Cancel listener. A duplicate index of one Pack override and three unused Settings declarations were removed.

The entry counts combine successive builds. Coverage includes listeners, editor and key handlers, gesture overrides, result callbacks and custom accessibility actions. Lifecycle observers, insets, drawing and automatic layout updates are outside the input callback count. Check the [JVM results](control-test-results.tsv) and [device results](control-device-results.tsv) for test outcomes.

The final uninstrumented `testDebugUnitTest` run passed **2,280 cases across 267 suites**, with no failures, errors or skips. It ran alongside `assembleDebug` in one offline Gradle invocation. The local Gradle init script used two test workers, a 3,584 MiB maximum heap per worker, a new fork after six classes and a private memory-backed temporary directory. These settings were local to verification.

An earlier run exhausted temporary disk space. The next complete run reported eight failures. Two assertions counted setup events in the test fixture, two cases exhausted worker heap and four timing or outcome assertions failed in transport, upload and Files navigation. The pane test now consumes the original layout launch before checking for unwanted navigation. The transcript test clears setup scroll events before measuring a jump. The other failures did not recur on the isolated full run. The results retain earlier counts separately and do not add reruns to the total.

The debug build, native configuration check and 23 tests for that checker passed. Debug lint reported zero errors and 383 warnings, up from 377. Three new warnings recommend Kotlin view group helpers, two concern baseline alignment and nested weights in the responsive pane header, and one flags the fixed-size plus symbol on the New Tab button. That button has a separate accessibility label. The warnings remain open.

## Device checks

API 36 used a disposable phone emulator with synthetic owners and a controlled HTTPS fixture. The display walk opened 35 activities. Main, OpenLink and NativePushTap are entry routes covered separately in the journey inventory. Protected windows such as pairing and link review were excluded from visual assessment. Unavailable capabilities and error states in this fixture do not demonstrate successful use of a live service.

- Normal portrait used 1080 × 2400 at 420 dpi with system font scale 1.0. The narrow dark-theme pass used 780 × 1560 at 390 dpi, 320 dp across, with font scale 2.0. Landscape used a verified 2400 × 1080 viewport. All three configurations produced 35 base captures and ten recorded taps apiece. Earlier rotation requests that left the viewport in portrait were excluded.
- Each display walk attempted Dashboard server selection, Settings licenses, Pane actions, History find, Updates details, Licenses Back, Files retry, Changes refresh, Agent Control refresh and Waits refresh. A recorded tap confirms input delivery. Separate assertions are required to verify the resulting state.
- The device checks exposed a zero-height Light and Dark selector when the theme group changed orientation. Both choices and System measured 49 dp high on the narrow rerun. The large-text pass also exposed clipped Organize and Update actions and a squeezed Dashboard title. The regression tests now check the group height, individual actions and header arrangement.
- With TalkBack connected, the test focused and activated the local setup Settings action and located the Settings heading. This checks one path through the accessibility tree.

### Device reruns

The [device ledger](control-device-results.tsv) indexes 147 test methods in 33 classes. It records the following runs separately so a repeated case does not increase coverage.

- The initial interaction run passed 53 of 55 cases. The optional machine picker was partly hidden and the second Disconnect confirmation was queried before it appeared. Both passed after the layout and synchronization changes, first in six focused checks and then in a 55-case rerun. The narrow check measured a 48 × 48 dp Settings target and a 288 dp launcher.
- Another run stopped after 36 passes and three failures when the emulator exited under memory pressure. Both pairing checks passed on a fresh installation. The Codex draft sometimes contained a duplicated prefix before Send. The test now waits for the software keyboard and closes it before injecting hardware keys. It checks the empty field, exact draft, single delivery and visible prompt binding. Three focused repeats passed. A separate test commits composing text through the Android input connection. The cause of the earlier duplication on that emulator was not established.
- A later run passed 54 of 55. Espresso waited on the activity window after a recipe dialog took focus. Both recipe tests now select the dialog and passed together, including the check that reloading does not replay the reviewed command.
- Reusing one installation across multiple complete runs reached the registry's 128 removed-ID limit. Three tests passed, one fixture failed during cleanup and 51 could not create their owner. A new fixture ID gave the next pass a fresh registry. The production limit was unchanged.
- **API 36 final** — All 55 interaction cases passed in one run. The other 15 passing cases cover local HTTPS, startup, icons, font, system bars, composer, signature verification, four large-text checks, TalkBack setup and two Keystore checks. The final APK used the checkout's production sources without callback probes. Only test code changed between the final device groups.
- **API 37 final** — All six cases passed. The launch-intent and proxy identity tests require API 37. The two Keystore cases, startup and HTTPS also ran on API 36. Counting each method once gives 72 distinct passing device cases.

The 75 physical acceptance methods are listed individually as blocked by target or live setup. They are excluded from the pass totals. The matrix covers automated test methods. It does not imply every physical gesture or generated list value was used.

## Large-text comparisons

These screenshots use synthetic data. Both columns show the same 320 dp dark-theme configuration at 200% text. The first column of images shows the intermediate build that exposed the problems.

| Screen | Before correction | After correction |
|---|---|---|
| Dashboard navigation and launcher | [Dashboard before](2026-12-13-controls/dashboard-before.png) | [Dashboard after](2026-12-13-controls/dashboard-after.png) |
| Settings theme choices | [Settings theme choices before](2026-12-13-controls/settings-before.png) | [Settings theme choices after](2026-12-13-controls/settings-after.png) |
| Organize actions | [Organize actions before](2026-12-13-controls/organize-before.png) | [Organize actions after](2026-12-13-controls/organize-after.png) |
| Update versions | [Update versions before](2026-12-13-controls/updates-before.png) | [Update versions after](2026-12-13-controls/updates-after.png) |

## Remaining checks

The audit measures distinct code locations. A shared listener can handle many list items, menu choices or gestures. A passing entry does not verify every combination of data, screen size, permission, lifecycle interruption and input device. The maps identify the outcomes tested.

- **Assistive input** — TalkBack activation was checked on the setup path. Complete spoken focus order, switch access, external keyboard traversal and physical gesture thresholds remain unverified.
- **Hardware** — No compatible physical phone was available. The attached physical target used API 27, below the app's API 36 minimum. Microphone, haptics, OEM keyboards and picker implementations remain unverified.
- **Live integrations** — The fixture cannot establish real identity-provider sign-in, push delivery, host-side mutations or recovery from interrupted operations against a live server. The physical acceptance suites require their corresponding targets and accounts.
- **Distribution** — The debug installation does not cover a signed upgrade, retained user data after an upgrade or distributor behavior.
