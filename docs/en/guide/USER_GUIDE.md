<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/USER_GUIDE.md) · **English** · [한국어](../../ko/guide/USER_GUIDE.md) · [日本語](../../ja/guide/USER_GUIDE.md)

# Quick Reference

[Documentation](../README.md) · [PSD Layer Spec](../spec/PSD_LAYER_SPEC.md) · [Canvas Editing](CANVAS_EDITOR.md) · [Development and CLI](DEVELOPMENT.md)

> [!TIP]
> If this is your first time, press `F1` inside the app to open Help and start the interactive tutorial under **Workflow** (18 lessons for beginners / 13 lessons for Cubism users). Use this page for quick lookups and shortcuts.

---

## 1. First Run: PSD to Export

Use your own layered PSD, or [download the TML example ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip) and extract it. Start with `tml/psd-input/tml.psd`; `moc3-cmo3-output` in the ZIP is the reference output.

1. On **Start**, click **Open** to select a layered PSD (or drag the PSD into the window, or press `Ctrl+Shift+O`). Walk through the wizard steps (the app may jump straight to **Choose Preset**; the top step bar lets you review any step at any time):
   - **Mode**: Choose **Auto-Generate with Algorithms** or **Manual Rigging (No Presets)**.
   - **Split**: If left and right parts share one layer, check the split preview first. Layers already separated by part can stay single-layer. On the canvases of **Split**, **Mesh**, and **Bindings**, scroll to zoom and drag with the left or middle button to pan; after a click on the canvas, `F` frames the selected layer and `Home` shows everything again.
   - **Mesh**: Search and focus individual layers via live cropped thumbnails on the left, and tune adaptive streamline mesh spine/fill budgets and contour guard bands on the right.
   - **Bindings**: Prioritize left/right conflicts and unclassified layers that should move. Every layer has a cropped thumbnail, and selecting an item draws it over the dimmed artwork on the canvas (**Isolate** hides the other layers, **Show All** restores them; click an empty area or the selected item again to deselect); adjust **Part** or **Side** using the character's own left/right. Keep decorative layers as needed.
   - **Choose Preset**: For a first run, keep **Stylized (Recommended)** and **Simulate Clothing**, and set **Preset Richness** to **Standard**. Wait for "Preparing preview…" to finish, then move the mouse over the preview to test motion.
   - **Face Style**: Keep the preset style, or test head-turn options and click **Use This Style**. Click **Finish** at the bottom to create the project.
2. Once created, switch to the **Preview** workspace on the left, open **Animation → Custom Motions** on the right, and click ▶ beside **Nod** or **Blink** to inspect the parts. If **Preview** isn't listed, click **New Workspace** and pick **Preview**. If a motion is missing, check whether the preset includes basic motions and verify the PSD's part/side bindings.
3. Return to **Edit**, select an easily visible mesh on the canvas or in **Hierarchy**, and drag the **Opacity** slider in the **Inspector**. With TML, try `headwear-l` on the right side of the canvas, lower it from 100% to ~60%, and note the value. Press `Ctrl+Z` to undo if you are only testing.
4. Press `Ctrl+S` and choose a folder and project name on first save. Wait until the status bar shows **Project saved**, then reopen the same `.psd2live` via **File → Open Project** (`Ctrl+O`) and verify the mesh's value.
5. Press `Ctrl+G` (or choose **File → Export → Runtime → Cubism runtime (.moc3)…**) to open **Export Cubism runtime (.moc3)**, choose an output folder, and click **Export**; to export `.cmo3`, choose **File → Export → Cubism project (.cmo3)…**. The completion dialog shows file count, folder, and any warnings (check bindings on duplicate names; inspect parts in Preview on pose drift warnings). To continue editing in Cubism Editor, open the exported `.cmo3` and place the accompanying `.can3` files in the same folder. To play the model, keep `.model3.json`, `.moc3`, the texture folder, and linked motion/physics files together and load `.model3.json` in your target player. To quickly share or inspect motion, use **File → Export → Image → GIF…** with the same motion; GIF verifies playback, while final Live2D delivery should still be tested in the target player.

