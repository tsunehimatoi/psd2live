<!-- lang: zh en ko ja -->
> [中文](../README.md) · **English** · [한국어](../ko/README.md) · [日本語](../ja/README.md)

# Documentation

[Project Home](../../README.md) · [Changelog](CHANGELOG.md) · [Roadmap](ROADMAP.md)

To learn the UI hands-on, start with the in-app **Tutorial** under Help (`F1`): 18 lessons on the beginner track and 13 lessons on the Cubism-experienced track. Use the documents below as a reference for workflows, formats, and interfaces.

## Start Here by Role

| Role | Recommended Reading Path |
| --- | --- |
| **New Artist / First PSD** | In-app `F1` tutorials → [Workflow Guides](./guide/WORKFLOWS.md) → [User Guide](./guide/USER_GUIDE.md) → [Glossary](./guide/GLOSSARY.md) |
| **Cubism Editor User** | [Glossary](./guide/GLOSSARY.md) → [User Guide](./guide/USER_GUIDE.md) → [Presets & Modifiers](./guide/MODIFIERS.md) |
| **AI / MCP User & Agent** | [MCP Authoring](./agent/MCP_AUTHORING.md) → [Workflow Guides](./guide/WORKFLOWS.md) → [Agent Design](./agent/AGENT_DESIGN.md) |
| **Plugin Author** | [Plugin Development & Hot Reload](./guide/PLUGIN_DEVELOPMENT.md) → [Algorithm Plugin Protocol](./spec/ALGORITHM_PLUGIN_PROTOCOL.md) → [Algorithm Plugins](./guide/ALGORITHM_PLUGINS.md) |
| **Core Contributor / Coding Agent** | [Contributing (with 1-Min Repo Map)](../../.github/CONTRIBUTING.md) → [Development & CLI](./guide/DEVELOPMENT.md) → [Security Policy](../../.github/SECURITY.md) |

## Directory Layout

`en/`, `ja/`, and `ko/` mirror `zh/` one-to-one. The tree below expands `en/`; the other languages follow the same structure.

```text
docs/
├─ README.md            # Chinese documentation index
├─ branding/            # Application icon assets
├─ imgs/                # Screenshots for README and visual tutorials (WebP)
├─ zh/                  # Chinese (master)
├─ en/                  # English
│  ├─ README.md         # English documentation index (this file)
│  ├─ CHANGELOG.md      # Release changelog
│  ├─ ROADMAP.md        # Future roadmap
│  ├─ guide/            # User guides, development, and build docs
│  ├─ spec/             # Format specifications and core architecture contracts
│  └─ agent/            # MCP interface and agent collaboration boundaries
├─ ja/                  # 日本語
└─ ko/                  # 한국어
```

## User Guides

| Document | Topics |
| --- | --- |
| [Changelog](CHANGELOG.md) | User-visible changes across releases |
| [Workflow Guides](./guide/WORKFLOWS.md) | 6 end-to-end workflows mapped across GUI, CLI, and MCP |
| [Glossary](./guide/GLOSSARY.md) | Unified definitions for 2D rigging, Modifier Stack, MCP, and plugins |
| [User Guide](./guide/USER_GUIDE.md) | Written companion to the in-app tutorial, common shortcuts, workspaces, and texture workspace |
| [Beginner Guide](./guide/BEGINNER_GUIDE.md) | Step-by-step first run from PSD to VTube Studio / web player, plus a troubleshooting checklist |
| [Canvas Editor](./guide/CANVAS_EDITOR.md) | Mode menu, deformation, mesh topology, Glue, weights, and painting sessions |
| [Assets & Layout](./guide/LAYOUT.md) | Asset library, place-before-generate workflow, regeneration, and semantic tags |
| [Depth Split Tutorial](./guide/DEPTH_SPLIT.md) | Front/back occlusion for collars, necks, hair, and shoulder accessories using duplicate, Glue, and eraser cleanup |
| [Skeleton & Posing](./guide/SKELETON.md) | Skeleton inference, binding, IK, preset motions, and baked structure |
| [Swing Generation](./guide/SWING.md) | Horizontal/vertical swing, canvas handles, pendulums, and baking |
| [Physics](./guide/PHYSICS.md) | Physics group sources, pendulum canvas, inputs/outputs, presets, and export |
| [Simulation & Baking](./guide/SIMULATION.md) | 2D cloth/hair simulation, vertex weight groups, glue roles, capsule obstacles, and baking |
| [Simulation Tutorial](./guide/SIMULATION_TUTORIAL.md) | Starting from hair and clothing presets, tuning pin weights, rebaking, and checking exports |
| [Animation Recording, Templates & Baking](./guide/ANIMATION.md) | Parameter controller recording, motion template remapping, physics baking, and WAV audio lip-sync baking |
| [Presets & Modifiers](./guide/MODIFIERS.md) | Using presets and the modifier stack |
| [Deform Paths (Experimental)](./guide/DEFORM_PATHS.md) | Creating, binding, and exporting deform paths |
| [Algorithm Plugins](./guide/ALGORITHM_PLUGINS.md) | Installing, managing, and developing algorithm plugins |

