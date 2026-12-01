# SPDX-License-Identifier: GPL-3.0-or-later
"""Wire contract tests verifying S -> P compatibility with RemoteStereoContract.kt."""

from __future__ import annotations

import socket
import threading
import time
from pathlib import Path

import httpx
from fastapi.testclient import TestClient

from stereo_server.config import ServerConfig
from stereo_server.egress import ControlledHttpClient, EgressPolicy
from stereo_server.encoders import EncoderCapabilities, EncoderSpec
from stereo_server.server import create_app

from .conftest import (
    StubDepthEngine,
    StubEngineRegistry,
    StubStereoWarper,
    make_synthetic_audio_mp4,
    make_synthetic_av_mp4,
)


def _h264_caps() -> EncoderCapabilities:
    spec = EncoderSpec(
        logical_codec="h264",
        libav_name="libx264",
        hardware=False,
        bit_rate=4_000_000,
        options={"preset": "ultrafast", "tune": "zerolatency", "g": "12", "bf": "0"},
    )
    return EncoderCapabilities(default_codec="h264", supported_codecs=("h264",), selected={"h264": spec})


def test_health_reports_unavailable_when_no_ready_engine(sample_mp4: Path) -> None:
    reg = StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=False)})
    app = create_app(
        ServerConfig(allow_local_dirs=(sample_mp4.parent,)),
        registry=reg,
        warper=StubStereoWarper(ready=True),
        encoders=_h264_caps(),
    )
    with TestClient(app) as client:
        h = client.get("/health")
        assert h.status_code == 200
        data = h.json()
        assert data["ok"] is False
        assert data["default_engine"] is None
        assert data["error"] == "no_ready_engine"

        s = client.post("/session/start", json={"url": str(sample_mp4)})
        assert s.status_code == 503


def test_full_wire_contract_busy_rejection_fallback_params_seek_and_idempotent_stop(sample_mp4: Path) -> None:
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(sample_mp4.parent,),
    )
    reg = StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)})
    app = create_app(cfg, registry=reg, warper=StubStereoWarper(ready=True), encoders=_h264_caps())

    with TestClient(app) as client:
        h = client.get("/health").json()
        assert h["ok"] is True
        assert h["default_engine"] == "ultimate_dav2"
        assert h["default_codec"] == "h264"
        assert h["supported_codecs"] == ["h264"]
        assert h["params_contract"]["separation_at_1x"] == 0.01
        assert h["params_contract"]["separation_max"] == 0.05
        assert "ultimate_dav2" in h["engines"]
        assert h["engines"]["ultimate_dav2"]["ready"] is True

        r = client.post(
            "/session/start",
            json={"url": str(sample_mp4), "engine": "depth_pro_2_s", "multiplier": 2.0, "convergence": 0.25},
        )
        assert r.status_code == 200, r.text
        d = r.json()
        assert d["ok"] is True
        assert d["engine"] == "ultimate_dav2"
        assert d["engineFallback"] is True
        assert d["codec"] == "h264"
        assert d["generation"] == 1
        assert d["multiplier"] == 2.0
        assert d["separation"] == 0.02
        assert d["convergence"] == 0.25
        assert d["durationMs"] >= 1900
        sid = d["sessionId"]

        r_busy = client.post("/session/start", json={"url": str(sample_mp4)})
        assert r_busy.status_code == 409

        p = client.post(f"/session/{sid}/params", json={"multiplier": 3.0, "convergence": -0.5})
        assert p.status_code == 200
        assert p.json()["separation"] == 0.03

        sk = client.post(f"/session/{sid}/seek", json={"positionMs": 500})
        assert sk.status_code == 200
        assert sk.json()["generation"] == 2
        assert client.get(f"/stream/{sid}.ts?g=1").status_code == 409

        assert client.post("/session/stop", json={}).status_code == 422

        stale_stop = client.post("/session/stop", json={"sessionId": sid, "generation": 1})
        assert stale_stop.status_code == 200
        assert stale_stop.json()["stopped"] is False
        assert stale_stop.json()["reason"] == "generation_mismatch"

        good_stop = client.post("/session/stop", json={"sessionId": sid, "generation": 2})
        assert good_stop.status_code == 200 and good_stop.json()["stopped"] is True
        again_stop = client.post("/session/stop", json={"sessionId": sid})
        assert again_stop.status_code == 200 and again_stop.json()["stopped"] is False