If a PSD opens straight into Edit, re-enable **Show import wizard when importing PSD** under **Settings → Hints** and re-import. Use `Ctrl+O` to reopen your `.psd2live` project. See [Export Targets](../spec/EXPORT_TARGETS.md) for format details and loss reports.

> **Importing an existing Cubism model**:
> - **File → New → New Project from CMO3…**: Clears the current model and imports solely from the CMO3.
> - **Model → Replace Current Model with CMO3…**: Replaces objects matching by ID, adds new ones, and keeps existing objects not present in the file.
> - Neither option auto-generates presets; imported parameters, keyforms, deformers, textures, and physics save with the project.

---

## 2. Save Status and Recovery

Finish any active typing or dragging, then press `Ctrl+S` to save. The bottom status bar shows the current save state:

| Status Bar Text | Meaning & Action |
| --- | --- |
| Editing draft | Typing or dragging is in progress, or a draft is committing; finish the edit first |
| Changes committed in memory | Changes are in the project, but the recovery copy hasn't finished writing; still save the project |
| Saving recovery copy… | Writing the local copy used for crash recovery |
| Recovery saved · Project unsaved | Recovery copy is written; press `Ctrl+S` to save to the `.psd2live` file |
| Recovery save failed · Retry | Click to retry writing the recovery copy (hover for error); adds no history |
| Saving project… | Writing the project file; wait for completion |
| Project save failed | Hover for error, resolve it, then save again or Save As |
| Project saved | Current changes are saved to the `.psd2live` file |

