# SPDX-License-Identifier: GPL-3.0-or-later
"""Single controlled media egress gateway and pure single-source loopback Range/HLS proxy.

All untrusted media URLs pass through this module before ANY outbound socket is dialed:
- Scheme allowlist (`http` / `https` only; local files require explicit realpath + reparse-point check)
- Full DNS resolution check across EVERY returned A and AAAA record (unwrapping IPv4-mapped IPv6)
- Blocks loopback, link-local, cloud metadata (169.254.169.254 / 100.100.100.200 / fd00:ec2::254),
  multicast, unspecified, reserved, self-port, and private/CGNAT ranges by default
- Admin-configured private NAS origins/CIDRs and URL rewrites are validated before and after rewrite
- DNS-pinned TCP/TLS dialing with socket-level in-flight cancellation (via `transport_cancel.py`)
- Bounded hop-by-hop redirects with automatic cross-origin credential stripping
- Pure single-source `LocalMediaProxy` with tracked downstream connections, optional probe-phase
  wall-clock deadline enforcement, no cross-mirror byte stitching, and no HLS length locking
"""

from __future__ import annotations

import ipaddress
import logging
import os
import re
import socket
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Iterable
from urllib.parse import urljoin, urlparse, urlunparse

import httpcore
import httpx

from .config import ServerConfig
from .security import discover_local_interface_ips, unwrap_ip
from .transport_cancel import (
    UPSTREAM_STREAM_ERRORS,
    CancellationScope,
    CancelledError,
    PinnedNetworkBackend,
    PoolTransport,
)

LOGGER = logging.getLogger("stereo_server.egress")

_CGNAT_NET = ipaddress.ip_network("100.64.0.0/10")
_METADATA_IPS = frozenset(
    {
        ipaddress.ip_address("169.254.169.254"),
        ipaddress.ip_address("100.100.100.200"),
        ipaddress.ip_address("fd00:ec2::254"),
    }
)

_ALLOWED_SOURCE_HEADERS = frozenset(
    {
        "authorization",
        "cookie",
        "referer",
        "user-agent",
        "origin",
        "accept",
        "accept-language",
        "x-emby-token",
        "x-mediabrowser-token",
        "x-plex-token",
    }
)
_CREDENTIAL_HEADERS = frozenset(
    {
        "authorization",
        "cookie",
        "x-emby-token",
        "x-mediabrowser-token",
        "x-plex-token",
        "proxy-authorization",
    }
)
_REDIRECT_CODES = frozenset({301, 302, 303, 307, 308})
_HLS_CONTENT_TYPES = ("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl")
_DASH_CONTENT_TYPES = ("application/dash+xml",)
_URL_TOKEN_RE = re.compile(r"([?&][^=&\s]+=)([^&\s]+)")
_PROBE_RANGE_BYTES = 1024

ResolverFn = Callable[[str, int], list[tuple[Any, ...]]]


def _default_egress_reason(status_code: int) -> str:
    if status_code == 400:
        return "bad_media_url"
    if status_code == 404:
        return "media_not_found"
    if status_code == 415:
        return "unsupported_media_type"
    if status_code == 502:
        return "upstream_unreachable"
    if status_code == 503:
        return "proxy_closed"
    if status_code >= 500:
        return "rewrite_misconfigured"
    return "egress_blocked"


class EgressError(ValueError):
    """Raised when an outbound media request violates egress policy or fails upstream."""

    def __init__(
        self,
        message: str,
        status_code: int = 422,
        *,
        reason: str | None = None,
        error_code: str | None = None,
    ) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.error_code = error_code or reason or _default_egress_reason(status_code)

    @property
    def reason(self) -> str:
        return self.error_code


def _check_scope_cancelled(cancellation: CancellationScope | None) -> None:
    if cancellation is None:
        return
    try:
        cancellation.check()
    except CancelledError as exc:
        raise EgressError("Media request cancelled", status_code=503, reason="proxy_closed") from exc


