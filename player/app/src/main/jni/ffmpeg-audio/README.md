# ffmpeg-audio：软件音频解码（libffmpegJNI.so）

头显的 MediaCodec 解不了的音频（AC-3、E-AC-3、DTS、TrueHD、MP2 等）由这里的
FFmpeg 解码。只有音频解码器，不含视频解码、封装解析、网络和滤镜；视频仍然只走
MediaCodec。

| 内容 | 来源 | 许可 |
|---|---|---|
| `arm64-v8a/libavcodec.a`、`libswresample.a`、`libavutil.a`，`include/` | FFmpeg 7.1.5（`ffmpeg-7.1.5.tar.xz`，SHA-256 `de668509…d558f`，FFmpeg 发布密钥签名） | LGPL-2.1+（`COPYING.LGPLv2.1`），没有 `--enable-gpl` / `--enable-nonfree` |
| `ffmpeg_jni.cc` | Media3 1.11.1 的 FFmpeg 扩展（`androidx/media` 8c6678b6），打了 `patches/0001` | Apache-2.0（`LICENSE.media3`） |
| `src/main/java/androidx/media3/decoder/ffmpeg/` 下的 5 个 Java 文件 | 同上（只取音频部分，没有视频渲染器），打了 `patches/0002` | Apache-2.0 |
| `Android.mk`、`android/ffmpeg_stub.c`、`build-ffmpeg.sh`、`patches/` | 本项目 | GPLv3 |

## 解码器

`aac ac3 eac3 dca truehd mlp flac alac vorbis opus mp3 amrnb amrwb pcm_mulaw pcm_alaw`

即 Media3 `FfmpegLibrary.getCodecName()` 会要的全部音频类型：

- `dca`：DTS 核心、DTS-HD MA（XLL 无损）、DTS-HD HRA、DTS Express。DTS:X 的对象部分不解，只放它的 DTS-HD 基础声道；DTS UHD（`audio/vnd.dts.uhd`）解不了。
- `truehd`：无损，最多 8 声道；Atmos 对象子流忽略，放 7.1 基础声道。
- `eac3`：E-AC-3 和 E-AC-3 JOC（流媒体 Atmos）的基础声道。
- `mp3`：MPEG-1/2 Layer I、II、III（Media3 把 `audio/mpeg-L1`、`audio/mpeg-L2` 也交给它），所以 DVD、`.mpg` 和电视录像里的 MP2 有声音了。
- `mlp`：和 `truehd` 共用代码，几乎不占体积；Media3 目前没有 MLP 的类型（Matroska 的 `A_MLP` 不认），暂时用不到。

`FfmpegCodecCoverageTest` 检查这份列表和 `getCodecName()` 对得上。

## 和平台解码器的关系

`com.limelight.local.audio.LocalRenderersFactory`：平台的 `MediaCodecAudioRenderer`
排第一、`FfmpegAudioRenderer` 排第二，两者支持程度相同时选平台的；FFmpeg 只接平台
没有解码器的格式。两者共用一个 `AudioSink`（同一个音频时钟），解出的多声道都经过
`StereoDownmixAudioProcessor` 混成立体声。

只给 arm64-v8a 编译（Dreama 面向的头显都是 arm64）；其他 ABI 编进一个同名的
`ffmpeg_stub.c`，它的 `JNI_OnLoad` 返回错误，于是 `FfmpegLibrary.isAvailable()` 为
false，播放和以前一样。

## 补丁

- `0001-android-channel-order.patch`：FFmpeg 按流自己的声道布局输出，Android（和下混）
  按声道数对应的默认 channel mask 读。3.0、5.0、5.1、7.1 两边一致；2.1、3.1、4.0、
  4.1、6.0、6.1、7.0 这类布局里中置、LFE 或后中会落到别的声道上。补丁让 swresample
  重排到同声道数的 Android 布局。
- `0002-no-checker-qual.patch`：去掉 `FfmpegLibrary` 对 checker-qual 注解的依赖（应用里没有这个库）。

## 重新生成

```bash
sh player/app/src/main/jni/ffmpeg-audio/build-ffmpeg.sh                 # 两步都做
sh player/app/src/main/jni/ffmpeg-audio/build-ffmpeg.sh --sources-only  # 只更新 Media3 源码并打补丁
sh player/app/src/main/jni/ffmpeg-audio/build-ffmpeg.sh --libs-only     # 只重新编译 FFmpeg
```

需要 `app/build.gradle` 里 `ndkVersion` 指定的 NDK（或设 `ANDROID_NDK_HOME`）、curl、
支持 xz 的 tar、make、patch。下载缓存在 `~/.cache/dreama-ffmpeg`，每个文件都按脚本里
固定的 SHA-256 校验，不符就停。脚本确认 configure 报告的许可是 LGPL 2.1 or later，
并拒绝装入含本机路径的库。编出来的 `libffmpegJNI.so` 约 1.5 MB。

升级 Media3 时：改脚本里的 `MEDIA3_VERSION` / `MEDIA3_COMMIT` 和各文件的 SHA-256，
跑 `--sources-only`，补丁打不上就按新代码重做。

## LGPL

FFmpeg 静态链接进 `libffmpegJNI.so`。Dreama 以 GPLv3 发布完整源码，FFmpeg 的源码
版本、配置和构建步骤都在 `build-ffmpeg.sh` 里，任何人都能换一个 FFmpeg 重新编译
这个库再装回应用，满足 LGPL-2.1 第 6 条。
