# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for headless GPU/CPU VSR (SPAN / SRVGGNetCompact) and RIFE VFI + Scene-Cut Guard."""

from __future__ import annotations

import torch

from stereo_server.enhancer import (
    DEFAULT_SCENE_CUT_THRESHOLD,
    SPAN,
    SRVGGNetCompact,
    RifeIFNet,
    VideoEnhancer,
    compute_scene_cut_diff,
    detect_scene_cut,
    guided_depth_upsample,
    load_rife_model,
    load_vsr_model,
    normalize_vfi_mode,
    normalize_vsr_mode,
    resolve_vsr_plan,
    should_enable_vfi,
)


def test_mode_normalization_and_fps_guards() -> None:
    assert normalize_vsr_mode("LIVE_ACTION") == "live_action"
    assert normalize_vsr_mode("2d") == "anime"
    assert normalize_vsr_mode("3d") == "cg"
    assert normalize_vsr_mode("UltraCompact") == "fast"
    assert normalize_vsr_mode("unknown_value") == "off"

    assert normalize_vfi_mode("rife") == "rife_2x"
    assert normalize_vfi_mode("2x") == "rife_2x"
    assert normalize_vfi_mode("off") == "off"

    assert should_enable_vfi(23.976, "rife_2x") is True
    assert should_enable_vfi(30.0, "rife_2x") is True
    assert should_enable_vfi(45.0, "rife_2x") is False
    assert should_enable_vfi(60.0, "rife_2x") is False
    assert should_enable_vfi(24.0, "off") is False


def test_vsr_plan_smart_4k_skip_and_resolution_cap() -> None:
    avail = frozenset({"live_action", "anime", "cg", "fast"})

    # 720p -> 1440p
    p720 = resolve_vsr_plan(1280, 720, "live_action", available_profiles=avail, max_out_h=2160)
    assert p720.active is True
    assert p720.profile == "live_action"
    assert (p720.target_w, p720.target_h) == (2560, 1440)

    # 1080p -> 2160p (4K)
    p1080 = resolve_vsr_plan(1920, 1080, "anime", available_profiles=avail, max_out_h=2160)
    assert p1080.active is True
    assert (p1080.target_w, p1080.target_h) == (3840, 2160)

    # 1080p capped to 1440p when eye height cap is 1440
    p1080_cap = resolve_vsr_plan(1920, 1080, "anime", available_profiles=avail, max_out_h=1440)
    assert p1080_cap.active is True
    assert (p1080_cap.target_w, p1080_cap.target_h) == (2560, 1440)

    # 4K source (>1440p) MUST skip 2x spatial upscale
    p4k = resolve_vsr_plan(3840, 2160, "live_action", available_profiles=avail, max_out_h=2160)
    assert p4k.active is False
    assert p4k.skip_reason == "source_already_4k"

    # Auto routing: 60fps chooses fast UltraCompact, 24fps chooses live_action SPAN
    p_auto_60 = resolve_vsr_plan(1280, 720, "auto", available_profiles=avail, src_fps=60.0)
    assert p_auto_60.profile == "fast"
    p_auto_24 = resolve_vsr_plan(1280, 720, "auto", available_profiles=avail, src_fps=24.0)
    assert p_auto_24.profile == "live_action"
    p_auto_anime = resolve_vsr_plan(1280, 720, "auto", available_profiles=avail, content_hint="anime")
    assert p_auto_anime.profile == "anime"


def test_span_reparameterization_equivalence_and_checkpoint_autodetect(tmp_path) -> None:
    torch.manual_seed(42)
    model = SPAN(num_in_ch=3, num_out_ch=3, feature_channels=16, upscale=2, norm=False)
    x = torch.rand((1, 3, 16, 16), dtype=torch.float32)

    model.train()
    with torch.no_grad():
        y_train = model(x)

    model.eval()
    model.fuse_for_inference()
    with torch.no_grad():
        y_eval = model(x)

    assert y_train.shape == (1, 3, 32, 32)
    assert torch.allclose(y_train, y_eval, atol=1e-4), f"max diff={(y_train - y_eval).abs().max().item()}"

    ckpt = tmp_path / "test_LiveAction_SPAN.pth"
    torch.save({"params_ema": model.state_dict()}, ckpt)
    loaded, arch, scale = load_vsr_model(ckpt, torch.device("cpu"))
    assert scale == 2
    assert "SPAN" in arch
    with torch.no_grad():
        y_loaded = loaded(x)
    assert torch.allclose(y_eval, y_loaded, atol=1e-4)


