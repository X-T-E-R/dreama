# 头显平台与型号

状态：已实现。PICO 平台和 PICO 4 型号已填齐，并有测试钉住；其他 PICO 型号和 Quest 只搬了现有代码本来就认得的部分，标为未测。

## 目标

到现在为止，代码里有两类「这是哪台头显」的判断，散在各处：

- 一个 `isXr2Gen1Headset()`，决定默认帧率、深度频率、房间档、房间贴图和深度计算路线；
- 一批写死的厂商名字：权限、系统特性、启动类别、手柄的 vendor id、`isHeadset()` 的厂商兜底。

现在改成两层：**平台**（厂商：PICO、Meta Quest，以后的其他家）和平台下的**型号**（PICO 4、Quest 2……），每个型号指向一份**档位**（profile）。加一个平台或型号，是加一个实现、加一行注册，不是去各处找 `if (pico)`。

PICO 4 上的行为一个字节都不变：每个默认值、每条分支都和改之前一样，测试按改之前的字面值钉住。

## 结构（`player/app/src/main/java/com/limelight/headset/`）

| 类 | 管什么 |
|---|---|
| `DeviceIdentity` | Build 的 MANUFACTURER / BRAND / MODEL / DEVICE 四个字段，null 读成空串。和 `Build` 分开，识别就是纯函数，测试可以随便喂设备。 |
| `HeadsetPlatform` | 一家厂商：名字、`manufacturers()`（认厂商，BRAND 也比对）、有名字的型号、没对上型号时的默认型号，以及这家的系统集成名字：眼动权限、眼动特性、手势权限、「这是头显」的系统特性、特性前缀、启动类别、自家手柄的输入 vendor id、OpenXR runtime 名字里会出现的词。 |
| `HeadsetModel` | 平台下的一个型号：怎么从 `DeviceIdentity` 认出来、跑哪份档位、`tested`（在头显上跑过没有）。 |
| `HeadsetProfile` | 型号起步的数字：默认分辨率、帧率、深度频率；首次启动要不要写入这些默认值；没选过时写入的房间档；房间贴图用哪一套；深度走不走 XR2 Gen 1 的路线。字段都是 `final`。 |
| `PicoPlatform` / `QuestPlatform` / `GenericOpenXrPlatform` | 三个实现。Generic 也是 Android 自己定义的名字（头部追踪、OpenXR 特性，Android XR 的眼动和手势权限）的归属。 |
| `Headsets` | 注册表：`detect(DeviceIdentity)`、`current()`（进程里识别一次后缓存）、`profile()`，以及跨平台拼好的名字数组。 |

### 档位

只有两份，都是改之前就有的数字，没有新发明：

| 档位 | 分辨率 | 帧率 | 深度图/秒 | 首装写入 | 写入房间档 | 房间贴图 | 深度路线 |
|---|---|---|---|---|---|---|---|
| `STANDARD` | 2560x1440 | 90 | 20（`XrShared.DEPTH_RATE_DEFAULT`） | 否 | 不写（xml 默认 standard） | 4096（`""`） | GPU |
| `XR2_GEN1` | 2560x1440 | 72 | 12（`XrShared.DEPTH_RATE_GEN1`） | 是，标记键仍是 `perf_profile_gen1` | `low` | 2048（`"_lo"`） | 串流 CPU int8 256、本地 CPU fp16 512x288，不提供 MiDaS |

没在某台头显上量过的型号共用 `STANDARD`，不借别人的数字。

### 型号和识别

| 平台 | 型号 | 认法 | 档位 | 测过 |
|---|---|---|---|---|
| PICO | PICO 4 | 厂商或品牌是 pico，且 MODEL 以 `A81` 开头或 DEVICE 以 `PICOA81` 开头（不分大小写） | `XR2_GEN1` | 是 |
| PICO | PICO（其他）：Neo 3、4 Ultra 等 | 厂商或品牌是 pico，没对上上面的 | `STANDARD` | 否 |
| Meta Quest | Quest 2 | MODEL 是 `Quest 2` 或 DEVICE 是 `hollywood`，不看厂商 | `XR2_GEN1` | 否 |
| Meta Quest | Quest Pro | MODEL 是 `Quest Pro` 或 DEVICE 是 `seacliff`，不看厂商 | `XR2_GEN1` | 否 |
| Meta Quest | Quest（其他）：3、3S 等 | 厂商或品牌是 oculus / meta | `STANDARD` | 否 |
| Generic OpenXR | Generic OpenXR | 谁都没认领 | `STANDARD` | 否 |

顺序：先按 Quest、PICO 的顺序匹配有名字的型号，再看哪家认领厂商，最后落到 Generic。这和旧的 `isXr2Gen1Headset()` 给出的结果逐个相同（测试里拿旧函数的副本在一组设备组合上逐个比对）。Neo 3 和 4 Ultra 在旧代码里没有任何区分，所以没有单独的型号，跑 PICO 默认的 `STANDARD`，和改之前一样。

**只读 Build，不读 runtime 名字。** 档位要在第一个 Activity 套用 xml 默认值之前就定下来（`MoonlightApplication` 里的首装写入），那时还没有 OpenXR instance。runtime 名字拿到之后（`XrRenderer` 里 session 开始时）只做核对：`Headsets.checkRuntime(runtime)` 在 runtime 指向另一家时往日志写一行 `headset: runtime … looks like …, but this device was detected as …`，说明该给这台设备加型号或厂商名了。

### 拼好的名字

