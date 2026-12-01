# SPDX-License-Identifier: GPL-3.0-or-later
"""Single production entrypoint for candidate failover and PyAV media/track verification.

Guarantees:
- Enforces an absolute wall-clock preparation `deadline` across candidate validation,
  lightweight HTTP fast-reject probes, AND real PyAV container/track demux probing via
  both remaining-budget per-request timeouts and a one-shot `threading.Timer` watchdog
  wired to `LocalMediaProxy.cancel_inflight()`.
- Strictly verifies requested `audio_track_index` per generation (`len(audio_streams) > idx`)
  so a backup mirror missing the explicit track is rejected instead of silently substituting
  track 0.
- Clears the probe deadline once a candidate is verified and promoted to normal playback so
  long-running streams and live HLS refreshes retain full `egress_timeout_s`.
"""

from __future__ import annotations

import logging
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from typing import Any, Callable, Iterable

import av

from .config import ServerConfig
from .egress import (
    ControlledHttpClient,
    EgressError,
    EgressPolicy,
    probe_candidate_http_fast,
    redact_url,
    validate_media_candidates,
)
from .media_proxy import LocalMediaProxy
from .transport_cancel import CancellationScope, CancelledError

LOGGER = logging.getLogger("stereo_server.candidate_probe")

# PyAV 14+ renamed av.AVError -> av.FFmpegError; support both cleanly.
AV_ERROR: tuple[type[BaseException], ...] = (
    tuple(cls for cls in (getattr(av, "FFmpegError", None), getattr(av, "AVError", None)) if cls is not None)
    or (RuntimeError,)
)

DEMUX_OPTIONS: dict[str, str] = {
    "protocol_whitelist": "http,tcp",
    "reconnect": "0",
    "rw_timeout": "15000000",  # 15s in microseconds
}


class PipelineError(RuntimeError):
    """Raised when a streaming generation or media probe fails or violates track/skew/stall limits."""


MediaProbeError = PipelineError


@dataclass(frozen=True)
class VerifiedMediaSource:
    proxy: LocalMediaProxy
    meta: dict[str, Any]
    redacted_url: str


@dataclass(frozen=True)
class PreparedMediaSources:
    video_proxy: LocalMediaProxy
    video_meta: dict[str, Any]
    audio_proxy: LocalMediaProxy | None
    audio_meta: dict[str, Any] | None
    redacted_url: str


def _demux_options_with_timeout(rw_timeout_s: float | None) -> dict[str, str]:
    opts = dict(DEMUX_OPTIONS)
    if rw_timeout_s is not None:
        us = max(50_000, int(round(rw_timeout_s * 1_000_000)))
        opts["rw_timeout"] = str(us)
    return opts


def probe_controlled_media(
    proxy_url: str,
    *,
    required_audio_track_index: int | None = None,
    rw_timeout_s: float | None = None,
) -> dict[str, Any]:
    """Probe a video (and optional embedded audio) container strictly through LocalMediaProxy."""
    container = None
    try:
        container = av.open(proxy_url, options=_demux_options_with_timeout(rw_timeout_s))
        if not container.streams.video:
            raise MediaProbeError("Media source contains no video stream")
        v_stream = container.streams.video[0]
        fps = 24.0
        rate = v_stream.average_rate or v_stream.guessed_rate or v_stream.base_rate
        if rate is not None and float(rate) > 0:
            raw_fps = float(rate)
            if 5.0 <= raw_fps <= 120.0:
                fps = min(raw_fps, 60.0)

        duration_ms: int | None = None
        if container.duration is not None and container.duration > 0:
            duration_ms = int(container.duration / av.time_base * 1000.0)
        elif v_stream.duration is not None and v_stream.time_base is not None:
            dur_s = float(v_stream.duration * v_stream.time_base)
            if dur_s > 0:
                duration_ms = int(dur_s * 1000.0)

        audio_streams = list(container.streams.audio)
        if required_audio_track_index is not None and required_audio_track_index > 0:
            if len(audio_streams) <= required_audio_track_index:
                raise MediaProbeError(
                    f"Media source has {len(audio_streams)} audio track(s); "
                    f"requested audioTrackIndex={required_audio_track_index} is missing"
                )

        return {
            "fps": fps,
            "width": int(v_stream.width or 1920),
            "height": int(v_stream.height or 1080),
            "has_audio": len(audio_streams) > 0,
            "audio_tracks": len(audio_streams),
            "duration_ms": duration_ms,
        }
    except MediaProbeError:
        raise
    except AV_ERROR as exc:
        raise MediaProbeError(f"Failed to probe media stream: {type(exc).__name__}") from exc
    finally:
        if container is not None:
            try:
                container.close()
            except AV_ERROR as exc:
                LOGGER.debug("Ignoring probe close error: %s", exc)


