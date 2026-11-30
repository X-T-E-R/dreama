# Dreama 技术说明

> 这是项目的详细技术笔记：算法来源、实测数据、各播放源和格式的实现细节、第三方代码清单。项目介绍和快速上手见根目录的 [README](../README.md)。文中的相对路径都相对仓库根目录。

在 PICO 4（骁龙 XR2 Gen 1）上把普通 2D 视频实时转成立体 3D。

> 2026-11-25 起 App 对外名称改为 **Dreama**，Android applicationId 由 `dev.depth3d.player` 改为 `dev.dreama.player`。协议级标识保持不变：mDNS 服务类型 `_depth3d-host._tcp`。内置插件 id 为 `dev.dreama.*`，B 站插件 id 仍为 `dev.depth3d.bilibili`。2026-11-30 起调试日志目录改为 `Download/Dreama`（文件 `dreama.log` / `dreama.previous.log`，旧目录 `Download/depth3d` 不再写入），Mac 伴侣应用对外改名 **Dreama Host**（产出 `Dreama Host.app`）；bundle id `dev.depth3d.host`、数据目录 `~/Library/Application Support/depth3d Host/`、控制接口 `/depth3d/v1/*` 和 WebDAV 默认用户名 `depth3d` 保持不变。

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

### 播放源的隐藏和密码

每个播放源（本机、WebDAV / Mac、每个 SMB 共享、每个插件实例）的管理页上有「隐私」一组开关：本机和 WebDAV 在「设置 › 播放源与插件」里点进去，SMB 在共享的编辑页，插件在实例页。

- **隐藏**：这个源和里面的内容从首页、媒体库、搜索、继续观看、推荐和各处的选择列表里消失，和停用插件一样（插件实例根本不打开）。只在「设置 › 播放源与插件」里还列着，标「已隐藏」。不删除任何东西，关掉开关就回来。
- **需要密码**：源仍然列着，带锁的标记。首页多一行「已锁定的播放源」，媒体库左栏点锁定的源会看到解锁提示。锁定时它的内容不进首页、媒体库、搜索和继续观看，浏览、播放、改设置都要先解锁。输对一次隐私密码，所有需要密码的源一起打开。离开应用（最后一个界面停止）、熄屏（摘下头显）、10 分钟没有操作、点「设置 › 隐私 › 立即锁定」都会重新锁定，已经在放的不打断。重新锁定时（只要有需要密码的源，隐藏的也算），播放墙关掉所有弹层（插件日志、WebDAV 设置等）和页面（合并的影片详情页、搜索、设置里的列表，包括隐藏源的设置页），回到首页。
- **搜索记录**：只要有一个需要密码的源处于锁定，搜索页就不显示「最近搜过」，打字时也不给基于搜索记录的建议（以前搜过的词可能说出锁定源里有什么）；解锁后恢复。来自其他（显示中的）源的建议照常。
- 两个都开时以隐藏为准。

**隐私密码**全应用只有一个，4–6 位数字，第一次打开「需要密码」时设置（输两遍），用头显里的数字键盘输入。它只防身边的人（家里人、借头显的人）在界面里看到、打开这些源；不防拿到设备数据的人：4–6 位数字最多一百万种，拿到 `wall.db`（root、调试备份、拆机）的人可以离线把 PBKDF2 结果全部试一遍，冷却次数也拦不住离线尝试。被保护的源的连接设置和账号密码本身也不是用这个密码加密的。「设置 › 隐私」里有修改密码、播放源隐私（计数和入口）、立即锁定、忘记密码。下面这些操作都要先输密码：关闭「需要密码」、取消隐藏一个需要密码的源、删除需要密码的源、卸载带这种源的插件、修改密码。锁定时打开「需要密码」也要输。

**验证期间锁定**：哈希一次要几百毫秒。会话有一个「上锁计数」，每次请求上锁（离开应用、熄屏、空闲、立即锁定、忘记密码）都加一，不管当时是否已锁；验证开始前记下它，验证完如果变了，密码对也不解锁，提示「验证期间已自动锁定，请再输入一次」，不算输错。另外，应用不在前台或屏幕已熄时任何解锁都不生效。新建和修改密码时同理：新密码照样保存，只是会话保持锁定。

**输错**：前 5 次随便输。之后每输错一次，就要等 30 秒、1 分钟、5 分钟、15 分钟、30 分钟，再往后每次 1 小时；输对后清零。冷却截止时间存在数据库里，重启应用也不会重置。把系统时间往回调，最多也只等一个完整的冷却时长。

**忘记密码**：确认后清空全部搜索记录（搜索页上一次「清空」的「撤销」也随之失效），删除隐私密码和所有需要密码的源，包括连接设置、账号密码、观看进度、媒体库条目和搜索缓存。本机的视频文件不能删，「本机」改为隐藏：只是隐藏，在「设置 › 播放源与插件」里关掉「隐藏」就能看到本机的全部视频，不需要任何密码。删掉 Mac 配对出的 WebDAV 后，Mac 不会自动再加回来，重新配对或手动保存才会恢复。只隐藏、没要密码的源不受影响。

忘记密码中途被打断（杀进程、出错）不会让新密码打开没删完的源：要删的源在删除密码的同一个事务里写进 `privacy_reset_pending`，到最后一步才清空。在清空之前，这些源不管开关和会话怎样都被排除，不能设置新密码；下次启动读完隐私状态就从头接着删（每一步都可以重复做）。删除在进程级的作用域里跑，并且不可取消，所以关掉播放墙不会让它停在一半；没删完时「设置 › 隐私」里仍有「忘记密码」，可以再点一次。万一有需要密码的源却没有密码（旧版本中断留下的），启动时也加进这张表一并删除。

**存储**：都在 `wall.db`（Room 第 6 版）的四张表里。5 → 6 的迁移只建空表，所以升级后所有源都是显示、不需要密码。

- `source_privacy`：每个源一行（`sourceId`、`hidden`、`locked`、`updatedAtMs`），两个都关就删掉这一行。`sourceId` 和播放源本身的 id 一样（`local`、`webdav`、`smb:<id>`、`plugin:<实例 id>`），所以 WebDAV 重新配对后设置还在。
- `privacy_pin`：只有一行，存 PBKDF2-HMAC-SHA256 的结果（120 000 次迭代，16 字节随机盐，32 字节输出），以及输错次数和冷却截止时间。密码本身不存，也不写进日志。
- `privacy_reset_pending`：忘记密码还没删完的 `sourceId`，见上。
- `privacy_excluded_sources`：此刻要排除的 `sourceId`，即隐藏的源、忘记密码还没删完的源，加上锁定时需要密码的源。会话每次变化都重写一遍；每次打开数据库时按 `source_privacy` 和 `privacy_reset_pending` 重算，这时总是锁定的。首页、媒体库和继续观看的 Room 查询都带 `sourceId NOT IN (SELECT sourceId FROM privacy_excluded_sources)`，表一变，Flow 就重新发出。

