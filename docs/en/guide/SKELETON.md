<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/SKELETON.md) · **English** · [한국어](../../ko/guide/SKELETON.md) · [日本語](../../ja/guide/SKELETON.md)

# Skeleton and Posing

[Documentation](../README.md) · [Quick Reference](USER_GUIDE.md) · [Presets (Modifier Stack)](MODIFIERS.md) · [Physics](PHYSICS.md)

The skeleton system automatically bakes the body, limbs, tails, and wings into native Cubism deformation structures (warp deformers, rotation deformers, and corrective keyforms). Exported `.moc3` / `.cmo3` files do not depend on PSD2Live and can be edited further in Cubism Editor.

---

## 1. Entry Points and Mode Switching

Skeleton management lives in the **Skeleton** tab alongside **Hierarchy** (also accessible from the **Window** menu). The tree lists bones hierarchically together with their bound artmeshes, tinted by owning bone.

In the Presets panel, the position of `skeleton.skin` determines which later modifiers can see the posed mesh.

**The skeleton is an independent selectable object** (alongside artmeshes and deformers):

| Canvas Mode | Shortcut | Behavior |
| --- | --- | --- |
| **Object** | `Alt+1` | Shows a dimmed skeleton overlay; click a bone or tree row to select. The **Skeleton** toggle in view options hides the overlay |
| **Skeleton** | `Alt+5` | Contains two main tools: **Pose Skeleton** (`Shift+W`) and **Edit Skeleton** (`Alt+W`). Pressing either shortcut from any mode enters directly |

Selecting an artmesh or deformer while in Skeleton mode automatically returns to Object mode.

---

## 2. Creating and Editing a Skeleton

### Creation and Auto-Inference

When a project has no skeleton yet, entering Skeleton mode displays a **Create Skeleton** button in the center of the canvas (and in the Skeleton tab). Clicking it automatically infers a skeleton from layer semantics and body proportions:

- Arms bind matching-side handwear; legs/feet bind matching-side legwear and footwear; tails and wings bind their matching layers (variant/toggle layers are bound too without disturbing joint placement).
- Tails are automatically split into a 3–4 segment flexible chain along the mesh centerline.
- **Delete Skeleton** at the top right of the tab removes it in one click (undoable); **Disable / Enable** at the bottom temporarily turns off the skeleton without losing bindings.

### Edit Skeleton Sub-Tools (`1`–`5`)

Five sub-tools appear below **Edit Skeleton** in the left toolbar and in the canvas context menu:

| Shortcut | Sub-Tool | Purpose |
| --- | --- | --- |
| `1` | **Edit** | Drag joint endpoints, Shift-click to add/remove selection, box-select, drag bone bodies to translate selection; click a mesh to bind it to the active bone |
| `2` | **New Bone** | Drag to create an independent custom bone (no auto-parent or auto-bind; length must be ≥ 4 screen pixels) |
| `3` | **Extrude** | Drag from the tip of the selected bone or click empty space to extend a chain of child bones |
| `4` | **Bind** | Select a target bone in the tree, then click, box-select, or toggle meshes in the **Tool Details** list to batch bind/unbind |
| `5` | **Weights** | Select a limb mesh and a bone on the same limb, then brush to add, subtract, replace, or smooth skinning weights (blue to orange) |

### Common Bone Operations

- **Transform & Structure ("Tool Details" panel)**: Select all, select chain, rotate/scale (optionally including descendants), duplicate, mirror (auto-matches opposite-side meshes; supports symmetric editing), subdivide (2–16 segments for limb bones), and merge (merges unbranched child bones). Built-in body/head bones cannot be subdivided or merged.
- **Parenting & Connection**: Rename bones or change/clear their parent in bone settings (cannot pick self or descendants). Checking **Connect to Parent Tip** translates the subtree to the parent bone's tip.
- **Flexible Chains & Straightening**: Checking **Flexible (Smooth Curve)** bends tails, fins, fingers, etc. along a smooth curve (branching at joints is supported). Clicking **Straighten Chain** straightens curved artwork along the bones and saves the original curve as a named pose (`<BoneName> drawn`); click **Restore Drawn Curve** anytime to revert.
- **Joint Settings & Weight Tools**: Select a bone to adjust **Joint Bandwidth** and **Min / Max Angle** (parameter range) at the bottom. The Weights sub-tool supports auto-normalize, weight cleanup, restore auto weights, and copy/mirror weights.
- **Parameter Sampling Settings**: After editing, adjust tolerance (default 1 px), minimum angle step (default 7.5°), per-mesh keyform limit (default 600), and **Joint Mesh Density** (default 16 segments) under **Skeleton Parameter Sampling**; settings are saved with the project.
- Each command or completed drag creates one undo step. Keep the current pose while adjusting a joint or painting weights.

