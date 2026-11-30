<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/PROJECT_FORMAT.md) · **English** · [한국어](../../ko/spec/PROJECT_FORMAT.md) · [日本語](../../ja/spec/PROJECT_FORMAT.md)

# Project Format v2

[Documentation](../README.md) · [Document Layer](DOCUMENT_LAYER.md) · [MCP Contract](../agent/MCP_AUTHORING.md)

`.psd2live` is an unencrypted ZIP archive using UTF-8 JSON and PNG raster assets. A saved project contains all source artwork and branching history needed to continue editing without relying on the original external PSD path. Export reports (`.psd2live.json`) are not project archives.

## ZIP Encoding and Determinism

- **Compression policy**: PNGs (`assets/`, `images/`) and CMO3 sources are already compressed and stored as `STORED`. Other non-JSON files ≥ 1 MiB (such as source PSDs) are sampled and DEFLATE-compressed only if compression shrinks them below half their original size, otherwise `STORED`. JSON and remaining entries use standard DEFLATE.
- **Deterministic layout**: Entries are sorted by path, timestamps are fixed to `1980-01-01`, and `manifest.json` is always the final entry; ZIP64 is used when exceeding classic ZIP limits. Readers accept any compression method and entry order; manifest hashes always cover uncompressed bytes.
- **Atomic save**: Captures immutable state, writes to a sibling temp file, verifies the manifest and CRC/lengths, then atomically replaces the target; failures leave the original file intact.

## Dirty State and Unsaved Boundaries

| Change Type | Marks Unsaved (`*`) |
| --- | --- |
| Source image, model edits, generation/export settings, output directory, history checkout | Yes |
| Parameter pose & locks, snapshots, history notes, timeline aids, canvas layer/deformer visibility, materials & task records | Yes |
| Workspace add/remove/rename/reorder, canvas toggles | Yes |
| Selection & hover, search, camera, focus, edit/preview mode, layout, panel collapse & display options | No (recoverable UI state is still recorded on manual save) |
| Playback state, tracking toggle, live preview frames, observation logs | No |

## Archive Layout (v2)

Each history revision is content-addressed into independent document nodes so unchanged parts are shared across revisions, each carrying its own schema version:

| Path | Contents |
| --- | --- |
| `manifest.json` | Format name, version `2`, project UUID, and SHA-256 manifest of all payloads |
| `source/original.psd` or `original.cmo3` | Original imported source file (image-created projects synthesize a PSD from root history) |
| `history/HEAD.json` | Current HEAD node and node order |
| `history/nodes/` | Immutable parent-linked history nodes and metadata |
| `history/revisions/<key>.json` | Revision index: `{schema, nodes:{kind:hash}, overrides?, clips?, payloads?, rig?, bakes?}` |
| `document/nodes/<kind>/<sha256>.json` | Document node `{schema, kind, value}` (kinds below) |
| `document/nodes/payload/<sha256>.json` | Large journal entry payloads ≥ 512 chars (listed in revision schema 2+ `payloads`) |
| `document/overrides/<sha256>.json` | Generated overrides (`generated_override`) and journal positions |
| `document/clips/<sha256>.json` | Motion clips (`motions`), generated motion settings (`motionPresets`), motion sources (`motionSources`), expressions (`expressions`), and poses (`pose`) |
| `document/bakes/<sha256>.bin` | Simulation bake results (`PackedJson`, listed in revision schema 4 `bakes`) |
| `assets/` | Deduplicated RGBA rasters (PNG, preserving RGB under transparent pixels) |
| `auxiliary/` | Staged assets (`assets/`), observation maps (`views/`, `view-images/`), reference registration (`workflow/`), and task records (`tasks.json`) |
| `workspace.json` | Persistent UI state, original source descriptor (`originalSource`), asset catalog (`assetCatalog`), and timeline aids (`timelineAids`) |
| `images/<hash>.png` | Journal images |
| `rig/objects/<sha256>.bin` | Binary rig objects (checkpoint-referenced objects and per-revision authored rig objects) |
| `rig/revisions/<revision>.json` | Optional per-revision authored-rig index |
| `cache/head/` | Optional deletable rebuild cache for HEAD (speeds up open; excluded from revision identity) |
| `thumbnail.png` | Optional Start-page preview (rest pose, long edge ≤ 256 px; not read on open) |

