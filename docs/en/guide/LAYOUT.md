<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/LAYOUT.md) · **English** · [한국어](../../ko/guide/LAYOUT.md) · [日本語](../../ja/guide/LAYOUT.md)

# Materials & Layered Layout

[Documentation](../README.md) · [User Guide](USER_GUIDE.md) · [Canvas Editor](CANVAS_EDITOR.md) · [Layout Manifest](../spec/LAYOUT_MANIFEST.md)

**Layered Layout** lets you import and arrange parts freely in a project first, then generate a Rig in one click. After generation, you can keep adding materials, editing tags, and regenerating—your manual edits are preserved automatically.

---

## 1. Starting a Layout Project

- **From an Empty Canvas**: Pick **Layered Layout** on the start page (or **File → New → New Layout Project…**), pick a preset size or enter custom dimensions, and click **Create Layout Project** (or double-click a preset). The new project has no Rig yet and opens directly in the **Materials** workspace.
- **From a PSD**: Import a PSD as usual. PSD2Live generates the Rig immediately and registers every PSD layer in the Materials panel linked to its canvas layer.
- **From a Layout Manifest**: Drag or open a [Layout Manifest](../spec/LAYOUT_MANIFEST.md) (a JSON file or a ZIP containing it at the root) produced by external tools such as AI part-splitters. Positions, draw order, groups, tags, and variants load into place in the **Materials** workspace ready for generation.
- You can open the **Materials** panel from the **Window** menu in any workspace.

Default **Materials** workspace layout: Materials panel on the left, Object-mode edit canvas in the center, and hierarchy tree plus tagged layer table on the right.

---

## 2. Materials Panel

### Importing & Browsing

- **Import**: Click **Import** for files, **Import Folder** for directories, or drag files/folders directly onto the panel, a folder, or the breadcrumb bar.
- **Supported Formats**: PNG, BMP, TIFF, WebP, JPEG, PSD, CMO3 (extracts ArtMesh textures), and SVG. Folders preserve nested structure in natural numeric order and skip hidden directories (such as `.git`) and unsupported files; imported PSDs remember each layer's original canvas position.
- **Browse & Search**: A collapsible folder tree sits on the left; the right pane lists folders before materials with grid/list view toggles and thumbnail size controls. Search spans all folders; the badge at the top-right of each item shows how many layers currently reference it.
- **Source Badges**: Folders imported from PSD or CMO3 carry a color strip—hover to see the source filename.

### Organizing & Actions

- **Move & Context Menu**: Drag materials or folders onto a target folder, tree node, or breadcrumb. Right-click to create a folder, import, rename, edit tags (comma-separated; folder tags are inherited by materials placed on the canvas), move up a level, or delete. Materials referenced by layers or reference images—and folders containing them—cannot be deleted.
- **Default Reference Layer**: Right-click a material or folder and enable **Place as Reference by Default** so dragging it onto the canvas creates a reference layer (you can still choose Model Layer or Reference explicitly from the menu).
- **SVG HD Re-rendering & Splitting**: Right-click an SVG material or linked SVG layer to choose **Texture Resolution…** (scale by density presets `1×` / `2×` / `4×` or custom `width x height` without changing canvas display size), or choose **Split SVG parts…** / **Split SVG layer…** to split a composite SVG by top-level `<g>` groups or leaf elements into independent vector parts and layers aligned to the original canvas coordinates.
- **Export PSD**: Right-click any folder and choose **Export Folder as PSD…**.

### Material–Layer Links

Every layer uses a material as its single pixel source (registered automatically when importing PSD/CMO3/images, splitting, or painting):

- **Shared Materials**: When multiple layers share a material, painting any one of them in Paint mode updates all linked layers together; the session bar displays the shared count. Strokes outside the mesh under **Apply Without Rebuilding Mesh** split into a new layer and new material above.
- **Inspect & Unlink**: Linked layers show a chain icon in the layer table; click it to open the material window or **Unlink** (or right-click the material and choose **Make Independent Material**). Splitting or replacing the image also updates or unlinks automatically.
- **Legacy Project Migration**: For older projects with unregistered layers, a banner at the top of the panel offers **Register to Material Library**.

---

## 3. Material Window

Double-click a material (or right-click → **Open in Material Window**) to open a standalone editor window that can be moved to a second monitor. Clicking another material in the panel switches the open window automatically.

- **View**: Scroll to zoom, middle-drag or `Space` + drag to pan; toggle checkerboard / white / black background at bottom-right; `F` fits the window, `Home` resets to 1:1; zooming past 2× switches to crisp pixel display.
- **Paint**: Embeds the same Paint mode as the main canvas (toolbar, options bar, paint session bar, and shortcuts) editing the material's own pixels directly, with colors and brush sizes synced to the main canvas.
- **Apply**: Press `Enter` or click **Apply** to commit strokes to the material as one history step; switching materials or closing the window applies automatically.
- **Adjust**: The top-left **Adjust** menu provides horizontal/vertical flip and live-previewed Hue, Saturation, Brightness, and Contrast adjustments. Painting or adjusting an SVG rasterizes it at its current texture resolution.

