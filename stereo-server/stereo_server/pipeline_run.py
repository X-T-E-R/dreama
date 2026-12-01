# SPDX-License-Identifier: GPL-3.0-or-later
"""Generation-isolated demux -> GPU (depth + VSR + DIBR + RIFE) -> single-mux worker execution."""

from __future__ import annotations

import collections
import io
import logging
import threading
import time
from dataclasses import dataclass
from fractions import Fraction
from typing import TYPE_CHECKING, Any

import av
import numpy as np
import torch
import torch.nn.functional as F

from .candidate_probe import AV_ERROR, DEMUX_OPTIONS, PipelineError
from .encoders import EncoderSpec
from .enhancer import guided_depth_upsample, should_enable_vfi
from .media_proxy import LocalMediaProxy
from .warp import DEFAULT_SEPARATION_AT_1X, select_mlbw_tier

if TYPE_CHECKING:
    from .config import ServerConfig
    from .pipeline import StereoStreamSession

LOGGER = logging.getLogger("stereo_server.pipeline_run")

_CUVID_DECODERS = {
    "hevc": "hevc_cuvid",
    "h264": "h264_cuvid",
    "av1": "av1_cuvid",
}


def _make_silence_audio_frame(num_samples: int, sample_rate: int = 48000) -> av.AudioFrame:
    pcm = np.zeros((2, num_samples), dtype=np.float32)
    frame = av.AudioFrame.from_ndarray(pcm, format="fltp", layout="stereo")
    frame.sample_rate = sample_rate
    frame.pts = None
    return frame


class BoundedMediaQueue:
    """Thread-safe queue bounded by item count, byte budget, and media duration span.

    EOF (`finish()`) and abort (`abort()`) are out-of-band state flags so completion signals
    can never be dropped by a full queue.
    """

    def __init__(
        self,
        *,
        max_items: int = 0,
        max_bytes: int = 0,
        max_duration_s: float = 0.0,
    ) -> None:
        self._max_items = max_items
        self._max_bytes = max_bytes
        self._max_duration_s = max_duration_s
        self._cond = threading.Condition()
        self._buf: collections.deque[tuple[Any, int, float | None]] = collections.deque()
        self._bytes = 0
        self._finished = False
        self._aborted = False

    def _is_full(self, size_bytes: int, pts_s: float | None) -> bool:
        if not self._buf:
            return False
        if self._max_items > 0 and len(self._buf) >= self._max_items:
            return True
        if self._max_bytes > 0 and (self._bytes + size_bytes) > self._max_bytes:
            return True
        if self._max_duration_s > 0.0 and pts_s is not None:
            oldest_pts = self._buf[0][2]
            if oldest_pts is not None and (pts_s - oldest_pts) > self._max_duration_s:
                return True
        return False

    def put(
        self,
        item: Any,
        *,
        size_bytes: int = 0,
        pts_s: float | None = None,
        stop_event: threading.Event | None = None,
        timeout_s: float = 20.0,
    ) -> bool:
        deadline = time.monotonic() + timeout_s
        with self._cond:
            while self._is_full(size_bytes, pts_s):
                if self._aborted or self._finished or (stop_event is not None and stop_event.is_set()):
                    return False
                rem = deadline - time.monotonic()
                if rem <= 0:
                    return False
                self._cond.wait(timeout=min(0.1, rem))
            if self._aborted or self._finished or (stop_event is not None and stop_event.is_set()):
                return False
            self._buf.append((item, size_bytes, pts_s))
            self._bytes += size_bytes
            self._cond.notify_all()
            return True

    def get(
        self,
        *,
        timeout_s: float = 0.25,
        stop_event: threading.Event | None = None,
        cancel_event: threading.Event | None = None,
    ) -> tuple[str, Any]:
        """Return `("item", val)`, `("eof", None)`, `("aborted", None)`, or `("timeout", None)`."""
        deadline = time.monotonic() + timeout_s
        with self._cond:
            while not self._buf:
                if (
                    self._aborted
                    or (stop_event is not None and stop_event.is_set())
                    or (cancel_event is not None and cancel_event.is_set())
                ):
                    return ("aborted", None)
                if self._finished:
                    return ("eof", None)
                rem = deadline - time.monotonic()
                if rem <= 0:
                    return ("timeout", None)
                self._cond.wait(timeout=min(0.05, rem))
            item, size_bytes, _ = self._buf.popleft()
            self._bytes = max(0, self._bytes - size_bytes)
            self._cond.notify_all()
            return ("item", item)

    def get_nowait(self) -> tuple[str, Any]:
        with self._cond:
            if self._buf:
                item, size_bytes, _ = self._buf.popleft()
                self._bytes = max(0, self._bytes - size_bytes)
                self._cond.notify_all()
                return ("item", item)
            if self._aborted:
                return ("aborted", None)
            if self._finished:
                return ("eof", None)
            return ("empty", None)

    @property
    def is_finished_and_empty(self) -> bool:
        with self._cond:
            return self._finished and not self._buf

    @property
    def current_bytes(self) -> int:
        with self._cond:
            return self._bytes

    def finish(self) -> None:
        with self._cond:
            self._finished = True
            self._cond.notify_all()

    def abort(self) -> None:
        with self._cond:
            self._aborted = True
            self._buf.clear()
            self._bytes = 0
            self._cond.notify_all()


class _TsQueueSink(io.RawIOBase):
    """Writable file-like sink pushing MPEG-TS packets directly into BoundedMediaQueue."""

    def __init__(
        self,
        ts_queue: BoundedMediaQueue,
        stop_event: threading.Event,
        stall_timeout_s: float,
        session: StereoStreamSession,
    ) -> None:
        self._q = ts_queue
        self._stop = stop_event
        self._stall_timeout_s = stall_timeout_s
        self._session = session

    def writable(self) -> bool:
        return True

    def write(self, b: bytes | bytearray | memoryview) -> int:
        data = bytes(b)
        if not data:
            return 0
        if self._stop.is_set():
            raise PipelineError("Stream stopped while writing MPEG-TS output")
        ok = self._q.put(data, size_bytes=len(data), stop_event=self._stop, timeout_s=self._stall_timeout_s)
        if not ok:
            raise PipelineError("MPEG-TS output stalled (client stopped consuming)")
        self._session.bytes_emitted += len(data)
        return len(data)


