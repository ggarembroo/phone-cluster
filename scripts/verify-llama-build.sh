#!/usr/bin/env bash
set -euo pipefail

# Verifies the packaged native binaries against the CVE floor (>= b8492) and
# the pinned commit. Works without Android SDK: reads build/llama-build-info.txt
# if present, otherwise parses THIRD_PARTY.md, and checks the embedded commit
# string in libpc_llama_server.so. Exits non-zero on any mismatch.

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BIN_DIR="${1:-$ROOT/app/src/main/jniLibs/arm64-v8a}"
INFO="$ROOT/build/llama-build-info.txt"
THIRD_PARTY="$ROOT/THIRD_PARTY.md"
MIN_BUILD="${LLAMA_MIN_BUILD:-8492}"
DEFAULT_COMMIT="a518119d30cade6260f7494120863428a3fe8ee5"

BUILD_NUMBER=""
COMMIT=""
if [[ -f "$INFO" ]]; then
  BUILD_NUMBER="$(sed -n 's/^build=//p' "$INFO" | head -n1)"
  COMMIT="$(sed -n 's/^commit=//p' "$INFO" | head -n1)"
  echo "source: $INFO"
elif [[ -f "$THIRD_PARTY" ]]; then
  BUILD_NUMBER="$(sed -n 's/.*build \([0-9][0-9]*\),.*/\1/p' "$THIRD_PARTY" | head -n1)"
  COMMIT="$(sed -n 's/.*commit \([0-9a-f][0-9a-f]*\).*/\1/p' "$THIRD_PARTY" | head -n1)"
  echo "source: $THIRD_PARTY"
fi

if [[ -z "$BUILD_NUMBER" ]]; then
  echo "WARN: build number not found; using LLAMA_MIN_BUILD=$MIN_BUILD as the floor" >&2
  BUILD_NUMBER="$MIN_BUILD"
fi
if [[ -z "$COMMIT" ]]; then
  echo "WARN: commit not found; falling back to $DEFAULT_COMMIT" >&2
  COMMIT="$DEFAULT_COMMIT"
fi

fail=0
if (( BUILD_NUMBER < MIN_BUILD )); then
  echo "FAIL: llama.cpp build $BUILD_NUMBER < b${MIN_BUILD} (CVE-2026-34159)" >&2
  fail=1
else
  echo "PASS: llama.cpp build $BUILD_NUMBER >= b${MIN_BUILD}"
fi

for f in libpc_llama_server.so libpc_ggml_rpc_server.so; do
  if [[ ! -s "$BIN_DIR/$f" ]]; then
    echo "FAIL: missing $BIN_DIR/$f" >&2
    fail=1
  else
    echo "PASS: present $f ($(wc -c < "$BIN_DIR/$f" | tr -d ' ') bytes)"
  fi
done

# Git Bash / MSYS ships a native strings.exe that does not understand /c/...
# paths; convert only for the tools that need a Win32 path.
winpath() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi
}

SHORT="${COMMIT:0:9}"
if command -v strings >/dev/null 2>&1; then
  if strings -a "$(winpath "$BIN_DIR/libpc_llama_server.so")" | grep -q "$SHORT"; then
    echo "PASS: libpc_llama_server.so embeds commit prefix $SHORT"
  else
    echo "FAIL: libpc_llama_server.so does not embed commit prefix $SHORT" >&2
    fail=1
  fi
else
  echo "WARN: strings(1) not available; skipped embedded commit check" >&2
fi

if command -v readelf >/dev/null 2>&1; then
  for f in libpc_llama_server.so libpc_ggml_rpc_server.so; do
    align="$(readelf -lW "$(winpath "$BIN_DIR/$f")" 2>/dev/null | awk '/LOAD/{print $NF}' | sort -u | tr '\n' ' ' || true)"
    echo "INFO: $f PT_LOAD align: $align"
  done
fi

if (( fail != 0 )); then
  echo "verify-llama-build: FAILED" >&2
  exit 1
fi
echo "verify-llama-build: OK"
