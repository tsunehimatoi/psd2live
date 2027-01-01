# 算法插件开发与热重载指南

本指南面向**插件开发者**与 **AI Coding Agent**，完整说明如何选择运行时模式、编写与调试插件、使用热重载快速迭代，以及打包、信任与分发。

> 如果你只是安装和使用现成插件，请先看 [算法插件使用指南](ALGORITHM_PLUGINS.md)。底层字段与二进制帧定义见 [算法插件协议规范](../spec/ALGORITHM_PLUGIN_PROTOCOL.md)。

---

## 1. 选择运行时模式

| 运行时模式（`runtimeMode`） | 典型语言 / 场景 | 隔离与性能 | 是否支持 v3 自动嵌入（≤10 MB） | 适用建议 |
| --- | --- | --- | --- | --- |
| **`jvm-inprocess-v1`** | Kotlin / Java 高频几何与数值算法 | 宿主进程内执行 + 子优先 `URLClassLoader` + Windows Shadow Copy（无文件锁） | 是 | 追求最低延迟、复用 `:algorithm-api` 与 `:format-model` |
| **`wasm-inprocess-v1`** | Rust / C / C++ / AssemblyScript 编译的 `.wasm` | 纯 JVM 解释器（Chicory）内存加载，零宿主导入、零文件锁 | 是 | 跨平台分发、安全隔离要求高的轻量算法 |
| **`external-service-v1`** | Python / PyTorch / ONNX / GPU 推理服务 | 独立子进程隔离，崩溃或显存 OOM 不影响宿主；支持 `externalArtifacts` 共享模型池 | 否（通常 `external-only`） | 重型 AI 推理或需要独立 Python/原生环境 |
| **传统外部 Worker**（`runtimeMode` 省略或 `jvm-worker`） | Rust / Python / C / C++ / C# / Kotlin 独立进程 | 常驻子进程池（`protocol: 2` 二进制帧或 `protocol: 1` NDJSON） | 视体积而定 | 多语言快速原型、与 `extensions/plugin-sdk/` 配套 |

---

## 2. 开发工作流：从脚手架到打包

### 2.1 检查宿主契约与 SDK

通过 MCP 调用 `plugin_dev(op=contract)`（或 `plugin_dev_contract`），一次获取：

- 当前 `host_api_version`、支持的 `protocol`（`1..2`）与 `context_version`（`1..2`）；
- 本机 JDK 25+ 与 Gradle 检测结果；
- 自动释放到 `~/.psd2live/extensions/plugin-sdk/<host_api_version>/` 的宿主 SDK JAR 路径（可用 `-Dpsd2live.sdkDir` 或 `PSD2LIVE_SDK_DIR` 覆盖）；
- 支持的 `targets`、`components`、`config_schema_keywords`、`ui_field_types` 与最小示例。

### 2.2 方式 A：Kotlin 托管构建（`managed_build`）

适合由 PSD2Live 托管构建与错误日志收集的 Kotlin 插件：

1. **生成脚手架**：调用 `plugin_dev(op=scaffold)`（传入目标空目录、插件 ID、包名等），自动生成独立 Gradle 工程（含 `plugin-meta.json`、`PluginWorker.kt`、`workerJar` 与 `pluginPackage` 任务）。
   > 注：默认脚手架生成外部 JVM Worker 模板（`protocol: 1`、`worker.jar`）。如需 `jvm-inprocess-v1`，请实现 `InProcessModifierModule` 并在 `plugin.json` 中声明 `runtimeMode: "jvm-inprocess-v1"` 与 `entrypointClass`（详见协议规范）。
2. **注册开发源**：调用 `plugin_dev(op=register, mode="managed_build", profile_id="custom-plugin")`，生成确定性 `source_id` 并持久化到 `~/.psd2live/dev-sources.json`。
3. **触发构建**：调用 `plugin_dev(op=build)`（异步 Job）。宿主会对源码树计算指纹（忽略 `build/`、`.gradle/`、`.git/`），执行 `pluginPackage --no-daemon`，校验 `build/plugin/plugin.json` 与全部文件 SHA-256，最后封存为 `CANDIDATE` 制品（`art_<digest>`）。

### 2.3 方式 B：多语言预构建包（`built_package`：Rust / Python / WASM / C / C++ / C#）

适合使用 `extensions/plugin-sdk/`（Python / Rust）或自建工具链的插件：

1. **参考模板与 SDK**：
   - Python / Rust SDK 与通用打包器位于 [`extensions/plugin-sdk/`](../../../extensions/plugin-sdk/README.md)（`python/psd2live_plugin.py`、`rust/psd2live_plugin_sdk/`、`pack.py`）；
   - 六语言示例与测试脚本位于 [`extensions/examples/`](../../../extensions/examples/README.md)；
   - Rust 原生多算法参考实现位于 `extensions/native-core/`。
2. **本地打包**：运行 `python extensions/plugin-sdk/pack.py <插件目录>` 生成含 SHA-256 校验映射的 `plugin.json` 与 `.zip`。
3. **协议联调（外部 Worker）**：运行 `python extensions/examples/test_fade.py -- <启动命令>` 发送标准探测请求，快速验证帧格式与输出命令。
4. **注册为开发源**：调用 `plugin_dev(op=register, mode="built_package", path="<构建目录或.zip>")`，即可无缝接入下节的热重载闭环。

