# 任务 I：片库整理、合并的片库、首页的行

状态：待实现。

## 目标

本机文件夹、WebDAV（以及以后的 SMB 插件）里的视频，不再只是一棵文件夹树：

1. **整理**：从文件名认出是哪部电影、哪部剧的第几季第几集；先读片子旁边的 `.nfo` 和图片，再问 TMDB，再问资料插件，都没有就用文件名加生成的海报。结果存进本机的片库（Room），离线也能显示。
2. **合并的片库**：同一部作品不管在几个播放源里、有几个文件，首页和媒体库里只出现一次；版本在详情页里选。
3. **首页的行**：「接下来看」（没看完的 + 在追的剧的下一集）、最近添加、电影、剧集、收藏、各播放源自己的行；在设置里开关和调顺序。
4. **详情页**：背景图、演员、评分、季和集的标题；「认错了，改一下」。

## 以设计为准

`design-opus/ux-spec.md` 是唯一的行为与视觉依据：

- §2.1（结构）、§3.1（首页）、§3.2（媒体库）、§3.3（电影详情）、§3.4（剧集详情）、§3.5（播放源顺序、重新整理）
- §3.8（设置分类顺序）、§3.8.1（资料来源、TMDB 页）、§3.8.2（首页）
- §3.10（资料与整理：整理什么、一部作品一张卡、把握、生成的海报、认错了改一下、文件名举例）
- §3.11（首页的行：每行放什么、接下来看、编辑首页、行在后台变了怎么办）
- §5.1「生成的海报」色板、§5.6 两行新动效、§7「片库」、§8 第 48–55 行

画稿：`design-opus/mockups/home.html`、`library.html`、`movie.html`、`series.html`、`fixmatch.html`、`settings.html`（`#meta`、`#tmdb`、`#proxy`、`#unmatched`、`#home`、`#homemove`、`#about`）。

尺寸、阈值、默认值、文案、行的顺序一律照规范，不要自己发明。规范里互相矛盾或做不到的地方，停下来写进回报，不要猜。本文只补工程约束；和设计冲突时以设计为准，并在回报里指出。

另读：`docs/specs/00-quality-bar.md`、`docs/specs/plugin-protocol.md`（§4.2 能力表）、`docs/specs/plugin-host-integration.md`、`docs/specs/08-search.md`（搜索不受本任务影响）。

## 现状（已核实，供定位）

- `player/app/src/main/java/com/limelight/local/media/`
  - `MediaSource.kt`：`home() / browse(categoryId, page) / detail(itemId) / playback(itemId)`，`ROOT = ""`。
  - `Model.kt`：`Source`、`SourceKind { LOCAL, WEBDAV, PLUGIN }`、`ItemKind { MOVIE, SERIES, SEASON, EPISODE, FOLDER, VIDEO, LIVE, COLLECTION, PERSON }`、`Item`（**没有** TMDB / IMDb 编号字段）、`Artwork`（`cacheKey`）、`PersonCredit`。
  - `WatchHistory.kt`：`watch_progress`（主键 `sourceId, itemId`；`resumable` = 看过 ≥ 30 s 且剩下 ≥ max(60 s, 5%)）；`WallDatabase` **version 3**，`wall.db`，`MIGRATION_1_2`（在 `plugin/PluginDatabase.kt`）、`MIGRATION_2_3`；`exportSchema = true`，schema 在 `player/app/schemas/com.limelight.local.media.WallDatabase/1–3.json`。`WatchHistory.save(...)` 由 `LocalPlayerXR.java` 调用。
  - `LocalVideoSource.kt`：读 MediaStore，id 是 `v:<MediaStore id>`（视频）、`b:<bucket id>`（文件夹）。没有任何元数据。
  - `WebDavSource.kt` + `local/WebDav.java`：`PROPFIND` `Depth: 1`，`PROPFIND_BODY` 只要 `resourcetype / getcontentlength / displayname`；`list()` **只留文件夹和视频**（`isVideo`），`.nfo` 和图片被丢掉了。
  - `Artworks.kt`：取帧 + 下载，磁盘缓存在 `cacheDir/frames`，按 `cacheKey` 的 SHA-1 命名，内存 `LruCache`，解码并发 2。
- `local/SidecarIO.kt`：`LocalSidecarResolver`（已经会找同目录的字幕和弹幕 XML），`DiagnosticLogSanitizer`。
- `local/plugin/`：`EncryptedStorage.kt`（`SecretBox`、`AndroidKeystoreSecretBox`）、`PluginLogger.kt`（`redact(input, knownSecrets)`）、`PluginMediaSource.kt`、`PluginDatabase.kt`。
- `local/wall/`：`HomeScreen.kt`、`LibraryScreen.kt`、`DetailScreen.kt`、`DetailStateLogic.kt`、`SettingsScreen.kt`（`SettingsCategory` 枚举：SOURCES, STREAM, PLAYBACK_3D, SCREEN_ENV, DANMAKU_SUBTITLE, CAST, INPUT, PRIVACY, ABOUT）、`WallModel.kt`（`ContinueWatchingResolver`）、`Components.kt`（`ArtBox`）、`PhoneInputSheet.kt`（手机扫码输入）。
- `player/app/build.gradle`：从根目录 `keystore.properties` 读 `signingProps`；`buildConfigField "String", "REPORT_URL", javaString(...)` 是注入构建常量的现成写法。`.gitignore` 已经忽略 `keystore.properties` 和 `local.properties`；仓库里有 `player/keystore.properties.example`。
- 依赖：OkHttp 5.5.0、Room 2.8.5、kotlinx-serialization-json、jsoup、coroutines；**没有** WorkManager，没有 Coil/Glide。测试有 MockWebServer、Robolectric、room-testing、sqlite-jdbc；迁移测试的写法见 `src/test/.../plugin/PackageManagerAndMigrationTest.kt`。
- `AndroidManifest.xml` 已声明 `MANAGE_EXTERNAL_STORAGE`。
- 插件协议 §4.2 已有 `favorites`（`setFavorite`）、`played`、`progress`；没有 `metadata` 和 `library`。SMB 计划做成插件（product-plan M4）。

开工前把上面每一条再核一遍，和这里不一致的写进回报。

## 数据模型（Room，`WallDatabase` 3 → 4）

只加表，不改已有的表（`watch_progress` 和插件表不动）。迁移 `MIGRATION_3_4` 只有 `CREATE TABLE` / `CREATE INDEX`；导出 `4.json`。

### 作品的键 `titleKey`

| 情况 | titleKey |
|---|---|
| 认出了 TMDB 电影 / 剧 | `tmdb:movie:<id>` / `tmdb:tv:<id>` |
| 资料插件认出、没有 TMDB 编号 | `meta:<pluginId>:<movie\|tv>:<id>` |
| 没认出的电影（像电影的文件） | `file:<sourceId>:<itemId>`（一个文件一部） |
| 没认出的剧（像剧集的文件） | `local:tv:<sourceId>:<sha1(剧文件夹路径 + "\n" + 规整后的剧名) 前 16 位>` |
| 其他视频 | 没有作品，`titleKey = null` |