def probe_controlled_audio(
    proxy_url: str,
    *,
    required_audio_track_index: int = 0,
    rw_timeout_s: float | None = None,
) -> dict[str, Any]:
    """Probe a separate audio-only media container and enforce requested audioTrackIndex presence."""
    container = None
    try:
        container = av.open(proxy_url, options=_demux_options_with_timeout(rw_timeout_s))
        audio_streams = list(container.streams.audio)
        req_idx = max(0, int(required_audio_track_index))
        if len(audio_streams) <= req_idx:
            raise MediaProbeError(
                f"Separate audio source has {len(audio_streams)} audio track(s); "
                f"requested audioTrackIndex={req_idx} is missing"
            )
        duration_ms: int | None = None
        if container.duration is not None and container.duration > 0:
            duration_ms = int(container.duration / av.time_base * 1000.0)
        else:
            a_stream = audio_streams[req_idx]
            if a_stream.duration is not None and a_stream.time_base is not None:
                dur_s = float(a_stream.duration * a_stream.time_base)
                if dur_s > 0:
                    duration_ms = int(dur_s * 1000.0)
        return {
            "has_audio": True,
            "audio_tracks": len(audio_streams),
            "duration_ms": duration_ms,
        }
    except MediaProbeError:
        raise
    except AV_ERROR as exc:
        raise MediaProbeError(f"Failed to probe audio stream: {type(exc).__name__}") from exc
    finally:
        if container is not None:
            try:
                container.close()
            except AV_ERROR as exc:
                LOGGER.debug("Ignoring audio probe close error: %s", exc)


def _check_cancel(cancellation: CancellationScope | None) -> None:
    if cancellation is None:
        return
    try:
        cancellation.check()
    except CancelledError as exc:
        raise EgressError("Media request cancelled", status_code=503, reason="proxy_closed") from exc


def _close_and_maybe_discard(
    proxy: LocalMediaProxy,
    on_proxy_discarded: Callable[[LocalMediaProxy], None] | None,
    *,
    timeout_s: float = 1.0,
) -> None:
    """Close a discarded preparation proxy first, untracking it ONLY once cleanly closed."""
    proxy.close(timeout_s=timeout_s)
    if proxy.is_closed_cleanly and on_proxy_discarded is not None:
        on_proxy_discarded(proxy)


