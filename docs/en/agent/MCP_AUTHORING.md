<!-- lang: zh en ko ja -->
> [中文](../../zh/agent/MCP_AUTHORING.md) · **English** · [한국어](../../ko/agent/MCP_AUTHORING.md) · [日本語](../../ja/agent/MCP_AUTHORING.md)

# MCP Authoring & Reference

[Documentation](../README.md) · [Design & Verification](AGENT_DESIGN.md) · [Roadmap](../ROADMAP.md)

This page covers connecting to PSD2Live's local MCP server, toolset modes, shared contracts, and a domain-grouped index of all public operations. Every operation uses `domain_operation` naming; the single source of truth for exact field definitions, enums, and output contracts is the live JSON Schema returned by **`workspace_list_operations`** and **`workspace_get_operation`**.

---

## 1. Connection & Configuration

1. Launch the desktop app and open or create a workspace.
2. Open **Settings → MCP** (gear icon on the right of the title bar) and copy the config for your host: Claude Code command, Codex TOML, generic `mcpServers` JSON, or native Stdio command. **Copy Install Prompt** generates a short prompt for an agent to configure itself.
3. Prefer **Streamable HTTP** (`/mcp`) with a Bearer token; the deprecated `/sse` endpoint is no longer used.
4. **Stdio-only hosts & CLI invocations**:
   - **Native Stdio bridge (zero Python dependencies, recommended)**: `p2l-mcp stdio` or `p2l mcp stdio [--instance ID | --project PATH] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]`, automatically discovering running desktop, companion, or headless instances.
   - **Shell-first CLI suite**: `p2l server start --daemon` starts a background daemon instance, `p2l call <operation> [--body-json @file | --stdin] [--out-dir dir]` auto-fills `state`/`project_id`/`request_id` and saves returned PNGs to disk, and `p2l help <operation-or-keyword>` searches contracts and built-in manuals offline (legacy `psd2live` remains supported).
   - **Python proxy script**: `tools/mcp_proxy.py` remains available as a Python SDK (`from mcp_proxy import Client`) or CLI helper, reading `P2L_MCP_ENDPOINT` / `P2L_MCP_TOKEN` (as well as legacy `PSD2LIVE_MCP_*`, defaulting to `~/.psd2live/preferences.json`).
5. After connecting, call `workspace_overview` or `workspace_inspect` first to read actual object IDs, parameters, the current `project_id`, and the opaque `state` token.
6. **Desktop Companion Mode (windowless start with on-demand module popouts)**: When an agent drives the project and the user only wants live interactive previews or specific panels without opening the full editor, start the desktop binary in companion mode:
   - Foreground: `p2l companion` or `p2l server start --companion [--open <file>]`
   - Background daemon: `p2l server start --companion --daemon [--open <file>]`
   - Companion mode starts without the main editor window, bypasses human onboarding/Start screens, and stays resident in the system tray. The agent can pop out any Dock module as an independent window via `stage_*` (`preview`, `parameters`, `physics`, `history`, `atlas`, etc.), and the user can click **Open Editor** at any time to expand the full workspace. Pure headless `p2l mcp` does not provide desktop windows (`workspace_capabilities` reports `stage_windows: false`).

The same settings panel controls the enable toggle, port (`1024–65535`, default `23871`), access token (`32–256` ASCII letters/digits/`-`/`_`), tool shape (`minimal` / `grouped` / `flat`), capability scope (`cubism` / `p2lrt` / `all`), and strict scope enforcement (`strict_scope`). Applying changes restarts the endpoint while keeping in-process jobs and request deduplication records; connected hosts must reconnect, and port/token changes must be mirrored in host config.

> [!NOTE]
> The access token grants write access to the active workspace and is stored only in local host configuration. PSD2Live does not bundle an image generation model; new artwork comes from local files, built-in painting, or your host's image generator.

---

## 2. Tool Shape & Capability Scope (Orthogonal Configuration)

The MCP endpoint separates **tool exposure shape (`shape`)** and **capability scope (`scope`)** into two independent dimensions. Configure them in **Settings → MCP**, via CLI flags (`--shape` / `--scope` / `--strict-scope`), environment variables (`P2L_MCP_*` / `PSD2LIVE_MCP_*`), or per-session HTTP headers (`X-P2L-Shape`, `X-P2L-Scope`, `X-P2L-Strict-Scope`; legacy `X-PSD2Live-*` headers remain supported):

### Tool Shape (`shape`)

Shape controls how `tools/list` organizes tools; argument validation and execution semantics are identical across all three shapes:

- **Minimal (`minimal`)**: Publishes only ~10 core/meta tools (`workspace_overview`, `workspace_inspect`, `workspace_apply_edits`, `workspace_preview_edits`, `view`, `history`, plus the on-demand discovery trio `workspace_list_operations` / `workspace_get_operation` / `workspace_call`). Minimizes initial context usage for tight context budgets or multi-MCP setups.
- **Grouped (`grouped`, legacy alias `core`, default)**: Core individual tools + scope-filtered family tools + `workspace_call`, balancing low cold-start overhead with compact context:
  - **Individual tools**: `workspace_overview`, `workspace_inspect`, `workspace_list_operations`, `workspace_get_operation`, `workspace_apply_edits`, `workspace_preview_edits`, `rig_deform`, `keyform_apply`, plus intent tools `author_axis`, `author_physics`, and `author_compile`.
  - **Family tools**: `view`, `parameter`, `motion`, `expression`, `hit_area`, `pose`, `skeleton`, `path`, `physics`, `simulation`, `swing`, `modifier`, `plugin_dev`, `source_paint`, `snapshot`, `history`, `project`, `job`, `stage`, and more. Called as `{"op": "<sub_op>", "request": {...}, "wait_ms": 20000}`, mapping to `<family>_<sub_op>`; execution still validates strictly against the target operation's exact schema.
  - **Generic dispatcher**: Remaining operations are called through `workspace_call`: `{"operation": "<op_id>", "request": {...}, "wait_ms": 20000}`.
  - **Auto-context & waiting**: In `minimal` and `grouped` shapes, `request_id` and `project_id` may be omitted (`project_id` defaults to the currently loaded project and `request_id` is derived from the operation ID and canonicalized parameters; if the previous identical call failed, repeating it executes as a fresh attempt; `state` is still required). Background operations accept a top-level `wait_ms` (`0–30000`, default `20000`), returning the terminal result directly if finished in time or a job handle on timeout.
