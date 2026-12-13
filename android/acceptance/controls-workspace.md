# Workspace controls audit

The Android tests below drive native views with controlled responses. The HTTPS suites also
exercise the production client against local TLS endpoints with separate saved owners. A
confirmed write in these tests reaches a fixture. No plugin, repository, agent or update is
changed on a live server.

The [control inventory](control-inventory.tsv) identifies individual declarations and callback
observations. The [journey report](2026-12-13-journeys.md) describes the separate emulator walks.
A callback entry records execution. The tests supply the assertions about resulting screens,
request bodies, retained state and recovery.

## Workspaces and launch

| Surface | What the tests check | Regression suites |
| --- | --- | --- |
| Space | Selected tabs are identifiable and scroll into view when needed. Files, Changes, metadata, New and settings retain their destination. Close identifies affected panes. System Back exits even with a selected tab. Unpaired and denied states offer different remedies. | `SpaceActivityTest`, `SpaceControlCoverageTest`, `WorkspaceControlLayoutTest` |
| New | Changing machine or session invalidates the previous target. The launcher requires a fresh scoped snapshot and selection. A pinned folder stays fixed. The shell chooser opens the intended agent controls. Unsupported actions explain why they are unavailable. | `NewActivityTest`, `NewActivityFlowTest`, `NewLaunchActivityRoutingTest`, `NewSpaceHostModelTest`, `NewViewModelTest` |
| Pane and tab switcher | Long press and active retap open actions. Dismissing a read-only menu preserves selection. Rename trims labels. Close requires confirmation and follows the surviving pane or exits the closed pane. Section folds preserve the selected launch command. | `PaneTabStripActivityTest` |
| Folder picker | Choosing a folder fills the path. The separate favourite action updates only after server success. A failed refresh removes obsolete paths and star actions while preserving manual text. Errors stay in the open sheet until retry. | `NewActivityFlowTest`, `WorktreeUiAuthorityTest` |
| Worktrees | The selected target, branch, base and parent remain bound to the reviewed operation. Force removal needs a fresh authorization check and separate confirmation. A missing reply leaves a request to check before another write. | `WorktreeUiAuthorityTest`, `WorktreePlanPresentationTest` |
| Organize | View-all requires a session. Reorder, focus, rename, move and close use the chosen row. Close warnings and transfer links identify the affected tab. A recreated unknown operation allows a read-only outcome check. | `OrganizeSpacesActivityTest`, `OrganizationControlCoverageTest` |
| Tab transfer | Both new-workspace and new-tab plans send the selected destination fields. Invalid or missing destinations prevent a plan. Cancellation leaves the tab alone. A lost move reply can be checked by its original request ID after recreation. | `TabTransferActivityTest` |
| Launch recipes | History selection fills the command. Run, agent selection, recipe options and no-prompts consent require separate gestures. Rename, remove and retry preserve the intended recipe identity. A disabled recipe can still be removed. | `LaunchRecipeActivityTest` |
| Layout | Directional splits, swaps, closes and destination moves preview the selected action. Both Cancel and system Back release the review without sending an apply request. Invalid ratios and missing destinations leave Refresh available. Ratio preview shows the entered 0/1 split path or names the root when blank. Import, export and ratios keep plan and apply separate. A stopped review cannot spend a fresh grant. | `LayoutActivityTest`, `LayoutActivityHttpsTest`, `LayoutRecipesPresentationTest` |

## Files and history

| Surface | What the tests check | Regression suites |
| --- | --- | --- |
| Files | Directory rows, ignored-file mode, breadcrumbs and file links recover the current folder after rotation or failure. Direct-reference Back returns to the caller. Search highlights document matches and unsupported anchors open searchable source. JSON folding and external-link confirmation use separate controls. | `FilesActivityTest`, `FilesViewModelTest`, `FilesCommittedIncarnationTest`, `FilesCustodyCopiesTest`, `FilesEncryptedRetirementTest` |
| Image and SVG previews | The raster viewer fits the bitmap to its measured bounds. Zoom buttons work before and after pinching. Two-pointer expansion and contraction keep the center steady when either finger lifts. A drag moves the SVG and retirement clears its pixels and touch response. | `AuthenticatedImageViewTest`, `FilePreviewRendererTest` |
| Changes | The reader opens bridge-listed rows, keeps the selected diff through recreation, displays local commit times, marks incomplete results and pages history without duplicates. Clean and modified repositories can show their last commit. Large listings expose a single accessible page at a time. | `ChangesActivityTest`, `ChangesSourceNavigationTest`, `ChangesViewModelTest` |

