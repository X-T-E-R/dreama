# 参与贡献 Dreama

感谢你愿意帮忙！Issue 和 Pull Request 用中文或英文都可以（Issues and pull requests in English are welcome too）。

## 可以从哪里开始

- **反馈 Bug**：用 [Bug 反馈模板](.github/ISSUE_TEMPLATE/bug_report.yml)，写清头显型号和系统版本、Dreama 版本、片源格式、复现步骤；最好附上日志（见下文）。
- **头显适配结果**：Dreama 主要在 PICO 4 上测试。你在其他头显（PICO Neo 3、4 Ultra、Quest 系列等）上的运行情况都很有价值，哪怕只是"能启动 / 黑屏"。
- **播放源插件**：见 [docs/plugin-dev.md](docs/plugin-dev.md) 和 `tools/plugin-kit/`。
- **文档和翻译**：README、技术说明、界面文字都欢迎改进。
- **新功能**：动手前请先开一个 Issue 讨论，避免和正在进行的工作冲突（路线图见 [docs/product-plan.md](docs/product-plan.md)）。

## 开发环境

头显应用的构建方法见 [README](README.md#从源码构建)，需要 JDK 17、Android SDK 和 NDK。Mac 伴侣应用见 [host/README.md](host/README.md)。

提交 PR 之前请确认两组测试都能通过：

```bash
cd player
./gradlew :app:testNonRootDebugUnitTest
make -C app/src/test/cpp clean test
```

改动头显上看得到的行为（渲染、交互、播放）时，请在 PR 里说明你是在哪台头显上验证的；没有条件真机验证也没关系，写明"未在头显上验证"即可。

## 代码约定

- 保持和周围代码一致的风格。Kotlin / Java 在 `player/app/src/main/java/`，渲染器 C 代码在 `player/app/src/main/jni/xr-renderer/`。
- 新逻辑配上单元测试，尤其是解析、协议、几何计算这类能在主机上跑的部分。
- 一个 PR 只做一件事；提交信息第一行简短说明改了什么。
- **不要提交任何密钥或个人信息**：TMDB 密钥放在 `player/local.properties`（已被忽略），测试里的账号密码用明显的假值，集成测试的凭据只从环境变量读。
- 头显界面的视觉设计以 `design-opus/` 为准，较大的界面改动请先在 Issue 里讨论。

## 日志

Debug 构建的应用日志在头显的 `Android/data/dev.dreama.player.debug/files/logs/`，也可以用 `adb logcat` 查看。提交日志前请检查并去掉其中的个人信息（服务器地址、账号、文件名等）。

## 许可

Dreama 以 [GPLv3](LICENSE) 发布。提交贡献即表示你同意你的贡献以 GPLv3 许可发布。引入新的第三方代码或依赖时，请确认其许可与 GPLv3 兼容，并更新[技术说明](docs/technical-notes.md#引入的第三方代码)里的第三方代码表。

## 行为准则

参与本项目即表示你同意遵守[行为准则](CODE_OF_CONDUCT.md)。
