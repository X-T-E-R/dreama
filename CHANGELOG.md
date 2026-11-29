# Changelog

## Unreleased

### Home & Unified Media Library
- **Unified Home rows**: Home now presents merged library rows (`接下来看`, `最近添加`, `电影`, `剧集`, `收藏`, and optional `其他视频`), customizable via **设置 › 首页** (toggle visibility, reorder, and reset to defaults) or the bottom **编辑首页** shortcut.
- **Local & WebDAV shelves moved into the unified library**: Standalone Local video and WebDAV source shelves no longer appear directly on Home; their videos are organized into Home's merged rows and remain browsable by source under **媒体库 › 按播放源**.
- **Plugin source shelves**: Installed plugin sources (such as Jellyfin) continue to appear as their own Home rows (appended to the end by default, toggleable and reorderable in **设置 › 首页**), with dimmed cached fallback when offline and full preservation of row order, toggle state, and favorites across disable/re-enable cycles.

### Playback Formats
- **Software audio decoding**: AC-3, E-AC-3 (including the Atmos/JOC bed), DTS (core, DTS-HD MA, DTS Express), TrueHD and MP1/MP2 audio now play through a bundled audio-only FFmpeg 7.1.5 (LGPL-2.1+), used only where the headset has no platform decoder. DTS in Blu-ray style MPEG-TS (stream type 0x82) is now read for local, WebDAV and DLNA playback.
- **Stereo downmix**: 3.0 to 7.1 audio from either decoder is folded to stereo with an ITU-R BS.775 / ATSC A/52 Lo/Ro matrix (LFE omitted), a -3 dB trim and a zero-latency peak limiter, so dialogue stays centred and nothing clips.
- **Honest track list**: Audio tracks show codec and channels (e.g. `中文 · DTS-HD 5.1`); tracks no decoder can play are listed with `(不支持)`, are never chosen by default, and selecting one keeps the current track with a notice. A file whose only audio is undecodable plays silently with a notice; one whose video is undecodable stops with the codec named.
- **Unsupported containers**: RMVB/RM, WMV/ASF, ISO, M2TS/MTS and OGV/OGM files are listed with a `暂不支持` badge instead of being hidden, open with a message saying why, and are never picked as a movie's default or fallback version. Playback errors now name the cause: container, video codec, video beyond the decoder's capabilities, audio codec or audio output.
