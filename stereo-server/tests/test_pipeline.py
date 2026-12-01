# SPDX-License-Identifier: GPL-3.0-or-later
"""End-to-end tests for single/dual-demux A/V sync, atomic F2b lifecycle, F6b track validation, and F5b deadlines."""

from __future__ import annotations

import io
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import av
import numpy as np
import pytest

from stereo_server.config import ServerConfig
from stereo_server.egress import ControlledHttpClient, EgressError, EgressPolicy
from stereo_server.encoders import EncoderCapabilities, EncoderSpec
from stereo_server.pipeline import BoundedMediaQueue, PipelineError, SessionBusyError, SessionManager
from stereo_server.session_lifecycle import SessionDrainingError

from .conftest import (
    StubDepthEngine,
    StubEngineRegistry,
    StubStereoWarper,
    make_multi_track_audio_mp4,
    make_synthetic_audio_mp4,
    make_synthetic_av_mp4,
)


def _fast_h264_caps() -> EncoderCapabilities:
    spec = EncoderSpec(
        logical_codec="h264",
        libav_name="libx264",
        hardware=False,
        bit_rate=4_000_000,
        options={"preset": "ultrafast", "tune": "zerolatency", "g": "12", "bf": "0"},
    )
    return EncoderCapabilities(default_codec="h264", supported_codecs=("h264",), selected={"h264": spec})


def _make_manager(tmp_dir: Path, **cfg_overrides) -> SessionManager:
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(tmp_dir,),
        **cfg_overrides,
    )
    policy = EgressPolicy(cfg)
    http_client = ControlledHttpClient(policy)
    return SessionManager(cfg, StubEngineRegistry(), StubStereoWarper(), _fast_h264_caps(), policy, http_client)


def _decode_mpegts(raw_ts: bytes) -> dict:
    container = av.open(io.BytesIO(raw_ts), mode="r", format="mpegts")
    v_dts: list[int] = []
    a_dts: list[int] = []
    v_frames = 0
    a_samples = 0
    v_width = 0
    v_height = 0
    pcm_chunks: list[np.ndarray] = []

    for pkt in container.demux():
        if pkt.dts is None:
            continue
        if pkt.stream.type == "video":
            v_dts.append(pkt.dts)
            for fr in pkt.decode():
                v_frames += 1
                v_width, v_height = fr.width, fr.height
        elif pkt.stream.type == "audio":
            a_dts.append(pkt.dts)
            for fr in pkt.decode():
                a_samples += fr.samples
                pcm_chunks.append(fr.to_ndarray().astype(np.float32))
    for st in container.streams.video:
        for fr in st.decode(None):
            v_frames += 1
            v_width, v_height = fr.width, fr.height
    for st in container.streams.audio:
        for fr in st.decode(None):
            a_samples += fr.samples
            pcm_chunks.append(fr.to_ndarray().astype(np.float32))
    container.close()
    pcm = np.concatenate(pcm_chunks, axis=1) if pcm_chunks else np.zeros((2, 0), dtype=np.float32)
    return {
        "v_frames": v_frames,
        "a_samples": a_samples,
        "v_dts": v_dts,
        "a_dts": a_dts,
        "v_width": v_width,
        "v_height": v_height,
        "pcm": pcm,
    }


