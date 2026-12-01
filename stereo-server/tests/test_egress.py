# SPDX-License-Identifier: GPL-3.0-or-later
"""Tests for single controlled media egress gateway, transport cancellation, and production candidate probe."""

from __future__ import annotations

import ipaddress
import os
import socket
import threading
import time
from pathlib import Path

import httpx
import pytest

from stereo_server.candidate_probe import open_verified_media_proxy, probe_controlled_media
from stereo_server.config import ServerConfig, UrlRewriteRule
from stereo_server.egress import (
    ControlledHttpClient,
    EgressError,
    EgressPolicy,
    filter_source_headers,
    redact_text,
    redact_url,
    validate_media_candidates,
)
from stereo_server.media_proxy import LocalMediaProxy
from stereo_server.transport_cancel import CancellationScope


def _fake_resolver(mapping: dict[str, list[str]]):
    def _resolve(host: str, port: int):
        ips = mapping.get(host)
        if not ips:
            raise socket.gaierror(f"Unknown host {host}")
        out = []
        for ip in ips:
            fam = socket.AF_INET6 if ":" in ip else socket.AF_INET
            out.append((fam, socket.SOCK_STREAM, 6, "", (ip, port)))
        return out

    return _resolve


def _range_response(request: httpx.Request, data: bytes, ctype: str = "video/mp4") -> httpx.Response:
    rng = request.headers.get("range")
    if rng and rng.startswith("bytes="):
        s_s, e_s = rng[6:].split("-", 1)
        start = int(s_s)
        end = min(int(e_s) if e_s else len(data) - 1, len(data) - 1)
        return httpx.Response(
            206,
            content=data[start : end + 1],
            headers={
                "Content-Type": ctype,
                "Accept-Ranges": "bytes",
                "Content-Range": f"bytes {start}-{end}/{len(data)}",
                "Content-Length": str(end - start + 1),
            },
        )
    return httpx.Response(
        200,
        content=data,
        headers={"Content-Type": ctype, "Accept-Ranges": "bytes", "Content-Length": str(len(data))},
    )


def test_blocks_disallowed_schemes_and_private_targets() -> None:
    cfg = ServerConfig()
    policy = EgressPolicy(cfg, resolver=_fake_resolver({"public.example.com": ["93.184.216.34"]}), local_ips=frozenset({"127.0.0.1", "192.0.2.10"}))

    for bad_url in (
        "file:///etc/passwd",
        "lavfi:testsrc=duration=5",
        "concat:http://a|http://b",
        "ftp://public.example.com/a.mp4",
        "http://127.0.0.1/secret.mp4",
        "http://[::1]/secret.mp4",
        "http://[::ffff:127.0.0.1]/secret.mp4",
        "http://169.254.169.254/latest/meta-data/",
        "http://100.100.100.200/latest/meta-data/",
        "http://[fd00:ec2::254]/latest/meta-data/",
        "http://10.0.0.5/movie.mp4",
        "http://172.16.0.10/movie.mp4",
        "http://192.168.1.50/movie.mp4",
        "http://100.64.10.20/movie.mp4",
        "http://224.0.0.1/movie.mp4",
        "http://0.0.0.0/movie.mp4",
        "http://192.0.2.10:9979/health",
        "http://public.example.com:8080/movie.mp4",
    ):
        with pytest.raises(EgressError):
            policy.validate_and_resolve(bad_url)

    ok = policy.validate_and_resolve("https://public.example.com/movie.mp4")
    assert ok.pinned_ip == "93.184.216.34"


def test_blocks_dual_record_dns_rebinding_before_dial() -> None:
    cfg = ServerConfig()
    resolver = _fake_resolver(
        {
            "dual-loopback.example.com": ["93.184.216.34", "127.0.0.1"],
            "dual-v6-mapped.example.com": ["93.184.216.34", "::ffff:169.254.169.254"],
            "dual-private.example.com": ["93.184.216.34", "10.0.0.1"],
        }
    )
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))

    for host in ("dual-loopback.example.com", "dual-v6-mapped.example.com", "dual-private.example.com"):
        with pytest.raises(EgressError):
            policy.validate_and_resolve(f"https://{host}/video.mp4")


