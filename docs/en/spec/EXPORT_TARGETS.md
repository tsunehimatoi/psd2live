<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/EXPORT_TARGETS.md) · **English** · [한국어](../../ko/spec/EXPORT_TARGETS.md) · [日本語](../../ja/spec/EXPORT_TARGETS.md)

# Neutral Rig IR and Export Targets

[Documentation](../README.md) · [Runtime](RUNTIME.md) · [`.p2lrt` 2.0 Format](P2LRT_V2.md) · [Development & CLI](../guide/DEVELOPMENT.md)

All exports start from the same neutral rig IR (`RigIR`): the editor compiles the currently committed rig into IR, and each export target lowers that IR to its own format while writing a structured loss report listing every feature that could not be preserved losslessly.

## Module and License Boundaries

| Module | Contents | License |
| --- | --- | --- |
| `:format-model` | Neutral rig IR (`RigIR`): parameters, parts, warp/rotation deformers, meshes, keyforms, channels, blend shapes, glue, draw tree, texture pages, physics groups, motion clips, hit areas, expressions/poses, and editor metadata | MIT |
| `:format-compile` | Export framework (`ExportTarget`, `CapabilityProfile`, `LossEntry`, `ExportReport`, `Compiler`), parameter baking & cross-term error measurement (`ParameterBake`), keyframe reduction (`KeyReduction`), software rasterizer (`SoftwareRasterizer`), and host interfaces (`FrameRenderer`, `GeometryEvaluator`) | MIT |
| `:format-eval` | JVM bindings (JNA) for the Rust runtime as host geometry evaluator | MIT |
| `:targets:runtime` | `p2lrt`: PSD2Live runtime model (see [Runtime](RUNTIME.md)) | MIT |
| `:targets:web` | `web`: Standalone web player (WASM + WebGL + page + model) | MIT |
| `:targets:raster` | `png-sequence`, `sprite-sheet`, `gif`, plus ffmpeg-encoded `mp4`, `webm`, `mov`, `apng`, `webp` | MIT |
| `:targets:spine` | `spine`: Spine 4.2 skeleton (JSON / `.skel`) + atlas | MIT |
| `:targets:dragonbones` | `dragonbones`: DragonBones 5.5 skeleton JSON + atlas | MIT |
| `:targets:gltf` | `gltf`: glTF 2.0 binary (`.glb`) | MIT |
| `:targets:unity` | `unity`: Unity 6.0+ prefab package (`.p2lunity` + textures + importer script) | MIT |
| `:targets:cubism` | Cubism lowering, `moc3`, `cmo3` (with `.can3`), `vtube-studio` compilation, and sidecar writers | GPL-3 |
| `:targets:psd` | `psd-pose`: Layered PSD at a specified pose | GPL-3 |
| Root project | `RigIrCompiler`, `IrFrameRenderer`, `ExportService`, CLI, and GUI | GPL-3 |

MIT modules must never depend on any GPL module; Gradle dependency boundaries enforce this at compile time.

## IR Conventions

- **Local coordinate spaces**: Mesh rest positions and deformer keyforms live in parent deformer space — canvas pixels (Y-down) at root, `0..1` grid space under warps, and local pixel coordinates under rotation deformers.
- **Determinism**: All object and parameter IDs are deterministic and stable; motion clips are compiled to time-restricted Bezier/linear/stepped curves (matching Cubism `AreBeziersRestricted`).
- **Sidecar data**: Expressions, poses, and clip events come from the project (`RigEditOverlay.expressions` / `pose`, `MotionClip.events`); references to nonexistent parameters or parts are stripped during compilation.
- **`restPose`**: Supplies baked canvas-space base meshes for targets that require them (such as Spine).
- **`PuppetIr` round-trip boundary**: Bidirectional mapping covers fields held by `PuppetModel`; texture pages, physics, motions, parameter roles, and advanced runtime data are passed or preserved explicitly by the caller.

## Export Targets Overview

`spine`, `dragonbones`, and `gltf` are experimental targets (`ExportService.experimental`): hidden from the "File → Export" menu and available via CLI (`p2l targets` marks them experimental; legacy `psd2live` remains supported). `unity` is visible in the export menu.