内存里的列表（播放源、插件实例、搜索的来源、收藏、扫描进度）按同一份 `PrivacySnapshot` 过滤。快照读出来之前，什么都按排除处理；这时打开任何播放源的页面（包括设置页）都先等读完，再按结果决定要不要密码。

**外部入口**：播放器（`LocalPlayerXR`）是导出的。应用自己发出的播放 intent（播放墙、继续观看、搜索、DLNA 接收）带一个令牌，每次进程启动随机生成，只在内存里。没有令牌的 intent 会被检查属于哪个源：插件实例、`sourceId`、SMB 地址（手写的也算，只要能对上一个保存的共享）、WebDAV 服务器地址下的 URL。属于锁定中的源就不播放，转到播放墙要密码，输对后接着播（只带播放器自己认识的参数）；属于隐藏的源（或正在被忘记密码删除的源）就不播放，转到播放墙提示「这个播放源已隐藏，无法播放」，和墙内一致。播放墙也是导出的：交给它的待播参数只在带着本进程令牌时才接受，否则丢弃；读不出来的 intent 参数（畸形 Parcelable）：播放墙在读取之前就整体丢弃，播放器则拒绝播放这个 intent，都不会让应用崩溃。播放墙用 adb 写入 WebDAV 服务器的 `base` / `user` / `pass` 参数和安装插件的 `install_plugin` 参数只在 debug 构建里生效，release 版忽略（否则别的应用也能借此改掉保存的服务器）。别的应用打开的本地文件、DLNA 投屏不属于任何源，照常播放。电脑串流（Moonlight 和 Mac 主机）不是播放源，不受影响。

实现在 `player/app/src/main/java/com/limelight/local/privacy/`，界面在 `local/wall/PrivacyUi.kt` 和 `NumericKeypad.kt`。尚未在头显上验证。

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