def redact_url(url: str) -> str:
    """Strip userinfo and query parameter values from URLs before logging."""
    try:
        parsed = urlparse(url)
        port = parsed.port
    except ValueError:
        return "<invalid-url>"
    host = parsed.hostname or ""
    if ":" in host:
        host = f"[{host}]"
    netloc = f"{host}:{port}" if port else host
    if parsed.username or parsed.password:
        netloc = f"<redacted>@{netloc}"
    query = "<redacted>" if parsed.query else ""
    return urlunparse((parsed.scheme, netloc, parsed.path, "", query, ""))


def redact_text(text: str) -> str:
    """Redact query tokens from arbitrary error/stderr strings before logging."""
    return _URL_TOKEN_RE.sub(r"\1<redacted>", text)


def parse_http_origin(url: str) -> tuple[str, str, int]:
    """Strictly parse `(scheme, host, port)` for an HTTP(S) URL, mapping syntax/port errors to EgressError(400)."""
    cleaned = (url or "").strip()
    if not cleaned:
        raise EgressError("Media URL is empty", status_code=400, error_code="bad_media_url")
    if any(ch in cleaned for ch in ("\r", "\n", "\x00")):
        raise EgressError("Media URL contains forbidden control characters", status_code=400, error_code="bad_media_url")
    try:
        parsed = urlparse(cleaned)
    except ValueError as exc:
        raise EgressError("Malformed media URL", status_code=400, error_code="bad_media_url") from exc

    scheme = (parsed.scheme or "").lower()
    if scheme not in {"http", "https"}:
        raise EgressError(f"Disallowed URL scheme: {parsed.scheme!r}", status_code=422, error_code="egress_blocked")
    host = (parsed.hostname or "").strip().lower()
    if not host:
        raise EgressError("Media URL missing hostname", status_code=400, error_code="bad_media_url")
    try:
        raw_port = parsed.port
    except ValueError as exc:
        raise EgressError("Invalid port in media URL", status_code=400, error_code="bad_media_url") from exc
    port = raw_port if raw_port is not None else (443 if scheme == "https" else 80)
    if not (1 <= port <= 65535):
        raise EgressError("Invalid port in media URL", status_code=400, error_code="bad_media_url")
    return scheme, host, port


def origin_tuple(url: str) -> tuple[str, str, int]:
    return parse_http_origin(url)


def origin_string(url: str) -> str:
    scheme, host, port = parse_http_origin(url)
    formatted = f"[{host}]" if ":" in host else host
    return f"{scheme}://{formatted}:{port}"


def filter_source_headers(
    headers: dict[str, str] | None,
    *,
    strip_credentials: bool = False,
) -> dict[str, str]:
    """Allowlist safe media headers, reject CR/LF/NUL injection, optionally strip credentials."""
    if not headers:
        return {}
    clean: dict[str, str] = {}
    for raw_k, raw_v in headers.items():
        if raw_k is None or raw_v is None:
            continue
        k = str(raw_k).strip()
        v = str(raw_v).strip()
        if not k:
            continue
        if any(ch in k or ch in v for ch in ("\r", "\n", "\x00")):
            raise EgressError("Header contains forbidden control characters", status_code=400)
        kl = k.lower()
        if kl not in _ALLOWED_SOURCE_HEADERS:
            continue
        if strip_credentials and kl in _CREDENTIAL_HEADERS:
            continue
        clean[k] = v
    return clean


@dataclass(frozen=True)
class ValidatedTarget:
    url: str
    scheme: str
    host: str
    port: int
    pinned_ip: str
    all_ips: tuple[str, ...]


@dataclass(frozen=True)
class ValidatedCandidate:
    """Single policy-validated HTTP candidate with candidate-scoped headers and rewrite origin."""

    url: str
    headers: dict[str, str]
    extra_allowed_origins: tuple[str, ...]


_DNS_SEMAPHORE = threading.BoundedSemaphore(8)


