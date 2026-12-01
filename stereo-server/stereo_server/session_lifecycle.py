# SPDX-License-Identifier: GPL-3.0-or-later
"""Atomic generation lifecycle state machine for stereo streaming sessions.

Enforces single-lock state ownership across:
- `STARTING` -> `ACTIVE` <-> `TRANSITIONING` -> `DRAINING` -> `STOPPED`
- Atomic `try_claim_idle_reap(now)` so an idle reaper can NEVER interrupt a concurrent seek
  entering preparation, and a legitimately claimed stop can NEVER be resurrected.
- Honest teardown barrier: transitions to `STOPPED` and returns `True` ONLY when every active
  transition, worker thread, and proxy listener/handler has genuinely exited.
"""

from __future__ import annotations

import enum
import logging
import threading
import time
from typing import TYPE_CHECKING, Any, Callable

from .egress import EgressError
from .media_proxy import LocalMediaProxy
from .transport_cancel import CancellationScope

if TYPE_CHECKING:
    from .config import ServerConfig

LOGGER = logging.getLogger("stereo_server.lifecycle")


class SessionState(enum.Enum):
    STARTING = "starting"
    ACTIVE = "active"
    TRANSITIONING = "transitioning"
    DRAINING = "draining"
    STOPPED = "stopped"


class SessionDrainingError(RuntimeError):
    """Raised when a session or previous generation did not finish tearing down within its join budget."""