- **调色板（手持画板）**：播放时面板一直在左手柄上方，躺在虎口那个面上，像拿着一块小画板；右手柄用射线直接在上面点和拖（没有吸附）。左手菜单键短按 = 把面板钉在当前位置 / 飘回手上，长按 0.8 秒 = 隐藏 / 显示面板。四个页签：3D（开关、强度、片源格式：自动 / 左右 / 上下 / 180° / 360°，后两种见下面「全景片」）、屏幕（大小、距离、弯曲、透视调暗）、弹幕、字幕音轨。屏幕页「距离」一行左边有「巨幕」按钮：点一下屏幕放到 30 米外、80° 宽（约 50 米宽），中心抬高 6.5°、正对观众，弯曲保持原值（25% 弯曲时半径 120 米，PICO 自带巨幕约 130 米）；再点一下回到原来的大小和距离（这期间没动过屏幕就连位置一起回去）。之后改大小、距离或用摇杆调过，按钮自动熄灭，屏幕留在改后的样子。影院房间里不可用。按钮状态随设置保存，下次播放时大小距离还是巨幕的数值才显示为亮。距离滑轨在按钮右边（行内 600–816 像素），按下时落在滑轨上才会拖动，按在按钮和滑轨之间的空隙不会拖；3D 页「漂浮感」一行（「自动」按钮加滑轨）同样如此。手势追踪下面板固定钉在面前，由控制条上的「调整」打开（拿手柄时没有这个按钮）。
- **弹幕**：默认在屏幕上方的一条带里（以靠屏幕一边为铰链向观众眼睛微倾，影院房间里同样朝向座位，跟随屏幕的朝向与倾斜），不挡画面；上方放不下时自动换到下方。弹幕页可选位置（上方 / 下方 / 环绕 / 跨屏 / 屏内）：「环绕」默认在观众身前偏下围成一条以观众为球心的大圆弧带，中线所在平面始终穿过球心、任意仰角下平直无弯曲，每条弹幕都正对观众；用射线指向环绕弹幕带并按住扳机（手势追踪为捏合）可在以观众为球心的球面上自由拖动方位与仰角（-70° 到 +70°），按住时上下推摇杆调球面半径（0.8–6 米，字号视角不变、只变立体景深），位置自动保存；弹幕带在观众看的方向始终水平；字幕不随转头移动，弹幕经过正在显示的字幕时淡到 15%，离开后恢复（类似 B 站的防挡字幕），控制条自动避让，重置弹幕位置或屏幕归中后恢复自动布局；「跨屏」和「屏内」与屏幕共面，保留原有远中近三层立体效果。
- **字幕**：默认在屏幕正下方（紧贴底边，跟随屏幕的倾斜和距离），不压画面；下方放不下时改到上方。字幕页的「字幕位置」可切回「画面内」。从画面往下依次是字幕、下方弹幕带、进度条。
- **调整屏幕**：在画面上按住扳机推摇杆，前推远、后拉近（屏幕的「名义宽度」不变，在 1.2 / 2 / 3 / 5 米处有档位）：不论屏幕多大，都能推到 40 米、拉到 0.5 米，只在这两端停并振动一下。显示的视角 = 名义宽度在当前距离下的视角，限制在 12°–110°：推远到只剩 12° 后屏幕按 12° 显示（看起来在放大），拉近到 110° 后按 110° 显示，但名义宽度不变，所以拉回 / 推回去时回到原来的视角，来回调距离（一次手势里或分几次、用摇杆或面板滑块）大小都不变（默认 50°@3 米推到 40 米是 12°，拉回 3 米仍是 50°）。名义宽度只由改大小的操作设定：摇杆左右（30°–90°，距离不变）、面板大小滑块和步进、巨幕按钮、大小重置，按当前显示的视角增减后换算回宽度；所以推到最远或最近后再改大小，仍在最远或最近，之后再调距离按新的宽度走。面板「距离」重置回到 3 米、名义宽度不变；如果这时视角落在 30°–90° 之外，就夹到 30° 或 90°（巨幕下重置距离得到 90°@3 米），离 50° 不到 0.4° 时直接落在 50°，大小行不会因此显示为待重置。名义宽度和大小距离一起保存（毫米），2D 设置里改大小或距离时清掉；旧存档没有它，按存下的屏幕算出。拖角改大小时改为拖出的宽度，松手（含失焦等任何结束拖动的方式）时和摇杆调整一样保存一次：拖出的视角、距离和名义宽度写进本地大小 / 距离键，并同步给面板，之后面板保存别的设置也写的是拖出的大小（房间和环绕播放里不保存；松手同一帧摇杆调整已开始时推迟：调整保存了就以调整的为准，按 B 撤销则回到拖出的大小再保存）。用移动条拖动屏幕松手后，屏幕宽度不变、距离变了，名义宽度按松手时屏幕在头距离下的视角再核对一次（巨幕 50.3 米拉到 0.6 米成 110°，移到 1.0 米显示 81.2°，摇杆推到 1.05 米是约 78.4°，不再跳到 110°）。只在开始播放时核对一次：原生按恢复出来的屏幕本身核对（位置里存的宽度、半径，在随位置保存的设定距离下的视角，没有设定距离时用到原点的距离；没有存位置时就是按大小和距离放出的屏幕），面板读存档时按存下的大小和距离核对；两端 3° 以内（原地保存时角度是按当时的头位置读的，0.5 米处头偏 2 厘米、14 米处偏 0.6 米都在内）宽度方向对得上就保留，中间差 1% 以上就以那块屏幕的宽度为准（50°@3 米拖到 70°@3 米、重启后推到 3.1 米是 68.2°，不再跳回 48.6°；旧版本拖角留下的存档，名义宽度换成恢复出的 70° 屏幕的宽度）；播放中不再按头的位置核对，头前后晃动不会丢掉名义宽度（0.5 米 110° 时头后移 5 毫米，推回 3 米仍是 50°）。任何屏幕的显示宽度不超过约 114 米（40 米处 110°），不会碰到 120 米的宽度上限；手柄前方会出现摇杆提示圆盘，推的时候显示地面网格作远近参照。屏幕拖到高处或低处会自动朝向观众（设置「屏幕朝向我」，可关）；拖动时屏幕始终正对观众、不侧倾，拖过头顶也不跳变，松手时没转完的朝向会补完再保存。屏幕近于 1.1 米时，自动放置的环绕弹幕带改成屏幕上方的弹幕条，回到 1.2 米以外再恢复（按面板上显示的距离判断，随位置保存）。以上尚未全部在头显上验证。
- **深度**：送进模型前先裁掉片源自带的黑边；深度图的平滑、归一化、模糊都在 GPU 上做。归一化后施加压缩曲线（`n^0.6`）并默认关闭局部层次增强，同时用非对称范围平滑（扩张 800 ms / 收缩 1500 ms）抑制背景呼吸，并对台标等静态叠加层自动保护、贴回局部背景平面防止弯曲（画面整体几乎静止的固定机位镜头下不会介入）。本地播放默认开启以画面主体为锚点的自动会聚（中心高斯加权 85 分位 + 临界阻尼限速平滑，切镜/跳转即时对齐，用户会聚滑块作为偏置叠加；PC 串流默认保持固定会聚滑块语义），让关注主体稳定落在屏幕平面；2D→3D 扭曲采样采用带抗振铃钳位的水平 4 点 Catmull-Rom 三次插值，在非整数位移下保留更多画面细节；联合双边上采样以 4×4 像素盒式均值作为颜色参考，扭曲牛顿迭代同步启用三次 B 样条深度读取（≤1080p 全步、>1080p 末步），消除深度边缘轮廓的锯齿阶梯。PICO 4（XR2 Gen 1）本地播放默认用 CPU 半精度（XNNPACK FP16，4 线程）跑 ZipDepth，失败时自动回退 GPU，避免和合成器争抢 GPU；设置里的「深度计算」（自动 / 处理器 / 图形处理器，默认自动）可手动切换。设置里的「深度逐帧对齐」（默认开，下次播放生效）让本地播放的每一帧用自己的深度图，画面整体延后几帧显示，已在头显上验证口型同步正常、无掉帧。
- **调屏手势**：指着画面（不是控制条）按住扳机或握持键，再推右摇杆：前后调距离，左右调大小。速度带惯性：推杆后按时间常数 0.1 秒跟上，约 0.3 秒到位；摇杆回中或松手后约 0.35 秒滑行减速停下（速度按 (1 − t/T)² 降到零，滑行距离为当时速度 × 0.35 秒 / 3，不过冲、不回弹）；每一帧按帧间隔求精确积分，72 / 90 / 120 Hz 落点相同。松手后，滑行终点落在前方档位的吸附范围内（距离 4%，大小 1.5°）时，把这次滑行改成正好停在档位上（时长为原滑行的 0.5–2 倍、至少 0.1 秒）；否则停稳后用 0.2 秒平滑吸附到档位，只吸附本次摇杆动过的那一轴，不会中途猛拉。距离和大小的上下限每一帧都精确保持。屏幕停稳后才保存；滑行中按 B 撤销本次调整；滑行中再按扳机或握持键，先在当前位置停下保存，再照常处理这次按下（握持键一直按着、扳机调整松手时也一样：滑行先落地保存，再接着拖动，或等下一帧从保存处开始握持调整）；滑行中在调色板上点按（射线、手指）或用摇杆调某一行，也先在当前位置停下保存，调色板拿到保存后的大小距离再应用这次改动；失去焦点或屏幕归中时就地保存，调色板改了大小距离时以调色板为准。滑行期间读数和隐藏的控制条保持到停稳，射线松手即释放。影院房间里不可用。手感尚未在头显上验证。
- 调色板只在本地和插件播放里出现，PC 串流不受影响。手感数值尚未在头显上调过。

### 全景片（VR180 / VR360）

VR180、VR360 的等距柱状投影（equirect）片子不放在屏幕上，而是铺满观众四周，转头看到的是片子的另一部分。支持 180° 和 360°，每种都可以是单眼、左右或上下（全宽或半宽都行，按画面一半取一只眼）。鱼眼 VR180（左右两个圆）暂不支持：每台相机要一个镜头模型，留作以后的工作（TODO）。只在本地和插件播放里有，PC 串流和投屏不变。尚未在头显上验证。

**怎么画出来**（`xr_immersive.c`，说明在 `xr_immersive.h`）