def test_redirect_to_loopback_blocked_and_cross_origin_strips_credentials() -> None:
    cfg = ServerConfig()
    resolver = _fake_resolver(
        {
            "origin-a.example.com": ["93.184.216.34"],
            "cdn-b.example.com": ["93.184.216.35"],
        }
    )
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))

    dialed_targets: list[tuple[str, dict[str, str]]] = []

    def _transport_factory(target):
        def _handler(request: httpx.Request) -> httpx.Response:
            dialed_targets.append((str(request.url), dict(request.headers)))
            if request.url.host == "origin-a.example.com" and request.url.path == "/to-loopback":
                return httpx.Response(302, headers={"Location": "http://127.0.0.1/admin"})
            if request.url.host == "origin-a.example.com" and request.url.path == "/to-cdn":
                return httpx.Response(302, headers={"Location": "https://cdn-b.example.com/media.mp4"})
            return httpx.Response(200, content=b"ok", headers={"Content-Type": "video/mp4"})

        return httpx.MockTransport(_handler)

    client = ControlledHttpClient(policy, transport_factory=_transport_factory)

    with pytest.raises(EgressError, match="loopback"):
        client.open_stream("GET", "https://origin-a.example.com/to-loopback")
    assert all("127.0.0.1" not in url for url, _ in dialed_targets)

    dialed_targets.clear()
    http_cli, resp, final_url = client.open_stream(
        "GET",
        "https://origin-a.example.com/to-cdn",
        headers={
            "Authorization": "Bearer secret-upstream-token",
            "Cookie": "sid=abc",
            "X-Emby-Token": "emby-secret",
            "User-Agent": "DreamaTest/1.0",
        },
    )
    resp.close()
    http_cli.close()

    assert final_url == "https://cdn-b.example.com/media.mp4"
    assert len(dialed_targets) == 2
    first_hdrs = {k.lower(): v for k, v in dialed_targets[0][1].items()}
    assert first_hdrs["authorization"] == "Bearer secret-upstream-token"
    assert first_hdrs["cookie"] == "sid=abc"
    second_hdrs = {k.lower(): v for k, v in dialed_targets[1][1].items()}
    assert "authorization" not in second_hdrs
    assert "cookie" not in second_hdrs
    assert "x-emby-token" not in second_hdrs
    assert second_hdrs["user-agent"] == "DreamaTest/1.0"


def test_admin_allow_origins_and_url_rewrites_still_block_metadata_and_self_port() -> None:
    cfg = ServerConfig(
        port=9979,
        allow_cidrs=(ipaddress.ip_network("192.0.2.0/24"),),
        allow_origins=("http://10.10.0.5:8096",),
        allow_ports=frozenset({80, 443, 8096}),
        url_rewrites=(
            UrlRewriteRule(match_prefix="https://media.example.com/lib", replace_prefix="http://10.10.0.5:8096/lib"),
        ),
    )
    policy = EgressPolicy(cfg, local_ips=frozenset({"127.0.0.1", "192.0.2.10"}))

    rewritten, orig = policy.apply_rewrites("https://media.example.com/lib/video.mp4?api_key=secret")
    assert rewritten == "http://10.10.0.5:8096/lib/video.mp4?api_key=secret"
    assert orig == "http://10.10.0.5:8096"
    target = policy.validate_and_resolve(rewritten, extra_allowed_origins=(orig,))
    assert target.pinned_ip == "10.10.0.5"

    with pytest.raises(EgressError):
        policy.validate_and_resolve("http://10.10.0.6:8096/lib/video.mp4")
    with pytest.raises(EgressError):
        policy.validate_and_resolve("http://169.254.169.254/latest/meta-data/")
    with pytest.raises(EgressError):
        policy.validate_and_resolve("http://192.0.2.10:9979/health")


