<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/SIMULATION.md) · **English** · [한국어](../../ko/guide/SIMULATION.md) · [日本語](../../ja/guide/SIMULATION.md)

# Simulation and Baking

[Documentation](../README.md) · [Presets (Modifier Stack)](MODIFIERS.md) · [Physics](PHYSICS.md) · [Canvas Editing](CANVAS_EDITOR.md) · [MCP Authoring](../agent/MCP_AUTHORING.md)

If this is your first time, start with the [Simulation Illustrated Tutorial](SIMULATION_TUTORIAL.md) for a step-by-step walkthrough of enabling presets, painting pin weights, re-baking, and checking results.

PSD2Live runs 2D cloth and hair simulation directly on meshes: pinned vertices follow the base rig while gravity and inertia drive free regions. To play back in Cubism runtimes, the editor **bakes** the simulation into new parameters (`ParamSim…`) driven by fitted pendulums plus mesh keyforms. Bake results are saved in the project and written straight back on rebuild without recomputing.

---

## 1. Quick Start via the "Presets" Panel

### New Projects (Default "Presets" Panel)

New PSD projects use the explicit modifier stack by default and manage hair and clothing simulation in the **Presets** panel:

- **Switch full simulation scheme**: Click **Switch Preset**, set **Simulation Mode** to **Simulate Clothing** (default, automatically detects loose clothing regions) or **Simulate All** (clothing + front/back hair), and apply to generate and bake the corresponding simulation modifiers.
- **Add simulation for a specific part**: Select target meshes on the canvas or in the hierarchy tree (or leave unselected to match by semantics), click **Add Preset**, and choose Front Hair, Back Hair, or Clothing simulation under Hair/Clothing, or General Simulation under Advanced.
- **Where to tune**: Select the simulation item in **Presets** and use the **Adjust** tab on the right to edit material, inputs, mode count, obstacles, and training clips. To detach from the generator and convert into ordinary rig data, use **Apply Selected Modifier / Apply Up to Here** (see [Presets (Modifier Stack)](MODIFIERS.md)).

### Legacy Projects ("Model Presets" Panel)

Older projects not yet converted to the modifier stack still display the **Model Presets** panel:

- Under **Physics & Simulation**, switch Front Hair / Back Hair between **Simulation / Classic Swing / Off**, and toggle Clothing and Eye Jelly with checkboxes; the top toolbar provides **Selected Only** and **Auto Pin Physics Weights**.
- Click **Convert to Editable Presets** at the top of the panel to migrate to the new **Presets** panel.

---

## 2. Basic Workflow ("Simulation" Panel)

Whether created by a preset or manually, every simulation body can be inspected, weight-painted, and compared in the **Simulation** panel:

1. **Create a body**: Select skirt or hair meshes, click **New** in the **Simulation** panel, and choose **Cloth** or **Hair** (multiple meshes in one body simulate together).
2. **Assign pin points** (choose one or combine both):
   - Click **Paint** on the **Pin** row under **Vertex Weight Groups**, or switch the canvas to **Simulate** mode and paint pin weights with the weight brush;
   - In the **Glue** section, set glue connected to the body/waist to **Use as Pin**.
3. **Live tuning**: Toggle the top preview switch to **Reference Simulation**, drag parameters to turn the head or sway the body, and adjust material, obstacles, and grain direction until it feels natural.
4. **Bake**: Click **Bake** on the selected body or **Bake All** at the top. Baking runs in the background (you can keep editing or cancel anytime) and commits as one undoable history step. **Auto Bake** in the toolbar is off by default (a local UI preference); when enabled, each edit re-bakes automatically in the background.
5. **Verify**: Turn off the preview switch to return to **Export Result** and compare the exported model's motion against the reference simulation.

### Panel Status Indicators