- **首选合成器的球面层**：用 `XR_KHR_composition_layer_equirect2`，每只眼一层（`eyeVisibility` 左 / 右，单眼片一层两眼共用）。每层的 `subImage` 直接指向平面画面那张图的一半，两眼交界处各让出一个像素，免得合成器的滤波读到另一只眼。3D 关着时，平面那一遍每解出一帧就把画面原样调色写进这张图，所以球面层不多画一遍；合成器按显示器自己的刷新率和分辨率采样。
- **这张图跟着片子的大小走**（`syncVideoSwapchainShape`，`xr_session.c`）：平面播放时它是会话开始时的画面大小，3D 时两倍宽。全景时第二只眼的那一半没人读，所以每帧检查一次，按需要重建：走球面层时改成单倍宽、等于片子本身的大小（GL 和 runtime 给的上限以内，最大 8192，超出按比例缩小，`immersiveChainSize`）；走自己画的路时只去掉两倍宽（那一遍直接读解码帧）。所以 8K 全景不会留着 2D→3D 那张约 700 MB 的两倍宽图，播放列表里下一集分辨率更高时球面也跟着变清楚。回到平面时还原成会话的大小，需要时再变回两倍宽。日志 `immersive video swapchain 5760x2880 (…)` / `restore video swapchain …`；重建失败就保留原来那张，并记住这个大小不再试。平面片的下一集比会话开始时的画面大一半以上（按像素数）时，会话自动重开一次（`LocalPlayerXR.relaunchForSize`，和形状不对时重开是同一套，每次打开只重开一次）。
- **退路是我们自己画**：runtime 不提供这个扩展，或者球面层被 runtime 拒绝得太多，本次会话就改用自己的一遍。「太多」按最近 30 帧算，里面有 3 帧能算到球面层头上就换（`ImmersiveFaultJudge`，`xr_immersive_math.c`）：带着球面层的一帧 `xrEndFrame` 报层错误（`XR_ERROR_LAYER_INVALID`、`VALIDATION_FAILURE` 等）时，下一帧（验证帧）只交球面层，控制条、字幕、提示、射线等其他层这一帧都不交（照常画，只是不放进列表），所以验证时闪一下的是界面，不是画面。只交球面层也被拒，才记作球面层的错；只交球面层成功，说明是别的层的问题，不记，别的层的偶发错误不会算到球面层头上。偶尔的一两次错误不会再把整场切走，断断续续的错误也不会因为「不连续」而漏掉。验证帧限频：前一帧正常、这一帧被拒时才开始的验证，每 60 秒最多 3 次（`IMMERSIVE_PROBE_BUDGET`），用完后这类偶发错误不再验证、不计数，只记日志（每分钟最多一行，`… let go untested since last said, the 3 probes a minute being spent`），所以低于阈值的偶发错误不会让界面每秒闪几次。紧接着上一帧被拒的那一帧不受限：那一帧反正要丢，验证不多丢什么，所以球面层每帧都被拒时仍在 6～7 帧内判定并换路。日志：验证开始 `… the next goes up with the sphere alone …`，结果 `the sphere alone was turned down too …` 或 `the sphere alone went up … another layer's fault, not counted against it`（每次会话前 8 行），换路 `the equirect2 layer was to blame for …`。自己的一遍：每个显示帧按每只眼的视野算出每个像素的方向，换成经纬度，到解码帧里取那一点，写进一个投影层。解码帧没有 mipmap（外部纹理不能有），一个像素盖住超过 1.5 个纹素时（例如 8K 画面），在像素覆盖的范围内按旋转网格取 4 个点代替；360 片背面 u 从 1 回到 0 的接缝不会被算进覆盖范围。自己这一遍也起不来时，画面退回平面屏幕，并写一行警告日志。
- **手动换路**：runtime 接受球面层却什么也不显示（或显示错）时，上面的判断看不出来。调色板 3D 页全景时最后一行是「显示方式：标准 / 兼容」，下面一行小字「画面异常？换一种显示方式试试」。「兼容」就是总是自己画，记在这台设备上（`vr_palette_immersive_own_pass`），以后每部全景片都这样，选回「标准」或按重置恢复。
- 启动时查扩展，日志 `equirect2 layer offered, enabling` 或 `not offered`；开始全景时写 `immersive 180 side by side on the compositor's sphere (…)` 或 `… on the own sphere pass (…)`。Debug 构建可用 `debug.dreama.immersive.path` 强制：`0` 自动（默认），`1` 球面层（仍要 runtime 提供），`2` 总是自己画；调色板选了「兼容」时 `0` 和 `1` 也自己画。离开全景（或自己画改回球面层）时，自己那一遍的交换链和 GL 资源当场释放。
- 自己那一遍每次都显式设好自己的 GL 状态（关掉混合、裁剪、深度测试和背面剔除，颜色四个通道都写），不依赖前面别的绘制留下什么。
- **两条路一样的地方**：半径为 0 的无限远球面，只看头朝哪，不看头在哪，画面不会游动也不会变近；球面在最后面、不透明，不参与深度；控制条、调色板和射线照常画在上面。颜色和平面画面一样：解码帧本来的 gamma 编码值，同样的调色，原样写出（不再做一次 sRGB 编码）。
- **正前方**：画面中心放在开始全景时头朝的方向（只取水平朝向，不取俯仰和侧倾）。播放列表里每换一部片子，在它第一次出画面时按当时的头朝向重新对正。长按 PICO 键做系统回正时，runtime 的事件（`XrEventDataReferenceSpaceChangePending`）带着新空间在旧空间里的位置，就在回正生效的那一帧直接算出头在新空间里的朝向，画面一次到位，不会先跟着空间转过去、过一会儿再跳回来；事件不带位置时才在回正生效后再取一次朝向。「生效的那一帧」按事件的 `changeTime` 定：它晚于事件到来时的 `predictedDisplayTime`（或相等），就从显示时间不早于它的第一帧起用新朝向；它是 0 或已经早于当前 `predictedDisplayTime` 时，说明不了空间何时真正切换（可能就在手头这一帧），改为再下一帧才用新朝向（`ImmersiveRecentreClock`，`xr_immersive_math.c`），免得画面先在旧空间里跳一次、再跟着空间跳一次。事件不带位置时那次重新取朝向也等新朝向用上之后才做。日志：事件到来时 `immersive recentre: changeTime=… predictedDisplayTime=… (+… ms), poseValid=…, the new heading goes in from changeTime` 或 `… with the frame after the next (changeTime 0 or already past)`；之后等待中的每帧、用上的那帧和它的下一帧（合计最多 6 行）各写一行 `immersive recentre frame: predictedDisplayTime=…, head heading … deg (… at the event), waiting / lands / after`，头在本地空间里的朝向在空间真正切换的那一帧会跳一个回正的角度，在头显上对照这一行就能看出新朝向是不是和空间同一帧生效；用上时 `immersive picture centred at heading … deg in the recentred space (predictedDisplayTime=…)`。
- **先不出画面，等知道怎么放**：只靠封装（`sv3d`）才认得出的全景片，要等 Media3 读到轨道才知道。本地文件开会话前最多等 1.5 秒轨道（投屏和插件本来就等），通常来得及，会话直接按全景开：不加载深度模型，也没有两倍宽的图。还没等到，或播放列表换下一部时，画面先不显示（加载提示照常），轨道到了、片子怎么放的请求先发给会话之后才放出来；最多等第一帧之后 1.5 秒，轨道一直不来也不会一直黑着（`PictureHold`）。这期间只停画面那一层，控制条和调色板照常。
- **全景时收起来的东西**：虚拟影院、透视调暗、地面、屏幕的光晕、深度模型（全景片按原片播放，不做 2D→3D）都停掉，退出全景（换回平面格式或播下一部）后照原样恢复。调屏手势和拖动屏幕不可用（没有屏幕可调），系统回正可以用。影院房间和巨幕的位置也不管用：所有按「屏幕挂在影院墙上」算的地方（`roomHangsPicture`，`xr_input.c`）全景时都按没有影院处理。

