#!/usr/bin/env python3
"""
Build the Dreama VR hand mesh and 16-bone armature from scratch in Blender,
exporting:
  - player/app/src/main/assets/models/hand.mesh  (compact binary runtime asset)
  - tools/hand-model/hand.blend                  (inspectable rigged Blender file)
  - player/app/build/hand-blender-preview/*.png  (optional 3-angle Eevee renders)

Licence: GNU General Public License v3.0 (GPL-3.0), same as Dreama.
Everything is generated procedurally from this script with no third-party
models, scans, textures, or add-ons.

Run from the repository root:
  blender --factory-startup --background \
      --python tools/hand-model/build_hand.py -- \
      --out player/app/src/main/assets/models/hand.mesh \
      --blend tools/hand-model/hand.blend \
      --preview-dir player/app/build/hand-blender-preview

Coordinate frame (hand space, matching xr_hand.h / xr_hand.c):
  - Right hand laid flat in metres
  - Wrist crease at origin (0, 0, 0)
  - +Y along fingers (toward middle fingertip)
  - +Z out of the back (dorsal side) of the hand
  - -X toward the thumb (radial side), +X toward the little finger (ulnar side)
  - Left hand is mirrored across grip X at runtime by handGripMatrix / GL_CW.

Binary format (hand.mesh, little-endian, version 1):
  Header (24 bytes):
    char[4]  magic         = "DRMH"
    uint32   version       = 1
    uint32   vertexCount   (1 .. 4096)
    uint32   indexCount    (multiple of 3, <= 24576)
    uint32   boneCount     = 16
    uint32   skeletonHash  (FNV-1a 32-bit digest of rest skeleton from xr_hand.c)
  Vertices (vertexCount * 40 bytes):
    float32[3] position    (x, y, z in hand space, metres, |pos| <= 0.3)
    float32[3] normal      (unit outward normal)
    uint8      bone0       (primary bone index, 0..15)
    uint8      bone1       (secondary bone index, 0..15)
    uint16     reserved    = 0
    float32    weight0     (>= weight1, weight0 + weight1 == 1.0)
    float32    weight1
    float32    alpha       (wrist opacity in [0, 1]; 1.0 for y >= 0)
  Indices (indexCount * 2 bytes):
    uint16[indexCount]     (CCW triangle indices)
"""

import argparse
import math
import os
import re
import struct
import sys

import bmesh
import bpy
from mathutils import Matrix, Vector

# ---------------------------------------------------------------------------
# Skeleton specification — parsed directly from xr_hand.c (single source of truth)

HAND_BONE_WRIST = 0
HAND_BONE_COUNT = 16

BONE_NAMES = [
    "wrist",
    "thumb_0", "thumb_1", "thumb_2",
    "index_0", "index_1", "index_2",
    "middle_0", "middle_1", "middle_2",
    "ring_0", "ring_1", "ring_2",
    "pinky_0", "pinky_1", "pinky_2",
]


def _load_skeleton_from_xr_hand():
    """Parse FINGERS[], THUMB_DIR, and THUMB_NAIL directly from xr_hand.c."""
    repo_root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    src_path = os.path.join(repo_root, "player", "app", "src", "main", "jni", "xr-renderer", "xr_hand.c")
    with open(src_path, "r", encoding="utf-8") as f:
        text = f.read()

    # Strip // line comments before parsing initialisers
    clean = re.sub(r"//[^\n]*", "", text)

    m_fingers = re.search(
        r"static\s+const\s+FingerSpec\s+FINGERS\s*\[\s*HAND_FINGERS\s*\]\s*=\s*\{(.*?)\};",
        clean, re.DOTALL)
    if not m_fingers:
        raise RuntimeError(f"Could not locate FINGERS[] in {src_path}")

    fnum = r"[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?f?"
    entry_re = re.compile(
        r"\{\s*\{\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*\}\s*,"
        r"\s*(" + fnum + r")\s*,"
        r"\s*\{\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*\}\s*,"
        r"\s*\{\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*\}\s*\}"
    )
    entries = entry_re.findall(m_fingers.group(1))
    if len(entries) != 5:
        raise RuntimeError(f"Expected 5 FINGERS[] entries in {src_path}, got {len(entries)}")

    def pf(s):
        return float(s.rstrip("fF"))

    specs = []
    for e in entries:
        knuckle = Vector((pf(e[0]), pf(e[1]), pf(e[2])))
        fan = pf(e[3])
        lengths = (pf(e[4]), pf(e[5]), pf(e[6]))
        radii = (pf(e[7]), pf(e[8]), pf(e[9]), pf(e[10]))
        specs.append((knuckle, fan, lengths, radii))

    def parse_vec3(name):
        m = re.search(
            r"static\s+const\s+Vec3\s+" + name + r"\s*=\s*\{\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*,\s*(" + fnum + r")\s*\}\s*;",
            clean)
        if not m:
            raise RuntimeError(f"Could not locate {name} in {src_path}")
        return Vector((pf(m.group(1)), pf(m.group(2)), pf(m.group(3))))

    return specs, parse_vec3("THUMB_DIR"), parse_vec3("THUMB_NAIL")


FINGER_SPECS, THUMB_DIR, THUMB_NAIL = _load_skeleton_from_xr_hand()

HAND_MESH_MAGIC = b"DRMH"
HAND_MESH_VERSION = 1
HAND_MESH_VERTS_MAX = 4096
HAND_MESH_INDICES_MAX = 24576


def clamp01(v):
    return 0.0 if v < 0.0 else (1.0 if v > 1.0 else v)


def smoothstep(e0, e1, x):
    t = clamp01((x - e0) / (e1 - e0))
    return t * t * (3.0 - 2.0 * t)


def lerp(a, b, t):
    return a + (b - a) * t


def finger_axes(finger):
    """Exact match with fingerAxes() in xr_hand.c: returns (x, y, z) unit Vectors."""
    if finger == 0:
        y = THUMB_DIR.normalized()
        z = (THUMB_NAIL - y * THUMB_NAIL.dot(y)).normalized()
    else:
        fan = FINGER_SPECS[finger][1]
        y = Vector((-math.sin(fan), math.cos(fan), 0.0))
        z = Vector((0.0, 0.0, 1.0))
    x = y.cross(z)
    return x, y, z


def bone_rest_frame(bone):
    """Exact match with handRestFrame() in xr_hand.c: returns (x, y, z, origin)."""
    if bone == HAND_BONE_WRIST:
        return (Vector((1.0, 0.0, 0.0)),
                Vector((0.0, 1.0, 0.0)),
                Vector((0.0, 0.0, 1.0)),
                Vector((0.0, 0.0, 0.0)))
    finger = (bone - 1) // 3
    joint = (bone - 1) % 3
    x, y, z = finger_axes(finger)
    knuckle, _, lengths, _ = FINGER_SPECS[finger]
    head = knuckle.copy()
    for j in range(joint):
        head += y * lengths[j]
    return x, y, z, head


def bone_parent(bone):
    if bone <= HAND_BONE_WRIST or bone >= HAND_BONE_COUNT:
        return -1
    joint = (bone - 1) % 3
    return HAND_BONE_WRIST if joint == 0 else bone - 1


