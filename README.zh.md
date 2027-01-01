<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <strong>中文</strong> · <a href="README.ja.md">日本語</a> · <a href="README.ko.md">한국어</a></sub></p>

# <img src="docs/branding/psd2live.svg" alt="" width="34" align="absmiddle">&nbsp; PSD2Live

**自由开源的 2D 绑定与动画套件** —— 为创作者、AI 与开发者提供开放完整的底层能力。既可在桌面编辑器中独立创作、按需辅以轻量自动起手，也可通过无头引擎接入 Agent 管线、以开源运行时嵌入应用与渲染宿主，并兼容 Cubism 生态。

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?style=flat-square&label=%E7%89%88%E6%9C%AC&labelColor=1f2937&color=2563eb)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/tsunehimatoi/psd2live/total?style=flat-square&label=%E4%B8%8B%E8%BD%BD&labelColor=1f2937&color=059669)](https://github.com/tsunehimatoi/psd2live/releases)
[![Stars](https://img.shields.io/github/stars/tsunehimatoi/psd2live?style=flat-square&label=Stars&labelColor=1f2937&color=d97706)](https://github.com/tsunehimatoi/psd2live/stargazers)
[![License](https://img.shields.io/badge/GPL--3.0%20%2F%20MIT-475569?style=flat-square&label=%E8%AE%B8%E5%8F%AF&labelColor=1f2937)](#许可)<br>
[![p2l-runtime](https://img.shields.io/github/v/release/tsunehimatoi/p2l-runtime?style=flat-square&logo=rust&logoColor=white&label=p2l-runtime%20%C2%B7%20%E8%BF%90%E8%A1%8C%E6%97%B6%20%28MIT%29&labelColor=1f2937&color=ea580c)](https://github.com/tsunehimatoi/p2l-runtime)
[![p2l-player](https://img.shields.io/github/v/release/tsunehimatoi/p2l-player?style=flat-square&logo=github&logoColor=white&label=p2l-player%20%C2%B7%20%E7%8B%AC%E7%AB%8B%E9%A2%84%E8%A7%88%E5%99%A8%20%28MIT%29&labelColor=1f2937&color=7c3aed)](https://github.com/tsunehimatoi/p2l-player)

[**下载**](https://github.com/tsunehimatoi/psd2live/releases/latest) &nbsp;·&nbsp; [快速开始](#快速开始) &nbsp;·&nbsp; [体系总览](#体系总览) &nbsp;·&nbsp; [运行时与预览器](#运行时与预览器) &nbsp;·&nbsp; [文档](#文档) &nbsp;·&nbsp; [更新日志](docs/zh/CHANGELOG.md) &nbsp;·&nbsp; [讨论区](https://github.com/tsunehimatoi/psd2live/discussions) &nbsp;·&nbsp; [**README4AGENT**](README4AGENT.md)

<img src="docs/imgs/readme/workspace-edit.webp" alt="PSD2Live 桌面编辑器：实时画布与遮罩关系预览、带部件缩略图的层级树、非破坏性修改器栈与二维参数面板" width="100%">

| 面向 | 推荐入口 | 跳转 |
| --- | --- | --- |
| **创作者** | 使用 `p2l-desktop` 完成 2D 建模绑定、布料模拟、逻辑图与动画精修，按需辅以轻量自动起手 | [下载](#下载) · [快速开始](#快速开始) · [桌面编辑器](#桌面编辑器) · [能力演示](#能力演示与一致性验证) |
| **应用与引擎开发者** | 嵌入 MIT 许可的 `p2l-runtime`、使用 `p2l-player` 预览模型，或基于中立 `RigIR` 编译多端产物 | [体系总览](#体系总览) · [运行时与预览器](#运行时与预览器) · [导入与导出](#导入与导出) · [多语言绑定](runtime/bindings/README.zh.md) |
| **AI 与批处理自动化** | 通过 `p2l-cli`、`p2l-mcp` 或 `p2l companion` 调用无界面核心引擎与可回退编辑历史 | [无头引擎与 Agent](#无头引擎与-agent) · [**README4AGENT.md**](README4AGENT.md) |
| **插件开发与源码贡献** | 基于 `plugin-sdk` 编写算法/修改器插件、接入外部图像管线，或从源码构建与参与开发 | [修改器与插件](#修改器与插件) · [`extensions/plugin-sdk/`](extensions/plugin-sdk/) · [从源码构建](#从源码构建) |

---

## 体系总览

PSD2Live 以无界面编辑内核与中立绑定 IR（`RigIR`）为底座，拆分为面向桌面创作、命令行与 Agent 自动化、运行时嵌入及日常预览的独立组件——按需组合，互不强耦合：

- **无界面内核与三端同源**：统一的权威像素、场景与图集状态（`AssetPool` / `SceneState` / `AtlasSpec`）、非破坏性修改器与分支式 Merkle 历史均在 `Editor Core` 内直接维护，旧版工程在入口做显式一次性迁移；`p2l-desktop`（含托盘 `p2l companion`）、`p2l-cli` 与 `p2l-mcp` 共用同一套操作接口。
- **中立中间表示（`RigIR`）**：手工编辑与修改器计算结果先统一编译为 `RigIR`（`format-model` / `format-compile`，MIT），统一父子局部坐标空间（画布、弯曲格点、旋转局部坐标系）、多维稀疏关键形网格、合成树与扩展原语，再由各目标模块导出为 `.p2lrt`、Cubism 格式或图像/视频并生成损失报告。
- **共享求值与运行时（`p2l-runtime`）**：独立的纯 Rust 库（MIT），负责参数求值、物理、交互与多后端渲染，通过 C 接口嵌入外部宿主与 `p2l-player`；编辑器自身也经 `:format-eval` 调用同一个库完成画布求值、实时预览与离线烘焙。

```mermaid
flowchart LR
    subgraph ENTRY["前端与接口"]
        GUI["p2l-desktop（桌面编辑器 · companion）"]
        CLI["p2l-cli（批处理 · server · call）"]
        MCP["p2l-mcp（HTTP / Stdio）"]
    end

    subgraph CORE["无界面核心引擎"]
        PIPE["编辑器 Core（统一素材 · 场景 · 图集 · 历史）"]
        MOD["修改器栈（内置算法 · plugin-sdk · 外部桥接）"]
        PIPE <--> MOD
    end

    subgraph IR["中立 IR 与编译（MIT）"]
        RIGIR["RigIR → 目标编译 / 烘焙 + 损失报告"]
    end

    subgraph RT["p2l-runtime（MIT · Rust）"]
        EVAL["求值 · 物理 · 交互"]
        RENDER["渲染后端 · C 接口 · 可选 Host"]
        EVAL --> RENDER
    end

    subgraph OUT["运行、预览与多目标输出"]
        PLR["p2l-player（独立轻量预览器）"]
        APP["自有应用 · 游戏引擎 · Web"]
        CUB[".cmo3 / .can3 / .moc3 / VTS"]
        MEDIA["序列帧 · 视频 · 分层 PSD"]
    end

    GUI <--> PIPE
    CLI <--> PIPE
    MCP <--> PIPE
    PIPE --> RIGIR
    RIGIR -->|".p2lrt"| EVAL
    RIGIR --> CUB
    RIGIR --> MEDIA
    RENDER --> PLR
    RENDER --> APP
    EVAL -.->|":format-eval 画布与预览"| GUI
    CUB -.->|"导入 / 可选 Host"| PIPE
```

| 组件 | 定位与职责 | 位置 / 入口 | 许可 |
| --- | --- | --- | --- |
| **编辑器 Core** | 无界面核心：统一管理素材/场景/图集权威状态、变形原语、旧档迁移与分支历史 | `src/.../{document,rig,core,project,migration,history,application}` | GPL-3.0 |
| **中立 IR 与编译层** | `RigIR` 模型、求值桥接与多目标导出编译框架（含结构化损失报告） | `format-model` · `format-compile` · `format-eval` · `targets/*` | MIT（`targets/{cubism,psd}` 代码为 GPL-3.0；涉 Cubism 格式须另遵守[第三方声明](#第三方格式与组件说明notice)） |
| **修改器与插件** | 非破坏性修改器栈、内置算法模块与多语言插件 SDK / 外部桥接 | `core/modifier` · `algorithms/*` · [`extensions/plugin-sdk/`](extensions/plugin-sdk/) · [`bridges/`](extensions/comfyui-bridge/README.md) | MIT（SDK/API）/ GPL-3.0 |
| **`p2l-desktop`** | 模块化桌面 2D 绑定与动画编辑器；支持 `p2l companion` 托盘单面板弹窗模式 | `p2l` / `p2l-desktop` / `p2l companion` | GPL-3.0 |
| **`p2l-cli`** | 无界面命令行引擎：守护进程（`server`）、参数化调用（`call`）、离线检索（`help`）与批量导出 | `p2l` / `p2l-cli` | GPL-3.0 |
| **`p2l-mcp`** | 面向 AI Agent 的本地 MCP 接入层，与桌面端共享操作接口与原子事务提交 | `p2l mcp` / `p2l-mcp`（[README4AGENT](README4AGENT.md)） | GPL-3.0 |
| **`p2l-runtime`** | 独立纯 Rust 嵌入运行时：`.p2lrt` 读取、求值、物理、交互、渲染后端与 C 接口 | [`runtime/`](runtime/) · [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT |
| **`p2l-player`** | 基于 `p2l-runtime` 的独立轻量跨平台模型预览器（无需 JVM） | [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player) | MIT |

---

## 桌面编辑器

独立完整的 2D 绑定与动画工作台（入口 `p2l` / `p2l-desktop`），将画布、层级树、流线网格、纹理预算、修改器栈、图层表、参数面板、素材库、动画与表情、摆锤物理、纹理集、布料模拟、日志、逻辑图与时间轴拆分为 22 个可自由停靠或独立拆窗的模块：

<div align="center">
<img src="docs/imgs/readme/editor-modules-exploded.webp" alt="PSD2Live 桌面编辑器 16 个核心实机面板：工作区侧栏、层级树、流线网格、纹理预算、默认绑定画布、修改器栈、图层表、参数滑块、素材库、动画与表情、摆锤物理、纹理集、布料模拟、日志、逻辑节点图与多轨时间轴" width="960">
</div>

- **素材导入与内建绘画**：支持从空画布、单图/多图、SVG、分层 PSD 或 `.cmo3` 起步；随时拖入新部件与姿态参考图，内置画笔、选区、描边与纹理增强。
- **完整的变形与动画工具**：覆盖网格拓扑编辑与贝塞尔分割、软选择与变形笔刷、弯曲/旋转变形器、多维参数与混合形、正反相遮罩与前后景深分层、摆锤物理、原生骨骼与形变影响、布料模拟及多轨曲线/口型烘焙动画。
- **高效画布与交互**：提供对象/元素聚焦、径向饼菜单、自定义快捷键、图片批量替换与 `F1` 内置交互教程。
- **同库原生 GPU 预览**：编辑画布与预览视口统一由 `p2l-runtime` 原生 GPU 后端驱动，同时支持挂载本地自备的官方运行库进行同屏比对。

---

## 修改器与插件

- **非破坏性修改器与手工共存**：内置流线网格、自动起手、摇摆与布料模拟均作为修改器节点运行；支持在生成结果上直接手工修点（调参重算后手工修正仍保留），定稿时可通过「整洁应用」固化为普通变形器与关键形。
- **多语言插件扩展**：内置算法与外部插件共用同一套公开契约，支持通过 [`extensions/plugin-sdk/`](extensions/plugin-sdk/)（Rust / Python / JVM / WebAssembly）或独立进程编写绑定、几何、物理与管线插件（含 [ComfyUI 桥接](extensions/comfyui-bridge/README.md)）。
- **未授信代码隔离**：打开携带内嵌插件的外部工程时，默认仅展示已保存的静态物化结果，不自动执行未获信任的插件代码。

---

## 无头引擎与 Agent

桌面、伴侣与无头三种运行形态共用同一套工程命令、参数校验与可回退历史：

| 运行形态 | 适用场景 | 接入方式 |
| --- | --- | --- |
| **桌面协同（`p2l-desktop`）** | 创作者边看边改，与外部脚本或 AI 共享实时画布 | 默认监听本地 MCP，可在 **设置 → MCP** 复制配置 |
| **桌面伴侣（`p2l companion`）** | 自动化主导流程，仅按需弹出预览或单个编辑面板 | 托盘常驻，支持按需呼出单面板与一键展开主窗口 |
| **纯无头引擎（`p2l-cli` / `p2l-mcp`）** | 服务器、CI、容器与自动化构建管线 | 独立无头便携包或跨平台 JAR，支持软件渲染与原生 Stdio |

```bash
p2l server start --daemon                      # 启动后台无头实例
p2l call project_open --path ./model.psd2live  # 打开工程
p2l call workspace_overview                    # 查看层级与参数结构
p2l help search modifier                       # 离线检索操作契约与内置手册
p2l export model.psd2live --target p2lrt       # 导出目标格式并写出损失报告
p2l-mcp stdio                                  # 启动原生 Stdio MCP 服务
```

> PSD2Live 只提供确定、可预检（Dry-run）、可回退的底层编辑与编译能力，本身**不内置建模 Skill、审美策略或图像生成模型**。发行包选型、多进程管理与伴侣弹窗协议详见 [**README4AGENT.md**](README4AGENT.md)。

---

## 运行时与预览器

[![p2l-runtime](https://img.shields.io/github/v/release/tsunehimatoi/p2l-runtime?style=flat-square&logo=rust&logoColor=white&label=p2l-runtime%20%C2%B7%20%E8%BF%90%E8%A1%8C%E6%97%B6%20%28MIT%29&labelColor=1f2937&color=ea580c)](https://github.com/tsunehimatoi/p2l-runtime)
[![p2l-player](https://img.shields.io/github/v/release/tsunehimatoi/p2l-player?style=flat-square&logo=github&logoColor=white&label=p2l-player%20%C2%B7%20%E7%8B%AC%E7%AB%8B%E9%A2%84%E8%A7%88%E5%99%A8%20%28MIT%29&labelColor=1f2937&color=7c3aed)](https://github.com/tsunehimatoi/p2l-player)

运行时体系按格式、核心求值渲染库、可选第三方兼容层、终端预览器与引擎绑定分为独立层次（均以 MIT 许可开放，运行模型不依赖编辑器）：

| 层次 | 职责与定位 | 许可与边界 |
| --- | --- | --- |
| **`.p2lrt` 模型容器** | 编译后的二进制交付格式：核心变形层之外，原生骨骼蒙皮、实时布料碰撞、逻辑图与动态表面作为可选扩展共存于同一文件 | 开放格式规范，不含编辑期工程状态（编辑仍保存 `.psd2live`） |
| **`p2l-runtime` 核心库** | [`runtime/`](runtime/) 下的纯净 Rust 库与统一 C ABI 1.9（[`p2l_runtime.h`](runtime/include/p2l_runtime.h)），聚焦纯 2D 分层网格场景（零 Skiko 与编辑器矢量叠加钩子）：实现求值、物理、实时布料、点击测试与逻辑图，内置支持细粒度 Cargo 特性裁剪（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`，默认 `["host-allocator", "gpu-all"]`，`strip = "symbols"`）的 Direct3D 12/11、Metal（macOS/iOS）、OpenGL 3.3 / ES 3.0（含 `p2l_gpu_target_gl_framebuffer`）、Vulkan 1.1+ 及 CPU 软件光栅；宿主也可仅取求值几何接入自有渲染器 | MIT，默认构建零外部专有 SDK 依赖；完整版（`gpu-all`）与精简 `-lite` 桌面 C/C++ SDK、Android、iOS、Web、精简 Godot（`default-features = false`）与 Unity 预编译包发布于 [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) |
| **可选 `.moc3` Host 层** | 可选编译特性（默认关闭）：搭配用户自行获取的官方 `Live2DCubismCore` 时，可在桌面、移动与网页端通过同一套接口加载 `.p2lrt` 与 `.moc3` | MIT 净室适配层；不分发官方 SDK，加载 `.moc3` 须遵守[第三方声明](#第三方格式与组件说明notice) |
| **`p2l-player` 独立预览器** | 独立仓库 [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player)：基于 `p2l-runtime` 的纯 Rust 轻量跨平台预览器（无需 JVM），支持 `.p2lrt` 与 Cubism 模型、透明桌面、置顶、参数滑块与动画播放，视觉风格与 `p2l-desktop` 一致 | MIT，专注日常预览 / 调参 / 动画播放 |
| **语言绑定与引擎集成** | C / C++、Web（WebAssembly + WebGL）、Godot `P2LCharacter` 节点（[`runtime/godot/`](runtime/godot/)）、C# / .NET 与移动端原生工程绑定 | MIT，详见[多语言绑定](runtime/bindings/README.zh.md) |

<details>
<summary><b>平台与 GPU 后端兼容性矩阵（C ABI 1.9）</b>（<code>●</code> 实测+CI · <code>◐</code> 实测 · <code>◇</code> CI · <code>~</code> 理论兼容 · <code>—</code> 不支持）</summary>

<br>

| 后端 | Windows | Linux | macOS | Android | iOS | HarmonyOS NEXT | Web |
| --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Direct3D 12** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Direct3D 11** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Metal** | — | — | ◇<sup>3</sup> | — | ~<sup>5</sup> | — | — |
| **OpenGL 3.3 / ES 3.0** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ◐<sup>6</sup> |
| **Vulkan 1.1+** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3,7</sup> | ◐<sup>4</sup> | ~<sup>5,7</sup> | ~<sup>5</sup> | — |
| **软件光栅** *（`p2l_render` / SW GPU）* | ●<sup>1</sup> | ●<sup>2</sup> | ◇<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ~<sup>6</sup> |

> **符号说明：** `●` 实测 + CI 通过 · `◐` 真机/实卡实测通过（CI 覆盖编译） · `◇` 仅 CI 自动化验证 · `~` 理论兼容（已实现并可编译，待真机实测） · `—` 不支持 / 不兼容。
>
> <sup>1</sup> **Windows**：已在独显与核显双显卡环境实测；CI 另在 WARP 下自动验证 D3D12、D3D11 与软件光栅。  
> <sup>2</sup> **Linux**：已在独显环境实测；CI 在 x86_64 与 ARM64 上通过 Xvfb（Mesa llvmpipe）与 Mesa Lavapipe 自动验证。  
> <sup>3</sup> **macOS**：CI 在 Apple Silicon（启用 Metal API Validation）与 Intel 节点上自动验证 Metal 与软件光栅；macOS OpenGL 已被系统弃用，推荐优先使用 Metal。  
> <sup>4</sup> **Android**：已在 `arm64-v8a` 真机实测（含可选 `cubism-host` 动态加载）；发行 CI 交叉编译 `arm64-v8a`、`armeabi-v7a` 与 `x86_64`。  
> <sup>5</sup> **iOS 与 HarmonyOS NEXT**：iOS 由发行 CI 交叉编译 `P2lRuntime.xcframework`（真机 + 模拟器）；HarmonyOS NEXT 已实现 GLES 3.0 / Vulkan / 软件光栅与可选 Host 路径；二者均待真机实测。  
> <sup>6</sup> **Web**：浏览器端经 `p2l.js`（WebGL）+ `p2l_runtime.wasm` 实测可用，CI 校验 WASM32 编译；原生 `p2l_gpu_*` 后端不适用于 WASM32，CPU `p2l_render` 在 WASM32 下已导出并编译。  
> <sup>7</sup> **MoltenVK**：macOS / iOS 端 Vulkan 经 MoltenVK 适配（`libMoltenVK.dylib` / `libvulkan.1.dylib` 或宿主传入 `vkGetInstanceProcAddr`）。

完整规范见[运行时规范](docs/zh/spec/RUNTIME.md#平台与-gpu-后端兼容性矩阵abi-19)。

</details>

---

## 导入与导出

日常迭代请保存 `.psd2live`（或 `.p2l`）工程。所有导出统一经 `RigIR` 编译并在输出旁生成 `<名称>.<目标>.report.json` 损失报告；按 `Ctrl+G` 导出 Cubism 格式，其余目标在 **文件 → 导出** 或 `p2l export` 中调用：

| 目标 | 输出内容 |
| --- | --- |
| **自有应用 / 引擎 / 网页** | `.p2lrt` 运行时模型包，或可直接打开部署的独立 WebGL 播放页面 |
| **Cubism Editor** | `.cmo3` 工程（含动作时附带配套 `.can3`）；同时支持直接打开既有 `.cmo3` |
| **Cubism 运行时 / VTube Studio** | `.moc3` + `.model3.json` 文件族；VTube Studio 目标自动生成 `.vtube.json` 映射与热键 |
| **图片、视频与分层 PSD** | PNG 序列帧、精灵表、GIF；经 FFmpeg 输出 WebM / MOV / MP4 / APNG / WebP；按指定姿势或源图层导出 PSD |

导出至 `.moc3` / `.cmo3` 时按保真方式分为三档（降级与丢弃项均写入损失报告，完整支持矩阵见[导出目标](docs/zh/spec/EXPORT_TARGETS.md)与文末[第三方声明](#第三方格式与组件说明notice)）：

| 档位 | 含义 | 涵盖能力 |
| :---: | --- | --- |
| **无损** | 目标格式原生支持，或仅作用于编辑期 | 网格、弯曲/旋转变形器、参数、混合形、遮罩、摆锤物理、动作；绘画、拆分与已固化修改器 |
| **烘焙** | 导出时自动采样烘焙为标准关键形、参数或摆锤 | 原生骨骼与形变影响、布料/头发模拟、摇摆生成、变形路径、几何修改器、自动阴影 |
| **仅运行时** | 无法静态烘焙，在 `.p2lrt` / `p2l-runtime`、`p2l-player`、Web 与 Godot 中生效 | 遮挡深度点击测试、模型内逻辑图与状态机、实时布料软抓取与碰撞、动态外部纹理表面 |

---

## 能力演示与一致性验证

> [!NOTE]
> 以下角色示例与交互演示均由自动流程直接生成、未经人工精修，仅用于展示管线与运行时能力；在实际制作中，人工介入与精修仍是决定成片质量上限的关键。点击下方条目展开查看：

<details>
<summary><b>桌面编辑器专职工作区</b>（动画时间轴 · 逻辑节点图 · 纹理集与显存预算）</summary>

<br>

<table>
<tr>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="动画工作区：多轨关键帧摄影表、曲线与实时预览"><br><sub><b>动画与时间轴</b>：多轨摄影表、曲线录制与音频口型烘焙</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-logic.webp" alt="逻辑节点图编辑器、状态机与骨骼覆盖"><br><sub><b>逻辑图与状态机</b>：双模式节点图 / 脚本，编译至运行时执行</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="纹理工作区：纹理集排布与预算面板"><br><sub><b>纹理集与预算</b>：多页图集排布、逐层像素密度与显存估算</sub></td>
</tr>
</table>

</details>

<details>
<summary><b>p2l-runtime 实时交互、多端嵌入与 18 种混合合成</b>（动态表面 · 布料抓取 · Web / Godot）</summary>

<br>

<table>
<tr>
<td width="42%" align="center" valign="middle"><img src="docs/imgs/readme/runtime-interactive.webp" alt="p2l-runtime 运行时综合演示：动态纹理表面映射、实时布料拉扯与碰撞、像素级点击测试与内置逻辑图" width="310"></td>
<td width="58%" valign="top">

- **动态外部纹理表面**：外部帧流映射到模型部件，原生参与形变、混合模式、遮罩裁切与 UV 点击回传（如模型内可交互屏幕或瞳孔折射）。
- **实时布料与碰撞交互**：运行端实时布料求解，支持直接抓取回弹与碰撞体防穿模。
- **精准拾取与内置逻辑**：像素级 Alpha 遮挡点击测试直连模型内逻辑图与状态机，直接驱动表情、口型与状态流转。
- **纯 Rust / WASM 单一管线**：单管线完成求值、交互与合成渲染，无外部 DOM 叠加层与额外回读开销。

</td>
</tr>
</table>

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="网页播放器在浏览器中播放示例角色"><br><sub>Web（WebAssembly + WebGL）</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot 中的 P2LCharacter 节点"><br><sub>Godot 节点（GDExtension）</sub></td>
</tr>
</table>

![18 种颜色混合模式、正反相遮罩、离屏隔离组与透明度合成跨宿主一致性对比](docs/imgs/readme/runtime-blend.webp)

</details>

<details>
<summary><b>求值与跨格式一致性核验指标</b>（顶点 · 透明度 · 绘制序列 · 颜色 · 物理 · RGBA 合成）</summary>

<br>

编辑器 CPU 求值器、`RigIR` 求值器与 Rust `p2l-runtime`（含 `.p2lrt` 多编码变体、工程 / `.moc3` 往返及可选 Host 链路）在静止姿态、参数极值、随机非关键点（Off-keyform）组合姿态与连续物理步进下按以下指标核对：

| 指标 | 核验范围 | 精度与一致性 |
| --- | --- | --- |
| **顶点坐标（`VtxNorm` / `VtxPx`）** | 多层 Warp / Rotation 交叉嵌套、稀疏关键形网格、混合形与限制曲线、格点外推及原生骨骼关键点在随机非关键点姿态下的顶点位置 | 常规画布内姿态 `< 0.01 px`（归一化误差 `≤ 10⁻⁵` 量级；一致性阈值 `≤ 0.02 px` 或单精度 `f32` 参数微扰界） |
| **不透明度（`Opacity`）** | 普通变形器非钳制累乘、混合形局部 `[0, 1]` 先行钳制、部件关键形范围门控及最终网格输出 | `< 1 × 10⁻⁴`（同精度求值器间 `≤ 10⁻⁶`） |
| **绘制值与渲染序列（`DrawOrder` / `RenderOrder`）** | 动态绘制顺序插值、混合形独立取整（`floor(v + 0.001)`）、同值树序保持及零透明度离屏隔离组剔除 | 绘制值误差 `< 1 × 10⁻³`；实际渲染序列一致（仅 `1 ULP` 浮点临界平局点除外） |
| **乘算色与屏幕色（`Color`）** | 变形器、部件与网格的乘算色 / 屏幕色通道插值与级联 | `< 1 × 10⁻⁴` |
| **物理与动态步进（`Physics` / `Sim`）** | 多段摆锤链在固定与抖动步长下的连续多帧积分；实时布料求解器连续动态轨迹 | 摆锤输出逐帧偏差 `≤ 2 × 10⁻⁵`；独立布料求解器逐帧坐标逐位一致（`0`） |
| **预乘 RGBA 合成与编码（`RGBA`）** | D3D12 / D3D11 / Metal / Vulkan / OpenGL·ES / 软件后端的 18 种颜色混合 × Alpha 混合、正反相遮罩、背面剔除与嵌套离屏隔离组光栅化；未压缩 / deflate / zstd 容器解码 | GPU 与参考软件光栅逐像素对齐；不同容器编码加载后结构与求值逐位一致 |

核验工具：`RuntimeConformanceTool`、`p2lrt-conformance`、`P2lrtFullFeaturePipelineTest`、`FullPipelineFeatureMatrixTest`、`full_feature_gpu_conformance`、`multi_gpu_backend_conformance` 与 `CubismParityTool`（规范见[运行时](docs/zh/spec/RUNTIME.md)与[导出目标](docs/zh/spec/EXPORT_TARGETS.md)）。

</details>

<details>
<summary><b>物理与 2D 布料模拟</b>（烘焙导出 vs. .p2lrt 实时求解）</summary>

<br>

在网格上直接绘制固定点权重与空间碰撞区，驱动头发、裙摆、袖子与丝带自然滞后并回摆：导出 Cubism 时烘焙为标准关键形与摆锤链，在 `.p2lrt` 中由 `p2l-runtime` 实时求解。

![2D 布料与头发模拟对比（自上而下：tml / ds；自左向右：关闭模拟 / 烘焙导出至 Cubism / .p2lrt 实时物理 / 顶点固定权重图）](docs/imgs/readme/sim-strip.webp)

</details>

<details>
<summary><b>可选辅助：自适应流线网格</b>（低面数轮廓贴合与主干/边带密度预调）</summary>

<br>

流线拓扑引擎结合暗褶中心线、同伦骨架与零裁切外包络，兼顾低面数与复杂轮廓贴合，支持在导入阶段与画布中逐层调节主干预算与多圈轮廓保护边带。

![自适应流线网格在典型角色部件上的拓扑展示](docs/imgs/readme/mesh-showcase.webp)

![解耦主干预算（50% / 100% / 200%）与多层轮廓保护边带（1 / 2 / 3 圈）对比](docs/imgs/readme/mesh-budgets.webp)

</details>

<details>
<summary><b>可选辅助：轻量自动起手</b>（快速生成初始框架，手工精修跨重生成保留）</summary>

<br>

需要快速搭建基础框架时，导入分层 PSD（自动识别中/英/日/韩图层名）即可生成自适应网格、标准头部九轴转向、五官参数、自动阴影、基础动作与物理；后续手工精修在重新调整参数后依然保留。

![头部参数空间九宫格初始姿态演示](docs/imgs/readme/rig-head.webp)

![五官基础表情参数初始变形演示](docs/imgs/readme/rig-face.webp)

</details>

---

## 下载

前往 [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest) 获取最新版本，变更记录见[更新日志](docs/zh/CHANGELOG.md)。

| 平台 | 发行包 | 说明 |
| --- | --- | --- |
| Windows（x64 / ARM64） | 安装版 EXE、便携版 ZIP、无头便携版 ZIP | 自带 JRE 与原生 `p2l-runtime`；安装器可选注册 `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` 至 `PATH`；视频导出自动识别系统 FFmpeg 或在设置 / `p2l ffmpeg` 中按需安装 |
| Linux（x86_64 / arm64） | Deb、tar.gz、无头便携版 tar.gz | 自带 JRE 与原生 `p2l-runtime`，支持 X11 与原生 Wayland |
| macOS（ARM64 / x86_64） | DMG、无头便携版 tar.gz | 自带 JRE 与原生 `p2l-runtime`；未公证构建首次启动请在访达中右键打开 |
| 跨平台无头包 | `PSD2Live-*-headless.jar` | 需本机 Java 25 环境，面向服务器、CI 与 Agent 管线 |
| 独立运行时（`p2l-runtime`） | C/C++ SDK（完整版 & `-lite`）、Android NDK、iOS XCFramework、Web/WASM、Godot 4、Unity UPM | 以 MIT 许可独立发布于 [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest)，同时提供纯 `.p2lrt` 标准版与 `-cubism-host` 变体 |

<details>
<summary>升级与卸载说明</summary>

- **升级**：安装到原有目录即可，旧版配置与数据自动迁移。
- **卸载**：默认保留用户设置与工程文件，可按需选择清除应用数据。

</details>

## 快速开始

1. **选择起点**：在开始页选择 **从空画布开始** 自由拼装素材，或 **打开** `.psd2live` / `.p2l` / `.cmo3` / 分层 `.psd`（体验示例可下载 [TML 示例包](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip)，打开 `tml/psd-input/tml.psd`）。
2. **引导建项**：导入 PSD 时可选择手动建模或轻量自动起手，并在向导中预调拆分、部位归属与网格密度。
3. **预览与精修**：在预览视图检查动作、物理与交互效果，回到编辑画布逐项精修网格、权重、修改器与变形器。
4. **保存与导出**：`Ctrl+S` 保存工程，`Ctrl+G` 导出 `.cmo3` / `.moc3`，或在 **文件 → 导出** 输出 `.p2lrt`、网页与视频。

按 `F1` 打开内置交互教程；详细操作见[操作速查](docs/zh/guide/USER_GUIDE.md)与 [PSD 素材规范](docs/zh/spec/PSD_LAYER_SPEC.md)。

## 从源码构建

需要 JDK 25 与仓库自带 Gradle Wrapper；本机安装 Rust 工具链时会自动编译 `p2l-runtime` 与桌面 GUI 专用的独立原生宿主库 `native/desktop-host`（`psd2live_desktop_host`，不打包进无头发行包与 MIT `p2l-runtime`；Windows / Linux / macOS 无 `cargo` 时默认从 `runtime-prebuilt` 下载并校验 SHA-256，不可用时自动回退至内置 JVM 求值器）。

```bash
# 启动桌面编辑器（Windows：.\gradlew.bat run 或 tools/run-gui.bat）
./gradlew run

# 拉取公开示例并从命令行生成 / 导出
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# 运行测试 / 打包当前平台安装产物
./gradlew test
./gradlew packageDistributionForCurrentOS
```

更多构建参数与模块边界见[开发与命令行](docs/zh/guide/DEVELOPMENT.md)。

## 文档

- **上手与编辑**：[操作速查](docs/zh/guide/USER_GUIDE.md) · [画布编辑](docs/zh/guide/CANVAS_EDITOR.md) · [素材与 Layout](docs/zh/guide/LAYOUT.md) · [前后分层](docs/zh/guide/DEPTH_SPLIT.md) · [动画与烘焙](docs/zh/guide/ANIMATION.md) · [预设与修改器](docs/zh/guide/MODIFIERS.md)
- **绑定、模拟与扩展**：[骨骼与姿态](docs/zh/guide/SKELETON.md) · [摇摆生成](docs/zh/guide/SWING.md) · [物理](docs/zh/guide/PHYSICS.md) · [模拟与烘焙](docs/zh/guide/SIMULATION.md) · [MCP 接口](docs/zh/agent/MCP_AUTHORING.md) · [算法插件](docs/zh/guide/ALGORITHM_PLUGINS.md) · [插件开发](docs/zh/guide/PLUGIN_DEVELOPMENT.md)
- **格式与技术规范**：[PSD 素材规范](docs/zh/spec/PSD_LAYER_SPEC.md) · [变形器与参数](docs/zh/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [导出目标](docs/zh/spec/EXPORT_TARGETS.md) · [运行时](docs/zh/spec/RUNTIME.md) · [`.p2lrt` 格式](docs/zh/spec/P2LRT_V2.md) · [工程格式](docs/zh/spec/PROJECT_FORMAT.md) · [插件协议](docs/zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

完整索引见[文档目录](docs/README.md)，公开示例见[示例仓库](https://github.com/tsunehimatoi/psd2live-examples)，后续规划见[路线图](docs/zh/ROADMAP.md)。

## 参与贡献

- **[GitHub Issues](https://github.com/tsunehimatoi/psd2live/issues)**：反馈可复现的软件缺陷、导出或绑定回归（请附系统、复现步骤与日志）。
- **[GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)**：使用答疑（`Q&A`）、作品展示（`Showcase`）、插件交流（`Plugins & Modifiers`）与方案讨论（`RFCs`）。
- **推荐贡献方向**：基于 `plugin-sdk` 开发独立算法 / 修改器插件；基于 `p2l-runtime` 编写轻量宿主集成示例；向[示例仓库](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)投稿开放授权立绘、拓扑基准或改进四语文档。
- **提交代码**：请先阅读 [CONTRIBUTING.md](.github/CONTRIBUTING.md) 并确认 `./gradlew test` 通过；新编辑能力须支持随工程保存与重放。
- **赞助与捐赠**：如果这个工具帮到了你，欢迎查看[赞助与捐赠](docs/zh/SPONSOR.md)。

## 许可

| 本仓库代码范围 | 开源许可 |
| --- | --- |
| 桌面与无头主程序（含桌面 GUI 原生桥接 `native/desktop-host`）、外部工作进程与内置算法模块（`algorithm-worker`、`algorithms/*`）、Cubism 与 PSD 目标实现模块（`targets/cubism`、`targets/psd`） | [GPL-3.0](LICENSE) |
| 中立绑定 IR（`format-model`）、求值桥接（`format-eval`）、编译框架（`format-compile`）、算法契约（`algorithm-api`）、插件 SDK（`extensions/plugin-sdk/`）、开放导出目标（`targets/runtime`、`targets/web`、`targets/raster` 等 MIT 目标模块）、Rust 运行时 `runtime/`（含 `runtime/godot/`） | MIT，可独立复用 |

应用整体源码以 GPL-3.0 发布，各模块边界详见对应 `LICENSE`、[导出目标规范](docs/zh/spec/EXPORT_TARGETS.md)与 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。请注意：上表仅代表本仓库自身代码的开源许可；凡工作流中涉及第三方专有格式、官方编辑器或官方 SDK 的，须另行遵守下述第三方条款。

### 代码签名政策（Code Signing Policy）

Windows 发行包的免费代码签名服务由 [SignPath.io](https://signpath.io/) 提供，代码签名证书由 [SignPath Foundation](https://signpath.org/) 签发。

- **提交者与审查者（Committers & Reviewers）**：仓库维护者（`tsunehimatoi`）。
- **签发审批者（Approvers）**：仓库所有者（`tsunehimatoi`）。
- **隐私声明**：PSD2Live 为本地优先软件，除非由用户明确触发（例如检查更新、按需下载可选组件或主动连接 MCP 客户端），否则不会向任何网络系统传输用户数据。

### 第三方格式与组件说明（Notice）

本项目为独立开源软件，与 Live2D Inc. 无任何隶属、赞助、背书或授权关系。本仓库及全部发行包不包含、亦不分发任何 Live2D Cubism SDK 二进制文件、头文件或专有代码。`Live2D`、`Cubism`、`.cmo3`、`.moc3` 及相关名称与标识为 Live2D Inc. 的商标或注册商标，仅用于客观说明格式互通性。

本项目不授予、不豁免亦不替代任何第三方软件或商业发行许可。凡制作、集成或分发的任一环节涉及 Live2D 软件、SDK 或专有格式的，用户须自行通过官方渠道获取组件并遵守 Live2D Inc. 的适用协议与 EULA（本地配置见[外部 SDK 配置说明](docs/zh/guide/EXTERNAL_SDK_SETUP.md)）：

- `PSD → PSD2Live → .p2lrt`（`p2l-runtime` 与导出模块为 MIT 许可，不涉及 Live2D 协议）
- `PSD → PSD2Live → .moc3`（搭配用户自备 Cubism Core 运行时，须遵守官方 **Cubism SDK 许可、商业发行协议（Publication License）及 EULA**）
- `… → .cmo3 → Live2D Cubism Editor → …`（凡任一环节经由官方编辑器处理，无论最终输出何种格式，均须遵守 **Live2D Cubism Editor EULA**）
