# Upstream Cherry-Pick Guide (`cinema-suite` & `feat/stereo-server`)

This guide documents the commit structure, prerequisites, conflict surfaces, and verification
commands for cherry-picking the `cinema-suite` feature stack onto upstream `yexrob/dreama`
(base commit `889e8a9`) without altering `Dreama Host`, `host/**`, or upstream release workflows.

## Branch Topology

- `main`: Untouched upstream baseline (`yexrob/dreama@889e8a9`).
- `feat/stereo-server`: Single standalone GPL-3.0 commit (`stereo-server/` + third-party licenses +
  `docs/technical-notes.md`). Zero Android files touched; can be merged or subtree-split
  independently.
- `cinema-suite`: Five logically scoped, independently reviewable commits branched from `main`:
  1. **Commit 1** (`feat/stereo-server`): `feat(stereo-server): add standalone GPL-3.0 remote GPU stereo, VSR, and RIFE streaming server` —
     modularized standalone LAN remote GPU stereo server (`stereo-server/` with NVDEC, mono RIFE 2x pre-DIBR,
     6-mode VSR including 720p->1440p TensorRT supersampling, bounded DNS concurrency, HLS probe deadline
     propagation, dual-stream DASH + strict `audioTrackIndex` failover, `503 session_draining`, typed `422`
     egress vs `401`/`403` auth errors) and licensing/architecture notes (`docs/technical-notes.md`).
  2. **Commit 2** (`feat(library): add Room v7 genre schema, multi-dimensional filter query engine, and wall filter UI`):
     Room schema `v6 -> v7` (`title_genres`, `WALL_DATABASE_MIGRATION_6_7`), stateless multi-filter
     `LibraryQueryEngine`, `SourceFilterEngine`, and headset wall filter/detail sheets.
  3. **Commit 3** (`feat(plugin-runtime): add protocol v1.1 structured filters, crypto/protobuf bridges, and live danmaku transport`):
     Plugin protocol v1.1 `filters`/`chapters`/`liveDanmaku` fields, Okio-hex `PluginCrypto`,
     `PluginProtobuf`, `BiliLiveDanmakuSource` off-QuickJS WebSocket danmaku, narrow RFC 2544
     (`198.18.0.0/15`) Fake-IP TLS egress support (`NetworkPolicy`, `HostDanmakuTransport`), and
     storage-preserving built-in plugin upgrades (`PluginHost`).
  4. **Commit 4** (`feat(sources): add Jellyfin v2, Plex, OpenList, Stremio, IPTV plugins, .strm, USB OTG, and CID subtitles`):
     Clean 5-plugin builtin allowlist (`jellyfin`, `plex`, `openlist`, `stremio`, `iptv`), explicit
     `PackBuiltinPlugins` allowlist in `player/app/build.gradle`, OpenList `/api/fs/other` `video_preview`
     transcoding streams, Jellyfin same-origin `X-Emby-Token` HLS auth, bounded Okio `WebDav.java`,
     multi-instance WebDAV/SMB storage, `.strm`/`.m3u` parser, USB OTG SAF support, and
     `XunleiCidSubtitleFetcher`.
  5. **Commit 5** (`feat(player): add :9978 remote console, RemoteStereoClient, SGSR v1, cinema halls, palette overhaul, and binaural/BT sync`):
     `:9978` phone web console (`PhoneRemoteServer`, `PhoneRemoteAuthManager`, `RemoteConsoleCard`)
     with quality/VSR/VFI/aspect-ratio/loop controls, hardware-agnostic `RemoteStereoClient` (Frame-0
     `vsrMode`/`vfiMode`, dual-stream DASH audio offload, HTTP `422` egress vs `401`/`403` auth separation),
     native Quest 3S `SGSR v1` spatial super-resolution shader (`xr_shaders.c`, `test_sgsr.c`), hardware
     aspect-ratio override (`自适应 / 16:9 / 21:9 / 4:3`), 4-tab Palette overhaul & pure-minimal
     `TransportBar` with zero-jump timeline/speed latch and offload preservation across quality switches,
     native cinema lighting/seats (`xr_cinema`, `xr_room`), BT.2100 PQ/HLG tone mapping (`xr_hdr`),
     1-Euro pointer smoothing (`xr_one_euro`), IMU stillness auto-pause (`xr_imu_still`), HUD
     auto-hide, bounded mid-playback recovery, and binaural/Bluetooth A/V latency compensation.

## Upstream Compatibility & Non-Breaking Invariants