def bone_length(bone):
    if bone <= HAND_BONE_WRIST or bone >= HAND_BONE_COUNT:
        return 0.0
    return FINGER_SPECS[(bone - 1) // 3][2][(bone - 1) % 3]


def finger_point(finger, local_x, local_y, local_z):
    """Convert point in finger root rest frame (origin at knuckle) to hand space."""
    x, y, z = finger_axes(finger)
    knuckle = FINGER_SPECS[finger][0]
    return knuckle + x * local_x + y * local_y + z * local_z


# ---------------------------------------------------------------------------
# Cross-section shape helpers (anatomical finger & palm profiles)

def finger_cross_section(rx, rz_dorsal, rz_palmar, flat_dorsal=0.0, pad_palmar=0.0,
                         squareness=2.12):
    """
    Returns 8 (lx, lz) offsets around a finger cross-section in order:
      0: d0 (radial-dorsal,  -x, +z)
      1: d1 (top-dorsal,      0, +z)
      2: d2 (ulnar-dorsal,   +x, +z)
      3: u  (ulnar-mid,      +x,  0)
      4: p2 (ulnar-palmar,   +x, -z)
      5: p1 (bottom-palmar,   0, -z)
      6: p0 (radial-palmar,  -x, -z)
      7: r  (radial-mid,     -x,  0)
    Slightly squarer on the dorsal bone side, rounder on the fleshy palmar pad.
    """
    diag_d = (0.5 ** (1.0 / (squareness + 0.12)))
    diag_p = (0.5 ** (1.0 / 2.02))  # rounder palmar corners match anatomical fat pad & controller clearance
    c_dx = diag_d * 0.96
    c_dz = diag_d * (1.0 - 0.14 * flat_dorsal)
    c_px = diag_p * 0.93
    c_pz = diag_p * (1.0 + 0.05 * pad_palmar)

    return [
        (-rx * c_dx,  rz_dorsal * c_dz),                       # 0: d0 (radial-dorsal)
        (0.0,         rz_dorsal * (1.0 - 0.08 * flat_dorsal)), # 1: d1 (top-dorsal)
        ( rx * c_dx,  rz_dorsal * c_dz),                       # 2: d2 (ulnar-dorsal)
        ( rx,         -rz_palmar * 0.04),                      # 3: u  (ulnar-mid)
        ( rx * c_px, -rz_palmar * c_pz),                       # 4: p2 (ulnar-palmar)
        (0.0,        -rz_palmar * (1.0 + 0.04 * pad_palmar)),  # 5: p1 (bottom-palmar)
        (-rx * c_px, -rz_palmar * c_pz),                       # 6: p0 (radial-palmar)
        (-rx,         -rz_palmar * 0.04),                      # 7: r  (radial-mid)
    ]


def thumb_ring_offsets(rx, rz_dorsal, rz_palmar, flat_dorsal=0.0, pad_palmar=0.0):
    """
    Returns 8 (lx, lz) offsets in thumb local frame (+x toward index web,
    +z toward thumbnail/dorsal) matching the radial palm opening loop order:
      0: +x       (0 deg,   index-web mid)
      1: +x, +z   (45 deg,  index-web dorsal)
      2: +z       (90 deg,  dorsal / nail center)
      3: -x, +z   (135 deg, outer dorsal)
      4: -x       (180 deg, outer / wrist side)
      5: -x, -z   (225 deg, outer palmar)
      6: -z       (270 deg, palmar pad center)
      7: +x, -z   (315 deg, index-web palmar)
    """
    diag_d = (0.5 ** (1.0 / 2.20))
    diag_p = (0.5 ** (1.0 / 2.00))  # clean circular palmar profile for smooth controller clearance
    c_dx = diag_d * 0.96
    c_dz = diag_d * (1.0 - 0.14 * flat_dorsal)
    c_px = diag_p * 0.92
    c_pz = diag_p * (1.0 + 0.04 * pad_palmar)
    return [
        ( rx,          0.0),                                    # 0: +x (web mid)
        ( rx * c_dx,   rz_dorsal * c_dz),                       # 1: +x, +z
        ( 0.0,         rz_dorsal * (1.0 - 0.08 * flat_dorsal)), # 2: +z (nail center)
        (-rx * c_dx,   rz_dorsal * c_dz),                       # 3: -x, +z
        (-rx,         -rz_palmar * 0.04),                       # 4: -x (outer)
        (-rx * c_px,  -rz_palmar * c_pz),                       # 5: -x, -z
        ( 0.0,        -rz_palmar * (1.0 + 0.04 * pad_palmar)),  # 6: -z (pad center)
        ( rx * c_px,  -rz_palmar * c_pz),                       # 7: +x, -z
    ]


# ---------------------------------------------------------------------------
# Palm cross-section model (32 vertices per ring, 100% quad topology)
#
# Ring vertex layout (32 verts, CCW when viewed from +y looking toward wrist?
# Let's define exact ordering and verify face normals!):
#   0..14  : 15 dorsal vertices from radial (-x, index) to ulnar (+x, pinky):
#            [0,1,2]=index, [3]=web12, [4,5,6]=middle, [7]=web23,
#            [8,9,10]=ring, [11]=web34, [12,13,14]=pinky
#   15     : ulnar mid vertex (+x, pinky outer edge)
#   16..30 : 15 palmar vertices from ulnar (+x, pinky) back to radial (-x, index):
#            [16,17,18]=pinky(p2,p1,p0), [19]=web34, [20,21,22]=ring(p2,p1,p0),
#            [23]=web23, [24,25,26]=middle(p2,p1,p0), [27]=web12,
#            [28,29,30]=index(p2,p1,p0)
#   31     : radial mid vertex (-x, index outer edge)
#
# Notice:
#   dorsal column k (0..14) pairs directly with palmar column (30 - k)!
#   As index increases 0 -> 14 -> 15 -> 16 -> 30 -> 31 -> 0:
#     Going from -x (top/+z) -> +x (top/+z) -> +x (mid) -> +x (bottom/-z) -> -x (bottom/-z) -> -x (mid)
#   Look from +y toward -y: that goes CLOCKWISE around +y (from top-left to top-right to bottom-right to bottom-left).
#   Therefore, for two rings: lower_ring (smaller y, closer to wrist) and upper_ring (larger y, closer to fingers):
#     Going around: (lower[i], upper[i], upper[i+1], lower[i+1]) ->
#     tangent1 = upper - lower = +y
#     tangent2 = next - curr (on dorsal: +x)
#     cross(+y, +x) = -z (INWARD!)
#   So OUTWARD CCW quad between lower (smaller y) and upper (larger y) is:
#     (lower[i], lower[i+1], upper[i+1], upper[i]) ->
#     cross(+x, +y) = +z (OUTWARD!)
#   We will also run bmesh.ops.recalc_face_normals(bm, faces=bm.faces) and
#   explicitly assert positive signed volume & outward winding!

# Column parameter u in [-1, +1] for the 15 dorsal/palmar columns:
# Directly aligned with the 4 fingers and 3 webs at the knuckle line!
# Finger knuckle X positions: index=-0.0275, middle=-0.0090, ring=+0.0095, pinky=+0.0262
# Palm centre X = -0.0010, half-width at knuckles = 0.0365
# Normalized positions across [-1, 1]:
COL_U = [
    -0.96, -0.73, -0.53,  # 0,1,2: index (d0, d1, d2) -> x ≈ -35.8, -27.4, -20.2 mm
    -0.47,                # 3: web 1-2                -> x ≈ -18.0 mm
    -0.40, -0.22, -0.04,  # 4,5,6: middle (d0, d1, d2)-> x ≈ -15.5,  -9.0,  -2.4 mm
     0.03,                # 7: web 2-3                -> x ≈  +0.1 mm
     0.10,  0.29,  0.46,  # 8,9,10: ring (d0, d1, d2) -> x ≈  +2.6,  +9.5, +15.7 mm
     0.52,                # 11: web 3-4               -> x ≈ +17.8 mm
     0.58,  0.75,  0.96,  # 12,13,14: pinky (d0,d1,d2)-> x ≈ +20.0, +26.2, +33.8 mm
]

# Longitudinal palm & wrist stations from distal (index 0, knuckle/web base)
# down to wrist fade end (index 9, y = -0.044).
# (y_base, half_width, z_dorsal, z_palmar, x_center, z_center)
# Compensated slightly (~1.04x) for Catmull-Clark level 1 smoothing while
# maintaining tight clearance against controller.room!
PALM_RINGS = [
    # r=0: distal knuckle line (connects to 4 finger roots + 3 interdigital webs)
    ( 0.0865, 0.0358, 0.0098, 0.0100, -0.0010, -0.0022),
    # r=1: distal metacarpal / knuckle mounds & distal palmar pad (sleek ulnar taper into pinky)
    ( 0.0725, 0.0366, 0.0114, 0.0130, -0.0014, -0.0022),
    # r=2: upper-mid palm (TOP of thumb web opening on radial side!)
    ( 0.0550, 0.0368, 0.0122, 0.0146, -0.0016, -0.0022),
    # r=3: mid palm (CENTER of thumb opening / thenar & hypothenar)
    ( 0.0370, 0.0356, 0.0128, 0.0158, -0.0016, -0.0022),
    # r=4: lower palm (BOTTOM of thumb opening / CMC & thenar base)
    ( 0.0195, 0.0324, 0.0136, 0.0160, -0.0012, -0.0022),
    # r=5: heel of palm / wrist crease (y = +0.002, solid alpha = 1.0)
    ( 0.0020, 0.0280, 0.0145, 0.0154, -0.0005, -0.0020),
    # r=6: proximal wrist (fade begins gently below y = 0)
    (-0.0090, 0.0266, 0.0150, 0.0154, -0.0005, -0.0020),
    # r=7: mid wrist fade
    (-0.0205, 0.0260, 0.0154, 0.0158, -0.0005, -0.0020),
    # r=8: lower wrist fade
    (-0.0325, 0.0255, 0.0158, 0.0162, -0.0005, -0.0020),
    # r=9: wrist bottom end (alpha = 0.0, closed with quad grid cap)
    (-0.0440, 0.0250, 0.0160, 0.0164, -0.0005, -0.0020),
]

# Exact finger base socket column indices on palm Ring 0:
# Finger f in {1, 2, 3, 4} -> dorsal cols (c0, c1, c2)
FINGER_COLS = {
    1: (0, 1, 2),     # index
    2: (4, 5, 6),     # middle
    3: (8, 9, 10),    # ring
    4: (12, 13, 14),  # pinky
}
WEB_COLS = [3, 7, 11]  # between (1,2), (2,3), (3,4)


def palm_ring_positions(r_idx):
    """Compute the 32 3D positions of palm ring r_idx with anatomical sculpting."""
    y_base, hw, zd, zp, xc, zc = PALM_RINGS[r_idx]
    slope = smoothstep(0.030, 0.080, y_base) * (-0.17)

    # For r=0 (distal palm edge), snap finger columns cleanly around exact knuckle positions
    # while preserving natural arched knuckle contour and sloping interdigital webs
    pts = [None] * 32

    for k in range(15):
        u = COL_U[k]  # -0.96 .. +0.98
        # Superellipse height profile across width so dorsal/palmar corners round softly
        au = min(abs(u), 0.995)
        edge_round = (1.0 - (au ** 3.2)) ** (1.0 / 3.2)
        # Keep edge columns tall enough for clean round corners
        h_factor = lerp(0.58, 1.0, edge_round)

        x = xc + hw * u
        y = y_base + slope * (x - xc)

        # Gentle dorsal transverse arch (middle higher, edges slightly lower)
        arch = (1.0 - u * u) * 0.0018 * smoothstep(-0.005, 0.055, y_base)
        # Subtle palmar drop toward pinky knuckle matching FINGERS[f].knuckle.z
        ulnar_drop = -0.0022 * smoothstep(0.25, 1.0, u) * smoothstep(0.025, 0.080, y_base)

        # Dorsal surface height
        d_z = zc + ulnar_drop + arch + zd * h_factor
        # Palmar surface height
        p_z = zc + ulnar_drop - zp * h_factor

        # --- Anatomical palm sculpting (base cage) ---
        # 1. Subtle palmar concavity (cupped palm center) — also helps handle clearance!
        cup_y = smoothstep(0.012, 0.036, y_base) * (1.0 - smoothstep(0.056, 0.078, y_base))
        cup_x = math.exp(-((u - 0.08) / 0.48) ** 2)
        p_z += 0.0022 * cup_y * cup_x  # shifts palmar wall slightly toward +z (inward hollow)

        # 2. Hypothenar eminence (fleshy ulnar heel pad, +x, -z)
        hypo_y = smoothstep(0.000, 0.020, y_base) * (1.0 - smoothstep(0.052, 0.078, y_base))
        hypo_x = math.exp(-((u - 0.72) / 0.28) ** 2)
        p_z -= 0.0012 * hypo_y * hypo_x

        # 3. Thenar eminence (fleshy thumb-base muscle pad, -x, -z)
        then_y = smoothstep(0.000, 0.018, y_base) * (1.0 - smoothstep(0.046, 0.064, y_base))
        then_x = math.exp(-((u + 0.65) / 0.36) ** 2)
        p_z -= 0.0016 * then_y * then_x

        # 4. Dorsal knuckle mounds at r=0, r=1 (MCP heads on columns 1, 5, 9, 13)
        if r_idx in (0, 1):
            knuckle_w = 1.0 if r_idx == 0 else 0.65
            if k in (1, 5, 9, 13):
                d_z += 0.0014 * knuckle_w
            elif k in WEB_COLS:
                d_z -= 0.0008 * knuckle_w
                if r_idx == 0:
                    # Exact midpoint between adjacent fingers so webs never fold
                    w_i = WEB_COLS.index(k)
                    kn_l = FINGER_SPECS[w_i + 1][0]
                    kn_r = FINGER_SPECS[w_i + 2][0]
                    mid_kn = (kn_l + kn_r) * 0.5
                    pts[k] = Vector((mid_kn.x, mid_kn.y + 0.0025, mid_kn.z + 0.0072))
                    pts[30 - k] = Vector((mid_kn.x, mid_kn.y + 0.0075, mid_kn.z - 0.0078))
                    continue

        # 5. Subtle ulnar styloid bump at wrist (r=5,6, ulnar-dorsal)
        if r_idx in (5, 6) and u > 0.55:
            d_z += 0.0010 * smoothstep(0.55, 0.92, u)

        # For r=0 on finger columns, align tightly to the exact finger knuckle arch
        if r_idx == 0:
            for f, (c0, c1, c2) in FINGER_COLS.items():
                if k in (c0, c1, c2):
                    kn, _, _, rads = FINGER_SPECS[f]
                    fx, fy, fz = finger_axes(f)
                    # Compensated base radius for Catmull-Clark level 1
                    rx = rads[0] * 0.98
                    rz_d = rads[0] * 0.90
                    rz_p = rads[0] * 0.88
                    # Base of proximal phalanx slightly ahead of MCP center on palmar side,
                    # right over MCP center on dorsal side
                    s_d = 0.0015
                    s_p = 0.0045
                    cs = finger_cross_section(rx, rz_d, rz_p, flat_dorsal=0.15, pad_palmar=0.10)
                    if k == c0:
                        d_pt = kn + fx * cs[0][0] + fy * s_d + fz * (cs[0][1] + 0.0006)
                        p_pt = kn + fx * cs[6][0] + fy * s_p + fz * cs[6][1]
                    elif k == c1:
                        d_pt = kn + fx * cs[1][0] + fy * s_d + fz * (cs[1][1] + 0.0013)
                        p_pt = kn + fx * cs[5][0] + fy * s_p + fz * cs[5][1]
                    else:  # c2
                        d_pt = kn + fx * cs[2][0] + fy * s_d + fz * (cs[2][1] + 0.0006)
                        p_pt = kn + fx * cs[4][0] + fy * s_p + fz * cs[4][1]
                    pts[k] = d_pt
                    pts[30 - k] = p_pt
                    break
            else:
                pts[k] = Vector((x, y, d_z))
                pts[30 - k] = Vector((x, y, p_z))
        else:
            pts[k] = Vector((x, y, d_z))
            pts[30 - k] = Vector((x, y, p_z))

    # Ulnar mid vertex (15) and Radial mid vertex (31)
    if r_idx == 0:
        # Pinky outer mid (u_mid)
        kn_p, _, _, rad_p = FINGER_SPECS[4]
        px, py, pz = finger_axes(4)
        cs_p = finger_cross_section(rad_p[0] * 0.98, rad_p[0] * 0.90, rad_p[0] * 0.88)
        pts[15] = kn_p + px * cs_p[3][0] + py * 0.0030 + pz * cs_p[3][1]
        # Index outer mid (r_mid)
        kn_i, _, _, rad_i = FINGER_SPECS[1]
        ix, iy, iz = finger_axes(1)
        cs_i = finger_cross_section(rad_i[0] * 0.98, rad_i[0] * 0.90, rad_i[0] * 0.88)
        pts[31] = kn_i + ix * cs_i[7][0] + iy * 0.0030 + iz * cs_i[7][1]
    else:
        y_ulnar = y_base + slope * hw
        y_radial = y_base + slope * (-hw)
        ulnar_drop = -0.0022 * smoothstep(0.025, 0.080, y_base)
        pts[15] = Vector((xc + hw * 1.02, y_ulnar, zc + ulnar_drop - 0.0005))
        pts[31] = Vector((xc - hw * 1.02, y_radial, zc - 0.0008))

    # Shape the radial thumb-socket rim (r=2,3,4 at cols 0, 31, 30) so the thumb
    # web (purlicue) and thenar eminence flow smoothly outward into thumb_0 with
    # ZERO crease, overhang, or counter-swing behind the CMC pivot!
    if r_idx == 2:
        # Top edge of thumb opening: smooth curved purlicue (thumb web) anchor
        pts[0]  = Vector((-0.0348, 0.0585,  0.0038))  # dorsal web rim
        pts[31] = Vector((-0.0372, 0.0535, -0.0055))  # web saddle rim
        pts[30] = Vector((-0.0338, 0.0525, -0.0148))  # palmar web rim
    elif r_idx == 3:
        # Middle of thumb opening: smooth dorsal slope & plump palmar thenar curve
        pts[0]  = Vector((-0.0335, 0.0390,  0.0046))  # dorsal rim
        pts[30] = Vector((-0.0315, 0.0385, -0.0180))  # palmar thenar rim (flows straight into thumb)
    elif r_idx == 4:
        # Bottom of thumb opening: cleanly aligned near CMC base (y >= 0.020)
        pts[0]  = Vector((-0.0298, 0.0215,  0.0042))  # dorsal CMC rim
        pts[31] = Vector((-0.0318, 0.0205, -0.0055))  # radial CMC rim
        pts[30] = Vector((-0.0272, 0.0195, -0.0162))  # palmar heel/thenar rim

    return pts


# ---------------------------------------------------------------------------
# Build the all-quad hand base cage in BMesh

def build_base_cage():
    """
    Constructs the watertight, all-quad hand base cage in a new BMesh.
    Returns (bm, vertex_meta) where vertex_meta maps BMVert -> (bone0, bone1, w0, alpha)
    or we compute smooth weights analytically on the final subdivided mesh!
    Wait: computing exact analytical skin weights & wrist alpha on the
    post-subdivision mesh (using exact joint distances & topological region tags)
    gives razor-sharp joint loops and perfect weight normalization!
    We store a float/int region tag on every base face via a BMesh int layer
    (which Blender's Subsurf modifier propagates automatically to subdivided faces!)
    so every subdivided vertex knows EXACTLY which finger/web/palm region it belongs to!
    """
    bm = bmesh.new()
    # Face region tag: 0 = palm/wrist, 1 = thumb, 2 = index, 3 = middle, 4 = ring, 5 = pinky,
    # 10 = web12, 11 = web23, 12 = web34, 20 = thumb_web_bridge
    region_layer = bm.faces.layers.int.new("hand_region")

    def add_quad(v0, v1, v2, v3, region):
        f = bm.faces.new((v0, v1, v2, v3))
        f[region_layer] = region
        return f

    # 1. Create the 10 palm/wrist rings (32 verts each)
    palm_verts = []
    for r_idx in range(len(PALM_RINGS)):
        pts = palm_ring_positions(r_idx)
        ring = [bm.verts.new(p) for p in pts]
        palm_verts.append(ring)

    # Stitch palm rings (r = 0..8 -> r+1)
    # Skip the 4 quads on the radial wall for r in (2, 3) and edge indices (30->31, 31->0)
    # because those 4 quads form the exact 8-vertex opening for the thumb!
    for r in range(len(PALM_RINGS) - 1):
        upper = palm_verts[r]      # larger y (more distal)
        lower = palm_verts[r + 1]  # smaller y (closer to wrist)
        for i in range(32):
            j = (i + 1) % 32
            if r in (2, 3) and i in (30, 31):
                continue  # Thumb 2x2 quad opening!
            # Winding: lower[i] -> lower[j] -> upper[j] -> upper[i] = outward CCW
            add_quad(lower[i], lower[j], upper[j], upper[i], 0)

    # 2. Close the bottom of the wrist (r = 9) with a clean all-quad grid cap!
    # Ring 9 has dorsal 0..14 (15 verts), ulnar 15, palmar 16..30 (15 verts, where 30-k pairs with k), radial 31.
    bot = palm_verts[-1]
    spine = []
    for k in range(1, 14):  # 13 interior spine vertices pairing dorsal k with palmar (30-k)
        p_d = bot[k].co
        p_p = bot[30 - k].co
        mid = (p_d + p_p) * 0.5
        mid.y -= 0.0010  # slight gentle rounded end dome
        spine.append(bm.verts.new(mid))
    # Radial cap pair: bot[31] (radial mid) connects to bot[0], bot[1], spine[0], bot[29], bot[30]
    add_quad(bot[31], bot[0], bot[1], spine[0], 0)
    add_quad(bot[31], spine[0], bot[29], bot[30], 0)
    # Interior strip pairs (k = 1..12)
    for idx in range(12):
        k = idx + 1
        # Dorsal strip (outward normal = -y)
        add_quad(spine[idx], bot[k], bot[k + 1], spine[idx + 1], 0)
        # Palmar strip (outward normal = -y)
        add_quad(spine[idx], spine[idx + 1], bot[30 - (k + 1)], bot[30 - k], 0)
    # Ulnar cap pair: bot[15] (ulnar mid) connects to bot[13], bot[14], bot[16], bot[17], spine[12]
    add_quad(spine[12], bot[13], bot[14], bot[15], 0)
    add_quad(spine[12], bot[15], bot[16], bot[17], 0)

    # 3. Interdigital webs & 4 finger sockets on Palm Ring 0
    top = palm_verts[0]
    # Create internal side midpoints for adjacent fingers and web valley center vertices
    # finger_sockets[f] will hold the 8-vert loop [d0, d1, d2, u, p2, p1, p0, r]
    web_u = {}  # finger f -> ulnar side mid vert (for f=1,2,3)
    web_r = {}  # finger f -> radial side mid vert (for f=2,3,4)

    for w_idx, w_col in enumerate(WEB_COLS):
        f_left = w_idx + 1   # 1, 2, 3 (index, middle, ring)
        f_right = w_idx + 2  # 2, 3, 4 (middle, ring, pinky)
        d_left = top[FINGER_COLS[f_left][2]]
        d_web = top[w_col]
        d_right = top[FINGER_COLS[f_right][0]]
        p_left = top[30 - FINGER_COLS[f_left][2]]
        p_web = top[30 - w_col]
        p_right = top[30 - FINGER_COLS[f_right][0]]

        # Compute clean positions for the two finger inner walls and the recessed U-web saddle
        kn_l, _, _, rad_l = FINGER_SPECS[f_left]
        lx, ly, lz = finger_axes(f_left)
        kn_r, _, _, rad_r = FINGER_SPECS[f_right]
        rx_ax, ry_ax, rz_ax = finger_axes(f_right)

        # Ulnar wall of left finger and radial wall of right finger, slightly distal (s=6-8mm)
        # so the interdigital web slopes naturally forward from dorsal to palmar!
        pt_ul = kn_l + lx * (rad_l[0] * 0.90) + ly * 0.0075 + lz * (-0.0005)
        pt_rr = kn_r + rx_ax * (-rad_r[0] * 0.90) + ry_ax * 0.0075 + rz_ax * (-0.0005)
        # Ensure clean separation between adjacent finger walls and the web saddle center
        mid_x = 0.5 * (pt_ul.x + pt_rr.x)
        gap = pt_rr.x - pt_ul.x
        if gap < 0.0022:
            pt_ul.x = mid_x - 0.0011
            pt_rr.x = mid_x + 0.0011

        pt_wm = Vector((
            mid_x,
            0.5 * (d_web.co.y + p_web.co.y) + 0.0038,
            0.5 * (d_web.co.z + p_web.co.z) - 0.0006,
        ))

        v_ul = bm.verts.new(pt_ul)
        v_wm = bm.verts.new(pt_wm)
        v_rr = bm.verts.new(pt_rr)
        web_u[f_left] = v_ul
        web_r[f_right] = v_rr

        w_reg = 10 + w_idx
        # 4 web saddle quads (all outward CCW):
        # Dorsal-left, dorsal-right, palmar-left, palmar-right
        add_quad(d_left, d_web, v_wm, v_ul, w_reg)
        add_quad(d_web, d_right, v_rr, v_wm, w_reg)
        add_quad(v_ul, v_wm, p_web, p_left, w_reg)
        add_quad(v_wm, v_rr, p_right, p_web, w_reg)

    # Assemble the 8-vert base sockets for all 4 fingers
    # Order: [d0, d1, d2, u, p2, p1, p0, r] (going clockwise viewed from +y,
    # matching lower->upper stitching rule!)
    finger_sockets = {}
    for f in (1, 2, 3, 4):
        c0, c1, c2 = FINGER_COLS[f]
        v_r = top[31] if f == 1 else web_r[f]
        v_u = top[15] if f == 4 else web_u[f]
        finger_sockets[f] = [
            top[c0], top[c1], top[c2], v_u,
            top[30 - c2], top[30 - c1], top[30 - c0], v_r,
        ]

    # 4. Extrude each of the 4 fingers along its exact 3-bone skeleton!
    for f in (1, 2, 3, 4):
        kn, _, (l0, l1, l2), (r0, r1, r2, r3) = FINGER_SPECS[f]
        fx, fy, fz = finger_axes(f)
        region = f + 1  # 2=index, 3=middle, 4=ring, 5=pinky

        # Ring stations along finger (s_along_bone, rx_scale, rz_dorsal_scale, rz_palmar_scale,
        #                             z_shift, flat_dorsal, pad_palmar)
        # Base radius interpolation helper along total length
        def interp_r(s):
            if s <= l0:
                return lerp(r0, r1, clamp01(s / l0))
            elif s <= l0 + l1:
                return lerp(r1, r2, clamp01((s - l0) / l1))
            else:
                return lerp(r2, r3, clamp01((s - l0 - l1) / l2))

        total_len = l0 + l1 + l2
        # Carefully placed anatomical & deformation-ready longitudinal rings!
        # Notice 3 rings tightly bracketing PIP (l0) and DIP (l0+l1) for clean LBS bends
        # up to 109 deg without joint collapse, plus realistic phalanx waisting,
        # palmar pads, and distal nail-bed taper!
        stations = [
            # Proximal phalanx: clean separated root -> slender mid-shaft waist -> pre-PIP support
            (0.0115,      0.91, 0.85, 0.82,  0.0001, 0.12, 0.04),
            (l0 * 0.52,   0.89, 0.82, 0.83, -0.0002, 0.10, 0.12),  # mid-proximal waist + soft pad
            (l0 - 0.0042, 0.94, 0.86, 0.81,  0.0002, 0.08, 0.04),  # pre-PIP support
            # PIP joint ring: distinct dorsal knuckle fullness, tucked palmar flexion crease
            (l0,          1.00, 0.94, 0.77,  0.0008, 0.06, -0.06),
            # Middle phalanx: post-PIP -> mid waist + pad -> pre-DIP support
            (l0 + 0.0042,    0.93, 0.84, 0.81,  0.0001, 0.10, 0.05),
            (l0 + l1 * 0.50, 0.89, 0.80, 0.82, -0.0002, 0.12, 0.14),
            (l0 + l1 - 0.0032, 0.93, 0.84, 0.80, 0.0002, 0.10, 0.04),
            # DIP joint ring: subtle dorsal joint prominence, palmar crease
            (l0 + l1,        0.97, 0.91, 0.77,  0.0006, 0.12, -0.06),
            # Distal phalanx: cuticle base -> lunula -> mid nail plate + bulbous pad -> free edge -> tip dome
            (l0 + l1 + l2 * 0.20, 0.94, 0.85, 0.85, -0.0001, 0.22, 0.16),  # proximal nail fold
            (l0 + l1 + l2 * 0.38, 0.93, 0.81, 0.88, -0.0002, 0.34, 0.24),  # cuticle / lunula ring
            (l0 + l1 + l2 * 0.62, 0.89, 0.75, 0.88, -0.0004, 0.40, 0.24),  # nail plate & fingertip pad
            (l0 + l1 + l2 * 0.84, 0.77, 0.63, 0.74, -0.0005, 0.34, 0.14),  # nail free edge & tip taper
            (total_len - 0.0017,  0.52, 0.43, 0.46, -0.0004, 0.22, 0.05),  # tip front ring
        ]

        prev_ring = finger_sockets[f]
        for (s, rxs, rzds, rzps, z_sh, fd, pp) in stations:
            base_r = interp_r(s) * 1.015  # refined Catmull-Clark compensation (matches controller clearances)
            # Slightly sleeker palmar/side taper on the index proximal/middle
            # phalanges so full curl around the rigid trigger clears within 2.5 mm
            # while keeping xr_hand.c's exact skeleton and pose angles untouched.
            if f == 1 and s < l0 + l1:
                rxs_eff = rxs * 0.94
                rzps_eff = rzps * 0.92
            else:
                rxs_eff = rxs
                rzps_eff = rzps
            cs = finger_cross_section(base_r * rxs_eff, base_r * rzds, base_r * rzps_eff,
                                      flat_dorsal=fd, pad_palmar=pp)
            ring = []
            for lx, lz in cs:
                pt = kn + fx * lx + fy * s + fz * (lz + z_sh)
                ring.append(bm.verts.new(pt))
            for i in range(8):
                j = (i + 1) % 8
                add_quad(prev_ring[i], prev_ring[j], ring[j], ring[i], region)
            prev_ring = ring

        # All-quad cube-cap fingertip dome (exact length = total_len)
        # prev_ring = [d0(0), d1(1), d2(2), u(3), p2(4), p1(5), p0(6), r(7)]
        # Corners are 0, 2, 4, 6; mid-edges are 1, 3, 5, 7 -> 4 clean quads around center tip!
        tip_center = kn + fy * (total_len + 0.0006) + fz * (-0.0004)
        v_tip = bm.verts.new(tip_center)
        add_quad(prev_ring[7], prev_ring[0], prev_ring[1], v_tip, region)
        add_quad(prev_ring[1], prev_ring[2], prev_ring[3], v_tip, region)
        add_quad(prev_ring[3], prev_ring[4], prev_ring[5], v_tip, region)
        add_quad(prev_ring[5], prev_ring[6], prev_ring[7], v_tip, region)

    # 5. Extrude the Thumb from the exact 8-vertex radial palm opening!
    # Opening boundary in thumb octant order (0=+x web, 2=+z dorsal/nail, 4=-x outer, 6=-z palmar):
    thumb_socket = [
        palm_verts[2][31],  # 0: +x (web saddle mid)
        palm_verts[2][0],   # 1: +x, +z (web dorsal)
        palm_verts[3][0],   # 2: +z (dorsal mid)
        palm_verts[4][0],   # 3: -x, +z (outer dorsal / CMC)
        palm_verts[4][31],  # 4: -x (outer CMC)
        palm_verts[4][30],  # 5: -x, -z (outer palmar / thenar base)
        palm_verts[3][30],  # 6: -z (palmar thenar center)
        palm_verts[2][30],  # 7: +x, -z (web palmar)
    ]
    # Check winding of thumb_socket when viewed from +y_thumb looking back into palm:
    # From 0 (+x) -> 1 (+x,+z) -> 2 (+z) -> 3 (-x,+z) -> 4 (-x) -> 5 (-x,-z) -> 6 (-z) -> 7 (+x,-z):
    # Tangent along ring is +z at 0; tangent along thumb shaft is +y.
    # cross(+z, +y) = -x (INWARD!), whereas cross(+y, +z) = +x (OUTWARD!).
    # So for thumb: (prev[i], ring[i], ring[j], prev[j]) is OUTWARD CCW!
    t_kn, _, (tl0, tl1, tl2), (tr0, tr1, tr2, tr3) = FINGER_SPECS[0]
    tx, ty, tz = finger_axes(0)
    t_total = tl0 + tl1 + tl2

    def interp_tr(s):
        if s <= tl0:
            return lerp(tr0, tr1, clamp01(s / tl0))
        elif s <= tl0 + tl1:
            return lerp(tr1, tr2, clamp01((s - tl0) / tl1))
        else:
            return lerp(tr2, tr3, clamp01((s - tl0 - tl1) / tl2))

    # Thumb longitudinal rings from the radial palm wall out to the thumb tip!
    # Smooth outward flow from thumb_socket with organic purlicue web and
    # anatomically slim proximal phalanx (clears controller faceplate & stick cleanly!)
    thumb_stations = [
        # Metacarpal transition / purlicue web bridge (smooth flow from thenar & web rim)
        (0.0275, 0.96, 0.86, 0.88, -0.0002, 0.08, 0.08, 0.0028, 20),  # web saddle + thenar flow
        (0.0365, 0.92, 0.84, 0.84,  0.0000, 0.10, 0.06, 0.0010, 1),   # distal metacarpal
        (tl0 - 0.0042, 0.90, 0.84, 0.80, 0.0003, 0.10, 0.02, 0.0, 1), # pre-MCP support
        # Thumb MCP joint (tl0 = 44mm): subtle dorsal knuckle fullness
        (tl0,    0.94, 0.90, 0.76,  0.0008, 0.08, -0.04, 0.0, 1),
        # Thumb proximal phalanx: sleek anatomical waist (clears controller cleanly on main's natural arcs)
        (tl0 + 0.0045,       0.77, 0.74, 0.70,  0.0001, 0.10, 0.02, 0.0, 1),
        (tl0 + tl1 * 0.50,   0.71, 0.70, 0.66,  0.0000, 0.14, 0.04, 0.0, 1),
        (tl0 + tl1 - 0.0040, 0.78, 0.74, 0.70,  0.0001, 0.12, 0.02, 0.0, 1),
        # Thumb IP joint (tl0 + tl1 = 75mm)
        (tl0 + tl1,          0.95, 0.89, 0.76,  0.0007, 0.16, -0.06, 0.0, 1),
        # Thumb distal phalanx: wider/flatter thumbnail & prominent pad
        (tl0 + tl1 + tl2 * 0.20, 0.94, 0.84, 0.80, -0.0001, 0.26, 0.14, 0.0, 1),
        (tl0 + tl1 + tl2 * 0.38, 0.94, 0.80, 0.82, -0.0002, 0.38, 0.18, 0.0, 1),
        (tl0 + tl1 + tl2 * 0.62, 0.92, 0.73, 0.82, -0.0003, 0.44, 0.18, 0.0, 1),
        (tl0 + tl1 + tl2 * 0.84, 0.79, 0.60, 0.72, -0.0004, 0.36, 0.12, 0.0, 1),
        (t_total - 0.0019,       0.54, 0.43, 0.46, -0.0003, 0.24, 0.04, 0.0, 1),
    ]

    prev_t = thumb_socket
    for (s, rxs, rzds, rzps, z_sh, fd, pp, web_pull, reg) in thumb_stations:
        base_r = interp_tr(s) * 1.015
        cs = thumb_ring_offsets(base_r * rxs, base_r * rzds, base_r * rzps,
                                flat_dorsal=fd, pad_palmar=pp)
        ring = []
        for idx, (lx, lz) in enumerate(cs):
            # Subtle purlicue web pull on index-facing octants (0, 1, 7) near metacarpal
            extra_x = web_pull if idx == 0 else (web_pull * 0.55 if idx in (1, 7) else 0.0)
            pt = t_kn + tx * (lx + extra_x) + ty * s + tz * (lz + z_sh)
            ring.append(bm.verts.new(pt))
        for i in range(8):
            j = (i + 1) % 8
            add_quad(prev_t[i], ring[i], ring[j], prev_t[j], reg)
        prev_t = ring

    # All-quad cube-cap thumb tip dome
    # Corners at 1, 3, 5, 7; mid-edges at 0, 2, 4, 6
    t_tip = t_kn + ty * (t_total + 0.0006) + tz * (-0.0005)
    v_ttip = bm.verts.new(t_tip)
    add_quad(prev_t[0], v_ttip, prev_t[2], prev_t[1], 1)
    add_quad(prev_t[2], v_ttip, prev_t[4], prev_t[3], 1)
    add_quad(prev_t[4], v_ttip, prev_t[6], prev_t[5], 1)
    add_quad(prev_t[6], v_ttip, prev_t[0], prev_t[7], 1)

    # Remove the interior center vertex of the 2x2 thumb opening (palm_verts[3][31])
    # which has zero incident faces
    loose = [v for v in bm.verts if len(v.link_faces) == 0]
    if loose:
        bmesh.ops.delete(bm, geom=loose, context='VERTS')

    bmesh.ops.recalc_face_normals(bm, faces=bm.faces)
    return bm


# ---------------------------------------------------------------------------
# Post-subdivision fine anatomical sculpting (nails, tendons, knuckles, palm creases)

def apply_anatomical_sculpt(mesh):
    """
    Refines the Catmull-Clark Level-1 subdivided mesh with subtle, clean
    product-grade anatomical details:
      - Sculpted fingernail plates & recessed cuticle/lateral grooves on all 5 digits
      - Subtle dorsal extensor tendons & knuckle domes
      - Subtle palmar creases & soft palmar concavity
      - Precision surface verification
    Operates purely on deterministic vertex coordinates.
    """
    # Read per-face region tags propagated through Subsurf to classify each vertex
    reg_attr = mesh.attributes.get("hand_region")
    vert_regions = [set() for _ in range(len(mesh.vertices))]
    if reg_attr is not None:
        for poly in mesh.polygons:
            r = reg_attr.data[poly.index].value
            for vi in poly.vertices:
                vert_regions[vi].add(r)

    # Precompute finger axes and lengths
    f_axes = [finger_axes(f) for f in range(5)]

    for vi, v in enumerate(mesh.vertices):
        p = v.co.copy()
        regs = vert_regions[vi]

        # --- 1. Sculpted fingernails & distal pad refinement on all 5 digits ---
        # region 1 = thumb (f=0), 2 = index (f=1), 3 = middle (f=2), 4 = ring (f=3), 5 = pinky (f=4)
        digit_regs = [r for r in regs if 1 <= r <= 5]
        if len(digit_regs) == 1:
            f = digit_regs[0] - 1
            kn, _, (l0, l1, l2), (_, _, r2, r3) = FINGER_SPECS[f]
            fx, fy, fz = f_axes[f]
            d = p - kn
            lx = d.dot(fx)
            ly = d.dot(fy)
            lz = d.dot(fz)

            # Nail bed sits on the dorsal (+z) side of the distal phalanx
            dist_start = l0 + l1
            u_nail = (ly - dist_start) / l2  # 0 at DIP, 1 at fingertip
            if u_nail > 0.14 and lz > 0.0:
                # Width normalized by local distal finger radius
                r_loc = lerp(r2, r3, clamp01(u_nail))
                # Thumbnail is slightly broader relative to finger width
                nail_half_w = r_loc * (0.74 if f == 0 else 0.70)
                nx = abs(lx) / max(nail_half_w, 1e-5)

                # U-shaped cuticle start curve (deeper in center, curving forward at sides)
                u_start = 0.24 + 0.11 * (nx * nx)
                u_end = 0.89 - 0.06 * (nx * nx)

                if nx < 1.32 and u_nail > (u_start - 0.10) and u_nail < (u_end + 0.08):
                    # Distance inside nail plate [0..1]
                    in_x = 1.0 - smoothstep(0.84, 1.04, nx)
                    in_y_start = smoothstep(u_start - 0.02, u_start + 0.08, u_nail)
                    in_y_end = 1.0 - smoothstep(u_end - 0.05, u_end + 0.03, u_nail)
                    plate = in_x * in_y_start * in_y_end

                    # Recessed U-shaped cuticle groove & lateral nail fold groove
                    cuticle_groove = math.exp(-((u_nail - u_start) / 0.055) ** 2) * (1.0 - smoothstep(0.95, 1.18, nx))
                    side_groove = math.exp(-((nx - 1.02) / 0.14) ** 2) * smoothstep(u_start, u_start + 0.09, u_nail) * (1.0 - smoothstep(u_end - 0.04, u_end + 0.04, u_nail))
                    groove = max(cuticle_groove, side_groove * 0.90)

                    # Crisp yet tasteful sculpted relief: -0.44 mm cuticle/fold groove, +0.36 mm curved nail plate
                    dz_nail = -0.00044 * groove + 0.00036 * plate
                    # Slight gentle dorsal slope flattening near free edge for realistic nail profile
                    dz_slope = -0.00028 * plate * smoothstep(0.45, 0.88, u_nail)
                    p += fz * (dz_nail + dz_slope)

            # Subtle dorsal PIP / DIP bony knuckle definition & palmar flexion crease
            for j_s, amp in ((l0, 0.00050), (l0 + l1, 0.00038)):
                if lz > 0.002:
                    bump = math.exp(-((ly - j_s) / 0.0040) ** 2) * math.exp(-(lx / 0.0058) ** 2)
                    p += fz * (amp * bump)
                elif lz < -0.002:
                    # Subtle palmar flexion crease right at the joint
                    crease = math.exp(-((ly - j_s) / 0.0022) ** 2) * math.exp(-(lx / 0.0065) ** 2)
                    p += fz * (0.00035 * crease)  # pulls slightly inward (+z)

        # --- 2. Dorsal extensor tendons & palmar creases on palm ---
        if 0 in regs and p.y > 0.004 and p.y < 0.088:
            # Dorsal side (+z): subtle extensor tendons running from wrist toward the 4 knuckles
            if p.z > 0.004:
                t_y = smoothstep(0.012, 0.030, p.y) * (1.0 - smoothstep(0.068, 0.086, p.y))
                if t_y > 0.0:
                    tendon = 0.0
                    for f in (1, 2, 3, 4):
                        kn = FINGER_SPECS[f][0]
                        # Line from wrist center (x=0.0, y=0.004) to knuckle (kn.x, kn.y)
                        frac = clamp01((p.y - 0.004) / max(kn.y - 0.004, 1e-4))
                        tx_line = lerp(-0.001, kn.x, frac)
                        tendon = max(tendon, math.exp(-((p.x - tx_line) / 0.0036) ** 2))
                    p.z += 0.00048 * t_y * tendon

            # Palmar side (-z): very subtle anatomical thenar crease & distal transverse crease
            if p.z < -0.006:
                # Thenar crease curving around base of thumb (from index side down to heel)
                # Curve x_thenar(y) = -0.024 + 0.022 * ((y - 0.060)/0.052)^2
                if 0.008 < p.y < 0.064:
                    u_tc = (p.y - 0.058) / 0.050
                    x_tc = -0.026 + 0.024 * math.exp(-((p.y - 0.020) / 0.032) ** 2) * (1.0 - smoothstep(0.042, 0.064, p.y))
                    # Simpler clean arc: at y=0.056 -> x=-0.024; at y=0.036 -> x=-0.011; at y=0.014 -> x=-0.007
                    t_c = clamp01((p.y - 0.012) / 0.048)
                    x_arc = -0.007 - 0.017 * (t_c ** 1.55)
                    d_tc = abs(p.x - x_arc)
                    env_tc = smoothstep(0.010, 0.020, p.y) * (1.0 - smoothstep(0.048, 0.060, p.y))
                    p.z += 0.00038 * env_tc * math.exp(-(d_tc / 0.0030) ** 2)

                # Distal palmar crease (under ring/pinky/middle knuckles)
                if -0.012 < p.x < 0.032:
                    t_dp = clamp01((p.x + 0.012) / 0.044)
                    y_dp = lerp(0.072, 0.059, t_dp)
                    d_dp = abs(p.y - y_dp)
                    env_dp = smoothstep(-0.012, 0.000, p.x) * (1.0 - smoothstep(0.024, 0.032, p.x))
                    p.z += 0.00035 * env_dp * math.exp(-(d_dp / 0.0030) ** 2)

        v.co = p


# ---------------------------------------------------------------------------
# Smooth skin weight & wrist fade computation (max 2 bones per vertex)

def compute_weights_and_alpha(mesh):
    """
    Computes deterministic, smooth, pinch-free 2-bone skin weights and wrist
    fade alpha for every vertex of the final hand mesh.

    Returns list of (bone0, bone1, weight0, weight1, alpha) per vertex,
    with weight0 >= weight1 and weight0 + weight1 == 1.0 exactly.
    """
    reg_attr = mesh.attributes.get("hand_region")
    vert_regions = [set() for _ in range(len(mesh.vertices))]
    if reg_attr is not None:
        for poly in mesh.polygons:
            r = reg_attr.data[poly.index].value
            for vi in poly.vertices:
                vert_regions[vi].add(r)

    f_axes = [finger_axes(f) for f in range(5)]

    results = []
    for vi, v in enumerate(mesh.vertices):
        p = v.co
        regs = vert_regions[vi]

        # --- Wrist opacity alpha ---
        # Strictly 1.0 for y >= 0.0; smooth fade to 0.0 down to y = -0.044
        # (Matches testMesh: v[9] < 0.99 => v[1] < 0.0, faded > 0, solid > 3/4,
        #  and testShaderDepthCut: below 0.5 is > 0 and < nv / 8!)
        if p.y >= -0.0005:
            alpha = 1.0
        else:
            # Fade completes by y = -0.042 so bottom cap & bottom ring are strictly 0.0
            # Midpoint (0.5) at y ≈ -0.0235 keeps < 0.5 count cleanly under nv / 8
            alpha = smoothstep(-0.0425, -0.0040, p.y)

        # --- Determine bone weights ---
        b0, b1, w0 = HAND_BONE_WRIST, HAND_BONE_WRIST, 1.0

        # Case A: Pure palm / wrist (region 0 only, not touching any finger/thumb/web)
        if regs == {0}:
            # Check if vertex sits on the distal knuckle zone right behind MCP joints
            # or on the thenar rim near thumb_0: blend smoothly near finger roots!
            best_f = -1
            best_w = 0.0
            for f in (1, 2, 3, 4):
                kn = FINGER_SPECS[f][0]
                fx, fy, fz = f_axes[f]
                d = p - kn
                lx = d.dot(fx)
                ly = d.dot(fy)
                lz = d.dot(fz)
                if abs(lx) < 0.011 and ly > -0.012:
                    # Smooth knuckle roll-off into palm (wider on dorsal, tighter on palmar)
                    t_y = smoothstep(-0.010 if lz > 0 else -0.006, 0.007, ly)
                    t_x = 1.0 - smoothstep(0.006, 0.011, abs(lx))
                    wf = t_y * t_x * (0.48 if lz > 0 else 0.30)
                    if wf > best_w:
                        best_w = wf
                        best_f = f
            if best_w > 0.02:
                b0, b1, w0 = HAND_BONE_WRIST, 1 + best_f * 3, 1.0 - best_w
            else:
                # Smooth continuous thenar/web blend near radial palm — strictly 0 near thumb CMC!
                tx, ty, tz = f_axes[0]
                t_kn = FINGER_SPECS[0][0]
                d_t = p - t_kn
                ly_t = d_t.dot(ty)
                lx_t = d_t.dot(tx)
                if ly_t > 0.015 and p.x < -0.025 and p.y < 0.060:
                    rx_w = smoothstep(-0.025, -0.039, p.x)
                    s_w = smoothstep(0.015, 0.034, ly_t)
                    wt = rx_w * s_w * (0.35 if lx_t > 0.004 else 0.35)
                    if wt > 0.02:
                        b0, b1, w0 = HAND_BONE_WRIST, 1, 1.0 - wt

        # Case B: Thumb & thumb web bridge (regions 1 or 20)
        elif (1 in regs or 20 in regs):
            kn, _, (l0, l1, l2), _ = FINGER_SPECS[0]
            fx, fy, fz = f_axes[0]
            d = p - kn
            lx = d.dot(fx)
            ly = d.dot(fy)
            lz = d.dot(fz)

            if ly < l0 - 0.008:
                # Continuous smooth purlicue & thenar transition along thumb_0!
                # CRITICAL: any vertex near/behind the CMC pivot (ly <= 0.014) stays
                # strictly 0% thumb_0 (100% wrist) so it NEVER pokes out in relaxed/thumb-up!
                s_lo = 0.014
                s_hi = 0.036 if lx > 0.004 else 0.033
                wt = smoothstep(s_lo, s_hi, ly)
                if 0 in regs:
                    wt = min(wt, 0.35)
                b0, b1, w0 = 1, HAND_BONE_WRIST, wt
            elif ly < l0 + l1 - 0.007:
                # Around thumb MCP (l0): asymmetric smooth blend between thumb_0 (1) and thumb_1 (2)
                half_band = 0.0048 if lz > 0.0 else 0.0032
                t = smoothstep(l0 - half_band, l0 + half_band, ly)
                b0, b1, w0 = 2, 1, t
            else:
                # Around thumb IP (l0 + l1): blend between thumb_1 (2) and thumb_2 (3)
                half_band = 0.0044 if lz > 0.0 else 0.0030
                t = smoothstep(l0 + l1 - half_band, l0 + l1 + half_band, ly)
                b0, b1, w0 = 3, 2, t

        # Case C: Interdigital web vertices (regions 10, 11, 12)
        elif any(r in (10, 11, 12) for r in regs):
            # If vertex also belongs to a specific finger (2..5), blend between wrist and that finger's bone 0!
            f_regs = [r for r in regs if 2 <= r <= 5]
            if len(f_regs) == 1:
                f = f_regs[0] - 1
                kn = FINGER_SPECS[f][0]
                _, fy, fz = f_axes[f]
                d = p - kn
                ly = d.dot(fy)
                lz = d.dot(fz)
                # Smooth blend from wrist into proximal phalanx
                t = smoothstep(-0.002, 0.011, ly)
                # Keep web crease slightly anchored to palm so extreme differential poses
                # (like pointing: index straight, middle bent 81 deg) never tear or spike!
                wf = clamp01(t * 0.72)
                b0, b1, w0 = 1 + f * 3, HAND_BONE_WRIST, wf
            else:
                # Pure web valley between two fingers: anchored cleanly to wrist (palm)
                # so differential bending between adjacent fingers stays smooth & artifact-free!
                b0, b1, w0 = HAND_BONE_WRIST, HAND_BONE_WRIST, 1.0

        # Case D: Four fingers (index=2, middle=3, ring=4, pinky=5)
        else:
            f_regs = [r for r in regs if 2 <= r <= 5]
            f = (f_regs[0] - 1) if f_regs else 2
            kn, _, (l0, l1, l2), _ = FINGER_SPECS[f]
            _, fy, fz = f_axes[f]
            d = p - kn
            ly = d.dot(fy)
            lz = d.dot(fz)

            bone_mcp = 1 + f * 3
            bone_pip = bone_mcp + 1
            bone_dip = bone_mcp + 2

            # 3 joint zones with tight asymmetric bands to prevent LBS collapse at 109 deg bend:
            # - Dorsal (+z): slightly wider smooth transition over the knuckle bone
            # - Palmar (-z): tighter hinge near the palmar crease to avoid inward flesh pinch
            if ly < l0 * 0.45:
                # MCP joint (at ly = 0): wrist <-> bone_mcp
                if 0 in regs:
                    # Seam directly on palm knuckle edge
                    t = 0.55 if lz > 0.0 else 0.35
                else:
                    lo = -0.0035 if lz > 0.0 else -0.0015
                    hi = 0.0105 if lz > 0.0 else 0.0085
                    t = smoothstep(lo, hi, ly)
                b0, b1, w0 = bone_mcp, HAND_BONE_WRIST, t
            elif ly < l0 + l1 * 0.45:
                # PIP joint (at ly = l0): bone_mcp <-> bone_pip
                half_band = 0.0044 if lz > 0.0 else 0.0028
                t = smoothstep(l0 - half_band, l0 + half_band, ly)
                b0, b1, w0 = bone_pip, bone_mcp, t
            else:
                # DIP joint (at ly = l0 + l1): bone_pip <-> bone_dip
                half_band = 0.0036 if lz > 0.0 else 0.0024
                t = smoothstep(l0 + l1 - half_band, l0 + l1 + half_band, ly)
                b0, b1, w0 = bone_dip, bone_pip, t

        # Normalize, snap tiny weights to 0/1, and sort so weight0 >= weight1
        # (CRITICAL: test_hand.c fitOf() classifies each vertex by its primary bone b0!)
        w0 = clamp01(w0)
        w1 = 1.0 - w0
        if w0 < 1e-4:
            b0, b1, w0, w1 = b1, b1, 1.0, 0.0
        elif w1 < 1e-4:
            b1, w0, w1 = b0, 1.0, 0.0
        elif w1 > w0:
            b0, b1 = b1, b0
            w0, w1 = w1, w0
        if b0 == b1:
            w0, w1 = 1.0, 0.0

        results.append((b0, b1, w0, w1, alpha))

    return results


# ---------------------------------------------------------------------------
# Blender Armature matching xr_hand.c 16-bone skeleton exactly

def build_armature():
    arm_data = bpy.data.armatures.new("HandArmature")
    arm_obj = bpy.data.objects.new("HandArmature", arm_data)
    bpy.context.collection.objects.link(arm_obj)

    bpy.context.view_layer.objects.active = arm_obj
    bpy.ops.object.mode_set(mode='EDIT')

    edit_bones = {}
    for b in range(HAND_BONE_COUNT):
        name = BONE_NAMES[b]
        eb = arm_data.edit_bones.new(name)
        x, y, z, head = bone_rest_frame(b)
        length = 0.045 if b == HAND_BONE_WRIST else bone_length(b)
        eb.head = head
        eb.tail = head + y * length
        # Align Blender bone roll so local +Z matches our exact frame +Z
        eb.align_roll(z)
        eb.use_connect = False
        parent = bone_parent(b)
        if parent >= 0:
            eb.parent = edit_bones[parent]
        edit_bones[b] = eb

    bpy.ops.object.mode_set(mode='OBJECT')
    arm_data.display_type = 'STICK'
    return arm_obj


def assign_rig_to_mesh(mesh_obj, arm_obj, weights_alpha):
    # Create all 16 vertex groups in exact bone index order
    groups = [mesh_obj.vertex_groups.new(name=BONE_NAMES[b]) for b in range(HAND_BONE_COUNT)]
    for vi, (b0, b1, w0, w1, _alpha) in enumerate(weights_alpha):
        groups[b0].add([vi], w0, 'REPLACE')
        if b1 != b0 and w1 > 0.0:
            groups[b1].add([vi], w1, 'REPLACE')

    # Store wrist alpha as a float vertex attribute so it is visible & inspectable in Blender
    alpha_attr = mesh_obj.data.attributes.new(name="wrist_alpha", type='FLOAT', domain='POINT')
    for vi, (_b0, _b1, _w0, _w1, alpha) in enumerate(weights_alpha):
        alpha_attr.data[vi].value = alpha

    mesh_obj.parent = arm_obj
    mod = mesh_obj.modifiers.new(name="Armature", type='ARMATURE')
    mod.object = arm_obj
    mod.use_vertex_groups = True


# ---------------------------------------------------------------------------
# Deterministic mesh export (.mesh)

def export_hand_mesh(mesh_obj, weights_alpha, out_path):
    """
    Deterministically triangulate the rest-pose mesh and write hand.mesh.
    Verifies all runtime invariants before writing!
    """
    # Work on a temporary BMesh copy so the .blend keeps clean quads
    bm = bmesh.new()
    bm.from_mesh(mesh_obj.data)
    bm.verts.ensure_lookup_table()
    bm.faces.ensure_lookup_table()

    # Verify zero open edges on the closed skin!
    open_edges = [e for e in bm.edges if len(e.link_faces) != 2]
    if open_edges:
        raise RuntimeError(f"Hand mesh is not watertight: {len(open_edges)} non-manifold/open edges")

    # Deterministic quad triangulation (FIXED method: splits quads consistently)
    bmesh.ops.triangulate(bm, faces=bm.faces[:], quad_method='FIXED', ngon_method='BEAUTY')
    bmesh.ops.recalc_face_normals(bm, faces=bm.faces[:])
    bm.verts.ensure_lookup_table()
    bm.faces.ensure_lookup_table()

    nv = len(bm.verts)
    nt = len(bm.faces)
    ni = nt * 3

    if nv == 0 or nv > HAND_MESH_VERTS_MAX:
        raise RuntimeError(f"Vertex count {nv} out of budget (1..{HAND_MESH_VERTS_MAX})")
    if ni == 0 or ni > HAND_MESH_INDICES_MAX:
        raise RuntimeError(f"Index count {ni} out of budget (3..{HAND_MESH_INDICES_MAX})")
    if nv != len(weights_alpha):
        raise RuntimeError(f"Vertex count mismatch after triangulate: {nv} vs {len(weights_alpha)}")

    # Compute deterministic area-weighted smooth vertex normals from triangulated faces
    # (exact same convention as partNormals() in xr_hand.c so normals agree with CCW faces!)
    normals = [Vector((0.0, 0.0, 0.0)) for _ in range(nv)]
    indices = []
    for f in bm.faces:
        vs = f.verts
        if len(vs) != 3:
            raise RuntimeError(f"Non-triangle face with {len(vs)} verts")
        i0, i1, i2 = vs[0].index, vs[1].index, vs[2].index
        pa, pb, pc = vs[0].co, vs[1].co, vs[2].co
        fn = (pb - pa).cross(pc - pa)
        normals[i0] += fn
        normals[i1] += fn
        normals[i2] += fn
        indices.extend((i0, i1, i2))

    # Normalize normals and verify positive outward winding on every non-degenerate face
    unit_normals = []
    for i, n in enumerate(normals):
        if n.length_squared < 1e-20:
            raise RuntimeError(f"Degenerate normal on vertex {i}")
        unit_normals.append(n.normalized())

    wrong_winding = 0
    for t in range(0, ni, 3):
        a, b, c = indices[t], indices[t + 1], indices[t + 2]
        fn = (bm.verts[b].co - bm.verts[a].co).cross(bm.verts[c].co - bm.verts[a].co)
        if fn.length_squared < 1e-14:
            continue
        avg_n = unit_normals[a] + unit_normals[b] + unit_normals[c]
        if fn.dot(avg_n) <= 0.0:
            wrong_winding += 1
    if wrong_winding:
        raise RuntimeError(f"{wrong_winding} triangles have inverted winding!")

    # Quantize floats cleanly via single-precision pack (also eliminates -0.0 nondeterminism)
    def clean_f(x):
        f32 = struct.unpack("<f", struct.pack("<f", float(x)))[0]
        return 0.0 if f32 == 0.0 else f32

    def compute_skeleton_hash():
        h = 2166136261
        vals = []
        for knuckle, fan, lengths, _ in FINGER_SPECS:
            vals.extend((knuckle.x, knuckle.y, knuckle.z, fan,
                         lengths[0], lengths[1], lengths[2]))
        vals.extend((THUMB_DIR.x, THUMB_DIR.y, THUMB_DIR.z,
                     THUMB_NAIL.x, THUMB_NAIL.y, THUMB_NAIL.z))
        for v in vals:
            for byte in struct.pack("<f", clean_f(v)):
                h = ((h ^ byte) * 16777619) & 0xFFFFFFFF
        return h

    skel_hash = compute_skeleton_hash()

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    buf = bytearray()
    buf += HAND_MESH_MAGIC
    buf += struct.pack("<IIIII", HAND_MESH_VERSION, nv, ni, HAND_BONE_COUNT, skel_hash)

    for i in range(nv):
        co = bm.verts[i].co
        n = unit_normals[i]
        b0, b1, w0, w1, alpha = weights_alpha[i]
        # Re-normalize in float32 so weight0 + weight1 == 1.0 to float32 precision
        w0_f = clean_f(w0)
        w1_f = clean_f(1.0 - w0_f)
        if w1_f > w0_f:
            b0, b1 = b1, b0
            w0_f, w1_f = w1_f, w0_f
        buf += struct.pack(
            "<6fBBH3f",
            clean_f(co.x), clean_f(co.y), clean_f(co.z),
            clean_f(n.x), clean_f(n.y), clean_f(n.z),
            b0, b1, 0,
            w0_f, w1_f, clean_f(alpha),
        )

    for idx in indices:
        buf += struct.pack("<H", idx)

    with open(out_path, "wb") as f:
        f.write(buf)

    bm.free()

    faded = sum(1 for w in weights_alpha if w[4] < 0.01)
    below_cut = sum(1 for w in weights_alpha if w[4] < 0.5)
    solid = sum(1 for w in weights_alpha if w[4] > 0.99)
    print(f"Exported {out_path}: {nv} verts, {nt} tris, {len(buf)} bytes, "
          f"skel=0x{skel_hash:08x} (faded={faded}, below_cut={below_cut}/{nv}, solid={solid})")
    return nv, nt, len(buf)


# ---------------------------------------------------------------------------
# Blender Eevee 3-angle studio preview renders of the rest pose

def setup_material(mesh_obj):
    mat = bpy.data.materials.new("DreamaHandMat")
    if mat.node_tree is None:
        mat.use_nodes = True
    # Dithered surface with backface culling + high TAA samples gives full depth sorting
    # and a silky smooth wrist fade in Blender 5.2 Eevee!
    if hasattr(mat, "surface_render_method"):
        mat.surface_render_method = 'DITHERED'
    mat.use_backface_culling = True
    nt = mat.node_tree
    nt.nodes.clear()

    out = nt.nodes.new("ShaderNodeOutputMaterial")
    bsdf = nt.nodes.new("ShaderNodeBsdfPrincipled")
    bsdf.inputs["Base Color"].default_value = (0.76, 0.72, 0.69, 1.0)
    bsdf.inputs["Roughness"].default_value = 0.48
    if "Specular IOR Level" in bsdf.inputs:
        bsdf.inputs["Specular IOR Level"].default_value = 0.42
    if "Subsurface Weight" in bsdf.inputs:
        bsdf.inputs["Subsurface Weight"].default_value = 0.14
    if "Subsurface Scale" in bsdf.inputs:
        bsdf.inputs["Subsurface Scale"].default_value = 0.004

    # Wire wrist_alpha attribute to Alpha for realistic fade preview in Eevee!
    attr = nt.nodes.new("ShaderNodeAttribute")
    attr.attribute_name = "wrist_alpha"
    nt.links.new(attr.outputs["Fac"], bsdf.inputs["Alpha"])
    nt.links.new(bsdf.outputs["BSDF"], out.inputs["Surface"])

    mesh_obj.data.materials.append(mat)


def render_blender_previews(mesh_obj, arm_obj, preview_dir):
    os.makedirs(preview_dir, exist_ok=True)
    scene = bpy.context.scene
    scene.render.engine = 'BLENDER_EEVEE'
    if hasattr(scene.eevee, "taa_render_samples"):
        scene.eevee.taa_render_samples = 128
    scene.render.resolution_x = 960
    scene.render.resolution_y = 960
    scene.render.resolution_percentage = 100
    scene.render.image_settings.file_format = 'PNG'
    scene.render.film_transparent = False

    # Clean dark studio backdrop matching Dreama VR preview aesthetic
    world = bpy.data.worlds.new("PreviewWorld")
    scene.world = world
    if world.node_tree is None:
        world.use_nodes = True
    bg = world.node_tree.nodes.get("Background")
    if bg:
        bg.inputs["Color"].default_value = (0.045, 0.050, 0.062, 1.0)
        bg.inputs["Strength"].default_value = 0.35

    # Three-point raking studio lighting so knuckles, nails, tendons & palm hollow read clearly
    def add_light(name, kind, loc, energy, color, size=0.22):
        ldata = bpy.data.lights.new(name, type=kind)
        ldata.energy = energy
        ldata.color = color
        if kind == 'AREA':
            ldata.size = size
        lobj = bpy.data.objects.new(name, ldata)
        bpy.context.collection.objects.link(lobj)
        lobj.location = loc
        direction = Vector((-0.014, 0.075, -0.006)) - Vector(loc)
        lobj.rotation_euler = direction.to_track_quat('-Z', 'Y').to_euler()
        return lobj

    lights = [
        add_light("KeyLight", 'AREA', (-0.30, 0.22, 0.28), 4.2, (1.0, 0.96, 0.92), 0.24),
        add_light("FillLight", 'AREA', (0.34, -0.06, -0.26), 1.6, (0.82, 0.88, 1.0), 0.42),
        add_light("RimLight", 'AREA', (0.10, 0.38, 0.14), 3.4, (0.78, 0.86, 1.0), 0.20),
        add_light("PalmarKey", 'AREA', (-0.24, 0.18, -0.32), 2.2, (0.98, 0.95, 0.92), 0.28),
    ]

    cam_data = bpy.data.cameras.new("PreviewCam")
    cam_data.lens = 60.0
    cam_data.clip_start = 0.01
    cam_data.clip_end = 10.0
    cam_obj = bpy.data.objects.new("PreviewCam", cam_data)
    bpy.context.collection.objects.link(cam_obj)
    scene.camera = cam_obj

    # Hide armature during beauty renders
    arm_obj.hide_render = True
    target = Vector((-0.014, 0.072, -0.008))

    angles = [
        ("rest-dorsal-3q.png",   Vector((-0.15, -0.15,  0.38))),
        ("rest-palmar-3q.png",   Vector(( 0.15, -0.14, -0.38))),
        ("rest-radial-side.png", Vector((-0.44,  0.07,  0.10))),
    ]

    for fname, cam_pos in angles:
        cam_obj.location = cam_pos
        direction = target - cam_pos
        rot_quat = direction.to_track_quat('-Z', 'Y')
        cam_obj.rotation_euler = rot_quat.to_euler()
        scene.render.filepath = os.path.join(preview_dir, fname)
        bpy.ops.render.render(write_still=True)
        print(f"Rendered {scene.render.filepath}")

    # Clean up temporary preview camera/lights before saving .blend
    bpy.data.objects.remove(cam_obj, do_unlink=True)
    bpy.data.cameras.remove(cam_data)
    for lobj in lights:
        ldata = lobj.data
        bpy.data.objects.remove(lobj, do_unlink=True)
        bpy.data.lights.remove(ldata)
    arm_obj.hide_render = False


# ---------------------------------------------------------------------------
# Main pipeline

def parse_args():
    argv = sys.argv
    if "--" in argv:
        argv = argv[argv.index("--") + 1:]
    else:
        argv = []
    parser = argparse.ArgumentParser(description="Build Dreama Blender hand mesh & armature")
    parser.add_argument("--out", default="player/app/src/main/assets/models/hand.mesh",
                        help="Output binary .mesh asset path")
    parser.add_argument("--blend", default="tools/hand-model/hand.blend",
                        help="Output .blend file path (pass empty string to skip)")
    parser.add_argument("--preview-dir", default="",
                        help="Directory for 3-angle Eevee renders (empty to skip)")
    return parser.parse_args(argv)


def main():
    args = parse_args()

    # Clear default scene completely
    bpy.ops.wm.read_factory_settings(use_empty=True)

    # 1. Build clean all-quad base cage
    bm = build_base_cage()
    mesh_data = bpy.data.meshes.new("DreamaHandMesh")
    bm.to_mesh(mesh_data)
    bm.free()

    mesh_obj = bpy.data.objects.new("DreamaHand", mesh_data)
    bpy.context.collection.objects.link(mesh_obj)

    # Smooth shading on all polygons
    mesh_data.polygons.foreach_set("use_smooth", [True] * len(mesh_data.polygons))

    # 2. Apply Catmull-Clark Subdivision Surface (Level 1) for organic contours
    #    (~890 base quads -> ~3,560 quads / ~7,120 tris, within 4k verts / 8k tris budget)
    bpy.context.view_layer.objects.active = mesh_obj
    mesh_obj.select_set(True)
    subsurf = mesh_obj.modifiers.new(name="Subsurf", type='SUBSURF')
    subsurf.subdivision_type = 'CATMULL_CLARK'
    subsurf.levels = 1
    subsurf.render_levels = 1
    bpy.ops.object.modifier_apply(modifier=subsurf.name)

    # 3. Post-subdivision anatomical sculpting (nail plates, tendons, palm creases)
    apply_anatomical_sculpt(mesh_obj.data)
    mesh_obj.data.update()

    # 4. Build exact 16-bone armature & compute smooth 2-bone skin weights + wrist fade
    arm_obj = build_armature()
    weights_alpha = compute_weights_and_alpha(mesh_obj.data)
    assign_rig_to_mesh(mesh_obj, arm_obj, weights_alpha)

    # Setup clean matte material for .blend inspection and Eevee previews
    setup_material(mesh_obj)

    # 5. Export deterministic binary hand.mesh
    export_hand_mesh(mesh_obj, weights_alpha, args.out)

    # 6. Render 3-angle Blender Eevee previews if requested
    if args.preview_dir:
        render_blender_previews(mesh_obj, arm_obj, args.preview_dir)

    # 7. Save inspectable .blend file (local only; gitignored)
    if args.blend:
        os.makedirs(os.path.dirname(os.path.abspath(args.blend)), exist_ok=True)
        bpy.context.preferences.filepaths.save_version = 0
        bpy.ops.wm.save_as_mainfile(filepath=os.path.abspath(args.blend), relative_remap=True)
        print(f"Saved {args.blend}")


if __name__ == "__main__":
    main()
