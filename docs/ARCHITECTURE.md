# Architecture (v0.2)

Phone Cluster is a two-process system on two Android phones, wrapped in an
app-level authenticated transport.

```text
MODEL PHONE                                              COMPUTE NODE
┌───────────────────────────────────────────┐            ┌──────────────────────────────────────────┐
│ Android app (FGS connectedDevice)         │            │ Android app (FGS connectedDevice)        │
│                                           │            │                                          │
│ WebView ──cookie──► ApiKeyProxy           │            │                     TlsTunnelServer     │
│  127.0.0.1:<ephemeral>  │ +Bearer key      │            │  <lan-ip>:50053  TLS 1.3/1.2 + pin + HMAC│
│                    llama-server            │            │        │ authenticated                 │
│                    127.0.0.1:8080          │  TLS 1.3/  │        ▼                                 │
│                    --api-key <random>      │◄──1.2──────►│  ggml-rpc-server 127.0.0.1:50054         │
│                        │ --rpc             │   tokens   │  (loopback only, -H 127.0.0.1)           │
│                        ▼                   │            │                                          │
│ TlsTunnelClient 127.0.0.1:<ephemeral>      │            │  + NSD _kruko-cluster._tcp (fp, v=1)     │
│  pins cert fingerprint, proves token       │            │  + AndroidKeyStore: token + p12 password │
└───────────────────────────────────────────┘            └──────────────────────────────────────────┘
```

## Transport components (`ai.phonecluster.stand.core`, pure Java, no Android imports)

| Class | Role |
|---|---|
| `PairCode` | Strict `pc1://ipv4:port?fp=...&t=...` parser/formatter, list parser for failover, redacted `toString()`. |
| `CertKit` | Self-signed ECDSA P-256 X.509 v3 certificate generator (DER built in-process), PKCS12 identity load/create, pinned client `SSLContext` (SHA-256 fingerprint), TLS 1.3/1.2 protocol selection. |
| `TunnelAuth` | Mutual HMAC-SHA256 token handshake inside TLS with 16-byte nonces; kinds `RPC` (0) and `PING` (1). |
| `TlsTunnelServer` | Node: listens on one concrete LAN IPv4 :50053, terminates TLS, authenticates, replies `PONG` for PING or pipes one RPC client to loopback `ggml-rpc-server` (extra clients rejected while busy). |
| `TlsTunnelClient` | Model phone: owns `127.0.0.1:<ephemeral>` for `llama-server --rpc`, dials pinned TLS to the endpoints in order, runs token handshake, pipes bytes. Keeps listening across reconnects; `probe()` does a PING-only health check. |
| `ApiKeyProxy` | Loopback HTTP guard for the WebView: cookie bootstrap via 302, `Authorization: Bearer <api-key>` injection, WebSocket upgrade passthrough, 403 without cookie/`X-PC-Auth`. |
| `Pipe` | Bidirectional 64 KiB relay with TCP_NODELAY applied by callers; closes both sides when either ends. |

These classes have no Android dependencies, so `tools/pc/PcHarness.java` runs
them on a desktop JVM against fake RPC and fake llama-server endpoints (25
checks).

## Android layer (`ai.phonecluster.stand`)

| Class | Role |
|---|---|
| `MainActivity` | UI, role orchestration, interface selection, process control, health polling, API-key guarded bench. |
| `ClusterService` | FGS `connectedDevice` + `PARTIAL_WAKE_LOCK` + `WifiLock` + notification with Stop. |
| `SecretVault` | AndroidKeyStore AES-256-GCM seal/unseal for the pairing token and PKCS12 password. |
| `ClusterNsd` | Minimal `NsdManager` registration/discovery for `_kruko-cluster._tcp.`; publishes only `fp` and `v=1`. |

## Roles

### Compute node

