<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/SWING.md) · **English** · [한국어](../../ko/guide/SWING.md) · [日本語](../../ja/guide/SWING.md)

# Swing Generation

[Documentation](../README.md) · [Presets (Modifier Stack)](MODIFIERS.md) · [Physics](PHYSICS.md) · [MCP Authoring](../agent/MCP_AUTHORING.md)

Swing Generation corresponds to Cubism Editor 5.1's Auto Swing Generation, automatically generating sway keyforms at `-1 / 0 / 1`, with extra capabilities:

- Select meshes directly (automatically wraps them in a fitted warp deformer);
- Enable both **Horizontal** and **Vertical** directions at the same time;
- **Bottom Parallel** mode (sway multiple hair strands side by side with a single deformer);
- Auto-generate matching **physics pendulums**, saved with the project and freely re-editable anytime.

---

## 1. How to Open

Entry points vary slightly by project type:

- **Modifier-stack projects (default for new PSDs)**:
  - Click **Add Preset** in the **Presets** panel to add a swing, or click **+ New → Create Swing for Selected…** in the Physics panel to jump to adding the modifier;
  - For an existing swing, right-click the object on the canvas or in the hierarchy and choose **Edit Swing…**, or click **Edit Swing** from the `⋯` menu of its group in the Physics panel.
- **Legacy non-modifier-stack projects**:
  - Right-click a mesh or warp deformer on the canvas (Object mode) or in the hierarchy and choose **Generate Swing…** (or **Edit Swing…** if one exists), or use **+ New → Create Swing for Selected…** in the Physics panel.

Entering swing editing switches the canvas to edit mode and shows the floating Swing panel at the bottom left (click the title to collapse, or click `↗` to float as a window / `↙` to dock back):

- Multi-selected targets share the same parameters and pendulum; select additional meshes in the hierarchy and click **Register Selected** to append them.
- While editing, canvas interaction is locked to swing handles; rotation deformers cannot be targeted.

---

## 2. Canvas Handles and Controls

The canvas draws three outlines of the swing rectangle — rest (dashed), `+1` pose (solid), and `-1` pose (faint) — plus the centerline, with the fulcrum edge bolded. All handles sit on the `+1` pose of the active direction:

| Handle | Position | Drag Effect |
| --- | --- | --- |
| Dot | Tip | Drag laterally for amplitude (cross the center to flip); drag along the axis for lift/droop (along-axis only in bounce mode) |
| Diamond | Centerline midpoint | Sets softness: less mid-section follow = stiffer root |
| Small squares | Two tip corners | Sets tip scale up/down; in bend mode also controls bottom parallelism |
| Crosshair dot | Fulcrum edge midpoint | Translates the entire swing rectangle (e.g., moving the fulcrum to the actual hair root) |
| Hollow circle | Rest centerline extension | Rotates the swing rectangle around the fulcrum midpoint (axis tilt ±75°, snaps near 0°) |
| Hollow squares | Midpoints of the other three edges | Click to make that edge the fulcrum (resets axis tilt and translation) |

Click **Preview Swing** to loop `-1` to `1`; click **Generate** / **Apply** (or press `Enter`) to commit one history step; click **Cancel** (or `Esc`) to discard.

---

## 3. Directions, Fulcrum, and Bottom Parallel

### Direction and Fulcrum Combinations

| Swing Direction | Fulcrum | Deformation | Typical Use |
| --- | --- | --- | --- |
| Horizontal | Top / Bottom | Arc bend (preserves centerline length) | Hair strands, ribbons, tails |
| Vertical | Left / Right | Arc bend | Horizontal ornaments, side ribbons |
| Vertical | Top / Bottom | Squash & stretch bounce (preserves volume) | Earrings, fluffy hair tips, chest |
| Horizontal | Left / Right | Squash & stretch bounce | Rarely used |