def test_local_file_boundary_and_proxy_token_and_range(tmp_path: Path) -> None:
    allowed = tmp_path / "media"
    outside = tmp_path / "secret"
    allowed.mkdir()
    outside.mkdir()
    ok_file = allowed / "clip.bin"
    ok_file.write_bytes(b"0123456789abcdef")
    secret_file = outside / "key.txt"
    secret_file.write_bytes(b"top-secret")

    policy_disabled = EgressPolicy(ServerConfig())
    with pytest.raises(EgressError):
        policy_disabled.resolve_local_file(str(ok_file))

    policy_enabled = EgressPolicy(ServerConfig(allow_local_dirs=(allowed,)))
    assert policy_enabled.resolve_local_file(str(ok_file)) == Path(os.path.realpath(str(ok_file)))

    with pytest.raises(EgressError):
        policy_enabled.resolve_local_file(str(allowed / ".." / "secret" / "key.txt"))
    with pytest.raises(EgressError):
        policy_enabled.resolve_local_file(f"file://{ok_file}")

    client = ControlledHttpClient(policy_enabled)
    candidates, local_file = validate_media_candidates(str(ok_file), None, policy_enabled)
    assert candidates == [] and local_file is not None
    proxy = LocalMediaProxy(policy_enabled, client, local_file=local_file)
    try:
        with httpx.Client() as c:
            bad = c.get(f"http://127.0.0.1:{proxy.port}/m/wrong-token")
            assert bad.status_code == 404
            good = c.get(proxy.entry_url, headers={"Range": "bytes=4-9"})
            assert good.status_code == 206
            assert good.content == b"456789"
            assert good.headers["content-range"] == "bytes 4-9/16"
    finally:
        proxy.close()


def test_hls_proxy_rewrites_and_blocks_evil_segment_and_rejects_dash() -> None:
    cfg = ServerConfig()
    resolver = _fake_resolver({"cdn.example.com": ["93.184.216.34"]})
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))

    def _transport_factory(target):
        def _handler(request: httpx.Request) -> httpx.Response:
            if request.url.path == "/evil.m3u8":
                body = "#EXTM3U\n#EXTINF:4.0,\nhttp://169.254.169.254/latest/meta-data/\n"
                return httpx.Response(200, text=body, headers={"Content-Type": "application/vnd.apple.mpegurl"})
            if request.url.path == "/ok.m3u8":
                body = "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n"
                return httpx.Response(200, text=body, headers={"Content-Type": "application/vnd.apple.mpegurl"})
            if request.url.path == "/seg0.ts":
                return httpx.Response(200, content=b"TSDATA", headers={"Content-Type": "video/mp2t"})
            if request.url.path == "/manifest.mpd":
                return httpx.Response(200, text="<MPD/>", headers={"Content-Type": "application/dash+xml"})
            return httpx.Response(404)

        return httpx.MockTransport(_handler)

    http_cli = ControlledHttpClient(policy, transport_factory=_transport_factory)

    evil_proxy = LocalMediaProxy(policy, http_cli, source_url="https://cdn.example.com/evil.m3u8")
    try:
        with httpx.Client() as c:
            assert c.get(evil_proxy.entry_url).status_code == 422
    finally:
        evil_proxy.close()

    ok_proxy = LocalMediaProxy(policy, http_cli, source_url="https://cdn.example.com/ok.m3u8")
    try:
        with httpx.Client() as c:
            r = c.get(ok_proxy.entry_url)
            assert r.status_code == 200
            lines = [ln.strip() for ln in r.text.splitlines() if ln.strip() and not ln.startswith("#")]
            assert len(lines) == 1 and lines[0].startswith(f"/m/{ok_proxy.token}/sub/")
            seg = c.get(f"http://127.0.0.1:{ok_proxy.port}{lines[0]}")
            assert seg.status_code == 200 and seg.content == b"TSDATA"
    finally:
        ok_proxy.close()

    dash_proxy = LocalMediaProxy(policy, http_cli, source_url="https://cdn.example.com/manifest.mpd")
    try:
        with httpx.Client() as c:
            assert c.get(dash_proxy.entry_url).status_code == 415
    finally:
        dash_proxy.close()


def test_header_injection_and_log_redaction() -> None:
    with pytest.raises(EgressError):
        filter_source_headers({"Referer": "https://a.example.com\r\nX-Evil: 1"})
    clean = filter_source_headers({"Authorization": "Bearer abc", "Host": "spoof.example.com", "X-Stereo-Token": "nope"})
    assert list(clean.keys()) == ["Authorization"]

    redacted = redact_url("https://user:pass@media.example.com:8443/stream.mp4?api_key=SECRET123&sig=XYZ")
    assert "SECRET123" not in redacted
    assert "pass" not in redacted
    assert "<redacted>" in redacted

    err_clean = redact_text("GET https://media.example.com/v.mp4?token=TOPSECRET failed")
    assert "TOPSECRET" not in err_clean