- **List status**: Green dot = baked and up to date; yellow **Outdated** = settings changed while export still uses the old bake; red **Not Baked** = excluded from export; gray = disabled. Right-click to bake individually, clear bake, or delete.
- **Comparison tools**: Expand the body's **Compare** section to switch display modes while reference simulation is active (**Reference / Export / Overlay**), click **Side by Side** to compare in dual preview canvases, or pick a built-in/custom motion and click **Play** and **Check**.

---

## 3. Weight Groups, Glue, Obstacles, and Grain Direction

### Vertex Weight Groups

Each mesh stores per-vertex 0–1 weights by kind (project-only; not written to `.moc3` / `.cmo3`). Paint them in **Simulate** mode using the weight brush or weight gradient (keys `1`–`5` switch kind). Weights are automatically interpolated across mesh topology changes:

| Kind (Shortcut) | Effect |
| --- | --- |
| Pin (`1`) | How firmly vertices follow the original rig (1 = pinned, 0 = free) |
| Stiffness (`2`) | Per-vertex multiplier for stretch and bend stiffness (e.g., stiff root, soft hem) |
| Shape Retention (`3`) | Per-vertex multiplier for restoring force toward the rest artwork |
| Mass (`4`) | Per-vertex mass multiplier |
| Damping (`5`) | Per-vertex damping multiplier |

### Glue Roles

Glue attached to simulated meshes defaults to **Inactive** (runtime weld only), and can be changed in the **Glue** section to:

- **Use as Pin**: Simulated vertices follow the opposite mesh's actual deformation (e.g., skirt waist seam);
- **Two-Way Constraint**: Keeps seams joined when both sides are simulated (e.g., front and back panels).

### Editing Obstacles on Canvas (`Alt+C`)

1. Select a simulation body and click **Obstacles → Edit on Canvas** (default `Alt+C`).
2. Drag on another mesh (outside the simulated targets) to create a collision capsule (both endpoints snap to vertices and deform with that mesh; placing both on the same vertex creates a circle).
3. Drag the body to move, endpoints to re-snap vertices, or radius handles to resize (hold `Shift` to sync both ends); `Alt`-click or select and press `Delete` to remove.

Obstacles take effect in Reference Simulation, Baking, and the `.p2lrt` advanced runtime that supports live simulation.

### Painting Cloth Grain Direction (`Alt+F`)

1. Select a cloth body, click **Grain Direction → Paint on Canvas** (default `Alt+F`), and drag along the fabric grain on the target mesh (or use **Fill Horizontal** / **Fill Vertical** to set uniformly).
2. Enable **Erase** or hold `Alt` while dragging to erase strokes and restore the default direction (pointing away from pins along the mesh, or straight down when unpinned).
3. If **Topology Changed** appears after a mesh rebuild, that mesh temporarily uses automatic direction; repaint on the new topology or undo to restore the previous topology.

All canvas edits above commit one history step on release; press `Esc` before release to cancel. Shortcuts can be customized under **Settings → Shortcuts**.

---

## 4. Materials and Presets

The simulation uses a 2D solver with area and anti-inversion constraints and automatically calibrates rest equilibrium before starting, so a still character does not sag when simulation is enabled.

| Parameter | Meaning |
| --- | --- |
| Mass | Relative density (distributed by vertex area so denser meshes do not become heavier or softer) |
| Stretch | Resistance to elongation; typically near `1` for cloth and hair |
| Bend | Resistance to folding between adjacent triangles |
| Area | How strongly triangles preserve area (low = folds/bunches easily; high = holds shape) |
| Grain Direction | Cross-grain softness relative to the grain direction (cloth default 0.3, hair default 0.7) |
| Damping | Rate of motion decay |
| Shape Retention | Spring pulling back toward the drawn shape (0 = pure physics) |
| Margin | Maximum allowance beyond the rest path during strong swings |

Named material presets are available at the top of the panel (the project stores only the numeric values):

- **Cloth**: Cotton (default), Silk, Chiffon, Wool, Denim, Leather, Stretch.
- **Hair**: Hair (default), Fine Hair, Coarse Hair, Bangs (higher shape retention and damping, suited for forehead locks).

---

## 5. Bake Settings and Quality Checks

