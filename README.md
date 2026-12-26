<div align="center">
  <img src="assets/hero.svg" alt="Phone Cluster — two phones, one local model" width="100%">
</div>

<h1 align="center">PHONE CLUSTER</h1>

<p align="center">
  <strong>Two phones. One model. Zero cloud.</strong><br>
  A tiny open stand for split LLM inference across Android phones using upstream <code>llama.cpp</code> and standard <code>ggml-rpc</code>.
</p>

<p align="center">
  <a href="https://github.com/ggarembroo/phone-cluster/stargazers"><img alt="GitHub stars" src="https://img.shields.io/github/stars/ggarembroo/phone-cluster?style=social"></a>
  <img alt="Release" src="https://img.shields.io/github/v/release/ggarembroo/phone-cluster?display_name=tag&sort=semver">
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white">
  <img alt="llama.cpp" src="https://img.shields.io/badge/llama.cpp-standard-111111">
  <img alt="MIT" src="https://img.shields.io/badge/license-MIT-B8FF3D">
  <img alt="experimental" src="https://img.shields.io/badge/status-experimental-FF6572">
</p>

<p align="center">
  <a href="https://github.com/ggarembroo/phone-cluster/releases/latest"><img alt="Download the APK" src="https://img.shields.io/badge/Download_APK-B8FF3D?style=for-the-badge&logo=android&logoColor=07100a"></a>
</p>

<p align="center">
  <a href="#quick-start">Quick start</a> ·
  <a href="#how-it-works">How it works</a> ·
  <a href="#build">Build</a> ·
  <a href="#security">Security</a> ·
  <a href="#roadmap">Roadmap</a>
</p>

> **This is a public test stand, not the Kruko AI app.** It is deliberately
> bare-bones: upstream inference, one self-contained pair code, and honest measurements.
> No secret sauce.

<p align="center">
  <img src="assets/demo.gif" alt="Phone Cluster pairing and local chat UI preview" width="720">
</p>

<p align="center">
  <sub>UI preview. A real two-phone run and benchmark table will be added after hardware validation.</sub>
</p>

## Why this exists

Running a useful model on one phone is easy. Running a model that does not fit
on one phone is the interesting part.

Phone Cluster is the smallest reproducible answer: one Android phone keeps the
model and the chat UI, the other exposes compute over the local network, and
`llama.cpp` moves tensor work between them through standard `ggml-rpc`.

It is a **reference stand**, not a benchmark leaderboard entry. The point is to
make the moving parts visible, measurable, and replaceable.

## What you get

| | |
|---|---|
| **Pair in seconds** | Host shows a `pc1://` pair code (address, TLS certificate fingerprint, pairing token). Model phone pastes it. No account, no QR service, no cloud broker. |
| **Locked transport** | RPC runs only on loopback behind a TLS 1.3/1.2 tunnel bound to one interface, with a pinned node certificate and a mutual HMAC token handshake. |
| **Local chat** | `llama-server` listens on loopback with a random per-session API key; the WebView's chat UI reaches it through a loopback key-injecting proxy. |
| **Bring your own GGUF** | Pick any compatible model from Android's document picker. Files stay in private app storage. |
| **Measure it** | One tap sends a deterministic completion request and reports decoded tokens per second. |
| **Small surface** | Two native binaries, one activity, no analytics, no telemetry, and no cloud client. |

## How it works

<p align="center">
  <img src="assets/architecture.svg" alt="Phone Cluster architecture" width="860">
</p>

```text
┌──────────────────────────────────────┐         ┌──────────────────────────────────────┐
│  MODEL PHONE                         │         │  COMPUTE NODE                        │
│  WebView ──cookie──► ApiKeyProxy     │         │  TlsTunnelServer <lan-ip>:50053      │
│  llama-server 127.0.0.1:8080         │  TLS    │  TLS 1.3/1.2 + cert pin + HMAC token │
│    --api-key <random>                │◄───────►│              │                       │
│  TlsTunnelClient 127.0.0.1:<local>   │  LAN    │  ggml-rpc-server 127.0.0.1:50054     │
└──────────────────────────────────────┘         └──────────────────────────────────────┘
             ▲
             │  paste pc1://ip:port?fp=...&t=...
             │  (NSD discovery can prefill ip/port/fp)
       pair code
```

`ggml-rpc-server` is started with `-H 127.0.0.1 -p 50054` and is never bound to
a LAN interface. On the node phone the app listens on one concrete IPv4 (or
USB-tethering) address, port `50053`, terminates TLS 1.3/1.2 with an on-device
ECDSA P-256 identity, checks the pairing token and only then relays bytes to
the loopback RPC server.

