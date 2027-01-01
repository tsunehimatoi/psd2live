<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/guide/DEVELOPMENT.md) · [한국어](../../ko/guide/DEVELOPMENT.md) · [日本語](../../ja/guide/DEVELOPMENT.md)

# 开发与命令行

[文档目录](../../README.md) · [操作速查](USER_GUIDE.md) · [导出目标](../spec/EXPORT_TARGETS.md) · [外部运行库与 Host 配置](EXTERNAL_SDK_SETUP.md)

本页面向从源码运行、使用命令行或参与开发的读者。发布包已自带运行时，普通桌面使用无需阅读本页。

---

## 1. 环境准备

- **JDK 25**：推荐在 Windows 使用 **JetBrains Runtime（JBR）25**，可保留系统窗口框架（最大化、贴靠、拖边缩放）并由程序绘制标题栏；其他 JDK 25 也可构建、测试和运行。
  - Windows 打包（`createDistributable`、`packageExe`）默认要求 JBR 25 SDK 与 Windows SDK 的 `mt.exe`；使用非 JBR 打包需加 `-Ppsd2live.allowNonJbr=true`。
  - macOS 的 `packageDmg` 使用 Swift 外壳保留系统窗口框架，可用运行 Gradle 的任意 JDK 25 构建。
- **Gradle**：使用仓库自带 Wrapper，Windows 执行 `.\gradlew.bat`，Linux / macOS 执行 `./gradlew`（下文统一写作 `./gradlew`）。
- **可选组件**：
  - **`.moc3` 比对预览与 Host 层**：主程序构建默认开启净室 Host 层（本地配置见 [外部运行库与 Host 配置](EXTERNAL_SDK_SETUP.md)）；独立 `cargo build` 编译 `runtime/` 默认不带 Host 层。
  - **Rust 运行时（`runtime/`）与独立桌面宿主库（`native/desktop-host/`）**：本机装有满足版本要求的 `cargo` 时自动构建 `p2l_runtime`（`buildRuntime`）与桌面 GUI 专用的 `psd2live_desktop_host`（`buildDesktopHost`，提供 Skiko 窗口互操作与零拷贝 GPU 矢量叠加，绝不进入无头发行包或 MIT `p2l-runtime`）；Windows / Linux / macOS 无 `cargo` 时默认从 CI 预构建（`runtime-prebuilt`）按源文件哈希分别下载并校验 SHA-256（`fetchPrebuiltRuntime` / `fetchPrebuiltDesktopHost`，`-Ppsd2live.prebuiltRuntime=false` 关闭），离线或未找到时回退到内置求值器。迭代原生代码时可加 `-Ppsd2live.fastRuntime=true` 关闭 LTO 加速编译（勿用于打包）。

---

## 2. 运行与命令行（CLI）

```bash
./gradlew run                                     # 不带参数：启动 GUI（Windows 也可直接运行 tools/run-gui.bat）
./gradlew run --args="--help"                     # 查看完整 CLI 帮助
python tools/examples/fetch.py --case tml         # 下载固定示例素材
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
```

### PSD 直接导出参数

默认值以 [`Main.kt`](../../../src/main/kotlin/io/github/psd2live/Main.kt) 为准（注：GUI 初始网格间距来自 `PipelineConfig` 为 `40`，CLI 默认 `64`）：

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `--input <path>` | 必填 | 输入的分层 PSD |
| `--output <path>` | PSD 同目录 `psd2live-output` | 导出目录 |
| `--lang <zh\|en\|ja\|ko>` | 系统语言 | 输出与日志语言 |
| `--atlas <size>` | `4096` | 纹理图集尺寸 |
| `--mesh-spacing <px>` | `64` | 网格间距 |
| `--mesh-pixels` | 关闭 | 按源像素（而非长边归一化到 2048 px 的文档单位）计算网格长度 |
| `--mesh-wrap <单位>` | `0` | 包裹拓扑宽度，闭合窄于此值的轮廓缝隙 |
| `--head-strength <value>` | `1.0` | 头部形变幅度 |
| `--body-strength <value>` | `1.0` | 身体形变幅度 |
| `--mesh-only` | 关闭 | 仅生成网格 |
| `--no-deformers` | 关闭 | 不生成变形器 |
| `--no-see-through` | 关闭 | 眉毛与眼睛均不透过刘海（默认都透过） |
| `--no-see-through-eyes` | 关闭 | 仅眼睛不透过刘海（`--see-through-eyes` 保留兼容） |
| `--see-through-opacity <0..1>` | `0.5` | 眉眼透过刘海的不透明度 |
| `--no-motions` / `--no-physics` | 关闭 | 关闭动作或物理生成 |
| `--no-cmo3` / `--no-moc3` / `--no-json` | 关闭 | 关闭对应输出（三者至少保留一项） |
| `--clear-user-data` | — | 单独使用：清理当前用户设置、工作区存储与 `~/.psd2live` 后退出（编辑器运行中返回 1） |