class EgressPolicy:
    """Enforces URL scheme, port, rewrite, DNS A/AAAA IP, and local-directory policies."""

    def __init__(
        self,
        config: ServerConfig,
        *,
        resolver: ResolverFn | None = None,
        local_ips: frozenset[str] | None = None,
    ) -> None:
        self.config = config
        self._resolver = resolver or self._default_resolve
        self._local_ips = local_ips if local_ips is not None else discover_local_interface_ips()
        self._allowed_origins = frozenset(config.allow_origins)
        self._allowed_cidrs = config.allow_cidrs
        self._allowed_ports = set(config.allow_ports)
        for orig in self._allowed_origins:
            _, _, p = parse_http_origin(orig)
            self._allowed_ports.add(p)

    @staticmethod
    def _default_resolve(host: str, port: int) -> list[tuple[Any, ...]]:
        return socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)

    def apply_rewrites(self, raw_url: str) -> tuple[str, str | None]:
        """Validate pre-rewrite syntax/port and apply the first matching admin rewrite rule."""
        url = (raw_url or "").strip()
        parse_http_origin(url)

        for rule in self.config.url_rewrites:
            rewritten, matched = rule.apply(url)
            if matched:
                try:
                    rewritten_origin = origin_string(rewritten)
                except EgressError as exc:
                    raise EgressError("Configured URL rewrite produced invalid target", status_code=500) from exc
                LOGGER.info("Applied URL rewrite: %s -> %s", redact_url(url), redact_url(rewritten))
                return rewritten, rewritten_origin
        return url, None

    def _check_ip_allowed(
        self,
        addr: ipaddress.IPv4Address | ipaddress.IPv6Address,
        port: int,
        origin_allowed: bool,
    ) -> None:
        if addr in _METADATA_IPS:
            raise EgressError("Access to cloud metadata endpoint is forbidden", status_code=422)
        if port == self.config.port and (addr.is_loopback or str(addr) in self._local_ips):
            raise EgressError("Access to stereo-server's own listening port is forbidden", status_code=422)
        if addr.is_multicast or addr.is_unspecified:
            raise EgressError("Access to multicast/unspecified IP is forbidden", status_code=422)

        cidr_allowed = any(addr in net for net in self._allowed_cidrs)
        explicitly_allowed = origin_allowed or cidr_allowed

        if addr.is_loopback:
            if not explicitly_allowed:
                raise EgressError("Access to loopback address is forbidden", status_code=422)
            return

        if addr.is_link_local:
            raise EgressError("Access to link-local address is forbidden", status_code=422)

        is_cgnat = isinstance(addr, ipaddress.IPv4Address) and (addr in _CGNAT_NET)
        if addr.is_private or is_cgnat or addr.is_reserved:
            if not explicitly_allowed:
                raise EgressError(
                    "Access to private/internal network address is forbidden "
                    "(configure DREAM_STEREO_ALLOW_ORIGINS or DREAM_STEREO_ALLOW_CIDRS for trusted NAS or TUN Fake-IP)",
                    status_code=422,
                )

    def _resolve_with_deadline(self, host: str, port: int, deadline: float | None) -> list[tuple[Any, ...]]:
        if deadline is None:
            return self._resolver(host, port)
        rem = deadline - time.monotonic()
        if rem <= 0:
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")
        if not _DNS_SEMAPHORE.acquire(blocking=False):
            raise EgressError("DNS resolution concurrency budget exhausted", status_code=503, reason="upstream_timeout")
        done = threading.Event()
        result: list[tuple[Any, ...]] = []
        err: list[BaseException] = []

        def _worker() -> None:
            try:
                result.extend(self._resolver(host, port))
            except BaseException as exc:
                err.append(exc)
            finally:
                _DNS_SEMAPHORE.release()
                done.set()

        t = threading.Thread(target=_worker, name="egress-dns-resolve", daemon=True)
        t.start()
        if not done.wait(timeout=rem):
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")
        if err:
            raise err[0]
        return result

    def validate_and_resolve(
        self,
        url: str,
        *,
        extra_allowed_origins: Iterable[str] = (),
        deadline: float | None = None,
    ) -> ValidatedTarget:
        """Validate scheme, port, and EVERY resolved A/AAAA record before connecting."""
        cleaned = (url or "").strip()
        scheme, host, port = parse_http_origin(cleaned)

        formatted = f"[{host}]" if ":" in host else host
        orig = f"{scheme}://{formatted}:{port}"
        extra_set = frozenset(extra_allowed_origins)
        origin_allowed = orig in self._allowed_origins or orig in extra_set

        port_allowed = port in self._allowed_ports or (self.config.allow_high_ports and port >= 1024)
        if not origin_allowed and not port_allowed and port < 1024:
            raise EgressError(
                f"Outbound port {port} is not permitted by egress policy",
                status_code=422,
                reason="disallowed_port",
            )

        literal = unwrap_ip(host)
        resolved_ips: list[ipaddress.IPv4Address | ipaddress.IPv6Address] = []
        if literal is not None:
            resolved_ips.append(literal)
        else:
            try:
                infos = self._resolve_with_deadline(host, port, deadline)
            except EgressError:
                raise
            except OSError as exc:
                raise EgressError(
                    f"DNS resolution failed for {host!r}",
                    status_code=502,
                    reason="dns_failed",
                ) from exc
            seen: set[str] = set()
            for info in infos:
                sockaddr = info[4]
                if not sockaddr:
                    continue
                ip_obj = unwrap_ip(str(sockaddr[0]))
                if ip_obj is not None and str(ip_obj) not in seen:
                    seen.add(str(ip_obj))
                    resolved_ips.append(ip_obj)

        if not resolved_ips:
            raise EgressError(
                f"DNS returned no usable addresses for {host!r}",
                status_code=502,
                reason="dns_failed",
            )

        for ip_obj in resolved_ips:
            self._check_ip_allowed(ip_obj, port, origin_allowed)

        if not origin_allowed and not port_allowed:
            raise EgressError(
                f"Outbound port {port} is not permitted by egress policy",
                status_code=422,
                reason="disallowed_high_port",
            )

        all_ip_strs = tuple(str(ip) for ip in resolved_ips)
        return ValidatedTarget(
            url=cleaned,
            scheme=scheme,
            host=host,
            port=port,
            pinned_ip=all_ip_strs[0],
            all_ips=all_ip_strs,
        )

    def resolve_local_file(self, raw_path: str) -> Path:
        """Authorize a local file path only when strictly contained within DREAM_STEREO_ALLOW_LOCAL_DIRS."""
        if not self.config.allow_local_dirs:
            raise EgressError("Local file access is disabled by policy", status_code=422)
        if raw_path.lower().startswith("file:"):
            raise EgressError(
                "file:// URIs are not permitted; pass a path within DREAM_STEREO_ALLOW_LOCAL_DIRS",
                status_code=422,
            )
        if any(ch in raw_path for ch in ("\r", "\n", "\x00")):
            raise EgressError("Invalid local path", status_code=400, error_code="bad_media_url")

        candidate = Path(raw_path)
        if not candidate.is_absolute():
            raise EgressError("Local media path must be absolute", status_code=400, error_code="bad_media_url")

        if os.path.islink(str(candidate)):
            raise EgressError("Direct symlink media paths are forbidden", status_code=422)

        # Check root containment BEFORE strict existence check so probing outside roots never leaks 404 vs 422.
        non_strict_target = Path(os.path.realpath(str(candidate), strict=False))
        real_roots = [Path(os.path.realpath(str(root))) for root in self.config.allow_local_dirs]

        def _within_allowed(target: Path) -> bool:
            for real_root in real_roots:
                try:
                    target.relative_to(real_root)
                    return True
                except ValueError:
                    continue
            return False

        if not _within_allowed(non_strict_target):
            raise EgressError("Local media path escapes DREAM_STEREO_ALLOW_LOCAL_DIRS", status_code=422)

        try:
            real_target = Path(os.path.realpath(str(candidate), strict=True))
        except OSError as exc:
            raise EgressError("Local media file does not exist", status_code=404, error_code="media_not_found") from exc

        if not _within_allowed(real_target):
            raise EgressError("Local media path escapes DREAM_STEREO_ALLOW_LOCAL_DIRS", status_code=422)

        if not real_target.is_file():
            raise EgressError("Local media path is not a regular file", status_code=400, error_code="bad_media_url")

        return real_target


