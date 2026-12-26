<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/MODIFIERS.md) · **English** · [한국어](../../ko/guide/MODIFIERS.md) · [日本語](../../ja/guide/MODIFIERS.md)

# Presets (Modifier Stack)

[Documentation](../README.md) · [Physics](PHYSICS.md) · [Simulation and Baking](SIMULATION.md) · [Algorithm Plugins](ALGORITHM_PLUGINS.md) · [MCP Authoring](../agent/MCP_AUTHORING.md)

PSD2Live manages automatic rigging, physics groups, cloth/hair simulation, swing, and generated motions with an explicit **modifier stack**. In the UI, this panel is named **Presets**.

- New PSD projects create a modifier stack from the recommended preset by default and show the **Presets** panel.
- Opening an older project without a modifier stack presents an explicit migration gateway: choose between **Keep as Editable Modifier Stack** (`stack` mode), **Bake Directly into Ordinary Static Content** (`bake` mode, so unused layers can be deleted later without triggering legacy generator refits), **Upgrade to Modern Preset** (recomputes bindings while keeping your edited skeleton, painted bone weights, and custom motion clips), or **Do Not Migrate Yet**, with a structured diff preview before migrating.

---

## Skeleton skinning

Add a skeleton from Presets or when creating a project. Its `skeleton.skin` modifier runs after the body scaffold. Keep it before bend, simulation, projected shadows and motions that need posed geometry. The follow-physics switch controls automatic tail and wing chains. Selected and prefix Apply both verify that the resulting rig is identical before recording the change.

## 1. Creating and Switching Presets

### Default Behavior for New Projects

- **New from PSD**: The Start page uses the recommended preset by default (stylized rig, add-on modules, physics, motions, and clothing simulation), evaluated uniformly by the modifier stack. Failing or canceling leaves no partial project behind.
- **Blank Layout / Layered Import**: Starts with an empty preset stack so assets can be edited freely. Clicking Generate for the first time populates the new baseline; generating new assets after presets exist only appends compatible bindings while keeping existing modifiers.
- **New from CMO3**: Starts with an empty preset stack; the imported model and physics are kept as regular authored content.

### Switching the Entire Preset

Click **Switch Preset** in the top toolbar of the panel to combine or pick a template across three dimensions:

- **Category**: **Stylized (Recommended)**, **Classic** (traditional ranges and dynamics), and **Custom Presets**.
- **Simulation Mode**: **No Physics**, **Pendulum Physics**, **Simulate Clothing**, and **Simulate All** (clothing + front/back hair).
- **Modifier Count**: **Empty**, **Basic**, **Lite**, **Standard**, and **Full**.

Applying a switch replaces the entire current modifier stack, preserves regular authored content, and records a single undoable history step.

- If the current stack contains **manual overrides on generated content** or **applied (baked-in) modifiers**, switching the entire preset is refused to avoid silently discarding edits; handle or undo them first.
- The bottom of the template menu lets you **Save as Custom Preset**, as well as import/export JSON or delete custom presets. Saved presets include modifier configurations and folder grouping, excluding manual overrides and simulation bake caches (which re-bake when applied to another project).

---

## 2. Adding Presets and Managing Stack Order

### Adding a Single Preset

1. Select target meshes on the canvas or in the hierarchy tree, or leave nothing selected to target all applicable meshes. Targets are fixed once added and do not change with later selection.
2. Click **Add Preset** at the top to browse by part (eyes, brows, mouth, head & face, body, hair, clothing & accessories, etc.) or under advanced categories.
3. Selecting an item previews required prerequisites and expected additions; evaluation runs only after confirmation.
   - Items that cannot stack and are already present on all targets are hidden (disabled items still count as present); if only some targets already have them, only uncovered targets are filled in.
   - Stackable items such as swing and generated motions can be added multiple times.
   - Mutually exclusive base algorithms on the same target cannot be enabled simultaneously (for example, legacy face vs. fitted head turn, or legacy hair swing vs. segmented hair chains).

### "Settings" Mode vs. "Order" Mode

