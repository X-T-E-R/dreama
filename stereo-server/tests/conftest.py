# SPDX-License-Identifier: GPL-3.0-or-later
"""Shared pytest fixtures for stereo-server tests."""

from __future__ import annotations

import math
from fractions import Fraction
from pathlib import Path

import av
import numpy as np
import pytest
import torch

from stereo_server.engines import EngineStats
from stereo_server.warp import DEFAULT_SEPARATION_AT_1X, StereoWarper


def make_synthetic_av_mp4(
    path: Path,
    *,
    width: int = 320,
    height: int = 180,
    fps: int = 24,
    duration_s: float = 2.0,
    with_audio: bool = True,
) -> Path:
    """Create a deterministic H.264 + 48kHz stereo AAC MP4 using PyAV (no external ffmpeg)."""
    container = av.open(str(path), mode="w", format="mp4")
    v_stream = container.add_stream("libx264", rate=fps)
    v_stream.width = width
    v_stream.height = height
    v_stream.pix_fmt = "yuv420p"
    v_stream.options = {"preset": "ultrafast", "g": str(max(4, fps // 2)), "bf": "0"}

    a_stream = None
    if with_audio:
        a_stream = container.add_stream("aac", rate=48000)
        a_stream.layout = "stereo"
        a_stream.bit_rate = 128_000

    total_frames = int(round(fps * duration_s))
    for i in range(total_frames):
        img = np.zeros((height, width, 3), dtype=np.uint8)
        # Moving colored bar so every frame is unique and testable
        bar_x = int((i / max(1, total_frames)) * (width - 40))
        img[:, :, 0] = 40
        img[:, :, 1] = 80
        img[:, :, 2] = 140
        img[20 : height - 20, bar_x : bar_x + 40, 0] = 230
        img[20 : height - 20, bar_x : bar_x + 40, 1] = 200
        img[20 : height - 20, bar_x : bar_x + 40, 2] = 60
        frame = av.VideoFrame.from_ndarray(img, format="rgb24")
        frame.pts = i
        for pkt in v_stream.encode(frame):
            container.mux(pkt)
    for pkt in v_stream.encode(None):
        container.mux(pkt)

    if a_stream is not None:
        total_samples = int(round(48000 * duration_s))
        pos = 0
        while pos < total_samples:
            n = min(1024, total_samples - pos)
            t = (np.arange(pos, pos + n, dtype=np.float32)) / 48000.0
            left = 0.25 * np.sin(2.0 * math.pi * 440.0 * t)
            right = 0.25 * np.sin(2.0 * math.pi * 660.0 * t)
            pcm = np.stack([left, right], axis=0).astype(np.float32)
            aframe = av.AudioFrame.from_ndarray(pcm, format="fltp", layout="stereo")
            aframe.sample_rate = 48000
            aframe.pts = pos
            aframe.time_base = Fraction(1, 48000)
            pos += n
            for pkt in a_stream.encode(aframe):
                container.mux(pkt)
        for pkt in a_stream.encode(None):
            container.mux(pkt)

    container.close()
    return path


def make_synthetic_audio_mp4(
    path: Path,
    *,
    duration_s: float = 2.0,
    freq_hz: float = 440.0,
    gap_at_s: float | None = None,
    gap_duration_s: float = 0.0,
) -> Path:
    """Create a deterministic audio-only 48kHz stereo AAC MP4 (optionally with a forward PTS gap)."""
    container = av.open(str(path), mode="w", format="mp4")
    a_stream = container.add_stream("aac", rate=48000)
    a_stream.layout = "stereo"
    a_stream.bit_rate = 128_000

    total_samples = int(round(48000 * duration_s))
    gap_start_sample = int(round(48000 * gap_at_s)) if gap_at_s is not None else None
    gap_samples = int(round(48000 * gap_duration_s)) if gap_duration_s > 0 else 0
    gap_applied = False

    pos = 0
    pts_cursor = 0
    while pos < total_samples:
        if gap_start_sample is not None and not gap_applied and pos >= gap_start_sample:
            pts_cursor += gap_samples
            gap_applied = True
        n = min(1024, total_samples - pos)
        t = np.arange(pos, pos + n, dtype=np.float32) / 48000.0
        left = 0.25 * np.sin(2.0 * math.pi * freq_hz * t)
        right = 0.25 * np.sin(2.0 * math.pi * (freq_hz * 1.25) * t)
        pcm = np.stack([left, right], axis=0).astype(np.float32)
        aframe = av.AudioFrame.from_ndarray(pcm, format="fltp", layout="stereo")
        aframe.sample_rate = 48000
        aframe.pts = pts_cursor
        aframe.time_base = Fraction(1, 48000)
        pos += n
        pts_cursor += n
        for pkt in a_stream.encode(aframe):
            container.mux(pkt)
    for pkt in a_stream.encode(None):
        container.mux(pkt)
    container.close()
    return path


def make_multi_track_audio_mp4(
    path: Path,
    *,
    freqs_hz: tuple[float, ...] = (440.0, 880.0),
    duration_s: float = 1.5,
) -> Path:
    """Create a multi-track 48kHz stereo AAC MP4 where track `i` carries a distinct pure sine tone."""
    container = av.open(str(path), mode="w", format="mp4")
    streams = []
    for _ in freqs_hz:
        st = container.add_stream("aac", rate=48000)
        st.layout = "stereo"
        st.bit_rate = 128_000
        streams.append(st)

    total_samples = int(round(48000 * duration_s))
    pos = 0
    while pos < total_samples:
        n = min(1024, total_samples - pos)
        t = np.arange(pos, pos + n, dtype=np.float32) / 48000.0
        for st, freq in zip(streams, freqs_hz):
            tone = (0.3 * np.sin(2.0 * math.pi * freq * t)).astype(np.float32)
            pcm = np.stack([tone, tone], axis=0)
            af = av.AudioFrame.from_ndarray(pcm, format="fltp", layout="stereo")
            af.sample_rate = 48000
            af.pts = pos
            af.time_base = Fraction(1, 48000)
            for pkt in st.encode(af):
                container.mux(pkt)
        pos += n
    for st in streams:
        for pkt in st.encode(None):
            container.mux(pkt)
    container.close()
    return path


class StubDepthEngine:
    """Fast deterministic depth engine for unit/integration tests without binary weights."""

    def __init__(self, wire_id: str = "ultimate_dav2", label: str = "Fast Depth (Test)", ready: bool = True) -> None:
        self.wire_id = wire_id
        self.width = 56
        self.height = 42
        self.stats = EngineStats(
            wire_id=wire_id,
            label=label,
            checkpoint="stub",
            input_size=(self.width, self.height),
            license="Test-Stub",
            ready=ready,
            infer_ms=0.5,
            fps=2000.0,
        )

    def reset_state(self) -> None:
        return

    def infer(self, rgb_chw: torch.Tensor) -> torch.Tensor:
        return torch.full((1, 1, self.height, self.width), 0.5, device=rgb_chw.device, dtype=torch.float32)


class StubEngineRegistry:
    def __init__(self, engines: dict[str, StubDepthEngine] | None = None) -> None:
        self.device = torch.device("cpu")
        self.engines = engines if engines is not None else {"ultimate_dav2": StubDepthEngine()}

    @property
    def default_engine(self) -> str | None:
        for k, v in self.engines.items():
            if v.stats.ready:
                return k
        return None

    def resolve(self, requested: str | None, *, allow_fallback: bool = True):
        key = (requested or "").strip().lower()
        if key == "depth_pro2":
            key = "depth_pro_2_s"
        if key in self.engines and self.engines[key].stats.ready:
            return key, self.engines[key], False
        if not allow_fallback:
            if key not in self.engines:
                raise KeyError(f"Unknown engine {requested!r}")
            from stereo_server.engines import EngineUnavailableError

            raise EngineUnavailableError(f"Engine {key!r} is not ready")
        default_id = self.default_engine
        if default_id is None:
            from stereo_server.engines import EngineUnavailableError

            raise EngineUnavailableError("No ready engine")
        return default_id, self.engines[default_id], True

    def health_payload(self):
        return {k: v.stats.to_health_dict() for k, v in self.engines.items()}


class StubStereoWarper:
    """Fast deterministic Full-SBS YUV420P warper for CPU pipeline tests."""

    def __init__(self, ready: bool = True) -> None:
        self.ready = ready
        self.enable_hardsub_guard = True
        self.available_tiers = frozenset({"mlbw_l2s_d1"})

    def health_info(self):
        return {
            "backend": "iw3_mlbw",
            "ready": self.ready,
            "license": "MIT (nunif/iw3 by nagadomi)",
            "edge_dilation": [2, 1],
            "hardsub_guard": True,
            "available_tiers": ["mlbw_l2s_d1"],
            "cuda_graph": False,
            "warmed_graph_slots": [],
        }

    def warp_sbs_and_yuv_view(
        self,
        rgb_chw: torch.Tensor,
        depth_11hw: torch.Tensor,
        separation: float = DEFAULT_SEPARATION_AT_1X,
        convergence: float = 0.0,
        inpaint: bool = False,
    ):
        sbs = torch.cat([rgb_chw, rgb_chw], dim=-1)
        return sbs, self.rgb_to_yuv420p_view(sbs)

    def rgb_to_yuv420p_view(self, sbs_chw: torch.Tensor) -> memoryview:
        yuv = StereoWarper._rgb_to_yuv420p_flat(sbs_chw.float()).cpu().numpy()
        return memoryview(yuv)


@pytest.fixture
def sample_mp4(tmp_path: Path) -> Path:
    return make_synthetic_av_mp4(tmp_path / "sample.mp4", width=320, height=180, fps=24, duration_s=2.0, with_audio=True)
