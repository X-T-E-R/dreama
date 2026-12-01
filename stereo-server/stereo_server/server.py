# SPDX-License-Identifier: GPL-3.0-or-later
"""FastAPI HTTP daemon for Dreama Remote GPU Stereo Streaming (DASH + VSR + RIFE)."""

from __future__ import annotations

import asyncio
import logging
import threading
import time
from contextlib import asynccontextmanager
from typing import Any, AsyncIterator

import torch
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import AliasChoices, BaseModel, Field

from . import __version__
from .config import ServerConfig, load_config
from .egress import ControlledHttpClient, EgressError, EgressPolicy
from .encoders import EncoderCapabilities, detect_encoder_capabilities
from .engines import EngineRegistry, EngineUnavailableError, describe_compute_device
from .enhancer import VideoEnhancer
from .pipeline import PipelineError, SessionBusyError, SessionManager
from .security import (
    AuthError,
    AuthPolicy,
    RedactingAccessLogFilter,
    StreamTicketSigner,
    discover_local_interface_ips,
    elevate_process_priority,
    resolve_stream_origin,
    validate_bind_policy,
)
from .session_lifecycle import SessionDrainingError
from .warp import DEFAULT_SEPARATION_AT_1X, MAX_MULTIPLIER, MAX_SEPARATION, StereoWarper

LOGGER = logging.getLogger("stereo_server.server")


class StartSessionRequest(BaseModel):
    url: str = Field(..., min_length=1)
    headers: dict[str, str] | None = None
    backupUrls: list[str] = Field(
        default_factory=list,
        max_length=16,
        validation_alias=AliasChoices("backupUrls", "backup_urls"),
    )
    audioUrl: str | None = Field(
        default=None,
        validation_alias=AliasChoices("audioUrl", "audio_url"),
    )
    audioBackupUrls: list[str] = Field(
        default_factory=list,
        max_length=16,
        validation_alias=AliasChoices("audioBackupUrls", "audio_backup_urls"),
    )
    audioHeaders: dict[str, str] | None = Field(
        default=None,
        validation_alias=AliasChoices("audioHeaders", "audio_headers"),
    )
    startMs: int = Field(default=0, ge=0)
    engine: str = Field(default="ultimate_dav2")
    multiplier: float | None = Field(default=None, ge=0.0, le=MAX_MULTIPLIER)
    separation: float | None = Field(default=None, ge=0.0, le=MAX_SEPARATION)
    convergence: float | None = Field(default=None, ge=-1.0, le=1.0)
    codec: str | None = Field(default=None)
    inpaint: bool = Field(default=False)
    audioTrackIndex: int = Field(default=0, ge=0)
    vsrMode: str | None = Field(default=None)
    vfiMode: str | None = Field(default=None)


class UpdateParamsRequest(BaseModel):
    multiplier: float | None = Field(default=None, ge=0.0, le=MAX_MULTIPLIER)
    separation: float | None = Field(default=None, ge=0.0, le=MAX_SEPARATION)
    convergence: float | None = Field(default=None, ge=-1.0, le=1.0)
    engine: str | None = None
    inpaint: bool | None = None
    vsrMode: str | None = None
    vfiMode: str | None = None


class SeekSessionRequest(BaseModel):
    positionMs: int | None = Field(default=None, ge=0)
    startMs: int | None = Field(default=None, ge=0)


class StopSessionRequest(BaseModel):
    sessionId: str = Field(..., min_length=1)
    generation: int | None = Field(default=None, ge=1)


