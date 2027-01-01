<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/DEVELOPMENT.md) · **English** · [한국어](../../ko/guide/DEVELOPMENT.md) · [日本語](../../ja/guide/DEVELOPMENT.md)

# Development & CLI

[Documentation](../README.md) · [User Guide](USER_GUIDE.md) · [Export Targets](../spec/EXPORT_TARGETS.md) · [External Runtime & Host Setup](EXTERNAL_SDK_SETUP.md)

This page is for running from source, using the CLI, or contributing code. Release packages already bundle a runtime—regular desktop users do not need this page.

---

## 1. Environment Setup

- **JDK 25**: On Windows, **JetBrains Runtime (JBR) 25** is recommended so the custom-drawn title bar keeps native window framing (maximize, snap, edge resize). Any JDK 25 works for building, testing, and running.
  - Windows packaging (`createDistributable`, `packageExe`) expects JBR 25 SDK and Windows SDK `mt.exe` by default; pass `-Ppsd2live.allowNonJbr=true` to package with a non-JBR JDK.
  - macOS `packageDmg` uses a Swift wrapper for native window framing and works with any JDK 25 running Gradle.
- **Gradle**: Use the bundled wrapper—`.\gradlew.bat` on Windows, `./gradlew` on Linux/macOS (written `./gradlew` below).
- **Optional Components**:
  - **`.moc3` Comparison & Host Layer**: Desktop Gradle builds enable the clean-room Host layer by default (see [External Runtime & Host Setup](EXTERNAL_SDK_SETUP.md)); standalone `cargo build` of `runtime/` omits it by default.
  - **Rust Runtime (`runtime/`) & Standalone Desktop Host (`native/desktop-host/`)**: When a compatible `cargo` is installed, Gradle builds both `p2l_runtime` (`buildRuntime`) and the desktop GUI-only `psd2live_desktop_host` (`buildDesktopHost`, providing Skiko window interop and zero-copy GPU vector overlays; never bundled in headless distributions or MIT `p2l-runtime`). Without `cargo` on Windows, Linux, or macOS, Gradle downloads SHA-256-verified prebuilt libraries from CI (`runtime-prebuilt` via `fetchPrebuiltRuntime` / `fetchPrebuiltDesktopHost`; disable with `-Ppsd2live.prebuiltRuntime=false`), falling back to the built-in evaluator if offline or unavailable. When iterating on native code, pass `-Ppsd2live.fastRuntime=true` to skip LTO for faster builds (do not use for packaging).

---

## 2. Running & Command-Line Interface (CLI)

```bash
./gradlew run                                     # No args: launch GUI (on Windows, tools/run-gui.bat also works)
./gradlew run --args="--help"                     # Show full CLI help
python tools/examples/fetch.py --case tml         # Download pinned example asset
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
```

### Direct PSD Export Options

Defaults match [`Main.kt`](../../../src/main/kotlin/io/github/psd2live/Main.kt) (note: GUI initial mesh spacing from `PipelineConfig` is `40`, while CLI defaults to `64`):

| Option | Default | Description |
| --- | --- | --- |
| `--input <path>` | Required | Input layered PSD |
| `--output <path>` | `psd2live-output` next to PSD | Output directory |
| `--lang <zh\|en\|ja\|ko>` | System locale | Output and log language |
| `--atlas <size>` | `4096` | Texture atlas size |
| `--mesh-spacing <px>` | `64` | Mesh spacing |
| `--mesh-pixels` | Off | Measure mesh lengths in source pixels instead of document units normalized to 2048 px on the long edge |
| `--mesh-wrap <units>` | `0` | Wrap-topology width to bridge contour gaps narrower than this value |
| `--head-strength <value>` | `1.0` | Head deformation amplitude |
| `--body-strength <value>` | `1.0` | Body deformation amplitude |
| `--mesh-only` | Off | Generate meshes only |
| `--no-deformers` | Off | Skip deformer generation |
| `--no-see-through` | Off | Disable brow and eye see-through under bangs (both enabled by default) |
| `--no-see-through-eyes` | Off | Disable eye see-through only (`--see-through-eyes` kept for compatibility) |
| `--see-through-opacity <0..1>` | `0.5` | Opacity of brows/eyes seen through bangs |
| `--no-motions` / `--no-physics` | Off | Disable motion or physics generation |
| `--no-cmo3` / `--no-moc3` / `--no-json` | Off | Disable individual outputs (at least one must remain enabled) |
| `--clear-user-data` | — | Standalone: clear current user settings, workspace store, and `~/.psd2live`, then exit (returns 1 if editor is running) |

### Subcommands & Installed Launchers

Installed packages and headless bundles provide the unified **`p2l`** CLI entry point (along with dedicated shortcuts `p2l-desktop`, `p2l-cli`, and `p2l-mcp`; legacy `psd2live` remains supported; from source, use `./gradlew run --args="<subcommand>"`):

