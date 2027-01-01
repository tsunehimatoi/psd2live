<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/WORKFLOWS.md) · **English** · [한국어](../../ko/guide/WORKFLOWS.md) · [日本語](../../ja/guide/WORKFLOWS.md)

# End-to-End Workflow Guides

[Documentation](../README.md) · [Quick Reference](USER_GUIDE.md) · [MCP Authoring](../agent/MCP_AUTHORING.md) · [Development & CLI](DEVELOPMENT.md)

This guide maps PSD2Live's 6 primary workflows across **GUI**, **CLI**, and **MCP** so both human users and AI agents can execute each path reliably.

---

## 1. PSD Auto-Rig to Export (Most Common)

```mermaid
flowchart LR
    A["Import PSD"] --> B["Auto-Rig & Preview"]
    B --> C["Canvas & Parameter Refinement"]
    C --> D["Physics / Cloth Simulation Bake"]
    D --> E["Export & Report Check"]
```

1. **Import & generate base model**
   - **GUI**: Choose **Open** on the Start page (or press `Ctrl+Shift+O`) to import a PSD, then step through splitting, streamline mesh preview, bindings, and preset selection.
   - **CLI**: `p2l --input character.psd --output out/` (direct Cubism output), or save `.psd2live` and export multiple targets via `p2l export`.
   - **MCP**: `asset_import_psd` → wait for the background job to finish → `workspace_overview` for the latest `state`.
2. **Inspect hierarchy, meshes & standard parameters**
   - **GUI**: Switch between **Preview / Edit / Texture** workspaces, test head-angle and facial sliders for clipping, and use Depth Split for collar/shoulder overlaps.
   - **MCP**: `workspace_inspect` / `view_render_model` for visual checks → refine with `author_axis`, `rig_deform`, or `keyform_apply`.
3. **Add physics, swing, or 2D cloth simulation**
   - **GUI**: Add physics/swing/simulation nodes in the **Presets** (modifier stack) panel, paint Pin Weights with the weight brush, and click **Bake**.
   - **MCP**: Configure via `modifier` / `simulation` family tools → `simulation(op=bake)`.
4. **Export & verify**
   - **GUI**: **File → Export**, select a target (`p2lrt`, `moc3`, `cmo3`, `vtube-studio`, `web`, `unity`, image/video, PSD, etc.), and review degradation warnings.
   - **CLI**: `p2l targets` to list all targets → `p2l export model.psd2live --target p2lrt --output dist/`.
   - **MCP**: `project_export_target` → inspect `<name>.<target>.report.json`.

---

## 2. Start from Scratch / Layout Project to Rig

Ideal for painting and splitting layers incrementally, or assembling a character layer by layer with AI assets.

1. **Create a blank Layout project**: GUI **Start from Blank Canvas**, or MCP `project_create`.
2. **Import or paint layers**: Use Paint mode, Texture Enhance, and Asset Bridge, or call MCP `asset_import_png` + `layer_place` to position layers and adjust draw order and opacity.
3. **Convert to a full rig**: Click **Generate Rig** in the GUI or call MCP `rig_generate`. Existing base meshes are preserved and three-way merged with the newly generated rig parameters.
4. **Continue refining & exporting** following Workflow 1.

---

## 3. Import Existing `.cmo3` for Refinement

Ideal for bringing a Cubism Editor project into PSD2Live for cloth simulation, animation authoring, texture enhancement, AI refinement, or multi-platform export.

1. **Import `.cmo3`**: GUI **File → New → New Project from CMO3…** (or unified Open on the Start page), or MCP `asset_import_cmo3`.
2. **Save as `.psd2live`**: Enables branching history and the modifier stack.
3. **Add simulation / animation / texture enhancement**: Use 2D cloth simulation, timeline animations, or Texture Enhance comparison (`Ctrl+U`) as needed.
4. **Export back to `.cmo3` or other targets**: Output a new `.cmo3`, `moc3`, `p2lrt`, Web, Unity, and more.

---

## 4. AI / MCP Co-Authoring Loop

```mermaid
flowchart LR
    A["Connect Local MCP / CLI"] --> B["Read state & Overview"]
    B --> C["view_render_model Visual Check"]
    C --> D["Preview / workspace_apply_edits Atomic Commit"]
    D --> E["Re-render & Verify"]
    E -->|Needs retry| F["history_checkout Branch Rollback"]
    E -->|Approved| G["Save or Export"]
```

1. **Start & connect**
   - Desktop co-authoring: Enable MCP in **Settings → MCP** and copy the client config; use `p2l companion` when you only want on-demand preview or single-panel popouts.
   - Headless automation: `p2l server start --daemon` + `p2l call ...`, or run `p2l-mcp stdio` / `p2l mcp --shape grouped --scope all`.
2. **Read before write**
   - Use `p2l help search <keyword>` or `workspace_list_operations` / `workspace_get_operation` to check exact contracts;
   - Call `workspace_overview` and `workspace_inspect` to read actual object IDs and the latest `state`.
3. **Visual loop & atomic commits**
   - Group multi-step changes in `workspace_apply_edits` (1–128 steps with batch variable references) to commit a single history node; dry-run major edits with `workspace_preview_edits` or `workspace_preview_regeneration`;
   - On `state_conflict`, refresh `workspace_overview` / `workspace_inspect` to read `actual_state` and retry;
   - After every visual edit, call `view_render_model` or `view_render_motion` to inspect rendered frames, rolling back to a checkpoint via `history_checkout` if needed.

---

## 5. Algorithm Plugin Development & Hot-Reload Loop

1. **Check host contract**: MCP `plugin_dev(op=contract)` for `host_api_version`, supported runtimes, and JDK/Gradle diagnostics.
2. **Scaffold or register source**:
   - Kotlin managed build: `plugin_dev(op=scaffold)` → `plugin_dev(op=register, mode=managed_build)`;
   - Rust / Python / WASM / custom build: `plugin_dev(op=register, mode=built_package)`.
3. **Build & hot-reload cycle**: Edit code → `plugin_dev(op=build)` (`CANDIDATE` artifact) → `modifier(op=code_plan)` (`plan_token`) → `modifier(op=code_apply)` (atomic single-node swap; or click **Update Code…** in the GUI Modifier Stack).
4. **Package & share**: `plugin_dev(op=export)` or `python extensions/plugin-sdk/pack.py` to produce a SHA-256 verified `.zip`.

See [Plugin Development & Hot Reload](PLUGIN_DEVELOPMENT.md) for full details.

---

## 6. Main-App Contributor Loop

1. **Check modules & boundaries**: Read [`CONTRIBUTING.md`](../../../.github/CONTRIBUTING.md) and [Development & CLI](DEVELOPMENT.md) to confirm MIT / GPL and `application` / `ui` dependency boundaries.
2. **Implement & test**: Run targeted `./gradlew :test --tests "..."` and fast regression `./gradlew unitTest`; for editing features, verify undo/redo replay, save/reopen, and export readback.
3. **Sync 4 languages**: Keep `Messages{,_zh_CN,_ja,_ko}.properties`, in-app `manual/`, and formal docs `docs/{zh,en,ja,ko}/` in parity.
4. **Open PR**: Write commits as `type(scope): summary` and complete the checklist in `.github/PULL_REQUEST_TEMPLATE.md`.

---

Related: [Glossary](GLOSSARY.md) · [Quick Reference](USER_GUIDE.md) · [MCP Authoring](../agent/MCP_AUTHORING.md) · [Plugin Development & Hot Reload](PLUGIN_DEVELOPMENT.md) · [Development & CLI](DEVELOPMENT.md)