> Recovery copies are only for crash recovery; always save a `.psd2live` project file for backups, sharing, or working across devices. For part sub-settings, see [Presets (Modifier Stack)](MODIFIERS.md#part-sub-features-and-linked-physics).

### Upgrading Legacy Projects (v3 Format) and History Maintenance

- **Upgrade legacy projects**: Opening a legacy `.psd2live` project displays the **Upgrade Legacy Project to v3** dialog. You can choose **Convert to v3 Now** (either **Keep backup of old project** by default, or **Clean up old file after conversion and verification succeed**) or click **Open in Compatibility Mode** to browse and edit without modifying the legacy file on disk.
- **Project storage and history maintenance**: Lightweight milestone saving is enabled by default to keep project archives compact; open the dockable **Project Storage** panel from the **Window** menu to inspect space used by embedded plugins, textures, rig objects, and content chunks and clear caches or reclaim unused data in one click. Open **Settings → Project & History** to configure full-history vs. milestone saving, compaction reminder thresholds, hot-zone retention steps, and reflog retention days, or run **Repack**, **Prune Branches**, **Squash Cold**, and **Save Shallow Copy** manually. Reminders appear as a non-blocking strip above the status bar and never discard history without confirmation.

---

## 3. App Pages and Menus

The left rail lists **Start** and your workspaces. Open **Help** and **Settings** from Start, or press `F1` / click the top-right gear icon. Layouts are stored in local preferences; panels can be dragged to dock, stack, or float, and restored or reset via the **Window** menu.

### Start Page
Shown automatically on launch (collapses once a project is open; reopen via **File → Start Page**). Navigate categories with `↑` / `↓` and trigger the primary button with `Enter`:

- **Generate from PSD**: Click **Import PSD…** or drop a PSD to enter the import wizard and pick a preset. Click a recent PSD to preview; double-click to start the wizard. After creation, you can also run **Model → Check Separate Meshes Across Model…** or check an individual layer from its context menu.
- **Layered Import**: Preview canvas proportions on the left, pick a common size or enter custom dimensions on the right, then arrange assets before generating (see [Materials and Layered Import](LAYOUT.md)).
- **CMO3 Import**: Create a new project or replace the current model.
- **Recent**: Search and filter recent projects and PSDs in grid or list view; double-click to open.
- **What's New**: Browse release notes by version and jump straight to related interactive tutorials.

### Title Bar Menus
- **File**: New, Open, Save, Export, and Open Folder (Project / Source / Output / App Data).
- **View**: Canvas, UI scale, guides, and workspace controls; the **Window** menu at the top right of a workspace toggles panels or **Reset Layout**.
- **Model**: Whole-model actions (Re-analyze PSD, Replace with CMO3, Check Separate Meshes, Update Generated Results).
- **Help**: Open Help and online links (GitHub, Docs, Examples, Releases, Issues).
- **Right Controls**: Sidebar toggle, language, light/dark theme, and **Settings** (gear).

### Help Page (`F1`)
Press `F1` again to return to your workspace. Includes **Manual**, **Tutorial**, examples, community links, third-party licenses, and About:
- Manual and Tutorial follow Cubism Editor's structure, with color badges marking **Same** / **Different Workflow** / **Exclusive** / **Not Implemented** (grayed out).
- **MCP & Tools** at the end of the Manual lists live MCP operations and fields from the running service.
- Layer rules are under **Manual → Asset Splitting / PSD Authoring → PSD Creation Notes**; shortcuts are under **Manual → Editing → Shortcut List**.

### Settings Page (`Ctrl+,`)
Covers Scale & Display, Theme, Language, Display, Graphics, Hints, Shortcuts, Files & Data, Asset Bridge, Project & History, Algorithm Plugins, and MCP. Most changes apply immediately (MCP requires **Apply & Restart**); preferences are stored as UTF-8 JSON in `~/.psd2live/preferences.json` (portable builds also support placing `preferences.json` beside the executable):
- **Display**: Windowed / Maximized / Fullscreen (`F11`).
- **Graphics & Performance**: Quality presets (Low / Medium / High / Ultra), render path (Native GPU Backend / GPU Window + Software Canvas / Full Software), GPU selection, VSync, anti-aliasing, texture filtering, performance overlay, and one-click local Cubism SDK installation. If the canvas renders abnormally, try **GPU Window, Software Canvas** first.
- **Files & Data**: Manage CLI launchers (`p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` registration on `PATH`), user-managed FFmpeg (detect / one-click download & install / remove), and inspect/clear error logs, caches, crash-recovery leftovers, and recent files.
- **Asset Bridge**: Configure the local NCNN upscaling engine and external image services (such as ComfyUI or cloud APIs), working alongside **Texture Enhance** (`Ctrl+U`) for alpha-preserving upscaling with side-by-side comparison and undo.

---

## 4. Workspaces and the Texture Workspace

Click **New Workspace** on the left to choose from 9 presets plus a blank layout:

![New Workspace menu](../../imgs/workspace-presets.webp)

| Preset | Purpose |
| --- | --- |
| Edit | Single edit canvas for deformers, keyforms, and skeleton with full property panels |
| Mesh | Hierarchy, edit canvas, and Mesh panel focused on mesh topology |
| Rig | Edit canvas and live Preview side by side with Parameters always visible |
| Animation | Motion list, Preview canvas, and Animation Editor |
| Preview | Large preview canvas with only the motion list |
| Physics | Preview canvas with Parameters and Physics panels for live tuning |
| Texture | Atlas pages, edit canvas, and Texture panel for tile packing and texel density |
| Assets | Material browser on the left, Object-mode edit canvas in the center, Hierarchy and tagged layer table on the right for layered import |
| History | History tree and operation list only, for browsing and switching branches |
| Blank | Empty dock area; add panels from the **Window** menu |

### Texture Workspace Highlights
Each layer has three sizes: **Canvas Rect** (canvas units), **Own Raster Pixels**, and **Atlas Tile Pixels**.

- **Atlas View (Left)**:
  - Zoom/pan matches the edit canvas (wheel zoom, middle-drag or `Space` + drag to pan, `F` frame, `Home`/`0` fit, `Ctrl+A` select all).
  - Dragging tiles, scaling density from corners, or rotating with outer handles enters an **Adjustment Session** (preview only, no model rebuild). Use the top session bar to undo/redo/discard, and click **Apply** (or `Enter`) to commit as one history step.
  - Tiles overlapping another tile's mesh or extending outside the page turn red and cannot be applied.
  - The top-left floating bar provides **Pack** (by mesh shape / rectangle, all / selected), **Auto Pack** (MaxRects) toggle, and page selector; top right configures budget (page size 1024–16384, page count, padding); bottom right toggles the **Density Heatmap** (blue < 1, green ≈ 1, orange > 1).
- **Texture Panel (Right)**:
  - Displays the three-cell **Canvas → Source → Atlas** dimensions and effective density.
  - Adjust **Texel Density** (`1/64`–`16`), **Lock Size**, **Rotation**, **Replace Image…** (optionally rebuild mesh), and **Texture Upscaling…**.
- **Original Pixels Preview**: Enabling **Original Pixels** in the edit canvas's bottom-right display bar samples each layer's raw raster directly to compare sharpness against the packed atlas (export and Preview canvas always use atlas pixels).
- See [MCP Authoring](../agent/MCP_AUTHORING.md) for matching agent operations.

---

## 5. Interactive Tutorial Index (20 Topics)

The beginner path covers the 18 lessons below; the Cubism-experienced path starts with a terminology map and skips introductory lessons.

| # | Topic | Key Points |
| --- | --- | --- |
| 1 | Basic Workflow | Import a layered PSD, inspect preview and presets, then export |
| 2 | Workspace Tour | Collaborate across Edit / Preview / History; each canvas keeps its own camera and toggles |
| 3 | Hierarchy & Mode Bar | Select, search, reparent; drag transparent images in as layers |
| 4 | Variants | None / Toggle variant (single parameter on/off) / Switch variant (one of many) |
| 5 | Assets & Placement | Import and arrange assets, tag parts, then generate (see [Materials and Layered Import](LAYOUT.md)) |
| 6 | Parameters & Keyforms | Drag sliders or XY pads, right-click dots to snap; set parameter values before editing keyforms |
| 7 | Object Mode | Box-select, lasso, and synced tree/canvas lookup without changing geometry |
| 8 | Creating Deformers | Select target → add parent/child deformer → preview placement → confirm |
| 9 | Deform Mode | Adjust control points, transform, or brush; switch Warp vertices/Bezier with `1`/`2` |
| 10 | Edit Mode | Edit mesh topology (subdivide, connect, place points, delete) and re-check poses |
| 11 | Paint Mode | Brush, eraser, fill, etc. to edit pixels; independent session undo, apply or discard |
| 12 | Inspector | Edit name, part, masks, draw order, opacity, and colors |
| 13 | Tool Options | Bottom-left options bar for radius, hardness, strength; **Tool Details** for advanced settings |
| 14 | Skeleton Rigging & Editing | Create/mirror bones, bind meshes, pose with FK/IK, paint weights, and bake to export |
| 15 | Animation & Motion Editor | Tune generated motions; edit tracks, keyframes, and Bezier easing on the timeline |
| 16 | Physics Canvas Tuning | Configure inputs, pendulums, and outputs; calibrate scale from measured peaks |
| 17 | Cloth & Hair Simulation | Create simulations, paint pin/stiffness weights, and bake into parameters and pendulums |
| 18 | Projects & History | Save `.psd2live`, search/checkout branches; use **Update Generated Results** to merge upgrades |

---

## 6. Commonly Confused Concepts

- **Save vs. Export**: Saving (`.psd2live`) keeps the full project and branching history; exporting produces models for target apps. `.psd2live.json` is only a diagnostic report. When exporting CMO3, motions are saved alongside as `.can3` and must be opened together from the same folder.
- **Keyforms vs. Keyframes**: Keyforms belong to parameter rigging and interpolate deformation between parameter keys; keyframes live on the animation timeline and record parameter values over time.
- **Deform vs. Edit**: Deform changes shape; Edit changes mesh topology; Paint modifies pixels in a separate session.
- **Visibility vs. Variants**: Temporary solo/static visibility in the tree is for editing inspection; use variants or opacity keyforms to switch with parameters.
- **Depth Split**: When a collar wraps around a neck, right-click the collar and choose **Depth Split…** (see [Depth Split Illustrated Tutorial](DEPTH_SPLIT.md)). For hair and clothing simulation, see [Simulation Illustrated Tutorial](SIMULATION_TUTORIAL.md).

---

## 7. Generated Results and Legacy Project Upgrades

- **Rig Modules**: New projects generate rigs by part (eyes, brows, mouth, head, hair, body, clothing, expressions, motions), each built from a base algorithm plus toggleable modules. Under **Model Presets › Parts & Modules**, adjust quickly by Lite / Standard / Full or parameter budget. Stylized facial features can be adjusted on canvas with the **Feature Points** tool (`Shift+Y`; see [Canvas Editing](CANVAS_EDITOR.md#feature-points)).
- **Legacy Split Records**: Old split results bake into regular meshes on first edit while keeping existing changes; new splits participate directly in place during generation, so face or skeleton edits update split parts together.
- **Update Generated Results**: **Model → Update Generated Results** upgrades unmodified portions to newer generator output while preserving manual edits via three-way merge; **Model → Preview Generated Result Update** previews change counts without modifying the project.

---

## 8. Common Shortcuts (Default Photoshop Style)

Switch to Blender / Cubism presets or customize bindings in **Settings** (supports modifier + wheel and mouse side buttons).

| Action | Default Shortcut |
| --- | --- |
| Open Project / Import PSD | `Ctrl+O` / `Ctrl+Shift+O` |
| Save / Save As | `Ctrl+S` / `Ctrl+Shift+S` |
| Undo / Redo | `Ctrl+Z` / `Ctrl+Shift+Z` or `Ctrl+Y` |
| Export Model / Export PSD | `Ctrl+G` / `Ctrl+Shift+E` |
| Re-analyze PSD / Texture Upscaling | `Ctrl+R` / `Ctrl+U` |
| Help / Settings / Fullscreen | `F1` / `Ctrl+,` / `F11` |
| Zoom / Pan Canvas | Wheel / Middle-drag (or `Space` + Left-drag) |
| Scrub-Zoom Canvas | `Ctrl+MouseMiddle` vertical drag |
| Adjust Brush Size·Hardness / Opacity·Angle | `Alt+MouseRight` / `Alt+Shift+MouseRight` drag |
| Rotate Brush | `Alt+WheelUp` / `Alt+WheelDown` (add `Shift` for 45° steps) |
| Frame Selected / Reset Camera | `F` / `Home` or `0` |
| Brush Size / Hardness / Opacity | `[` `]` / `Shift+[` `Shift+]` / `Alt+Shift+[` `Alt+Shift+]` |
| Mode or Tool Items 1–5 | `1`–`5` |
| Paint: Selection / Gradient / Blur / Free Transform | `Alt+L` / `Alt+G` / `Alt+J` / `Alt+T` (`T` in Paint mode for Free Transform) |
| Paint: Select All / Deselect / Invert / Fill / Clear | `Ctrl+A` / `Ctrl+D` / `Ctrl+I` / `Alt+Backspace` / `Del` |
| Paint: Swap·Default Colors / Lock Alpha / Straight Line | `X` / `Alt+D` · `/` · `Shift` + click |
| Temporary Select / Quick Preview | Hold `Z` / Backtick `` ` `` |
| Toggle Object Mode / Previous Mode | `Tab` |
| Confirm / Cancel Current Action | `Enter` / `Esc` |
| Timeline: Play / Insert Keyframe / Step Frame | `Space` / `K` / `Left` `Right` |

---

## 9. Checks and Troubleshooting

| Symptom | Check First |
| --- | --- |
| Part moves wrongly or not at all | [PSD Layer Spec](../spec/PSD_LAYER_SPEC.md) and type, side, mask, and parent in the Layers table |
| Static pose looks fine, clipping in motion | Play full motion trajectories in the Animation or Physics panel |
| A panel disappeared | Panel toggles in the **Window** menu, or **Reset Layout** |
| Model not visible on canvas | Frame canvas (`F` / `Home`), then check layer visibility |
| Export fails or warns of downgrade | Log panel, export report `.psd2live.json`, and target format version |

---

Related: [Canvas Editing](CANVAS_EDITOR.md) · [Materials and Layered Import](LAYOUT.md) · [Skeleton and Posing](SKELETON.md) · [Physics](PHYSICS.md) · [Simulation and Baking](SIMULATION.md) · [Cubism SDK Setup](EXTERNAL_SDK_SETUP.md) · [MCP Authoring](../agent/MCP_AUTHORING.md) · [Development and CLI](DEVELOPMENT.md)

Maintained against: [InteractiveTutorial.kt](../../../src/main/kotlin/io/github/psd2live/ui/tutorial/InteractiveTutorial.kt) · [ShortcutRegistry.kt](../../../src/main/kotlin/io/github/psd2live/ui/state/prefs/ShortcutRegistry.kt) · [Messages.properties](../../../modules/app-core/src/main/resources/i18n/Messages.properties)
