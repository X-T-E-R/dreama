# SPDX-License-Identifier: GPL-3.0-or-later
"""Open-source release hygiene gate: zero private IPs, userinfo URLs, personal paths, or binary weights."""

from __future__ import annotations

import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

_FORBIDDEN_WEIGHT_EXTS = {".pt", ".pth", ".safetensors", ".onnx", ".ckpt", ".bin", ".engine"}

# Generic RFC1918 and RFC6598 (100.64.0.0/10 CGNAT / Tailscale) IPv4 literals
_GENERIC_PRIVATE_IP_RE = re.compile(
    r"\b(?:10\.\d{1,3}\.\d{1,3}\.\d{1,3}"
    r"|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}"
    r"|192\.168\.\d{1,3}\.\d{1,3}"
    r"|100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3})\b"
)

# Explicit network/metadata policy constants legitimately present in egress/security classifiers
_ALLOWED_POLICY_IP_LITERALS = frozenset({"100.64.0.0", "100.100.100.200"})

# URLs embedding credentials in userinfo (http://user:pass@host)
_USERINFO_URL_RE = re.compile(r"https?://[^/\s:@]+:[^/\s@]+@", re.IGNORECASE)

# Hardcoded local developer home paths (Windows / macOS / Linux)
_PERSONAL_HOME_PATH_RE = re.compile(
    r"(?:[A-Za-z]:[/\\]Users[/\\][^/\s\"'\\]+|/Users/[^/\s\"']+|/home/[^/\s\"']+)"
)


def test_open_source_hygiene_in_stereo_server_tree() -> None:
    hits: list[str] = []
    for path in ROOT.rglob("*"):
        if not path.is_file():
            continue
        if any(part in {".venv", "__pycache__", ".pytest_cache", "build", "dist"} for part in path.parts):
            continue
        rel = path.relative_to(ROOT)
        if path.suffix.lower() in _FORBIDDEN_WEIGHT_EXTS:
            hits.append(f"Binary weight committed: {rel}")
            continue
        try:
            text = path.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        if "tests" not in rel.parts:
            for m in _GENERIC_PRIVATE_IP_RE.finditer(text):
                if m.group(0) not in _ALLOWED_POLICY_IP_LITERALS:
                    hits.append(f"{rel} contains non-documentation private IP literal: {m.group(0)!r}")
            for m in _USERINFO_URL_RE.finditer(text):
                hits.append(f"{rel} contains URL with embedded credentials: {m.group(0)!r}")
            for m in _PERSONAL_HOME_PATH_RE.finditer(text):
                hits.append(f"{rel} contains hardcoded local user home path: {m.group(0)!r}")
    assert not hits, "Open-source hygiene violations:\n" + "\n".join(hits)
