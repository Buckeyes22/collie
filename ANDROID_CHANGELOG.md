# Collie for Android changelog

Android app releases use `android-vX.Y.Z` tags. The inherited server/PWA history remains in
[CHANGELOG.md](CHANGELOG.md). The current app is version 1.6.1, versionCode 5.

## Unreleased

- Restore Pane actions when cancelling Rename and keep new output from interrupting a vertical drag over selectable terminal text.
- Retry layout reads after validation errors and show the target pane once during confirmation. Show split paths as the entered digits or the root label.
- Send new tab and workspace destinations in the format the transfer planner expects. Explain invalid workspace names before planning.
- Recheck the original server’s write permission before offering forced worktree removal after a dirty-worktree refusal.

- Clear the previous link preview when opening the QR image picker so cancellation leaves no stale pairing instructions.
- Keep image and SVG previews steady when lifting either finger after a pinch. Fit images once the viewer has a measured size.
- Let authorized users prepare missing plugin configuration directories and manage integrations when optional manifest data is unavailable. Show recovery guidance when an integration plan times out.
- Keep navigation and actions reachable on narrow screens and at larger font sizes across Dashboard, Settings, workspaces, Pane, Chat, History and server tools.
- Clear stale launcher and folder choices during refresh. Keep Files retry available beside long errors and wrap Changes details.
- Distinguish notification controls for servers with the same name, show disabled button states in both themes and remove misleading actions from cleared plugin views.

- Keep first-run setup and recovery usable after rotation. Keep pairing and layout controls clear of the keyboard and system bars at large text sizes.
- Show folder favourite failures in the active sheet and reject actions from a closed workspace form.
- Load the correct saved pane in Chat, preserve draft edits during sends and disable writes in read-only mode. Keep Stop visible while recording and prevent conflicting composer actions.
- Highlight the selected History turn and file match. Restore the current folder, retry linked reads and return to the folder after a failed read. Show local commit times in Changes.
- Reject malformed layout imports and refresh available actions when returning to the screen.
- Keep notification actions reachable on narrow screens, retain the permission request’s server across rotation, report failed enable requests and open app settings when channel settings are unavailable.

- Keep saved-server Repair actions styled and spaced consistently, and exclude one-time pairing fields from autofill.

- Restore uploaded attachment details across recreation only for the original saved server, credentials and pane.

- Keep external launcher payloads in explicit link review or local management, and restore server screens through captured saved-server destinations.

- Add explicit local server removal with owner-specific cleanup, visible retry for unfinished cleanup and separate treatment of remote device pairing.

- Add native saved-server pairing, switching and management, with isolated candidate requests, explicit local-save recovery and separate names, order and monitoring preferences.

- Migrate the existing connection and proven dependent content into encrypted saved-server storage before startup, with durable interruption recovery and a local recovery screen for unavailable storage.

- Keep plain-space forms and recovery confirmations with their original screen actor, and preserve uncertain metadata/view writes in encrypted owner-bound receipt custody across stop and restart.

- Route native notifications and taps by enrolled server, with distinct slots and exact credential and proxy-binding retirement cleanup.

- Keep proxy sign-in callbacks with their original one-shot transaction across Activity stop and recreation.

- Bind server settings, control screens, New and media callbacks to their captured server destination, with safe refusal for unavailable owners.

- Retain explicit server destinations in independent screen lanes across rotation, keeping delayed work and child navigation bound to the original credentials.

- Compose saved-server runtimes with fixed captured credentials, independent lanes and owner-scoped cleanup, while sharing phone image limits and preserving the existing one-server startup path.

- Partition retained content, drafts and operation recovery by exact saved-server owner, and bind transport cancellation and final dispatch to admitted lanes while sharing phone storage and HTTP limits.

- Resolve saved-server destinations through fresh admitted lanes, with exact credential checks and retained cleanup for unavailable or replaced owners.

- Partition saved-server proxy identity and native push storage by original owner, preserving lane leases, exact retirement recovery, and registration-specific replay watermarks.

- Coordinate saved-server admission across independent lanes, preserving exact retirement cleanup and refusing sibling dispatch before credential persistence.

- Add server-bound connection projections with atomic credential replacement, stable metadata witnesses, and committed reads independent of delayed notifications.

- Add encrypted saved-server registry and crash-safe legacy import machinery, preserving exact credentials and refusing failed or corrupt persistence as authority. The startup coordinator reconciles dependent stores before activating imported credentials.

- Establish saved-server identity, committed-registry, navigation and overview contracts for multi-server foundations; keep production connection behavior unchanged while adding lane isolation and repository disposal.