1. Pick the best non-loopback IPv4 (`192.168.42.x`, `rndis`/USB, `wlan*`, `eth*`).
2. Load/create AndroidKeyStore-sealed PKCS12 identity and 128-bit pairing token.
3. Start `ggml-rpc-server -H 127.0.0.1 -p 50054 -t <2..4>` (loopback only).
4. Start `TlsTunnelServer` bound to `<selected-ip>:50053`.
5. Show/copy `pc1://<ip>:50053?fp=<fp>&t=<token>`, register NSD, start FGS.

The old `-H 0.0.0.0` is gone. If the selected interface changes (Wi-Fi → USB
tethering), stop and restart the node: the pair code changes with the address.

### Model phone

1. Parse one or more `pc1://` codes from the pair field (or prefill the
   address + fingerprint from NSD and paste the token part).
2. Start `TlsTunnelClient` on loopback and `probe()` the node(s) with TLS +
   PING (`PONG`), so the first real RPC connection does not fail silently.
3. Start `ApiKeyProxy` on loopback, start FGS, generate a random 256-bit API key.
4. Launch `llama-server -m <gguf> --rpc 127.0.0.1:<tunnelPort> --host 127.0.0.1
   --port 8080 --api-key <key> -ngl 99 -c 2048 -t <2..4>`.
5. Poll `http://127.0.0.1:8080/health` until HTTP 200. Timeout:
   `10 min + modelBytes / (1 MiB/s)`, capped at 3 hours (the old fixed 90 s is
   gone). Progress is logged every 15 s.
6. Open the WebView on `ApiKeyProxy.webViewUrl()`; `BENCH` sends its own
   `Authorization` header directly to `127.0.0.1:8080`.

### Reconnect and failover

- **Connect-time failover:** each local connection from `llama-server` to
  `TlsTunnelClient` tries endpoints starting with the last known good one;
  a dead primary falls through to the next pair code (TLS connect + handshake
  timeout 5 s each).
- **Reconnect after link loss:** `onExit` of `llama-server` while in chat and
  not intentionally stopped schedules a relaunch against the same loopback
  tunnel port with 1 s / 2 s / 4 s backoff, up to 3 retries, then ends the
  session. Health polling resumes. The in-flight generation is lost.
- **Heartbeat primitive:** `TlsTunnelClient.probe()` performs TLS + token +
  PING/PONG without touching `ggml-rpc-server` (it stays single-client).

## Pairing and discovery

- Pair code format: `pc1://<ipv4>:<port>?fp=<sha256(cert)>&t=<token>`.
- NSD: host registers `_kruko-cluster._tcp.` with TXT `fp`, `v=1`; model phone
  "DISCOVER (NSD)" lists found nodes and prefills `pc1://host:port?fp=...&t=`.
  The token is not broadcast; paste the full code (or token) from the host.
- Manual paste of the full code remains the primary, always-works path (mDNS
  does not cross client isolation or different APs).

## Process control and lifecycle

- Native binaries are packaged as `.so` files and executed from
  `ApplicationInfo.nativeLibraryDir`; stdout/stderr are streamed into the log.
- `ProcessController.stop()` calls `destroy()` and waits up to 3 s for exit on
  a daemon thread, then `destroyForcibly()`; it never blocks the UI thread.
- While a role runs, `ClusterService` keeps the process alive with the screen
  off; pressing Back/END/Stop (or swiping the Activity away) stops the role and
  the service. A background Activity destroyed by the system does not stop an
  active FGS role.
- `ClusterService.start()` catches `RuntimeException` (Android 12+ can refuse
  an FGS start if the app slipped to the background), so the session fails soft
  instead of crashing.

## Data flow

Only tensor work and RPC control messages cross the LAN, now inside TLS. The
model file stays on the model phone. The token and TLS private key never leave
their devices in plaintext.

## Deliberate boundaries

This stand uses upstream `llama.cpp` behavior only. It does not contain:

- a custom transport protocol on top of the TLS tunnel
- draft-model acceleration
- automatic layer scheduling or true layer/tensor split (all layers are offloaded to the RPC node with `-ngl 99`; see README "Scope")
- remote model transfer
- production PKI, token rotation or per-device revocation
