# SPDX-License-Identifier: GPL-3.0-or-later
"""Cancellable TCP/TLS transport primitives and tracked loopback HTTP server.

Provides immediate socket-level cancellation BEFORE TCP connect, BEFORE blocking TLS
`do_handshake()`, and across accepted downstream loopback HTTP connections & handler threads.
"""

from __future__ import annotations

import ipaddress
import logging
import socket
import ssl
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Callable, Iterable

import httpcore
from httpcore._backends.sync import SyncStream, TLSinTLSStream
from httpcore._exceptions import ConnectError, ConnectTimeout, ExceptionMapping, map_exceptions
import httpx

LOGGER = logging.getLogger("stereo_server.transport_cancel")

DOWNSTREAM_IDLE_TIMEOUT_S = 30.0

UPSTREAM_STREAM_ERRORS: tuple[type[BaseException], ...] = (
    httpx.HTTPError,
    httpcore.NetworkError,
    httpcore.RemoteProtocolError,
    httpcore.ProtocolError,
    httpcore.TimeoutException,
    TimeoutError,
    OSError,
)


class CancelledError(RuntimeError):
    """Internal signal raised when a CancellationScope has been cancelled."""


class CancellationScope:
    """Thread-safe cancellation registry that aborts in-flight TCP/TLS sockets and httpx clients immediately."""

    def __init__(self, *, on_cancel_error: Callable[[], BaseException] | None = None) -> None:
        self._lock = threading.Lock()
        self._cancelled = threading.Event()
        self._clients: set[httpx.Client] = set()
        self._sockets: set[socket.socket] = set()
        self._listeners: set[Callable[[], None]] = set()
        self._on_cancel_error = on_cancel_error

    @property
    def is_cancelled(self) -> bool:
        return self._cancelled.is_set()

    @property
    def event(self) -> threading.Event:
        return self._cancelled

    def _make_error(self) -> BaseException:
        if self._on_cancel_error is not None:
            return self._on_cancel_error()
        return CancelledError("Media request cancelled")

    def check(self) -> None:
        if self._cancelled.is_set():
            raise self._make_error()

    def register_client(self, client: httpx.Client) -> None:
        with self._lock:
            if self._cancelled.is_set():
                cancelled = True
            else:
                self._clients.add(client)
                cancelled = False
        if cancelled:
            try:
                client.close()
            except UPSTREAM_STREAM_ERRORS as exc:
                LOGGER.debug("Ignoring cancelled client close error: %s", exc)
            raise self._make_error()

    def unregister_client(self, client: httpx.Client) -> None:
        with self._lock:
            self._clients.discard(client)

    def register_socket(self, sock: socket.socket) -> None:
        with self._lock:
            if self._cancelled.is_set():
                cancelled = True
            else:
                self._sockets.add(sock)
                cancelled = False
        if cancelled:
            try:
                sock.close()
            except OSError:
                pass
            raise ConnectError("Media request cancelled")

    def unregister_socket(self, sock: socket.socket) -> None:
        with self._lock:
            self._sockets.discard(sock)

    def add_cancel_listener(self, cb: Callable[[], None]) -> None:
        with self._lock:
            already = self._cancelled.is_set()
            if not already:
                self._listeners.add(cb)
        if already:
            cb()

    def remove_cancel_listener(self, cb: Callable[[], None]) -> None:
        with self._lock:
            self._listeners.discard(cb)

    def cancel(self) -> None:
        with self._lock:
            self._cancelled.set()
            sockets = list(self._sockets)
            self._sockets.clear()
            clients = list(self._clients)
            self._clients.clear()
            listeners = list(self._listeners)
            self._listeners.clear()

        for cb in listeners:
            try:
                cb()
            except Exception as exc:
                LOGGER.debug("Ignoring cancel listener error: %s", exc)

        for sock in sockets:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass

        for client in clients:
            try:
                client.close()
            except UPSTREAM_STREAM_ERRORS as exc:
                LOGGER.debug("Ignoring client close error during cancel: %s", exc)


class CancellableSyncStream(SyncStream):
    """SyncStream subclass that registers its SSLSocket BEFORE blocking `do_handshake()`."""

    def __init__(self, sock: socket.socket, cancellation: CancellationScope | None) -> None:
        super().__init__(sock)
        self._cancellation = cancellation

    def start_tls(
        self,
        ssl_context: ssl.SSLContext,
        server_hostname: str | None = None,
        timeout: float | None = None,
    ) -> httpcore.NetworkStream:
        raw_sock = self._sock
        if self._cancellation is not None and self._cancellation.is_cancelled:
            self.close()
            raise ConnectError("Media request cancelled")

        exc_map: ExceptionMapping = {
            socket.timeout: ConnectTimeout,
            OSError: ConnectError,
        }
        with map_exceptions(exc_map):
            if isinstance(raw_sock, ssl.SSLSocket):
                return TLSinTLSStream(raw_sock, ssl_context, server_hostname, timeout)

            raw_sock.settimeout(timeout)
            # Wrap with do_handshake_on_connect=False so the live SSLSocket fd is registered
            # in CancellationScope BEFORE blocking on do_handshake().
            ssl_sock = ssl_context.wrap_socket(
                raw_sock,
                server_hostname=server_hostname,
                do_handshake_on_connect=False,
            )
            if self._cancellation is not None:
                try:
                    self._cancellation.register_socket(ssl_sock)
                except BaseException:
                    self._cancellation.unregister_socket(raw_sock)
                    try:
                        ssl_sock.close()
                    except OSError:
                        pass
                    raise
                self._cancellation.unregister_socket(raw_sock)

            try:
                ssl_sock.settimeout(timeout)
                ssl_sock.do_handshake()
            except BaseException:
                if self._cancellation is not None:
                    self._cancellation.unregister_socket(ssl_sock)
                try:
                    ssl_sock.close()
                except OSError:
                    pass
                raise

        return CancellableSyncStream(ssl_sock, self._cancellation)

    def close(self) -> None:
        try:
            super().close()
        finally:
            if self._cancellation is not None:
                self._cancellation.unregister_socket(self._sock)