- **Auto fulcrum**: Tall objects default to the top edge; wide objects pick the side closer to the body centerline.
- **Rotation and offset**: Useful for slanted side hair or parts whose root is not on the edge. Axis tilt (±75°) and offset (±1 relative to rectangle size) are shared by both horizontal and vertical directions; click **Reset** in the panel anytime.
- **Both Horizontal and Vertical enabled**: With the same fulcrum, one bends and the other bounces. Generation applies bounce first and bend second for clean combined poses; when both are active, an **Edit** switcher appears in the panel.

### Bottom Parallel (Multi-Strand Hair)

When multiple hair strands share one deformer, **Parallel** controls whether cross-sections rotate with the centerline:

- **0**: The whole block rotates like a rigid board (best for single strands or ornaments).
- **1**: The tip edge stays horizontal while columns shift side by side (best for multiple hair strands swaying together; hair preset defaults to `0.7`, accessories to `0`).

---

## 4. Panel Settings and Parameter Naming

| Setting | Description |
| --- | --- |
| Amplitude | Tip travel at `±1` (as a fraction of fulcrum-to-tip length) |
| Lift / Droop | Extra upward (positive) or downward (negative) shift of the tip when bending |
| Softness | `0` = uniform bend along the length; `1` = stiff root, mostly tip sways |
| Scale | Widens or narrows near the tip at `±1` |
| Parallel | `0` = whole-block rotation; `1` = tip stays horizontal and sways in parallel |
| Segments | 1–3 segments per direction, one parameter each, paired with multi-segment pendulums for staggered lag |
| Auto Estimate | Estimates initial shape and pendulum length from **Hair / Accessory / Cloth** presets |

Missing parameters are created automatically (range `-1..1`) as `ParamSwing<id>`, with `_X` / `_Y` for dual directions and `_1`, `_2`, ... for multiple segments. When choosing an existing parameter, keys are placed at its min, default, and max values.

---

## 5. Physics Pendulums

Checking **Generate Physics Pendulum for This Swing** automatically creates and exports a physics group (`PhysicsSwing_<id>`, or `_X` / `_Y` for dual directions):

- **Horizontal**: Takes Head and Body Angle X (Position X) and Angle Z (Angle) as inputs.
- **Vertical**: Feeds Head and Body Angle Y as lateral excitation, then drives the vertical shape from the pendulum angle.
- **Segments**: Segment `k`'s parameter reads the output of pendulum segment `k`.

Generated pendulums appear in the [Physics panel](PHYSICS.md):

- In legacy projects, editing the pendulum directly in the Physics panel takes precedence (the Swing panel notes this, and **Restore Generated** is available in the Physics panel).
- In modifier-stack projects, adjust the physics parameters directly inside that swing modifier in the **Presets** panel.

---

## 6. Generator Behavior and Baking In

Swing is a parametric generator: on every model rebuild it preserves the target's other key axes and layers the swing axes on top:

- **Manual edit preservation**: Hand-tweaking swing keyforms on the canvas is recorded as a generated override and preserved across rebuilds via three-way merge instead of being silently discarded.
- **Bake into regular keyforms**: To detach completely from the generator, click the bottom button in the panel — **Apply Up to Here** in modifier-stack projects (or apply the modifier in **Presets**), or **Bake to Keys** in legacy projects. Current shapes and physics pendulums are preserved.
- **Delete**: Removes the generated axes along with auto-created parameters.

---

## 7. MCP Quick Reference

Payloads go inside `{"request": {...}}` with `project_id`, `state`, and `request_id` (see [MCP Authoring](../agent/MCP_AUTHORING.md)):

- **Persistent edits**: `swing_put` (create/replace; use top-level `kind`/`segments`/shape fields for single direction or `motions` array for dual directions; top-level `fulcrum`/`tilt`/`offset_along`/`offset_across`/`preset`/`physics_enabled`), `swing_delete` (`bake=true` bakes in).
- **Isolated audition session** (no document changes until commit): `swing_preview` (`begin`/`update`/`kinds`/`segments`/`preset`/`physics`/`select`/`handle`/`play`/`cancel`), `swing_preview_get`, `swing_preview_render`, `swing_preview_commit`.
- **Inspection**: `workspace_inspect` with `scope=swings`.
