#!/usr/bin/env bash
# Downloads Depth Anything V2 Small (Apache-2.0) at a pinned revision, checks every file's
# SHA-256 and converts it to the Core ML package Dreama Host loads:
#   <out-dir>/DepthAnythingV2Small-518x294.mlpackage  (+ LICENSE, NOTICE-Depth-Anything-V2-Small.txt)
#
# Only the Small model is supported. Depth Anything V2 Base and Large are licensed
# CC-BY-NC-4.0 (non-commercial) and are never downloaded or used.
#
# usage: scripts/fetch-model.sh [--weights-dir <dir>] [--out-dir <dir>]
#                               [--deployment-target macOS13|macOS15] [--input image|tensor]
#                               [--validate-images <dir>]
#   --weights-dir   use already-downloaded files from this folder (still SHA-256 checked)
#   --out-dir       default: ~/Library/Application Support/Dreama Host/Models
# environment:
#   DREAMA_MODEL_PYTHON  a Python 3.12 that already has scripts/model-requirements.txt installed;
#                        otherwise host/mac/.model-venv is created (uv if present, else python3.12).
set -euo pipefail

REPO_ID="depth-anything/Depth-Anything-V2-Small-hf"
REVISION="5426e4f0f36572d16453bbda7a8389317b1bef99"
PACKAGE_NAME="DepthAnythingV2Small-518x294.mlpackage"
FILES=(config.json preprocessor_config.json model.safetensors README.md)
sha_for() {
    case "$1" in
        config.json) echo "c56698d3643dde1f83ea2212759e6b31a22b8f827246a36dd007ee8a22b3ff75" ;;
        preprocessor_config.json) echo "d41175c0d889477ca8fc67191e540faef14baf6275157b3fdecf78469e6bbf84" ;;
        model.safetensors) echo "3152477ce0d8d6978d76b995120de97cb5b928701fd0f817769f59e249a16b70" ;;
        README.md) echo "319566441daaac0c5ed83e75a8fd19bae0863f3275e23f147c06fe0906edf6fb" ;;
        *) return 1 ;;
    esac
}

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PACKAGE_DIR="$(dirname "$SCRIPT_DIR")"
VENV="$PACKAGE_DIR/.model-venv"
REQUIREMENTS="$SCRIPT_DIR/model-requirements.txt"

out_dir="$HOME/Library/Application Support/Dreama Host/Models"
weights_dir=""
target="macOS13"
input_kind="image"
validate_images=""

die() { echo "fetch-model: $*" >&2; exit 1; }
say() { echo "fetch-model: $*"; }