**弹幕和字幕**

- **弹幕**：全景时不显示，也不去拉、不解析（`DanmakuSessionManager.setImmersiveSuspended`：拉取暂停，引擎按关闭处理，本地或网盘的 `.xml` 先不读），回到平面后照原样接上。弹幕页照常能改，第 1 行写「全景片不显示弹幕 · 这里的设置对所有片子生效」；按 Y 打开弹幕时提示「全景片不显示弹幕」。不放一条舒适带的理由：全景画面四周都是内容，没有不挡画面的位置；文字放在无限远球面前面，会和片子本身的立体深度打架，看久了累。
- **字幕**：放在一块看不见的 16:9 面板正下方，视线略往下就能看到，不随转头移动。面板固定在正前方 8 米、约 50° 宽（7.46 米 × 4.2 米，`IMMERSIVE_PANEL_DIST_M`，`immersivePanelPlace`，`xr_immersive_math.c`），跟着画面的正前方走，不受屏幕大小、距离、巨幕或影院位置影响。控制条、射线和点选也挂在这块面板上。全景时字幕不往前浮（平面片的「漂浮感」和自动边距在这里不用：它们按平面画面的深度算，量不到全景片自己的立体深度，浮出来只会把字幕从 8 米拉到 6.5 米左右，近景照样挡不住，见下面「已知取舍」），也不做远距离放大（R9 的 0.6 倍角大小下限按 3 米参考屏算，会把 50° 面板上的字放大约 23%，而面板本身已经保持了原来的角大小），所以字幕正好在面板上、大小和以前 2.5 米时一样。

**全景时的界面（舒适度）**

头显上反馈：全景立体片里控制条和弹出提示看着很累。原因是看全景时眼睛按远处放松（双眼接近平行），而控制条在 2.5 米、提示在 0.8 米，每次都要突然对近焦、双眼往里转。改法是让所有界面都离得远、并且只在需要时出现：

