# SPDX-License-Identifier: GPL-3.0-or-later
"""Headless CUDA FP16 real-time Video Super-Resolution (VSR) and Frame Interpolation (VFI).

Runtime execution manager paired with architectures in `enhancer_models.py`:
- Pure GPU tensor path (`(3, H, W)` or `(B, 3, H, W)` in `[0, 1]`): zero host numpy round-trips.
- Optional zero-copy TensorRT FP16 backend (supports TRT 10 `BuilderFlag.FP16` and TRT 11
  `STRONGLY_TYPED` FP16) with per-GPU cached `.plan` engines; falls back seamlessly to PyTorch
  FP16 `channels_last` + CUDA Graph when TensorRT is absent.
- Thread-safe lazy loading, graph-slot management, and atomic `.plan` persistence.
- Golden stereo cascade order: 1x mono VSR *before* DIBR warping, paired with HR RGB-guided
  edge-aware depth upsampling; smart 4K skip (`src_h > 1440`) and high-FPS VFI skip (`>= 45 fps`).
- Scene-Cut Guard: GPU 64x36 mean-pooled L1 difference (`> 0.18`) physically bypasses optical flow.
"""

from __future__ import annotations

import hashlib
import logging
import os
import tempfile
import threading
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import torch
import torch.nn as nn
import torch.nn.functional as F

from .engines import device_supports_cuda_graph
from .enhancer_models import (
    Conv3XC,
    RifeIFNet,
    SPAB,
    SPAN,
    SRVGGNetCompact,
    load_rife_model,
    load_vsr_model,
)

try:
    import tensorrt as _trt  # type: ignore[import-not-found]
except Exception:
    _trt = None

LOGGER = logging.getLogger("stereo_server.enhancer")

__all__ = [
    "Conv3XC",
    "DEFAULT_SCENE_CUT_THRESHOLD",
    "DEFAULT_VFI_MAX_SRC_FPS",
    "DEFAULT_VSR_MAX_OUT_H",
    "DEFAULT_VSR_SKIP_ABOVE_H",
    "RifeIFNet",
    "SPAB",
    "SPAN",
    "SRVGGNetCompact",
    "VFI_MODES",
    "VSR_MODES",
    "VideoEnhancer",
    "VsrExecutionPlan",
    "VsrModelEntry",
    "compute_scene_cut_diff",
    "detect_scene_cut",
    "guided_depth_upsample",
    "load_rife_model",
    "load_vsr_model",
    "normalize_vfi_mode",
    "normalize_vsr_mode",
    "resolve_vsr_plan",
    "should_enable_vfi",
    "tensorrt_available",
]

VSR_MODES = ("off", "auto", "fast", "live_action", "anime", "cg")
VFI_MODES = ("off", "rife_2x")

DEFAULT_VSR_MAX_OUT_H = 2160
DEFAULT_VSR_SKIP_ABOVE_H = 1440
DEFAULT_VFI_MAX_SRC_FPS = 45.0
DEFAULT_SCENE_CUT_THRESHOLD = 0.18

_VSR_MODE_ALIASES: dict[str, str] = {
    "": "off",
    "none": "off",
    "false": "off",
    "0": "off",
    "off": "off",
    "auto": "auto",
    "fast": "fast",
    "ultracompact": "fast",
    "live": "live_action",
    "live_action": "live_action",
    "film": "live_action",
    "span": "live_action",
    "anime": "anime",
    "2d": "anime",
    "cg": "cg",
    "3d": "cg",
    "donghua": "cg",
    "compact": "cg",
}

_VFI_MODE_ALIASES: dict[str, str] = {
    "": "off",
    "none": "off",
    "false": "off",
    "0": "off",
    "off": "off",
    "on": "rife_2x",
    "true": "rife_2x",
    "1": "rife_2x",
    "2x": "rife_2x",
    "rife": "rife_2x",
    "rife_2x": "rife_2x",
}

_VSR_WEIGHT_PATTERNS: dict[str, tuple[str, ...]] = {
    "live_action": (
        "*LiveAction*SPAN*.pth",
        "*LiveAction*SPAN*.safetensors",
        "*live_action*span*.pth",
        "*live*span*.pth",
    ),
    "anime": (
        "*AnimeJaNai*SPAN*.pth",
        "*AnimeJaNai*SPAN*.safetensors",
        "*AniSD*SPAN*.pth",
        "*AniSD*SPAN*.safetensors",
        "*ModernSpanimation*.pth",
        "*AnimeJaNai*V3*Compact*.pth",
    ),
    "cg": (
        "*Ani4K*Compact*.pth",
        "*Ani4K*Compact*.safetensors",
        "*Ani4VK*Compact*.pth",
        "*AnimeJaNai*Compact*.pth",
    ),
    "fast": (
        "*AnimeJaNai*UltraCompact*.pth",
        "*AnimeJaNai*UltraCompact*.safetensors",
        "*Ani4K*UltraCompact*.pth",
        "*Ani4K*UltraCompact*.safetensors",
        "*SuperUltraCompact*.pth",
    ),
}