### 子命令与安装版启动器

安装版或无头便携包提供统一命令行入口 **`p2l`**（同时注册专用快捷入口 `p2l-desktop`、`p2l-cli`、`p2l-mcp`，旧名 `psd2live` 保留兼容；从源码运行时用 `./gradlew run --args="<子命令>"`）：

- **后台服务与命令行调用（`server` / `call` / `help` / `companion`）**：
  ```bash
  p2l server start --daemon --idle-timeout 600   # 启动后台无头实例（支持 --companion 托盘伴侣模式）
  p2l server list                                # 列出所有运行中的 GUI / 伴侣 / 无头实例
  p2l call workspace_overview                    # 自动补齐上下文调用任意公开操作
  p2l help search modifier                       # 离线检索操作契约与内置手册
  p2l companion --open ./model.psd2live          # 启动桌面伴侣模式（托盘常驻 + 按需弹窗）
  ```
- **多目标导出（`targets` / `export`）**：经中立 IR 导出 `.psd2live` 或 PSD，并写出 `<名称>.<目标>.report.json` 损失报告（退出码：`0` 成功、`1` 失败、`2` 参数错误）：
  ```bash
  p2l targets
  p2l export model.psd2live --target gif --set clip=Nod --set size=512 --output out/gif
  ```
- **无界面动画（`animation`）**：查询、录制、套用动作模板及烘焙物理/口型（所有输出路径须为新文件，用法示例见 [动画指南](ANIMATION.md)）：
  ```bash
  p2l animation --help
  p2l animation list model.psd2live
  p2l animation bake-physics model.psd2live Nod out.psd2live
  p2l animation bake-lip model.psd2live voice.wav out.psd2live
  ```
- **无界面 MCP 服务与原生 Stdio 桥接（`mcp`）**：不创建窗口与 Compose 状态，直接暴露 Streamable HTTP 或原生 Stdio MCP 端点（默认存储 `~/psd2live-mcp`，与桌面端隔离；支持 `P2L_MCP_*` 与旧版 `PSD2LIVE_MCP_*` 环境变量）：
  ```bash
  p2l mcp [--port N] [--token T] [--store DIR] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all] [--strict-scope]
  p2l-mcp stdio [--instance ID | --project PATH] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]
  ```
- **外部组件管理（`cubism` / `ffmpeg`）**：按需安装、查看或移除用户托管的本地 Cubism Core 与 FFmpeg（支持 SHA-256 校验与镜像）：
  ```bash
  p2l cubism status | install <ZIP或目录> | remove
  p2l ffmpeg status | download | install <路径> | remove
  ```

---

## 3. 测试与打包

```bash
./gradlew unitTest                                 # 快速单元与契约测试（不含 scenario 与外部 worker/plugin）
./gradlew integrationTest                          # 场景与外部 worker/plugin 集成测试
./gradlew test                                     # 完整日常 JVM 回归
./gradlew test pluginBuildTest                     # 完整回归 + 外部插件真实编译与热替换验收
./gradlew test --tests "io.github.psd2live.scenario.CatalogContractsTest"
./gradlew createDistributable                      # 带运行时的应用目录
./gradlew packageDistributionForCurrentOS          # 当前平台安装包（Win: Inno Setup exe / Linux: deb / macOS: dmg）
./gradlew packageDmg                               # 仅 macOS：带 Swift 外壳的 DMG（需 macOS 13+）
```