def open_verified_media_proxy(
    raw_url: str,
    headers: dict[str, str] | None,
    policy: EgressPolicy,
    http_client: ControlledHttpClient,
    *,
    backup_urls: Iterable[str] | None = None,
    expect_kind: str = "video",
    required_audio_track_index: int | None = None,
    cancellation: CancellationScope | None = None,
    deadline: float | None = None,
    on_proxy_created: Callable[[LocalMediaProxy], None] | None = None,
    on_proxy_discarded: Callable[[LocalMediaProxy], None] | None = None,
    log_prefix: str = "",
) -> VerifiedMediaSource:
    """Validate candidates, probe real PyAV demux + track requirements under an absolute deadline,
    and return a promoted single-source LocalMediaProxy with full playback timeout restored.
    """
    _check_cancel(cancellation)
    eff_deadline = deadline if deadline is not None else (
        time.monotonic() + max(0.05, float(policy.config.egress_timeout_s))
    )
    if time.monotonic() >= eff_deadline:
        raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")

    candidates, local_file = validate_media_candidates(
        raw_url,
        headers,
        policy,
        backup_urls=backup_urls,
        deadline=eff_deadline,
    )

    def _run_pyav_probe(proxy: LocalMediaProxy, rw_timeout_s: float | None) -> dict[str, Any]:
        if expect_kind == "video":
            return probe_controlled_media(
                proxy.entry_url,
                required_audio_track_index=required_audio_track_index,
                rw_timeout_s=rw_timeout_s,
            )
        return probe_controlled_audio(
            proxy.entry_url,
            required_audio_track_index=0 if required_audio_track_index is None else required_audio_track_index,
            rw_timeout_s=rw_timeout_s,
        )

    if local_file is not None:
        proxy = LocalMediaProxy(policy, http_client, local_file=local_file)
        if on_proxy_created is not None:
            on_proxy_created(proxy)
        try:
            meta = _run_pyav_probe(proxy, rw_timeout_s=None)
            return VerifiedMediaSource(proxy=proxy, meta=meta, redacted_url=f"local:{local_file.name}")
        except Exception:
            _close_and_maybe_discard(proxy, on_proxy_discarded, timeout_s=1.0)
            raise

    last_err: Exception | None = None
    for idx, cand in enumerate(candidates):
        _check_cancel(cancellation)
        rem = eff_deadline - time.monotonic()
        if rem <= 0:
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")

        if len(candidates) > 1:
            ok, probe_err = probe_candidate_http_fast(
                cand,
                http_client,
                cancellation=cancellation,
                timeout_s=min(rem, policy.config.egress_timeout_s),
                deadline=eff_deadline,
            )
            if not ok:
                last_err = probe_err
                if time.monotonic() >= eff_deadline:
                    raise EgressError(
                        "Media preparation exceeded time budget",
                        status_code=502,
                        reason="upstream_timeout",
                    )
                LOGGER.warning(
                    "%s%s candidate #%d failed fast HTTP probe (%s); trying next mirror: %s",
                    log_prefix,
                    expect_kind,
                    idx,
                    probe_err or "unknown",
                    redact_url(cand.url),
                )
                continue

        rem = eff_deadline - time.monotonic()
        if rem <= 0:
            raise EgressError("Media preparation exceeded time budget", status_code=502, reason="upstream_timeout")

        proxy = LocalMediaProxy(
            policy,
            http_client,
            source_url=cand.url,
            source_headers=cand.headers,
            extra_allowed_origins=cand.extra_allowed_origins,
            probe_deadline=eff_deadline,
        )
        if on_proxy_created is not None:
            on_proxy_created(proxy)

        deadline_fired = threading.Event()

        def _on_deadline_expired(p: LocalMediaProxy = proxy, flag: threading.Event = deadline_fired) -> None:
            flag.set()
            p.cancel_inflight()

        watchdog = threading.Timer(max(0.01, rem), _on_deadline_expired)
        watchdog.daemon = True
        watchdog.start()
        try:
            meta = _run_pyav_probe(proxy, rw_timeout_s=max(0.05, min(rem, policy.config.egress_timeout_s)))
            watchdog.cancel()
            if deadline_fired.is_set() or time.monotonic() > eff_deadline:
                raise EgressError(
                    "Media preparation exceeded time budget",
                    status_code=502,
                    reason="upstream_timeout",
                )
            # Candidate verified within budget: clear probe deadline for normal long-running playback / HLS!
            proxy.clear_probe_deadline()
            if idx > 0:
                LOGGER.info(
                    "%sSelected verified %s backup candidate #%d: %s",
                    log_prefix,
                    expect_kind,
                    idx,
                    redact_url(cand.url),
                )
            return VerifiedMediaSource(proxy=proxy, meta=meta, redacted_url=redact_url(cand.url))
        except Exception as exc:
            watchdog.cancel()
            proxy_egress_err = proxy.take_last_egress_error()
            _close_and_maybe_discard(
                proxy,
                on_proxy_discarded,
                timeout_s=min(0.5, max(0.05, eff_deadline - time.monotonic())),
            )
            if cancellation is not None and cancellation.is_cancelled:
                raise EgressError("Media request cancelled", status_code=503, reason="proxy_closed") from exc
            if deadline_fired.is_set() or time.monotonic() >= eff_deadline:
                raise EgressError(
                    "Media preparation exceeded time budget",
                    status_code=502,
                    reason="upstream_timeout",
                ) from exc
            effective_err = proxy_egress_err if proxy_egress_err is not None else exc
            if isinstance(effective_err, EgressError) and effective_err.status_code in (403, 415, 422, 503):
                raise effective_err from (exc if effective_err is not exc else None)
            last_err = effective_err
            LOGGER.warning(
                "%s%s candidate #%d failed media verification (%s); trying next mirror: %s",
                log_prefix,
                expect_kind,
                idx,
                type(effective_err).__name__,
                redact_url(cand.url),
            )

    if isinstance(last_err, (EgressError, MediaProbeError)):
        raise last_err
    raise MediaProbeError(f"All {expect_kind} media candidates failed verification")


