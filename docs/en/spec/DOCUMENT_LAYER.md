<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DOCUMENT_LAYER.md) · **English** · [한국어](../../ko/spec/DOCUMENT_LAYER.md) · [日本語](../../ja/spec/DOCUMENT_LAYER.md)

# Document Layer: State, Build Routes, and Generated Content

[Documentation](../README.md) · [Project Format](PROJECT_FORMAT.md) · [Deformers & Parameters](DEFORMER_AND_PARAMETER_SPEC.md) · [Modifiers & Manual Edits](MODIFIER_AUTHORING_AND_APPLY.md)

A project is its `WorkspaceDocument`: the artwork, the authored rig, the atlas, and the settings of everything generated on top of them. `PuppetModel` is not persistent state; it is built from the document. Edits change the document itself, so there is no edit journal to replay. Projects that still hold one are [converted](PROJECT_FORMAT.md#legacy-v1--v2-compatibility-and-conversion) before they open.

## Document State

| Part | Contents |
| --- | --- |
| `source` and its overrides | Source layers as references into `assets`, with the user's classification, visibility, parent, and mesh settings per layer |
| `assets` (`AssetPool`) | Every image and vector drawing |
| `scene` (`SceneState`) | The authored rig: parts, deformers, ArtMeshes, parameters and their tree, keyforms, glue, deform paths, vertex groups, and reference images |
| `atlas` (`AtlasState`) | Packing mode and configuration, per-island overrides, and the solved layout |
| `rigEdits` (`RigEditOverlay`) | What is generated on the scene or kept beside it: modifier stack, skeleton, swings, simulations, interior effects, overrides of generated keyforms, motions, physics, expressions, and pose |
| `settings`, `layout` | Generation and export settings; tags, generation state, and reference layers |

Texture coordinates of an ArtMesh count in pixels of its asset, not of an atlas page. Repacking the atlas therefore never changes the scene.

## Build Routes

`WorkspacePreviewBuilder` builds the model by one of three routes:

| Document | Route |
| --- | --- |
| A scene with content and no modifier instances | `PSD2LivePipeline.buildPreviewFromScene` maps the scene onto the atlas. `RigBuilder` does not run. |
| A modifier stack in any other case | `RigModifierPipeline` builds the base from the scene, or from the source art while the scene has no meshes, and evaluates the modifiers on it |
| No scene and no stack | `RigBuilder` generates the rig from the source art and the settings |

- **Additions to a scene**: Without a stack and with an atlas of its own (not `EXTERNAL`), the first route adds what the scene does not contain yet: the skeleton, then swings, simulations, and interior effects, then the user's overrides of their keyforms, and last the see-through copies over the bangs.
- **Modifier stack**: Its stages, manual edits, and applying are described in [Modifiers & Manual Edits](MODIFIER_AUTHORING_AND_APPLY.md). `RigModifierPipeline` rejects swings, simulations, and interior effects in `rigEdits`; in a stack, swings and simulations are modifiers.

## Where Edits Land

- **Scene**: Without modifier instances, an edit changes `scene` directly through `SceneMutations` and `SceneCommandApplier`.
- **Modifier stage**: With modifier instances, an edit is recorded on the stage it was made on. What belongs to no modifier goes to the scene.
- **Override**: An edit of a keyform that a swing, simulation, or interior effect generates is kept as an override; see [Generated Overrides](#generated-overrides).
- **See-through copies**: `SeeThroughLayers` makes the copies of brows and eyes over the bangs anew on every build. Edits that refer to a copy are rejected with `generated_copy`.
- **Meshes with an interior effect**: An edit that changes the rest shape or topology of such a mesh bakes the effect again in the same step.

## Skeleton Skinning

- **With a modifier stack**: `rigEdits.skeleton` stores the joints and rest-space weights, and the `skeleton.skin` instance sets where in the stack they act on the geometry. A stack from before this modifier gets the instance when the project is loaded, unless the instance was removed or applied.
- **Without a stack**: `SkeletonRig` bakes the skeleton into the model, unless the scene already contains its bones.

## Generators and Ownership

`DocumentGenerators.graph` lists the generators of a document with what each reads and owns. It gives the order in which swings, simulations, and interior effects run, and it tells which generator owns a keyform that the user edits. It does not decide what to build again. Objects are named `document:<part>`, `rig:<stage>`, `parameter:<id>`, and `keyform:<warp|mesh>:<target>@<parameter>`.

| Node | Reads | Owns |
| --- | --- | --- |
| `rig.footprints` | Source art, settings, per-layer mesh settings | `rig:footprints` |
| `rig.scaffold` | `rig:footprints`, layer classification, settings, skeleton | `rig:scaffold` |
| `rig.meshes`, or `mesh:<layer>` per layer | `rig:scaffold`, layer pixels, classification, mesh settings | The layer meshes |
| `rig` | Layer meshes, `rig:scaffold`, source art, settings, classification | `rig:base` |
| `skeleton` | `rig:base`, skeleton | `rig:skeleton` |
| `journal` | `rig:skeleton` | `rig:authored`, the rig with the user's edits. The name remains from the former edit journal. |
| `swing:<id>` | `rig:authored`, swing settings | Its parameters and their keyforms on the target warps |
| `simulation:<id>` | `rig:authored`, simulation settings and bake | Its parameters and their keyforms on the baked meshes |
| `interiorEffect:<id>` | `rig:authored`, effect settings, source parameters | Its parameters and their keyforms on the target mesh |
| `modifier:<id>` | The stage before it, modifier settings | What the modifier wrote in the last evaluation |
| `overrides` | Generated keyforms, override records | `rig:final` |
| `seeThrough` | `rig:final`, settings | `rig:seeThrough` |
| `physics` | `rig:final`, `rig:seeThrough`, generated parameters, physics, skeleton | `physics` |
| `motions` | `rig:final`, `rig:seeThrough`, `physics`, motions, skeleton | `motions` |

- **Single owner**: When two swings or simulations claim the same parameter or keyform, the first keeps it. An interior effect that claims one with an owner is refused. A later modifier takes over what it rewrites.
- **Reuse**: A swing, simulation, or interior effect depends only on its settings and the part of the rig it reads. `GeneratorReuse` applies its last output again while both are unchanged.

## Generating Again

- **`rig_generate` without a stack**: The rig is generated from the source art and merged into the scene. Existing meshes keep their ID, geometry, and parent, and layers placed since the last generation get meshes. A layer whose image was replaced is meshed again. Generated parts, deformers, and parameters replace those with the same ID, and generated keyforms replace those of the same target; the others stay, as do reference images, hit areas, motions, and physics. Glue, deform paths, vertex groups, and parameter links are taken from the new rig, so manual ones are lost.
- **`rig_generate` with a stack**: Layers without a mesh get one, and the preset group adds modifiers for meshes that no modifier covers yet.
- **Recipe**: Changing `changes.rig` in a project without a stack builds the scene anew from the source art. Only the reference images are carried over; manual edits of the scene are not.
- **Classification**: A new classification of a generated layer waits in `pendingClassifications` until the next `rig_generate`.
- **Kept for compatibility**: `rig_update_generation` is accepted and changes nothing, and `quality.regeneration` in `workspace_inspect` never has findings.

## Generated Overrides

- **Capture**: An edit at a keyform where a parameter of a swing, simulation, or interior effect is away from its default is recorded as a `generated_override` in `rigEdits.generatorOverrides`. The record holds the generated form at the time of the edit and the user's form. It covers geometry, Bezier handles, keyform `set`, opacity, draw order, and colors. Corrections of a modifier's output are stored in the stack.
- **Merge**: After the generators have run, `GeneratedOverrides` merges each record per control point, vertex, or channel component. Points the user left alone follow the generator, points the generator left alone keep the user's value, and where both changed, the user's value wins and a conflict is reported.
- **Refused edits**: `GeneratedOverrides.ownedWrites` rejects edits that cannot become an override: keeping the children in place, copying a generated keyform or copying onto one, and adding or deleting keys on the generator's own parameter.
- **Generated parameters**: A parameter that a generator adds cannot be deleted on its own (`owned_by_generator`); remove the generator instead.
- **Reports**: `quality.overrides` in `workspace_inspect` lists `GENERATED_OVERRIDE_CONFLICT`, `GENERATED_OVERRIDE_ORPHANED` (with the reason `missing_keyform` or `shape_mismatch`), and `SEE_THROUGH_DROPPED` for copies over the bangs that could not be made. None of them blocks an edit or export.

## Determinism and Caching

- **Deterministic IDs**: `StableIds` derives the IDs of rig objects that a request creates without naming them from the request itself; a taken ID gets `_2`, `_3`, and so on. The same request on the same document gives the same IDs, so a dry run and its commit agree.
- **Rig stages**: `RigBuilder` runs in stages (`footprint`, `deformers`, `lean`, `mesh`, `channels`, `lips`, and `bound`). `RigStageCache` keeps the output of each stage by exactly what the stage reads, so changing one layer's mesh settings rebuilds that layer's mesh.
- **Skeleton**: The skeleton is baked before `UvBinding` maps the rig to atlas pages, so repacking the atlas never bakes it again. `SkeletonRig` caches whole bakes and the skinning of each mesh, and `SkeletonMeshRefine` caches the vertices added at joints.
- **Modifier stack**: `WorkspaceBuildPlanner` decides which cached modifier outputs a rebuild may check. Each cache still compares its own full key.
- **Atlas**: `AtlasBuildCache` keeps solved and baked pages. Its key leaves out rest positions, deformers, keyforms, and parameters, so editing them never packs the atlas again.
- **Motions and export**: `MotionPresets` caches generated motions by skeleton and settings, and `Moc3Target` caches unchanged physics, motion, and expression files. The editor preview uses the quickly encoded `AtlasPage.previewPng` and exports use `AtlasPage.png`; both hold the same pixels.

## Per-Layer Sizing, Atlas, and Painting

- **Canvas rectangle and raster** (`LayerSpace`): A layer's place on the canvas is a floating-point `rect`, independent of its raster size; their ratio is the layer's density. Analysis and classification read the layer at canvas resolution (`CanvasDensityLayer`). Mesh outlines do so too under `meshTrace = CANVAS`; under `TEXTURE`, the default for new projects, they are traced in the layer's own pixels. Limits (`LayerSizeBudget`): raster and canvas view at most 16 MP each, density at most 256 px/unit per axis, rectangle at least 0.5 units per axis.
- **Atlas modes** (`AtlasMode`): `AUTO` packs again when the silhouettes change. `MANUAL` keeps existing placements; `atlas_set_tile` and `atlas_pack` switch to it. `EXTERNAL` uses the pages of an imported model as they are until `atlas_take_over`. All packing goes through `AtlasEngine`. Edits that would make kept tiles collide or leave the page are rejected by `WorkspaceTextureEdits.requireKept` with `tile_collides`.
- **Whole-layer transform** (`layer_transform`): Moves the layer's meshes and stores a 2×3 affine `LayerTransform` on the layer. Pixels, atlas tile, and texture coordinates stay, and generation does not read the transform.
- **Painting** (`PaintSpace`): Painting works in the layer's own pixels, at the layer's density.
- **Image replacement** (`LayerImageReplace`): The layer keeps its canvas rectangle, and its mesh unless `rebuild_mesh` is set. A generated layer is marked so that the next `rig_generate` can mesh it again.

## Splitting Layers

- **Polygon, components, and curves** (`source_split_polygon`, `source_split_components`, `source_split_curves`): The pieces replace the layer, each with its own asset and a new mesh that keeps the parent deformer, part, and draw order. Keyforms, deform paths, vertex groups, and glue of the split mesh are not carried over. Hit areas and modifier targets follow to the pieces.
- **Front and back** (`source_split_depth`): Both slices copy the mesh and its pixels and are welded vertex by vertex. Keyforms, deform paths, vertex groups, and glue go to the back slice.

## Interior Effects

Interior effects work in projects without a modifier stack:

- `NativeInteriorEffect` stores the recipe, the baked blend shapes, and the physics groups of one mesh in `rigEdits.interiorEffects`.
- Existing source parameters are only read; the effect owns the parameters it creates.
- The UI and MCP share `interior_put` and `interior_delete`. Trying an effect in the editor writes nothing to the document.
- An effect whose mesh, pixels, or source parameters have changed is not applied, and the export reports it. Parameters that only disabled or inactive effects use are left out of exported copies, never out of the project.

Implementation: [WorkspaceDocument](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/WorkspaceDocument.kt) · [WorkspacePreviewBuilder](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/media/WorkspacePreviewBuilder.kt) · [WorkspaceDocumentEdits](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/commands/WorkspaceDocumentEdits.kt) · [DocumentGenerators](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/rig/DocumentGenerators.kt) · [GeneratedOverrides](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/rig/GeneratedOverrides.kt) · [WorkspaceGenerationEdits](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/edits/WorkspaceGenerationEdits.kt)
