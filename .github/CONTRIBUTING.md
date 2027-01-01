# Contributing to PSD2Live

Thank you for contributing to PSD2Live! This guide is designed for both **human contributors** and **AI coding agents** working on the repository.

- 中文开发文档：[`docs/zh/guide/DEVELOPMENT.md`](../docs/zh/guide/DEVELOPMENT.md)
- English developer guide: [`docs/en/guide/DEVELOPMENT.md`](../docs/en/guide/DEVELOPMENT.md)
- Plugin development & hot reload: [`docs/en/guide/PLUGIN_DEVELOPMENT.md`](../docs/en/guide/PLUGIN_DEVELOPMENT.md) / [`docs/zh/guide/PLUGIN_DEVELOPMENT.md`](../docs/zh/guide/PLUGIN_DEVELOPMENT.md)
- Community Discussions: [GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)
- Code of Conduct: [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md)
- Security & plugin trust policy: [`SECURITY.md`](SECURITY.md)

---

## 1. Quick Start for Contributors & Coding Agents (1-Minute Repo Map)

### Build & Test Commands

Use `./gradlew` on Linux/macOS and `.\gradlew.bat` on Windows (JDK 25 required).

```bash
./gradlew run                                                     # Launch desktop GUI
./gradlew run --args="--help"                                     # CLI usage & subcommands
./gradlew unitTest                                                # Fast unit & contract tests
./gradlew integrationTest                                         # Scenario & external worker/plugin tests
./gradlew test                                                    # Full JVM regression suite
./gradlew test pluginBuildTest                                    # Full suite + managed plugin build tests
./gradlew :test --tests "io.github.psd2live.core.AnimationAuthoringTest"  # Targeted root-project test (leading :)
```

### Module & License Boundaries

`settings.gradle.kts` defines the root project plus **21 Gradle subprojects**:

| Layer | Modules | License | Dependency Rule |
| --- | --- | --- | --- |
| Neutral IR & Compile | `:format-model`, `:format-compile`, `:format-eval` | MIT | Never depend on GPL modules (`:targets:cubism`, `:targets:psd`, root app) |
| Open Export Targets | `:targets:runtime`, `:targets:web`, `:targets:raster`, `:targets:spine`, `:targets:dragonbones`, `:targets:gltf`, `:targets:unity` | MIT | Never depend on GPL modules |
| Algorithm Contract | `:algorithm-api` | MIT | Depends only on `:format-model` and `kotlinx-serialization-json`; never depend on app, Compose, project, or history |
| Algorithm Worker & Built-ins | `:algorithm-worker`, `:algorithms:{binding,geometry,motion,physics,shadow,simulation,swing}` | GPL-3.0 | Exchange IR via `:format-model`; never depend on `:targets:cubism` or third-party proprietary SDKs |
| Cubism & PSD Targets | `:targets:cubism`, `:targets:psd` | GPL-3.0 | Never commit or redistribute third-party proprietary binaries |
| Root App (`src/main/kotlin/io/github/psd2live/`) & Desktop Host (`native/desktop-host/`) | `document`, `rig`, `codec`, `core`, `project`, `migration`, `application`, `history`, `agent`, `help`, `render`, `ui`, `i18n`, `util` + standalone `psd2live_desktop_host` crate | GPL-3.0 | Enforced by `LayerDependencyTest`: `document` has no `core`/`project`/`render`/`rig`/`codec`/`application`/`agent`/`ui` deps; `core`/`project`/`migration`/`render` have no `application`/Compose/MCP deps; `application`/`agent`/`help` have no `ui`/Compose deps. `native/desktop-host` is desktop-GUI only and never bundled into headless packages or MIT `runtime/`. |

### Key Source Entry Points

| Task | Where to Look First |
| --- | --- |
| CLI arguments & subcommands | `src/main/kotlin/io/github/psd2live/Main.kt`, `ExportCli.kt`, `AnimationCli.kt`, `HeadlessMcp.kt` |
| Authoritative asset / scene / atlas state | `document/asset/AssetPool.kt`, `document/scene/SceneState.kt`, `document/atlas/AtlasSpec.kt`, `core/RigEditOverlay.kt`, `core/DocumentGenerators.kt` |
| Project persistence & legacy migration (`.psd2live` v3) | `project/WorkspaceDocument.kt`, `project/WorkspaceStore.kt`, `project/ProjectFormatV3.kt`, `migration/ProjectMigrationGateway.kt` |
| Public operations & schemas | `application/WorkspaceOperations.kt`, `WorkspaceAuthoringOperations.kt`, `WorkspaceModifierOperations.kt`, `WorkspacePluginOperations.kt`, `WorkspacePluginDevOperations.kt` |
| MCP server, families & help | `agent/AgentMcpService.kt`, `agent/AgentToolFamilies.kt`, `agent/AgentToolCatalog.kt`, `agent/AgentOperationDocs.kt` |
| Plugin runtime & hot reload | `core/modifier/ModifierPluginStore.kt`, `InProcessPluginRuntime.kt`, `WasmPluginRuntime.kt`, `ExternalServicePluginRuntime.kt`, `PluginDevBuilder.kt`, `WorkspaceModifierCodeSwap.kt` |
| UI, shortcuts, help & tutorials | `ui/state/PSD2LiveViewModel.kt`, `ui/state/ShortcutRegistry.kt`, `ui/components/HelpPanel.kt`, `ui/tutorial/InteractiveTutorial.kt` |
| 4-language UI strings & manual | `modules/app-core/src/main/resources/i18n/Messages{,_zh_CN,_ja,_ko}.properties`, `modules/app-core/src/main/resources/manual/{index.txt,mcp.txt,{zh,en,ja,ko}/manual.md}` |

