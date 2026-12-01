# SPDX-License-Identifier: GPL-3.0-or-later
"""Session orchestration and manager for single/dual-input PyAV stereo streaming with VSR & RIFE.

Guarantees:
- Zero external ffmpeg/ffprobe child processes (zero orphan process risk)
- Controlled pure single-source LocalMediaProxy egress (`protocol_whitelist=http,tcp`)
- Unified atomic generation lifecycle (`session_lifecycle.py`) across start/seek/stop/reaper
- Single production candidate failover & media verification (`candidate_probe.py`)
- Strict GPU/warper mutual exclusion lock so no two generations ever touch shared engines/warper
- Generation-isolated worker execution in `pipeline_run.py`
"""

from __future__ import annotations

import logging
import threading
import time
import uuid
from typing import Any, Callable, Iterator

from .candidate_probe import (
    PipelineError,
    PreparedMediaSources,
    prepare_verified_sources,
    probe_controlled_audio,
    probe_controlled_media,
)
from .config import ServerConfig
from .egress import (
    ControlledHttpClient,
    EgressError,
    EgressPolicy,
    filter_source_headers,
    origin_tuple,
)
from .encoders import EncoderCapabilities, EncoderSpec
from .engines import EngineRegistry
from .enhancer import VideoEnhancer, normalize_vfi_mode, normalize_vsr_mode, should_enable_vfi
from .media_proxy import LocalMediaProxy
from .pipeline_run import (
    BoundedMediaQueue,
    LiveSessionParams,
    _PipelineRun,
    compute_letterbox_geometry,
)
from .session_lifecycle import GenerationLifecycle, SessionDrainingError, SessionState
from .warp import (
    DEFAULT_SEPARATION_AT_1X,
    MAX_MULTIPLIER,
    MAX_SEPARATION,
    StereoWarper,
    select_mlbw_tier,
)

LOGGER = logging.getLogger("stereo_server.pipeline")

class SessionBusyError(RuntimeError):
    """Raised when the server already has an active or draining streaming session."""


def resolve_depth_params(
    multiplier: float | None = None,
    separation: float | None = None,
    convergence: float | None = None,
    current_multiplier: float = 1.0,
    current_separation: float = DEFAULT_SEPARATION_AT_1X,
    current_convergence: float = 0.0,
) -> tuple[float, float, float]:
    """Resolve multiplier [0..5], separation [0..0.050], convergence [-1..+1]."""
    mult = current_multiplier
    sep = current_separation
    conv = current_convergence

    if multiplier is not None and separation is None:
        mult = max(0.0, min(MAX_MULTIPLIER, float(multiplier)))
        sep = max(0.0, min(MAX_SEPARATION, mult * DEFAULT_SEPARATION_AT_1X))
    elif separation is not None and multiplier is None:
        sep = max(0.0, min(MAX_SEPARATION, float(separation)))
        mult = sep / DEFAULT_SEPARATION_AT_1X
    elif multiplier is not None and separation is not None:
        mult_in = max(0.0, min(MAX_MULTIPLIER, float(multiplier)))
        sep_in = max(0.0, min(MAX_SEPARATION, float(separation)))
        if abs(sep_in - DEFAULT_SEPARATION_AT_1X) < 1e-6 and abs(mult_in - 1.0) > 1e-6:
            mult = mult_in
            sep = max(0.0, min(MAX_SEPARATION, mult * DEFAULT_SEPARATION_AT_1X))
        else:
            sep = sep_in
            mult = mult_in

    if convergence is not None:
        conv = max(-1.0, min(1.0, float(convergence)))

    return mult, sep, conv


