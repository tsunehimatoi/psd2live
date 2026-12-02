<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/LAYOUT_MANIFEST.md) · **English** · [한국어](../../ko/spec/LAYOUT_MANIFEST.md) · [日本語](../../ja/spec/LAYOUT_MANIFEST.md)

# Layout Manifest

[Documentation](../README.md) · [Layout Guide](../guide/LAYOUT.md) · [PSD Assets & Naming](PSD_LAYER_SPEC.md)

The Layout Manifest is PSD2Live's interchange format for layered artwork: a single JSON file describing the images on a canvas — each image's path and pixel dimensions, canvas rectangle, stacking order, group, semantic tags, variants, visibility, opacity, and whether it is reference-only. Any tool can emit a manifest following this spec; PSD2Live opens it as an ungenerated Layout project or imports it as materials.

Unlike PSD, an image's pixel count does not have to match its canvas size: small parts can carry more pixels than their canvas footprint, and PSD2Live preserves them via [per-layer sizing](DOCUMENT_LAYER.md#per-layer-sizing-atlas-and-painting) for denser textures.

## Files and Archives

- The manifest is a UTF-8 JSON object with extension `.json`, at most 16 MiB. Image paths are relative to the manifest's folder.
- You can also bundle the manifest and images into a `.zip` (up to 16,384 entries): place the manifest at the archive root or inside the archive's sole top-level folder (common when zipping a folder). PSD2Live finds the JSON declaring `format` at that level and resolves image paths relative to it; two manifests at the same level are rejected. macOS metadata (`__MACOSX/`, `._*`) is ignored.
- Images may be any format PSD2Live can decode (PNG, WebP, JPEG, BMP, TIFF, SVG); unpremultiplied-alpha PNG is recommended for rasters. Limits: ≤ 16 MP per image, ≤ 1 GiB per image file, up to 4,096 layers. There is no fixed total-image cap beyond decoded memory (images are read and decoded sequentially without holding all raw bytes at once). Multiple layers may reference the same image.

## Structure

```json
{
  "format": "psd2live-layout",
  "version": 1,
  "name": "character",
  "canvas": { "width": 3258, "height": 4344 },
  "groups": [
    { "path": "head", "visible": true, "opacity": 1 }
  ],
  "layers": [
    {
      "name": "source",
      "image": { "path": "source.png", "width": 3258, "height": 4344 },
      "rect": { "left": 0, "top": 0, "width": 3258, "height": 4344 },
      "reference": true,
      "opacity": 0.5
    },
    {
      "name": "back hair",
      "image": { "path": "parts/back_hair.png", "width": 484, "height": 601 },
      "rect": { "left": 804.3, "top": 207.0, "width": 1642.6, "height": 2039.6 },
      "tags": ["hair", "back"]
    },
    {
      "id": "iris_l",
      "name": "iris L",
      "image": { "path": "parts/iris_l.png", "width": 126, "height": 147 },
      "rect": { "left": 1724.24, "top": 745.36, "width": 101.65, "height": 118.63 },
      "group": "head/eyes",
      "tags": ["eye", "iris", "left"]
    },
    {
      "name": "mouth open",
      "image": { "path": "parts/mouth_open.png", "width": 183, "height": 78 },
      "rect": { "left": 1555.6, "top": 935.8, "width": 147.6, "height": 62.9 },
      "group": "head",
      "tags": ["mouth", "open"],
      "variant": { "type": "toggle", "parameter": "ParamMouthOpen" },
      "opacity": 1,
      "visible": true
    }
  ]
}
```

### Top Level

