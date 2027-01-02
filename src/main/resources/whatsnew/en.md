## v4.2.0 · 2027-01-02

### New Features & Architecture

- **Immediate-Mode Single-Source State & Resident GPU Pipeline.** Unified pixel assets, scene state, and atlas layout onto one authoritative immediate-mode state, unified desktop rendering onto native OpenGL / Metal / Direct3D 12 backends, and migrated older projects cleanly on open.
- **Full Imported-Model Mesh Editing & Painting.** Imported model meshes (`.cmo3`, etc.) now support canvas display, picking, persistent selection, on-demand atlas repacking, direct painting, and full MCP listing, querying, animation, and texture export.
- **Runtime C ABI 1.9 & Canvas Mask Toggle.** Added full-matrix GPU drawing and host-ordered expression priorities in `p2l-runtime`, fixed restarting fading-out expressions, and added a canvas toggle to ignore clipping masks.

### Fixes & Improvements

- **Cross-Backend Clipping Mask & Visibility Parity.** Aligned clipping-mask rules across canvas, reference rasterizer, Rust GPU, Godot, and Web; initialized hierarchy visibility from source files, kept hidden folders/parts out of thumbnails and raw exports, and picked the frontmost mesh on equal draw order.
- **Deformer Preservation & Stability Fixes.** Preserved deformer geometry and Bezier controls when unbinding the last parameter axis, and fixed `llvmpipe` MSAA edge remains and hierarchy CPU thumbnail scheduling races.

## v4.1.4 · 2026-12-27

### Fixes & Improvements

- **Closed-Mouth Layer Classification Fixes.** Preserved teeth and tongue tags in closed-mouth poses and generalized closed-mouth component matching across naming variations.
- **MCP Simulation & Physics Editing Improvements.** Unified simulation and physics modifier field definitions across inspection and editing operations; added optional rest positions for automatic weights, full obstacle/wall/collision-paint fields, and unconstrained physics bounds.
- **Project Archive Concurrency & CLI Path Detection Fixes.** Prevented background project history size checks from interfering with incremental `.psd2live` archive saves, and fixed `p2l` CLI launcher detection when `PATH` entries contain trailing slashes or macOS symlinked directories.

## v4.1.3 · 2026-12-26

### Fixes

- **Fix Windows Packaged Desktop Startup Failure.** Preserved the bundled `runtime\bin` DLL directory while excluding the working directory from Windows DLL searches, fixing a startup failure in packaged `v4.1.2` `PSD2Live.exe` builds when loading `awt.dll` dependencies (`v4.1.3` supersedes `v4.1.2`).

## v4.1.2 · 2026-12-26

### Security & Fixes

- **Stop Loading Libraries and Programs from the Working Directory (GHSA-64pc-34f4-5pvr).** Fixed an issue where opening a project from Explorer could cause PSD2Live or its runtime to load native libraries (`p2l_runtime`, Cubism Core, preview renderer, or Windows DLLs) or resolve external executables from the project's folder (thanks to @Des1re7 for responsibly reporting and fixing this).
- **Installer, Asset Loader & Plugin/URL Security Hardening.** Hardened Windows installer cross-scope uninstall privilege boundaries; blocked path traversal, symlink escapes, malformed archives, and non-PNG texture payloads in the Cubism asset loader; fixed local Cubism SDK ZIP license extraction path checks; restricted browser and release links to HTTP(S), blocked remote plaintext `git://` plugin installs, validated dev source IDs and same-origin queue auth, and added the SignPath Foundation code signing policy to `SECURITY.md`.
- **Legacy Migration Prompt Race Fix.** Fixed a race condition where the opening-project task state could interfere with confirming a legacy project migration prompt.

## v4.1.1 · 2026-12-25

### New Features

- **DPI-Aware Real ArtMesh Thumbnail Previews.** Added a unified async Skia ArtMesh preview component with mipmap caching and adaptive trimming, replacing generic ArtMesh wireframe icons with live rendered artwork thumbnails across the hierarchy tree, skeleton panel, breadcrumb bar, pick menu, and parameter popups.

### Fixes & Improvements

- **Pinned SHA-256 Verification for FFmpeg 9.1 & Upscaler Downloads.** Replaced mutable `latest` and retired download URLs with pinned FFmpeg 9.1 archives verified by SHA-256 digest and exact byte size across all platforms, blocked unpinned mirror expansions, and added `--sha256` to `p2l ffmpeg`; also pinned SHA-256 checksums for built-in Real-ESRGAN and RealCUGAN upscaler downloads in Asset Bridge.
- **Reorganized Four-Language READMEs & Backfilled `v4.1.0` Changelog.** Reorganized all four-language READMEs around Editor Core, RigIR, the modifier stack, and the 16-panel workbench with refreshed screenshots and clearer license boundaries, and backfilled the full `v4.1.0` release changelog.

## v4.1.0 · 2026-12-25

### New Features

- **Native Bone, DeformInfluence & SurfaceSlice Primitives.** Promoted Bone, DeformInfluence, and SurfaceSlice to first-class core primitives running natively in `.p2lrt` standard mode, lowering cleanly (or baking on demand) for Cubism (`.moc3` / `.cmo3`), and exporting real bone skinning and slice sub-meshes to glTF, Unity (upgraded to importer v9 with bone hierarchies, bindposes, Bone4 weights, and slice subMeshes), and DragonBones. Added cross-layer sync weight brushes, nested bone display in the hierarchy tree, and Cubism v5+ glue blend shapes with dynamic influence intensity modulators.
- **White-Box Modifier Stack, Stage Cursor & Explicit Legacy Migration Gateway.** Overhauled the modifier stack with clear four-language I/O contract labels, a fixed 4-column zero-jitter trailing action rail, reorderable explicit manual stages, a pipeline Stage Cursor, and a Clean Apply exit path. Added white-box parameter rebinding, Order host/add-on hierarchies, preset switch remapping, lifted coupled eyelid modifier order restrictions, and replaced implicit conversions with an explicit four-path legacy migration gateway (Stack / Bake modes with diff previews).
- **Project Storage Governance, Docked Project Storage Panel & Rest-Space Spatial Resampling.** Separated in-memory Session Undo from persisted milestones with lightweight milestone saves by default, and added a docked Project Storage workspace panel with cache clearing and automatic GC for unreachable embedded plugins, deleted layer rasters, stale rig objects, and content-addressed blobs. Anchored cloth colliders, wall openings, vertex groups, skeleton weights, deform paths, glue, and slices in normalized rest space with automatic spatial resampling on remesh and locked stable layer-to-drawable identities across retagging, reordering, and deletions.
- **JSON Preferences Store, Selectable Windows Install Scope & Cross-Platform CLI / File Associations.** Migrated preferences to file-backed `~/.psd2live/preferences.json` with one-time legacy migration, cross-process locked merging, and portable sidecar overrides; Windows Inno Setup now defaults to current-user mode with a selectable current-user / all-users install scope. Added zero-dependency native Windows console launchers (`p2l`, `p2l-desktop`, `p2l-cli`, `p2l-mcp`) with silent PATH registration, optional `.psd2live` / `.p2l` file associations and desktop integration (Windows, Linux `.deb` / MIME, macOS UTI), a CLI management row in Settings → Files & Data, `P2L_*` env aliases, and `tsunehimatoi.p2l` WinGet manifest tooling.
- **User-Managed FFmpeg (PATH Detection & On-Demand Install).** Removed bundled `-ffmpeg` Windows release variants in favor of automatic PATH discovery and on-demand installation from Settings → Files & Data or `p2l ffmpeg` (`status` / `download` / `install` / `remove`, with mirror and proxy support).
- **`p2l-runtime` Multi-Platform GPU Backends (C ABI 1.8) & Standalone `p2l-player`.** Added native **OpenGL 3.3 / ES 3.0**, **Direct3D 11**, **Vulkan 1.1+**, and **iOS Metal** hardware-accelerated backends alongside Android / iOS / HarmonyOS NEXT optional Cubism host support, accompanied by the standalone MIT lightweight cross-platform model viewer `p2l-player`.
- **Redesigned App Icon Suite & Reorganized Export Menu.** Replaced the desktop icon with a unified family featuring platform-specific framing (Windows/Linux tight squircle, macOS HIG `.icns` / Dock icon, and borderless full-bleed asset), reorganized **File → Export** into six clear categories, and split MOC3 and CMO3 into separate export dialogs.

