# Dreama 技术说明

> 这是项目的详细技术笔记：算法来源、实测数据、各播放源和格式的实现细节、第三方代码清单。项目介绍和快速上手见根目录的 [README](../README.md)。文中的相对路径都相对仓库根目录。

在 PICO 4（骁龙 XR2 Gen 1）上把普通 2D 视频实时转成立体 3D。

> 2026-11-25 起 App 对外名称改为 **Dreama**，Android applicationId 由 `dev.depth3d.player` 改为 `dev.dreama.player`。协议级标识保持不变：mDNS 服务类型 `_depth3d-host._tcp`、插件 id `dev.depth3d.*`、日志目录 `Download/depth3d`，Mac 伴侣应用仍叫 `depth3d Host`。

## 参照

- **起因**：B 站 UP 主 Ao_Lei 给 PiliPlus 加了 VR 播放和 AI 转 3D（BV1tD4E6NE7s、BV1ZBsc6aERv）。他没公开算法，但评论区说得很清楚：新版是照着 **MoonlightXR** 做的，深度模型是 **ZipDepth**。
- **ZipDepth**（[fabiotosi92/ZipDepth](https://github.com/fabiotosi92/ZipDepth)，ECCV 2026，MIT）：6.1M 参数的单目深度模型，从 Depth Anything V2-Large 蒸馏而来。输出相对逆深度，值越大越近。仓库里有 `zipdepth_base_npu.pth`，是给移动端和 ONNX 导出用的无 unfold 版本。
- **MoonlightXR**（[Gilleece/moonlight-android-xr](https://github.com/Gilleece/moonlight-android-xr)，GPLv3）：一个 OpenXR 原生的串流客户端，全部在头显本地算出双眼画面。DepthRay 播放器也是这个作者做的。它的 README 写明了 XR2 Gen 1（Quest 2、Pico 4）上的做法：
  - ZipDepth 用 **int8 动态量化**，**256×256**，经 LiteRT XNNPACK 跑在 **CPU** 上（`zipdepth_256_int8dr.tflite`，6 MB）
  - **每秒 12 张深度图**，和画面帧率脱钩，深度大约滞后 50 ms
  - 画面 1440p、72 Hz
  - 作者注明 Pico 4 **没测过**

## 处理流程（和头显上的一致）

```
解码帧 -> 4x4 盒式缩小 -> ZipDepth（256 短边） -> 逐帧鲁棒归一化 + 时间平滑（切镜头重置）
      -> 颜色引导的联合双边上采样到 1/4 分辨率 + 边缘吸附
      -> 每只眼反解偏移：找落到本像素的源像素，多个时最近的胜出（遮挡）
      -> 按偏移采样全分辨率画面，左右边缘渐弱
```

默认参数取自 MoonlightXR 的盲测结论：分离度为画面宽度的 0.6%，再大不会更有立体感，只会更累、边缘更脏。

## 阶段

1. **桌面原型（`proto/`，已跑通）**：把视频转成全宽 SBS，在 PICO 4 自带播放器里按左右 3D 看，先验证效果、调参数。
2. **模型上头显**：把 ZipDepth NPU 版导出成 256 int8 的 TFLite，在 PICO 4 上实测 CPU（XNNPACK）和 GPU delegate 的耗时，确认每秒 12 张深度图做不做得到。
3. **PICO 4 原生播放器（`player/`，第一版已跑通）**：OpenXR（PICO 的 loader）+ MediaCodec 解码本地或网盘视频 + GLES 实现上面的 warp（双边上采样、偏移搜索、采样三个 pass）+ 两个视角各一个 layer。渲染部分打算直接借 MoonlightXR 的 `xr-renderer`，所以整个项目跟着用 **GPLv3**。

## PICO 4 实测（2026-11-24）

在空闲状态下用 TFLite `benchmark_model` 测，取 40 次的平均：

| 模型 | 后端 | 每张耗时 |
|---|---|---|
| ZipDepth int8 动态量化，256×256 | CPU XNNPACK 1 线程 | 31.9 ms |
| 同上 | CPU XNNPACK 2 线程 | 23.2 ms |
| 同上 | **CPU XNNPACK 4 线程** | **16.7 ms** |
| 同上 | GPU delegate | 18.1 ms |
| ZipDepth fp16，512×288 | GPU delegate | 34.4 ms |
| 同上 | CPU XNNPACK 4 线程 | 77.9 ms |

结论：深度模型走 CPU int8 256、4 线程，把 GPU 留给解码后的 warp 和合成。每秒 12 张只占约 20% 的时间，还有余量提到 15–20 张。播放时有解码和渲染负载，数字会变差，要在播放器里再测一次。

PICO 4 自带播放器的「3D 左右」按半宽格式解。原型默认输出 `--layout pico`：整帧 2W×2H，每只眼保留全部横向分辨率。

## 播放器实测（2026-11-24，PICO 4，1920×800 24fps H.264）

| 项目 | 数值 |
|---|---|
| 深度模型 | ZipDepth fp16 512×288，GPU delegate（MoonlightXR 默认路线） |
| 推理 | 约 26 ms 一张，每秒 19.6–20.5 张（上限 20），没有因忙跳帧 |
| 深度滞后 | 平均 49 ms（1.2 帧），最差 127 ms |
| 显示 | 72 Hz，warp 每帧 GPU 1.93 ms，丢帧 0，漏刷新 0 |

主观：非常流畅。播放时 GPU 推理比空闲时 benchmark 的 34 ms 还快，所以不用退回 CPU int8 那条路。

### 播放器构建

```bash
cd player
export JAVA_HOME=$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew assembleNonRootDebug
adb install -r -g app/build/outputs/apk/nonRoot/debug/app-nonRoot-debug.apk
```

头显应用库里叫 **Dreama (Debug)**。基于 MoonlightXR 75d92f2，代码在 `player/app/src/main/java/com/limelight/local/`。从这一版起需要 Android 6.0（API 23）以上，头显都满足。

软件音频解码用的 FFmpeg 静态库已经编好放在仓库里（`player/app/src/main/jni/ffmpeg-audio/arm64-v8a/`），构建时直接链接。要重新编译或升级，跑 `sh player/app/src/main/jni/ffmpeg-audio/build-ffmpeg.sh`，说明见同目录的 `README.md`。

#### 支持的头显

只在 **PICO 4** 上开发和测试过。启动时按 Build 信息认出平台和型号，各自的起步参数（默认帧率、深度频率、房间档、深度计算路线）放在 `player/app/src/main/java/com/limelight/headset/`，规格见 `docs/specs/10-headset-platform.md`。日志开头的 `headset …` 一行和问题反馈里的 `platform` / `headset model` 两行写着认出的结果。

| 头显 | 状态 |
|---|---|
| PICO 4 | 已测，XR2 Gen 1 档位（72 fps、每秒 12 张深度图、小房间） |
| 其他 PICO（Neo 3、4 Ultra 等） | 未测，标准档位（90 fps、每秒 20 张深度图） |
| Quest 2、Quest Pro | 未测，沿用 XR2 Gen 1 档位 |
| Quest 3、3S 等其他 Quest | 未测，标准档位 |
| 其他 OpenXR 头显 | 未测，通用 OpenXR、标准档位，其余全按 runtime 报的能力来 |

#### TMDB 密钥注入与署名

构建时按以下优先级从本地未提交配置中读取内置 TMDB 密钥（支持 v4 读取令牌 `eyJ...` 或 v3 API Key）并写入 `BuildConfig.TMDB_API_KEY`，均未设置时为空串（离线模式，仍可在应用内填写用户自己的密钥）：

1. `player/keystore.properties` 的 `tmdbApiKey`（或 `TMDB_READ_TOKEN` / `TMDB_API_KEY`，参考 `player/keystore.properties.example`）
2. `player/local.properties` 的 `tmdb.apiKey`（或 `TMDB_READ_TOKEN` / `TMDB_API_KEY`）
3. 环境变量 `TMDB_READ_TOKEN` 或 `TMDB_API_KEY`

> 影片资料和图片来自 [TMDB](https://www.themoviedb.org/)。本产品使用 TMDB API，但未获 TMDB 认可或认证（This product uses the TMDB API but is not endorsed or certified by TMDB.）。

### 首页（播放墙）

打开后是照 `design-opus` 做的播放墙（Compose，`local/wall/`）：

- **首页**：最上面是最近看过的片子（没看过就是最新的一个），按「继续播放」从上次的位置接着看；下面一行「继续观看」，混排所有播放源，点卡片直接续播；再往下每个播放源一行海报，点行标题进入这一类。某个源连不上时只有它那一行显示「连不上」和「重试」。
- **媒体库**：左边是播放源，右边是选中源里的文件夹；没有海报的文件夹用里面几段视频的画面拼成缩略图。点进去是 6 列海报网格。
- **详情**：继续播放 / 从头播放，下面是进度和剩余时间。
- **投屏**：上半部分是投屏接收，显示接收端的名字和状态：iPad / iPhone 屏幕镜像（见下文「AirPlay 屏幕镜像」）和手机视频 App 投屏（见下文「手机投屏」）。下面的「电脑串流」进入 Moonlight 原来的电脑列表。右上角齿轮是串流设置。

本机视频的海报是从视频里截的一帧（十分之一处，最多 5 分钟），截一次就缓存在应用缓存目录，不重复解码；网盘里的视频不截帧，用色块和片名代替。观看进度存在 Room 里（`wall.db`），暂停、退出播放时写入；看过 30 秒以上、剩余超过 1 分钟（且超过 5%）的才进「继续观看」。

### 播放源

播放源都实现同一个接口 `local/media/MediaSource.kt`（首页 → 分类浏览 → 详情 → 播放信息，全部是 suspend），数据模型按产品方案 2.4：Source → Category → Item → PlaybackInfo。QuickJS 插件也实现这个接口。现在内置：

- **本机**：MediaStore 里的所有视频，按所在文件夹分类，另有「全部视频」。第一次打开会请求存储权限，拒绝后首页那一行有「允许访问」。
- **Google Drive（WebDAV）**：见下一节。没有配置过时，会在局域网里自动找 `_webdav._tcp`，找到后首页空状态和媒体库里会显示出来，点一下填密码即可；媒体库的「管理播放源」可以改地址和密码。保存前会先连一次，密码错了当场提示。
- **SMB 共享（Windows 共享 / Samba / NAS）**：见下文「SMB 共享」。

- **Jellyfin / Emby（内置插件）**：设置里的「播放源与插件」或媒体库左栏的「添加播放源」。会在局域网里自动搜索服务器（UDP 7359 探测），也可以手动填地址；地址和账号密码用手机扫码填。加好后首页和媒体库出现它的海报行，电影和剧集有详情页（选季选集、继续看），播放进度回写到服务器。同一页还能管理插件：查看权限、停用、卸载、看日志、添加第三方插件仓库。已知缺口：VR 画面里还不显示外挂字幕；详情页不能选清晰度、字幕和音轨（清晰度可以在播放时从手持画板「字幕音轨」页换，插件列出的音频版本还不能选）；尚未在头显上验证。

播放时扳机键暂停或继续，摇杆每推一下跳 10 秒。

### 能放的格式

本机、WebDAV、SMB 共享、DLNA 投屏和插件播放用同一套解码器。视频只用头显的 MediaCodec 解码；音频先用 MediaCodec，头显没有的解码器交给内置的 FFmpeg（只有音频解码器，见 `jni/ffmpeg-audio/README.md`）。头显的音频解码器起不来或解到一半出错时，这个条目里这种格式不再交给它，从原位置改用 FFmpeg 重新放一次（写进应用日志，不弹错误，也不显示「缓冲中」，2 秒后还在缓冲就照常显示）；下一个条目照常先试头显的解码器（起不来常常是上一个播放器还占着解码器），另一个条目也同样失败，本次运行里才不再交给它；FFmpeg 也解不了才报错。默认音轨按本应用自己的规则选（`LocalTrackSelector`），头显和 FFmpeg 能解的格式一视同仁：偏好语言 → 文件里的默认标记 → 正片音轨先于评论、解说音轨 → 系统语言 → 在播放参数的声道数、码率上限以内的（App 目前不设上限；都超了才选超的）→ 声道多的（5.1 / 7.1 先于 2.0，超过 7.1 的按 7.1 算）→ 编码（TrueHD、DTS-HD、FLAC、ALAC、PCM、E-AC-3 Atmos、E-AC-3、AC-4、DTS、AC-3、DTS Express、AAC、Opus、Vorbis、MP3、MP2）→ 码率。解码器是不是硬件、Media3 认为哪些格式在声道能力内，都不参与：Media3 自己的排序把这两项放在声道数前面，5.1 的 DTS / TrueHD 会输给 2.0 的 AAC，AAC 解码器自称硬件的头显上连 5.1 的 AC-3 也输。在面板里选过的音轨（按视频保存）仍然优先；规则只选出音轨组，HLS / DASH 一组里有几种码率时仍由 Media3 在组内自适应；默认音轨在拿到音轨列表时就定下，出声之前，不会中途换轨。多声道音频统一混成立体声：前左右各进一侧，中置 −3 dB 进两侧，环绕 −3 dB 进各自一侧（7.1 两对环绕各 −6 dB，6.1 后中 −6 dB 进两侧），LFE 不混入（同 ATSC A/52 Lo/Ro），整体再降 3 dB 后过一个不加延迟的峰值限幅器（上限满幅的 98%，150 ms 恢复），不会削波。FFmpeg 解出的声道先按 Android 的声道顺序原样放进对应位置（6.1 的后中、6.0 / 7.0 的环绕都各归其位，增益 1，不经过 swresample 的归一化），所以不管哪个解码器、哪种布局，每个声道进立体声的电平都和 5.1 一样；Android 没有位置的声道（宽声道、顶部声道等）并进最近的位置，超过 8 声道的流折成 8 声道，不会把没混过的多声道交给 AudioTrack；超过 8 声道又都没有声道名的流只保留前 8 个声道。有的布局在某个位置上要叠加到超过满幅（6.0 / 7.0 front、7.1 wide、octagonal、带顶部声道的布局、cube 和更大的布局），整体降 4.6 到 6 dB（22.2 最多 11 dB），叠加的声道不会在限幅器之前削波；常见布局（立体声到 7.1、6.1）不叠加，增益仍是 1。矩阵只要不只是搬动声道，就用浮点混音，16 位输入三个以上声道叠进一个位置时是削波而不是绕回成反相的爆音；纯搬动的仍是逐位相同的 16 位拷贝。

| 类别 | 能放 | 不能放 |
|---|---|---|
| 封装 | MP4 / M4V / MOV / 3GP / 3G2 / F4V、MKV / WebM、TS / TP / TRP（188 字节包）、M2TS / MTS（蓝光和 AVCHD 的 192 字节包）、AVI / DivX、FLV、MPG / MPEG / VOB | RMVB / RM、WMV / ASF、ISO、OGV / OGM：媒体库里照样列出，标「暂不支持」（只看扩展名，列表不读文件）；打开时先读文件开头 4 KB（本机、WebDAV、SMB 都一样），其实是能放的封装（例如改了扩展名的 MP4 或 TS）就照常播放，否则说明原因，不会进播放器；开头读不到时报播放源自己的错误（连不上可重试、需要登录或检查设置、文件不存在），不当作不支持；多版本电影不会默认选它，也不会被当作备选版本。TS / TP / TRP 和 TypeScript 源码同名：浏览和媒体库（本机、WebDAV、SMB）只列 512 KB 以上的，更小的只在大小正好是 188 或 192 字节整数倍时列出（几秒的 TS 也超过 512 KB，剪出来的短片按整包存；大小取自目录列表本身，不多读文件；空文件和 `.d.ts` 一律不列，目录列表不给大小的照常列出），打开时也读开头 4 KB，不是 TS 就直接说「这不是视频文件」 |
| 视频 | 头显 MediaCodec 有解码器的：H.264（PICO 4 实测）；HEVC、VP9、AV1、MPEG-2、MPEG-4 等取决于头显的硬件和系统解码器（尚未在头显上逐一验证） | 头显没有解码器的（例如 VC-1）：打开时报「这台头显无法解码 VC-1 视频」，不会只放声音不出画面；分辨率或帧率超出解码能力时也会说明 |
| 音频 | AAC、MP3、Opus、Vorbis、FLAC、ALAC、PCM、G.711、AMR；AC-3、E-AC-3（含 Atmos 的基础声道）、DTS（核心、DTS-HD MA 无损、DTS Express）、TrueHD（含 Atmos 的基础声道）、MP1 / MP2 | DTS UHD / DTS:X P2、AC-4、MPEG-H、IAMF、DSD，MKV 里的 MLP、RealAudio、WavPack 等 Media3 读不了的音轨，以及 M2TS 里的蓝光 LPCM：音轨列表里标「不支持」，不会被默认选中；画板切音轨时跳过它们并提示，没有别的能放就停在原来的音轨；文件只有这类音轨时提示「× 音频无法解码，将静音播放」。解码中途出错（4003）单独提示「× 音频解码出错，请重试」，可以重试 |
| 字幕 | 内嵌 SRT、ASS / SSA、WebVTT、PGS、VobSub、DVB；外挂 `.srt`、`.ass`、`.ssa`、`.vtt` | 外挂 `.sup`（PGS）和 `.idx` + `.sub`（VobSub） |

M2TS / MTS 由 `M2tsExtractor` 读：每个包去掉前 4 字节的时间戳再交给 TS 解析，跳转位置和时长按 192 ↔ 188 字节换算；它只经过数据源（DataSource），不看文件路径，所以本机、WebDAV、SMB 和 DLNA 都一样，以后接入的播放源也一样。TS 和 M2TS 里按蓝光方式放的流都能读到：DTS（0x82）和 DTS-HD（0x85 / 0x86 / 0xA2，经 Media3 的 DTS 读取器）、TrueHD（0x83，带 AC-3 核心的只取 TrueHD）、E-AC-3（0x84 / 0xA1）和 PGS 字幕（0x90）；Media3 自己只认 0x82（打开了 `FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS`），其余由 `HdmvPayloadReaderFactory` 补上。0x80 和 0x86 在普通 TS 里另有含义（DigiCipher II 视频、SCTE-35），只在 M2TS 或带 HDMV 注册描述符的 TS 里按蓝光解释：节目级的（`HdmvTsExtractor` 在 TS 开头约 110 KB 里找节目表）和流级的都算，所以存成 .ts 的蓝光流也保留 DTS-HD MA 和 LPCM。开头被截掉半个包的 M2TS 从第一个完整的包读起，判断规则和格式检查（`ContainerSniffer`）共用。蓝光 LPCM（0x80）和 VC-1（0xEA）没有能用的解码器，照样列出并写明格式：VC-1 画面打开时报无法解码，LPCM 音轨标「不支持」。`.strm` 链接文件不列出。在头显上检查这些格式用的样片（每个声道依次响一声、全声道满幅一段、中置对白压在响亮环绕上一段）可以用 `sh scripts/make-format-samples.sh 输出目录` 生成。

### 搜索

顶栏右上角的放大镜。进去先看到「最近搜过」和「最近看过」，点搜索框才弹键盘。提交后每个播放源各占一行，谁先返回谁先出现；一个源出错或要登录只影响它自己那一行。点视频直接播放，点单集会进到所属剧集并定位到那一集。规格见 `docs/specs/08-search.md`。尚未在头显上验证。

### 播放时的手柄调色板和调屏手势

- **调色板（手持画板）**：播放时面板一直在左手柄上方，躺在虎口那个面上，像拿着一块小画板；右手柄用射线直接在上面点和拖（没有吸附）。左手菜单键短按 = 把面板钉在当前位置 / 飘回手上，长按 0.8 秒 = 隐藏 / 显示面板。四个页签：3D（开关、强度、片源格式：自动 / 左右 / 上下）、屏幕（大小、距离、透视调暗）、弹幕、字幕音轨。手势追踪下面板固定钉在面前，由控制条上的「调整」打开（拿手柄时没有这个按钮）。
- **弹幕**：默认在屏幕上方的一条带里（以靠屏幕一边为铰链向观众眼睛微倾，影院房间里同样朝向座位，跟随屏幕的朝向与倾斜），不挡画面；上方放不下时自动换到下方。弹幕页可选位置（上方 / 下方 / 环绕 / 跨屏 / 屏内）：「环绕」默认在观众身前偏下围成一条以观众为球心的大圆弧带，中线所在平面始终穿过球心、任意仰角下平直无弯曲，每条弹幕都正对观众；用射线指向环绕弹幕带并按住扳机（手势追踪为捏合）可在以观众为球心的球面上自由拖动方位与仰角（-70° 到 +70°），按住时上下推摇杆调球面半径（0.8–6 米，字号视角不变、只变立体景深），位置自动保存；弹幕带在观众看的方向始终水平；字幕不随转头移动，弹幕经过正在显示的字幕时淡到 15%，离开后恢复（类似 B 站的防挡字幕），控制条自动避让，重置弹幕位置或屏幕归中后恢复自动布局；「跨屏」和「屏内」与屏幕共面，保留原有远中近三层立体效果。
- **字幕**：默认在屏幕正下方（紧贴底边，跟随屏幕的倾斜和距离），不压画面；下方放不下时改到上方。字幕页的「字幕位置」可切回「画面内」。从画面往下依次是字幕、下方弹幕带、进度条。
- **调整屏幕**：在画面上按住扳机推摇杆，前推远、后拉近（屏幕物理大小不变，0.5–12 米，在 1.2 / 2 / 3 / 5 米处有档位），左缩小、右放大（距离不变）；手柄前方会出现摇杆提示圆盘，推的时候显示地面网格作远近参照。屏幕拖到高处或低处会自动朝向观众（设置「屏幕朝向我」，可关）；拖动时屏幕始终正对观众、不侧倾，拖过头顶也不跳变，松手时没转完的朝向会补完再保存。屏幕近于 1.1 米时，自动放置的环绕弹幕带改成屏幕上方的弹幕条，回到 1.2 米以外再恢复（按面板上显示的距离判断，随位置保存）。以上尚未全部在头显上验证。
- **深度**：送进模型前先裁掉片源自带的黑边；深度图的平滑、归一化、模糊都在 GPU 上做。归一化后施加压缩曲线（`n^0.6`）并默认关闭局部层次增强，同时用非对称范围平滑（扩张 800 ms / 收缩 1500 ms）抑制背景呼吸，并对台标等静态叠加层自动保护、贴回局部背景平面防止弯曲（画面整体几乎静止的固定机位镜头下不会介入）。本地播放默认开启以画面主体为锚点的自动会聚（中心高斯加权 85 分位 + 临界阻尼限速平滑，切镜/跳转即时对齐，用户会聚滑块作为偏置叠加；PC 串流默认保持固定会聚滑块语义），让关注主体稳定落在屏幕平面；2D→3D 扭曲采样采用带抗振铃钳位的水平 4 点 Catmull-Rom 三次插值，在非整数位移下保留更多画面细节；联合双边上采样以 4×4 像素盒式均值作为颜色参考，扭曲牛顿迭代同步启用三次 B 样条深度读取（≤1080p 全步、>1080p 末步），消除深度边缘轮廓的锯齿阶梯。PICO 4（XR2 Gen 1）本地播放默认用 CPU 半精度（XNNPACK FP16，4 线程）跑 ZipDepth，失败时自动回退 GPU，避免和合成器争抢 GPU；设置里的「深度计算」（自动 / 处理器 / 图形处理器，默认自动）可手动切换。设置里的「深度逐帧对齐」（默认开，下次播放生效）让本地播放的每一帧用自己的深度图，画面整体延后几帧显示，已在头显上验证口型同步正常、无掉帧。
- **调屏手势**：指着画面（不是控制条）按住扳机，再推右摇杆：前后调距离，左右调大小，松开保存。影院房间里不可用。
- 调色板只在本地和插件播放里出现，PC 串流不受影响。手感数值尚未在头显上调过。

### Google Drive（经 Mac）

Mac 上用 rclone 把 Drive 开成局域网 WebDAV，并通过 Bonjour（`_webdav._tcp`）广播，头显会自己找到：

```bash
scripts/serve-gdrive.sh            # 默认 gdrive:，端口 8890，只读
```

登录名 `depth3d`，密码在 `~/.config/depth3d/webdav-pass`（第一次运行时生成），头显里填一次即可。也可以用 adb 直接写进去：

```bash
adb shell am start -n dev.dreama.player.debug/com.limelight.local.wall.WallActivity \
  --es base http://<Mac IP>:8890 --es user depth3d --es pass <密码>
```

Moonlight 原来的串流入口在「投屏」页的「电脑串流」里。

### SMB 共享

Windows 共享文件夹、Samba、群晖 / 威联通 / OpenMediaVault 这类 NAS 都能直接当播放源，和 WebDAV 地位相同：浏览、媒体库扫描和 TMDB 刮削、文件夹里的海报和 NFO、同名外挂字幕（srt / ass / ssa / vtt，带语言后缀也认）、同名弹幕 XML、续播、出错提示、格式检查和 M2TS 都一样。只用 SMB2 / SMB3（2.0.2 到 3.1.1），不支持 SMB1。

- **添加**：设置里的「播放源与插件」或媒体库左栏的「添加播放源」。局域网里广播了 `_smb._tcp`（mDNS）的服务器会自动列出来，点一下即可；也可以点「SMB 共享」手动填服务器，`192.168.1.10`、`nas.local:4455`、`\\nas\电影\华语` 和 `smb://nas/电影` 几种写法都行。共享名可以留空，连上后列出服务器上能浏览的共享让你选；子文件夹选填；用户名、密码、域选填，不填就以访客连接。地址和账号密码可以用手机扫码填，和 Jellyfin 一样。
- **保存前先连一次**，失败时分别告诉你是哪一种：连不上主机、用户名或密码不对、服务器不允许访客、没有这个共享、账号没有读取权限、服务器只支持 SMB1。
- **多个共享**：可以加多个，媒体库的「管理播放源」里每个一行，点进去改或删除。
- **扫描**：每个文件夹只列一次目录，大小和修改时间都从目录列表里取，不逐个查询文件；只读取 `.nfo`。播放时扫描暂停。服务器关机或断网时扫描直接停下，不会把已有的片子标成丢失。
- **播放**：Media3 直接读共享（`local/smb/SmbDataSource.kt`），流水线读取（最多 4 个 512 KiB 的读请求同时在路上，刚打开或跳转后从 128 KiB 起步），长度已知、可以随意跳转；断网或空闲断线后自动重连，从断开的那个字节接着读。网线连千兆的 Mac 对 OpenMediaVault 实测：顺序读 29–43 MB/s，20 次随机跳转（每次重新打开并读 2 MB）共 2.4–3.6 秒，单次中位 120–170 ms；80 Mbps 的 4K remux 只需 10 MB/s。头显 Wi-Fi 上尚未实测。播放中卡住时和 WebDAV 一样提示「缓冲中…」；头显的音频解码器出错、改用 FFmpeg 从原位置重新放时，用的还是已登录的会话，不重新登录，重新准备超过 2 秒还在缓冲就照常提示「缓冲中…」。Media3 取消读取（跳转、退出播放）时打断读线程，文件句柄照样在服务器上关掉（smbj 在被打断的线程上发不出请求，关闭时暂时清掉打断标记再发）；打开文件的请求已经发出、回复还没到时被打断，调用方立刻返回，迟到的回复由后台线程接住并关掉那个句柄，不会每跳转一次就在服务器上留一个。主机名解析成功后记 60 秒（每次跳转都重新打开文件，不必每次都等 mDNS）；记住的地址连不上时先重新解析一次，换了地址（DHCP 重新分配、换了网络）就直接连新的。解析成功过的名字之后解析不出来（Wi-Fi 断了、头显刚唤醒、mDNS 还没应答）时用上次的地址，按连不上处理、让 Media3 重试，网络回来就从原位置接着放；只有本次运行里从没解析成功过的名字才算找不到主机。mDNS 同时问 IPv4 和 IPv6 地址，有 IPv4 用 IPv4。
- **格式**：RMVB / RM、WMV / ASF、ISO、OGV / OGM 在浏览和媒体库里标「暂不支持」（只看文件名）；打开时在已登录的会话上读一次文件开头 4 KB（`SmbFs.readHead`，一次打开、一个读请求，不预读），改了扩展名的 MP4 或 TS 照常播放；读不到时是共享本身的错误：连不上或超时提示重试，登录被拒提示检查设置，不显示「暂不支持」。封装按文件内容判断，所以 M2TS / MTS 和存成 .ts 的蓝光流从共享上读和本机一样：192 字节包、跳转换算、在开头约 110 KB 里找 HDMV 节目表都在第一次打开里完成，不多开一次文件。
- **出错**：登录被拒后 30 秒内的重试、探测、格式检查都直接用上次的结果，不再登录（免得把账号锁住）；但每次从媒体库、浏览、首页或搜索点播放，都会重新登录一次，在服务器上改好密码后直接再点播放就行。从文件夹浏览里点播放失败时和媒体库一样说明原因（连不上可重试，登录被拒、没有权限可检查设置），不再只说「无法播放」。从没解析成功过的主机名（多半是写错了）、账号或共享的问题、文件不存在，第一次就报错，不让 Media3 反复重试；别的程序正占用着文件（比如还在下载）属于暂时的，提示稍后重试。
- **凭据**：和 WebDAV 一样，明文存在应用私有的 SharedPreferences（`depth3d_smb`）里。播放地址是 `smb://<播放源 id>@主机/共享/路径`，地址里只有播放源 id，不带账号密码。
- 已知缺口：首页空状态里没有 SMB 的入口卡片（从「添加播放源」进）；不跟随 DFS 引用；弹幕只认和视频同名的 `.xml`。尚未在头显上验证。

实现在 `player/app/src/main/java/com/limelight/local/smb/`，用的是 [smbj](https://github.com/hierynomus/smbj)（Apache-2.0）：只支持 SMB2/3，服务器要求加密时走 SMB3 加密，体积小，签名和加密直接用 App 已有的 Bouncy Castle。列共享用的 SRVSVC `NetrShareEnum` 是自己写的，没有引入依赖 Guava 的 smbj-rpc。没有选 jcifs-ng：它是 LGPL，默认还开着 SMB1，不支持 SMB3 加密，也要把 Bouncy Castle 注册成全局 JCE 提供者。单测全部跑在内存里的假共享上；连真服务器的集成测试只在设置了环境变量时运行，只列目录和读文件：

```bash
cd player
DREAMA_SMB_HOST=<主机> DREAMA_SMB_SHARE=<共享> DREAMA_SMB_USER=<用户> DREAMA_SMB_PASS=<密码> \
  ./gradlew :app:testNonRootDebugUnitTest --rerun --tests 'com.limelight.local.smb.SmbIntegrationTest'
```

### 手机投屏（DLNA）

头显是一个标准的 DLNA 接收端（UPnP MediaRenderer），名字默认叫 **Dreama**。

1. 头显打开 Dreama，进「投屏」页，看到「正在等待投屏」。
2. 手机和头显连同一个 Wi-Fi，在 B 站、爱奇艺、优酷、腾讯视频等 App 里播放视频，点「投屏」（电视图标），选「Dreama」。
3. 头显直接进入 3D 播放。手机上的暂停、继续、拖进度、调音量、退出投屏都对头显生效，手机上的进度条跟着头显走。

接收端只在 App 打开时运行（播放墙在前台，或正在播放），是一个带常驻通知的前台服务，持有 Wi-Fi 组播锁；关掉 App 几秒后就停，手机列表里随之消失。正在播放时又投来新视频，会直接切过去。

实现在 `player/app/src/main/java/com/limelight/local/dlna/`：自己写的精简 DMR（SSDP 发现和通告、设备描述、AVTransport / RenderingControl / ConnectionManager、GENA LastChange 事件），没有引入 UPnP 库：jUPnP 是 CDDL 许可，和 GPLv3 不兼容；Cling 已停止维护且依赖 Jetty。协议层是纯 Kotlin，有 JVM 单测：

```bash
./gradlew :app:testNonRootDebugUnitTest --tests 'com.limelight.local.dlna.*'
```

播放器换成了 Media3 ExoPlayer（Apache 2.0），能放手机常投的 MP4、FLV、HLS（m3u8）、DASH；本机文件、WebDAV（带认证头）、续播位置和进度写回照旧。调试日志：`adb logcat -s depth3d-dlna`。

已知限制：

- 只是「推地址」，不是屏幕镜像：头显按手机给的地址自己去拉流。DRM 保护的片子放不了。
- 有的 App 投屏优先走自家私有协议（比如 B 站对自家电视端），或者只把高画质、部分片子开放给自家电视 App 和会员；能不能在列表里看到 depth3d、能投到什么清晰度，由 App 决定。
- 发现靠局域网组播：访客网络、开了 AP 隔离、或路由器拦组播（IGMP snooping 配置不当）时手机找不到头显。手机刚打开投屏列表时可能要等几秒。
- 新投来的视频画面比例和当前不同（比如横屏换竖屏）时，VR 会话要重开一次，会黑一下。
- 设计里「正在播放时来了新投屏」的确认卡片、陌生设备首次确认都还没做，现在是直接切换、直接允许。
- 名字暂时固定为 depth3d（存在 `dlna` 偏好的 `name` 里，设置页以后再做）。不支持投图片；只有声音的投屏能放，但画面是黑的。

### AirPlay 屏幕镜像（iPad / iPhone）

App 打开期间，头显在 Wi-Fi 里是一台叫 **depth3d** 的 AirPlay 接收端（前台服务 `local/airplay/AirPlayService`，通知栏里能看到）。用法：

1. 头显和 iPad / iPhone 连同一个 Wi-Fi，打开 depth3d，停在任意页面都行。
2. iPad 上从右上角下拉出控制中心 → 「屏幕镜像」→ 选「Dreama」。
3. 头显自动进入 VR，iPad 的画面出现在屏幕上并实时转成 3D；声音从头显出。
4. 在 iPad 上点「停止镜像」，或在头显里退出播放，都会断开并回到首页。

「投屏」页会跟着状态变：等待投屏 → 正在连接 → 正在显示（进入 VR 后）；没连 Wi-Fi 时整页提示去打开 Wi-Fi 设置。

实现：UxPlay 的 `lib/`（协议、配对、FairPlay 解密）用 NDK 编进 `libairplay.so`（`jni/airplay/`），不用 GStreamer：H.264 → MediaCodec → 一个 GL 合成器（按比例放进固定的画布）→ 渲染器的输入 Surface；AAC-ELD → MediaCodec → AudioTrack。mDNS 用系统的 NsdManager 注册 `_airplay._tcp` 和 `_raop._tcp`（TXT 和 UxPlay 一致）：系统的 mDNS 守护进程负责所有网卡、重名探测和后台应答，也不会和 App 里已有的 jmDNS（找电脑、找 WebDAV）抢 5353 端口。

已知限制：

- **没有 PIN，也没有首次确认**：ux-spec 3.6 要的「小林的 iPhone 想投屏到这里」确认卡片在 VR 里还没有，所以同一个 Wi-Fi 里谁选了 depth3d 都能直接投上来。
- 只做屏幕镜像。在视频 App 里点 AirPlay 投「视频」（HLS）不支持；只投音乐（ALAC）没有声音。
- 只报 H.264；H.265 的代码在，但默认不向 iPad 提供。
- 画布按第一帧定成横屏（最大 1920×1080）。iPad 竖着拿或中途旋转，画面按比例缩放、两侧黑边，不重开 VR。
- 音画同步只是「解码完立刻播」，音频缓冲约 120 ms，不按时间戳对齐；画面经过深度模型，可能比声音慢一点。
- 从别的 App 里（不是 depth3d 在前台时）开始镜像，系统可能不让后台拉起 VR 页面，这时点通知栏的「正在显示……的屏幕」进入。
- 接收端只编 arm64-v8a（APK 里的 .so 不压缩，`libairplay.so` 约 5 MB，大头是又静态链接了一份 OpenSSL）；其他 ABI 放的是一个拒绝加载的空壳，投屏页会显示「投屏没有启动」。四个 ABI 都能编，去掉 `jni/airplay/Android.mk` 里的 ABI 判断和空壳即可。

Mac 上可以不连头显先测协议这一层（记录、/info、配对、FairPlay 握手、断开重连）：

```bash
sh player/app/src/main/jni/airplay/mac/build.sh     # 需要 Xcode 命令行工具和 brew 的 openssl@3，带 ASan/UBSan
```

#### 引入的第三方代码

| 代码 | 版本 / 来源 | 许可 | 位置 |
|---|---|---|---|
| UxPlay `lib/`（不含 dnssd.c 和 CMake 文件） | v1.73.7，[FDH2/UxPlay](https://github.com/FDH2/UxPlay) df67c212 | GPLv3；其中原 RPiPlay 部分为 LGPL-2.1+ | `jni/airplay/uxplay/` |
| playfair（FairPlay 解密，随 UxPlay） | 同上 | GPLv3 | `jni/airplay/uxplay/lib/playfair/` |
| llhttp（随 UxPlay） | 9.3.0 | MIT | `jni/airplay/uxplay/lib/llhttp/` |
| libplist（只取库本身） | 2.6.0，[libimobiledevice/libplist](https://github.com/libimobiledevice/libplist) 2117b8fd | LGPL-2.1+ | `jni/airplay/libplist/` |
| OpenSSL libcrypto | 4.0.2，仓库里 moonlight-core 已有的预编译库 | Apache-2.0 | `jni/moonlight-core/openssl/` |
| quickjs-kt（插件运行时 QuickJS 绑定） | 1.0.18，[dokar3/quickjs-kt](https://github.com/dokar3/quickjs-kt)（内嵌 QuickJS / c-vector） | Apache-2.0（QuickJS 与 c-vector 为 MIT） | `player/app/build.gradle` |
| jsoup（`ctx.parse.html` / `xml`） | 1.24.1，[jhy/jsoup](https://github.com/jhy/jsoup) | MIT | `player/app/build.gradle` |
| kotlinx-serialization-json（JSON AST / Schema 校验） | 1.13.0，[Kotlin/kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) | Apache-2.0 | `player/app/build.gradle` |
| smbj（SMB2/3 客户端） | 0.15.0，[hierynomus/smbj](https://github.com/hierynomus/smbj)（另用到 App 已有的 bcprov-jdk18on 1.85.2） | Apache-2.0 | `player/app/build.gradle` |
| asn-one（随 smbj，SPNEGO 的 ASN.1 编解码） | 0.6.0，[hierynomus/asn-one](https://github.com/hierynomus/asn-one) | Apache-2.0 | `player/app/build.gradle`（传递依赖） |
| mbassador（随 smbj，连接和会话事件） | 1.3.2，[bennidi/mbassador](https://github.com/bennidi/mbassador) | MIT | `player/app/build.gradle`（传递依赖） |
| slf4j-api（jmDNS 已在用，smbj 把它从 2.0.7 升到 2.0.18） | 2.0.18，[qos-ch/slf4j](https://github.com/qos-ch/slf4j) | MIT | `player/app/build.gradle`（传递依赖） |
| quickjs-emscripten（开发工具 QuickJS WASM） | 0.32.0，[justjake/quickjs-emscripten](https://github.com/justjake/quickjs-emscripten) | MIT | `tools/plugin-kit/package.json` |
| ajv（共用 JSON Schema 校验） | 8.20.0，[ajv-validator/ajv](https://github.com/ajv-validator/ajv) | MIT | `tools/plugin-kit/package.json` |
| linkedom（开发工具 `ctx.parse.xml`） | 0.18.15，[WebReflection/linkedom](https://github.com/WebReflection/linkedom) | ISC | `tools/plugin-kit/package.json` |
| parse5（开发工具 `ctx.parse.html` HTML5 树构建） | 8.1.1，[inikulin/parse5](https://github.com/inikulin/parse5) | MIT | `tools/plugin-kit/package.json` |
| jszip（`.d3plugin` 打包解包） | 3.10.2，[Stuk/jszip](https://github.com/Stuk/jszip) | MIT / GPL-3.0-or-later | `tools/plugin-kit/package.json` |
| FFmpeg（libavcodec / libswresample / libavutil，只编音频解码器） | 7.1.5，[ffmpeg.org](https://ffmpeg.org/releases/ffmpeg-7.1.5.tar.xz)，由 `build-ffmpeg.sh` 按 SHA-256 校验后编译 | LGPL-2.1+ | `jni/ffmpeg-audio/arm64-v8a/`、`include/` |
| Media3 FFmpeg 扩展（JNI 和音频解码器 Java 类） | 1.11.1，[androidx/media](https://github.com/androidx/media) 8c6678b6 | Apache-2.0 | `jni/ffmpeg-audio/ffmpeg_jni.cc`、`src/main/java/androidx/media3/decoder/ffmpeg/` |
| 测试依赖：`mockwebserver` 5.5.0、`kotlinx-coroutines-test` 1.11.0、`sqlite-jdbc` 3.54.1.0、`room-testing` 2.8.5、`robolectric` 4.18.1 | Maven Central | Apache-2.0 / MIT（Robolectric） | `player/app/build.gradle`（`testImplementation`） |
| Sunshine（Mac Host 内置串流引擎及随附 OpenSSL 3 / miniupnpc / ICU4C / Qt 6 动态库） | v2026.914.233613（`63d35f70`），[SunshineStream/Sunshine](https://github.com/SunshineStream/Sunshine)（原 `LizardByte/Sunshine` 改名后的官方组织，旧地址 301 跳转至此）官方 macOS DMG | GPL-3.0-only（随附库为 Apache-2.0 / BSD-3-Clause / Unicode-3.0 / LGPL-3.0-only） | 构建时由 `host/scripts/fetch-engine.sh` 按固定 SHA-256 校验后打包进 `depth3d Host.app/Contents/` |
| Depth Anything V2 **Small** 权重（Dreama Host 的深度模型；Base / Large 为 CC-BY-NC，不使用） | Hugging Face `depth-anything/Depth-Anything-V2-Small-hf`（固定版本与 SHA-256 见脚本），[DepthAnything/Depth-Anything-V2](https://github.com/DepthAnything/Depth-Anything-V2) | Apache-2.0 | 不进版本库；用户运行 `host/mac/scripts/fetch-model.sh` 下载并转换成 Core ML，许可原文写在模型旁边 |
| 模型转换工具：PyTorch、coremltools、Transformers、NumPy | 版本固定在 `host/mac/scripts/` 里，只在转换时装进独立的 venv | BSD-3-Clause / BSD-3-Clause / Apache-2.0 / BSD-3-Clause | 不随应用分发 |

都和本项目的 GPLv3 兼容，许可原文在各自目录里（Maven 依赖的随各自的 jar 和 POM 发布）。接入方式参考了 [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server)；`jni/airplay/android/`、`local/airplay/` 和 `host/` 是本项目自己写的。

## 原型用法

```bash
cd proto
uv sync
curl -L -o checkpoints/zipdepth_base_npu.pth \
  https://github.com/fabiotosi92/ZipDepth/raw/main/checkpoints/zipdepth_base_npu.pth
uv run python -m depth3d_proto.convert 输入.mp4 -o 输出_3D_LR.mp4 [--seconds 30] [--separation 0.6] [--convergence 0.35]
uv run python -m depth3d_proto.convert 输入.mp4 --debug   # 右半边换成深度图
```

参数：
- `--input-size`：模型输入的短边，默认 256，对应 PICO 4 走 CPU 的那条路
- `--depth-rate`：每秒深度图张数，默认 12，模拟头显的算力预算

M 系列 Mac 上用 MPS，256 输入大约 32–38 ms 一张。warp 目前是 numpy 实现，大约 50 ms 一帧，只用于离线出片，到头显上会改成 GPU shader。

### Mac 作为串流主机（depth3d Host）

现在 Mac 端提供独立伴侣应用 **`depth3d Host`**（`host/`，原生 Swift + SwiftUI，macOS 14+，GPLv3），取代手工安装 Sunshine、开网页填 PIN、装 BlackHole 和跑 `scripts/serve-gdrive.sh`：

```bash
host/scripts/build.sh --arch arm64 --config Release
# 产出：host/build/depth3d Host.app
```

打开后按首次引导开启「屏幕录制 / 辅助功能 / 本地网络」三项权限即可：
- 内置串流引擎（VideoToolbox HEVC 优先、H.264 兜底）与 macOS 原生系统音频采集（Core Audio Process Tap，支持「串流时静音本机」）；
- 通过 `_depth3d-host._tcp` 自动发现并弹窗免 PIN 配对（同时保留 4 位数字配对入口）；
- 统一只读 WebDAV 共享本机文件夹与已配置的 rclone 网盘，凭据自动下发给已配对头显。

详细架构、端口冲突处理和后续签名公证步骤见 [`host/README.md`](../host/README.md)；Mac 端 Core ML ZipDepth 深度卸载可行性验证见 [`docs/specs/host-depth-offload.md`](specs/host-depth-offload.md)（已被下面的 Dreama Host 取代）。

### Dreama Host（Mac 串流主机）

**Dreama Host**（`host/mac/`，Swift，macOS 13+，菜单栏程序）是 Dreama 自己的 Mac 串流主机，不依赖任何第三方串流服务。它截取 Mac 的一块屏幕和系统声音，实时编码成 HEVC（不支持时用 H.264）；同一帧画面同时送进 [Depth Anything V2 Small](https://github.com/DepthAnything/Depth-Anything-V2)（只用 Small，Apache-2.0；Base / Large 是 CC-BY-NC，不能用），在 Mac 的神经网络引擎上算深度。视频、深度、声音一起发给头显，头显不再跑本机深度模型；头显的手柄 / 手势射线变成 Mac 上的鼠标和键盘。线上约定见 [`docs/specs/dreama-host-protocol.md`](specs/dreama-host-protocol.md)，安装和运行见 [`host/mac/README.md`](../host/mac/README.md)。

头显原有的电脑串流（给 Windows / Linux 电脑用）和上面的 depth3d Host 都保持不变。

```
Mac：ScreenCaptureKit（屏幕 + 系统声音）
       ├─ 视频帧（frameId）─→ VideoToolbox HEVC / H.264，无 B 帧，低延迟码率控制，只按需出关键帧
       │      └─→ 同一像素缓冲缩到 518×294 ─→ Core ML DA-V2-S（CPU_AND_NE）─→ 8 位量化 ─→ 上方预测 + DEFLATE
       └─ 声音 ─→ Opus（没有时用 AAC）
       ─→ 分包 ─→ AES-256-GCM ─→ 限速发送 ─→ UDP
       TLS 控制通道：配对、开始 / 停止、参数、输入、状态
头显：UDP ─→ 解密 ─→ 组帧 / NACK 重传 ─→ MediaCodec ─→ XR 渲染（2D→3D 形变）
       深度按 frameId 对上它的那一帧 ─→ 原有的深度处理流水线；声音 ─→ AudioTrack
```

**传输**：媒体走 UDP，每个包 AES-256-GCM 加密认证，密钥每路串流随机生成、经 TLS 下发。局域网往返只有几毫秒，丢包用 NACK 重传一次就赶得上这一帧，比前向纠错省带宽；一帧实在收不齐就放弃，画面停在上一帧并请求关键帧。控制、配对和输入量小、要求可靠有序，走 TCP + TLS（双方都出示证书）。

**配对**：Mac 菜单栏显示 6 位 PIN，用户在头显上输入。双方把 PIN 拆成 20 个比特，逐比特交换带随机数的承诺（与蓝牙 Passkey Entry 同一思路），同时把双方证书指纹绑进承诺：中间人每猜错一比特就当场失败，成功概率 2⁻²⁰，也没有离线暴力破解的机会。成功后双方保存对方的证书指纹，以后连接只认这张证书，不再需要 PIN；Mac 菜单里可以移除已配对的头显。

**不排队**：发送端匀速发包；积压超过一帧时，下一帧画面直接不送编码器（编码好的帧不能丢，后面的帧依赖它）。码率按头显每 100 ms 的反馈调整：丢包超过 2% 或排队时延超过 15 ms 降 15%，连续 1 s 正常升 5%。深度只保留最新一帧待算、一帧待发。

**深度对齐**：每张深度图带着它所根据的那一帧视频的 `frameId`。Mac 视频编好就发，深度晚 25–35 ms 到。头显默认**逐帧**对齐：宣布了深度的帧先存进渲染器原有的帧环（本地播放逐帧对齐用的那个，加了一个只给 Dreama Host 用的「按深度放行」模式），等它自己的深度上传好，在同一个渲染步里一起显示；最多等「最近 32 帧深度就绪滞后的中位数 + 1 帧」（不超过 60 ms），过时就配不晚于它的最新深度；声音推迟同样的时长。设置里可以改成**低延迟**：不等，配不晚于画面的最新深度（60 fps 时差 1–2 帧），适合操作电脑。Mac 也有自己的对齐模式（压住视频等深度），但模型空闲才接新帧、深度降到约 22 张/秒，头显不再使用。

**深度压缩**：在 10 帧 DA-V2-S 深度图（512×288，未压缩 144 KB）上比较：

| 方案 | 平均 | 最大 |
|---|---|---|
| 上方预测 + DEFLATE（级别 5–6） | 21–22 KB | 33 KB |
| 上方预测 + zstd 3 | 24 KB | 35 KB |
| 不预测 + DEFLATE | 27 KB | 47 KB |
| 上方预测 + LZ4 | 45 KB | 58 KB |

选「上方预测 + 原始 DEFLATE」：比 zstd 还小，两端都是系统自带（macOS Compression / libz，Android `java.util.zip.Inflater`），解码不到 0.2 ms。Mac 实际用级别 1：压缩 0.9 ms（级别 6 要 8 ms），桌面画面实测每张约 29 KB，38 张/秒约 9 Mbit/s。

**模型**：M1 Max 上 DA-V2-S（fp16，518×294）用 `CPU_AND_NE` 推理中位数 22.5 ms、只占约 1.7 ms CPU；`CPU_AND_GPU` 更快（14.3 ms）但要 7 ms CPU，会和编码、截屏抢资源，所以用神经网络引擎。模型不进版本库，用户运行 `host/mac/scripts/fetch-model.sh` 从 Hugging Face 下载权重并转换。

**实测**（M1 Max，本机回环，Release 构建；真实截取 4K 屏幕，HEVC + Opus，深度 512×288，每组 30 s，由 `dreama-host-bench` 和假客户端 `dreama-fake-client` 测；测试时其他构建同时在跑，负载 20–135，数字偏保守）：

| 配置 | 视频帧率 | 截屏→发出（Mac 内） | 截屏→解码完成 | 深度帧率 | 截屏→深度收齐 | 推理 |
|---|---|---|---|---|---|---|
| 1080p60 默认 | 57 | 9.8 / 13.1 ms | 11.8 / 17.7 ms | 38 | 44.8 / 53.3 ms | 23 ms |
| 1080p60 对齐 | 57 | 24.4 / 44.3 ms | 32.0 / 51.4 ms | 23 | 37.9 / 51.9 ms | 29 ms |
| 1440p60 默认 | 57 | 14.5 / 31.1 ms | 17.9 / 39.4 ms | 33 | 53.9 / 82.6 ms | 25 ms |
| 1440p60 对齐 | 57 | 24.7 / 46.8 ms | 31.2 / 52.8 ms | 22 | 38.3 / 54.8 ms | 29 ms |
| 1080p60，下行丢包 2% | 57 | 10.7 / 18.4 ms | 14.2 / 26.4 ms | 33 | 52.4 / 77.7 ms | 24 ms |

时延是中位数 / p95。桌面基本静止时视频码率 3–5 Mbit/s，深度 7–10 Mbit/s。2% 丢包那组发了 683 个 NACK、重传 218 个分片，没有一帧放弃。头显端的 Kotlin 协议实现也在回环上连过真实的 Mac 主机（合成画面、真实模型）：配对、开流 5 s，视频 59.7 fps、截屏→收齐 9.1 ms，深度 36.8 张/秒、截屏→收齐 46.6 ms。用这次连接的真实到达时间模拟逐帧放行（1080p60，6 s）：带深度的帧 97% 配上了自己的深度（等待中位数 41 ms、p95 55 ms），回退 1.9%，Mac 没算深度的帧占 36%；画面平均多等 45 ms。

**回退**：Mac 深度 500 ms 不来（或 Mac 报告模型不可用）就切到本机模型，本机模型第一次需要时才加载，加载期间保持最后一张 Mac 深度；恢复正常 2 s 后切回。每次切换在归一化空间里交叉淡化 400 ms，量程也随之平滑过渡，后面的时间平滑看不到跳变。

**后续阶段**：协议带版本和能力位。第二阶段把深度后处理（鲁棒归一化、时间平滑、台标保护、自动会聚分析、切镜检测）挪到 Mac，Mac 发「已后处理」的深度（`kind=1`），头显只做每只眼的形变，会聚和强度滑杆经控制通道传给 Mac。第三阶段在 Mac 上插帧，或由 Mac 直接渲染左右并排的画面。Mac 端按「截屏 → 编码 / 模型 → 后处理 → 打包 → 发送」分成独立的阶段，后处理阶段现在只算量化范围。

### 本地播放控制条

指向画面时底部出现控制条（暂停时常驻）：播放/暂停键、已播时间、进度条（悬停显示目标时间，
扳机跳转）、总时长。画面其他位置按扳机为暂停/继续，摇杆每格 ±10 秒。

### 调试日志与帧调度参数（Debug 构建）

- **每阶段耗时日志**：Debug 构建每 5 秒在文件日志（`Download/depth3d/moonlight.log`）和 logcat 输出一行 `xr: frame stages: ...`，可按关键字直接 `grep`，包含每刷新壁钟耗时（`mean/max` ms：`wait`、`w2b`、`latch`、`warp`、`dm`、`rest`、`end`）、渲染上下文各阶段 GPU timer（`gpu(warp/depth/dm/other)` 以 `每刷新均值/每运行均值` ms 列出，`sum` 为每刷新总均值；帧率预算调节器按刷新序列号汇总同刷新全部阶段后取 warp 刷新均值，无 warp 时取有 GPU 阶段的刷新均值）、提交层数与像素面积（MP：`vid`/`dm`/`rest`）、warp 重绘/复用计数、弹幕复用计数及视频帧停留刷新次数直方图（`cadence=1:..,2:..,3:..,4:..,5+:..`，30 fps @ 90 Hz 与 24 fps @ 72 Hz 理想值全落在 `3`）。
- **刷新率整数倍策略**：3D 开启时若头显提供片源帧率的整数倍刷新率（如 30 fps → 90 Hz、24 fps → 72 Hz），超预算时只降深度图频率并保持在整数倍刷新率，不退化到 2/3 不均匀节拍；25/50/60 fps 在 `{72, 90}` Hz 下按既有 `rateForStream` 选最接近的更高刷新率。
- `debug.dreama.dm.proj`（默认 `1`）：设 `0` 强制弹幕走柱面/平面回退路径以便 A/B 对比。
- `debug.dreama.dm.projmip`（默认 `1`）：设 `0` 跳过弹幕 `projSrcTex` 的 `glGenerateMipmap` 并改用 `GL_LINEAR`。
- `debug.dreama.warp.sepclamp`（默认 `1`）：设 `1` 仅对深度扭曲 3D（不含原生左右/上下立体片源）按实际屏幕宽与观影距离钳制有效分离度（远景视差 ≤ 0.85×瞳距、总角视差 ≤ 1.0°，约 300 ms 平滑仅作用于钳制上限变化，未钳制时拖动滑块即时响应，调色板显示值不变）；设 `0` 关闭。
- `debug.dreama.layer.sampling`（默认 `auto`）：`auto | super | sharp | none`，仅作用于视频合成层，会话启动时记录日志。