- **只按编号合并**，不按片名加年份（§3.10.2）。`.nfo` 里只有 IMDb 编号时，用 TMDB `/3/find/{imdb}` 换成 TMDB 编号。
- **未命中 TMDB（`matchState = UNMATCHED`）的 `titleKey` 统一规则**：首次在线扫描与离线后回补（`PENDING -> UNMATCHED`）一致——`guessKind = MOVIE` 或带 `.nfo` 的电影保留 `file:<sourceId>:<itemId>`（进「电影」并用生成海报显示）；`guessKind = EPISODE` 保留 `local:tv:…`（进「剧集」）；无 `.nfo` 的 `guessKind = UNKNOWN` 写 `titleKey = null`（进「其他视频」）。三类未命中文件均出现在「设置 › 资料来源 › 没认出的」。
- 键变了（没认出 → 认出、用户改了）时，`title_prefs` 里旧键的那一行合并到新键（收藏取「有一个收藏就算」，首选版本保留新键已有的）。

### 表

| 表 | 主键 | 字段（要点） |
|---|---|---|
| `library_files` | `sourceId, itemId` | `folderPath`、`fileName`、`sizeBytes`、`modifiedAt`、`etag?`、`durationMs?`、`height?`（分辨率，先从文件名猜，播放后用真实值覆盖）、`hdr?`、`codec?`；解析结果 `parsedTitle`、`parsedAltTitle?`、`parsedYear?`、`guessKind`（MOVIE / EPISODE / UNKNOWN / OTHER）、`edition?`、`part?`；最终结果 `titleKey?`、`season?`、`episode?`、`episodeEnd?`；`matchState`（PENDING / MATCHED / UNMATCHED / OTHER）、`matchSource`（NFO / TMDB / PLUGIN / USER / NONE）、`confidence`（0–1）、`locked`；`firstSeenAt`、`lastSeenAt`、`missingSince?`。索引：`titleKey`；`(sourceId, folderPath)`；`matchState` |
| `titles` | `titleKey` | `kind`（MOVIE / SERIES）、`tmdbId?`、`imdbId?`、`title`、`originalTitle?`、`year?`、`overview?`、`rating?`、`voteCount?`、`runtimeMin?`、`genres`（JSON 数组）、`posterUrl?`、`backdropUrl?`（TMDB 路径或片子旁边的图片的定位串，见「图片」）、`status?`（剧是否还在播）、`seasonCount?`、`language`、`provider`、`fetchedAt`、`addedAt`、`lastAddedAt` |
| `title_seasons` | `titleKey, season` | `name?`、`posterUrl?`、`episodeCount?` |
| `title_episodes` | `titleKey, season, episode` | `name?`、`overview?`、`stillUrl?`、`airDate?`、`runtimeMin?` |
| `title_people` | `titleKey, ord` | `name`、`role?`（饰演的角色）、`job?`（导演、编剧）、`profileUrl?`、`personId?` |
| `title_prefs` | `titleKey` | `favoriteAt?`、`preferredFile?`（`sourceId` 与 `itemId` 无损编码，电影的版本）、`preferredSourceId?`（剧的首选源）、`upNextDismissedAt?` |
| `home_rows` | `rowId` | `position`、`enabled`。`rowId`：`upnext`、`recent`、`movies`、`series`、`favorites`、`other`、`src:<sourceId>:<shelfId>` |
| `library_sources` | `sourceId` | `firstScanDoneAt?`、`lastSuccessAt?`、`lastAttemptAt?`、`lastError?`（各源整理状态与 6 小时增量冷却） |
| `library_folders` | `sourceId, folderPath` | `sidecarDigest?`（同目录/剧目录附属文件摘要）、`emptySince?`（首次可疑空目录时间，满 24 小时后确认真删除） |

- **进度不搬家**：仍在 `watch_progress`，按文件（`sourceId, itemId`）记（§3.10.2「进度跟着文件走」）。「标记为已看」写一条 `positionMs = durationMs` 的进度，「标记为未看」删掉那条进度，不加新表。
- `addedAt` / `lastAddedAt`：一个源**第一次**整理时，用文件的修改时间（不晚于现在），免得一个老片库整个涌进「最近添加」；以后新出现的文件用发现的时间。
- 文件不见了：只有在**这个文件夹这次列成功了**、而文件不在里面时，才写 `missingSince`。列目录失败、超时、源连不上，一律不动已有的行。`missingSince` 超过 90 天的行删掉；`watch_progress` 和 `title_prefs` 保留（文件回来时自然接上）。
- 删掉一个播放源：删它在 `library_files` 里的行和它的 `src:` 首页行；没有文件的作品不再出现（`titles` 行留着做缓存，90 天没有文件引用就删）。

### DAO 和读法

- 首页、媒体库、详情页一律读 Room 的 `Flow`，不在界面里调播放源（播放源自己的行除外）。
- 「一部作品」的视图：`titles` + 它的所有 `library_files`（`missingSince IS NULL`）。电影的版本 = 这些文件；剧的集 = 按 `(season, episode)` 分组。
- 「其他视频」：`library_files WHERE titleKey IS NULL AND missingSince IS NULL`。

## 文件名解析（纯 Kotlin，`FileNameParser`）

输入：文件名、所在文件夹的路径（最多看两级父文件夹）、源类型。输出：`ParsedName(title, altTitle?, year?, season?, episode?, episodeEnd?, kind, edition?, part?, height?, hdr?, codec?)`。纯函数，不联网，不碰文件系统。

### 规则（按顺序）

1. **规整**：全角数字、字母和括号转半角；去掉扩展名；去掉资源站域名（`www.`、`.com`/`.org`/`.net`/`.cc` 等）及常见站名（`阳光电影`、`电影天堂` 等）；去掉书名号 `《》`；`.` `_` 换成空格（保留 `H.264`/`H.265` 和单数字小数如 `DDP5.1`）；连续空白合并。
2. **括号段**：`[…]`、`【…】`、`(…)`、`（…）` 逐段分类：
   - 发布组和字幕组：含「字幕」「字幕组」「字幕社」「@」「发布」「压制」，拉丁词边界 `\b(?:subs?|raws?)\b` 或驼峰尾 `Subs?/Raws?`；段尾「组/社」或文件名最前面像组名（纯拉丁或含 `-`/`&`/`_`）的段仅在还有别的候选段时才丢；**唯一剩下的候选段永不按关键词丢**。
   - 语言、封装与分类标记：`CHS`、`CHT`、`GB`、`BIG5`、`MP4`、`MKV`、`GB_MP4`、`BIG5_MP4`、`Baha`、`END`、`简`、`繁`、`简体`、`繁体`、`中字`、`中英`、`双语`、`内封`、`内嵌`、`外挂`、`国漫`、`日漫`、`番剧` → 丢掉。
   - 分辨率、片源、编码（见第 5 条）→ 记下后丢掉。
   - 集号：只有 1–4 位数字（且不是 1900–2099 的年份，不是 480 / 576 / 720 / 1080 / 2160，但若别处已有明确分辨率如 `[1080P]` 则 `[1080]` 算集号），支持 `[05v2]`、`[05END]`、`[05完]`、`[01-12]`（记 `episodeEnd`），或者是第 3 条认得的集号写法 → 集号。
   - 年份：`(2023)` / `（2023）` → 年份（括号里的年份比裸年份优先）。
   - 其余：括号外面已经有片名时丢掉；括号外面没有文字时（字幕组风格 `[组][片名][05][1080P]`），优先选含汉字/假名/韩文的剩下括号段作 `title`，若有其余拉丁段则作 `altTitle`。