_RIFE_WEIGHT_PATTERNS: tuple[str, ...] = (
    "*rife*4.22*lite*.pkl",
    "*rife*4.22*lite*.pth",
    "*rife*4.25*lite*.pkl",
    "*rife*4.25*lite*.pth",
    "*rife*4.25*.pkl",
    "*rife*4.25*.pth",
    "*rife*4.22*.pkl",
    "*rife*4.22*.pth",
    "flownet.pkl",
)


def normalize_vsr_mode(raw: str | None) -> str:
    key = (raw or "").strip().lower().replace("-", "_")
    return _VSR_MODE_ALIASES.get(key, "off")


def normalize_vfi_mode(raw: str | None) -> str:
    key = (raw or "").strip().lower().replace("-", "_")
    return _VFI_MODE_ALIASES.get(key, "off")


def should_enable_vfi(src_fps: float, vfi_mode: str) -> bool:
    """Enable 2x interpolation only for low-frame-rate video (<45 fps)."""
    mode = normalize_vfi_mode(vfi_mode)
    if mode == "off":
        return False
    return 0.0 < float(src_fps) < DEFAULT_VFI_MAX_SRC_FPS


@dataclass(frozen=True)
class VsrExecutionPlan:
    active: bool
    profile: str
    scale: int
    target_w: int
    target_h: int
    skip_reason: str | None = None


def resolve_vsr_plan(
    src_w: int,
    src_h: int,
    mode: str,
    *,
    available_profiles: set[str] | frozenset[str],
    max_out_h: int = DEFAULT_VSR_MAX_OUT_H,
    src_fps: float = 24.0,
    content_hint: str | None = None,
) -> VsrExecutionPlan:
    """Resolve effective VSR profile & capped output dimensions without blowing up 4K sources."""
    norm = normalize_vsr_mode(mode)
    w = max(2, int(src_w))
    h = max(2, int(src_h))
    if norm == "off":
        return VsrExecutionPlan(False, "off", 1, w, h, "disabled")
    if h > DEFAULT_VSR_SKIP_ABOVE_H:
        return VsrExecutionPlan(False, "off", 1, w, h, "source_already_4k")
    if not available_profiles:
        return VsrExecutionPlan(False, "off", 1, w, h, "no_weights")

    chosen = norm
    if chosen == "auto":
        hint = (content_hint or "").strip().lower()
        if hint in {"anime", "2d", "bangumi"}:
            candidates = ("anime", "fast", "cg", "live_action")
        elif hint in {"cg", "3d", "donghua"}:
            candidates = ("cg", "fast", "anime", "live_action")
        elif float(src_fps) > 32.0:
            candidates = ("fast", "cg", "live_action", "anime")
        else:
            candidates = ("live_action", "anime", "cg", "fast")
        chosen = next((c for c in candidates if c in available_profiles), "")
    elif chosen not in available_profiles:
        fallback_order = {
            "live_action": ("live_action", "fast", "cg", "anime"),
            "anime": ("anime", "cg", "fast", "live_action"),
            "cg": ("cg", "fast", "anime", "live_action"),
            "fast": ("fast", "cg", "live_action", "anime"),
        }
        chosen = next((c for c in fallback_order.get(chosen, ()) if c in available_profiles), "")

    if not chosen:
        return VsrExecutionPlan(False, "off", 1, w, h, "profile_unavailable")

    raw_out_w = w * 2
    raw_out_h = h * 2
    if max_out_h > 0 and raw_out_h > max_out_h:
        ratio = float(max_out_h) / float(raw_out_h)
        out_h = max(2, int(round(raw_out_h * ratio)))
        out_w = max(2, int(round(raw_out_w * ratio)))
        out_w -= out_w % 2
        out_h -= out_h % 2
    else:
        out_w, out_h = raw_out_w, raw_out_h

    return VsrExecutionPlan(True, chosen, 2, out_w, out_h, None)


# ---------------------------------------------------------------------------
# GPU Scene-Cut Guard & HR RGB-Guided Depth Edge Alignment
# ---------------------------------------------------------------------------


def compute_scene_cut_diff(prev_rgb: torch.Tensor, curr_rgb: torch.Tensor) -> float:
    """Compute GPU 64x36 mean-pooled L1 difference in `[0, 1]` between adjacent frames."""
    p = prev_rgb.unsqueeze(0) if prev_rgb.ndim == 3 else prev_rgb
    c = curr_rgb.unsqueeze(0) if curr_rgb.ndim == 3 else curr_rgb
    t0 = F.interpolate(p.float(), size=(36, 64), mode="area")
    t1 = F.interpolate(c.float(), size=(36, 64), mode="area")
    return float((t1 - t0).abs().mean().item())


def detect_scene_cut(
    prev_rgb: torch.Tensor,
    curr_rgb: torch.Tensor,
    threshold: float = DEFAULT_SCENE_CUT_THRESHOLD,
) -> tuple[bool, float]:
    """Return `(is_scene_cut, diff_score)` using GPU 64x36 mean-pooled L1 difference."""
    diff = compute_scene_cut_diff(prev_rgb, curr_rgb)
    return diff > float(threshold), diff