class StereoStreamSession:
    """One active remote stereo streaming session with unified atomic generation lifecycle."""

    def __init__(
        self,
        session_id: str,
        raw_url: str,
        headers: dict[str, str] | None,
        start_ms: int,
        params: LiveSessionParams,
        config: ServerConfig,
        registry: EngineRegistry,
        warper: StereoWarper,
        encoders: EncoderCapabilities,
        egress_policy: EgressPolicy,
        http_client: ControlledHttpClient,
        *,
        enhancer: VideoEnhancer | None = None,
        backup_urls: list[str] | None = None,
        raw_audio_url: str | None = None,
        audio_backup_urls: list[str] | None = None,
        audio_headers: dict[str, str] | None = None,
        gpu_lock: threading.Lock | None = None,
        on_entered_draining: Callable[[StereoStreamSession], None] | None = None,
    ) -> None:
        self.session_id = session_id
        self.raw_url = raw_url
        self.backup_urls = [u.strip() for u in (backup_urls or ()) if u and u.strip()]
        self.raw_headers = dict(headers) if headers else None
        self.raw_audio_url = (raw_audio_url or "").strip() or None
        self.audio_backup_urls = [u.strip() for u in (audio_backup_urls or ()) if u and u.strip()]
        self._audio_headers_explicit = audio_headers is not None
        self.raw_audio_headers = dict(audio_headers) if audio_headers is not None else None
        self.start_ms = max(0, int(start_ms))
        self.params = params
        self.config = config
        self.registry = registry
        self.warper = warper
        self.encoders = encoders
        self.egress_policy = egress_policy
        self.http_client = http_client
        self.enhancer = enhancer
        self._gpu_lock = gpu_lock or threading.Lock()
        self._on_entered_draining = on_entered_draining

        self._param_lock = threading.Lock()
        self._lifecycle = GenerationLifecycle(session_id)

        self.started_at = time.time()
        self.redacted_source = ""
        self.frames_processed = 0
        self.bytes_emitted = 0
        self.last_infer_ms = 0.0
        self.last_warp_ms = 0.0
        self.last_total_ms = 0.0
        self.active_tier = select_mlbw_tier(
            params.separation, inpaint=params.inpaint, available_tiers=warper.available_tiers
        )
        self.src_fps = 24.0
        self.src_width = config.eye_width
        self.src_height = config.eye_height
        self.has_audio = False
        self.audio_tracks = 0
        self.separate_audio_accepted = False
        self.duration_ms: int | None = None
        self.error: str | None = None
        self._engine_switch_pending = False

    @property
    def generation(self) -> int:
        return self._lifecycle.generation

    @property
    def state(self) -> SessionState:
        return self._lifecycle.state

    @property
    def is_closed(self) -> bool:
        return self._lifecycle.is_closed

    @property
    def _run(self) -> _PipelineRun | None:
        return self._lifecycle.active_run

    @property
    def _session_cancel(self):
        return self._lifecycle.session_cancel

    @property
    def out_fps(self) -> float:
        with self._param_lock:
            vfi_mode = self.params.vfi_mode
        if self.enhancer is not None and self.enhancer.vfi_ready and should_enable_vfi(self.src_fps, vfi_mode):
            return self.src_fps * 2.0
        return self.src_fps

    def effective_audio_track_index(self) -> int:
        idx = int(self.params.audio_track_index)
        if self.audio_tracks <= 0:
            return 0
        return idx

    def update_params(
        self,
        multiplier: float | None = None,
        separation: float | None = None,
        convergence: float | None = None,
        engine: str | None = None,
        inpaint: bool | None = None,
        vsr_mode: str | None = None,
        vfi_mode: str | None = None,
    ) -> dict[str, Any]:
        with self._param_lock:
            mult, sep, conv = resolve_depth_params(
                multiplier=multiplier,
                separation=separation,
                convergence=convergence,
                current_multiplier=self.params.multiplier,
                current_separation=self.params.separation,
                current_convergence=self.params.convergence,
            )
            self.params.multiplier = mult
            self.params.separation = sep
            self.params.convergence = conv
            if inpaint is not None:
                self.params.inpaint = bool(inpaint)
            if vsr_mode is not None:
                self.params.vsr_mode = normalize_vsr_mode(vsr_mode)
            if vfi_mode is not None:
                self.params.vfi_mode = normalize_vfi_mode(vfi_mode)
            if engine is not None:
                eng_key, _, _ = self.registry.resolve(engine, allow_fallback=False)
                if eng_key != self.params.engine:
                    self.params.engine = eng_key
                    self._engine_switch_pending = True
            tier = select_mlbw_tier(
                self.params.separation, inpaint=self.params.inpaint, available_tiers=self.warper.available_tiers
            )
            self.active_tier = tier
            return {
                "sessionId": self.session_id,
                "engine": self.params.engine,
                "multiplier": round(self.params.multiplier, 4),
                "separation": round(self.params.separation, 5),
                "convergence": round(self.params.convergence, 4),
                "inpaint": self.params.inpaint,
                "vsrMode": self.params.vsr_mode,
                "vfiMode": self.params.vfi_mode,
                "tier": tier,
            }

    def snapshot_params(self) -> tuple[str, float, float, bool, str, str, bool]:
        with self._param_lock:
            switched = self._engine_switch_pending
            self._engine_switch_pending = False
            return (
                self.params.engine,
                self.params.separation,
                self.params.convergence,
                self.params.inpaint,
                self.params.vsr_mode,
                self.params.vfi_mode,
                switched,
            )

    def _effective_audio_headers(self) -> dict[str, str] | None:
        if self._audio_headers_explicit:
            return self.raw_audio_headers
        if not self.raw_headers or not self.raw_audio_url:
            return None
        same_origin = origin_tuple(self.raw_audio_url) == origin_tuple(self.raw_url)
        return filter_source_headers(self.raw_headers, strip_credentials=not same_origin)

    def _prepare_verified_proxies(self) -> PreparedMediaSources:
        return prepare_verified_sources(
            raw_url=self.raw_url,
            backup_urls=self.backup_urls,
            headers=self.raw_headers,
            raw_audio_url=self.raw_audio_url,
            audio_backup_urls=self.audio_backup_urls,
            audio_headers=self._effective_audio_headers(),
            audio_track_index=int(self.params.audio_track_index),
            config=self.config,
            policy=self.egress_policy,
            http_client=self.http_client,
            cancellation=self._lifecycle.session_cancel,
            on_proxy_created=self._lifecycle.track_pending_proxy,
            on_proxy_discarded=self._lifecycle.untrack_pending_proxy,
            log_prefix=f"[{self.session_id}] ",
        )

    def _apply_verified_metadata(self, video_meta: dict[str, Any], audio_meta: dict[str, Any] | None) -> None:
        self.src_fps = float(video_meta["fps"])
        self.src_width = int(video_meta["width"])
        self.src_height = int(video_meta["height"])
        req_idx = int(self.params.audio_track_index)
        if audio_meta is not None:
            tracks = int(audio_meta["audio_tracks"])
            self.has_audio = bool(audio_meta["has_audio"]) and tracks > req_idx
            self.audio_tracks = tracks
            self.separate_audio_accepted = self.has_audio
            self.duration_ms = video_meta["duration_ms"] or audio_meta["duration_ms"]
        else:
            self.has_audio = bool(video_meta["has_audio"])
            self.audio_tracks = int(video_meta["audio_tracks"])
            self.separate_audio_accepted = False
            self.duration_ms = video_meta["duration_ms"]

    def start(self) -> None:
        self._lifecycle.begin_start()
        prepared: PreparedMediaSources | None = None
        committed = False
        try:
            with self._lifecycle.transition_lock:
                prepared = self._prepare_verified_proxies()
                enc_spec = self.encoders.resolve(self.params.codec)
                self.params.codec = enc_spec.logical_codec

                def _on_commit(_gen: int) -> None:
                    assert prepared is not None
                    self.redacted_source = prepared.redacted_url
                    self._apply_verified_metadata(prepared.video_meta, prepared.audio_meta)

                self._lifecycle.commit_generation(
                    lambda g: _PipelineRun(
                        self,
                        g,
                        self.start_ms,
                        prepared.video_proxy,
                        enc_spec,
                        audio_proxy=prepared.audio_proxy,
                        gpu_lock=self._gpu_lock,
                    ),
                    proxies_to_untrack=(prepared.video_proxy, prepared.audio_proxy),
                    on_commit_locked=_on_commit,
                )
                committed = True
        finally:
            if not committed and prepared is not None:
                prepared.video_proxy.close()
                if prepared.video_proxy.is_closed_cleanly:
                    self._lifecycle.untrack_pending_proxy(prepared.video_proxy)
                if prepared.audio_proxy is not None:
                    prepared.audio_proxy.close()
                    if prepared.audio_proxy.is_closed_cleanly:
                        self._lifecycle.untrack_pending_proxy(prepared.audio_proxy)
            self._lifecycle.end_transition()

    def seek(self, position_ms: int) -> int:
        target_ms = max(0, int(position_ms))
        self._lifecycle.begin_seek()
        prepared: PreparedMediaSources | None = None
        committed = False
        try:
            prepared = self._prepare_verified_proxies()
            enc_spec = self.encoders.resolve(self.params.codec)
            with self._lifecycle.transition_lock:
                old_run = self._lifecycle.detach_current_run_for_seek()
                if old_run is not None:
                    fully_stopped = old_run.stop(
                        join_threads=True,
                        join_timeout_s=self.config.stop_join_timeout_s,
                        release_vram_cache=False,
                    )
                    if not fully_stopped:
                        # Never start an overlapping generation when previous workers/muxer haven't exited.
                        self._lifecycle.mark_draining_from_stuck_run(old_run)
                        if self._on_entered_draining is not None:
                            self._on_entered_draining(self)
                        raise SessionDrainingError(
                            f"Session {self.session_id!r} previous generation did not exit within teardown budget"
                        )

                def _on_commit(_gen: int) -> None:
                    assert prepared is not None
                    self.redacted_source = prepared.redacted_url
                    self._apply_verified_metadata(prepared.video_meta, prepared.audio_meta)
                    self.start_ms = target_ms
                    self.error = None

                gen, _ = self._lifecycle.commit_generation(
                    lambda g: _PipelineRun(
                        self,
                        g,
                        target_ms,
                        prepared.video_proxy,
                        enc_spec,
                        audio_proxy=prepared.audio_proxy,
                        gpu_lock=self._gpu_lock,
                    ),
                    proxies_to_untrack=(prepared.video_proxy, prepared.audio_proxy),
                    on_commit_locked=_on_commit,
                )
                committed = True
                return gen
        finally:
            if not committed and prepared is not None:
                prepared.video_proxy.close()
                if prepared.video_proxy.is_closed_cleanly:
                    self._lifecycle.untrack_pending_proxy(prepared.video_proxy)
                if prepared.audio_proxy is not None:
                    prepared.audio_proxy.close()
                    if prepared.audio_proxy.is_closed_cleanly:
                        self._lifecycle.untrack_pending_proxy(prepared.audio_proxy)
            self._lifecycle.end_transition()

    def resolve_stream_run(self, expected_gen: int | None = None) -> _PipelineRun:
        return self._lifecycle.resolve_stream_run(expected_gen)

    def iter_ts_chunks(
        self,
        run: _PipelineRun,
        *,
        cancel_event: threading.Event | None = None,
    ) -> Iterator[bytes]:
        with run._reader_lock:
            run._reader_token += 1
            my_token = run._reader_token
            run._active_readers += 1
            now = time.monotonic()
            if run.first_read_at is None:
                run.first_read_at = now
            run.last_read_at = now
            run.disconnected_at = None
        try:
            while True:
                if run._reader_token != my_token or (cancel_event is not None and cancel_event.is_set()):
                    break
                status, chunk = run.ts_queue.get(
                    timeout_s=0.5,
                    stop_event=run.stop_event,
                    cancel_event=cancel_event,
                )
                if status == "timeout":
                    if (
                        run._reader_token != my_token
                        or run.is_dead
                        or (cancel_event is not None and cancel_event.is_set())
                    ):
                        break
                    continue
                if status != "item":
                    break
                run.last_read_at = time.monotonic()
                yield chunk
        finally:
            with run._reader_lock:
                run._active_readers = max(0, run._active_readers - 1)
                if run._active_readers == 0:
                    run.disconnected_at = time.monotonic()

    def try_claim_idle_reap(self, now: float) -> tuple[bool, str | None]:
        return self._lifecycle.try_claim_idle_reap(now, self.config)

    def try_begin_stop(self, expected_generation: int | None = None) -> tuple[bool, str | None]:
        return self._lifecycle.try_claim_stop(expected_generation=expected_generation)

    def begin_stop(self) -> None:
        self._lifecycle.begin_stop()

    @property
    def is_fully_stopped(self) -> bool:
        return self._lifecycle.is_fully_stopped

    def stop(self, *, join_timeout_s: float | None = None) -> bool:
        timeout = self.config.stop_join_timeout_s if join_timeout_s is None else join_timeout_s
        return self._lifecycle.finish_teardown(join_timeout_s=timeout)

    def try_finalize_if_stopped(self) -> bool:
        return self._lifecycle.try_finalize_if_stopped()