class ControlledHttpClient:
    """HTTP client enforcing EgressPolicy, DNS pinning, bounded redirects, credential stripping, and cancellation."""

    def __init__(
        self,
        policy: EgressPolicy,
        *,
        transport_factory: Callable[[ValidatedTarget], httpx.BaseTransport] | None = None,
    ) -> None:
        self.policy = policy
        self._transport_factory = transport_factory

    def _make_transport(
        self,
        target: ValidatedTarget,
        *,
        cancellation: CancellationScope | None = None,
    ) -> httpx.BaseTransport:
        if self._transport_factory is not None:
            return self._transport_factory(target)
        backend = PinnedNetworkBackend(lambda: target.pinned_ip, cancellation=cancellation)
        pool = httpcore.ConnectionPool(
            network_backend=backend,
            ssl_context=httpx.create_ssl_context(),
            max_connections=4,
            max_keepalive_connections=2,
        )
        return PoolTransport(pool)

    def open_stream(
        self,
        method: str,
        url: str,
        headers: dict[str, str] | None = None,
        *,
        extra_allowed_origins: Iterable[str] = (),
        range_header: str | None = None,
        cancellation: CancellationScope | None = None,
        timeout_s: float | None = None,
        deadline: float | None = None,
    ) -> tuple[httpx.Client, httpx.Response, str]:
        """Follow bounded redirects with per-hop egress check, cross-origin credential strip, and cancellation."""
        current_url = url
        initial_origin = parse_http_origin(url)
        base_headers = filter_source_headers(headers, strip_credentials=False)
        extra_set = frozenset(extra_allowed_origins)
        eff_timeout = max(0.05, timeout_s if timeout_s is not None else self.policy.config.egress_timeout_s)

        for hop in range(self.policy.config.max_redirects + 1):
            _check_scope_cancelled(cancellation)
            if deadline is not None:
                rem_pre = deadline - time.monotonic()
                if rem_pre <= 0:
                    raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")
            target = self.policy.validate_and_resolve(
                current_url,
                extra_allowed_origins=extra_set,
                deadline=deadline,
            )
            if deadline is not None:
                rem_hop = deadline - time.monotonic()
                if rem_hop <= 0:
                    raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")
                hop_timeout = max(0.05, min(rem_hop, eff_timeout))
            else:
                hop_timeout = eff_timeout
            cross_origin = parse_http_origin(current_url) != initial_origin
            req_headers = filter_source_headers(base_headers, strip_credentials=cross_origin)
            if range_header:
                req_headers["Range"] = range_header

            client = httpx.Client(
                transport=self._make_transport(target, cancellation=cancellation),
                follow_redirects=False,
                timeout=httpx.Timeout(hop_timeout, connect=min(8.0, hop_timeout)),
            )
            if cancellation is not None:
                try:
                    cancellation.register_client(client)
                except CancelledError as exc:
                    raise EgressError("Media request cancelled", status_code=503, reason="proxy_closed") from exc
            try:
                req = client.build_request(method, current_url, headers=req_headers)
                resp = client.send(req, stream=True)
            except Exception as exc:
                if cancellation is not None:
                    cancellation.unregister_client(client)
                try:
                    client.close()
                except UPSTREAM_STREAM_ERRORS as close_exc:
                    LOGGER.debug("Ignoring failed upstream client close error: %s", close_exc)
                if cancellation is not None and cancellation.is_cancelled:
                    raise EgressError("Media request cancelled", status_code=503, reason="proxy_closed") from exc
                if isinstance(exc, EgressError):
                    raise
                raise EgressError(
                    f"Upstream media connection failed: {redact_text(type(exc).__name__)}",
                    status_code=502,
                    reason="upstream_error",
                ) from exc

            if resp.status_code in _REDIRECT_CODES:
                location = resp.headers.get("location", "").strip()
                try:
                    resp.close()
                except UPSTREAM_STREAM_ERRORS as close_exc:
                    LOGGER.debug("Ignoring redirect response close error: %s", close_exc)
                if cancellation is not None:
                    cancellation.unregister_client(client)
                try:
                    client.close()
                except UPSTREAM_STREAM_ERRORS as close_exc:
                    LOGGER.debug("Ignoring redirect client close error: %s", close_exc)
                if not location:
                    raise EgressError("Upstream redirect missing Location header", status_code=502)
                if hop >= self.policy.config.max_redirects:
                    raise EgressError("Upstream media exceeded max redirect hops", status_code=502)
                current_url = urljoin(current_url, location)
                continue

            return client, resp, current_url

        raise EgressError("Upstream media exceeded max redirect hops", status_code=502)


