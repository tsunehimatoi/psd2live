<div align="center">

<!-- lang: zh en ko ja -->
<sub>**中文** · [English](README.en.md) · [한국어](README.ko.md) · [日本語](README.ja.md)</sub>

# PSD2Live

**自由开源的 2D 绑定与动画套件**<br>
为创作者、AI 与开发者提供开放完整的底层能力<br>
既可在桌面编辑器中独立创作、辅以轻量的自动起手<br>
也可通过无头引擎接入 Agent 管线、以开源运行时嵌入应用与渲染宿主，并兼容 Cubism 生态

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?style=flat-square&label=%E7%89%88%E6%9C%AC&labelColor=1f2937&color=2563eb)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/tsunehimatoi/psd2live/total?style=flat-square&label=%E4%B8%8B%E8%BD%BD&labelColor=1f2937&color=059669)](https://github.com/tsunehimatoi/psd2live/releases)
[![Stars](https://img.shields.io/github/stars/tsunehimatoi/psd2live?style=flat-square&label=Stars&labelColor=1f2937&color=d97706)](https://github.com/tsunehimatoi/psd2live/stargazers)
[![License](https://img.shields.io/badge/GPL--3.0%20%2F%20MIT-475569?style=flat-square&label=%E8%AE%B8%E5%8F%AF&labelColor=1f2937)](#许可)

[**下载**](https://github.com/tsunehimatoi/psd2live/releases/latest) &nbsp;·&nbsp; [快速开始](#快速开始) &nbsp;·&nbsp; [文档](docs/README.md) &nbsp;·&nbsp; [更新日志](docs/zh/CHANGELOG.md) &nbsp;·&nbsp; [讨论区](https://github.com/tsunehimatoi/psd2live/discussions) &nbsp;·&nbsp; [**README4AGENT**](README4AGENT.md)

<br>

<img src="docs/imgs/readme/workspace-edit.webp" alt="PSD2Live 桌面编辑器：统一绑定画布、层级树与关系标识、非破坏性修改器栈与图层面板" width="900">

</div>

## 体系总览

PSD2Live 以一套中立绑定 IR 与统一核心引擎为底座，拆分为面向创作者、AI 自动化、嵌入集成与日常预览的多个组件——按需组合，互不强耦合：

| 组件 | 定位与核心用途 | 入口 / 仓库 | 许可 |
| --- | --- | --- | --- |
| **`p2l-desktop`** | 完整桌面 2D 绑定与动画编辑器；支持 **`p2l companion`** 托盘伴侣模式，按需弹出单个 Dock 预览或编辑面板 | `p2l` / `p2l-desktop`（本仓库） | GPL-3.0 |
| **`p2l-cli`** | 纯无头命令行引擎：多实例守护进程（`server`）、参数化调用（`call`）、离线手册检索（`help`）与批量导出 / 口型烘焙 | `p2l` / `p2l-cli`（本仓库） | GPL-3.0 |
| **`p2l-mcp`** | 面向 AI Agent 的本地 MCP 接入层（Streamable HTTP 与原生 Stdio 桥接），与桌面端共享分支历史与原子批量提交 | `p2l mcp` / `p2l-mcp`（[README4AGENT](README4AGENT.md)） | GPL-3.0 |
| **`p2l-runtime`** | 纯 Rust 轻量嵌入运行时与统一 C ABI（1.8）：驱动 `.p2lrt` 及可选 `.moc3` Host 适配层，内置多后端原生 GPU 与软件渲染 | [`runtime/`](runtime/) · [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT |
| **`p2l-player`** | 独立轻量的跨平台模型预览器：基于 `p2l-runtime`，支持 `.p2lrt` 与 Cubism 模型、透明桌面、置顶、参数滑块与动画播放 | [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player) | MIT |
| **扩展与生态周边** | 算法 / 修改器代码插件 SDK（[`plugin-sdk/`](plugin-sdk/)）、ComfyUI 桥接（[`bridges/`](bridges/comfyui-psd2live-bridge/README.md)）与社区示例库 | [`psd2live-examples`](https://github.com/tsunehimatoi/psd2live-examples) | MIT / GPL-3.0 |

```mermaid
flowchart LR
    subgraph EXP["前端与接口"]
        GUI["p2l-desktop（桌面编辑器 · companion）"]
        CLI["p2l-cli（批处理 · server · call）"]
        MCP["p2l-mcp（HTTP / Stdio）"]
        CLI --> MCP
    end

    subgraph IN["输入与扩展"]
        SRC["空画布 · 图片 / SVG · PSD · .cmo3"]
        PLG["plugin-sdk · ComfyUI 桥接"]
    end

    subgraph CORE["无界面核心引擎"]
        API["统一操作接口"]
        IR["中立绑定 IR · 修改器栈 · 分支历史"]
        API <--> IR
    end

    subgraph OUT["运行时、预览器与多目标交付"]
        direction TB
        O1[".p2lrt → p2l-runtime（MIT · 多后端 GPU）"]
        O4["p2l-player（独立轻量预览器）· Web · Godot · Unity"]
        O2[".moc3 / .cmo3 → Cubism · VTS"]
        O3["视频 · 序列帧 · PSD · 开放格式"]
        O1 --> O4
        O2 -.->|"可选 cubism-host"| O1
    end

    GUI <-.-> API
    CLI <--> API
    MCP <--> API
    SRC --> IR
    PLG -.-> IR
    IR --> O1
    IR --> O2
    IR --> O3
```

| 面向 | 推荐入口 | 跳转 |
| --- | --- | --- |
| **创作者** | 使用 `p2l-desktop` 完成 2D 绑定、布料模拟、逻辑图与动画精修，需要时辅以轻量自动起手 | [桌面编辑器](#桌面编辑器) |
| **AI 与自动化** | 通过 `p2l-cli` / `p2l-mcp` 或 `p2l companion` 驱动完整底层引擎与可回退分支历史 | [无头引擎与 Agent](#无头引擎与-agent) · [README4AGENT](README4AGENT.md) |
| **开发者与日常预览** | 嵌入 MIT 开源 `p2l-runtime`、直接使用 `p2l-player` 预览模型，或编译导出 Cubism 与多种开放格式 | [p2lrt 运行时与预览器](#p2lrt-运行时与预览器) · [导出与兼容](#导出与兼容) |

> [!NOTE]
> **关于演示素材**：本页中的角色示例与交互演示均由 AI 或自动流程直接生成、未经人工介入，仅用于展示管线与运行时能力。在实际制作中，人工介入与精修仍是提升成片质量的关键环节，演示效果不代表模型质量上限。

---

## 桌面编辑器

独立完整的 2D 绑定与动画创作环境（命令行入口 `p2l` / `p2l-desktop`）——支持从空画布、单图 / 多图、SVG、分层 PSD 或 `.cmo3` 起步，所有编辑以可重放记录与分支历史保存。

<table>
<tr>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="动画工作区：多轨关键帧摄影表、曲线与实时预览"><br><sub><b>动画与时间轴</b>：多轨摄影表、曲线录制与 WAV 口型烘焙</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-logic.webp" alt="逻辑节点图编辑器、状态机与骨骼覆盖"><br><sub><b>逻辑图与状态机</b>：双模式节点图 / 脚本，编译至运行时执行</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="纹理工作区：纹理集排布与预算面板"><br><sub><b>纹理集与预算</b>：多页图集排布、逐层密度与显存估算</sub></td>
</tr>
</table>

- **素材与内建绘画**：随时拖入新部件、SVG 矢量图层与姿态参考图，内置画笔、选区、描边与纹理增强。
- **非破坏性修改器与分支历史**：自由叠加、调参并一键升级修改器，定稿时按需固化为原生对象；支持 Git 风格分支对比与回退。
- **高效画布与层级管理**：对象 / 元素聚焦、径向饼菜单、贝塞尔网格分割，以及遮罩 / 胶水 / 景深三视图关系管理。
- **多端原生 GPU 预览**：Direct3D 12、Metal、OpenGL 与软件渲染统一由 `p2l-runtime` 驱动，并支持本地安装官方 SDK 同屏比对。
- **批处理与自定义**：支持图片批量导出 / 替换（CLI、素材桥接、ComfyUI 桥接）、自定义快捷键、可停靠工作区与 `F1` 交互教程。

### 自适应流线网格

统一流线拓扑引擎结合暗褶中心线、同伦骨架与零裁切外包络，兼顾低面数与复杂轮廓贴合，并支持在导入阶段与画布中逐层预调主干和轮廓边带密度。

![自适应流线网格在典型 Live2D 部件上的拓扑展示：眉毛、脸皮、瞳孔、长后发、翻领上衣、百褶裙、手臂与尾鳍](docs/imgs/readme/mesh-showcase.webp)

![解耦主干预算与多层轮廓边带对比：百褶裙主干预算 50% / 100% / 200%，以及脸皮 1 / 2 / 3 圈轮廓边带](docs/imgs/readme/mesh-budgets.webp)

### 物理与 2D 布料模拟

在网格上直接绘制固定点权重与空间碰撞区，驱动头发、裙摆、袖子与丝带自然滞后并回摆；导出 Cubism 时自动烘焙为原生关键形与摆锤，在 `.p2lrt` 扩展模式下则由 `p2l-runtime` 实时 XPBD 求解器直接驱动。

![2D 布料与头发模拟对比（自上而下：tml / ds；自左向右：关闭模拟 / Cubism 烘焙 / p2lrt 扩展模式实时 XPBD / 顶点固定权重图）](docs/imgs/readme/sim-strip.webp)

### 轻量自动起手

需要快速搭建基础框架时，导入分层 PSD（自动识别中 / 英 / 日 / 韩图层名）即可生成自适应网格、VTS 标准转头（`AngleX ±30°` / `AngleY ±20°`）、五官参数、自动阴影、基础动作与物理；内置预设均基于原图网格与变形器驱动，后续手工精修在重新生成后依然保留。

![头部参数空间：两个示例角色在 AngleX ±30、AngleY ±20 九个组合下的自动起手姿态](docs/imgs/readme/rig-head.webp)

<details>
<summary>展开查看五官参数自动起手效果</summary>

<br>

![五官参数：中性、眨眼、笑眼、惊讶、生气、难过六种状态](docs/imgs/readme/rig-face.webp)

</details>

---

## 无头引擎与 Agent

> [!NOTE]
> PSD2Live **只提供完备的底层基础能力，本身不内置建模 Skill、审美策略或图像生成模型**。你可以自由搭配偏好的 Agent 或外部 Skill，在同一棵可回退的分支历史树上随时审阅、接手或还原。面向 AI Agent 的发行包选型、CLI / MCP 协议与多进程指南见 [**README4AGENT.md**](README4AGENT.md)。

桌面、伴侣与无头三种形态共用完全一致的工程命令、状态机与分支历史，并通过统一命令族入口调用（`p2l` 智能路由、`p2l-desktop` 桌面 GUI、`p2l-cli` 无头控制台、`p2l-mcp` MCP 快捷入口）：

| 运行形态 | 适用场景 | 接入方式 |
| --- | --- | --- |
| **桌面协同（`p2l-desktop`）** | 创作者边看边改，与 AI 共享实时画布 | 默认监听本地 MCP，在 **设置 → MCP** 复制配置 |
| **桌面伴侣（`p2l companion`）** | Agent 主导流程，按需弹出预览或单个面板 | 托盘常驻，支持按需弹窗与一键展开主编辑器 |
| **纯无头引擎（`p2l-cli` / `p2l-mcp`）** | 服务器、CI、容器与云端 Agent | 独立无头便携包或跨平台 Fat JAR，支持软件渲染与原生 `p2l-mcp stdio` |

- **安全可控的协作流**：AI 与人工编辑写入同一棵分支历史树，支持干跑预检、原子批量提交、分支对比与一键回退。
- **完备 CLI 与 MCP 接入**：提供多实例守护进程管理（`server`）、参数调用（`call`）、离线手册检索（`help`）与原生 Stdio 接入，详见 [MCP 使用与接口](docs/zh/agent/MCP_AUTHORING.md)。
- **代码插件扩展**：支持以 JAR、WebAssembly 或外部进程编写自定义绑定、几何、物理与批处理插件并热加载。

---

## p2lrt 运行时与预览器

为清晰解耦格式、核心库、第三方兼容、宿主集成与终端预览，PSD2Live 的运行时体系分为四个独立层次（均以 MIT 许可开放，交付模型不依赖 PSD2Live）：

```mermaid
flowchart LR
    subgraph FMT["1. 模型文件"]
        direction TB
        F1[".p2lrt 分块容器（核心层 + 扩展块）"]
        F2[".moc3 / .model3.json（外部模型）"]
    end

    subgraph CORE["2. p2l-runtime 核心库（MIT · Rust · C ABI 1.8）"]
        direction TB
        R1["求值 · 物理 · XPBD 模拟 · 逻辑图 · 点击测试"]
        R2["原生 GPU（D3D12 / D3D11 / Metal / OpenGL·ES / Vulkan）与软件渲染"]
        H1["3. 可选 .moc3 Host 适配层（对接自备 Cubism Core）"]
    end

    subgraph BIND["4. 预览器、语言绑定与宿主集成"]
        direction TB
        B0["p2l-player（独立轻量跨平台预览器）"]
        B1["C / C++ · .NET / Unity · Android / iOS / HarmonyOS NEXT"]
        B2["Web 播放器（WASM + WebGL）· Godot 4 节点"]
        B3["p2l-desktop 编辑器实时预览"]
    end

    F1 --> R1
    F2 -.-> H1
    H1 -.-> R1
    R1 --> R2 --> BIND
    R1 --> BIND
```

| 层级 | 职责与定位 | 许可与边界 |
| --- | --- | --- |
| **`.p2lrt` 模型文件** | 编译后的分块二进制交付格式：核心层与 Cubism 等价；运行时蒙皮、XPBD 模拟、碰撞体、逻辑图与动态表面作为可选扩展块共存（同文件双模式） | 开放格式规范，不含编辑工程状态（编辑仍保存 `.psd2live`） |
| **`p2l-runtime` 核心运行时** | [`runtime/`](runtime/) 下的纯 Rust 库与统一 C ABI 1.8（[`p2l_runtime.h`](runtime/include/p2l_runtime.h)）：变形求值、摆锤物理、实时 XPBD、逻辑图、点击测试，以及内置 **Direct3D 12、Direct3D 11、Metal（macOS / iOS）、OpenGL 3.3 / ES 3.0、Vulkan 1.1+ 与软件渲染器** | MIT，默认构建零第三方 SDK 依赖 |
| **`.moc3` Host 适配层** | 可选编译特性（默认关闭）：挂载在同一套 C ABI / WASM 接口上，搭配用户自行获取的官方 `Live2DCubismCore` 时，可在 Windows / macOS / Linux / Android / iOS / HarmonyOS NEXT 上同时加载 `.p2lrt` 与 `.moc3` | MIT 净室适配层，仓库与发行包不分发官方 SDK |
| **`p2l-player` 独立预览器** | 独立仓库 [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player)：基于 `p2l-runtime` 的纯 Rust 轻量跨平台预览器，支持 `.p2lrt` 与 `.moc3` / `.model3.json` / `.zip`、透明桌面、置顶、参数滑块与动画播放，视觉风格与 `p2l-desktop` 一致 | MIT，专注预览 / 参数 / 动画播放 |
| **语言绑定与宿主集成** | C / C++ SDK、.NET / Unity、Android / iOS、Web 播放器（WASM + WebGL）、Godot 4 `P2LCharacter`（[`runtime/godot/`](runtime/godot/)），同步发布至 [`p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT，详见[多语言绑定](runtime/bindings/README.md) |

### 实时交互演示

单个 `.p2lrt` 模型由 `p2l-runtime` 直接驱动，以下交互能力均可在 **Web（WASM / WebGL）、桌面端、Unity、Godot、Android** 中统一集成（图中光标为虚拟鼠标）：

<table>
<tr>
<td width="42%" align="center" valign="middle"><img src="docs/imgs/readme/runtime-interactive.webp" alt="p2l-runtime 运行时综合演示：动态纹理表面映射、XPBD 布料拉扯与碰撞、像素级点击测试与内置逻辑图" width="310"></td>
<td width="58%" valign="top">

- **动态外部纹理表面**：外部帧流直接映射到模型部件，原生参与形变、混合模式、遮罩裁切与 UV 点击回传（如可点击屏幕、状态面板或瞳孔画面折射）。
- **实时布料与碰撞交互**：XPBD 头发 / 布料实时求解，支持直接抓取回弹与 2.5D 碰撞体防穿模。
- **精准拾取与内置逻辑**：像素级 Alpha 点击测试直连内置逻辑图与状态机，在模型内直接驱动表情、口型与状态流转。
- **纯 Rust / WASM 统一管线**：单管线完成求值、交互与渲染，无外部 DOM / UI 叠加层与额外回读开销。

</td>
</tr>
</table>

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="网页播放器在浏览器中播放示例角色"><br><sub>网页播放器（WebAssembly + WebGL）</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot 4 中的 P2LCharacter 节点"><br><sub>Godot 4 节点</sub></td>
</tr>
</table>

<details>
<summary>展开查看 p2l-runtime 求值一致性与 18 种混合模式跨宿主对比</summary>

<br>

![运行时与编辑器求值器的一致性对比](docs/imgs/readme/runtime-conformance.webp)

![18 种颜色混合模式、遮罩、隔离组与透明度合成跨宿主一致性对比](docs/imgs/readme/runtime-blend.webp)

</details>

技术细节见[运行时规范](docs/zh/spec/RUNTIME.md)与 [`.p2lrt` 2.0 格式](docs/zh/spec/P2LRT_V2.md)。

---

## 导出与兼容

所有导出统一经中立 IR 编译并生成损失报告；按 `Ctrl+G` 导出 Cubism 格式（3.0–5.3，默认 5.0），其余目标在 **文件 → 导出为** 或命令行 `p2l export` 中调用。

| 目标 | 输出内容 |
| --- | --- |
| **Cubism Editor** | `.cmo3` 工程（含动作时附带 `.can3`），可在官方编辑器中继续精修 |
| **Cubism 运行时 / VTS** | `.model3.json` + `.moc3` 文件族；VTube Studio 目标自动生成 `.vtube.json` 映射与热键 |
| **自有应用 / 引擎 / 网页** | `.p2lrt` 模型包或可直接打开的 WebGL 播放页面 |
| **图片、视频与分层 PSD** | PNG 序列帧、精灵表、GIF；经 ffmpeg 输出 APNG / WebP / MP4 / WebM / ProRes 4444；按当前姿势或源图层导出 PSD |
| **实验性** | Spine 4.2、DragonBones 5.5、glTF 2.0（CLI）；Unity 预制体（GUI） |

导出至 `.moc3` / `.cmo3` 时按保真方式分为三档（降级项写入损失报告）：

| 档位 | 含义 | 涵盖能力 |
| :---: | --- | --- |
| **无损** | Cubism 原生支持，或仅作用于编辑期 | 网格、变形器、参数、摆锤物理、动作；绘画、拆分与自动起手 |
| **烘焙** | 导出时烘焙为原生关键形、参数或摆锤 | 布料 / 头发模拟、摇摆生成、几何修改器、自动阴影 |
| **仅运行时** | 无法烘焙，在 `.p2lrt` / `p2l-runtime`、网页、Godot 与光栅导出中生效 | 深度触摸与遮挡、逻辑图与状态机、2.5D 碰撞与软抓取、动态外部纹理表面 |

> 日常迭代请保存 `.psd2live` 工程（含源素材与完整分支历史）；导出的 `.psd2live.json` 仅为诊断报告，完整支持矩阵见[导出目标](docs/zh/spec/EXPORT_TARGETS.md)。

---

## 下载

在 [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest) 获取最新版本，变更记录见[更新日志](docs/zh/CHANGELOG.md)。

| 平台 | 发行包 | 说明 |
| --- | --- | --- |
| Windows x64 / ARM64 | 便携版 ZIP、EXE、无头便携版 ZIP | 自带运行时，安装器支持注册 `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` 至 PATH；视频导出自动使用 PATH 中的 FFmpeg 或在设置 / `p2l ffmpeg` 中按需下载安装；无头版用于 CLI / MCP 自动化 |
| Linux x86_64 / arm64 | Deb、tar.gz、无头便携版 tar.gz | 自带运行时，支持 X11 与原生 Wayland |
| macOS 13+ | DMG、无头便携版 tar.gz | 自带运行时，未公证时在访达中右键打开 |
| 跨平台无头包 | `PSD2Live-*-headless.jar` | 需本机 Java 25+，面向 CI、服务器与 Agent 管线 |

<details>
<summary>升级与卸载说明</summary>

- **升级**：安装到原有目录即可；3.1.x 及更早版本的安装会被自动迁移并沿用原目录。
- **卸载**：默认保留用户设置与工程文件，可按需选择清除应用数据。

</details>

## 快速开始

1. **选择起点**：在开始页选择 **从空画布开始** 自由拼装素材，或 **打开** `.psd2live` / `.cmo3` / 分层 `.psd`（体验示例可[下载 TML 示例包](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip)，使用 `tml/psd-input/tml.psd`）。
2. **引导建项**：导入 PSD 时可选择自动起手或手动建模，并在向导中预调拆分、部位归属与网格密度。
3. **预览与精修**：在预览视图检查动作与交互效果，回到编辑画布逐项精修网格、权重与变形器。
4. **保存与导出**：`Ctrl+S` 保存 `.psd2live` 工程，`Ctrl+G` 导出 `.cmo3` / `.moc3`，或在 **文件 → 导出为** 输出 `.p2lrt`、网页与视频。

按 `F1` 打开内置交互教程；详细操作见[操作速查](docs/zh/guide/USER_GUIDE.md)与 [PSD 素材与命名](docs/zh/spec/PSD_LAYER_SPEC.md)。

## 从源码构建

需要 JDK 25（Windows 发行包使用 JetBrains Runtime 25），Gradle 使用仓库自带 Wrapper；本机安装 Rust 1.87+ 时会自动构建 `p2l-runtime` 原生运行时，缺失时自动回退至内置求值器。

```bash
# 启动桌面编辑器（Windows：.\gradlew.bat run 或 run-gui.bat）
./gradlew run

# 拉取示例并从命令行生成 / 导出
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# 运行测试 / 打包当前平台安装产物
./gradlew test
./gradlew packageDistributionForCurrentOS
```

更多构建参数与模块说明见[开发与命令行](docs/zh/guide/DEVELOPMENT.md)。

## 文档

- **上手与编辑**：[操作速查](docs/zh/guide/USER_GUIDE.md) · [画布编辑](docs/zh/guide/CANVAS_EDITOR.md) · [素材与 Layout](docs/zh/guide/LAYOUT.md) · [前后分层](docs/zh/guide/DEPTH_SPLIT.md) · [动画与烘焙](docs/zh/guide/ANIMATION.md) · [预设与修改器](docs/zh/guide/MODIFIERS.md)
- **绑定、模拟与扩展**：[骨骼与姿态](docs/zh/guide/SKELETON.md) · [摇摆生成](docs/zh/guide/SWING.md) · [物理](docs/zh/guide/PHYSICS.md) · [模拟与烘焙](docs/zh/guide/SIMULATION.md) · [MCP 接口](docs/zh/agent/MCP_AUTHORING.md) · [算法插件](docs/zh/guide/ALGORITHM_PLUGINS.md) · [插件开发](docs/zh/guide/PLUGIN_DEVELOPMENT.md)
- **格式与技术规范**：[PSD 素材规范](docs/zh/spec/PSD_LAYER_SPEC.md) · [变形器与参数](docs/zh/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [导出目标](docs/zh/spec/EXPORT_TARGETS.md) · [运行时](docs/zh/spec/RUNTIME.md) · [`.p2lrt` 2.0](docs/zh/spec/P2LRT_V2.md) · [工程格式](docs/zh/spec/PROJECT_FORMAT.md) · [插件协议](docs/zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

完整索引见[文档目录](docs/README.md)，示例工程与案例见[示例仓库](https://github.com/tsunehimatoi/psd2live-examples)，后续规划见[路线图](docs/zh/ROADMAP.md)。

## 参与贡献

- **[GitHub Issues](https://github.com/tsunehimatoi/psd2live/issues)**：反馈可复现的软件缺陷、导出或绑定回归（请附版本、系统、复现步骤与日志）。
- **[GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)**：使用答疑（`Q&A`）、作品展示（`Showcase`）、插件交流（`Plugins & Modifiers`）与方案讨论（`RFCs`）。
- **推荐贡献方向**：基于 `plugin-sdk` 开发独立算法 / 修改器插件；基于 `p2lrt` 编写轻量宿主集成示例；向[示例仓库](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)投稿开放授权立绘、拓扑基准或改进四语文档。
- **提交代码**：请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md) 并运行相关测试（`./gradlew test`）；新编辑能力须支持随工程保存与重放。
- **赞助与捐赠**：如果这个工具帮到了你，欢迎查看[赞助与捐赠](docs/zh/SPONSOR.md)。

## 许可

| 部分 | 许可 |
| --- | --- |
| 应用本体、算法契约与内置算法模块（`algorithm-api`、`algorithm-worker`、`algorithms/*`）、Cubism 与 PSD 导出目标（`targets/cubism`、`targets/psd`） | [GPL-3.0](LICENSE) |
| 中立绑定 IR `format-model`、参考求值器 `format-eval`、导出编译框架 `format-compile`、其余导出目标（`targets/raster`、`targets/runtime`、`targets/web`、`targets/spine`、`targets/dragonbones`、`targets/gltf`、`targets/unity`）、Rust 运行时 `runtime/`（含 `runtime/godot/`） | MIT，可单独复用 |

应用整体以 GPL-3.0 发布，各模块许可见对应 `LICENSE` 与[导出目标](docs/zh/spec/EXPORT_TARGETS.md)，第三方声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

### 第三方格式与组件说明（Notice）

本项目为独立开源工具，与 Live2D Inc. 无任何隶属、赞助或授权关系。本仓库及发行包不包含、亦不分发任何 Live2D Cubism SDK 二进制文件、头文件或专有组件。`Live2D`、`Cubism` 等相关名称与标识为 Live2D Inc. 的商标，文中仅用于格式互通说明。

本项目不替代任何第三方软件或商业发行许可。如您选择自行加载官方运行库（详见 [SDK 安装与 Host 编译说明](docs/zh/guide/EXTERNAL_SDK_SETUP.md)）或使用 `.moc3` 等相关格式，请务必自行通过官方渠道获取组件，并确保您的使用及分发行为符合 Live2D Inc. 的适用许可协议及相关版权规定。

- `PSD → PSD2Live → .p2lrt`（`p2l-runtime` 运行时为 MIT 许可）
- `PSD → PSD2Live → .moc3`（适用相关 EULA）
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt`（适用相关 EULA）