### Fixes & Improvements

- **Faster Large-PSD Streaming Import, Meshing & Runtime Startup.** Switched layered PSD import to streaming reads with parallel raster decoding to cut peak memory; parallelized atlas resampling, preview texture uploads (eliminating UI-thread freezes), and texture mipmap generation; precompiled D3D12 DXBC and Metal `.metallib` shaders at build time; and added dead-pixel/deformer pruning, compact float codecs, and in-place streaming PNG unfiltering for `.p2lrt`.
- **Cross-Evaluator Parity, Cubism / Physics & `.moc3` Compatibility Hardening.** Unified the JVM deformation math kernel and aligned native Rust / WASM evaluation parity (deformer opacity cascades, zero-opacity isolated group culling, repeat-parameter wrapping, key snapping, glue blend shapes, and custom physics gravity/wind); added automatic sibling `.model3.json` and companion asset discovery when opening standalone `.moc3` files; and hardened `physics3.json` defaults, multi-group output blending, CMO3 vertical physics inputs, and 16-bit index guards.
- **Startup Stability, Asset Bridge & Ecosystem Maintenance.** Prevented false GPU startup recovery downgrades via owner PID liveness checks and graceful-exit disarming; updated Asset Bridge's default OpenAI image model to `gpt-image-2.6`; preserved binary ABI compatibility and signature isolation for archived plugins; added sponsorship docs and upgraded four-language READMEs and multi-platform CI / Release pipelines (including Android NDK and iOS XCFramework artifacts for `p2l-runtime`).

## v4.0.0 · 2026-12-20

### New Features

- **Adaptive Streamline Mesh Engine & PSD Import Mesh Preview.** Replaced the legacy contour mesher with a unified streamline topology engine combining dark-crease centerlines, homotopic medial skeletons, and zero-clipping outer envelopes for clean low-poly fit on complex silhouettes. Backbone and fill budgets (20%–400%) are now decoupled alongside wide-range advanced controls. The PSD import wizard adds a dedicated Mesh step with a searchable left-hand layer list featuring cropped live thumbnails and a pinned global entry, paired with right-dock parameter controls, bidirectional list/canvas hover highlighting, single-layer focus, and multi-ring edge-band previews.
- **Native Direct3D 12 & Metal GPU Canvas and Preview.** Added cross-platform native Direct3D 12 (Windows), Metal (macOS), and software rendering backends across both the editing canvas and preview viewport via the unified `p2lrt` renderer, unlocking uncapped high-FPS tearing presentation on Windows with VSync off and sharper HiDPI UI rendering.
- **Overhauled Canvas UX & Visual Ergonomics.** Unified Rig mode and the Arrow/Transform tool with double-click target switching; added Object/Element focus mode (background dimming and hover silhouettes), a floating hierarchy breadcrumb bar, Blender-style radial pie menus, a thumbnail `Alt`-pick menu, inflate pin mode, sleeker warp/transform handles, and separate Preview/Edit mesh visibility toggles.
- **Dockable Logic Graph, Spatial Collision Painting & Interactive Preview.** Added a dockable dual-mode visual node graph / script editor (AOT-compiled for runtime execution), depth-ordered touch policies, dynamic surfaces, and 2.5D cloth collision and wall-opening painting tools. Upgraded the preview canvas into an interactive sandbox with direct XPBD cloth grabbing, a middle-mouse pan shake inertia toggle, a unified preview/physics FPS bar, and a preview-only physics toggle.
- **Desktop Companion Mode, On-Demand Stage Windows & Agent CLI/MCP Suite.** Added desktop companion mode (`psd2live companion` / `server start --companion`) and on-demand single-module native stage windows with dynamic GPU handoff and live preview binding. Added `server`, `call`, `help`, and native `mcp stdio` CLI subcommands; orthogonally decoupled MCP tool shape and capability scope; added a unified four-language help catalog, batch variables/dry-run/progress callbacks, spatial queries, audits, motion rendering, and full MCP authoring for logic graphs, surfaces, touch policies, and colliders, plus `README4AGENT.md`.
- **Append-Only Incremental Save & Crash Recovery for v3 Archives.** Switched v3 `.psd2live` saves to in-place append-only ZIP updates that write only changed entries with automatic dead-space compaction, paired with journal and tail-scan crash recovery for faster saves on large projects and stronger data safety.

### Fixes & Improvements

- **Major UI & Rendering Performance Gains.** Introduced partial dirty-region replay, hardware-clipped panel isolation, a 3-slot compositor surface ring, frame-batched resize dragging, virtualized hierarchy tree and modifier stack lists, and direct Skia painters for parameter tracks and 2D pads to drastically cut redraw overhead while scrolling, resizing, and hovering.
- **Modifier Stack, Keyform Overrides & Headless Packaging Polish.** Added an Apply All button and compact detail header to the modifier stack, plus pre-override caching to skip unchanged simulation prefixes on deform commits. Improved conflict routing between auto-deform modifiers and manual edits, fixed moved-key editing, widened-range override routing, and parameter track marks, allowed read-only re-export when external plugins are absent, and bundled built-in algorithm plugins into the headless Fat JAR.
- **Runtime Compatibility, CLI Polish & Documentation Overhaul.** Fixed Cubism host clip/hit-area naming, deformer color cascades, CJK expression/motion name handling, and WebAssembly `.moc3` lifecycle edge cases, and established a standalone MIT `p2l-runtime` sync and release pipeline. Unified CLI output flags and UTF-8 encoding, auto-filled call context, detached Windows daemon processes, preserved project names on export after Save As, overhauled all four-language READMEs and manuals, and added community standards files.