def test_f6_separate_audio_accepted_and_structured_error_codes(tmp_path: Path) -> None:
    video_only = make_synthetic_av_mp4(tmp_path / "v.mp4", duration_s=1.5, with_audio=False)
    audio_only = make_synthetic_audio_mp4(tmp_path / "a.mp4", duration_s=1.5)
    muxed = make_synthetic_av_mp4(tmp_path / "muxed.mp4", duration_s=1.5, with_audio=True)

    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(tmp_path,),
    )
    app = create_app(
        cfg,
        registry=StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)}),
        warper=StubStereoWarper(ready=True),
        encoders=_h264_caps(),
    )
    with TestClient(app) as client:
        h = client.get("/health").json()
        assert h["features"]["dual_stream_dash"] is True
        assert h["features"]["cdn_failover"] is True
        assert h["features"]["separate_audio_confirmation"] is True

        r_dual = client.post(
            "/session/start",
            json={"url": str(video_only), "audioUrl": str(audio_only), "codec": "h264"},
        )
        assert r_dual.status_code == 200, r_dual.text
        d_dual = r_dual.json()
        assert d_dual["hasAudio"] is True
        assert d_dual["separateAudioAccepted"] is True
        sid_dual = d_dual["sessionId"]

        sk_dual = client.post(f"/session/{sid_dual}/seek", json={"positionMs": 400})
        assert sk_dual.status_code == 200
        assert sk_dual.json()["separateAudioAccepted"] is True

        r_busy = client.post("/session/start", json={"url": str(muxed)})
        assert r_busy.status_code == 409
        assert r_busy.headers.get("X-Stereo-Error-Code") == "server_busy"

        client.post("/session/stop", json={"sessionId": sid_dual})

        r_single = client.post("/session/start", json={"url": str(muxed), "codec": "h264"})
        assert r_single.status_code == 200
        d_single = r_single.json()
        assert d_single["hasAudio"] is True
        assert d_single["separateAudioAccepted"] is False
        sid_single = d_single["sessionId"]
        sk_single = client.post(f"/session/{sid_single}/seek", json={"positionMs": 400})
        assert sk_single.status_code == 200
        assert sk_single.json()["separateAudioAccepted"] is False
        client.post("/session/stop", json={"sessionId": sid_single})

        r_ssrf = client.post("/session/start", json={"url": "http://127.0.0.1/secret.mp4"})
        assert r_ssrf.status_code == 422
        assert r_ssrf.headers.get("X-Stereo-Error-Code") == "egress_blocked"
        assert r_ssrf.json()["error_code"] == "egress_blocked"

        r_bad_port = client.post("/session/start", json={"url": "https://example.com:99999/v.m4s"})
        assert r_bad_port.status_code == 400
        assert r_bad_port.headers.get("X-Stereo-Error-Code") == "bad_media_url"
        assert r_bad_port.json()["error_code"] == "bad_media_url"


def test_f4_wire_audio_headers_explicit_empty_and_cross_origin_stripping(tmp_path: Path) -> None:
    v_bytes = make_synthetic_av_mp4(tmp_path / "v.mp4", duration_s=1.0, with_audio=False).read_bytes()
    a_bytes = make_synthetic_audio_mp4(tmp_path / "a.mp4", duration_s=1.0).read_bytes()

    def _resolve(host: str, port: int):
        ips = {
            "v.example.com": "93.184.216.34",
            "a.example.com": "93.184.216.35",
        }
        return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (ips[host], port))]

    seen_audio_hdrs: list[dict[str, str]] = []

    def _transport_factory(target):
        def _handler(request: httpx.Request) -> httpx.Response:
            data = v_bytes if request.url.path == "/v.mp4" else a_bytes
            if request.url.path == "/a.mp4":
                seen_audio_hdrs.append({k.lower(): v for k, v in request.headers.items()})
            rng = request.headers.get("range")
            if rng and rng.startswith("bytes="):
                s_s, e_s = rng[6:].split("-", 1)
                start = int(s_s)
                end = min(int(e_s) if e_s else len(data) - 1, len(data) - 1)
                return httpx.Response(
                    206,
                    content=data[start : end + 1],
                    headers={
                        "Content-Type": "video/mp4",
                        "Content-Range": f"bytes {start}-{end}/{len(data)}",
                        "Content-Length": str(end - start + 1),
                    },
                )
            return httpx.Response(200, content=data, headers={"Content-Length": str(len(data))})

        return httpx.MockTransport(_handler)

    cfg = ServerConfig(eye_width=320, eye_height=180)
    policy = EgressPolicy(cfg, resolver=_resolve, local_ips=frozenset({"127.0.0.1"}))
    http_cli = ControlledHttpClient(policy, transport_factory=_transport_factory)
    app = create_app(
        cfg,
        registry=StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)}),
        warper=StubStereoWarper(ready=True),
        encoders=_h264_caps(),
        egress_policy=policy,
        http_client=http_cli,
    )
    with TestClient(app) as client:
        r1 = client.post(
            "/session/start",
            json={
                "url": "https://v.example.com/v.mp4",
                "audioUrl": "https://a.example.com/a.mp4",
                "headers": {
                    "Authorization": "Bearer topsecret",
                    "Cookie": "sid=abc",
                    "Referer": "https://www.bilibili.com/",
                },
                "codec": "h264",
            },
        )
        assert r1.status_code == 200, r1.text
        client.post("/session/stop", json={"sessionId": r1.json()["sessionId"]})
        assert seen_audio_hdrs
        for h in seen_audio_hdrs:
            assert "authorization" not in h
            assert "cookie" not in h
            assert h.get("referer") == "https://www.bilibili.com/"

        seen_audio_hdrs.clear()
        r2 = client.post(
            "/session/start",
            json={
                "url": "https://v.example.com/v.mp4",
                "audioUrl": "https://v.example.com/a.mp4",
                "headers": {"Authorization": "Bearer topsecret", "Referer": "https://www.bilibili.com/"},
                "audioHeaders": {},
                "codec": "h264",
            },
        )
        assert r2.status_code == 200, r2.text
        client.post("/session/stop", json={"sessionId": r2.json()["sessionId"]})
        assert seen_audio_hdrs
        for h in seen_audio_hdrs:
            assert "authorization" not in h
            assert "referer" not in h


