<!-- lang: en zh ja ko -->
<p align="right"><sub><strong>English</strong> · <a href="README.zh.md">中文</a> · <a href="README.ja.md">日本語</a> · <a href="README.ko.md">한국어</a></sub></p>

# <img src="docs/branding/psd2live.svg" alt="" width="34" align="absmiddle">&nbsp; PSD2Live

**The Free and Open-Source 2D Rigging & Animation Suite** — open, full-stack core capabilities for creators, AI, and developers. Author standalone in the desktop editor with optional lightweight auto-rigging, or plug into Agent pipelines headlessly and embed the open runtime into apps & rendering hosts — compatible with the Cubism ecosystem.

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?style=flat-square&label=Release&labelColor=1f2937&color=2563eb)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/tsunehimatoi/psd2live/total?style=flat-square&label=Downloads&labelColor=1f2937&color=059669)](https://github.com/tsunehimatoi/psd2live/releases)
[![Stars](https://img.shields.io/github/stars/tsunehimatoi/psd2live?style=flat-square&label=Stars&labelColor=1f2937&color=d97706)](https://github.com/tsunehimatoi/psd2live/stargazers)
[![License](https://img.shields.io/badge/GPL--3.0%20%2F%20MIT-475569?style=flat-square&label=License&labelColor=1f2937)](#license)<br>
[![p2l-runtime](https://img.shields.io/github/v/release/tsunehimatoi/p2l-runtime?style=flat-square&logo=rust&logoColor=white&label=p2l-runtime%20%C2%B7%20Runtime%20%28MIT%29&labelColor=1f2937&color=ea580c)](https://github.com/tsunehimatoi/p2l-runtime)
[![p2l-player](https://img.shields.io/github/v/release/tsunehimatoi/p2l-player?style=flat-square&logo=github&logoColor=white&label=p2l-player%20%C2%B7%20Viewer%20%28MIT%29&labelColor=1f2937&color=7c3aed)](https://github.com/tsunehimatoi/p2l-player)

[**Download**](https://github.com/tsunehimatoi/psd2live/releases/latest) &nbsp;·&nbsp; [Quick Start](#quick-start) &nbsp;·&nbsp; [Overview](#overview-and-architecture) &nbsp;·&nbsp; [Runtime & Viewer](#runtime-and-viewer) &nbsp;·&nbsp; [Docs](#documentation) &nbsp;·&nbsp; [Changelog](docs/en/CHANGELOG.md) &nbsp;·&nbsp; [Discussions](https://github.com/tsunehimatoi/psd2live/discussions) &nbsp;·&nbsp; [**README4AGENT**](README4AGENT.md)

<img src="docs/imgs/readme/workspace-edit.webp" alt="PSD2Live desktop editor: live canvas with clipping mask preview, hierarchy tree with part thumbnails, non-destructive modifier stack, and 2D parameter pad" width="100%">

| Audience | Recommended Entrypoint | Jump |
| --- | --- | --- |
| **Creators** | Author 2D rigs, cloth simulation, logic graphs, and animations in `p2l-desktop`, optionally assisted by lightweight auto-rigging | [Download](#download) · [Quick Start](#quick-start) · [Desktop Editor](#desktop-editor) · [Demos](#demos-and-conformance) |
| **App & Engine Developers** | Embed MIT-licensed `p2l-runtime`, inspect models in `p2l-player`, or compile multi-target bundles from neutral `RigIR` | [Overview](#overview-and-architecture) · [Runtime and Viewer](#runtime-and-viewer) · [Import and Export](#import-and-export) · [Bindings](runtime/bindings/README.md) |
| **AI & Batch Automation** | Drive the headless core engine and rollback-capable history via `p2l-cli`, `p2l-mcp`, or `p2l companion` | [Headless Engine and Agents](#headless-engine-and-agents) · [**README4AGENT.md**](README4AGENT.md) |
| **Plugin Authors & Contributors** | Build algorithm/modifier plugins on `plugin-sdk`, bridge external image pipelines, or build from source | [Modifiers and Plugins](#modifiers-and-plugins) · [`extensions/plugin-sdk/`](extensions/plugin-sdk/) · [Build from Source](#build-from-source) |

---

## Overview and Architecture

Built on a headless editing core and a neutral rig IR (`RigIR`), PSD2Live is split into decoupled components for desktop authoring, CLI & Agent automation, runtime embedding, and model viewing—combined as needed without tight coupling:

- **Headless Core & Shared Frontends**: Unified authoritative pixel, scene, and atlas state (`AssetPool` / `SceneState` / `AtlasSpec`), non-destructive modifiers, and branching Merkle history reside inside `Editor Core`, with explicit one-shot migration for legacy projects; `p2l-desktop` (including tray mode `p2l companion`), `p2l-cli`, and `p2l-mcp` share the same operation layer.
- **Neutral Intermediate Representation (`RigIR`)**: Manual edits and evaluated modifiers compile into `RigIR` (`format-model` / `format-compile`, MIT), unifying parent-relative coordinate spaces (canvas, Warp lattice, Rotation local space), multi-axis sparse keyform grids, compositing trees, and extended primitives before target exporters output `.p2lrt`, Cubism formats, or image/video files with a loss report.
- **Shared Evaluation & Runtime (`p2l-runtime`)**: A standalone pure-Rust library (MIT) handling parameter evaluation, physics, interaction, and multi-backend rendering via a C interface for external hosts and `p2l-player`; the editor itself calls the same library via `:format-eval` for canvas evaluation, live preview, and offline baking.

```mermaid
flowchart LR
    subgraph ENTRY["Frontends & Interfaces"]
        GUI["p2l-desktop (Desktop Editor · companion)"]
        CLI["p2l-cli (Batch · server · call)"]
        MCP["p2l-mcp (HTTP / Stdio)"]
    end

    subgraph CORE["Headless Core Engine"]
        PIPE["Editor Core (Unified Asset · Scene · Atlas · History)"]
        MOD["Modifier Stack (Built-ins · plugin-sdk · Bridges)"]
        PIPE <--> MOD
    end

    subgraph IR["Neutral IR & Compiler (MIT)"]
        RIGIR["RigIR → Target Compile / Bake + Loss Report"]
    end

    subgraph RT["p2l-runtime (MIT · Rust)"]
        EVAL["Evaluation · Physics · Interaction"]
        RENDER["Render Backends · C API · Optional Host"]
        EVAL --> RENDER
    end

    subgraph OUT["Runtime, Viewer & Outputs"]
        PLR["p2l-player (Standalone Lightweight Viewer)"]
        APP["Custom Apps · Game Engines · Web"]
        CUB[".cmo3 / .can3 / .moc3 / VTS"]
        MEDIA["Frame Sequences · Video · Layered PSD"]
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
    EVAL -.->|":format-eval Canvas & Preview"| GUI
    CUB -.->|"Import / Optional Host"| PIPE
```

| Component | Role & Responsibility | Location / Entrypoint | License |
| --- | --- | --- | --- |
| **Editor Core** | Headless core managing unified asset/scene/atlas state, deformation primitives, legacy migration, and branching history | `src/.../{document,rig,core,project,migration,history,application}` | GPL-3.0 |
| **Neutral IR & Compiler** | `RigIR` model, evaluation bridge, and multi-target export framework with structured loss reports | `format-model` · `format-compile` · `format-eval` · `targets/*` | MIT (`targets/{cubism,psd}` code is GPL-3.0; workflows touching Cubism formats must also comply with the [Third-Party Notice](#third-party-formats-and-components-notice)) |
| **Modifiers & Plugins** | Non-destructive modifier stack, built-in algorithm modules, and multi-language plugin SDK / bridges | `core/modifier` · `algorithms/*` · [`extensions/plugin-sdk/`](extensions/plugin-sdk/) · [`bridges/`](extensions/comfyui-bridge/README.md) | MIT (SDK/API) / GPL-3.0 |
| **`p2l-desktop`** | Modular desktop 2D rigging & animation editor; includes `p2l companion` single-panel tray mode | `p2l` / `p2l-desktop` / `p2l companion` | GPL-3.0 |
| **`p2l-cli`** | Headless CLI engine: daemon (`server`), parameterized calls (`call`), offline manual (`help`), and batch export | `p2l` / `p2l-cli` | GPL-3.0 |
| **`p2l-mcp`** | Local MCP interface for AI Agents sharing the desktop operation contract and atomic commits | `p2l mcp` / `p2l-mcp` ([README4AGENT](README4AGENT.md)) | GPL-3.0 |
| **`p2l-runtime`** | Standalone pure-Rust runtime: `.p2lrt` loading, evaluation, physics, interaction, render backends, and C API | [`runtime/`](runtime/) · [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT |
| **`p2l-player`** | Standalone lightweight cross-platform model viewer built on `p2l-runtime` (no JVM required) | [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player) | MIT |

---

## Desktop Editor

A standalone 2D rigging and animation workbench (`p2l` / `p2l-desktop`) organizing canvas, hierarchy tree, streamline meshing, texture budget, modifier stack, layer table, parameter pads, material library, motions & expressions, pendulum physics, texture atlas, cloth simulation, logs, logic graph, and timeline into 22 freely dockable or detachable modules:

<div align="center">
<img src="docs/imgs/readme/editor-modules-exploded.webp" alt="PSD2Live desktop editor 16 core panels: workspace rail, hierarchy tree, streamline mesh, texture budget, default rigging canvas, modifier stack, layers table, parameter sliders, materials, motions and expressions, physics, texture atlas, cloth simulation, log, logic node graph, and timeline" width="960">
</div>

- **Asset Import & Built-in Painting**: Start from a blank canvas, single/multiple images, SVG, layered PSD, or `.cmo3`; drag in new parts and pose references at any time, with built-in brushes, selections, strokes, and texture enhancement.
- **Complete Deformation & Animation Tools**: Mesh topology editing and Bezier splitting, soft selection and deform brushes, Warp and Rotation deformers, multi-axis parameters and blend shapes, normal/inverted masks and depth splitting, pendulum physics, native bones and deform influences, cloth simulation, and multi-track curve / lip-sync baking.
- **Focused Canvas Workflow**: Object/element isolation focus, radial pie menus, customizable shortcuts, batch image replacement, and `F1` built-in interactive tutorials.
- **Shared Native GPU Preview**: Edit and preview viewports render through `p2l-runtime` native GPU backends, with optional side-by-side comparison against a locally supplied official runtime library.

---

## Modifiers and Plugins

- **Non-Destructive Modifiers Coexisting with Manual Edits**: Streamline meshing, auto-rigging, swing generation, and cloth simulation run as modifier nodes; manual vertex edits made on top of modifier outputs persist across parameter updates, and **Clean Apply** flattens modifiers into ordinary deformers and keyforms on finalization.
- **Multi-Language Plugin Extensions**: Built-in algorithms and external plugins share the same public contract via [`extensions/plugin-sdk/`](extensions/plugin-sdk/) (Rust / Python / JVM / WebAssembly) or external processes for custom rigging, geometry, physics, and pipeline tools (including the [ComfyUI bridge](extensions/comfyui-bridge/README.md)).
- **Untrusted Code Isolation**: Opening external projects carrying embedded plugins displays saved materialized outputs by default without automatically executing untrusted plugin code.

---

## Headless Engine and Agents

Desktop, Companion, and Headless modes share the exact same project commands, parameter validation, and rollback-capable history:

| Mode | Use Case | Integration |
| --- | --- | --- |
| **Desktop Co-Editing (`p2l-desktop`)** | Author visually while sharing a live canvas with scripts or AI | Listens on local MCP by default; copy config in **Settings → MCP** |
| **Desktop Companion (`p2l companion`)** | Automation-driven flow popping out only single preview or edit panels on demand | Tray-resident; pops out individual panels or expands the main editor in one click |
| **Pure Headless (`p2l-cli` / `p2l-mcp`)** | Servers, CI, containers, and automated build pipelines | Standalone headless bundle or cross-platform JAR with software rendering & native Stdio |

```bash
p2l server start --daemon                      # launch background headless daemon
p2l call project_open --path ./model.psd2live  # open project
p2l call workspace_overview                    # inspect hierarchy and parameters
p2l help search modifier                       # search operation schemas & manual offline
p2l export model.psd2live --target p2lrt       # export target format + loss report
p2l-mcp stdio                                  # start native Stdio MCP service
```

> PSD2Live provides deterministic, dry-runnable, rollback-capable editing and compilation primitives only—it **does not bundle modeling skills, aesthetic heuristics, or image-generation models**. See [**README4AGENT.md**](README4AGENT.md) for package selection, multi-process management, and companion window protocols.

---

## Runtime and Viewer

[![p2l-runtime](https://img.shields.io/github/v/release/tsunehimatoi/p2l-runtime?style=flat-square&logo=rust&logoColor=white&label=p2l-runtime%20%C2%B7%20Runtime%20%28MIT%29&labelColor=1f2937&color=ea580c)](https://github.com/tsunehimatoi/p2l-runtime)
[![p2l-player](https://img.shields.io/github/v/release/tsunehimatoi/p2l-player?style=flat-square&logo=github&logoColor=white&label=p2l-player%20%C2%B7%20Viewer%20%28MIT%29&labelColor=1f2937&color=7c3aed)](https://github.com/tsunehimatoi/p2l-player)

The runtime stack separates container format, core evaluation/rendering library, optional third-party host adapter, standalone viewer, and engine bindings into independent MIT-licensed layers (running models requires no editor dependency):

| Layer | Role & Scope | License & Boundary |
| --- | --- | --- |
| **`.p2lrt` Model Container** | Compiled binary delivery format: alongside core deformation, native bone skinning, live cloth collision, logic graphs, and dynamic surfaces coexist as optional extension chunks in one file | Open format spec without authoring project state (authoring saves `.psd2live`) |
| **`p2l-runtime` Core Library** | Pure-Rust library in [`runtime/`](runtime/) with unified C ABI 1.9 ([`p2l_runtime.h`](runtime/include/p2l_runtime.h)) focused on pure 2D layered mesh scenes (zero Skiko or editor overlay hooks): evaluation, physics, live cloth, hit testing, and logic graphs, plus granular Cargo-prunable (`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`, default `["host-allocator", "gpu-all"]`, `strip = "symbols"`) Direct3D 12/11, Metal (macOS/iOS), OpenGL 3.3 / ES 3.0 (`p2l_gpu_target_gl_framebuffer`), Vulkan 1.1+, and CPU software rasterizer; hosts can also read evaluated geometry into their own renderer | MIT, zero proprietary SDK dependencies in default builds; full (`gpu-all`) and slim `-lite` Desktop C/C++ SDKs, Android, iOS, Web, slim Godot (`default-features = false`), and Unity prebuilt packages at [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) |
| **Optional `.moc3` Host Layer** | Opt-in build feature (off by default): paired with a user-obtained official `Live2DCubismCore`, loads both `.p2lrt` and `.moc3` across desktop, mobile, and Web through one unified API | MIT clean-room adapter; distributes no official SDK; loading `.moc3` is subject to the [Third-Party Notice](#third-party-formats-and-components-notice) |
| **`p2l-player` Standalone Viewer** | Standalone repository [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player): pure-Rust lightweight cross-platform viewer built on `p2l-runtime` (no JVM), supporting `.p2lrt` and Cubism models, transparent desktop, always-on-top, parameter sliders, and motion playback with visual styling matching `p2l-desktop` | MIT, focused on everyday preview / parameter tuning / playback |
| **Bindings & Engine Integration** | C / C++, Web (WebAssembly + WebGL), Godot `P2LCharacter` node ([`runtime/godot/`](runtime/godot/)), C# / .NET, and native mobile bindings | MIT; see [Language Bindings](runtime/bindings/README.md) |

<details>
<summary><b>Platform & GPU Backend Compatibility Matrix (C ABI 1.9)</b> (<code>●</code> HW+CI · <code>◐</code> HW · <code>◇</code> CI · <code>~</code> Theoretical · <code>—</code> Unsupported)</summary>

<br>

| Backend | Windows | Linux | macOS | Android | iOS | HarmonyOS NEXT | Web |
| --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Direct3D 12** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Direct3D 11** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Metal** | — | — | ◇<sup>3</sup> | — | ~<sup>5</sup> | — | — |
| **OpenGL 3.3 / ES 3.0** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ◐<sup>6</sup> |
| **Vulkan 1.1+** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3,7</sup> | ◐<sup>4</sup> | ~<sup>5,7</sup> | ~<sup>5</sup> | — |
| **Software** *(`p2l_render` / SW GPU)* | ●<sup>1</sup> | ●<sup>2</sup> | ◇<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ~<sup>6</sup> |

> **Legend:** `●` Hardware & CI verified · `◐` Hardware verified (CI compiles) · `◇` CI verified · `~` Theoretically compatible (implemented & compiles; real-device test pending) · `—` Unsupported / incompatible.
>
> <sup>1</sup> **Windows**: Verified on real discrete and integrated GPUs; CI runs D3D12, D3D11 (WARP), and Software.  
> <sup>2</sup> **Linux**: Verified on real discrete GPUs; CI covers x86_64 and ARM64 via Xvfb (Mesa llvmpipe) and Mesa Lavapipe.  
> <sup>3</sup> **macOS**: CI verifies Metal (with Metal API Validation) and Software on Apple Silicon and Intel runners; Apple deprecated OpenGL (Metal recommended).  
> <sup>4</sup> **Android**: Verified on a real `arm64-v8a` device (incl. optional `cubism-host` dynamic loading); release CI cross-compiles `arm64-v8a`, `armeabi-v7a`, and `x86_64`.  
> <sup>5</sup> **iOS & HarmonyOS NEXT**: Release CI cross-compiles `P2lRuntime.xcframework` (device + simulator) for iOS; HarmonyOS NEXT GLES 3.0 / Vulkan / Software and optional Host paths are implemented; both await real-device verification.  
> <sup>6</sup> **Web**: Browser playback uses WebGL via `p2l.js` + `p2l_runtime.wasm` (verified in real browsers; WASM32 checked in CI). Native `p2l_gpu_*` backends do not apply to WASM32; CPU `p2l_render` compiles and exports on WASM32.  
> <sup>7</sup> **MoltenVK**: Vulkan on macOS/iOS routes through MoltenVK (`libMoltenVK.dylib` / `libvulkan.1.dylib` or host-supplied `vkGetInstanceProcAddr`).

Full specification: [Runtime Spec](docs/en/spec/RUNTIME.md#platform--gpu-backend-compatibility-matrix-abi-19).

</details>

---

## Import and Export

Save `.psd2live` (or `.p2l`) projects for ongoing authoring. Every export compiles through `RigIR` and writes a `<name>.<target>.report.json` loss report alongside the output; press `Ctrl+G` for Cubism formats, or use **File → Export** / `p2l export` for other targets:

| Target | Output |
| --- | --- |
| **Custom Apps / Engines / Web** | `.p2lrt` runtime bundle, or a ready-to-deploy standalone WebGL player page |
| **Cubism Editor** | `.cmo3` project (with paired `.can3` when motions exist); also opens existing `.cmo3` files directly |
| **Cubism Runtime / VTube Studio** | `.moc3` + `.model3.json` bundle; VTube Studio target generates `.vtube.json` mappings and hotkeys |
| **Images, Video & Layered PSD** | PNG sequences, sprite sheets, GIF; WebM / MOV / MP4 / APNG / WebP via FFmpeg; posed or source-layer PSD |

Exports to `.moc3` / `.cmo3` fall into three fidelity tiers (lowered or dropped items are recorded in the loss report; see [Export Targets](docs/en/spec/EXPORT_TARGETS.md) and the [Third-Party Notice](#third-party-formats-and-components-notice) below):

| Tier | Meaning | Covered Capabilities |
| :---: | --- | --- |
| **Lossless** | Supported natively by the target format, or authoring-only | Meshes, Warp/Rotation deformers, parameters, blend shapes, masks, pendulum physics, motions; painting, splitting, and flattened modifiers |
| **Baked** | Sampled and baked into standard keyforms, parameters, or pendulums on export | Native bones & deform influences, cloth/hair simulation, swing generators, deform paths, geometry modifiers, auto-shadows |
| **Runtime-Only** | Cannot be statically baked; active in `.p2lrt` / `p2l-runtime`, `p2l-player`, Web, and Godot | Occluded depth hit testing, in-model logic graphs & state machines, live cloth soft-grabbing & collision, dynamic external texture surfaces |

---

## Demos and Conformance

> [!NOTE]
> Sample characters and interactive captures below were produced directly by automated pipelines without manual touch-ups solely to illustrate pipeline and runtime behavior; in real production, manual artistry and refinement remain essential to final quality and these demos do not represent the quality ceiling. Click any item below to expand:

<details>
<summary><b>Dedicated Desktop Workspaces</b> (Animation Timeline · Logic Node Graph · Texture Atlas & VRAM Budget)</summary>

<br>

<table>
<tr>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="Animation workspace: multi-track keyframe dope sheet, curves, and live preview"><br><sub><b>Animation & Timeline</b>: multi-track dope sheet, curve recording, and audio lip-sync baking</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-logic.webp" alt="Logic node graph editor, state machines, and skeleton overlay"><br><sub><b>Logic Graph & State Machines</b>: dual node/script modes compiled for runtime execution</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="Texture workspace: atlas layout and memory budget panel"><br><sub><b>Texture Atlas & Budgets</b>: multi-page packing, per-layer pixel density, and VRAM estimates</sub></td>
</tr>
</table>

</details>

<details>
<summary><b>p2l-runtime Live Interaction, Cross-Platform Hosts & 18 Blend Modes</b> (Dynamic Surfaces · Cloth Grab · Web / Godot)</summary>

<br>

<table>
<tr>
<td width="42%" align="center" valign="middle"><img src="docs/imgs/readme/runtime-interactive.webp" alt="p2l-runtime live demo: dynamic external texture surface, live cloth grab and collision, pixel hit testing, and embedded logic" width="310"></td>
<td width="58%" valign="top">

- **Dynamic External Texture Surfaces**: Map live external frames onto model parts with native deformation, blend modes, mask clipping, and UV click-back (e.g., interactive in-model screens or eye reflections).
- **Interactive Cloth & Collision**: Real-time cloth solver supporting direct soft-grab spring-back and collider anti-clipping.
- **Precise Picking & Embedded Logic**: Pixel-accurate Alpha hit testing wired into in-model logic graphs and state machines to drive expressions, lip-sync, and state transitions.
- **Single Rust / WASM Pipeline**: Evaluation, interaction, and compositing execute in one pipeline without external DOM overlays or extra readbacks.

</td>
</tr>
</table>

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="Web player rendering a sample character in the browser"><br><sub>Web (WebAssembly + WebGL)</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="P2LCharacter node in Godot"><br><sub>Godot Node (GDExtension)</sub></td>
</tr>
</table>

![Cross-host consistency across 18 color blend modes, normal/inverted masks, isolated offscreen groups, and alpha compositing](docs/imgs/readme/runtime-blend.webp)

</details>

<details>
<summary><b>Evaluation & Cross-Format Conformance Metrics</b> (Vertices · Opacity · Render Order · Color · Physics · RGBA)</summary>

<br>

The editor CPU evaluator, `RigIR` evaluator, and Rust `p2l-runtime` (across `.p2lrt` codec variants, project / `.moc3` round-trips, and optional Host paths) are verified across rest poses, parameter extremes, randomized off-keyform poses, and multi-step physics trajectories on the following metrics:

| Metric | Scope Checked | Precision & Consistency |
| --- | --- | --- |
| **Vertex Coordinates (`VtxNorm` / `VtxPx`)** | Multi-level Warp / Rotation cross-nesting, sparse keyform grids, blend shapes & limit curves, lattice extrapolation, and native bone keys at random off-keyform poses | Typical in-canvas poses `< 0.01 px` (normalized error `≤ 10⁻⁵` range; conformance limit `≤ 0.02 px` or `f32` parameter perturbation bound) |
| **Opacity (`Opacity`)** | Unclamped plain deformer cascades, pre-clamped `[0, 1]` local blend-shape opacity, part keyform-range gating, and final mesh output | `< 1 × 10⁻⁴` (`≤ 10⁻⁶` across same-precision evaluators) |
| **Draw Value & Render Order (`DrawOrder` / `RenderOrder`)** | Dynamic draw-order interpolation, separate blend-shape flooring (`floor(v + 0.001)`), tree-order tie preservation, and zero-opacity isolated group culling | Draw value delta `< 1 × 10⁻³`; identical sorted render sequence (except `1 ULP` floating-point boundary ties) |
| **Multiply & Screen Color (`Color`)** | Deformer, part, and mesh multiply / screen color interpolation and cascading | `< 1 × 10⁻⁴` |
| **Physics & Dynamic Steps (`Physics` / `Sim`)** | Multi-segment pendulum chains over continuous fixed and jittered timesteps; live cloth solver trajectories | Per-frame pendulum output delta `≤ 2 × 10⁻⁵`; standalone cloth solver positions bit-identical (`0`) |
| **Premultiplied RGBA & Codecs (`RGBA`)** | 18 color blends × alpha blends, normal/inverted masks, backface culling, and nested isolated groups across D3D12 / D3D11 / Metal / Vulkan / OpenGL·ES / software backends; raw / deflate / zstd container decoding | Pixel-aligned across GPU and reference software rasterizers; bit-identical decoded rig structures and poses across container codecs |

Verification tools: `RuntimeConformanceTool`, `p2lrt-conformance`, `P2lrtFullFeaturePipelineTest`, `FullPipelineFeatureMatrixTest`, `full_feature_gpu_conformance`, `multi_gpu_backend_conformance`, and `CubismParityTool` (see [Runtime Spec](docs/en/spec/RUNTIME.md) and [Export Targets](docs/en/spec/EXPORT_TARGETS.md)).

</details>

<details>
<summary><b>Physics & 2D Cloth Simulation</b> (Baked Export vs. .p2lrt Live Solver)</summary>

<br>

Paint pin weights and spatial collision zones directly on meshes for natural follow-through on hair, skirts, sleeves, and ribbons: baked into standard keyforms and pendulums on Cubism export, or solved live by `p2l-runtime` in `.p2lrt`.

![2D cloth and hair simulation comparison (top to bottom: tml / ds; left to right: off / baked to Cubism / .p2lrt live physics / vertex pin-weight map)](docs/imgs/readme/sim-strip.webp)

</details>

<details>
<summary><b>Optional Helper: Adaptive Streamline Meshing</b> (Low-Poly Contour Fit & Backbone/Band Density)</summary>

<br>

The streamline topology engine combines dark-crease centerlines, homotopic skeletons, and zero-clipping outer envelopes to balance low polygon counts with contour fidelity, supporting per-layer backbone budgets and multi-ring contour guard bands during import and on the canvas.

![Adaptive streamline meshing across representative character parts](docs/imgs/readme/mesh-showcase.webp)

![Decoupled backbone budget (50% / 100% / 200%) and multi-ring contour guard bands (1 / 2 / 3 rings)](docs/imgs/readme/mesh-budgets.webp)

</details>

<details>
<summary><b>Optional Helper: Lightweight Auto-Rigging</b> (Fast Starting Framework with Replayable Manual Edits)</summary>

<br>

When scaffolding an initial rig quickly, importing a layered PSD (recognizing ZH/EN/JA/KO layer names) generates adaptive meshes, 9-axis head turns, facial parameters, auto-shadows, baseline motions, and physics; subsequent manual edits persist across parameter adjustments.

![9-point head parameter grid baseline poses](docs/imgs/readme/rig-head.webp)

![Baseline facial expression parameter deformations](docs/imgs/readme/rig-face.webp)

</details>

---

## Download

Get the latest packages from [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest); see [Changelog](docs/en/CHANGELOG.md) for release notes.

| Platform | Packages | Notes |
| --- | --- | --- |
| Windows (x64 / ARM64) | Installer EXE, Portable ZIP, Headless Portable ZIP | Bundled JRE & native `p2l-runtime`; installer optionally adds `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` to `PATH`; video export detects `PATH` FFmpeg or installs on demand via Settings / `p2l ffmpeg` |
| Linux (x86_64 / arm64) | Deb, tar.gz, Headless Portable tar.gz | Bundled JRE & native `p2l-runtime`; supports X11 and native Wayland |
| macOS (ARM64 / x86_64) | DMG, Headless Portable tar.gz | Bundled JRE & native `p2l-runtime`; on first launch of unnotarized builds, right-click → Open in Finder |
| Cross-Platform Headless | `PSD2Live-*-headless.jar` | Requires local Java 25 runtime; for servers, CI, and Agent pipelines |
| Standalone Runtime (`p2l-runtime`) | C/C++ SDK (full & `-lite`), Android NDK, iOS XCFramework, Web/WASM, Godot 4, Unity UPM | Published independently (MIT) at [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) in standard `.p2lrt` and `-cubism-host` variants |

<details>
<summary>Upgrade & uninstall notes</summary>

- **Upgrade**: Install over your existing directory; prior settings and data migrate automatically.
- **Uninstall**: Preserves user settings and project files by default, with an option to clear app data.

</details>

## Quick Start

1. **Choose a starting point**: Pick **Blank Canvas** on the start screen to assemble assets freely, or **Open** a `.psd2live` / `.p2l` / `.cmo3` / layered `.psd` (for a sample asset, download the [TML sample ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip) and open `tml/psd-input/tml.psd`).
2. **Guided setup**: On PSD import, choose manual modeling or lightweight auto-rigging, and pre-adjust splits, part tags, and mesh density in the wizard.
3. **Preview & refine**: Check motions, physics, and interaction in Preview, then refine meshes, weights, modifiers, and deformers on the Edit canvas.
4. **Save & export**: `Ctrl+S` saves the project, `Ctrl+G` exports `.cmo3` / `.moc3`, or use **File → Export** to output `.p2lrt`, Web, and video.

Press `F1` for built-in interactive tutorials; see [User Guide](docs/en/guide/USER_GUIDE.md) and [PSD Layer Spec](docs/en/spec/PSD_LAYER_SPEC.md).

## Build from Source

Requires JDK 25 and the repository's Gradle Wrapper; when a Rust toolchain is installed locally, both `p2l-runtime` and the desktop GUI-only `native/desktop-host` (`psd2live_desktop_host`, omitted from headless bundles and MIT `p2l-runtime`) compile automatically (without `cargo`, Gradle downloads the matching hash-verified prebuilt libraries from `runtime-prebuilt` on Windows, Linux, and macOS when available, falling back to the built-in JVM evaluator otherwise).

```bash
# Launch desktop editor (Windows: .\gradlew.bat run or tools/run-gui.bat)
./gradlew run

# Fetch public sample and generate / export via CLI
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# Run tests / package installer for current OS
./gradlew test
./gradlew packageDistributionForCurrentOS
```

See [Development & CLI](docs/en/guide/DEVELOPMENT.md) for build flags and module boundaries.

## Documentation

- **Getting Started & Editing**: [User Guide](docs/en/guide/USER_GUIDE.md) · [Canvas Editor](docs/en/guide/CANVAS_EDITOR.md) · [Assets & Layout](docs/en/guide/LAYOUT.md) · [Depth Split](docs/en/guide/DEPTH_SPLIT.md) · [Animation & Baking](docs/en/guide/ANIMATION.md) · [Presets & Modifiers](docs/en/guide/MODIFIERS.md)
- **Rigging, Simulation & Extensions**: [Skeleton & Pose](docs/en/guide/SKELETON.md) · [Swing](docs/en/guide/SWING.md) · [Physics](docs/en/guide/PHYSICS.md) · [Simulation & Baking](docs/en/guide/SIMULATION.md) · [MCP Authoring](docs/en/agent/MCP_AUTHORING.md) · [Algorithm Plugins](docs/en/guide/ALGORITHM_PLUGINS.md) · [Plugin Development](docs/en/guide/PLUGIN_DEVELOPMENT.md)
- **Formats & Technical Specs**: [PSD Layer Spec](docs/en/spec/PSD_LAYER_SPEC.md) · [Deformers & Parameters](docs/en/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [Export Targets](docs/en/spec/EXPORT_TARGETS.md) · [Runtime](docs/en/spec/RUNTIME.md) · [`.p2lrt` Format](docs/en/spec/P2LRT_V2.md) · [Project Format](docs/en/spec/PROJECT_FORMAT.md) · [Plugin Protocol](docs/en/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

Browse the full [Documentation Index](docs/en/README.md), public [Examples Repository](https://github.com/tsunehimatoi/psd2live-examples), and [Roadmap](docs/en/ROADMAP.md).

## Contributing

- **[GitHub Issues](https://github.com/tsunehimatoi/psd2live/issues)**: Report reproducible defects or export/rigging regressions (include OS, reproduction steps, and logs).
- **[GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)**: Usage help (`Q&A`), works (`Showcase`), plugin exchange (`Plugins & Modifiers`), and proposals (`RFCs`).
- **Ways to Contribute**: Build standalone algorithm/modifier plugins on `plugin-sdk`; write lightweight host integrations on `p2l-runtime`; submit open-licensed artwork or topology benchmarks to the [examples repository](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose), or improve four-language docs.
- **Submitting Code**: Read [CONTRIBUTING.md](.github/CONTRIBUTING.md) and confirm `./gradlew test` passes; new editing capabilities must support project persistence and replay.
- **Sponsorship & Donations**: If this tool helps your work, see [Sponsorship & Donations](docs/en/SPONSOR.md).

## License

| Repository Code Scope | Open-Source License |
| --- | --- |
| Desktop & headless main application (incl. desktop GUI native bridge `native/desktop-host`), external worker & built-in algorithm modules (`algorithm-worker`, `algorithms/*`), Cubism and PSD target modules (`targets/cubism`, `targets/psd`) | [GPL-3.0](LICENSE) |
| Neutral rig IR (`format-model`), evaluation bridge (`format-eval`), compilation framework (`format-compile`), algorithm API (`algorithm-api`), plugin SDK (`extensions/plugin-sdk/`), open export targets (`targets/runtime`, `targets/web`, `targets/raster`, and other MIT target modules), Rust runtime `runtime/` (incl. `runtime/godot/`) | MIT, reusable standalone |

The combined application source is released under GPL-3.0; see each module's `LICENSE`, [Export Targets](docs/en/spec/EXPORT_TARGETS.md), and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Note: the table above covers only the open-source licenses of code in this repository; any workflow involving third-party proprietary formats, the official editor, or official SDKs is additionally subject to the third-party terms below.

### Code Signing Policy

Free code signing on Windows is provided by [SignPath.io](https://signpath.io/), with certificates issued by the [SignPath Foundation](https://signpath.org/).

- **Committers and Reviewers**: Repository maintainers (`tsunehimatoi`).
- **Approvers**: Repository owner (`tsunehimatoi`).
- **Privacy**: PSD2Live runs locally and does not transfer user data to networked systems unless explicitly requested by the user (such as checking for updates, downloading optional components, or connecting an MCP client).

### Third-Party Formats and Components (Notice)

This project is independent open-source software with no affiliation, sponsorship, endorsement, or authorization from Live2D Inc. Neither this repository nor any release package contains or distributes Live2D Cubism SDK binaries, headers, or proprietary code. `Live2D`, `Cubism`, `.cmo3`, `.moc3`, and related names and marks are trademarks or registered trademarks of Live2D Inc., referenced solely to describe format interoperability.

This project does not grant, waive, or supersede any third-party software or commercial publication license. Whenever any stage of authoring, integration, or distribution involves Live2D software, SDKs, or proprietary formats, users must obtain components through official channels and comply with Live2D Inc.'s applicable licenses and EULAs (see [External SDK Setup](docs/en/guide/EXTERNAL_SDK_SETUP.md) for local configuration):

- `PSD → PSD2Live → .p2lrt` (`p2l-runtime` and exporter modules are MIT-licensed; no Live2D agreements implicated)
- `PSD → PSD2Live → .moc3` (paired with a user-supplied Cubism Core runtime; subject to the official **Cubism SDK License, Publication License, and EULA**)
- `… → .cmo3 → Live2D Cubism Editor → …` (whenever processed through the official editor at any stage, subject to the **Live2D Cubism Editor EULA** regardless of final output format)