| Field | Required | Description |
| --- | --- | --- |
| `format` | Yes | Fixed string `psd2live-layout` |
| `version` | Yes | Integer, currently `1`. PSD2Live rejects versions newer than it supports |
| `canvas` | Yes | `{width, height}`: integer canvas units, 1–8192 per side, ≤ 16 MP total. Canvas units map directly to Cubism model canvas pixels |
| `layers` | Yes | Layer array, 1–4,096 items; see [Layer Order](#layer-order) |
| `groups` | No | Group properties: `path` (required), `visible` (default `true`), `opacity` (0–1, default `1`). Paths must be unique |
| `name` | No | Manifest name, used as the material folder name; defaults to the filename |

### Layers

| Field | Required | Description |
| --- | --- | --- |
| `name` | Yes | Layer name, at most 128 printable characters |
| `image` | Yes | `{path, width, height}`: relative path using `/` (no `..`, `.` segments, backslashes, or drive letters; must stay inside the manifest folder/archive level) and pixel dimensions (must match the actual image for rasters; for SVG, `width`/`height` may be omitted or replaced by `density` to rasterize relative to `rect`) |
| `rect` | Yes | `{left, top, width, height}`: floating-point canvas rectangle filled by the image (positive width/height; may extend outside the canvas). Ratio of pixel size to rect gives texture density: e.g., `126 × 147` over `101.65 × 118.63` yields ~1.24 texels per canvas unit |
| `id` | No | Layer ID matching `[A-Za-z0-9_.:#-]{1,96}`, unique within the manifest. Used by subsequent edits and MCP; if omitted, deterministically derived from index and name |
| `group` | No | Group path joined by `/`, e.g., `head/eyes`; each segment becomes a source group |
| `tags` | No | String array of semantic and user tags; see [Tags](#tags) |
| `variant` | No | Variant definition; see [Variants](#variants) |
| `visible` | No | Default `true` |
| `opacity` | No | 0–1, default `1` |
| `reference` | No | Default `false`. `true` marks a [Reference Layer](#reference-layers) |

Unknown fields are ignored; new fields within a version are always optional, and changing the meaning of an existing field increments `version`.

### Layer Order

`layers` is ordered back-to-front: later layers draw on top of earlier ones. This matches PSD2Live's source layer order (painter's order, the same order PSD import produces) and increasing Cubism draw order: layer `i` has draw order ≥ layer `i−1`.

PSD2Live's layer table lists layers in this order and uses it for base draw order during generation; specialized generators (such as mouth) have their own rules, and draw-order ruler overrides take precedence.

### Tags

- Part words and `left` / `right` in `tags` determine the semantic part and side — for example `["eye", "iris", "left"]` is the left iris and `["hair", "front"]` is front hair. See [Semantic Tags](PSD_LAYER_SPEC.md#semantic-tags) for the full vocabulary. Other strings are user tags for organization and search only and do not affect generation.
- When part words are present, both part and side come from `tags` (no side word means un-sided). When part words are absent or `tags` is omitted, part and side are inferred from `name` using PSD naming rules (see [Name Reference](PSD_LAYER_SPEC.md#name-reference)), while any side word in `tags` still overrides the side.
- Left and right refer to the character's own sides: character left is typically on the viewer's right.
- A layer cannot specify both `left` and `right`.

### Reference Layers

A layer with `reference: true` is for visual reference only (for example, the unsplit original illustration used for alignment and tracing). It has order, group, and opacity on the canvas like any other layer, but generators ignore it, rigs and all exports exclude it, and it needs no tags. After opening, you can promote it to a model layer or demote other ungenerated layers to reference at any time (see [Layout Guide](../guide/LAYOUT.md)).

### Variants

`variant` is `{type, parameter, switch_id}`, identical to MCP `layer_set_variant`:

| `type` | Meaning | `parameter` | `switch_id` |
| --- | --- | --- | --- |
| `none` | No variant (default) | Omitted | Omitted or `0` |
| `toggle` | Shown/hidden by parameter | Required | Omitted or `0` |
| `switch` | `switch_id`-th option of parameter | Required | Non-negative integer |

## How PSD2Live Reads Manifests

- **Open as project**: Choose the manifest or zip from the Start page, Open dialog, drag-and-drop, or MCP `project_import_layout`. Creates an ungenerated Layout project and opens the Layout workspace: canvas set to `canvas`, layers placed at their rects with native pixels preserved, tags and variants written as layer classifications, user tags as layer tags, `reference` layers as reference layers, and each layer registered and linked as a material inside a folder named `name`. The project does not retain external manifest/image paths; pixels live in project history.
- **Import as materials**: Import from the Materials panel or MCP `material_import`. Creates a folder named `name` with groups as subfolders; each item stores its `rect` as default placement, keeps native resolution and `tags`, and marks `reference` items to place as reference by default. Variants belong to layers, not materials. Placing the whole folder preserves manifest stacking order. Folder scans skip JSON and zip files so manifest images are imported once as ordinary images.
- Reading stops on the first error with its location (e.g., `layers[3]: parts/face.png is 808x935 pixels, the manifest says 800x935`) and never partially imports.

## Verification

`LayoutManifestScenario` covers: opening manifests as ungenerated projects with native pixel density and fractional rects preserved (e.g., 3× density parts), stacking order, groups and group opacity, semantic/user tags, variants, opacity, material registration/linking, reference layers excluded from rigs before and after generation and included once promoted; reordering before generation, rejecting reorder after generation, save/reopen; identical reads from root-level and top-folder zips; importing as materials with default placement and tags while folder scans skip manifests; rejecting escaping paths, dimension mismatches, newer versions, foreign formats, and duplicate manifests in one zip; preserving stacking order when placing whole PSD or manifest material folders; and reference-flag placement with explicit override.