## v3.15.0 · 2026-12-16

### New Features

- **Unified `p2lrt` Editor Preview & One-Click Local External `.moc3` SDK Installer.** Editor preview and canvas evaluation are now unified on the built-in `p2lrt` runtime (including nested layer groups and isolated compositing). For 1:1 external SDK comparison previews, users can install and hot-activate an official SDK archive or directory directly from Settings, the preview canvas toolbar, or CLI (`psd2live cubism install`) without compiling.
- **Unified `.moc3` Host Bridge for Native & WebAssembly Runtimes.** Desktop distributions and exported web players (`p2l.js` / `p2l_runtime.wasm`) now ship with an open-source clean-room host layer by default, loading both `.p2lrt` and external `.moc3` model bundles through one unified interface, including fallback handling for standalone `.moc3` files without textures in `P2LPlayer`.

### Fixes & Improvements

- **Runtime Evaluation & Rendering Performance.** Optimized `p2lrt` evaluation, partial OpenGL VBO uploads, and the WebAssembly player rendering path.
- **Clean Distribution Packaging & Consolidated Notices.** Removed third-party SDK redistribution pathways from release packages and updated external runtime guides and `THIRD_PARTY_NOTICES.md`.

## v3.14.1 · 2026-12-15

### Fixes & Improvements

- **Major Edit-Mode Canvas Rendering & Interaction Speedup.** Decoupled base artwork passes from the 4x MSAA overlay layer and added native nested layer-group and 8-bit mask FBO compositing in the OpenGL canvas renderer so grouped/clipped rigs stay on GPU compositing instead of falling back to software rendering. Removed redundant Compose recompositions during hover, pan, zoom, and parameter scrubbing, and added intra-frame hover/drag coalescing, mesh boundary caching, See-Through drawable reuse, and incremental deform evaluation for smooth dragging on complex rigs.
- **Faster Cold Project Open/Save & Texture Pipeline.** Accelerated v3 `.psd2live` open and save I/O with lock-free ZIP index reads, streaming PNG decoding and SHA-256 verification, zero-copy `transferTo` saves, and memory-bounded parallel frame compression; parallelized raster resampling, alpha premultiplication, and atlas compositing while offloading heavy image conversions off the UI thread; fixed a workspace conflict race when opening projects with embedded plugins and added a decoding indicator in the image lightbox.
- **Smoother Cubism Preview Loads, Bounded Modifier Evaluation & UI Polish.** Offloaded Cubism preview model preparation off the UI thread with chunked RGBA texture uploads, suspended GPU frame waiting cleanly when windows are hidden or disposed, switched modifier wave evaluation to a bounded worker pool with synchronized memo caches, and fixed hierarchy relationship arrow clipping and adaptive draw-order ruler layout across zoom levels.
- **Broadened Device Startup Compatibility & Crash Auto-Recovery.** Switched packaged desktop JVM defaults from ZGC to universal G1GC (fixing pre-launch VM aborts on older Windows 10/LTSC builds, hooked memory APIs, and 64 GB+ Linux hosts hitting `vm.max_map_count` limits); added progressive graphics startup crash recovery that automatically degrades from 4x MSAA to safe single-sampled rendering and full software rendering after an interrupted GPU driver init; hardened `< OpenGL 3.3` capability checks, `noexec` `/tmp` native extraction fallbacks, wide-char Unicode Windows paths in `live2d_renderer.dll`, and `MACOSX_DEPLOYMENT_TARGET=13.0` for macOS Ventura/Sonoma.

## v3.14.0 · 2026-12-14

### New Features

- **Standalone Headless Bundles & Cross-Platform Fat JAR.** Added GUI-free headless portable packages (Windows, Linux, and macOS on x64 and ARM64 with a minimal bundled runtime) plus a cross-platform Fat JAR (Java 25+) for CLI batching, CI, and MCP automation without desktop graphics dependencies.
- **Headless MCP Environment Variables, Lifecycle Controls & Multi-Instance Registration.** Every `psd2live mcp` flag now supports environment variable fallbacks, along with `--locale`, `--pid-file`, `--parent-pid` (auto-exit when parent exits), `--idle-timeout`, and shared multi-instance registration for seamless discovery alongside desktop windows.

### Fixes & Improvements

- **Stable Cubism Export IDs & Semantic Short Names.** Newly created built-in swing and chain modifiers now use concise Cubism-style parameter IDs. Long IDs exported to `.moc3` use order-independent deterministic short hashes with sidecars updated in lockstep, reported as approximated rather than dropped.
- **Locale-Independent Deformer Lookup in MCP.** Workspace overview now exposes a locale-independent deformer `role` alongside stable target IDs so cross-locale scripts can locate core containers reliably.

## v3.13.3 · 2026-12-14

### New Features

- **Bezier ArtMesh Split Tool.** Added a Bezier curve split tool on the canvas with feathering, overlap, and live preview, flood-filling opaque pixels only for clean part separation.
- **Multi-Instance Windows, Adaptive MCP Port & Cross-Project Copy/Paste.** Run multiple PSD2Live windows in parallel with isolated locks, logs, recovery, and temp files, plus a conflict prompt to focus already-open projects. The MCP server now auto-probes fallback ports, and rig, keyform, and motion clipboards persist across projects.
- **Hierarchy Relationship Views & UX Upgrade.** Added a 3-mode view switcher in the Hierarchy panel to inspect masks (clipping), glue, and depth-split relationships, along with drag-to-clip prompts, inline popovers, relation-aware sorting, root-to-selection path highlighting, relation/ruler toggles, and unified hover callouts.
- **Per-Layer Mesh Alpha Coverage & Threshold Overrides.** Override alpha coverage and alpha threshold on individual layers from the Mesh panel or MCP without regenerating other layers.

### Fixes & Improvements

- **Docs, In-App Help & CLI/MCP DX Improvements.** Added a glossary, workflow guides, and a plugin development/hot-reload guide, enabled full-text manual search in the in-app help panel, and improved MCP help resources and CLI/MCP descriptions.
- **Fixed Plugin Development & Build Issues.** Auto-stages the plugin SDK with `format-eval`, inherits `JAVA_HOME` and TLS truststore settings in Gradle child processes, preserves executable permissions for external worker files, and adds `$PYTHON` command token support.
- **Fixed Missing Draw Order Step in MCP Settings Inspection.** Workspace settings inspection now includes the draw order step (`drawOrderStep`).