- **Flat (`flat`, legacy alias `full`)**: Publishes every public operation in the allowed scope as its own named tool with full exact input schemas and `outputSchema`. Does not auto-derive `request_id`/`project_id`, and background operations return job handles immediately. Best for strongly typed scripts or clients requiring per-tool static contracts.

### Capability Scope (`scope`) & Strict Guardrail (`strict_scope`)

- **`cubism`**: Includes core project operations and Cubism-compatible capabilities (mappable to `.cmo3` / `.moc3` / `model3`, etc.), hiding `p2lrt`-only extensions and plugin dev tools.
- **`p2lrt`**: Extends `cubism` with native `p2lrt` capabilities (dynamic surfaces `surface_*`, depth touch policies `touch_policy_*`, logic graphs `logic_graph_*`, colliders `collider_*`, live simulation, shadows, etc.).
- **`all` (default)**: Exposes all capabilities, including algorithm plugin hot-reload development tools (`plugin_*` / `plugin_dev_*`).
- **Strict scope (`strict_scope`)**: When enabled, out-of-scope tools are not only hidden from `tools/list`, but `workspace_call` and `workspace_apply_edits` also reject out-of-scope calls with `capability_disabled`, preventing Cubism-only deliverables from accidentally writing runtime-only features.

---

## 3. Shared Contracts

### 3.1 Request Envelope, Context & Deduplication

- All tool arguments are wrapped in `{"request": {...}}` (family tools and `workspace_call` use `{"op"/"operation": "...", "request": {...}}`). Unknown fields are rejected at both outer and payload levels.
- Success returns `{"ok": true, "operation": "...", "data": {...}}`; failure returns `{"ok": false, "operation": "...", "error": {"code": "...", "message": "...", ...}}`. Rendered and preview images are returned alongside as MCP `ImageContent` (PNG).
- All write operations and read-only background sampling (`physics_simulate`, `simulation_simulate`, `simulation_compare`, `view_sample_motion`, `atlas_render_page`) require `request_id`; workspace-bound writes also require `project_id` and `state` (the first two may be omitted in `core` mode).
- `state` is an opaque token encoding load generation and persistent revision—do not substitute `history_node_id`. A successful document write returns the new `state` and `history_node_id`; if nothing logically changed, `applied: false` and no history node is appended.
- **Request deduplication**: Within the same project, retrying the same `request_id`, operation, parameters, and author returns the original result (or original job handle for background jobs). The last 512 records are kept in memory; always use a new `request_id` when changing parameters or intent.
- **Output contract**: The registry validates business outputs at execution and deduplication boundaries, and the MCP layer validates the full envelope. If server output violates its declared schema, `output_contract` is returned—do not assume the edit was rolled back; inspect actual project or job state first.

### 3.2 Background Jobs (`job_*`)

Long-running operations (import/open/save/export, regeneration, modifiers, physics/simulation/baking, painting, splitting, plugin builds, etc.—marked `job_backed: true` in discovery metadata) run asynchronously in the app process. Disconnecting and reconnecting does not interrupt running jobs (jobs do not survive app exit).

- Starting a job returns `{"id": "job-...", "status": "...", "terminal": false, ...}`; read terminal status and `data.result` via `job_wait` (`timeout_ms` `0–30000`) or `job_get`.
- Lifecycle states:
  - Non-terminal (`terminal: false`): `queued`, `running`, `cancelling` (no `result` / `error`).
  - Terminal (`terminal: true`): `completed` (with `result` matching `job_result_schema`), `failed` (with structured `error`, no `result`), `cancelled` (no `result` / `error`).
- **Poll success ≠ business success**: When a job fails, `job_get` / `job_wait` itself returns `ok: true`. Always inspect `data.status` and `data.error`.
- **Commit boundary**: Cancellation or conflict before CAS leaves the workspace untouched. Late cancellation or UI refresh errors after CAS still report `completed` with the committed result.

### 3.3 Atomic Batches & Dry Runs

- **`workspace_apply_edits`**: Runs `1–128` document operations marked `batchable: true` sequentially against a single `state`. Member `request` objects contain only business fields (do not repeat `state`/`project_id`/`request_id`). Each step evaluates against the previous candidate model; only if all succeed does CAS commit **one** history node. Any failure or cancellation leaves the workspace unchanged. Returns `changed` (`kind:id` handles of created/modified objects).
- **`workspace_preview_edits`**: Read-only background dry run for `1–128` geometric authoring operations. Runs the same candidate rebuild and geometry safety checks as a real commit and returns `dry_run: true`, `revision`, `candidate_revision`, `would_change`, `would_commit`, `changed`, and `diagnostics` without publishing state or history. Provide explicit `id` when creating Warp / Rotation / Glue so candidate revisions are deterministic.
- **`workspace_preview_regeneration`**: Read-only background dry run for document operations that trigger regeneration (`settings_update`, `layer_classify`, `source_split_*`, `rig_update_generation`, `modifier_*`, etc.; excludes asset-layer operations). Returns planned `checkpoints` (with merge `issues`), `added`/`removed` object handles, and a `modifiers` candidate report on explicit-modifier-stack projects.

### 3.4 Geometry Safety Checks & Generated Copy Rules