def test_f2b_api_stop_returns_503_session_draining_when_worker_exceeds_join_timeout(sample_mp4: Path) -> None:
    """When a worker outlives stop_join_timeout_s, /session/stop returns HTTP 503 stopped:false and holds the slot."""

    class _SlowEngine(StubDepthEngine):
        def __init__(self) -> None:
            super().__init__()
            self.entered = threading.Event()
            self.release = threading.Event()

        def infer(self, rgb_chw):
            self.entered.set()
            self.release.wait(timeout=5.0)
            return super().infer(rgb_chw)

    eng = _SlowEngine()
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(sample_mp4.parent,),
        stop_join_timeout_s=0.15,
    )
    app = create_app(
        cfg,
        registry=StubEngineRegistry({"ultimate_dav2": eng}),
        warper=StubStereoWarper(ready=True),
        encoders=_h264_caps(),
    )
    try:
        with TestClient(app) as client:
            r = client.post("/session/start", json={"url": str(sample_mp4), "codec": "h264"})
            assert r.status_code == 200
            sid = r.json()["sessionId"]
            assert eng.entered.wait(timeout=3.0)

            # Stop times out while worker is stuck -> MUST return 503 session_draining, stopped=False!
            r_stop = client.post("/session/stop", json={"sessionId": sid})
            assert r_stop.status_code == 503
            assert r_stop.headers.get("X-Stereo-Error-Code") == "session_draining"
            body = r_stop.json()
            assert body["stopped"] is False
            assert body["error_code"] == "session_draining"

            # Slot MUST remain held so a second start cannot overlap
            r_busy = client.post("/session/start", json={"url": str(sample_mp4), "codec": "h264"})
            assert r_busy.status_code == 409

            # Unblock slow worker -> background drainer auto-releases slot
            eng.release.set()
            deadline = time.monotonic() + 3.0
            while time.monotonic() < deadline:
                if client.get("/health").json()["active_sessions"] == 0:
                    break
                time.sleep(0.05)
            assert client.get("/health").json()["active_sessions"] == 0
    finally:
        eng.release.set()


def test_stream_ts_early_disconnect_cancels_reader_without_generator_race(sample_mp4: Path) -> None:
    """Mid-stream client disconnect must cancel the reader cleanly without `ValueError: generator already executing`."""
    cfg = ServerConfig(eye_width=320, eye_height=180, allow_local_dirs=(sample_mp4.parent,))
    app = create_app(
        cfg,
        registry=StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)}),
        warper=StubStereoWarper(ready=True),
        encoders=_h264_caps(),
    )
    with TestClient(app) as client:
        r = client.post("/session/start", json={"url": str(sample_mp4), "codec": "h264"})
        assert r.status_code == 200
        body = r.json()
        sid = body["sessionId"]
        stream_path = body["streamPath"]

        # Read just the first chunk and abort the streaming connection early
        got_bytes = 0
        with client.stream("GET", stream_path) as resp:
            assert resp.status_code == 200
            for chunk in resp.iter_bytes(chunk_size=188 * 4):
                if chunk:
                    got_bytes += len(chunk)
                    break
        assert got_bytes > 0

        # Ensure the session stops cleanly with zero leaked reader count
        r_stop = client.post("/session/stop", json={"sessionId": sid})
        assert r_stop.status_code == 200
        assert r_stop.json()["stopped"] is True


