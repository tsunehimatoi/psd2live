<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/PROJECT_FORMAT.md) · **English** · [한국어](../../ko/spec/PROJECT_FORMAT.md) · [日本語](../../ja/spec/PROJECT_FORMAT.md)

# Project Format v3

[Documentation](../README.md) · [Document Layer](DOCUMENT_LAYER.md) · [Algorithm Plugin Protocol](ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP Authoring](../agent/MCP_AUTHORING.md)

`.psd2live` is an unencrypted project container storing all source assets, authoring state, branching history, and lightweight embedded plugins required to continue editing without depending on external PSD paths. Export reports (`.psd2live.json`) are not project archives.

## Container Encoding and Incremental Save

- **Outer `STORED` ZIP**: Every v3 outer ZIP entry is written with `STORED` compression to eliminate double compression and allow O(1) random seeking. Entries are sorted by name, `manifest.json` is always the final entry, and ZIP64 is used automatically when classic ZIP limits are exceeded.
- **Seekable Zstd Packfiles**: Content-addressed objects live in `objects/pack/pack-<id>.p2lp` (data frames) and `.p2li` (sorted 256-bucket fan-out index). Frames use Zstd compression with automatic pure-JVM Deflate fallback when native JNI is unavailable; float arrays use IEEE-754 byte-shuffle encoding (`BINARY_FLOAT_JSON`) for higher compression ratios.
- **Incremental Save and Auto-Repack**: Saving back to an open v3 project uses **Append-Only ZIP**, leaving unchanged entries (original PSD, existing packfiles, `assets/`, etc.) untouched in place while appending only new delta objects, updated metadata, a new Central Directory, and EOCD with incremental verification. Full compaction/repack runs automatically when the pack count exceeds 8, the loose object ratio exceeds 20%, or dead space exceeds 20% (and at least 1 MiB).
- **Atomic Commit and Crash Recovery**: Full rewrites/repacks write to a sibling temporary file, `fsync`, verify the full SHA-256 manifest inventory, and atomically replace the target. Append-only saves never overwrite previously committed bytes and recover from interrupted writes by truncating back to the previous valid commit via a sibling recovery journal (with EOCD tail-scan fallback).

## Archive Layout (v3)

| Path | Contents |
| --- | --- |
| `manifest.json` | 3-layer version governance manifest, project UUID, plugin references, and SHA-256 inventory of all entries |
| `objects/pack/pack-<id>.p2lp` / `.p2li` | Seekable Zstd packfiles and sorted indices storing commits, trees, document blobs, and bakes |
| `objects/loose/` | Optional loose content-addressed objects not yet merged into a packfile |
| `history/index.p2li` | Precomputed commit topology index enabling O(HEAD) cold open |
| `refs/HEAD` | Current head node, active branch, and node order |
| `refs/heads/<branch>` / `refs/tags/<tag>` | Git-compatible branch and tag references |
| `refs/reflog.json` | Reference update log for history recovery and GC |
| `plugins/index.json` | Referenced plugin inventory (including embed policy and declarative external artifact refs) |
| `plugins/<sha256>.p2lplugin` | Deduplicated lightweight embedded plugin packages (`<= 10 MB` cap, read lazily on demand) |
| `source/original.psd` or `original.cmo3` | Original imported source file (image-created projects synthesize a PSD from root history source) |
| `assets/` | Deduplicated RGBA rasters (PNG, preserving RGB under transparent pixels) |
| `auxiliary/` | Staged assets, view mappings, reference registrations, and task records |
| `workspace.json` | Persistent UI state, original source descriptor, asset catalog, and timeline aids |
| `images/<hash>.png` | Images of the log entries in `workspace.json` |
| `rig/objects/<sha256>.bin` | Authored rig binary objects (`RigIrBinary`) |
| `rig/revisions/<revision>.json` | Optional per-revision authored rig index |
| `cache/head/` | Optional rebuildable head revision cache (accelerates open only; not part of revision identity) |
| `thumbnail.png` | Optional Start Page preview (rest pose, long edge ≤ 256 px; skipped on open) |