| ID | Category | Output | Primary Losses |
| --- | --- | --- | --- |
| `moc3` | Structured rig | `.moc3`, model3, physics3, motion3, exp3, pose3, cdi3, userdata3, textures | Strips features unsupported by target Cubism version (supports Cubism v5+ Glue Blend Shapes); native bones, deform influences, and depth-split slices are lowered lazily or baked on output; before 5.3, extended blend modes approximate legacy modes with per-item `blend_mode` loss; multi-mesh hit areas split into same-name entries |
| `cmo3` | Structured rig | `.cmo3` project; companion `.can3` when motions exist | Generator intent, expressions/poses, and vertex weight groups are not preserved; native bones, deform influences, and slices are lowered or baked on output; Animator drops blink/lip-sync effect curves; before 5.3 drops parameter `isRepeat` |
| `vtube-studio` | Structured rig | All `moc3` files, `.vtube.json`, 512×512 model icon PNG | Same as `moc3`; auto-generates tracking mappings and motion/expression hotkeys |
| `p2lrt` | Structured rig | `.p2lrt` (default version 2) | Editor metadata omitted; supports Cubism-equivalent core evaluation, native bones/influences/slices, and optional advanced extension chunks; shared runtime visibility pruning and dead-pixel / redundant-deformer pruning |
| `web` | Structured rig | `index.html`, `p2l.js`, `p2l_runtime.wasm`, `.p2lrt` | WebGL implements all blend modes and isolated groups (pass-through if framebuffer unavailable); shared runtime visibility pruning; must be served over HTTP |
| `unity` | Structured rig | `.p2lunity`, texture pages, one-time installer script (importer v9, Unity 6.0+) | Exports native bone hierarchies, bindposes, Bone4 skin weights, and sliced submeshes; parameter keys baked to Blend Shapes (combined poses are additive approximations); no masks, non-normal blend modes, screen color, opacity curves, or physics |
| `spine` | Experimental | Spine 4.2 JSON / `.skel`, `.atlas`, texture pages | Rotation deformers become bone chains, other deformations bake per parameter; masks become polygon clippings (inversion dropped); only bone-rotating pendulums approximate physics constraints |
| `dragonbones` | Experimental | `_ske.json`, `_tex_<i>.json`, textures | Supports native bone skinning and slice output, with remaining parameters converted to deform animations; relaxes tolerance automatically if 16-bit offsets overflow; no masks, screen color, or physics |
| `gltf` | Experimental | `.glb` (`KHR_materials_unlit` + native bone skinning and morph targets) | Supports native bone skinning and slices with residual weights assigned to a static root joint; parameter keys become morph targets (additive approximation); depth-layered by rest draw order; no masks, blend modes, opacity curves, or physics |
| `psd-pose` | Composited | One layer per visible mesh in rest draw order | Deformers and parameters not preserved; legacy Cubism add/multiply map to Linear Dodge/Multiply; non-over alpha blends fall back to over |
| `png-sequence` / `sprite-sheet` / `gif` | Raster | Numbered PNGs / sprite sheet + TexturePacker JSON / 256-color GIF | Structure baked to pixels; `sprite-sheet` rejects dimensions > 16384 px |
| `mp4` / `webm` / `mov` / `apng` / `webp` | Raster video | Encoded via ffmpeg (`mp4` opaque; `webm`/`mov` with alpha) | Structure baked to pixels; `webp` uses lossy compression |

Raster targets and `psd-pose` render via host `FrameRenderer` (`IrFrameRenderer` + `:format-compile` `SoftwareRasterizer`) using premultiplied floating-point compositing identical to `p2l_runtime.h`, stepping pendulum physics between frames.

## Target Option Keys

| Target | Option Keys |
| --- | --- |
| `moc3` | `physics`, `user_data`, `display_info`, `hidden_parts`, `hidden_meshes`, `guide_parts` (boolean), `pixels_per_unit` (positive number) |
| `vtube-studio` | Inherits all `moc3` options, plus: `vts_mouth` (`standard` / `voice` / `voice_hybrid` / `vbridger`), `vts_gaze` (`independent` / `shared` / `mouse`), `vts_brows` (`independent` / `shared`), `vts_position` (default off, maps `ParamFacePositionX/Y/Z`), `vts_angry` (default off, maps experimental FaceAngry) |
| `cmo3` | `timestamp` (ms, default 0), `clips` (write `.can3`, default true); internal `layer_art` (default `canvas`, untested `native`) |
| `p2lrt` | `v1` (write v1, default false), `compress` (deflate, default false), `zstd` (use zstd with `compress`, default false), `compact_floats` (`f16`/`unorm16` compact float encoding, default false), `strip_names` (strip display names, default false), `advanced` (write advanced extension chunks, default true), `hidden_parts`, `hidden_meshes`, `guide_parts` (shared visibility pruning), `pose_groups` (mutually exclusive part group expression) |
| `spine` | `binary` (write `.skel`, default false), `clip_fps` (default 15), `clips` (default true), `key_tolerance` (pixels, default 0.25), `sample_pairs` |
| `unity` | `clips` (default true), `clip_fps` (default 30), `pixels_per_unit` (default 100), `sample_pairs` |
| `psd-pose` | `clip` and `time` (seconds), or `pose` (`ParamAngleX=20,ParamEyeLOpen=0`); `scale` (0.25–2, default 1) |
| Raster / Video | `clip`, `fps`, `size` (default 1024), `background` (ARGB hex), `physics` (default true); `gif` adds `dither`; video adds `ffmpeg` (defaults to `P2L_FFMPEG` / `PSD2LIVE_FFMPEG`, user-installed `~/.psd2live/ffmpeg`, `PATH`, then system paths) |

## Key Target Details

### VTube Studio Package

- Copy the entire export directory into VTube Studio's `Live2DModels` folder to load; `<name>.icon.png` is rendered centered from the default pose (skipped if fully transparent).
- Motion and expression hotkeys reference emitted files directly, leaving keyboard bindings empty and `Triggers.ScreenButton` set to `-1` (matching official unassigned values).
- Parameter mappings cover all 33 official head, gaze, mouth, mouse, and voice inputs. Each output parameter is mapped at most once, nonexistent model parameters are skipped, custom models can bind official inputs via `Param<InputName>`, and `vbridger` mode requires the VBridger plugin.