The list on the left supports two views, toggled at the top:

- **Settings**: Groups items in folders (by part/purpose by default). You can create, rename, and delete folders and drag items to organize them; organizing folders **does not change** actual evaluation order or recompute the model. Folder structure is saved with the project and supports undo.
- **Order**: Lists all modifiers and explicit manual edit stages flat (with host/attached hierarchy, white-box input/output parameter tags, and parameter rebinding); drag rows to change the actual evaluation order. Moves that violate dependencies are rejected and leave the stack unchanged.

---

## 3. Adjusting Parameters, Physics, and Motions

Selecting an item in the left list displays 4 tabs on the right:

| Tab | Purpose |
| --- | --- |
| **Adjust** | Edit numeric values, part sub-feature toggles, linked physics groups, or motion tracks for this preset |
| **Targets** | Inspect and locate the meshes or objects targeted by the modifier |
| **Generated** | Inspect the objects, parameters, masks, and relationships generated by this item; click to locate |
| **Info** | View plugin source, version, dependencies, and conflict details |

Dragging a slider or editing a number continuously commits a single history step on release or focus loss.

### Part Sub-Features and Linked Physics

Select eyes, brows, mouth & lower face, head & face, body, or hair in **Settings** and open the **Adjust** tab:

1. **Base Settings**: Adjust parameters of the active base algorithm (such as fitted face turn range, depth, and style; switching style resets other values of that item).
2. **Sub-Features**: Click the arrow to expand and toggle the checkbox before the name to enable/disable. Local settings are preserved when disabled and restored when re-enabled.
   - Expand **Independent Targets** to view the sub-feature's own target list; when it shows "Follow part targets", it inherits the parent part's targets.
   - For example, **Mouth & Lower Face → Lip Line** lets you adjust line width, enter a 6-digit RGB hex color, or click **Sample Edge Color** to restore automatic sampling.
3. **Linked Physics**: Sub-features with physics (such as blink aftershock, brow bounce, hair chains) provide a **Physics** toggle and expandable section to directly edit inputs, outputs, pendulum segments, and normalization.
   - The Physics panel lists all physics groups evaluated from the modifier stack with the source label **Preset**. These groups are read-only in the Physics panel and must be edited in their owning modifier (click to jump to the corresponding preset).
   - If multiple targets share a compatible standard physics group, edits that conflict with other sharers are rejected; disable the other sharers or align their settings first.

### Native Generators (Swing / Physics Group / Simulation / Motion)

Swing, physics groups, cloth/hair simulation, and generated motions can all be added and tuned directly in the **Presets** panel:

- **Swing**: Adjust fulcrum, offset, axis, segments, shape, and attached physics.
- **Physics Group**: Pick existing available input/output parameters, pendulum segments, and normalization; includes front hair, back hair, and eye jelly presets, and automatically lists prerequisite rigs when base parameters are missing.
- **Simulation**: Bakes in the background against the current stack prefix; tune material, inputs, mode count, key points, exaggeration, blend-shape output mode, vertex weight groups, colliders (circle/capsule), and training clips. When auto-bake is enabled, upstream changes refresh within the same transaction; evaluation pauses if referenced clips are missing.
- **Generated Motion**: Choose classic or natural presets (Idle, Blink, Nod, Shake, Natural Talk, etc.) and expand tracks to directly edit keyframe times, values, interpolation, Bezier handles, and event groups. The Blink motion modifier also contributes the runtime `EyeBlink` role.

### Upgrading Modifiers and External Plugin Fallback

- **Explicit Upgrades**: Saved projects stay pinned to their original plugin version and digest and never change silently after an app or plugin update. When a newer compatible version is installed, the **Presets** panel shows an **Upgrade** button beside eligible modifiers and **Upgrade All** in the header. Upgrading records a single history step that can be undone anytime with `Ctrl+Z`; applied modifiers are excluded.
- **Materialized Output for Heavy External Plugins**: If a modifier comes from an external-only plugin whose local model or runtime is not installed, its details show a materialized notice and the required external artifacts. Preview, editing other parts, and export continue normally; install local resources only when you need to re-run it.