class GenerationLifecycle:
    """Single-owner state machine coordinating start, seek, stop, and atomic idle reaping."""

    def __init__(self, session_id: str) -> None:
        self.session_id = session_id
        # Lock order (when nested): transition_lock -> _lock -> run._reader_lock
        self.transition_lock = threading.Lock()
        self._lock = threading.Lock()
        self._cond = threading.Condition(self._lock)
        self.session_cancel = CancellationScope(
            on_cancel_error=lambda: EgressError("Media request cancelled", status_code=503, reason="proxy_closed")
        )

        self._state = SessionState.STARTING
        self._generation = 0
        self._run: Any | None = None
        self._pending_proxies: set[LocalMediaProxy] = set()
        self._active_transitions = 0

    @property
    def state(self) -> SessionState:
        with self._lock:
            return self._state

    @property
    def generation(self) -> int:
        with self._lock:
            return self._generation

    @property
    def is_closed(self) -> bool:
        with self._lock:
            return self._state in (SessionState.DRAINING, SessionState.STOPPED)

    @property
    def active_run(self) -> Any | None:
        with self._lock:
            return self._run

    def begin_start(self) -> None:
        with self._lock:
            if self._state in (SessionState.DRAINING, SessionState.STOPPED):
                raise LookupError(f"Session {self.session_id!r} was stopped before startup")
            self._state = SessionState.STARTING
            self._active_transitions += 1

    def begin_seek(self) -> None:
        """Atomically enter TRANSITIONING before candidate probing so idle reap cannot fire mid-seek."""
        with self._lock:
            if self._state in (SessionState.DRAINING, SessionState.STOPPED):
                raise LookupError(f"Session {self.session_id!r} has been stopped")
            self._state = SessionState.TRANSITIONING
            self._active_transitions += 1

    def end_transition(self) -> None:
        with self._lock:
            self._active_transitions = max(0, self._active_transitions - 1)
            if self._active_transitions == 0 and self._state == SessionState.TRANSITIONING:
                if self._run is not None:
                    self._state = SessionState.ACTIVE
            self._cond.notify_all()

    def track_pending_proxy(self, proxy: LocalMediaProxy) -> None:
        with self._lock:
            closed = self._state in (SessionState.DRAINING, SessionState.STOPPED)
            if not closed:
                self._pending_proxies.add(proxy)
        if closed:
            proxy.close()
            raise LookupError(f"Session {self.session_id!r} was stopped during setup")

    def untrack_pending_proxy(self, proxy: LocalMediaProxy | None) -> None:
        if proxy is None:
            return
        with self._lock:
            self._pending_proxies.discard(proxy)

    def detach_current_run_for_seek(self) -> Any | None:
        """Read current active run inside transition_lock while checking we were not stopped."""
        with self._lock:
            if self._state in (SessionState.DRAINING, SessionState.STOPPED):
                raise LookupError(f"Session {self.session_id!r} was stopped during seek")
            return self._run

    def mark_draining_from_stuck_run(self, stuck_run: Any) -> None:
        """Keep stuck old run attached and transition session to DRAINING so no new generation can overlap."""
        with self._lock:
            self._run = stuck_run
            self._state = SessionState.DRAINING
            pending = list(self._pending_proxies)
        self.session_cancel.cancel()
        for p in pending:
            p.cancel_inflight()
        stuck_run.abort_fast()

    def commit_generation(
        self,
        new_run_factory: Callable[[int], Any],
        *,
        proxies_to_untrack: tuple[LocalMediaProxy | None, ...],
        on_commit_locked: Callable[[int], None] | None = None,
    ) -> tuple[int, Any]:
        """Atomically verify not closed, increment generation, commit new run, and transition to ACTIVE."""
        with self._lock:
            if self._state in (SessionState.DRAINING, SessionState.STOPPED):
                raise LookupError(f"Session {self.session_id!r} was stopped during transition")
            self._generation += 1
            gen = self._generation
            if on_commit_locked is not None:
                on_commit_locked(gen)
            run = new_run_factory(gen)
            self._run = run
            for p in proxies_to_untrack:
                if p is not None:
                    self._pending_proxies.discard(p)
            if self._active_transitions <= 1:
                self._state = SessionState.ACTIVE
            run.start()
            return gen, run

    def resolve_stream_run(self, expected_gen: int | None = None) -> Any:
        with self._lock:
            run = self._run
            active_gen = self._generation
            closed = self._state in (SessionState.DRAINING, SessionState.STOPPED)
        if closed:
            raise LookupError(f"Session {self.session_id!r} has been stopped")
        if expected_gen is not None and int(expected_gen) != active_gen:
            raise ValueError(f"Stale stream generation g={expected_gen} (active g={active_gen})")
        if run is None or run.stop_event.is_set():
            raise LookupError(f"Session {self.session_id!r} has no active pipeline run")
        return run

    def try_claim_idle_reap(self, now: float, config: ServerConfig) -> tuple[bool, str | None]:
        """Atomically verify idle-reap eligibility AND claim DRAINING in one `_lock` critical section."""
        run_to_abort: Any | None = None
        pending: list[LocalMediaProxy] = []
        reason: str | None = None

        with self._lock:
            if self._state != SessionState.ACTIVE or self._active_transitions > 0:
                return False, None
            run = self._run
            if run is None:
                reason = "no_run"
            else:
                reason = run.idle_reap_reason(now, config)
            if reason is None:
                return False, None
            # Claim ownership IMMEDIATELY under the same lock so no concurrent seek can enter
            self._state = SessionState.DRAINING
            run_to_abort = run
            pending = list(self._pending_proxies)

        self.session_cancel.cancel()
        for p in pending:
            p.cancel_inflight()
        if run_to_abort is not None:
            run_to_abort.abort_fast()
        return True, reason

    def try_claim_stop(self, expected_generation: int | None = None) -> tuple[bool, str | None]:
        """Atomically verify state & generation and claim DRAINING, then cancel in-flight I/O."""
        with self._lock:
            if self._state == SessionState.STOPPED:
                return False, "not_found"
            if self._state == SessionState.DRAINING:
                return False, "session_draining"
            if expected_generation is not None and self._generation != int(expected_generation):
                return False, "generation_mismatch"
            self._state = SessionState.DRAINING
            run = self._run
            pending = list(self._pending_proxies)

        self.session_cancel.cancel()
        for p in pending:
            p.cancel_inflight()
        if run is not None:
            run.abort_fast()
        return True, None

    def begin_stop(self) -> None:
        """Idempotently transition to DRAINING (if not already STOPPED) and abort in-flight I/O."""
        with self._lock:
            if self._state == SessionState.STOPPED:
                return
            self._state = SessionState.DRAINING
            run = self._run
            pending = list(self._pending_proxies)
        self.session_cancel.cancel()
        for p in pending:
            p.cancel_inflight()
        if run is not None:
            run.abort_fast()

    @property
    def is_fully_stopped(self) -> bool:
        with self._lock:
            if self._active_transitions > 0 or self._pending_proxies:
                return False
            run = self._run
        return run is None or run.is_fully_stopped

    def finish_teardown(self, *, join_timeout_s: float = 5.0) -> bool:
        """Wait up to `join_timeout_s` for all transitions, workers, and proxies to exit cleanly.

        Transitions to `STOPPED` and returns `True` ONLY when every thread and proxy has truly
        exited (`not is_alive()` and `is_closed_cleanly`). Otherwise remains `DRAINING` and
        returns `False` so the caller holds the session slot until background draining completes.
        """
        self.begin_stop()
        deadline = time.monotonic() + max(0.05, float(join_timeout_s))

        with self._lock:
            while self._active_transitions > 0:
                rem = deadline - time.monotonic()
                if rem <= 0:
                    LOGGER.warning(
                        "[%s] Timed out waiting for %d active transition(s) during stop",
                        self.session_id,
                        self._active_transitions,
                    )
                    return False
                self._cond.wait(timeout=min(0.05, rem))

        rem_lock = max(0.01, deadline - time.monotonic())
        if not self.transition_lock.acquire(timeout=rem_lock):
            return False
        try:
            with self._lock:
                if self._state == SessionState.STOPPED:
                    return True
                run = self._run
                pending = list(self._pending_proxies)

            for p in pending:
                rem = max(0.05, deadline - time.monotonic())
                p.close(timeout_s=min(2.0, rem))
                if p.is_closed_cleanly:
                    with self._lock:
                        self._pending_proxies.discard(p)

            if run is not None:
                rem = max(0.05, deadline - time.monotonic())
                run.stop(join_threads=True, join_timeout_s=rem, release_vram_cache=True)

            with self._lock:
                fully = (
                    self._active_transitions == 0
                    and not self._pending_proxies
                    and (self._run is None or self._run.is_fully_stopped)
                )
                if fully:
                    self._run = None
                    self._state = SessionState.STOPPED
                return fully
        finally:
            self.transition_lock.release()

    def try_finalize_if_stopped(self) -> bool:
        """Non-blocking check for already-draining sessions; finalizes to STOPPED iff all threads/proxies exited."""
        with self._lock:
            if self._state == SessionState.STOPPED:
                return True
            if self._state != SessionState.DRAINING:
                return False
            for p in list(self._pending_proxies):
                if p.is_closed_cleanly:
                    self._pending_proxies.discard(p)
            if self._active_transitions > 0 or self._pending_proxies:
                return False
            run = self._run
            if run is not None and not run.is_fully_stopped:
                return False
            self._run = None
            self._state = SessionState.STOPPED
            return True
