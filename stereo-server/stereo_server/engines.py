# SPDX-License-Identifier: GPL-3.0-or-later
"""Depth estimation engine registry with CUDA Graph acceleration and strict license gating."""

from __future__ import annotations

import logging
import sys
import time
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any

import torch
import torch.nn.functional as F
from safetensors.torch import load_file as load_safetensors

from .config import ServerConfig
from .dav2_vits import DepthAnythingV2Small

LOGGER = logging.getLogger("stereo_server.engines")

_IMAGENET_MEAN = (0.485, 0.456, 0.406)
_IMAGENET_STD = (0.229, 0.224, 0.225)
_MIN_VRAM_FOR_CUDA_GRAPH_BYTES = 5 * 1024 * 1024 * 1024

ENGINE_ALIASES: dict[str, str] = {
    "dav2_vits": "ultimate_dav2",
    "depth_pro2": "depth_pro_2_s",
}


class EngineUnavailableError(RuntimeError):
    """Raised when no ready depth inference engine is available."""


def resolve_compute_device(requested: str = "auto") -> torch.device:
    """Resolve `auto` / `cuda` / `mps` / `cpu` to a real PyTorch device."""
    req = (requested or "auto").strip().lower()
    if req == "auto":
        if torch.cuda.is_available():
            return torch.device("cuda")
        if hasattr(torch.backends, "mps") and torch.backends.mps.is_available():
            return torch.device("mps")
        return torch.device("cpu")
    return torch.device(req)


def device_supports_cuda_graph(device: torch.device, requested: bool) -> bool:
    if not requested or device.type != "cuda" or not torch.cuda.is_available():
        return False
    try:
        props = torch.cuda.get_device_properties(device.index or 0)
        return props.total_memory >= _MIN_VRAM_FOR_CUDA_GRAPH_BYTES
    except RuntimeError:
        return False


def describe_compute_device(device: torch.device) -> str:
    if device.type == "cuda" and torch.cuda.is_available():
        return torch.cuda.get_device_properties(device.index or 0).name
    if device.type == "mps":
        return "Apple Silicon MPS"
    return "CPU"