def test_positive_egress_zero_forbidden_dial_probe_decode_and_nested_hls(sample_mp4: Path) -> None:
    """Positive egress audit through production open_verified_media_proxy + nested HLS."""
    mp4_bytes = sample_mp4.read_bytes()
    cfg = ServerConfig()
    resolver = _fake_resolver({"media.example.com": ["93.184.216.34"]})
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))

    dialed_records: list[tuple[str, int, str]] = []

    def _transport_factory(target):
        dialed_records.append((target.pinned_ip, target.port, target.url))

        def _handler(request: httpx.Request) -> httpx.Response:
            path = request.url.path
            if path == "/clip.mp4":
                return _range_response(request, mp4_bytes)
            if path == "/master.m3u8":
                return httpx.Response(
                    200,
                    text="#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nvariant/index.m3u8\n",
                    headers={"Content-Type": "application/vnd.apple.mpegurl"},
                )
            if path == "/variant/index.m3u8":
                return httpx.Response(
                    200,
                    text="#EXTM3U\n#EXTINF:2.0,\nseg0.ts\n#EXT-X-ENDLIST\n",
                    headers={"Content-Type": "application/vnd.apple.mpegurl"},
                )
            if path == "/variant/seg0.ts":
                return httpx.Response(200, content=b"TS_PAYLOAD_OK", headers={"Content-Type": "video/mp2t"})
            return httpx.Response(404)

        return httpx.MockTransport(_handler)

    http_cli = ControlledHttpClient(policy, transport_factory=_transport_factory)

    verified = open_verified_media_proxy("https://media.example.com/clip.mp4", None, policy, http_cli)
    try:
        assert verified.meta["has_audio"] is True
        assert verified.meta["width"] == 320
        import av

        c = av.open(verified.proxy.entry_url, options={"protocol_whitelist": "http,tcp", "reconnect": "0"})
        decoded_v = sum(1 for _ in c.decode(video=0))
        c.close()
        assert decoded_v >= 46
    finally:
        verified.proxy.close()

    hls_proxy = LocalMediaProxy(policy, http_cli, source_url="https://media.example.com/master.m3u8")
    try:
        with httpx.Client() as c:
            r_master = c.get(hls_proxy.entry_url)
            assert r_master.status_code == 200
            var_path = [ln.strip() for ln in r_master.text.splitlines() if ln.strip() and not ln.startswith("#")][0]
            r_var = c.get(f"http://127.0.0.1:{hls_proxy.port}{var_path}")
            assert r_var.status_code == 200
            seg_path = [ln.strip() for ln in r_var.text.splitlines() if ln.strip() and not ln.startswith("#")][0]
            r_seg = c.get(f"http://127.0.0.1:{hls_proxy.port}{seg_path}")
            assert r_seg.status_code == 200 and r_seg.content == b"TS_PAYLOAD_OK"
    finally:
        hls_proxy.close()

    assert len(dialed_records) >= 5
    for ip, port, _ in dialed_records:
        assert ip == "93.184.216.34"
        assert port == 443