@torch.inference_mode()
def guided_depth_upsample(
    depth_11hw: torch.Tensor,
    hr_rgb_chw: torch.Tensor,
    *,
    out_size: tuple[int, int] | None = None,
    sigma_color: float = 0.08,
) -> torch.Tensor:
    """Fast GPU HR RGB-guided 3x3 edge-aware bilateral refinement for depth alignment."""
    _, _, hd, wd = depth_11hw.shape
    target_h, target_w = out_size if out_size is not None else (hd, wd)
    d = depth_11hw.float()
    if (hd, wd) != (target_h, target_w):
        d = F.interpolate(d, size=(target_h, target_w), mode="bilinear", align_corners=False)

    rgb_g = F.interpolate(hr_rgb_chw.unsqueeze(0).float(), size=(target_h, target_w), mode="area")
    luma = 0.2126 * rgb_g[:, 0:1] + 0.7152 * rgb_g[:, 1:2] + 0.0722 * rgb_g[:, 2:3]

    d_pad = F.pad(d, (1, 1, 1, 1), mode="replicate")
    l_pad = F.pad(luma, (1, 1, 1, 1), mode="replicate")
    inv_2sig2 = 1.0 / max(2.0 * sigma_color * sigma_color, 1e-6)

    num = torch.zeros_like(d)
    den = torch.zeros_like(d)
    for dy in range(3):
        for dx in range(3):
            w_s = 1.0 if (dx == 1 and dy == 1) else (0.75 if (dx == 1 or dy == 1) else 0.5)
            d_n = d_pad[:, :, dy : dy + target_h, dx : dx + target_w]
            l_n = l_pad[:, :, dy : dy + target_h, dx : dx + target_w]
            diff = l_n - luma
            w_r = torch.exp(-(diff * diff) * inv_2sig2)
            w = w_s * w_r
            num = num + w * d_n
            den = den + w

    return (num / den.clamp_min(1e-6)).clamp(0.0, 1.0)


# ---------------------------------------------------------------------------
# TensorRT FP16 (Zero-Copy CUDA Stream) & CUDA Graph Slots
# ---------------------------------------------------------------------------


class _ClampedVsrExport(nn.Module):
    """Thin ONNX export wrapper that folds `[0, 1]` clamp into the TensorRT engine."""

    def __init__(self, model: nn.Module) -> None:
        super().__init__()
        self.model = model

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return torch.clamp(self.model(x), 0.0, 1.0)


def tensorrt_available() -> bool:
    return _trt is not None