class TemporalRangeNormalizer:
    """Device-resident scene-cut-aware EMA disparity normalizer."""

    def __init__(
        self,
        device: torch.device,
        ema_alpha: float = 0.75,
        range_alpha: float = 0.15,
        cut_threshold: float = 0.18,
        enable_depth_ema: bool = True,
    ) -> None:
        self.device = device
        self.ema_alpha = ema_alpha
        self.range_alpha = range_alpha
        self.cut_threshold = cut_threshold
        self.enable_depth_ema = enable_depth_ema
        self._q_pts = torch.tensor([0.02, 0.98], device=device, dtype=torch.float32)
        self._prev_thumb: torch.Tensor | None = None
        self._ema_depth: torch.Tensor | None = None
        self._lo: torch.Tensor | None = None
        self._hi: torch.Tensor | None = None

    def reset(self) -> None:
        self._prev_thumb = None
        self._ema_depth = None
        self._lo = None
        self._hi = None

    def check_scene_cut_tensor(self, rgb_chw: torch.Tensor) -> torch.Tensor:
        thumb = F.interpolate(rgb_chw.unsqueeze(0).float(), size=(36, 64), mode="bilinear", align_corners=False)
        if self._prev_thumb is None:
            self._prev_thumb = thumb
            return torch.tensor(False, device=self.device)
        diff = (thumb - self._prev_thumb).abs().mean()
        self._prev_thumb = thumb
        return diff > self.cut_threshold

    def normalize(self, raw_depth_11hw: torch.Tensor, is_cut: torch.Tensor) -> torch.Tensor:
        d = raw_depth_11hw.float()
        stride = max(1, d.numel() // 4096)
        sample = d.reshape(-1)[::stride]
        if sample.device.type == "mps":
            q = torch.quantile(sample.cpu(), self._q_pts.cpu()).to(self.device)
        else:
            q = torch.quantile(sample, self._q_pts)
        cur_lo, cur_hi = q[0], q[1]

        if self._lo is None or self._hi is None:
            self._lo = cur_lo
            self._hi = cur_hi
        else:
            a = self.range_alpha
            self._lo = torch.where(is_cut, cur_lo, a * cur_lo + (1.0 - a) * self._lo)
            self._hi = torch.where(is_cut, cur_hi, a * cur_hi + (1.0 - a) * self._hi)

        denom = (self._hi - self._lo).clamp_min(1e-5)
        norm = ((d - self._lo) / denom).clamp(0.0, 1.0)
        if not self.enable_depth_ema:
            return norm
        if self._ema_depth is None or self._ema_depth.shape != norm.shape:
            self._ema_depth = norm
        else:
            blended = self.ema_alpha * norm + (1.0 - self.ema_alpha) * self._ema_depth
            self._ema_depth = torch.where(is_cut, norm, blended)
        return self._ema_depth


@dataclass
class EngineStats:
    wire_id: str
    label: str
    checkpoint: str
    input_size: tuple[int, int]
    license: str
    ready: bool = False
    infer_ms: float = 0.0
    fps: float = 0.0
    vram_mb: float = 0.0
    notes: str = ""
    extra: dict[str, Any] = field(default_factory=dict)

    def to_health_dict(self) -> dict[str, Any]:
        return {
            "label": self.label,
            "ready": self.ready,
            "infer_ms": round(self.infer_ms, 2),
            "fps": round(self.fps, 1),
            "vram_mb": round(self.vram_mb, 1),
            "input_resolution": f"{self.input_size[0]}x{self.input_size[1]}",
            "license": self.license,
            "notes": self.notes,
            **self.extra,
        }


def _find_dav2_checkpoint(weights_dir: Path) -> Path | None:
    candidates = (
        "ultimate_dav2_vits_rgb_quality.safetensors",
        "depth_anything_v2_vits.safetensors",
        "depth_anything_v2_vits.pth",
    )
    for fname in candidates:
        p = weights_dir / fname
        if p.is_file():
            return p
    return None


def _load_state_dict_safe(path: Path) -> dict[str, torch.Tensor]:
    if path.suffix.lower() == ".safetensors":
        return load_safetensors(str(path))
    raw = torch.load(str(path), map_location="cpu", weights_only=True)
    if isinstance(raw, dict) and "state_dict" in raw and isinstance(raw["state_dict"], dict):
        return raw["state_dict"]
    if not isinstance(raw, dict):
        raise ValueError(f"Unexpected checkpoint payload in {path.name}")
    return raw


class DAV2SmallEngine:
    """Depth-Anything-V2 Small (ViT-S) engine with FP16 CUDA Graph and eager fallback."""

    wire_id = "ultimate_dav2"

    def __init__(
        self,
        device: torch.device,
        weights_dir: Path,
        *,
        width: int = 560,
        height: int = 322,
        use_cuda_graph: bool = True,
        normalize_mode: str = "auto",
    ) -> None:
        self.device = device
        self.weights_dir = weights_dir
        self.width = (width // 14) * 14
        self.height = (height // 14) * 14
        self.use_cuda_graph = device_supports_cuda_graph(device, use_cuda_graph)
        self.normalize_mode = normalize_mode

        self.checkpoint = _find_dav2_checkpoint(weights_dir)
        self._apply_imagenet_norm = self._resolve_norm_mode()
        self.normalizer = TemporalRangeNormalizer(device, ema_alpha=0.75, range_alpha=0.15, cut_threshold=0.18)

        self.model: DepthAnythingV2Small | None = None
        self._graph: torch.cuda.CUDAGraph | None = None
        self._static_in: torch.Tensor | None = None
        self._static_out: torch.Tensor | None = None
        self._mean = torch.tensor(_IMAGENET_MEAN, device=device, dtype=torch.float32).view(1, 3, 1, 1)
        self._std = torch.tensor(_IMAGENET_STD, device=device, dtype=torch.float32).view(1, 3, 1, 1)

        ckpt_name = self.checkpoint.name if self.checkpoint else "missing"
        if self.checkpoint and "rgb_quality" in ckpt_name.lower():
            lic = "Code: Apache-2.0 (Depth-Anything-V2 Small); Weight: user-supplied distilled checkpoint"
        else:
            lic = "Code & official ViT-Small weight: Apache-2.0 (Depth-Anything-V2 Small)"

        self.stats = EngineStats(
            wire_id=self.wire_id,
            label="Fast Depth (DAV2-Small)",
            checkpoint=ckpt_name,
            input_size=(self.width, self.height),
            license=lic,
            extra={"cuda_graph": self.use_cuda_graph},
        )

    def _resolve_norm_mode(self) -> bool:
        if self.normalize_mode == "imagenet":
            return True
        if self.normalize_mode == "none":
            return False
        if self.checkpoint and "rgb_quality" in self.checkpoint.name.lower():
            return False
        return True

    def load(self) -> None:
        if self.checkpoint is None or not self.checkpoint.is_file():
            self.stats.ready = False
            self.stats.notes = f"Checkpoint not found in {self.weights_dir}"
            LOGGER.warning("DAV2-Small checkpoint not found in %s; engine unavailable", self.weights_dir)
            return

        t0 = time.perf_counter()
        mem_before = torch.cuda.memory_allocated(self.device) if self.device.type == "cuda" else 0

        model = DepthAnythingV2Small(features=64, out_channels=(48, 96, 192, 384))
        state = _load_state_dict_safe(self.checkpoint)
        model.load_state_dict(state, strict=True)
        run_dtype = torch.float16 if self.device.type == "cuda" else torch.float32
        self.model = model.to(self.device, dtype=run_dtype).eval()

        if self.use_cuda_graph:
            self._static_in = torch.rand((1, 3, self.height, self.width), device=self.device, dtype=torch.float16)
            stream = torch.cuda.Stream(device=self.device)
            stream.wait_stream(torch.cuda.current_stream(self.device))
            with torch.cuda.stream(stream), torch.inference_mode(), torch.amp.autocast("cuda", dtype=torch.float16):
                for _ in range(5):
                    _ = self.model(self._static_in)
            torch.cuda.current_stream(self.device).wait_stream(stream)

            self._graph = torch.cuda.CUDAGraph()
            with torch.cuda.graph(self._graph), torch.inference_mode(), torch.amp.autocast("cuda", dtype=torch.float16):
                self._static_out = self.model(self._static_in)

        # Real small warmup + timing measurement
        dummy = torch.rand((3, 540, 960), device=self.device, dtype=torch.float32)
        self.reset_state()
        warmup_iters = 8 if self.device.type == "cuda" else 2
        bench_iters = 30 if self.device.type == "cuda" else 3
        for _ in range(warmup_iters):
            _ = self.infer(dummy)
        if self.device.type == "cuda":
            torch.cuda.synchronize(self.device)

        t_bench = time.perf_counter()
        for _ in range(bench_iters):
            _ = self.infer(dummy)
        if self.device.type == "cuda":
            torch.cuda.synchronize(self.device)
        elapsed_ms = (time.perf_counter() - t_bench) * 1000.0 / bench_iters
        mem_after = torch.cuda.memory_allocated(self.device) if self.device.type == "cuda" else 0

        self.stats.ready = True
        self.stats.infer_ms = elapsed_ms
        self.stats.fps = 1000.0 / max(elapsed_ms, 0.01)
        self.stats.vram_mb = max(0.0, (mem_after - mem_before) / (1024 * 1024))
        self.stats.notes = f"Depth-Anything-V2 Small ({self.device.type}, graph={self.use_cuda_graph})"
        self.reset_state()
        LOGGER.info(
            "Loaded %s in %.2fs | %dx%d | %.2f ms (%.1f FPS) | %.1f MB VRAM",
            self.wire_id,
            time.perf_counter() - t0,
            self.width,
            self.height,
            self.stats.infer_ms,
            self.stats.fps,
            self.stats.vram_mb,
        )

    def reset_state(self) -> None:
        self.normalizer.reset()

    @torch.inference_mode()
    def infer(self, rgb_chw: torch.Tensor) -> torch.Tensor:
        if self.model is None:
            raise EngineUnavailableError(f"Engine {self.wire_id!r} is not loaded")
        is_cut = self.normalizer.check_scene_cut_tensor(rgb_chw)

        inp = F.interpolate(
            rgb_chw.unsqueeze(0).float(),
            size=(self.height, self.width),
            mode="bilinear",
            align_corners=False,
        )
        if self._apply_imagenet_norm:
            inp = (inp - self._mean) / self._std

        if self._graph is not None and self._static_in is not None and self._static_out is not None:
            self._static_in.copy_(inp.to(torch.float16))
            self._graph.replay()
            raw = self._static_out
        elif self.device.type == "cuda":
            with torch.amp.autocast("cuda", dtype=torch.float16):
                raw = self.model(inp.to(torch.float16))
        else:
            raw = self.model(inp)

        return self.normalizer.normalize(raw.unsqueeze(1), is_cut)


class DepthPro2OptionalEngine:
    """Opt-in adapter for user-supplied Apple Depth Pro 2-S (Research-Only; disabled by default)."""

    wire_id = "depth_pro_2_s"

    def __init__(
        self,
        device: torch.device,
        weights_dir: Path,
        module_dir: Path | None,
        *,
        width: int = 640,
        height: int = 352,
        window: int = 4,
        use_cuda_graph: bool = True,
    ) -> None:
        self.device = device
        self.weights_dir = weights_dir
        self.module_dir = module_dir
        self.width = (width // 32) * 32
        self.height = (height // 32) * 32
        self.window = window
        self.use_cuda_graph = device_supports_cuda_graph(device, use_cuda_graph)

        self.checkpoint = self._find_checkpoint(weights_dir)
        self.normalizer = TemporalRangeNormalizer(device, ema_alpha=0.88, range_alpha=0.12, cut_threshold=0.18)
        self.causal: Any = None
        self._graph: torch.cuda.CUDAGraph | None = None
        self._static_in: torch.Tensor | None = None
        self._static_out: torch.Tensor | None = None

        self.stats = EngineStats(
            wire_id=self.wire_id,
            label="Precision Depth (Research-Only Pro2)",
            checkpoint=self.checkpoint.name if self.checkpoint else "missing",
            input_size=(self.width, self.height),
            license="Research-Only (user-supplied local model & checkpoint; not redistributed)",
            extra={"causal_window": window, "cuda_graph": self.use_cuda_graph, "research_only": True},
        )

    @staticmethod
    def _find_checkpoint(weights_dir: Path) -> Path | None:
        matches = sorted(weights_dir.glob("depthpro2-s*.pt"))
        return matches[0] if matches else None

    def load(self) -> None:
        if self.checkpoint is None or not self.checkpoint.is_file():
            self.stats.notes = "User-supplied Depth Pro 2-S checkpoint not found"
            return
        if self.module_dir is None or not self.module_dir.is_dir():
            self.stats.notes = "DREAM_STEREO_RESEARCH_MODULE_DIR not configured or missing"
            return

        if str(self.module_dir) not in sys.path:
            sys.path.insert(0, str(self.module_dir))

        from depth_pro_2.model import IMAGENET_MEAN, IMAGENET_STD, PRESETS, create_model_and_transforms  # type: ignore[import-not-found]
        from depth_pro_2.network.encoder import eva_finish, eva_qkv_rope  # type: ignore[import-not-found]
        from stream import CausalStep  # type: ignore[import-not-found]

        # Instance-local subclass with registered device buffers for CUDA Graph capture (zero global monkey-patching).
        class _GraphSafeCausalStep(CausalStep):
            def __init__(self, *args: Any, **kwargs: Any) -> None:
                super().__init__(*args, **kwargs)
                self.register_buffer(
                    "_img_mean",
                    torch.tensor(IMAGENET_MEAN, dtype=torch.float32).view(1, 3, 1, 1),
                    persistent=False,
                )
                self.register_buffer(
                    "_img_std",
                    torch.tensor(IMAGENET_STD, dtype=torch.float32).view(1, 3, 1, 1),
                    persistent=False,
                )

            def encode(self, frame: torch.Tensor) -> list[torch.Tensor]:
                encoder = self.model.encoder
                npt = encoder.num_prefix_tokens
                normed = (frame - self._img_mean) / self._img_std
                patches = encoder.patch_embed(F.pad(normed, self.pad, mode="replicate"))
                joined_prefix = torch.cat([encoder.cls_token, encoder.reg_token], dim=1)
                tokens = torch.cat([joined_prefix, patches.flatten(1, 2)], dim=1)
                history = self._advance() if self.window > 1 else None
                features: list[torch.Tensor] = []
                for idx, block in enumerate(encoder.blocks):
                    if idx in encoder.cross_frame_blocks:
                        tokens = self._cross_frame_attention(idx, block, tokens, history)
                    else:
                        attended = self._attend(idx, *eva_qkv_rope(block, tokens, self.rope, npt))
                        tokens = eva_finish(block, tokens, attended)
                    if idx in encoder.reassembled_blocks:
                        features.append(tokens[:, npt:])
                return features

        t0 = time.perf_counter()
        mem_before = torch.cuda.memory_allocated(self.device) if self.device.type == "cuda" else 0
        precision = torch.bfloat16 if self.device.type == "cuda" else torch.float32
        cfg = replace(PRESETS["depthpro2-s"], checkpoint_uri=str(self.checkpoint), fov_checkpoint_uri=None)
        base_model, _ = create_model_and_transforms(cfg, device=self.device, precision=precision)
        self.causal = _GraphSafeCausalStep(base_model, window=self.window, height=self.height, width=self.width).to(self.device).eval()

        if self.use_cuda_graph:
            self._static_in = torch.rand((1, 3, self.height, self.width), device=self.device, dtype=torch.float32)
            s = torch.cuda.Stream(device=self.device)
            s.wait_stream(torch.cuda.current_stream(self.device))
            with torch.cuda.stream(s), torch.inference_mode(), torch.amp.autocast("cuda", dtype=torch.bfloat16):
                for _ in range(self.window + 2):
                    _ = self.causal(self._static_in)
            torch.cuda.current_stream(self.device).wait_stream(s)
            self._zero_kv_caches()
            self._graph = torch.cuda.CUDAGraph()
            with torch.cuda.graph(self._graph), torch.inference_mode(), torch.amp.autocast("cuda", dtype=torch.bfloat16):
                self._static_out = self.causal(self._static_in)

        dummy = torch.rand((3, 540, 960), device=self.device, dtype=torch.float32)
        self.reset_state()
        for _ in range(6):
            _ = self.infer(dummy)
        if self.device.type == "cuda":
            torch.cuda.synchronize(self.device)
        iters = 30 if self.device.type == "cuda" else 2
        t_bench = time.perf_counter()
        for _ in range(iters):
            _ = self.infer(dummy)
        if self.device.type == "cuda":
            torch.cuda.synchronize(self.device)
        elapsed_ms = (time.perf_counter() - t_bench) * 1000.0 / iters
        mem_after = torch.cuda.memory_allocated(self.device) if self.device.type == "cuda" else 0

        self.stats.ready = True
        self.stats.infer_ms = elapsed_ms
        self.stats.fps = 1000.0 / max(elapsed_ms, 0.01)
        self.stats.vram_mb = max(0.0, (mem_after - mem_before) / (1024 * 1024))
        self.stats.notes = f"Research-Only CausalStep w={self.window} ({self.device.type}, graph={self.use_cuda_graph})"
        self.reset_state()
        LOGGER.info(
            "Loaded opt-in Research-Only %s in %.2fs | %.2f ms (%.1f FPS)",
            self.wire_id,
            time.perf_counter() - t0,
            self.stats.infer_ms,
            self.stats.fps,
        )

    def _zero_kv_caches(self) -> None:
        if self.causal is not None:
            for name in self.causal.cache_names:
                getattr(self.causal, name).zero_()

    def reset_state(self) -> None:
        self.normalizer.reset()
        self._zero_kv_caches()

    @torch.inference_mode()
    def infer(self, rgb_chw: torch.Tensor) -> torch.Tensor:
        if self.causal is None:
            raise EngineUnavailableError(f"Engine {self.wire_id!r} is not loaded")
        is_cut = self.normalizer.check_scene_cut_tensor(rgb_chw)
        keep = (~is_cut).to(torch.float32)
        for name in self.causal.cache_names:
            getattr(self.causal, name).mul_(keep)

        inp = F.interpolate(rgb_chw.unsqueeze(0).float(), size=(self.height, self.width), mode="bilinear", align_corners=False)
        if self._graph is not None and self._static_in is not None and self._static_out is not None:
            self._static_in.copy_(inp)
            self._graph.replay()
            out = self._static_out
        elif self.device.type == "cuda":
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                out = self.causal(inp)
        else:
            out = self.causal(inp)

        inv_depth = torch.log1p(out.float().clamp_min(0.0) * 6.0)
        return self.normalizer.normalize(inv_depth.unsqueeze(1), is_cut)


class EngineRegistry:
    """Manages depth estimation engines and enforces truthful readiness reporting."""

    def __init__(self, config: ServerConfig, device: torch.device | None = None) -> None:
        self.config = config
        self.device = device or resolve_compute_device(config.device)
        if self.device.type == "cuda" and torch.cuda.is_available():
            torch.backends.cuda.matmul.allow_tf32 = True
            torch.backends.cudnn.allow_tf32 = True
            torch.backends.cudnn.benchmark = True

        self.engines: dict[str, Any] = {
            "ultimate_dav2": DAV2SmallEngine(
                self.device,
                config.weights_dir,
                width=config.dav2_width,
                height=config.dav2_height,
                use_cuda_graph=config.use_cuda_graph,
                normalize_mode=config.dav2_normalize,
            ),
        }
        if config.enable_research_models:
            self.engines["depth_pro_2_s"] = DepthPro2OptionalEngine(
                self.device,
                config.weights_dir,
                config.research_module_dir,
                use_cuda_graph=config.use_cuda_graph,
            )

    def load_all(self) -> None:
        for wire_id, eng in self.engines.items():
            try:
                eng.load()
            except Exception as exc:
                LOGGER.exception("Failed loading depth engine %s: %s", wire_id, exc)
                eng.stats.ready = False
                eng.stats.notes = f"Load failed: {type(exc).__name__}"

    @property
    def default_engine(self) -> str | None:
        if "ultimate_dav2" in self.engines and self.engines["ultimate_dav2"].stats.ready:
            return "ultimate_dav2"
        for wire_id, eng in self.engines.items():
            if eng.stats.ready:
                return wire_id
        return None

    def normalize_wire_id(self, requested: str | None) -> str:
        key = (requested or "").strip().lower()
        return ENGINE_ALIASES.get(key, key)

    def resolve(self, requested: str | None, *, allow_fallback: bool = True) -> tuple[str, Any, bool]:
        """Resolve a requested wire engine ID to `(actual_wire_id, engine, used_fallback)`."""
        norm = self.normalize_wire_id(requested)
        if norm in self.engines and self.engines[norm].stats.ready:
            return norm, self.engines[norm], False

        if not allow_fallback:
            if norm not in self.engines:
                raise KeyError(f"Unknown engine {requested!r}")
            raise EngineUnavailableError(f"Engine {norm!r} is not ready")

        default_id = self.default_engine
        if default_id is None:
            raise EngineUnavailableError("No ready stereo depth engine is available")
        LOGGER.info("Requested engine %r unavailable; falling back to ready default %r", requested, default_id)
        return default_id, self.engines[default_id], True

    def health_payload(self) -> dict[str, dict[str, Any]]:
        return {wire_id: eng.stats.to_health_dict() for wire_id, eng in self.engines.items()}