The model phone launches `llama-server` with `--rpc 127.0.0.1:<tunnelPort>`,
`--host 127.0.0.1`, `--api-key <random per session>`. Its tunnel client dials
the node over pinned TLS. The node does not need the model file. Both sides use
the same pinned build of `llama.cpp` (≥ b8492, see `THIRD_PARTY.md`).

## Quick start

### 1. Install

Download the latest APK from [Releases](https://github.com/ggarembroo/phone-cluster/releases).

```text
Package:  ai.phonecluster.stand
Min:      Android 8.0 (API 26)
ABI:      arm64-v8a
```

Android may warn about installing an app from outside the Play Store. This is a
developer stand. Use a trusted build.

### 2. Host a node

On the phone that will contribute compute:

1. Open **Phone Cluster**.
2. Tap **Host a node**.
3. Connect both phones to the same Wi-Fi, or use USB tethering.
4. Tap **Start node** and tap **Copy** to copy the displayed
   `pc1://<ip>:50053?fp=...&t=...` pair code.

The pair code is a secret (it carries the pairing token). The node is bound to
the selected Wi-Fi/tethering interface only. Do not expose port `50053` to the
internet. While the node runs, a `connectedDevice` foreground service,
partial wake lock and Wi-Fi lock keep it alive with the screen off.

### 3. Run the model

On the phone that will keep the model:

1. Tap **Run a model**.
2. Paste the host's `pc1://` pair code (or tap **Discover (NSD)** to prefill
   address + fingerprint and append the token from the host screen). Several
   codes separated by spaces or commas are tried in order for failover.
3. Choose a `.gguf` file.
4. Tap **Start session**.

The app copies the model into private storage, probes the node over TLS+PING,
starts `llama-server` behind a per-session API key, polls `/health` with a
model-size-based timeout (10 min floor + ~1 MiB/s, capped at 3 h; the old 90 s
limit is gone), and opens the chat UI through the loopback API-key proxy.

### 4. Measure

Tap **Bench** in the chat header. The stand sends a fixed completion request and
shows decoded tokens per second in the header.

## Models

Phone Cluster does not ship model weights. The node does not need weights; only
the model phone does.

Good starting points:

| Model | Size | Why |
|---|---:|---|
| Qwen2.5 0.5B Instruct Q4_K_M | ~400 MB | Fast sanity check, low memory |
| Qwen2.5 1.5B Instruct Q4_K_M | ~1 GB | Good quality / memory balance |
| Llama 3.2 1B Instruct Q4_K_M | ~800 MB | Small dense model with wide tooling support |
| A larger GGUF | 4 GB+ | The actual reason to split across phones |

Use a quantized GGUF that fits the combined memory of both phones with headroom
for the KV cache. `-ngl 99` is the default in this stand, so the node carries the
offloaded layers.

## Build

Requirements:

- JDK 17
- Android SDK 36
- Android NDK 27
- CMake and Ninja
- A Linux/macOS shell, or adapt the CMake command for Windows

### Native binaries

`llama.cpp` is pinned. The script enforces the build-number floor **b8492**
(CVE-2026-34159 is fixed before it), checks out the pinned commit on request,
uses NDK 27.1 with `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` (16 KB pages), and
verifies the built binary embeds the pinned commit:

```bash
export ANDROID_NDK="$HOME/Android/Sdk/ndk/27.1.12297006"
git clone https://github.com/ggml-org/llama.cpp third_party/llama.cpp

LLAMA_DIR="$PWD/third_party/llama.cpp" LLAMA_CHECKOUT=1 \
  scripts/build-binaries.sh

# checks THIRD_PARTY.md / build/llama-build-info.txt and the packaged .so files
scripts/verify-llama-build.sh
```

The pinned commit and the CVE floor table live in
[THIRD_PARTY.md](THIRD_PARTY.md); the update plan for newer `llama.cpp`
builds is there as well. To rebuild for a newer upstream revision, bump
`LLAMA_COMMIT` in `scripts/build-binaries.sh` (build number ≥ 8492 is
mandatory).

### Desktop smoke test (no device needed)

The transport core (`app/src/main/java/ai/phonecluster/stand/core`) has no
Android imports. On a PC with JDK 17:

```bash
tools/pc/run-pc-smoke.sh        # Linux/macOS/Git Bash
# or PowerShell:
tools/pc/run-pc-smoke.ps1 -JavaHome C:\path\to\jdk-17
```

It runs 25 checks: pair-code parsing/rejection, certificate pinning, wrong
token rejection, 256 KiB RPC relay through TLS, PING probe without touching RPC,
dead-primary failover, API-key 401/403/302-cookie flow and WebSocket header
injection. `tools/pc/PcServe.java` is a fixture for manual `openssl s_client`
and `curl` checks (see `work_v3/phone_cluster_secure/README.md`).