class _VsrTrtSlot:
    """Zero-copy TensorRT FP16 execution slot backed by cached `.plan` engines."""

    def __init__(
        self,
        model_factory: Any,
        device: torch.device,
        h: int,
        w: int,
        scale: int,
        cache_dir: Path,
        cache_tag: str,
    ) -> None:
        if _trt is None:
            raise RuntimeError("TensorRT is not installed")
        self.device = device
        self.h = h
        self.w = w
        self.scale = scale

        cache_dir.mkdir(parents=True, exist_ok=True)
        gpu_name = torch.cuda.get_device_name(device).replace(" ", "_")
        sig = hashlib.sha256(f"{cache_tag}|{h}x{w}|trt{_trt.__version__}|v2|{gpu_name}".encode("utf-8")).hexdigest()[:16]
        safe_tag = "".join(ch if ch.isalnum() or ch in "._-" else "_" for ch in cache_tag)[:48]
        self.plan_path = cache_dir / f"{safe_tag}_{w}x{h}_{sig}.plan"

        logger = _trt.Logger(_trt.Logger.ERROR)
        runtime = _trt.Runtime(logger)

        if self.plan_path.is_file():
            engine_bytes = self.plan_path.read_bytes()
            engine = runtime.deserialize_cuda_engine(engine_bytes)
        else:
            engine = None

        if engine is None:
            model = model_factory()
            engine_bytes = self._build_fp16_plan(model, device, h, w, logger)
            del model
            tmp_plan = self.plan_path.with_name(f"{self.plan_path.name}.{os.getpid()}.{uuid.uuid4().hex[:8]}.tmp")
            try:
                tmp_plan.write_bytes(engine_bytes)
                tmp_plan.replace(self.plan_path)
            finally:
                if tmp_plan.exists():
                    tmp_plan.unlink(missing_ok=True)
            engine = runtime.deserialize_cuda_engine(engine_bytes)

        if engine is None:
            raise RuntimeError(f"Failed to deserialize TensorRT engine {self.plan_path.name}")

        self._runtime = runtime
        self._engine = engine
        self._context = engine.create_execution_context()
        self._in_name = engine.get_tensor_name(0)
        self._out_name = engine.get_tensor_name(1)
        if any(int(d) < 0 for d in engine.get_tensor_shape(self._in_name)):
            self._context.set_input_shape(self._in_name, (1, 3, h, w))
        self._in_dtype = torch.float16 if engine.get_tensor_dtype(self._in_name) == _trt.float16 else torch.float32
        self._out_dtype = torch.float16 if engine.get_tensor_dtype(self._out_name) == _trt.float16 else torch.float32
        self.static_in = torch.empty((1, 3, h, w), device=device, dtype=self._in_dtype).contiguous()
        self.static_out = torch.empty((1, 3, h * scale, w * scale), device=device, dtype=self._out_dtype).contiguous()
        self._context.set_tensor_address(self._in_name, int(self.static_in.data_ptr()))
        self._context.set_tensor_address(self._out_name, int(self.static_out.data_ptr()))

    @staticmethod
    def _build_fp16_plan(model: nn.Module, device: torch.device, h: int, w: int, logger: Any) -> bytes:
        assert _trt is not None
        # For SRVGGNetCompact (PReLU), dynamic spatial dims prevent TRT 11 from broadcasting
        # 1D PReLU slopes into multi-GB static HxW constant tensors (1.08 MB plan, 85+ FPS).
        # For SPAN, static spatial shape enables tighter Myelin tiling at 1080p->4K.
        use_dynamic_spatial = isinstance(model, SRVGGNetCompact)
        export_model = _ClampedVsrExport(model).to(device=device, dtype=torch.float16).eval()
        dummy = torch.zeros((1, 3, h, w), device=device, dtype=torch.float16)

        with tempfile.TemporaryDirectory(prefix="vsr_onnx_") as td:
            onnx_path = Path(td) / "model.onnx"
            export_kwargs: dict[str, Any] = {
                "input_names": ["input"],
                "output_names": ["output"],
                "opset_version": 17,
                "do_constant_folding": True,
            }
            if use_dynamic_spatial:
                export_kwargs["dynamic_axes"] = {"input": {2: "h", 3: "w"}, "output": {2: "oh", 3: "ow"}}
            try:
                torch.onnx.export(export_model, dummy, str(onnx_path), dynamo=False, **export_kwargs)
            except TypeError:
                torch.onnx.export(export_model, dummy, str(onnx_path), **export_kwargs)

            builder = _trt.Builder(logger)
            fp16_flag = getattr(_trt.BuilderFlag, "FP16", None)
            strongly_typed_flag = getattr(_trt.NetworkDefinitionCreationFlag, "STRONGLY_TYPED", None)
            explicit_flag = getattr(_trt.NetworkDefinitionCreationFlag, "EXPLICIT_BATCH", None)
            if fp16_flag is None and strongly_typed_flag is not None:
                net_flags = 1 << int(strongly_typed_flag)
            elif explicit_flag is not None:
                net_flags = 1 << int(explicit_flag)
            else:
                net_flags = 0
            network = builder.create_network(net_flags)
            parser = _trt.OnnxParser(network, logger)
            if not parser.parse_from_file(str(onnx_path)):
                errs = "; ".join(str(parser.get_error(i)) for i in range(parser.num_errors))
                raise RuntimeError(f"TensorRT ONNX parse failed: {errs}")

            config = builder.create_builder_config()
            if fp16_flag is not None:
                config.set_flag(fp16_flag)
            if hasattr(config, "builder_optimization_level") and use_dynamic_spatial:
                config.builder_optimization_level = 4
            config.set_memory_pool_limit(_trt.MemoryPoolType.WORKSPACE, 2 << 30)
            if use_dynamic_spatial:
                prof = builder.create_optimization_profile()
                prof.set_shape("input", (1, 3, max(16, h // 2), max(16, w // 2)), (1, 3, h, w), (1, 3, h, w))
                config.add_optimization_profile(prof)
            serialized = builder.build_serialized_network(network, config)
            del export_model, dummy
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
            if serialized is None:
                raise RuntimeError("TensorRT build_serialized_network returned None")
            return bytes(serialized)

    def run(self, x_nchw: torch.Tensor) -> torch.Tensor:
        self.static_in.copy_(x_nchw)
        stream_ptr = int(torch.cuda.current_stream(self.device).cuda_stream)
        if not self._context.execute_async_v3(stream_ptr):
            raise RuntimeError("TensorRT execute_async_v3 failed")
        return self.static_out


class _VsrGraphSlot:
    """Cached FP16 CUDA Graph slot for a fixed `(profile, H, W)` VSR input."""

    def __init__(self, model: nn.Module, device: torch.device, h: int, w: int, pool: Any = None) -> None:
        self.static_in = torch.empty((1, 3, h, w), device=device, dtype=torch.float16).to(
            memory_format=torch.channels_last
        )
        stream = torch.cuda.Stream(device=device)
        stream.wait_stream(torch.cuda.current_stream(device))
        with torch.cuda.stream(stream), torch.inference_mode():
            for _ in range(3):
                _ = model(self.static_in)
        torch.cuda.current_stream(device).wait_stream(stream)

        self.graph = torch.cuda.CUDAGraph()
        with torch.cuda.graph(self.graph, pool=pool), torch.inference_mode():
            self.static_out = model(self.static_in).clamp(0.0, 1.0)

    def run(self, x_nchw: torch.Tensor) -> torch.Tensor:
        self.static_in.copy_(x_nchw)
        self.graph.replay()
        return self.static_out


class _RifeGraphSlot:
    """Cached FP16 CUDA Graph slot for a fixed `(B, H, W, flow_scale)` RIFE interpolation."""

    def __init__(
        self,
        model: RifeIFNet,
        device: torch.device,
        b: int,
        h: int,
        w: int,
        flow_scale: float,
        pool: Any = None,
    ) -> None:
        self.pad_mult = max(32, int(round(64.0 / flow_scale)))
        self.orig_h = h
        self.orig_w = w
        self.pad_h = ((h + self.pad_mult - 1) // self.pad_mult) * self.pad_mult
        self.pad_w = ((w + self.pad_mult - 1) // self.pad_mult) * self.pad_mult
        self.flow_scale = flow_scale

        self.in0 = torch.zeros((b, 3, self.pad_h, self.pad_w), device=device, dtype=torch.float16).to(
            memory_format=torch.channels_last
        )
        self.in1 = torch.zeros((b, 3, self.pad_h, self.pad_w), device=device, dtype=torch.float16).to(
            memory_format=torch.channels_last
        )

        stream = torch.cuda.Stream(device=device)
        stream.wait_stream(torch.cuda.current_stream(device))
        with torch.cuda.stream(stream), torch.inference_mode():
            for _ in range(3):
                _ = model(self.in0, self.in1, timestep=0.5, flow_scale=flow_scale)
        torch.cuda.current_stream(device).wait_stream(stream)

        self.graph = torch.cuda.CUDAGraph()
        with torch.cuda.graph(self.graph, pool=pool), torch.inference_mode():
            self.static_out = model(self.in0, self.in1, timestep=0.5, flow_scale=flow_scale)[:, :, :h, :w]

    def run(self, img0: torch.Tensor, img1: torch.Tensor) -> torch.Tensor:
        self.in0[:, :, : self.orig_h, : self.orig_w].copy_(img0)
        self.in1[:, :, : self.orig_h, : self.orig_w].copy_(img1)
        if self.pad_h > self.orig_h:
            self.in0[:, :, self.orig_h :, : self.orig_w].copy_(self.in0[:, :, self.orig_h - 1 : self.orig_h, : self.orig_w])
            self.in1[:, :, self.orig_h :, : self.orig_w].copy_(self.in1[:, :, self.orig_h - 1 : self.orig_h, : self.orig_w])
        if self.pad_w > self.orig_w:
            self.in0[:, :, :, self.orig_w :].copy_(self.in0[:, :, :, self.orig_w - 1 : self.orig_w])
            self.in1[:, :, :, self.orig_w :].copy_(self.in1[:, :, :, self.orig_w - 1 : self.orig_w])
        self.graph.replay()
        return self.static_out


# ---------------------------------------------------------------------------
# Unified Thread-Safe VideoEnhancer Manager
# ---------------------------------------------------------------------------


@dataclass
class VsrModelEntry:
    profile: str
    path: Path
    arch: str
    scale: int
    model: nn.Module | None = None


class VideoEnhancer:
    """Manages GPU-resident FP16 VSR (SPAN / Compact / UltraCompact) and RIFE VFI models."""

    def __init__(
        self,
        device: torch.device | str,
        weights_dir: Path,
        *,
        use_cuda_graph: bool = True,
        use_tensorrt: bool = True,
        trt_cache_dir: Path | None = None,
        max_out_h: int = DEFAULT_VSR_MAX_OUT_H,
        scene_cut_threshold: float = DEFAULT_SCENE_CUT_THRESHOLD,
        eager_load: bool = False,
    ) -> None:
        self.device = torch.device(device)
        self.weights_dir = Path(weights_dir)
        self.use_cuda_graph = device_supports_cuda_graph(self.device, use_cuda_graph)
        self.use_tensorrt = bool(use_tensorrt and self.device.type == "cuda" and tensorrt_available())
        self.trt_cache_dir = Path(trt_cache_dir) if trt_cache_dir is not None else (self.weights_dir / "vsr" / "trt_cache")
        self.max_out_h = max(0, int(max_out_h))
        self.scene_cut_threshold = float(scene_cut_threshold)

        self._lock = threading.RLock()
        self._graph_pool = torch.cuda.graph_pool_handle() if self.use_cuda_graph else None
        self._vsr_entries: dict[str, VsrModelEntry] = {}
        self._vsr_graphs: dict[tuple[str, int, int], _VsrGraphSlot | _VsrTrtSlot] = {}
        self._trt_failed_keys: set[tuple[str, int, int]] = set()
        self._rife_path: Path | None = None
        self._rife_model: RifeIFNet | None = None
        self._rife_arch: str = ""
        self._rife_graphs: dict[tuple[int, int, int, float], _RifeGraphSlot] = {}

        self._discover_weights()
        if eager_load:
            self.load_all()

    def _search_dirs(self) -> list[Path]:
        dirs: list[Path] = []
        sub = self.weights_dir / "vsr"
        if sub.is_dir():
            dirs.append(sub)
        if self.weights_dir.is_dir():
            dirs.append(self.weights_dir)
        return dirs

    def _find_first(self, patterns: tuple[str, ...]) -> Path | None:
        for base in self._search_dirs():
            for pat in patterns:
                matches = sorted(base.glob(pat))
                for m in matches:
                    if m.is_file():
                        return m
        return None

    def _discover_weights(self) -> None:
        with self._lock:
            for profile, patterns in _VSR_WEIGHT_PATTERNS.items():
                p = self._find_first(patterns)
                if p is not None:
                    self._vsr_entries[profile] = VsrModelEntry(profile=profile, path=p, arch="unloaded", scale=2)
            self._rife_path = self._find_first(_RIFE_WEIGHT_PATTERNS)
            if self._vsr_entries or self._rife_path is not None:
                LOGGER.info(
                    "Discovered enhancer weights: vsr=%s rife=%s",
                    {k: v.path.name for k, v in self._vsr_entries.items()},
                    self._rife_path.name if self._rife_path else None,
                )

    @property
    def available_vsr_profiles(self) -> frozenset[str]:
        with self._lock:
            return frozenset(self._vsr_entries.keys())

    @property
    def vsr_ready(self) -> bool:
        with self._lock:
            return bool(self._vsr_entries)

    @property
    def vfi_ready(self) -> bool:
        with self._lock:
            return self._rife_path is not None or self._rife_model is not None

    def register_vsr_model(self, profile: str, model: nn.Module, *, arch: str = "custom", scale: int = 2) -> None:
        """Inject a pre-built VSR module (used for unit tests or custom bindings)."""
        dtype = torch.float16 if self.device.type == "cuda" else torch.float32
        m = model.to(device=self.device, dtype=dtype).eval()
        with self._lock:
            self._vsr_entries[profile] = VsrModelEntry(
                profile=profile,
                path=Path(f"<injected:{profile}>"),
                arch=arch,
                scale=scale,
                model=m,
            )

    def register_rife_model(self, model: RifeIFNet, *, arch: str = "RIFE-injected") -> None:
        """Inject a pre-built RIFE module (used for unit tests or custom bindings)."""
        dtype = torch.float16 if self.device.type == "cuda" else torch.float32
        with self._lock:
            self._rife_model = model.to(device=self.device, dtype=dtype).eval()
            self._rife_arch = arch

    def _ensure_vsr_loaded(self, profile: str) -> VsrModelEntry:
        entry = self._vsr_entries[profile]
        if entry.model is None:
            model, arch, scale = load_vsr_model(entry.path, self.device)
            entry.model = model
            entry.arch = arch
            entry.scale = scale
            LOGGER.info("Loaded VSR profile %r: %s (%s) on %s", profile, arch, entry.path.name, self.device)
        return entry

    def _ensure_rife_loaded(self) -> RifeIFNet:
        if self._rife_model is None:
            if self._rife_path is None:
                raise RuntimeError("No Practical-RIFE flownet checkpoint discovered")
            model, arch = load_rife_model(self._rife_path, self.device)
            self._rife_model = model
            self._rife_arch = arch
            LOGGER.info("Loaded VFI model: %s (%s) on %s", arch, self._rife_path.name, self.device)
        return self._rife_model

    def load_all(self) -> None:
        with self._lock:
            for profile in list(self._vsr_entries.keys()):
                try:
                    self._ensure_vsr_loaded(profile)
                except Exception as exc:
                    LOGGER.warning("Failed loading VSR profile %s: %s", profile, exc)
                    self._vsr_entries.pop(profile, None)
            if self._rife_path is not None and self._rife_model is None:
                try:
                    self._ensure_rife_loaded()
                except Exception as exc:
                    LOGGER.warning("Failed loading RIFE checkpoint %s: %s", self._rife_path.name, exc)
                    self._rife_path = None

    @torch.inference_mode()
    def warmup_realtime_slots(self, *, eye_w: int = 1920, eye_h: int = 1080) -> None:
        """Pre-load weights and warm 1280x720 TensorRT/CUDA-Graph VSR + 1080p RIFE slots on startup."""
        if self.device.type != "cuda":
            return
        self.load_all()
        dummy_lr = torch.zeros((3, 720, 1280), device=self.device, dtype=torch.float32)
        for prof in list(self._vsr_entries.keys()):
            try:
                self.upscale_gpu(dummy_lr, mode=prof, max_out_h=eye_h, src_fps=24.0)
            except Exception as exc:
                LOGGER.warning("Warmup VSR slot %s skipped: %s", prof, exc)
        if self.vfi_ready:
            try:
                d0 = torch.zeros((3, eye_h, eye_w), device=self.device, dtype=torch.float32)
                d1 = torch.full((3, eye_h, eye_w), 0.05, device=self.device, dtype=torch.float32)
                self.interpolate_gpu(d0, d1, timestep=0.5)
            except Exception as exc:
                LOGGER.warning("Warmup RIFE slot skipped: %s", exc)

    @torch.inference_mode()
    def upscale_gpu(
        self,
        rgb_chw: torch.Tensor,
        *,
        mode: str = "auto",
        max_out_h: int | None = None,
        src_fps: float = 24.0,
        content_hint: str | None = None,
    ) -> tuple[torch.Tensor, VsrExecutionPlan]:
        """Run pure-GPU FP16 VSR on a `(3, H, W)` RGB tensor in `[0, 1]`."""
        with self._lock:
            _, h, w = rgb_chw.shape
            cap_h = self.max_out_h if max_out_h is None else int(max_out_h)
            plan = resolve_vsr_plan(
                w,
                h,
                mode,
                available_profiles=frozenset(self._vsr_entries.keys()),
                max_out_h=cap_h,
                src_fps=src_fps,
                content_hint=content_hint,
            )
            if not plan.active:
                return rgb_chw, plan

            entry = self._ensure_vsr_loaded(plan.profile)
            assert entry.model is not None

            # Real-time 1080p Roofline guard: when input > 720p (e.g. 1920x1080) and output cap <= 1080p,
            # running 2x VSR at full 1080p->4K exceeds desktop GPU L2 cache bandwidth (~38-50ms < 30fps)
            # only to downscale 4K back to 1080p. Pre-descaling 1080p -> 720p strips H.264 macroblocks,
            # runs 720p->1440p at 56-109 FPS, and 1.33x supersamples cleanly into 1080p.
            work_rgb = rgb_chw
            work_h, work_w = h, w
            if h > 720 and plan.target_h <= 1080 and entry.scale >= 2:
                work_h = 720
                work_w = max(2, int(round(w * (720.0 / float(h)))))
                work_w -= work_w % 2
                work_rgb = F.interpolate(
                    rgb_chw.unsqueeze(0).float(), size=(work_h, work_w), mode="area"
                ).squeeze(0).to(dtype=rgb_chw.dtype)

            if self.device.type == "cuda":
                key = (plan.profile, work_h, work_w)
                slot = self._vsr_graphs.get(key)
                if slot is None and self.use_tensorrt and key not in self._trt_failed_keys and entry.path.is_file():
                    try:
                        cache_tag = f"{entry.path.stem}_{entry.path.stat().st_size}"
                        slot = _VsrTrtSlot(
                            lambda p=entry.path: load_vsr_model(p, torch.device("cpu"))[0],
                            self.device,
                            work_h,
                            work_w,
                            entry.scale,
                            self.trt_cache_dir,
                            cache_tag,
                        )
                        self._vsr_graphs[key] = slot
                        LOGGER.info(
                            "Activated TensorRT FP16 VSR engine: profile=%s %dx%d -> %dx%d (%s)",
                            plan.profile,
                            work_w,
                            work_h,
                            work_w * entry.scale,
                            work_h * entry.scale,
                            slot.plan_path.name,
                        )
                    except Exception as exc:
                        LOGGER.warning(
                            "TensorRT VSR build failed for %s %dx%d (%s); falling back to PyTorch FP16",
                            plan.profile,
                            work_w,
                            work_h,
                            exc,
                        )
                        self._trt_failed_keys.add(key)
                        slot = None

                if isinstance(slot, _VsrTrtSlot):
                    out = slot.run(work_rgb.unsqueeze(0))
                else:
                    x = work_rgb.unsqueeze(0).to(device=self.device, dtype=torch.float16).contiguous(
                        memory_format=torch.channels_last
                    )
                    if self.use_cuda_graph:
                        if slot is None:
                            slot = _VsrGraphSlot(entry.model, self.device, work_h, work_w, pool=self._graph_pool)
                            self._vsr_graphs[key] = slot
                        out = slot.run(x)
                    else:
                        out = entry.model(x).clamp(0.0, 1.0)
            else:
                x = work_rgb.unsqueeze(0).to(device=self.device, dtype=torch.float32)
                out = entry.model(x).clamp(0.0, 1.0)

            if out.shape[2] != plan.target_h or out.shape[3] != plan.target_w:
                out = F.interpolate(out.float(), size=(plan.target_h, plan.target_w), mode="area").clamp(0.0, 1.0)

            res = out[0]
            if res.dtype != rgb_chw.dtype:
                res = res.to(dtype=rgb_chw.dtype)
            return res, plan

    @staticmethod
    def default_rife_scale(h: int, w: int) -> float:
        """Select optical-flow pyramid scale: 0.5 for >=1080p UHD speed, 1.0 for <=720p."""
        return 0.5 if max(h, w) >= 1600 else 1.0

    @torch.inference_mode()
    def interpolate_gpu(
        self,
        prev_rgb: torch.Tensor,
        curr_rgb: torch.Tensor,
        *,
        timestep: float = 0.5,
        cut_threshold: float | None = None,
        flow_scale: float | None = None,
    ) -> tuple[torch.Tensor, bool, float]:
        """Interpolate intermediate GPU frame between `prev_rgb` and `curr_rgb` with Scene-Cut Guard."""
        thresh = self.scene_cut_threshold if cut_threshold is None else float(cut_threshold)
        is_cut, diff_score = detect_scene_cut(prev_rgb, curr_rgb, threshold=thresh)
        if is_cut:
            selected = curr_rgb if timestep >= 0.5 else prev_rgb
            return selected.clone(), True, diff_score

        with self._lock:
            model = self._ensure_rife_loaded()
            squeeze_out = prev_rgb.ndim == 3
            i0 = prev_rgb.unsqueeze(0) if squeeze_out else prev_rgb
            i1 = curr_rgb.unsqueeze(0) if squeeze_out else curr_rgb
            b, _, h, w = i0.shape
            sc = float(flow_scale) if flow_scale is not None else self.default_rife_scale(h, w)

            if self.device.type == "cuda":
                i0_h = i0.to(device=self.device, dtype=torch.float16).contiguous(memory_format=torch.channels_last)
                i1_h = i1.to(device=self.device, dtype=torch.float16).contiguous(memory_format=torch.channels_last)
                if self.use_cuda_graph and abs(timestep - 0.5) < 1e-4:
                    key = (b, h, w, sc)
                    slot = self._rife_graphs.get(key)
                    if slot is None:
                        slot = _RifeGraphSlot(model, self.device, b, h, w, sc, pool=self._graph_pool)
                        self._rife_graphs[key] = slot
                    mid = slot.run(i0_h, i1_h)
                else:
                    pad_mult = max(32, int(round(64.0 / sc)))
                    ph = ((h + pad_mult - 1) // pad_mult) * pad_mult - h
                    pw = ((w + pad_mult - 1) // pad_mult) * pad_mult - w
                    if ph or pw:
                        i0_h = F.pad(i0_h, (0, pw, 0, ph), mode="replicate")
                        i1_h = F.pad(i1_h, (0, pw, 0, ph), mode="replicate")
                    mid = model(i0_h, i1_h, timestep=timestep, flow_scale=sc)[:, :, :h, :w]
            else:
                i0_f = i0.to(device=self.device, dtype=torch.float32)
                i1_f = i1.to(device=self.device, dtype=torch.float32)
                pad_mult = max(32, int(round(64.0 / sc)))
                ph = ((h + pad_mult - 1) // pad_mult) * pad_mult - h
                pw = ((w + pad_mult - 1) // pad_mult) * pad_mult - w
                if ph or pw:
                    i0_f = F.pad(i0_f, (0, pw, 0, ph), mode="replicate")
                    i1_f = F.pad(i1_f, (0, pw, 0, ph), mode="replicate")
                mid = model(i0_f, i1_f, timestep=timestep, flow_scale=sc)[:, :, :h, :w]

            mid = mid.to(dtype=prev_rgb.dtype)
            return (mid[0] if squeeze_out else mid), False, diff_score

    @torch.inference_mode()
    def interpolate_sbs_gpu(
        self,
        prev_sbs_chw: torch.Tensor,
        curr_sbs_chw: torch.Tensor,
        *,
        timestep: float = 0.5,
        cut_threshold: float | None = None,
        flow_scale: float | None = None,
    ) -> tuple[torch.Tensor, bool, float]:
        """Interpolate Full-SBS `(3, H, 2W)` by batching Left & Right eyes `(2, 3, H, W)`."""
        _, _, total_w = prev_sbs_chw.shape
        eye_w = total_w // 2
        prev_pair = torch.stack((prev_sbs_chw[:, :, :eye_w], prev_sbs_chw[:, :, eye_w : eye_w * 2]), dim=0)
        curr_pair = torch.stack((curr_sbs_chw[:, :, :eye_w], curr_sbs_chw[:, :, eye_w : eye_w * 2]), dim=0)
        mid_pair, is_cut, diff = self.interpolate_gpu(
            prev_pair,
            curr_pair,
            timestep=timestep,
            cut_threshold=cut_threshold,
            flow_scale=flow_scale,
        )
        return torch.cat((mid_pair[0], mid_pair[1]), dim=-1), is_cut, diff

    def health_info(self) -> dict[str, Any]:
        with self._lock:
            vsr_ready = bool(self._vsr_entries)
            vfi_ready = self._rife_path is not None or self._rife_model is not None
            return {
                "vsr_ready": vsr_ready,
                "vfi_ready": vfi_ready,
                "vsr_modes": ["off"] + (["auto"] if vsr_ready else []) + sorted(self._vsr_entries.keys()),
                "vfi_modes": ["off", "rife_2x"] if vfi_ready else ["off"],
                "vsr_models": {
                    k: {"checkpoint": v.path.name, "arch": v.arch, "scale": v.scale, "loaded": v.model is not None}
                    for k, v in sorted(self._vsr_entries.items())
                },
                "vfi_model": {
                    "checkpoint": self._rife_path.name if self._rife_path else None,
                    "arch": self._rife_arch or ("rife_unloaded" if self._rife_path else None),
                    "loaded": self._rife_model is not None,
                    "scene_cut_threshold": self.scene_cut_threshold,
                    "max_src_fps": DEFAULT_VFI_MAX_SRC_FPS,
                },
                "max_out_h": self.max_out_h,
                "skip_above_h": DEFAULT_VSR_SKIP_ABOVE_H,
                "cuda_graph": self.use_cuda_graph,
                "tensorrt": self.use_tensorrt,
                "vsr_backend": (
                    "tensorrt_fp16"
                    if self.use_tensorrt
                    else ("pytorch_fp16_cudagraph" if self.use_cuda_graph else ("pytorch_fp16" if self.device.type == "cuda" else "cpu"))
                ),
            }
