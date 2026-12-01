# SPDX-License-Identifier: GPL-3.0-or-later
"""Stereo SBS synthesis warper built on MIT nunif/iw3 dilate_edge + MLBW.

Unified physical disparity contract (aligned with Dreama XR `DEPTH_MULT_UNIT_SEP = 0.010`):
- `multiplier = 1.0` -> `separation = 0.010` per eye (2.0% binocular = 38.4 px @ 1080p)
- `multiplier = 5.0` -> `separation = 0.050` per eye (10.0% binocular = 192.0 px @ 1080p)
- `iw3 divergence = separation * 200.0`
- `convergence in [-1.0 recess .. +1.0 pop-out]` -> `iw3_conv = 0.5 - 0.5 * convergence`
"""

from __future__ import annotations

import logging
from pathlib import Path
from typing import Any

import torch
import torch.nn.functional as F

from .engines import device_supports_cuda_graph
from .iw3_models import dilate_edge, load_iw3_checkpoint, make_grid, pad_delta_y, postprocess_hole_mask

LOGGER = logging.getLogger("stereo_server.warp")

DEFAULT_SEPARATION_AT_1X = 0.010
MAX_MULTIPLIER = 5.0
MAX_SEPARATION = 0.050
MLBW_D1_MAX_DIV = 4.0
MLBW_D2_MAX_DIV = 7.0
MLBW_MAX_DIV_CLAMP = 10.0

_MLBW_PATTERNS: dict[str, str] = {
    "mlbw_l2s_d1": "iw3_mlbw_l2s_d1*.pth",
    "mlbw_l2_d2": "iw3_mlbw_l2_d2*.pth",
    "mlbw_l2_d3": "iw3_mlbw_l2_d3*.pth",
    "mask_mlbw_l2": "iw3_mask_mlbw_l2*.pth",
}


def separation_to_iw3_divergence(separation: float) -> float:
    sep = max(0.0, min(MAX_SEPARATION, float(separation)))
    return min(MLBW_MAX_DIV_CLAMP, sep * 200.0)


def convergence_to_iw3(convergence: float) -> float:
    conv = max(-1.0, min(1.0, float(convergence)))
    return 0.5 - 0.5 * conv


def select_mlbw_tier(
    separation: float,
    inpaint: bool = False,
    available_tiers: set[str] | frozenset[str] | None = None,
) -> str:
    if inpaint and (available_tiers is None or "inpaint_640" in available_tiers):
        return "inpaint_640"
    div = separation_to_iw3_divergence(separation)
    if div <= MLBW_D1_MAX_DIV:
        preferred = ("mlbw_l2s_d1", "mlbw_l2_d2", "mlbw_l2_d3")
    elif div <= MLBW_D2_MAX_DIV:
        preferred = ("mlbw_l2_d2", "mlbw_l2s_d1", "mlbw_l2_d3")
    else:
        preferred = ("mlbw_l2_d3", "mlbw_l2_d2", "mlbw_l2s_d1")
    if available_tiers is None:
        return preferred[0]
    for tier in preferred:
        if tier in available_tiers:
            return tier
    return preferred[0]


