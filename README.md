# Collie for Android

A native Android app for checking on terminal-based AI agents and replying from your phone.
Connect to your own [Collie server](https://github.com/AltanS/collie), inspect the agents that
need input, and use native text fields, prompt buttons and terminal keys to respond.

This is the Android-focused fork maintained at **[Buckeyes22/collie](https://github.com/Buckeyes22/collie)**.
The upstream [AltanS/collie](https://github.com/AltanS/collie) project provides the bridge and mobile
web app. This client uses Kotlin and Android views and connects to the same HTTP API.

## What you can do

The app follows the agents already running on your server.

- Find agents waiting for input from the dashboard.
- Browse spaces, tabs and panes across your configured hosts and sessions.
- Read transcript history or the terminal mirror, and search older turns.
- Inspect Git changes and bounded diffs from a pane or space. Commit times use the phone’s time zone.
- Step through highlighted search results in History and Files. Back returns from a file to its folder.
- Answer supported agent prompts, send replies, attach images, and use terminal keys.
- Pair the phone for read and write access and revoke devices through Settings.
- Read durable-agent Chat, answer asks, send or steer a turn, and stop it through guarded HTTP actions.
- Inspect Crew state, use a configured deputy ingress, and manage **server** updates.
- Use New to start a declared worktree-capable agent from the default branch or a chosen ref, with a server-validated parent folder; on supported Herdr runtimes, review and remove an exact linked checkout while preserving its branch.

Enable [background notifications](android/NATIVE_PUSH_CONTRACT.md) for each paired server in Settings.
Delivery requires UnifiedPush and an operator-configured self-hosted ntfy server.
Android app updates are discovered, verified and installed separately from server updates. Some agent interactions depend on the bridge's journal and multiplexer
capabilities; unfamiliar terminal screens may require raw controls.

## Requirements

You need a reachable Collie HTTPS server as well as an Android phone.

| Requirement | Details |
| --- | --- |
| Android | Android 16 / API 36 or newer |
| Server | A self-hosted Collie deployment; HTTP contracts reconciled to official Collie v1.21.0 |
| Network | Usually Tailscale on the host and phone, with access to the same tailnet |
| Device access | A short-lived pairing code generated on the host with `collie pair` |

The app starts with an empty server field. It does not provide a hosted server or install agents
on your machine. Start with the upstream [server installation guide](https://github.com/AltanS/collie/blob/main/docs/install.md)
if you do not have a deployment yet. Herdr is the primary server backend; upstream marks tmux
and zellij support experimental.

## Install and connect

Use [Getting started](android/GETTING_STARTED.md) for APK installation, pairing and troubleshooting.

Download the APK from the
[latest Android release](https://github.com/Buckeyes22/collie/releases/latest). Verify it with
`sha256sum -c SHA256SUMS`; the signing certificate fingerprint is in `signing-certificate.txt`.
Before release, each APK passes the release workflow's unit tests, lint and dependency scan.
It also gets an install-and-launch smoke check on one device. The release notes list what that
check covered.

To build a development APK now:

```bash
git clone https://github.com/Buckeyes22/collie.git
cd collie/android
./gradlew --no-daemon assembleDebug
```

Use JDK 21 and an Android SDK containing stable platform 37.2 and Build Tools 37.0.0. Set `ANDROID_HOME`
to your SDK directory. The APK appears under `app/build/outputs/apk/debug/app-debug.apk`;
it installs as `com.lateapex.collie.debug` and can coexist with the release app.

## Security and privacy

Pairing gives the phone control of real terminal sessions with the host user's privileges.

Use a private tailnet or another authenticated ingress. The client requires HTTPS, verifies
certificates, refuses API redirects, and stores its pairing credential encrypted through Android
Keystore. The server's access policy remains essential: Collie requires pairing for reads and writes. The server's ingress and identity policy
still applies. Mounted HTTPS URLs such as `https://collie.example/tools/collie/` are supported.

Diagnostic capture is off by default for new installs. If enabled, it records terminal content
and messages locally; review an export before sharing it. Pairing bodies and Authorization header
values are excluded. See [Privacy](PRIVACY.md) and [Security reporting](SECURITY.md).

## Documentation and development

Start with the guide for your task.

| Guide | Purpose |
| --- | --- |
| [Getting started](android/GETTING_STARTED.md) | Install, connect, pair and troubleshoot |
| [Android developer guide](android/README.md) | Architecture, toolchain, testing and native capabilities |
| [Upstream API compatibility](android/UPSTREAM_API_COMPATIBILITY.md) | Audited server contracts and native adaptations |
| [Contributing](CONTRIBUTING.md) | Development setup, checks and PR expectations |
| [Android releases](android/RELEASING.md) | Signing, versioning, acceptance and draft releases |
| [Android journey audit](android/acceptance/2026-12-13-journeys.md) | Tested flows, fixes and remaining live checks |
| [Android control audit](android/acceptance/controls.md) | Individual actions, display checks, callback evidence and gaps |
| [Android changelog](ANDROID_CHANGELOG.md) | Changes for app releases |
| [Privacy](PRIVACY.md) | Network access, local data, diagnostics and deletion |
| [Release preparation status](RELEASE_READINESS.md) | Verified checks and remaining launch requirements |

The upstream bridge, CLI and web source remain in this repository to develop and test the client
against the server contract. Their original introduction is preserved in
[UPSTREAM_README.md](UPSTREAM_README.md); the server guides remain under `docs/`.
Their installer and updater continue to target upstream server releases. Android publishing uses
the separate [Android workflow](.github/workflows/android-release.yml).

## License and attribution

Collie is released under the [MIT license](LICENSE), with the original upstream copyright notice
preserved. See [Acknowledgments](ACKNOWLEDGMENTS.md) for the upstream project and the native app's
bundled asset notices. Product names and marks belong to their respective owners.

Native access through browser SSO requires an explicitly configured [OIDC/PKCE/DPoP identity gateway](docs/native-identity-gateway.md). Native Tailscale access remains unchanged; arbitrary cookie-only proxies are not claimed supported.
