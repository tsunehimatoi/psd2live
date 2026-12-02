<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DOCUMENT_LAYER.md) · **English** · [한국어](../../ko/spec/DOCUMENT_LAYER.md) · [日本語](../../ja/spec/DOCUMENT_LAYER.md)

# Document Layer: Generators, Overrides, and Rebuild Invariants

[Documentation](../README.md) · [Project Format](PROJECT_FORMAT.md) · [Deformers & Parameters](DEFORMER_AND_PARAMETER_SPEC.md) · [Modifiers & Manual Edits](MODIFIER_AUTHORING_AND_APPLY.md)

PSD2Live models a project as "intent + user overrides". `PuppetModel` is not persistent state; it is derived deterministically by rebuilding and replaying `WorkspaceDocument` (source image, layer overrides, `RigEditOverlay`, settings, and mesh overrides).

## Skeleton skinning

With an explicit modifier stack, `rigEdits.skeleton` stores the editable joints and rest-space weights. The `skeleton.skin` instance defines when they affect geometry. Older explicit stacks acquire the instance on load. Stackless documents use the legacy replay sequence below. The compiled binding supplies diagnostics and folded rotations for advanced runtime export.

## Core Infrastructure

| Module / Class | Location | Responsibility |
| --- | --- | --- |
| `ContentHash` | `:format-compile` (MIT) | Length-delimited SHA-256 hashing of canonical text and IR values |
| `GeneratorGraph` | `:format-compile` (MIT) | Generator read/write dependency declarations, topological sort, cycle validation, and single-owner enforcement |
| `GenerationCache` | `:format-compile` (MIT) | Input content-hash keyed LRU cache; misses are computed outside the lock |
| `ThreeWayMerge` | `:format-compile` (MIT) | Per-key three-way merge: untouched keys follow the generator, generator-unchanged keys keep user values, two-sided conflicts keep user values and report |
| `DocumentGenerators` | Root `core` | Registers the project generator dependency graph, computes invalidation sets, and provides object-level output reuse (`GeneratorReuse`) |
| `GeneratedOverrides` | Root `core` | Captures edits on generator-owned keyforms as `generated_override` and three-way merges them after all generators |
| `RigCheckpoint` / `RigRegeneration` | Root `core` | Authored-rig checkpoints, regeneration three-way merge, and merge quality reporting |
| `MaterializedRigStore` | Root `project` | Saves and reuses authored-rig objects per revision |

Framework components in `:format-compile` remain MIT-licensed and never depend on GPL modules.

## Generator Dependency Graph and Replay Order

`DocumentGenerators.graph` decomposes project rebuilds into ordered nodes (object ID conventions: `document:<part>`, `rig:<stage>`, `parameter:<id>`, `keyform:<warp|mesh>:<target>@<param>`):

| Node | Primary Reads | Owned Outputs |
| --- | --- | --- |
| `rig.footprints` | Source image, settings, per-layer mesh settings | `rig:footprints` |
| `rig.scaffold` | `rig:footprints`, layer classification, settings, skeleton definition | `rig:scaffold` |
| `mesh:<layer>` | `rig:scaffold`, layer pixels, classification, mesh settings | `rig:mesh:<layer>` |
| `rig` | Per-layer meshes, `rig:scaffold`, source image, settings, classification | `rig:base` |
| `skeleton` | `rig:base`, skeleton definition | `rig:skeleton` |
| `journal` | `rig:skeleton`, authoring journal | `rig:authored` |
| `skeleton.skin` | `rig:authored`, skeleton definition (only for journal-reparented skeleton-bound meshes) | Keyforms on bone and pose parameters for those meshes |
| `swing:<id>` | `rig:authored`, swing config | Swing parameters and keyforms on target warps |
| `simulation:<id>` | `rig:authored`, simulation config and bake | Mode parameters and keyforms on baked meshes |
| `interiorEffect:<id>` | `rig:authored`, interior effect config | Effect parameters and target mesh axes |
| `overrides` | All generated keyforms, override records, generator set | `rig:final` |
| `seeThrough` | `rig:final`, see-through settings | `rig:seeThrough` (see-through brow/eye copies and bangs windows) |
| `physics` | `rig:final`, `rig:seeThrough`, generated parameters, physics and skeleton settings | `physics` |
| `motions` | `rig:final`, `rig:seeThrough`, `physics`, motion and skeleton settings | `motions` |

Key invariants:

- **Single owner**: If multiple generators claim the same parameter, the first retains ownership and conflicts are reported by the generator.
- **Topological replay**: `RigEditOverlay.applyTo` runs in two phases — first completing the authored stage (`replayAuthored`), then running `skeleton.skin`, swings, simulations, interior effects, override merge, see-through copies, and deferred panel edits in topological order (`finish`).
- **Minimal invalidation**: `DocumentGenerators.stale(before, after)` marks only nodes reading changed inputs and their downstream dependents; at runtime `GeneratorReuse` also reuses unchanged generator patches by object-level read sets.
- **See-through boundary**: `SeeThroughLayers` generates copies and bangs windows only in the finished rig. Copies do not exist in the authored rig; document edits referencing them are rejected with `generated_copy`, while preview drags sync appearance via `SeeThroughLayers.refresh`.

## Checkpoints and Regeneration Merge

Journal replay requires a stable base rig. When generation inputs change or the journal grows past a threshold, checkpoints (`rig_checkpoint`) avoid replaying old logs onto a shifted base:

- **Regeneration merge**: When generation settings, layer classification, skeleton, parent/draw-order overrides, or splits change the base rig (`G → G′`), `RigRegeneration.merge` performs a three-way merge of old base `G`, new base `G′`, and current authored state `M`, writing the result and `G′` snapshot into `rig_checkpoint`. Merge issues surface via `RegenerationQuality` under `quality.regeneration` in `workspace_inspect`. Call `workspace_preview_regeneration` to dry-run before committing.
- **Periodic checkpoints**: For generated models, a checkpoint of the current authored rig is automatically written before the first edit and every `RigEditOverlay.CHECKPOINT_INTERVAL` (32) journal entries after the last checkpoint. Subsequent builds replay directly from the latest checkpoint without regenerating the base rig.
- **Unchanged finish phase**: Regardless of checkpoints, `generated_override` and deferred panel edits still scan the full journal and apply after all generators.
- **Preset settings drafts**: UI sliders, numeric fields, and toggles coalesce continuous input via `WorkspaceSettingsIntent.patchSettings` and `WorkspaceSettingsDraft`, committing a single history node through `WorkspaceDraftQueue` and runtime CAS; no-op edits add no history.

## Generated Overrides

- **Capture rules**: When an edit occurs at keyform coordinates where any generator-owned parameter deviates from its default, `GeneratedOverrides.capture` rewrites it on commit into `generated_override` (supporting canvas geometry, Bezier, rotation corrections, keyform `set`, and channel keyforms). Edits at default values still modify the rest pose and record as ordinary journal entries.
- **Unsupported rewrites**: Child-preserving edits, cross-generated-grid copy/paste, and adding/removing keys on generator axes cannot be represented as overrides and are rejected by `GeneratedOverrides.ownedWrites`.
- **Parameter adoption**: To use a generated parameter on another object, `GeneratedParameterAdoption` first creates that parameter in the journal with its current definition; the parameter then belongs to the document and the generator reuses it.
- **Issue reporting**: Inactive overrides during replay are recorded as `GeneratedOverrideIssue` (`conflict` or `orphaned`, with reasons `missing_keyform`, `shape_mismatch`, or `superseded`) and surfaced by `GeneratedOverrideQuality` (version 4, domain `overrides`) as structured findings (`GENERATED_OVERRIDE_CONFLICT`, `GENERATED_OVERRIDE_ORPHANED`, `SUPERSEDED_ENTRY_SKIPPED`, `SEE_THROUGH_DROPPED`) in the inspector and `quality.overrides` of `workspace_inspect`.

## Determinism, Caching, and Stage Boundaries