### Inputs and Outputs

- **Inputs**: Parameters driving the simulation (auto-populated with head/body angles on creation; vertical cloth input uses `ParamBodyAngleY` only). Inputs that barely move the body (< 1 px) across the training range are automatically marked **Culled**; check **Keep** to force inclusion. You can set a **Training Range** per input and add **Training Motions** under **Advanced**.
- **Outputs**: Generates mode parameters `ParamSim<id>_<k>` (plus optional vertical parameter `ParamSim<id>_Y`) and the fitted pendulum `PhysicsSim_<id>`. In the Output section you can rename or adjust output IDs, range (default ±30), and gain (×0–×3) without re-baking. Manual edits to simulation pendulums in the Physics panel are preserved via three-way merge on re-bake.

### Core Bake Options

| Option | Description |
| --- | --- |
| Modes (1–3, default 2) | Number of generated mode parameters. 1 = overall sway; 2–3 add lagging bend and fold |
| Vertical Parameter (Auto / On / Off) | Whether to generate a separate `ParamSim<id>_Y` and single-segment pendulum for vertical motion |
| Key Points (3 / 5 / 7 / 9) | Key points per mode parameter; more points track curved paths more closely |
| Exaggeration (×1–×2, default ×1.3) | Scales baked sway amplitude; takes effect immediately without re-baking |
| Exact Poses | Specify up to 4 parameters to bake separate rest corrections (off by default) |
| Mode Output (Auto / Blend Shape / Keyform Axis) | Blend shapes (Cubism 4.2+) sharply reduce keyform combinations; **Auto** selects them when a mesh exceeds 64 keyforms |

### Visual Quality Metrics

After baking, the Bake section displays comparison metrics on the check motion, highlighting outliers in warning color:

| Metric | Reference Range | Meaning |
| --- | --- | --- |
| Amplitude | `×0.75` – `×1.3` | Tip sway amplitude along the primary axis (export / simulation) |
| Lag | `≤ 80 ms` | Phase delay of export relative to simulation |
| Settling | `×0.6` – `×1.6` | Ratio of settling time after input stops |
| Jitter | `≤ ×1.5` | Ratio of high-frequency jerk |

---

## 6. Export and Runtime Notes

- **Export Result vs. Reference Simulation**: **Export Result** previews the exact Cubism export (fitted pendulum + keyforms); **Reference Simulation** is for editor tuning only and is not exported to Cubism.
- **PSD2Live Advanced Runtime**: When exporting `.p2lrt` with advanced data and enabling [Runtime Advanced Mode](../spec/RUNTIME.md) (**Advanced (live skin and cloth)** in the web player), exported colliders and grain directions drive live real-time simulation; standard mode plays the baked result.
- **Current Limitations**: Exporting wind/force fields and rigid/soft bodies is not yet implemented. In modifier-stack projects, applying a simulation modifier bakes it into ordinary rig data; legacy standalone simulation bodies do not yet have a one-click detach action.

---

## 7. MCP Quick Reference

Payloads go inside `{"request": {...}}` with `project_id`, `state`, and `request_id`; background jobs return via `job_wait` / `job_get` (see [MCP Authoring](../agent/MCP_AUTHORING.md)):

- **Configure & Bake**: `simulation_put` (create/edit material, preset, inputs, `obstacles`, `texture_directions`, `auto_bake`, etc.), `simulation_bake`, `simulation_clear_bake`, `simulation_delete`.
- **Test & Compare**: `simulation_simulate` (read-only test run, supports `wind`), `simulation_compare` (compare reference simulation against exported model on a motion).
- **Reference Simulation Preview Session**: `simulation_preview` (`start`/`restart`/`stop`), `simulation_preview_step`, `simulation_preview_get`, `simulation_preview_render`.
- **Weights & Inspection**: `vertex_group_update`, `vertex_group_paint`, `model_apply_preset` (legacy projects); `workspace_inspect` with `scope=simulations` and `scope=vertex_groups`.
