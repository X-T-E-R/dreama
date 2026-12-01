# SPDX-License-Identifier: GPL-3.0-or-later
"""Model architecture sanity tests, private-LAN peer enforcement, and slow-consumer stall bounds."""

from __future__ import annotations

import time
from pathlib import Path
from types import SimpleNamespace

import pytest
import torch
from fastapi import HTTPException

from stereo_server.config import ServerConfig, load_config
from stereo_server.dav2_vits import DepthAnythingV2Small
from stereo_server.egress import ControlledHttpClient, EgressPolicy
from stereo_server.encoders import EncoderCapabilities, EncoderSpec
from stereo_server.iw3_models import MLBW, LightInpaintV1, dilate_edge
from stereo_server.pipeline import SessionManager
from stereo_server.security import AuthPolicy, StreamTicketSigner

from .conftest import StubEngineRegistry, StubStereoWarper


def test_dav2_small_and_iw3_mlbw_forward_shapes() -> None:
    with torch.inference_mode():
        dav2 = DepthAnythingV2Small(features=64, out_channels=(48, 96, 192, 384)).eval()
        x = torch.rand((1, 3, 140, 196), dtype=torch.float32)
        depth = dav2(x)
        assert depth.shape == (1, 140, 196)
        assert torch.isfinite(depth).all()

        d4 = depth.unsqueeze(1)
        dil = dilate_edge(d4, (2, 1))
        assert dil.shape == d4.shape

        mlbw_s = MLBW(num_layers=2, base_dim=32, small=True, hole_mask=False).eval()
        inp = torch.rand((2, 3, 64, 96), dtype=torch.float32)
        delta, weights = mlbw_s(inp)
        assert delta.shape == (2, 2, 64, 96)
        assert weights.shape == (2, 2, 64, 96)
        assert torch.allclose(weights.sum(dim=1), torch.ones((2, 64, 96)), atol=1e-4)

        mlbw_mask = MLBW(num_layers=2, base_dim=32, small=False, hole_mask=True).eval()
        delta_m, weights_m, logits_m = mlbw_mask(inp)
        assert logits_m.shape == (2, 1, 64, 96)

        inpainter = LightInpaintV1().eval()
        rgb = torch.rand((1, 3, 64, 64), dtype=torch.float32)
        mask = (torch.rand((1, 1, 64, 64)) > 0.8)
        px, pm = inpainter.preprocess(rgb, mask)
        out = inpainter(px, pm, skip_i2i_offset=True)
        assert out.shape == rgb.shape


def test_private_lan_mode_rejects_public_peer_even_with_spoofed_x_forwarded_for() -> None:
    cfg = ServerConfig(host="0.0.0.0", allow_private_lan=True)
    auth = AuthPolicy(cfg, StreamTicketSigner())

    public_req = SimpleNamespace(
        client=SimpleNamespace(host="93.184.216.34"),
        headers={"x-forwarded-for": "127.0.0.1"},
    )
    with pytest.raises(HTTPException) as exc_info:
        auth.require_control_auth(public_req)  # type: ignore[arg-type]
    assert exc_info.value.status_code == 403

    lan_req = SimpleNamespace(
        client=SimpleNamespace(host="192.168.10.42"),
        headers={},
    )
    auth.require_control_auth(lan_req)  # type: ignore[arg-type]


def test_slow_consumer_triggers_bounded_stall_termination(sample_mp4: Path) -> None:
    """When a client never consumes ts_queue beyond max_ts_queue_bytes, pipeline aborts cleanly."""
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(sample_mp4.parent,),
        max_ts_queue_bytes=4096,  # Tiny buffer so muxer immediately hits backpressure
        stall_timeout_s=0.4,
    )
    spec = EncoderSpec(
        logical_codec="h264",
        libav_name="libx264",
        hardware=False,
        bit_rate=4_000_000,
        options={"preset": "ultrafast", "tune": "zerolatency", "g": "12", "bf": "0"},
    )
    caps = EncoderCapabilities(default_codec="h264", supported_codecs=("h264",), selected={"h264": spec})
    policy = EgressPolicy(cfg)
    mgr = SessionManager(cfg, StubEngineRegistry(), StubStereoWarper(), caps, policy, ControlledHttpClient(policy))
    try:
        sess, _ = mgr.start_session(url=str(sample_mp4), codec="h264")
        run = sess.resolve_stream_run(1)
        # Do NOT consume ts_queue; wait for bounded stall termination
        assert run.completed_event.wait(timeout=5.0), "Pipeline should have terminated cleanly on stall"
        assert run.error is not None
        assert "stall" in run.error.lower() or "abort" in run.error.lower()
    finally:
        mgr.shutdown()


def test_dotenv_handles_utf8_bom_on_first_line(tmp_path: Path) -> None:
    env_file = tmp_path / ".env"
    env_file.write_bytes(b"\xef\xbb\xbfDREAM_STEREO_HOST=0.0.0.0\nDREAM_STEREO_ALLOW_PRIVATE_LAN=1\n")
    cfg = load_config(environ={}, env_file=env_file)
    assert cfg.host == "0.0.0.0"
    assert cfg.allow_private_lan is True


def test_reaper_does_not_reap_session_while_starting(sample_mp4: Path) -> None:
    from stereo_server.pipeline import LiveSessionParams, StereoStreamSession

    cfg = ServerConfig(allow_local_dirs=(sample_mp4.parent,))
    spec = EncoderSpec(
        logical_codec="h264",
        libav_name="libx264",
        hardware=False,
        bit_rate=4_000_000,
        options={"preset": "ultrafast"},
    )
    caps = EncoderCapabilities(default_codec="h264", supported_codecs=("h264",), selected={"h264": spec})
    policy = EgressPolicy(cfg)
    sess = StereoStreamSession(
        "starting-1",
        str(sample_mp4),
        None,
        0,
        LiveSessionParams(),
        cfg,
        StubEngineRegistry(),
        StubStereoWarper(),
        caps,
        policy,
        ControlledHttpClient(policy),
    )
    # Before start() completes, _run is None and state is STARTING -> MUST NOT be reaped
    assert sess.try_claim_idle_reap(time.monotonic() + 100.0) == (False, None)


def test_max_sessions_gt_one_rejected_fail_closed() -> None:
    with pytest.raises(ValueError, match="DREAM_STEREO_MAX_SESSIONS must be 1"):
        load_config(environ={"DREAM_STEREO_MAX_SESSIONS": "2"})