- **Scope**: `rig_deform`, `keyform_apply`, `rig_edit_structure`, `object_edit_appearance`, `canvas_warp`, `canvas_rotation`, `canvas_glue`, `canvas_topology`, `canvas_deform_stroke`, `path_deform`, and `layer_place` (when `parent_deformer_id` or `anchor_layer_id` is set) undergo geometry safety checks after full rebuild and before CAS commit. Batches are checked only on the final candidate, allowing intermediate steps to degenerate temporarily and be repaired by later steps.
- **Blocking vs. warnings**:
  - Non-finite coordinates, invalid topology, and newly introduced zero-area degeneration (`|signedArea| < 1e-12` or area ratio `≤ 1e-6`) block commit with `geometry_unsafe` and `diagnostics.violations`.
  - Newly introduced local flips and local collapses below `1%` of reference area are reported in `diagnostics.warnings` and do not block commit by default.
  - When the blend-shape Cartesian product exceeds `16384`, deterministic dispersed sampling is used and reported in `scope`.
  - Journal-only appends automatically narrow comparison (`coverage.mode = "scoped"`); structural or non-journal changes fall back to `"full"`.
- **Generated copies & bang windows**: See-through copies (`<originalID>_SeeThrough`) are generated dynamically on every build; referencing them in any document operation is rejected with `generated_copy` (edit the original or adjust `seeThrough*` settings instead). Inverted eye-window masks on bangs exist only in the built rig (see `topologyInfo.seeThroughWindow`)—do not write them back to the bangs document's `masked_by`.

### 3.5 Error Codes & Recovery

All error fields are flattened at the top level of `error` (e.g. `error.code`, `error.target`, `error.edit_index`). `cancelled` is a job status, not an error code.

| `error.code` | Extra Fields | Meaning & Recovery |
| --- | --- | --- |
| `invalid_request` | `field` | Request does not match JSON Schema; inspect fields with `workspace_get_operation` |
| `output_contract` | `operation`, `field` | Server output violated its declared contract; inspect actual state rather than assuming rollback |
| `invalid_argument` | — | Invalid business argument; fix according to `message` and retry with a new `request_id` |
| `invalid_edit` | `edit_index`, `edit_operation` | A member of an atomic batch failed; nothing was committed |
| `not_found` | `target` (plus `edit_*` in batch) | Referenced object, keyform, or entry does not exist |
| `id_conflict` | `target` (plus `edit_*` in batch) | New or converted ID is already in use (including residual motion/expression references to deleted parameters) |
| `owned_by_generator` | `target` (plus `edit_*` in batch) | Object is owned by swing, simulation, interior, or skeleton; edit via that generator's operations |
| `key_incomplete` | `target` (plus `edit_*` in batch) | Keyform `key` is missing a parameter axis directly bound to the target |
| `topology_refused` | `target` (plus `edit_*` in batch) | Mesh topology operation is not valid for the current mesh and selection |
| `generated_copy` | `target`, `original` (plus `edit_*` in batch) | Attempted to edit a dynamically generated see-through copy; edit `error.original` instead |
| `not_generated` | (`edit_*` in batch) | Project or layer has not generated a rig yet; run `rig_generate` first |
| `geometry_unsafe` | `diagnostics` | Candidate geometry has non-finite coordinates, invalid topology, or new zero-area degeneration; fix per `diagnostics.violations` |
| `tile_collides` | `layer_ids` | Moving, rotating, or changing density of an atlas tile caused out-of-bounds or mesh overlap; check with `atlas_check_placement` or commit together |
| `modifier_conversion_mismatch` | `fields`, `objects` (plus `edit_*` in batch) | Converting a legacy project to an explicit modifier stack did not match original model/export; project left unchanged |
| `state_conflict` | `expected_state`, `actual_state` | Workspace state changed; re-run `workspace_inspect` and rebase onto the latest `state` |
| `project_conflict` | `expected_project`, `actual_project` | Target `project_id` does not match the currently loaded project |
| `request_id_reused` | — | Same `request_id` was reused with a different operation, payload, or author; use a new ID |
| `unsaved_changes` | — | Switching/creating a project with unsaved changes; save first or pass `discard_unsaved: true` |
| `workspace_busy` | — | Workspace is busy; wait for the active operation to finish and re-read state |
| `mesh_check_timeout` | — | Disconnected-mesh check timed out |
| `stage_unavailable` | `operation`, `recovery_hint` | Server is running headless without a desktop windowing host; launch `psd2live companion` / `server start --companion` or fall back to `view_render_model` |
| `out_of_memory` / `stack_overflow` | `exception_type` | Resource exhaustion; reduce canvas/layer size or hierarchy depth and retry |
| `io_error` / `permission_denied` | — | Local path, permission, or disk I/O error |
| `invalid_state` / `operation_failed` | — | Precondition not met (e.g. no project loaded) or other execution failure |

---

## 4. Intent Tools

Intent tools are defined in [WorkspaceIntentOperations.kt](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceIntentOperations.kt) and are directly callable in both toolset modes. Write intents compile against the captured `state` into standard batch members and go through the same isolated rebuild, geometry checks, and CAS as `workspace_apply_edits`, creating a single history node.

| Tool | Kind | Description |
| --- | --- | --- |
| `workspace_overview` | Read-only query | Single-snapshot summary of canvas, parameters (with `kind` and `repeat`), layers, deformer hierarchy, mesh count, physics groups, and motion clips; each list includes `total` and truncates at `limit` (`1–500`, default `200`) |
| `author_axis` | Background batch | Compiles to `parameter_create` (if absent) → `keyform_apply seed` (neutral default) → `rig_deform` → optional `keyform_apply mirror` (mirrors to `2×default − value` when `mirror: true`). `value` must not equal default |
| `author_physics` | Background batch | Compiles to `physics_put` → `physics_fit` (`fit_target` `10–300`, default `100`; `null` skips fitting). Passing only `id` and `fit_target` refits an existing group; output parameters must already have authored shapes |
| `author_compile` | Read-only query | Compiles an intent against the requested `state` and returns member operations without modifying the project, ready to inspect or pass to `workspace_preview_edits` / `workspace_apply_edits` |

---

## 5. Public Operations Index by Domain

Below is a summary of all public operations grouped by domain. Query `workspace_get_operation` for exact fields, types, and ranges.

### 5.1 Project, Discovery, History & Jobs

