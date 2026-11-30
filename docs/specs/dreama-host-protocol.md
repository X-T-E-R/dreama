# Dreama Host 串流约定（v1）

Dreama Host 是 Dreama 自己的 Mac 串流主机：截取 Mac 的一块屏幕和系统声音，用 VideoToolbox 实时编码成 HEVC（不支持时用 H.264），同一帧画面送进 Core ML 上的 Depth Anything V2 Small（Apache-2.0，只用 Small）算深度，视频、深度、声音一起发给头显；头显把手柄或手势射线变成 Mac 上的鼠标和键盘输入发回去。Mac 端不依赖任何第三方串流服务。

头显上原有的电脑串流（GameStream 协议，给 Windows / Linux 电脑用）保持不变，与本约定无关。现有的 depth3d Host（`docs/specs/host-protocol.md`，内置第三方串流引擎）也不受影响；Dreama Host 是独立的程序（`host/mac/`），两者用不同的 mDNS 服务类型和端口，可以并存。

本文是 Mac（`host/mac/`）与头显两端共同遵守的线上约定。约定里的「必须」是规范；标「参考做法」的是建议的实现。所有整数为**大端**，浮点为 IEEE 754 binary32 大端，时间单位为纳秒（字段名另有说明的除外）。

## 目录

- [总体结构](#总体结构)
- [阶段与兼容](#阶段与兼容)
- [身份与发现](#身份与发现)
- [控制通道](#控制通道)
- [配对](#配对)
- [会话](#会话)
- [媒体通道](#媒体通道)
- [视频](#视频)
- [深度](#深度)
- [声音](#声音)
- [输入](#输入)
- [时钟同步](#时钟同步)
- [丢包、重传与关键帧](#丢包重传与关键帧)
- [码率自适应与不排队](#码率自适应与不排队)
- [心跳、超时与结束](#心跳超时与结束)
- [头显的深度回退](#头显的深度回退)
- [安全分析](#安全分析)
- [常量](#常量)
- [测试向量](#测试向量)

## 总体结构

| 通道 | 传输 | 用途 |
|---|---|---|
| 控制通道 | TCP + TLS 1.3（最低 1.2），默认端口 48100 | 握手、配对、开始 / 停止串流、参数、输入、状态、备用时钟同步 |
| 媒体通道 | UDP，每个包 AES-256-GCM 加密认证，Mac 端口在 `STREAM_STARTED` 里给出 | 视频、深度、声音（Mac → 头显）；确认、重传请求、关键帧请求、时钟同步（头显 → Mac） |

选择理由：

- 视频要低延迟、宁丢不等，所以走 UDP，自己分包；局域网 Wi-Fi 的往返通常只有 2–8 ms，丢了的包用 NACK 重传一次就来得及赶上这一帧，比前向纠错简单，也不多占带宽（突发丢包时少量 FEC 也救不回来）。FEC 包类型保留给以后。
- 控制、配对和输入需要可靠、有序，且量很小，走 TCP + TLS，直接得到加密和证书认证。
- 媒体包的密钥由 Mac 每次串流随机生成，经 TLS 发给头显；UDP 上不再做握手。两端都有现成的 AES-GCM（CryptoKit、`javax.crypto`），头显的 XR2 有 AES 硬件指令。

```
Mac：ScreenCaptureKit（屏幕 + 系统声音）
       ├─ 视频帧 ─→ VideoToolbox HEVC / H.264 ─→ 分包 ─┐
       │      └─→ 缩小（VTPixelTransferSession）─→ Core ML DA-V2-S ─→ 量化 + 压缩 ─→ 分包 ─┤
       └─ 声音 ─→ Opus / AAC ─────────────────────────────────────────────┤
                                                       AES-GCM ─→ 限速发送 ─→ UDP
头显：UDP ─→ 解密 ─→ 组帧 / NACK ─→ MediaCodec 解码 ─→ XR 渲染（2D→3D 形变）
                              └─→ 深度（按 frameId 对上那一帧）─→ 原有深度处理流水线
       手柄 / 手势 ─→ 输入消息 ─→ TLS ─→ Mac CGEvent
```

## 阶段与兼容

| 阶段 | 内容 | 本约定中的位置 |
|---|---|---|
| 1（本版） | 视频、声音、输入；Mac 出原始相对深度（kind 0），头显照旧做归一化、时间平滑、台标保护、自动会聚、切镜检测 | 全文 |
| 2 | 深度后处理挪到 Mac，Mac 出已后处理的深度（kind 1），头显只做每只眼的形变；会聚、强度滑杆传给 Mac | `kind=1`、Mac 能力位 8–10、`SET_STREAM_PARAMS` 的 `convergence` / `strength`、控制消息 `0x50–0x5F` |
| 3 | Mac 端插帧；Mac 直接渲染左右并排（SBS）画面 | Mac 能力位 16–17、`START_STREAM` 标志位 4–5、控制消息 `0x60–0x6F`、媒体包类型 `0x30–0x3F` |

兼容规则：

- 主版本号只在不兼容时增加，`HELLO` 时协商。
- 新功能用能力位声明，双方都声明了才启用。
- 已有消息只能在**末尾追加**字段。接收方必须忽略认识的字段之后多出来的字节；短于本版最小长度的消息是协议错误。
- 不认识的控制消息类型、媒体包类型直接跳过，不报错。

## 身份与发现

### 身份

- Mac 第一次运行时生成自签名 X.509 证书（RSA-2048 或 ECDSA P-256）和一个随机 UUID（`hostId`），保存在本机，之后不变。
- 头显使用 App 已有的自签名客户端证书（RSA-2048）。
- 一方的「指纹」是它证书 DER 的 SHA-256（32 字节）；显示和日志里只用前 16 个十六进制字符。

### mDNS

Mac 广播 `_dreama-host._tcp`，端口为控制通道端口，实例名为电脑名。TXT：

| 键 | 值 |
|---|---|
| `v` | 协议主版本，`1` |
| `id` | `hostId`（小写 UUID） |
| `name` | 显示给用户的电脑名 |
| `fp` | Mac 指纹前 16 个十六进制字符（小写），只用于列表去重和提示，不作信任依据 |

头显也允许手动输入地址（端口默认 48100）。mDNS 记录本身不被信任：没配对过的 Mac 要走配对，配对过的 Mac 由证书认证。

## 控制通道

TCP 连接，TLS 1.3 优先（最低 1.2），双方都必须出示证书（Mac 要求客户端证书）。ALPN `dreama-host/1`（头显应当发，Mac 不强制）。TLS 层不做 CA 校验和主机名校验，信任完全由配对决定：

- 已配对：双方都检查对方证书的指纹等于配对时保存的那个，不一致立即断开（头显提示「电脑的身份变了，需要重新配对」）。
- 未配对：TLS 照常完成，但 Mac 只接受 `HELLO`、配对消息、`PING` 和 `BYE`，其他消息一律 `BYE(reason=2)`。

### 分帧

| 字段 | 类型 | 说明 |
|---|---|---|
| `length` | u32 | 后面 `type` + `payload` 的字节数，`1 ≤ length ≤ 65536` |
| `type` | u8 | 消息类型 |
| `payload` | `length − 1` 字节 | |

下文各消息标的「最小 N 字节」都指 `payload`（不含 `length` 和 `type`）。

字符串：u16 字节数 + UTF-8；除 `TEXT` 外最长 256 字节，`TEXT` 最长 4096 字节。字节串（bytes）：u16 字节数 + 内容。

`length` 越界、已知消息短于最小长度、顺序不对（例如未配对时开始串流），都是协议错误：发 `BYE(reason=3)` 后断开。

### 消息类型

| type | 名称 | 方向 |
|---|---|---|
| `0x01` | `HELLO` | 头显 → Mac |
| `0x02` | `HELLO_ACK` | Mac → 头显 |
| `0x08` | `PAIR_START` | 头显 → Mac |
| `0x09` | `PAIR_READY` | Mac → 头显 |
| `0x0A` | `PAIR_COMMIT_C` | 头显 → Mac |
| `0x0B` | `PAIR_COMMIT_H` | Mac → 头显 |
| `0x0C` | `PAIR_REVEAL_C` | 头显 → Mac |
| `0x0D` | `PAIR_REVEAL_H` | Mac → 头显 |
| `0x0E` | `PAIR_DONE` | 头显 → Mac |
| `0x0F` | `PAIR_RESULT` | Mac → 头显 |
| `0x10` | `START_STREAM` | 头显 → Mac |
| `0x11` | `STREAM_STARTED` | Mac → 头显 |
| `0x12` | `STOP_STREAM` | 双向 |
| `0x14` | `SET_STREAM_PARAMS` | 头显 → Mac |
| `0x15` | `REQUEST_KEYFRAME` | 头显 → Mac |
| `0x20` | `PING` | 双向 |
| `0x21` | `PONG` | 双向 |
| `0x30` | `STATUS` | Mac → 头显 |
| `0x40–0x4F` | 输入（见「输入」） | 头显 → Mac |
| `0x50–0x5F` | 阶段 2 保留 | |
| `0x60–0x6F` | 阶段 3 保留 | |
| `0x7F` | `BYE` | 双向 |

### `HELLO`（0x01），最小 14 字节

| 字段 | 类型 | 说明 |
|---|---|---|
| `magic` | u32 | `0x44524D48`（`DRMH`） |
| `versionMin` | u16 | 现为 1 |
| `versionMax` | u16 | 现为 1 |
| `clientCaps` | u32 | 头显能力位 |
| `deviceName` | string | 设备型号，例如 `PICO 4`，只用于 Mac 上的显示；不得含用户名 |

头显能力位：0 = HEVC 解码，1 = H.264 解码，2 = Opus，3 = AAC-LC，4 = AAC-ELD，5 = 接受 kind 0 深度，6 = 接受 kind 1 深度（阶段 2），7 = 能发输入，8 = 接受 SBS 画面（阶段 3）。

### `HELLO_ACK`（0x02），最小 18 字节

| 字段 | 类型 | 说明 |
|---|---|---|
| `magic` | u32 | `0x44524D48` |
| `version` | u16 | 选定的主版本；没有交集时改发 `BYE(reason=1)` |
| `hostCaps` | u32 | Mac 能力位 |
| `paired` | u8 | 1 = 这张客户端证书已配对 |
| `reserved` | u8 | 0 |
| `hostId` | string | 同 TXT 的 `id` |
| `hostName` | string | 电脑名 |
| `hostVersion` | string | Dreama Host 版本号 |

Mac 能力位：0 = HEVC，1 = H.264，2 = Opus，3 = AAC-LC，4 = AAC-ELD，5 = kind 0 深度，6 = 接受输入（且已有辅助功能权限时 `STATUS` 会报告），7 = 多屏选择；8 = kind 1 深度（阶段 2），9 = 接受 `convergence` / `strength`（阶段 2），10 = 深度帧标志里给出切镜（阶段 2）；16 = 插帧（阶段 3），17 = SBS 画面（阶段 3）。

## 配对

配对证明「输入 PIN 的人看到了这台 Mac 的屏幕」，并把双方的证书指纹互相认证、保存下来，之后连接不再需要 PIN。做法是蓝牙「Passkey Entry」那样的逐位承诺：PIN 只有 20 比特，但每一比特都要在双方都承诺之后才公开，中间人每猜错一比特就会被发现，一次攻击成功的概率是 2⁻²⁰，而且 PIN 一次一换，没有离线暴力破解的机会。

1. 头显发 `PAIR_START`（`deviceName` string）。Mac 生成一个 6 位数 PIN（`000000–999999`，均匀随机），在菜单栏弹出「PICO 4 请求配对，PIN：123 456」，回 `PAIR_READY`：

   | 字段 | 类型 | 说明 |
   |---|---|---|
   | `digits` | u8 | 6 |
   | `timeoutSec` | u16 | PIN 有效期，120 |

   Mac 正忙于另一次配对、或被限流时，改回 `PAIR_RESULT(result=3)`。
2. 头显让用户输入 PIN。设 `p` 为 PIN 的整数值（`< 2^20`），第 `i` 轮的比特 `r_i = (p >> i) & 1`，`i = 0..19`。双方各自算出 `fpC`（头显证书指纹）、`fpH`（Mac 证书指纹）——都用自己的证书和这条 TLS 连接上对方出示的证书。
3. 每一轮 `i`：
   1. 头显生成 16 字节随机数 `Na_i`，发 `PAIR_COMMIT_C`（u8 `i`，32 字节 `Ca_i`），`Ca_i = HMAC-SHA256(key=Na_i, "dreama-pair-c" ‖ fpC ‖ fpH ‖ u8 i ‖ u8 (0x80 | r_i))`。
   2. Mac 生成 `Nb_i`，发 `PAIR_COMMIT_H`（u8 `i`，32 字节 `Cb_i`），`Cb_i = HMAC-SHA256(key=Nb_i, "dreama-pair-h" ‖ fpC ‖ fpH ‖ u8 i ‖ u8 (0x80 | r_i))`。
   3. 头显发 `PAIR_REVEAL_C`（u8 `i`，16 字节 `Na_i`）。Mac 用自己的 `r_i` 重算 `Ca_i`，不相等就发 `PAIR_RESULT(result=1)` 并断开。
   4. Mac 发 `PAIR_REVEAL_H`（u8 `i`，16 字节 `Nb_i`）。头显重算 `Cb_i`，不相等就提示「PIN 不对或连接不安全」并断开。

   必须严格按这个顺序：任何一方在收到对方本轮承诺之前不得公开自己本轮的随机数；比较用常量时间。
4. 20 轮都通过后，头显保存 `fpH`（连同 `hostId`、名字），发 `PAIR_DONE`（u8 `1`）；Mac 保存 `fpC`（连同 `deviceName`、时间），回 `PAIR_RESULT(result=0)`。同一条连接随即视为已配对，可以开始串流。

`PAIR_RESULT`：

| 字段 | 类型 | 说明 |
|---|---|---|
| `result` | u8 | 0 = 成功，1 = PIN 不对，2 = 超时，3 = 忙或被限流，4 = Mac 上的用户拒绝了 |
| `retryAfterSec` | u16 | 结果 3 时多久后再试，否则 0 |

规则：

- 一个 PIN 只用于一次尝试：失败、超时、断开后立即作废，下次重新生成。
- 每台 Mac 10 分钟内最多 5 次失败，之后 10 分钟内一律回结果 3。
- 菜单栏的配对提示带「拒绝」按钮，按下后回结果 4。
- Mac 的菜单里列出已配对的头显，可以逐个移除；移除后这张证书的连接立即 `BYE(reason=2)`。头显上可以「忘记这台电脑」。

## 会话

一台 Mac 同一时间只服务一路串流。新的已配对头显发 `START_STREAM` 时，旧的那一路收到 `STOP_STREAM(reason=3)`。

### `START_STREAM`（0x10），最小 30 字节

| 字段 | 类型 | 说明 |
|---|---|---|
| `videoCodecs` | u8 | 可接受的编码位图：bit0 HEVC，bit1 H.264 |
| `audioCodecs` | u8 | bit0 Opus，bit1 AAC-LC，bit2 AAC-ELD；0 = 不要声音 |
| `flags` | u8 | bit0 要深度，bit1 要发输入，bit2 串流时把 Mac 静音（声音仍发给头显），bit3 对齐模式（见「深度」），bit4 插帧（阶段 3），bit5 SBS 画面（阶段 3） |
| `reserved` | u8 | 0 |
| `maxWidth` | u16 | 视频最大宽，例如 1920 |
| `maxHeight` | u16 | 视频最大高，例如 1080 |
| `fps` | u16 | 目标帧率，例如 60 |
| `maxBitrateKbps` | u32 | 码率上限，例如 40000 |
| `displayId` | u32 | 要串流的屏幕（`CGDirectDisplayID`），0 = 主屏 |
| `depthWidth` | u16 | 深度图宽（头显会话的深度图尺寸，例如 512） |
| `depthHeight` | u16 | 深度图高（例如 288） |
| `depthFps` | u16 | 深度帧率上限，0 = 尽量每帧都算 |
| `depthKind` | u8 | 0 或 1（阶段 2） |
| `depthCodec` | u8 | 0 = `NONE`，1 = `DEFLATE_UP` |
| `reserved2` | u32 | 0 |

### `STREAM_STARTED`（0x11），最小 76 字节

| 字段 | 类型 | 说明 |
|---|---|---|
| `sessionId` | u32 | 这一路串流的编号，非 0，每次随机 |
| `udpPort` | u16 | Mac 的媒体 UDP 端口 |
| `mediaKey` | 32 字节 | AES-256-GCM 密钥，每次随机，只在这一路串流内有效 |
| `videoCodec` | u8 | 1 = HEVC，2 = H.264 |
| `audioCodec` | u8 | 0 = 无，1 = Opus，2 = AAC-LC，3 = AAC-ELD |
| `width` | u16 | 实际编码宽：在 `maxWidth × maxHeight` 内按屏幕宽高比缩放，偶数 |
| `height` | u16 | 实际编码高，偶数；画面里没有黑边 |
| `fps` | u16 | 实际目标帧率 |
| `initialBitrateKbps` | u32 | 起始码率 |
| `displayWidth` | u32 | 屏幕像素宽 |
| `displayHeight` | u32 | 屏幕像素高 |
| `audioSampleRate` | u32 | 例如 48000 |
| `audioChannels` | u8 | 例如 2 |
| `reserved` | u8 | 0 |
| `audioFrameSamples` | u16 | 每个声音包的采样数，例如 480（Opus 10 ms） |
| `depthWidth` | u16 | 实际深度图宽；0 = 不发深度 |
| `depthHeight` | u16 | |
| `depthFps` | u16 | 实际深度帧率上限 |
| `depthKind` | u8 | |
| `depthCodec` | u8 | |
| `audioConfig` | bytes | 解码器配置：Opus 为 `OpusHead`（RFC 7845 §5.1），AAC 为 AudioSpecificConfig；无声音时长度 0 |

Mac 发出 `STREAM_STARTED` 后开始等头显的 UDP 包（见「媒体通道」）。

### `STOP_STREAM`（0x12），1 字节

`reason`：0 = 正常，1 = 截屏失败或权限被收回，2 = 编码失败，3 = 被另一台头显顶替，4 = 媒体超时。头显发出时 Mac 停止截屏，释放屏幕录制会话（模型留在内存里）。

### `SET_STREAM_PARAMS`（0x14），最小 20 字节

| 字段 | 类型 | 说明 |
|---|---|---|
| `maxBitrateKbps` | u32 | 0 = 不变 |
| `fps` | u16 | 0 = 不变 |
| `depthFps` | u16 | 0 = 不变 |
| `flags` | u8 | bit0 暂停深度（头显处于 2D 时置位，Mac 停止推理），bit1 声音静音，bit2 Mac 本机静音 |
| `reserved` | u8 | 0 |
| `reserved2` | u16 | 0 |
| `convergence` | f32 | 阶段 2，NaN = 不设置 |
| `strength` | f32 | 阶段 2，NaN = 不设置 |

### `STATUS`（0x30），最小 16 字节

Mac 状态变化时发，串流中至少每 1 s 一条。

| 字段 | 类型 | 说明 |
|---|---|---|
| `flags` | u16 | bit0 有屏幕录制权限，bit1 有辅助功能权限（能注入输入），bit2 深度模型可用，bit3 深度已暂停，bit4 屏幕没有变化 |
| `reserved` | u16 | 0 |
| `bitrateKbps` | u32 | 当前目标码率 |
| `fps10` | u16 | 最近 1 s 实际编码帧率，0.1 为单位 |
| `depthFps10` | u16 | 最近 1 s 实际深度帧率 |
| `encodeMs10` | u16 | 编码耗时中位数，0.1 ms |
| `depthMs10` | u16 | 截屏到深度算完的中位数，0.1 ms |

### `BYE`（0x7F），最小 3 字节

`reason` u8：0 = 正常结束，1 = 版本不兼容，2 = 未配对或已被移除，3 = 协议错误，4 = Mac 退出或停止服务，5 = 连接数已满；`message` string（英文，只写日志）。发完立即关闭。

## 媒体通道

### 包格式

每个 UDP 数据报：

| 偏移 | 字段 | 类型 | 说明 |
|---|---|---|---|
| 0 | `version` | u8 | 1 |
| 1 | `type` | u8 | 包类型 |
| 2 | `flags` | u16 | 0 |
| 4 | `sessionId` | u32 | |
| 8 | `counter` | u64 | 每个方向各自从 1 开始，每发一个包加 1（重传也加） |
| 16 | 密文 | | 明文载荷经 AES-256-GCM 加密 |
| 末尾 | `tag` | 16 字节 | GCM 认证标签 |

- 密钥：`STREAM_STARTED.mediaKey`。nonce（12 字节）= u32 方向（Mac → 头显为 1，头显 → Mac 为 2）‖ u64 `counter`。AAD = 前 16 字节包头。
- 数据报总长不超过 1400 字节，所以明文载荷不超过 1368 字节。
- 接收方：先查 `version` 和 `sessionId`，不对直接丢（不解密）；认证失败直接丢；`counter` 用 1024 个包宽的滑动窗口防重放。
- Mac 只往「最近一个认证通过的头显数据报」的来源地址发包（头显换了地址也能跟上）。

### 包类型

| type | 名称 | 方向 |
|---|---|---|
| `0x01` | `VIDEO` | Mac → 头显 |
| `0x02` | `DEPTH` | Mac → 头显 |
| `0x03` | `AUDIO` | Mac → 头显 |
| `0x04` | `FEC`（保留） | Mac → 头显 |
| `0x05` | `UDP_PONG` | Mac → 头显 |
| `0x10` | `UDP_HELLO` | 头显 → Mac |
| `0x11` | `NACK` | 头显 → Mac |
| `0x12` | `FEEDBACK` | 头显 → Mac |
| `0x13` | `KEYFRAME_REQUEST` | 头显 → Mac |
| `0x14` | `UDP_PING` | 头显 → Mac |
| `0x30–0x3F` | 阶段 3 保留 | |

### 分片头（`VIDEO` 与 `DEPTH`），32 字节

| 偏移 | 字段 | 类型 | 说明 |
|---|---|---|---|
| 0 | `streamSeq` | u32 | 这一类包自己的序号（视频、深度各一套），从 1 开始，每个新分片加 1，同一帧的分片序号连续；**重传沿用原序号** |
| 4 | `frameId` | u32 | 视频帧号，从 1 开始，每编码一帧加 1；深度包里是**它所根据的那一帧视频的 `frameId`** |
| 8 | `fragIndex` | u16 | 本帧第几片，从 0 开始 |
| 10 | `fragCount` | u16 | 本帧共几片 |
| 12 | `frameFlags` | u8 | bit0 关键帧（IDR），bit1 这是重传，bit2 本帧带参数集，bit3 这一帧会有对应的深度（只在 `VIDEO` 里），其余为 0 |
| 13 | `reserved` | u8 | 0 |
| 14 | `reserved2` | u16 | 0 |
| 16 | `captureTimeNs` | u64 | 这一帧画面被截下的时刻，Mac 时钟 |
| 24 | `hostDelayUs` | u32 | `VIDEO`：从截屏到本帧第一片交给网络的微秒数；`DEPTH`：从截屏到深度算完的微秒数 |
| 28 | `frameSize` | u32 | 本帧完整数据的字节数 |
| 32 | 数据 | | 最多 1336 字节；除最后一片外，每片必须正好是 `ceil(frameSize / fragCount)` 字节 |

### `AUDIO`

| 字段 | 类型 | 说明 |
|---|---|---|
| `streamSeq` | u32 | 声音包序号，从 1 开始 |
| `captureTimeNs` | u64 | 本包第一个采样的时刻，Mac 时钟 |
| `samples` | u16 | 本包采样数 |
| 数据 | | 一个完整的编码帧（Opus 包或一个 AAC 帧，不带 ADTS） |

### 头显 → Mac

- `UDP_HELLO`（4 字节，u32 `sessionId`）：收到 `STREAM_STARTED` 后每 100 ms 发一次，直到收到第一个媒体包；它让 Mac 知道往哪里发。
- `NACK`：u8 `stream`（1 视频，2 深度），u8 `count`（1–64），然后 `count` 个（u32 `firstSeq`，u16 `n`）表示缺 `firstSeq .. firstSeq+n−1`。
- `FEEDBACK`（每 100 ms 一个，最小 32 字节）：

  | 字段 | 类型 | 说明 |
  |---|---|---|
  | `highestVideoSeq` | u32 | 收到的最大视频序号 |
  | `videoReceived` | u32 | 累计收到的不重复视频分片数 |
  | `videoLost` | u32 | 累计最终没收到的视频分片数（放弃重传之后才计） |
  | `lastDecodedFrameId` | u32 | 最近送进解码器的帧 |
  | `framesDropped` | u32 | 累计放弃的视频帧 |
  | `queueDelayUs` | i32 | 最近 100 ms 的单向时延减去最近 2 s 的最小单向时延（排队时延的估计）；时钟未同步时为 0 |
  | `receiveKbps` | u32 | 最近 100 ms 的接收速率 |
  | `reserved` | u32 | 0 |

- `KEYFRAME_REQUEST`（8 字节）：u32 `lastGoodFrameId`，u32 `requestId`（自增）。控制通道上的 `REQUEST_KEYFRAME`（0x15）布局相同，媒体包连续丢失时用它兜底。
- `UDP_PING` / `UDP_PONG`：见「时钟同步」。

## 视频

- HEVC Main（8 位）优先，H.264 High 兜底；Annex B 字节流，每帧一个访问单元，IDR 帧前面带齐参数集（HEVC 为 VPS/SPS/PPS，H.264 为 SPS/PPS）。
- 实时低延迟编码：不用 B 帧（不重排），每帧立即输出，低延迟码率控制（可用时），不设固定关键帧间隔——只在开始、收到关键帧请求、编码器重建时出 IDR。
- 截屏开启光标（用户要看到指针）。分辨率按屏幕宽高比缩放进 `maxWidth × maxHeight`，没有黑边。
- 码率可随时调整（见「码率自适应」）。

## 深度

- 用编码的那一帧画面算深度：截屏得到的同一个像素缓冲，一路送去编码，一路用 GPU 缩到模型输入（518×294）后送进 Core ML（`CPU_AND_NE`）。模型忙时这一帧不算深度（视频照常），只保留最新一帧排队。
- 深度帧的 `frameId` 就是它所根据的视频帧；Mac 先确定要算哪一帧，再把那一帧视频的 `frameFlags.bit3` 置位，所以头显看到视频帧就知道要不要等它的深度。
- 两种对齐方式：
  - **默认（低延迟）**：视频编好就发，深度算好就发（通常比它的视频晚 15–25 ms 到）。头显给正在显示的那一帧配 `frameId` 不大于它的最新一张深度，一般差 0–1 帧。适合操作电脑。
  - **对齐模式**（`START_STREAM.flags.bit3`）：Mac 把每一帧视频压到它的深度算完再发（没有深度的帧跟在前一帧后面发，顺序不变；最多压 `max(50 ms, 2 × 推理中位数)`，超时就不等），声音按同样的时延推迟发送（参考做法：按最近 1 s 视频 `hostDelayUs` 的中位数）。头显收到的每一帧带深度的视频，它的深度基本同时到，逐帧对得上。代价是整体延迟多 20–30 ms，适合看视频。
- 深度数据（`DEPTH` 分片拼起来）：

  | 偏移 | 字段 | 类型 | 说明 |
  |---|---|---|---|
  | 0 | `width` | u16 | 深度图宽 |
  | 2 | `height` | u16 | 深度图高 |
  | 4 | `kind` | u8 | 0 = 原始相对逆深度（越大越近，仿射未定）；1 = 已后处理（阶段 2，0..1，1 = 最近） |
  | 5 | `format` | u8 | 0 = `U8_LINEAR` |
  | 6 | `codec` | u8 | 0 = `NONE`，1 = `DEFLATE_UP` |
  | 7 | `flags` | u8 | bit0 切镜（阶段 2） |
  | 8 | `lo` | f32 | 反量化下限 |
  | 12 | `hi` | f32 | 反量化上限 |
  | 16 | `modelMs10` | u16 | 推理耗时，0.1 ms |
  | 18 | `reserved` | u16 | 0 |
  | 20 | 像素数据 | | 到末尾 |

  像素是 `width × height` 个 u8，行优先，第一行是画面顶部，与视频画面同一几何（没有黑边）。反量化 `value = lo + (hi − lo) × q / 255`。kind 0 时 `lo`、`hi` 是这一帧模型输出的 0.5% 和 99.5% 分位数，超出的截断；`hi ≤ lo` 时 `hi = lo + 1e-6`。解出来的字节数必须正好等于 `width × height`，否则丢弃。
- `DEFLATE_UP`：先做上方预测，再用原始 DEFLATE（RFC 1951，不带 zlib / gzip 头尾）压缩：

  ```
  f[0][0] = q[0][0]
  f[0][x] = (q[0][x] − q[0][x−1]) mod 256          x ≥ 1
  f[y][x] = (q[y][x] − q[y−1][x]) mod 256          y ≥ 1
  ```

  选择理由（10 帧 DA-V2-S 深度图，512×288，未压缩 144 KB）：上方预测 + DEFLATE 平均 21–22 KB、最大 33 KB；上方预测 + zstd 3 为 24 KB / 35 KB；不预测的 DEFLATE 27 KB / 47 KB；上方预测 + LZ4 45 KB / 58 KB。DEFLATE 两端都是系统自带（macOS Compression / libz，Android `java.util.zip.Inflater`），解码不到 0.2 ms（M1）。30 张/秒约 5 Mbit/s。
- 深度不参与关键帧：每张深度图独立，丢了就丢了，头显继续用上一张。深度分片也可以 NACK，但 Mac 只在它比最新算完的深度更新时才重传。

## 声音

- ScreenCaptureKit 同时截系统声音（48 kHz，双声道，不含 Dreama Host 自己的声音）。
- 编码优先 Opus（10 ms 一包），其次 AAC-ELD、AAC-LC；每个 `AUDIO` 包一个编码帧。
- 声音不重传。参考做法：头显用 40 ms 左右的抖动缓冲，按 `captureTimeNs` 排序播放，缺包时让解码器做丢包补偿或补静音；缓冲持续偏大时少量丢样追回。
- 「串流时把 Mac 静音」：Mac 在串流期间把系统输出静音，结束时恢复（参考做法：截取不受系统音量影响的进程声音，或切到静音输出设备；做不到时不提供这个选项，`hostCaps` 不变，`STATUS` 无此标志）。

## 输入

在控制通道上发送（可靠、有序）。Mac 用 CGEvent 注入，需要「辅助功能」权限；没有权限时 Mac 丢弃输入，`STATUS.flags.bit1 = 0`，头显提示「在 Mac 上允许 Dreama Host 控制电脑」。

| type | 名称 | 载荷 |
|---|---|---|
| `0x40` | `POINTER_MOVE` | u16 `x`，u16 `y`：在串流屏幕上的绝对位置，0..65535 映射到屏幕左上到右下 |
| `0x41` | `POINTER_MOVE_REL` | i16 `dx`，i16 `dy`：相对移动，屏幕像素，右、下为正（头部瞄准模式用） |
| `0x42` | `POINTER_BUTTON` | u8 `button`（0 左，1 右，2 中），u8 `down`（1 按下，0 抬起） |
| `0x43` | `SCROLL` | i16 `dx`，i16 `dy`：滚轮量，120 = 一格；`dy` 正为向上滚（远离用户），`dx` 正为向右 |
| `0x44` | `KEY` | u16 `vk`（Windows 虚拟键码，例如 `0x0D` 回车、`0x25` 左方向键、`0x41` A），u8 `down`，u8 `modifiers`（同下） |
| `0x45` | `TEXT` | string：直接输入的文字（输入法在头显上完成，Mac 按 Unicode 注入） |
| `0x46` | `MODIFIERS` | u8 `modifiers`：此后一直按住的修饰键（bit0 Ctrl，bit1 Shift，bit2 Alt，bit3 Win），不在其中的一律抬起 |

- 键码选 Windows 虚拟键码，是因为头显的虚拟键盘本来就产生它；Mac 映射到自己的键码，Alt 对应 Option，Win 对应 Command。没有对应键的直接丢弃。
- 头显把指针移动合并到最多 120 次/秒。
- Mac 只把坐标映射到正在串流的那块屏幕；按下中的按钮和修饰键在串流结束或断开时自动抬起，避免卡键。

## 时钟同步

两端各用自己的单调时钟（Mac：`CLOCK_UPTIME_RAW`，与截屏帧的时间戳同源；头显：`CLOCK_MONOTONIC`，即 `System.nanoTime()`）。

`UDP_PING`（u32 `id`，u64 `t0`，头显时钟）→ `UDP_PONG`（u32 `id`，u64 `t0`，u64 `t1` Mac 收到时刻，u64 `t2` Mac 发出时刻）。控制通道上的 `PING` / `PONG`（0x20 / 0x21）布局相同，串流开始前和媒体通道不通时使用。头显收到时记 `t3`：

```
rtt    = (t3 − t0) − (t2 − t1)
offset = ((t1 − t0) + (t2 − t3)) / 2        // Mac 时钟 = 头显时钟 + offset
```

取最近 16 个样本里 `rtt` 最小的那个的 `offset`。串流开始后每 100 ms 一次、共 10 次，之后每 1 s 一次。同步好之后，头显用 `captureTimeNs − offset` 换算到自己的时钟，算出端到端延迟和 `FEEDBACK.queueDelayUs`。

## 丢包、重传与关键帧

Mac：

- 保留最近 300 ms 发出的视频和深度分片。收到 `NACK` 时，对仍在保留期内、且同一分片在最近 `max(10 ms, rtt)` 内没重传过的，立即重传（`frameFlags.bit1 = 1`，新 `counter`，原 `streamSeq`）。
- 收到关键帧请求时，下一帧编成 IDR；距离上一次 IDR 不到 100 ms、且那次 IDR 的 `frameId > lastGoodFrameId` 时忽略（避免连续 IDR）。

头显（参考做法，数值可调）：

- 发现序号空洞后等 3 ms（或之后又到了 2 个包）再发 `NACK`；同一空洞每 `max(10 ms, 1.5 × rtt)` 再请求一次，最多 3 次。
- 帧尾丢失：一帧已知共 `fragCount` 片，3 ms 内没有任何新包到达时，把这一帧还没见到的尾部分片也当作缺失去请求（否则要等下一帧的包到了才看得出序号空洞）。
- 一帧从第一片到达起 `max(50 ms, 4.5 × rtt)` 内还不完整，就放弃这一帧（这个时长让第 3 次 NACK 的重传也来得及到）。
- 视频按 `frameId` 顺序送解码器。某一帧被放弃后，直到下一个关键帧之前的帧都不送解码器（画面停在上一帧），并发 `KEYFRAME_REQUEST`，没等到就每 100 ms 再发一次。

## 码率自适应与不排队

- **不排队**：Mac 的发送端按限速器把分片匀速发出（参考：瞬时速率不超过 `max(4 × 目标码率, 60 Mbit/s)`，避免 Wi-Fi 上的突发丢包）。限速器里积压超过一帧时间的数据时，**下一帧画面直接不送编码器**（编码器参考的仍是上一帧，所以不会花屏），记为源端丢帧。不能丢已经编码好的帧，因为后面的帧依赖它；唯一的例外是限速器积压超过 8 MB（异常情况），这时丢掉新编码好的帧，并把下一帧编成关键帧。深度只保留最新的一帧待算、一帧待发。
- **码率**：Mac 根据 `FEEDBACK` 调整目标码率 `B`（在 `[2 Mbit/s, maxBitrateKbps]` 内）：
  - 最近 500 ms 视频分片最终丢失率 > 2%，或 `queueDelayUs` > 15 ms：`B ← 0.85 × B`，两次下调至少间隔 300 ms；
  - 连续 1 s 丢失率 < 0.5% 且 `queueDelayUs` < 5 ms：`B ← min(1.05 × B, 上限)`；
  - 新码率立即设给编码器（平均码率和峰值限制）。
- 起始码率：1080p60 为 20 Mbit/s，1440p60 为 30 Mbit/s，不超过 `maxBitrateKbps`。

## 心跳、超时与结束

- 头显每 100 ms 发 `FEEDBACK`，它同时是媒体通道的心跳。Mac 3 s 没收到任何认证通过的头显数据报，就暂停截屏和编码，再过 10 s 仍没有，就 `STOP_STREAM(reason=4)`。
- 头显 1 s 没收到媒体包就显示「正在重新连接…」，5 s 后断开并回到列表。
- 控制通道：头显每 1 s 发 `PING`；Mac 10 s 没收到任何控制消息就断开（并结束串流）。
- 每个监听端口最多 4 条控制连接；TLS 握手 5 s 超时；握手后 5 s 内收不到 `HELLO` 就断开。

## 头显的深度回退

头显默认用 Mac 的深度，不加载本机模型：

- 头显要知道正在显示的是哪一帧：解码输出时记下 `frameId` 和它的渲染时间戳，渲染线程取到新画面时按时间戳查回 `frameId`。
- 给这一帧配深度：有同一 `frameId` 的深度就用它；还没到但这一帧带 `frameFlags.bit3`，且距它显示不到 `depthWaitMs`（参考 20 ms），就稍等；否则用 `frameId` 不大于它的最新一张深度。不能用比画面更新的深度。
- Mac 深度「不正常」：已请求深度，但 500 ms 内没收到任何深度，或 `STATUS` 报告深度模型不可用。不正常持续 500 ms 后切到本机模型；本机模型第一次需要时才加载，加载期间保持最后一张 Mac 深度不动，加载过一次后本次串流内常驻。
- 恢复正常 2 s 后切回 Mac 深度。
- 每次切换在归一化空间里交叉淡化 400 ms：两边各自按 2%/98% 分位数映射到 0..1，按时间线性混合，再用从旧量程线性过渡到新量程的范围映射回去，所以起点正好等于旧源、终点正好等于新源，后面的时间平滑看不到跳变。

## 安全分析

| 威胁 | 对策 |
|---|---|
| 局域网里窃听画面、声音、输入 | 控制通道 TLS；媒体包 AES-256-GCM，每路串流一个新密钥 |
| 冒充 Mac 或头显（中间人） | 配对用逐位承诺认证双方证书指纹，单次成功概率 2⁻²⁰；之后双向钉死证书 |
| 离线暴力破解 PIN | 不可行：每一比特的承诺都带 128 位随机数，随机数在对方承诺之后才公开，中间人只能在线一比特一比特地猜，猜错一比特当场失败；PIN 一次一换 |
| 在线反复猜 PIN | 10 分钟内最多 5 次失败；PIN 一次一换；菜单栏可以拒绝 |
| 未配对设备串流或注入输入 | 未配对连接只能配对；输入只在已配对、正在串流的连接上生效 |
| 重放媒体包 | `counter` 滑动窗口；密钥每路串流更换 |
| 伪造 UDP 包消耗 CPU | 先比对 `sessionId` 再解密；Mac 只向认证过的地址发包 |
| 日志泄露 | 两端日志不写密钥、PIN、私钥、证书内容；指纹只写前 16 个十六进制字符 |

已配对头显被移除后，Mac 立即断开它的连接；头显丢失或被转手时，在 Mac 菜单里移除即可。

## 常量

| 名称 | 值 |
|---|---|
| 服务类型 | `_dreama-host._tcp` |
| 控制端口 | 48100（被占用时用随机端口，以 mDNS 为准） |
| ALPN | `dreama-host/1` |
| 魔数 | `0x44524D48`（`DRMH`） |
| 控制消息最大 | 65536 字节 |
| UDP 数据报最大 | 1400 字节 |
| 重放窗口 | 1024 |
| 重传保留 | 300 ms |
| PIN | 6 位数，20 轮承诺，有效 120 s，10 分钟内最多 5 次失败 |
| 媒体心跳 | 头显每 100 ms；Mac 3 s 暂停、13 s 结束 |
| 控制心跳 | 头显每 1 s；Mac 10 s 断开 |

## 测试向量

### 控制消息

`HELLO`（版本 1–1，`clientCaps=0x000000a7`，名字 `PICO 4`）：

```
00 00 00 15 01 44 52 4d 48 00 01 00 01 00 00 00 a7 00 06 50 49 43 4f 20 34
```

`PING(id=3, t0=5000000000)`、`PONG(t1=9000250000, t2=9000350000)`，头显 `t3=5002100000`（控制通道布局，媒体通道的载荷相同）：

```
PING 00 00 00 0d 20 00 00 00 03 00 00 00 01 2a 05 f2 00
PONG 00 00 00 1d 21 00 00 00 03 00 00 00 01 2a 05 f2 00 00 00 00 02 18 74 ea 90 00 00 00 02 18 76 71 30
rtt = 2000000，offset = 3999250000
```

### 媒体包加密

密钥 `00 01 02 … 1f`，`AUDIO` 包，`sessionId=0x01020304`，`counter=5`，方向 Mac → 头显；载荷 `streamSeq=9`、`captureTimeNs=1000000000`、`samples=480`、数据 `OPUS`：

```
包头     01 03 00 00 01 02 03 04 00 00 00 00 00 00 00 05
nonce    00 00 00 01 00 00 00 00 00 00 00 05
明文     00 00 00 09 00 00 00 00 3b 9a ca 00 01 e0 4f 50 55 53
密文     be 86 6d 1c 6e a6 95 6e d8 ea 43 e3 22 ef 3e ba 2c c4
tag      04 44 88 c6 8c ba 1d e7 fd db 3c 10 59 11 6b be
```

### 配对承诺

`fpC` = 32 个 `0x11`，`fpH` = 32 个 `0x22`，`Na` = 16 个 `0x33`，`Nb` = 16 个 `0x44`，PIN `123456`：

```
i=0（r=0） Ca = 90 98 97 f3 59 32 cb e1 56 77 31 fe 46 f4 92 a6 5d 59 41 6a 8f 12 06 6e 86 1b 45 b0 39 71 86 0e
i=0（r=0） Cb = f2 31 99 15 e7 3e a3 31 e3 da 43 ee 29 15 5a 45 3c 06 c3 41 e3 87 6c 5a e4 f6 d0 32 51 84 d5 57
i=6（r=1） Ca = 97 22 eb 33 29 5a c0 d8 28 d3 cb 1e c0 c0 db 8a 14 a0 ee 53 02 87 cc 1e 7e be 85 45 a7 8a 91 f9
```

### 深度

4×3 深度图：

```
q         = 00 0a 14 1e  05 0f 19 23  ff 00 80 40
上方预测  = 00 0a 0a 0a  05 05 05 05  fa f1 67 1d
DEFLATE   = 63 e0 e2 e2 62 05 82 5f 1f d3 65 01   （zlib 级别 6 的输出；其他编码器字节可以不同，解码结果必须相同）
```

深度数据（`kind=0`，`format=0`，`codec=1`，`lo=0.25`，`hi=2.5`，`modelMs10=221`）：

```
00 04 00 03 00 00 01 00 3e 80 00 00 40 20 00 00 00 dd 00 00
63 e0 e2 e2 62 05 82 5f 1f d3 65 01
```
