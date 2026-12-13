<div align="center">

<!-- lang: zh en ko ja -->
> [中文](README.md) · **English** · [한국어](README.ko.md) · [日本語](README.ja.md)

# PSD2Live

**Open-source 2D character rigging and animation editor**

Built for desktop manual editing, AI collaboration, and layered PSD auto-generation,<br>
exporting to Cubism, VTube Studio, the bundled runtime, web, game engines, or video.

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?label=Download)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![License](https://img.shields.io/badge/license-GPL--3.0%20%2F%20MIT-blue)](#license)
[![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20Linux%20%7C%20macOS-lightgrey)](#download)
[![Cubism](https://img.shields.io/badge/Cubism-3.0%20%E2%80%93%205.3-ff6b9d)](#export-and-playback)
[![MCP](https://img.shields.io/badge/MCP-Local%20Server-8a63d2)](#connect-an-agent-mcp)

[Download](https://github.com/tsunehimatoi/psd2live/releases/latest) · [Quick Start](#quick-start) · [Documentation](docs/en/README.md) · [Changelog](docs/en/CHANGELOG.md) · [Roadmap](docs/en/ROADMAP.md)

</div>

**PSD2Live is a free and open-source 2D character rigging and animation suite.** It supports the entirety of the 2D character pipeline—assets and painting, meshing and deformation, rigging, simulation, animation, AI collaboration (MCP and plugins), and multi-target export. Start from a blank canvas by hand, generate a first pass from a layered PSD, or co-author the same project with AI; every edit is stored as a replayable operation in a branching history.

> [!NOTE]
> PSD2Live does not depend on Cubism Editor. Editing and export run on the built-in open-source evaluation engine, while most packaged builds also include an optional Cubism Native Preview to compare against official rendering and physics and verify export consistency. Features Cubism lacks—non-destructive modifiers, 2D simulation, world lighting and shadows—are baked on export into native deformers, parameters, keyforms, and pendulums. Delivered models do not depend on PSD2Live.

## Who It Is For

| If you are | What PSD2Live can do |
| --- | --- |
| **Looking for a standalone 2D rigging & animation editor** | Edit, preview, and export `.moc3` / `.cmo3` without Cubism Editor; built-in painting, incremental asset import, SVG vector layers, non-destructive modifiers, physics simulation, and animation tools |
| **Collaborating with AI or running automated pipelines** | The local MCP server shares the exact same underlying commands and branching history tree as the UI, with visual inspection, headless execution, and code-based modifier plugins—giving AI full capability while keeping a clear way to revert |
| **Experienced and tired of repetitive setup** | Generate meshes, deformer chains, facial parameters, shadows, and physics in one click, then refine on the canvas; manual edits are saved as replayable operations and survive regeneration |
| **A beginner who wants a moving model quickly** | Name and split layers by convention, import, and pick a preset to get a model with idle, blink, nod, and hair physics ready for VTube Studio or the web; learn progressively via the in-app Help and interactive tutorials |
| **Embedding characters in your own app** | Open-source Rust runtime `p2lrt` for C / C++, .NET, Android, web, and Godot with a built-in software renderer; also exports video, image sequences, and Spine, glTF, and Unity (experimental) |

## Desktop Editor

Even without auto-generation, PSD2Live works as a standalone 2D rigging and animation editor covering workflows beyond Cubism:

- **Add assets and references anytime, like a paint app**: No need to re-import an entire PSD just to add a part. Start from a blank canvas or drag in new images as ArtMeshes directly into the hierarchy tree, and pin reference images to specific poses while sculpting.
- **Paint directly inside the editor**: Built-in Paint mode (brush, eraser, selections, solid contour fill, edge stroke) lets you patch occluded areas or clean up edges without switching to external drawing software; applying paint beyond the original mesh bounds prompts to rebuild the mesh in place.
- **Native SVG vector assets and upscaling**: Use SVG directly as layer artwork—rasterized on demand at runtime so you can adjust resolution anytime or split by group; bitmap layers also support Texture Enhance (`Ctrl+U`) and 2× SVG vectorization.
- **Mix-and-match presets**: Choose, combine, toggle, tune, and customize a starting point to your liking, or **Apply** down to native objects when ready; experienced users can also **start from scratch with no presets at all**.
- **Canvas and rigging tools**: Depth split, automatic mesh island splitting, deform paths, deform brush, and full-pixel adaptive auto-meshing.
- **Cloth, shadow, and animation tools**: Built-in tools to conveniently generate 2D cloth and hair simulation (with canvas capsule obstacles and painted cloth texture directions) as well as world-lighting auto-shadows; on the animation side, supports parameter controller recording, motion template remapping, and physics / local WAV lip-sync baking.
- **Tuned performance and graphics controls**: High-framerate GPU live compositing; choose integrated or discrete GPUs directly on Windows, switch rendering paths (GPU / hybrid / software), and configure anti-aliasing, texture filtering, quality presets, FPS caps, and power-saving mode. The v3 project format provides fast open, incremental save, and non-blocking history compaction hints.
- **Batch automation and customizable workspaces**: Batch image export/import and automation (CLI / Asset Bridge / ComfyUI bridge), customizable shortcuts, dockable multi-workspace layouts, and `F1` interactive tutorials.

## AI Collaboration

> [!NOTE]
> At present, LLMs do not yet possess original character creation aesthetics aligned with human taste, so users still need a baseline understanding of rigging and art (which can be learned from videos or the built-in Help and tutorials). For AI collaboration, PSD2Live gives AI every possible capability, tool, and fallback without artificially restricting it; when the result falls short, the bottleneck is the current aesthetic limitation of LLMs, which still has to be filled in by the creator.

- **Same underlying interface as humans**: The local MCP server drives the exact same project commands and state machine as the desktop UI—meshes, deformers, parameters, modifiers, assets (including batch layer PNG export and replacement), and export are all exposed.
- **Visual and inspection tools**: Beyond structured queries (`workspace_overview`, `workspace_inspect`), PSD2Live provides tools to render arbitrary parameter poses, cropped canvas views, and reference comparisons so vision-capable agents can verify results visually.
- **Cross-platform headless execution**: Runs on Windows, Linux, and macOS, including headless mode with software rendering on Linux machines without a desktop or GPU—allowing **cloud agents (such as Grok Bot, Dot, etc.)** to operate projects and export freely on Linux hosts. You can try sending it to your cloud assistant and asking it to make an avatar for itself with PSD2Live (for now it will most likely send back a cute, imperfect GIF, though who knows what future LLMs might do—emergent skills on niche domains might still surprise us).
- **Git-style history tree as a safety net**: Every AI commit enters the same branching history tree as human edits, with dry-run previews (`workspace_preview_edits`), atomic batch commits (`workspace_apply_edits`), and Git-compatible branch, log, diff, and revert commands via MCP. Even if an AI drifts far off track, you can recover any prior state.
- **Write plugins in code (like mods)**: The plugin system supports standalone JAR packages, WebAssembly modules, and heavy AI / Python plugins in isolated external processes, offering broad expressive power and versatility in code. AI can write custom rigging, geometry deformation, physics, or batch-edit plugins and hot-load them into the workflow, and you can modify and share your own plugins (lightweight external plugins ≤ 10 MB embed into v3 projects; unfamiliar plugins will prompt for trust—please only confirm when you trust the source of the project or plugin).

## Auto-Generation & Visual Showcase

Importing a layered PSD recognizes Chinese, English, Japanese, and Korean layer names and generates adaptive meshes, a 3×3 nine-point stylized head turn (VTS-standard `AngleX ±30°` / `AngleY ±20°`), head/body deformer chains, facial parameters, world lighting shadows, idle/blink/nod/head-shake motions, hair physics, and cloth simulation—or you can choose manual rigging to skip presets.

The images below use two PSDs from the [examples repository](https://github.com/tsunehimatoi/psd2live-examples) (the body-motion clip uses a separate long-legged character project). Both examples were imported with the **Full** preset **without manual edits**; hair and skirt motion come from baked simulation. Test strips are rendered from CLI exports, and UI screenshots are captured from live editor frames.

### Editor

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-edit.webp" alt="Edit workspace: left workspace rail and hierarchy tree, edit canvas in the center, non-destructive modifier stack and layers panel on the right"><br><sub><b>Edit & Modifiers</b>: hierarchy, canvas, and non-destructive modifier stack with tuning, one-click upgrades, and Apply to native</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="Animation workspace: motions and expressions list, preview canvas, parameters panel, and animation editor"><br><sub><b>Animation</b>: motions and expressions, live preview, and parameters with timeline editing, controller recording, templates, and WAV lip-sync baking</sub></td>
</tr>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="Texture workspace: atlas page layout, model preview, and texture inspector"><br><sub><b>Texture</b>: arrange tiles on atlas pages and configure per-layer texture density</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/start-screen.webp" alt="Start screen: unified Open tile, blank canvas tile, project grid browser, and file details on the right"><br><sub><b>Start</b>: unified Open for <code>.psd2live</code> / <code>.psd</code> / <code>.cmo3</code> or start from a blank canvas, with filtering, sorting, and file details</sub></td>
</tr>
</table>

### Physics & Simulation

Body angles sweep up/down, left/right, and along an ellipse in sequence. Hair, skirt, sleeves, and ribbons are driven by baked simulation, lagging behind motion and swinging back when the character stops. On the left are each part's pin weights: 1 follows the body, 0 moves freely, and intermediate values pull proportionally.

<p align="center"><img src="docs/imgs/readme/star-orbit.webp" alt="Left: pin weights for simulated parts (back hair, front hair, skirt, sleeves, ribbons); Right: body angles drive up/down, left/right, and elliptical motion while hair and cloth lag and swing" width="785"></p>

<p align="center"><img src="docs/imgs/readme/sim-skirt.webp" alt="Skirt close-up: under the same body X/Y motion, simulation off (left) moves stiffly with the body, while baked cloth simulation (right) lags and swings back" width="660"></p>

### Auto-Rigging

Importing produces a complete head and facial rig out of the box: face Warp, facial planes, hair, and body follow are all driven by the same generated deformer chain.

I believe a format like Live2D should achieve its results through **deformation** wherever possible, so all built-in presets are driven by deforming the original artwork. In theory you can achieve expressions by swapping sprite variants (toggling different artwork layers), but I disagree with overusing sprite swaps—they should only be used when truly necessary.

![Head parameter space: two example characters across nine combinations of AngleX ±30 and AngleY ±20, auto-generated with no manual edits](docs/imgs/readme/rig-head.webp)

![Facial parameters: neutral, blink, smile, surprised, angry, and sad states](docs/imgs/readme/rig-face.webp)

### Automatic Mesh Topology

Meshes follow texture contours, forming rings around holes, thin bridges, and tips. Parameters can be tuned both globally and per layer.

![Topology stress test: a synthetic layer with 20 circular holes, 28 radial slots, a 6-hole hub, 12 thin spokes, and 4 tapering tendrils fitted by the auto-mesher; close-ups on the right](docs/imgs/readme/mesh-stress.webp)

![Edge rings and interior fill matrix: rows show 1/2/3 contour rings; columns show graded Poisson, adaptive quadtree, contour paving, and triangular fractal fills with vertex count, triangle count, and timing](docs/imgs/readme/mesh-params.webp)

![Wrap parameter: 26 hair strands spaced 2–10 px apart at wrap widths 0, 3, 8, and 20; larger wrap merges narrow gaps into a single contour with fewer vertices](docs/imgs/readme/mesh-wrap.webp)

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/mesh-real.webp" alt="Automatic mesh on an example character's long curly hair inside the editor"><br><sub><b>Real artwork</b>: long curly hair on an example character, with contours following each curl</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/sim-weights-hair.webp" alt="Pinned-vertex weights on back hair in Simulation mode, fading from red (pinned) at the top to blue (free) below"><br><sub><b>Vertex weights</b>: Simulation mode displays and paints pin weights on the same mesh (red = pinned, blue = free)</sub></td>
</tr>
</table>

### p2lrt Runtime Conformance

The Rust runtime replays the editor's reference poses and trajectories; geometry, physics, and simulation match across encodings.

![Runtime vs. editor evaluator conformance: maximum vertex error distribution for rigging alongside physics and simulation conformance](docs/imgs/readme/runtime-conformance.webp)

![Blend-mode consistency across hosts: 18 color blend modes, multiply/screen color, masks and inverted masks, isolated part groups, and 5 alpha compositing modes](docs/imgs/readme/runtime-blend.webp)

## Relationship with Cubism

PSD2Live runs without Cubism Editor while staying compatible with Cubism formats (most packaged builds include an optional Cubism Native Preview to verify rendering and physics against the official runtime). Every feature falls into one of three tiers:

| Tier | Meaning | Examples |
| :---: | --- | --- |
| **Lossless** | Natively supported by Cubism, or editing-only tools | Meshes, deformers, parameters, physics, motions; brushes, painting, splitting, auto-generation |
| **Baked** | Not native to Cubism, but baked into keyforms, parameters, or pendulums | Cloth/hair simulation, swing generation, geometric modifiers, auto-shadows |
| **Runtime-only** | Cannot be baked; active only in `p2lrt`, web, Godot, and raster exports | Planned dynamic lighting and stylized rendering—see the [Roadmap](docs/en/ROADMAP.md) |

When exporting `.moc3` / `.cmo3`, features in the second and third tiers downgrade according to the target version (Cubism 3.0 – 5.3) and are recorded in the loss report.

## Download

Download the latest release from [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest). See the [Changelog](docs/en/CHANGELOG.md) for what changed in each version.

| Platform | Packages | Notes |
| --- | --- | --- |
| Windows 10 / 11 x64 | Portable ZIP, EXE | Bundles a Java runtime with per-GPU selection—extract or install and run; `-ffmpeg` builds also bundle ffmpeg |
| Windows 11 ARM64 | Portable ZIP, EXE | Bundles a Java runtime; does not include Cubism Native Preview (Live2D does not ship Cubism Core for ARM64), so preview uses the PSD2Live runtime |
| Linux x86_64 / arm64 | Deb, tar.gz | Bundles runtime and Cubism Native Preview (arm64 experimental); supports X11 / GLX and optional native Wayland; for tar.gz, extract and run `PSD2Live/bin/PSD2Live` |
| macOS 13+ | DMG | Bundles a Java runtime; open and drag to Applications; for unnotarized downloads, right-click and choose Open in Finder |

<details>
<summary>Upgrading, uninstalling, and Linux notes</summary>

- **Upgrade**: install into the existing directory without re-picking the path; EXE / MSI installs from 3.1.x and earlier are automatically removed while reusing the original folder.
- **Uninstall**: keeps settings and workspace data by default, with an option to remove PSD2Live data as well. Saved project files and user files placed inside the install folder are always preserved.
- **Linux**: Native Preview does not support pure Wayland without XWayland or musl distros (such as Alpine); those environments fall back automatically to the built-in renderer. See [Cubism Native Preview](docs/en/guide/CUBISM_SDK_SETUP.md).

</details>

## Quick Start

1. **Prepare a layered PSD**. If you do not have your own artwork yet, [download the TML example ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip), extract it, and use `tml/psd-input/tml.psd`.
2. **Import and pick a preset**. On the Start screen, click **Open** (supports `.psd2live` / `.psd` / `.cmo3`) or drag the PSD straight into the window. The import wizard walks through mode selection (auto-generation vs. manual rigging), splitting, part/side assignment, presets, and face style. On your first try, keep **Stylized (Recommended)** and **Standard**, then click **Finish** on the Face Style page to create the project.
3. **Test a motion and make one edit**. Switch to the **Preview** workspace and play **Nod** or **Blink**. Switch back to **Edit**, select a mesh, and drag its opacity slider in the **Inspector**.
4. **Save, reopen, and export**. Press `Ctrl+S` to save a `.psd2live` project, then reopen it with **File → Open Project** (`Ctrl+O`) to verify your edit persisted. Press `Ctrl+G` to export Live2D. Open `.cmo3` in Cubism Editor, or load the exported folder from `.model3.json` in a Cubism player.

Press `F1` in the app to open the interactive tutorial under **Help**. See the [User Guide](docs/en/guide/USER_GUIDE.md) for the full walkthrough and common pitfalls, then try [Algorithm Plugins](docs/en/guide/ALGORITHM_PLUGINS.md).

### Preparing Artwork

Auto-generation quality depends primarily on how the PSD is layered:

- Split sclera, pupil, and upper eyelashes, keeping the part of the pupil hidden behind the eyelid;
- Provide open-mouth artwork (or separate upper teeth, lower teeth, and tongue);
- Separate front hair from back hair with overlap margin for occluded areas;
- Keep the body roughly upright, and rasterize layer effects and text beforehand.

See [PSD Layer Spec](docs/en/spec/PSD_LAYER_SPEC.md) for the full naming table. Unrecognized layers are preserved and can be assigned manually in the UI.

## Export and Playback

| Destination | Output |
| --- | --- |
| **Cubism Editor** | `.cmo3` model project (plus `.can3` when motions are included) for inspection and refinement in the official editor |
| **Cubism Runtime** | `.model3.json` + `.moc3` + textures, physics, motions, etc., loaded from `.model3.json` |
| **VTube Studio** | `.moc3` bundle plus `.vtube.json` with face-tracking mapped to standard parameters and one hotkey per motion |
| **Your own app / engine / web** | `.p2lrt` model for C / C++, .NET, Unity, Godot, Android, or a self-contained WebGL player page |
| **Images & Video** | PNG sequences, sprite sheets, GIF; APNG, animated WebP, MP4, WebM, ProRes 4444 (via ffmpeg) |
| **PSD** | Layered PSD at the current pose, or source PSD including generated layers |
| **Experimental** | Spine 4.2, DragonBones 5.5, and glTF 2.0 via CLI; Unity prefab under **File → Export As** |

Press `Ctrl+G` to export Cubism formats (target version 3.0 – 5.3, default 5.0); all other targets are under **File → Export As**. See [Export Targets](docs/en/spec/EXPORT_TARGETS.md).

> [!IMPORTANT]
> Always save a `.psd2live` project to continue working—it stores the original PSD, assets, settings, all edits, and history branches. The `.psd2live.json` file emitted alongside exports is only a diagnostic report. Verify final deliverables in the target editor and runtime; see [Export Targets](docs/en/spec/EXPORT_TARGETS.md) for supported scope.

Built-in rendering requires no official SDK. [Cubism Native Preview](docs/en/guide/CUBISM_SDK_SETUP.md) is optional for comparing against the official runtime's rendering and physics.

## p2lrt Runtime

[`runtime/`](runtime/) is an open-source (MIT) Rust runtime for playing exported `.p2lrt` models. The editor's software preview evaluates through the same library.

| Area | Details |
| --- | --- |
| **Core Evaluation** | Cubism-equivalent Warp / Rotation deformation, blend shapes, Glue, parts and draw order, opacity, and color channels; matches editor evaluation pose-for-pose |
| **Physics & Motions** | Pendulum physics following `physics3.json` semantics with wind and stabilization; up to 16 motion layers stacked by priority with events and part/model opacity curves; multiple active expressions |
| **Procedural Behavior** | Blink, breathing, eye gaze, and lip sync (optionally audio-driven); host code can layer external parameters on top of motions |
| **Advanced Extensions** | Optional runtime joint skinning, exact links, and real-time XPBD cloth/hair with collision; turning them off matches core evaluation |
| **Rendering** | Draw in your host following the header rules, or call the built-in software renderer `p2l_render` for RGBA output; supports all blend modes, masks, isolated groups, and culling |
| **Host Integration** | Read-only shared model across instances; staged updates, hit areas, logging, and custom allocators; internal errors invalidate only the affected handle |
| **File Format** | `.p2lrt` 2.0 chunked container with 1-to-1 core chunks matching `moc3`, optional extension chunks, deflate / zstd compression, and deterministic output |
| **Bindings** | C / C++ [`p2l_runtime.h`](runtime/include/p2l_runtime.h) (usable in Unreal), .NET / Unity bindings, Android, WebAssembly web player, and Godot 4 `P2LCharacter` node ([`runtime/godot/`](runtime/godot/)); see [Other Languages & Platforms](runtime/bindings/README.md) |

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="Web player running an example character in the browser with motion, expression, and lip-sync controls below"><br><sub>Web Player (WebAssembly + WebGL)</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="P2LCharacter node displaying an example character inside Godot 4"><br><sub>Godot 4 Node</sub></td>
</tr>
</table>

See [Runtime](docs/en/spec/RUNTIME.md) and [`.p2lrt` 2.0 Format](docs/en/spec/P2LRT_V2.md) for format and evaluation rules.

## Connect an Agent (MCP)

1. The MCP server is enabled by default and listens on `http://127.0.0.1:23871/mcp` when PSD2Live starts. Open **Settings → MCP** (gear icon on the right of the title bar) to disable it, or configure the port, access token, and exposed tool set (slim by default). The access token is stored in local user preferences.
2. Copy the command or configuration for your host (Claude Code, Codex, or generic JSON). Hosts that only support Stdio can use [`tools/mcp_proxy.py`](tools/mcp_proxy.py).
3. Have the agent inspect the project first with `workspace_overview` and `workspace_inspect`; discover operations not exposed as top-level tools with `workspace_list_operations` and invoke them via `workspace_call`.

Multiple edits can be committed atomically with `workspace_apply_edits`, or dry-run first with `workspace_preview_edits`. See [MCP Authoring](docs/en/agent/MCP_AUTHORING.md) for the interface and [Presets & Modifiers](docs/en/guide/MODIFIERS.md) for the modifier stack.

> [!NOTE]
> MCP does not generate images itself; adding new artwork requires image generation capabilities in the host.

## Build from Source

Requires JDK 25 (Windows release packages use JetBrains Runtime 25; see [Development & CLI](docs/en/guide/DEVELOPMENT.md)) and uses the bundled Gradle Wrapper. When Rust (`cargo`, `rustc` 1.87+) is installed, the Rust runtime is built automatically; without `cargo`, the build falls back to the built-in evaluator. On macOS 13+, run `./gradlew packageDmg` to build a DMG with a bundled runtime.

```bash
# Launch the GUI (Windows: .\gradlew.bat run or run-gui.bat)
./gradlew run

# Generate a model directly from a PSD via CLI
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"

# Export a project to another format, e.g. GIF
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# Run tests / package an installer for the current OS
./gradlew test
./gradlew packageDistributionForCurrentOS
```

Source builds use the built-in renderer by default; the official Cubism SDK must be obtained separately to build the native preview bridge. See [Development & CLI](docs/en/guide/DEVELOPMENT.md) for full CLI flags, packaging, and native preview builds.

## Documentation

| Getting Started | Rigging & Animation | Reference |
| --- | --- | --- |
| [User Guide](docs/en/guide/USER_GUIDE.md) | [Skeleton & Posing](docs/en/guide/SKELETON.md) | [PSD Layer Spec](docs/en/spec/PSD_LAYER_SPEC.md) |
| [Canvas Editor](docs/en/guide/CANVAS_EDITOR.md) | [Swing Generation](docs/en/guide/SWING.md) | [Deformers & Parameters](docs/en/spec/DEFORMER_AND_PARAMETER_SPEC.md) |
| [Assets & Layout](docs/en/guide/LAYOUT.md) | [Physics](docs/en/guide/PHYSICS.md) | [Export Targets](docs/en/spec/EXPORT_TARGETS.md) |
| [Depth Split](docs/en/guide/DEPTH_SPLIT.md) | [Simulation & Baking](docs/en/guide/SIMULATION.md) | [Runtime](docs/en/spec/RUNTIME.md) · [`.p2lrt` 2.0](docs/en/spec/P2LRT_V2.md) |
| [Animation Recording, Templates & Baking](docs/en/guide/ANIMATION.md) | [Algorithm Plugins](docs/en/guide/ALGORITHM_PLUGINS.md) | [Project Format](docs/en/spec/PROJECT_FORMAT.md) · [Document Layer](docs/en/spec/DOCUMENT_LAYER.md) |
| [Presets & Modifiers](docs/en/guide/MODIFIERS.md) | [MCP Authoring](docs/en/agent/MCP_AUTHORING.md) | [Algorithm Plugin Protocol](docs/en/spec/ALGORITHM_PLUGIN_PROTOCOL.md) |
| [Development & CLI](docs/en/guide/DEVELOPMENT.md) | | [Rig Presets Architecture](docs/en/spec/RIG_PRESETS.md) |

See the [Documentation Index](docs/en/README.md) for all docs, the [examples repository](https://github.com/tsunehimatoi/psd2live-examples) for sample artwork, projects, walkthroughs, prompts, and skills, and the [Roadmap](docs/en/ROADMAP.md) for upcoming directions.

## Contributing

Issues, reproducible PSDs, documentation fixes, and code contributions are all welcome.

You can also [submit to the examples repository](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose) to share artwork, projects, rigging tips, prompts, or skills.

- **Reporting bugs**: include the version, OS, reproduction steps, expected vs. actual behavior, and relevant entries from the log panel.
- **Submitting code**: run tests related to your change (`./gradlew test`); any new editing feature must save with the project and replay on reopen—see [Development & CLI](docs/en/guide/DEVELOPMENT.md).

## License

| Component | License |
| --- | --- |
| Application, `umamo` engine, `umamo-ir-bridge`, algorithm contract & built-in modules (`algorithm-api`, `algorithm-worker`, `algorithms/*`), Cubism & PSD export targets (`targets/cubism`, `targets/psd`) | [GPL-3.0](LICENSE) |
| Neutral rig IR `format-model`, reference evaluator `format-eval`, export compiler framework `format-compile`, other export targets (`targets/raster`, `targets/runtime`, `targets/web`, `targets/spine`, `targets/dragonbones`, `targets/gltf`, `targets/unity`), Rust runtime `runtime/` (including `runtime/godot/`) | MIT, reusable standalone |

The application as a whole is released under GPL-3.0; see each module's `LICENSE` and [Export Targets](docs/en/spec/EXPORT_TARGETS.md) for details. Third-party notices are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), and sample artwork terms are documented alongside each asset.

<sub>PSD2Live is an independent project and is not affiliated with or endorsed by Live2D Inc. This repository does not contain or distribute proprietary components of the Live2D Cubism SDK. Live2D and Cubism are trademarks of Live2D Inc.</sub>