| Operation | Description & Key Constraints |
| --- | --- |
| `workspace_list_operations` / `workspace_get_operation` | Paginated discovery by `domain`, `kind`, and `query`; read full input/output schemas plus `job_backed`/`batchable` metadata by `id` |
| `workspace_inspect` | Inspect a single captured revision by `scope` (`project`/`settings`/`preview`/`generation`/`objects`/`layers`/`parameters`/`physics`/`swings`/`paths`/`simulations`/`interiors`/`vertex_groups`) or `target` (`kind:id`). `scope=project` includes three observational quality reports: `quality.overrides` (v4: override conflicts/orphans, `SUPERSEDED_ENTRY_SKIPPED`, `SEE_THROUGH_DROPPED`), `quality.regeneration` (v2: regeneration merge issues and `REGENERATION_REPAIR_AVAILABLE`), and `quality.skeleton` (v1: `SKELETON_BINDING_INEFFECTIVE`, `SKELETON_TORSO_BYPASSED`, `SKELETON_BINDING_MISSING`); all are non-blocking (`can_proceed: true`); `scope=layers` also lists the meshes of an imported model (without `mesh` settings) |
| `workspace_apply_edits` / `workspace_preview_edits` / `workspace_preview_regeneration` | Atomic batch commit, geometric dry run, and regeneration/modifier dry run (all background jobs) |
| `project_import_psd` | Create a project from an absolute PSD path (background job). Optional `modifiers` (`recommended` default / `empty` / `minimal` / `default` / `full` / `custom`); `preset` is allowed only with `custom` |
| `project_reload_psd` | Reload external PSD imagery into the current project from an absolute path (background job), keeping authored rig, project path, and history; changed layers replace local paint, meshes that clip new pixels rebuild and migrate rig data, and incompatible canvas/structural changes are rejected |
| `project_create_artwork` | Create a project from `1–32` local PNG/WebP/TIFF/BMP layers by placement (background job) |
| `project_create` / `project_import_layout` | Create an ungenerated empty project, or an ungenerated Layout project from a [Layout Manifest](../spec/LAYOUT_MANIFEST.md) (`.json` or `.zip`, background job) |
| `project_import_cmo3` | Import a CMO3 from an absolute path (`mode: new | replace`, background job); does not apply PSD auto-rig or motion presets |
| `project_open` / `project_save` / `project_save_as` | Open or save `.psd2live` archives (background jobs); switching projects rejects unsaved changes unless `discard_unsaved: true` |
| `project_export_model` / `project_export_target` / `project_export_psd` | Export a model bundle (writes `.psd2live.json`), export a specific target (writes `<name>.<target>.report.json`; `settings` keys are documented inline in the schema), or export PSD (`scale: 1|2|4`); all background jobs |
| `history_checkpoint` / `history_list` / `history_checkout` | Create a checkpoint, list branching history, or switch `HEAD` (editing from an older node creates a branch) |
| `history_log` / `history_status` / `history_diff` | Query commit log along the chain, inspect active branch/detached HEAD and storage stats (pack count, loose ratio, compaction thresholds), or diff the Merkle trees of any two history nodes |
| `history_branch` / `history_tag` | Manage Git-compatible branches (`list`/`create`/`rename`/`delete`) and milestone tags (protected refs preserved during GC) |
| `history_cherry_pick` / `history_reset` / `history_squash` / `history_gc` | Replay a commit's edit delta onto `HEAD`; reset `HEAD` (and active branch) to a resolved ref; squash a linear range into one equivalent commit (preserving hot steps and milestones); run reachability GC, prune orphaned nodes, and optionally repack v3 packfiles (`history_gc` is a background job) |
| `history_annotation_put` / `history_annotation_delete` / `history_annotation_get` | Read/write display titles, notes, and hidden flags on history nodes (auxiliary data; does not alter history tree or revision) |
| `job_get` / `job_wait` / `job_list` / `job_cancel` | Query, wait for, paginate, or request cancellation of in-process background jobs |

### 5.2 Asset Library, Layout & Reference Images

See [Assets & Layout](../guide/LAYOUT.md) and [Layout Manifest](../spec/LAYOUT_MANIFEST.md). Document operations can be included in `workspace_apply_edits` and return job handles when called standalone.

| Operation | Description & Key Constraints |
| --- | --- |
| `material_import` / `material_add` | Import `1–64` local paths (images/PSD/CMO3/SVG/Layout manifests/folders, ≤16MP per image) into the asset library; supports `folder_id`, `as_reference`, `reference_under`. `material_add` is an internal staged commit member |
| `material_list` / `material_get` / `material_preview` | List folders/items (filter by `query`/`kind`/`unused`), read details (optional `include_svg` for SVG), or render a preview PNG |
| `material_folder_create` / `material_move` / `material_rename` / `material_delete` / `material_tag` | Organize asset folders and tags; deleting an asset still referenced by an active layer is rejected |
| `material_set_resolution` / `material_paint` / `material_adjust` / `material_set_pixels` | Set SVG texture resolution (≤4096 per edge), paint directly in asset pixel coordinates (`1–512` strokes), or flip/color-adjust; layers using the asset update together |
| `material_crop` / `material_set_placement` / `material_peel` | Non-destructively crop into a new asset, set default canvas placement, or peel a part and backing layer from a part-removed `revealed` image |
| `material_draw` / `layout_set_drawing_kit` | Draw or incrementally edit vector parts in SVG `viewBox` (canvas coordinates) and configure shared palettes, stylesheets, and `<defs>` |
| `material_fork` / `material_unlink` / `material_adopt_layers` / `material_mark_reference` | Fork an independent copy for a layer sharing an asset (`material_unlink` kept as legacy alias); adopt legacy layers without assets; mark default reference behavior |
| `material_export_png` / `material_export_psd` | Background export of an asset's source PNG or a folder as PSD |
| `layout_set_reference` / `layout_add_reference` / `layout_order_reference` | Manage canvas reference images (position, rotation, opacity, foreground/underlay, keyform `points`/`pin`) |
| `reference_set_mode` / `reference_set_opacity` / `reference_place_grid` | Switch reference mode (`background` / `layer` / `foreground`), adjust opacity, or slice a keyform grid image into pinned reference layers |
| `reference_sample` / `reference_trace` / `reference_snap` | Sample color/palette from a reference image, magic-wand trace contours (returning polygons and SVG paths), or snap points to line centers |
| `layer_place` | Place an asset item or folder as a new source layer; supports `rect`/`at`/`layer_id`/`reference`, plus `parent_deformer_id`, `anchor_layer_id`, and `in_front` (supports `workspace_preview_edits` when parented or anchored) |
| `layer_tag` / `layer_set_variant` / `layer_mark_reference` / `layer_pin_reference` / `layer_reorder` | Set semantic tags, toggle/variant properties, reference-layer state and pinned keyform points, and ungenerated layer draw order |
| `rig_generate` | Build a rig for an ungenerated project, or three-way merge newly placed layers and pending classifications into an existing rig; supports `refresh_geometry` and `preset_group` (defaults to `modern-standard` on explicit stacks; `none` adds nothing) |