3. **季和集**（先匹配到的算）：
   - `S(\d{1,2})\s?E(\d{1,4})`，大小写不限，允许 `S01.E02`；`S01E01-E02`、`S01E01E02` 记 `episodeEnd`；支持 `Season 1 Episode 05`。
   - `(\d{1,2})x(\d{2,3})`，前后不是数字，且不是分辨率（`1920x1080` 这类：后一个数 ≥ 480 且前一个数 ≥ 320 时按分辨率发布标记处理）。
   - `第\s*([0-9一二三四五六七八九十百零〇两]+)\s*[集话話回期]` → 集（纯数字上限 9999，过滤 `第20230512期` 这类日期期数）；`第\s*(…)\s*[季部]` → 季。
   - `\bE[Pp]?\.?\s?(\d{1,4})\b`（`EP02`、`E02`、`Ep.02`、`EP 02`）。
   - 字幕组风格 ` - 05 `、`One Piece - 1080`、`[05]`（第 2 条已经认出的）。
   - 汉字片名后跟 `-`/`_` 再跟 1–3 位数字（`繁花-01.mp4`、`繁花_05.mkv`）→ 集号。
   - 汉字片名 + 空格/点 + 1–3 位数字结尾（`甄嬛传 01.mp4`、`甄嬛传.01.mp4`、`甄嬛传 01 1080p.mp4`）或汉字片名 + 年份 + 1–3 位数字（`甄嬛传 2011 01.mp4`）：解析器保留原片名和类型，同时输出 `episodeCandidate` 候选；整理队列在同文件夹内按同前缀分组升格为剧集：
     - **补零两位数**（如 `01`、`02`）：≥ 2 个不同号码即可升格（父文件夹带年份如 `甄嬛传 (2011)/甄嬛传 01..03` 及年份后补零集号如 `甄嬛传 2011 01/02` 同样允许升格）。
     - **不补零号码**（如 `1`、`2`、`3`、`4`）：父文件夹或文件名带年份不升格（`雾港 (2025)/雾港 1/2` 仍是电影），且须 **≥ 4 个不同号码且最小号 ≤ 2** 才升格（挡住 `碟中谍 4/5/6`、`流浪地球 1/2`、`无间道 1/2/3` 这类系列/三部曲；`甄嬛传 1/2/3/4` 升格为剧集）。
   - 季的其他写法：`Season 1`、`S1`、`S01`、`第一季`、`第1季`；`SP`、`OVA`、`特别篇`、`Specials` → 第 0 季。没有季时默认第 1 季。
   - 中文数字：一到九十九、`两`、`零` / `〇`、`百`（上限 9999）。
4. **年份**：1900 到今年 + 1 的四位数。多个时取**最后一个出现在发布标记前面的**；在最前面的年份如果后面还有一个年份，前一个算片名的一部分（`2001 A Space Odyssey 1968`、`1917 2019`）。
5. **发布标记**：从第一个发布标记开始，后面整段都不是片名：
   - 分辨率 `2160p`、`1080p`、`1080i`、`720p`、`480p`、`4K`、`UHD`、`HD1080P`、`BD1080P`、`1920x1080`（记下 `height`）
   - 片源 `BluRay`、`Blu-ray`、`BDRip`、`BDRemux`、`REMUX`、`WEB-DL`、`WEBRip`、`WEB`、`HDTV`、`DVDRip`、`HDRip`、`HD`、`BD`、`TC`、`HDTC`、`Mp4Ba`
   - 编码 `x264`、`x265`、`H.264`、`H264`、`H.265`、`H265`、`HEVC`、`AVC`、`AV1`、`10bit`
   - HDR `HDR`、`HDR10`、`HDR10+`、`DV`、`DoVi`
   - 音频 `AAC`、`AC3`、`DTS`、`DTS-HD`、`TrueHD`、`Atmos`、`DDP5.1`、`DD5.1`、`FLAC`
   - 版本 `Extended`、`Director's Cut`、`Unrated`、`IMAX`、`Remastered`（记进 `edition`）
   - 中文：`国语`、`粤语`、`国粤双语`、`中英字幕`、`中英双字`、`中字`、`双语`、`高清`、`蓝光`
   - 末尾的 `-组名`（只在第一个发布标记之后那段去掉，不截断片名里的连字符如 `Spider-Man`、`WALL-E`、`X-Men`）
   - 分段 `CD1`、`CD2`、`Part1`、`pt2`、`Disc1`（记进 `part`，不进片名，也不单独触发 MOVIE）；带空格/点的 `Part N` 只在年份或发布标记之后才算分段（`Harry Potter ... Part 2 2011` 保留 `Part 2`）
6. **双语片名**：去掉标记后，如果是「汉字段 + 拉丁字母段」（或反过来），拆成 `title`（汉字段）和 `altTitle`（拉丁段）。汉字段可以带数字、罗马数字和中文标点（`流浪地球2`、`赤壁(上)`）。只有拉丁字母时 `title` 就是它。
7. **文件夹补全**：
   - 文件名里去掉季集号以后没有片名（`EP05.mkv`、`05.mkv`、`S01E05.mkv`），片名取父文件夹；父文件夹是季文件夹（`Season 1`、`S01`、`第一季`、`第1季`、`Specials`、`SP`）时，季取它，片名取再上一级。父文件夹是「片名 (年份)」时，文件名的纯数字不按集号算，且片名和年份退回父文件夹（`电影/雾港 (2025)/1.mkv` → MOVIE，`雾港`，2025）。
   - 文件名是通用名（`movie`、`video`、`film`、`main`、`正片`，或者 16 位以上的十六进制串），或者只有分段号且父文件夹是「片名 (年份)」（`电影/让子弹飞 (2010)/CD1.avi`），片名和年份取父文件夹（`雾港 (2025)`）。
   - 文件名有片名但没有年份，父文件夹是「同一个片名 + 年份」，年份取文件夹的。
8. **跳过**：文件夹 `extras`、`featurettes`、`behind the scenes`、`deleted scenes`、`trailers`、`sample`、`.actors`、`@eaDir`、`#recycle`、`.@__thumb`、`$RECYCLE.BIN` 以及点开头的文件夹整个不看；文件名含 `-trailer`、`-sample`、`sample.` 的跳过。
9. **类型**：
   - 有集号 → EPISODE。
   - 有年份或任何发布标记 → MOVIE。
   - 相机和录屏的名字（`VID_`、`IMG_`、`PXL_`、`DJI_`、`MVIMG_`、`Screenrecord`、`Screen Recording`、`录屏`、纯日期时间如 `2019.12.31 跨年`、`20250812_193000`）→ OTHER，**不联网**。本机源里 `DCIM/`、`Screenshots/`、`Movies/screenrecord/` 下的视频也是 OTHER。
   - 其余 → UNKNOWN：片名「像片名」（含汉字/假名/韩文，或者两个以上拉丁单词）时按电影去 TMDB 搜，把握 ≥ 0.85 才算电影，否则进「其他视频」；不像片名的直接进「其他视频」。

