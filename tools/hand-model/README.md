# Dreama Blender Hand & Controller Models (`tools/hand-model/`)

Procedural Blender 5.2 source scripts for Dreama's VR hand mesh (`player/app/src/main/assets/models/hand.mesh`) and PICO-4-style controller mesh (`player/app/src/main/assets/models/controller.room`).

`.blend` files are **not committed** to the repository (they are ignored via `tools/hand-model/.gitignore` because Blender embeds machine-specific paths inside `.blend` headers). Run `build_hand.py` or `build_controller.py` to generate `tools/hand-model/hand.blend` or `tools/hand-model/controller.blend` locally whenever you want to inspect the meshes or rig in Blender.

## Licence

All scripts, geometry, rig definitions, and generated assets in this directory (`build_hand.py`, `build_controller.py`, `check_determinism.sh`) and the exported `player/app/src/main/assets/models/hand.mesh` and `player/app/src/main/assets/models/controller.room` are original work created for Dreama and licensed under the **GNU General Public License v3.0 (GPL-3.0)** (see root [`LICENSE`](../../LICENSE)).

No third-party models, vendor files, scans, textures, logos, trademarks, or Blender add-ons are used; everything is built deterministically from code, and no absolute paths are ever written into committed files.

## Building & Verifying

Run from the repository root (requires Blender 5.2+ in `PATH`, or pass `BLENDER=/path/to/blender`):

```bash
# Regenerate hand.mesh and local tools/hand-model/hand.blend (plus optional Eevee renders)
blender --factory-startup --background \
    --python tools/hand-model/build_hand.py -- \
    --out player/app/src/main/assets/models/hand.mesh \
    --blend tools/hand-model/hand.blend \
    --preview-dir player/app/build/hand-blender-preview

# Regenerate PICO-4-style controller.room and local tools/hand-model/controller.blend
blender --factory-startup --background \
    --python tools/hand-model/build_controller.py -- \
    --out player/app/src/main/assets/models/controller.room \
    --blend tools/hand-model/controller.blend \
    --preview-dir player/app/build/hand-blender-preview

# Verify byte-for-byte determinism for BOTH hand.mesh and controller.room
bash tools/hand-model/check_determinism.sh

# Run host C unit & controller-fit tests (tests both hand.mesh and procedural fallback)
make -C player/app/src/test/cpp clean test

# Render all 15 single-hand + 6 two-hand + lower-button->pinch sequence previews
make -C player/app/src/test/cpp hand-preview
```

## Hand Model Architecture & Skinning Choice (2 Influences per Vertex)

- **Single Source of Truth Skeleton**: `build_hand.py` parses `FINGERS[]`, `THUMB_DIR`, and `THUMB_NAIL` directly from `player/app/src/main/jni/xr-renderer/xr_hand.c` and embeds an exact FNV-1a 32-bit digest (`skeletonHash`) of the rest skeleton in the `hand.mesh` header so the Blender rig and runtime skeleton cannot drift; `handMeshParse()` rejects mismatched hashes at load time, and `test_hand.c` additionally checks every vertex's axial (`ly/len ∈ [-0.08, 1.08]`) and radial (`≤ 12 mm` phalanges, `≤ 20 mm` `thumb_0`) alignment against its primary rest bone.
- **Topology**: All-quad watertight base cage (~864 quads) constructed around the 16-bone runtime skeleton (`wrist` + 5 fingers × 3 phalanges) with organic interdigital webs, curved thumb web (purlicue), thenar/hypothenar pads, cupped palm hollow, dorsal metacarpal tendons, articulated MCP/PIP/DIP knuckles, sculpted nail beds, and a closed fading wrist.
- **Subdivision**: Blender Catmull-Clark Subdivision Surface Level 1 yields **3,458 vertices / 6,912 triangles** (budget: ≤ 4,000 vertices, ≤ 8,000 triangles per hand), followed by a deterministic post-subdivision anatomical sculpt pass.
- **2-bone vs 4-bone skinning**: Each vertex uses **2 normalised bone influences** (`weight0 >= weight1`, `weight0 + weight1 == 1.0`). Because the 16-bone hand skeleton is a clean star tree of 5 independent 3-bone chains branching off a single `wrist` bone, every anatomical hinge (MCP, PIP, DIP, thumb CMC) joins exactly two bones, and interdigital/thumb web valleys anchor cleanly to `wrist` while blending smoothly into each finger's proximal bone. Keeping 2 influences matches the existing GLES 3.0 vertex shader (`HAND_VERTEX_SRC`, 10 floats/vertex) with zero shader or bandwidth overhead on XR2 Gen 1, while tight asymmetric joint loops prevent linear-blend-skinning collapse even at 109° grip flexion.

## Coordinate Frame & Binary Format (`hand.mesh`)

### Coordinate Frame