def _dominant_freq_hz(pcm: np.ndarray, sample_rate: int = 48000) -> float:
    sig = pcm[0] if pcm.ndim == 2 else pcm
    if len(sig) < 4096:
        return 0.0
    # Use middle window to avoid AAC priming/trailing ramp
    start = min(len(sig) // 4, max(0, len(sig) - 16384))
    seg = sig[start : start + min(16384, len(sig) - start)]
    win = seg * np.hanning(len(seg))
    spec = np.abs(np.fft.rfft(win))
    freqs = np.fft.rfftfreq(len(win), d=1.0 / sample_rate)
    idx = int(np.argmax(spec[1:]) + 1)
    return float(freqs[idx])


def test_single_demux_clean_eof_monotonic_dts_and_full_audio(sample_mp4: Path) -> None:
    mgr = _make_manager(sample_mp4.parent)
    try:
        sess, fallback = mgr.start_session(url=str(sample_mp4), codec="h264")
        assert not fallback
        assert sess.has_audio is True
        assert sess.audio_tracks == 1

        run = sess.resolve_stream_run(1)
        raw_ts = b"".join(sess.iter_ts_chunks(run))
        assert len(raw_ts) > 10_000
        assert raw_ts[0] == 0x47

        stats = _decode_mpegts(raw_ts)
        assert stats["v_frames"] >= 46
        assert stats["v_width"] == 640
        assert stats["v_height"] == 180
        assert stats["a_samples"] >= 90_000
        assert all(b >= a for a, b in zip(stats["v_dts"], stats["v_dts"][1:]))
        assert all(b >= a for a, b in zip(stats["a_dts"], stats["a_dts"][1:]))
    finally:
        mgr.shutdown()


def test_rapid_consecutive_seeks_isolate_generations_and_deliver_clean_stream(sample_mp4: Path) -> None:
    mgr = _make_manager(sample_mp4.parent)
    try:
        sess, _ = mgr.start_session(url=str(sample_mp4), codec="h264")
        g2 = sess.seek(500)
        g3 = sess.seek(1000)
        g4 = sess.seek(700)
        assert (g2, g3, g4) == (2, 3, 4)

        with pytest.raises(ValueError, match="Stale"):
            sess.resolve_stream_run(2)

        run = sess.resolve_stream_run(4)
        raw_ts = b"".join(sess.iter_ts_chunks(run))
        stats = _decode_mpegts(raw_ts)
        assert 24 <= stats["v_frames"] <= 36
        assert stats["a_samples"] >= 50_000
        assert all(b >= a for a, b in zip(stats["v_dts"], stats["v_dts"][1:]))
        assert all(b >= a for a, b in zip(stats["a_dts"], stats["a_dts"][1:]))
    finally:
        mgr.shutdown()


def test_idle_reaper_reaps_unclaimed_and_disconnected_sessions(sample_mp4: Path) -> None:
    mgr = _make_manager(
        sample_mp4.parent,
        unclaimed_timeout_s=2.0,
        disconnect_grace_s=0.5,
        idle_timeout_s=3.0,
    )
    try:
        sess, _ = mgr.start_session(url=str(sample_mp4), codec="h264")
        assert mgr.active_count() == 1
        reaped = mgr.reap_idle_once(now=time.monotonic() + 3.0)
        assert reaped == [sess.session_id]
        assert mgr.active_count() == 0

        sess2, _ = mgr.start_session(url=str(sample_mp4), codec="h264")
        run2 = sess2.resolve_stream_run(1)
        it = sess2.iter_ts_chunks(run2)
        first_chunk = next(it)
        assert len(first_chunk) > 0
        it.close()

        reaped2 = mgr.reap_idle_once(now=time.monotonic() + 1.0)
        assert reaped2 == [sess2.session_id]
        assert mgr.active_count() == 0
    finally:
        mgr.shutdown()


def test_bounded_media_queue_enforces_bytes_and_duration_and_preserves_eof() -> None:
    q = BoundedMediaQueue(max_bytes=1024, max_duration_s=2.0)
    assert q.put("a", size_bytes=600, pts_s=0.0, timeout_s=0.05)
    assert q.put("b", size_bytes=600, pts_s=0.5, timeout_s=0.05) is False
    assert q.put("c", size_bytes=100, pts_s=2.5, timeout_s=0.05) is False

    q.finish()
    assert q.get(timeout_s=0.05) == ("item", "a")
    assert q.get(timeout_s=0.05) == ("eof", None)


def test_f3_dual_stream_dash_preserves_forward_pts_gap_with_silence_and_recovers_tone(tmp_path: Path) -> None:
    video_mp4 = make_synthetic_av_mp4(tmp_path / "video_only.mp4", duration_s=3.0, with_audio=False)
    audio_mp4 = make_synthetic_audio_mp4(
        tmp_path / "audio_gap.mp4",
        duration_s=2.0,
        freq_hz=440.0,
        gap_at_s=0.8,
        gap_duration_s=1.0,
    )
    mgr = _make_manager(tmp_path)
    try:
        sess, _ = mgr.start_session(url=str(video_mp4), audio_url=str(audio_mp4), codec="h264")
        assert sess.has_audio is True
        assert sess.separate_audio_accepted is True
        run = sess.resolve_stream_run(1)
        raw_ts = b"".join(sess.iter_ts_chunks(run))
        assert len(raw_ts) > 10_000

        stats = _decode_mpegts(raw_ts)
        assert all(b >= a for a, b in zip(stats["v_dts"], stats["v_dts"][1:]))
        assert all(b >= a for a, b in zip(stats["a_dts"], stats["a_dts"][1:]))
        pcm = stats["pcm"]
        total_s = pcm.shape[1] / 48000.0
        assert total_s >= 2.8

        rms_before = float(np.sqrt(np.mean(pcm[:, int(0.2 * 48000) : int(0.6 * 48000)] ** 2)))
        rms_gap = float(np.sqrt(np.mean(pcm[:, int(1.0 * 48000) : int(1.6 * 48000)] ** 2)))
        rms_after = float(np.sqrt(np.mean(pcm[:, int(2.0 * 48000) : int(2.6 * 48000)] ** 2)))
        assert rms_before > 0.05
        assert rms_gap < 0.005
        assert rms_after > 0.05
    finally:
        mgr.shutdown()


def test_f2_concurrent_seek_vs_stop_never_resurrects_and_closes_both_proxies(tmp_path: Path) -> None:
    video_mp4 = make_synthetic_av_mp4(tmp_path / "v.mp4", duration_s=2.0, with_audio=False)
    audio_mp4 = make_synthetic_audio_mp4(tmp_path / "a.mp4", duration_s=2.0)
    mgr = _make_manager(tmp_path)
    try:
        sess, _ = mgr.start_session(url=str(video_mp4), audio_url=str(audio_mp4), codec="h264")
        sid = sess.session_id

        proxies_ready = threading.Event()
        created_proxies: list = []
        orig_prepare = sess._prepare_verified_proxies

        def _hooked_prepare():
            prep = orig_prepare()
            created_proxies.extend([prep.video_proxy, prep.audio_proxy])
            proxies_ready.set()
            sess._session_cancel.event.wait(timeout=3.0)
            return prep

        sess._prepare_verified_proxies = _hooked_prepare  # type: ignore[method-assign]
        seek_exc: list[BaseException] = []

        def _do_seek():
            try:
                sess.seek(500)
            except BaseException as exc:
                seek_exc.append(exc)

        t_seek = threading.Thread(target=_do_seek, daemon=True)
        t_seek.start()
        assert proxies_ready.wait(timeout=3.0)

        stopped, reason = mgr.stop_session(sid, generation=1)
        assert stopped is True and reason is None
        assert mgr.active_count() == 0
        assert len(created_proxies) == 2
        for p in created_proxies:
            assert p.is_closed_cleanly

        t_seek.join(timeout=3.0)
        assert not t_seek.is_alive()
        assert seek_exc and isinstance(seek_exc[0], LookupError)
        assert sess._run is None
    finally:
        mgr.shutdown()


def test_f2b_atomic_reaper_vs_seek_both_interleaving_orders(tmp_path: Path) -> None:
    """F2b bidirectional concurrency test:
    - Order A: seek enters preparation first -> atomic try_claim_idle_reap sees TRANSITIONING and does NOT kill seek.
    - Order B: reaper claims idle reap first -> concurrent seek immediately fails with LookupError and never resurrects.
    """
    mp4_bytes = make_synthetic_av_mp4(tmp_path / "clip.mp4", duration_s=1.2, with_audio=True).read_bytes()
    probe_entered = threading.Event()
    release_probe = threading.Event()
    phase = {"seek": False}

    class _RangeHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):
            return

        def do_GET(self):
            if phase["seek"] and self.headers.get("Range") == "bytes=0-1023":
                probe_entered.set()
                release_probe.wait(timeout=3.0)
            rng = self.headers.get("Range")
            if rng and rng.startswith("bytes="):
                s_s, e_s = rng[6:].split("-", 1)
                start = int(s_s)
                end = min(int(e_s) if e_s else len(mp4_bytes) - 1, len(mp4_bytes) - 1)
                chunk = mp4_bytes[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Type", "video/mp4")
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(mp4_bytes)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)
                return
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Content-Length", str(len(mp4_bytes)))
            self.end_headers()
            self.wfile.write(mp4_bytes)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), _RangeHandler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_origins=(f"http://127.0.0.1:{port}",),
        allow_ports=frozenset({80, 443, port}),
        disconnect_grace_s=0.5,
    )
    policy = EgressPolicy(cfg, local_ips=frozenset({"127.0.0.1"}))
    mgr = SessionManager(cfg, StubEngineRegistry(), StubStereoWarper(), _fast_h264_caps(), policy, ControlledHttpClient(policy))
    try:
        # Order A: G1 completes -> seek enters probe -> reaper runs with future clock -> MUST NOT kill seek!
        sess_a, _ = mgr.start_session(
            url=f"http://127.0.0.1:{port}/a.mp4",
            backup_urls=[f"http://127.0.0.1:{port}/b.mp4"],
            codec="h264",
        )
        _ = b"".join(sess_a.iter_ts_chunks(sess_a.resolve_stream_run(1)))
        phase["seek"] = True
        seek_res: list[int] = []
        t_a = threading.Thread(target=lambda: seek_res.append(sess_a.seek(400)), daemon=True)
        t_a.start()
        assert probe_entered.wait(timeout=3.0)
        assert mgr.reap_idle_once(now=time.monotonic() + 30.0) == []
        release_probe.set()
        t_a.join(timeout=5.0)
        assert seek_res == [2]
        assert mgr.active_count() == 1
        mgr.stop_session(sess_a.session_id)
        assert mgr.active_count() == 0

        # Order B: G1 completes -> reaper atomically claims DRAINING first -> concurrent seek MUST fail, never resurrect!
        phase["seek"] = False
        sess_b, _ = mgr.start_session(url=f"http://127.0.0.1:{port}/a.mp4", codec="h264")
        _ = b"".join(sess_b.iter_ts_chunks(sess_b.resolve_stream_run(1)))

        claimed_ev = threading.Event()
        release_teardown = threading.Event()
        orig_stop = sess_b.stop

        def _paused_stop(*args, **kwargs):
            claimed_ev.set()
            release_teardown.wait(timeout=3.0)
            return orig_stop(*args, **kwargs)

        sess_b.stop = _paused_stop  # type: ignore[method-assign]
        reaped_box: list[list[str]] = []
        t_reap = threading.Thread(
            target=lambda: reaped_box.append(mgr.reap_idle_once(now=time.monotonic() + 30.0)),
            daemon=True,
        )
        t_reap.start()
        assert claimed_ev.wait(timeout=3.0)

        # Session was atomically claimed by reaper -> seek MUST raise LookupError immediately!
        with pytest.raises(LookupError):
            sess_b.seek(400)

        release_teardown.set()
        t_reap.join(timeout=3.0)
        assert reaped_box == [[sess_b.session_id]]
        assert mgr.active_count() == 0
        assert sess_b._run is None
    finally:
        release_probe.set()
        mgr.shutdown()
        srv.shutdown()
        srv.server_close()