### 测试表（必须全部写成单元测试，表驱动）

| # | 路径 / 文件名 | 期望 |
|---|---|---|
| 1 | `流浪地球2.The.Wandering.Earth.II.2023.2160p.WEB-DL.H265.DDP5.1-GROUP.mkv` | MOVIE，title `流浪地球2`，alt `The Wandering Earth II`，2023，height 2160 |
| 2 | `【字幕组】[漫长的季节][第05集][1080P].mp4` | EPISODE，`漫长的季节`，S1E5 |
| 3 | `[FOG] 雾中 第03话 (1080p).mkv` | EPISODE，`雾中`，S1E3 |
| 4 | `[SomeSubs][远山][05][1080p][CHS].mp4` | EPISODE，`远山`，S1E5 |
| 5 | `[SomeSubs] 远山 - 05 [1080p].mkv` | EPISODE，`远山`，S1E5 |
| 6 | `Tide.Table.S02E05.1080p.WEB.mkv` | EPISODE，`Tide Table`，S2E5 |
| 7 | `The.Long.Season.S01E01-E02.2160p.mkv` | EPISODE，`The Long Season`，S1E1，episodeEnd 2 |
| 8 | `三体 第一季 第12集 4K.mp4` | EPISODE，`三体`，S1E12 |
| 9 | `狂飙.EP08.2023.4K.WEB-DL.mp4` | EPISODE，`狂飙`，S1E8，year 2023 |
| 10 | `长安十二时辰.Ep.24.mp4` | EPISODE，`长安十二时辰`，S1E24（片名里的「十二」不是集号） |
| 11 | `某剧 第05話.mkv` | EPISODE，`某剧`，S1E5 |
| 12 | `My Show 1x05.mkv` | EPISODE，`My Show`，S1E5 |
| 13 | `Movie.Name.1920x1080.mkv` | 不是剧集；MOVIE，`Movie Name` |
| 14 | `Some.Show.S00E03.mkv` | EPISODE，第 0 季第 3 集 |
| 15 | `剧集/潮汐表/第二季/EP05.mkv` | EPISODE，`潮汐表`，S2E5 |
| 16 | `剧集/潮汐表/Season 1/05.mkv` | EPISODE，`潮汐表`，S1E5 |
| 17 | `剧集/某剧/Specials/01.mkv` | EPISODE，`某剧`，S0E1 |
| 18 | `电影/雾港 (2025)/雾港.mkv` | MOVIE，`雾港`，2025（年份来自文件夹） |
| 19 | `电影/雾港 (2025)/movie.mkv` | MOVIE，`雾港`，2025 |
| 20 | `2001.A.Space.Odyssey.1968.1080p.BluRay.x264.mkv` | MOVIE，`2001 A Space Odyssey`，1968 |
| 21 | `1917.2019.2160p.UHD.BluRay.mkv` | MOVIE，`1917`，2019 |
| 22 | `Movie.Name.2019.Extended.Cut.1080p.mkv` | MOVIE，`Movie Name`，2019，edition Extended |
| 23 | `流浪地球２（２０２３）.mkv` | MOVIE，`流浪地球2`，2023（全角） |
| 24 | `让子弹飞.mkv` | UNKNOWN，`让子弹飞`，像片名 |
| 25 | `雾港.Wu.Gang.2160p.UHD.BluRay.x265-FOG.mkv` | MOVIE，`雾港`，alt `Wu Gang`，无年份 |
| 26 | `老电影/未命名/CD2.avi` | UNKNOWN，不像片名，part 2 |
| 27 | `VID_20250812_1930.mp4` | OTHER |
| 28 | `2019.12.31 跨年.mov` | OTHER |
| 29 | `Lecture 07 - Fourier.mp4` | UNKNOWN，像片名（之后搜不到才进其他视频；搜索那一步不在解析器里测） |
| 30 | `Extras/Behind the Scenes.mkv`、`movie-trailer.mkv`、`sample.mkv` | 跳过 |
| 31 | `繁花-01.mp4` | EPISODE，`繁花`，S1E1 |
| 32 | `甄嬛传 01.mp4`、`甄嬛传.01.mp4`、`甄嬛传 01 1080p.mp4`、`甄嬛传 2011 01.mp4`、`甄嬛传 (2011)/甄嬛传 01..03`、`甄嬛传 1..4` | 满足补零 ≥2 或不补零 ≥4 且最小号 ≤2 升格剧集；不误升 `碟中谍 4/5/6`、`流浪地球 1/2`、`无间道 1/2/3`、`雾港 (2025)/雾港 1/2` |
| 33 | `电影/雾港 (2025)/1.mkv` | MOVIE，`雾港`，2025（父文件夹带年份，纯数字不按集号算并退回文件夹名） |
| 34 | `Spider-Man (2002).mkv`、`WALL-E (2008).mkv`、`X-Men [1080p].mkv` | MOVIE，保留连字符片名 |
| 35 | `[漫长的季节][05][1080P][GB_MP4].mp4`、`[桜都字幕组][Kimetsu no Yaiba][鬼灭之刃][01].mkv` | EPISODE，`漫长的季节` S1E5；`鬼灭之刃`（alt `Kimetsu no Yaiba`）S1E1 |
| 36 | `[字幕组][重案六组][05].mkv`、`[Sub][Strawberry Panic][05].mkv` | EPISODE，`重案六组` S1E5；`Strawberry Panic` S1E5 |
| 37 | `Harry.Potter.and.the.Deathly.Hallows.Part.2.2011.1080p.mkv` | MOVIE，`Harry Potter and the Deathly Hallows Part 2`，2011（不误拆 Part 2） |
| 38 | `电影/让子弹飞 (2010)/CD1.avi` | MOVIE，`让子弹飞`，2010，part 1 |
| 39 | `阳光电影dygod.org.流浪地球.2019.HD1080P.国语中英双字.mp4`、`[电影天堂www.dy2018.com]流浪地球BD国语中英双字.mp4` | MOVIE，`流浪地球`，去站名域名噪音 |

解析器另加：随机文件名模糊测试（不崩溃、不超时，单个文件名 < 1 ms）。

## 片子旁边的资料（`NfoProvider`）

- **找哪些文件**（同一个文件夹，名字比较时忽略大小写）：
  - 电影：`<视频名>.nfo`，没有时 `movie.nfo`（只在这个文件夹里只有一个正片，或全为同一部电影的多版本/分段如 `CD1`/`CD2` 时用）；海报 `<视频名>-poster`、`poster`、`folder`、`cover`、`<视频名>`；背景 `<视频名>-fanart`、`fanart`、`backdrop`。图片认 `.jpg` `.jpeg` `.png` `.webp`。
  - 剧：剧文件夹的 `tvshow.nfo`、`poster`、`fanart`；季海报 `season01-poster`（在剧文件夹）或季文件夹里的 `poster` / `folder`；`season-specials-poster` 是第 0 季；每集 `<视频名>.nfo`（`<episodedetails>`）、`<视频名>-thumb`。