### 打包与运行时冒烟检查

- **打包自带 worker 检查**：算法插件通过包内 `java.home/bin/java` 启动独立 JVM，打包后需验证无系统 JDK 与含空格/非英文路径下的启动：
  ```bash
  python3 packaging/smoke-test-workers.py build/compose/binaries/main/app/PSD2Live
  ```
- **Linux 启动器检查**：Linux 应用镜像使用清单 `Class-Path` JAR 规避长类路径启动问题，更换 JDK 或打包配置后运行：
  ```bash
  python3 packaging/linux/smoke-test.py build/compose/binaries/main/app/PSD2Live
  ```
- **独立用户目录启动 GUI**（避免影响本机已安装版本的工作区与 `~/.psd2live/preferences.json`）：
  ```bash
  ./gradlew writeRunArgs
  "$JAVA_HOME/bin/java" "-Duser.home=$PWD/build/gui-check/home" "-Dpsd2live.prefs.dir=$PWD/build/gui-check/home/prefs" @build/run/jvm.args
  ```
- **Git 插件分发测试**：需本机安装 Git 与 `git daemon`，设置 `PSD2LIVE_PLUGIN_GIT_TEST=1` 后运行 `./gradlew test --tests '*ModifierPluginTest.gitTagsAndCommitsInstallPrebuiltPinnedPackages'`。
- **Host 层与细粒度 GPU 裁剪**：主程序 Gradle 构建与预编译 WASM 默认开启 `cubism-host`（可通过 `-Ppsd2live.cubismHost=false` 关闭）；独立手动 `cargo build` 编译 `runtime/` 时默认特性为 `["host-allocator", "gpu-all"]`（启用 `strip = "symbols"`，不含 Host 层），可通过 `--no-default-features` 配合细粒度 `gpu-*` 特性（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`）或 `--features host-allocator`（`-lite`）按需裁剪，详见 [外部运行库与 Host 配置](EXTERNAL_SDK_SETUP.md)。修改原生代码后可运行 `cargo check --locked --manifest-path runtime/Cargo.toml --no-default-features` 与 `cargo test --locked --manifest-path native/desktop-host/Cargo.toml` 做快速校验。
- **外部示例素材**：由 [psd2live-examples](https://github.com/tsunehimatoi/psd2live-examples) 与 `tools/examples/fixtures.lock.json` 固定版本与哈希，使用 `python tools/examples/fetch.py --case <id>`（或 `--all`）下载至 `examples/<id>/`。

---

## 4. 开发检查工具

`src/test/kotlin/io/github/psd2live/tools/` 中的手动目视检查与诊断工具仅在设置 `PSD2LIVE_TOOLS=1` 时编译并运行（日常 `./gradlew test` 自动跳过），输出统一写入 `build/tools/`：

```bash
PSD2LIVE_TOOLS=1 PSD2LIVE_SAMPLE=tml ./gradlew test --tests "io.github.psd2live.tools.ExportGoldenTool"
```

| 类别 | 代表工具 | 用途 |
| --- | --- | --- |
| 导出与金样本 | `ExportGoldenTool`、`ExportGoldenComparisonTool`、`LayoutGoldenTool`、`SafetyGoldenTool`、`CubismCoreCheckTool` | 逐字节核对重构前后的导出摘要、几何安全分类与 Cubism Core 一致性 |
| 渲染与视觉对照 | `MotionSheetTool`、`RigReviewTool`、`FitDetectionTool`、`CubismParityTool`、`ShadowVisualTool`、`P2lrtShadowVisualTool`、`DeformerDeletionVisualTool`、`ArtPrimitiveV2VisualTool` | 输出姿态拼图、动作 GIF、特征点拟合叠画与渲染对照图 |
| 网格与骨架 | `MeshTraceTool`、`StructureMeshTool`、`SkeletonAutoViewTool`、`SkeletonBakeDiffTool`、`ModelProfileTool`、`RigStudyTool` | 检查轮廓描边、结构重布点、自动骨架与成品模型剖面 |
| 模拟与运行时 | `SimBakeSuite`、`DirectSimulationReviewTool`、`RuntimeConformanceTool`、`RuntimeSamplesTool`、`DragonBonesFidelityTool`、`WebPlayerCheckTool`、`GodotLayerSamplesTool` | 生成模拟与 Rust/Web/Godot/DragonBones 运行时一致性参考数据 |
| 界面与端到端 | `ExportDialogTool`、`ModalDialogTool`、`CanvasLookSheetTool`、`TextureWorkspaceTool`、`LayoutPanelsTool`、`LayoutWindowTool`、`LinuxWindowModesTool` | 检查弹窗、主题样式、纹理/素材工作区与 Linux 窗口模式 |
| 性能诊断 | `FirstCorrectFrameTool`、`WindowActivationTool`、`CanvasPerfTool`、`PreviewFpsTool`、`CommitPerfTool`、`ModifierPerfTool`、`OpenPerfTool`、`SavePerfTool`、`ExportPerfTool`、`TexturePerfTool` | 测量首帧、画布帧率、提交/打开/保存/导出各阶段耗时 |
| 长端到端场景 | `ExportTargetsScenario`、`GenerateAndRigScenario`、`PaintAndReplaceScenario`、`SplitThenRegenerateScenario`、`Cmo3ImportScenario`、`MotionScenario` | 合成角色上的完整流水线与冷重放验收 |

常用环境变量：`PSD2LIVE_SAMPLE`（`tml`/`ds` 或 PSD 路径）、`PSD2LIVE_GOLDEN_LABEL`（金样本标签）、`PSD2LIVE_TEST_CUBISM_CORE`（官方 Core 动态库路径）、`-Ppsd2live.testHeap=8g`（大模型调大测试堆）。

---

## 5. 代码结构与核心约束

仓库包含根项目与 21 个 Gradle 子模块（见 [`settings.gradle.kts`](../../../settings.gradle.kts)）：

```text
psd2live/
├─ src/main/kotlin/io/github/psd2live/
│  ├─ document/          # 权威像素池、场景态、图集规约与值类型（不依赖 core/project/application/ui）
│  ├─ rig/               # 绑定模型、关键形与变形数据结构
│  ├─ codec/             # 源图与格式编解码
│  ├─ core/              # 生成流水线、修改器栈、插件运行时与质量检查
│  ├─ project/           # WorkspaceDocument、WorkspaceStore 与 .psd2live v3 归档
│  ├─ migration/         # 旧版 v1/v2/legacy 工程的显式一次性转换边界
│  ├─ application/       # WorkspaceRuntime、宿主、命令注册与 schema（不依赖 ui/Compose）
│  ├─ history/           # 分支式 Merkle 撤销 / 重做
│  ├─ agent/             # 本地 MCP 服务与公开操作
│  ├─ help/              # 离线可检索帮助与手册索引
│  ├─ render/            # 编辑画布与 p2lrt 原生 GPU 渲染
│  ├─ ui/                # Compose Desktop 界面、ViewModel、主题、快捷键与交互教程
│  ├─ i18n/              # 四语文案加载（modules/app-core/src/main/resources/i18n/）
│  └─ util/              # 通用工具
├─ format-model/         # 中立绑定 IR（MIT）
├─ format-compile/       # 导出编译框架与损失报告（MIT）
├─ format-eval/          # 运行时求值绑定（MIT）
├─ algorithm-api/        # 独立 JVM 算法契约（MIT）
├─ algorithm-worker/     # 外部算法常驻工作进程宿主机
├─ algorithms/           # 内置算法（binding / geometry / motion / physics / shadow / simulation / swing）
├─ targets/              # 导出目标（cubism / raster / psd / spine / runtime / web / gltf / unity / dragonbones）
├─ extensions/plugin-sdk/           # Python / Rust 插件 SDK 与打包脚本
├─ plugins/              # 原生插件（native-core）
├─ runtime/              # 纯净 Rust 运行时（p2l-runtime，MIT，支持细粒度 gpu-* 裁剪）、Web / Godot 绑定
├─ native/               # 桌面 GUI 独立原生宿主库（native/desktop-host -> psd2live_desktop_host，不进无头包与 MIT 运行时）及可选参考工具
└─ packaging/            # Windows / Linux / macOS 打包与冒烟脚本
```

### 核心不变式

- **模块与层依赖**：MIT 模块（`format-*`、`targets:*` 中开放目标、`algorithm-api`）不得依赖 GPL 模块；根项目包边界由 `LayerDependencyTest` 强制检查，禁止把流水线或业务逻辑写进 Compose 界面。
- **单一权威状态与显式迁移**：像素唯一存于 `AssetPool`，场景/图层/网格/变形器/绑定唯一存于 `SceneState`，图集排布唯一存于 `AtlasSpec`，借助不可变结构共享写入 Merkle 历史树；旧版格式统一在 `migration/` 入口一次性转换，活跃主干代码禁止维护双副本或残留旧重放路径（由 `SingleStateArchitectureContractTest` 与 `LayerDependencyTest` 守卫）。GUI 与 MCP 共用同一套操作，详见 [文档层](../spec/DOCUMENT_LAYER.md)。
- **四语同步**：新增界面文案须同时更新 `Messages{,_zh_CN,_ja,_ko}.properties`（`CatalogContractsTest` 校验）；内置手册须同步 `manual/{zh,en,ja,ko}/`（`ManualTest` 校验）；功能更新须同步 `src/main/resources/whatsnew/<语言>.md`（`WhatsNewTest` 校验）。
- **交付核对**：导出运行时模型时须完整交付 `.model3.json` 引用的全部文件；`.psd2live.json` 仅为诊断报告，继续编辑请保存 `.psd2live` 工程。

### 数据流与常见功能开发配方

```mermaid
flowchart LR
    Doc["WorkspaceDocument<br/>(AssetPool + SceneState + AtlasSpec + 设置)"] --> Eval["修改器栈与场景求值<br/>(Immediate-Mode 单一权威状态)"]
    Eval --> IR["RigIrCompiler -> RigIR"]
    IR --> Export["ExportTarget<br/>(Cubism / p2lrt / Web / Unity / 视频)"]