Document node kinds: `source` (source layers and groups), `generation-source` / `mesh-source` (generation and mesh input snapshots; legacy `placement-source` ignored on read), `layers` (visibility, soft-delete, classification, parent, mesh, and texture overrides), `settings`, `rig` (parameters, skeleton, swings, simulations, physics, hit areas, modifier stack), `journal` (authoring journal excluding overrides), `layout` (user tags, material links, generation state), `materials` (material library folders and items), and `document` (remaining top-level fields). `layout` and `materials` are only written when Layout state is present.

## Node and Revision Schemas

Node and revision schemas bump only when new fields are present; nodes without new fields remain byte-identical at their prior schema:

| Level | Applicable Node / Index | Introduced Fields |
| --- | --- | --- |
| Node 1 | Any node without the fields below | Base fields |
| Node 2 | `source` / extra sources, `layers`, `settings` | Floating-point layer `rect`, `textureOverrides`, `atlas`, `atlasArrangement` |
| Node 3 | `source` / extra sources | 2×3 affine layer transform `transform: [a, b, c, d, e, f]` (omitted for identity) |
| Node 4 | `layout` / `materials` | Reference images, reference layers & pins, drawings, material canvas & reference flags |
| Node 5 | `clips` | `expressions`, `pose`, clip `events` |
| Node 5 | `rig` | `hitAreas` (hit area list) |
| Node 5 | `settings` | `rig.eyeParts` (eye structure corrections) |
| Node 6 | `rig` | `modifierStack` (explicit ordered modifier stack, algorithm version, config, dormant overrides, `inputFingerprint`, etc.) |
| Node 6 | `clips` | Preserved stable filename `file` for applied motions |
| Node 7 | `clips` | Captured parameter ranges `captured_ranges` (`{min, max, repeat}`) for applied motions |
| Node 8 | `clips` | Motion source records `motionSources` |
| Revision 1 | Revision index | No external payloads |
| Revision 2 | Revision index | Externalized journal payloads `payloads` (referenced as `{"$payload": "<sha256>"}`) |
| Revision 3 | Revision index | Checkpoint-referenced rig objects `rig` (in `rig/objects/`) |
| Revision 4 | Revision index | Externalized simulation bakes `bakes` (referenced in `rig` node as `{"$bake": "<sha256>"}`) |

Reader bounds: general nodes 1–4, `settings` 1–5, `rig` 1–6, `clips` 1–8, revision index 1–4. Unknown node kinds or higher schemas are rejected on open rather than silently dropping data.

## Checkpoints, Authored Rigs, and Binary Encoding

