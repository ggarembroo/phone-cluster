# Third-party software

## llama.cpp and ggml

Phone Cluster packages two executables built from upstream
[llama.cpp](https://github.com/ggml-org/llama.cpp):

- `llama-server` → `app/src/main/jniLibs/arm64-v8a/libpc_llama_server.so`
- `ggml-rpc-server` → `app/src/main/jniLibs/arm64-v8a/libpc_ggml_rpc_server.so`

llama.cpp and ggml are MIT-licensed. The binaries currently in
`app/src/main/jniLibs/arm64-v8a` were built with:

```text
build 11530, commit a518119d3 (a518119d30cade6260f7494120863428a3fe8ee5)
Android NDK 27.1 (27.1.12297006)
arm64-v8a
android-28
static linking
GGML_RPC=ON, GGML_RPC_RDMA=OFF
LLAMA_BUILD_SERVER=ON
```

`scripts/build-binaries.sh` pins that commit (`LLAMA_COMMIT`), refuses any
checkout whose build number (`git rev-list --count HEAD`) is below **b8492**,
and rebuilds with `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` (16 KB page
alignment for Android 15+ devices). `scripts/verify-llama-build.sh` checks the
packaged binaries and `THIRD_PARTY.md` / `build/llama-build-info.txt`.

### CVE floor

| CVE | Component | Fixed in | Status at pinned build 11530 |
|---|---|---|---|
| CVE-2026-34159 (CVSS 9.8) | `ggml-rpc-server`: unauthenticated client can read/write memory and reach RCE; affects builds **before b8492** | ≥ b8492 | fixed (11530 > 8492) |
| CVE-2024-42478, CVE-2024-42479 | older `ggml-rpc-server` RCE issues | b3561 | fixed |

A build older than b8492 must never be shipped, even inside the new TLS tunnel:
the tunnel only authenticates clients, it is not a substitute for the upstream
fix. Next to the CVE floor, the tunnel is what closes the *unauthenticated*
exposure that upstream `ggml-rpc-server` still has by design.

### Known limitations of the packaged prebuilt binaries

- `readelf -l` shows `PT_LOAD align 0x1000` (4 KB) for the current pair of
  `.so` files. On Android 15+ devices running a 16 KB page kernel they run in
  compatibility mode. Rebuild with `scripts/build-binaries.sh`
  (`ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`) before shipping to 16 KB-only
  devices, then update this table.
- Upstream `ggml-rpc` has no authentication, encryption or reconnect of its
  own. The app compensates with a TLS 1.3/1.2 tunnel, a mutual HMAC token
  handshake and a size-based llama-server readiness timeout; see
  `docs/SECURITY.md` and `docs/ARCHITECTURE.md`.

### Update plan (llama.cpp ≥ b8492, and newer when needed)

1. Use a clean clone of upstream: `git clone https://github.com/ggml-org/llama.cpp`.
2. Choose a commit and check the build number:
   `git rev-list --count <commit>` must be ≥ 8492
   (`git describe --tags` / version output in PRs is not always a build number).
3. Bump `LLAMA_COMMIT` in `scripts/build-binaries.sh` and build:
   ```bash
   LLAMA_DIR=/path/to/llama.cpp LLAMA_CHECKOUT=1 \
   ANDROID_NDK=/path/to/ndk/27.1.12297006 scripts/build-binaries.sh
   ```
4. Run `scripts/verify-llama-build.sh`; it must print `verify-llama-build: OK`.
   Check `readelf -lW app/src/main/jniLibs/arm64-v8a/libpc_llama_server.so`
   for `0x4000` segment alignment when targeting 16 KB page devices.
5. Update the block and CVE table above, bump `versionCode`/`versionName`, run
   the PC smoke test (`tools/pc/run-pc-smoke.sh`) and the Android rollout
   checks from `docs/SECURITY.md` (tunnel port, 401/403 on loopback,
   screen-off session, 5+ GB model load).
6. Keep the previous `.so` pair as a rollback artifact until the new build
   passes the two-phone smoke.

## Models

No model weights are distributed by this repository. Each model has its own
license. Check the model card before redistributing a GGUF file.

## Android

The app uses only the Android platform SDK. It does not bundle analytics, ad
SDKs, or a cloud client, and has no third-party Java dependencies. The TLS
identity is a self-signed ECDSA P-256 certificate generated on-device; the
pairing token and PKCS12 password are sealed with an AndroidKeyStore
AES-256-GCM key.
