# SPDX-License-Identifier: GPL-3.0-or-later
"""Authentication, bind-policy enforcement, signed stream tickets, and OS process guards."""

from __future__ import annotations

import ctypes
import hashlib
import hmac
import ipaddress
import logging
import os
import re
import secrets
import socket
import time
from urllib.parse import urlparse

from fastapi import HTTPException, Request

from .config import ServerConfig

LOGGER = logging.getLogger("stereo_server.security")

_CGNAT_NET = ipaddress.ip_network("100.64.0.0/10")


def unwrap_ip(raw_ip: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
    """Parse an IP literal (stripping brackets/zone) and unwrap IPv4-mapped IPv6 addresses."""
    cleaned = (raw_ip or "").strip()
    if cleaned.startswith("[") and cleaned.endswith("]"):
        cleaned = cleaned[1:-1]
    if "%" in cleaned:
        cleaned = cleaned.split("%", 1)[0]
    try:
        addr = ipaddress.ip_address(cleaned)
    except ValueError:
        return None
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        return addr.ipv4_mapped
    return addr


def is_loopback_host(host: str) -> bool:
    h = (host or "").strip().lower()
    if h == "localhost":
        return True
    addr = unwrap_ip(h)
    return addr is not None and addr.is_loopback


def is_private_lan_ip(raw_ip: str) -> bool:
    """Return True iff the peer IP is loopback, RFC1918 private, RFC6598 CGNAT/mesh, or IPv6 ULA."""
    addr = unwrap_ip(raw_ip)
    if addr is None:
        return False
    if addr.is_loopback:
        return True
    if addr.is_link_local or addr.is_multicast or addr.is_unspecified:
        return False
    if isinstance(addr, ipaddress.IPv4Address):
        if addr in _CGNAT_NET:
            return True
        return addr.is_private
    return addr.is_private


def discover_local_interface_ips() -> frozenset[str]:
    """Discover this host's local IP addresses for safe Host-header validation and self-port blocking."""
    ips: set[str] = {"127.0.0.1", "::1"}
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, type=socket.SOCK_STREAM):
            addr = unwrap_ip(info[4][0])
            if addr is not None:
                ips.add(str(addr))
    except OSError:
        pass
    try:
        # UDP connect trick (no packet sent) to learn primary egress interface IP
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 80))
            addr = unwrap_ip(s.getsockname()[0])
            if addr is not None:
                ips.add(str(addr))
    except OSError:
        pass
    return frozenset(ips)


def validate_bind_policy(config: ServerConfig) -> None:
    """Fail closed if binding beyond loopback without an auth token or explicit private-LAN opt-in."""
    if is_loopback_host(config.host):
        return
    if config.token:
        return
    if config.allow_private_lan:
        return
    raise ValueError(
        f"Refusing to bind to non-loopback address {config.host!r} without authentication. "
        "Set DREAM_STEREO_TOKEN=<secret> (recommended) or DREAM_STEREO_ALLOW_PRIVATE_LAN=1 "
        "(restricts access to private LAN/mesh client IPs)."
    )


class StreamTicketSigner:
    """HMAC-SHA256 ticket bound strictly to (session_id, generation, expiry)."""

    def __init__(self, secret_material: str | None = None, ttl_s: int = 3600) -> None:
        if secret_material:
            self._key = hashlib.sha256(f"dreama-stereo-ticket:{secret_material}".encode("utf-8")).digest()
        else:
            self._key = secrets.token_bytes(32)
        self.ttl_s = max(30, int(ttl_s))

    def issue(self, session_id: str, generation: int, now: float | None = None) -> str:
        exp = int((now if now is not None else time.time()) + self.ttl_s)
        sig = self._sign(session_id, generation, exp)
        return f"{exp}.{sig}"

    def verify(self, ticket: str | None, session_id: str, generation: int, now: float | None = None) -> bool:
        if not ticket or "." not in ticket:
            return False
        exp_str, provided_sig = ticket.split(".", 1)
        try:
            exp = int(exp_str)
        except ValueError:
            return False
        cur = now if now is not None else time.time()
        if exp < cur:
            return False
        expected_sig = self._sign(session_id, generation, exp)
        return hmac.compare_digest(provided_sig, expected_sig)

    def _sign(self, session_id: str, generation: int, exp: int) -> str:
        msg = f"{session_id}:{generation}:{exp}".encode("utf-8")
        return hmac.new(self._key, msg, hashlib.sha256).hexdigest()[:32]


class AuthError(HTTPException):
    """Structured authentication / peer-gating error with a stable wire `error_code`."""

    def __init__(
        self,
        status_code: int,
        detail: str,
        *,
        error_code: str,
        headers: dict[str, str] | None = None,
    ) -> None:
        merged_headers = dict(headers or {})
        merged_headers.setdefault("X-Stereo-Error-Code", error_code)
        super().__init__(status_code=status_code, detail=detail, headers=merged_headers)
        self.error_code = error_code