## v3.13.2 · 2026-12-14

### Fixes & Improvements

- **Fixed part splitting on models with active modifiers.** Component split planning, mesh splitting geometry, and the PSD import split preview now consistently operate on the pre-modifier base mesh and atlas UVs, preventing misaligned parts or distorted textures when a modifier stack is present.
- **Hardened headless CLI exit & MCP runtime isolation.** All CLI commands now run in headless mode without initializing GUI graphics settings, fixing hangs after CLI export or generation; the headless MCP server no longer overwrites the desktop app's runtime status file by default and adds `--help` output and a shutdown watchdog.

## v3.13.1 · 2026-12-14

### New & Fixes

- **Native "Apply (Bake to Base)" UI in the Modifier Stack.** Added an **Apply** button in the Modifier Stack header, row context menu, and confirmation dialog so you can bake modifier outputs directly into native model parameters, meshes, and deformers and remove them from the stack (undoable with `Ctrl+Z`), including merging frozen modifiers and their predecessors into the base rig.
- **Preserved simulation fingerprints on apply.** Applying upstream modifiers now keeps authored part roles and expression signatures intact so downstream simulation modifiers stay valid instead of invalidating.
- **Fixed in-process plugin class isolation.** Loaded simulation plugin helpers child-first, tightened the host/plugin shared interface boundary to the exact `algorithm-api` contract, and isolated the physics plugin implementation to prevent conflicts between custom/versioned plugins and the host app.

### Additional notes on the v3.13.0 plugin system

- **Built-in plugins, external plugins & project size.**
  - Plugins come in two kinds: **built-in plugins** shipped with the app (all 7 bundled algorithm packages total about **3.9 MB** and are not duplicated into each project) and **external plugins** (custom or third-party).
  - When saving a v3 `.psd2live` project, lightweight external plugins you use (up to **10 MB** each) are automatically bundled inside the project file, increasing file size only by those plugins themselves; built-in and heavy external plugins are pinned by version and materialized results instead. Updating PSD2Live therefore preserves older projects without breaking their existing look.
- **Blender-style modifier workflow.**
  - Using plugins feels like Blender's modifier stack: stack non-destructive modifiers in order, toggle or tweak parameters anytime, and click **Upgrade** / **Upgrade All** whenever newer bundled or local plugin versions are available (fully undoable).
  - Just like in Blender, you can click **Apply** on a modifier to permanently bake its output into the native base model and avoid conflicts with manual edits.
- **Author plugins like Minecraft mods (JAR + WASM).**
  - Plugins are standalone **JAR packages** or **WebAssembly (WASM) modules** (with external processes supported for heavy AI workloads). Your AI agent can build and package modifiers just like writing Minecraft mods—editing models using the code workflow LLMs know best.
- **Share reusable plugins.** If you build a generally useful plugin, feel free to share it with the community by opening a GitHub Issue linking your repository or submitting a Pull Request.

## v3.13.0 · 2026-12-14

### New

- **Reworked plugin architecture (in-process hot-plug, sandbox, and external heavy plugins).**
  - Built-in algorithms and lightweight third-party plugins now run directly inside the app with restart-free install, update, toggle, and uninstall—no more file-locking issues on Windows.
  - Added **WebAssembly sandboxed plugins** (no file or network access) and **heavy AI / Python / GPU external plugins** whose model weights and runtimes are stored in shared local folders rather than duplicated per project.
  - Independent modifiers now evaluate in parallel, and plugins can directly read the original source artwork.
- **Portable lightweight plugins in v3 projects with trust protection.**
  - Saving a v3 `.psd2live` project automatically bundles used lightweight third-party plugins (up to 10 MB) inside the project file and avoids duplicate source image copies, so sharing or moving projects to another computer works without missing-plugin errors.
  - Opening a project with unverified embedded plugins loads safely in materialized-result mode (**without running any embedded plugin code**) and shows an **Untrusted Embedded Plugins** dialog: you can keep the materialized results to preview, edit other parts, and export as usual, or click **Trust & Enable** once you verify the source.
  - Projects using heavy external plugins can still be previewed, edited elsewhere, and exported on machines without the local model or runtime; those resources are only needed if you choose to re-run that modifier.
- **One-click modifier version upgrades (never silent, fully undoable).**
  - Existing projects stay pinned to their original plugin versions so updating the app or plugins never silently alters your rig.
  - When a newer compatible plugin is installed, **Upgrade** and **Upgrade All** buttons appear in the Modifier Stack panel. Upgrading preserves your parameters and manual edits as a single undoable history step (`Ctrl+Z`), and is also available via MCP (`modifier_upgrade`).
- **Streamlined navigation, refreshed Projects browser & update checker.**
  - Removed the redundant nested sidebar on the Start page so app pages and open project tabs are cleanly separated in both left and top navigation layouts; open projects are labeled "Editing" with a direct "Continue Editing" action.
  - Upgraded the Projects browser to column-count grid scaling, unified card and thumbnail styling, added filter and "Recent / Name" sort controls, and aligned the right-hand file inspector.
  - Added **Check for Updates** (via GitHub Releases) and moved What's New into the **Help** menu.
- **Direct Windows GPU selection & optional Linux Wayland support.**
  - Windows now enumerates installed GPUs directly and writes per-adapter graphics preferences without shelling out to external registry tools.
  - Added optional native Wayland display support on Linux.

### Improvements and fixes

- **Much faster project opening, quicker startup & smaller installers.**
  - Cached the latest modifier-stack output so reopening a project no longer recomputes every modifier from scratch, with intermediate stages loaded on demand—significantly cutting open time and memory usage.
  - Upgraded the bundled runtime to JDK 25 / JBR 25 with startup warmup caching, and removed redundant UI libraries and duplicate bundled algorithm packages for faster launch and noticeably smaller installers.
- **Legacy project plugin compatibility & crash guards.**
  - Fixed compatibility when opening or upgrading older projects using built-in binding plugins (eye smile/emotion/aftershock, body/arms, hair, and mesh splitting).
  - Fixed false shared-parameter validation errors caused by localized parameter display names.
  - Broken plugins are now blocked cleanly with a clear message before applying instead of crashing the interface.
- **Cross-platform & legacy OS stability fixes.**
  - Fixed Windows 10/11 dark title bar and GPU preference fallbacks, frame-sync stall risks, Cubism preview startup initialization errors, and Linux launcher compatibility issues.

## v3.12.0 · 2026-12-13

### New