- **Background Service & CLI Calls (`server` / `call` / `help` / `companion`)**:
  ```bash
  p2l server start --daemon --idle-timeout 600   # Start background headless instance (supports --companion tray mode)
  p2l server list                                # List all running GUI / companion / headless instances
  p2l call workspace_overview                    # Invoke any public operation with auto-filled context
  p2l help search modifier                       # Search operation contracts and built-in docs offline
  p2l companion --open ./model.psd2live          # Start desktop companion mode (tray-resident + on-demand popouts)
  ```
- **Multi-Target Export (`targets` / `export`)**: Exports `.psd2live` or PSD via the neutral IR and writes `<name>.<target>.report.json` loss reports (exit codes: `0` success, `1` failure, `2` invalid arguments):
  ```bash
  p2l targets
  p2l export model.psd2live --target gif --set clip=Nod --set size=512 --output out/gif
  ```
- **Headless Animation (`animation`)**: Inspect clips, record takes, apply templates, and bake physics or lip-sync (all output paths must be new files; see [Animation Guide](ANIMATION.md)):
  ```bash
  p2l animation --help
  p2l animation list model.psd2live
  p2l animation bake-physics model.psd2live Nod out.psd2live
  p2l animation bake-lip model.psd2live voice.wav out.psd2live
  ```
- **Headless MCP Server & Native Stdio Bridge (`mcp`)**: Exposes Streamable HTTP or native Stdio MCP endpoints without creating a window or Compose state (defaults to `~/psd2live-mcp`, isolated from the desktop app; supports `P2L_MCP_*` and legacy `PSD2LIVE_MCP_*` environment variables):
  ```bash
  p2l mcp [--port N] [--token T] [--store DIR] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all] [--strict-scope]
  p2l-mcp stdio [--instance ID | --project PATH] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]
  ```
- **External Component Management (`cubism` / `ffmpeg`)**: Install, inspect, or remove user-managed local Cubism Core and FFmpeg components on demand (with SHA-256 verification and mirror support):
  ```bash
  p2l cubism status | install <ZIP-or-dir> | remove
  p2l ffmpeg status | download | install <path> | remove
  ```

---

## 3. Testing & Packaging

```bash
./gradlew unitTest                                 # Fast unit & contract tests (excludes scenario & external worker/plugin tests)
./gradlew integrationTest                          # Scenario & external worker/plugin integration tests
./gradlew test                                     # Full daily JVM regression suite
./gradlew test pluginBuildTest                     # Full regression + real external plugin build & hot-reload verification
./gradlew test --tests "io.github.psd2live.scenario.CatalogContractsTest"
./gradlew createDistributable                      # App directory with bundled runtime
./gradlew packageDistributionForCurrentOS          # Current OS installer (Win: Inno Setup exe / Linux: deb / macOS: dmg)
./gradlew packageDmg                               # macOS only: DMG with Swift wrapper (requires macOS 13+)
```

### Packaging & Runtime Smoke Checks

- **Bundled Worker Check**: Algorithm plugins launch separate JVMs using the bundled `java.home/bin/java`. After packaging, verify startup without a system JDK and under paths containing spaces or non-ASCII characters:
  ```bash
  python3 packaging/smoke-test-workers.py build/compose/binaries/main/app/PSD2Live
  ```
- **Linux Launcher Check**: The Linux app image uses a manifest `Class-Path` JAR to avoid long-classpath launcher failures. Run after changing JDK or packaging settings:
  ```bash
  python3 packaging/linux/smoke-test.py build/compose/binaries/main/app/PSD2Live
  ```