class SessionManager:
    """Manages active sessions, busy rejection, atomic stop/reap teardown, and background draining."""

    def __init__(
        self,
        config: ServerConfig,
        registry: EngineRegistry,
        warper: StereoWarper,
        encoders: EncoderCapabilities,
        egress_policy: EgressPolicy,
        http_client: ControlledHttpClient,
        enhancer: VideoEnhancer | None = None,
    ) -> None:
        self.config = config
        self.registry = registry
        self.warper = warper
        self.encoders = encoders
        self.egress_policy = egress_policy
        self.http_client = http_client
        self.enhancer = enhancer

        self._lock = threading.Lock()
        self._gpu_lock = threading.Lock()
        self._sessions: dict[str, StereoStreamSession] = {}
        self._draining_ids: set[str] = set()
        self._drainer_active: set[str] = set()
        self._reaper_stop = threading.Event()
        self._reaper_thread = threading.Thread(target=self._reaper_loop, name="stereo-idle-reaper", daemon=True)
        self._reaper_thread.start()

    def _reaper_loop(self) -> None:
        while not self._reaper_stop.wait(timeout=1.0):
            self.reap_idle_once()

    def _register_draining(self, sess: StereoStreamSession) -> None:
        sid = sess.session_id
        with self._lock:
            if sid in self._sessions:
                self._draining_ids.add(sid)
        self._ensure_background_drainer(sid, sess)

    def _ensure_background_drainer(self, sid: str, sess: StereoStreamSession) -> None:
        with self._lock:
            if sid in self._drainer_active:
                return
            self._drainer_active.add(sid)

        def _drain_worker() -> None:
            try:
                while not self._reaper_stop.is_set():
                    if sess.stop(join_timeout_s=0.25):
                        with self._lock:
                            self._sessions.pop(sid, None)
                            self._draining_ids.discard(sid)
                        LOGGER.info("Background drainer released slot for session %s", sid)
                        return
                    self._reaper_stop.wait(timeout=0.05)
            finally:
                with self._lock:
                    self._drainer_active.discard(sid)

        t = threading.Thread(target=_drain_worker, name=f"stereo-drain-{sid}", daemon=True)
        t.start()

    def reap_idle_once(self, now: float | None = None) -> list[str]:
        cur = now if now is not None else time.monotonic()
        to_stop: list[tuple[str, StereoStreamSession, str]] = []
        to_drain: list[tuple[str, StereoStreamSession]] = []
        with self._lock:
            for sid, sess in list(self._sessions.items()):
                if sid in self._draining_ids:
                    to_drain.append((sid, sess))
                    continue
                claimed, reason = sess.try_claim_idle_reap(cur)
                if claimed and reason is not None:
                    self._draining_ids.add(sid)
                    to_stop.append((sid, sess, reason))
        for sid, sess in to_drain:
            if sess.try_finalize_if_stopped():
                with self._lock:
                    self._sessions.pop(sid, None)
                    self._draining_ids.discard(sid)
        for sid, sess, reason in to_stop:
            LOGGER.info("Reaping stereo session %s (reason=%s)", sid, reason)
            fully_stopped = sess.stop()
            if fully_stopped:
                with self._lock:
                    self._sessions.pop(sid, None)
                    self._draining_ids.discard(sid)
            else:
                LOGGER.warning("Session %s still draining after reap stop; holding slot until workers exit", sid)
                self._ensure_background_drainer(sid, sess)
        return [sid for sid, _, _ in to_stop]

    def start_session(
        self,
        *,
        url: str,
        headers: dict[str, str] | None = None,
        backup_urls: list[str] | None = None,
        audio_url: str | None = None,
        audio_backup_urls: list[str] | None = None,
        audio_headers: dict[str, str] | None = None,
        start_ms: int = 0,
        engine: str = "ultimate_dav2",
        multiplier: float | None = None,
        separation: float | None = None,
        convergence: float | None = None,
        codec: str | None = None,
        inpaint: bool = False,
        audio_track_index: int = 0,
        vsr_mode: str | None = None,
        vfi_mode: str | None = None,
    ) -> tuple[StereoStreamSession, bool]:
        if not self.warper.ready:
            raise PipelineError("Stereo warper has no MLBW weights loaded")

        actual_engine, _, used_fallback = self.registry.resolve(engine, allow_fallback=True)
        mult, sep, conv = resolve_depth_params(multiplier=multiplier, separation=separation, convergence=convergence)
        enc_spec = self.encoders.resolve(codec)

        self.reap_idle_once()

        with self._lock:
            if len(self._sessions) >= self.config.max_sessions:
                raise SessionBusyError("Server is busy with an active stereo session")
            sid = uuid.uuid4().hex[:12]
            params = LiveSessionParams(
                engine=actual_engine,
                multiplier=mult,
                separation=sep,
                convergence=conv,
                codec=enc_spec.logical_codec,
                inpaint=bool(inpaint),
                audio_track_index=max(0, int(audio_track_index)),
                vsr_mode=normalize_vsr_mode(vsr_mode),
                vfi_mode=normalize_vfi_mode(vfi_mode),
            )
            sess = StereoStreamSession(
                session_id=sid,
                raw_url=url,
                headers=headers,
                backup_urls=backup_urls,
                raw_audio_url=audio_url,
                audio_backup_urls=audio_backup_urls,
                audio_headers=audio_headers,
                start_ms=start_ms,
                params=params,
                config=self.config,
                registry=self.registry,
                warper=self.warper,
                encoders=self.encoders,
                egress_policy=self.egress_policy,
                http_client=self.http_client,
                enhancer=self.enhancer,
                gpu_lock=self._gpu_lock,
                on_entered_draining=self._register_draining,
            )
            self._sessions[sid] = sess

        try:
            sess.start()
        except Exception:
            fully_stopped = sess.stop(join_timeout_s=0.10)
            if fully_stopped:
                with self._lock:
                    self._sessions.pop(sid, None)
                    self._draining_ids.discard(sid)
            else:
                with self._lock:
                    self._draining_ids.add(sid)
                self._ensure_background_drainer(sid, sess)
            raise

        return sess, used_fallback

    def get(self, session_id: str) -> StereoStreamSession | None:
        with self._lock:
            if session_id in self._draining_ids:
                return None
            return self._sessions.get(session_id)

    def active_count(self) -> int:
        with self._lock:
            return len(self._sessions)

    def stop_session(self, session_id: str, generation: int | None = None) -> tuple[bool, str | None]:
        """Atomically stop a session; returns `(True, None)` ONLY once all threads & proxies truly exit."""
        with self._lock:
            sess = self._sessions.get(session_id)
            if sess is None:
                return False, "not_found"
            if session_id in self._draining_ids:
                return False, "session_draining"
            ok, reason = sess.try_begin_stop(expected_generation=generation)
            if not ok:
                return False, reason
            self._draining_ids.add(session_id)

        fully_stopped = sess.stop()
        if fully_stopped:
            with self._lock:
                self._sessions.pop(session_id, None)
                self._draining_ids.discard(session_id)
            return True, None

        LOGGER.warning("Session %s still draining after stop; holding slot until workers exit", session_id)
        self._ensure_background_drainer(session_id, sess)
        return False, "session_draining"

    def shutdown(self) -> None:
        self._reaper_stop.set()
        if self._reaper_thread.is_alive():
            self._reaper_thread.join(timeout=1.5)
        with self._lock:
            items = list(self._sessions.items())
            for sid, sess in items:
                self._draining_ids.add(sid)
                sess.begin_stop()
        for sid, sess in items:
            try:
                sess.stop()
            finally:
                with self._lock:
                    self._sessions.pop(sid, None)
                    self._draining_ids.discard(sid)