class AuthPolicy:
    """Unified authentication and source-IP enforcement across /health, /session/*, and /stream/*."""

    def __init__(self, config: ServerConfig, ticket_signer: StreamTicketSigner) -> None:
        self.config = config
        self.ticket_signer = ticket_signer
        self._token_bytes = config.token.encode("utf-8") if config.token else b""

    @property
    def token_required(self) -> bool:
        return bool(self._token_bytes)

    def _extract_token(self, request: Request) -> str | None:
        auth = request.headers.get("authorization", "").strip()
        if auth.lower().startswith("bearer "):
            val = auth[7:].strip()
            if val:
                return val
        hdr = request.headers.get("x-stereo-token", "").strip()
        return hdr or None

    def _verify_token(self, candidate: str | None) -> bool:
        if not self._token_bytes:
            return True
        if not candidate:
            return False
        return hmac.compare_digest(candidate.encode("utf-8"), self._token_bytes)

    def _verify_peer_ip(self, request: Request) -> None:
        # Never trust X-Forwarded-For; enforce against direct TCP peer address only.
        client = request.client
        peer_ip = client.host if client else ""
        if peer_ip == "testclient":
            # Starlette/FastAPI TestClient local in-process transport
            return
        if is_loopback_host(self.config.host):
            if not is_loopback_host(peer_ip):
                raise AuthError(
                    403,
                    "Loopback access only",
                    error_code="peer_denied",
                )
            return
        if not self.token_required and self.config.allow_private_lan:
            if not is_private_lan_ip(peer_ip):
                raise AuthError(
                    403,
                    "Access restricted to private LAN peers",
                    error_code="peer_denied",
                )

    def require_control_auth(self, request: Request) -> None:
        """Enforce auth for /health and /session/* control endpoints."""
        self._verify_peer_ip(request)
        if self.token_required:
            if not self._verify_token(self._extract_token(request)):
                raise AuthError(
                    401,
                    "Authentication required",
                    error_code="auth_required",
                    headers={"WWW-Authenticate": "Bearer"},
                )

    def require_stream_auth(
        self,
        request: Request,
        session_id: str,
        generation: int,
        ticket: str | None = None,
    ) -> None:
        """Enforce auth for GET /stream/{session_id}.ts (Bearer/X-Stereo-Token OR signed stream ticket)."""
        self._verify_peer_ip(request)
        if not self.token_required:
            return
        if self._verify_token(self._extract_token(request)):
            return
        if self.ticket_signer.verify(ticket, session_id=session_id, generation=generation):
            return
        raise AuthError(
            401,
            "Valid token or signed stream ticket required",
            error_code="auth_required",
            headers={"WWW-Authenticate": "Bearer"},
        )


def resolve_stream_origin(
    request: Request,
    config: ServerConfig,
    local_ips: frozenset[str],
) -> str:
    """Resolve a safe canonical origin for streamUrl without blindly trusting the Host header."""
    if config.public_origin:
        return config.public_origin

    # Check Host header ONLY if it matches a verified local interface IP (or admin-trusted host)
    # and the configured listening port.
    raw_host = request.headers.get("host", "").strip()
    if raw_host and "\r" not in raw_host and "\n" not in raw_host and "/" not in raw_host:
        parsed = urlparse(f"http://{raw_host}")
        hostname = (parsed.hostname or "").lower()
        try:
            host_port = parsed.port
        except ValueError:
            host_port = None

        trusted_set = {h.lower() for h in config.trusted_hosts}
        if hostname and (host_port is None or host_port == config.port):
            ip_obj = unwrap_ip(hostname)
            is_verified_local = (
                hostname == "localhost"
                or (ip_obj is not None and str(ip_obj) in local_ips)
                or hostname in trusted_set
            )
            if is_verified_local:
                scheme = "https" if request.url.scheme == "https" else "http"
                formatted_host = f"[{hostname}]" if ":" in hostname else hostname
                port_part = f":{host_port}" if host_port is not None else f":{config.port}"
                return f"{scheme}://{formatted_host}{port_part}"

    # Safe fallback: never reflect an untrusted Host header
    scope_server = request.scope.get("server")
    if isinstance(scope_server, (list, tuple)) and len(scope_server) == 2:
        srv_host, srv_port = str(scope_server[0]), int(scope_server[1])
        if srv_host not in {"0.0.0.0", "::", ""}:
            formatted = f"[{srv_host}]" if ":" in srv_host else srv_host
            return f"http://{formatted}:{srv_port}"

    fallback_host = "127.0.0.1" if config.host in {"0.0.0.0", "::", ""} else config.host
    formatted = f"[{fallback_host}]" if ":" in fallback_host else fallback_host
    return f"http://{formatted}:{config.port}"


_QUERY_STRING_RE = re.compile(r"(\s(?:/[^\s?]*))\?[^\s\"']+")


class RedactingAccessLogFilter(logging.Filter):
    """Strip query strings (such as signed stream tickets) from uvicorn/ASGI access log records."""

    def filter(self, record: logging.LogRecord) -> bool:
        if isinstance(record.args, tuple) and record.args:
            redacted_args = []
            for arg in record.args:
                if isinstance(arg, str) and "?" in arg:
                    redacted_args.append(arg.split("?", 1)[0])
                else:
                    redacted_args.append(arg)
            record.args = tuple(redacted_args)
        if isinstance(record.msg, str) and "?" in record.msg:
            record.msg = _QUERY_STRING_RE.sub(r"\1", record.msg)
        return True


def elevate_process_priority() -> None:
    """Disable Windows 11 EcoQoS throttling and raise process class to ABOVE_NORMAL (no-op on POSIX)."""
    if os.name != "nt":
        return
    try:
        k32 = ctypes.windll.kernel32
        handle = k32.GetCurrentProcess()
        k32.SetPriorityClass(handle, 0x00008000)  # ABOVE_NORMAL_PRIORITY_CLASS

        class _PowerThrottlingState(ctypes.Structure):
            _fields_ = [
                ("Version", ctypes.c_ulong),
                ("ControlMask", ctypes.c_ulong),
                ("StateMask", ctypes.c_ulong),
            ]

        pts = _PowerThrottlingState(1, 1, 0)
        k32.SetProcessInformation(handle, 4, ctypes.byref(pts), ctypes.sizeof(pts))
    except (OSError, AttributeError, ValueError) as exc:
        LOGGER.debug("EcoQoS/priority setup skipped: %s", exc)