Then build the APK:

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew :app:assembleDebug
```

The APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

## Benchmarks

Real device numbers only. See [docs/BENCHMARKS.md](docs/BENCHMARKS.md) for the
measurement protocol and the latest run.

The short version: two phones are not automatically faster than one. This stand
is for models that need more memory than a single device can provide. For a
small model that fits on one phone, run it on one phone.

## Security

v0.2 hardens the transport while staying a two-phone, trusted-LAN stand:

- **No LAN-facing RPC anymore.** `ggml-rpc-server` binds `127.0.0.1:50054`
  only. The only LAN listener is a TLS tunnel on one concrete interface
  address (`<wlan/rndis-ip>:50053`), never `0.0.0.0`.
- **TLS 1.3/1.2 + pinned identity + token.** The node generates a self-signed
  ECDSA P-256 certificate on-device; the model phone pins its SHA-256
  fingerprint from the pair code and then both sides prove knowledge of a
  128-bit pairing token with a mutual HMAC-SHA256 handshake inside TLS. The
  token and the PKCS12 password are sealed with AndroidKeyStore AES-256-GCM.
- **Local API is locked.** `llama-server` binds `127.0.0.1:8080` with a random
  256-bit `--api-key` per session. The WebView talks to a loopback proxy that
  requires a per-session `HttpOnly` cookie and injects the `Authorization`
  header; other probes get `403` (proxy) or `401` (llama-server).
- **Cleartext is off.** `usesCleartextTraffic="false"`; the network security
  config allows HTTP only to `127.0.0.1`/`localhost` for the two loopback
  listeners above.
- **Lifetime.** `connectedDevice` foreground service, partial wake lock and
  Wi-Fi lock keep the node/session alive with the screen off. The readiness
  timeout is now size-based (≥ 10 min, up to 3 h) instead of 90 s.
- **NSD (minimal).** `_kruko-cluster._tcp.` advertises only the certificate
  fingerprint and protocol version; the pairing token is never broadcast.
- **Reconnect/failover.** Endpoint lists are tried in order; if the node link
  drops, `llama-server` is relaunched up to 3 times with 1/2/4 s backoff.
- There is still no cloud account, telemetry, remote model endpoint or
  third-party SDK.

Use a private Wi-Fi network, a hotspot with a strong password, or USB tethering.
Do not port-forward the node. The `pc1://` pair code is a secret: share it only
with your model phone. See [docs/SECURITY.md](docs/SECURITY.md) for the threat
model and the honest residual-risk list, and
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the component map.

## What is deliberately missing

Phone Cluster is intentionally not the production engine.

- no experimental transport layer
- no speculative decoding or draft model
- no automatic layer scheduling
- no model download service
- no resumable inference after a node disappears (the session is relaunched,
  the in-flight generation is lost)
- no 3+ node topology
- no QR renderer/scanner yet (the `pc1://` pair code is QR-ready text and NSD
  discovery is minimal)
- no benchmark claims without device runs

Those belong in a product, not in a readable reference stand.

## Roadmap

- [x] mandatory pairing token + pinned TLS tunnel (v0.2)
- [x] loopback-only RPC and API-key guarded `llama-server` (v0.2)
- [x] `connectedDevice` foreground service + wake lock (v0.2)
- [x] minimal NSD service registration/discovery (v0.2)
- [ ] QR code rendering + scanner for `pc1://` codes
- [ ] USB tether auto-discovery and interface switcher
- [ ] token/identity rotation button and per-device tokens
- [ ] KV-checkpoint resume after reconnect, longer failover soak
- [ ] model presets with memory estimates
- [ ] exportable benchmark JSON
- [ ] three-node topology
- [ ] x86_64 emulator build
- [ ] short demo GIF in every release

## Contributing

The most useful contributions are:

1. A real measurement on a phone pair, with model, quant, Android version, and
   transport.
2. A reproducible failure, especially around RPC connectivity.
3. A smaller, clearer implementation of the same behavior.

Open an issue before a large PR. Keep the scope narrow. No model files, keys, or
generated APKs in pull requests.

## Credits

- [llama.cpp](https://github.com/ggml-org/llama.cpp) and
  [ggml](https://github.com/ggml-org/ggml) for the inference core and RPC backend.
- The Android platform for a surprisingly capable local runtime.
- Everyone who measures instead of guessing.

## License

MIT. See [LICENSE](LICENSE).

If this stand saves you a weekend, leave a star. It helps other people find it.