class _Iw3GraphSlot:
    """Cached FP16 CUDA Graph slot + 6-slot pinned host YUV420P ring."""

    def __init__(
        self,
        warper: StereoWarper,
        tier: str,
        h: int,
        w: int,
        hd: int,
        wd: int,
    ) -> None:
        dev = warper.device
        self.tier = tier
        self.rgb_in = torch.empty((3, h, w), device=dev, dtype=torch.float32)
        self.depth_in = torch.empty((1, 1, hd, wd), device=dev, dtype=torch.float32)
        self.div_t = torch.tensor(2.0, device=dev, dtype=torch.float32)
        self.conv_t = torch.tensor(0.5, device=dev, dtype=torch.float32)

        stream = torch.cuda.Stream(device=dev)
        stream.wait_stream(torch.cuda.current_stream(dev))
        with torch.cuda.stream(stream):
            for _ in range(3):
                sbs = warper._synth_core(self.rgb_in, self.depth_in, self.div_t, self.conv_t, tier)
                _ = warper._rgb_to_yuv420p_flat(sbs)
        torch.cuda.current_stream(dev).wait_stream(stream)

        self.graph = torch.cuda.CUDAGraph()
        with torch.cuda.graph(self.graph, pool=warper._graph_pool):
            self.sbs_out = warper._synth_core(self.rgb_in, self.depth_in, self.div_t, self.conv_t, tier)
            self.yuv_out = warper._rgb_to_yuv420p_flat(self.sbs_out)

        self.yuv_host_ring = [torch.empty(self.yuv_out.shape, dtype=torch.uint8, pin_memory=True) for _ in range(6)]
        self._ring_idx = 0

    def next_host_buf(self) -> torch.Tensor:
        buf = self.yuv_host_ring[self._ring_idx]
        self._ring_idx = (self._ring_idx + 1) % len(self.yuv_host_ring)
        return buf

    def run(
        self,
        rgb_chw: torch.Tensor,
        depth_11hw: torch.Tensor,
        divergence: float,
        iw3_convergence: float,
    ) -> tuple[torch.Tensor, torch.Tensor]:
        self.rgb_in.copy_(rgb_chw)
        self.depth_in.copy_(depth_11hw)
        self.div_t.fill_(divergence)
        self.conv_t.fill_(iw3_convergence)
        self.graph.replay()
        return self.sbs_out, self.yuv_out


