# Security model (v0.2 transport hardening)

Phone Cluster is still a developer stand for two phones owned by the same
operator, not a hardened multi-tenant service. v0.2 removes the two worst
defaults of v0.1: an unauthenticated RPC listener on `0.0.0.0:50053` and an
unprotected `127.0.0.1:8080` API reachable by every app on the model phone.

## What is exposed

### Compute node

```text
ggml-rpc-server   -H 127.0.0.1 -p 50054 -t <2..4>     (loopback only)
TlsTunnelServer   <one selected Wi-Fi/RNDIS IPv4>:50053  (LAN-facing)
```

- `ggml-rpc-server` never binds a LAN address. The old `-H 0.0.0.0` is gone.
- The only LAN listener is the TLS tunnel bound to the concrete IPv4 returned
  by the interface picker (`wlan*`, `rndis*`/USB tethering preferred). It is
  not bound to `0.0.0.0`, so cellular and other interfaces are not exposed.
- TLS 1.3 (TLS 1.2 on Android 8/9) with a self-signed ECDSA P-256 certificate
  generated on-device on first start. Key + certificate live in an app-private
  PKCS12 file (`files/node-identity.p12`); its random password and the 128-bit
  pairing token are sealed with a non-exportable AES-256-GCM key in
  **AndroidKeyStore** (`SecretVault`) before being written to SharedPreferences.
- The model phone pins the node certificate by the SHA-256 fingerprint carried
  in the pair code (`X509TrustManager` in `CertKit`), so a self-signed
  certificate is not accepted blindly: it must match the code that was paired.
- Inside TLS both sides run a mutual HMAC-SHA256 handshake with fresh 16-byte
  nonces (`TunnelAuth`): server proves knowledge of the token first, then the
  client. The token itself never goes on the wire. `kind=PING` answers `PONG`
  without opening a connection to `ggml-rpc-server`; `kind=RPC` pipes bytes to
  loopback RPC.
- Only one RPC client is relayed at a time; extra clients are rejected while
  the RPC session is active.

### Model phone

```text
llama-server   --host 127.0.0.1 --port 8080 --api-key <random 256-bit/session>
ApiKeyProxy    127.0.0.1:<ephemeral>   (only HTTP listener used by WebView)
TlsTunnelClient 127.0.0.1:<ephemeral>  (llama-server --rpc target)
```

- `llama-server` requires `Authorization: Bearer <api-key>` on `/completion`
  and the other API routes (`/health` and UI assets are public upstream).
  The key is random per session and passed as an argv argument to a process
  with the same UID; it is never stored or logged.
- The bundled WebView UI cannot add that header itself, so it talks to
  `ApiKeyProxy` on another loopback port. The initial WebView URL carries a
  one-time query secret (`?pc_auth=...`); the proxy trades it for an `HttpOnly;
  SameSite=Strict` cookie via 302 and strips it from `Location`. Every
  upstream request gets `Authorization: Bearer <api-key>` injected; requests
  without the cookie (or `X-PC-Auth` header for native calls) get `403`.
  WebSocket upgrades are proxied with the injected header as well.
- A request from another app on the phone without the per-session cookie hits
  `403` on the proxy; hitting `llama-server` directly without the key returns
  `401`.

### Cleartext policy

`AndroidManifest.xml` has `usesCleartextTraffic="false"` and a
`network_security_config.xml` whose base config forbids cleartext. The only
exceptions are `127.0.0.1` and `localhost` (the two loopback HTTP listeners
above). Phone-to-phone traffic is raw `SSLSocket`, which is not affected by the
cleartext policy and has no plaintext fallback.

### Lifecycle

`ClusterService` is a foreground service of type `connectedDevice` with
`PARTIAL_WAKE_LOCK`, a Wi-Fi lock (`WIFI_MODE_FULL_LOW_LATENCY` on Android 10+,
`WIFI_MODE_FULL_HIGH_PERF` below) and an ongoing notification with a Stop
action. It is started only from the visible Activity. `POST_NOTIFICATIONS` is
requested on Android 13+. `ProcessController.stop()` no longer calls
`waitFor()` on the UI thread.