## Fine-Grained Merkle Tree

Each revision snapshot is split into a hierarchy of content-addressed trees and blobs so unchanged subtrees are shared verbatim across commits:

- **Root tree**: `document`, `source`, `layers`, `settings`, `layout`, `assets` (all images and drawings), `scene` (its `meshes` split per mesh), `atlas`, and `rig`.
- **`rig` subtree**: Split by domain into `core`, `modifierStack` (split per instance), `landmarks` (first-class `MetaRigLandmarks` facial landmarks), `physics`, `swings`, `interiorEffects`, `hitAreas`, `clips`, `simulations` (with externalized `bakes`), and `extensions` (the remaining fields, such as `generatorOverrides`).
- **Session Undo vs. Lightweight Milestone Save**: Separates in-memory session undo from persisted milestones. Default saves write lightweight milestones and skip transient draft nodes to keep archives compact; full session history can be enabled explicitly in save settings or the Project Storage panel.
- **Four-Ledger Storage Governance & Reclamation**: Archive objects track reachability across four ledgers—embedded plugins, deleted-layer rasters, persisted rig objects, and Merkle content chunks. Compaction and GC automatically reclaim unreachable objects, and the dockable **Project Storage** workspace panel displays space breakdown with one-click cache cleanup and reclamation.

## Three-Layer Version Governance

`manifest.json` separates compatibility into three independent layers so local schema additions never break the container format:

1. **Container version (`containerVersion` / `minReaderVersion`)**: Currently `3`; bumped only on incompatible container or packfile layout changes. Readers below `minReaderVersion` refuse to open and prompt an upgrade.
2. **Capability declarations (`requiredCapabilities` / `optionalCapabilities`)**:
   - `requiredCapabilities` (strictly rejected if unknown): `pack.zstd.v1`, `pack.deflate.v1`, `tree.rig-split.v1`, `journal.chunked.v1` (accepted, but no longer written), `encoding.binary-float.v1`.
   - `optionalCapabilities` (safely ignored if unknown): `cache.head.v1`, `index.history.v1`, `refs.git.v1`, `embedded_plugins_v1`.
3. **Subtree schema registry (`schemaRegistry`)**: Independent monotonically increasing integer versions per logical subtree (`document`, `source`, `layers`, `settings`, `layout`, `assets`, `scene`, `atlas`, `rig.core`, `rig.modifiers`, `rig.physics`, `rig.clips`, `rig.simulations`, etc.). Newer unknown subtree versions are rejected rather than silently dropping data.

## Embedded Lightweight Plugins vs External-Only Heavy Plugins

v3 archives separate plugin payloads into two policies in `plugins/index.json`:

- **Embedded lightweight plugins (`embed-if-lightweight`)**: Non-builtin plugins `<= 10 MB` are lazily packaged into `plugins/<sha256>.p2lplugin` on save. Opening a project never pre-extracts them; bytes are read lazily only when trusted and needed for evaluation. Running history GC or repack prunes embedded blobs no longer referenced by any reachable commit.
- **External-only heavy plugins (`external-only`)**: AI models, Python runtimes, and packages exceeding 10 MB are never embedded into `.psd2live`. Only lightweight metadata and declarative `externalArtifacts` (`artifactId`, `sha256`, `sourceRef`, `sizeBytes`, `kind`) are stored. When local artifacts are absent, the project still previews, edits other parts, and exports using materialized output.