def test_f1_high_port_backup_safely_skipped_while_ssrf_high_port_hard_rejected(sample_mp4: Path) -> None:
    mp4_bytes = sample_mp4.read_bytes()
    cfg = ServerConfig()
    resolver = _fake_resolver(
        {
            "upos-ok.example.com": ["93.184.216.34"],
            "mcdn-hi.example.com": ["93.184.216.35"],
            "evil-hi.example.com": ["127.0.0.1"],
        }
    )
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))
    dialed: list[str] = []

    def _transport_factory(target):
        dialed.append(f"{target.host}:{target.port}")
        return httpx.MockTransport(lambda req: _range_response(req, mp4_bytes))

    http_cli = ControlledHttpClient(policy, transport_factory=_transport_factory)

    verified = open_verified_media_proxy(
        "https://upos-ok.example.com/v.m4s",
        {"Referer": "https://www.bilibili.com/"},
        policy,
        http_cli,
        backup_urls=["https://mcdn-hi.example.com:4480/v.m4s"],
    )
    try:
        assert verified.meta["width"] == 320
    finally:
        verified.proxy.close()
    assert all(":4480" not in d for d in dialed)

    with pytest.raises(EgressError) as exc_info:
        open_verified_media_proxy(
            "https://upos-ok.example.com/v.m4s",
            None,
            policy,
            http_cli,
            backup_urls=["https://evil-hi.example.com:4480/v.m4s"],
        )
    assert exc_info.value.status_code == 422
    assert exc_info.value.reason == "egress_blocked"

    with pytest.raises(EgressError) as exc_hi:
        open_verified_media_proxy("https://mcdn-hi.example.com:4480/v.m4s", None, policy, http_cli)
    assert exc_hi.value.status_code == 422
    assert exc_hi.value.reason == "disallowed_high_port"


def test_f5_dynamic_hls_playlist_refresh_changing_length_stays_200() -> None:
    cfg = ServerConfig()
    resolver = _fake_resolver({"live.example.com": ["93.184.216.34"]})
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))

    playlists = [
        "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg1.ts\n",
        "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:2\n#EXTINF:2.0,\nseg1.ts\n#EXTINF:2.0,\nseg2.ts\n#EXTINF:2.0,\nseg3.ts\n",
    ]
    poll_count = {"n": 0}

    def _transport_factory(target):
        def _handler(request: httpx.Request) -> httpx.Response:
            if request.url.path == "/live.m3u8":
                idx = min(poll_count["n"], len(playlists) - 1)
                poll_count["n"] += 1
                body = playlists[idx]
                return httpx.Response(
                    200,
                    text=body,
                    headers={
                        "Content-Type": "application/vnd.apple.mpegurl",
                        "Content-Length": str(len(body.encode("utf-8"))),
                    },
                )
            if request.url.path.endswith(".ts"):
                return httpx.Response(200, content=b"SEG:" + request.url.path.encode("ascii"))
            return httpx.Response(404)

        return httpx.MockTransport(_handler)

    http_cli = ControlledHttpClient(policy, transport_factory=_transport_factory)
    cands, _ = validate_media_candidates("https://live.example.com/live.m3u8", None, policy)
    proxy = LocalMediaProxy(policy, http_cli, source_url=cands[0].url, source_headers=cands[0].headers)
    try:
        with httpx.Client() as c:
            r1 = c.get(proxy.entry_url)
            assert r1.status_code == 200
            r2 = c.get(proxy.entry_url)
            assert r2.status_code == 200
            sub_lines = [ln.strip() for ln in r2.text.splitlines() if ln.strip() and not ln.startswith("#")]
            assert len(sub_lines) == 3
            seg3 = c.get(f"http://127.0.0.1:{proxy.port}{sub_lines[-1]}")
            assert seg3.status_code == 200 and seg3.content == b"SEG:/seg3.ts"
    finally:
        proxy.close()


