#!/usr/bin/env bash
# Verify that build_hand.py and build_controller.py reproduce
# player/app/src/main/assets/models/hand.mesh and controller.room
# byte-identically across independent Blender runs.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
if [ -n "${BLENDER:-}" ]; then
    BLENDER_BIN="$BLENDER"
elif command -v blender >/dev/null 2>&1; then
    BLENDER_BIN="$(command -v blender)"
else
    echo "error: blender not found in PATH (set BLENDER=/path/to/blender)" >&2
    exit 1
fi

if [ ! -x "$BLENDER_BIN" ]; then
    echo "error: blender is not executable at $BLENDER_BIN" >&2
    exit 1
fi

TMPDIR="$(mktemp -d)"
trap 'rm -rf "$TMPDIR"' EXIT

check_asset() {
    local label="$1"
    local script="$2"
    local committed="$3"

    if [ ! -f "$committed" ]; then
        echo "error: committed asset missing at $committed" >&2
        exit 1
    fi

    local out1="$TMPDIR/${label}_run1.bin"
    local out2="$TMPDIR/${label}_run2.bin"

    echo "[$label] Running Blender pass 1..."
    "$BLENDER_BIN" --factory-startup --background \
        --python "$script" -- \
        --out "$out1" --blend "" --preview-dir "" >/dev/null

    echo "[$label] Running Blender pass 2..."
    "$BLENDER_BIN" --factory-startup --background \
        --python "$script" -- \
        --out "$out2" --blend "" --preview-dir "" >/dev/null

    local h_comm h_1 h_2
    h_comm="$(shasum -a 256 "$committed" | awk '{print $1}')"
    h_1="$(shasum -a 256 "$out1" | awk '{print $1}')"
    h_2="$(shasum -a 256 "$out2" | awk '{print $1}')"

    echo "[$label] committed : $h_comm ($(wc -c < "$committed" | tr -d ' ') bytes)"
    echo "[$label] run 1     : $h_1 ($(wc -c < "$out1" | tr -d ' ') bytes)"
    echo "[$label] run 2     : $h_2 ($(wc -c < "$out2" | tr -d ' ') bytes)"

    if [ "$h_1" != "$h_2" ]; then
        echo "FAIL: two fresh runs produced different $label bytes!" >&2
        exit 1
    fi
    if [ "$h_1" != "$h_comm" ]; then
        echo "FAIL: rebuilt $label differs from committed $committed!" >&2
        exit 1
    fi
    echo "PASS: $label is 100% byte-identical across runs and matches committed asset."
}

check_asset "hand.mesh" \
    "$REPO_ROOT/tools/hand-model/build_hand.py" \
    "$REPO_ROOT/player/app/src/main/assets/models/hand.mesh"

check_asset "controller.room" \
    "$REPO_ROOT/tools/hand-model/build_controller.py" \
    "$REPO_ROOT/player/app/src/main/assets/models/controller.room"
