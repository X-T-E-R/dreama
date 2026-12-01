# SPDX-License-Identifier: GPL-3.0-or-later
"""Command-line entrypoint for Dreama Remote GPU Stereo Streaming Server."""

from __future__ import annotations

import argparse
import logging
import os
import sys
from pathlib import Path

import uvicorn

from . import __version__
from .config import load_config
from .security import validate_bind_policy
from .server import create_app


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="dreama-stereo-server",
        description="Dreama open-source remote GPU 2D-to-3D stereo streaming server",
    )
    parser.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    parser.add_argument("--env-file", type=Path, default=None, help="Path to .env configuration file")
    parser.add_argument("--host", default=None, help="Bind host (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=None, help="Bind port (default: 9979)")
    parser.add_argument("--weights-dir", type=Path, default=None, help="Directory containing model weights")
    parser.add_argument("--device", default=None, help="Compute device: auto | cuda | mps | cpu")
    parser.add_argument("--log-level", default=None, help="Logging level (INFO, DEBUG, WARNING)")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    env_overrides = dict(os.environ)
    if args.host is not None:
        env_overrides["DREAM_STEREO_HOST"] = args.host
    if args.port is not None:
        env_overrides["DREAM_STEREO_PORT"] = str(args.port)
    if args.weights_dir is not None:
        env_overrides["DREAM_STEREO_WEIGHTS_DIR"] = str(args.weights_dir)
    if args.device is not None:
        env_overrides["DREAM_STEREO_DEVICE"] = args.device
    if args.log_level is not None:
        env_overrides["DREAM_STEREO_LOG_LEVEL"] = args.log_level

    config = load_config(environ=env_overrides, env_file=args.env_file)
    logging.basicConfig(
        level=getattr(logging, config.log_level, logging.INFO),
        format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
    )

    try:
        validate_bind_policy(config)
    except ValueError as exc:
        logging.getLogger("stereo_server.cli").error("%s", exc)
        return 2

    app = create_app(config)
    uvicorn.run(
        app,
        host=config.host,
        port=config.port,
        log_level=config.log_level.lower(),
        access_log=False,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