### Disabling, Removing, and Preserving Manual Edits

- **Disable / Remove**: Disabled items stop evaluating, and downstream dependents show "Missing dependency". Both removing and disabling preserve manual edits made on generated content as dormant overrides; undoing or re-enabling the original instance restores them, while newly added instances do not inherit edits from old ones.
- **Editing Generated Objects**: Generated meshes, parts, deformers, and parameters can be renamed, restyled, or reparented in normal editors (edits that conflict with downstream definitions are rejected), and are saved with the owning modifier.
- **Deform Correction Mode**: In deform tools, choose **Relative Correction** (default, stores local deltas that stack as you keep adjusting modifiers) or **Fixed Override** (keeps the manual result and warns on conflicts with generated output).
- **Explicit Manual Stages and Stage Cursor**: Deform mode uses the **Stage Cursor** to place edits in the base layer, an explicit manual stage after a chosen modifier, or the end of the stack; canvas display, picking, and keyform snapping all follow the chosen stage. Implicit manual overrides attached to modifiers in legacy projects can be extracted into explicit reorderable manual stages.

Press `Ctrl+S` when finished to save the project (see [Quick Reference](USER_GUIDE.md#2-save-status-and-recovery) for save states).

---

## 4. Applying (Baking In) Modifiers

You can commit modifier stack results into ordinary editable model content:

- **Apply Selected Modifier**: Bakes only the currently selected item in place, keeping its evaluation position while upstream and downstream items continue running in order (if the selected item is first in the stack, it automatically runs as a clean prefix apply).
- **Apply Up to Here / Apply All (Clean Apply)**: Bakes the current item and all active items before it into base model content, removes the entire prefix, and clears unused runtime-only plugin references and residual state so the project returns to a clean static state (saved disabled motions and physics groups are kept as regular content that can be re-enabled).
- **Freeze Evaluated Model Directly**: When a legacy project or a stack missing external plugins needs to detach from generators for continued manual editing, use **Bake Freeze** (`modifier_convert` `mode: "bake"` or `modifier_freeze_ir`) to commit the current evaluated output into ordinary static content in one step.

Before applying, the UI lists the apply scope, removed disabled items, retained downstream items, cross-boundary dependencies, and counts of merged/dormant manual edits. Applied results:

- Physics groups become regular custom physics setups;
- Generated motions become regular animation clips (preserving filenames, curves, and control points);
- Simulations bake in their generated rig content (without recording the current playback frame);
- Failed items, missing dependencies, orphaned corrections, or invalid bakes block applying so no half-baked state is left behind; applying is undoable in one step.

---

## 5. MCP Quick Reference

See [MCP Authoring](../agent/MCP_AUTHORING.md) for full modifier stack operation schemas. Common operations include:

- **Query & Plan**: `modifier_catalog` (algorithm catalog), `modifier_stack` (current stack state and contributions), `modifier_plan` (plan additions and prerequisites; pair with `workspace_preview_regeneration` to preview, then commit with `modifier_add_group`).
- **Apply, Migration & Upgrade**: Call `modifier_apply_plan` (with `id` and `scope`: `selected` or `prefix`, default `prefix`) to inspect impact and obtain `state`, then confirm with `modifier_apply` using the same `scope` and `state`; for legacy project migration, preview differences with `modifier_convert_preview` (`mode: "stack" | "bake"`) before committing with `modifier_convert` (passing `accept_differences: true` if needed); call `modifier_freeze_ir` to freeze the currently evaluated stack directly; call `modifier_extract_overrides` / `modifier_prune_orphaned_overrides` to extract or prune legacy overrides; call `modifier_upgrade` to explicitly upgrade one or all eligible modifiers.
- **Whole-Stack Initialization**: `rig_generate` accepts `preset_group` to pick a preset group or `none` (keep plain meshes only).

For installing, uninstalling, and developing external algorithm plugins, see [Algorithm Plugins](ALGORITHM_PLUGINS.md).