---

## 4. Placement, Order, and Reference Images

### Drag-and-Drop Targets

Files dragged from the OS and materials dragged from the Materials panel share the same drop targets:

| Drop Target | Behavior |
| --- | --- |
| Materials panel (empty area or folder) | Import as material |
| Hierarchy tree | Drop on a deformer to place as its child; drop on the upper/lower half of a mesh to insert in front of / behind it |
| Large options along bottom of edit canvas | Set as **Background / In-Layer / Foreground** reference, replace selected layer's image, or import to library only |
| Elsewhere on edit canvas | Place directly as a layer at the drop point (project / PSD / CMO3 / Layout Manifest files open directly) |

### Position, Crispness, and Stacking Order

- **Default Placement**: Materials from PSDs restore their original PSD position (scaled down proportionally if larger than the canvas); ordinary materials center at `1 material pixel = 1 canvas unit`.
- **Crispness Principle**: Canvas units define model proportions only—scaling a layer never resamples its source pixels. For example, scaling a `600×600` eye down to `64×64` canvas units still retains high pixel density in the texture atlas (within the Texture workspace's page size and count budget).
- **Transform & Replace**: Move, scale, and mirror layers in Object mode with the transform box. Select a layer, then right-click another material and choose **Replace Selected Layer Image** to swap pixels in place.
- **Stacking Order**: The layer table lists back-to-front (lower rows render in front, matching Cubism draw order). Reorder ungenerated layers via toolbar or shortcuts: `Ctrl+]` / `Ctrl+[` moves forward/backward one step, `Ctrl+Shift+]` / `Ctrl+Shift+[` moves to front/back. Generated layers adjust order via Draw Order.

### Reference Images & Pinning to Keyforms

Reference images (original illustrations, turnaround sheets, sketches) appear as standalone items in the hierarchy tree with three display modes (switchable anytime via right-click):

| Display Mode | In Model? | Notes |
| --- | --- | --- |
| Background | No | Behind the model; editor-only |
| In-Layer | Yes | 4-vertex rectangular ArtMesh that can interleave by draw order and attach to deformers; written on export only if **Export Guide Layers** is checked |
| Foreground | No | Overlays the model; editor-only |

- **Add & Convert**: Drop onto the canvas bottom targets, click the reference button on the toolbar/display bar, or convert an ungenerated layer with **Use as Reference** (`Ctrl+Alt+R`) to make it an In-Layer reference (click the reference badge next to its name to convert back). `Alt+R` toggles Background and Foreground references on the current canvas.
- **Adjust**: Select a Background/Foreground reference to drag handles on canvas for move, proportional scale, or rotate; In-Layer references use the standard transform box.
- **Pin to Keyform**: Right-click a reference and choose **Pin to Keyform**, then click one or more keyform dots on parameter sliders or 2D pads. The reference displays only near those poses (0.5% tolerance), making multi-angle turnaround sheets easy to trace. Pinning is editor-only and not exported.

---

## 5. Tags and Generation

### Layer Tags

Click the **Tags** cell in the layer table to edit:

- **Part & Side**: Supports vocabulary keywords (such as `hair + front`, `eye + pupil + left`, `mouth + open`) or common layer names (such as `bangs`, `eye-l`), or pick from the dropdown menu; any extra text is kept for organizing and searching.
- **Role Keywords**: Includes `highlight`, `pupil`, `lower`, `lid`, `shadow`, `blush`, `side`, `ahoge`, `ponytail`, `braid`, `animal`, `ribbon`, `pendant`, `rigid`, `sleeve`, `skirt`, plus `upperlip`, `lowerlip`, `upperline`, `lowerline` for layered mouths. Automatically inferred and shown during generation, and editable or removable manually.
- **Variants**: Configure toggle and switch variants in the adjacent **Variant** column.

### Generating and Regenerating

The generation bar at the top-right of the edit canvas shows the current state:

- **Not Generated**: A fresh Layout project. Placed layers immediately have full meshes and can be edited or exported; once arranged and tagged, click **Generate** to build the Rig automatically.
- **Pending N**: Layers added or retagged/reclassified after generation (highlighted with an accent border in the layer table). Click **Regenerate** to merge them into the Rig—existing keyforms, deformers, physics, swing, skeleton, and Glue are preserved, and anything that cannot migrate cleanly is flagged in Quality Checks.
- **Keep Replaced Layer Geometry**: Layers with replaced images rebuild their mesh from the new pixels by default. To keep the existing mesh, choose **Generate (Keep Replaced Image Geometry)** from the Generate button's dropdown menu.

---

## 6. Corresponding MCP Operations

Agents can drive the same Layered Layout workflow with `project_create`, `project_import_layout`, `material_import`, `layer_place`, `layer_tag`, `layer_reorder`, `rig_generate`, and more. See [MCP Interface](../agent/MCP_AUTHORING.md).