- **Checkpoints (`rig_checkpoint`)**: Journal entry `{op, v:1, authored:{header, frame, deformers, meshes}, issues}` persists the authored rig index and merge issues in the journal; referenced objects live in `rig/objects/` as document content (see [Document Layer](DOCUMENT_LAYER.md#checkpoints-and-regeneration-merge)).
- **Authored rigs (`rig/revisions/`)**: Stores authored-rig indices for HEAD, branch tips, and checkpoint-free revisions (HEAD includes mesh-to-atlas/layer/neutral-bounds maps, face parameters, and `binding_key`). Can be disabled with `-Dpsd2live.materializedRigs=false`. Imported CMO3 models do not write authored rigs.
- **Binary object encoding (`RigIrBinary` / `RigIrObjects`)**: Each object is a binary IR frame, single deformer, or single mesh (raw float bits), deduplicated by byte SHA-256:
  - Reads all versions from `RigIrObjects.MIN_VERSION` (4) upward;
  - Version 5 byte-planes float arrays for better DEFLATE compression; version 6 adds hit areas; current max is **7** (stores motion events, non-parameter tracks, and per-track fades; objects without new fields still write version 6 for compatibility).
- **HEAD cache (`cache/head/`)**: Stores HEAD's skeleton bake (`skeleton-bake.bin`, ≤ 64 MB) and manifest validated against revision, `Compiler.version`, `ProjectHeadCache.GENERATOR`, locale, and `SkeletonRig.BAKE_VERSION`. Mismatches are discarded cleanly and fall back to full build; disable with `-Dpsd2live.headCache=false`.

## Packed JSON and Core Substructures

- **Packed JSON (`PackedJson`, `document/bakes/<sha256>.bin`)**: Losslessly stores large float arrays inside simulation bakes. Magic `P2LJ`, version 1, big-endian integers; arrays of length ≥ 8 with canonical float32 text are replaced in JSON by `{"$f32": index}` with raw byte-planed floats appended after the JSON text.
- **Skeleton substructure (`rigEdits.skeleton`)**: Currently version **11** (independent of archive v2), storing explicit `connected`, `parameterOverride`, `mirror`, `ik`, `symmetryAxisX`, `savedPoses`, `ikTargets`, and triangle-interpolated `manualWeights`. Older versions populate defaults.
- **Texture and atlas fields** (see [Document Layer](DOCUMENT_LAYER.md#per-layer-sizing-atlas-and-painting)):
  - Source layer `rect: [left, top, width, height]` (floating-point canvas rect, omitted when equal to integer bounds);
  - `textureOverrides: {<layerId>: {density?, lock?, pin?: {page, x, y}}}` (in `layers` node);
  - `atlas: {pageSize, maxPages, padding}` and `atlasArrangement: {fitStep, tiles: {<layerId>: {page, x, y, rotation?, footprint?}}}` (in `settings` node).

## Authoring Journal and Source Snapshots

The ordered journal `rigEdits.authoringJournal` records replayable edit commands; legacy static fields replay in their original order without rewriting history nodes:

- **Standard and structural commands**: Parameter create/update/delete, standalone warp creation (`warp`), and channel/geometry keyform edits (`canvas_geometry` v2 uses sparse quantized deltas) replay in commit order.
- **Mesh creation and replacement**: `canvas_mesh_create` records newly created meshes absent from generation inputs; `canvas_mesh_rebuild` records topology replacement and interpolation source; `mesh_generation_baseline` records the mesh generation baseline.
- **Splits and deletion**: Splits on generated models write `art_primitive` followed immediately by `rig_checkpoint`; true layer deletion writes `layer_delete` preceded by a checkpoint; legacy `canvas_source_partition` / `canvas_depth_split` and soft-delete `deletedLayerIds` (with `layer_membership` markers) are read-only for compatibility.
- **Additional source snapshots**: Optional `generationSource` (frozen generation input shapes) and `meshSource` (explicit mesh rebuild / lip outline input) share deduplicated PNG blobs with `source`.

## v1 Compatibility, Working Directory, and Recovery

- **v1 migration**: v1 archives (full per-revision snapshots under `workspace/<projectId>/history/snapshots/`) still open losslessly; the next save upgrades automatically to v2 while keeping a `<name>.v1.psd2live` backup alongside.
- **Working directory optimization**: Opening v2 decodes only HEAD on startup and other revisions lazily. Working directory `archive/` mirrors reuse split v2 nodes; `history/journal/` and `history/bakes/` share chunks across revisions; PNGs reuse hard links to avoid re-encoding.
- **Original source and recovery**: Importing PSD/CMO3 copies raw bytes into `sources/<sha256>.<ext>` and records `originalSource` in `workspace.json`. Auto-recovery writes `recovery.json` (schema `version: 1`) capturing load identity, HEAD, persistent pose, and tasks, cleaned up on normal save or discard.

## Validation Boundaries and Entry Points

- **Validation boundaries**: Open verifies archive version (1 or 2), manifest, all file and node hashes, schema upper bounds, payload/bake/rig-object references, and HEAD; rejects duplicate entries and path traversal; unpack limits are 1,000,000 entries and 64 GiB uncompressed data.
- **Entry points**: UI Import PSD (`Ctrl+Shift+O`), Open (`Ctrl+O`), Save / Save As (`Ctrl+S` / `Ctrl+Shift+S`); MCP provides `project_save`, `project_save_as`, `project_open`, `history_checkpoint`, `history_list`, and `history_checkout`.

Implementation: [ProjectArchive](../../../src/main/kotlin/io/github/psd2live/project/ProjectArchive.kt) · [ProjectFormatV2](../../../src/main/kotlin/io/github/psd2live/project/ProjectFormatV2.kt) · [ProjectRepository](../../../src/main/kotlin/io/github/psd2live/project/ProjectRepository.kt) · [WorkspaceStore](../../../src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)
