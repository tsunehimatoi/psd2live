# End-to-End Workflow Guides

This guide maps PSD2Live's 6 primary workflows across **GUI**, **CLI**, and **MCP** so both human users and AI agents can execute each path reliably.

---

## 1. PSD Auto-Rig to Export (Most Common)

```mermaid
flowchart LR
    A["Import PSD"] --> B["Auto-Rig & Preview"]
    B --> C["Canvas & Keyform Refinement"]
    C --> D["Physics / Simulation Bake"]
    D --> E["Export & Report Check"]
```

1. **Import & generate base rig**
   - **GUI**: Choose **Open PSD** on the Start screen and pick a rig preset (Standard / Full).
   - **CLI**: `psd2live --input character.psd --output out/` (direct Cubism pipeline), or save `.psd2live` and export multiple targets via `psd2live export`.
   - **MCP**: `project_import_psd` → poll `job_get` → `project_status` for the latest `state`.
2. **Inspect hierarchy, meshes & standard parameters**
   - **GUI**: Switch between **Preview / Edit / Texture** workspaces, test face/body sliders, and use Depth Split for collar/shoulder overlaps.
   - **MCP**: `view_inspect` / `view_render` → refine with `author_axis` or `keyform_apply`.
3. **Add physics, swing, or 2D cloth simulation**
   - **GUI**: Add modifiers in the Modifier Stack, paint Pin Weights, and click **Bake**.
   - **MCP**: Configure via `modifier` / `simulation` family tools → `simulation(op=bake)`.
4. **Export & verify**
   - **GUI**: **File → Export**, select target (`moc3`, `cmo3`, `vtube-studio`, `p2lrt`, `web`, `unity`, `spine`, video, etc.), and review degradation warnings.
   - **CLI**: `psd2live targets` → `psd2live export model.psd2live --target p2lrt --output dist/`.
   - **MCP**: `project_export_target` → inspect `<name>.<target>.report.json`.

---

## 2. Start from Scratch / Layout Project to Rig

Ideal for painting layers incrementally or assembling layers via AI/Asset Bridge.

1. **Create a blank Layout project**: GUI **New Blank Project**, or MCP `project_create`.
2. **Import or paint layers**: Use Paint mode, Asset Bridge, or MCP `asset_import_png` + `layer_place` to position layers and adjust draw order/opacity.
3. **Convert to a full rig**: Click **Generate Rig** in GUI or call MCP `rig_generate`. Existing base meshes are preserved and three-way merged with generated bindings.
4. **Refine & export** following Workflow 1.

---

## 3. Import Existing `.cmo3` for Refinement & Multi-Target Export

1. **Import `.cmo3`**: GUI **File → Import .cmo3**, or MCP `project_import_cmo3`.
2. **Save as `.psd2live`**: Enables branching history and the Modifier Stack.
3. **Enhance**: Add 2D cloth simulation, timeline animations, or Texture Enhance candidates.
4. **Export**: Output back to `.cmo3` or export to `moc3`, `p2lrt`, Web, Unity, Spine, or video.

---

## 4. AI / MCP Co-Authoring Loop

```mermaid
flowchart LR
    A["Connect Local MCP"] --> B["Read state & Manifest"]
    B --> C["view_render Visual Check"]
    C --> D["dry_run / Atomic Edit or Batch"]
    D --> E["Re-render & Verify"]
    E -->|Needs retry| F["history_checkout Rollback"]
    E -->|Approved| G["Save or Export"]
```

1. **Start & connect**
   - Desktop: Enable MCP in **Settings → AI / MCP** and copy the client config (Claude Code / Codex / JSON / Stdio proxy).
   - Headless: `psd2live mcp --port 0 --profile core` and read `endpoint` and `token` from stdout.
2. **Read before write**
   - Read `psd2live://project/current/manifest` plus help resources (`psd2live://docs/workflows`, `psd2live://docs/errors`);
   - Call `project_status` for the current `state`, and use `workspace_list_operations` / `workspace_get_operation` for exact schemas.
3. **Visual loop & atomic commits**
   - Group related edits in `workspace_batch` (one history node) and test risky changes with `dry_run: true`;
   - On `state_conflict`, refresh `state` via `project_status` and retry;
   - Verify every visual edit with `view_render`, rolling back via `history_checkout` when needed.

---

## 5. Algorithm Plugin Development & Hot-Reload Loop

1. **Check host contract**: MCP `plugin_dev(op=contract)` for `host_api_version`, runtime support, and JDK/Gradle diagnostics.
2. **Scaffold or register source**:
   - Kotlin managed build: `plugin_dev(op=scaffold)` → `plugin_dev(op=register, mode=managed_build)`;
   - Rust / Python / WASM / custom build: `plugin_dev(op=register, mode=built_package)`.
3. **Build & hot-reload cycle**: Edit code → `plugin_dev(op=build)` (`CANDIDATE` artifact) → `modifier(op=code_plan)` (`plan_token`) → `modifier(op=code_apply)` (atomic single-node swap; or click **Update Code…** in the GUI Modifier Stack).
4. **Package & share**: `plugin_dev(op=export)` or `python plugin-sdk/pack.py` to produce a SHA-256 verified `.zip`.

See [Plugin Development & Hot Reload](PLUGIN_DEVELOPMENT.md) for full details.

---

## 6. Main-App Contributor Loop

1. **Check architecture & boundaries**: Read [`CONTRIBUTING.md`](../../../CONTRIBUTING.md) and [Development Guide](DEVELOPMENT.md) (MIT vs GPL, `application` vs `ui`).
2. **Implement & test**: Run targeted `./gradlew :test --tests "..."` and `./gradlew unitTest`; verify undo/redo replay, save/reopen, and export readback for editing changes.
3. **Sync 4 languages**: Keep `Messages{,_zh_CN,_ja,_ko}.properties`, `manual/`, and `docs/{zh,en,ja,ko}/` in parity.
4. **Open PR**: Follow `type(scope): summary` commits and complete `.github/PULL_REQUEST_TEMPLATE.md`.

---

Related: [Glossary](GLOSSARY.md) · [User Guide](USER_GUIDE.md) · [MCP Authoring](../agent/MCP_AUTHORING.md) · [Plugin Development & Hot Reload](PLUGIN_DEVELOPMENT.md) · [Development Guide](DEVELOPMENT.md)
