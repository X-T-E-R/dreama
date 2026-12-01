# SPDX-License-Identifier: GPL-3.0-or-later
"""Tests for real small-frame video encoder probing and capability selection."""

from __future__ import annotations

from stereo_server.encoders import EncoderSpec, detect_encoder_capabilities, normalize_codec


def test_real_small_frame_encoder_probe_succeeds() -> None:
    caps = detect_encoder_capabilities()
    assert len(caps.supported_codecs) >= 1
    assert caps.default_codec in caps.supported_codecs
    assert "h264" in caps.supported_codecs
    resolved = caps.resolve("h264")
    assert resolved.logical_codec == "h264"


def test_encoder_probe_fallback_honestly_reports_only_working_codecs() -> None:
    def _fake_probe(spec: EncoderSpec) -> bool:
        return spec.libav_name == "libx264"

    caps = detect_encoder_capabilities(probe_fn=_fake_probe)
    assert caps.supported_codecs == ("h264",)
    assert caps.default_codec == "h264"
    assert caps.resolve("hevc").libav_name == "libx264"

    def _nvenc_probe(spec: EncoderSpec) -> bool:
        return spec.libav_name in {"hevc_nvenc", "h264_nvenc"}

    nv_caps = detect_encoder_capabilities(probe_fn=_nvenc_probe)
    assert nv_caps.supported_codecs == ("hevc", "h264")
    assert nv_caps.default_codec == "hevc"
    assert nv_caps.resolve("hevc").libav_name == "hevc_nvenc"
    assert nv_caps.resolve("h264").libav_name == "h264_nvenc"


def test_normalize_codec() -> None:
    assert normalize_codec("avc1") == "h264"
    assert normalize_codec("H265") == "hevc"
    assert normalize_codec(None, default="h264") == "h264"