## Host, agent and update controls

| Surface | What the tests check | Regression suites |
| --- | --- | --- |
| Pack | Formation touch and virtual accessibility actions select the intended member. The member sheet opens the same saved server. Takeover needs explicit confirmation. Refresh and review verify the recovered lead without another takeover request. | `PackFormationLayoutTest`, `PackFormationTextLayoutTest`, `PackTakeoverActivityTest`, `MachinesActivityTest` |
| Machines | Next and Previous preserve row identity. Chart gaps stay visible. The CPU, memory and disk toggles control their inputs. Invalid thresholds or durations keep the editor open. After an uncertain save, refresh and explicit acknowledgement restore editing without resending. Monitoring remains readable without conditional rule identity. | `MachinesActivityTest`, `MachinesViewModelTest` |
| Plugins | Installation reviews the owner, repository, subdirectory and revision. Managed linking requires selection and confirmation. Details exercise enable, disable, action review, pane open, focus, close, unlink, removal and inventory recovery. Lost replies are polled by original ID across stop and resume. | `PluginCopyRetirementTest`, `PluginActivitySessionTest`, `PluginReceiptStoreTest` |
| Plugin configuration | A missing directory leads to a preparation plan. Cancel sends no apply. Reviewed edits submit exactly once. Pending receipts can be checked again after resume. A read-only snapshot leaves preparation and saving disabled. | `PluginCopyRetirementTest`, `SavedWritableControlsRoutingTest` |
| Integrations | Install, remove, repair, experimental Letta install and removal, manifest reload and refresh plan the chosen intent. Cancel and system dismissal both leave the controls usable without applying the plan. An unavailable optional manifest leaves authorized controls usable and read-only controls disabled. | `PluginCopyRetirementTest`, `SavedWritableControlsRoutingTest`, `ControlsRetirementLifecycleTest`, `IntegrationsPresentationTest` |
| Agent catalog and identity | Refresh replaces the previous observation in the same host and session. Identity retry recovers after a transient failure and opens the scoped integrations screen. | `AgentCatalogActivityTest`, `AgentCatalogControlCoverageTest`, `AgentIdentityActivityTest` |
| Agent actions and waits | Start uses the selected kind and arguments. Explain, census, rename, focus, keys, input and prompt use the original pane. A lost prompt reply survives rotation, receipt lookup and explicit abandonment without replay. Lifecycle, output and event waits carry their selected parameters and cancel only the observer. | `AgentAutomationActivityTest` |
| Metadata and views | Validate fields and lifetime, refresh, save and clear. Local filter preview makes no write. Explicit apply sends the reviewed filter and label. Unknown operations remain tied to the original owner. | `AgentControlReceiptRoutingTest`, `AgentMetadataSavedLaneTest` |
| Bridge updates | Expand or collapse checks, review a major version, open and hide an interrupted run log, retry the original target and cancel review. Offer and crew dismissals use independent scopes and remain available after failure. | `UpdatesActivityParityTest` |

## Fixes and evidence boundaries

- New clears stale launcher and folder choices after a failed reload. Superseded listeners and
  closed workspace forms cannot submit through a replacement screen.
- Space, Organize and Tab Transfer reflow their controls on narrow displays and at larger font
  scales. Transfer sends both destination variants in the bridge's expected shape and reports
  invalid workspace names before planning. Organizer refreshes after transfer returns and after a successful layout result. A cancelled layout does not trigger a new read.
- Layout shows the target pane ID once in confirmations, keeps Refresh reachable after a
  validation error and rereads support after resume.
  Worktree force review rechecks permission on the original owner after the expected dirty-tree
  refusal.
- The bridge returns HTTP 428 when plugin directories need preparation. This expected response
  and a failed optional manifest read can each invalidate an earlier write grant. The screens
  now obtain the snapshot after those reads and check the same saved owner before enabling
  writes. The HTTPS preparation test verifies listing, snapshot, plan and cancellation in order.
  A timed-out integration plan now replaces invalid actions with recovery guidance. Returning
  to the screen obtains fresh authorization before the user can request another plan.
- Both image viewers reset their drag origin to the remaining finger after a pinch. The raster
  viewer fits the image on layout so a delayed initial fit cannot overwrite an earlier zoom.

These checks exercise the listed controls and selected failure paths. They use synthetic gestures,
virtual accessibility actions and test credentials. TalkBack speech and focus order, hardware
touch behavior and the effects of operations on a live host require separate device or service
evidence. See the [control audit](controls.md) for the current verification record.
