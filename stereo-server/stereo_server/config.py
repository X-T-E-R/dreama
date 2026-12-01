# SPDX-License-Identifier: GPL-3.0-or-later
"""Configuration loading for Dreama Stereo Server (zero private defaults)."""

from __future__ import annotations

import ipaddress
import json
import os
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Mapping
from urllib.parse import urlparse


@dataclass(frozen=True)
class UrlRewriteRule:
    """Admin-configured URL rewrite rule (prefix or regex)."""

    match_prefix: str | None = None
    replace_prefix: str | None = None
    match_regex: str | None = None
    replace: str | None = None

    def apply(self, url: str) -> tuple[str, bool]:
        if self.match_prefix and self.replace_prefix is not None:
            if url.lower().startswith(self.match_prefix.lower()):
                return self.replace_prefix + url[len(self.match_prefix) :], True
            return url, False
        if self.match_regex and self.replace is not None:
            compiled = re.compile(self.match_regex, re.IGNORECASE)
            if compiled.search(url):
                return compiled.sub(self.replace, url, count=1), True
        return url, False


@dataclass(frozen=True)
class ServerConfig:
    """Immutable runtime configuration loaded from env / CLI / .env."""

    host: str = "127.0.0.1"
    port: int = 9979
    token: str = ""
    allow_private_lan: bool = False
    public_origin: str = ""
    trusted_hosts: tuple[str, ...] = ()

    # Egress policy (fail-closed by default)
    allow_cidrs: tuple[ipaddress.IPv4Network | ipaddress.IPv6Network, ...] = ()
    allow_origins: tuple[str, ...] = ()
    allow_ports: frozenset[int] = frozenset({80, 443})
    allow_high_ports: bool = False
    allow_local_dirs: tuple[Path, ...] = ()
    url_rewrites: tuple[UrlRewriteRule, ...] = ()
    max_redirects: int = 5
    egress_timeout_s: float = 15.0

    # Compute & models
    device: str = "auto"
    hwaccel_decode: str = "auto"  # "auto" | "cuda" | "off"
    weights_dir: Path = Path("weights")
    use_cuda_graph: bool = True
    enable_hardsub_guard: bool = True
    enable_enhancer: bool = True
    vsr_max_out_h: int = 2160
    scene_cut_threshold: float = 0.18
    enable_research_models: bool = False
    research_module_dir: Path | None = None
    dav2_normalize: str = "auto"  # "auto" | "none" | "imagenet"
    dav2_width: int = 560
    dav2_height: int = 322

    # Pipeline limits & lifecycle
    eye_width: int = 1920
    eye_height: int = 1080
    max_sessions: int = 1
    unclaimed_timeout_s: float = 15.0
    idle_timeout_s: float = 25.0
    disconnect_grace_s: float = 3.0
    stall_timeout_s: float = 20.0
    stop_join_timeout_s: float = 5.0
    max_audio_buffer_bytes: int = 16 * 1024 * 1024
    max_audio_skew_s: float = 20.0
    max_ts_queue_bytes: int = 8 * 1024 * 1024
    ticket_ttl_s: int = 3600
    log_level: str = "INFO"


def _parse_bool(raw: str | None, default: bool = False) -> bool:
    if raw is None or raw.strip() == "":
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def _parse_csv(raw: str | None) -> tuple[str, ...]:
    if not raw:
        return ()
    return tuple(item.strip() for item in raw.split(",") if item.strip())


def _parse_cidrs(raw: str | None) -> tuple[ipaddress.IPv4Network | ipaddress.IPv6Network, ...]:
    nets: list[ipaddress.IPv4Network | ipaddress.IPv6Network] = []
    for item in _parse_csv(raw):
        nets.append(ipaddress.ip_network(item, strict=False))
    return tuple(nets)