def test_f2b_slow_worker_teardown_holds_slot_and_blocks_overlapping_seek(sample_mp4: Path) -> None:
    """Honest teardown barrier: slow worker past stop_join_timeout_s returns session_draining on stop/seek and holds slot."""

    class _SlowWorkerEngine(StubDepthEngine):
        def __init__(self) -> None:
            super().__init__()
            self.entered = threading.Event()
            self.release = threading.Event()

        def infer(self, rgb_chw):
            self.entered.set()
            self.release.wait(timeout=5.0)
            return super().infer(rgb_chw)

    # 1. stop_session timeout branch
    eng1 = _SlowWorkerEngine()
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(sample_mp4.parent,),
        stop_join_timeout_s=0.15,
    )
    policy = EgressPolicy(cfg)
    mgr1 = SessionManager(
        cfg,
        StubEngineRegistry({"ultimate_dav2": eng1}),
        StubStereoWarper(),
        _fast_h264_caps(),
        policy,
        ControlledHttpClient(policy),
    )
    try:
        sess1, _ = mgr1.start_session(url=str(sample_mp4), codec="h264")
        assert eng1.entered.wait(timeout=3.0)

        stopped, reason = mgr1.stop_session(sess1.session_id)
        assert stopped is False
        assert reason == "session_draining"
        assert mgr1.active_count() == 1
        with pytest.raises(SessionBusyError):
            mgr1.start_session(url=str(sample_mp4), codec="h264")

        # Release stuck worker -> background drainer auto-releases slot
        eng1.release.set()
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline and mgr1.active_count() > 0:
            time.sleep(0.05)
        assert mgr1.active_count() == 0
    finally:
        eng1.release.set()
        mgr1.shutdown()

    # 2. seek timeout branch: old_run stuck -> MUST raise SessionDrainingError (never overlap gen 2!)
    eng2 = _SlowWorkerEngine()
    mgr2 = SessionManager(
        cfg,
        StubEngineRegistry({"ultimate_dav2": eng2}),
        StubStereoWarper(),
        _fast_h264_caps(),
        policy,
        ControlledHttpClient(policy),
    )
    try:
        sess2, _ = mgr2.start_session(url=str(sample_mp4), codec="h264")
        assert eng2.entered.wait(timeout=3.0)
        with pytest.raises(SessionDrainingError):
            sess2.seek(400)
        assert sess2.generation == 1  # Never incremented or started overlapping generation 2!
        assert mgr2.active_count() == 1

        eng2.release.set()
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline and mgr2.active_count() > 0:
            time.sleep(0.05)
        assert mgr2.active_count() == 0
    finally:
        eng2.release.set()
        mgr2.shutdown()