### 5.3 Source Layers, Splitting, Painting & Texture Atlas

| Operation | Description & Key Constraints |
| --- | --- |
| `layer_classify` / `layer_mesh_update` | Update layer type, semantic role, side, `part` sub-role, variant parameter, or per-layer adaptive mesh overrides (including `wrap`); classification changes on generated layers are marked `pending: true` until the next `rig_generate` |
| `layer_import_images` | Batch-import `1–128` local images as standalone mesh layers (≤64 MiB / 16MP each, ≤32MP per batch; non-batchable) |
| `layer_transform` / `layer_draw_order` | Apply a canvas affine transform (`matrix` or `translate`/`scale`/`rotate`/`pivot`, without modifying pixels or UVs), or set explicit `0–1000` draw order (`null` resets) |
| `layer_mesh_rebuild` / `layer_mesh_fill_stroke` | Rebuild a layer's mesh from current pixels and migrate bindings; or fill/stroke along the mesh contour onto the source texture while keeping topology unchanged |
| `layer_mesh_structure` / `layer_mesh_structure_preview` | Rebuild interior mesh vertices along creases/shading/pattern lines in the texture (preserving outer contour rings and auto-rebaking interior form when present); `preview` returns detected lines and candidate mesh read-only |
| `layer_delete` / `layer_restore` | Permanently delete a source layer, its mesh, and references (cannot delete the last layer; undo via `history_checkout`); `layer_restore` only restores legacy soft-deleted layers |
| `source_sample_color` | Read RGBA at an integer canvas coordinate on a source layer |
| `source_get_components` / `source_split_components` / `source_split_polygon` / `source_split_depth` | Query splittable connected components, or execute component split, polygon split (`3–32` points), or front/back depth split (see [Depth Split](../guide/DEPTH_SPLIT.md)); supports preset IDs for follow-up edits in the same batch |
| `source_paint_brush` / `source_paint_pencil` / `source_paint_eraser` / `source_paint_bucket` / `source_paint_shape` / `source_paint_clear` | Single-stroke paint in canvas coordinates at the layer's native raster density (default `rebuild_mesh: false` keeps the mesh and splits overflow into a new layer; `true` expands and migrates bindings); a mesh of an imported model is painted on the atlas page it shows: paint beyond it is lost, a mesh showing the same pixels changes too, `rebuild_mesh` is refused |
| `paint_session_begin` / `paint_session_list` / `paint_session_control` / `paint_session_commit` | Interactive multi-stroke draft session (`layer_id` or `material_id`) supporting selections, `contour_fill_stroke`, `transform`, `blur`, `fill`, `gradient`, `symmetry`, and `lock_alpha`, committing once on finish |
| `layer_get_texture` / `atlas_get` / `atlas_check_placement` / `atlas_render_page` | Query layer canvas rect/raster/tile, atlas budget and occupancy, pre-check tile placement collisions, or render an atlas page PNG in the background; for a mesh of an imported model the raster is the part of the atlas page it shows |
| `layer_set_canvas_rect` / `layer_replace_image` / `layer_set_pixel_density` / `atlas_set_tile` / `atlas_set_budget` / `atlas_pack` | Six batchable atlas edits: resize canvas rect, replace image (batch accepts `png_base64` only), set density/lock, position/rotate tiles, configure budget and auto-packing, or pack by grid/rects |
| `asset_prepare_reference` / `asset_import_png` / `asset_register` / `asset_preview_composite` / `asset_inspect` / `asset_reprocess` / `layer_add_from_asset` / `layer_set_placement` / `layer_finalize_placement` | Legacy reference-pack registration and foreground matting workflow (prefer `material_import` → `layer_place` for normal images) |

### 5.4 Rig Presets, Settings & Explicit Modifier Stack

See [Rig Presets Architecture](../spec/RIG_PRESETS.md) and [Presets & Modifiers](../guide/MODIFIERS.md).

| Operation | Description & Key Constraints |
| --- | --- |
| `module_catalog` | Read-only (works without an open project): lists all parts, base algorithms, stackable modules, and value ranges; with a project open, also returns `modern`, enabled states, measured/estimated cost, and `eye_structure` (with `sourceStamp`) |
| `settings_update` | Update auto-rig, mesh (`meshUnits`, `meshTrace`, `meshWrap`, `meshAlphaCoverage`), texture upscaling, physics, motion, and export settings; supports field-level merge for `rigTuning` and `rig` (`bases`/`modules`/`moves`/`eyeParts`) |
| `rig_update_generation` | Kept for compatibility; changes nothing. Rejected for projects with a modifier stack and for imported CMO3 models. Use `rig_generate` instead. |
| `modifier_catalog` / `modifier_plan` / `modifier_stack` / `modifier_apply_plan` | Query registered algorithms, preset groups, `baselines`, and `presets`; read-only plan additions (including physics/motion/simulation presets); inspect current stack, contributions, `owned_keyforms`, `override_issues`, and `organization`; read-only preview of `modifier_apply` (`scope: prefix | selected`) |
| `modifier_convert` / `modifier_initialize` | Convert a legacy project to an explicit modifier stack (verified for model and export equivalence; mismatch returns `modifier_conversion_mismatch`); or initialize an empty stack on source import (`modifiers` + optional `preset`) |
| `modifier_add` / `modifier_add_group` / `modifier_update` / `modifier_enable` / `modifier_move` / `modifier_organize` / `modifier_remove` | Edit explicit modifier stack instances, configuration, enable flags, evaluation order, folder organization (does not alter evaluation order), and removal (retains dormant overrides and retires IDs) |
| `modifier_apply` / `modifier_switch` / `modifier_upgrade` / `modifier_use_opening_artwork` | Bake modifiers (`scope: "prefix"` default bakes the prefix; `"selected"` bakes only selected items); switch presets from the preset library (optional `richness: base | minimal | standard | full`); explicitly and reversibly upgrade one instance (`instance_id` + optional `target_version`) or all eligible instances (`upgrade_all: true`) to newer installed plugin versions (single undoable step, skips applied nodes); enable hidden open-mouth artwork and matching teeth/tongue on fitted-mouth modifiers |
| `modifier_code_plan` / `modifier_code_apply` | Plan and atomically switch selected modifier instances to a candidate plugin dev build artifact (signed `plan_token`, background job) |