def test_corrupt_media_probe_returns_502_not_attribute_error(tmp_path: Path) -> None:
    corrupt = tmp_path / "truncated.mp4"
    corrupt.write_bytes(b"not-a-valid-mp4-container-at-all")
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(tmp_path,),
    )
    reg = StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)})
    app = create_app(cfg, registry=reg, warper=StubStereoWarper(ready=True), encoders=_h264_caps())
    with TestClient(app) as client:
        resp = client.post("/session/start", json={"url": str(corrupt)})
        assert resp.status_code == 502
        assert "Failed to probe" in resp.json()["detail"]


def test_redirect_egress_block_during_start_probe_returns_typed_422(tmp_path: Path) -> None:
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

    class _RedirectHandler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: object) -> None:  # noqa: A002
            return

        def do_HEAD(self) -> None:  # noqa: N802
            self.send_response(302)
            self.send_header("Location", "http://198.18.0.99/blocked.mp4")
            self.end_headers()

        def do_GET(self) -> None:  # noqa: N802
            self.send_response(302)
            self.send_header("Location", "http://198.18.0.99/blocked.mp4")
            self.end_headers()

    srv = ThreadingHTTPServer(("127.0.0.1", 0), _RedirectHandler)
    port = srv.server_address[1]
    t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    t.start()
    try:
        origin = f"http://127.0.0.1:{port}"
        cfg = ServerConfig(
            eye_width=320,
            eye_height=180,
            allow_origins=(origin,),
        )
        reg = StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)})
        app = create_app(cfg, registry=reg, warper=StubStereoWarper(ready=True), encoders=_h264_caps())
        with TestClient(app) as client:
            resp = client.post("/session/start", json={"url": f"{origin}/redirect.mp4"})
            assert resp.status_code == 422
            body = resp.json()
            assert body["error_code"] == "egress_blocked"
            assert "198.18.0.99" in body["detail"] or "private" in body["detail"].lower() or "non-public" in body["detail"].lower()
    finally:
        srv.shutdown()
        srv.server_close()


def test_auth_401_and_peer_denied_403_return_typed_error_codes(sample_mp4: Path) -> None:
    cfg = ServerConfig(
        token="secret-token-for-test",
        allow_local_dirs=(sample_mp4.parent,),
    )
    reg = StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)})
    app = create_app(cfg, registry=reg, warper=StubStereoWarper(ready=True), encoders=_h264_caps())
    with TestClient(app) as client:
        r401 = client.post("/session/start", json={"url": str(sample_mp4)})
        assert r401.status_code == 401
        assert r401.headers.get("www-authenticate") == "Bearer"
        assert r401.json()["error_code"] == "auth_required"

    cfg_loopback = ServerConfig(host="127.0.0.1", allow_local_dirs=(sample_mp4.parent,))
    app_lb = create_app(cfg_loopback, registry=reg, warper=StubStereoWarper(ready=True), encoders=_h264_caps())
    with TestClient(app_lb, client=("203.0.113.10", 54321)) as client:
        r403 = client.post("/session/start", json={"url": str(sample_mp4)})
        assert r403.status_code == 403
        assert r403.json()["error_code"] == "peer_denied"
        assert "Loopback" in r403.json()["detail"]


def test_non_policy_media_errors_do_not_impersonate_egress_blocked(tmp_path: Path) -> None:
    allowed = tmp_path / "allowed"
    allowed.mkdir()
    outside = tmp_path / "outside"
    outside.mkdir()
    cfg = ServerConfig(
        eye_width=320,
        eye_height=180,
        allow_local_dirs=(allowed,),
    )
    reg = StubEngineRegistry({"ultimate_dav2": StubDepthEngine(ready=True)})
    app = create_app(cfg, registry=reg, warper=StubStereoWarper(ready=True), encoders=_h264_caps())
    with TestClient(app) as client:
        r404 = client.post("/session/start", json={"url": str(allowed / "missing.mp4")})
        assert r404.status_code == 404
        assert r404.json()["error_code"] == "media_not_found"

        r422_escape = client.post("/session/start", json={"url": str(outside / "missing.mp4")})
        assert r422_escape.status_code == 422
        assert r422_escape.json()["error_code"] == "egress_blocked"

        r400 = client.post("/session/start", json={"url": "   "})
        assert r400.status_code == 400
        assert r400.json()["error_code"] == "bad_media_url"

        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.bind(("127.0.0.1", 0))
        dead_port = s.getsockname()[1]
        s.close()
        dead_origin = f"http://127.0.0.1:{dead_port}"
        app_dead = create_app(
            ServerConfig(eye_width=320, eye_height=180, allow_origins=(dead_origin,)),
            registry=reg,
            warper=StubStereoWarper(ready=True),
            encoders=_h264_caps(),
        )
        with TestClient(app_dead) as c2:
            r502 = c2.post("/session/start", json={"url": f"{dead_origin}/video.mp4"})
            assert r502.status_code == 502
            assert r502.json()["error_code"] != "egress_blocked"
