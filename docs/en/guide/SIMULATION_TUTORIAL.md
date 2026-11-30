<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/SIMULATION_TUTORIAL.md) · **English** · [한국어](../../ko/guide/SIMULATION_TUTORIAL.md) · [日本語](../../ja/guide/SIMULATION_TUTORIAL.md)

# Simulation Illustrated Tutorial: Natural Hair and Clothing Sway

[Documentation](../README.md) · [Presets (Modifier Stack)](MODIFIERS.md) · [Simulation and Baking](SIMULATION.md) · [Canvas Editing](CANVAS_EDITOR.md) · [Quick Reference](USER_GUIDE.md)

Hair, skirts, and loose clothing gain natural follow-through, lag, and bounce through simulation. Using front hair as an example, this tutorial walks through the full tuning loop:

**Enable Simulation → Inspect Pin Weights → Refine with Weight Brush → Check Reference Simulation → Re-Bake → Verify Export Result**

---

## Goal Preview

Auto-generated pin regions don't always fit every illustration perfectly. Here, we want hair roots to stay locked to the head while freeing the lower side locks for more natural sway.

![Front hair simulation before and after: left is before, right is after](../../imgs/simulation-tutorial/preview-comparison.webp)

*Left: before editing; right: after editing. Always check dynamic sway by dragging parameters or playing a motion.*

Before starting, keep the two preview modes in mind:

- **Reference Simulation**: Live physics computed inside the editor for tuning weights and materials — **not exported**.
- **Export Result**: Plays the baked keyforms and pendulums — **matches the exported model**. After any weight or material edit, you must re-bake to update the export result.

---

## 1. Enable Simulation in the "Presets" Panel

Open a rigged PSD project and go to the **Presets** panel (shown by default for new PSD projects):

- **Enable full simulation at once**: Click **Switch Preset** at the top, set **Simulation Mode** to **Simulate All** (clothing + front/back hair), and apply.
- **Add front hair / back hair / clothing individually**: Click **Add Preset** at the top, pick Front Hair or Back Hair under Hair (or Clothing under Clothing), and confirm to auto-generate pin weights and run the first bake.
- You can also select target meshes in the **Simulation** panel and click **New → Hair / Cloth** to create a body manually.

> [!NOTE]
> The two reference screenshots below show the legacy **Model Presets** panel (still used by older projects not converted to the modifier stack: switch the Front/Back Hair dropdowns to **Simulation** and check **Clothing** under **Physics & Simulation**). For new projects, use the **Presets** panel entry above; all subsequent steps in the **Simulation** panel are identical.

![Legacy Model Presets Physics & Simulation group and hair motion dropdown](../../imgs/simulation-tutorial/model-presets.webp)

![Legacy Clothing preset listing top/skirt looseness and fitted parts](../../imgs/simulation-tutorial/clothing-report.webp)

The preset automatically generates pin weights at hair roots or fitted clothing areas. Check the default behavior first before deciding whether to paint adjustments.

---

## 2. Select the Body and Inspect Pin Weights

1. Open the **Simulation** panel and select the front hair body in the **Bodies** list (the left checkbox toggles it on/off).
2. Turn on the top preview switch so the label reads **Reference Simulation**, then turn the head and tilt the body in the Parameters panel to watch the default sway.
3. Select the corresponding front hair mesh, switch the canvas mode at the top left to **Simulate**, and choose **Weight Brush → Pin** in the left toolbar (or expand **Vertex Weight Groups** in the Simulation panel and click **Paint** on the Pin row).

![Pin weight group in Simulate mode: hair roots in red, tips in blue](../../imgs/simulation-tutorial/pin-weights.webp)

| Color | Pin Weight | Meaning |
| --- | --- | --- |
| Red | Near 1 | Firmly follows the base rig (good for roots and waist seams) |
| Green / Yellow | Mid-range | Semi-pinned transition zone |
| Blue | Near 0 | Free to simulate (good for tips and hems) |