def _is_hls_playlist(url: str, content_type: str) -> bool:
    ct = (content_type or "").split(";", 1)[0].strip().lower()
    if ct in _HLS_CONTENT_TYPES:
        return True
    path = urlparse(url).path.lower()
    return path.endswith(".m3u8") or path.endswith(".m3u")


def _is_dash_manifest(url: str, content_type: str) -> bool:
    ct = (content_type or "").split(";", 1)[0].strip().lower()
    if ct in _DASH_CONTENT_TYPES:
        return True
    return urlparse(url).path.lower().endswith(".mpd")


def validate_media_candidates(
    raw_source: str,
    headers: dict[str, str] | None,
    policy: EgressPolicy,
    *,
    backup_urls: Iterable[str] | None = None,
    deadline: float | None = None,
) -> tuple[list[ValidatedCandidate], Path | None]:
    """Validate an incoming source (+ optional backups) against EgressPolicy.

    Returns `(http_candidates, None)` for HTTP(S) sources or `([], local_path)` for authorized local files.
    Skips non-permitted public high-port mirrors and unresolvable DNS backups (never dialing them),
    while hard-rejecting any security violation (private IP, loopback, metadata, self-port, privileged port,
    disallowed scheme, or malformed URL/port).
    """
    raw = (raw_source or "").strip()
    if not raw:
        raise EgressError("Media source URL is required", status_code=400, error_code="bad_media_url")

    parsed = urlparse(raw)
    scheme = (parsed.scheme or "").lower()
    if scheme in {"http", "https"}:
        filter_source_headers(headers)
        primary_origin = parse_http_origin(raw)

        raw_list: list[str] = [raw]
        seen_raw: set[str] = {raw}
        for raw_b in backup_urls or ():
            cleaned = (raw_b or "").strip()
            if cleaned and cleaned not in seen_raw:
                seen_raw.add(cleaned)
                raw_list.append(cleaned)

        valid: list[ValidatedCandidate] = []
        skipped_err: EgressError | None = None

        for idx, raw_cand in enumerate(raw_list):
            if deadline is not None and time.monotonic() >= deadline:
                raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")
            rewritten, rewrite_origin = policy.apply_rewrites(raw_cand)
            extra = (rewrite_origin,) if rewrite_origin else ()
            try:
                policy.validate_and_resolve(rewritten, extra_allowed_origins=extra, deadline=deadline)
            except EgressError as exc:
                if exc.reason in ("disallowed_high_port", "dns_failed"):
                    LOGGER.info(
                        "Skipping unavailable candidate #%d (%s): %s",
                        idx,
                        exc.reason,
                        redact_url(raw_cand),
                    )
                    if skipped_err is None:
                        skipped_err = exc
                    continue
                raise

            is_cross_origin = parse_http_origin(raw_cand) != primary_origin
            cand_headers = filter_source_headers(headers, strip_credentials=is_cross_origin)
            valid.append(
                ValidatedCandidate(
                    url=rewritten,
                    headers=cand_headers,
                    extra_allowed_origins=extra,
                )
            )

        if not valid:
            if skipped_err is not None:
                raise skipped_err
            raise EgressError("No permitted media candidate URLs", status_code=403)
        return valid, None

    if scheme and not (os.name == "nt" and len(scheme) == 1 and raw[1:2] == ":"):
        raise EgressError(f"Disallowed media scheme: {scheme!r}", status_code=403)

    local_file = policy.resolve_local_file(raw)
    return [], local_file