- **Project Format v3 & lossless migration.** Introduced the v3 project storage format for significantly smaller archives, near-instant opening, incremental saves, and integrity verification. Opening legacy v1/v2 projects now offers one-click lossless migration to v3 (with options to keep a backup or clean up after verification, or open directly in compatibility mode).
- **History governance, non-blocking compaction & MCP Git history.** Added **Settings → Project & History** for configuring step/size compaction thresholds, hot-zone retention, and cleanup policies, paired with a non-blocking status banner offering one-click Repack, Prune Branches, Squash Cold, and Save Shallow Copy. Expanded MCP with Git-compatible history branching, log, diff, and compaction operations.
- **9-point stylized head turn & VTS angle mapping.** Restored the 3×3 nine-point stylized head/face turn grid and remapped default head angles to VTS-standard `ParamAngleX` (`-30..30`) and `ParamAngleY` (`-20..20`) with rescaled preset motion curves, while preserving `-45..45` / `-30..30` compatibility for historical pinned face plugins in existing projects.

### Improvements and fixes

- **Neck `ParamAngleZ` lowering & parameter kind guards.** Fixed lowering of ordinary `ParamAngleZ` blend bindings on the neck during MOC3 export, and added guards and notices against incompatible parameter kinds during editing and export ([#103](https://github.com/tsunehimatoi/psd2live/issues/103)).
- **Storage, history & memory hardening.** Bounded v2 history cache memory, hardened v3 packfile compression, crash recovery, and memory limits, eliminated lazy-history leaks, and fixed cold-history squash and UI threading edge cases.

## v3.11.0 · 2026-12-12

### New

- **Texture enhancement & Asset Bridge workspace.** Added a docked Texture Enhancement workspace (`Ctrl+U`, or from the hierarchy tree and materials panel) with side-by-side comparison, alpha-safe upscaling, automatic hardware detection, a 3-engine 8-model local catalog with one-click installation, matting post-processing, and live progress/log output. Ships with 9 asset bridge providers, with profile and cache management under **Settings → Asset Bridge** and **Files & Data**.
- **ComfyUI bridge plugin & MCP material extensions.** Added the `ComfyUI-PSD2Live-Bridge` plugin with starter workflows, and expanded MCP with `material_replace_image`, `layer_export_png`, and runtime discovery/proxy helpers so external tools and AI agents can export, process, and replace project layer images directly.
- **Unified Start page & onboarding overhaul.** Simplified Start navigation into unified **Open** (`.psd2live`, `.psd`, `.cmo3`), **Start from Blank Canvas**, and empty-state **How to Start?** tiles; merged a **How to Start** pipeline, art, and layer-splitting guide with direct cross-links into the manual under **Before you begin**; added Algorithmic Auto-Generation vs. Manual Modeling (No Presets) mode selection, per-step "Don't show again" opt-outs, and a final-step MCP collaboration toggle in the PSD import guide.

### Improvements and fixes

- **Rendering & graphics settings.** Expanded background frame rate caps (60 / 90 / 120 / 240 FPS) and raised the power-saving foreground cap to 60 FPS; released cached Skia pictures before GL context teardown for safer window disposal and exit.
- **UI consistency & job reliability.** Moved texture enhancement into a non-blocking workspace page, aligned import mode and help pages to a flat DCC layout without decorative chrome, and fixed coroutine cancellation propagation and cross-platform packaging checks.

## v3.10.0 · 2026-12-12

### New

- **Reversible HD vectorization, original/SVG review, and paint order viewer.** Measure quality-gated 2× HD SVG candidates for single, selected, or all raster layers while keeping the original artwork visible and preserving fitted rig geometry. Added an original/SVG comparison dialog (freeze pose, inspect 1×/2×/4× regions, try on the live model, and explicitly adopt or restore the original raster even after reopening), a step-by-step **Review SVG paint order** viewer, and artist-confirmed named-group extraction in **Split SVG parts…**.
- **High-frame-rate live compositing & power-saving graphics options.** Rebuilt preview evaluation and GPU compositing so parameter scrubbing, canvas pan/zoom/tool drags, timeline playback and scrubbing, physics pendulums and response graphs, the texture atlas, simulation overlays, and inspector controls update smoothly without UI layout stalls. Graphics settings now default to VSync off with an unlimited frame rate, and add **Power saving mode** (60 FPS active / 10 FPS background) and **Pause live preview rendering while window is inactive**.
- **Workspace reference pins context for modifier plugins.** Modifier plugins declaring the `reference_pins/1` contract now receive pinned workspace reference layers as canvas rectangles and PNG textures directly from the project.

### Improvements and fixes

- **Internalized engine & desktop stability.** Unified rig evaluation, rendering, and Cubism CMO3/MOC3 formats onto the internalized engine with generational ZGC enabled; hardened GPU context lifecycle and window disposal, and fixed ViewModel deadlocks, slider scrub jumps, compositor hole flashes, Windows rounded border chrome alignment, and concurrent project-open re-entry.
- **Rigging, splitting, and mouth fitting fixes.** Fitted mouth inputs now accept detail roles with aligned outline unit scaling ([#102](https://github.com/tsunehimatoi/psd2live/issues/102)); signed head-turn face surfaces evaluate across `-1..1` with aligned yaw side-lock keys; single-side layer splits preserve their existing side without unintended L/R splitting and guard eyelid inference; arm swing now accepts plugin-provided face or body bindings.

## v3.9.1 · 2026-12-02

### New

- **Native SVG import, HD re-rendering, and part splitting.** Preserve native `MaterialKind.VECTOR` materials across the material library, drag-and-drop, layer image import/replacement, and Layout manifests, with improved compatibility for external SVGs using UTF-8 BOM, namespace prefixes, CSS `<style>` variables/descendant selectors, and `<circle>`/`<ellipse>` gradients. Re-rasterize vector materials via density presets (`1×` / `2×` / `4×`) or custom pixel dimensions without altering canvas size, and split composite SVGs by top-level `<g>` groups, leaf elements, or explicit rules into aligned vector parts and layers (GUI & MCP `material_split_svg`). Removed the obsolete local `nunif` texture upscaling pipeline (legacy settings are safely ignored on load).

### Improvements and fixes

- **Unified skeleton architecture & modifier stack integration.** Evaluate skeleton skinning, folded rotations, and follow physics inside the modifier stack so skeletons bake reliably in modifier-stack projects, restoring `ParamArm*` parameters and Wave/Cheer preset motions ([#100](https://github.com/tsunehimatoi/psd2live/issues/100)). Preserve authored skeletons and weights across preset upgrades, strict conversions, and cold reopen, and integrate skeleton editing with timeline preview keying, posed painting undo/reload, compound pose controls, paired wing split-and-bind, and simulation/joint solve reuse.

## v3.9.0 · 2026-12-01

### New

- **World lighting and auto shadows.** Added a Shadow panel and world light sphere (azimuth, elevation, style, and automatic skin tone) to generate cast and form shadows, create or adjust shadow distances manually, and bake them while preserving soft shadow masks across preview, raster export, and the runtime.
- **Geometry Bend modifier.** Added a non-destructive Bend (`geometry.bend`) modifier to the modifier stack, bending neutral meshes along parent Y while preserving existing keyform offsets across save, reopen, and export.
- **Animation recording, templates, and baking.** Record parameter controller gestures, retarget and apply motion templates, and bake model physics or local WAV audio into editable keyframe tracks in both the desktop editor and CLI. Duplicate built-in clips as custom motions before baking physics.
- **Simulation canvas tools.** Add, move, and delete capsule obstacles on the simulation canvas that follow non-simulated target meshes, and paint or erase cloth grain directions directly on the canvas (unpainted regions fall back to pin gradients).
- **Paint mode enhancements.** Added solid contour fill and edge strokes (in both the canvas and MCP), plus an optional mesh rebuild prompt when painted pixels extend beyond the original mesh bounds.
- **Plugin build sharing.** Export pinned development plugin builds as installable ZIPs so they can be installed and replayed in other environments.

### Improvements and fixes

- **Layout, materials, and reference images.** Add reference images from the File menu and preserve rotation across display modes and layer-stack placement; drop materials directly into hierarchy positions (including under generated deformers) in one undoable step; preview pending layers during motion playback; and reuse compatible legacy material placements.
- **Mouth rigging and editing.** Opt in to fitted mouth-open artwork hidden in the PSD, and click-drag once more after the mouth push/pull brush snaps to a keyform to edit directly at that key.
- **Preview, export, and desktop stability.** Restore document settings, atlas arrangement, and saved tracking state when opening desktop projects; fix Cubism preview rebinding and context cleanup after window replacement, atlas page reuse and deduplication, and Cubism export ID remapping, physics links, authored idle clips for custom rigs, and modifier-generated parameter tracks; fix the Fade example write scope (`1.0.1`) and missing plugin dependency reporting.

## v3.8.5 · 2026-11-26

### Improvements and fixes

- **Depth splitting.** Fixed modifier errors after creating front and back layers. The front layer follows the back layer, and splitting preserves manually moved vertices and the textures of pasted copies.
- **ID conversion and mesh splitting.** Modifier bindings follow renamed meshes and split source layers. Pasted meshes keep their draw order when renamed, and reference images stay pinned to the same pose when parameter IDs change.
- **CMO3 export.** Exported objects carry valid keyforms and metadata, fixing missing data in some exported projects.
- **Workspace and documentation.** The left workspace rail can collapse, with its layout configurable in Settings. The documentation language switcher is available in Chinese, English, Japanese, and Korean.

## v3.8.4 · 2026-11-21

### Improvements and fixes

- **Reload PSD** — Use **Model > Reload PSD** to refresh layer artwork from an updated PSD while keeping the existing rig, project file, and undo history. Meshes that would clip new pixels are rebuilt automatically with their forms, weights, and paths preserved. ([#97](https://github.com/tsunehimatoi/psd2live/pull/97))
- **Full alpha pixel mesh coverage** — Added an optional mesh setting to cover every pixel with alpha > 0, keeping soft antialiased edges, faint glows, and fine hair strands intact at the mesh border. ([#96](https://github.com/tsunehimatoi/psd2live/pull/96))
- **Deform and parameter editing** — Warp deformers can now enable vertex and Bezier editing levels together, and holding `Shift` while dragging points, handles, or the transform box constrains movement to the primary axis. Editing intermediate poses snaps parameters to their nearest keyforms with a toast hint, alongside modifier blend-shape override support and component keyform highlighting. ([#81](https://github.com/tsunehimatoi/psd2live/issues/81), [#94](https://github.com/tsunehimatoi/psd2live/pull/94), [#95](https://github.com/tsunehimatoi/psd2live/pull/95))
- **History and layer fixes** — Undo, redo, and history checkouts now preserve the current parameter pose instead of resetting to defaults. Fixed deleted pieces of a split layer remaining in the visible layer analysis. ([#92](https://github.com/tsunehimatoi/psd2live/pull/92), [#93](https://github.com/tsunehimatoi/psd2live/pull/93))
- **UI polish** — Unified the start hub with a collapsible rail for help and settings, refined vector icon rendering and auto-sized dropdown menus, and compacted deform tool options into dropdowns.

## v3.8.3 · 2026-11-19

### Improvements and fixes

- **PSD import guide** — Preview and split disconnected meshes, review layer bindings, select a modifier preset, and compare head-turn styles before creating a project. Choose which workspace to open when creation finishes.
- **Head and mouth rigging** — Head turns fit the drawn features and hair more closely. Edit generated mouth-open keyforms on the canvas and adjust the closed-mouth artwork's opacity curve independently.
- **Simulation and weights** — Paint vertex weights and bake physics simulation directly into keyforms.
- **VTube Studio export** — Export a model-selection icon and use the project's motion and expression names. Write `ScreenButton: -1` for unassigned hotkeys to address an Expression Editor issue with older exports. ([#90](https://github.com/tsunehimatoi/psd2live/issues/90))
- **Desktop compatibility** — Fix packaged launcher and worker issues on Linux, encoding for Windows paths containing Chinese characters, and working-directory handling in the packaged macOS CLI.

## v3.8.2 · 2026-11-18

### Improvements and fixes

- **Automatic mouth rigging**: improve hidden mouth artwork and cavity mask selection, refine independent upper and lower lip deformation, and reduce gaps and corner jitter when closing the mouth.
- **Modifiers and presets**: preserve manual edits when applying modifiers and update them in dependency order. Save preset selections and edits correctly, and retain working outputs when one modifier fails.
- **Start page and import**: reorganize the start page for creating, opening, and resuming projects, preserve import presets, and fix transparency in PSD thumbnails.

## v3.8.1 · 2026-11-17

### Improvements and fixes

- **PSD import and plugin isolation**: handle irregular PSD input more robustly; failed modifiers retain error details and isolate dependent features while other features continue working.
- **Brows and deformation precision**: fix composition of brow shape, blink and spring bindings, and improve inverse deformation precision on large canvases.
- **Eye see-through masks**: preserve existing hair clipping while adding eye windows; export targets without composite masks report the feature loss.
- **Custom plugin development**: add plugin scaffolding, builds, parameter controls and undoable code updates; fix dependency locks and reloading older build artifacts.
- **Desktop compatibility**: improve Linux window movement and file selection, and recover from failed transparent-background sessions.

## v3.8.0 · 2026-11-15

### New

- **Modifier menu & conflict indicators**: the preset add menu is reorganized into a progressive 3-column layout, marking hard and soft modifier conflicts in both the stack and add menu.
- **Nested part settings & behavior preview**: collapsed part plugins expose nested sub-feature controls with live behavior preview in the inspector.

### Improved

- **Preset & terminology alignment**: unified "Stylized" algorithm terminology and preset names, with refined default preset options.
- **Source PSD binding & export parity**: improved source-frame bindings for single eyes, layered mouths, and creature attachments, preserving split mesh references on `.cmo3` round-trip.
- **Preview responsiveness & caching**: scoped build plans and bounded caches reduce redundant rebuilds and keep edited frames and save status synchronized.

## v3.7.1 · 2026-11-11

### New

- **macOS app**: PSD2Live ships as a Mac app in a DMG for Apple silicon (arm64) and Intel (x86_64), with the system menu bar and window buttons and its own Java runtime. It is not notarized: right-click it in Applications and choose Open the first time.
- **Side marks in layer names**: ">" marks the character's left and "<" the character's right, wherever the other side words go (full-width ＞ / ＜ too).

## v3.7.0 · 2026-10-27

### New

- **Rig modules by area**: the generated rig is organised into areas (eyes, brows, mouth, head, hair, body, outfit, expressions, motions), each with a choice of base and modules that add up; new projects use the modern recipe with every applicable module on, with presets and a cost budget.
- **Eyes and brows fitted to the art**: lids come from the eye white's outline and the closed-eye line and close down the face when the head tilts or turns; brows turn along an arc and move the upper lids, which carry the mood when bangs hide the brows.
- **A mouth that opens in stages**: the mouth opens by its lip edges in stages, with vowels, face capture, the jaw and pressed / parted lips; mouths drawn in layers (lips, lip lines, teeth, inside) are supported, teeth and tongue move whole with their lips, and the mouth can open past its drawing into a shout.
- **Head turns in depth**: the head turns as a cylinder with features, front hair, back hair and ears at their own depths; far side locks go behind the face at the end of a turn.
- **Hair, outfit and body in chains**: hair bends in segments like a pendulum chain; skirts, ribbons, pendants, animal ears, tails and wings swing in chains; the chest bounces, arms swing and the neck shares the head's tilt.
- **Expressions and natural motion**: Cheek and Gloom moods, richer standard expressions (shy, sleepy and gloomy added), natural blinks and glances, and a VTube Studio mapping tuned for module rigs.
- **Feature points**: `Shift+Y` shows the eyes', brows' and mouth's handles on the canvas; drag to refit, every pose following, Alt-click to return to the art.

### Improved

- Blush, shading and the bangs' shadow are clipped to the face, so a turn never carries them off it.
- Workspace tabs drag smoothly, all the way to either end.

### Compatibility

- Older projects generate with the legacy recipe, byte for byte as before, and are offered an upgrade to the module rig.

## v3.6.7 · 2026-10-24

### New

- **Graphics settings**: a new Settings > Graphics page: render path (GPU / software canvas / software), graphics card, a quality preset, window and canvas antialiasing (MSAA, SSAA), texture filtering, vsync, preview and background frame rates.
- **One call per editor gesture in MCP**: read and set ruler guides, import as reference, preview expressions, soft-selection deforms, symmetric strokes and more; refusals tell their causes apart and writes read back.

### Improved

- **Settings layout**: flat headings and two-column rows instead of cards.
- **Lighter GPU canvas**: less work per frame, and a drag no longer recomposes the toolbars and status bar.
- **Faster saves**: small projects save about a third faster, with identical archives.

### Fixes

- The editing canvas draws on the GPU on Linux again instead of skipping every frame, and the restore prompt no longer opens blank and frozen (#62).
- The editing canvas draws masks, multiply / screen colours and every blend mode as the preview does.

## v3.6.6 · 2026-10-24

### New

- **Free transform of selections**: the Paint free transform (`Alt+T`, or `T` in Paint mode) puts the selection's pixels (or the whole layer) in a box to move, scale and rotate; Enter applies it as one stroke, Esc puts it back.
- **Quick selection and resizing selections**: a quick selection brush joins the selection tool; the paint menu expands or contracts the selection and selects opaque pixels.
- **Whole eyes through the bangs**: eye whites, irides with highlights, lashes and closed-eye lines can show through the bangs, on by default for new projects; rigs made under the 3.6.5 rules update when regenerated.

### Improved

- **Knife folded into Mesh points**: the tool has a Points face (`Alt+M`) and a Line face (`K`) whose polyline lets the mesh fold along it; recorded projects replay as before.
- **Interior handles in Object mode**: `Shift+I` switches to Object mode with no mesh points under the handles; clicking another object picks it.
- **Tab switches modes**: Tab toggles between Object mode and the mode last used.
- **A shorter canvas display rail**: only pinned toggles show, and only when the canvas has something for them; pin or unpin from "View ▾". Onion skin moves to the animation editor's toolbar and random pose to the parameters panel.

### Fixes

- The editing canvas shows inverted masks and add / multiply blends correctly.

## v3.6.5 · 2026-10-23

### New

- **Paint selections and tools**: a selection tool (`Alt+L`) with marquee, ellipse, lasso, polygon lasso and magic wand, adding, subtracting, intersecting, feathering and inverting; brushes, fills and gradients stay inside it. New gradient, blur brush and global fill, with a stabilizer, mirror symmetry and lock transparency.
- **Mesh points**: the Edit-mode mesh point tool (`Alt+M`) adds points by click or stroke, drags them, connects with Shift-click and removes points or edges with Alt-click, optionally mirrored; the topology menu adds delete edges and re-triangulate.
- **Interior handles on the canvas**: `Shift+I` drags bulge, pressure and the propagation arrow and draws and edits fold guides on the canvas, in step with the panel.
- **Keyform tools**: the Deform keyform menu pastes a copied shape onto other keys or objects (blended or flipped), restores the default shape, interpolates between neighbouring keys and edits several keys at once; `Shift+T` lays a temporary lattice over the selected points.
- **Canvas aids**: grid, ruler guides (with snapping, saved with the project), onion skin and random pose, toggled from the canvas's bottom-right corner.
- **Copy, paste and rename**: `Ctrl+C` / `Ctrl+V` in Object mode copy meshes, deformers, parts and parameters; a mesh's topology can be duplicated onto other layers; find and replace by name or ID; convert IDs in bulk with every reference following.
- **Expressions, pose and events**: the animation panel makes expressions from the current parameters (add / multiply / overwrite, fades), sets pose groups of which one shows at a time and puts events on motions; exports write exp3, pose3 and motion UserData, and generated models come with smile, sad, angry and surprised.
- **Hit areas**: set hit areas from the inspector or the hierarchy and click in the preview to test them; exports write them to model3 and the VTube Studio package.
- **Timeline aids and loops**: parameter bookmarks, shy, freeze, markers and motion trails; close a loop in one step, and let a parameter repeat for continuous spins.
- **Brows through the bangs**: generation shows brows covered by bangs semi-transparently above them, with adjustable opacity, and can be turned off.

### Improved

- **Editing alongside the agent**: the runtime is the workspace's only authority; when an agent commit lands, the editor's pending changes yield only the conflicting fields and the rest still commit, and saving records what is really there.
- **Screen blend**: a PSD's Screen layers export as Cubism 5.3 Screen and as an approximated Add for earlier versions, noted in the loss report; generated-result overrides now keep color, opacity and draw order edits too.
- **Window modes**: pick windowed, maximized or full screen under Settings > Display, remembered; `F11` or View > Full Screen toggles full screen, and maximizing no longer covers the taskbar.
- **New look**: panels are rounded cards on the window background with tighter spacing; title bar menus, dropdowns and context menus share one frosted menu style.

### Fixes

- Painting a generated lip outline explains that it comes from the mouth layer and mouth settings instead of reporting a missing source layer; the parameter name's right-click menu unbinds it from the selected mesh or deformer (#55).
- The saved window size stays inside the screen's usable area, so the title bar can't open off screen.
- On large canvases, adding a deformer to a mesh, moving a bone or squeezing a whole root mesh no longer reports false collapses or regeneration conflicts (#56, #59).

### Compatibility

- Projects holding expressions, a pose or hit areas are refused by earlier builds instead of losing that data.
- Screen layers in older projects export as Screen (or Add) after reopening instead of Normal.

## v3.6.0 · 2026-10-20

### New

- **Manual and tutorials**: the help page is laid out like the Cubism manual and tutorial site, each page tagged its relation to Cubism, linked to its Cubism page and ending with its MCP operations.
- **References are hierarchy members**: background, in-stack and foreground references coexist in any number, lock, pin to keyforms, with a continuous opacity slider and Alt+R to show or hide; a reference image and an ArtMesh convert into each other.
- **Mesh along texture structure**: rebuild a mesh's inside along the creases, shading boundaries and pattern lines drawn into its texture, migrating keyforms, paths, weights and glue.
- **Mirror keyforms**: the deform menu mirrors a key onto its opposite key, the opposite-side object or in place; Shift+M mirrors in one step.
- **Drop where you mean it**: the drop position decides the action (material, hierarchy insert, placed layer, reference, image replacement or library-only import); a dropped CMO3 opens directly.
- **Materials and CMO3**: every layer has its material and links no longer break silently; an imported CMO3 gets its atlas packed from the current layers.
- **Compressed history tree**: consecutive linear versions share one card, a toolbar toggle restores the per-node view, and double-clicking a card checks out the last step of its run.

### Improved

- **Edit before generating**: a Layout project not generated yet edits meshes, deformers, parameters and the hierarchy like any project, and exports directly.
- **Smoother**: the edit canvas paints on its own, parameter drags and pose-less panels no longer recompose every frame, and PSD import prepares in the background (#50).
- **Materials panel**: shows usage counts, lists the layers using a material on hover, and its menu edits tags, sets the default reference and selects the using layers.
- **Interior panel**: uses the same toolbar and folding sections as the other inspectors, with the audition as sliders and a 2D pad.
- **Freeze diagnostics**: the console goes to a log file and a UI freeze over 5 seconds writes a thread dump (#52).

### Fixes

- **MOC3 user data**: exporting user data writes `userdata3.json` and references it from `model3.json`.
- **Texture binding**: imported images and reference layers no longer bind their textures to a placeholder tile.
- **Reference layer placement**: a Layout reference layer draws at its own canvas rectangle.

## v3.5.2 · 2026-10-18

### Fixes

- The window no longer freezes or goes black when the GPU cannot multisample or a canvas GPU draw fails; it falls back to a compatible way of drawing (#48).

## v3.5.1 · 2026-10-17

### New

- **Interior shaping**: give a mesh outline-preserving surface changes inside it (bulge, press, folds), try them with the pointer; saved with the project and exported.
- **Unity prefab export**: Export → Unity Prefab… bakes parameters and motions into blend shapes and an Animator, so the character folder drops into a Unity project.
- **Reference layers**: keep a layer as reference (Ctrl+Alt+R): it stays on the canvas but out of the rig and exports.
- **Layout manifest**: open a Layout project from a psd2live-layout manifest; layers not generated yet move to the front or back, or a step forward or backward.

### Fixed

- Fractional draw orders in CMO3 export, CMO3 imports that hung or drifted in draw order, 3.5.0 material and generation regressions, and a crash in the Animation workspace.

## v3.5.0 · 2026-10-15

### New

- **Start, Help and Settings are pages**: all three are pages at the head of the tab strip instead of dialogs. Their panels drag, tab together, float and close like the editor's, the arrangement is remembered, and "Reset layout" restores it. F1 opens Help, Ctrl+, opens Settings.
- **Material library**: import images, PSDs, the layered images inside CMO3 files and SVGs; sort them into folders, tag and preview them, and export a folder as a PSD. Materials are saved with the project. {tutorial=LAYOUT}
- **Place first, then generate**: a Layout project starts from an empty canvas; drag materials onto it and arrange them before generating the rig. Afterwards keep adding images and changing tags, and "Regenerate" merges them in while your edits stay. {tutorial=LAYOUT}
- **Material window**: double-click a material to view and paint it in its own window, with the same tools as the canvas's paint mode; every layer using it updates together. {tutorial=PAINT_MODE}
- **Semantic tags**: the layer table's type, part and side become tags that combine, and you can add your own.

### Improved

- **Long hair bends with a head tilt**: hair below the chin turns back as the head tilts (new tuning "Long hair hold on tilt", 80% by default) instead of swinging out whole.
- **Reference image and close-ups**: a material can be laid over the edit canvas as a reference, kept out of generation and export; close-up materials can be cropped from it.
- **Painting is no longer bounded by the mesh**: paint anywhere on the canvas; what falls outside the mesh becomes new layers when applied.
- **Context menus and dropdowns match**: every panel's menus share one look and animation, opening from where you clicked.
- The editor's "Select" mode is now called "Object" mode.

## v3.4.5 · 2026-10-13

### Fixed

- **Saving and recovery**: saving, closing and crash recovery agree on the project's state, and consecutive pose edits commit in order.
- **Import sources kept**: projects keep the imported PSD / CMO3 content and no longer depend on the outside file.
- **Empty layers**: PSDs with empty layers save and reopen normally.
- **Separate-mesh check**: a failed check shows its error, and the check stops after 60 seconds.

### Improved

- **Examples ship separately**: example materials, projects and outputs moved to their own repository, downloaded when needed.

## v3.4.4 · 2026-10-13

### Fixed

- **Saving and closing**: projects save and close again after long editing sessions.
- **Undo and redo**: a field being typed in is committed before the history moves. {tutorial=PROJECT_HISTORY}
- **Import and deformers**: 16-bit PSDs, relative layer masks and TIFF orientation read correctly.
- **Export and motions**: a failed export restores the previous files; GIF frame timing and Bézier motion trimming are fixed. {tutorial=LIVE2D_BRIDGE}
