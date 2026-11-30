#!/usr/bin/env python3
"""
Procedural PICO-4-style right VR controller generator for Dreama (Blender 5.x).

Builds a sleek, trademark-free PICO-4-style right controller from scratch in
Blender (no third-party models, scans, textures, or add-ons), saves an
inspectable .blend file, renders 3-angle Eevee previews, and exports a
deterministic single-part vertex-coloured MXR3 binary asset
(`player/app/src/main/assets/models/controller.room`).

Coordinate frame: OpenXR right-hand grip space, metres:
  +X  right / outer (face buttons A/B, outer tilt of tracking arch)
  -X  left / inner (thumbstick, side grip paddle)
  +Y  up (control deck, top of tracking arch)
  -Z  forward (curved index trigger, front limb of tracking arch)
The runtime mirrors X for the left controller.

Usage:
  blender --background --factory-startup --python tools/hand-model/build_controller.py -- \\
      --out player/app/src/main/assets/models/controller.room \\
      --blend tools/hand-model/controller.blend \\
      --preview-dir player/app/build/hand-blender-preview

SPDX-License-Identifier: GPL-3.0-or-later
Copyright (C) 2026 Dreama contributors
"""

import argparse
import math
import os
import struct
import sys

import bmesh
import bpy
from mathutils import Euler, Matrix, Vector

# ---------------------------------------------------------------------------
# Palette (sRGB directly, matching MXR3 vertex-colour convention in xr_model.c)
# ---------------------------------------------------------------------------
# Matte pearl off-white outer housing & tracking ring chassis
COL_SHELL_WHITE = (0.84, 0.845, 0.865)
# Soft light-grey accent for heel collar / subtle recessed bevels
COL_SHELL_ACCENT = (0.62, 0.63, 0.66)
# Satin black recessed faceplate dish
COL_FACE_BLACK = (0.14, 0.145, 0.16)
# Smoked charcoal IR sensor ribbon on outer spine of the PICO-4 tracking arch
COL_RING_IR = (0.135, 0.14, 0.155)
# Matte dark charcoal for trigger, grip paddle, thumbstick base & button sides
COL_CTRL_DARK = (0.21, 0.215, 0.235)
# Slightly lifted satin graphite for button top caps & thumbstick rim highlight
COL_CTRL_CAP = (0.31, 0.32, 0.35)
# Deep concave stick dish center & menu pill accent
COL_STICK_DISH = (0.17, 0.175, 0.19)
COL_MENU_BTN = (0.28, 0.29, 0.32)

# Control anchors in right-hand OpenXR grip space (metres), matching test_hand.c
# Deck tilt (-9.5 deg) aligns with STICK, LOWER_BUTTON, and UPPER_BUTTON while
# keeping the rear-outer bezel and ButtonLower shoulder clear of thumb_1.
HEAD_CENTER = Vector((0.0, 0.0376, -0.0215))
HEAD_TILT_RAD = math.radians(-9.5)   # pitch around X (front tipped gently down)
HANDLE_BOT = Vector((0.0, -0.056, 0.0225))
HANDLE_TOP = Vector((0.0, 0.026, -0.0115))

HEAD_RX = 0.0242
HEAD_RZ = 0.0335


def srgb_to_linear(c):
    if c <= 0.04045:
        return c / 12.92
    return ((c + 0.055) / 1.055) ** 2.4


def rot_x(v, angle):
    c, s = math.cos(angle), math.sin(angle)
    return Vector((v.x, v.y * c - v.z * s, v.y * s + v.z * c))


def rot_y(v, angle):
    c, s = math.cos(angle), math.sin(angle)
    return Vector((v.x * c + v.z * s, v.y, -v.x * s + v.z * c))


def rot_z(v, angle):
    c, s = math.cos(angle), math.sin(angle)
    return Vector((v.x * c - v.y * s, v.x * s + v.y * c, v.z))


def head_to_grip(local_pt):
    return HEAD_CENTER + rot_x(local_pt, HEAD_TILT_RAD)


def grip_to_head(grip_pt):
    return rot_x(grip_pt - HEAD_CENTER, -HEAD_TILT_RAD)


def clamp(v, lo, hi):
    return max(lo, min(hi, v))