def test_srvgg_compact_and_ultracompact_autodetect(tmp_path) -> None:
    torch.manual_seed(7)
    for num_conv, expected_tier in ((8, "UltraCompact"), (16, "Compact")):
        m = SRVGGNetCompact(num_in_ch=3, num_out_ch=3, num_feat=16, num_conv=num_conv, upscale=2, act_type="prelu")
        ckpt = tmp_path / f"test_{expected_tier}.pth"
        torch.save(m.state_dict(), ckpt)
        loaded, arch, scale = load_vsr_model(ckpt, torch.device("cpu"))
        assert scale == 2
        assert expected_tier in arch
        y = loaded(torch.rand((1, 3, 12, 16)))
        assert y.shape == (1, 3, 24, 32)


def test_rife_autodetect_and_scene_cut_guard(tmp_path) -> None:
    torch.manual_seed(99)
    # Build tiny RIFE-v4.22-lite-compatible state_dict (4 blocks) with DDP 'module.' prefix
    rife = RifeIFNet(head_hidden=16, head_out=4, block_channels=(32, 24, 16, 16), base_scales=(8.0, 4.0, 2.0, 1.0))
    ckpt = tmp_path / "rife_v4.22_lite_test.pkl"
    prefixed = {f"module.{k}": v for k, v in rife.state_dict().items()}
    torch.save(prefixed, ckpt)

    loaded, arch = load_rife_model(ckpt, torch.device("cpu"))
    assert "RIFE-v4.22-lite" in arch

    enh = VideoEnhancer(torch.device("cpu"), tmp_path, use_cuda_graph=False)
    enh.register_rife_model(loaded, arch=arch)

    # 1. Smooth slight motion: diff well below 0.18 -> invokes optical flow
    f0 = torch.full((3, 64, 96), 0.25, dtype=torch.float32)
    f0[:, 16:48, 20:44] = 0.85
    f1 = torch.full((3, 64, 96), 0.25, dtype=torch.float32)
    f1[:, 16:48, 24:48] = 0.85
    is_cut_smooth, diff_smooth = detect_scene_cut(f0, f1, threshold=DEFAULT_SCENE_CUT_THRESHOLD)
    assert is_cut_smooth is False
    assert diff_smooth < DEFAULT_SCENE_CUT_THRESHOLD

    mid_smooth, cut_flag, _ = enh.interpolate_gpu(f0, f1, timestep=0.5, flow_scale=1.0)
    assert cut_flag is False
    assert mid_smooth.shape == f0.shape

    # 2. Hard scene cut (dark blue scene -> bright orange scene): diff > 0.18 -> MUST bypass optical flow
    cut_a = torch.zeros((3, 64, 96), dtype=torch.float32)
    cut_a[2] = 0.15
    cut_b = torch.zeros((3, 64, 96), dtype=torch.float32)
    cut_b[0] = 0.95
    cut_b[1] = 0.70
    diff_cut = compute_scene_cut_diff(cut_a, cut_b)
    assert diff_cut > DEFAULT_SCENE_CUT_THRESHOLD

    mid_cut, cut_flag_2, diff_out = enh.interpolate_gpu(cut_a, cut_b, timestep=0.5)
    assert cut_flag_2 is True
    assert diff_out > DEFAULT_SCENE_CUT_THRESHOLD
    # Zero optical-flow blending: exact identity copy of curr frame
    assert torch.equal(mid_cut, cut_b)

    mid_cut_prev, cut_flag_3, _ = enh.interpolate_gpu(cut_a, cut_b, timestep=0.25)
    assert cut_flag_3 is True
    assert torch.equal(mid_cut_prev, cut_a)

    # 3. SBS batched eye interpolation preserves exact (3, H, 2W) shape & zero cross-cut bleed
    sbs_a = torch.cat((cut_a, cut_a), dim=-1)
    sbs_b = torch.cat((cut_b, cut_b), dim=-1)
    mid_sbs, sbs_cut, _ = enh.interpolate_sbs_gpu(sbs_a, sbs_b)
    assert sbs_cut is True
    assert torch.equal(mid_sbs, sbs_b)


def test_guided_depth_upsample_preserves_edges_and_bounds() -> None:
    depth = torch.zeros((1, 1, 32, 48), dtype=torch.float32)
    depth[:, :, :, 24:] = 0.9
    hr_rgb = torch.zeros((3, 64, 96), dtype=torch.float32)
    hr_rgb[:, :, 48:] = 1.0

    refined = guided_depth_upsample(depth, hr_rgb, out_size=(32, 48))
    assert refined.shape == (1, 1, 32, 48)
    assert float(refined.min()) >= 0.0
    assert float(refined.max()) <= 1.0
    # Left background remains low, right foreground remains high (sharp step preserved)
    assert float(refined[0, 0, 16, 10]) < 0.05
    assert float(refined[0, 0, 16, 38]) > 0.85