权限、特性这类名字**不随识别结果挑**，而是所有平台的拼在一起（`Headsets.EYE_TRACKING_PERMISSIONS` 等），用的地方照旧按设备实际情况过滤：只申请系统定义为运行时权限的，只报设备声明了的特性。这样认错了设备也照样申请到、找得到它真有的东西。拼接按平台顺序（Quest、PICO、Generic）去重，眼动权限的顺序仍是 Meta、PICO、Android XR，和改之前一样。

## 日志和问题反馈

- 应用日志开头（`FileLog` 每次启动写的头）在 `device …` 之后多一行 `headset PICO / PICO 4, profile xr2-gen1, tested`。
- 首装写入的日志行和以前一字不差（`perf profile: XR2 Gen 1 headset (…), applied …`）。
- 问题反馈的「app and device」一节在 `headset true` 之后多两行：`platform PICO`、`headset model PICO 4, profile xr2-gen1, tested`；runtime 一行照旧。

## 原生侧

这次**没有**加 JNI 结构体。C 里现在没有任何按型号取的值，按型号的数字已经以解析好的参数进到原生侧：深度频率、房间档（从写入的设置读）、深度图尺寸、房间贴图文件列表。C 里也不做厂商或型号识别，只打 runtime 名字和 system 名字。

第一次出现只在 C 里用、又随型号变的值时，再加：一个 `struct` 放进 `xr_shared.h`，在 session 开始时经 JNI 从 `HeadsetProfile` 填一次，C 只读它，不自己识别。现在加就是没人用的接口。

## 热路径

- `Headsets.current()` 识别一次就缓存；档位字段是 `final`，在 session 开始或界面打开时读一次（`SettingsScreen` 用 `remember`）。
- 拼好的名字数组在类加载时建好，申请权限的路上不拼、不分配。
- 每帧的代码不碰这些类。

## 留给运行时查询的（不进档位）

能问 runtime 或解码器的就问，不按型号写死：

- OpenXR 扩展：`XR_BD_controller_interaction`、`XR_FB_hand_tracking_aim`、`XR_FB_composition_layer_settings`、`XR_META_virtual_keyboard`、`XR_FB_display_refresh_rate` 等，在 `xr_session.c` 按 runtime 提供与否开。
- 手柄交互配置：`xr_input.c` 把 khr/simple、oculus/touch、（有 BD 扩展时）bytedance/pico4 和 pico_neo3、眼动、手势的配置全都建议给 runtime，由 runtime 挑。
- 刷新率：`xr_rate` 从 runtime 给的列表里挑。
- 层数、推荐视图尺寸：从 system properties 和 view configuration 读，再和全局上限取小。
- 解码器的名字和 GL 的毛病：`MediaCodecHelper` 按解码器名字判断（上游代码）。
- 权限要不要申请：按系统给的 protection level 过滤。
- 捏合阈值：按实际绑上的手势配置（EXT 还是 FB）取。

## 不能搬或故意不搬的

- **清单（`AndroidManifest.xml`）**：Horizon OS sdk 77、oculus 和 pvr 的 feature 与权限、`pvr.app.type`（2d / vr，这是有两个 Activity 的原因）、`com.oculus.supportedDevices`、`com.oculus.intent.category.VR`。这些是安装时静态读的，运行时代码改不了。改这里要和平台实现一起改。
- **全局保守上限**留在 C 里，对所有头显生效：最多 16 层（`xr_session.c` 把 runtime 报的层数压到规范的 16，Quest 3 报 32 但合成器一帧超过 16 层就整帧丢掉，16 也是 PICO 的上限）、最多 32 个 swapchain（PICO 4 Ultra 超过就失败）、深度对齐显存预算 300 MB、刷新率下限 72 Hz、本地播放深度频率不低于 `DEPTH_RATE_DEFAULT`、从 Quest 3 日志定的切镜阈值。它们是「所有头显里最紧的那个」，按型号放开要先在那台上量过。
- 手柄交互配置在 C 里，按扩展开关，不由平台传：搬过去需要一个新的原生接口，现在没有要按平台变的东西。

## 加一个型号或平台

1. 型号：在对应平台的构造函数里加一个 `HeadsetModel`（认法、档位、`tested = false`），放进 `models`。有量过的数字才新建 `HeadsetProfile`，否则用 `STANDARD`。
2. 平台：新建 `HeadsetPlatform` 子类，填厂商名和这家的系统名字，放进 `Headsets.VENDORS` 和 `ALL`。
3. 在 `HeadsetsTest` 里加识别用例；清单里要加的 feature、权限、类别一起加。
4. 上机后确认日志头的 `headset …` 一行和没有 `headset: runtime … looks like` 的核对行，再把 `tested` 改成 `true`。

## 测试

- `headset/HeadsetsTest`：PICO 4（按型号、按板子、按品牌）、未知 PICO、Quest 3、Quest 2 / Pro、未知设备落到 Generic；PICO 4 和 STANDARD 档位钉到改之前的字面值；和旧 `isXr2Gen1Headset()` 副本的组合比对；厂商兜底、拼好的名字顺序、runtime 核对。
- `preferences/HeadsetSeedPrefsTest`：首装写入的键、值、标记和日志行，已选过的不动，旧 res/fps 键，标记早于房间档的老安装，STANDARD 什么都不写。
- `utils/BugReportTest`：平台和型号两行的位置，没给时不出现。
- 原有测试只把 `true` / `false` 换成 `HeadsetProfile.XR2_GEN1` / `STANDARD`，断言没动。
