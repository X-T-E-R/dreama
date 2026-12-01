# Dreama Open Stereo Server

Hardware-portable, open-source (**GPL-3.0-or-later**) remote GPU 2D-to-3D stereo streaming server for Dreama XR clients. It demuxes an authorized single-container or dual-stream DASH (separate video + audio `.m4s`) source, runs real-time monocular depth estimation + optional single-eye GPU super-resolution (`VSR`) + MIT `nunif/iw3` `dilate_edge(2,1)` + `MLBW` Full-SBS synthesis + optional scene-cut-guarded `RIFE` 2x frame interpolation (`VFI`), and streams a single-timeline HEVC/H.264 + AAC MPEG-TS stream over HTTP.

## Quick Start

### 1. Install

```bash
cd stereo-server
python -m venv .venv
# Linux / macOS: source .venv/bin/activate
# Windows PowerShell: .venv\Scripts\Activate.ps1
pip install -e ".[dev]"
```

Install a PyTorch build matching your hardware (NVIDIA CUDA, Apple Silicon MPS, or CPU). On NVIDIA GPUs, installing TensorRT (`tensorrt`) enables FP16 `STRONGLY_TYPED` VSR engines automatically; otherwise VSR falls back to PyTorch FP16 `channels_last` CUDA Graph.

### 2. Download Weights (Not Bundled in Git)

Place user-obtained weights inside `./weights` (or set `DREAM_STEREO_WEIGHTS_DIR`):

- **Depth engine (required):** Official Apache-2.0 `depth_anything_v2_vits.pth` / `.safetensors` (or a compatible ViT-Small checkpoint).
- **Stereo synthesizer (required):** MIT `nunif/iw3` MLBW weights (`iw3_mlbw_l2s_d1*.pth`, and optionally `iw3_mlbw_l2_d2*.pth`, `iw3_mlbw_l2_d3*.pth`, plus `iw3_mask_mlbw_l2*.pth` & `iw3_light_inpaint_v1*.pth` for opt-in `inpaint=true`).
- **Real-time VSR & RIFE VFI (optional):** Place user-obtained `SPAN` / `SRVGGNetCompact` `.pth` and `RIFE` `flownet.pkl` checkpoints under `./weights/vsr/` (cached TensorRT `.plan` files are generated under `./weights/vsr/trt_cache/`).

See [`LICENSE-THIRD-PARTY.md`](./LICENSE-THIRD-PARTY.md) for the complete software & checkpoint license matrix.

### 3. Configure & Run

```bash
cp .env.example .env
# Local loopback only (safe default):
dreama-stereo-server --weights-dir ./weights

# LAN deployment with token authentication (recommended):
DREAM_STEREO_HOST=0.0.0.0 \
DREAM_STEREO_TOKEN="$(python -c 'import secrets; print(secrets.token_urlsafe(32))')" \
DREAM_STEREO_ALLOW_ORIGINS="http://192.0.2.50:8096" \
dreama-stereo-server --weights-dir ./weights
```

## Security Model & Preparation Failover Boundaries

1. **Fail-Closed Network Binding (`security.py`)**
   - Binds to `127.0.0.1:9979` by default.
   - Refuses to bind to `0.0.0.0` or any non-loopback address unless either `DREAM_STEREO_TOKEN` is set (constant-time `Authorization: Bearer` / `X-Stereo-Token` on control endpoints + HMAC-SHA256 generation-bound `?ticket=` on `/stream/{id}.ts`) **or** `DREAM_STEREO_ALLOW_PRIVATE_LAN=1` is explicitly enabled (which still blocks non-private peer IPs at the TCP socket level without trusting `X-Forwarded-For`).
2. **Controlled Single-Source Media Egress & Cancellation (`egress.py`, `media_proxy.py`, `transport_cancel.py`)**
   - Media demuxing (`PyAV`) is locked to `protocol_whitelist=http,tcp` and reads exclusively from an ephemeral `127.0.0.1:0` one-time-token HTTP Range/HLS proxy bound to **one verified candidate per generation** (zero cross-mirror byte stitching).
   - Every outbound URL is checked **before and after** admin URL rewrites, across **all** resolved DNS `A` and `AAAA` records (unwrapping IPv4-mapped IPv6), and on every bounded HTTP redirect hop.
   - Loopback, link-local, cloud metadata (`169.254.169.254`, `100.100.100.200`, `fd00:ec2::254`), multicast, unspecified, private/CGNAT subnets, and the server's own listening port are blocked by default. Private media servers (e.g. local Jellyfin/NAS) are reachable only when explicitly authorized via `DREAM_STEREO_ALLOW_ORIGINS`, `DREAM_STEREO_ALLOW_CIDRS`, or `DREAM_STEREO_URL_REWRITES`.
   - Connections pin the validated IP at dial time while preserving TLS SNI/certificate verification, and register raw TCP / `SSLSocket` handles before `connect()` and `do_handshake()` so cancellations abort stalled handshakes immediately.
   - Cross-origin backups and redirects automatically strip `Authorization`, `Cookie`, and media-server auth tokens. Query strings (including signed stream tickets) and header values are omitted from access/egress logs.