def test_rife_resconv_fusion_exact_equivalence() -> None:
    torch.manual_seed(123)
    rife_unfused = RifeIFNet(head_hidden=16, head_out=4, block_channels=(16, 16, 16, 16), base_scales=(8.0, 4.0, 2.0, 1.0)).eval()
    rife_fused = RifeIFNet(head_hidden=16, head_out=4, block_channels=(16, 16, 16, 16), base_scales=(8.0, 4.0, 2.0, 1.0)).eval()
    rife_fused.load_state_dict(rife_unfused.state_dict(), strict=True)
    rife_fused.fuse_for_inference()

    x0 = torch.rand((1, 3, 64, 64), dtype=torch.float32)
    x1 = torch.rand((1, 3, 64, 64), dtype=torch.float32)
    with torch.no_grad():
        y0 = rife_unfused(x0, x1, timestep=0.5, flow_scale=1.0)
        y1 = rife_fused(x0, x1, timestep=0.5, flow_scale=1.0)
    assert torch.allclose(y0, y1, atol=1e-4), f"max_diff={(y0 - y1).abs().max().item()}"


def test_server_api_exposes_enhancer_health_and_params(tmp_path, sample_mp4) -> None:
    from fastapi.testclient import TestClient

    from stereo_server.config import ServerConfig
    from stereo_server.encoders import EncoderCapabilities, EncoderSpec
    from stereo_server.server import create_app
    from .conftest import StubDepthEngine, StubEngineRegistry, StubStereoWarper

    span_ckpt = tmp_path / "2xLiveActionV1_SPAN_test.pth"
    torch.save(SPAN(feature_channels=8, upscale=2, norm=False).state_dict(), span_ckpt)
    rife_ckpt = tmp_path / "rife_v4.22_lite_test.pkl"
    torch.save(RifeIFNet(head_hidden=16, head_out=4, block_channels=(16, 16, 16, 16)).state_dict(), rife_ckpt)

    cfg = ServerConfig(
        host="127.0.0.1",
        port=9979,
        allow_local_dirs=(sample_mp4.parent,),
        weights_dir=tmp_path,
        eye_width=64,
        eye_height=64,
        use_cuda_graph=False,
        enable_enhancer=True,
    )
    spec = EncoderSpec(
        logical_codec="h264",
        libav_name="libx264",
        hardware=False,
        bit_rate=4_000_000,
        options={"preset": "ultrafast", "tune": "zerolatency", "g": "12", "bf": "0"},
    )
    caps = EncoderCapabilities(default_codec="h264", supported_codecs=("h264",), selected={"h264": spec})
    reg = StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)})
    app = create_app(cfg, registry=reg, warper=StubStereoWarper(ready=True), encoders=caps)
    with TestClient(app) as client:
        h = client.get("/health")
        assert h.status_code == 200
        hdata = h.json()
        assert hdata["features"]["vsr"] is True
        assert hdata["features"]["vfi"] is True
        assert "live_action" in hdata["enhancer"]["vsr_modes"]
        assert "rife_2x" in hdata["enhancer"]["vfi_modes"]

        start = client.post(
            "/session/start",
            json={
                "url": str(sample_mp4),
                "engine": "ultimate_dav2",
                "vsrMode": "live_action",
                "vfiMode": "rife_2x",
            },
        )
        assert start.status_code == 200, start.text
        sdata = start.json()
        assert sdata["vsrMode"] == "live_action"
        assert sdata["vfiMode"] == "rife_2x"
        assert sdata["outFps"] == round(sdata["srcFps"] * 2.0, 3)

        upd = client.post(
            f"/session/{sdata['sessionId']}/params",
            json={"vsrMode": "off", "vfiMode": "off"},
        )
        assert upd.status_code == 200
        assert upd.json()["vsrMode"] == "off"
        assert upd.json()["vfiMode"] == "off"

        client.post("/session/stop", json={"sessionId": sdata["sessionId"]})