- **距离**：面板从 2.5 米挪到 8 米，宽度按同样的 50° 放大，所以看上去一样大。双眼夹角从约 1.44°（0.4 屈光度）降到约 0.45°（0.125 屈光度），和无限远的画面只差不到半度，在双眼融像的宽容范围（约 15–30 角分）附近，看界面和看画面之间基本不用重新对焦。没选更远：再远夹角已经几乎不变，而射线要更长、手抖在远处放得更大，6–10 米之间取 8 米。控制条按面板宽度画（`screenTransportScaleForDistance` 在 8 米、7.46 米宽时还是 1.0，2.2° 的最小高度不起作用），贴图密度约每度 32 像素，字幕约 29，都高于显示屏的约 20，远了也不糊。输入一侧的控制条命中范围同样按面板算（`localBarScale`，`xr_input.c`），和画出来的一致。
- **已知取舍：立体片的近景**：画面本身不是处处都在无限远。立体全景片里离镜头一两米的人或物，看上去比 8 米的面板近，而面板照样画在它上面，于是字幕、控制条盖住了一个眼睛认为在它们前面的东西（遮挡关系和视差冲突）。这是有意的取舍：大部分时间眼睛停在远景上，8 米对远景最舒服；画面在界面出现时调暗，冲突没那么扎眼；字幕和控制条也只是偶尔才压在近景上。要在头显上对比，Debug 构建可以用 `adb shell setprop debug.dreama.immersive.uidist 3.5`（米，`0` 或不设为默认 8 米，限制在 2.5–12 米，`IMMERSIVE_PANEL_DIST_MIN_M` / `_MAX_M`，`ImmersiveUiDist`），下次开始播放时生效：面板、字幕、控制条、cog 等面板、提示和读数一起挪过去，角大小不变，日志 `immersive: the panel and what hangs off the head at 3.50 m (debug)`；Release 构建不读这个属性。合成器球面上的暗色方片固定 8 米（它按在列表里的位置盖在球面上、其余界面下面，不靠深度，本身也没有纹理可以看出远近），不随这个设置动。
- **弹出提示**：提示（toast）和读数平时挂在眼前 0.8 米，全景时挪到 8 米，宽度按同样角大小放大（`immersiveHeadUiWidthM`：0.56 米 → 5.6 米），仍然跟着头。纯信息的提示能不出就不出：刷新率变化的提示全景时只写日志不弹（`displayRateChanged`，`xr_display.c`）；「按 180° 全景播放」这条每次运行 App 对 180 和 360 各提示一次，不再每部片都弹（`ImmersiveNoticePolicy`）。操作反馈（比如按 Y 时「全景片不显示弹幕」）和出错提示照常出，只是在 8 米、并且轻微调暗画面。
- **调暗画面**：控制条、调色板（正在用时）、cog / 选择器 / 键盘 / 退出确认 / 报告 / 手势提示这些面板出现时，画面平滑调暗到原亮度的 40%（200 毫秒变暗，400 毫秒恢复），只有提示时调到一半（亮度 70%）；什么都没有时不调。两条路都做：自己画的那一遍在着色器里乘一个系数（`u_dim`，交换链是 sRGB、写进去的是编码值，所以乘的是 `0.4^(1/2.2)` 这样换算过的数，线性亮度和另一条路一致）；走合成器球面层时在球面层之后、其余界面之前加一块挂在头上的暗色方片（复用透视调暗那张 16×16、透明度 153 的图，8 米远、±75°，四边永远在视野外），用颜色缩放（`XR_KHR_composition_layer_color_scale_bias`）跟着调暗程度淡入淡出；runtime 没有颜色缩放时没法淡入，只在调暗过了 3/4 时整块出现、低于时消失（所以只有提示时不暗），一来一回各切一次。没有把颜色缩放挂在球面层自己身上：runtime 不接受的话会被算成球面层的错，进而放弃球面层；这块方片放在球面层的范围（`sphereFrom..sphereTo`）之外，有自己的层类别 `OVERLAY_SLOT_IMMERSIVE_DIM`：排查帧只留球面层（`overlayKeepSphereAlone`，`xr_overlay.c`，纯函数，方片不管排在哪里都去掉），所以「只交球面层」不会被它影响；层数不够时它排在提示（toast）之后第二个丢，先于地面光晕、手柄模型等（`overlayApplyLayerBudget`），只是少了调暗，不会丢掉界面本身。不用模糊或去色：两条路做不到一样，效果也不如单纯调暗稳定。日志 `immersive dim full / half / off (own pass | quad, faded | quad, cut)`。
- **射线和光标**：全景时只有在「有东西可点」时才画射线和落点：控制条在（包括暂停、出错、缓冲时的卡片）、上面那些面板开着、正在拖东西、或者调色板正在用（射线指着它、正在拖它，或者视线落在它 30° 以内，离开 40° 才算不看了；钉在面前或手势追踪下举起来时，要在视线 50° 以内才算，和手上调色板的剔除角 `PALETTE_CULL_ANGLE_DEG` 一样，编译时用 `_Static_assert` 绑定，钉在身后、或手举着人却转头看画面时，不调暗、不出射线）（`immersiveUiStep`，`xr_immersive_math.c`；`updateImmersiveUi`，`xr_input.c`）。什么都没有时没有射线也没有光标，指着面板也不会唤出控制条（不再向 Java 发指针位置）；这时按一下扳机或捏一下手指只用来唤出控制条（这一下被吞掉，不会同时暂停），从控制条出现的那一帧起射线就回来了。A 键暂停 / 播放、摇杆快进快退照旧，同时也会唤出控制条。日志 `immersive: nothing is up over the picture, the ray is not drawn` / `something is up …`、`immersive: a press with nothing up brings the bar`。平面播放和串流完全不受影响（都按 `localMedia && immersiveActive` 判断）。
- **调色板**：拿手柄时，从控制条打开、钉在面前的调色板放到 2 米（`IMMERSIVE_PALETTE_PIN_DIST_M`，原来 0.5 米，对焦需求从 2 屈光度降到 0.5），宽高按距离放大 4 倍，看上去和 0.5 米时一样大；画出来的大小和所有点选、射线命中都走同一个 `paletteWidthM`，指到哪就是哪。从手上飞到 2 米、从 2 米飞回手上的 200 毫秒里，大小跟着位置一起渐变，不会在手上突然变大或在远处突然变小。手势追踪时仍钉在 0.5 米，手指够得着。从手上直接钉住（菜单键短按）或拖动的，还是钉在原地、原来大小。拖动一块钉在 2 米的调色板时，大小按到眼睛的距离重算、保持角大小（`paletteStepDrag`）：拉到 0.5 米以内就是原来大小，不会在眼前还是 4 倍；再推远会长回去，但不超过开始拖时的大小；在原来大小松手就当普通钉住处理。2 米的钉住位置只在全景、拿手柄时重用，回到平面或换成手势时不重用、改在 0.5 米打开。全景时调色板保持在面板前面（按面板距离算 `screenHeadUiDistM`，不再按看不见的平面屏幕算）；切到平面片源时，开着、钉在 2 米的调色板如果落在平面屏幕后面（比如屏幕在 1.5 米），按 0.5 米的规则飞回屏幕前面、大小一起缩回（`paletteFollowFarPin`，`paletteGluePreStep` 每帧调用，不只在切换那一帧判断，所以那一帧平面距离还没算出来也不会漏）；屏幕比它远就留在原处，之后把屏幕拉近到它前面时再飞回来。正在拖或已关掉时不动。射线指在调色板上或正在拖它（拖调色板或上面的滑块）时，8 米的控制条收起（不画，也不接受点选，`immersiveTransportShown` / `immersiveBarShown`），避免眼睛在 2 米和 8 米之间来回；射线离开它，控制条就回来。只看着它不收：调色板钉在视线下方 20°，朝前看本来就算在看它，而控制条正好在前面。出错（重试 / 返回就画在控制条上）和暂停时 Java 强制显示控制条（`XrRenderer.setTransportVisible(visible, forced)` → `nativeSetTransportForced`），这时控制条一定画出来、可以点，不让给调色板。

全景时每个界面放在哪：

| 界面 | 位置 |
|---|---|
| 画面 | 无限远球面（立体片的近景看上去可能比面板近，见「已知取舍」） |
| 字幕 | 面板，8 米，不浮出、不放大 |
| 控制条（含出错 / 缓冲卡片）、统计信息 | 面板，8 米；射线指着或正在拖调色板时收起，出错和暂停时不收 |
| cog / 选择器 / 键盘 / 退出确认 / 报告 | 跟着面板（`furniturePose`），8 米，按面板宽度的比例画 |
| 调色板 | 在左手上，或钉在面前：拿手柄时 2 米、放大 4 倍，手势追踪时 0.5 米；在用时调暗画面、显示射线 |
| 提示（toast）、加载 / 打开 / 缓冲提示、读数 | 跟着头，8 米，角大小不变 |
| 摇杆读数徽标、屏幕调整读数 | 全景时调屏不可用，不出现 |
| 弹幕 | 不显示 |
| 手势提示（屏幕的） | 全景时本来就不出 |
| 启动画面、手柄模型 | 和平时一样 |
| 射线落点 | 角大小固定 |
| PIN 输入 | 在媒体墙里，不在播放时出现 |

**选格式（调色板 3D 页）**

