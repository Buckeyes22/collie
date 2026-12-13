# Getting started with Collie for Android

Connect the native app to your own Collie server and pair your phone for terminal control.

## Before you start

You need Android 16 (API 36) or newer and a reachable Collie HTTPS server.

The app is a client of the bridge API. The current API reference baseline is Collie server 1.21.0.
Older versions may not support every Android feature. Install the server using the upstream
[installation guide](https://github.com/AltanS/collie/blob/main/docs/install.md) if needed.
For the default setup, sign the host and phone into the same Tailscale network.

> **Caution.** Terminal control runs with the host user's privileges. Keep the server behind
> a private tailnet or an authenticated ingress and configure its access policy before pairing.

## Install the app

Download Android APKs from this fork's Releases page once a release is published.

Android releases use `android-vX.Y.Z` tags. Check this fork's Releases page for a published APK.
The release workflow may create drafts that are not ready to install. If no published APK is
available, build a debug APK using the [developer guide](README.md#validate-and-build).

Published APKs will be named `collie-android-X.Y.Z.apk` under `android-vX.Y.Z` tags at
[Buckeyes22/collie releases](https://github.com/Buckeyes22/collie/releases). Server tarballs from
upstream are separate downloads.

1. Download the APK and its release verification files.
2. Verify the APK checksum against `SHA256SUMS` before installing.
3. Open the APK on your phone and allow installation for the app that opened the file.
4. Launch Collie.

Release APKs use `com.lateapex.collie`. Development APKs use `com.lateapex.collie.debug` and have
their own connection state. Updating requires the same application ID and signing certificate.
If Android reports an incompatible app, check the signer and installed package before uninstalling;
uninstalling deletes local app data and requires pairing again.

## Connect and pair

On first launch, tap **Servers** → **Add server**. To add another server later, open
the dashboard's server picker and tap **Add server**. Use **Manage servers** to edit
local names, order and monitoring preferences.

Get the HTTPS address from the host.

```bash
collie url
```

For a Herdr-managed server, use its plugin action:

```bash
herdr plugin action invoke url --plugin herdr.collie
```

Use the HTTPS deployment URL, such as `https://collie.example.com/` or
`https://collie.example.com/tools/collie/`, without a query, fragment or embedded credentials. The app rejects plain HTTP and invalid certificates.

1. Enter the HTTPS address and a **Server name** for the picker on this phone.
2. Choose a **Device label** you will recognize on the server.
3. Generate a short-lived code on the host with `collie pair`.
4. Enter the code and tap **Pair server**.

On a Herdr-managed server, invoke `collie pair` using the server checkout's compiled binary if
the `collie` name is not on PATH; the server's [commands guide](../docs/commands.md) covers this.
Enter pairing codes manually in the native app; browser pairing links are not registered as
Android App Links.

The dashboard should load after pairing. Saved servers keep separate pairing credentials and
connection state. A harmless reply in a disposable test pane confirms write access. Reads alone do
not prove that writes are authorized.

Pairing is required for this setup. Terminal actions stay disabled until a fresh server
snapshot confirms write access. Expired devices need a new pairing code.

If Collie reports that saved storage is unavailable, use the recovery screen to retry.
Local Settings and app updates remain available while server management is unavailable.

## Daily use

The dashboard brings agents needing input to the top.

Tap a pane to read the transcript or terminal mirror. Use supported prompt buttons, the reply
field, Quick replies or Keys. Direct terminal typing needs a deliberate mode choice; a changed
or unrecognized prompt can refuse a send.

Open **History** from a pane to page through older turns or search within the transcript. Moving
between matches highlights the selected result. In **Files**, use the source search and line
controls to find text or a line. Back returns from a file to its folder, including after the screen
is recreated. A missing or interrupted linked-file read can be retried from the Files screen.

The **Changes** screen shows recent commits with local dates. **Chat** for a saved durable-agent pane
keeps draft edits made while a send is in progress. In the pane composer, the recording control
remains available to stop audio capture while a draft is being edited.

Voice input requires microphone permission and a server-configured speech-to-text provider.
The app's notification preferences control server preferences. For phone alerts, the operator must
configure `COLLIE_NATIVE_PUSH_ORIGIN` with the exact origin of a self-hosted HTTPS ntfy provider.
`COLLIE_NATIVE_PUSH_TOKEN` is optional and remains on the server. Install and configure an ntfy
UnifiedPush distributor on the phone, then open **Background notifications** in Settings and enable
it for each paired server. Android may ask for notification permission. Foreground polling pauses
when the app leaves the foreground. Push enrollment is separate.

The **Server updates** screen manages the bridge. Install a newer Android APK separately from
this fork's Releases page, preserving the same signer.

## Troubleshooting

Use these checks before filing an issue.

| Symptom | Check |
| --- | --- |
| Cannot connect | Confirm Tailscale is active, the HTTPS URL is reachable, and the server is running. |
| Invalid origin | Enter the HTTPS deployment URL; remove queries, fragments and ambiguous path segments. |
| Certificate failure | Repair the server certificate or hostname; the app has no TLS bypass. |
| Pairing refused | Generate a fresh code and check the server's identity and ingress policy. |
| Read-only after pairing | Refresh and inspect device authorization; a revoked or unverified device cannot write. |
| No history | The server needs a journal adapter and a session log for that pane. |
| No background notification | Check the server's ntfy provider configuration, the installed UnifiedPush distributor, enrollment status for that server, Android notification permission and channel settings, and the server's notification preferences or snooze state. |
| Update screen changed the server only | Update the APK separately; server and app versions are independent. |

Include the Android app version, server version, device model, Android version, and reproduction
steps in a [bug report](https://github.com/Buckeyes22/collie/issues/new/choose). Review screenshots
and diagnostic exports for sensitive terminal content before attaching them.
