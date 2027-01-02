<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CANVAS_EDITOR.md) · **English** · [한국어](../../ko/guide/CANVAS_EDITOR.md) · [日本語](../../ja/guide/CANVAS_EDITOR.md)

# Canvas Editor Quick Reference

[Documentation](../README.md) · [User Guide](USER_GUIDE.md) · [Depth Split Tutorial](DEPTH_SPLIT.md) · [Deform Paths](DEFORM_PATHS.md)

Corresponds to lessons 3 and 6–12 of the in-app beginner track. This page organizes canvas editing rules by topic; for exact button locations and current shortcuts, check **Tutorial** in the Help page.

## Choose a Mode First, Then a Tool

The mode menu at the top-left of the canvas (similar to Blender's mode dropdown) lists every mode. While the menu is open, press `1`–`7` to pick directly, use arrow keys to move, and `Enter` to confirm. **Preview** lives in this same menu and works like the old title-bar Preview toggle; picking any other mode on a preview canvas returns to editing.

| Mode | Edits | Common Tools |
| --- | --- | --- |
| Object | Object selection | Click, box, lasso; synced with hierarchy tree; Internal Form handles; toolbar **Create** |
| Deform | Base shape or active parameter keyform | Vertex / edge / face selection, transform, push/pull, smooth, inflate, path control points |
| Edit | Mesh topology & path binding | Vertex / edge / face selection, Plot (Point / Line), connect, merge, subdivide, delete edge, retriangulate, delete, Glue (when two meshes are selected) |
| Simulation | Vertex weight groups read by simulation (app-only) | Weight brush, weight gradient, with group type selectors underneath (Pinned, Stiffness, etc.); mode bar creates Cloth / Hair and toggles reference simulation (not exported) |
| Skeleton | Armature | Pose, Bone Edit; switching to Pose or leaving the mode commits bone edits |
| Paint | Layer pixels | Brush, pencil, eraser, blur, fill, gradient, eyedropper, shapes, selection |
| Preview | Read-only | Playback, mouse tracking, physics, FPS |

Like Edit mode, Simulation mode operates on all selected meshes at once and always renders the active weight group in Blender weight colors (blue 0 → green → yellow → red 1). The weight brush ring is colored by operation (white add, red subtract, accent set, cyan smooth); hovering marks affected vertices and displays the nearest vertex's weight next to the cursor. `Alt` + right-drag adjusts radius/hardness with a live falloff preview. Weight gradient drags from full weight to fade-out. Simulations run only inside the editor—bake them in the Simulation panel before exporting (see [Simulation & Baking](SIMULATION.md)).

Settings for the active tool are split across four places by role:

| Location | Contents |
| --- | --- |
| Left toolbar | Tools for the current mode, one per row, grouped by separators. In Object mode, the last group creates Warp, Rotation, and Deform Paths. Variants of the active tool (brush tip, paint shape, selection mode, Glue and Skeleton sub-tools, weight group types) expand below the tool and can also be picked with `1`–`5` |
| Mode bar (top of canvas) | Next to the mode menu: controls that affect how the canvas behaves, such as Vertex / Edge / Face (`1`–`3`) for selection tools in Deform/Edit mode, and Confirm / Cancel for active sessions (placement, cut, path, Glue, etc.) |
| Tool options bar (bottom-left of canvas) | Numeric settings for the current tool: radius, strength, hardness, opacity, mode, etc. Drag left/right to scrub, or click to pop up a slider. In Paint mode, foreground/background color swatches appear first |
| Canvas context menu | Collects settings and actions for the current tool: Object mode's **Create** submenu holds Warp, Rotation, Deform Path, Skeleton, and Swing; Object/Edit/Paint modes provide **Mesh** (Rebuild Mesh, Inspect Independent Mesh, Depth Split) and **Material** (Open or Unlink) submenus. Menus with 10 or fewer rows stay expanded; larger menus auto-collapse the biggest group |

The mode bar, tool options bar, and context menu share the same definitions and ranges; brush shortcuts such as `[` and `]` adjust the same value shown in the options bar. The right-hand **Tool Details** panel keeps only advanced controls that need more room: numeric transform, Warp/Rotation creation defaults, path list, bone binding & weights, and the paint palette. Skinning weight display is toggled in the bottom-right display bar.

Default navigation: scroll wheel to zoom, middle-drag or `Space` + left-drag to pan, `Shift` to add to selection, `Alt` to subtract.

Choosing **Desktop** as the canvas background makes the main window transparent. This setting is only saved after a clean shutdown; if a transparent session crashes or is force-killed, the next launch restores the previous solid or checkerboard background (or checkerboard if none was stored) while keeping your color settings, and logs the recovery. This prevents repeated startup failures, though it does not fix underlying GPU driver or compositor issues.

For screenshots of the pinned-weight brush and baking workflow, see [Simulation Tutorial](SIMULATION_TUTORIAL.md).

## Points and Lines on the Canvas

Editable points and lines look consistent across all modes, with fixed color meanings:

| Appearance | Meaning |
| --- | --- |
| Light thin lines & small dots | Mesh or Warp grid currently being edited; when editing multiple meshes, each uses its own color |
| Accent color, enlarged with white outline | Selected vertices, edges, or faces |
| White outer ring | Hovered point that clicking will select |
| Red circle | Vertices a brush stroke will push—larger and more opaque means stronger influence; visible on hover and during drag |
| Accent circle | Vertices a selection brush will select |
| Weight colors (blue → red) | Simulation and skeleton weights |

Point shapes indicate object type: circles for mesh vertices, squares for Warp control points, diamonds for Glue points. Only directly clickable points are drawn. The bottom-right display bar's mesh toggle draws only mesh wireframes (colored per part), never points; the mesh or Warp currently being edited is drawn directly by the canvas rather than duplicated by the display bar.

Clipping masks cut artwork on the edit canvas as they do in the preview and the export. A hidden mask still cuts; a mask outside the key range of its shape, deformer, or part cuts nothing, so artwork clipped only by it is not drawn (with an inverted mask, it is drawn whole). Masks in guide parts do not cut, because runtime exports leave those parts out by default. To see artwork whole, choose **View → Ignore clipping masks**: it applies to the selection, or to everything when nothing is selected, and changes only this canvas. While it is on, its button stays in the bottom-right display bar.

## Deformation and Keyforms

Unbound objects edit their base shape; bound objects edit the active parameter combination. When targeting a Warp deformer, the mode bar switches between **Vertex** (edit grid vertices) and **Bezier** (drag only cyan anchor points and amber handles while the dense grid dims and becomes non-editable); this toggle is hidden for other object types. Set the target parameter values in the Parameters panel before moving control points, and check both the object's own axes and inherited parent motion so you don't confuse parent pose with direct binding.

In Deform mode, **Mirror Keyform** in the canvas context menu mirrors the current keyform across a vertical axis as an undoable standard keyform edit:

| Action | Effect |
| --- | --- |
| Mirror to Symmetric Key | Mirrors the current keyform to its symmetric key (e.g. `AngleX` 30 → −30) and switches to that key to show the result (`Shift+M`) |
| Mirror from Symmetric Key | Reverse: overwrites the current key with the mirrored shape of its symmetric key |
| Mirror to Opposite Object | Writes to the counterpart object on the opposite side (Left Eye → Right Eye), swapping L/R parameters (`EyeLOpen` → `EyeROpen`) and negating horizontal parameters |
| Flip Horizontally in Place | Flips the current keyform around the object's own center |
| Mirror All Keys to Opposite Side / Object | Batch-mirrors all keys; on the same object, copies only keys from the side of the current pose |

Negated "horizontal parameters" are parameters whose range is symmetric around default and that are either a 2D-linked horizontal axis or end in `X`/`Z` (`AngleX`, `AngleZ`, `BodyAngleX`, `EyeBallX`, etc.). Counterpart objects are paired by layer semantics first, then by `L`/`R`, `Left`/`Right`, or localized side markers in ID or name. Mirroring affects only the object's own deformation in its default-pose parent frame; parent keyforms must be mirrored separately. With multiple layers selected, each mesh mirrors independently in a single history step.

The **Keyform** submenu in the same context menu operates on the current keyform (parameters must sit exactly on one of the object's keys):

| Action | Effect |
| --- | --- |
| Copy Keyform | Captures the current object's displayed shape at the current parameters (`Ctrl+Alt+C`) |
| Paste Keyform | Writes the copied shape as offsets onto the current key (relative to rest mesh for ArtMeshes, or default keyform for Warp/Rotation deformers). Works on the same object or any matching-type object with the same topology (or Warp rows/columns) and parent (`Ctrl+Alt+V`) |
| Reset to Default Keyform | Resets the current key to the shape at default parameter values (`Ctrl+Alt+X`) |
| Reset to Rest Mesh | ArtMesh only: resets to the undeformed base mesh |
| Interpolate from Neighbor Keys (<Param>) | Rebuilds the current key by interpolating between the two neighboring keys along that parameter; listed per eligible parameter, with `Ctrl+Alt+I` picking the first |
| Paste Special… | Dialog to pick attributes (shape, opacity, draw order, multiply color, screen color), blend ratio (100% pastes; lower blends), horizontal/vertical flip (reverses Warp columns/rows; requires symmetric rest shape for meshes), and per-row target mapping |
| Reset All Keys to Default Keyform | Resets every key on the object back to its default keyform |
| Multi-Key Edit… | Edit opacity, draw order, and colors (overwrite, add, multiply, or screen) across multiple objects and parameter key ranges at once |

Copying with multiple meshes selected captures one shape per mesh; pasting maps each back to itself or sequentially to the next compatible selected object. When vertices are selected, paste, reset, and interpolate affect only the selected vertices (the menu shows the vertex count); Warp in Bezier level and Rotation deformers are always processed whole. Editing shapes on generator-owned keyforms records a generated override. If the parameters are off-key or the object is unbound, the menu explains why.

**Soft Selection**: Enable **Soft Selection** (`O`) in the tool options bar for Select or Transform tools. Moving or transforming selected points smoothly drags surrounding points with distance-based falloff from the nearest selected point. **Radius** is in canvas units (adjust with `[` / `]`) and shares falloff curves with deform brushes. Affected points show red circles scaled by influence. Commits as a normal geometry edit.

**Temporary Deform**: Press `Shift+T` or choose **Temporary Deform (Lattice)** from the context menu to overlay a disposable lattice over the selected points (or the whole mesh/Warp). Dragging lattice points moves enclosed points via bilinear interpolation, committing one history step per release. If parameters are off-key, the first press snaps to the nearest key; if the shape changed via another tool, the first press refits the lattice—neither begins a drag, so press again to drag. Switch lattice resolution (`1×1`–`4×4`) in the toolbar; finish with `Enter`, `Esc`, or **Done** (the lattice is not saved).

## Multiple Canvases, Parameters, and Animation

All canvases in the same workspace share parameter poses, parameter locks, and playback controls. Switching between Edit and Preview modes, changing focus, or hiding a canvas never swaps to a different pose. Selection, active tool, camera, and display settings remain per-canvas; different workspaces keep independent poses.

Dragging a parameter on an edit canvas or posing with a skeleton pauses playback and shows the edited values directly; resetting parameters and snapping to keys do not auto-lock. Scrubbing the timeline in the Animation Editor sends sampled poses to the workspace so edit canvases can inspect and adjust them. Editing never reuses stale preview frames from prior playback, and mouse tracking or paused physics will not overwrite your pose while posing. Re-enable playback or toggle mouse tracking to return to live preview. Adjusting parameters on a preview canvas still shows paused-physics response.

Small tick marks next to animation track names show parameter key points, and the curve view draws labeled reference lines for the same keys. Deleting a parameter removes its animation track; shrinking a parameter's range clamps its animation keyframes and Bezier handles accordingly.

Playback, timeline scrubbing, and baking never auto-create, show, or switch canvases. Open canvases manually via the Window menu or panel buttons.

## Deform Brushes

Deform brushes edit geometry, not textures. With no vertex selection they affect all points of the current object; with a selection they affect only selected points. Radius is measured in canvas units. By default, `Alt` + right-drag adjusts radius or hardness, and `Esc` cancels the current stroke.

Choose the brush tip shape beneath the brush tool in the left toolbar (same for the weight brush); other settings live in the tool options bar and canvas context menu:

| Setting | Effect |
| --- | --- |
| Shape | Circle, Line, or Rectangle |
| Radius / Hardness / Strength | Reach, edge softness, and push intensity per stroke |
| Falloff | Center-to-edge weight curve: Smooth, Sphere, Root, Inverse Square, Sharp, Linear, Constant, Random |
| Connected Only | Affects only vertices connected to the mesh under the cursor; circular brushes measure distance along mesh edges |

![Deform brush settings panel and the effect of enabling Connected Only](../../imgs/mesh-brush.webp)

*Left: Brush settings. Right: With **Connected Only** enabled, even though the brush ring overlaps neighboring hair strands, affected vertices (red) stay confined to the strand under the cursor. Hovering previews affected vertices with red circles sized by influence—ideal for sculpting adjacent hair strands or upper/lower lips independently.*

## Mesh Topology

| Operation | Result |
| --- | --- |
| Subdivide Edge / Area | Inserts vertices on hit edges and retriangulates; adjacent faces update seams together |
| Connect / Merge | Connects selected vertices or merges them into a single vertex |
| Duplicate | Duplicates selected vertices and fully enclosed faces, selecting the copy |
| Delete | Deletes the selection and attempts to patch the hole; rejected if valid topology cannot be formed |
| Delete Edge | Deletes selected edges (`Del` in edge mode, or Topology menu → **Delete Edge**): internal edges flip to the other diagonal of their surrounding quad (rejected if the quad is non-convex in rest shape or any keyform/blendshape, preventing flips during posing); boundary edges remove their triangle and orphaned vertices; rejected if it would create a pinch vertex or remove all triangles |
| Retriangulate | Topology menu: flips thin triangles around selected vertices (or the whole mesh) into more even connections without moving vertices, outline, or texture; reports if already optimal |
| Plot | Manually refine auto-generated meshes: **Point** adds/moves/deletes vertices; **Line** adds connected edges along a polyline (see below) |

### Plot

The first tool in Edit mode's topology group, usable on both standard meshes and Internal Form meshes. Switch between its two modes in the options bar, under the toolbar icon, or via shortcuts:

| Mode | Shortcut | Purpose |
| --- | --- | --- |
| Point | `Alt+M` | Add, move, and delete vertices to adjust mesh density. Each click or stroke commits immediately; surrounding edges are arranged automatically and **edges between new points are not guaranteed** |
| Line | `K` | Click point by point to draw a polyline and press `Enter` to commit. Every point connects to the previous one with an edge so the mesh can **crease** cleanly (eyelids, mouth lines, folds) |

Both modes share the same placement rules: the cursor snaps to nearby vertices or edges (shared snap radius; hold `Shift` in Line mode to temporarily disable snapping), previews the exact landing spot on hover, and can place points outside the mesh.

#### Point

| Action | Result |
| --- | --- |
| Click empty space | Adds a vertex: splits the enclosing triangle into three, splits a hit edge, or grows a triangle from the nearest visible boundary edge if outside the mesh |
| Drag across empty space | Places vertices along the stroke at **Plot Spacing** (canvas pixels), committing the whole stroke at once |
| Drag a vertex | Moves the vertex (same as Select): texture stays fixed and glued vertices move together |
| `Shift` + click vertex | Connects an edge from the currently selected vertex to the clicked one and moves selection to it; chain `Shift` + clicks to build a polyline |
| `Alt` + click | Deletes a vertex (patching the hole) or deletes an edge |

#### Line

Click to drop anchor points: hitting a vertex reuses it, hitting an edge splits it, and clicking inside a triangle or outside the mesh creates a new vertex. Consecutive anchors connect with edges, splitting any crossed edges. Press `Enter` (or **Finish Line** on the mode bar) to commit the whole polyline, `Delete` to step back one point, or `Esc` to cancel. If the line cannot connect without overlapping the mesh, the commit is rejected while keeping your draft so you can back up and adjust.

#### Common Notes

New vertices inherit position, UV, keyforms, blendshapes, and vertex weights from surrounding vertices using the same weights, so adding points never shifts the artwork; surrounding edges flip afterward to reduce sliver triangles without altering the texture. With **Horizontal Symmetry** enabled, adding, deleting, and edge-deleting mirror across the mesh's vertical bounding-box midline (affecting only the active side if no matching vertex/edge exists opposite). The context menu's Selection group also includes **Select Boundary Vertices** and **Select Interior Vertices**.

Meshes with Internal Form automatically rebake their form in the same step after adding/deleting vertices, deleting edges, retriangulating, or moving rest vertices. If the new mesh fails the form's area check, the edit still commits and the Internal Form panel notifies you to regenerate.

Topology updates keep UVs, keyforms, blendshapes, and Glue vertex references in sync and rebind deform paths. Still check existing poses, especially after deleting boundary vertices.

## Internal Form Handles

In Object mode, **Internal Form Handles** (`Shift+I`, or **Canvas Edit** on the Internal Form panel toolbar—pressing it from another mode switches to Object mode) edits Internal Form directly on the selected mesh without mesh vertices getting in the way. If the mesh has no effect or the effect is disabled, the options bar offers a one-click enable button; clicking another object switches selection and moves the handles to it.

| Handle | Effect |
| --- | --- |
| Center cross | Top arm = bulge, left arm = bias, right arm = horizontal amplitude, bottom arm = vertical amplitude (longer arm = larger value; dashed box edge = 2) |
| Arch lines | Solid line = virtual arch at rest; dashed line = tilted arch at full input under current bias (illustrative) |
| Arrow | Shown when easing & transmission are enabled; drag ends to move start/end, drag midpoint to translate |
| Guide lines | Click on the mesh or empty canvas to draw a crease guide; click the last point or press `Enter` to finish. Drag points to move, drag segments to translate, `Ctrl`+click to add a point, `Alt`+click to delete a point, `Delete` to remove selected point or whole line; drag the radius handle on a selected guide |

Hovering highlights handles and lines and shows names/values in the status bar. Each drag commits one history step (`Esc` cancels), and panel numbers stay synced live. Enable preview motion to watch the form deform as you drag.

## Feature Points

Object mode's **Feature Points** tool (default `Shift+Y`) adjusts fitted facial landmark positions (shown only for parts using fitting algorithms):

- **Draggable Handles**: Inner/outer corners and upper/lower lid midpoints for each eye; both ends and peak for each brow; both corners and upper/lower lip midpoints for the mouth. Releasing a handle refits open/close, smile, emotion, and lip shapes to the new position.
- **Reset & Persistence**: Moved handles appear as squares; `Alt` + click restores the original artwork position. Edits save with the Rig recipe and survive regeneration. The options bar shows basic algorithm parameters for the last-edited feature along with **Reset Feature** and **Reset All Features**.
- **Moving Features as a Whole**: To shift facial features without refitting, drag their driving Warp deformer in Edit mode (or hold `Ctrl` in Deform mode); the offset applies across all keyforms and blendshapes of that deformer. See [MCP Interface](../agent/MCP_AUTHORING.md) for agent operations.

## Creating Deformers and Placing Assets

1. Select a target and choose Warp, Rotation, or Deform Path from the last group of Object mode's toolbar (or press `C` / `R` / `P`). You can also right-click in the hierarchy tree to add a parent/child Warp or Rotation, or use Object mode's canvas context menu → **Create**.
2. Adjust the placement preview on the canvas and verify affected objects, name, parent, and subdivisions.
3. Click **Confirm** on the mode bar (or press `Enter`) to commit; click **Cancel** (or `Esc`) to abort.

Dragging PNG / WebP / TIFF / BMP files into the hierarchy tree, or choosing **Import Layer…** from the tree context menu, opens the same placement session. Dropping onto an ArtMesh places the new layer under that ArtMesh's parent deformer. Check occlusion and multi-parameter poses after placement.

## Transform Box

The **Transform** tool, Warp/layer placement boxes, and selected tiles in the Texture Atlas share the same transform box behavior. With nothing selected, Transform behaves like Select (click or box-select) and displays the box once something is selected:

| Action | Effect |
| --- | --- |
| Drag inside box | Move |
| Drag corner / edge midpoint | Scale with the opposite edge anchored; `Shift` on corners keeps aspect ratio, `Alt` scales around the pivot |
| Drag the round handle above the top edge, or outside a corner (a curved arrow lights up on hover) | Rotate around the pivot; `Shift` snaps in 15° steps |
| Drag pivot (outlined crosshair circle) | Move pivot; snaps to center, corners, and edge midpoints; drag back to reset |

The pivot defaults to the selection centroid and stays anchored relative to the selection across move, scale, and rotate; numeric transforms also use it as their center. Changing selection or pressing `Esc` resets the pivot. While dragging, angle, scale factors, or pixel deltas appear beside the cursor and other handles dim. When a box is narrower or shorter than 40 screen pixels, dragging the center always moves and the pivot cannot be dragged (zoom in to access it). Warp and layer placement boxes are axis-aligned rectangles (move and scale only, no rotation); atlas tile corners scale density proportionally and have no edge midpoints.

## Rotation Deformers

Drag the origin to translate and drag the tip to rotate. By default, hold `Shift` to snap angles and `Alt` + drag the tip to scale.

## Multi-Mesh Editing

Edit mode operates across all selected ArtMeshes simultaneously:

- Vertex click, box select, brush select, transform box, and deform brushes all work across meshes.
- Clicking a vertex on a mesh makes it the **primary mesh**; Plot's **Line** mode, Edge/Face modes, and Deform Paths operate on the primary mesh.
- Vertex operations such as Delete commit all affected meshes in one history step.

## Glue

Select two meshes and choose the **Glue** tool in Edit mode. Three sub-tools expand underneath: **Glue Brush**, **Weight Brush**, and **Re-merge** (`1`–`3`). A Glue point is shared by both meshes and drawn as a diamond; selecting or dragging moves both sides together without splitting the seam.

As in Cubism, gluing operates in rest pose (all parameters at default) so glued vertices coincide without tension. If parameters are not at default, Glue Brush, Re-merge, **Create Glue**, and gluing selected vertices smoothly return parameters to default first; adjusting weights or ungluing leaves the current pose intact.

| Action | Effect |
| --- | --- |
| Glue Brush | Edits meshes without shifting artwork: inserts or slides a vertex on the opposite mesh where they overlap (or within snap tolerance), updating UVs and flipping edges to avoid sliver triangles |
| `Alt` + drag | Unglue |
| Weight Brush | Displays per-side weights on the texture in blue (A) and orange (B) |
| Re-merge | Clears existing glue on brushed vertices and re-glues within snap tolerance |
| `Enter` or mode bar **Create Glue** | Glues along the entire overlapping contour |
| `Ctrl+G` (overrides Export shortcut while in Glue) | Glues selected vertices on either mesh |
| Context menu **Re-merge Entire Seam by Distance** | Clears all glue between the two meshes and re-glues along the contour |

## Applying and Discarding Paint

Select a layer before entering Paint mode. Strokes live in an isolated paint session with its own undo/redo. After the first stroke, a session bar appears at the top of the canvas showing the layer name, stroke count, Undo, Redo, Discard, and **Apply & Rebuild Mesh**. The dropdown arrow next to the main button offers **Apply Without Rebuilding Mesh**. The **Tool Details** panel mirrors these actions. On narrow canvases, hover session bar buttons to see their names.

**Outline Fill & Stroke** extracts a smooth contour from the current layer's opaque area or active selection. You can configure fill and stroke colors, opacities, stroke width, alignment (centered crosses the contour; inside draws along the inner edge), and contour smoothing. It records as one stroke in the paint session and commits when you click **Apply**.

The color palette follows Photoshop conventions: overlapping foreground/background swatches lead the bottom-left options bar, with swap (`X`) at top-right and reset black/white at bottom-left. Clicking a swatch opens the color picker with a saturation/brightness field, vertical hue bar, New/Current comparison swatches (click Current to revert), HSB/RGB/Hex values, swatches, and recent colors. **Tool Details** embeds the foreground color field, hue bar, swatches, and recent colors directly. Brush, pencil, eraser, and shape sizes are independent—changing shape line width never alters brush size.

The toolbar has three groups: Brush, Pencil, Eraser, **Blur**; Fill Bucket, **Gradient**, Eyedropper; Shapes, **Selection**. Tool options sit in the bottom-left bar, and selection commands live in the canvas context menu's **Selection** group:

| Feature | Usage |
| --- | --- |
| Selection tool (`Alt+L`) | Six variants below the toolbar (first five support `1`–`5`): Rectangle, Ellipse, Lasso, Polygonal Lasso, Magic Wand, Quick Selection. Polygonal clicks point by point (`Enter` closes, `Delete` steps back, `Esc` cancels). Magic Wand & Quick Selection match color by tolerance (premultiplied alpha). `Shift` adds, `Alt` subtracts, `Shift+Alt` intersects; click empty space to deselect |
| Selection commands | `Ctrl+A` select all, `Ctrl+D` deselect, `Ctrl+I` (or `Ctrl+Shift+I`) invert, `Alt+Backspace` fill foreground, `Del` clear; context menu adds Feather, Expand, Contract, and **Select Pixels by Opacity** |
| Selection masking | When a selection is active, all paint tools affect only pixels inside it with soft-edge blending. Selections are excluded from stroke history and clear on apply, discard, or layer switch |
| Free Transform (`Alt+T`, or `T` in Paint mode) | Wraps selected (or full-layer) pixels in a transform box: drag inside to move, corners for proportional scale (`Shift` free, `Alt` from center), outside to rotate (`Shift` 15° steps). `Enter` or switching tools commits; `Esc` / `Ctrl+Z` cancels. Uncheck **Smooth** for nearest-neighbor sampling |
| Gradient (`Alt+G`) | Drag start to end; supports linear or radial (foreground to background or transparent), respecting selection and Preserve Transparency |
| Blur (`Alt+J`) | Softens painted areas; **Strength** sets blur intensity without compounding when scrubbing back and forth within one stroke |
| Stabilizer | Brush, Pencil, Eraser, and Blur support `0–30` smoothing—higher values produce steadier lines |
| Symmetry | The same four tools support horizontal, vertical, or 4-way mirroring across dashed center axes |
| Preserve Transparency (`/`) | Paints only existing pixels without changing alpha; Eraser paints with the background color while enabled |
| Fill Bucket | Uncheck **Contiguous** to fill matching colors across the entire layer |
| Straight Line | `Shift` + click draws a straight line from the previous stroke's endpoint |
| Default Colors | `Alt+D` resets to black/white (`X` swaps foreground/background) |

Pen pressure, view rotation/flip, smudge, and watercolor mixing are not yet supported.

Painting is not clipped to the layer's original bounds—you can paint anywhere on the canvas. **Apply & Rebuild Mesh** keeps all new strokes on the current layer and rebuilds its mesh from the updated pixels, migrating keyforms, paths, weights, and glue. On a layer sharing a material, applying changes gives it an independent material.

Choosing **Apply Without Rebuilding Mesh** clips strokes against the layer's existing mesh:

- **Inside the mesh**: Stays on the layer; mesh, keyforms, and bindings remain untouched.
- **Outside the mesh**: Splits into a new layer named `<layer> +` placed directly above the original, with its own mesh under the same parent and part so it moves with the original. It is also registered as a material next to the original's material (or at top level if none existed) and linked to the new layer.
- Erasing outside the mesh has no effect (those pixels are already invisible), and soft edges of the original layer are not split off.
- Layers without a mesh yet (such as a freshly painted transparent layer) are not clipped; a mesh is generated from all painted pixels.
- For layers linked to a material, pixels inside the mesh update the shared material for all linked layers, while pixels outside still split into a new layer.

Depth-split front layers and standalone Material Windows use plain **Apply**. You can also run **Rebuild Mesh** on a layer's current pixels from the Mesh panel.

Verify deformation and masks after applying, then save your project.

## Committing and Recovery

Standard geometry gestures preview during drag and commit to project history upon release; creation, Plot Line, and Paint have their own confirmation steps. Keep in mind that "active draft", "committed history", and "saved to disk" are three distinct states.

For deform path mode rules and export limits, see [Deform Paths](DEFORM_PATHS.md). For project persistence details, see [Project Format](../spec/PROJECT_FORMAT.md).
