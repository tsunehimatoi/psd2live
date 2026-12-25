<div align="center">

<!-- lang: zh en ko ja -->
<sub>[中文](README.md) · **English** · [한국어](README.ko.md) · [日本語](README.ja.md)</sub>

# PSD2Live

**The Free and Open-Source 2D Rigging & Animation Suite**<br>
Open, full-stack core capabilities for creators, AI, and developers<br>
Author standalone in the desktop editor with lightweight auto-rigging to get started,<br>
or plug into Agent pipelines headlessly and embed the open runtime into apps & rendering hosts — compatible with the Cubism ecosystem

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?style=flat-square&label=Release&labelColor=1f2937&color=2563eb)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/tsunehimatoi/psd2live/total?style=flat-square&label=Downloads&labelColor=1f2937&color=059669)](https://github.com/tsunehimatoi/psd2live/releases)
[![Stars](https://img.shields.io/github/stars/tsunehimatoi/psd2live?style=flat-square&label=Stars&labelColor=1f2937&color=d97706)](https://github.com/tsunehimatoi/psd2live/stargazers)
[![License](https://img.shields.io/badge/GPL--3.0%20%2F%20MIT-475569?style=flat-square&label=License&labelColor=1f2937)](#license)

[**Download**](https://github.com/tsunehimatoi/psd2live/releases/latest) &nbsp;·&nbsp; [Quick Start](#quick-start) &nbsp;·&nbsp; [Documentation](docs/en/README.md) &nbsp;·&nbsp; [Changelog](docs/en/CHANGELOG.md) &nbsp;·&nbsp; [Discussions](https://github.com/tsunehimatoi/psd2live/discussions) &nbsp;·&nbsp; [**README4AGENT**](README4AGENT.md)

<br>

<img src="docs/imgs/readme/workspace-edit.webp" alt="PSD2Live desktop editor: unified rig canvas, hierarchy tree with relationship badges, non-destructive modifier stack, and layer panel" width="900">

</div>

## Ecosystem Overview

Built on a neutral rigging IR and a single headless core engine, the PSD2Live suite splits into focused components for creators, AI automation, runtime embedding, and standalone model viewing:

| Component | Role & Core Capabilities | Entrypoint / Repository | License |
| --- | --- | --- | --- |
| **`p2l-desktop`** | Full desktop 2D rigging & animation editor; includes **`p2l companion`** tray mode to pop out individual Dock panels on demand | `p2l` / `p2l-desktop` (this repo) | GPL-3.0 |
| **`p2l-cli`** | Pure headless CLI engine: multi-instance daemons (`server`), parameterized RPC (`call`), offline manual (`help`), and batch export / lip-sync | `p2l` / `p2l-cli` (this repo) | GPL-3.0 |
| **`p2l-mcp`** | Local MCP interface for AI Agents (Streamable HTTP & native Stdio bridge), sharing branching history and atomic commits with the editor | `p2l mcp` / `p2l-mcp` ([README4AGENT](README4AGENT.md)) | GPL-3.0 |
| **`p2l-runtime`** | Pure-Rust embeddable runtime & unified C ABI (1.8) for `.p2lrt` and optional `.moc3` host loading, with multi-backend native GPU & software renderers | [`runtime/`](runtime/) · [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT |
| **`p2l-player`** | Standalone lightweight cross-platform Live2D viewer built on `p2l-runtime` for `.p2lrt` & Cubism models, transparent desktop, pin, parameters, and motions | [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player) | MIT |
| **Extensions & Add-ons** | Standalone algorithm/modifier plugin SDK ([`plugin-sdk/`](plugin-sdk/)), ComfyUI bridge ([`bridges/`](bridges/comfyui-psd2live-bridge/README.md)), and community examples | [`psd2live-examples`](https://github.com/tsunehimatoi/psd2live-examples) | MIT / GPL-3.0 |

```mermaid
flowchart LR
    subgraph EXP["Frontends & Interfaces"]
        GUI["p2l-desktop (Desktop Editor · companion)"]
        CLI["p2l-cli (Batch · server · call)"]
        MCP["p2l-mcp (HTTP / Stdio)"]
        CLI --> MCP
    end

    subgraph IN["Inputs & Extensions"]
        SRC["Blank Canvas · Images / SVG · PSD · .cmo3"]
        PLG["plugin-sdk · ComfyUI Bridge"]
    end

    subgraph CORE["Headless Core Engine"]
        API["Unified Command Interface"]
        IR["Neutral Rig IR · Modifier Stack · Branching History"]
        API <--> IR
    end

    subgraph OUT["Runtime, Viewer & Multi-Target Delivery"]
        direction TB
        O1[".p2lrt → p2l-runtime (MIT · Multi-Backend GPU)"]
        O4["p2l-player (Standalone Viewer) · Web · Godot · Unity"]
        O2[".moc3 / .cmo3 → Cubism · VTS"]
        O3["Video · Frames · PSD · Open Formats"]
        O1 --> O4
        O2 -.->|"Optional cubism-host"| O1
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

| Audience | Recommended Entry | Jump to |
| --- | --- | --- |
| **Creators** | Author 2D rigs, cloth simulation, logic graphs, and animations in `p2l-desktop`, with optional lightweight auto-rigging | [Desktop Editor](#desktop-editor) |
| **AI & Automation** | Drive the full core engine and branching history via `p2l-cli` / `p2l-mcp` or `p2l companion` | [Headless Engine & Agents](#headless-engine--agents) · [README4AGENT](README4AGENT.md) |
| **Developers & Preview** | Embed the MIT-licensed `p2l-runtime`, preview models with `p2l-player`, or compile to Cubism and open formats | [p2lrt Runtime & Viewer](#p2lrt-runtime--viewer) · [Export & Compatibility](#export--compatibility) |

> [!NOTE]
> **About the showcase demos**: All character samples and interactive demos on this page were generated directly by AI or automated pipelines without manual touch-ups, solely to illustrate pipeline and runtime capabilities. In production, human artistry and manual refinement remain essential for top visual quality; these demos do not represent the upper bound of model quality.

---

## Desktop Editor

A standalone, full-featured 2D rigging and animation environment (CLI entrypoints `p2l` / `p2l-desktop`)—start from a blank canvas, images, SVG, layered PSD, or `.cmo3`, with every edit stored as replayable history and branches.

<table>
<tr>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="Animation workspace: multi-track keyframe dope sheet, curves, and live preview"><br><sub><b>Animation & Timeline</b>: multi-track dope sheet, recording, and WAV lip-sync</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-logic.webp" alt="Logic node graph editor, state machines, and skeleton overlay"><br><sub><b>Logic Graph & State Machines</b>: dual-mode node/script editor compiled to runtime</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="Texture workspace: atlas layout and memory budget panel"><br><sub><b>Texture Atlas & Budgets</b>: multi-page packing, per-layer density, and VRAM estimates</sub></td>
</tr>
</table>

- **Assets & Built-in Painting**: Drop in new parts, native SVG layers, and pose references at any time, with built-in brushes, selections, strokes, and texture enhancement.
- **Non-Destructive Modifiers & Branching History**: Stack, tune, and upgrade modifiers freely or bake them down to native objects; compare and roll back edits on a Git-style history tree.
- **Focused Canvas & Hierarchy Tools**: Object/element focus modes, radial pie menus, Bezier mesh splitting, and three-view relationship panels for masks, glue, and depth splits.
- **Native Multi-GPU Preview**: Direct3D 12, Metal, OpenGL, and software rendering all powered by `p2l-runtime`, with optional local official SDK comparison.
- **Batching & Customization**: Batch image export/replacement (CLI, Asset Bridge, ComfyUI bridge), custom shortcuts, dockable workspaces, and built-in `F1` interactive tutorials.

### Adaptive Streamline Meshing

A unified streamline topology engine combines dark-crease centerlines, homotopic skeletons, and zero-clipping outer envelopes for low-poly, contour-faithful meshes—with per-layer backbone and edge-band tuning during import and on canvas.

![Adaptive streamline meshing across representative Live2D parts: eyebrow, face, iris and pupil, long back hair, collared topwear, pleated skirt, sleeve arm, and curved tail](docs/imgs/readme/mesh-showcase.webp)

![Decoupled backbone budget and multi-layer contour edge bands: pleated skirt at 50%, 100%, and 200% backbone budget, plus face with 1-, 2-, and 3-ring contour bands](docs/imgs/readme/mesh-budgets.webp)

### Physics & 2D Cloth Simulation

Paint pin weights and spatial collision zones directly on the mesh to drive naturally lagging and rebounding hair, skirts, sleeves, and ribbons—automatically baked into native keyforms and pendulums on Cubism export, or driven live by the `p2l-runtime` XPBD solver in `.p2lrt` extended mode.

![2D cloth and hair simulation comparison (top to bottom: tml / ds; left to right: simulation off / Cubism baked / p2lrt extended live XPBD / vertex pin-weight map)](docs/imgs/readme/sim-strip.webp)

### Lightweight Auto-Rigging

To establish a fast baseline, import a layered PSD (recognizing Chinese, English, Japanese, and Korean layer names) to generate adaptive meshes, a VTS-standard head turn (`AngleX ±30°` / `AngleY ±20°`), facial parameters, auto-shadows, baseline motions, and physics. Built-in presets are driven strictly by artwork meshes and deformers, and manual refinements replay cleanly across regenerations.

![Head parameter space: auto-rigged starting poses across nine AngleX ±30 / AngleY ±20 combinations for two sample characters](docs/imgs/readme/rig-head.webp)

<details>
<summary>Expand facial parameter auto-rigging comparison</summary>

<br>

![Facial parameters: neutral, blink, smile, surprised, angry, and sad states](docs/imgs/readme/rig-face.webp)

</details>

---

## Headless Engine & Agents

> [!NOTE]
> PSD2Live **provides complete foundational capabilities only—it does not bundle modeling skills, aesthetic policies, or image-generation models**. Pair it with any preferred Agent or external skill while keeping full review and rollback control on the same branching history tree. For release selection, CLI / MCP usage, and multi-process orchestration, see [**README4AGENT.md**](README4AGENT.md).

Desktop, Companion, and Pure Headless modes share the exact same authoring commands, state machine, and branching history through a unified launcher family (`p2l` smart router, `p2l-desktop` GUI, `p2l-cli` headless console, and `p2l-mcp` MCP shortcut):

| Mode | Best for | How to connect |
| --- | --- | --- |
| **Desktop Co-Editing (`p2l-desktop`)** | Creators inspecting and editing live alongside AI | Local MCP listener enabled by default; copy config in **Settings → MCP** |
| **Desktop Companion (`p2l companion`)** | Agent-led workflows popping up preview or single panels on demand | Resident tray mode with on-demand Dock windows and one-click full editor |
| **Pure Headless (`p2l-cli` / `p2l-mcp`)** | Servers, CI, containers, and cloud Agents | Standalone headless bundle or cross-platform Fat JAR with software rendering and native `p2l-mcp stdio` |

- **Auditable Collaboration**: Human and AI edits share one branching history tree with dry-run validation, atomic batch commits, branch diffs, and instant rollback.
- **Complete CLI & MCP Interface**: Multi-instance daemon management (`server`), command execution (`call`), offline manual search (`help`), and native Stdio transport—see [MCP Authoring & API](docs/en/agent/MCP_AUTHORING.md).
- **Code Plugin Extensions**: Author and hot-reload custom rigging, geometry, physics, or batching plugins as JAR, WebAssembly, or external processes.

---

## p2lrt Runtime & Viewer

To keep file format, core evaluation library, third-party compatibility, host integrations, and end-user model viewing cleanly decoupled, PSD2Live separates its runtime stack into independent layers (all MIT-licensed; delivered models have no dependency on PSD2Live):

```mermaid
flowchart LR
    subgraph FMT["1. Model Files"]
        direction TB
        F1[".p2lrt Chunked Container (Core + Extension Chunks)"]
        F2[".moc3 / .model3.json (External Models)"]
    end

    subgraph CORE["2. p2l-runtime Core Library (MIT · Rust · C ABI 1.8)"]
        direction TB
        R1["Evaluation · Physics · XPBD Sim · Logic Graph · Hit Test"]
        R2["Native GPU (D3D12 / D3D11 / Metal / OpenGL·ES / Vulkan) & Software"]
        H1["3. Optional .moc3 Host Adapter (User-Supplied Cubism Core)"]
    end

    subgraph BIND["4. Viewer, Language Bindings & Host Integrations"]
        direction TB
        B0["p2l-player (Standalone Lightweight Viewer)"]
        B1["C / C++ · .NET / Unity · Android / iOS / HarmonyOS NEXT"]
        B2["Web Player (WASM + WebGL) · Godot 4 Node"]
        B3["p2l-desktop Editor Live Preview"]
    end

    F1 --> R1
    F2 -.-> H1
    H1 -.-> R1
    R1 --> R2 --> BIND
    R1 --> BIND
```

| Layer | Responsibility | License & Boundary |
| --- | --- | --- |
| **`.p2lrt` Model File** | Compiled chunked binary container: Cubism-equivalent core chunks plus optional extension chunks for runtime skinning, XPBD simulation, colliders, logic graphs, and dynamic surfaces (dual-mode in one file) | Open format spec; does not store editor project state (save `.psd2live` for editing) |
| **`p2l-runtime` Core Library** | Pure Rust library in [`runtime/`](runtime/) exposing a single C ABI 1.8 ([`p2l_runtime.h`](runtime/include/p2l_runtime.h)): deformation, pendulum physics, live XPBD, logic graphs, hit testing, and built-in **Direct3D 12, Direct3D 11, Metal (macOS / iOS), OpenGL 3.3 / ES 3.0, Vulkan 1.1+, and software renderers** | MIT; default build has zero third-party SDK dependencies |
| **`.moc3` Host Adapter** | Optional compile-time feature (off by default) mounted onto the same C ABI / WASM interface to load both `.p2lrt` and `.moc3` across Windows, macOS, Linux, Android, iOS, and HarmonyOS NEXT when paired with user-obtained `Live2DCubismCore` | MIT clean-room adapter; no official SDK binaries distributed |
| **`p2l-player` Standalone Viewer** | Standalone repository [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player): lightweight pure-Rust cross-platform viewer built on `p2l-runtime` for `.p2lrt` & `.moc3` / `.model3.json` / `.zip` models, with transparent desktop mode, always-on-top pin, parameter sliders, and motion playback styled to match `p2l-desktop` | MIT; focused on preview, parameters, and animation |
| **Language Bindings & Hosts** | C / C++ SDK, .NET / Unity, Android / iOS, Web player (WASM + WebGL), Godot 4 `P2LCharacter` ([`runtime/godot/`](runtime/godot/)), mirrored to [`p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT; see [language bindings](runtime/bindings/README.md) |

### Live Interactive Demo

A single `.p2lrt` model driven directly by `p2l-runtime` demonstrates interactive capabilities deployable uniformly across **Web (WASM / WebGL), Desktop, Unity, Godot, and Android** (virtual cursor shown):

<table>
<tr>
<td width="42%" align="center" valign="middle"><img src="docs/imgs/readme/runtime-interactive.webp" alt="p2l-runtime interactive demo: dynamic external texture surface mapping, XPBD cloth grabbing and collision, pixel-accurate hit testing, and embedded logic graph" width="310"></td>
<td width="58%" valign="top">

- **Dynamic External Surfaces**: Map live external frame streams directly onto model parts with full deformation, blend modes, mask clipping, and UV click-back (clickable screens, status panels, or eye reflections).
- **Interactive Cloth & Collision**: Real-time XPBD hair and cloth simulation with soft grabbing, spring-back, and 2.5D collision volumes.
- **Pixel-Accurate Picking & Logic**: Alpha-accurate hit testing wired straight into compiled logic graphs and state machines to drive expressions, lip-sync, and state transitions inside the rig.
- **Unified Rust / WASM Pipeline**: Single-pipeline evaluation, interaction, and rendering with no external DOM overlays or readback overhead.

</td>
</tr>
</table>

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="Web player rendering a sample character in the browser"><br><sub>Web Player (WebAssembly + WebGL)</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="P2LCharacter node rendering a sample character in Godot 4"><br><sub>Godot 4 Node</sub></td>
</tr>
</table>

<details>
<summary>Expand p2l-runtime evaluation conformance and 18-blend-mode host comparison</summary>

<br>

![Evaluation conformance between runtime and editor evaluators](docs/imgs/readme/runtime-conformance.webp)

![Cross-host consistency across 18 color blend modes, masks, isolated groups, and alpha compositing](docs/imgs/readme/runtime-blend.webp)

</details>

See [Runtime Specification](docs/en/spec/RUNTIME.md) and [`.p2lrt` 2.0 Format](docs/en/spec/P2LRT_V2.md) for format and evaluation details.

---

## Export & Compatibility

All exports compile through a neutral IR with a generated loss report. Press `Ctrl+G` for Cubism export (versions 3.0–5.3, default 5.0), or use **File → Export As** / `p2l export` for all other targets.

| Target | Output |
| --- | --- |
| **Cubism Editor** | `.cmo3` project (plus `.can3` when motions exist) for continued editing in the official editor |
| **Cubism Runtime / VTS** | `.model3.json` + `.moc3` bundle; VTube Studio adds `.vtube.json` tracking maps and hotkeys |
| **Custom Apps / Engines / Web** | `.p2lrt` runtime bundle or self-contained WebGL playback page |
| **Images, Video & Layered PSD** | PNG sequences, sprite sheets, GIF; APNG / WebP / MP4 / WebM / ProRes 4444 via ffmpeg; posed or source layered PSD |
| **Experimental** | Spine 4.2, DragonBones 5.5, glTF 2.0 (CLI); Unity prefab (GUI) |

Fidelity tiers when exporting to `.moc3` / `.cmo3` (downgrades are logged in the loss report):

| Tier | Meaning | Examples |
| :---: | --- | --- |
| **Lossless** | Native to Cubism, or authoring-only | Meshes, deformers, parameters, pendulum physics, motions; painting, splitting, auto-rigging |
| **Baked** | Baked into native keyforms, parameters, or pendulums | Cloth/hair simulation, swing generators, geometry modifiers, auto-shadows |
| **Runtime-only** | Cannot be baked; active in `.p2lrt` / `p2l-runtime`, Web, Godot, and raster exports | Depth-aware touch & occlusion, logic graphs & state machines, 2.5D collision & soft grab, dynamic external surfaces |

> Save `.psd2live` projects for day-to-day iteration (preserving source assets and full branching history); exported `.psd2live.json` files are diagnostic reports only. See [Export Targets](docs/en/spec/EXPORT_TARGETS.md) for the full matrix.

---

## Download

Get the latest builds from [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest); see [Changelog](docs/en/CHANGELOG.md) for release notes.

| Platform | Packages | Notes |
| --- | --- | --- |
| Windows x64 / ARM64 | Portable ZIP, EXE, Headless Portable ZIP | Bundled runtime; installer registers `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` on PATH; video export auto-detects FFmpeg on PATH or downloads/installs it on demand via Settings / `p2l ffmpeg`; headless builds target CLI / MCP automation |
| Linux x86_64 / arm64 | Deb, tar.gz, Headless Portable tar.gz | Bundled runtime; supports X11 and native Wayland |
| macOS 13+ | DMG, Headless Portable tar.gz | Bundled runtime; right-click → Open in Finder when unnotarized |
| Cross-platform Headless | `PSD2Live-*-headless.jar` | Requires local Java 25+; designed for CI, servers, and Agent pipelines |

<details>
<summary>Upgrade & uninstall notes</summary>

- **Upgrade**: Install into the existing directory; 3.1.x and earlier installations migrate automatically in place.
- **Uninstall**: Preserves user settings and project files by default, with an option to clear app data.

</details>

## Quick Start

1. **Choose a starting point**: Click **Blank Canvas** on the start screen to assemble assets freely, or **Open** a `.psd2live`, `.cmo3`, or layered `.psd` (try the [TML sample ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip) using `tml/psd-input/tml.psd`).
2. **Guided setup**: When importing a PSD, choose auto-rigging or manual authoring and preview part splits, semantic tags, and mesh density in the wizard.
3. **Preview & refine**: Check motions and interactive physics in Preview, then refine meshes, weights, and deformers on the Edit canvas.
4. **Save & export**: Press `Ctrl+S` to save `.psd2live`, `Ctrl+G` for `.cmo3` / `.moc3`, or **File → Export As** for `.p2lrt`, Web, and video.

Press `F1` for built-in interactive tutorials; see [User Guide](docs/en/guide/USER_GUIDE.md) and [PSD Layer Spec](docs/en/spec/PSD_LAYER_SPEC.md).

## Build from Source

Requires JDK 25 (Windows releases bundle JetBrains Runtime 25) using the bundled Gradle Wrapper. When Rust 1.87+ is installed locally, the native `p2l-runtime` library builds automatically (falling back to the built-in evaluator otherwise).

```bash
# Launch the desktop editor (Windows: .\gradlew.bat run or run-gui.bat)
./gradlew run

# Fetch a sample and generate / export from the CLI
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# Run tests / build an installer for the current OS
./gradlew test
./gradlew packageDistributionForCurrentOS
```

See [Development & CLI](docs/en/guide/DEVELOPMENT.md) for full CLI flags and module boundaries.

## Documentation

- **Getting Started & Editing**: [User Guide](docs/en/guide/USER_GUIDE.md) · [Canvas Editor](docs/en/guide/CANVAS_EDITOR.md) · [Assets & Layout](docs/en/guide/LAYOUT.md) · [Depth Split](docs/en/guide/DEPTH_SPLIT.md) · [Animation & Baking](docs/en/guide/ANIMATION.md) · [Presets & Modifiers](docs/en/guide/MODIFIERS.md)
- **Rigging, Simulation & Extensions**: [Skeleton & Pose](docs/en/guide/SKELETON.md) · [Swing](docs/en/guide/SWING.md) · [Physics](docs/en/guide/PHYSICS.md) · [Simulation & Baking](docs/en/guide/SIMULATION.md) · [MCP Authoring](docs/en/agent/MCP_AUTHORING.md) · [Algorithm Plugins](docs/en/guide/ALGORITHM_PLUGINS.md) · [Plugin Development](docs/en/guide/PLUGIN_DEVELOPMENT.md)
- **Formats & Specifications**: [PSD Layer Spec](docs/en/spec/PSD_LAYER_SPEC.md) · [Deformers & Parameters](docs/en/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [Export Targets](docs/en/spec/EXPORT_TARGETS.md) · [Runtime](docs/en/spec/RUNTIME.md) · [`.p2lrt` 2.0](docs/en/spec/P2LRT_V2.md) · [Project Format](docs/en/spec/PROJECT_FORMAT.md) · [Plugin Protocol](docs/en/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

Browse the [full documentation index](docs/en/README.md), [examples repository](https://github.com/tsunehimatoi/psd2live-examples), and [Roadmap](docs/en/ROADMAP.md).

## Contributing

- **[GitHub Issues](https://github.com/tsunehimatoi/psd2live/issues)**: Report reproducible bugs or export/rigging regressions (include version, OS, reproduction steps, and logs).
- **[GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)**: Usage `Q&A`, `Showcase`, `Plugins & Modifiers`, and architecture `RFCs`.
- **High-impact areas**: Build algorithm/modifier plugins with `plugin-sdk`; write lightweight host integrations for `p2lrt`; contribute open-licensed artwork, topology benchmarks, or docs via the [examples repo](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose).
- **Pull requests**: Read [CONTRIBUTING.md](CONTRIBUTING.md) and run relevant tests (`./gradlew test`); new authoring features must persist and replay cleanly across reloads.
- **Sponsorship & Donations**: If this tool has helped you, see [Sponsorship & Donations](docs/en/SPONSOR.md).

## License

| Component | License |
| --- | --- |
| Main application, algorithm contracts & built-in algorithms (`algorithm-api`, `algorithm-worker`, `algorithms/*`), Cubism and PSD export targets (`targets/cubism`, `targets/psd`) | [GPL-3.0](LICENSE) |
| Neutral rig IR (`format-model`), reference evaluator (`format-eval`), export compiler (`format-compile`), remaining export targets (`targets/raster`, `targets/runtime`, `targets/web`, `targets/spine`, `targets/dragonbones`, `targets/gltf`, `targets/unity`), Rust runtime `runtime/` (incl. `runtime/godot/`) | MIT, reusable standalone |

The application as a whole is distributed under GPL-3.0; see each module's `LICENSE`, [Export Targets](docs/en/spec/EXPORT_TARGETS.md), and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

### Third-Party Formats & Components (Notice)

This project is an independent open-source tool with no affiliation, sponsorship, or endorsement from Live2D Inc. Neither this repository nor its release packages include or distribute any Live2D Cubism SDK binaries, headers, or proprietary components. `Live2D`, `Cubism`, and related names/marks are trademarks of Live2D Inc. and are referenced solely to describe format interoperability.

This project does not replace any third-party software or commercial distribution license. If you choose to load official runtime libraries yourself (see [External SDK Setup](docs/en/guide/EXTERNAL_SDK_SETUP.md)) or use `.moc3` and related formats, obtain those components directly from official channels and ensure your usage and distribution comply with Live2D Inc.'s applicable license agreements and copyright terms.

- `PSD → PSD2Live → .p2lrt` (`p2l-runtime` is MIT-licensed)
- `PSD → PSD2Live → .moc3` (applicable EULA applies)
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt` (applicable EULA applies)
