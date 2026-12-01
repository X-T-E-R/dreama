# SPDX-License-Identifier: GPL-3.0-or-later
"""Tests for bind policy, token/ticket auth, private LAN restriction, and Host header safety."""

from __future__ import annotations

import time
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from stereo_server.config import ServerConfig
from stereo_server.encoders import EncoderCapabilities, EncoderSpec
from stereo_server.security import (
    StreamTicketSigner,
    is_private_lan_ip,
    validate_bind_policy,
)
from stereo_server.server import create_app

from .conftest import StubEngineRegistry, StubStereoWarper


def _stub_encoders() -> EncoderCapabilities:
    spec = EncoderSpec(
        logical_codec="h264",
        libav_name="libx264",
        hardware=False,
        bit_rate=4_000_000,
        options={"preset": "ultrafast", "tune": "zerolatency", "g": "12", "bf": "0"},
    )
    return EncoderCapabilities(default_codec="h264", supported_codecs=("h264",), selected={"h264": spec})


def test_bind_policy_fails_closed_for_non_loopback_without_auth() -> None:
    validate_bind_policy(ServerConfig(host="127.0.0.1"))
    validate_bind_policy(ServerConfig(host="0.0.0.0", token="s3cr3t"))
    validate_bind_policy(ServerConfig(host="0.0.0.0", allow_private_lan=True))

    with pytest.raises(ValueError, match="Refusing to bind"):
        validate_bind_policy(ServerConfig(host="0.0.0.0"))


def test_private_lan_ip_classifier() -> None:
    assert is_private_lan_ip("127.0.0.1")
    assert is_private_lan_ip("::1")
    assert is_private_lan_ip("10.0.0.42")
    assert is_private_lan_ip("172.16.5.9")
    assert is_private_lan_ip("192.168.10.2")
    assert is_private_lan_ip("100.64.12.34")
    assert is_private_lan_ip("::ffff:192.168.1.10")
    assert not is_private_lan_ip("93.184.216.34")
    assert not is_private_lan_ip("8.8.8.8")
    assert not is_private_lan_ip("169.254.169.254")


def test_stream_ticket_signer_binds_session_generation_and_expiry() -> None:
    signer = StreamTicketSigner("master-secret", ttl_s=60)
    t0 = 1_700_000_000.0
    ticket = signer.issue("sess123", 2, now=t0)
    assert signer.verify(ticket, "sess123", 2, now=t0 + 10)
    assert not signer.verify(ticket, "sess123", 1, now=t0 + 10)
    assert not signer.verify(ticket, "other", 2, now=t0 + 10)
    assert not signer.verify(ticket, "sess123", 2, now=t0 + 61)
    assert not signer.verify(ticket + "x", "sess123", 2, now=t0 + 10)


def test_token_auth_and_signed_ticket_and_host_header_protection(sample_mp4: Path) -> None:
    cfg = ServerConfig(
        host="0.0.0.0",
        port=9979,
        eye_width=320,
        eye_height=180,
        token="top-secret-token",
        allow_local_dirs=(sample_mp4.parent,),
    )
    app = create_app(
        cfg,
        registry=StubEngineRegistry(),
        warper=StubStereoWarper(),
        encoders=_stub_encoders(),
    )

    with TestClient(app) as client:
        # Unauthenticated /health -> 401
        assert client.get("/health").status_code == 401
        assert client.get("/health", headers={"Authorization": "Bearer wrong"}).status_code == 401

        # Authenticated via Bearer or X-Stereo-Token -> 200
        h = client.get("/health", headers={"Authorization": "Bearer top-secret-token"})
        assert h.status_code == 200
        h_json = h.json()
        assert h_json["ok"] is True
        assert h_json["features"]["auth_required"] is True
        assert "top-secret-token" not in h.text
        assert "active_session" not in h_json

        assert client.get("/health", headers={"X-Stereo-Token": "top-secret-token"}).status_code == 200

        # Start session with SPOOFED Host header: must NOT reflect evil.example.com into streamUrl!
        start_resp = client.post(
            "/session/start",
            json={"url": str(sample_mp4), "codec": "h264"},
            headers={
                "Authorization": "Bearer top-secret-token",
                "Host": "evil.example.com:9979",
            },
        )
        assert start_resp.status_code == 200, start_resp.text
        body = start_resp.json()
        assert "evil.example.com" not in body["streamUrl"]
        assert "ticket=" in body["streamPath"]
        assert "top-secret-token" not in body["streamUrl"]

        sid = body["sessionId"]
        # Stream without token or ticket -> 401
        assert client.get(f"/stream/{sid}.ts?g=1").status_code == 401
        # Stream with tampered ticket -> 401
        assert client.get(f"/stream/{sid}.ts?g=1&ticket=9999999999.deadbeef").status_code == 401

        # Stream WITH signed ticket from streamPath -> 200 & real MPEG-TS bytes
        stream_resp = client.get(body["streamPath"])
        assert stream_resp.status_code == 200
        assert len(stream_resp.content) > 188
        assert stream_resp.content[0] == 0x47  # MPEG-TS sync byte

        # Stop cleanly
        stop_resp = client.post(
            "/session/stop",
            json={"sessionId": sid},
            headers={"Authorization": "Bearer top-secret-token"},
        )
        assert stop_resp.status_code == 200
        assert stop_resp.json()["stopped"] is True


def test_signed_ticket_and_token_never_leak_into_access_or_server_logs(sample_mp4: Path, caplog: pytest.LogCaptureFixture) -> None:
    import logging

    cfg = ServerConfig(
        host="0.0.0.0",
        port=9979,
        eye_width=320,
        eye_height=180,
        token="super-secret-master-token",
        allow_local_dirs=(sample_mp4.parent,),
    )
    app = create_app(
        cfg,
        registry=StubEngineRegistry(),
        warper=StubStereoWarper(),
        encoders=_stub_encoders(),
    )

    with caplog.at_level(logging.INFO):
        with TestClient(app) as client:
            start_resp = client.post(
                "/session/start",
                json={"url": str(sample_mp4), "codec": "h264"},
                headers={"Authorization": "Bearer super-secret-master-token"},
            )
            assert start_resp.status_code == 200
            stream_path = start_resp.json()["streamPath"]
            assert "ticket=" in stream_path
            ticket_val = stream_path.split("ticket=", 1)[1].split("&", 1)[0]

            stream_resp = client.get(stream_path)
            assert stream_resp.status_code == 200

            # Also simulate uvicorn.access emitting a full path+query record through its installed filter
            uv_logger = logging.getLogger("uvicorn.access")
            uv_logger.info('%s - "%s %s HTTP/%s" %d', "127.0.0.1:50000", "GET", stream_path, "1.1", 200)

    # Server loggers (stereo_server.*, uvicorn.access, and server-side httpx/httpcore) must never log ticket/token
    server_logs = "\n".join(rec.getMessage() for rec in caplog.records if rec.name not in ("httpx", "httpx2"))
    assert ticket_val not in server_logs
    assert "ticket=" not in server_logs
    assert "super-secret-master-token" not in server_logs
    assert f"/stream/{start_resp.json()['sessionId']}.ts" in server_logs
    # Verify httpx/httpx2 loggers are raised to WARNING and have RedactingAccessLogFilter attached
    for lg_name in ("httpx", "httpx2"):
        lg = logging.getLogger(lg_name)
        assert lg.level >= logging.WARNING
        assert any(type(f).__name__ == "RedactingAccessLogFilter" for f in lg.filters)