- **Isolated GUI Launch** (avoids touching your installed app's workspace and `~/.psd2live/preferences.json`):
  ```bash
  ./gradlew writeRunArgs
  "$JAVA_HOME/bin/java" "-Duser.home=$PWD/build/gui-check/home" "-Dpsd2live.prefs.dir=$PWD/build/gui-check/home/prefs" @build/run/jvm.args
  ```
- **Git Plugin Distribution Test**: Requires local Git and `git daemon`. Set `PSD2LIVE_PLUGIN_GIT_TEST=1` and run `./gradlew test --tests '*ModifierPluginTest.gitTagsAndCommitsInstallPrebuiltPinnedPackages'`.
- **Host Layer & Granular GPU Pruning**: Desktop Gradle builds and precompiled WASM enable `cubism-host` by default (pass `-Ppsd2live.cubismHost=false` to omit); standalone manual `cargo build` of `runtime/` defaults to `["host-allocator", "gpu-all"]` (with `strip = "symbols"`, omitting the Host layer) and supports `--no-default-features` with granular `gpu-*` features (`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`) or `--features host-allocator` (`-lite`)—see [External Runtime & Host Setup](EXTERNAL_SDK_SETUP.md). After native edits, run `cargo check --locked --manifest-path runtime/Cargo.toml --no-default-features` and `cargo test --locked --manifest-path native/desktop-host/Cargo.toml` for fast verification.
- **External Example Assets**: Pinned by version and hash in [psd2live-examples](https://github.com/tsunehimatoi/psd2live-examples) and `tools/examples/fixtures.lock.json`. Fetch into `examples/<id>/` with `python tools/examples/fetch.py --case <id>` (or `--all`).

---

## 4. Developer Inspection Tools

Manual visual inspection and diagnostic tools in `src/test/kotlin/io/github/psd2live/tools/` only compile and run when `PSD2LIVE_TOOLS=1` is set (automatically skipped during `./gradlew test`), writing outputs to `build/tools/`:

```bash
PSD2LIVE_TOOLS=1 PSD2LIVE_SAMPLE=tml ./gradlew test --tests "io.github.psd2live.tools.ExportGoldenTool"
```

| Category | Representative Tools | Purpose |
| --- | --- | --- |
| Export & Goldens | `ExportGoldenTool`, `ExportGoldenComparisonTool`, `LayoutGoldenTool`, `SafetyGoldenTool`, `CubismCoreCheckTool` | Byte-for-byte export digest verification, geometry safety classification, and Cubism Core parity |
| Rendering & Visual Diff | `MotionSheetTool`, `RigReviewTool`, `FitDetectionTool`, `CubismParityTool`, `ShadowVisualTool`, `P2lrtShadowVisualTool`, `DeformerDeletionVisualTool`, `ArtPrimitiveV2VisualTool` | Generate pose sheets, motion GIFs, landmark fitting overlays, and renderer comparison sheets |
| Meshes & Skeleton | `MeshTraceTool`, `StructureMeshTool`, `SkeletonAutoViewTool`, `SkeletonBakeDiffTool`, `ModelProfileTool`, `RigStudyTool` | Inspect contour tracing, structural re-meshing, auto-skeletons, and model profiles |
| Simulation & Runtimes | `SimBakeSuite`, `DirectSimulationReviewTool`, `RuntimeConformanceTool`, `RuntimeSamplesTool`, `DragonBonesFidelityTool`, `WebPlayerCheckTool`, `GodotLayerSamplesTool` | Generate reference data for simulation and Rust/Web/Godot/DragonBones runtime conformance |
| UI & End-to-End | `ExportDialogTool`, `ModalDialogTool`, `CanvasLookSheetTool`, `TextureWorkspaceTool`, `LayoutPanelsTool`, `LayoutWindowTool`, `LinuxWindowModesTool` | Inspect dialogs, theme styles, texture/material workspaces, and Linux window modes |
| Performance Diagnostics | `FirstCorrectFrameTool`, `WindowActivationTool`, `CanvasPerfTool`, `PreviewFpsTool`, `CommitPerfTool`, `ModifierPerfTool`, `OpenPerfTool`, `SavePerfTool`, `ExportPerfTool`, `TexturePerfTool` | Measure first frame, canvas FPS, and commit/open/save/export stage timings |
| Long E2E Scenarios | `ExportTargetsScenario`, `GenerateAndRigScenario`, `PaintAndReplaceScenario`, `SplitThenRegenerateScenario`, `Cmo3ImportScenario`, `MotionScenario` | Full pipeline and cold-replay verification on synthetic characters |

Common environment variables: `PSD2LIVE_SAMPLE` (`tml`/`ds` or a PSD path), `PSD2LIVE_GOLDEN_LABEL` (golden snapshot label), `PSD2LIVE_TEST_CUBISM_CORE` (path to official Core shared library), `-Ppsd2live.testHeap=8g` (larger test heap for big models).

---

## 5. Codebase Layout & Core Invariants

The repository contains the root project plus 21 Gradle subprojects (see [`settings.gradle.kts`](../../../settings.gradle.kts)):

```text
psd2live/
├─ src/main/kotlin/io/github/psd2live/
│  ├─ document/          # Authoritative AssetPool, SceneState, AtlasSpec & value types (no core/project/application/ui deps)
│  ├─ rig/               # Rig model, keyform & deformer data structures
│  ├─ codec/             # Source image & format codecs
│  ├─ core/              # Generation pipeline, modifier stack, plugin runtimes & quality checks
│  ├─ project/           # WorkspaceDocument, WorkspaceStore & .psd2live v3 archives
│  ├─ migration/         # Explicit one-shot conversion boundary for legacy v1/v2/legacy projects
│  ├─ application/       # WorkspaceRuntime, host, command registry & schemas (no ui/Compose deps)
│  ├─ history/           # Branching Merkle undo / redo
│  ├─ agent/             # Local MCP server & public operations
│  ├─ help/              # Offline searchable help & manual index
│  ├─ render/            # Edit canvas & p2lrt native GPU rendering
│  ├─ ui/                # Compose Desktop UI, ViewModel, theme, shortcuts & interactive tutorial
│  ├─ i18n/              # 4-language message loader (modules/app-core/src/main/resources/i18n/)
│  └─ util/              # Shared utilities
├─ format-model/         # Neutral rig IR (MIT)
├─ format-compile/       # Export compiler framework & loss reports (MIT)
├─ format-eval/          # Runtime evaluation bindings (MIT)
├─ algorithm-api/        # Standalone JVM algorithm contract (MIT)
├─ algorithm-worker/     # External algorithm persistent worker host
├─ algorithms/           # Built-in algorithms (binding / geometry / motion / physics / shadow / simulation / swing)
├─ targets/              # Export targets (cubism / raster / psd / spine / runtime / web / gltf / unity / dragonbones)
├─ extensions/plugin-sdk/           # Python / Rust plugin SDKs & packaging scripts
├─ plugins/              # Native plugins (native-core)
├─ runtime/              # Pure Rust runtime (p2l-runtime, MIT, granular gpu-* pruning), Web / Godot bindings
├─ native/               # Standalone desktop GUI native host crate (native/desktop-host -> psd2live_desktop_host; excluded from headless & MIT runtime) and optional reference harnesses
└─ packaging/            # Windows / Linux / macOS packaging & smoke-test scripts
```

### Core Invariants

- **Module & Layer Boundaries**: MIT modules (`format-*`, open `targets:*`, `algorithm-api`) must never depend on GPL modules. Root package boundaries are enforced by `LayerDependencyTest`; never place pipeline or business logic inside Compose UI.
- **Single Source of Truth & Explicit Migration**: Pixels live solely in `AssetPool`, scene/layers/meshes/deformers/bindings live solely in `SceneState`, and atlas layout lives solely in `AtlasSpec`, persisted via structural-sharing Merkle history. Legacy formats convert once at the `migration/` boundary; active code must never keep duplicate synced copies or legacy replay branches (enforced by `SingleStateArchitectureContractTest` and `LayerDependencyTest`). GUI and MCP share the exact same operations; see [Document Layer](../spec/DOCUMENT_LAYER.md).
- **4-Language Sync**: New UI strings must update all four `Messages{,_zh_CN,_ja,_ko}.properties` files (`CatalogContractsTest`); in-app manual pages must sync `manual/{zh,en,ja,ko}/` (`ManualTest`); feature updates must sync `src/main/resources/whatsnew/<lang>.md` (`WhatsNewTest`).
- **Delivery Check**: When shipping runtime models, include every file referenced by `.model3.json`. `.psd2live.json` is a diagnostic report only—save a `.psd2live` project to continue editing later.

### Data Flow & Common Feature Recipes

```mermaid
flowchart LR
    Doc["WorkspaceDocument<br/>(AssetPool + SceneState + AtlasSpec + Settings)"] --> Eval["Modifier Stack & Scene Evaluation<br/>(Immediate-Mode Single Source)"]
    Eval --> IR["RigIrCompiler -> RigIR"]
    IR --> Export["ExportTarget<br/>(Cubism / p2lrt / Web / Unity / Video)"]
```

- **Add an authoring edit**: Implement the deterministic state update in `document/scene/` / `core/` → register the operation + strict `requestSchema`/`resultSchema` in `application/operations/WorkspaceAuthoringOperations.kt` → dispatch from UI via `beginEditorGesture` / `beginEditorField` → test undo/redo and save/reopen round-trips.
- **Add UI & shortcuts**: Reuse `LocalToolColors` / `LocalToolTypography` / `PanelChrome` / `Compact*`, register shortcuts only in `ui/state/prefs/ShortcutRegistry.kt`, and sync all 4 `Messages*.properties`.
- **Add a generator or export target**: Register generators in `core/DocumentGenerators.kt` with `GeneratedOverrides`; implement `:format-compile` `ExportTarget` with deterministic outputs (no timestamps or random IDs).
- **Key contract tests**: `LayerDependencyTest` (module/package boundaries), `SingleStateArchitectureContractTest` (single-source state & zero legacy leakage), `CatalogContractsTest` (4-language keys & operation contracts), `ManualTest` (in-app manual parity & `mcp.txt`), `ProjectFormatV3Test` (lossless archive round-trip), `P2lRuntimeValidationTest` (Rust runtime & C ABI), and `pluginBuildTest` (end-to-end plugin build).

---

Related: [Contributing](../../../.github/CONTRIBUTING.md) · [Plugin Development & Hot Reload](PLUGIN_DEVELOPMENT.md) · [External Runtime & Host Setup](EXTERNAL_SDK_SETUP.md) · [CI & Release](CI_RELEASE.md) · [`build.gradle.kts`](../../../build.gradle.kts)