See [Algorithm Plugin Protocol & Contract](ALGORITHM_PLUGIN_PROTOCOL.md#5-trust-registry-and-untrusted-plugin-confirmation) for trust verification and untrusted plugin approval.

## Authored Rigs and Core Substructures

- **Authored rigs (`rig/revisions/`)**: Store authored rig indices at HEAD and branch tips to enable offline preview, materialized fallback, and export; toggleable via `-Dpsd2live.materializedRigs=false`. Imported CMO3 models omit authored rigs.
- **Binary object encoding (`RigIrBinary`)**: Content-addressed by SHA-256, reads versions 4–12. An object is written in the lowest version that holds its fields, from 6 up.
- **Packed JSON (`PackedJson`)**: Magic `P2LJ`, version 1, storing large float32 arrays in simulation bakes losslessly.
- **Head cache (`cache/head/`)**: Stores head revision skeleton bakes (64 MB cap), validated against revision and compiler version; discarded and rebuilt on mismatch (`-Dpsd2live.headCache=false` disables).

## WAL Crash Recovery and Unsaved Boundaries

- **Local workspace WAL (`refs/WAL`)**: Every commit appends one CRC32-verified NDJSON line (`<crc32>|<json>\n`) to `refs/WAL` in the local working store. After an abnormal exit, recovery replays all valid records in order and ignores any half-written or corrupt trailing line; normal saves truncate the WAL.
- **Recovery checkpoint**: `recovery.json` records loading identity, HEAD, persistent pose, and tasks, and is cleared on clean save or discard.
- **Unsaved boundary (`*`)**: Source art, model edits, generation/export settings, history switches, parameter poses/locks, snapshots, canvas visibility, assets, and workspace structure mark the project unsaved. Selection, camera, edit/preview mode, layout, playback state, and live preview frames do not.

## Legacy v1 / v2 Compatibility and Conversion

- **Current state only**: A v1 or v2 project is converted to v3 once. The state it was saved in (HEAD) becomes the single history node of the new project; its earlier revisions and branches stay only in the original file.
- **Edits left out**: Edits that no longer fit, such as those of a mesh whose vertices have changed, are left out. `p2l migrate` lists them, the app writes them to its log.
- **Earlier v3 projects**: Edits used to be kept as a journal with checkpoints (`rig.journal`, `rig_checkpoint`) and replayed; now they are applied to `scene` directly. A v3 project that still holds a journal or another retired subtree is converted in the same way.
- **Verification and atomic replacement**: The new archive is written to a temporary file, checked against its SHA-256 inventory, and only then moved into place. The result is not compared with the original, so look the converted project over before you delete the backup.
- **Original file handling**:
  - **Keep backup (default)**: Copies the original to `<stem>.bak.psd2live` beside it, or to `.bak2`, `.bak3` and so on when another file has that name.
  - **Clean up**: The converted project replaces the original and no copy is kept, so the earlier history is lost.
  - **Compatibility mode**: Converts and opens a temporary copy; the file on disk is not modified.

## Validation Boundaries and Entry Points

- **Validation boundaries**: Opening validates container version (1, 2, or 3), 3-layer governance declarations, all entry and object hashes, reference integrity, and HEAD; duplicate entries and path traversal are rejected; extraction limits are 1,000,000 entries and 64 GiB uncompressed bytes.
- **UI entry points**: Import PSD (`Ctrl+Shift+O`), Open (`Ctrl+O`), Save / Save As (`Ctrl+S` / `Ctrl+Shift+S`), the dockable **Project Storage** panel (inspect breakdown, clear caches, and reclaim unused data), and **Settings → Project & History** for milestone/full-history policy, repack, branch pruning, and cold-history squashing.
- **MCP entry points**: `project_save`, `project_save_as`, `project_open`, `history_checkpoint`, `history_list`, `history_checkout`, and Git history operations `history_log`, `history_status`, `history_branch`, `history_tag`, `history_diff`, `history_cherry_pick`, `history_reset`, `history_squash`, `history_gc`.

Implementation: [ProjectFormatV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectFormatV3.kt) · [PackFileV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/PackFileV3.kt) · [MerkleTreeV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/MerkleTreeV3.kt) · [ProjectVersionGovernance](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectVersionGovernance.kt) · [ProjectEmbeddedPlugins](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectEmbeddedPlugins.kt) · [ProjectMigrationGateway](../../../modules/app-core/src/main/kotlin/io/github/psd2live/migration/ProjectMigrationGateway.kt) · [LegacyProjectConverter](../../../modules/app-core/src/main/kotlin/io/github/psd2live/migration/legacy/LegacyProjectConverter.kt) · [ProjectRepository](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectRepository.kt)