def test_f5b_html_206_primary_fails_over_to_valid_mp4_backup(tmp_path: Path) -> None:
    mp4_bytes = make_synthetic_av_mp4(tmp_path / "good.mp4", duration_s=1.2, with_audio=True).read_bytes()
    html_bytes = b"<html><body><h1>403 Forbidden Expired Link</h1>" + b"X" * 2048 + b"</body></html>"
    hits = {"html": 0, "good": 0}

    class _Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):
            return

        def do_GET(self):
            data = html_bytes if self.path == "/bad.mp4" else mp4_bytes
            ctype = "text/html" if self.path == "/bad.mp4" else "video/mp4"
            hits["html" if self.path == "/bad.mp4" else "good"] += 1
            rng = self.headers.get("Range")
            if rng and rng.startswith("bytes="):
                s_s, e_s = rng[6:].split("-", 1)
                start = int(s_s)
                end = min(int(e_s) if e_s else len(data) - 1, len(data) - 1)
                chunk = data[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(data)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)
                return
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_origins=(f"http://127.0.0.1:{port}",),
        allow_ports=frozenset({80, 443, port}),
    )
    policy = EgressPolicy(cfg, local_ips=frozenset({"127.0.0.1"}))
    mgr = SessionManager(cfg, StubEngineRegistry(), StubStereoWarper(), _fast_h264_caps(), policy, ControlledHttpClient(policy))
    try:
        sess, _ = mgr.start_session(
            url=f"http://127.0.0.1:{port}/bad.mp4",
            backup_urls=[f"http://127.0.0.1:{port}/good.mp4"],
            codec="h264",
        )
        assert hits["html"] >= 1
        assert hits["good"] >= 1
        raw_ts = b"".join(sess.iter_ts_chunks(sess.resolve_stream_run(1)))
        stats = _decode_mpegts(raw_ts)
        assert stats["v_frames"] >= 24
        assert stats["a_samples"] >= 45_000
    finally:
        mgr.shutdown()
        srv.shutdown()
        srv.server_close()