### Discovery

The node registers `_kruko-cluster._tcp.` via `NsdManager` with TXT
`fp=<certificate fingerprint>` and `v=1`. The token is **never** advertised
over mDNS. Discovery is a convenience only; the model phone still needs the
pair code (or at least its `t=` part). The service name contains the device
model (e.g. `phone-cluster-Pixel8`), which is visible on the LAN.

## Pair code

```text
pc1://<ipv4>:<port>?fp=<base64url sha256(cert DER), 32 bytes>&t=<base64url token, 16 bytes>
```

- Strict parser: IPv4 literal only, port 1–65535, canonical base64url, no
  unknown parameters. Plain `host:port` input is rejected.
- Several codes separated by whitespace/commas are accepted (up to 4). They
  are tried in order on every new local connection; the last working endpoint
  is preferred first (failover at connect time).
- The code is a **bearer secret**: anyone who reads it (clipboard, screenshot,
  shoulder surfing) can use the node while it is reachable. `PairCode.toString()`
  and all logs are redacted (`fp=abcd1234..&t=***`); only the UI shows the full
  code on the host screen and copies it on request.

## Token / identity rotation

There is no rotation button yet. Clearing app data (or reinstalling) on the
node regenerates both the pairing token and the TLS identity; every model
phone must then pair with the new code.

## Residual risks (honest list)

- **Self-signed TOFU, not PKI.** Trust comes from the pair code fingerprint.
  If the pair code is intercepted *before* first pairing, the attacker can
  substitute their own node; there is no out-of-band SAS comparison yet.
- **Bearer token.** No per-device client identity or revocation list; one
  token for all model phones.
- **Loopback is shared on Android.** The API-key proxy protects against apps
  that just probe `127.0.0.1:8080`, but a malicious app with root, accessibility
  abuse, or the ability to read the WebView cookie store / process memory on a
  compromised device is out of scope.
- **ggml-rpc inside TLS is vanilla.** No application-layer message
  authentication beyond TLS, no fuzzing limits on RPC frames, and the node
  still trusts an authenticated client with its compute and memory. Never
  pair with a device you do not control. Build must be ≥ b8492
  (CVE-2026-34159); see `THIRD_PARTY.md`.
- **No mid-generation resume.** When the TLS connection drops, `llama-server`
  is restarted by the app up to 3 times (1/2/4 s backoff) and the current
  generation is lost. There is no KV checkpoint restore yet.
- **mDNS metadata leak.** Fingerprint, port and device-model service name are
  visible on the LAN.
- **Android 17 / target 37.** `ACCESS_LOCAL_NETWORK` is not implemented; the
  app still targets SDK 36, where `INTERNET` covers local-network access.
- **Vendor power managers.** MIUI/EMUI/One UI and the phantom process killer
  can still kill native child processes; the app does not auto-request battery
  optimization exemption. Keep the screen off only after a short real-device
  soak test.
- **Prebuilt binaries are 4 KB page aligned.** Rebuild with
  `scripts/build-binaries.sh` for 16 KB page devices (Android 15+).

## Threat model

In scope:

- a trusted local network (private Wi-Fi, hotspot, USB tethering)
- two devices owned by the same operator
- curious/opportunistic apps on the model phone probing `localhost:8080`
- a casual LAN peer probing port `50053` without the pair code
- screen-off operation and loading a multi-GB model without a 90 s timeout

Out of scope:

- hostile LAN with a paired attacker, internet exposure, NAT traversal
- rooted/compromised devices, malicious system apps, side channels
- multi-tenant isolation, per-request audit, production PKI / revocation
- confidentiality of prompts/weights from the node itself (the node computes
  on them by design)