- 「片源」一行：自动 / 左右 / 上下 / 180° / 360°。选了 180° 或 360° 后，「漂浮感」那一行换成「立体」：单眼 / 左右 / 上下，「层次」那一行换成「显示方式」：标准 / 兼容（见上面「手动换路」）；「强度」变灰（「全景片按原片播放，不做 3D 转换」），屏幕页变灰（「全景片铺满四周，没有屏幕可调」），环境变灰（「全景片铺满四周，环境先收起」）。
- 「自动」按下面的顺序判断，前面的说了算（`SourceShape.resolve`，`ImmersiveFormat.kt`）：
  1. 封装里的投影：MP4 的 `sv3d` / `proj` / `equi`（Google Spherical Video V2），Matroska 的 ProjectionPrivate（Media3 `Format.projectionData`）。从 `equi` 的裁边判断 180 还是 360，裁成别的形状（例如 90° 的条带）和 cubemap、mesh 投影不当作全景；
  2. 插件或媒体库给的全景标记（`StereoHint.VR180` / `VR360`）；
  3. 文件名或标题里明确说是全景：`VR180`、`VR 360`、`180x180`、`全景 360`、`panorama 360`、`equirect` 等，只要画面比例不是明显不可能（已知画面大小时，180 要在 1:2 到 2.25:1 之间；360 要接近 2:1、1:1 或 4:1，误差 8%；所以 16:9 的「360度全景」仍是平面片）；
  4. 名字里的 `180` / `360` / `360°` / `180度` 旁边还写了双眼怎么排或 `3D`（`_180_LR`、`360_TB`、`sbs180`、`180 3D`），而且已知画面大小、比例也像这种片子（180：单眼 1:1、左右 2:1、上下 1:2；360：单眼 2:1、上下 1:1、左右 4:1，各允许 5% 误差）。光有一个数字什么都不算：「小米SU7 360度无死角展示」（1920×1080）、「人生180度大转弯」、「My 180 Days」（即使是 2:1 画面）、「Room 360」都按平面片；
  5. 插件或媒体库给的平面 3D 标记（左右 / 上下）；
  6. 封装里只有立体模式没有投影：MP4 的 `st3d`、Matroska StereoMode（Media3 `Format.stereoMode`）；
  7. 文件名里的平面 3D 写法：`HSBS`、`HOU`、`3D.LR`、`3D.TB`、`side by side`、`top and bottom` 等（单独一个 `LR`、`TAB`、`MONO` 不算）；
  8. 都没有就是自动转换。

  名字里写明的全景排在平面标记前面，因为网站只把 VR180 标成「左右」的很常见，而名字里写 `VR180`（或 2:1 画面配 `180_LR`）的从来不是平面片。全景片双眼怎么排：封装的立体模式，其次平面标记，其次名字，其次画面比例，都没有时 180 当左右（VR180 几乎都是立体的），360 当单眼。封装信息要等 Media3 读到音视频轨才有，期间按名字和标记先选，读到后再改，用户手动选过的不受影响。
- 「自动」选中全景时，第一次出画面会提示「按 180° 全景播放 / 长按 PICO 键回到正前方 · 不对就在 3D › 片源 里改」，每次运行 App 对 180° 和 360° 各提示一次（`ImmersiveNoticePolicy`，`ImmersiveNotice.kt`），之后的片子不再提示；手动选的不提示。
- 片源格式和「立体」都**记在这部片子上**（`immersive_layout`，和片源格式一起存），下次打开照用；「立体」的默认值跟着自动判断走，选回默认就不再单独存。
- 媒体库详情页的「3D」设置多了「原片是 180° 全景」「原片是 360° 全景」两项，选了之后播放直接按全景，标签显示「180° 全景」「360° 全景」；全景时不显示强度。插件给的 `VR180` / `VR360` 标记（`PlaybackInfo.stereoHint` 或条目上的标记）经启动参数 `stereo_hint` 带进播放器。

**8K**

- 全景片常见 5.7K、8K。头显解码器明说超出能力，或解码器起不来而画面超过 4K 时，报「这个视频的画面是 7680×4320，超出了这台头显的解码能力。换一个分辨率低一些的版本试试」，不能重试（`PlaybackFormatErrors.isOversizeVideo`）；没有解码器的编码（如 VC-1）照旧报「无法解码」，4K 以内的照旧报「分辨率或帧率超出」。能解出来的大画面照常播放。
- 帧率：球面层的路子每解出一帧只多一次原样调色的绘制（就是平面 2D 播放那一遍），不跑深度模型，所以不会比平面播放更吃力；自己画的那条路每个显示帧画两只眼，只在没有球面层时用。

**以后可以做的（不在这次范围内）**

- 会话已经按平面 2D→3D 开起来以后（轨道 1.5 秒内没来，又默认开着 3D）才认出是全景时，两倍宽的图会换掉，但已加载的深度模型留到这次会话结束：现在没有中途卸载模型的路子。
- 单眼 360 / 180 用深度模型转成立体：球面上做深度要处理接缝和两极，视差方向随经度变，比平面难得多。
- 平面左右 / 上下片按片调会聚（像 PICO 自带播放器的瞳距滑块那样平移两眼画面）。

### Google Drive（经 Mac）

Mac 上用 rclone 把 Drive 开成局域网 WebDAV，并通过 Bonjour（`_webdav._tcp`）广播，头显会自己找到：

```bash
scripts/serve-gdrive.sh            # 默认 gdrive:，端口 8890，只读
```

登录名 `depth3d`，密码在 `~/.config/depth3d/webdav-pass`（第一次运行时生成），头显里填一次即可。debug 构建也可以用 adb 直接写进去（release 版忽略这几个参数）：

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
- 有的 App 投屏优先走自家私有协议（比如 B 站对自家电视端），或者只把高画质、部分片子开放给自家电视 App 和会员；能不能在列表里看到 Dreama、能投到什么清晰度，由 App 决定。
- 发现靠局域网组播：访客网络、开了 AP 隔离、或路由器拦组播（IGMP snooping 配置不当）时手机找不到头显。手机刚打开投屏列表时可能要等几秒。
- 新投来的视频画面比例和当前不同（比如横屏换竖屏）时，VR 会话要重开一次，会黑一下。
- 设计里「正在播放时来了新投屏」的确认卡片、陌生设备首次确认都还没做，现在是直接切换、直接允许。
- 名字暂时固定为 Dreama（存在 `dlna` 偏好的 `name` 里，设置页以后再做）。不支持投图片；只有声音的投屏能放，但画面是黑的。

### AirPlay 屏幕镜像（iPad / iPhone）

App 打开期间，头显在 Wi-Fi 里是一台叫 **Dreama** 的 AirPlay 接收端（前台服务 `local/airplay/AirPlayService`，通知栏里能看到）。用法：

1. 头显和 iPad / iPhone 连同一个 Wi-Fi，打开 Dreama，停在任意页面都行。
2. iPad 上从右上角下拉出控制中心 → 「屏幕镜像」→ 选「Dreama」。
3. 头显自动进入 VR，iPad 的画面出现在屏幕上并实时转成 3D；声音从头显出。
4. 在 iPad 上点「停止镜像」，或在头显里退出播放，都会断开并回到首页。

「投屏」页会跟着状态变：等待投屏 → 正在连接 → 正在显示（进入 VR 后）；没连 Wi-Fi 时整页提示去打开 Wi-Fi 设置。

实现：UxPlay 的 `lib/`（协议、配对、FairPlay 解密）用 NDK 编进 `libairplay.so`（`jni/airplay/`），不用 GStreamer：H.264 → MediaCodec → 一个 GL 合成器（按比例放进固定的画布）→ 渲染器的输入 Surface；AAC-ELD → MediaCodec → AudioTrack。mDNS 用系统的 NsdManager 注册 `_airplay._tcp` 和 `_raop._tcp`（TXT 和 UxPlay 一致）：系统的 mDNS 守护进程负责所有网卡、重名探测和后台应答，也不会和 App 里已有的 jmDNS（找电脑、找 WebDAV）抢 5353 端口。

