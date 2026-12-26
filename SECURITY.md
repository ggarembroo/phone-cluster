# Security Policy

Phone Cluster is a two-phone developer stand. It is not a production service,
but it handles a pairing secret, runs network listeners and executes native
`llama.cpp` binaries, so security reports are welcome.

## Supported versions

| Version | Status | Transport |
|---|---|---|
| 0.2.x (`main`) | Supported | TLS 1.3/1.2 tunnel with pinned self-signed cert + mutual HMAC token; RPC on `127.0.0.1:50054`; `llama-server` on `127.0.0.1:8080` with per-session `--api-key` |
| 0.1.x | **Not supported** | Unauthenticated `ggml-rpc-server` on `0.0.0.0:50053`, unprotected local API. Do not use on untrusted networks. |

## Reporting a vulnerability

- Prefer GitHub's private vulnerability reporting on this repository
  (**Security → Report a vulnerability**).
- If that is unavailable, open a minimal issue asking for a private channel —
  do not post exploit details, pairing tokens, certificates or logs containing
  the `pc1://...&t=...` pair code in public.
- Please include: affected version/commit, Android version(s), steps to
  reproduce, and impact. This is a volunteer project; expect best-effort
  response.

## What is in scope

- The transport layer: `core/PairCode`, `core/CertKit`, `core/TunnelAuth`,
  `core/TlsTunnelServer`, `core/TlsTunnelClient`, `core/Pipe`,
  `core/ApiKeyProxy`, `SecretVault`, `ClusterService`, `ClusterNsd`,
  `MainActivity` and the Android manifest / network security config.
- The native build pin: `scripts/build-binaries.sh` and
  `scripts/verify-llama-build.sh`.
- The desktop harness (`tools/pc/`).

Out of scope: vulnerabilities in upstream `llama.cpp` / `ggml` that are fixed
at the pinned floor (report those upstream), rooted or compromised devices,
hostile Wi-Fi with an attacker who already has a paired token, denial of
service on the local network.

## Security model in one screen

- **Node (compute phone):** `ggml-rpc-server -H 127.0.0.1 -p 50054` only.
  The sole LAN listener is `TlsTunnelServer` bound to one concrete IPv4
  (`<wlan/rndis/eth-ip>:50053`), never `0.0.0.0`.
- **Identity:** self-signed ECDSA P-256 certificate generated on-device,
  stored as PKCS12 in app-private files; its random password and the 128-bit
  pairing token are sealed with AndroidKeyStore AES-256-GCM (`SecretVault`).
- **Pairing:** `pc1://<ipv4>:<port>?fp=<sha256(cert)>&t=<token>` — strict
  parser, IPv4 literal only, redacted from logs. The token is a bearer secret;
  anyone who reads the pair code can use the node while it is reachable.
- **Tunnel auth:** the model phone pins the certificate SHA-256 fingerprint,
  then both sides run a mutual HMAC-SHA256 handshake with fresh 16-byte nonces
  inside TLS. The token itself is never sent over the network.
- **Model phone local API:** `llama-server` binds `127.0.0.1:8080` with a
  random 256-bit `--api-key` per session. The WebView reaches it only through
  `ApiKeyProxy` (loopback, `HttpOnly; SameSite=Strict` cookie bootstrap via
  302, `Authorization: Bearer` injection, `403` without cookie/`X-PC-Auth`).
- **Cleartext:** `usesCleartextTraffic="false"`; the network security config
  permits HTTP only to `127.0.0.1` / `localhost`.
- **Lifetime:** `connectedDevice` foreground service, `PARTIAL_WAKE_LOCK`,
  Wi-Fi lock; readiness timeout is model-size based (≥ 10 min, max 3 h).

Full threat model and residual risks: [docs/SECURITY.md](docs/SECURITY.md).

## Known limitations (by design, not secrets)

- **CVE floor — `llama.cpp` ≥ b8492.** CVE-2026-34159 (CVSS 9.8, unauthenticated
  `ggml-rpc-server` memory corruption → RCE) affects builds before b8492;
  older RPC RCEs (CVE-2024-42478/42479) are fixed in b3561. The checked-in
  binaries are build 11530 (commit `a518119d3`). Run
  `scripts/verify-llama-build.sh` to check this locally. The TLS tunnel is not
  a substitute for the upstream fix.
- **Prebuilt binaries are 4 KB page aligned (`PT_LOAD align 0x1000`).** They
  run in compatibility mode on Android 15+ 16 KB page devices; rebuild with
  `scripts/build-binaries.sh` (`ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`,
  NDK 27.1) for 16 KB-only devices and verify `0x4000` alignment.
- **Auth is TOFU + bearer token, not PKI.** No token/identity rotation UI, no
  revocation list, no per-device clients. Clearing app data on the node
  regenerates identity and token.
- **Android loopback is shared.** The API key/proxy guard protects against
  casual local probing, not against root or a compromised device.
- **mDNS metadata leak.** NSD advertises `_kruko-cluster._tcp.` with the
  certificate fingerprint, port and a device-model-based service name. The
  token is never advertised.
- **No in-flight resume.** Reconnect relaunches `llama-server` up to 3 times
  (1/2/4 s backoff); the current generation is lost.
- **Android 17 / target 37.** `ACCESS_LOCAL_NETWORK` is not implemented; the
  app targets SDK 36.
- **Remote offload, not true split.** `-ngl 99` offloads all layers to the
  node; there is no layer/tensor split or scheduler yet.
- **v0.2 on-device validation pending.** Transport core is covered by 25 JVM
  checks (`tools/pc/run-pc-smoke.sh`); AndroidKeyStore/Conscrypt/NSD/FGS
  behavior on real phones is not yet verified in this repository. The active
  GitHub workflow only builds the debug APK; a workflow definition adding the
  pin check and the smoke test is provided in `ci/github-actions-android.yml`.