def test_non_16_9_aspect_depth_alignment_for_pillarbox_and_letterbox() -> None:
    from stereo_server.pipeline import _PipelineRun

    # Case 1: 4:3 anime (960x720) into 1920x1080 eye -> pillarboxes at x < 0.125 and x > 0.875
    rgb_43 = torch.ones((3, 720, 960), dtype=torch.float32)
    depth_43 = torch.ones((1, 1, 108, 192), dtype=torch.float32)
    rgb_fit = _PipelineRun._fit_eye_gpu(rgb_43, 1080, 1920)
    depth_fit = _PipelineRun._fit_depth_to_eye_aspect_gpu(depth_43, 960, 720, 1920, 1080)
    assert float(rgb_fit[:, 540, 10].max()) == 0.0
    assert float(depth_fit[0, 0, 54, 1]) == 0.0
    assert float(depth_fit[0, 0, 54, 190]) == 0.0
    assert float(depth_fit[0, 0, 54, 96]) > 0.99
    # Active boundary aligns at 0.125 * 192 = 24
    assert float(depth_fit[0, 0, 54, 22]) == 0.0
    assert float(depth_fit[0, 0, 54, 25]) > 0.99

    # Case 2: 2.39:1 cinema (1280x536) into 1920x1080 eye -> letterboxes at top & bottom ~12.8%
    rgb_239 = torch.ones((3, 536, 1280), dtype=torch.float32)
    depth_239 = torch.ones((1, 1, 108, 192), dtype=torch.float32)
    rgb_fit2 = _PipelineRun._fit_eye_gpu(rgb_239, 1080, 1920)
    depth_fit2 = _PipelineRun._fit_depth_to_eye_aspect_gpu(depth_239, 1280, 536, 1920, 1080)
    assert float(rgb_fit2[:, 10, 960].max()) == 0.0
    assert float(depth_fit2[0, 0, 5, 96]) == 0.0
    assert float(depth_fit2[0, 0, 102, 96]) == 0.0
    assert float(depth_fit2[0, 0, 54, 96]) > 0.99


def test_end_to_end_vsr_vfi_mpegts_stream_demux_and_monotonic_pts(tmp_path) -> None:
    import io
    import av
    from fastapi.testclient import TestClient

    from stereo_server.config import ServerConfig
    from stereo_server.encoders import EncoderCapabilities, EncoderSpec
    from stereo_server.server import create_app
    from .conftest import StubDepthEngine, StubEngineRegistry, StubStereoWarper, make_synthetic_av_mp4

    # 128x72 LR source (smaller than 160x90 eye -> triggers native LR decode + SPAN 2x + RIFE 2x)
    src_mp4 = make_synthetic_av_mp4(tmp_path / "lr_clip.mp4", width=128, height=72, fps=24, duration_s=0.5, with_audio=False)
    span_ckpt = tmp_path / "2xLiveActionV1_SPAN_test.pth"
    torch.save(SPAN(feature_channels=8, upscale=2, norm=False).state_dict(), span_ckpt)
    rife_ckpt = tmp_path / "rife_v4.22_lite_test.pkl"
    torch.save(RifeIFNet(head_hidden=16, head_out=4, block_channels=(16, 16, 16, 16)).state_dict(), rife_ckpt)

    cfg = ServerConfig(
        host="127.0.0.1",
        port=9979,
        allow_local_dirs=(tmp_path,),
        weights_dir=tmp_path,
        eye_width=160,
        eye_height=90,
        use_cuda_graph=False,
        enable_enhancer=True,
    )
    spec = EncoderSpec(
        logical_codec="h264",
        libav_name="libx264",
        hardware=False,
        bit_rate=2_000_000,
        options={"preset": "ultrafast", "tune": "zerolatency", "g": "12", "bf": "0"},
    )
    caps = EncoderCapabilities(default_codec="h264", supported_codecs=("h264",), selected={"h264": spec})
    reg = StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)})
    app = create_app(cfg, registry=reg, warper=StubStereoWarper(ready=True), encoders=caps)

    with TestClient(app) as client:
        start = client.post(
            "/session/start",
            json={
                "url": str(src_mp4),
                "engine": "ultimate_dav2",
                "vsrMode": "live_action",
                "vfiMode": "rife_2x",
            },
        )
        assert start.status_code == 200, start.text
        sdata = start.json()
        resp = client.get(sdata["streamPath"])
        assert resp.status_code == 200
        ts_bytes = resp.content
        assert len(ts_bytes) > 4096

        pts_list: list[int] = []
        with av.open(io.BytesIO(ts_bytes), format="mpegts") as container:
            v_stream = container.streams.video[0]
            assert v_stream.width == 320
            assert v_stream.height == 90
            for frame in container.decode(video=0):
                assert frame.pts is not None
                pts_list.append(int(frame.pts))

        # 12 source frames @ 24fps -> ~23 frames with RIFE 2x (must be strictly monotonic PTS)
        assert len(pts_list) >= 20, f"Expected ~2x interpolated frames, got {len(pts_list)}"
        for i in range(1, len(pts_list)):
            assert pts_list[i] > pts_list[i - 1], f"Non-monotonic PTS at {i}: {pts_list[i-1]} -> {pts_list[i]}"