def test_f5b_absolute_preparation_deadline_caps_three_slow_pyav_candidates(tmp_path: Path) -> None:
    """3 candidates pass fast 0-1023 probe immediately, then stall/drip during PyAV full read.
    Total start_session wall-clock time MUST stay strictly bounded by exact egress_timeout_s (2.0s).
    """
    stop_srv = threading.Event()

    class _SlowPyAvHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):
            return

        def do_GET(self):
            rng = self.headers.get("Range")
            if rng == "bytes=0-1023":
                payload = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 1012
                self.send_response(206)
                self.send_header("Content-Type", "video/mp4")
                self.send_header("Content-Range", "bytes 0-1023/100000")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            # Full PyAV read stalls longer than egress_timeout_s (2.0s)
            stop_srv.wait(timeout=10.0)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), _SlowPyAvHandler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_origins=(f"http://127.0.0.1:{port}",),
        allow_ports=frozenset({80, 443, port}),
        egress_timeout_s=2.0,
    )
    policy = EgressPolicy(cfg, local_ips=frozenset({"127.0.0.1"}))
    mgr = SessionManager(cfg, StubEngineRegistry(), StubStereoWarper(), _fast_h264_caps(), policy, ControlledHttpClient(policy))
    try:
        t0 = time.monotonic()
        with pytest.raises(EgressError) as exc_info:
            mgr.start_session(
                url=f"http://127.0.0.1:{port}/c1.mp4",
                backup_urls=[
                    f"http://127.0.0.1:{port}/c2.mp4",
                    f"http://127.0.0.1:{port}/c3.mp4",
                ],
                codec="h264",
            )
        elapsed = time.monotonic() - t0
        assert exc_info.value.status_code == 502
        assert exc_info.value.reason == "upstream_timeout"
        assert elapsed < 3.0, f"Preparation exceeded exact 2.0s deadline: {elapsed:.3f}s"
        assert mgr.active_count() == 0
    finally:
        stop_srv.set()
        mgr.shutdown()
        srv.shutdown()
        srv.server_close()


