<div align="center">

<!-- lang: zh en ko ja -->
> **中文** · [English](README.en.md) · [한국어](README.ko.md) · [日本語](README.ja.md)

# PSD2Live

**开源的 2D 角色绑定与动画编辑器**

兼顾桌面手工编辑、AI 协作与分层 PSD 自动起手，<br>
再导出到 Cubism、VTube Studio、自带运行时、网页、游戏引擎或视频。

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?label=%E4%B8%8B%E8%BD%BD)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![License](https://img.shields.io/badge/license-GPL--3.0%20%2F%20MIT-blue)](#许可)
[![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20Linux%20%7C%20macOS-lightgrey)](#下载)
[![Cubism](https://img.shields.io/badge/Cubism-3.0%20%E2%80%93%205.3-ff6b9d)](#导出与播放)
[![MCP](https://img.shields.io/badge/MCP-Local%20Server-8a63d2)](#连接-agentmcp)

[下载](https://github.com/tsunehimatoi/psd2live/releases/latest) · [快速开始](#快速开始) · [文档](docs/README.md) · [更新日志](docs/zh/CHANGELOG.md) · [路线图](docs/zh/ROADMAP.md)

</div>

**PSD2Live 是一款免费开源的 2D 角色绑定与动画套件。** 它覆盖完整的 2D 角色制作管线——素材与绘画、网格与变形、绑定、模拟、动画、AI 协作（MCP 与插件扩展）以及多目标编译导出。你可以从空画布手工制作，也可以从分层 PSD 自动生成初版，或与 AI 共同维护同一个工程；所有修改都以可重放的编辑和分支历史保存。

> [!NOTE]
> PSD2Live 不依赖 Cubism Editor。编辑与导出默认使用自带开源求值引擎；大部分发布包附带可选的 Cubism Native 预览器，用于在软件内直接对照官方渲染与物理、保证导出结果一致。非破坏性修改器、2D 模拟、世界光照阴影等 Cubism 没有的功能，在导出时烘焙为原生变形器、参数、关键形与摆锤；交付的模型不依赖 PSD2Live。

## 适合谁

| 你是 | PSD2Live 能做的 |
| --- | --- |
| **需要独立的 2D 绑定与动画编辑器** | 不依赖 Cubism Editor 即可编辑、预览和导出 `.moc3` / `.cmo3`；内置绘画、增补素材、SVG 矢量图层、非破坏性修改器、物理模拟与动画工具 |
| **希望与 AI 协作或跑自动化流程** | 本地 MCP 服务与界面共用同一套底层命令与分支历史树，支持视觉检视、无头运行和代码化修改器插件；在给予 AI 完整能力的同时保留随时回退的退路 |
| **有经验，想省掉重复起手工作** | 网格、变形器链、五官参数、阴影与物理一键生成，再在画布上逐项精修；手工修改以可重放的编辑保存，重新生成后依然有效 |
| **零基础，想快速得到一个能动的模型** | 按命名规范分好图层，导入后选预设即可得到带待机、眨眼、点头、头发物理的模型，直接导出给 VTube Studio 或网页；也可通过程序内帮助与交互教程逐步上手 |
| **要把角色放进自己的程序** | 开源 Rust 运行时 `p2lrt`：C / C++、.NET、Android、网页与 Godot 均可接入，自带软件渲染器；也可导出视频、序列帧与 Spine、glTF、Unity（实验性） |

## 桌面编辑器

即使不使用自动生成，PSD2Live 也可以作为独立的 2D 绑定与动画编辑器使用，覆盖不止于 Cubism 的日常工作流：

- **像 PS 一样随时导入素材与参考图**：无需为了新增部件重新导入整份 PSD，可从空画布开始，或随时拖入新图片作为 ArtMesh 放进层级树，并添加参考图固定在指定姿态下对照修形。
- **编辑器内直接绘画**：内置画笔、橡皮、选区、纯色轮廓填充与边缘描边，补画遮挡或修改边缘无需外部绘画软件参与；应用绘画超出原网格范围时可直接重建网格。
- **原生 SVG 矢量素材与高清化**：支持直接使用 SVG 作为素材，运行时按需渲染为位图并随时调整清晰度或按组拆分；位图层另支持纹理增强（`Ctrl+U`）与 2× SVG 试转。
- **可自由搭配的预设体系**：自由选择、组合、开关、调参并定制喜欢的起点，定稿时随时「应用」固化为原生对象；有经验的用户也**可以不加任何预设从零开始**。
- **画布与绑定工具**：前后分层、按独立网格拆分、变形路径、形变笔刷、完整像素覆盖的自适应自动网格。
- **布料、阴影与动画工具**：利用工具方便地生成 2D 布料与头发模拟（含胶囊障碍物与纹理方向绘制）以及世界光照自动阴影；动画方面支持参数控制器录制、动画模板重映射、物理与本地 WAV 音频口型烘焙。
- **优化的性能与画面控制**：高帧率 GPU 实时合成；Windows 下可自由指定核显或独显，支持切换渲染路径（GPU / 混合 / 全软件）、抗锯齿、纹理过滤、画质预设、帧率上限与省电模式。v3 工程格式支持快速打开、增量保存与非阻塞历史压缩提醒。
- **批处理与自定义工作区**：图片批量导出导入与自动化（CLI / 素材桥接 / ComfyUI 桥接）、自定义快捷键、可停靠多工作区和 `F1` 交互教程。

## AI 协作

> [!NOTE]
> 就目前而言，LLM 还不具备创作审美对齐人类的原创角色的能力，因此不可避免地需要使用者具备一定的基本理解（可通过视频或程序内置帮助与教程学习）。对于 AI 协作，PSD2Live 给予 AI 所有可能的能力、工具与退路，不限制其发挥；若结果不满意，瓶颈在于当前 LLM 自身的审美能力缺失，这一环目前仍需由创作者自行填补。

- **与人类相同的底层接口**：本地 MCP 服务直接调用与桌面界面同一套工程命令与状态机，网格、变形器、参数、修改器、素材（含图层 PNG 批量导出与替换）及导出能力全部开放。
- **视觉与检视工具**：除结构化查询（`workspace_overview`、`workspace_inspect`）外，额外提供按任意参数姿态渲染画面、局部视图与参考对照工具，让具备视觉能力的 Agent 可以看图核对。
- **多平台无头运行**：支持 Windows、Linux 与 macOS，可在无桌面或无 GPU 的 Linux 环境下以无头模式和软件渲染运行，让**云端 Agent（如 Grok Bot、Dot 等）**可以在 Linux 电脑或服务器上自由操作工程与导出。你可以发给你的云端小助手试试，让它用 PSD2Live 为自己制作一个形象（目前大概率会可爱地以一个不完美的 GIF 形式给你看，但 LLM 的能力未来谁知道呢？小众语料的涌现也许也可以期待）。
- **Git 风格历史树作为退路**：AI 的每一步与人类编辑进入同一棵分支历史树，支持试运行（`workspace_preview_edits`）、原子批量提交（`workspace_apply_edits`）以及 MCP 下的分支、日志、对比与回退；即使 AI 出错走得很远，也能随时恢复。
- **用代码编写插件（类似 Mod）**：插件系统支持独立的 JAR 包、WebAssembly 模块以及运行在隔离外部进程中的重型 AI / Python 插件，具备完整的代码表达力与多样性。AI 可以发挥代码能力，按需编写自定义绑定、几何变形、物理或批处理插件并热加载进流程；你也可以自由改造和分享自己的插件（10 MB 以内的轻量外部插件可随 v3 工程内嵌携带；陌生的插件会提示信任，请在确认你可以信任项目或插件来源的情况下点击确认）。

## 自动起手与能力验证

导入分层 PSD 时可识别中 / 英 / 日 / 韩图层名，自动生成自适应网格、3×3 九点风格化转头（VTS 标准 `AngleX ±30°` / `AngleY ±20°`）、头身变形器链、五官参数、世界光照阴影、待机 / 眨眼 / 点头 / 摇头动作、头发物理与布料模拟；也可选择手动建模跳过预设。

以下图片基于[示例仓库](https://github.com/tsunehimatoi/psd2live-examples)中的两份 PSD（身体运动动图另用一份长腿角色工程）：两份示例均在导入时选用「完整」预设、**未经手工修改**，头发与裙摆为烘焙后的模拟。测试图由命令行导出结果生成，界面截图取自真实编辑器窗口的渲染帧。

### 编辑器

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-edit.webp" alt="编辑工作区：左侧工作区导航与层级树、中间编辑画布、右侧非破坏性修改器栈与图层面板"><br><sub><b>编辑与修改器</b>：层级树、画布与非破坏性修改器栈，支持调参、一键升级或应用固化为原生结构</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="动画工作区：动作与表情列表、预览画布、参数面板与动画编辑器"><br><sub><b>动画</b>：动作与表情列表、实时预览与参数面板，支持时间轴、参数录制、模板套用与 WAV 口型烘焙</sub></td>
</tr>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="纹理工作区：纹理集页面上的图块排布、模型预览与纹理面板"><br><sub><b>纹理</b>：在纹理集上排布图块，逐层设定纹理密度</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/start-screen.webp" alt="开始页：统一打开入口、从空画布开始、项目网格浏览与右侧文件信息"><br><sub><b>开始</b>：统一打开 <code>.psd2live</code> / <code>.psd</code> / <code>.cmo3</code> 或从空画布开始，按类型筛选排序并查看文件详情</sub></td>
</tr>
</table>

### 物理与模拟

身体角度依次上下、左右、沿椭圆运动各一轮。头发、裙子、袖子与蝴蝶结由烘焙后的模拟带动，随起伏与转向滞后摆动，停下后回摆。左侧是各部件的 pin 权重：1 跟随身体，0 完全自由，中间值按比例牵引。

<p align="center"><img src="docs/imgs/readme/star-orbit.webp" alt="左：各模拟部件（后发、前发、裙子、袖子、蝴蝶结）的 pin 权重；右：身体角度驱动角色依次上下、左右、椭圆运动，头发与布料随之滞后摆动" width="785"></p>

<p align="center"><img src="docs/imgs/readme/sim-skirt.webp" alt="裙摆特写动图：同样的身体 X / Y 运动，左侧关闭模拟，裙摆僵硬跟随身体；右侧开启烘焙后的布料模拟，裙摆滞后并回摆" width="660"></p>

### 自动绑定

导入即得完整的头部与五官绑定：面部 Warp、五官平面、头发与身体跟随由同一条生成的变形器链驱动。

本人认为 Live2D 这种格式应该尽可能通过**变形**来实现效果，因此自带预设的效果都是从原图变形得来的。理论上可以用差分（切换不同图片显示）来实现表情变化，但我不认同差分的滥用，只在必要的时候使用差分。

![头部参数空间：两个示例角色在 AngleX ±30、AngleY ±20 九个组合下的姿态，均为自动生成、未经手工修改](docs/imgs/readme/rig-head.webp)

![五官参数：中性、眨眼、笑眼、惊讶、生气、难过六种状态](docs/imgs/readme/rig-face.webp)

### 自动 Mesh 拓扑

网格按纹理轮廓生成，孔洞、细桥与尖端各自成环，参数在全局与逐层两级可调。

![拓扑压力测试：一张合成图层包含 20 个圆孔、28 条径向槽、6 孔轮毂、12 根细辐条与 4 条渐细卷须，自动网格逐一贴合；右侧为局部特写](docs/imgs/readme/mesh-stress.webp)

![边缘层数与内部填充的参数矩阵：行为 1 / 2 / 3 层轮廓环，列为分级泊松、自适应四叉树、轮廓铺砌、三角分形四种填充，每格标注顶点数、三角形数与耗时](docs/imgs/readme/mesh-params.webp)

![包络参数：26 根间距 2–10 像素的发丝在包络宽度 0、3、8、20 下的网格，宽度越大，窄缝合并为同一轮廓，顶点越少](docs/imgs/readme/mesh-wrap.webp)

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/mesh-real.webp" alt="编辑器中示例角色长卷发的自动网格"><br><sub><b>实际素材</b>：示例角色的长卷发，轮廓沿每一缕卷发分布</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/sim-weights-hair.webp" alt="模拟模式下后发的固定点权重，顶部红色为固定，向下渐变为蓝色"><br><sub><b>顶点权重</b>：模拟模式在同一网格上显示与刷写固定点权重（红为固定，蓝为自由）</sub></td>
</tr>
</table>

### p2lrt 运行时一致性

Rust 运行时逐一重放编辑器的参考姿势与轨迹；几何、物理、模拟全部一致，不同文件编码读出相同结果。

![运行时与编辑器求值器的一致性：绑定最大顶点误差分布以及物理与模拟一致性](docs/imgs/readme/runtime-conformance.webp)

![混合模式在各宿主上的一致性：18 种颜色混合模式、乘算 / 屏幕色、遮罩与反向遮罩、隔离部件组和 5 种透明度合成模式](docs/imgs/readme/runtime-blend.webp)

## 与 Cubism 的关系

PSD2Live 不依赖 Cubism Editor 运行，同时与 Cubism 格式保持兼容（大部分发布包附带可选的 Cubism Native 预览器以对照官方渲染与物理）。每项能力按它能否进入 Cubism 分三档：

| 档位 | 含义 | 例子 |
| :---: | --- | --- |
| **无损** | Cubism 原生支持，或只影响编辑过程 | 网格、变形器、参数、物理、动作；笔刷、绘画、拆分、自动生成 |
| **烘焙** | Cubism 没有，但能烘焙成关键形、参数或摆锤 | 布料 / 头发模拟、摇摆生成、几何修改器、自动阴影 |
| **仅运行时** | 无法烘焙，只在自带运行时、网页、Godot 和光栅导出中生效 | 规划中的动态光照与风格化渲染，见[路线图](docs/zh/ROADMAP.md) |

导出 `.moc3` / `.cmo3` 时，后两档的内容按目标版本（Cubism 3.0 – 5.3）降级，并写进损失报告。

## 下载

在 [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest) 下载最新版本，各版本变化见[更新日志](docs/zh/CHANGELOG.md)。

| 平台 | 安装包 | 说明 |
| --- | --- | --- |
| Windows 10 / 11 x64 | 便携版 ZIP、EXE | 自带 Java 运行时，支持指定显卡选择，解压或安装后直接运行；另有内置 ffmpeg 的 `-ffmpeg` 版本 |
| Windows 11 ARM64 | 便携版 ZIP、EXE | 自带 Java 运行时；不含 Cubism 原生预览（Live2D 未提供该平台的 Cubism Core），预览使用 PSD2Live 运行时 |
| Linux x86_64 / arm64 | Deb、tar.gz | 自带运行时与 Cubism 原生预览（arm64 为实验性），支持 X11 / GLX 与可选原生 Wayland 窗口；tar.gz 解压后运行 `PSD2Live/bin/PSD2Live` |
| macOS 13 及以上 | DMG | 自带 Java 运行时，打开后拖进“应用程序”；未公证时从网络下载后在访达中右键打开 |

<details>
<summary>升级、卸载与 Linux 说明</summary>

- **升级**：安装到已安装的目录，无需再选路径；3.1.x 及更早的 EXE / MSI 安装会被自动移除并沿用原目录。
- **卸载**：默认保留设置与工作区数据；卸载时可选择一并删除 PSD2Live 数据。已保存的工程文件和用户放在安装目录里的文件始终保留。
- **Linux**：原生预览不支持无 XWayland 的纯 Wayland 和 musl（如 Alpine），这些环境会自动回退到内置渲染。详见 [Cubism Native 预览](docs/zh/guide/CUBISM_SDK_SETUP.md)。

</details>

## 快速开始

1. **准备分层 PSD**。没有自己的素材时，[下载 TML 示例 ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip)，解压并使用 `tml/psd-input/tml.psd`。
2. **导入并选预设**。在开始页点击 **打开**（支持 `.psd2live` / `.psd` / `.cmo3`），或把 PSD 直接拖进窗口。导入引导依次选择模式（算法自动生成 / 手动建模）、拆分、部位与左右归属、预设和脸部风格。第一次可保留「风格化（推荐）」和「标准」，在「脸部风格」页点「完成」建项目。
3. **试动作、做一处修改**。切到「预览」工作区播放 **Nod**（点头）或 **Blink**（眨眼），再回到「编辑」，选一个网格，在「检视面板」拖动不透明度滑块。
4. **保存、重开、导出**。按 `Ctrl+S` 保存 `.psd2live`，再用「文件 → 打开项目」（`Ctrl+O`）打开同一文件，核对刚才的修改。按 `Ctrl+G` 导出 Live2D。Cubism Editor 打开 `.cmo3`，Cubism 播放器从 `.model3.json` 加载整个目录。

按 `F1` 可在程序「帮助」中打开交互教程。完整步骤和常见卡点见[操作速查](docs/zh/guide/USER_GUIDE.md)。完成后可试[算法插件](docs/zh/guide/ALGORITHM_PLUGINS.md)。

### 准备素材

自动生成的质量主要取决于 PSD 分层：

- 眼白、瞳孔、上睫毛分层，瞳孔保留被眼皮遮住的部分；
- 提供张嘴素材（或分出上牙、下牙、舌头）；
- 前发与后发分开，为遮挡区域留余量；
- 身体基本正立，图层效果与文字事先栅格化。

完整命名表见 [PSD 素材与命名](docs/zh/spec/PSD_LAYER_SPEC.md)。未识别的图层会保留，可在界面中手动指定类型。

## 导出与播放

| 去向 | 输出 |
| --- | --- |
| **Cubism Editor** | `.cmo3` 模型工程（含动作时附带 `.can3`），在官方编辑器中检查与精修 |
| **Cubism 运行时** | `.model3.json` + `.moc3` + 纹理、物理、动作等文件族，从 `.model3.json` 加载 |
| **VTube Studio** | `.moc3` 文件族加 `.vtube.json`，面部跟踪映射到标准参数，每个动作一个热键 |
| **自己的程序 / 引擎 / 网页** | `.p2lrt` 模型，用于 C / C++、.NET、Unity、Godot、Android，或可直接在浏览器打开的 WebGL 播放页面 |
| **图片与视频** | PNG 序列帧、精灵表、GIF；APNG、WebP 动图、MP4、WebM、ProRes 4444（经 ffmpeg） |
| **PSD** | 按当前姿势输出分层 PSD，或导出含生成图层的源 PSD |
| **实验性** | Spine 4.2、DragonBones 5.5、glTF 2.0 经命令行导出；Unity 预制体在 **文件 → 导出为** 中 |

`Ctrl+G` 导出 Cubism 格式，目标版本可选 3.0 – 5.3（默认 5.0）；其余在 **文件 → 导出为** 中。详见[导出目标](docs/zh/spec/EXPORT_TARGETS.md)。

> [!IMPORTANT]
> 继续工作请保存 `.psd2live` 工程，它包含原始 PSD、素材、设置、全部编辑与历史分支；导出时附带的 `.psd2live.json` 只是诊断报告。正式交付前请在目标编辑器和运行环境中检查，支持范围见[导出目标](docs/zh/spec/EXPORT_TARGETS.md)。

内置渲染无需任何官方 SDK；[Cubism Native 预览](docs/zh/guide/CUBISM_SDK_SETUP.md)是可选项，用于对照官方运行时的渲染与物理。

## p2lrt 运行时

[`runtime/`](runtime/) 是开源（MIT）的 Rust 运行时，播放导出的 `.p2lrt` 模型。编辑器的软件预览由同一个库求值。

| 项目 | 说明 |
| --- | --- |
| **核心求值** | 与 Cubism 等价的 Warp / Rotation 变形、混合形、Glue、部件与绘制顺序、透明度与颜色通道；与编辑器求值逐姿势一致 |
| **物理与动作** | 按 `physics3.json` 语义的摆锤物理，含风力与稳定；最多 16 层动作按优先级叠加，支持事件与部件 / 整体透明度曲线；多个表情可同时生效 |
| **程序化行为** | 眨眼、呼吸、视线跟随、口型（可由音频驱动）；宿主层可在动作之上叠加外部参数 |
| **高级扩展** | 可选开启：关节运行时蒙皮、精确链接、XPBD 实时布料与头发及碰撞；关闭时结果与核心求值一致 |
| **渲染** | 宿主按头文件绘制规则自行绘制，或调用内置软件渲染器 `p2l_render` 输出 RGBA 图像；支持全部混合模式、遮罩、隔离组与剔除 |
| **宿主集成** | 只读模型供多实例共享；分阶段更新、点击区域、日志与自定义内存分配器；内部错误只使该句柄失效 |
| **文件格式** | `.p2lrt` 2.0 分块容器，核心块与 moc3 一一对应，扩展块可选；支持 deflate / zstd 压缩，确定性写出 |
| **接入方式** | C / C++ [`p2l_runtime.h`](runtime/include/p2l_runtime.h)（可用于 Unreal）、.NET / Unity 绑定、Android、WebAssembly 网页播放器、Godot 4 节点 `P2LCharacter`（[`runtime/godot/`](runtime/godot/)），见[其他语言与平台](runtime/bindings/README.md) |

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="网页播放器在浏览器中播放示例角色，下方有动作、表情和口型控件"><br><sub>网页播放器（WebAssembly + WebGL）</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot 4 中的 P2LCharacter 节点显示示例角色"><br><sub>Godot 4 节点</sub></td>
</tr>
</table>

格式与求值规则见[运行时](docs/zh/spec/RUNTIME.md)与 [`.p2lrt` 2.0 格式](docs/zh/spec/P2LRT_V2.md)。

## 连接 Agent（MCP）

1. MCP 服务默认开启，随 PSD2Live 启动监听 `http://127.0.0.1:23871/mcp`。打开 **设置 → MCP**（标题栏右侧的齿轮）可关闭它，或设置端口、访问令牌和发布的工具集（默认精简）。访问令牌保存在本机用户偏好中。
2. 复制与你的宿主对应的命令或配置（Claude Code、Codex、通用 JSON）。只支持 Stdio 的宿主使用 [`tools/mcp_proxy.py`](tools/mcp_proxy.py)。
3. 让 Agent 先用 `workspace_overview` 读取工程概况、`workspace_inspect` 查看单个对象；未列为工具的操作用 `workspace_list_operations` 查找、经 `workspace_call` 调用。

多项编辑可用 `workspace_apply_edits` 原子提交，也可先用 `workspace_preview_edits` 试运行。接口说明见 [MCP 使用与接口](docs/zh/agent/MCP_AUTHORING.md)，修改器栈用法见[预设与修改器](docs/zh/guide/MODIFIERS.md)。

> [!NOTE]
> MCP 本身不生成图片，新增素材需要宿主具备图像生成能力。

## 从源码构建

需要 JDK 25（Windows 发布包使用 JetBrains Runtime 25，见[开发与命令行](docs/zh/guide/DEVELOPMENT.md)），Gradle 使用仓库自带的 Wrapper。安装了 Rust（cargo，rustc 1.87 及以上）时会同时构建 Rust 运行时；无 cargo 时可回退到内置求值器。macOS 13 及以上用 `./gradlew packageDmg` 打出带运行时的 DMG。

```bash
# 启动 GUI（Windows：.\gradlew.bat run 或 run-gui.bat）
./gradlew run

# 命令行直接从 PSD 生成模型
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"

# 把工程导出为其他格式，例如 GIF
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# 运行测试 / 打当前平台安装包
./gradlew test
./gradlew packageDistributionForCurrentOS
```

源码构建默认使用内置渲染，官方 Cubism SDK 需自行取得并单独构建桥接库。完整 CLI 参数、打包方式与原生预览构建见[开发与命令行](docs/zh/guide/DEVELOPMENT.md)。

## 文档

| 上手 | 绑定与动画 | 参考 |
| --- | --- | --- |
| [操作速查](docs/zh/guide/USER_GUIDE.md) | [骨骼与姿态](docs/zh/guide/SKELETON.md) | [PSD 素材与命名](docs/zh/spec/PSD_LAYER_SPEC.md) |
| [画布编辑](docs/zh/guide/CANVAS_EDITOR.md) | [摇摆生成](docs/zh/guide/SWING.md) | [变形器与参数](docs/zh/spec/DEFORMER_AND_PARAMETER_SPEC.md) |
| [素材与 Layout](docs/zh/guide/LAYOUT.md) | [物理](docs/zh/guide/PHYSICS.md) | [导出目标](docs/zh/spec/EXPORT_TARGETS.md) |
| [前后分层](docs/zh/guide/DEPTH_SPLIT.md) | [模拟与烘焙](docs/zh/guide/SIMULATION.md) | [运行时](docs/zh/spec/RUNTIME.md) · [`.p2lrt` 2.0](docs/zh/spec/P2LRT_V2.md) |
| [动画录制、模板与烘焙](docs/zh/guide/ANIMATION.md) | [算法插件](docs/zh/guide/ALGORITHM_PLUGINS.md) | [工程格式](docs/zh/spec/PROJECT_FORMAT.md) · [文档层](docs/zh/spec/DOCUMENT_LAYER.md) |
| [预设与修改器](docs/zh/guide/MODIFIERS.md) | [MCP 使用与接口](docs/zh/agent/MCP_AUTHORING.md) | [算法插件协议](docs/zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) |
| [开发与命令行](docs/zh/guide/DEVELOPMENT.md) | | [Rig 预设架构](docs/zh/spec/RIG_PRESETS.md) |

全部文档见[文档目录](docs/README.md)，示例素材、工程、制作案例、Prompt 与 Skill 见[示例仓库](https://github.com/tsunehimatoi/psd2live-examples)，后续方向见[路线图](docs/zh/ROADMAP.md)。

## 参与贡献

欢迎提交 Issue、可复现的 PSD、文档修正与代码改进。

也欢迎向[示例仓库投稿](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)，分享素材、工程、制作经验、Prompt 或 Skill。

- **报告问题**：附上版本、操作系统、复现步骤、预期与实际效果，以及日志面板中的相关记录。
- **提交代码**：先运行与改动相关的测试（`./gradlew test`）；新的编辑功能需要能随工程保存并在重开后重放，见[开发与命令行](docs/zh/guide/DEVELOPMENT.md)。

## 许可

| 部分 | 许可 |
| --- | --- |
| 应用本体、引擎 `umamo`、IR 桥接 `umamo-ir-bridge`、算法契约与内置算法模块（`algorithm-api`、`algorithm-worker`、`algorithms/*`）、Cubism 与 PSD 导出目标（`targets/cubism`、`targets/psd`） | [GPL-3.0](LICENSE) |
| 中立绑定 IR `format-model`、参考求值器 `format-eval`、导出编译框架 `format-compile`、其余导出目标（`targets/raster`、`targets/runtime`、`targets/web`、`targets/spine`、`targets/dragonbones`、`targets/gltf`、`targets/unity`）、Rust 运行时 `runtime/`（含 `runtime/godot/`） | MIT，可单独复用 |

应用整体以 GPL-3.0 发布，各模块许可见其 `LICENSE` 与[导出目标](docs/zh/spec/EXPORT_TARGETS.md)。第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，示例素材的使用条件见各自说明。

<sub>PSD2Live 是独立项目，与 Live2D Inc. 无隶属或赞助关系。本仓库不包含、也不分发 Live2D Cubism SDK 的专有组件；Live2D 和 Cubism 是 Live2D Inc. 的商标。</sub>