def probe_candidate_http_fast(
    candidate: ValidatedCandidate,
    http_client: ControlledHttpClient,
    *,
    cancellation: CancellationScope | None = None,
    timeout_s: float | None = None,
    deadline: float | None = None,
) -> tuple[bool, EgressError | None]:
    """Lightweight first-chunk GET fast-reject probe bounded by `deadline` across DNS, redirects, and body."""
    client: httpx.Client | None = None
    resp: httpx.Response | None = None
    deadline_fired = threading.Event()
    probe_scope = CancellationScope(
        on_cancel_error=lambda: EgressError(
            "Media preparation exceeded time budget" if deadline_fired.is_set() else "Media request cancelled",
            status_code=502 if deadline_fired.is_set() else 503,
            reason="upstream_timeout" if deadline_fired.is_set() else "proxy_closed",
        )
    )
    timer: threading.Timer | None = None
    if cancellation is not None:
        cancellation.add_cancel_listener(probe_scope.cancel)
    if deadline is not None:
        rem = deadline - time.monotonic()
        if rem <= 0:
            if cancellation is not None:
                cancellation.remove_cancel_listener(probe_scope.cancel)
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")

        def _expire() -> None:
            deadline_fired.set()
            probe_scope.cancel()

        timer = threading.Timer(max(0.01, rem), _expire)
        timer.daemon = True
        timer.start()

    try:
        client, resp, final_url = http_client.open_stream(
            "GET",
            candidate.url,
            headers=candidate.headers,
            extra_allowed_origins=candidate.extra_allowed_origins,
            range_header=f"bytes=0-{_PROBE_RANGE_BYTES - 1}",
            cancellation=probe_scope,
            timeout_s=timeout_s,
            deadline=deadline,
        )
        ctype = resp.headers.get("content-type", "application/octet-stream")
        if _is_dash_manifest(final_url, ctype):
            raise EgressError(
                "DASH manifests are not supported",
                status_code=415,
                reason="unsupported_media_type",
            )
        if resp.status_code not in (200, 206):
            return False, EgressError(
                f"Upstream media candidate returned HTTP {resp.status_code}",
                status_code=502,
                reason="upstream_error",
            )

        expected_len: int | None = None
        raw_cl = resp.headers.get("content-length")
        if raw_cl is not None:
            try:
                expected_len = int(raw_cl)
            except ValueError:
                expected_len = None

        read_bytes = 0
        for chunk in resp.iter_bytes(chunk_size=_PROBE_RANGE_BYTES):
            if cancellation is not None and cancellation.is_cancelled:
                raise EgressError("Media request cancelled", status_code=503, reason="proxy_closed")
            if deadline_fired.is_set() or (deadline is not None and time.monotonic() >= deadline):
                raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")
            if chunk:
                read_bytes += len(chunk)
            if read_bytes >= _PROBE_RANGE_BYTES:
                break
        if deadline_fired.is_set() or (deadline is not None and time.monotonic() >= deadline):
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")
        if expected_len is not None and expected_len > 0 and read_bytes < min(expected_len, _PROBE_RANGE_BYTES):
            return False, EgressError(
                "Upstream media candidate returned truncated initial body",
                status_code=502,
                reason="upstream_error",
            )
        return True, None
    except EgressError as exc:
        if deadline_fired.is_set() or exc.reason == "upstream_timeout":
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout") from exc
        if exc.status_code in (403, 415, 422, 503):
            raise
        return False, exc
    except UPSTREAM_STREAM_ERRORS as exc:
        if cancellation is not None and cancellation.is_cancelled:
            raise EgressError("Media request cancelled", status_code=503, reason="proxy_closed") from exc
        if deadline_fired.is_set() or (deadline is not None and time.monotonic() >= deadline):
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout") from exc
        return False, EgressError(
            f"Upstream media probe failed: {redact_text(type(exc).__name__)}",
            status_code=502,
            reason="upstream_error",
        )
    finally:
        if timer is not None:
            timer.cancel()
        if cancellation is not None:
            cancellation.remove_cancel_listener(probe_scope.cancel)
        if resp is not None:
            try:
                resp.close()
            except UPSTREAM_STREAM_ERRORS:
                pass
        if client is not None:
            probe_scope.unregister_client(client)
            try:
                client.close()
            except UPSTREAM_STREAM_ERRORS:
                pass