- **解析**：XML，用 `XmlPullParser` 或 jsoup 的 XML 模式；**关掉 DTD 和外部实体**；单个文件上限 1 MB，超了跳过。编码：先 UTF-8（去 BOM），解码出错再试 GB18030。字段：`title`、`originaltitle`、`year`、`premiered` / `aired`、`plot` / `outline`、`runtime`、`rating` 或 `ratings/rating[@name=themoviedb]/value`、`uniqueid[@type=tmdb|imdb|tvdb]`、旧写法 `tmdbid` / `imdbid` / `id`、`genre`、`actor/name|role|order`、`director`、`season`、`episode`。只有一行网址的 `.nfo`（`https://www.themoviedb.org/movie/12345`、`imdb.com/title/tt…`）从网址取编号。
- **不下载 `.nfo` 里的远程图片地址**（`<thumb>` 里的 URL）：图片只用片子旁边的文件，或者按编号向 TMDB 要。
- **优先级**：`.nfo` 里有的字段用 `.nfo` 的；有编号时把握算 1，缺的图、演员、集标题再按编号向 TMDB 补。没编号但有片名和年份，按片名年份去 TMDB 搜（`.nfo` 的片名代替文件名）。
- **本机源**：读旁边的文件要「所有文件访问权限」（`MANAGE_EXTERNAL_STORAGE` 已声明）。没给权限时跳过这一步，设置 › 资料来源 的「片子旁边的资料」副标题写「需要允许访问所有文件」，点了去系统授权页（画稿没画，按 §0 的原则补，并在回报里列出）。
- **WebDAV**：`PROPFIND_BODY` 加 `getlastmodified`、`getetag`；给整理用的列目录要**保留** `.nfo` 和图片（新开一个方法或参数，不改现在给媒体库用的 `list()` 的结果，免得媒体库里冒出 `.nfo`）。`.nfo` 用 GET 读，带 `Range: bytes=0-1048575`。
- 开关「片子旁边的资料」关掉时，之后的整理跳过这一步；已经整理出来的不动，等「重新整理」。

## TMDB（`TmdbProvider`）

### 密钥（安全，硬性）

- **内置密钥只在构建时注入，任何时候都不进仓库**：`player/app/build.gradle` 按顺序取 `player/keystore.properties`（即 `rootProject.file('keystore.properties')`，和签名配置同一个文件）的 `tmdbApiKey`、`player/local.properties` 的 `tmdb.apiKey`、环境变量 `TMDB_API_KEY`，都没有就是空串；用现成的 `javaString(...)` 写进 `BuildConfig.TMDB_API_KEY`。`player/keystore.properties.example` 只加一行空的 `tmdbApiKey=`。不要在代码、测试、文档、提交说明、日志、回报里写任何真实密钥；测试用明显是假的值（例如 `test-tmdb-key-not-real`）。
- 密钥是空串时：不发任何 TMDB 请求，整个应用按「离线」走（文件名 + 生成的海报 + 片子旁边的资料）。TMDB 页的连接一行写「这个版本没有内置密钥，可以填自己的」（新文案，进 strings，回报里列出）。
- 用户自己的密钥：经手机扫码输入（`PhoneInputSheet`），用 `AndroidKeystoreSecretBox` 加密后存；界面只显示「已填 · 尾号 xxxx」（最后 4 位）；清空回到内置的。`PhoneInputServer` 收到的这个值不得进日志。
- 两种密钥都支持：以 `eyJ` 开头的按 v4 读取令牌，放 `Authorization: Bearer`；否则按 v3 key，放查询参数 `api_key`。
- **日志**：任何包含请求地址、异常信息、响应体的日志，先过 `PluginLogger.redact(text, knownSecrets = listOf(内置密钥, 用户密钥))`（或者同一套逻辑的共用函数，不另写一份）；不打 OkHttp 的请求日志。诊断日志导出前同样过一遍。加一个测试：用假密钥让请求失败、超时、401、抛异常，抓所有日志输出，断言里面没有这个假密钥。
- 自定义接口地址会收到密钥：只接受 `https://`，局域网私有地址（`10/8`、`172.16/12`、`192.168/16`、`.local`）才允许 `http://`。

### 地址、探测和退避

- 接口地址按顺序试：用户填的（有的话）→ `https://api.tmdb.org` → `https://api.themoviedb.org`。图片地址：用户填的，否则 `https://image.tmdb.org`。
- 探测：`GET {base}/3/configuration`，连接超时 5 s，读超时 10 s。200 → 能用，记下这个地址和时间（SharedPreferences，24 小时内不再探测）；401 → 密钥用不了（不再试别的地址，状态 `KEY_REJECTED`）；网络错误、超时、5xx → 试下一个地址；都不行 → `UNREACHABLE`。
- 什么时候探测：第一次需要 TMDB 时（不是 App 一启动就探）、网络变化（`ConnectivityManager.NetworkCallback`）、用户点「重试」、记下的地址过了 24 小时。
- 退避：连续失败按 1 min、5 min、30 min、2 h，之后每 6 h；网络变化或点「重试」清零。正在退避时，需要 TMDB 的文件记成 `PENDING`，探测成功后自动继续，不需要用户做什么。
- 用户填的地址：保存前先探测一次，不通就不保存，原地说「这个地址不是 TMDB 接口」（画稿 `settings.html#proxy` 的注释）。
- 状态用一个 `StateFlow<TmdbStatus>`（`Ok(base)` / `KeyMissing` / `KeyRejected` / `Unreachable(nextRetryAt, triedBases)`），设置页和媒体库的「资料拿不到」都读它。

### 请求

| 用途 | 接口 |
|---|---|
| 搜电影 | `/3/search/movie?query=&year=&language=&include_adult=false` |
| 搜剧 | `/3/search/tv?query=&first_air_date_year=&language=&include_adult=false` |
| 电影详情 | `/3/movie/{id}?append_to_response=credits,images&include_image_language=zh,en,null&language=` |
| 剧详情 | `/3/tv/{id}?append_to_response=credits,images,external_ids&include_image_language=zh,en,null&language=` |
| 一季 | `/3/tv/{id}/season/{n}?language=` |
| IMDb 换 TMDB | `/3/find/{imdb}?external_source=imdb_id` |
| 探测 | `/3/configuration` |

- **限速**：全局令牌桶每秒 4 个请求，同时最多 2 个；429 按 `Retry-After`（最多 60 s）等，然后把速率降一半，10 分钟后恢复；5xx 等 2 s 重试一次。
- **语言**：设置里「资料语言」是简体中文时用 `zh-CN`，English 时用 `en-US`；出厂跟随系统（中文系统 `zh-CN`，其余 `en-US`）。`zh-CN` 拿回来的简介为空，或者片名 / 集名是 TMDB 自动生成的占位（`第 5 集`、`Episode 5`），再用 `en-US` 要一次，只补空着的字段。
- **评分**：`vote_average` 一位小数；`vote_count < 20` 时不显示评分（存，但界面不画）。
- **同一轮整理里**，同一个（规整后的片名，年份，类型）只搜一次；一部剧的所有集共用一次剧搜索和每季一次季请求。
- **多久刷新**：电影资料 30 天；还在播的剧（`status` 是 Returning Series / In Production）7 天，用来拿新季、新集标题；已完结的剧 30 天。刷新只在整理时顺便做，不单独起任务。