### 5.5 Deformation, Keyforms, Topology, Objects & Paths

See [Canvas Editor](../guide/CANVAS_EDITOR.md) and [Deform Paths](../guide/DEFORM_PATHS.md).

| Operation | Description & Key Constraints |
| --- | --- |
| `rig_deform` | Apply `1–16` deform operations (`translate`/`scale`/`rotate`/`arc`/`curve`/`landmarks`) to a Mesh/Warp at an explicit parameter key, with optional soft selection via `selection.indices` (`soft_radius`/`falloff`) |
| `keyform_apply` | Batch keyform editing (`1–128` items): `seed`, `copy`, `set` (channels/rotation), `delete`, `mirror` (vertical mirror), `reset` (`all_keys`/`to: rest`), `interpolate`, `paste` (`ratio`/`flip`/`channels`), `multi_key` (batch channel edits) |
| `rig_create_warp` | Create a fitted standalone Warp for meshes sharing a parent Warp (`rows/columns` 1–32 default 16, `fit_local` default true) |
| `object_edit_appearance` / `rig_edit_structure` | Ordered edits for names, visibility, reparenting (meshes support `space=local|canvas`, deformers `local` only), static appearance (blend mode, masks, culling, etc.), deformer deletion, and parameter folders/2D pairing |
| `object_find` / `object_rename` / `object_paste` / `mesh_duplicate` / `object_convert_id` | Search/batch-rename (regex, prefix/suffix, L/R swap, Cubism 3 standard IDs), deterministic subtree paste, mesh topology duplication, and global object ID conversion (updates keyforms, motions, expressions, snapshots, and timeline aids) |
| `canvas_warp` / `canvas_rotation` / `canvas_glue` / `canvas_topology` | Create canvas Warp/Rotation deformers (`origin` in canvas pixels) or Glue (requires two distinct meshes), or edit mesh topology (`merge`/`duplicate`/`delete`/`connect`/`subdivide`/`split`/`knife`/`add_points`/`delete_edges`/`retriangulate`) |
| `canvas_deform_stroke` / `canvas_glue_edit` / `mesh_get_topology` | Canvas deform brush (`brush`/`smooth`/`inflate`), Glue weights and bindings, and paginated reads of mesh vertices, triangles, and contour edges |
| `warp_get_controls` / `warp_set_topology` / `warp_bezier_divisions` / `warp_bezier_anchor` / `warp_bezier_handle` / `warp_bezier_reset` | Read/resample Warp topology and persistent Bezier edit controls (parent-local coordinates) |
| `path_get` / `path_list` / `path_preview` / `path_put` / `path_delete` / `path_deform` | Query, preview, bind, and bake mesh-local deform paths |
| `interior_put` / `interior_delete` | Generate/toggle single-mesh interior form (up to 64 guide curves) and delete it, writing compact native keyforms and physics groups |
| `shadow_world_set` / `shadow_auto_generate` / `shadow_put` / `shadow_delete` / `shadow_apply` | Configure world light direction/color/blend mode, auto-generate or manually manage `cast`/`form` shadows, and bake individual shadows |
| `hit_area_put` / `hit_area_delete` / `hit_area_preset` / `hit_area_list` / `hit_area_test` | Manage hit areas exported to `model3.json` and `.p2lrt`, or run hit tests at a given pose and canvas point |

### 5.6 Skeleton, Motions, Expressions, Pose & Timeline Aids

See [Skeleton & Posing](../guide/SKELETON.md) and [Animation Recording, Templates & Baking](../guide/ANIMATION.md).