def test_f5_real_tcp_truncated_short_body_failover_and_midstream_clean_error(sample_mp4: Path) -> None:
    """Real loopback TCP sockets using production PoolTransport + open_verified_media_proxy."""
    payload = sample_mp4.read_bytes()

    srv_bad = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv_bad.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv_bad.bind(("127.0.0.1", 0))
    srv_bad.listen(4)
    port_bad = srv_bad.getsockname()[1]

    srv_good = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv_good.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv_good.bind(("127.0.0.1", 0))
    srv_good.listen(4)
    port_good = srv_good.getsockname()[1]

    stop_ev = threading.Event()
    bad_hits = {"n": 0}
    good_hits = {"n": 0}

    def _run_bad():
        srv_bad.settimeout(0.2)
        while not stop_ev.is_set():
            try:
                conn, _ = srv_bad.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            bad_hits["n"] += 1
            try:
                conn.recv(4096)
                conn.sendall(
                    b"HTTP/1.1 200 OK\r\n"
                    b"Content-Type: video/mp4\r\n"
                    b"Content-Length: 500\r\n"
                    b"Connection: close\r\n\r\n"
                    b"0123456789"
                )
            finally:
                conn.close()

    def _run_good():
        srv_good.settimeout(0.2)
        while not stop_ev.is_set():
            try:
                conn, _ = srv_good.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            good_hits["n"] += 1
            try:
                req = conn.recv(4096).decode("latin1", errors="ignore")
                rng_line = [ln for ln in req.splitlines() if ln.lower().startswith("range:")]
                if rng_line and "bytes=" in rng_line[0]:
                    spec = rng_line[0].split("bytes=", 1)[1].strip()
                    s_s, e_s = spec.split("-", 1)
                    start = int(s_s)
                    end = min(int(e_s) if e_s else len(payload) - 1, len(payload) - 1)
                    chunk = payload[start : end + 1]
                    hdr = (
                        f"HTTP/1.1 206 Partial Content\r\n"
                        f"Content-Type: video/mp4\r\n"
                        f"Accept-Ranges: bytes\r\n"
                        f"Content-Range: bytes {start}-{end}/{len(payload)}\r\n"
                        f"Content-Length: {len(chunk)}\r\n"
                        f"Connection: close\r\n\r\n"
                    ).encode("ascii")
                    conn.sendall(hdr + chunk)
                else:
                    hdr = (
                        f"HTTP/1.1 200 OK\r\n"
                        f"Content-Type: video/mp4\r\n"
                        f"Accept-Ranges: bytes\r\n"
                        f"Content-Length: {len(payload)}\r\n"
                        f"Connection: close\r\n\r\n"
                    ).encode("ascii")
                    conn.sendall(hdr + payload)
            finally:
                conn.close()

    t_bad = threading.Thread(target=_run_bad, daemon=True)
    t_good = threading.Thread(target=_run_good, daemon=True)
    t_bad.start()
    t_good.start()

    try:
        cfg = ServerConfig(
            allow_origins=(f"http://127.0.0.1:{port_bad}", f"http://127.0.0.1:{port_good}"),
            allow_ports=frozenset({80, 443, port_bad, port_good}),
        )
        policy = EgressPolicy(cfg, local_ips=frozenset({"127.0.0.1"}))
        http_cli = ControlledHttpClient(policy)

        verified = open_verified_media_proxy(
            f"http://127.0.0.1:{port_bad}/v.m4s",
            None,
            policy,
            http_cli,
            backup_urls=[f"http://127.0.0.1:{port_good}/v.m4s"],
        )
        try:
            assert bad_hits["n"] >= 1
            assert good_hits["n"] >= 1
            assert verified.meta["width"] == 320
        finally:
            verified.proxy.close()

        single_proxy = LocalMediaProxy(policy, http_cli, source_url=f"http://127.0.0.1:{port_bad}/v.m4s")
        try:
            with httpx.Client() as c:
                with pytest.raises((httpx.RemoteProtocolError, httpx.ReadError)):
                    c.get(single_proxy.entry_url)
        finally:
            single_proxy.close()
    finally:
        stop_ev.set()
        srv_bad.close()
        srv_good.close()
        t_bad.join(timeout=1.0)
        t_good.join(timeout=1.0)


def test_f5_hls_sub_resource_isolated_to_selected_candidate_rewrite_origin() -> None:
    cfg = ServerConfig(
        url_rewrites=(
            UrlRewriteRule(match_prefix="https://primary.example.com/", replace_prefix="http://10.10.0.5:8096/"),
        ),
        allow_ports=frozenset({80, 443, 8096}),
    )
    resolver = _fake_resolver({"backup.example.com": ["93.184.216.35"]})
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))

    def _transport_factory(target):
        def _handler(request: httpx.Request) -> httpx.Response:
            if request.url.host == "10.10.0.5":
                return httpx.Response(403)
            if request.url.host == "backup.example.com":
                body = "#EXTM3U\n#EXTINF:2.0,\nhttp://10.10.0.5:8096/secret.ts\n"
                return httpx.Response(200, text=body, headers={"Content-Type": "application/vnd.apple.mpegurl"})
            return httpx.Response(404)

        return httpx.MockTransport(_handler)

    http_cli = ControlledHttpClient(policy, transport_factory=_transport_factory)
    cands, _ = validate_media_candidates(
        "https://primary.example.com/live.m3u8",
        None,
        policy,
        backup_urls=["https://backup.example.com/live.m3u8"],
    )
    assert len(cands) == 2
    assert cands[0].extra_allowed_origins == ("http://10.10.0.5:8096",)
    assert cands[1].extra_allowed_origins == ()

    backup_proxy = LocalMediaProxy(
        policy,
        http_cli,
        source_url=cands[1].url,
        source_headers=cands[1].headers,
        extra_allowed_origins=cands[1].extra_allowed_origins,
    )
    try:
        assert backup_proxy.extra_allowed_origins == frozenset()
        with httpx.Client() as c:
            assert c.get(backup_proxy.entry_url).status_code == 422
    finally:
        backup_proxy.close()