3. **Preparation-Time CDN Failover & Per-Generation Track Confirmation (`candidate_probe.py`)**
   - `backupUrls` / `audioBackupUrls` provide **preparation-time failover** (during `/session/start` and `/session/{id}/seek`), bounded by one shared wall-clock preparation deadline (`DREAM_STEREO_EGRESS_TIMEOUT_S`) spanning DNS resolution, fast HTTP probes/redirects, and real PyAV demux probing.
   - Each generation verifies that the chosen candidate is actually demuxable by PyAV and contains the explicitly requested `audioTrackIndex` (`len(audio_streams) > audioTrackIndex`); candidates missing the requested track are skipped rather than silently substituting track `0`.
   - `separateAudioAccepted: true` is returned **per generation** (on both `/session/start` and `/session/{id}/seek`) only when the active generation verified and attached a separate audio source containing the requested track.
   - Once a candidate is promoted to playback, `LocalMediaProxy` restores full `DREAM_STEREO_EGRESS_TIMEOUT_S` and stays bound strictly to that single source; mid-stream upstream drops terminate that generation cleanly so the client can seek or fall back locally rather than stitching bytes from another mirror.
4. **No Blind `Host` Header Reflection**
   - `streamUrl` uses `DREAM_STEREO_PUBLIC_ORIGIN`, or validates `Host` against discovered local interface IPs + listening port; spoofed `Host` headers are never reflected.

## Pipeline Architecture & Hardware Portability

- **Unified Single/Dual-Input PyAV Pipeline (`pipeline.py`, `pipeline_run.py`, `session_lifecycle.py`):** Demuxes single-container streams or split DASH video + audio tracks onto one monotonic timeline (preserving legitimate forward audio PTS gaps with sample-accurate silence padding), supports optional CUDA NVDEC (`*_cuvid`) hardware decode + resize (`DREAM_STEREO_HWACCEL_DECODE=auto|cuda|off`) with automatic CPU fallback, and enforces an atomic generation state machine (`STARTING / ACTIVE / TRANSITIONING / DRAINING / STOPPED`).
- **Golden Stereo + VSR/RIFE Order (`enhancer.py`, `warp.py`):** Runs LR depth inference + aspect-aligned depth rect -> optional 1x mono GPU VSR (`vsrMode`: `off | auto | fast | live_action | anime | cg`) + HR RGB-guided depth upsampling -> `iw3` MLBW Full-SBS DIBR (with bottom hard-subtitle depth flattening) -> optional scene-cut-guarded `RIFE` 2x stereo batch interpolation (`vfiMode`: `off | rife_2x`, skipped on `>=45 fps` sources).
- **Honest Teardown Barrier & Zero Orphan Processes:** In-process PyAV eliminates `ffmpeg`/`ffprobe` subprocess leaks; `stop` returns `stopped: true` and releases the session slot only after every worker thread and proxy listener/handler has exited (otherwise returns HTTP `503` with `X-Stereo-Error-Code: session_draining` while a background drainer holds the slot until threads exit).
- **Real Encoder Probing (`encoders.py`):** Startup probes a tiny synthetic frame through `hevc_nvenc`/`qsv`/`amf`/`videotoolbox` and `h264_nvenc`/`qsv`/`amf`/`videotoolbox`/`libx264`, advertising only verified working codecs in `/health`.
- **Unified Physical Disparity Scale:** `multiplier = 1.0` maps to `separation = 0.010` per eye (`2.0%` binocular disparity); `multiplier = 5.0` maps to `separation = 0.050` (`10.0%` binocular).

## Wire API Summary

| Endpoint | Purpose |
| --- | --- |
| `GET /health` | Hardware GPU name, verified `supported_codecs`, `default_engine`, per-engine stats, `params_contract`, `stereo`, `enhancer` (`vsr_ready`, `vfi_ready`, `vsr_modes`, `vfi_modes`), and `features` (`dual_stream_dash`, `cdn_failover`, `separate_audio_confirmation`, `vsr`, `vfi`) |
| `POST /session/start` | Start stereo session (`url`, `headers`, `backupUrls`, `audioUrl`, `audioBackupUrls`, `audioHeaders`, `startMs`, `engine`, `multiplier`, `convergence`, `codec`, `inpaint`, `audioTrackIndex`, `vsrMode`, `vfiMode`); returns per-generation `separateAudioAccepted`, `vsrMode`, `vfiMode`, `outFps`; `409` when busy |
| `POST /session/{id}/seek` | Atomic generation-isolated seek (`positionMs`), re-verifying candidates and returning new `generation`, `streamUrl`, `separateAudioAccepted`, `audioTrackIndex`, `vsrMode`, `vfiMode`; `503 session_draining` if previous generation has not exited within teardown budget |
| `POST /session/{id}/params` | Zero-reconnect live hot-update of `multiplier`, `convergence`, `engine`, `inpaint`, `vsrMode`, `vfiMode` |
| `POST /session/stop` | Idempotent stop requiring `sessionId` (and optional `generation` guard); returns `stopped: true` once fully exited or HTTP `503` (`error_code: "session_draining"`) while workers finish draining |
| `GET /stream/{id}.ts?g={gen}` | Live Full-SBS MPEG-TS stream (`409` on stale generation, `410` on ended run) |

## Running Tests

```bash
pytest
```