class PinnedNetworkBackend(httpcore.SyncBackend):
    """Dials strictly the pre-validated IP while supporting immediate socket-level cancellation."""

    def __init__(
        self,
        pinned_ip_getter: Callable[[], str],
        cancellation: CancellationScope | None = None,
    ) -> None:
        super().__init__()
        self._pinned_ip_getter = pinned_ip_getter
        self._cancellation = cancellation

    def connect_tcp(
        self,
        host: str,
        port: int,
        timeout: float | None = None,
        local_address: str | None = None,
        socket_options: Iterable[Any] | None = None,
    ) -> httpcore.NetworkStream:
        pinned_ip = self._pinned_ip_getter()
        if self._cancellation is not None and self._cancellation.is_cancelled:
            raise ConnectError("Media request cancelled")

        exc_map: ExceptionMapping = {
            socket.timeout: ConnectTimeout,
            OSError: ConnectError,
        }
        with map_exceptions(exc_map):
            ip_obj = ipaddress.ip_address(pinned_ip)
            family = socket.AF_INET6 if isinstance(ip_obj, ipaddress.IPv6Address) else socket.AF_INET
            sock = socket.socket(family, socket.SOCK_STREAM)
            if self._cancellation is not None:
                self._cancellation.register_socket(sock)
            try:
                if timeout is not None:
                    sock.settimeout(timeout)
                if local_address is not None:
                    sock.bind((local_address, 0))
                if socket_options is not None:
                    for option in socket_options:
                        sock.setsockopt(*option)
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock.connect((pinned_ip, port))
            except BaseException:
                if self._cancellation is not None:
                    self._cancellation.unregister_socket(sock)
                try:
                    sock.close()
                except OSError:
                    pass
                raise
        return CancellableSyncStream(sock, self._cancellation)


class _CoreByteStream(httpx.SyncByteStream):
    def __init__(self, stream: Any) -> None:
        self._stream = stream

    def __iter__(self):
        for chunk in self._stream:
            yield chunk

    def close(self) -> None:
        self._stream.close()


class PoolTransport(httpx.BaseTransport):
    """Thin httpx transport adapter over an explicit httpcore ConnectionPool."""

    def __init__(self, pool: httpcore.ConnectionPool) -> None:
        self._pool = pool

    def handle_request(self, request: httpx.Request) -> httpx.Response:
        core_req = httpcore.Request(
            method=request.method,
            url=httpcore.URL(
                scheme=request.url.raw_scheme,
                host=request.url.raw_host,
                port=request.url.port,
                target=request.url.raw_path,
            ),
            headers=request.headers.raw,
            content=request.stream,
            extensions={**request.extensions, "sni_hostname": request.url.raw_host},
        )
        core_resp = self._pool.handle_request(core_req)
        return httpx.Response(
            status_code=core_resp.status,
            headers=core_resp.headers,
            stream=_CoreByteStream(core_resp.stream),
            extensions=core_resp.extensions,
        )

    def close(self) -> None:
        self._pool.close()


class CancellableHTTPServer(ThreadingHTTPServer):
    """ThreadingHTTPServer that owns, bounds, and tears down accepted downstream sockets and handlers."""

    daemon_threads = True

    def __init__(self, server_address: tuple[str, int], RequestHandlerClass: type[BaseHTTPRequestHandler]) -> None:
        self._conn_lock = threading.Lock()
        self._closing = False
        self._client_sockets: set[socket.socket] = set()
        self._handler_threads: set[threading.Thread] = set()
        super().__init__(server_address, RequestHandlerClass)

    def process_request_thread(self, request: Any, client_address: Any) -> None:
        cur = threading.current_thread()
        with self._conn_lock:
            if self._closing:
                # Immediately drop new connections accepted after abort/close to avoid blocking teardown.
                try:
                    request.close()
                except OSError:
                    pass
                return
            self._client_sockets.add(request)
            self._handler_threads.add(cur)
        try:
            if isinstance(request, socket.socket):
                request.settimeout(DOWNSTREAM_IDLE_TIMEOUT_S)
            super().process_request_thread(request, client_address)
        finally:
            with self._conn_lock:
                self._client_sockets.discard(request)
                self._handler_threads.discard(cur)

    def handle_error(self, request: Any, client_address: Any) -> None:
        if self._closing:
            return
        super().handle_error(request, client_address)

    def abort_active_connections(self) -> list[threading.Thread]:
        """Mark closing and immediately close every accepted downstream socket, returning tracked handler threads."""
        with self._conn_lock:
            self._closing = True
            sockets = list(self._client_sockets)
            threads = list(self._handler_threads)
        for sock in sockets:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass
        return threads

    @property
    def active_handler_count(self) -> int:
        with self._conn_lock:
            return len(self._handler_threads)