---

## 2. Core Invariants (Must Hold on Every PR)

1. **Immediate-Mode Single Source of Truth**: Pixels live solely in `AssetPool`, scene/layers/meshes/deformers/bindings live solely in `SceneState`, and atlas layout lives solely in `AtlasSpec` — persisted through structural-sharing Merkle history in `WorkspaceDocument` (`ProjectFormatV3`). Legacy project conversion happens once at the `migration/` boundary; active code must never maintain duplicate synced copies or legacy replay branches (enforced by `SingleStateArchitectureContractTest` and `LayerDependencyTest`). Every new edit must work identically across GUI, MCP, undo/redo, and save/reopen.
2. **Deterministic IDs & Outputs**: Never generate random UUIDs for created objects, parameters, or exports (except Cubism `.cmo3` GUIDs where required).
3. **Single Command Channel & Concurrency**: GUI gestures and MCP operations share the same `WorkspaceHost` / `WorkspaceOperations` path. Expensive work runs off the UI thread (`runInterruptible(Dispatchers.Default)`), and commits update via CAS into a single history node.
4. **4-Language Parity**:
   - New UI strings must be added to all four `Messages{,_zh_CN,_ja,_ko}.properties` files (`CatalogContractsTest`).
   - New in-app manual pages must be added to `manual/index.txt` and all four `manual/{zh,en,ja,ko}/manual.md` files (`ManualTest`).
   - Formal docs under `docs/{zh,en,ja,ko}/` and `README{,.zh,.ja,.ko}.md` stay synchronized (Chinese `docs/zh/` is the primary draft; root `README.md` is English).
5. **No Proprietary Binaries**: Never commit third-party proprietary SDK binaries or redistribute them in PRs.
6. **Parallel-Safe Tests**: Tests run in parallel JVMs (`-Ppsd2live.testForks`). Never rely on fixed temp paths, fixed ports, or real user settings in `~/.psd2live/`.

---

## 3. Workflow: Issues, Branches, Commits & Pull Requests

### Filing Issues & Asking Questions
- For usage questions, rigging tips, showcases, or open-ended ideas, start a thread in [GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions).
- For bugs and concrete proposals, use the structured templates under `.github/ISSUE_TEMPLATE/`:
- **Bug Report** for crashes, UI glitches, or wrong behavior;
- **Export / Rig Issue** for `moc3`/`cmo3`/`p2lrt`/video or rigging quality problems;
- **Plugin / Hot-Reload Issue** for algorithm plugin packaging, runtime, or `plugin_dev_*` problems;
- **Feature Request** for new capabilities or workflow improvements.

### Branch & Commit Style
- Fork the repository and create a focused branch (e.g., `fix/cli-exit-code`, `feat/plugin-hot-reload-docs`).
- Follow `kotlin.code.style=official`, LF line endings (CRLF only for `.bat` files).
- Commit message format: `type(scope): concise English summary`
  - Examples: `fix(cli): return exit code 2 on invalid flags`, `docs(plugins): add hot-reload guide`
  - Common types: `feat`, `fix`, `docs`, `refactor`, `test`, `chore`, `perf`.

### Pull Request Checklist
Before opening a PR:
- [ ] Run relevant tests (`./gradlew unitTest` or targeted `./gradlew :test --tests "..."`).
- [ ] For editing features: verify undo/redo history replay, project save & reopen, and export readback.
- [ ] For UI/manual/docs changes: sync all 4 languages (`zh`, `en`, `ja`, `ko`) and verify `CatalogContractsTest` / `ManualTest`.
- [ ] Confirm MIT/GPL module boundaries (`LayerDependencyTest`) and no proprietary binaries or local artifacts are staged.
- [ ] Keep formal docs focused on current behavior and contracts (no benchmark dumps, local paths, or commit-by-commit changelogs).