- **Deterministic IDs**: Newly created objects without explicit IDs derive deterministic IDs from request content via `StableIds` (colliding names receive `_2`, `_3`, etc.); eye/lip deform paths derive from mesh ID and role. Random UUIDs are forbidden.
- **Rig stage caching**: `RigBuilder.build` is staged into `footprint`, scaffold, `deformers`, facial `lean`, per-layer `mesh:<layer>`, `channels`, `lips`, and `bound` skeleton, cached in `RigStageCache` by each stage's minimal read set and `RasterDigest`.
- **Unbound rig & skeleton cache**: `RigBuilder` produces an unbound rig in canvas-unit offsets; the skeleton bakes on it before `UvBinding` / `LayerTexture` maps to current atlas UVs. Atlas repacking never triggers skeleton rebaking.
- **Two-level skeleton cache**: `SkeletonRig` caches full bakes (`BAKE_VERSION = "skeleton-7"`) and per-mesh skinning (`SKIN_VERSION = "skin-4"`) by read set, while joint refinement (`SkeletonMeshRefine`) caches independently. ARAP uses Reverse Cuthill-McKee ordering and envelope Cholesky factorization, writing parallel samples back in deterministic order regardless of thread count.
- **Journal-reparented meshes**: For skeleton-bound meshes reparented under a non-bone deformer by the journal (`SkeletonCanvasSkin`), the bake stage preserves joint refinement and welding without reparenting; the post-journal `skeleton.skin` node evaluates in canvas space and inverse-maps into the final parent space.
- **Motion & export caching**: Generated motions participate in `GenerationCache` by preset and skeleton definition; `Moc3Target` caches unchanged physics/motion sidecar text; editor preview uses lazy strip PNG encoding (`AtlasPage.previewPng`) while export uses canonical PNG (`AtlasPage.png`), decoding to identical pixels.

## Per-Layer Sizing, Atlas, and Painting

- **Canvas rect decoupled from raster** (`core/LayerSpace.kt`): A layer's canvas placement is defined by floating-point `rect`, while source pixel resolution is raster `W×H`; native density is their ratio. Analysis, classification, and outlines read the canvas-resolution view (`CanvasDensityLayer`) under `meshTrace = CANVAS`; under `meshTrace = TEXTURE` (default for new projects), mesh outlines read native texture density. Limits (`LayerSizeBudget`): single-layer raster and canvas view ≤ 16 MP each, native density ≤ 256 px/unit per axis, rect ≥ 0.5 units per axis.
- **Atlas layout** (`AtlasLayout`, `project/AtlasArrangement.kt`): Automatic packing uses deterministic MaxRects (`RectPack`) depending only on document content. When a saved `atlasArrangement` exists, non-colliding tiles stay in place, supporting rotation and grid-cell packing (`atlas_pack`). Dragging or density edits that displace kept tiles are rejected by `WorkspaceTextureEdits.requireKept` with `tile_collides`.
- **Whole-layer transform** (`layer_transform`): Layer frames (bounds and `rect`) anchor pixels and UVs; the 2×3 affine `LayerTransform` is stored on the layer and presented as an object-mode geometry record without triggering base-rig regeneration.
- **Painting and image replacement** (`core/PaintSpace.kt`, `core/LayerImageReplace.kt`): Painting operates in the layer's native raster density space without downsampling to canvas resolution. Mesh-preserving paint and image replacement swap pixels and freeze generation inputs as needed without altering existing meshes, keyforms, or bindings.

## Split Materialization and Legacy Replay Boundary

- **Split materialization (`art_primitive`)**: Polygon, connected-component, and front/back depth splits replace the original layer with part layers, migrate user edits onto the parts via regeneration three-way merge, and write a `rig_checkpoint` immediately after `art_primitive`. Generated original meshes write version 2 (`authored` empty; parts participate in future base generation and merges); journal-created non-generated meshes write version 1 (parts carry full user data). Referencing a superseded layer or mesh ID returns an error listing the current replacement IDs.
- **Legacy replay isolation (`core.legacy`)**: Old journals without checkpoints (legacy static fields, version 1 or authored-payload version 2 `art_primitive`, legacy migration entries `rig_generation_*` / `rig_mesh_activation`, legacy partition entries `canvas_source_partition` / `canvas_depth_split`) are replayed compatibly by `core.legacy` (`ArtPrimitiveReplay`, `ReplayCheckpoints`, `RigGenerationMigration`, `RigGenerationJournal`, `RigGenerationFrames`, `RigGenerationScaffold`, `RigGenerationTextures`, `RigMeshActivation`, `StubTolerance`, `VanishedParent`). Reading and history checkout never rewrite old entries; the first new edit continuing such a journal automatically writes a checkpoint at the end of the old journal, after which replay no longer enters legacy paths (guarded by `LegacyReplayBoundaryTest`).

## Interior Effect Generator

Optional `interiorEffect:<id>` nodes run after the authoring journal and before generated overrides:

- `NativeInteriorEffect` stores recipes, native blend fields, and physics groups in `rigEdits.interiorEffects`.
- Existing input parameters are read-only; generated parameters and target mesh axes obey single-owner rules, and recipe edits participate in invalidation.
- UI and MCP share `interior_put` and `interior_delete`; temporary test poses are not written to the document. Unused owned parameters of disabled or inactive effects are stripped only from export copies.