### 打分（把握）

`MatchScorer`，纯函数，单测：

- 片名相似度：规整（转小写、去标点和空格、全角转半角）后和候选的 `title` / `original_title`（剧是 `name` / `original_name`）比，`title` 和 `altTitle` 各比一次取高的。完全一样 1.0；一个包含另一个且长度比 ≥ 0.8 时 0.9；否则 1 − 编辑距离 ÷ 较长的长度。
- 年份：一样不扣；差 1 年扣 0.05；差更多扣 0.3；文件没有年份扣 0.05。
- **有歧义**：文件没有年份，而候选里片名完全一样的不止一部（例如两部《雾港》）→ 最高 0.75。
- 门限：≥ 0.85 直接认；0.6–0.85 认，但详情页说「不太有把握」；< 0.6 算没认出（UNMATCHED）。
- 用户改的、`.nfo` 里有编号的：1.0。
- 测试至少覆盖：完全一致、差 1 年、无年份唯一、无年份同名两部、中文名对英文结果（用 alt 命中）、翻拍（同名不同年）、只有原名一致。

## 资料插件（插件协议加 `metadata` 能力）

协议 §4.2 加一行，`docs/specs/plugin-protocol.md` 同步写清楚：

```
metadata:
  matchMetadata(ctx, { query, year?, kind: 'movie'|'series', language }): MetaCandidate[]   // 最多 10 个
  metadataDetail(ctx, { id, kind, language }): MetaDetail

interface MetaCandidate { id: string, kind: 'movie'|'series', title: string, originalTitle?: string,
                          year?: number, overview?: string, poster?: Image,
                          ids?: { tmdb?: string, imdb?: string, douban?: string } }
interface MetaDetail extends MetaCandidate {
  backdrop?: Image, rating?: { value: number, source: string }, genres?: string[], runtimeMin?: number,
  people?: { name: string, role?: string, job?: string, image?: Image }[],
  seasons?: { season: number, name?: string, poster?: Image,
              episodes: { episode: number, name?: string, overview?: string, still?: Image, airDate?: string }[] }[] }
```

- 顺序：片子旁边的资料 → TMDB → 资料插件（按 设置 › 资料来源 › 资料插件 里的顺序）。TMDB 认出且把握 ≥ 0.85 时不问插件；TMDB 连不上或没认出时问插件。
- 插件给了 `ids.tmdb` 时，作品的键用 `tmdb:`，和 TMDB 认出的合并；没有时用 `meta:<pluginId>:…`。
- 插件的图片地址只能是它 `permissions.hosts` 里的主机（沿用运行时已有的检查）。每次调用超时 10 s；一个插件失败、超时不影响整理继续。
- 「认错了，改一下」的搜索同时问 TMDB 和资料插件，TMDB 的排前面。
- 豆瓣不内置；这一轮只做能力和宿主侧，`plugins/reference` 加一组固定数据的 `metadata` 实现供一致性测试。`tools/plugin-kit` 的 `check` 对声明了 `metadata` 的插件做基本校验。
- 以后可以让 Mac 上的 depth3d Host 代问 TMDB（头显连不上、Mac 能连上时），这一轮不做，接口不为它预留东西。

## 图片

- 海报、背景图、头像、集截图都走 `Artworks`，但单独一个磁盘目录 `cacheDir/meta-art/`，总量上限 400 MB，超了按最近使用删到 300 MB（启动时和每轮整理结束时检查）。键：TMDB 图片用路径 + 尺寸（换图片地址不失效）；片子旁边的图片用 `sourceId + 路径 + etag/修改时间`。
- 尺寸：海报 `w342`（行、网格、认错了改一下的候选都用它）；背景 `w1280`；头像 `w185`；集截图 `w300`。
- 什么时候下载：整理时**只预取海报**（每部约 30 KB）；背景、头像、集截图到显示时再下。
- 图片地址连不上和接口一样退避；下载不到就一直显示生成的海报，下次显示时再试。
- 界面：真海报到了用 240 ms 交叉淡入换掉生成的海报（§3.10.4、§5.6），卡片不改大小。

## 整理队列（`LibraryScanner`）

- 一个应用级单例，用协程，不用 WorkManager（头显上 App 在前台时才整理）：`CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))`。解析、打分这类计算在 `Dispatchers.Default` 上，最多 1 个。
- **触发**：
  - 加一个源 → 整理全部。
  - `WallActivity` 回到前台，且这个源距上次整理成功超过 6 小时 → 增量：只处理新出现、修改时间或大小或 ETag 变了的文件，以及消失的文件。
  - 源设置页「重新整理」→ 全部重来，但 `locked` 的行只刷新资料，不改对应关系。
  - 网络恢复、TMDB 探测成功 → 只处理 `PENDING` 的文件，不重新列目录。
- **播放时暂停**：`LocalPlayerXR`、电脑串流、投屏播放的 Activity 在 `onResume` / `onPause` 调 `LibraryScanner.setPlaybackActive(true/false)`（`@JvmStatic`，Java 能调）。暂停是协作式的：每个文件处理完检查一次，在途的单个请求允许做完（≤ 10 s），之后不再开始新的工作。退出播放后继续。
- **发热和电量**：API 29+ 用 `PowerManager.currentThermalStatus`，≥ `THERMAL_STATUS_MODERATE` 时暂停，降回去再继续；电量 < 15% 且没在充电时暂停下载图片（列目录和解析照做）。
- **上限**：每个源一次最多 20,000 个视频文件，目录深度最多 8 层；超过的不整理，在回报里写测得的时间和内存。单个文件夹列目录超时 15 s；失败的文件夹跳过，不当作「文件都没了」。
- **写库**：按文件夹批量，每 50 行一个事务。不要一次把整个源的文件读进内存。
- **进度**：`StateFlow<Map<sourceId, ScanProgress(done, total, running)>>`；`total` 是目前发现的视频文件数（会涨）。界面上的「正在整理 Google Drive · 312 / 1,204」读它。整理完不提示。
- **取消**：删源、关掉 App 时取消这个源的整理；取消后已经写进库的保留，下次增量接着做。
- 一个源可以单独失败（连不上、要登录）；不影响别的源，也不让它已经整理好的片子消失。

## 「接下来看」（`UpNextResolver`）

- 输入：`watch_progress`、片库、`title_prefs.upNextDismissedAt`，以及插件源（Jellyfin 等没进片库的）现有的继续观看数据。
- 规则照 §3.11.2：
  - 没看完：沿用 `WatchProgress.resumable`。
  - 在追的剧：60 天内看完过一集（看完 = 看过 ≥ 30 s 且剩下 < max(60 s, 5%)），按（季，集）顺序的下一集在片库里有、且没看完 → 放下一集；跨季接下一季第 1 集；第 0 季不参与「下一集」。
  - 一部作品一张卡；有没看完的集优先放那一集。
  - `upNextDismissedAt` 之后这部作品又有了新进度，才回来。
  - 最多 20 张，按最近一次进度更新时间倒序。