- **Dreama Host source & ABI preserved**: `host/**`, `.github/workflows/{ci.yml,host.yml}`,
  `local/dreamahost/**`, `DreamaHostPlayerActivity`, `LiveGatedFramePath.java`,
  `DreamaHostPaletteStore.kt`, `HostSessionStrip.kt`, `DreamaHostUi.kt`, `xr_depthalign.c`
  (`liveGated`), `xr_overlay.c`, and `test_gated_replay.c` remain byte-identical to upstream
  `889e8a9`. Canonical `WebDav.load()` remains scoped strictly to the `"webdav"` slot so sibling
  user WebDAV shares do not suppress Host media auto-configuration. Shared UI/XR entry points
  (`CastScreen.kt`, `SettingsScreen.kt`, `xr_layers.c`, `xr_room.c`, `xr_session.c`, `xr_input.c`)
  keep Host branches intact; end-to-end Mac Host + Quest hardware interop remains a target-device
  check (not covered by Windows host JVM/C tests).
- **Native ABI, layer ceiling & upstream stereo warp preserved**: `xr_shared.h` slots `0..133` are
  unchanged (new local input slots are appended at `134..140`), `xr_layers.c` + `xr_cinema.c`
  enforce `min(runtime max, 13, 16)` (classifying Cog readout/marks/thumbs, legacy bar toggles, and
  ambient glow as droppable ahead of `stickBadge`/danmaku/subtitles while keeping video, Host
  session strip, palette/panel sheets, and active pointer protected), and upstream `xr_shaders.c`
  stereo warp (`DEPTH_WARP`/`UPSAMPLE`/`OFFSET`) plus `COG_SEP_MAX = 0.015f` are untouched.
- **Room migration continuity**: Upstream schemas `1.json..6.json` and `PrivacyStore.kt`
  (`MIGRATION_5_6`) are unchanged; genre indexing is layered cleanly on `MIGRATION_6_7` (`7.json`).
  Keep public and private APK signing/install lanes separate; schema migration compatibility does
  not imply cross-key APK upgrade eligibility.
- **Build toolchain & release hygiene**: Keeps upstream `compileSdk 37` and literal
  `ndkVersion "29.0.14206865"`. Keep Debug APKs local (NDK debug info embeds local build paths);
  distribute only clean Release builds audited for nested plugin and native binary cleanliness.

## Cherry-Pick Recipes

### Option A: Only the LAN Stereo Server
```bash
git cherry-pick feat/stereo-server
```
No Android dependencies or conflict surfaces.

### Option B: Media Library Filters + Plugin Protocol v1.1 + Sources (Commits 2–4)
```bash
git cherry-pick <commit-2> <commit-3> <commit-4>
```
- Commit 3 depends on Commit 2's `SourceFilterModels` types. Note: Commit 3 ships the
  `BiliLiveDanmakuSource` bridge and plugin protocol v1.1 fields, while player-side live-danmaku
  binding (`LocalPlayerXR.java`) lands in Commit 5.
- Commit 4 depends on Commit 3's plugin protocol v1.1 `filters` / `crypto` / `protobuf` host hooks.
- Potential conflict surfaces if upstream evolves first: `LibraryDatabase.kt` / `WallDatabase`
  version bump, `player/app/build.gradle` (`PackBuiltinPlugins`), and `strings.xml`.
- Commits 2–4 are validated on this linear stack; re-run full Android/kit checks on Linux/JDK 17
  and Node 22 if cherry-picking Option B without Commit 5.

### Option C: Full Player + `:9978` Console + Cinema Halls Stack (Commits 2–5)
```bash
git cherry-pick <commit-2> <commit-3> <commit-4> <commit-5>
```
- Commit 5 references Commit 4's `StrmParser`, `WebDavStore`, `UsbVolumeHelper`, and Commit 2–3's
  `SourceFilterEngine` and `LiveDanmakuConfig`.
- Potential conflict surfaces if upstream evolves first: `xr_shared.h` (re-base appended slots
  above upstream's `IN_SLOTS`), `XrRenderer.java`, `PaletteState.kt` / `PaletteRenderer.kt`, and
  `LocalPlayerXR.java`.

## Verification Commands

1. **Stereo Server (Python / pytest)**:
   ```bash
   cd stereo-server
   pytest -q
   ```
2. **Plugin Kit & Built-in Plugins (Node.js)**:
   ```bash
   cd tools/plugin-kit
   node --test test/*.test.js
   ```
3. **Native C Host Unit Tests (GCC / MinGW)**:
   ```bash
   make CC=gcc -C player/app/src/test/cpp clean test
   ```
4. **Android JVM & Robolectric Unit Tests**:
   ```bash
   cd player
   ./gradlew :app:testNonRootDebugUnitTest
   ```
5. **Android Debug + Release APK Build & Builtin-Plugin Asset Audit**:
   ```bash
   cd player
   ./gradlew :app:assembleNonRootDebug :app:assembleNonRootRelease
   jar tf app/build/outputs/apk/nonRoot/debug/app-nonRoot-debug.apk | grep builtin-plugins
   jar tf app/build/outputs/apk/nonRoot/release/app-nonRoot-release-unsigned.apk | grep builtin-plugins
   ```
