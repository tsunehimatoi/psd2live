<!-- lang: zh en ko ja -->
> [中文](../../zh/agent/AGENT_DESIGN.md) · **English** · [한국어](../../ko/agent/AGENT_DESIGN.md) · [日本語](../../ja/agent/AGENT_DESIGN.md)

# Agent Design & Verification

[Documentation](../README.md) · [MCP Authoring](MCP_AUTHORING.md) · [Roadmap](../ROADMAP.md)

This page describes the design boundaries and verification checklist for Agent / MCP integration. For exact schemas and contracts, see [MCP Authoring](MCP_AUTHORING.md) and the live server schemas.

---

## 1. Division of Responsibilities

| Role | Responsibilities |
| --- | --- |
| **External Agent** | Interpret user intent, choose target objects, plan tool calls, and inspect results (image generation is provided by the host) |
| **PSD2Live** | Execute deterministic operations on assets, meshes, parameters, modifiers, physics, simulation, and branching history |
| **Rigger** | Decide art style, visual trade-offs, and final sign-off |

---

## 2. Core Design Boundaries

- **Unified command channel**: GUI and MCP share the same application-layer commands (`WorkspaceHost`). Every write prepares a pure candidate from a captured starting `state` and commits a single history node via CAS. Mutating a rendered snapshot directly is lost on rebuild or reopen.
- **Stable identity references**: All objects are addressed by deterministic IDs, never by display names.
- **Concurrency & history**: `state` provides optimistic concurrency control. History is append-only and never rewritten; checking out an older node and editing creates a branch.
- **Author pose separation**: Preview poses (`preview_set` / `preview_reset`, slider drags, and auto-keying) go through auxiliary CAS (`WorkspacePoseCommands`) and do not pollute rig edit history.
- **Shared source of truth for assets, splits, and modifiers**:
  - Asset library & layered import (`material_*`, `layer_place`, `rig_generate`) and legacy asset-registration sessions (`asset_*`) all commit through pure application-layer candidates sharing state with the GUI.
  - Component/polygon splitting (`source_split_components` / `source_split_polygon`) and depth splitting (`source_split_depth`) accept preset IDs so new layers can be edited immediately in the same atomic batch.
  - Explicit modifier stacks (`modifier_*`) and algorithm plugins (`plugin_*` / `plugin_dev_*`) likewise commit through isolated candidates and CAS.
- **Strict contracts & errors**: Every public operation declares `request` and `outputSchema` in the registry (background jobs also declare terminal `jobResultSchema`). The `full` toolset publishes `outputSchema` in `tools/list`; the default slim toolset (`core`) omits it to save context while still validating responses and exposing it via `workspace_get_operation`. Failures return structured error codes and conflict context. A successful job poll does not mean business success—always check terminal `status`.
- **Summary-first observation**: Start with `workspace_overview` / `workspace_inspect` for summaries, then expand by target and pagination. Preview renders use fixed canvas cameras and clearly separate source artwork, reference images, and runtime models.
- **Desktop companion window boundary**: `stage_*` delegates through the neutral `WorkspaceStageController` contract in `application` with zero UI/Compose coupling. Companion mode shares the live `WorkspaceHost` and `PSD2LiveViewModel`, starts without the main editor window, pops out single-module windows by Dock ID, and expands to the full editor on demand; pure headless servers return `stage_unavailable`.

---

## 3. Task Verification Checklist

1. **Pre-checks**: Confirm project `state`, target object IDs, modifier ownership, and dependent layers.
2. **Dry run & atomic batch**: Dry-run geometric edits with `workspace_preview_edits` first; for regeneration or modifier changes, run `workspace_preview_regeneration`, then commit atomically with `workspace_apply_edits`.
3. **Replay & persistence**: Verify undo/redo works and that saving and reopening the `.psd2live` project produces identical results.
4. **Visual & export review**: Check deformation and occlusion across multi-pose renders; export with `project_export_target` and inspect `<name>.<target>.report.json` (or `<name>.psd2live.json` when using `project_export_model`).