def test_f2_inflight_slow_upstream_before_headers_cancelled_immediately() -> None:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(4)
    port = srv.getsockname()[1]

    accepted = threading.Event()
    release_srv = threading.Event()

    def _stalling_server():
        try:
            conn, _ = srv.accept()
            accepted.set()
            try:
                conn.recv(4096)
                release_srv.wait(timeout=15.0)
            finally:
                conn.close()
        except OSError:
            pass

    t_srv = threading.Thread(target=_stalling_server, daemon=True)
    t_srv.start()
    try:
        cfg = ServerConfig(
            allow_origins=(f"http://127.0.0.1:{port}",),
            allow_ports=frozenset({80, 443, port}),
            egress_timeout_s=15.0,
        )
        policy = EgressPolicy(cfg, local_ips=frozenset({"127.0.0.1"}))
        http_cli = ControlledHttpClient(policy)
        scope = CancellationScope()
        err_box: list[BaseException] = []

        def _worker():
            try:
                http_cli.open_stream("GET", f"http://127.0.0.1:{port}/slow.m4s", cancellation=scope)
            except BaseException as exc:
                err_box.append(exc)

        t_req = threading.Thread(target=_worker, daemon=True)
        t0 = time.monotonic()
        t_req.start()
        assert accepted.wait(timeout=2.0)
        scope.cancel()
        t_req.join(timeout=2.0)
        elapsed = time.monotonic() - t0
        assert not t_req.is_alive()
        assert elapsed < 2.0
        assert err_box and isinstance(err_box[0], EgressError)
        assert err_box[0].status_code == 503
    finally:
        release_srv.set()
        srv.close()
        t_srv.join(timeout=1.0)


def test_f4_cross_origin_backup_strips_credentials_after_primary_403(sample_mp4: Path) -> None:
    mp4_bytes = sample_mp4.read_bytes()
    cfg = ServerConfig()
    resolver = _fake_resolver(
        {
            "auth-primary.example.com": ["93.184.216.34"],
            "public-backup.example.com": ["93.184.216.35"],
        }
    )
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))
    seen: list[tuple[str, dict[str, str]]] = []

    def _transport_factory(target):
        def _handler(request: httpx.Request) -> httpx.Response:
            seen.append((request.url.host, {k.lower(): v for k, v in request.headers.items()}))
            if request.url.host == "auth-primary.example.com":
                return httpx.Response(403)
            return _range_response(request, mp4_bytes)

        return httpx.MockTransport(_handler)

    http_cli = ControlledHttpClient(policy, transport_factory=_transport_factory)
    verified = open_verified_media_proxy(
        "https://auth-primary.example.com/v.m4s",
        {"Authorization": "Bearer secret", "Cookie": "sid=1", "Referer": "https://www.bilibili.com/"},
        policy,
        http_cli,
        backup_urls=["https://public-backup.example.com/v.m4s"],
    )
    try:
        assert verified.meta["width"] == 320
    finally:
        verified.proxy.close()

    primary_calls = [h for host, h in seen if host == "auth-primary.example.com"]
    backup_calls = [h for host, h in seen if host == "public-backup.example.com"]
    assert primary_calls and primary_calls[0]["authorization"] == "Bearer secret"
    assert backup_calls
    for h in backup_calls:
        assert "authorization" not in h
        assert "cookie" not in h
        assert h.get("referer") == "https://www.bilibili.com/"