```

- **新增编辑操作**：在 `document/scene/` / `core/` 更新确定性权威状态变更 → 在 `application/operations/WorkspaceAuthoringOperations.kt` 注册操作与严格 `requestSchema`/`resultSchema` → UI 连续拖拽用 `beginEditorGesture` / `beginEditorField` 走同一命令 → 补齐撤销/重做与保存重开测试。
- **新增 UI 与快捷键**：复用 `LocalToolColors` / `LocalToolTypography` / `PanelChrome` / `Compact*`，快捷键只登记在 `ui/state/prefs/ShortcutRegistry.kt`，四语文案同步写入 `Messages*.properties`。
- **新增生成器或导出目标**：生成器在 `core/DocumentGenerators.kt` 登记并接入 `GeneratedOverrides`；导出目标实现 `:format-compile` 的 `ExportTarget` 契约，不引入时间戳或随机 ID。
- **常用契约测试**：`LayerDependencyTest`（模块与包边界）、`SingleStateArchitectureContractTest`（单一权威状态与无旧路径残留）、`CatalogContractsTest`（四语键集与操作契约）、`ManualTest`（内置帮助四语与 `mcp.txt` 映射）、`ProjectFormatV3Test`（归档拆分无损）、`P2lRuntimeValidationTest`（Rust 运行时与 C ABI）与 `pluginBuildTest`（插件端到端构建）。

---

相关：[贡献指南](../../../.github/CONTRIBUTING.md) · [插件开发与热重载](PLUGIN_DEVELOPMENT.md) · [外部运行库与 Host 配置](EXTERNAL_SDK_SETUP.md) · [CI 与发行](CI_RELEASE.md) · [`build.gradle.kts`](../../../build.gradle.kts)