class StereoWarper:
    """Hardware-portable stereo SBS synthesizer powered by MIT nunif/iw3 MLBW."""

    def __init__(
        self,
        device: torch.device | str,
        weights_dir: Path,
        *,
        use_cuda_graph: bool = True,
        edge_dilation: tuple[int, int] = (2, 1),
        enable_hardsub_guard: bool = True,
    ) -> None:
        self.device = torch.device(device)
        self.weights_dir = weights_dir
        self.use_cuda_graph = device_supports_cuda_graph(self.device, use_cuda_graph)
        self.edge_dilation = edge_dilation
        self.enable_hardsub_guard = enable_hardsub_guard

        self._grid_cache: dict[tuple[int, int], torch.Tensor] = {}
        self._graph_slots: dict[tuple[str, int, int, int, int], _Iw3GraphSlot] = {}
        self._graph_pool = torch.cuda.graph_pool_handle() if self.use_cuda_graph else None

        self.models: dict[str, torch.nn.Module] = {}
        self.inpaint_model: torch.nn.Module | None = None
        self.ready = False
        self._load_iw3_models()

    def _find_weight(self, pattern: str) -> Path | None:
        if not self.weights_dir.is_dir():
            return None
        matches = sorted(self.weights_dir.glob(pattern))
        return matches[0] if matches else None

    def _load_iw3_models(self) -> None:
        for tier, pattern in _MLBW_PATTERNS.items():
            wpath = self._find_weight(pattern)
            if wpath is None:
                continue
            try:
                self.models[tier] = load_iw3_checkpoint(wpath, self.device)
            except Exception as exc:
                LOGGER.warning("Failed loading iw3 weight %s: %s", wpath.name, exc)

        inp_path = self._find_weight("iw3_light_inpaint_v1*.pth")
        if inp_path is not None and "mask_mlbw_l2" in self.models:
            try:
                self.inpaint_model = load_iw3_checkpoint(inp_path, self.device)
            except Exception as exc:
                LOGGER.warning("Failed loading iw3 inpaint weight %s: %s", inp_path.name, exc)

        self.ready = any(k in self.models for k in ("mlbw_l2s_d1", "mlbw_l2_d2", "mlbw_l2_d3"))
        if self.ready:
            LOGGER.info(
                "Loaded MIT iw3 stereo weights on %s: %s (inpaint=%s)",
                self.device,
                sorted(self.models.keys()),
                self.inpaint_model is not None,
            )
        else:
            LOGGER.warning("No iw3 MLBW weights found in %s; stereo warper unavailable", self.weights_dir)

    @property
    def available_tiers(self) -> frozenset[str]:
        tiers = {k for k in self.models if k.startswith("mlbw_")}
        if self.inpaint_model is not None and "mask_mlbw_l2" in self.models:
            tiers.add("inpaint_640")
        return frozenset(tiers)

    def _base_grid(self, h: int, w: int) -> torch.Tensor:
        g = self._grid_cache.get((h, w))
        if g is None:
            g = make_grid(2, w, h, self.device)
            self._grid_cache[(h, w)] = g
        return g

    def _protect_hardsub_depth(self, rgb_chw: torch.Tensor, depth_11hw: torch.Tensor) -> torch.Tensor:
        """Flatten depth across bottom-36% active-picture hard-subtitle ribbons (excluding black bars)."""
        _, h, w = rgb_chw.shape
        _, _, hd, wd = depth_11hw.shape
        y0_rgb = int(h * 0.64)
        y0_d = int(hd * 0.64)
        hd_bot = hd - y0_d
        if hd_bot < 4 or (h - y0_rgb) < 8:
            return depth_11hw

        rgb_bot = rgb_chw[:, y0_rgb:, :].unsqueeze(0)
        half_h = max(hd_bot, (h - y0_rgb) // 2)
        half_w = max(wd, w // 2)
        rgb_lo = F.interpolate(rgb_bot, size=(half_h, half_w), mode="bilinear", align_corners=False)

        r, g, b = rgb_lo[:, 0:1], rgb_lo[:, 1:2], rgb_lo[:, 2:3]
        luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
        chroma = rgb_lo.amax(dim=1, keepdim=True) - rgb_lo.amin(dim=1, keepdim=True)

        active_row = (luma.amax(dim=3, keepdim=True) > 0.03).float()
        active_inner = -F.max_pool2d(-active_row, kernel_size=(7, 1), stride=1, padding=(3, 0)) > 0.5
        active_inner_2d = active_inner.expand_as(luma)
        luma_for_outline = torch.where(active_row.expand_as(luma) > 0.5, luma, torch.ones_like(luma))

        is_bright = (((luma > 0.88) & (chroma < 0.24)) | ((r > 0.86) & (g > 0.80) & (b < 0.55))) & active_inner_2d
        local_min = -F.max_pool2d(-luma_for_outline, kernel_size=5, stride=1, padding=2)
        has_dark_outline = local_min < 0.14

        stroke_seed = (is_bright & has_dark_outline).float()
        dark_seed = ((luma < 0.15) & active_inner_2d).float()
        stroke_density = F.avg_pool2d(stroke_seed, kernel_size=(7, 25), stride=1, padding=(3, 12))
        dark_density = F.avg_pool2d(dark_seed, kernel_size=(7, 25), stride=1, padding=(3, 12))
        valid_strokes = stroke_seed * ((stroke_density > 0.055) & (dark_density > 0.09)).float()

        sub_d = F.interpolate(valid_strokes, size=(hd_bot, wd), mode="area")
        sub_bin = (sub_d > 0.015).float()
        sub_ribbon = F.max_pool2d(sub_bin, kernel_size=(1, 29), stride=1, padding=(0, 14))
        sub_ribbon = F.max_pool2d(sub_ribbon, kernel_size=(11, 1), stride=1, padding=(5, 0))
        sub_mask = (F.avg_pool2d(sub_ribbon, kernel_size=(5, 11), stride=1, padding=(2, 5)) * 1.6).clamp(0.0, 1.0)

        d_bot = depth_11hw[:, :, y0_d:, :]
        sub_plane = (d_bot * sub_ribbon).amax(dim=(2, 3), keepdim=True).expand_as(d_bot)
        d_target = torch.maximum(d_bot, sub_plane)
        d_bot_flat = d_bot * (1.0 - sub_mask) + d_target * sub_mask
        return torch.cat([depth_11hw[:, :, :y0_d, :], d_bot_flat], dim=2)

    def _run_mlbw(
        self,
        model: torch.nn.Module,
        rgb_chw: torch.Tensor,
        depth_11hw: torch.Tensor,
        div_t: torch.Tensor,
        conv_t: torch.Tensor,
    ) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor | None]:
        _, h, w = rgb_chw.shape
        _, _, hd, wd = depth_11hw.shape
        base_size = float(max(hd, wd))

        d_in = depth_11hw.float()
        if self.enable_hardsub_guard:
            d_in = self._protect_hardsub_depth(rgb_chw.float(), d_in)
        d_dil = dilate_edge(d_in, self.edge_dilation)
        d_pair = torch.cat([d_dil, torch.flip(d_dil, dims=(-1,))], dim=0)

        div_pix = div_t * (0.5 * 0.01 * base_size)
        div_val = div_pix / 32.0
        conv_val = (-div_pix * conv_t) / 32.0
        div_feat = div_val.view(1, 1, 1, 1).expand(2, 1, hd, wd)
        conv_feat = conv_val.view(1, 1, 1, 1).expand(2, 1, hd, wd)
        x_in = torch.cat([d_pair, div_feat, conv_feat], dim=1)

        if self.device.type == "cuda":
            with torch.amp.autocast("cuda", dtype=torch.float16):
                out = model(x_in)
        else:
            out = model(x_in)

        if getattr(model, "hole_mask", False):
            delta, layer_weight, hole_mask_logits = out
        else:
            delta, layer_weight = out
            hole_mask_logits = None

        use_fp16 = self.device.type == "cuda"
        work_dtype = torch.float16 if use_fp16 else torch.float32
        pad_mode = "reflection" if self.device.type == "mps" else "border"

        layer_weight_hi = F.interpolate(layer_weight.to(work_dtype), size=(h, w), mode="bilinear", align_corners=True)
        delta_scale = 1.0 / float(wd // 2 - 1)
        delta_xy = pad_delta_y(delta.float())
        grid_lo = self._base_grid(hd, wd)

        rgb_work = rgb_chw.to(work_dtype)
        c_pair = torch.stack([rgb_work, torch.flip(rgb_work, dims=(-1,))], dim=0)
        z = torch.zeros_like(c_pair)
        for i in range(int(getattr(model, "num_layers", 2))):
            d_i = delta_xy[:, i * 2 : i * 2 + 2]
            g_i = F.interpolate(grid_lo + d_i * delta_scale, size=(h, w), mode="bilinear", align_corners=True)
            g_i = g_i.permute(0, 2, 3, 1).to(work_dtype)
            warped = F.grid_sample(c_pair, g_i, mode="bilinear", padding_mode=pad_mode, align_corners=True)
            z = z + warped * layer_weight_hi[:, i : i + 1]

        z = z.clamp(0.0, 1.0)
        return z[0], torch.flip(z[1], dims=(-1,)), hole_mask_logits

    def _synth_core(
        self,
        rgb_chw: torch.Tensor,
        depth_11hw: torch.Tensor,
        div_t: torch.Tensor,
        conv_t: torch.Tensor,
        tier: str,
    ) -> torch.Tensor:
        out_dtype = torch.float16 if self.device.type == "cuda" else torch.float32
        if tier != "inpaint_640" or self.inpaint_model is None or "mask_mlbw_l2" not in self.models:
            resolved = tier if tier in self.models else next(iter(self.models))
            left_eye, right_eye, _ = self._run_mlbw(self.models[resolved], rgb_chw, depth_11hw, div_t, conv_t)
            return torch.cat([left_eye, right_eye], dim=-1).to(out_dtype)

        _, h, w = rgb_chw.shape
        left_eye, right_eye, mask_logits_pair = self._run_mlbw(
            self.models["mask_mlbw_l2"], rgb_chw, depth_11hw, div_t, conv_t
        )
        assert mask_logits_pair is not None

        eyes_oriented = torch.stack([torch.flip(left_eye, dims=(-1,)), right_eye], dim=0)
        logits_oriented = torch.flip(mask_logits_pair.float(), dims=(-1,))
        in_h, in_w = 360, 640
        mask_in = postprocess_hole_mask(logits_oriented, target_size=(in_h, in_w), threshold=0.15, inner_dilation=1, outer_dilation=2)
        eyes_in = F.interpolate(eyes_oriented.float(), size=(in_h, in_w), mode="bilinear", align_corners=False)

        if self.device.type == "cuda":
            with torch.amp.autocast("cuda", dtype=torch.float16):
                inp_x, inp_mask_soft = self.inpaint_model.preprocess(eyes_in, mask_in)
                inpainted_low = self.inpaint_model.forward(inp_x, inp_mask_soft, skip_i2i_offset=True)
        else:
            inp_x, inp_mask_soft = self.inpaint_model.preprocess(eyes_in, mask_in)
            inpainted_low = self.inpaint_model.forward(inp_x, inp_mask_soft, skip_i2i_offset=True)

        inpainted_hi = F.interpolate(inpainted_low.float(), size=(h, w), mode="bilinear", align_corners=False)
        blend_mask = F.interpolate(inp_mask_soft.float(), size=(h, w), mode="bilinear", align_corners=False).clamp(0.0, 1.0)
        composed = (eyes_oriented.float() * (1.0 - blend_mask) + inpainted_hi * blend_mask).clamp(0.0, 1.0)
        return torch.cat([torch.flip(composed[0], dims=(-1,)), composed[1]], dim=-1).to(out_dtype)

    @staticmethod
    def _rgb_to_yuv420p_flat(rgb_chw: torch.Tensor) -> torch.Tensor:
        """Convert `(3, H, W)` RGB `[0, 1]` to contiguous 1D BT.709 YUV420P uint8 tensor."""
        rgb = rgb_chw.half() if rgb_chw.device.type == "cuda" else rgb_chw.float()
        r, g, b = rgb[0], rgb[1], rgb[2]
        y = (16.0 + 219.0 * (0.2126 * r + 0.7152 * g + 0.0722 * b)).clamp(16.0, 235.0).to(torch.uint8)
        rgb_half = F.avg_pool2d(rgb.unsqueeze(0), kernel_size=2, stride=2)[0]
        rh, gh, bh = rgb_half[0], rgb_half[1], rgb_half[2]
        u = (128.0 + 224.0 * (-0.1146 * rh - 0.3854 * gh + 0.5000 * bh)).clamp(16.0, 240.0).to(torch.uint8)
        v = (128.0 + 224.0 * (0.5000 * rh - 0.4542 * gh - 0.0458 * bh)).clamp(16.0, 240.0).to(torch.uint8)
        return torch.cat([y.reshape(-1), u.reshape(-1), v.reshape(-1)], dim=0)

    def _get_slot(self, tier: str, h: int, w: int, hd: int, wd: int) -> _Iw3GraphSlot:
        key = (tier, h, w, hd, wd)
        slot = self._graph_slots.get(key)
        if slot is None:
            slot = _Iw3GraphSlot(self, tier, h, w, hd, wd)
            self._graph_slots[key] = slot
        return slot

    def prewarm(self, eye_h: int, eye_w: int, depth_shapes: list[tuple[int, int]], include_inpaint: bool = False) -> None:
        if not self.ready or not self.use_cuda_graph:
            return
        tiers = [t for t in ("mlbw_l2s_d1", "mlbw_l2_d2", "mlbw_l2_d3") if t in self.models]
        if include_inpaint and "inpaint_640" in self.available_tiers:
            tiers.append("inpaint_640")
        dummy_rgb = torch.zeros((3, eye_h, eye_w), device=self.device, dtype=torch.float32)
        for hd, wd in depth_shapes:
            dummy_d = torch.zeros((1, 1, hd, wd), device=self.device, dtype=torch.float32)
            for tier in tiers:
                slot = self._get_slot(tier, eye_h, eye_w, hd, wd)
                slot.run(dummy_rgb, dummy_d, divergence=2.0, iw3_convergence=0.5)
                LOGGER.info("Pre-warmed iw3 CUDA Graph slot: tier=%s depth=%dx%d -> %dx%d YUV420P", tier, wd, hd, eye_w * 2, eye_h)
        torch.cuda.synchronize(self.device)

    def health_info(self) -> dict[str, Any]:
        return {
            "backend": "iw3_mlbw",
            "ready": self.ready,
            "license": "MIT (nunif/iw3 by nagadomi)",
            "edge_dilation": list(self.edge_dilation),
            "hardsub_guard": self.enable_hardsub_guard,
            "available_tiers": sorted(self.available_tiers),
            "cuda_graph": self.use_cuda_graph,
            "warmed_graph_slots": sorted(
                f"{tier}:{w}x{h}@d{wd}x{hd}" for (tier, h, w, hd, wd) in self._graph_slots
            ),
        }

    @torch.inference_mode()
    def warp_sbs_and_yuv_view(
        self,
        rgb_chw: torch.Tensor,
        depth_11hw: torch.Tensor,
        separation: float = DEFAULT_SEPARATION_AT_1X,
        convergence: float = 0.0,
        inpaint: bool = False,
    ) -> tuple[torch.Tensor, memoryview]:
        _, h, w = rgb_chw.shape
        _, _, hd, wd = depth_11hw.shape
        div = separation_to_iw3_divergence(separation)
        if div < 1e-4:
            sbs = torch.cat([rgb_chw, rgb_chw], dim=-1)
            yuv_cpu = self._rgb_to_yuv420p_flat(sbs).cpu().numpy()
            return sbs, memoryview(yuv_cpu)

        if not self.ready:
            raise RuntimeError("StereoWarper has no iw3 MLBW weights loaded")

        tier = select_mlbw_tier(separation, inpaint=inpaint, available_tiers=self.available_tiers)
        iw3_conv = convergence_to_iw3(convergence)

        if self.use_cuda_graph:
            slot = self._get_slot(tier, h, w, hd, wd)
            sbs, yuv_gpu = slot.run(rgb_chw, depth_11hw, div, iw3_conv)
            host_buf = slot.next_host_buf()
            host_buf.copy_(yuv_gpu, non_blocking=False)
            return sbs, memoryview(host_buf.numpy())

        div_t = torch.tensor(div, device=self.device, dtype=torch.float32)
        conv_t = torch.tensor(iw3_conv, device=self.device, dtype=torch.float32)
        sbs = self._synth_core(rgb_chw, depth_11hw, div_t, conv_t, tier)
        yuv_cpu = self._rgb_to_yuv420p_flat(sbs).cpu().numpy()
        return sbs, memoryview(yuv_cpu)

    @torch.inference_mode()
    def rgb_to_yuv420p_view(self, sbs_chw: torch.Tensor) -> memoryview:
        """Convert a Full-SBS `(3, H, 2W)` RGB tensor in `[0, 1]` to a flat YUV420P memoryview."""
        yuv_flat = self._rgb_to_yuv420p_flat(sbs_chw.float())
        if yuv_flat.device.type == "cuda":
            buf = torch.empty(yuv_flat.numel(), dtype=torch.uint8, pin_memory=True)
            buf.copy_(yuv_flat, non_blocking=False)
            return memoryview(buf.numpy())
        return memoryview(yuv_flat.cpu().numpy())