def test_f6b_explicit_audio_track_index_rejects_fewer_track_backup_and_selects_matching_backup(tmp_path: Path) -> None:
    """F6b real PyAV + FFT check:
    - Request audioTrackIndex=1 on dual-track (440Hz / 880Hz) primary -> G1 emits ~880Hz.
    - Primary 403s -> single-track 440Hz backup MUST BE REJECTED (never silently downgraded to 440Hz track 0!).
    - When a 2-track (440Hz / 1320Hz) second backup exists -> skips 1-track backup and emits ~1320Hz!
    """
    video_only_bytes = make_synthetic_av_mp4(tmp_path / "v.mp4", duration_s=1.5, with_audio=False).read_bytes()
    dual_primary = make_multi_track_audio_mp4(tmp_path / "a_dual_primary.mp4", freqs_hz=(440.0, 880.0), duration_s=1.5).read_bytes()
    single_440 = make_multi_track_audio_mp4(tmp_path / "a_single_440.mp4", freqs_hz=(440.0,), duration_s=1.5).read_bytes()
    dual_backup = make_multi_track_audio_mp4(tmp_path / "a_dual_backup.mp4", freqs_hz=(440.0, 1320.0), duration_s=1.5).read_bytes()
    fail_primary = {"on": False}

    class _Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):
            return

        def do_GET(self):
            if self.path == "/a_primary.mp4" and fail_primary["on"]:
                self.send_response(403)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            mapping = {
                "/v.mp4": video_only_bytes,
                "/a_primary.mp4": dual_primary,
                "/a_single.mp4": single_440,
                "/a_dual_backup.mp4": dual_backup,
            }
            data = mapping.get(self.path)
            if data is None:
                self.send_error(404)
                return
            rng = self.headers.get("Range")
            if rng and rng.startswith("bytes="):
                s_s, e_s = rng[6:].split("-", 1)
                start = int(s_s)
                end = min(int(e_s) if e_s else len(data) - 1, len(data) - 1)
                chunk = data[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Type", "video/mp4")
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(data)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)
                return
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_origins=(f"http://127.0.0.1:{port}",),
        allow_ports=frozenset({80, 443, port}),
    )
    policy = EgressPolicy(cfg, local_ips=frozenset({"127.0.0.1"}))
    mgr = SessionManager(cfg, StubEngineRegistry(), StubStereoWarper(), _fast_h264_caps(), policy, ControlledHttpClient(policy))
    try:
        # Case 1 (Negative): Primary 403 -> ONLY backup is single-track 440Hz -> seek MUST fail!
        sess1, _ = mgr.start_session(
            url=f"http://127.0.0.1:{port}/v.mp4",
            audio_url=f"http://127.0.0.1:{port}/a_primary.mp4",
            audio_backup_urls=[f"http://127.0.0.1:{port}/a_single.mp4"],
            audio_track_index=1,
            codec="h264",
        )
        assert sess1.separate_audio_accepted is True
        assert sess1.effective_audio_track_index() == 1
        g1_stats = _decode_mpegts(b"".join(sess1.iter_ts_chunks(sess1.resolve_stream_run(1))))
        g1_freq = _dominant_freq_hz(g1_stats["pcm"])
        assert abs(g1_freq - 880.0) < 25.0, f"Expected G1 ~880Hz track 1, got {g1_freq:.1f}Hz"

        fail_primary["on"] = True
        with pytest.raises(PipelineError):
            sess1.seek(300)
        mgr.stop_session(sess1.session_id)

        # Case 2 (Positive): Backup #1 is single-track 440Hz (rejected), Backup #2 is dual-track (440/1320Hz) -> emits ~1320Hz!
        fail_primary["on"] = False
        sess2, _ = mgr.start_session(
            url=f"http://127.0.0.1:{port}/v.mp4",
            audio_url=f"http://127.0.0.1:{port}/a_primary.mp4",
            audio_backup_urls=[
                f"http://127.0.0.1:{port}/a_single.mp4",
                f"http://127.0.0.1:{port}/a_dual_backup.mp4",
            ],
            audio_track_index=1,
            codec="h264",
        )
        fail_primary["on"] = True
        g2 = sess2.seek(300)
        assert g2 == 2
        assert sess2.separate_audio_accepted is True
        assert sess2.effective_audio_track_index() == 1
        g2_stats = _decode_mpegts(b"".join(sess2.iter_ts_chunks(sess2.resolve_stream_run(2))))
        g2_freq = _dominant_freq_hz(g2_stats["pcm"])
        assert abs(g2_freq - 1320.0) < 25.0, f"Expected G2 ~1320Hz track 1, got {g2_freq:.1f}Hz"
        mgr.stop_session(sess2.session_id)
    finally:
        mgr.shutdown()
        srv.shutdown()
        srv.server_close()