In the PSD import wizard or Add Preset, enable **Create skeleton** with a modern or legacy preset. In Deform mode, hold Alt and drag a visible bone. An open animation clip uses the same handles in Object mode. Enable Auto Key to record changed parameters at the playhead. In the Weights tool, Shift-drag to paint a linear weight gradient.

---

## 3. Posing and IK

Switch to **Pose Skeleton** (`Shift+W`). The toolbar and context menu offer three control modes (`1`–`3`):

- **Auto (`1`)**: Dragging a bone body uses FK (rotates only that bone); dragging a bone tip or holding `Shift` while dragging uses IK (rotates the parent chain toward the pointer).
- **FK (`2`)**: Always rotates only the current bone.
- **IK (`3`)**: Always solves the bone chain. Configure chain length (1–32), iterations, pixel tolerance, and bend direction in **Tool Details**; click **Pin Selected Bone Tip** to keep the tip fixed while adjusting parent parameters (can be toggled and released).

Other useful tools:

- Posing only changes current parameter values — it never modifies meshes or creates history entries. **Reset Pose** zeros skeleton and pose parameters; **Show Skin Weights** can be toggled in the bottom-right display bar.
- **Named Pose Snapshots**: Save, apply, or delete named poses in **Tool Details**; in the Animation Editor, click **Insert Saved Pose** to stamp a snapshot at the playhead.
- **Export Note**: IK targets are authoring-only. Export preserves the solved parameter ranges and animated angles, not runtime IK constraints.

---

## 4. Skeleton Preset Motions and Pose Parameters

With a skeleton enabled, PSD2Live automatically provides pose parameters and preset motions matching the available limbs, tails, and wings.

- **Where to toggle**:
  - In modifier-stack projects (**Presets** panel), enable and adjust motions via **Add Preset** or the motion items in the stack;
  - In legacy projects (**Model Presets → Motions**), use the **Basic Motions** and **Skeleton Motions** master toggles.
- **Per-motion tuning**: In the **Animation** panel, toggle motions per row and expand advanced settings (amplitude, speed, count, breathing, tuck amount, etc.). Editing keyframes in the Animation Editor turns a motion into a manual override; **Restore Default** clears the override.
- **Physics coordination**: When physics is exported, tail segments from the second onward and wings are driven by physics, and preset idle motions automatically yield those bones to avoid conflict.

### Common Skeleton Preset Motions

| Motion | Condition | Characteristics |
| --- | --- | --- |
| **Idle** (12s loop) | Always | Natural breathing, subtle weight shift, staggered arm follow-through, gentle tail sway |
| **IdleCute** (12s loop) | Has leg bones | Cute idle (slightly inward knees + clasped hands), grouped under Idle |
| **TailSwing** (3s) | Bound tail | Back-and-forth tail wag |
| **Crouch** / **WeightShift** | Has leg bones | Crouch / weight shift (feet stay planted) |
| **Shy** / **HeadTilt** / **Cheer** / **Sway** | Leg bones or bound arms | Shy / head tilt / cheer jump / happy sway |
| **Wave** (2.8s) | Bound arms | Raises hand along an arc near the face and waves |
| **LegKick** (2.6s) | Bound legs | Shifts weight left and kicks right foot back |

---

## 5. Export and Structural Notes

- **Parameters & Deformation**: Limb bone parameters are measured in degrees (positive = outward swing). On Cubism 5.0+ targets, independent bone parameters automatically use blend shapes to drastically reduce keyform combinations; below 5.0 they fall back to standard parameter keyforms, and pose parameters on rotation deformers are skipped (with a warning on export).
- **Body & Leg Hierarchy**: The torso achieves smooth waist bending through a warp deformer at the end of the body chain; limbs, tails, and wings use nested rotation deformers; seam vertices of split meshes on the same limb are auto-welded with glue. See [Deformer and Parameter Specification](../spec/DEFORMER_AND_PARAMETER_SPEC.md) for overall body deformer rules.
- **Natural Joint Deformation**: Outer knees and elbows use built-in anatomical shape templates and automatically add extra mesh rows across the joint band for smooth silhouettes (meshes with manually edited topology are not auto-densified).

---

## 6. Limitations

- **Split combined left/right layers first**: Both legs or feet drawn on a single layer are not auto-bound. Run **Model → Check Separate Meshes Across Model…** to split left and right meshes before binding.
- **Manual-topology meshes are not auto-densified**: If you manually subdivided or placed points on a mesh, add enough vertices around joints manually.
- **Extreme bends & wide flexible regions**: Sharp bends beyond ~90° or very wide flexible regions (such as broad fins) may fold on the inner side; tighten joint limits, widen joint bandwidth, or split into branches/segments.
- **Weights after straightening**: Keep automatic weights on straightened flexible chains to avoid coordinate mismatch between hand-painted weights and the straightened/drawn poses.
- **Keep the source project**: Exported `.cmo3` / `.moc3` files do not retain skeleton semantics; keep your `.psd2live` project file for future skeleton edits.