def _parse_origins(raw: str | None) -> tuple[str, ...]:
    origins: list[str] = []
    for item in _parse_csv(raw):
        parsed = urlparse(item)
        if parsed.scheme not in {"http", "https"} or not parsed.hostname:
            raise ValueError(f"Invalid DREAM_STEREO_ALLOW_ORIGINS entry: {item!r}")
        port = parsed.port or (443 if parsed.scheme == "https" else 80)
        host = parsed.hostname.lower()
        if ":" in host:
            host = f"[{host}]"
        origins.append(f"{parsed.scheme.lower()}://{host}:{port}")
    return tuple(origins)


def _parse_ports(raw: str | None) -> frozenset[int]:
    ports = {80, 443}
    for item in _parse_csv(raw):
        p = int(item)
        if not (1 <= p <= 65535):
            raise ValueError(f"Invalid port in DREAM_STEREO_ALLOW_PORTS: {p}")
        ports.add(p)
    return frozenset(ports)


def _parse_local_dirs(raw: str | None) -> tuple[Path, ...]:
    if not raw:
        return ()
    sep = os.pathsep
    parts = [p.strip() for p in raw.split(sep) if p.strip()]
    return tuple(Path(os.path.realpath(p)) for p in parts)


def _parse_rewrites(raw: str | None) -> tuple[UrlRewriteRule, ...]:
    if not raw or not raw.strip():
        return ()
    parsed = json.loads(raw)
    if not isinstance(parsed, list):
        raise ValueError("DREAM_STEREO_URL_REWRITES must be a JSON array")
    rules: list[UrlRewriteRule] = []
    for idx, entry in enumerate(parsed):
        if not isinstance(entry, dict):
            raise ValueError(f"Rewrite rule #{idx} must be an object")
        rule = UrlRewriteRule(
            match_prefix=entry.get("match_prefix"),
            replace_prefix=entry.get("replace_prefix"),
            match_regex=entry.get("match_regex"),
            replace=entry.get("replace"),
        )
        if not (
            (rule.match_prefix and rule.replace_prefix is not None)
            or (rule.match_regex and rule.replace is not None)
        ):
            raise ValueError(
                f"Rewrite rule #{idx} must provide either (match_prefix, replace_prefix) or (match_regex, replace)"
            )
        rules.append(rule)
    return tuple(rules)


def load_dotenv_file(env_path: Path) -> dict[str, str]:
    """Minimal dependency-free .env file parser (handles UTF-8 BOM from Windows editors)."""
    result: dict[str, str] = {}
    if not env_path.is_file():
        return result
    for raw_line in env_path.read_text(encoding="utf-8-sig").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip()
        if len(val) >= 2 and val[0] == val[-1] and val[0] in {"'", '"'}:
            val = val[1:-1]
        if key:
            result[key] = val
    return result


