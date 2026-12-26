#!/usr/bin/env bash
set -euo pipefail

# Builds llama-server + ggml-rpc-server for Android and installs them as
# libpc_llama_server.so / libpc_ggml_rpc_server.so.
#
# Supply-chain / CVE policy:
#   * Upstream llama.cpp is pinned to LLAMA_COMMIT (override only consciously).
#   * The revision must have build number >= 8492: CVE-2026-34159 is an
#     unauthenticated RCE in the ggml-rpc server fixed in builds >= b8492.
#   * Set LLAMA_CHECKOUT=1 to detach the llama.cpp checkout at LLAMA_COMMIT
#     before building (use a clean clone).
#   * NDK 27.1 is used with ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON so the
#     binaries are 16 KB page aligned for Android 15+ devices.

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LLAMA_DIR="${LLAMA_DIR:-$ROOT/third_party/llama.cpp}"
BUILD_DIR="${BUILD_DIR:-$ROOT/build/android-arm64}"
NDK="${ANDROID_NDK:-${ANDROID_NDK_HOME:-}}"
ABI="arm64-v8a"
PLATFORM="${ANDROID_PLATFORM:-android-28}"
JOBS="${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)}"

# Verified stand baseline: build 11530 (>= b8492), upstream commit a518119d3.
LLAMA_COMMIT="${LLAMA_COMMIT:-a518119d30cade6260f7494120863428a3fe8ee5}"
LLAMA_MIN_BUILD="${LLAMA_MIN_BUILD:-8492}"
LLAMA_CHECKOUT="${LLAMA_CHECKOUT:-0}"

if [[ -z "$NDK" ]]; then
  echo "Set ANDROID_NDK to an Android NDK 27 path" >&2
  exit 1
fi

if [[ ! -d "$LLAMA_DIR" ]]; then
  echo "llama.cpp not found at $LLAMA_DIR" >&2
  echo "Set LLAMA_DIR or clone https://github.com/ggml-org/llama.cpp there" >&2
  exit 1
fi

if [[ ! -d "$LLAMA_DIR/.git" ]]; then
  echo "$LLAMA_DIR is not a git checkout; cannot verify build number or commit" >&2
  exit 1
fi

if ! git -C "$LLAMA_DIR" cat-file -e "${LLAMA_COMMIT}^{commit}" 2>/dev/null; then
  echo "Pinned commit $LLAMA_COMMIT is not present locally; fetching it..."
  git -C "$LLAMA_DIR" fetch --depth=1 origin "$LLAMA_COMMIT"
fi

if [[ "$LLAMA_CHECKOUT" == "1" ]]; then
  if [[ -n "$(git -C "$LLAMA_DIR" status --porcelain --untracked-files=no)" ]]; then
    echo "Refusing LLAMA_CHECKOUT=1: $LLAMA_DIR has local modifications" >&2
    exit 1
  fi
  git -C "$LLAMA_DIR" checkout --detach "$LLAMA_COMMIT"
fi

HEAD_COMMIT="$(git -C "$LLAMA_DIR" rev-parse HEAD)"
HEAD_SHORT="$(git -C "$LLAMA_DIR" rev-parse --short HEAD)"
BUILD_NUMBER="$(git -C "$LLAMA_DIR" rev-list --count HEAD)"

if (( BUILD_NUMBER < LLAMA_MIN_BUILD )); then
  echo "ERROR: llama.cpp build $BUILD_NUMBER is older than b${LLAMA_MIN_BUILD}." >&2
  echo "       CVE-2026-34159 (ggml-rpc server, CVSS 9.8, fixed before b8492) is not fixed there." >&2
  exit 1
fi

if [[ "$HEAD_COMMIT" != "$LLAMA_COMMIT"* && "$LLAMA_COMMIT" != "$HEAD_COMMIT"* ]]; then
  echo "WARNING: llama.cpp HEAD $HEAD_COMMIT differs from pinned $LLAMA_COMMIT (set LLAMA_CHECKOUT=1 to enforce)" >&2
fi
if [[ -n "$(git -C "$LLAMA_DIR" status --porcelain --untracked-files=no)" ]]; then
  echo "WARNING: llama.cpp worktree has local modifications; the binary will not match the pinned commit" >&2
fi

echo "llama.cpp: build $BUILD_NUMBER (>= b${LLAMA_MIN_BUILD}), commit $HEAD_COMMIT"

cmake -S "$LLAMA_DIR" -B "$BUILD_DIR" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ABI" \
  -DANDROID_PLATFORM="$PLATFORM" \
  -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
  -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_SHARED_LIBS=OFF \
  -DGGML_RPC=ON \
  -DGGML_RPC_RDMA=OFF \
  -DLLAMA_BUILD_SERVER=ON \
  -DLLAMA_BUILD_TESTS=OFF

cmake --build "$BUILD_DIR" --target llama-server ggml-rpc-server -j "$JOBS"

OUT="$ROOT/app/src/main/jniLibs/$ABI"
mkdir -p "$OUT"
cp "$BUILD_DIR/bin/llama-server" "$OUT/libpc_llama_server.so"
cp "$BUILD_DIR/bin/ggml-rpc-server" "$OUT/libpc_ggml_rpc_server.so"

if command -v llvm-strip >/dev/null 2>&1; then
  llvm-strip --strip-all "$OUT/libpc_llama_server.so" "$OUT/libpc_ggml_rpc_server.so"
elif [[ -x "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" ]]; then
  STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
  "$STRIP" --strip-all "$OUT/libpc_llama_server.so" "$OUT/libpc_ggml_rpc_server.so"
fi

if command -v strings >/dev/null 2>&1; then
  if ! strings -a "$OUT/libpc_llama_server.so" | grep -q "$HEAD_SHORT"; then
    echo "ERROR: built llama-server does not embed commit $HEAD_SHORT; refusing to ship" >&2
    exit 1
  fi
fi

INFO="$ROOT/build/llama-build-info.txt"
mkdir -p "$(dirname "$INFO")"
cat > "$INFO" <<EOF
build=${BUILD_NUMBER}
commit=${HEAD_COMMIT}
pinned=${LLAMA_COMMIT}
min_build=${LLAMA_MIN_BUILD}
abi=${ABI}
platform=${PLATFORM}
EOF

echo "wrote $OUT (build $BUILD_NUMBER, commit $HEAD_COMMIT)"
echo "remember to update THIRD_PARTY.md and run scripts/verify-llama-build.sh"