## Build & Release

| Document | Topics |
| --- | --- |
| [Development & CLI](./guide/DEVELOPMENT.md) | Running from source, CLI flags, module layout, feature recipes, testing, and packaging |
| [Plugin Development & Hot Reload](./guide/PLUGIN_DEVELOPMENT.md) | Runtime modes, multi-language authoring, MCP/GUI hot-reload loop, and packaging |
| [Contributing Guide](../../.github/CONTRIBUTING.md) | Branch/commit conventions, MIT/GPL boundaries, PR checklist, and Coding Agent repo map |
| [Security Policy](../../.github/SECURITY.md) | Vulnerability reporting, local MCP auth, and plugin trust boundaries |
| [External Runtime & Host Setup](./guide/EXTERNAL_SDK_SETUP.md) | Local `.moc3` runtime setup and `p2lrt` Host build options |
| [CI & Release](./guide/CI_RELEASE.md) | GitHub Actions continuous integration and multi-platform release pipeline |

## Formats & Core Contracts

| Document | Topics |
| --- | --- |
| [PSD Layer Spec](./spec/PSD_LAYER_SPEC.md) | Layering requirements, layer naming tables, left/right conventions, and variants |
| [Deformers & Parameters](./spec/DEFORMER_AND_PARAMETER_SPEC.md) | Auto-generated hierarchy, coordinate conventions, and default parameters |
| [Project Format v3](./spec/PROJECT_FORMAT.md) | `.psd2live` archive layout, v1/v2 migration, embedded plugins, saving, and validation |
| [Layout Manifest](./spec/LAYOUT_MANIFEST.md) | JSON / zip interchange format for layered assets |
| [Export Targets](./spec/EXPORT_TARGETS.md) | Neutral rig IR, export formats and loss reports, and module licenses |
| [Runtime](./spec/RUNTIME.md) | Rust runtime, `.p2lrt` format, web player, and Godot node |
| [`.p2lrt` 2.0 Format](./spec/P2LRT_V2.md) | Chunked container, core and extension layers, and evolution rules |
| [Document Layer](./spec/DOCUMENT_LAYER.md) | Generator dependency graph, generated overrides, and caching |
| [Rig Presets Architecture](./spec/RIG_PRESETS.md) | Parts, base algorithms, modules, and recipes |
| [Modifier Authoring & Apply](./spec/MODIFIER_AUTHORING_AND_APPLY.md) | Coexistence of modifiers and manual edits, delta overrides, apply, and geometry evaluation contracts |
| [Algorithm Plugin Protocol](./spec/ALGORITHM_PLUGIN_PROTOCOL.md) | External algorithm plugin package layout, protocol, and security constraints |
| [Cloth Simulation Texture Directions](./spec/SIM_TEXTURE_DIRECTIONS.md) | Painted texture-direction data and baking contract for cloth simulation |

## Agent (MCP)

| Document | Topics |
| --- | --- |
| [MCP Authoring](./agent/MCP_AUTHORING.md) | Connection setup, public operations, atomic batches and dry runs, and usage examples |
| [Agent Design & Verification](./agent/AGENT_DESIGN.md) | Responsibility boundaries, tool design principles, and task verification steps |

## Submodules & Supporting Docs

- [Example Artwork & Outputs](../../examples/readme.md)
- [Algorithm Plugin Examples](../../extensions/examples/README.md)
- [Standalone Plugin SDK](../../extensions/plugin-sdk/README.md)
- [Native Bridge Build Scripts](../../native/README.md)
- [Runtime Language & Platform Bindings](../../runtime/bindings/README.md)
- [Godot 4 Runtime Node](../../runtime/godot/README.md)
- [Third-Party Notices](../../THIRD_PARTY_NOTICES.md)

## Maintenance Conventions

1. **Four-language sync**: `docs/zh/` is the master copy. Once Chinese edits are finalized, sync `docs/en/`, `docs/ja/`, `docs/ko/`, and root `README.{en,ja,ko}.md`, keeping the unified four-language switcher at the top of every page.
2. **Write for humans**: use short sentences and clear sections. User guides cover purpose, UI entry points, steps, and limits; technical specs cover current architecture boundaries, format contracts, and core invariants.
3. **No development logs**: never put test pass counts, PR verification reports, local benchmarks, hardware/model names, commit SHAs, or local temporary paths into official docs.
4. **Stay aligned with source**: verify tutorials against `InteractiveTutorial.kt`, shortcuts against `ShortcutRegistry.kt`, CLI against `Main.kt`, and MCP operations against application-layer operation definitions.