Authored in **hand space** (same coordinate frame and units as `xr_hand.h` / `xr_hand.c`):
- Right hand laid flat in **metres**
- Wrist crease at the origin `(0, 0, 0)`
- `+Y` along the fingers (toward the middle fingertip, ~0.19 m)
- `+Z` out of the back (dorsal side) of the hand
- `-X` toward the thumb (radial side), `+X` toward the little finger (ulnar side)
- Placed into OpenXR controller grip space at runtime by `handGripMatrix(leftHand, m)`; the left hand mirrors across grip `X` with `GL_CW` front-face winding.

### Binary Layout (`DRMH` v1, Little-Endian)

| Section | Offset | Field | Type | Description |
|---|---|---|---|---|
| **Header** (24 bytes) | 0 | `magic` | `char[4]` | ASCII `"DRMH"` |
| | 4 | `version` | `uint32` | Format version (`1`) |
| | 8 | `vertexCount` | `uint32` | `1 .. 4096` |
| | 12 | `indexCount` | `uint32` | Multiple of 3, `3 .. 24576` |
| | 16 | `boneCount` | `uint32` | Must equal `16` (`HAND_BONE_COUNT`) |
| | 20 | `skeletonHash` | `uint32` | FNV-1a 32-bit digest of rest skeleton (`handSkeletonHash()`) |
| **Vertices** (`40 * N` bytes) | `+0` | `position` | `float32[3]` | `(x, y, z)` in hand space (metres, `|pos| ≤ 0.3`) |
| | `+12` | `normal` | `float32[3]` | Unit outward vertex normal |
| | `+24` | `bone0` | `uint8` | Primary bone index (`0 .. 15`) |
| | `+25` | `bone1` | `uint8` | Secondary bone index (`0 .. 15`) |
| | `+26` | `reserved` | `uint16` | Must be `0` |
| | `+28` | `weight0` | `float32` | Primary bone weight in `[0, 1]` |
| | `+32` | `weight1` | `float32` | Secondary weight in `[0, 1]`, `weight0 + weight1 ≈ 1` |
| | `+36` | `alpha` | `float32` | Wrist fade opacity in `[0, 1]` (`1.0` for `y >= 0`) |
| **Indices** (`2 * M` bytes) | — | `indices` | `uint16[M]` | Counter-clockwise triangle indices, each `< vertexCount` |

The runtime parser (`handMeshParse` in `xr_hand.c`) validates exact file length, magic, version, bone count, rest-skeleton hash (`handSkeletonHash()`), finite floats, `|position| ≤ 0.3 m`, unit normals, bone indices `< 16`, `reserved == 0`, weight bounds and sum `≈ 1`, alpha in `[0, 1]`, and every triangle index `< vertexCount` before touching caller output buffers. If `hand.mesh` is missing or rejected, the renderer logs `hand: model asset rejected (<reason>), using the built-in mesh` and falls back to `handMeshBuild()`.

## PICO-4-Style Controller (`controller.room`)

Because PICO 4's OpenXR runtime exposes no render-model extension and vendor models cannot be redistributed in a GPL-3.0 repository, `build_controller.py` procedurally models a sleek, trademark-free PICO-4-style right controller in OpenXR grip space (metres: `+X` outer/right, `+Y` up, `-Z` forward; mirrored in `X` for the left controller):

- **Design & Components**: Contoured pearl off-white pistol-grip handle with grey wrist-strap heel accent, smoothly flared head with domed satin-black recessed faceplate dish, concave mushroom thumbstick, two domed face buttons (A/B on right, X/Y on left; zero lettering or logos), flush circular menu/system button, contoured cantilevered index trigger, rounded stadium side grip paddle on the inner handle (`-X`), and PICO-4's signature two-tone diagonal sweeping tracking ribbon arch (white inner frame + smoked-charcoal outer IR band, pitched with the faceplate and sweeping top-inner to bottom-outer).
- **Budget & Format**: **1,461 vertices / 1,888 triangles** (86,976 bytes), staying under the 2,000-triangle controller budget in `test_roommesh.c`. Exported directly into Dreama's existing single-part vertex-coloured `MXR3` `.room` format (`xr_roommesh.h`: 1 painted part, `atlas = -1`, 0 atlases, 0 animation channels, sRGB vertex colours with split normals at material/crease boundaries) so zero runtime controller-loading changes are needed.
- **Hand Fit**: All four control anchors (`TRIGGER_FACE`, `STICK`, `LOWER_BUTTON`, `UPPER_BUTTON`) lie within `≤ 2 mm` of the `controller.room` surface, and both `hand.mesh` and the built-in procedural fallback pass all penetration and contact-gap checks in `test_hand` with `xr_hand.c`'s skeleton and thumb transition arcs unchanged (only the palette pinch-hold constants INDEX_HOLD/THUMB_HOLD were retuned for `hand.mesh`).