def load_config(
    environ: Mapping[str, str] | None = None,
    env_file: Path | str | None = None,
) -> ServerConfig:
    """Build ServerConfig from optional .env file and process environment (env wins)."""
    merged: dict[str, str] = {}
    source_env = environ if environ is not None else os.environ

    candidate_env_file = env_file or source_env.get("DREAM_STEREO_ENV_FILE")
    if candidate_env_file:
        merged.update(load_dotenv_file(Path(candidate_env_file)))
    elif environ is None:
        default_dotenv = Path(".env")
        if default_dotenv.is_file():
            merged.update(load_dotenv_file(default_dotenv))

    for k, v in source_env.items():
        if k.startswith("DREAM_STEREO_"):
            merged[k] = v

    def get(name: str, default: str = "") -> str:
        return merged.get(f"DREAM_STEREO_{name}", default)

    public_origin = get("PUBLIC_ORIGIN", "").strip().rstrip("/")
    if public_origin:
        p = urlparse(public_origin)
        if p.scheme not in {"http", "https"} or not p.hostname:
            raise ValueError(f"Invalid DREAM_STEREO_PUBLIC_ORIGIN: {public_origin!r}")

    research_dir_raw = get("RESEARCH_MODULE_DIR", "").strip()
    research_dir = Path(research_dir_raw) if research_dir_raw else None

    eye_w = max(256, int(get("EYE_WIDTH", "1920")))
    eye_h = max(144, int(get("EYE_HEIGHT", "1080")))
    # Enforce even dimensions for YUV420P
    eye_w -= eye_w % 2
    eye_h -= eye_h % 2

    max_sessions = int(get("MAX_SESSIONS", "1"))
    if max_sessions != 1:
        raise ValueError(
            "DREAM_STEREO_MAX_SESSIONS must be 1 (GPU CUDA Graph static buffers and temporal depth state are single-session)"
        )

    return ServerConfig(
        host=get("HOST", "127.0.0.1").strip() or "127.0.0.1",
        port=int(get("PORT", "9979")),
        token=get("TOKEN", "").strip(),
        allow_private_lan=_parse_bool(get("ALLOW_PRIVATE_LAN"), False),
        public_origin=public_origin,
        trusted_hosts=_parse_csv(get("TRUSTED_HOSTS")),
        allow_cidrs=_parse_cidrs(get("ALLOW_CIDRS")),
        allow_origins=_parse_origins(get("ALLOW_ORIGINS")),
        allow_ports=_parse_ports(get("ALLOW_PORTS")),
        allow_high_ports=_parse_bool(get("ALLOW_HIGH_PORTS"), False),
        allow_local_dirs=_parse_local_dirs(get("ALLOW_LOCAL_DIRS")),
        url_rewrites=_parse_rewrites(get("URL_REWRITES")),
        max_redirects=max(0, min(10, int(get("MAX_REDIRECTS", "5")))),
        egress_timeout_s=max(2.0, float(get("EGRESS_TIMEOUT_S", "15.0"))),
        device=get("DEVICE", "auto").strip().lower() or "auto",
        hwaccel_decode=get("HWACCEL_DECODE", "auto").strip().lower() or "auto",
        weights_dir=Path(get("WEIGHTS_DIR", "weights").strip() or "weights"),
        use_cuda_graph=_parse_bool(get("USE_CUDA_GRAPH"), True),
        enable_hardsub_guard=_parse_bool(get("HARDSUB_GUARD"), True),
        enable_enhancer=_parse_bool(get("ENABLE_ENHANCER"), True),
        vsr_max_out_h=max(0, int(get("VSR_MAX_OUT_H", "2160"))),
        scene_cut_threshold=max(0.01, min(1.0, float(get("SCENE_CUT_THRESHOLD", "0.18")))),
        enable_research_models=_parse_bool(get("ENABLE_RESEARCH_MODELS"), False),
        research_module_dir=research_dir,
        dav2_normalize=get("DAV2_NORMALIZE", "auto").strip().lower() or "auto",
        dav2_width=max(140, int(get("DAV2_WIDTH", "560"))),
        dav2_height=max(140, int(get("DAV2_HEIGHT", "322"))),
        eye_width=eye_w,
        eye_height=eye_h,
        max_sessions=max_sessions,
        unclaimed_timeout_s=max(2.0, float(get("UNCLAIMED_TIMEOUT_S", "15.0"))),
        idle_timeout_s=max(3.0, float(get("IDLE_TIMEOUT_S", "25.0"))),
        disconnect_grace_s=max(0.5, float(get("DISCONNECT_GRACE_S", "3.0"))),
        stall_timeout_s=max(2.0, float(get("STALL_TIMEOUT_S", "20.0"))),
        stop_join_timeout_s=max(0.1, float(get("STOP_JOIN_TIMEOUT_S", "5.0"))),
        max_audio_buffer_bytes=max(256 * 1024, int(get("MAX_AUDIO_BUFFER_BYTES", str(16 * 1024 * 1024)))),
        max_audio_skew_s=max(2.0, float(get("MAX_AUDIO_SKEW_S", "20.0"))),
        max_ts_queue_bytes=max(256 * 1024, int(get("MAX_TS_QUEUE_BYTES", str(8 * 1024 * 1024)))),
        ticket_ttl_s=max(30, int(get("TICKET_TTL_S", "3600"))),
        log_level=get("LOG_LEVEL", "INFO").strip().upper() or "INFO",
    )
