#!/usr/bin/env bash
set -euo pipefail

# Runs the pure-Java transport/API-key smoke test on a desktop JVM (JDK 17+).
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
OUT="$ROOT/build/pc/classes"
WORK="$ROOT/build/pc/work"
rm -rf "$OUT" "$WORK"
mkdir -p "$OUT" "$WORK"

"$JAVAC" -encoding UTF-8 -nowarn -source 17 -target 17 -d "$OUT" \
  "$ROOT"/app/src/main/java/ai/phonecluster/stand/core/*.java \
  "$ROOT"/tools/pc/PcHarness.java \
  "$ROOT"/tools/pc/PcServe.java

"$JAVA" -cp "$OUT" PcHarness "$WORK"