---

## 3. Refine the Pin Region with the Weight Brush

Use the tool options bar at the bottom left of the canvas (or the canvas context menu) to set the brush mode along with **Radius, Strength, and Hardness**:

![Weight brush context menu: radius, hardness, strength, plus Add, Subtract, Set, and Smooth](../../imgs/simulation-tutorial/weight-brush.webp)

| Mode | When to Use |
| --- | --- |
| **Add** | Reinforce roots or seams to prevent slipping |
| **Subtract** | Loosen over-pinned areas to widen the swaying region |
| **Set** | Smoothly pull weights toward the current Strength value |
| **Smooth** | Soften sharp weight transitions between neighboring vertices |

**Tips**:

- If a strand barely moves, use **Subtract** just below the root while keeping the root itself firmly attached;
- If the seam detaches, use **Add** to reinforce root weights;
- Use a small radius for edges and low hardness for transitions; for a clean one-way fade, use **Weight Gradient**.

---

## 4. Check Weight Distribution and Reference Simulation

An ideal distribution flows smoothly: **stable attachment (red) → continuous transition (yellow/green) → free tips (blue)**.

![Adjusted front hair pin weights forming a smooth gradient from roots to free tips](../../imgs/simulation-tutorial/weights-adjusted.webp)

Switch back to **Preview** mode with **Reference Simulation** still enabled. Test both slow head turns and quick flick-and-stops to check follow-through, whip, and rebound. To fine-tune the feel, adjust one **Material** property at a time in the Simulation panel (or in the matching simulation modifier under **Presets**):

| Property | Purpose |
| --- | --- |
| Bend | Controls how easily strands bend |
| Damping | Controls how quickly motion stops; higher settles faster |
| Shape Retention | Controls how strongly strands spring back to the drawn shape |
| Stretch | Preserves strand length; usually near `1` for hair |

For full material presets, obstacles, and grain direction, see [Simulation and Baking](SIMULATION.md).

---

## 5. Re-Bake

After changing weights or materials, the body is marked **Outdated** (export still uses the old bake). Select the body in the **Simulation** panel, expand **Bake**, and click **Re-Bake** (or **Bake All** at the top to update multiple bodies at once).

![Outdated front hair body in Simulation panel with Re-Bake button highlighted](../../imgs/simulation-tutorial/rebake.webp)

For a first pass, keep the defaults: **2 Modes, 5 Key Points, ×1.3 Exaggeration**. Progress appears in the bottom status bar while baking (cancelable anytime). **Auto Bake** is off by default so you can finish all weight edits before baking once.

![Bake progress bar in the bottom status bar](../../imgs/simulation-tutorial/bake-progress.webp)

Once finished, the body's indicator turns green.

---

## 6. Switch Back to Export Result and Save

Turn off the preview switch at the top of the Simulation panel to return to **Export Result**, then test head turns, tilts, sudden stops, and vertical motion:

- For a closer check, expand **Compare** on the body to use **Overlay**, **Side by Side** dual-canvas playback, or click **Check** to inspect amplitude, lag, and settling metrics.
- Once satisfied, press `Ctrl+S` to save the `.psd2live` project before exporting.

---

## Troubleshooting

| Symptom | What to Check |
| --- | --- |
| Front hair body is missing from the list | Confirm Front Hair simulation was added in **Presets**, or select the mesh in **Simulation** and click **New → Hair** |
| Weight colors do not appear on canvas | Confirm the target mesh is selected and the canvas is in **Simulate** mode with the **Pin** weight group active |
| Roots detach or hair barely moves | Too little or too much pin weight: lock the root seam first, then gradually free the mid-section and tips |
| Reference simulation moves but export didn't change | The body is not baked or is **Outdated** — click **Re-Bake** to update |
| Baked result differs noticeably from reference | Check quality warnings in the Bake section, then increase Modes or Key Points and re-bake |