- 片库里的条目和插件源的条目放进同一行，按时间合并；同一个文件不能出现两次。现有 `ContinueWatchingResolver` 的「已显示的不在射线下移动」那套规则保留，别回退。
- 纯逻辑，单测：边界（30 s、60 s、5%）、跨季、第 0 季、60 天边界、拿掉后又看、同一部剧几个源都有进度。

## 界面（`local/wall/`）

所有文字进 `strings` 资源，按现有资源文件的语言做法补齐；不出现「刮削」。列表 key 用 `titleKey`（其他视频用 `sourceId/itemId`），先去重。

- **首页 `HomeScreen.kt`**：§3.1 全部状态。行的列表来自 `home_rows`（顺序、开关）；合并的行读 Room；播放源自己的行沿用现在的现拉逻辑。英雄区是「接下来看」的第一个。行的悬停缓冲照 §3.11.4 和 §7。最后是「编辑首页」按钮，进 设置 › 首页。
- **媒体库 `LibraryScreen.kt`**：四个标签 电影 / 剧集 / 其他视频 / 按播放源（「按播放源」就是现在的媒体库，行为不变）；记住上次的标签；「全部播放源 ▾」筛选和「最近添加 ▾」排序（最近添加 / 名称 / 年份 / 评分）；「资料拿不到」一行（读 `TmdbStatus` 和 `PENDING` 数量）；整理进度一句。网格 `LazyVerticalGrid(GridCells.Fixed(6))`，其他视频 4 列 16:9。
- **生成的海报**：`Components.kt` 里一个 `GeneratedPoster(title, year, titleKey, aspect)`，照 §3.10.4 和 §5.1 的 8 个底色在 Compose 里画，不生成图片文件；颜色 = `TINTS[floorMod(titleKey.hashCode(), 8)]`（其他视频用 `sourceId/itemId` 的哈希）。`ArtBox` 在没有图、图还没到、图下载失败时都显示它。演员没照片时同样的底色画圆加首字。
- **电影详情 `DetailScreen.kt`**：读片库。版本块、「选版本」弹层（连不上的源写红字、不能选；选了写 `title_prefs.preferredFile`）、评分、「…」菜单（标记已看 / 未看、从「接下来看」移除、认错了改一下）、往下看的演员与信息（「资料」一行写来源）、「可能认错」一行、「这个版本不能播」时给另一个能用的版本。默认版本按 §3.10.2 的顺序选；换版本时时长相差 < 2% 带上当前时间。插件源的详情（没进片库的）保持现在的做法。
- **剧集详情**：季标签和「有 6 / 10 集」（分母来自 TMDB 的 `episodeCount`，没有就不写分母）；只列出手上有的集；集标题和截图来自 `title_episodes`，没有用截帧和「第 5 集」；「来源」按钮和弹层（多于一个源时才有），写 `title_prefs.preferredSourceId`。
- **认错了，改一下**：新文件 `FixMatchSheet.kt`，§3.10.5 的 6 个状态 + 「不是影视」。数字键盘按编号找（停手 1 s 自动查）；改完 5 s 内可撤销（撤销恢复改之前所有被改的行，包括「都改」改的那些）；改完 `locked = true`、`matchSource = USER`、`confidence = 1`。「一起改」的范围：原来认成同一个 `titleKey`、在同一个播放源里、没上锁的其他文件。改的是库里的对应关系，**不写 `.nfo`、不动文件**。
- **设置 `SettingsScreen.kt`**：`SettingsCategory` 在 SOURCES 后面加 METADATA（资料来源）和 HOME（首页），左栏可滚动。资料来源页、TMDB 子页、没认出的列表（`matchState` 是 UNMATCHED 或 OTHER、且不是用户标的「不是影视」）、首页页（开关 + 上下箭头 + 底部固定的移动栏 + 恢复默认）。关于页加「影片资料」一行，点进去是 TMDB 的标志和署名（标志用 TMDB 官方提供的图，按它的品牌规定放，比我们自己的标志小）。
- **搜索**：不改（§3.9.1 第 3 条）。

## 分阶段（每段单独提交、单独可合并，合并后 App 照常能用）

### P1 解析器、`.nfo` 解析、打分、片库表
- `FileNameParser`、`NfoParser`、`MatchScorer`，全是纯 Kotlin。
- Room 实体、DAO、`MIGRATION_3_4`、`4.json`。
- 测试：上面的解析测试表、模糊测试、`.nfo` 解析（正常、只有网址、GB18030、BOM、畸形、超大、带 DTD 和外部实体）、打分、迁移（3 → 4 后 `watch_progress` 和插件表的数据一行不少，用 `MigrationTestHelper`）。
- 这一段没有界面变化。

### P2 整理队列（本机 + WebDAV + 片子旁边的资料，不联网）
- `LibraryScanner`、WebDAV 列目录加字段和保留旁边的文件、本机文件夹的遍历、播放时暂停、发热暂停、进度、增量、文件消失的规则。
- 没有 TMDB 时，认出的只靠 `.nfo`，其余是 `PENDING` 或 UNMATCHED / OTHER。
- 测试：MockWebServer 模拟 WebDAV（多层文件夹、季文件夹、旁边的 `.nfo` 和图片、某个文件夹 500、超时、ETag 变化、文件删除）；增量只处理变了的；列目录失败不删行；播放时暂停后不再发请求；取消。
- 这一段没有界面变化（整理在后台跑，但没有入口显示结果）。

### P3 TMDB
- 构建时注入密钥、`TmdbProvider`、探测和退避、地址和图片地址、语言回退、限速、`meta-art` 图片缓存、`TmdbStatus`。
- 设置 › 资料来源（除「资料插件」行和「整理进度」的子页）、TMDB 子页、手机填地址和密钥、关于 › 影片资料。
- 测试：MockWebServer 模拟 TMDB（两个官方地址一个不通、都不通、401、429 带 Retry-After、5xx、语言回退、占位集名）；退避时间表；空密钥时不发任何请求；**假密钥不出现在任何日志里**；自定义地址只收 https（局域网例外）；用户密钥经 `SecretBox` 往返。

### P4 合并的片库界面
- 媒体库四个标签、筛选和排序、生成的海报、电影和剧集详情读片库（版本、来源、演员、信息、可能认错）、「资料拿不到」、整理进度一句。
- 字幕/音轨详情块：当前 `library_files`（v4）不落盘探测轨道列表，详情页也不在打开时解析媒体容器；P4 将字幕/音轨块展示为不可聚焦的说明块（有上次播放记住的选择时标注「已记住上次选择」，否则提示「开播后在调色板选」），完整预播轨道列表选择推迟到后续接入轨道探测缓存时补齐（播放中在快速调色板正常切换）。
- 分页增量刷新：已删除条目的移除只经数据库批量键存在性查询确认，不靠窗口切片偏移推断；原位替换（如 `file:` 迁移为 `tmdb:` 或海报/片名更新）在未悬停时立即生效、悬停时按 §3.11.4 暂缓；按名称/年份/评分排序滚到中段时，在已加载区间前方新插入的片子回到顶部或重进标签页后可见（当前分页仍可正常翻到末尾）。
- 测试：版本默认顺序（上次播放 → 源顺序 → 分辨率）、2% 规则、剧的首选源补缺集、同一集多个文件取最高分辨率；Robolectric 下的 Compose 测试：网格不出现重复 key、生成的海报颜色稳定、源连不上时它的片子仍在。