def test_f2_gpu_mutual_exclusion_and_slot_held_until_worker_exits(sample_mp4: Path) -> None:
    class _ConcurrencyCheckingEngine(StubDepthEngine):
        def __init__(self) -> None:
            super().__init__()
            self._lock = threading.Lock()
            self.in_flight = 0
            self.max_in_flight = 0
            self.first_infer_entered = threading.Event()
            self.block_first_infer = threading.Event()
            self._first = True

        def infer(self, rgb_chw):
            with self._lock:
                self.in_flight += 1
                self.max_in_flight = max(self.max_in_flight, self.in_flight)
                do_block = self._first
                self._first = False
            try:
                if do_block:
                    self.first_infer_entered.set()
                    self.block_first_infer.wait(timeout=3.0)
                else:
                    time.sleep(0.01)
                return super().infer(rgb_chw)
            finally:
                with self._lock:
                    self.in_flight -= 1

    eng = _ConcurrencyCheckingEngine()
    cfg = ServerConfig(eye_width=320, eye_height=180, allow_local_dirs=(sample_mp4.parent,))
    policy = EgressPolicy(cfg)
    http_client = ControlledHttpClient(policy)
    mgr = SessionManager(
        cfg,
        StubEngineRegistry({"ultimate_dav2": eng}),
        StubStereoWarper(),
        _fast_h264_caps(),
        policy,
        http_client,
    )
    try:
        sess, _ = mgr.start_session(url=str(sample_mp4), codec="h264")
        assert eng.first_infer_entered.wait(timeout=3.0)

        stop_done = threading.Event()

        def _bg_stop():
            mgr.stop_session(sess.session_id)
            stop_done.set()

        t_stop = threading.Thread(target=_bg_stop, daemon=True)
        t_stop.start()
        time.sleep(0.05)

        with pytest.raises(SessionBusyError):
            mgr.start_session(url=str(sample_mp4), codec="h264")

        eng.block_first_infer.set()
        t_stop.join(timeout=3.0)
        assert stop_done.is_set()
        assert mgr.active_count() == 0

        sess2, _ = mgr.start_session(url=str(sample_mp4), codec="h264")
        orig_stop = sess2._run.stop
        reap_seen: list[list[str]] = []

        def _stop_with_reaper(*args, **kwargs):
            reap_seen.append(mgr.reap_idle_once())
            return orig_stop(*args, **kwargs)

        sess2._run.stop = _stop_with_reaper  # type: ignore[method-assign]
        g2 = sess2.seek(300)
        assert g2 == 2
        assert reap_seen == [[]]
        sess2.seek(600)
        mgr.stop_session(sess2.session_id)
        assert eng.max_in_flight == 1
    finally:
        eng.block_first_infer.set()
        mgr.shutdown()


def test_s1_media_proxy_imports_independently_in_fresh_interpreter() -> None:
    """Importing stereo_server.media_proxy before stereo_server.egress must not trigger a circular ImportError."""
    import subprocess
    import sys

    proc = subprocess.run(
        [
            sys.executable,
            "-B",
            "-c",
            "from stereo_server.media_proxy import LocalMediaProxy; "
            "from stereo_server.egress import EgressPolicy; "
            "print(LocalMediaProxy.__name__, EgressPolicy.__name__)",
        ],
        capture_output=True,
        text=True,
        timeout=15,
        check=False,
    )
    assert proc.returncode == 0, f"Fresh import failed: {proc.stderr}"
    assert "LocalMediaProxy EgressPolicy" in proc.stdout