def create_app(
    config: ServerConfig | None = None,
    *,
    registry: EngineRegistry | None = None,
    warper: StereoWarper | None = None,
    encoders: EncoderCapabilities | None = None,
    enhancer: VideoEnhancer | None = None,
    egress_policy: EgressPolicy | None = None,
    http_client: ControlledHttpClient | None = None,
) -> FastAPI:
    """Create a fully wired FastAPI application with fail-closed security and real capability probing."""
    cfg = config or load_config()
    validate_bind_policy(cfg)
    elevate_process_priority()

    local_ips = discover_local_interface_ips()
    ticket_signer = StreamTicketSigner(cfg.token or None, ttl_s=cfg.ticket_ttl_s)
    auth = AuthPolicy(cfg, ticket_signer)
    policy = egress_policy or EgressPolicy(cfg, local_ips=local_ips)
    client = http_client or ControlledHttpClient(policy)

    state: dict[str, Any] = {
        "registry": registry,
        "warper": warper,
        "encoders": encoders,
        "enhancer": enhancer,
        "sessions": None,
    }

    def _ensure_initialized() -> tuple[EngineRegistry, StereoWarper, EncoderCapabilities, VideoEnhancer | None, SessionManager]:
        if state["sessions"] is None:
            reg = state["registry"]
            if reg is None:
                reg = EngineRegistry(cfg)
                reg.load_all()
                state["registry"] = reg

            wrp = state["warper"]
            if wrp is None:
                wrp = StereoWarper(
                    reg.device,
                    cfg.weights_dir,
                    use_cuda_graph=cfg.use_cuda_graph,
                    enable_hardsub_guard=cfg.enable_hardsub_guard,
                )
                depth_shapes = sorted({(eng.height, eng.width) for eng in reg.engines.values() if eng.stats.ready})
                if wrp.ready and depth_shapes:
                    wrp.prewarm(cfg.eye_height, cfg.eye_width, depth_shapes, include_inpaint=False)
                if reg.device.type == "cuda" and torch.cuda.is_available():
                    torch.cuda.empty_cache()
                state["warper"] = wrp

            enc = state["encoders"]
            if enc is None:
                enc = detect_encoder_capabilities()
                state["encoders"] = enc

            enh = state["enhancer"]
            if enh is None and cfg.enable_enhancer:
                enh = VideoEnhancer(
                    reg.device,
                    cfg.weights_dir,
                    use_cuda_graph=cfg.use_cuda_graph,
                    max_out_h=cfg.vsr_max_out_h,
                    scene_cut_threshold=cfg.scene_cut_threshold,
                    eager_load=False,
                )
                if reg.device.type == "cuda":
                    enh.warmup_realtime_slots(eye_w=cfg.eye_width, eye_h=cfg.eye_height)
                state["enhancer"] = enh

            state["sessions"] = SessionManager(cfg, reg, wrp, enc, policy, client, enhancer=enh)
        return state["registry"], state["warper"], state["encoders"], state["enhancer"], state["sessions"]

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        _ensure_initialized()
        yield
        sessions: SessionManager | None = state.get("sessions")
        if sessions is not None:
            sessions.shutdown()
            state["sessions"] = None

    app = FastAPI(title="Dreama Open Stereo Streaming Server", version=__version__, lifespan=lifespan)

    @app.exception_handler(AuthError)
    async def _handle_auth_error(_request: Request, exc: AuthError) -> JSONResponse:
        headers = dict(exc.headers or {})
        headers.setdefault("X-Stereo-Error-Code", exc.error_code)
        return JSONResponse(
            status_code=exc.status_code,
            content={"error_code": exc.error_code, "detail": exc.detail},
            headers=headers,
        )

    @app.exception_handler(EgressError)
    async def _handle_egress_error(_request: Request, exc: EgressError) -> JSONResponse:
        return JSONResponse(
            status_code=exc.status_code,
            content={"error_code": exc.error_code, "detail": str(exc)},
            headers={"X-Stereo-Error-Code": exc.error_code},
        )

    for logger_name in ("uvicorn.access", "httpx", "httpx2", "httpcore"):
        lg = logging.getLogger(logger_name)
        if not any(isinstance(f, RedactingAccessLogFilter) for f in lg.filters):
            lg.addFilter(RedactingAccessLogFilter())
        if logger_name in ("httpx", "httpx2", "httpcore") and lg.level == logging.NOTSET:
            lg.setLevel(logging.WARNING)

    @app.middleware("http")
    async def _redacted_request_logger(request: Request, call_next):
        t0 = time.perf_counter()
        response = await call_next(request)
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        peer = request.client.host if request.client else "-"
        LOGGER.info("%s \"%s %s\" %d (%.1fms)", peer, request.method, request.url.path, response.status_code, elapsed_ms)
        return response

    def _build_stream_paths(request: Request, session_id: str, generation: int) -> tuple[str, str]:
        qs = f"g={generation}"
        if auth.token_required:
            ticket = ticket_signer.issue(session_id, generation)
            qs = f"{qs}&ticket={ticket}"
        stream_path = f"/stream/{session_id}.ts?{qs}"
        origin = resolve_stream_origin(request, cfg, local_ips)
        return stream_path, f"{origin}{stream_path}"

    def _format_stop_response(session_id: str, stopped: bool, reason: str | None) -> Any:
        if reason == "session_draining":
            return JSONResponse(
                status_code=503,
                content={
                    "ok": False,
                    "stopped": False,
                    "sessionId": session_id,
                    "reason": "session_draining",
                    "error_code": "session_draining",
                },
                headers={"X-Stereo-Error-Code": "session_draining"},
            )
        out: dict[str, Any] = {"ok": True, "stopped": stopped, "sessionId": session_id}
        if reason:
            out["reason"] = reason
        return out

    @app.get("/health")
    def health(request: Request) -> dict[str, Any]:
        auth.require_control_auth(request)
        reg, wrp, enc, enh, sessions = _ensure_initialized()
        default_eng = reg.default_engine
        service_ok = bool(default_eng is not None and wrp.ready)

        payload: dict[str, Any] = {
            "ok": service_ok,
            "version": __version__,
            "gpu": describe_compute_device(reg.device),
            "device": reg.device.type,
            "default_codec": enc.default_codec,
            "supported_codecs": list(enc.supported_codecs),
            "default_engine": default_eng,
            "engines": reg.health_payload(),
            "params_contract": {
                "multiplier_range": [0.0, MAX_MULTIPLIER],
                "default_multiplier": 1.0,
                "separation_at_1x": DEFAULT_SEPARATION_AT_1X,
                "separation_max": MAX_SEPARATION,
                "binocular_disparity_at_1x_pct": round(DEFAULT_SEPARATION_AT_1X * 200.0, 2),
                "convergence_range": [-1.0, 1.0],
                "default_convergence": 0.0,
            },
            "stereo": wrp.health_info(),
            "enhancer": (
                enh.health_info()
                if enh is not None
                else {"vsr_ready": False, "vfi_ready": False, "vsr_modes": ["off"], "vfi_modes": ["off"]}
            ),
            "features": {
                "seek_endpoint": True,
                "single_demux_av_sync": True,
                "dual_stream_dash": True,
                "cdn_failover": True,
                "separate_audio_confirmation": True,
                "audio_track_selection": True,
                "hardsub_guard": wrp.enable_hardsub_guard,
                "optional_inpaint": "inpaint_640" in wrp.available_tiers,
                "vsr": bool(enh is not None and enh.vsr_ready),
                "vfi": bool(enh is not None and enh.vfi_ready),
                "auth_required": auth.token_required,
            },
            "active_sessions": sessions.active_count(),
        }
        if not service_ok:
            payload["error"] = "no_ready_engine" if default_eng is None else "warper_unavailable"
        return payload

    @app.post("/session/start")
    def session_start(req: StartSessionRequest, request: Request) -> dict[str, Any]:
        auth.require_control_auth(request)
        _, _, _, _, sessions = _ensure_initialized()
        try:
            sess, used_fallback = sessions.start_session(
                url=req.url,
                headers=req.headers,
                backup_urls=req.backupUrls,
                audio_url=req.audioUrl,
                audio_backup_urls=req.audioBackupUrls,
                audio_headers=req.audioHeaders,
                start_ms=req.startMs,
                engine=req.engine,
                multiplier=req.multiplier,
                separation=req.separation,
                convergence=req.convergence,
                codec=req.codec,
                inpaint=req.inpaint,
                audio_track_index=req.audioTrackIndex,
                vsr_mode=req.vsrMode,
                vfi_mode=req.vfiMode,
            )
        except EgressError:
            raise
        except SessionBusyError as exc:
            raise HTTPException(
                status_code=409,
                detail=str(exc),
                headers={"X-Stereo-Error-Code": "server_busy"},
            ) from exc
        except EngineUnavailableError as exc:
            raise HTTPException(
                status_code=503,
                detail=str(exc),
                headers={"X-Stereo-Error-Code": "engine_unavailable"},
            ) from exc
        except PipelineError as exc:
            raise HTTPException(
                status_code=502,
                detail=str(exc),
                headers={"X-Stereo-Error-Code": "pipeline_error"},
            ) from exc

        stream_path, stream_url = _build_stream_paths(request, sess.session_id, sess.generation)
        return {
            "ok": True,
            "sessionId": sess.session_id,
            "generation": sess.generation,
            "streamPath": stream_path,
            "streamUrl": stream_url,
            "startMs": sess.start_ms,
            "durationMs": sess.duration_ms,
            "stereo": "sbs",
            "codec": sess.params.codec,
            "engine": sess.params.engine,
            "engineFallback": used_fallback,
            "inpaint": sess.params.inpaint,
            "vsrMode": sess.params.vsr_mode,
            "vfiMode": sess.params.vfi_mode,
            "tier": sess.active_tier,
            "audioTrackIndex": sess.effective_audio_track_index(),
            "audioTracks": sess.audio_tracks,
            "multiplier": round(sess.params.multiplier, 4),
            "separation": round(sess.params.separation, 5),
            "convergence": round(sess.params.convergence, 4),
            "srcFps": round(sess.src_fps, 3),
            "outFps": round(sess.out_fps, 3),
            "hasAudio": sess.has_audio,
            "separateAudioAccepted": sess.separate_audio_accepted,
        }

    @app.post("/session/{session_id}/params")
    @app.patch("/session/{session_id}/params")
    def session_update_params(session_id: str, req: UpdateParamsRequest, request: Request) -> dict[str, Any]:
        auth.require_control_auth(request)
        _, _, _, _, sessions = _ensure_initialized()
        sess = sessions.get(session_id)
        if sess is None:
            raise HTTPException(status_code=404, detail="Session not found")
        try:
            updated = sess.update_params(
                multiplier=req.multiplier,
                separation=req.separation,
                convergence=req.convergence,
                engine=req.engine,
                inpaint=req.inpaint,
                vsr_mode=req.vsrMode,
                vfi_mode=req.vfiMode,
            )
        except KeyError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except EngineUnavailableError as exc:
            raise HTTPException(status_code=503, detail=str(exc)) from exc
        return {"ok": True, **updated}

    @app.post("/session/{session_id}/seek")
    def session_seek(session_id: str, req: SeekSessionRequest, request: Request) -> dict[str, Any]:
        auth.require_control_auth(request)
        _, _, _, _, sessions = _ensure_initialized()
        sess = sessions.get(session_id)
        if sess is None:
            raise HTTPException(status_code=404, detail="Session not found")
        target_ms = req.positionMs if req.positionMs is not None else req.startMs
        if target_ms is None:
            raise HTTPException(status_code=422, detail="positionMs is required")

        try:
            gen = sess.seek(target_ms)
        except LookupError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except SessionDrainingError as exc:
            raise HTTPException(
                status_code=503,
                detail=str(exc),
                headers={"X-Stereo-Error-Code": "session_draining"},
            ) from exc
        except EgressError:
            raise
        except PipelineError as exc:
            raise HTTPException(
                status_code=502,
                detail=str(exc),
                headers={"X-Stereo-Error-Code": "pipeline_error"},
            ) from exc

        stream_path, stream_url = _build_stream_paths(request, sess.session_id, gen)
        return {
            "ok": True,
            "sessionId": sess.session_id,
            "generation": gen,
            "streamPath": stream_path,
            "streamUrl": stream_url,
            "startMs": sess.start_ms,
            "positionMs": sess.start_ms,
            "durationMs": sess.duration_ms,
            "stereo": "sbs",
            "codec": sess.params.codec,
            "engine": sess.params.engine,
            "inpaint": sess.params.inpaint,
            "vsrMode": sess.params.vsr_mode,
            "vfiMode": sess.params.vfi_mode,
            "outFps": round(sess.out_fps, 3),
            "audioTrackIndex": sess.effective_audio_track_index(),
            "audioTracks": sess.audio_tracks,
            "hasAudio": sess.has_audio,
            "separateAudioAccepted": sess.separate_audio_accepted,
        }

    @app.get("/stream/{session_id}.ts")
    async def stream_ts(
        session_id: str,
        request: Request,
        g: int | None = None,
        ticket: str | None = None,
    ) -> StreamingResponse:
        _, _, _, _, sessions = _ensure_initialized()
        sess = sessions.get(session_id)
        if sess is None:
            if auth.token_required:
                auth.require_stream_auth(request, session_id=session_id, generation=g or 0, ticket=ticket)
            raise HTTPException(status_code=404, detail="Session not found")

        effective_gen = g if g is not None else sess.generation
        auth.require_stream_auth(request, session_id=session_id, generation=effective_gen, ticket=ticket)

        try:
            run = sess.resolve_stream_run(g)
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc
        except LookupError as exc:
            raise HTTPException(status_code=410, detail=str(exc)) from exc

        async def _async_iter() -> AsyncIterator[bytes]:
            reader_cancel = threading.Event()
            sync_iter = sess.iter_ts_chunks(run, cancel_event=reader_cancel)
            try:
                while True:
                    chunk = await asyncio.to_thread(next, sync_iter, None)
                    if chunk is None:
                        break
                    yield chunk
            finally:
                reader_cancel.set()
                try:
                    sync_iter.close()
                except ValueError:
                    # Worker thread is winding down `next(sync_iter)`; `reader_cancel` wakes
                    # `ts_queue.get(...)` cleanly so its `finally:` decrements `_active_readers`.
                    pass

        return StreamingResponse(
            _async_iter(),
            media_type="video/mp2t",
            headers={
                "Cache-Control": "no-store, no-cache",
                "X-Stereo-Session": session_id,
                "X-Stereo-Generation": str(run.generation),
                "X-Stereo-Layout": "sbs",
                "X-Stereo-Codec": sess.params.codec,
            },
        )

    @app.post("/session/stop")
    def session_stop(req: StopSessionRequest, request: Request) -> Any:
        auth.require_control_auth(request)
        _, _, _, _, sessions = _ensure_initialized()
        stopped, reason = sessions.stop_session(req.sessionId, generation=req.generation)
        return _format_stop_response(req.sessionId, stopped, reason)

    @app.post("/session/{session_id}/stop")
    @app.delete("/session/{session_id}")
    def session_stop_by_id(session_id: str, request: Request, g: int | None = None) -> Any:
        auth.require_control_auth(request)
        _, _, _, _, sessions = _ensure_initialized()
        stopped, reason = sessions.stop_session(session_id, generation=g)
        return _format_stop_response(session_id, stopped, reason)

    return app