| Operation | Description & Key Constraints |
| --- | --- |
| `skeleton_get` / `skeleton_propose` / `skeleton_auto` / `skeleton_put` / `skeleton_enable` / `skeleton_bone` / `skeleton_move` / `skeleton_bind` / `skeleton_remove` / `skeleton_delete` / `skeleton_pose` | Read, infer, or edit skeletons and mesh bindings; `skeleton_pose` solves FK/IK parameter values for canvas targets (read-only, no history write) |
| `skeleton_draft_open` / `skeleton_draft_list` / `skeleton_draft_get` / `skeleton_draft_edit` / `skeleton_draft_preview_transfer` / `skeleton_draft_commit` / `skeleton_draft_cancel` | Private skeleton draft session shared with the Skeleton editor (`flex` chains, `straighten`, weight painting/transfer; commits via draft-lineage CAS) |
| `motion_list` / `motion_get` / `motion_sample` / `motion_put` / `motion_create` / `motion_duplicate` / `motion_rename` / `motion_properties` / `motion_delete` / `motion_seed_builtin` / `motion_preset` | Read/write `MotionClip` assets, sample interpolated poses, duplicate/rename/edit properties, and manage built-in generated motions |
| `motion_set_key` / `motion_delete_key` / `motion_remove_curve` / `motion_pose` / `motion_move_keys` / `motion_delete_keys` / `motion_paste_keys` / `motion_replace_keys` / `motion_close_loop` | Edit parameter curves and keyframes (`LINEAR`/`BEZIER`/`STEPPED`/`INVERSE_STEPPED`, repeat parameters up to ±64 turns, seamless loop closure) |
| `motion_set_event` / `motion_delete_event` / `motion_events` | Manage `motion3` UserData events and read all events and mesh user data |
| `motion_bake_physics` / `motion_bake_lip_sync` | Background bake of a source motion through active physics into a new non-looping clip (optional `tail_seconds` `0–30`), or bake local integer PCM WAV amplitude plus optional `vowel_cues` (A/I/U/E/O) into a lip-sync motion clip |
| `expression_create` / `expression_put` / `expression_update` / `expression_set_entries` / `expression_capture` / `expression_delete` / `expression_duplicate` / `expression_move` / `expression_reset` / `expression_list` / `expression_get` | Read/write `exp3` expressions (`ADD`/`MULTIPLY`/`OVERWRITE`, fade in/out, capture from pose/snapshot) |
| `pose_put` / `pose_add_group` / `pose_set_group` / `pose_delete_group` / `pose_update` / `pose_clear` / `pose_get` | Read/write `pose3` mutually exclusive part groups, linked parts, and fade time (when deleting multiple groups in one batch, delete from highest index down) |
| `timeline_aids_get` / `timeline_bookmark_set` / `timeline_shy_set` / `timeline_freeze_set` / `timeline_marker_put` / `timeline_marker_delete` / `canvas_guides_get` / `canvas_guides_set` | Read/write timeline bookmarks, shy/freeze tracks, markers, and canvas ruler guides (up to 256); saved with project, not in history, not exported |

### 5.7 Swing, Physics, Simulation & Model Presets

See [Swing Generation](../guide/SWING.md), [Physics](../guide/PHYSICS.md), [Simulation & Baking](../guide/SIMULATION.md), and [Cloth Simulation Texture Directions](../spec/SIM_TEXTURE_DIRECTIONS.md).

| Operation | Description & Key Constraints |
| --- | --- |
| `swing_put` / `swing_delete` / `swing_preview` / `swing_preview_get` / `swing_preview_render` / `swing_preview_commit` | Generate horizontal/vertical swing and pendulums on a Warp or Mesh (`delete` can `bake` into regular keyforms); supports private audition drafts and commit |
| `physics_put` / `physics_delete` / `physics_simulate` / `physics_fit` / `physics_config` / `physics_import` | Manage Cubism pendulum physics groups (`1–16` segments, angle outputs only), background step sampling, auto-fit scale from standard shake or `observed_peaks`, set evaluation order and calculation FPS (`0` or `1–240`), and import `physics3.json`. Under an explicit modifier stack, unbaked generated groups must be configured through their owning modifier |
| `physics_audition` / `physics_audition_step` / `physics_audition_get` | Interactive audition session for selected physics groups without touching document or history; returned `peaks` can be passed directly as `observed_peaks` to `physics_fit` |
| `physics_preset_list` / `physics_preset_put` / `physics_preset_rename` / `physics_preset_delete` / `physics_apply_preset` | Manage the global input/pendulum preset library (uses independent `library_state`) and apply presets to document physics groups |
| `simulation_put` / `simulation_delete` / `simulation_simulate` / `simulation_compare` / `simulation_bake` / `simulation_clear_bake` | 2D cloth/hair mesh simulation and baking (parameters `ParamSim<id>_<k>` / `_Y` and pendulum `PhysicsSim_<id>`), supporting `obstacles`, sparse `texture_directions` fields, `training_clips`, `input_ranges`, `outputs` gain/range overrides, and `compare` visual error checks |
| `simulation_preview` / `simulation_preview_step` / `simulation_preview_get` / `simulation_preview_render` | Private live simulation session with explicit `dt` stepping and rendering |
| `vertex_group_update` / `vertex_group_paint` | Edit editor-only simulation vertex weight groups by rules (`fill`/`outline`/`gradient`/`glue`/`region`) or brush (not exported) |
| `model_apply_preset` | One-click model simulation presets (`front_hair`, `back_hair`, `clothing`, `auto_weights`, `classic_front_hair`, `classic_back_hair`, `remove_clothing`), baked in the background into a single history node |

### 5.8 Preview Pose, View Rendering & Canvas Visibility

View operations render PNGs directly from the captured committed model without desktop screenshots and without reading or mutating the user's current author pose. Unspecified parameters render at their **default values**; omitting `include_layer_ids` follows the active canvas's local visibility and solo state.

| Operation | Description & Key Constraints |
| --- | --- |
| `preview_set` / `preview_reset` / `preview_pose` | Update committed author preview parameters and locks (`set` can layer an `expression`); `preview_pose` supports FK/IK targets and atomic `auto_key` |
| `preview_playback` / `preview_playback_get` / `preview_physics` | Control the transient in-process playback clock, pointer tracking (`smooth`), and physics preview stepping without advancing document state |
| `snapshot_create` / `snapshot_update` / `snapshot_delete` / `snapshot_apply` / `snapshot_get` / `snapshot_list` | Save, edit, and apply named parameter snapshots (preserves locks, clamps to ranges, does not write timeline keyframes) |
| `canvas_visibility` / `canvas_visibility_get` | Read/write local layer/deformer visibility and solo by `workspace_id`/`canvas_id`/`mode` (`edit`/`preview`) without affecting export visibility |
| `view_render_model` / `view_render_layer` / `view_render_context` | Render the model, a single layer, or context by `canvas_rect` or `focus_layers`; `view_render_model` supports reference overlay (`reference`), coordinate grid (`grid`), asset outlines (`outline_material_ids`), and texture density heatmap (`density`) |
| `view_render_poses` | Compare `1–9` poses under a fixed canvas rect on the same captured revision and return a labeled contact sheet |
| `view_check_coverage` / `view_compare_history` / `view_sample_motion` | Measure alpha coverage in a rect, compare history nodes, or sample an exported motion over time in the background (`2–32` frames, max 10 s, `1–9` sample points; requires optional native runtime) |

### 5.9 Algorithm Plugins & Development Workflow