def test_f5b_slow_dns_and_trickling_fast_probe_obey_exact_egress_timeout() -> None:
    """Preparation deadline must bound both slow DNS resolution and trickling fast-GET probes to egress_timeout_s."""
    import socket

    release_dns = threading.Event()

    def _slow_resolver(host: str, port: int):
        release_dns.wait(timeout=6.0)
        return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("93.184.216.34", port))]

    cfg = ServerConfig(eye_width=320, eye_height=180, egress_timeout_s=0.8)
    policy = EgressPolicy(cfg, resolver=_slow_resolver, local_ips=frozenset({"127.0.0.1"}))
    mgr = SessionManager(cfg, StubEngineRegistry(), StubStereoWarper(), _fast_h264_caps(), policy, ControlledHttpClient(policy))
    try:
        t0 = time.monotonic()
        with pytest.raises(EgressError) as exc_info:
            mgr.start_session(url="https://slow-dns.example.com/v.mp4", codec="h264")
        elapsed = time.monotonic() - t0
        assert exc_info.value.status_code == 502
        assert exc_info.value.reason == "upstream_timeout"
        assert elapsed < 1.8, f"Slow DNS blew past 0.8s egress_timeout_s: {elapsed:.3f}s"
    finally:
        release_dns.set()
        mgr.shutdown()

    # Now verify trickling fast-GET probe (steady 1-byte drips below 1024B threshold) obeys exact egress_timeout_s.
    stop_drip = threading.Event()

    class _DripHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):
            return

        def do_GET(self):
            self.send_response(206)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Content-Range", "bytes 0-1023/10000")
            self.send_header("Content-Length", "1024")
            self.end_headers()
            try:
                for _ in range(1024):
                    if stop_drip.wait(timeout=0.05):
                        break
                    self.wfile.write(b"x")
                    self.wfile.flush()
            except OSError:
                pass

    srv = ThreadingHTTPServer(("127.0.0.1", 0), _DripHandler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    cfg2 = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_origins=(f"http://127.0.0.1:{port}",),
        allow_ports=frozenset({80, 443, port}),
        egress_timeout_s=0.8,
    )
    policy2 = EgressPolicy(cfg2, local_ips=frozenset({"127.0.0.1"}))
    mgr2 = SessionManager(cfg2, StubEngineRegistry(), StubStereoWarper(), _fast_h264_caps(), policy2, ControlledHttpClient(policy2))
    try:
        t0 = time.monotonic()
        with pytest.raises(EgressError) as exc_info:
            mgr2.start_session(
                url=f"http://127.0.0.1:{port}/a.mp4",
                backup_urls=[f"http://127.0.0.1:{port}/b.mp4"],
                codec="h264",
            )
        elapsed = time.monotonic() - t0
        assert exc_info.value.status_code == 502
        assert exc_info.value.reason == "upstream_timeout"
        assert elapsed < 2.0, f"Trickling fast probe blew past 0.8s deadline: {elapsed:.3f}s"
    finally:
        stop_drip.set()
        mgr2.shutdown()
        srv.shutdown()
        srv.server_close()


def test_f2b_failed_preparation_holds_slot_until_stuck_proxy_handler_exits(sample_mp4: Path) -> None:
    """When a preparation proxy's handler outlives close(), SessionManager must keep the slot held
    and reject new starts with SessionBusyError until the handler exits and background drainer releases it.
    """
    import socket

    import httpx

    handler_entered = threading.Event()
    release_handler = threading.Event()

    def _resolver(host: str, port: int):
        return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("93.184.216.34", port))]

    def _stuck_transport_factory(_target):
        def _handle(_request: httpx.Request) -> httpx.Response:
            handler_entered.set()
            release_handler.wait(timeout=8.0)
            return httpx.Response(502, content=b"")

        return httpx.MockTransport(_handle)

    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(sample_mp4.parent,),
        egress_timeout_s=0.4,
        stop_join_timeout_s=0.15,
    )
    policy = EgressPolicy(cfg, resolver=_resolver, local_ips=frozenset({"127.0.0.1"}))
    http_cli = ControlledHttpClient(policy, transport_factory=_stuck_transport_factory)
    mgr = SessionManager(cfg, StubEngineRegistry(), StubStereoWarper(), _fast_h264_caps(), policy, http_cli)
    try:
        with pytest.raises(EgressError):
            mgr.start_session(url="https://stuck-handler.example.com/v.mp4", codec="h264")
        assert handler_entered.is_set()
        # Slot MUST still be held while the discarded preparation proxy handler is alive!
        assert mgr.active_count() == 1
        with pytest.raises(SessionBusyError):
            mgr.start_session(url=str(sample_mp4), codec="h264")

        # Release the stuck transport -> handler exits -> background drainer auto-releases slot
        release_handler.set()
        deadline = time.monotonic() + 4.0
        while time.monotonic() < deadline and mgr.active_count() > 0:
            time.sleep(0.05)
        assert mgr.active_count() == 0
    finally:
        release_handler.set()
        mgr.shutdown()