已知限制：

- **没有 PIN，也没有首次确认**：ux-spec 3.6 要的「小林的 iPhone 想投屏到这里」确认卡片在 VR 里还没有，所以同一个 Wi-Fi 里谁选了 Dreama 都能直接投上来。
- 只做屏幕镜像。在视频 App 里点 AirPlay 投「视频」（HLS）不支持；只投音乐（ALAC）没有声音。
- 只报 H.264；H.265 的代码在，但默认不向 iPad 提供。
- 画布按第一帧定成横屏（最大 1920×1080）。iPad 竖着拿或中途旋转，画面按比例缩放、两侧黑边，不重开 VR。
- 音画同步只是「解码完立刻播」，音频缓冲约 120 ms，不按时间戳对齐；画面经过深度模型，可能比声音慢一点。
- 从别的 App 里（不是 Dreama 在前台时）开始镜像，系统可能不让后台拉起 VR 页面，这时点通知栏的「正在显示……的屏幕」进入。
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
| Sunshine（Mac Host 内置串流引擎及随附 OpenSSL 3 / miniupnpc / ICU4C / Qt 6 动态库） | v2026.914.233613（`63d35f70`），[SunshineStream/Sunshine](https://github.com/SunshineStream/Sunshine)（原 `LizardByte/Sunshine` 改名后的官方组织，旧地址 301 跳转至此）官方 macOS DMG | GPL-3.0-only（随附库为 Apache-2.0 / BSD-3-Clause / Unicode-3.0 / LGPL-3.0-only） | 构建时由 `host/scripts/fetch-engine.sh` 按固定 SHA-256 校验后打包进 `Dreama Host.app/Contents/` |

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

### Mac 作为串流主机（Dreama Host）

现在 Mac 端提供独立伴侣应用 **`Dreama Host`**（`host/`，原生 Swift + SwiftUI，macOS 14+，GPLv3），取代手工安装 Sunshine、开网页填 PIN、装 BlackHole 和跑 `scripts/serve-gdrive.sh`：

```bash
host/scripts/build.sh --arch arm64 --config Release
# 产出：host/build/Dreama Host.app
```

打开后按首次引导开启「屏幕录制 / 辅助功能 / 本地网络」三项权限即可：
- 内置串流引擎（VideoToolbox HEVC 优先、H.264 兜底）与 macOS 原生系统音频采集（Core Audio Process Tap，支持「串流时静音本机」）；
- 通过 `_depth3d-host._tcp` 自动发现并弹窗免 PIN 配对（同时保留 4 位数字配对入口）；
- 统一只读 WebDAV 共享本机文件夹与已配置的 rclone 网盘，凭据自动下发给已配对头显。

详细架构、端口冲突处理和后续签名公证步骤见 [`host/README.md`](../host/README.md)；Mac 端 Core ML ZipDepth 深度卸载可行性验证见 [`docs/specs/host-depth-offload.md`](specs/host-depth-offload.md)。

### 本地播放控制条

指向画面时底部出现控制条（暂停时常驻）：播放/暂停键、已播时间、进度条（悬停显示目标时间，
扳机跳转）、总时长。画面其他位置按扳机为暂停/继续，摇杆每格 ±10 秒。

### 调试日志与帧调度参数（Debug 构建）

- **每阶段耗时日志**：Debug 构建每 5 秒在文件日志（`Download/Dreama/dreama.log`）和 logcat 输出一行 `xr: frame stages: ...`，可按关键字直接 `grep`，包含每刷新壁钟耗时（`mean/max` ms：`wait`、`w2b`、`latch`、`warp`、`dm`、`rest`、`end`）、渲染上下文各阶段 GPU timer（`gpu(warp/depth/dm/other)` 以 `每刷新均值/每运行均值` ms 列出，`sum` 为每刷新总均值；帧率预算调节器按刷新序列号汇总同刷新全部阶段后取 warp 刷新均值，无 warp 时取有 GPU 阶段的刷新均值）、提交层数与像素面积（MP：`vid`/`dm`/`rest`）、warp 重绘/复用计数、弹幕复用计数及视频帧停留刷新次数直方图（`cadence=1:..,2:..,3:..,4:..,5+:..`，30 fps @ 90 Hz 与 24 fps @ 72 Hz 理想值全落在 `3`）。
- **刷新率整数倍策略**：3D 开启时若头显提供片源帧率的整数倍刷新率（如 30 fps → 90 Hz、24 fps → 72 Hz），超预算时只降深度图频率并保持在整数倍刷新率，不退化到 2/3 不均匀节拍；25/50/60 fps 在 `{72, 90}` Hz 下按既有 `rateForStream` 选最接近的更高刷新率。
- `debug.dreama.dm.proj`（默认 `1`）：设 `0` 强制弹幕走柱面/平面回退路径以便 A/B 对比。
- `debug.dreama.dm.projmip`（默认 `1`）：设 `0` 跳过弹幕 `projSrcTex` 的 `glGenerateMipmap` 并改用 `GL_LINEAR`。
- `debug.dreama.warp.sepclamp`（默认 `1`）：设 `1` 仅对深度扭曲 3D（不含原生左右/上下立体片源）按实际屏幕宽与观影距离钳制有效分离度（远景视差 ≤ 0.85×瞳距、总角视差 ≤ 1.0°，约 300 ms 平滑仅作用于钳制上限变化，未钳制时拖动滑块即时响应，调色板显示值不变）；设 `0` 关闭。巨幕（30 米、80°，屏宽 50.35 米）下任何强度都由远景视差一项钳住：默认强度 6、会聚 0.5 时分离度从 0.006 降到 0.00106，远近视差都是 53.6 毫米（0.85×瞳距），角视差各 0.10°（推到 40 米时 0.077°），远在 1° 预算之内，但只有 3 米、50° 默认屏（各 0.32°）的三分之一，立体感明显变平；会聚降到 0.3 时近侧可回到 0.24°（远侧不变），这一调整尚未实现。原生左右 / 上下片源不经过这个钳制，片源自带的远景视差按屏宽放大，50 米宽时超过屏宽 0.125% 的远景视差就会超过瞳距（双眼外散），尚未处理。
- `debug.dreama.layer.sampling`（默认 `auto`）：`auto | super | sharp | none`，仅作用于视频合成层，会话启动时记录日志。
- `debug.dreama.immersive.path`（默认 `0`）：全景片走哪条路，`0` 自动，`1` 合成器球面层（runtime 不提供时仍自己画），`2` 总是自己画；开始全景时读，见上面「全景片」。