### P5 认错了，改一下
- `FixMatchSheet`、没认出的列表、上锁、撤销、「一起改」、改集数、「不是影视」、键变了时 `title_prefs` 的合并。
- 弹层交互补充说明：在 `fixmatch.html` 基础上，搜索弹层在输入框旁保留显式「搜索」与「手机输入」按钮（支持头显键盘与手机扫码输入，手机页预填当前搜索词），剧集文件时底栏提供「改集数」快捷入口；按编号弹层保留面板 3×4 数字键盘（`1–9`、`⌫`、`0`、`清空`）及底部「取消」按钮。
- 测试：改完重新整理不会改回去；撤销恢复所有被改的行（含目标作品元数据/人员/季集，仅回滚映射字段不抹除期间扫描事实）；「一起改」不碰上锁的和别的源的；改到已有的集变成它的另一个版本；进度不丢。

### P6 首页
- `home_rows`、`UpNextResolver`、合并的行（§3.11.1 的内容、排序、上限）、收藏（本地 + 有 `favorites` 能力的插件同步调 `setFavorite`，失败不影响本地）、设置 › 首页（开关、拿起来 + 上移下移、恢复默认）、「编辑首页」、悬停缓冲、新源的行加到最后。
- 变更说明：本机视频与 WebDAV 源进入合并片库后，不再在首页单独展示各自的「按目录/货架」行（改由首页合并行与「媒体库 › 按播放源」浏览）；第三方插件源（如 Jellyfin）保留自有货架行并可在设置 › 首页开关/排序。
- 测试：`UpNextResolver` 全部边界；行的顺序和开关持久化；空行不显示；悬停时不换内容、离开后一次换上（逻辑层测）；同一行里不重复。

### P7 资料插件（`metadata` 能力）
- 协议文档、运行时、宿主侧调用和超时、设置 › 资料来源 › 资料插件（排序、关掉）、认错了改一下里的插件结果、`plugins/reference` 的固定数据、`tools/plugin-kit check`。
- 测试：插件失败 / 超时 / 返回畸形数据不影响整理；带 `ids.tmdb` 的和 TMDB 合并；图片主机白名单。

### P8（可选，先回报再做）插件进合并的片库（`library` 能力 + `ids`）
- 协议加 `library` 能力：`libraryScan(ctx, { cursor? }): Page<LibraryEntry>`（条目带 `path?`、`sizeBytes?`、`modifiedAt?`、`etag?`、`durationMs?`、`height?`、`ids?`），可选 `readFile(ctx, { path, maxBytes })` 给 SMB 这类读旁边的 `.nfo` 和图片；`Item` 加可选的 `ids?: { tmdb?, imdb?, tvdb? }`。
- Jellyfin 插件用它的 ProviderIds 填 `ids`，不重新整理；SMB 插件按路径走和 WebDAV 一样的解析。
- 这是协议变更，要协调方确认后再做；不做时这些源只出现在自己的行和「按播放源」里。

## 不做

- 不内置豆瓣；不做 Mac Host 代问 TMDB。
- 不写 `.nfo`、不改文件名、不移动文件。
- 不拼接分段文件（CD1 / CD2 是同一部作品的两个文件，版本列表里写「第 1 段」「第 2 段」）。
- 不做合集（系列电影）、不做「缺的集」占位、不做预告片。
- 不改搜索（仍按播放源分行，§3.9）。
- 不按片名加年份合并。

## 硬性约束

- **密钥**：见「密钥」一节。仓库、日志、测试、提交说明、回报里都不能有真实密钥；合并前 `git log -p` 自查一遍。
- **播放不受影响**：播放时整理不发起新的网络请求和磁盘批量写；在回报里给出「播放中整理没有工作」的证据（测试或日志）。
- **离线可用**：TMDB 连不上、密钥为空、源掉线时，片库照常显示已经有的东西；没有任何一屏因为这些变成空白或报错页。
- **不丢东西**：列目录失败不删行；迁移不丢进度和插件数据；用户改过的不被自动整理改回去。
- **射线下不动**：行和网格的更新规则照 §3.11.4；已显示的卡片不在射线下换位置。
- 遵守 `docs/specs/00-quality-bar.md`（加载、空、出错、无网络四种状态；文案进资源；日志前缀；生命周期）。

## 测试与验收

- 上面每一段点名的单元测试都要有；纯逻辑（解析、`.nfo`、打分、退避、`UpNextResolver`、版本选择、首页行）不依赖 Android 也能跑的放 JVM 测试。
- App 现有测试全部通过，连续跑两遍；`./gradlew :app:assembleNonRootDebug` 通过，没有新增警告。
- 验收（每段做完对照，逐条写实际状态）：
  1. 解析测试表 30 条全过。
  2. 一个有 3 个版本（两个源）的电影在电影网格里只有一张卡；详情页「版本 · 3 个」；换版本后再进来还是它；进度按文件记。
  3. 没有年份的《雾港》（TMDB 里两部同名）被认成其中一部，详情页说「不太有把握」；改成另一部后 5 s 内能撤销；重新整理不改回去。
  4. 断网时加一个 WebDAV 源：片子以文件名和生成的海报出现；媒体库顶上一行红字；联网后自动补上海报，不需要操作。
  5. 密钥为空的构建：没有任何 TMDB 请求，片子旁边有 `.nfo` 的照样有资料。
  6. 看完一集剧，回到首页，「接下来看」第一张是下一集，贴「下一集」标签，点了直接播。
  7. 设置 › 首页 把「收藏」移到第 2 行、关掉「最近添加」，回首页立即生效，重启后保持。
  8. 播放时开着一个 2,000 个文件的整理：播放期间没有整理的网络请求；退出播放后继续。
- 回报里给出测得的：2,000 个文件的 WebDAV 源从加上到整理完的时间（MockWebServer 模拟延迟 30 ms 和真实局域网各一次，后者没条件就写没测）、峰值内存、`meta-art` 占用。

## 规则

- 可改：`player/`、`plugins/reference/`、`tools/plugin-kit/`（只为 `metadata` 校验）、`docs/specs/plugin-protocol.md`（P7，P8 先回报）、`README.md`（第三方组件表、TMDB 署名、构建时如何提供密钥）。不改 `design-opus/`、`host/`、`plugins/jellyfin/`（P8 除外，且要先确认）。
- 不碰 adb 和头显，不安装 APK，不 push。
- 按 P1 → P7 的顺序做，每段构建和测试通过后提交（英文说明）。P1 做完先停下来回报一次（数据模型和解析规则定了以后改代价大），收到继续的指示后再往下做。P8 只在明确要求时做。
- 回报用中文：每段改了哪些文件、关键决定、规范里做不到或有矛盾的条目、新加的文案、测试数量和两遍的实际结果、测得的数据、需要头显验证的清单（ux-spec §8 #48–#55 里和本任务有关的）。逐条写实际状态，不要写「全部完成」这类总括。
