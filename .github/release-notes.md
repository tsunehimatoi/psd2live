## v3.14.0 · 2026-12-14

### 新功能

- **独立无头分发包与跨平台 Fat JAR**：新增不含图形界面的无头便携包（覆盖 Windows / Linux / macOS 的 x64 与 ARM64，内置精简运行时）以及跨平台 Fat JAR（需 Java 25+），面向命令行批处理、CI 与 MCP 自动化场景，体积更轻且无需图形桌面环境。
- **无头 MCP 环境变量、生命周期与多实例注册**：`psd2live mcp` 全部选项现均支持环境变量配置，新增 `--locale`、`--pid-file`、`--parent-pid`（父进程退出自动关闭）、`--idle-timeout`（空闲自动退出）与多实例注册表接入，可与桌面端及代理工具按项目名协同发现。

### 修复与改进

- **Cubism 导出 ID 稳定性与语义化短命名**：新建内置摆动与链条修改器现自动生成简洁的 Cubism 风格短参数名；导出超长 ID 改为顺序无关的确定性短哈希映射，侧车文件同步更新，且不再误报为内容丢失。
- **MCP 变形器稳定定位**：工作区总览新增与界面语言无关的变形器角色标识（`role`），跨语言脚本可直接按稳定目标 ID 或角色定位核心容器。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器；无头便携包自带精简运行时，跨平台 Fat JAR 需本机安装 Java 25+。

<details>
<summary>English</summary>

## v3.14.0 · 2026-12-14

### New Features

- **Standalone Headless Bundles & Cross-Platform Fat JAR.** Added GUI-free headless portable packages (Windows, Linux, and macOS on x64 and ARM64 with a minimal bundled runtime) plus a cross-platform Fat JAR (Java 25+) for CLI batching, CI, and MCP automation without desktop graphics dependencies.
- **Headless MCP Environment Variables, Lifecycle Controls & Multi-Instance Registration.** Every `psd2live mcp` flag now supports environment variable fallbacks, along with `--locale`, `--pid-file`, `--parent-pid` (auto-exit when parent exits), `--idle-timeout`, and shared multi-instance registration for seamless discovery alongside desktop windows.

### Fixes & Improvements

- **Stable Cubism Export IDs & Semantic Short Names.** Newly created built-in swing and chain modifiers now use concise Cubism-style parameter IDs. Long IDs exported to `.moc3` use order-independent deterministic short hashes with sidecars updated in lockstep, reported as approximated rather than dropped.
- **Locale-Independent Deformer Lookup in MCP.** Workspace overview now exposes a locale-independent deformer `role` alongside stable target IDs so cross-locale scripts can locate core containers reliably.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer. Headless portable bundles include a minimal runtime; the cross-platform Fat JAR requires Java 25+.

</details>