def prepare_verified_sources(
    *,
    raw_url: str,
    backup_urls: list[str],
    headers: dict[str, str] | None,
    raw_audio_url: str | None,
    audio_backup_urls: list[str],
    audio_headers: dict[str, str] | None,
    audio_track_index: int,
    config: ServerConfig,
    policy: EgressPolicy,
    http_client: ControlledHttpClient,
    cancellation: CancellationScope | None = None,
    on_proxy_created: Callable[[LocalMediaProxy], None] | None = None,
    on_proxy_discarded: Callable[[LocalMediaProxy], None] | None = None,
    log_prefix: str = "",
) -> PreparedMediaSources:
    """Prepare and verify video (+ optional separate audio) under one shared wall-clock deadline."""
    deadline = time.monotonic() + max(0.05, float(config.egress_timeout_s))

    if not raw_audio_url:
        video = open_verified_media_proxy(
            raw_url,
            headers,
            policy,
            http_client,
            backup_urls=backup_urls,
            expect_kind="video",
            required_audio_track_index=audio_track_index,
            cancellation=cancellation,
            deadline=deadline,
            on_proxy_created=on_proxy_created,
            on_proxy_discarded=on_proxy_discarded,
            log_prefix=log_prefix,
        )
        return PreparedMediaSources(
            video_proxy=video.proxy,
            video_meta=video.meta,
            audio_proxy=None,
            audio_meta=None,
            redacted_url=video.redacted_url,
        )

    # Pre-validate both tracks against egress policy BEFORE dialing either track so any
    # security/malformed-URL violation on audio_url fails closed without touching video_url.
    validate_media_candidates(raw_url, headers, policy, backup_urls=backup_urls, deadline=deadline)
    validate_media_candidates(raw_audio_url, audio_headers, policy, backup_urls=audio_backup_urls, deadline=deadline)

    # Dual-stream DASH: probe video and separate audio concurrently under the shared deadline
    # to eliminate sequential RTT penalty while strictly cleaning up both on any failure.
    video_res: VerifiedMediaSource | None = None
    audio_res: VerifiedMediaSource | None = None
    video_err: BaseException | None = None
    audio_err: BaseException | None = None

    def _probe_video() -> VerifiedMediaSource:
        return open_verified_media_proxy(
            raw_url,
            headers,
            policy,
            http_client,
            backup_urls=backup_urls,
            expect_kind="video",
            required_audio_track_index=None,
            cancellation=cancellation,
            deadline=deadline,
            on_proxy_created=on_proxy_created,
            on_proxy_discarded=on_proxy_discarded,
            log_prefix=log_prefix,
        )

    def _probe_audio() -> VerifiedMediaSource:
        return open_verified_media_proxy(
            raw_audio_url,
            audio_headers,
            policy,
            http_client,
            backup_urls=audio_backup_urls,
            expect_kind="audio",
            required_audio_track_index=audio_track_index,
            cancellation=cancellation,
            deadline=deadline,
            on_proxy_created=on_proxy_created,
            on_proxy_discarded=on_proxy_discarded,
            log_prefix=log_prefix,
        )

    with ThreadPoolExecutor(max_workers=2, thread_name_prefix="media-probe") as pool:
        f_vid = pool.submit(_probe_video)
        f_aud = pool.submit(_probe_audio)
        try:
            video_res = f_vid.result()
        except BaseException as exc:
            video_err = exc
        try:
            audio_res = f_aud.result()
        except BaseException as exc:
            audio_err = exc

    if video_err is not None or audio_err is not None:
        for res in (video_res, audio_res):
            if res is not None:
                _close_and_maybe_discard(res.proxy, on_proxy_discarded, timeout_s=1.0)
        # Prefer explicit security/client errors (400/403/415/422) over generic downstream probe errors
        if isinstance(audio_err, EgressError) and audio_err.status_code in (400, 403, 415, 422):
            if not (isinstance(video_err, EgressError) and video_err.status_code in (400, 403, 415, 422)):
                raise audio_err
        if video_err is not None:
            raise video_err
        assert audio_err is not None
        raise audio_err

    assert video_res is not None and audio_res is not None
    return PreparedMediaSources(
        video_proxy=video_res.proxy,
        video_meta=video_res.meta,
        audio_proxy=audio_res.proxy,
        audio_meta=audio_res.meta,
        redacted_url=video_res.redacted_url,
    )