def smoothstep(e0, e1, x):
    t = clamp((x - e0) / (e1 - e0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def dish_y_at(lx, lz):
    """Gentle ergonomic crown height of the recessed satin-black faceplate."""
    r2 = (lx / HEAD_RX) ** 2 + (lz / HEAD_RZ) ** 2
    return 0.0106 - 0.0028 * min(r2, 1.2)


# ---------------------------------------------------------------------------
# Watertight BMesh builders (strictly outward CCW winding, per-face color ID)
# ---------------------------------------------------------------------------
COLOR_TABLE = [
    ("ShellWhite", COL_SHELL_WHITE, 0.38, 0.02),
    ("ShellAccent", COL_SHELL_ACCENT, 0.42, 0.05),
    ("FaceBlack", COL_FACE_BLACK, 0.22, 0.04),
    ("RingIR", COL_RING_IR, 0.14, 0.08),
    ("CtrlDark", COL_CTRL_DARK, 0.45, 0.03),
    ("CtrlCap", COL_CTRL_CAP, 0.35, 0.04),
    ("StickDish", COL_STICK_DISH, 0.55, 0.02),
    ("MenuBtn", COL_MENU_BTN, 0.35, 0.04),
]

MAT_SHELL_WHITE = 0
MAT_SHELL_ACCENT = 1
MAT_FACE_BLACK = 2
MAT_RING_IR = 3
MAT_CTRL_DARK = 4
MAT_CTRL_CAP = 5
MAT_STICK_DISH = 6
MAT_MENU_BTN = 7


def create_materials():
    mats = []
    for name, srgb_col, rough, metal in COLOR_TABLE:
        mat = bpy.data.materials.new(name=name)
        if mat.node_tree is None:
            mat.use_nodes = True
        bsdf = mat.node_tree.nodes.get("Principled BSDF")
        if bsdf is not None:
            lin = tuple(srgb_to_linear(c) for c in srgb_col) + (1.0,)
            bsdf.inputs["Base Color"].default_value = lin
            bsdf.inputs["Roughness"].default_value = rough
            bsdf.inputs["Metallic"].default_value = metal
        mats.append(mat)
    return mats


def ensure_outward_winding(bm):
    """Verify closed mesh has positive signed volume; flip all faces if inverted."""
    bm.normal_update()
    vol = bm.calc_volume(signed=True)
    if vol < 0.0:
        bmesh.ops.reverse_faces(bm, faces=bm.faces[:])
        bm.normal_update()
        vol = bm.calc_volume(signed=True)
    return vol


def add_loft_rings(bm, rings, mat_per_band, cap_start=None, cap_end=None,
                   mat_start=0, mat_end=0, smooth=True):
    """
    Create a watertight closed tube from vertex loops `rings` (equal length n),
    with optional start/end pole caps.
    """
    n = len(rings[0])
    v_rings = [[bm.verts.new(p) for p in ring] for ring in rings]

    for r in range(len(v_rings) - 1):
        mat_idx = mat_per_band[r] if isinstance(mat_per_band, (list, tuple)) else mat_per_band
        for j in range(n):
            jn = (j + 1) % n
            f = bm.faces.new((v_rings[r][j], v_rings[r][jn],
                              v_rings[r + 1][jn], v_rings[r + 1][j]))
            f.material_index = mat_idx
            f.smooth = smooth

    if cap_start is not None:
        v_pole = bm.verts.new(cap_start)
        for j in range(n):
            jn = (j + 1) % n
            f = bm.faces.new((v_pole, v_rings[0][jn], v_rings[0][j]))
            f.material_index = mat_start
            f.smooth = smooth

    if cap_end is not None:
        v_pole = bm.verts.new(cap_end)
        last = v_rings[-1]
        for j in range(n):
            jn = (j + 1) % n
            f = bm.faces.new((v_pole, last[j], last[jn]))
            f.material_index = mat_end
            f.smooth = smooth


# ---------------------------------------------------------------------------
# 1. Ergonomic PICO-4 Sculpted Handle + Flared Trigger-Chin Neck
# ---------------------------------------------------------------------------
def build_handle_mesh():
    """
    Sleek PICO-4 pistol-grip handle running along HANDLE_BOT -> HANDLE_TOP,
    flaring smoothly into the underside of the head and front trigger chin
    so the body reads as one seamless sculpted shell.
    Finger-wrap zone stays <= 16.0 mm radius for clean clearance on all poses.
    """
    bm = bmesh.new()
    axis = HANDLE_TOP - HANDLE_BOT
    up = axis.normalized()
    right = Vector((1.0, 0.0, 0.0))
    back = right.cross(up).normalized()  # toward +Z/+Y (heel/palm side)
    front = -back                        # toward -Z/-Y (finger/trigger side)

    # (t, rx, rzf, rzb, xs, fs, mat_for_band_above)
    stations = [
        (0.000, 0.0108, 0.0110, 0.0114, 0.0000, 0.0000, MAT_SHELL_ACCENT),
        (0.050, 0.0128, 0.0130, 0.0136, 0.0000, 0.0000, MAT_SHELL_WHITE),
        (0.160, 0.0144, 0.0145, 0.0158, 0.0002, -0.0003, MAT_SHELL_WHITE),
        (0.360, 0.0154, 0.0151, 0.0167, 0.0003, -0.0004, MAT_SHELL_WHITE),
        (0.560, 0.0157, 0.0153, 0.0168, 0.0002, -0.0002, MAT_SHELL_WHITE),
        (0.740, 0.0157, 0.0155, 0.0163, 0.0000,  0.0002, MAT_SHELL_WHITE),
        (0.870, 0.0164, 0.0164, 0.0158, 0.0000,  0.0010, MAT_SHELL_WHITE),  # sleek contoured neck
        (0.990, 0.0185, 0.0182, 0.0165, 0.0000,  0.0022, MAT_SHELL_WHITE),  # blends smoothly into head underside
        (1.080, 0.0172, 0.0175, 0.0155, 0.0000,  0.0024, MAT_SHELL_WHITE),  # buried cap inside head
    ]

    segs = 18
    rings = []
    mats = []
    for idx, (t, rx, rzf, rzb, xs, fs, mat_id) in enumerate(stations):
        center = HANDLE_BOT + axis * t + right * xs + front * fs
        ring = []
        for j in range(segs):
            phi = 2.0 * math.pi * j / segs
            cp = math.cos(phi)
            sp = math.sin(phi)
            rz = rzb if sp >= 0.0 else rzf
            rx_eff = rx
            # Slight inner-front flat contour where the side grip paddle sits
            if cp < 0.0 and sp < 0.25 and 0.42 <= t <= 0.80:
                rx_eff *= 0.94
            p = center + right * (cp * rx_eff) + back * (sp * rz)
            ring.append(p)
        rings.append(ring)
        if idx < len(stations) - 1:
            mats.append(mat_id)

    cap_start = HANDLE_BOT - up * 0.0030
    cap_end = HANDLE_BOT + axis * 1.12 + front * 0.0055
    add_loft_rings(bm, rings, mats,
                   cap_start=cap_start, cap_end=cap_end,
                   mat_start=MAT_SHELL_ACCENT, mat_end=MAT_SHELL_WHITE)
    ensure_outward_winding(bm)
    return bm


# ---------------------------------------------------------------------------
# 2. Sculpted PICO-4 Head + Domed Satin-Black Recessed Faceplate Dish
# ---------------------------------------------------------------------------
def build_head_mesh():
    """
    Ergonomic oval tapered controller head centered at HEAD_CENTER tilted -14 deg.
    The top white bezel and recessed satin-black faceplate follow a gentle
    ergonomic crown curve (dish_y_at) so the rear-outer perimeter drops smoothly
    beneath the thumb knuckle while the control deck stays crisp and recessed.
    """
    bm = bmesh.new()
    segs = 20

    def ring_at(sx, sz, y_offset, z_off=0.0, use_crown=False, crown_mult=1.0):
        pts = []
        for j in range(segs):
            phi = 2.0 * math.pi * j / segs
            cp = math.cos(phi)
            sp = math.sin(phi)
            # Sleek PICO-4 oval teardrop planform (slightly narrower nose at -Z)
            taper = 1.0 - 0.07 * max(0.0, -sp) + 0.015 * max(0.0, sp)
            x = cp * HEAD_RX * sx * taper
            z = sp * HEAD_RZ * sz + z_off
            if use_crown:
                r2 = (x / HEAD_RX) ** 2 + (z / HEAD_RZ) ** 2
                y_val = y_offset - 0.0028 * crown_mult * min(r2, 1.25)
            else:
                y_val = y_offset
            pts.append(head_to_grip(Vector((x, y_val, z))))
        return pts

    # (sx, sz, y_val_or_base, z_off, use_crown, crown_mult, mat_band_above)
    profile = [
        (0.32, 0.34, -0.0124, -0.0005, False, 0.0, MAT_SHELL_WHITE),  # bottom bowl blends into neck
        (0.72, 0.74, -0.0090, -0.0003, False, 0.0, MAT_SHELL_WHITE),  # lower curved chin/heel
        (0.95, 0.96, -0.0022,  0.0000, False, 0.0, MAT_SHELL_WHITE),  # sleek lower wall
        (1.00, 1.00,  0.0032,  0.0000, False, 0.0, MAT_SHELL_WHITE),  # outer shoulder
        (0.94, 0.94,  0.0108,  0.0000, True,  1.25, MAT_SHELL_WHITE), # outer white bezel curve
        (0.84, 0.85,  0.0115,  0.0003, True,  1.05, MAT_FACE_BLACK),  # crisp white->black rim
        (0.78, 0.79,  0.0104,  0.0003, True,  1.00, MAT_FACE_BLACK),  # recessed dish edge
        (0.42, 0.44,  0.0106,  0.0003, True,  1.00, MAT_FACE_BLACK),  # inner dish ring
    ]

    rings = [ring_at(sx, sz, yv, zo, uc, cm) for (sx, sz, yv, zo, uc, cm, _) in profile]
    mats = [p[6] for p in profile[:-1]]
    cap_start = head_to_grip(Vector((0.0, -0.0132, -0.0005)))
    cap_end = head_to_grip(Vector((0.0, dish_y_at(0.0, 0.0003), 0.0003)))
    add_loft_rings(bm, rings, mats,
                   cap_start=cap_start, cap_end=cap_end,
                   mat_start=MAT_SHELL_WHITE, mat_end=MAT_FACE_BLACK)
    ensure_outward_winding(bm)
    return bm


# ---------------------------------------------------------------------------
# 3. Iconic PICO-4 Diagonal Sweeping Two-Tone Tracking Ribbon Arch
# ---------------------------------------------------------------------------
def build_tracking_ring_mesh():
    """
    Signature PICO-4 diagonal flat-ribbon tracking arch sweeping diagonally
    from the top-inner front bezel (-X, -Z) up and outward (+X, +Y) across the
    hand to the bottom-outer rear bezel (+X, +Z), pitched with the head tilt.
    - Matches PICO 4's real diagonal arch geometry while keeping a clean
      corridor for all natural thumb poses and pinch transitions.
    - Sleek chamfered flat ribbon cross-section (~10.4 mm wide, 6.0 mm thin
      radially), with iconic PICO-4 two-tone matte off-white inner frame &
      side rails paired with a smoked-charcoal outer IR tracking band.
    """
    bm = bmesh.new()
    center = Vector((0.0040, 0.0560, -0.0200))
    tilt_z = math.radians(-105.0)
    tilt_x = math.radians(-24.0)   # pitched naturally with the forward-leaning head
    tilt_y = math.radians(10.0)    # authentic PICO-4 top-inner to bottom-outer diagonal sweep
    r_major_x = 0.0365
    r_major_z = 0.0365

    def orient(v):
        return rot_y(rot_x(rot_z(v, tilt_z), tilt_x), tilt_y)

    segs = 34
    cs = [
        # (rad_offset, norm_offset, mat_for_face_to_next)
        # Sleek symmetric PICO-4 chamfered ribbon (~8.2 mm wide, 5.0 mm thin radially)
        ( 0.0024, -0.0022, MAT_RING_IR),       # 0: outer-inner chamfer -> outer IR spine
        ( 0.0025,  0.0026, MAT_RING_IR),       # 1: outer-dorsal chamfer
        ( 0.0011,  0.0044, MAT_SHELL_WHITE),   # 2: dorsal outer rail
        (-0.0011,  0.0042, MAT_SHELL_WHITE),   # 3: dorsal inner rail
        (-0.0024,  0.0022, MAT_SHELL_WHITE),   # 4: inner spine dorsal
        (-0.0024, -0.0020, MAT_SHELL_WHITE),   # 5: inner spine thumb-side
        (-0.0011, -0.0038, MAT_SHELL_WHITE),   # 6: thumb-side inner rail
        ( 0.0011, -0.0038, MAT_RING_IR),       # 7: thumb-side outer rail -> outer IR spine
    ]
    sides = len(cs)

    v_rings = []
    for i in range(segs):
        u = 2.0 * math.pi * i / segs
        cu, su = math.cos(u), math.sin(u)
        # C2-continuous asymmetric vertical radius: upper arch stays pure ellipse
        # while buried lower arc (cu > 0) rises cleanly inside the head interior
        bot = max(0.0, cu)
        r_x_eff = r_major_x - 0.0125 * (bot * bot)
        r_z_eff = r_major_z - 0.0065 * (bot * bot * bot)
        bury = smoothstep(0.55, 0.95, bot)
        # Sculptural PICO-4 stem taper where the rear pillar meets the bezel
        # (sleeker stem near the thumb corridor, fuller ribbon across the top arch)
        rear_stem = math.exp(-((u - math.radians(78.0)) / 0.48) ** 2)
        w_scale = (1.0 - 0.50 * bury) * (1.0 - 0.18 * rear_stem)
        r_scale = (1.0 - 0.35 * bury) * (1.0 - 0.38 * rear_stem)

        spine_local = Vector((cu * r_x_eff, 0.0, su * r_z_eff))
        rad_local = Vector((cu / max(r_x_eff, 1e-4), 0.0, su / max(r_z_eff, 1e-4))).normalized()
        norm_local = Vector((0.0, 1.0, 0.0))

        spine_grip = center + orient(spine_local)
        rad_grip = orient(rad_local)
        norm_grip = orient(norm_local)

        ring = []
        for rad_off, norm_off, _ in cs:
            p_grip = spine_grip + rad_grip * (rad_off * r_scale) + norm_grip * (norm_off * w_scale)
            ring.append(bm.verts.new(p_grip))
        v_rings.append(ring)

    for i in range(segs):
        inext = (i + 1) % segs
        for j in range(sides):
            jnext = (j + 1) % sides
            f = bm.faces.new((v_rings[i][j], v_rings[inext][j],
                              v_rings[inext][jnext], v_rings[i][jnext]))
            f.material_index = cs[j][2]
            f.smooth = True

    ensure_outward_winding(bm)
    return bm


# ---------------------------------------------------------------------------
# 4. Concave Thumbstick (socket collar + narrow stalk + concave mushroom cap)
# ---------------------------------------------------------------------------
def build_thumbstick_mesh():
    """
    Real PICO-4 thumbstick aligned to test_hand.c STICK = (-0.008, 0.0516, -0.017)
    with a concave thumb dish sitting cleanly beneath the thumb pad.
    """
    bm = bmesh.new()
    segs = 14
    stick_hl = grip_to_head(Vector((-0.0080, 0.0516, -0.0170)))
    cx, cz = stick_hl.x, stick_hl.z
    yb = dish_y_at(cx, cz)

    profile = [
        (0.0080, yb - 0.0020, MAT_CTRL_DARK),   # embedded socket base
        (0.0080, yb + 0.0005, MAT_CTRL_DARK),   # subtle collar rim proud of dish
        (0.0034, yb + 0.0009, MAT_CTRL_DARK),   # slender stalk bottom
        (0.0034, yb + 0.0024, MAT_CTRL_DARK),   # stalk top under cap
        (0.0074, yb + 0.0030, MAT_CTRL_DARK),   # cap underside flare
        (0.0078, yb + 0.0039, MAT_CTRL_CAP),    # cap outer bevel rim
        (0.0064, yb + 0.0042, MAT_STICK_DISH),  # raised thumb lip (~0.0142)
        (0.0031, yb + 0.0035, MAT_STICK_DISH),  # concave thumb dish slope
    ]
    rings = []
    mats = []
    for idx, (rad, yv, mid) in enumerate(profile):
        ring = []
        for j in range(segs):
            phi = 2.0 * math.pi * j / segs
            ring.append(head_to_grip(Vector((cx + rad * math.cos(phi), yv, cz + rad * math.sin(phi)))))
        rings.append(ring)
        if idx < len(profile) - 1:
            mats.append(mid)

    add_loft_rings(bm, rings, mats,
                   cap_start=head_to_grip(Vector((cx, yb - 0.0024, cz))),
                   cap_end=head_to_grip(Vector((cx, yb + 0.0033, cz))),
                   mat_start=MAT_CTRL_DARK, mat_end=MAT_STICK_DISH)
    ensure_outward_winding(bm)
    return bm


# ---------------------------------------------------------------------------
# 5. Domed A/B (or X/Y) Face Buttons & Flush Menu/System Pill (zero logos)
# ---------------------------------------------------------------------------
def build_face_button_mesh(local_x, local_z, radius, height_proud,
                           mat_side=MAT_CTRL_DARK, mat_top=MAT_CTRL_CAP,
                           segs=10, oval_scale_z=1.0):
    """Watertight tactile domed cylindrical/pill button on the curved faceplate."""
    bm = bmesh.new()
    y_base = dish_y_at(local_x, local_z)
    y_top = y_base + height_proud
    profile = [
        (radius * 1.00, y_base - 0.0020, mat_side),
        (radius * 0.96, y_base + height_proud * 0.40, mat_side),
        (radius * 0.68, y_base + height_proud * 0.78, mat_top),
        (radius * 0.30, y_top, mat_top),
    ]
    rings = []
    mats = []
    for idx, (rad, yv, mid) in enumerate(profile):
        ring = []
        for j in range(segs):
            phi = 2.0 * math.pi * j / segs
            x = local_x + rad * math.cos(phi)
            z = local_z + rad * oval_scale_z * math.sin(phi)
            ring.append(head_to_grip(Vector((x, yv, z))))
        rings.append(ring)
        if idx < len(profile) - 1:
            mats.append(mid)

    add_loft_rings(bm, rings, mats,
                   cap_start=head_to_grip(Vector((local_x, y_base - 0.0023, local_z))),
                   cap_end=head_to_grip(Vector((local_x, y_top + 0.0002, local_z))),
                   mat_start=mat_side, mat_end=mat_top)
    ensure_outward_winding(bm)
    return bm


# ---------------------------------------------------------------------------
# 6. Integrated Contoured Index Trigger (seated cleanly in front chin/neck)
# ---------------------------------------------------------------------------
def build_trigger_mesh():
    """
    Sleek, cantilevered PICO-4 curved index trigger emerging cleanly from the
    underside of the front head chin and angling slightly forward-downward
    (like a real pistol-grip VR trigger). Front finger-contact surface aligns
    with TRIGGER_FACE = (0, 0.012, -0.062) while leaving the ergonomic bay
    behind the trigger open so the middle finger sweeps cleanly underneath.
    """
    bm = bmesh.new()
    # Profile stations running from upper hinge (buried inside front chin)
    # down along the sleek cantilevered PICO-4 curved trigger blade to its
    # rounded lower tip:
    # (center_y, center_z, half_w_x, half_depth_front, half_depth_back)
    # Cross-sections are oriented strictly perpendicular to the centerline
    # tangent so the neck never pinches, flaring cleanly out of the chin while
    # keeping the finger-contact blade a realistic ~5.2 mm curved shell aligned
    # within ~1.4 mm of TRIGGER_FACE = (0, 0.012, -0.062).
    stations = [
        ( 0.0305, -0.0445, 0.0060, 0.0044, 0.0046),  # hinge buried deep inside head chin
        ( 0.0256, -0.0502, 0.0060, 0.0030, 0.0032),  # solid neck emerging under chin
        ( 0.0198, -0.0558, 0.0062, 0.0024, 0.0023),  # upper shoulder curving smoothly down
        ( 0.0140, -0.0582, 0.0064, 0.0024, 0.0023),  # upper finger-pad crest (front ~ -0.0605)
        ( 0.0088, -0.0592, 0.0061, 0.0024, 0.0022),  # main index contact face (front ~ -0.0615)
        ( 0.0044, -0.0586, 0.0054, 0.0023, 0.0022),  # lower ergonomic taper
        ( 0.0018, -0.0574, 0.0040, 0.0020, 0.0020),  # clean rounded lower tip (clears middle)
    ]

    centers = [Vector((0.0, cy, cz)) for (cy, cz, _, _, _) in stations]
    right = Vector((1.0, 0.0, 0.0))
    segs = 10
    rings = []
    mats = []
    for idx, (cy, cz, hx, hdf, hdb) in enumerate(stations):
        if idx == 0:
            tang = (centers[1] - centers[0]).normalized()
        elif idx == len(stations) - 1:
            tang = (centers[-1] - centers[-2]).normalized()
        else:
            tang = (centers[idx + 1] - centers[idx - 1]).normalized()
        # Outward front normal strictly perpendicular to centerline tangent
        # (tang runs down (-Y), so (0, -tang.z, tang.y) points forward (-Z))
        n_front = Vector((0.0, -tang.z, tang.y)).normalized()
        center = centers[idx]
        ring = []
        for j in range(segs):
            # phi: 0 = +X, pi/2 = back (-n_front), pi = -X, 3pi/2 = front (+n_front)
            phi = 2.0 * math.pi * j / segs
            cp, sp = math.cos(phi), math.sin(phi)
            # Crisp rounded-rectangular blade cross-section (squircle)
            sc = math.copysign(abs(cp) ** 0.78, cp)
            ss = math.copysign(abs(sp) ** 0.85, sp)
            hd = hdf if sp < 0.0 else hdb
            # Gentle ergonomic finger dish on the front face (sp < -0.4)
            dish = 0.0004 * (1.0 - cp * cp) if (sp < -0.4 and 3 <= idx <= 5) else 0.0
            p = center + right * (sc * hx) - n_front * (ss * hd - dish)
            ring.append(p)
        rings.append(ring)
        if idx < len(stations) - 1:
            mats.append(MAT_CTRL_DARK)

    t0 = (centers[1] - centers[0]).normalized()
    t1 = (centers[-1] - centers[-2]).normalized()
    cap_start = centers[0] - t0 * 0.0020
    cap_end = centers[-1] + t1 * 0.0014
    add_loft_rings(bm, rings, mats,
                   cap_start=cap_start, cap_end=cap_end,
                   mat_start=MAT_CTRL_DARK, mat_end=MAT_CTRL_DARK)
    ensure_outward_winding(bm)
    return bm


# ---------------------------------------------------------------------------
# 7. Crisp Injection-Molded Side Grip Button (rounded pill protruding cleanly)
# ---------------------------------------------------------------------------
def build_grip_button_mesh():
    """
    Sleek PICO-4 middle-finger grip squeeze button on the inner-front (-X/-Z)
    side of the upper handle. Extruded radially outward with a clean stadium
    (rounded pill) perimeter perpendicular to the handle wall so the seam is
    razor-sharp with zero sawtooth intersection artifacts, staying <= 16.0 mm
    from the handle centerline.
    """
    bm = bmesh.new()
    axis = HANDLE_TOP - HANDLE_BOT
    up = axis.normalized()
    right = Vector((1.0, 0.0, 0.0))
    back = right.cross(up).normalized()
    front = -back

    # Outward normal of the inner-front grip recess
    out_dir = (-right * 0.88 + front * 0.475).normalized()
    tan_dir = up.cross(out_dir).normalized()
    center_t = 0.615
    base_center = HANDLE_BOT + axis * center_t

    # Stadium (rounded pill) outline in (along_handle u_s, across_tan u_t)
    # Total height ~24 mm (half_len = 0.0120), width ~9.2 mm (half_w = 0.0046)
    half_straight = 0.0074
    cap_r = 0.0046
    n_arc = 6  # 6 segments per semicircular end -> 12 perimeter vertices total

    pill_2d = []
    # Top semicircle (u_s >= +half_straight)
    for k in range(n_arc + 1):
        ang = math.pi * k / n_arc  # 0 (+tan) -> pi (-tan)
        pill_2d.append((half_straight + cap_r * math.sin(ang), cap_r * math.cos(ang)))
    # Bottom semicircle (u_s <= -half_straight)
    for k in range(n_arc + 1):
        ang = math.pi + math.pi * k / n_arc  # pi (-tan) -> 2pi (+tan)
        pill_2d.append((-half_straight + cap_r * math.sin(ang), cap_r * math.cos(ang)))
    # Deduplicate endpoints where semicircle meets straight side
    # Keep 12 clean evenly spaced perimeter vertices around the stadium
    outline = []
    for k in range(n_arc):
        ang = math.pi * (k + 0.5) / n_arc
        outline.append((half_straight + cap_r * math.sin(ang), cap_r * math.cos(ang)))
    for k in range(n_arc):
        ang = math.pi + math.pi * (k + 0.5) / n_arc
        outline.append((-half_straight + cap_r * math.sin(ang), cap_r * math.cos(ang)))

    # Radial extrusion layers from deep inside handle -> proud beveled cap
    # (scale_2d, r_out_offset, mat_band_above)
    layers = [
        (1.00, 0.0108, MAT_CTRL_DARK),   # buried root inside white handle
        (1.00, 0.0155, MAT_CTRL_DARK),   # crisp wall emerging past handle surface (~0.0146)
        (0.86, 0.0161, MAT_CTRL_CAP),    # chamfered outer bevel edge
        (0.45, 0.0162, MAT_CTRL_CAP),    # gently crowned tactile face
    ]

    rings = []
    mats = []
    for idx, (sc, rad, mid) in enumerate(layers):
        ring = []
        for u_s, u_t in outline:
            # Conform subtly to handle curvature across u_t so ends sit evenly proud
            curve_drop = 0.0005 * ((u_t / cap_r) ** 2)
            p = (base_center
                 + up * (u_s * sc)
                 + tan_dir * (u_t * sc)
                 + out_dir * (rad - curve_drop))
            ring.append(p)
        rings.append(ring)
        if idx < len(layers) - 1:
            mats.append(mid)

    add_loft_rings(bm, rings, mats,
                   cap_start=base_center + out_dir * 0.0102,
                   cap_end=base_center + out_dir * 0.0163,
                   mat_start=MAT_CTRL_DARK, mat_end=MAT_CTRL_CAP)
    ensure_outward_winding(bm)
    return bm


# ---------------------------------------------------------------------------
# Assemble Blender Scene + Deterministic MXR3 Export
# ---------------------------------------------------------------------------
def build_controller_scene():
    mats = create_materials()
    parent = bpy.data.objects.new("DreamaController", None)
    bpy.context.collection.objects.link(parent)

    # Exact head-local positions for LOWER (A/X) & UPPER (B/Y) buttons
    lower_hl = grip_to_head(Vector((0.0090, 0.0545, -0.0070)))
    upper_hl = grip_to_head(Vector((0.0110, 0.0525, -0.0225)))

    parts_spec = [
        ("Handle", build_handle_mesh()),
        ("Head", build_head_mesh()),
        ("TrackingRing", build_tracking_ring_mesh()),
        ("Thumbstick", build_thumbstick_mesh()),
        # Lower face button (A on right / X on left) — domed, no letters/logos
        ("ButtonLower", build_face_button_mesh(
            lower_hl.x, lower_hl.z, radius=0.0036, height_proud=0.0027,
            mat_side=MAT_CTRL_DARK, mat_top=MAT_CTRL_CAP, segs=10)),
        # Upper face button (B on right / Y on left) — domed, no letters/logos
        ("ButtonUpper", build_face_button_mesh(
            upper_hl.x, upper_hl.z, radius=0.0039, height_proud=0.0031,
            mat_side=MAT_CTRL_DARK, mat_top=MAT_CTRL_CAP, segs=10)),
        # Flush circular Menu/System button on inner-rear faceplate (no logo)
        ("ButtonMenu", build_face_button_mesh(
            -0.0042, 0.0215, radius=0.0029, height_proud=0.0011,
            mat_side=MAT_CTRL_DARK, mat_top=MAT_MENU_BTN, segs=10)),
        ("Trigger", build_trigger_mesh()),
        ("GripButton", build_grip_button_mesh()),
    ]

    objs = []
    for name, bm in parts_spec:
        me = bpy.data.meshes.new(name + "Mesh")
        bm.to_mesh(me)
        bm.free()
        for m in mats:
            me.materials.append(m)
        obj = bpy.data.objects.new(name, me)
        obj.parent = parent
        bpy.context.collection.objects.link(obj)
        objs.append(obj)

    return parent, objs


def extract_part_triangles(obj, crease_angle_deg=44.0):
    """
    Triangulate deterministically with split-normals at material boundaries
    and sharp creases (> crease_angle_deg) for crisp two-tone Gouraud shading.
    """
    bm = bmesh.new()
    bm.from_mesh(obj.data)
    bmesh.ops.triangulate(bm, faces=bm.faces[:], quad_method='FIXED', ngon_method='BEAUTY')
    bm.faces.ensure_lookup_table()
    bm.verts.ensure_lookup_table()
    bm.normal_update()

    cos_crease = math.cos(math.radians(crease_angle_deg))
    verts_out = []
    indices_out = []
    vert_buckets = {}
    tri_bucket_refs = []

    for f in bm.faces:
        if f.calc_area() < 1e-12:
            continue
        fn = f.normal.copy()
        if fn.length < 1e-12:
            continue
        fn.normalize()
        mat_id = f.material_index
        corner_ids = []
        for loop in f.loops:
            vi = loop.vert.index
            buckets = vert_buckets.setdefault(vi, [])
            chosen = None
            for b in buckets:
                if b[0] == mat_id and b[1].dot(fn) >= cos_crease:
                    chosen = b
                    break
            if chosen is None:
                out_idx = len(verts_out)
                pos = loop.vert.co.copy()
                rgb = COLOR_TABLE[mat_id][1]
                verts_out.append([pos, Vector((0.0, 0.0, 0.0)), rgb])
                chosen = [mat_id, fn.copy(), out_idx]
                buckets.append(chosen)
            verts_out[chosen[2]][1] += fn * f.calc_area()
            corner_ids.append(chosen[2])
        tri_bucket_refs.append(tuple(corner_ids))

    final_verts = []
    for pos, n_acc, rgb in verts_out:
        if n_acc.length < 1e-12:
            n_acc = Vector((0.0, 1.0, 0.0))
        else:
            n_acc.normalize()
        final_verts.append((
            (round(pos.x, 6), round(pos.y, 6), round(pos.z, 6)),
            (round(n_acc.x, 6), round(n_acc.y, 6), round(n_acc.z, 6)),
            rgb,
        ))

    for a, b, c in tri_bucket_refs:
        indices_out.extend((a, b, c))

    bm.free()
    return final_verts, indices_out


def export_controller_room(objs, out_path):
    """Export all controller sub-parts into one MXR3 vertex-coloured mesh."""
    all_verts = []
    all_indices = []
    for obj in objs:
        part_verts, part_indices = extract_part_triangles(obj)
        base = len(all_verts)
        all_verts.extend(part_verts)
        all_indices.extend(i + base for i in part_indices)

    vertex_count = len(all_verts)
    index_count = len(all_indices)
    tri_count = index_count // 3

    wrong = 0
    for t in range(0, index_count, 3):
        p0 = Vector(all_verts[all_indices[t]][0])
        p1 = Vector(all_verts[all_indices[t + 1]][0])
        p2 = Vector(all_verts[all_indices[t + 2]][0])
        face_n = (p1 - p0).cross(p2 - p0)
        if face_n.length_squared < 1e-16:
            continue
        vn = (Vector(all_verts[all_indices[t]][1])
              + Vector(all_verts[all_indices[t + 1]][1])
              + Vector(all_verts[all_indices[t + 2]][1]))
        if face_n.dot(vn) <= 0.0:
            wrong += 1

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(b"MXR3")
        f.write(struct.pack("<IIII", vertex_count, index_count, 1, 0))
        f.write(struct.pack("<IIi", 0, index_count, -1))
        f.write(struct.pack("<I", 0))
        for pos, norm, rgb in all_verts:
            f.write(struct.pack("<11f",
                                pos[0], pos[1], pos[2],
                                norm[0], norm[1], norm[2],
                                0.0, 0.0,
                                rgb[0], rgb[1], rgb[2]))
        f.write(struct.pack(f"<{index_count}I", *all_indices))

    byte_size = os.path.getsize(out_path)
    print(f"Exported {out_path}: {vertex_count} verts, {tri_count} tris, "
          f"{byte_size} bytes (inverted={wrong})")
    if wrong > 0:
        raise RuntimeError(f"Controller mesh has {wrong} inverted triangles!")


# ---------------------------------------------------------------------------
# 3-angle Blender Eevee Previews (full controller cleanly framed)
# ---------------------------------------------------------------------------
def render_controller_previews(preview_dir):
    os.makedirs(preview_dir, exist_ok=True)
    scene = bpy.context.scene
    scene.render.engine = 'BLENDER_EEVEE'
    scene.eevee.taa_render_samples = 64
    scene.render.resolution_x = 960
    scene.render.resolution_y = 720
    scene.render.resolution_percentage = 100
    scene.render.image_settings.file_format = 'PNG'
    scene.render.film_transparent = False
    scene.view_settings.view_transform = 'AgX'
    scene.view_settings.look = 'AgX - Base Contrast'

    world = bpy.data.worlds.new("ControllerPreviewWorld")
    scene.world = world
    if world.node_tree is None:
        world.use_nodes = True
    bg = world.node_tree.nodes.get("Background")
    if bg is not None:
        bg.inputs["Color"].default_value = (0.018, 0.021, 0.028, 1.0)
        bg.inputs["Strength"].default_value = 0.85

    def add_light(name, ltype, loc, rot_deg, energy, color, size=0.45):
        ld = bpy.data.lights.new(name=name, type=ltype)
        ld.energy = energy
        ld.color = color
        if ltype == 'AREA':
            ld.size = size
        lo = bpy.data.objects.new(name, ld)
        lo.location = loc
        lo.rotation_euler = Euler(tuple(math.radians(a) for a in rot_deg), 'XYZ')
        bpy.context.collection.objects.link(lo)

    add_light("KeyLight", 'AREA', (-0.25, 0.42, 0.28), (-52, 0, -35), 24.0, (1.0, 0.98, 0.96), 0.55)
    add_light("FillLight", 'AREA', (0.38, 0.16, -0.25), (-72, 0, 130), 10.0, (0.86, 0.92, 1.0), 0.65)
    add_light("RimLight", 'AREA', (0.15, 0.32, -0.42), (-115, 0, 20), 14.0, (0.90, 0.95, 1.0), 0.45)

    cam_data = bpy.data.cameras.new("PreviewCam")
    cam_data.lens = 46.0
    cam_data.clip_start = 0.01
    cam_data.clip_end = 10.0
    cam_obj = bpy.data.objects.new("PreviewCam", cam_data)
    bpy.context.collection.objects.link(cam_obj)
    scene.camera = cam_obj

    target = Vector((0.004, 0.018, -0.018))
    views = [
        ("controller-rear-3q.png", Vector((-0.18, 0.16, 0.26))),   # wearer's view of faceplate + buttons + arch
        ("controller-front-3q.png", Vector((0.24, 0.13, -0.24))),  # outer/front trigger + tracking arch
        ("controller-side.png", Vector((-0.31, 0.03, -0.02))),     # inner profile: grip button + trigger + stick
    ]

    for fname, cam_pos in views:
        cam_obj.location = cam_pos
        forward = (target - cam_pos).normalized()
        world_up = Vector((0.0, 1.0, 0.0))
        right = forward.cross(world_up).normalized()
        up = right.cross(forward).normalized()
        rot_mat = Matrix((
            (right.x, up.x, -forward.x, 0.0),
            (right.y, up.y, -forward.y, 0.0),
            (right.z, up.z, -forward.z, 0.0),
            (0.0, 0.0, 0.0, 1.0),
        ))
        cam_obj.matrix_world = Matrix.Translation(cam_pos) @ rot_mat
        out_png = os.path.join(preview_dir, fname)
        scene.render.filepath = out_png
        bpy.ops.render.render(write_still=True)
        print(f"Rendered {out_png}")

    # Clean up temporary preview camera/lights/world before optional .blend save
    scene.camera = None
    scene.render.filepath = ""
    bpy.data.objects.remove(cam_obj, do_unlink=True)
    for obj in list(bpy.data.objects):
        if obj.type == 'LIGHT':
            bpy.data.objects.remove(obj, do_unlink=True)
    scene.world = None
    bpy.data.worlds.remove(world, do_unlink=True)


def parse_args():
    argv = sys.argv
    if "--" in argv:
        argv = argv[argv.index("--") + 1:]
    else:
        argv = []
    parser = argparse.ArgumentParser(description="Build PICO-4-style Dreama controller in Blender")
    parser.add_argument("--out", default="player/app/src/main/assets/models/controller.room",
                        help="Output MXR3 controller.room path")
    parser.add_argument("--blend", default="tools/hand-model/controller.blend",
                        help="Output .blend path (empty string to skip)")
    parser.add_argument("--preview-dir", default="",
                        help="Directory for 3-angle Eevee renders (empty to skip)")
    return parser.parse_args(argv)


def main():
    args = parse_args()
    bpy.ops.wm.read_factory_settings(use_empty=True)

    _, objs = build_controller_scene()
    export_controller_room(objs, args.out)

    if args.preview_dir:
        render_controller_previews(args.preview_dir)

    if args.blend:
        os.makedirs(os.path.dirname(os.path.abspath(args.blend)), exist_ok=True)
        bpy.context.preferences.filepaths.save_version = 0
        bpy.ops.wm.save_as_mainfile(filepath=os.path.abspath(args.blend), relative_remap=True)
        print(f"Saved {args.blend}")


if __name__ == "__main__":
    main()