while [[ $# -gt 0 ]]; do
    case "$1" in
        --repo)
            [[ $# -ge 2 ]] || die "--repo needs a value"
            if [[ "$2" != "$REPO_ID" ]]; then
                die "only $REPO_ID (Apache-2.0) is supported; refusing '$2'. Depth Anything V2 Base and Large are CC-BY-NC-4.0 and must not be used."
            fi
            shift 2 ;;
        --weights-dir) [[ $# -ge 2 ]] || die "--weights-dir needs a value"; weights_dir="$2"; shift 2 ;;
        --out-dir) [[ $# -ge 2 ]] || die "--out-dir needs a value"; out_dir="$2"; shift 2 ;;
        --deployment-target)
            [[ $# -ge 2 ]] || die "--deployment-target needs a value"
            [[ "$2" == macOS13 || "$2" == macOS15 ]] || die "--deployment-target must be macOS13 or macOS15"
            target="$2"; shift 2 ;;
        --input)
            [[ $# -ge 2 ]] || die "--input needs a value"
            [[ "$2" == image || "$2" == tensor ]] || die "--input must be image or tensor"
            input_kind="$2"; shift 2 ;;
        --validate-images) [[ $# -ge 2 ]] || die "--validate-images needs a value"; validate_images="$2"; shift 2 ;;
        -h|--help) sed -n '2,16p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "unknown option: $1 (see --help)" ;;
    esac
done

sha256_of() { shasum -a 256 "$1" | awk '{print $1}'; }

verify() {  # verify <file> <name>
    local expected actual
    expected="$(sha_for "$2")"
    actual="$(sha256_of "$1")"
    [[ "$actual" == "$expected" ]] || die "SHA-256 mismatch for $2 (expected $expected, got $actual)"
}

work="$(mktemp -d "${TMPDIR:-/tmp}/dreama-model.XXXXXX")"
staging=""
cleanup() {
    rm -rf "$work"
    if [[ -n "$staging" && -e "$staging" ]]; then rm -rf "$staging"; fi
}
trap cleanup EXIT

# 1. Weights: pinned revision, every file checked.
weights="$work/weights"
mkdir -p "$weights"
for name in "${FILES[@]}"; do
    if [[ -n "$weights_dir" ]]; then
        [[ -f "$weights_dir/$name" ]] || die "$weights_dir/$name is missing"
        verify "$weights_dir/$name" "$name"
        ln -s "$(cd "$weights_dir" && pwd)/$name" "$weights/$name"
    else
        url="https://huggingface.co/$REPO_ID/resolve/$REVISION/$name"
        say "downloading $name"
        curl --fail --location --silent --show-error --retry 3 --output "$weights/$name" "$url"
        verify "$weights/$name" "$name"
    fi
done
say "weights verified ($REPO_ID @ ${REVISION:0:12})"

# 2. Python environment.
if [[ -n "${DREAMA_MODEL_PYTHON:-}" ]]; then
    python="$DREAMA_MODEL_PYTHON"
    [[ -x "$python" ]] || die "DREAMA_MODEL_PYTHON is not executable: $python"
else
    python="$VENV/bin/python"
    stamp="$VENV/.requirements.sha256"
    want="$(sha256_of "$REQUIREMENTS")"
    if [[ ! -x "$python" || ! -f "$stamp" || "$(cat "$stamp")" != "$want" ]]; then
        if command -v uv >/dev/null 2>&1; then
            say "creating $VENV with uv"
            uv venv --quiet --allow-existing --python 3.12 "$VENV"
            uv pip install --quiet --python "$python" -r "$REQUIREMENTS"
        elif command -v python3.12 >/dev/null 2>&1; then
            say "creating $VENV with python3.12"
            python3.12 -m venv "$VENV"
            "$python" -m pip install --quiet --upgrade pip
            "$python" -m pip install --quiet -r "$REQUIREMENTS"
        else
            die "need uv or python3.12 to build the conversion environment (or set DREAMA_MODEL_PYTHON)"
        fi
        echo "$want" > "$stamp"
    fi
fi

# 3. Convert into the work dir.
converted="$work/$PACKAGE_NAME"
args=(--weights-dir "$weights" --out "$converted" --deployment-target "$target" --input "$input_kind")
if [[ -n "$validate_images" ]]; then args+=(--validate-images "$validate_images"); fi
"$python" -I "$SCRIPT_DIR/convert_model.py" "${args[@]}"
[[ -f "$converted/Manifest.json" ]] || die "conversion produced no package"

# 4. Install: stage next to the destination, then swap with renames (same volume).
mkdir -p "$out_dir"
dest="$out_dir/$PACKAGE_NAME"
staging="$out_dir/.$PACKAGE_NAME.staging-$$"
rm -rf "$staging"
cp -R "$converted" "$staging"
if [[ -e "$dest" ]]; then
    old="$out_dir/.$PACKAGE_NAME.old-$$"
    mv "$dest" "$old"
    mv "$staging" "$dest"
    rm -rf "$old"
else
    mv "$staging" "$dest"
fi
staging=""
cp "$SCRIPT_DIR/model-license/LICENSE-Apache-2.0.txt" "$out_dir/LICENSE"
cp "$SCRIPT_DIR/model-license/NOTICE-Depth-Anything-V2-Small.txt" "$out_dir/NOTICE-Depth-Anything-V2-Small.txt"
say "installed $dest ($input_kind input, $target)"