- Keep a stable Claude Reply composer usable while output polling advances. Deliver completed Android keyboard composition before direct-mode Enter so its final text is not omitted.

- Keep setup screens read-inert across rotation and reject delayed health or pairing results when the original empty connection state has changed.

## 1.6.1 - 2026-10-15

- Support Android 16 / API 36 alongside Android 17, retaining the current target SDK and build toolchain. Verify native setup, settings, fonts, licenses and system-bar insets on both supported APIs.
- Verify signed notifications with the bundled portable Ed25519 implementation on devices whose platform provider cannot import external keys. Preserve the enrolled server key and reject malformed keys or tampered payloads.

## 1.6.0 - 2026-10-14

- Reconcile the native client with official Collie v1.21.0 and unmodified Herdr v0.9.4. Required workflows use Collie HTTP without private Herdr protocol extensions.
- Add durable-agent Chat, structured asks and answers, guarded send/steer/stop, declared starters and expandable reply context. Screenless conversations do not offer terminal keys.
- Deliver native UnifiedPush notifications through operator-configured self-hosted ntfy, with encrypted signed payloads, enrollment retirement, preference/snooze controls, Android permission/channel settings and exact-pane taps.
- Add native New, declared launchers, recent/favourite folders, worktrees, recipes and Run controls. Preserve uncertain launch intents and require deliberate same-request recovery where the owning server supports it.
- Complete native mirror scroll, Find, Android text selection/Copy, confirmed Files links and external HTTPS links. Keep navigation bound to its original host, session and pane.
- Browse Files and Changes with Unicode source, inert native previews, authenticated raster images, current source handoff and Last commit details. Preserve the owning host's device-read authorization.
- Render supported Chat/History journals, tool details and authenticated images. Cancel retired reads and prevent unadmitted content from appearing after navigation or pairing retirement.
- Add Crew host/session navigation, machine resource charts and alert settings, deputy health and one-shot confirmed takeover with honest uncertainty recovery.
- Import pasted HTTPS links, Android text shares and QR images through a native preview. Continue admits navigation; pairing links only prefill the form until the operator selects Pair.
- Add opted encrypted offline Dashboard, pane and Chat reads with clear provenance, retention and removal controls. Saved content never grants terminal-write authority.
- Add System, Space Grotesk, Aldrich and admitted operator fonts; preserve the monospace reply composer, themes, Zen, pins, configurable keys and large-text/IME insets.
- Retain bounded non-speech attachments, output masking, scoped cache watches and opt-in diagnostics that exclude pairing bodies.
- Add independent Android release discovery, signed metadata, verified APK downloads and Android-confirmed installation with package, signer and increasing-version checks.
- Keep explicit Android update checks in control while download state arrives. Screen restart permits a fresh check without retrying automatically, and retired lookups cannot unlock a newer check.

The interface remains English only and requires Android 17 / API 37. Speech-to-text and full
Herdr administration are outside this release. Their existing source and unfinished branches remain
preserved; unavailable custom controls stay hidden or explicitly unavailable. Journals and actions
are limited to the current owning backend's declared support. Live host acceptance uses Linux;
Windows host behavior is not certified by the Pixel checks.

## 1.5.2 - 2026-10-08

- Start public builds without a private server address and accept internal deep links only for the configured server.
- Make diagnostic capture opt-in for new installs, preserving explicit preferences on upgrades.
- Exclude pairing request and response bodies from diagnostics while retaining request status and trace metadata.
- Add Android-first onboarding, privacy, contributor guidance and independent signed APK release preparation.
- Bundle the upstream MIT license inside the APK alongside the existing font and artwork notices.
- Prepare and test the provider-independent native notification contract without enabling delivery.
- Include an APK-linked dependency SBOM in signed assets and require a current high/critical vulnerability scan before CI signing.
- Back off repeated Pane and Space read failures, isolate pane caches by server, and prevent automatic HTTP replay of POST writes.
- Improve dark destructive-button contrast and scale pack diagram labels with system text settings.
- Correct unverified artwork attribution claims and record remaining provenance requirements before release.
- Let setup action buttons grow to keep wrapped labels visible at large font and display sizes.
- Goose's notice names its copyright holder, Block, Inc.
- Claude, Codex, pi, OMP and Antigravity panes show locally authored tiles.
- The pane header shortens the server's reported home, not a hardcoded one.
- The APK packages a license and source line for every runtime library.
- Settings opens an Open-source licenses screen with every packaged notice.
- The open-source licenses screen has a visible heading, sits below the status bar, and uses the monospace face.
- Agent tile accents sit in the corner, clear of the glyph.
