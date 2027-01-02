<!-- lang: en -->
> [中文](../../zh/guide/BEGINNER_GUIDE.md) · **English** · [한국어](../../ko/guide/BEGINNER_GUIDE.md) · [日本語](../../ja/guide/BEGINNER_GUIDE.md)

# Beginner Guide: From PSD to VTube Studio / Web Player

This guide walks a first-time user through the whole flow with PSD2Live: preparing a layered PSD, importing it, auto-generating a rig, checking the result, and exporting a model that loads in VTube Studio or the web player. It is written for people who have never used Live2D tooling before.

> [!TIP]
> If this is your first run, press `F1` inside the app to open Help and start the interactive tutorial. Use this page as the written companion.

## 1. What You Need

- A layered PSD in RGB, 8 bits, with a transparent background.
- Text, vectors, layer styles, and adjustment effects rasterized or merged into pixel layers.
- A character drawn mostly upright and front-facing.
- PSD2Live installed ([latest release](https://github.com/tsunehimatoi/psd2live/releases/latest)).

## 2. Prepare the PSD

Split and name layers so PSD2Live can recognize parts and sides. See [PSD Layer Spec](../spec/PSD_LAYER_SPEC.md) for the full table.

- Separate front hair and back hair; paint covered areas so no gaps show when parts move.
- Eye white, pupil, and upper eyelash each get their own layer.
- Draw the mouth at its widest open; split teeth and tongue if you want lip-sync detail.
- Split left and right parts into separate layers and put the side in the name (`eyelash-l`, `左睫毛`). Left/right refer to the character itself.
- Give body parts (neck, top, arms, legs) their own layers with overlap at joints.

Layer names in English, Chinese, Japanese, or Korean are all recognized. Unrecognized layers are not lost; add tags later in the **Layers** panel.

## 3. Import the PSD

1. Launch PSD2Live and click **Open** on the Start page (or drag the PSD into the window, or press `Ctrl+Shift+O`).
2. Walk through the wizard:
   - **Mode**: keep **Auto-Generate with Algorithms** for a first run.
   - **Split**: if left/right parts share one layer, check the split preview first.
   - **Mesh**: tune streamline mesh budgets if needed; defaults are fine to start.
   - **Bindings**: fix left/right conflicts and unclassified layers using the character's own left/right.
   - **Choose Preset**: keep **Stylized (Recommended)** and **Simulate Clothing**, **Preset Richness = Standard**. Wait for the preview to finish, then move the mouse over it.
   - **Face Style**: keep the preset, then click **Finish**.

## 4. Check the Result

1. Switch to the **Preview** workspace.
2. Open **Animation → Custom Motions** and click ▶ beside **Nod** or **Blink**.
3. If a motion is missing, check that the preset includes basic motions and verify part/side bindings.
4. Return to **Edit**, select a mesh, and drag **Opacity** in the **Inspector** to confirm edits work.
5. Press `Ctrl+S` to save the `.psd2live` project.

## 5. Export

- **VTube Studio**: choose **File → Export → Cubism runtime (.moc3)…** (`Ctrl+G`), pick an output folder, and click **Export**. Copy the entire output directory into VTube Studio's `Live2DModels` folder and load `.model3.json`.
- **Web player**: export the `web` target to get `index.html`, `p2l.js`, and the WASM runtime; open `index.html` in a browser.
- **Cubism Editor**: choose **File → Export → Cubism project (.cmo3)…** and place the accompanying `.can3` files next to it.

The completion dialog shows file count, folder, and any warnings. Check bindings on duplicate-name warnings and parts in Preview on pose-drift warnings.

## 6. Troubleshooting Checklist

- **PSD opens straight into Edit**: re-enable **Show import wizard when importing PSD** under **Settings → Hints**, then re-import.
- **Eyes do not blink**: check eye layer tags and sides; tune **Blink sag / corners / closed lash thickness** under **Model presets → Rig Values → Eyes**.
- **Mouth shapes look wrong**: tune **Mouth settings** and **Rig Values → Mouth**; see the in-app tutorial **Learn "AIUEO" Mouth Movements**.
- **Missing or wrong left/right**: use the character's own left/right in **Bindings**; split shared layers with **Model → Split Layers by Mesh…**.
- **Pose drift after export**: inspect affected parts in **Preview** before exporting; fix deformers/keyforms.
- **Exported model does not load**: keep `.model3.json`, `.moc3`, the texture folder, and linked motion/physics files together.
- **Need to redo a step**: the top step bar in the import wizard lets you review any step at any time.

## 7. Next Steps

- [User Guide](USER_GUIDE.md) for shortcuts and workspaces.
- [Canvas Editor](CANVAS_EDITOR.md) for deformation and mesh editing.
- [Simulation Tutorial](SIMULATION_TUTORIAL.md) for cloth and hair.
- [Export Targets](../spec/EXPORT_TARGETS.md) for format details and loss reports.

