# SPDX-License-Identifier: GPL-3.0-or-later
"""Real small-frame hardware/software video encoder probing via PyAV."""

from __future__ import annotations

import io
import logging
from dataclasses import dataclass

import av
import numpy as np

LOGGER = logging.getLogger("stereo_server.encoders")

DEFAULT_CODEC = "hevc"


@dataclass(frozen=True)
class EncoderSpec:
    logical_codec: str  # "hevc" | "h264"
    libav_name: str  # e.g., "hevc_nvenc", "h264_nvenc", "libx264"
    hardware: bool
    bit_rate: int
    options: dict[str, str]


@dataclass(frozen=True)
class EncoderCapabilities:
    default_codec: str
    supported_codecs: tuple[str, ...]
    selected: dict[str, EncoderSpec]

    def resolve(self, requested: str | None) -> EncoderSpec:
        norm = normalize_codec(requested, default=self.default_codec)
        if norm in self.selected:
            return self.selected[norm]
        return self.selected[self.default_codec]


def normalize_codec(codec: str | None, default: str = DEFAULT_CODEC) -> str:
    raw = (codec or default).strip().lower()
    if raw in {"h264", "avc", "avc1"}:
        return "h264"
    if raw in {"hevc", "h265", "hvc1", "hev1"}:
        return "hevc"
    return default


# Candidate encoders in preference order.
# Software libx265 is intentionally omitted from real-time 3840x1080 HEVC auto-selection;
# systems without hardware HEVC honestly advertise ["h264"] (with libx264 fallback).
_CANDIDATES: dict[str, tuple[EncoderSpec, ...]] = {
    "hevc": (
        EncoderSpec(
            logical_codec="hevc",
            libav_name="hevc_nvenc",
            hardware=True,
            bit_rate=26_000_000,
            options={
                "preset": "p4",
                "tune": "ull",
                "zerolatency": "1",
                "rc": "vbr",
                "cq": "21",
                "maxrate": "36M",
                "bufsize": "26M",
                "g": "30",
                "bf": "0",
            },
        ),
        EncoderSpec(
            logical_codec="hevc",
            libav_name="hevc_qsv",
            hardware=True,
            bit_rate=24_000_000,
            options={"preset": "veryfast", "g": "30", "bf": "0"},
        ),
        EncoderSpec(
            logical_codec="hevc",
            libav_name="hevc_amf",
            hardware=True,
            bit_rate=24_000_000,
            options={"usage": "ultralowlatency", "quality": "speed", "g": "30", "bf": "0"},
        ),
        EncoderSpec(
            logical_codec="hevc",
            libav_name="hevc_videotoolbox",
            hardware=True,
            bit_rate=24_000_000,
            options={"realtime": "1", "allow_sw": "0", "g": "30", "bf": "0"},
        ),
    ),
    "h264": (
        EncoderSpec(
            logical_codec="h264",
            libav_name="h264_nvenc",
            hardware=True,
            bit_rate=28_000_000,
            options={
                "preset": "p4",
                "tune": "ull",
                "zerolatency": "1",
                "profile": "high",
                "rc": "vbr",
                "cq": "21",
                "maxrate": "38M",
                "bufsize": "28M",
                "g": "30",
                "bf": "0",
            },
        ),
        EncoderSpec(
            logical_codec="h264",
            libav_name="h264_qsv",
            hardware=True,
            bit_rate=24_000_000,
            options={"preset": "veryfast", "g": "30", "bf": "0"},
        ),
        EncoderSpec(
            logical_codec="h264",
            libav_name="h264_amf",
            hardware=True,
            bit_rate=24_000_000,
            options={"usage": "ultralowlatency", "quality": "speed", "g": "30", "bf": "0"},
        ),
        EncoderSpec(
            logical_codec="h264",
            libav_name="h264_videotoolbox",
            hardware=True,
            bit_rate=24_000_000,
            options={"realtime": "1", "allow_sw": "0", "g": "30", "bf": "0"},
        ),
        EncoderSpec(
            logical_codec="h264",
            libav_name="libx264",
            hardware=False,
            bit_rate=18_000_000,
            options={
                "preset": "superfast",
                "tune": "zerolatency",
                "g": "30",
                "bf": "0",
            },
        ),
    ),
}


def probe_encoder(spec: EncoderSpec, width: int = 256, height: int = 144) -> bool:
    """Verify an encoder actually initializes and emits encoded packets on a tiny synthetic frame."""
    if spec.libav_name not in av.codecs_available:
        return False
    buf = io.BytesIO()
    container = None
    try:
        container = av.open(buf, mode="w", format="mpegts")
        stream = container.add_stream(spec.libav_name, rate=30)
        stream.width = width
        stream.height = height
        stream.pix_fmt = "yuv420p"
        stream.bit_rate = min(spec.bit_rate, 4_000_000)
        stream.options = dict(spec.options)

        yuv = np.full((height * 3 // 2, width), 128, dtype=np.uint8)
        emitted = 0
        for pts in range(2):
            frame = av.VideoFrame.from_ndarray(yuv, format="yuv420p")
            frame.pts = pts
            for pkt in stream.encode(frame):
                container.mux(pkt)
                emitted += 1
        for pkt in stream.encode(None):
            container.mux(pkt)
            emitted += 1
        container.close()
        container = None
        return emitted > 0 and buf.tell() > 0
    except Exception as exc:
        LOGGER.debug("Encoder probe failed for %s: %s", spec.libav_name, exc)
        return False
    finally:
        if container is not None:
            try:
                container.close()
            except av.AVError as exc:
                LOGGER.debug("Ignoring encoder probe close error: %s", exc)


def detect_encoder_capabilities(
    probe_fn=probe_encoder,
) -> EncoderCapabilities:
    """Run real tiny-frame probes across all encoder families and return verified capabilities."""
    selected: dict[str, EncoderSpec] = {}
    for logical in ("hevc", "h264"):
        for spec in _CANDIDATES[logical]:
            if probe_fn(spec):
                selected[logical] = spec
                LOGGER.info(
                    "Verified %s video encoder: %s (hardware=%s)",
                    logical,
                    spec.libav_name,
                    spec.hardware,
                )
                break

    if not selected:
        raise RuntimeError("No working H.264 or HEVC video encoder is available in PyAV/libavcodec")

    supported = tuple(c for c in ("hevc", "h264") if c in selected)
    default = "hevc" if "hevc" in selected else supported[0]
    return EncoderCapabilities(
        default_codec=default,
        supported_codecs=supported,
        selected=selected,
    )