def test_f2a_https_tls_handshake_cancelled_immediately_before_timeout() -> None:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(4)
    port = srv.getsockname()[1]

    got_client_hello = threading.Event()
    release_srv = threading.Event()

    def _stalling_tls_server():
        try:
            conn, _ = srv.accept()
            try:
                data = conn.recv(4096)
                if data:
                    got_client_hello.set()
                release_srv.wait(timeout=10.0)
            finally:
                conn.close()
        except OSError:
            pass

    t_srv = threading.Thread(target=_stalling_tls_server, daemon=True)
    t_srv.start()
    try:
        cfg = ServerConfig(
            allow_origins=(f"https://127.0.0.1:{port}",),
            allow_ports=frozenset({80, 443, port}),
            egress_timeout_s=2.5,
        )
        policy = EgressPolicy(cfg, local_ips=frozenset({"127.0.0.1"}))
        http_cli = ControlledHttpClient(policy)
        scope = CancellationScope()
        err_box: list[BaseException] = []

        def _worker():
            try:
                http_cli.open_stream("GET", f"https://127.0.0.1:{port}/tls-stall.m4s", cancellation=scope)
            except BaseException as exc:
                err_box.append(exc)

        t_req = threading.Thread(target=_worker, daemon=True)
        t_req.start()
        assert got_client_hello.wait(timeout=2.0)
        t_cancel = time.monotonic()
        scope.cancel()
        t_req.join(timeout=1.0)
        elapsed = time.monotonic() - t_cancel
        assert not t_req.is_alive()
        assert elapsed < 0.5
        assert err_box and isinstance(err_box[0], EgressError)
        assert err_box[0].status_code == 503
    finally:
        release_srv.set()
        srv.close()
        t_srv.join(timeout=1.0)


def test_f2a_proxy_close_tears_down_active_downstream_keepalive_connections(tmp_path: Path) -> None:
    sample = tmp_path / "tiny.bin"
    sample.write_bytes(b"HELLO_KEEPALIVE")
    cfg = ServerConfig(allow_local_dirs=(tmp_path,))
    policy = EgressPolicy(cfg)
    http_cli = ControlledHttpClient(policy)
    proxy = LocalMediaProxy(policy, http_cli, local_file=sample)

    raw_sock = socket.create_connection(("127.0.0.1", proxy.port), timeout=2.0)
    try:
        req = (
            f"GET /m/{proxy.token} HTTP/1.1\r\n"
            f"Host: 127.0.0.1:{proxy.port}\r\n"
            "Connection: keep-alive\r\n\r\n"
        ).encode("ascii")
        raw_sock.sendall(req)
        resp = b""
        while b"HELLO_KEEPALIVE" not in resp:
            chunk = raw_sock.recv(4096)
            assert chunk
            resp += chunk

        proxy.close()
        assert proxy.is_closed_cleanly

        raw_sock.settimeout(1.0)
        try:
            tail = raw_sock.recv(16)
            assert tail == b""
        except (ConnectionResetError, ConnectionAbortedError, OSError):
            pass
    finally:
        raw_sock.close()


def test_f1b_bad_dns_backup_skipped_and_out_of_range_port_returns_400(sample_mp4: Path) -> None:
    mp4_bytes = sample_mp4.read_bytes()
    cfg = ServerConfig()
    resolver = _fake_resolver({"ok.example.com": ["93.184.216.34"]})
    policy = EgressPolicy(cfg, resolver=resolver, local_ips=frozenset({"127.0.0.1"}))
    http_cli = ControlledHttpClient(
        policy,
        transport_factory=lambda target: httpx.MockTransport(lambda req: _range_response(req, mp4_bytes)),
    )

    verified = open_verified_media_proxy(
        "https://ok.example.com/v.m4s",
        None,
        policy,
        http_cli,
        backup_urls=["https://nonexistent.invalid:4480/v.m4s"],
    )
    try:
        assert verified.meta["width"] == 320
    finally:
        verified.proxy.close()

    with pytest.raises(EgressError) as exc_port:
        open_verified_media_proxy("https://ok.example.com:99999/v.m4s", None, policy, http_cli)
    assert exc_port.value.status_code == 400
    assert exc_port.value.error_code == "bad_media_url"
