# SPDX-License-Identifier: GPL-3.0-or-later
"""Pure single-source loopback 127.0.0.1:0 one-time-token HTTP Range/HLS proxy for PyAV/libav."""

from __future__ import annotations

import hmac
import logging
import mimetypes
import re
import secrets
import select
import threading
import time
from http.server import BaseHTTPRequestHandler
from pathlib import Path
from typing import Any, Iterable
from urllib.parse import urljoin, urlparse

import httpx

from .egress import (
    ControlledHttpClient,
    EgressError,
    EgressPolicy,
    _is_dash_manifest,
    _is_hls_playlist,
    filter_source_headers,
    parse_http_origin,
    redact_url,
)
from .transport_cancel import (
    DOWNSTREAM_IDLE_TIMEOUT_S,
    UPSTREAM_STREAM_ERRORS,
    CancellableHTTPServer,
    CancellationScope,
)

LOGGER = logging.getLogger("stereo_server.media_proxy")

_URI_ATTR_RE = re.compile(r'URI="([^"]+)"')


class LocalMediaProxy:
    """Pure single-source loopback 127.0.0.1:0 one-time-token HTTP Range/HLS proxy for PyAV/libav."""

    def __init__(
        self,
        policy: EgressPolicy,
        http_client: ControlledHttpClient,
        *,
        source_url: str | None = None,
        source_headers: dict[str, str] | None = None,
        extra_allowed_origins: Iterable[str] = (),
        local_file: Path | None = None,
        probe_deadline: float | None = None,
    ) -> None:
        if (source_url is None) == (local_file is None):
            raise ValueError("Specify exactly one of source_url or local_file")
        self.policy = policy
        self.http_client = http_client
        self.source_url = source_url
        self.source_headers = filter_source_headers(source_headers) if source_headers else {}
        self.extra_allowed_origins = frozenset(extra_allowed_origins)
        self.local_file = local_file
        self.token = secrets.token_urlsafe(24)

        self._sub_lock = threading.Lock()
        self._sub_urls: dict[str, str] = {}
        self._deadline_lock = threading.Lock()
        self._probe_deadline: float | None = probe_deadline
        self._last_egress_error_lock = threading.Lock()
        self._last_egress_error: EgressError | None = None
        self._cancellation = CancellationScope(
            on_cancel_error=lambda: EgressError("Media request cancelled", status_code=503, reason="proxy_closed")
        )
        self._closed = self._cancellation.event

        proxy = self

        class _Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def handle(self) -> None:
                self.close_connection = True
                self.handle_one_request()
                idle_since = time.monotonic()
                while not self.close_connection and not proxy._closed.is_set():
                    try:
                        readable, _, _ = select.select([self.connection], [], [], 0.1)
                    except (OSError, ValueError):
                        break
                    if proxy._closed.is_set():
                        self.close_connection = True
                        break
                    if not readable:
                        if (time.monotonic() - idle_since) >= DOWNSTREAM_IDLE_TIMEOUT_S:
                            self.close_connection = True
                            break
                        continue
                    self.handle_one_request()
                    idle_since = time.monotonic()

            def do_HEAD(self) -> None:  # noqa: N802
                proxy._handle_http(self, head_only=True)

            def do_GET(self) -> None:  # noqa: N802
                proxy._handle_http(self, head_only=False)

        self._httpd = CancellableHTTPServer(("127.0.0.1", 0), _Handler)
        self.port: int = self._httpd.server_address[1]
        self._thread = threading.Thread(
            target=self._httpd.serve_forever,
            kwargs={"poll_interval": 0.2},
            name=f"egress-proxy-{self.port}",
            daemon=True,
        )
        self._thread.start()

    @property
    def entry_url(self) -> str:
        return f"http://127.0.0.1:{self.port}/m/{self.token}"

    @property
    def is_closed_cleanly(self) -> bool:
        return self._closed.is_set() and (not self._thread.is_alive()) and (self._httpd.active_handler_count == 0)

    def clear_probe_deadline(self) -> None:
        """Promote this proxy from bounded probe phase to normal playback with full `egress_timeout_s`."""
        with self._deadline_lock:
            self._probe_deadline = None

    def _effective_request_budget(self) -> tuple[float, float | None]:
        with self._deadline_lock:
            dl = self._probe_deadline
        if dl is None:
            return self.policy.config.egress_timeout_s, None
        rem = dl - time.monotonic()
        if rem <= 0:
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")
        return max(0.05, min(rem, self.policy.config.egress_timeout_s)), dl

    def cancel_inflight(self) -> None:
        """Immediately abort active upstream clients/sockets and close accepted downstream connections."""
        self._cancellation.cancel()
        self._httpd.abort_active_connections()

    def _register_sub_url(self, absolute_url: str) -> str:
        with self._sub_lock:
            for sid, existing in self._sub_urls.items():
                if existing == absolute_url:
                    return f"/m/{self.token}/sub/{sid}"
            if len(self._sub_urls) >= 8192:
                raise EgressError("HLS playlist sub-resource limit exceeded", status_code=400)
            sid = secrets.token_urlsafe(12)
            self._sub_urls[sid] = absolute_url
            return f"/m/{self.token}/sub/{sid}"

    def _rewrite_hls_playlist(
        self, text: str, base_url: str, *, deadline: float | None = None
    ) -> bytes:
        out_lines: list[str] = []
        for raw_line in text.splitlines():
            line = raw_line.strip()
            if not line:
                out_lines.append("")
                continue
            if line.startswith("#"):
                def _repl(match: re.Match[str]) -> str:
                    abs_uri = urljoin(base_url, match.group(1))
                    self.policy.validate_and_resolve(
                        abs_uri,
                        extra_allowed_origins=self.extra_allowed_origins,
                        deadline=deadline,
                    )
                    return f'URI="{self._register_sub_url(abs_uri)}"'

                out_lines.append(_URI_ATTR_RE.sub(_repl, raw_line))
                continue
            abs_uri = urljoin(base_url, line)
            self.policy.validate_and_resolve(
                abs_uri,
                extra_allowed_origins=self.extra_allowed_origins,
                deadline=deadline,
            )
            out_lines.append(self._register_sub_url(abs_uri))
        return ("\n".join(out_lines) + "\n").encode("utf-8")

    def take_last_egress_error(self) -> EgressError | None:
        """Consume the most recent egress/upstream error observed while servicing a local media proxy request."""
        with self._last_egress_error_lock:
            err = self._last_egress_error
            self._last_egress_error = None
            return err

    def _record_egress_error(self, exc: EgressError) -> None:
        with self._last_egress_error_lock:
            self._last_egress_error = exc

    def _handle_http(self, handler: BaseHTTPRequestHandler, *, head_only: bool) -> None:
        if self._closed.is_set():
            handler.close_connection = True
            handler.send_error(503)
            return
        peer_ip = handler.client_address[0]
        if peer_ip != "127.0.0.1":
            handler.close_connection = True
            handler.send_error(403)
            return

        path = urlparse(handler.path).path
        if not path.startswith("/m/"):
            handler.send_error(404)
            return
        parts = path.split("/")
        if len(parts) < 3 or not hmac.compare_digest(parts[2], self.token):
            handler.send_error(404)
            return

        if self.local_file is not None:
            if len(parts) != 3:
                handler.send_error(404)
                return
            self._serve_local_file(handler, head_only=head_only)
            return

        target_url: str | None = None
        if len(parts) == 3:
            target_url = self.source_url
        elif len(parts) == 5 and parts[3] == "sub":
            with self._sub_lock:
                target_url = self._sub_urls.get(parts[4])
        if not target_url:
            handler.send_error(404)
            return

        self._serve_remote_url(handler, target_url, head_only=head_only)

    def _serve_local_file(self, handler: BaseHTTPRequestHandler, *, head_only: bool) -> None:
        assert self.local_file is not None
        try:
            st = self.local_file.stat()
            size = st.st_size
            range_hdr = handler.headers.get("Range")
            start = 0
            end = size - 1
            status = 200
            if range_hdr and range_hdr.startswith("bytes="):
                spec = range_hdr[len("bytes=") :].split(",", 1)[0].strip()
                s_part, e_part = spec.split("-", 1)
                if s_part:
                    start = int(s_part)
                    end = int(e_part) if e_part else size - 1
                elif e_part:
                    suffix = int(e_part)
                    start = max(0, size - suffix)
                    end = size - 1
                if start >= size or start > end or start < 0:
                    handler.send_response(416)
                    handler.send_header("Content-Range", f"bytes */{size}")
                    handler.send_header("Content-Length", "0")
                    handler.end_headers()
                    return
                end = min(end, size - 1)
                status = 206

            length = max(0, end - start + 1) if size > 0 else 0
            ctype = mimetypes.guess_type(str(self.local_file))[0] or "application/octet-stream"
            handler.send_response(status)
            handler.send_header("Content-Type", ctype)
            handler.send_header("Accept-Ranges", "bytes")
            handler.send_header("Content-Length", str(length))
            if status == 206:
                handler.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            handler.end_headers()
            if head_only or length == 0:
                return

            with self.local_file.open("rb") as fh:
                fh.seek(start)
                rem = length
                while rem > 0 and not self._closed.is_set():
                    chunk = fh.read(min(65536, rem))
                    if not chunk:
                        break
                    handler.wfile.write(chunk)
                    rem -= len(chunk)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            handler.close_connection = True
            return

    def _serve_remote_url(self, handler: BaseHTTPRequestHandler, target_url: str, *, head_only: bool) -> None:
        range_hdr = handler.headers.get("Range")
        method = "HEAD" if head_only else "GET"
        client: httpx.Client | None = None
        resp: httpx.Response | None = None
        headers_sent = False
        try:
            req_timeout, req_deadline = self._effective_request_budget()
            is_cross = self.source_url is not None and parse_http_origin(target_url) != parse_http_origin(self.source_url)
            hdrs = filter_source_headers(self.source_headers, strip_credentials=is_cross)
            client, resp, final_url = self.http_client.open_stream(
                method,
                target_url,
                headers=hdrs,
                extra_allowed_origins=self.extra_allowed_origins,
                range_header=range_hdr,
                cancellation=self._cancellation,
                timeout_s=req_timeout,
                deadline=req_deadline,
            )
            ctype = resp.headers.get("content-type", "application/octet-stream")
            if _is_dash_manifest(final_url, ctype):
                handler.send_error(415, "DASH manifests are not supported")
                headers_sent = True
                return

            if not head_only and resp.status_code == 200 and _is_hls_playlist(final_url, ctype):
                raw_playlist = resp.read()
                if len(raw_playlist) > 4 * 1024 * 1024:
                    handler.send_error(413, "Playlist too large")
                    headers_sent = True
                    return
                rewritten = self._rewrite_hls_playlist(
                    raw_playlist.decode("utf-8", errors="replace"), final_url, deadline=req_deadline
                )
                handler.send_response(200)
                handler.send_header("Content-Type", "application/vnd.apple.mpegurl")
                handler.send_header("Content-Length", str(len(rewritten)))
                handler.end_headers()
                headers_sent = True
                handler.wfile.write(rewritten)
                return

            handler.send_response(resp.status_code)
            handler.send_header("Content-Type", ctype)
            for passthrough in ("content-length", "content-range", "accept-ranges"):
                val = resp.headers.get(passthrough)
                if val is not None:
                    handler.send_header(passthrough.title(), val)
            if "content-length" not in resp.headers:
                handler.send_header("Connection", "close")
                handler.close_connection = True
            handler.end_headers()
            headers_sent = True

            if head_only:
                return
            for chunk in resp.iter_bytes(chunk_size=65536):
                if self._closed.is_set():
                    handler.close_connection = True
                    break
                with self._deadline_lock:
                    dl = self._probe_deadline
                if dl is not None and time.monotonic() >= dl:
                    handler.close_connection = True
                    break
                if chunk:
                    handler.wfile.write(chunk)
        except EgressError as exc:
            self._record_egress_error(exc)
            LOGGER.warning("Egress proxy blocked/failed request (%s): %s", exc.status_code, exc)
            handler.close_connection = True
            if not headers_sent:
                try:
                    handler.send_error(exc.status_code, str(exc))
                except OSError:
                    pass
        except UPSTREAM_STREAM_ERRORS as exc:
            handler.close_connection = True
            if not self._closed.is_set():
                LOGGER.warning("Upstream stream interrupted (%s): %s", type(exc).__name__, redact_url(target_url))
            if not headers_sent:
                try:
                    handler.send_error(503 if self._closed.is_set() else 502, "Upstream media stream error")
                except OSError:
                    pass
        finally:
            if resp is not None:
                try:
                    resp.close()
                except UPSTREAM_STREAM_ERRORS as exc:
                    LOGGER.debug("Ignoring upstream response close error: %s", exc)
            if client is not None:
                self._cancellation.unregister_client(client)
                try:
                    client.close()
                except UPSTREAM_STREAM_ERRORS as exc:
                    LOGGER.debug("Ignoring upstream client close error: %s", exc)

    def close(self, *, timeout_s: float = 2.0) -> None:
        self._cancellation.cancel()
        handler_threads = self._httpd.abort_active_connections()
        try:
            self._httpd.shutdown()
        except OSError as exc:
            LOGGER.debug("Ignoring proxy shutdown error: %s", exc)
        try:
            self._httpd.server_close()
        except OSError as exc:
            LOGGER.debug("Ignoring proxy socket close error: %s", exc)
        deadline = time.monotonic() + max(0.05, float(timeout_s))
        me = threading.current_thread()
        if self._thread is not me and self._thread.is_alive():
            rem = max(0.01, deadline - time.monotonic())
            self._thread.join(timeout=rem)
        for ht in handler_threads:
            if ht is not me and ht.is_alive():
                rem = max(0.01, deadline - time.monotonic())
                ht.join(timeout=rem)