See [Algorithm Plugins](../guide/ALGORITHM_PLUGINS.md). Plugin management and scaffolding do not require an open project.

| Operation | Description & Key Constraints |
| --- | --- |
| `plugin_list` / `plugin_inspect` / `plugin_install` / `plugin_enable` / `plugin_disable` / `plugin_uninstall` | List, inspect, install (local folder, ZIP, or Git URL + optional `ref`), enable/disable, or uninstall algorithm plugins (built-in plugins can be disabled but not uninstalled). All except `plugin_list` are background jobs; descriptors declare `context_version`/`provides`/`requires` |
| `plugin_dev_contract` / `plugin_dev_scaffold` / `plugin_dev_list` / `plugin_dev_register` / `plugin_dev_build` / `plugin_dev_export` / `plugin_dev_detach` | Full plugin dev loop: query host contract and examples, scaffold a standalone Kotlin/Gradle project in the background, list/register local sources, build sealed candidate artifacts, export an installable ZIP (see [Sharing Development Builds](../guide/ALGORITHM_PLUGINS.md#sharing-development-builds)), or detach sources |

### 5.10 Desktop Companion Stage Windows (`stage_*`)

Available in both the desktop GUI and companion mode (`psd2live companion` / `psd2live server start --companion`), without requiring an open project. Each stage window hosts a single Dock module inside a native-resizable custom titlebar shell; open additional modules as separate windows by passing distinct `window_id` values.

| Operation | Description & Key Constraints |
| --- | --- |
| `stage_catalog` | List all pop-out Dock module IDs (`preview`, `canvas`, `hierarchy`, `skeleton`, `layers`, `history`, `parameters`, `inspector`, `tools`, `mesh`, `settings`, `animation`, `animationEditor`, `physics`, `simulation`, `interior`, `shadow`, `logicGraph`, `atlas`, `texture`, `materials`, `log`) and report whether desktop stage windows are available on this instance |
| `stage_open` | Idempotently open or update a single-module window by `window_id` (defaults to `module`); supports `title`, `width`/`height`, `always_on_top`, `transparent`, `focus` (defaults to `true` on initial open and `false` on in-place updates), and optional `pose`/`reset_pose`/`camera`. Respects user-dismissed windows (`closed_by: "user"`) by returning `skipped_user_closed: true` unless `force_reopen: true` is passed |
| `stage_list` | List currently open and recently closed stage windows (including `closed_by: "user" \| "agent"`) and main editor visibility |
| `stage_close` | Close a stage window by `window_id`, or close all open stage windows with `all: true` |
| `stage_main_window` | Show, hide, or focus the full main editor window (`visible`, `focus`) to transition seamlessly between companion mode and full editing |

---

## 6. Minimal Call Examples

The JSON snippets below are tool arguments (not outer HTTP/JSON-RPC envelopes). Replace IDs, `state`, and coordinates with values returned by your active project. In `core` mode, `project_id` and `request_id` may be omitted.

Inspect project overview and objects:

```json
{"request": {"scope": "project"}}
```

Fixed-camera multi-pose comparison (`view_render_poses`):

```json
{
  "request": {
    "viewport": {"mode": "canvas_rect", "left": 0, "top": 0, "width": 1000, "height": 1000},
    "poses": [{"ParamAngleX": -30}, {"ParamAngleX": 0}, {"ParamAngleX": 30}],
    "columns": 3,
    "target_long_edge": 1024
  }
}
```

Atomic batch edit (`workspace_apply_edits`):

```json
{
  "request": {
    "state": "opaque-state-from-inspect",
    "summary": "Create an axis and its motion key",
    "edits": [
      {"operation": "parameter_create", "request": {"parameter_id": "ParamAccessory", "name": "Accessory", "min": -1, "max": 1}},
      {"operation": "motion_put", "request": {"clip": {"id": "accessory", "name": "Accessory", "duration": 1}}},
      {"operation": "motion_set_key", "request": {"id": "accessory", "parameter": "ParamAccessory", "key": {"time": 0, "value": 1}}}
    ]
  }
}
```

---

## 7. Comparing HD Layer Candidates

`material_vectorize_hd` accepts `layer_ids` and `density`. SVGs that pass static measurement are saved alongside the project as candidates while the active layer keeps its original material. Use `material_hd_report` (`route`, `attempts`, `status`) to inspect routing, backing, gate metrics, and fallback reasons.

`view_compare_hd` accepts `layer_id`, `scale` (`1`, `2`, or `4`), optional pose `parameters`, and a local top-left `origin: [x, y]`. The two returned PNGs show the original and candidate in the current visible layer group under the same pose across a 128 × 128 canvas-pixel crop. Use the returned `rect` to lock the region or pan to inspect fine strokes, soft lighting, and edges. The layer menu also opens this comparison. Call `material_adopt_hd` to adopt explicitly; use `material_preview_hd` to preview full motion temporarily and `material_revert_hd` to switch back (both preserve the original material reference).

Desktop installs queue inference through `~/.psd2live/locks/unlimited-svg.lock` by default. Processes sharing one inference server should set the same absolute `PSD2LIVE_SVG_LOCK` path (`-Dpsd2live.svg.lock=...` takes precedence). The client holds an exclusive lock until a response arrives, releasing and backing off on HTTP 503. Endpoint and timeout can be configured via `-Dpsd2live.svg.endpoint=...` and `-Dpsd2live.svg.timeoutMs=...`.

## 8. Related Source Files

- [Workspace Operations Registry](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceOperations.kt)
- [Authoring Operations & Schemas](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceAuthoringOperations.kt)
- [Atomic Batch & Dry Run](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceDocumentBatch.kt)
- [Intent Operations](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceIntentOperations.kt)
- [Auxiliary State Operations](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceAuxiliaryOperations.kt)
- [MCP Tool Catalog & Families](../../../modules/app-core/src/main/kotlin/io/github/psd2live/agent/AgentToolCatalog.kt)
- [Companion Stage Window Operations](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceStageOperations.kt)
- [Git History & Storage Maintenance Operations](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceHistoryGitOperations.kt)
- [Workspace Store](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)