def compute_letterbox_geometry(src_w: int, src_h: int, dst_w: int, dst_h: int) -> tuple[int, int, int, int]:
    """Compute aspect-preserving even-aligned `(scaled_w, scaled_h, pad_x, pad_y)` inside `(dst_w, dst_h)`."""
    if src_w <= 0 or src_h <= 0:
        return dst_w, dst_h, 0, 0
    scale = min(dst_w / src_w, dst_h / src_h)
    sw = max(2, int(round(src_w * scale)))
    sh = max(2, int(round(src_h * scale)))
    sw = min(dst_w, sw - (sw % 2))
    sh = min(dst_h, sh - (sh % 2))
    px = (dst_w - sw) // 2
    py = (dst_h - sh) // 2
    return sw, sh, px, py


@dataclass
class LiveSessionParams:
    engine: str = "ultimate_dav2"
    multiplier: float = 1.0
    separation: float = DEFAULT_SEPARATION_AT_1X
    convergence: float = 0.0
    codec: str = "hevc"
    inpaint: bool = False
    audio_track_index: int = 0
    vsr_mode: str = "off"
    vfi_mode: str = "off"


class _PipelineRun:
    """One generation-isolated demux -> GPU (depth + VSR + DIBR + RIFE) -> single-mux execution."""

    def __init__(
        self,
        session: StereoStreamSession,
        generation: int,
        start_ms: int,
        proxy: LocalMediaProxy,
        encoder_spec: EncoderSpec,
        *,
        audio_proxy: LocalMediaProxy | None = None,
        gpu_lock: threading.Lock | None = None,
    ) -> None:
        self.session = session
        self.generation = generation
        self.start_ms = max(0, int(start_ms))
        self.start_sec = float(self.start_ms) / 1000.0
        self.proxy = proxy
        self.audio_proxy = audio_proxy
        self.encoder_spec = encoder_spec
        self._gpu_lock = gpu_lock or threading.Lock()

        cfg = session.config
        self.eye_w = cfg.eye_width
        self.eye_h = cfg.eye_height
        self.stall_timeout_s = cfg.stall_timeout_s

        # When enhancer VSR is available and source is LR, always decode at native LR size
        # so VSR never receives CPU-upscaled pixels (even if toggled live via /params).
        enh = session.enhancer
        if (
            enh is not None
            and enh.vsr_ready
            and session.src_width < self.eye_w
            and session.src_height < self.eye_h
        ):
            self.decode_w = max(2, session.src_width - (session.src_width % 2))
            self.decode_h = max(2, session.src_height - (session.src_height % 2))
        else:
            self.decode_w = self.eye_w
            self.decode_h = self.eye_h

        self.stop_event = threading.Event()
        self.completed_event = threading.Event()
        self.error: str | None = None

        self._origin_cond = threading.Condition()
        self._origin_s: float | None = None
        self._origin_done = False

        self.ts_queue = BoundedMediaQueue(max_bytes=cfg.max_ts_queue_bytes)
        self._video_q = BoundedMediaQueue(max_items=4)
        self._enc_video_q = BoundedMediaQueue(max_items=6)
        self._audio_q = BoundedMediaQueue(
            max_bytes=cfg.max_audio_buffer_bytes,
            max_duration_s=cfg.max_audio_skew_s,
        )

        # 6-slot pre-allocated RGB frame pool
        self._rgb_pool = BoundedMediaQueue(max_items=6)
        for _ in range(6):
            self._rgb_pool.put(np.zeros((self.decode_h, self.decode_w, 3), dtype=np.uint8), timeout_s=1.0)

        self._threads: list[threading.Thread] = []
        self._stop_lock = threading.Lock()
        self._stopped = False
        self._reader_lock = threading.Lock()
        self._reader_token = 0
        self._active_readers = 0
        self.created_at = time.monotonic()
        self.first_read_at: float | None = None
        self.last_read_at: float | None = None
        self.disconnected_at: float | None = None
        self.completed_at: float | None = None
        self.hwaccel_decoder_used: str | None = None

    def idle_reap_reason(self, now: float, config: ServerConfig) -> str | None:
        """Evaluate idle expiry under leaf `_reader_lock` (called atomically from GenerationLifecycle)."""
        with self._reader_lock:
            readers = self._active_readers
            first_read = self.first_read_at
            last_read = self.last_read_at
            disc = self.disconnected_at
        if self.is_dead and readers == 0:
            if self.completed_at is None or (now - self.completed_at) >= config.disconnect_grace_s:
                return "completed"
        if first_read is None and (now - self.created_at) >= config.unclaimed_timeout_s:
            return "unclaimed_timeout"
        if readers == 0 and disc is not None and (now - disc) >= config.disconnect_grace_s:
            return "client_disconnected"
        if last_read is not None and (now - last_read) >= config.idle_timeout_s:
            return "idle_timeout"
        return None

    def _publish_origin(self, origin_s: float) -> None:
        with self._origin_cond:
            if not self._origin_done:
                self._origin_s = origin_s
                self._origin_done = True
                self._origin_cond.notify_all()

    def _wait_for_origin(self, timeout_s: float) -> float | None:
        deadline = time.monotonic() + timeout_s
        with self._origin_cond:
            while not self._origin_done and not self.stop_event.is_set():
                rem = deadline - time.monotonic()
                if rem <= 0:
                    return None
                self._origin_cond.wait(timeout=min(0.05, rem))
            if self.stop_event.is_set():
                return None
            return self._origin_s

    def start(self) -> None:
        tag = f"{self.session.session_id}-g{self.generation}"
        t_demux = threading.Thread(target=self._demux_loop, name=f"demux-{tag}", daemon=True)
        t_gpu = threading.Thread(target=self._gpu_loop, name=f"gpu-{tag}", daemon=True)
        t_mux = threading.Thread(target=self._mux_loop, name=f"mux-{tag}", daemon=True)
        threads = [t_demux, t_gpu, t_mux]
        if self.audio_proxy is not None and self.session.has_audio:
            t_audio = threading.Thread(target=self._audio_demux_loop, name=f"ademux-{tag}", daemon=True)
            threads.append(t_audio)
        self._threads = threads
        for t in self._threads:
            t.start()

    def _fail(self, message: str) -> None:
        if self.error is None:
            self.error = message
            self.session.error = message
        LOGGER.warning("[%s:g%d] Pipeline aborted: %s", self.session.session_id, self.generation, message)
        self._abort_all()

    def _abort_all(self) -> None:
        self.stop_event.set()
        with self._origin_cond:
            self._origin_done = True
            self._origin_cond.notify_all()
        self._video_q.abort()
        self._enc_video_q.abort()
        self._audio_q.abort()
        self._rgb_pool.abort()
        self.ts_queue.abort()
        self.completed_event.set()
        if self.completed_at is None:
            self.completed_at = time.monotonic()

    def abort_fast(self) -> None:
        """Non-blocking cancellation signal for queues and upstream/downstream proxy sockets."""
        with self._stop_lock:
            self._stopped = True
            self._abort_all()
        self.proxy.cancel_inflight()
        if self.audio_proxy is not None:
            self.audio_proxy.cancel_inflight()

    def _try_open_cuvid_decoder(self, v_stream: Any, sw: int, sh: int) -> Any | None:
        """Open CUDA NVDEC `*_cuvid` decoder with hardware resize when CUDA is active and supported."""
        mode = (self.session.config.hwaccel_decode or "auto").strip().lower()
        if mode == "off" or self.session.registry.device.type != "cuda":
            return None
        codec_name = (getattr(v_stream.codec_context, "name", "") or "").lower()
        cuvid_name = _CUVID_DECODERS.get(codec_name)
        if not cuvid_name or cuvid_name not in av.codecs_available:
            return None
        try:
            ctx = av.Codec(cuvid_name, "r").create()
            extradata = getattr(v_stream.codec_context, "extradata", None)
            if extradata:
                ctx.extradata = extradata
            src_w = int(v_stream.width or 0)
            src_h = int(v_stream.height or 0)
            if sw >= 64 and sh >= 64 and (sw != src_w or sh != src_h):
                ctx.options = {"resize": f"{sw}x{sh}"}
            ctx.open()
            self.hwaccel_decoder_used = cuvid_name
            LOGGER.info(
                "[%s:g%d] Enabled NVDEC %s (src=%dx%d -> decode=%dx%d)",
                self.session.session_id,
                self.generation,
                cuvid_name,
                src_w,
                src_h,
                sw,
                sh,
            )
            return ctx
        except Exception as exc:
            LOGGER.info(
                "[%s:g%d] NVDEC %s unavailable for stream (%s); falling back to CPU decode",
                self.session.session_id,
                self.generation,
                cuvid_name,
                type(exc).__name__,
            )
            return None

    def _demux_loop(self) -> None:
        if self.stop_event.is_set():
            return
        container = None
        hw_ctx = None
        try:
            container = av.open(self.proxy.entry_url, options=DEMUX_OPTIONS)
            if self.stop_event.is_set():
                return
            if not container.streams.video:
                raise PipelineError("No video stream found")
            v_stream = container.streams.video[0]
            v_stream.thread_type = "AUTO"
            v_stream.thread_count = 4

            a_stream = None
            if self.audio_proxy is None:
                audio_streams = list(container.streams.audio)
                if audio_streams and self.session.has_audio:
                    idx = int(self.session.params.audio_track_index)
                    if idx < 0 or idx >= len(audio_streams):
                        self._fail(
                            f"Media source missing requested audioTrackIndex={idx} (found {len(audio_streams)})"
                        )
                        return
                    a_stream = audio_streams[idx]

            sw, sh, px, py = compute_letterbox_geometry(
                v_stream.width or self.decode_w,
                v_stream.height or self.decode_h,
                self.decode_w,
                self.decode_h,
            )
            need_pad = (sw != self.decode_w) or (sh != self.decode_h)
            hw_ctx = self._try_open_cuvid_decoder(v_stream, sw, sh)
            hw_decoded_any = False

            if self.start_sec > 0.0:
                seek_ts = int(self.start_sec * av.time_base)
                try:
                    container.seek(seek_ts, backward=True, any_frame=False)
                except AV_ERROR as exc:
                    LOGGER.warning(
                        "[%s:g%d] Container seek warning (%s); decoding from start",
                        self.session.session_id,
                        self.generation,
                        type(exc).__name__,
                    )

            resampler = av.AudioResampler(format="fltp", layout="stereo", rate=48000) if a_stream is not None else None
            audio_fifo = av.AudioFifo() if a_stream is not None else None

            origin_s: float | None = None
            audio_origin_aligned = False
            audio_sample_cursor = 0
            staged_audio: list[tuple[float, av.AudioFrame]] = []
            staged_audio_bytes = 0
            fallback_v_idx = 0
            frame_period = 1.0 / max(self.session.src_fps, 1.0)

            def _emit_audio_frame(a_pts_s: float, a_frame: av.AudioFrame) -> None:
                nonlocal audio_origin_aligned, audio_sample_cursor
                assert resampler is not None and audio_fifo is not None and origin_s is not None
                for resampled in resampler.resample(a_frame):
                    if resampled is None or resampled.samples <= 0:
                        continue
                    resampled.pts = None
                    audio_fifo.write(resampled)
                    if not audio_origin_aligned:
                        rel_a = max(0.0, a_pts_s - origin_s)
                        audio_sample_cursor = int(round(rel_a * 48000.0))
                        audio_origin_aligned = True
                    while audio_fifo.samples >= 1024:
                        chunk = audio_fifo.read(1024)
                        if chunk is None:
                            break
                        chunk.pts = audio_sample_cursor
                        chunk.time_base = Fraction(1, 48000)
                        rel_s = audio_sample_cursor / 48000.0
                        audio_sample_cursor += chunk.samples
                        nbytes = chunk.samples * 2 * 4
                        if not self._audio_q.put(
                            (rel_s, chunk),
                            size_bytes=nbytes,
                            pts_s=rel_s,
                            stop_event=self.stop_event,
                            timeout_s=self.stall_timeout_s,
                        ):
                            raise PipelineError("Audio buffer exceeded bounded skew/stall limit")

            def _flush_staged_audio() -> None:
                nonlocal staged_audio, staged_audio_bytes
                assert origin_s is not None
                for a_pts_s, af in staged_audio:
                    dur_s = af.samples / float(af.sample_rate or 48000)
                    if (a_pts_s + dur_s) < origin_s - 0.005:
                        continue
                    _emit_audio_frame(max(origin_s, a_pts_s), af)
                staged_audio.clear()
                staged_audio_bytes = 0

            def _push_video_frame(frame: av.VideoFrame) -> bool:
                nonlocal origin_s, fallback_v_idx
                tb = frame.time_base or v_stream.time_base
                pts_s = (
                    float(frame.pts * tb)
                    if (frame.pts is not None and tb is not None)
                    else (self.start_sec + fallback_v_idx * frame_period)
                )
                fallback_v_idx += 1
                if self.start_sec > 0.0 and pts_s < self.start_sec - 0.005:
                    return True
                if origin_s is None:
                    origin_s = pts_s
                    self._publish_origin(origin_s)
                    if staged_audio:
                        _flush_staged_audio()
                rel_pts_s = max(0.0, pts_s - origin_s)

                status, buf = self._rgb_pool.get(timeout_s=self.stall_timeout_s, stop_event=self.stop_event)
                if status != "item":
                    if not self.stop_event.is_set():
                        raise PipelineError("RGB frame pool stalled")
                    return False
                if frame.width == sw and frame.height == sh:
                    rgb_arr = frame.reformat(format="rgb24").to_ndarray()
                else:
                    rgb_arr = frame.reformat(width=sw, height=sh, format="rgb24").to_ndarray()
                if need_pad:
                    buf.fill(0)
                    buf[py : py + sh, px : px + sw, :] = rgb_arr
                else:
                    np.copyto(buf, rgb_arr)

                if not self._video_q.put(
                    (rel_pts_s, buf),
                    size_bytes=buf.nbytes,
                    pts_s=rel_pts_s,
                    stop_event=self.stop_event,
                    timeout_s=self.stall_timeout_s,
                ):
                    self._rgb_pool.put(buf, timeout_s=0.1)
                    if not self.stop_event.is_set():
                        raise PipelineError("Video decode queue stalled")
                    return False
                return True

            streams_to_demux = [v_stream] + ([a_stream] if a_stream is not None else [])
            for packet in container.demux(*streams_to_demux):
                if self.stop_event.is_set():
                    break
                if packet.dts is None:
                    continue

                if packet.stream == v_stream:
                    decoded_frames: list[av.VideoFrame]
                    if hw_ctx is not None:
                        try:
                            decoded_frames = list(hw_ctx.decode(packet))
                            if decoded_frames:
                                hw_decoded_any = True
                        except AV_ERROR as exc:
                            if not hw_decoded_any:
                                LOGGER.warning(
                                    "[%s:g%d] NVDEC decode failed on initial packet (%s); falling back to CPU",
                                    self.session.session_id,
                                    self.generation,
                                    type(exc).__name__,
                                )
                                try:
                                    hw_ctx.close()
                                except Exception:
                                    pass
                                hw_ctx = None
                                self.hwaccel_decoder_used = None
                                decoded_frames = list(packet.decode())
                            else:
                                raise
                    else:
                        decoded_frames = list(packet.decode())

                    for frame in decoded_frames:
                        if self.stop_event.is_set():
                            break
                        if not _push_video_frame(frame):
                            break

                elif a_stream is not None and packet.stream == a_stream:
                    for a_frame in packet.decode():
                        if self.stop_event.is_set():
                            break
                        a_pts_s = (
                            float(a_frame.pts * a_frame.time_base)
                            if (a_frame.pts is not None and a_frame.time_base is not None)
                            else (origin_s or self.start_sec)
                        )
                        dur_s = a_frame.samples / float(a_frame.sample_rate or 48000)
                        if self.start_sec > 0.0 and (a_pts_s + dur_s) < self.start_sec - 0.005:
                            continue
                        if origin_s is None:
                            nbytes = a_frame.samples * max(1, len(a_frame.layout.channels)) * 4
                            staged_audio_bytes += nbytes
                            if staged_audio_bytes > self.session.config.max_audio_buffer_bytes:
                                raise PipelineError("Pre-origin audio skew exceeded bounded memory limit")
                            staged_audio.append((a_pts_s, a_frame))
                        else:
                            _emit_audio_frame(a_pts_s, a_frame)

            # Flush decoders & audio FIFO on natural EOF
            if not self.stop_event.is_set():
                flush_iter = hw_ctx.decode(None) if hw_ctx is not None else v_stream.decode(None)
                for frame in flush_iter:
                    if not _push_video_frame(frame):
                        break

                if a_stream is not None and resampler is not None and audio_fifo is not None:
                    if origin_s is None:
                        origin_s = self.start_sec
                    if staged_audio:
                        _flush_staged_audio()
                    for a_frame in a_stream.decode(None):
                        a_pts_s = (
                            float(a_frame.pts * a_frame.time_base)
                            if (a_frame.pts is not None and a_frame.time_base is not None)
                            else origin_s
                        )
                        _emit_audio_frame(a_pts_s, a_frame)
                    for flushed in resampler.resample(None):
                        if flushed is not None and flushed.samples > 0:
                            flushed.pts = None
                            audio_fifo.write(flushed)
                    while audio_fifo.samples > 0 and not self.stop_event.is_set():
                        chunk = audio_fifo.read(min(1024, audio_fifo.samples), partial=True)
                        if chunk is None or chunk.samples <= 0:
                            break
                        chunk.pts = audio_sample_cursor
                        chunk.time_base = Fraction(1, 48000)
                        rel_s = audio_sample_cursor / 48000.0
                        audio_sample_cursor += chunk.samples
                        self._audio_q.put(
                            (rel_s, chunk),
                            size_bytes=chunk.samples * 8,
                            pts_s=rel_s,
                            stop_event=self.stop_event,
                            timeout_s=self.stall_timeout_s,
                        )

            self._video_q.finish()
            if self.audio_proxy is None:
                self._audio_q.finish()
        except Exception as exc:
            if not self.stop_event.is_set():
                egress_err = self.proxy.take_last_egress_error()
                if egress_err is not None:
                    self._fail(f"{egress_err.error_code}: {egress_err}")
                else:
                    self._fail(f"Demux error: {type(exc).__name__}: {exc}")
        finally:
            if self.audio_proxy is not None:
                self._publish_origin(self.start_sec)
            if hw_ctx is not None:
                try:
                    hw_ctx.close()
                except Exception:
                    pass
            if container is not None:
                try:
                    container.close()
                except AV_ERROR as exc:
                    LOGGER.debug("Ignoring demux close error: %s", exc)

    def _audio_demux_loop(self) -> None:
        """Demux and resample a separate DASH audio track onto the exact video timeline origin."""
        assert self.audio_proxy is not None
        if self.stop_event.is_set():
            return
        container = None
        finished_audio = False
        try:
            container = av.open(self.audio_proxy.entry_url, options=DEMUX_OPTIONS)
            if self.stop_event.is_set():
                return
            audio_streams = list(container.streams.audio)
            idx = int(self.session.params.audio_track_index)
            if idx < 0 or idx >= len(audio_streams):
                self._fail(
                    f"Separate audio source missing requested audioTrackIndex={idx} (found {len(audio_streams)})"
                )
                return
            a_stream = audio_streams[idx]

            if self.start_sec > 0.0:
                seek_ts = int(self.start_sec * av.time_base)
                try:
                    container.seek(seek_ts, backward=True, any_frame=False)
                except AV_ERROR as exc:
                    LOGGER.warning(
                        "[%s:g%d] Separate audio seek warning (%s); decoding from start",
                        self.session.session_id,
                        self.generation,
                        type(exc).__name__,
                    )

            origin_s = self._wait_for_origin(self.stall_timeout_s)
            if self.stop_event.is_set():
                return
            if origin_s is None:
                self._fail("Timed out waiting for video timeline origin")
                return

            resampler = av.AudioResampler(format="fltp", layout="stereo", rate=48000)
            audio_fifo = av.AudioFifo()
            audio_origin_aligned = False
            pending_trim_samples = 0
            audio_sample_cursor = 0

            def _drain_fifo_chunks() -> None:
                nonlocal pending_trim_samples, audio_sample_cursor
                if pending_trim_samples > 0:
                    drop = min(pending_trim_samples, audio_fifo.samples)
                    if drop > 0:
                        audio_fifo.read(drop, partial=True)
                        pending_trim_samples -= drop
                while audio_fifo.samples >= 1024:
                    chunk = audio_fifo.read(1024)
                    if chunk is None:
                        break
                    chunk.pts = audio_sample_cursor
                    chunk.time_base = Fraction(1, 48000)
                    rel_s = audio_sample_cursor / 48000.0
                    audio_sample_cursor += chunk.samples
                    nbytes = chunk.samples * 2 * 4
                    if not self._audio_q.put(
                        (rel_s, chunk),
                        size_bytes=nbytes,
                        pts_s=rel_s,
                        stop_event=self.stop_event,
                        timeout_s=self.stall_timeout_s,
                    ):
                        raise PipelineError("Separate audio buffer exceeded bounded skew/stall limit")

            def _emit_sep_audio(a_pts_s: float | None, a_frame: av.AudioFrame) -> None:
                nonlocal audio_origin_aligned, pending_trim_samples, audio_sample_cursor
                dur_s = a_frame.samples / float(a_frame.sample_rate or 48000)
                eff_pts_s = a_pts_s if a_pts_s is not None else origin_s
                if (eff_pts_s + dur_s) < origin_s - 0.005:
                    return
                if not audio_origin_aligned:
                    if eff_pts_s < origin_s:
                        pending_trim_samples = max(0, int(round((origin_s - eff_pts_s) * 48000.0)))
                        audio_sample_cursor = 0
                    else:
                        pending_trim_samples = 0
                        audio_sample_cursor = int(round((eff_pts_s - origin_s) * 48000.0))
                    audio_origin_aligned = True
                elif a_pts_s is not None:
                    expected_pts_s = (
                        origin_s + (audio_sample_cursor + audio_fifo.samples - pending_trim_samples) / 48000.0
                    )
                    drift_s = a_pts_s - expected_pts_s
                    if drift_s > 0.040:
                        if drift_s > self.session.config.max_audio_skew_s:
                            raise PipelineError(
                                f"Audio PTS forward gap ({drift_s:.2f}s) exceeds bounded skew limit"
                            )
                        gap_samples = int(round(drift_s * 48000.0))
                        while gap_samples > 0 and not self.stop_event.is_set():
                            pad_n = min(1024, gap_samples)
                            audio_fifo.write(_make_silence_audio_frame(pad_n))
                            gap_samples -= pad_n
                            _drain_fifo_chunks()
                    elif drift_s < -0.040:
                        pending_trim_samples += int(round(-drift_s * 48000.0))

                for resampled in resampler.resample(a_frame):
                    if resampled is None or resampled.samples <= 0:
                        continue
                    resampled.pts = None
                    audio_fifo.write(resampled)
                    _drain_fifo_chunks()

            for packet in container.demux(a_stream):
                if self.stop_event.is_set():
                    break
                if packet.dts is None:
                    continue
                for a_frame in packet.decode():
                    if self.stop_event.is_set():
                        break
                    a_pts_s = (
                        float(a_frame.pts * a_frame.time_base)
                        if (a_frame.pts is not None and a_frame.time_base is not None)
                        else None
                    )
                    _emit_sep_audio(a_pts_s, a_frame)

            if not self.stop_event.is_set():
                for a_frame in a_stream.decode(None):
                    a_pts_s = (
                        float(a_frame.pts * a_frame.time_base)
                        if (a_frame.pts is not None and a_frame.time_base is not None)
                        else None
                    )
                    _emit_sep_audio(a_pts_s, a_frame)
                for flushed in resampler.resample(None):
                    if flushed is not None and flushed.samples > 0:
                        flushed.pts = None
                        audio_fifo.write(flushed)
                _drain_fifo_chunks()
                while audio_fifo.samples > 0 and not self.stop_event.is_set():
                    chunk = audio_fifo.read(min(1024, audio_fifo.samples), partial=True)
                    if chunk is None or chunk.samples <= 0:
                        break
                    chunk.pts = audio_sample_cursor
                    chunk.time_base = Fraction(1, 48000)
                    rel_s = audio_sample_cursor / 48000.0
                    audio_sample_cursor += chunk.samples
                    if not self._audio_q.put(
                        (rel_s, chunk),
                        size_bytes=chunk.samples * 8,
                        pts_s=rel_s,
                        stop_event=self.stop_event,
                        timeout_s=self.stall_timeout_s,
                    ):
                        raise PipelineError("Separate audio EOF tail exceeded bounded stall limit")

            self._audio_q.finish()
            finished_audio = True
        except Exception as exc:
            if not self.stop_event.is_set():
                self._fail(f"Audio demux error: {type(exc).__name__}: {exc}")
        finally:
            if not finished_audio and not self.stop_event.is_set():
                self._audio_q.finish()
            if container is not None:
                try:
                    container.close()
                except AV_ERROR as exc:
                    LOGGER.debug("Ignoring separate audio demux close error: %s", exc)

    @staticmethod
    def _fit_eye_gpu(rgb_chw: torch.Tensor, eye_h: int, eye_w: int) -> torch.Tensor:
        _, h, w = rgb_chw.shape
        if h == eye_h and w == eye_w:
            return rgb_chw
        sw, sh, px, py = compute_letterbox_geometry(w, h, eye_w, eye_h)
        mode = "area" if (sh < h or sw < w) else "bilinear"
        kwargs = {"align_corners": False} if mode == "bilinear" else {}
        resized = F.interpolate(rgb_chw.unsqueeze(0), size=(sh, sw), mode=mode, **kwargs)[0].clamp(0.0, 1.0)
        if sw == eye_w and sh == eye_h:
            return resized
        canvas = torch.zeros((3, eye_h, eye_w), device=rgb_chw.device, dtype=rgb_chw.dtype)
        canvas[:, py : py + sh, px : px + sw].copy_(resized)
        return canvas

    @staticmethod
    def _fit_depth_to_eye_aspect_gpu(
        depth_11hw: torch.Tensor,
        src_w: int,
        src_h: int,
        eye_w: int,
        eye_h: int,
    ) -> torch.Tensor:
        """Align active-picture depth map into the exact letterbox/pillarbox UV rect of `_fit_eye_gpu`."""
        sw, sh, px, py = compute_letterbox_geometry(src_w, src_h, eye_w, eye_h)
        if sw == eye_w and sh == eye_h:
            return depth_11hw
        _, _, hd, wd = depth_11hw.shape
        dx0 = max(0, min(wd - 1, int(round((px / float(eye_w)) * wd))))
        dy0 = max(0, min(hd - 1, int(round((py / float(eye_h)) * hd))))
        dw = max(1, min(wd - dx0, int(round((sw / float(eye_w)) * wd))))
        dh = max(1, min(hd - dy0, int(round((sh / float(eye_h)) * hd))))
        d_scaled = F.interpolate(depth_11hw.float(), size=(dh, dw), mode="bilinear", align_corners=False)
        canvas = torch.zeros_like(depth_11hw, dtype=torch.float32)
        canvas[:, :, dy0 : dy0 + dh, dx0 : dx0 + dw].copy_(d_scaled)
        return canvas.to(dtype=depth_11hw.dtype)

    def _gpu_loop(self) -> None:
        s = self.session
        out_w = self.eye_w * 2
        out_h = self.eye_h
        prev_rgb: torch.Tensor | None = None
        prev_depth: torch.Tensor | None = None
        prev_pts_s: float | None = None
        # Exclusive GPU/engine/warper barrier: guarantees no two generations ever touch
        # shared depth engines, VSR/RIFE enhancer, or CUDA-graph warper buffers concurrently.
        with self._gpu_lock:
            if self.stop_event.is_set():
                return
            try:
                cur_eng_key, eng, _ = s.registry.resolve(s.params.engine, allow_fallback=True)
                eng.reset_state()
                while not self.stop_event.is_set():
                    status, item = self._video_q.get(timeout_s=0.25, stop_event=self.stop_event)
                    if status == "timeout":
                        continue
                    if status != "item":
                        break

                    rel_pts_s, rgb_buf = item
                    t0 = time.perf_counter()
                    eng_key, sep, conv, inpaint, vsr_mode, vfi_mode, switched = s.snapshot_params()
                    if switched or eng_key != cur_eng_key:
                        cur_eng_key, eng, _ = s.registry.resolve(eng_key, allow_fallback=True)
                        eng.reset_state()

                    rgb_gpu = (
                        torch.from_numpy(rgb_buf)
                        .to(s.registry.device, non_blocking=False)
                        .permute(2, 0, 1)
                        .to(torch.float32)
                        .div_(255.0)
                    )
                    self._rgb_pool.put(rgb_buf, timeout_s=1.0)

                    t_inf0 = time.perf_counter()
                    depth = eng.infer(rgb_gpu)
                    t_inf1 = time.perf_counter()

                    depth = self._fit_depth_to_eye_aspect_gpu(
                        depth, rgb_gpu.shape[2], rgb_gpu.shape[1], self.eye_w, self.eye_h
                    )

                    enh = s.enhancer
                    vsr_cap_h = (
                        min(self.eye_h, s.config.vsr_max_out_h)
                        if s.config.vsr_max_out_h > 0
                        else self.eye_h
                    )
                    vfi_active = (
                        enh is not None
                        and enh.vfi_ready
                        and should_enable_vfi(s.src_fps, vfi_mode)
                    )
                    eff_vsr_mode = vsr_mode
                    if vfi_active and vsr_mode != "off" and s.src_fps >= 26.0:
                        eff_vsr_mode = "fast"

                    if enh is not None and eff_vsr_mode != "off":
                        rgb_hr, vsr_plan = enh.upscale_gpu(
                            rgb_gpu,
                            mode=eff_vsr_mode,
                            max_out_h=vsr_cap_h,
                            src_fps=s.src_fps,
                        )
                        rgb_for_warp = self._fit_eye_gpu(rgb_hr, self.eye_h, self.eye_w)
                        if vsr_plan.active:
                            depth = guided_depth_upsample(depth, rgb_for_warp)
                    else:
                        rgb_for_warp = self._fit_eye_gpu(rgb_gpu, self.eye_h, self.eye_w)

                    if vfi_active and prev_rgb is not None and prev_depth is not None and prev_pts_s is not None:
                        mid_rgb, is_cut, _ = enh.interpolate_gpu(prev_rgb, rgb_for_warp)
                        if is_cut:
                            mid_depth = depth
                        elif prev_depth.shape == depth.shape:
                            mid_depth = (prev_depth + depth) * 0.5
                        else:
                            prev_d_matched = F.interpolate(
                                prev_depth.float(), size=depth.shape[-2:], mode="bilinear", align_corners=False
                            ).to(dtype=depth.dtype)
                            mid_depth = (prev_d_matched + depth) * 0.5
                        _, mid_view = s.warper.warp_sbs_and_yuv_view(
                            mid_rgb, mid_depth, separation=sep, convergence=conv, inpaint=inpaint
                        )
                        mid_yuv = np.frombuffer(mid_view, dtype=np.uint8).reshape(out_h * 3 // 2, out_w)
                        mid_frame = av.VideoFrame.from_ndarray(mid_yuv, format="yuv420p")
                        mid_pts_s = 0.5 * (prev_pts_s + rel_pts_s)
                        if not self._enc_video_q.put(
                            (mid_pts_s, mid_frame),
                            size_bytes=mid_yuv.nbytes,
                            pts_s=mid_pts_s,
                            stop_event=self.stop_event,
                            timeout_s=self.stall_timeout_s,
                        ):
                            if not self.stop_event.is_set():
                                raise PipelineError("Encode video queue stalled during VFI mid frame")
                            break
                    prev_rgb = rgb_for_warp.clone() if vfi_active else None
                    prev_depth = depth.clone() if vfi_active else None
                    prev_pts_s = rel_pts_s if vfi_active else None

                    _, yuv_view = s.warper.warp_sbs_and_yuv_view(
                        rgb_for_warp, depth, separation=sep, convergence=conv, inpaint=inpaint
                    )
                    yuv_2d = np.frombuffer(yuv_view, dtype=np.uint8).reshape(out_h * 3 // 2, out_w)
                    av_frame = av.VideoFrame.from_ndarray(yuv_2d, format="yuv420p")
                    t_warp1 = time.perf_counter()

                    if not self._enc_video_q.put(
                        (rel_pts_s, av_frame),
                        size_bytes=yuv_2d.nbytes,
                        pts_s=rel_pts_s,
                        stop_event=self.stop_event,
                        timeout_s=self.stall_timeout_s,
                    ):
                        if not self.stop_event.is_set():
                            raise PipelineError("Encode video queue stalled")
                        break

                    s.frames_processed += 1
                    s.last_infer_ms = (t_inf1 - t_inf0) * 1000.0
                    s.last_warp_ms = (t_warp1 - t_inf1) * 1000.0
                    s.last_total_ms = (t_warp1 - t0) * 1000.0
                    s.active_tier = select_mlbw_tier(
                        sep, inpaint=inpaint, available_tiers=s.warper.available_tiers
                    )

                self._enc_video_q.finish()
            except Exception as exc:
                if not self.stop_event.is_set():
                    self._fail(f"GPU synthesis error: {type(exc).__name__}: {exc}")

    def _mux_loop(self) -> None:
        s = self.session
        out_container = None
        try:
            sink = _TsQueueSink(self.ts_queue, self.stop_event, self.stall_timeout_s, s)
            out_container = av.open(sink, mode="w", format="mpegts", options={"mpegts_flags": "+resend_headers"})

            target_fps = s.out_fps
            vfi_possible = s.enhancer is not None and s.enhancer.vfi_ready and should_enable_vfi(s.src_fps, "rife_2x")
            pts_fps = max(target_fps, s.src_fps * 2.0) if vfi_possible else target_fps
            fps_int = max(1, int(round(pts_fps)))
            v_out = out_container.add_stream(self.encoder_spec.libav_name, rate=fps_int)
            v_out.width = self.eye_w * 2
            v_out.height = self.eye_h
            v_out.pix_fmt = "yuv420p"
            v_out.bit_rate = self.encoder_spec.bit_rate
            v_out.time_base = Fraction(1, 90000)
            v_out.options = dict(self.encoder_spec.options)

            a_out = None
            if s.has_audio:
                a_out = out_container.add_stream("aac", rate=48000)
                a_out.layout = "stereo"
                a_out.bit_rate = 192_000
                a_out.time_base = Fraction(1, 48000)

            min_v_step = max(1, int(round(90000.0 / max(pts_fps, 1.0))))
            last_v_pts_90k = -min_v_step
            last_v_s = 0.0
            last_a_s = 0.0
            v_eof = False
            a_eof = a_out is None
            pending_v: tuple[float, av.VideoFrame] | None = None
            pending_a: tuple[float, av.AudioFrame] | None = None

            def _encode_video(rel_pts_s: float, frame: av.VideoFrame) -> None:
                nonlocal last_v_pts_90k, last_v_s
                pts_90k = int(round(rel_pts_s * 90000.0))
                if pts_90k <= last_v_pts_90k:
                    pts_90k = last_v_pts_90k + min_v_step
                last_v_pts_90k = pts_90k
                last_v_s = pts_90k / 90000.0
                frame.pts = pts_90k
                frame.time_base = Fraction(1, 90000)
                for pkt in v_out.encode(frame):
                    out_container.mux(pkt)

            def _encode_audio(rel_pts_s: float, chunk: av.AudioFrame) -> None:
                nonlocal last_a_s
                assert a_out is not None
                last_a_s = rel_pts_s
                for pkt in a_out.encode(chunk):
                    out_container.mux(pkt)

            while not self.stop_event.is_set():
                if pending_v is None and not v_eof:
                    st, val = self._enc_video_q.get_nowait()
                    if st == "item":
                        pending_v = val
                    elif st == "eof":
                        v_eof = True
                    elif st == "aborted":
                        break

                if pending_a is None and not a_eof:
                    st, val = self._audio_q.get_nowait()
                    if st == "item":
                        pending_a = val
                    elif st == "eof":
                        a_eof = True
                    elif st == "aborted":
                        break

                if pending_v is not None and pending_a is not None:
                    if pending_v[0] <= pending_a[0]:
                        _encode_video(*pending_v)
                        pending_v = None
                    else:
                        _encode_audio(*pending_a)
                        pending_a = None
                    continue

                if pending_v is not None:
                    if a_eof or (pending_v[0] - last_a_s) <= 1.25:
                        _encode_video(*pending_v)
                        pending_v = None
                        continue
                    st, val = self._audio_q.get(timeout_s=0.02, stop_event=self.stop_event)
                    if st == "item":
                        pending_a = val
                    elif st == "eof":
                        a_eof = True
                    elif st == "aborted":
                        break
                    continue

                if pending_a is not None:
                    if v_eof or (pending_a[0] - last_v_s) <= 1.25:
                        _encode_audio(*pending_a)
                        pending_a = None
                        continue
                    st, val = self._enc_video_q.get(timeout_s=0.02, stop_event=self.stop_event)
                    if st == "item":
                        pending_v = val
                    elif st == "eof":
                        v_eof = True
                    elif st == "aborted":
                        break
                    continue

                if v_eof and a_eof:
                    break

                if not v_eof:
                    st, val = self._enc_video_q.get(timeout_s=0.03, stop_event=self.stop_event)
                    if st == "item":
                        pending_v = val
                    elif st == "eof":
                        v_eof = True
                    elif st == "aborted":
                        break
                elif not a_eof:
                    st, val = self._audio_q.get(timeout_s=0.03, stop_event=self.stop_event)
                    if st == "item":
                        pending_a = val
                    elif st == "eof":
                        a_eof = True
                    elif st == "aborted":
                        break

            if not self.stop_event.is_set():
                for pkt in v_out.encode(None):
                    out_container.mux(pkt)
                if a_out is not None:
                    for pkt in a_out.encode(None):
                        out_container.mux(pkt)
                out_container.close()
                out_container = None
                self.ts_queue.finish()
        except Exception as exc:
            if not self.stop_event.is_set():
                self._fail(f"Mux/encode error: {type(exc).__name__}: {exc}")
        finally:
            if out_container is not None:
                try:
                    out_container.close()
                except Exception as exc:
                    LOGGER.debug("Ignoring mux container close error during teardown: %s", exc)
            self.completed_event.set()
            if self.completed_at is None:
                self.completed_at = time.monotonic()

    @property
    def is_fully_stopped(self) -> bool:
        threads_gone = all(not t.is_alive() for t in self._threads)
        proxies_gone = self.proxy.is_closed_cleanly and (
            self.audio_proxy is None or self.audio_proxy.is_closed_cleanly
        )
        return threads_gone and proxies_gone

    def stop(
        self,
        *,
        join_threads: bool = True,
        join_timeout_s: float = 5.0,
        release_vram_cache: bool = True,
    ) -> bool:
        with self._stop_lock:
            self._stopped = True
            self._abort_all()
        self.proxy.cancel_inflight()
        if self.audio_proxy is not None:
            self.audio_proxy.cancel_inflight()

        deadline = time.monotonic() + max(0.05, float(join_timeout_s))
        if join_threads:
            me = threading.current_thread()
            for t in list(self._threads):
                if t is not me and t.is_alive():
                    rem = max(0.01, deadline - time.monotonic())
                    t.join(timeout=rem)
                    if t.is_alive():
                        LOGGER.warning(
                            "[%s:g%d] Worker thread %s did not exit within join timeout",
                            self.session.session_id,
                            self.generation,
                            t.name,
                        )
        rem_proxy = max(0.05, deadline - time.monotonic())
        self.proxy.close(timeout_s=min(2.0, rem_proxy))
        if self.audio_proxy is not None:
            rem_a = max(0.05, deadline - time.monotonic())
            self.audio_proxy.close(timeout_s=min(2.0, rem_a))
        fully = self.is_fully_stopped
        if fully and release_vram_cache and torch.cuda.is_available():
            with self._gpu_lock:
                torch.cuda.empty_cache()
        return fully

    @property
    def is_dead(self) -> bool:
        return self.stop_event.is_set() or (self.completed_event.is_set() and self.ts_queue.is_finished_and_empty)