---

## 3. 插件热重载与实时迭代全流程

PSD2Live **不启动后台文件系统监听**，所有热重载均由显式命令驱动，保证构建原子性、历史可撤销性与失败自动回滚。

```mermaid
flowchart LR
    A["编辑插件源码"] --> B["plugin_dev(op=build)<br/>生成 CANDIDATE 制品"]
    B --> C["modifier(op=code_plan)<br/>校验能力/依赖/Schema<br/>签发 plan_token (5m)"]
    C --> D["modifier(op=code_apply)<br/>递增 executionGeneration<br/>单历史节点原子切换"]
    D --> E["view_render 验证效果"]
    E -->|不满意| F["Ctrl+Z / history_checkout<br/>无损回退旧版本"]
    E -->|继续调优| A
```

### 3.1 MCP 热重载 4 步闭环（推荐给 AI Agent 与脚本）

1. **构建新制品**：`plugin_dev(op=build, source_id="...")`
   - 成功后得到新的不可变 `artifact_id`（状态为 `CANDIDATE`，默认保留 24 小时）。
   - 编译失败时返回结构化 Kotlin 诊断与日志路径 `~/.psd2live/dev-logs/<sourceId>-<ts>.log`。
2. **生成切换计划**：`modifier(op=code_plan, artifact_id="...", instance_ids=[...])`
   - 校验已应用能力前缀（`appliedCapabilities`）、依赖闭包、算法类型/版本/目标兼容性与 `configSchema`；
   - 无阻塞项时返回带 HMAC-SHA256 签名的 `plan_token`（5 分钟有效）及将被重放的 `replayed_instance_ids`。
3. **原子切换代码**：`modifier(op=code_apply, state="...", plan_token="...", request_id="...")`
   - 递增 `executionGeneration`，在一个原子 CAS 历史节点中完成 `modifier_rebind` 并重放受影响的修改器实例；
   - 成功后将该制品由 `CANDIDATE` 晋升为永久 **`ADOPTED`**（不会自动过期，确保随时 `Ctrl+Z` 撤销、重做或重开工程时仍可重放旧版与新版）。
4. **验证或回退**：调用 `view_render` 检查变形效果；不满意可直接 `history_checkout` 或继续改代码重复步骤 1–3。

### 3.2 GUI 热更新流程

- **首次挂载开发插件**：在右侧 **修改器栈 → 添加预设 → 自定义扩展** 中选择已构建的开发制品。
- **迭代更新代码**：在修改器卡片点击 **更新代码…**，选择已注册开发源（或浏览目录），可勾选“同步更新所有使用同插件的实例”，点击 **构建并应用**。面板实时展示 `构建 → 校验 → 应用` 阶段与编译错误日志。
- **管理开发源与制品**：打开 **设置 → 算法插件** 查看已注册开发源（可随时 **解除关联**）及保留的开发制品（标注 `candidate` / `adopted` 与摘要前缀）。

### 3.3 底层热切换如何避免锁文件与残留进程

- **`jvm-inprocess-v1`**：加载前将 JAR 与 `libs/*.jar` 复制到临时目录（Shadow Copy），避开 Windows 文件锁；使用引用计数 + 延迟关闭安全卸载旧类加载器。
- **`wasm-inprocess-v1`**：`.wasm` 一次性读入内存编译为不可变 `WasmModule`，天然零文件锁。
- **`external-service-v1` 与外部 Worker**：工作进程池以 `(storeRoot, protocol, command, files, dependencies, executionGeneration, extraEnvironment)` 为键；代码或 `executionGeneration` 变化时自动拉起新进程，旧进程进入异步退役队列平滑退出。

---

## 4. 打包、安全信任与分发

1. **导出可分发 `.zip`**：
   - 托管开发制品：调用 `plugin_dev(op=export, artifact_id="...", output_path="...")`，原样保留 `plugin.json`、摘要与依赖锁；
   - 外部 SDK 插件：运行 `python extensions/plugin-sdk/pack.py <插件目录>`。
2. **安装前检查**：使用 `plugin_inspect` 验证清单字段、文件 SHA-256、依赖与冲突，不执行任何安装脚本。
3. **信任与 v3 工程嵌入**：
   - 本地开发制品处于 `DEV_LOCAL` 信任级，仅在本机执行；导出后在他人机器上默认为 `UNTRUSTED`。
   - 非内置插件且压缩包 ≤ 10 MB（未设为 `external-only`）会自动嵌入 v3 `.psd2live` 工程；接收方打开时先进入**物化模式**（不执行插件代码），确认来源可信后点击 **信任并启用** 才允许运行。
4. **仓库验收测试**：若修改了主程序插件框架或内置插件，运行 `./gradlew test pluginBuildTest` 完成端到端构建验证。

---

相关：[算法插件使用指南](ALGORITHM_PLUGINS.md) · [算法插件协议规范](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP 协作指南](../agent/MCP_AUTHORING.md) · [`extensions/plugin-sdk/README.md`](../../../extensions/plugin-sdk/README.md)