### CMO3 and Cubism Animator (`.can3`)

- **Textures and metadata**: Mesh texture sources are materialized into atlas pages and tiles before export; existing Glue IDs are preserved; runtime vertex weight groups cannot be stored in CMO3 and are reported per mesh as `structure` / `dropped`. Under `layer_art=canvas`, high-density layers downsample for layer art while keeping full resolution on atlas pages, reporting `TEXTURE_SIZE` / `APPROXIMATED`.
- **`.can3` pairing rules**: Uses the same CAFF container as `.cmo3`, linking by sibling filename. Part opacity tracks bind to the part GUIDs generated during that export, so `.can3` only pairs with the `.cmo3` written in the same export. Each motion clip becomes one scene; blink/lip-sync effect curves and dangling references are reported as `timeline` / `dropped`.

### Expressions, Poses, and Motion Events

Defined in `core/ModelSidecars.kt` and compiled into IR by `RigIrCompiler`:

- **Expressions**: When `RigEditOverlay.expressions` is `null`, generated models emit standard expressions (smile, sad, angry, surprised, plus blush, sleepy, gloom when modules exist), whereas imported CMO3 models generate none; the first edit adopts them into the project list. `moc3` writes `<base>.<id>.exp3.json` registered in `model3.json`; `p2lrt` writes the `EXPR` chunk.
- **Poses**: `moc3` writes `<base>.pose3.json` (preview bundles omit pose3 so non-first parts stay visible); `p2lrt` writes the `POSE` chunk.
- **Events**: Written to motion3 `UserData`, `.can3` user data frames, and `p2lrt` `CEXT` chunks.
- **ID sync and write mapping**: Deleting a parameter cleans expression entries, and narrowing its range clamps overrides. Renaming parameters or parts updates motion, expression, and pose references via `ModelSidecars.withIdRenamed` (wired into `WorkspaceObjectEdits` and `AppliedMotionRecords`). `moc3` sidecars use `Moc3Sidecars.withWrittenIds` to match shortened/filtered written IDs.

### Hit Areas

- Document hit areas (`rigEdits.hitAreas`) compile into `RigIR.hitAreas` in test order (encoded in binary IR since version 6). Splitting a mesh replaces it with its fragments; deleting a layer removes its meshes.
- `moc3` / `vtube-studio` write `HitAreas` into `model3.json` (multi-mesh areas split into same-name entries with `approximated` loss); `p2lrt` v2 writes the `HITA` chunk (falling back to semantic `HitAreaHead` / `HitAreaBody` when unset); targets without hit-area support report `structure` / `dropped`.
- **Hit testing**: Returns the first hit area in list order with a visible mesh (opacity > 0) whose triangle contains the point. Editor clicks, MCP `hit_area_test`, and runtime `p2l_hit_test` share the exact same rule.

### Unity, Spine, DragonBones, and glTF Notes

- **Unity**: Copy the folder into `Assets`; the installer script installs `Psd2LiveUnityImporter.cs` into `Assets/PSD2Live/Editor` and deletes itself. Contiguous draw-order runs on the same texture merge into skinned meshes (split across pages to preserve `sortingOrder`), parameter keys become Blend Shapes, motions enter a matching `.controller` (defaulting to `Idle` if present), and standalone `param_<id>` clips are generated.
- **Spine**: Rotation deformers mirror to bone chains (origin at bottom-center of canvas, Y-up), parameters become 1-second additive track animations `param/<ID>`, and clips reduce via `KeyReduction` into `clip/<name>`; `binary=true` writes Spine 4.2 `SkeletonBinary` `.skel`.
- **DragonBones**: Single root bone + parameter deform animations; if 16-bit offsets overflow, binary-searches a larger tolerance and notes it in the report.
- **glTF**: Unlit double-sided translucent planar meshes offset 0.5 mm forward per layer along view direction, with parameter keys as morph targets (`extras.psd2live.parameters` records the mapping).

## Loss Reports, Determinism, and Entry Points

- **Loss report**: Every export writes `<name>.<target>.report.json` alongside outputs, listing target name, compiler version, emitted files, and `losses` (`object`, `feature`, `handling`: `baked` / `approximated` / `dropped`, `note`, optional `error`).
- **Determinism**: Identical IR and compiler version produce byte-for-byte identical files without timestamps or randomness (except `cmo3` object GUIDs).
- **Entry points**: UI "File → Export" organizes every non-experimental target into six categories: Runtime (`p2lrt`, `moc3`), Cubism project (`cmo3`), Apps & engines (`vtube-studio`, `web`, `unity`), Image (`png-sequence`, `sprite-sheet`, `gif`, `apng`, `webp`), Video (`mp4`, `webm`, `mov`), and PSD (`psd-pose`, source PSD). Editor preview and export share the same compilation and emit the committed model directly without regenerating the base rig. See [Development & CLI](../guide/DEVELOPMENT.md) for CLI usage.
