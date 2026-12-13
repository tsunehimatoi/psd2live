<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DEFORMER_AND_PARAMETER_SPEC.md) · **English** · [한국어](../../ko/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [日本語](../../ja/spec/DEFORMER_AND_PARAMETER_SPEC.md)

# Deformer and Parameter Reference

[Documentation](../README.md) · [PSD Assets & Naming](PSD_LAYER_SPEC.md) · [Rig Preset Architecture](RIG_PRESETS.md)

This page describes the auto-generated default deformer hierarchy, coordinate conventions, standard parameter table, and editing capability comparison. Actual objects vary with source artwork, rig presets, and subsequent edits; check the hierarchy tree, parameter panel, or MCP `workspace_inspect` for the active model.

## Default Deformer Hierarchy

- **Body Root (`DeformBodyXY`)**: Covers torso, clothes, arms, skirt, tail, and neck (excludes hair and legs). `BodyAngleX` turns the upper body around the centerline with subtle hip shift; `BodyAngleY` controls shoulder posture and hip lift/drop.
- **Body Lean & Proportion (`DeformBodyLean`)**: Child of `DeformBodyXY`. Bound to `ParamBodyLean` (pseudo-3D perspective lean forward/back, with pelvis sharing angle and driving skirt/head lift) and `ParamProportion` (positive values enlarge the head and shorten torso/limbs toward chibi proportions while keeping feet planted).
- **Arm Hang (`DeformArmHang_L/R`)**: Placed under `DeformBodyLean` when no skeleton is enabled so arms follow shoulder motion/scale and counter-swing gently on body turn; replaced by upper-arm rotation deformers when a skeleton is active.
- **Body Tilt & Breath (`DeformBodyZBreath`)**: Bound to `ParamBodyAngleZ` (upper-body tilt around the waist) and `ParamBreath` (lifts shoulders, head, and arms along the shoulder/waist lines and slightly expands the chest while keeping below-waist fixed). Head rotation and head-shell follow sit underneath.
- **Legs Root (`DeformLegs`)**: Sibling root deformer for full-body standing characters (bound to body X/Y and proportion). Holds legs and shoes, bends knees via two-bone hip–knee–ankle IK while pinning feet to the ground; when leg bones are enabled, a stance warp sits under the leg bones to carry standing bend offsets.
- **Face and Hair**: Facial longitude/latitude grids, face contour, and feature deformers carry eyes, brows, nose, mouth, and ears; front and back hair are separated from strong facial deformation and have their own head-shell follow and physics branches.

Full-range amplitudes for each part can be adjusted in the preset "Values" tab or MCP `settings.rigTuning`, and globally scaled by "Head Range" and "Body Range".

## Coordinate and Keyform Conventions

- Canvas origin is top-left, with X right and Y down; object geometry is evaluated in its parent's local space.
- Normalized warp local coordinates (`0..1`) and rotation deformer local pixel coordinates must never be mixed; export converts them via rules such as `restMeshesToCanvasSpace`.
- Direct bindings define an object's own keyform axes, while parent parameters are inherited through the hierarchy; keyforms are object shapes at parameter coordinates, not timeline frames.

## See-Through Brows & Eyes (`SeeThroughLayers`)

Enabled by default for both brows and eyes (settings `seeThroughBrows`, `seeThroughEyes`, `seeThroughOpacity`; CLI flags `--no-see-through`, `--no-see-through-eyes`, `--see-through-opacity`):

- **Two-stage mechanism**: The base rig records static overlap candidates only (`BuiltRig.seeThrough`, saved with materialized rigs alongside `see_through_rules`); the finished rig generates copies (`BuiltRig.seeThroughCopies`) after the journal, generators, overrides, and visibility/draw-order edits have been applied. Changing settings only replays and does not trigger regeneration.
- **Brow copies**: For brows occluded by front hair, generates `<originalId>_SeeThrough` placed above the covering bangs, positively clipped to those bangs, with opacity multiplied by `seeThroughOpacity` (default 50%), following all deformations and edits of the original.
- **Eye windows**: Because a clipping mask cannot simultaneously intersect both sclera and bangs, bangs covering eye layers receive an **inverted clip** (`BuiltRig.seeThroughWindows`) in the finished rig using unclipped eye layers (sclera, eyelashes, and irises not clipped to sclera), topped with a positively clipped bangs copy at `1 − seeThroughOpacity`. Closed-eye lines fade in/out with blinking and therefore use the brow-style copy instead. If bangs already have their own mask or the target is older than Cubism 4.0, no window is created and `bangs_clipped` / `target_unsupported` is reported.
- **Boundaries and limits**: Copies and windows exist only in the finished rig, never in the authored rig (direct edits return `generated_copy` and they are not canvas-selectable; the inspector displays and edits document-owned masks via `authoredMasksOf`). Imported CMO3/MOC3 models do not generate copies; glue, deform paths, and vertex groups are not copied. If an original layer is split/replaced or covering bangs disappear, `SEE_THROUGH_DROPPED` (info) is reported.

## Standard Parameter Table

The table below lists standard parameters from `StandardParameters` and built-in rig modules (the actual set depends on source artwork and enabled modules):

| ID | Range | Default | Source / Description |
| --- | --- | --- | --- |
| `ParamAngleX` | -30…30 | 0 | Head yaw (left/right turn) |
| `ParamAngleY` | -20…20 | 0 | Head pitch |
| `ParamAngleZ` | -30…30 | 0 | Head roll |
| `ParamBodyAngleX`, `ParamBodyAngleY`, `ParamBodyAngleZ`, `ParamBodyLean`, `ParamProportion` | -10…10 | 0 | Body turn, vertical, tilt, lean, and proportion |
| `ParamEyeLOpen`, `ParamEyeROpen` | 0…1 (0…2 with `eye.wide`) | 1 | Left/right eye open (`1..2` gently widens; `1` matches source art exactly) |
| `ParamEyeBallX`, `ParamEyeBallY`, `ParamEyeBallForm` | -1…1 | 0 | Shared gaze and pupil scale |
| `ParamEyeBallLX`, `ParamEyeBallLY`, `ParamEyeBallRX`, `ParamEyeBallRY` | -1…1 | 0 | Independent left/right gaze (`eye.gaze-lid`) |
| `ParamEyeLSmile`, `ParamEyeRSmile` | 0…1 | 0 | Eye smile (`eye.smile`) |
| `ParamEyeLForm`, `ParamEyeRForm` | -1…1 | 0 | Eye emotion, −1 sad … +1 angry (`eye.emotion`) |
| `ParamEyeLSquint`, `ParamEyeRSquint` | 0…1 | 0 | Eye squint (`eye.emotion`) |
| `ParamEyeLBounce`, `ParamEyeRBounce` | -1…1 | 0 | Blink aftershock (`eye.aftershock`, physics output) |
| `ParamBrowLY`, `ParamBrowRY` | -1…1 | 0 | Left/right brow height |
| `ParamBrowLAngle`, `ParamBrowRAngle` | -1…1 | 0 | Brow angle, −1 inner lowered … +1 raised (`brow.shape`) |
| `ParamBrowLX`, `ParamBrowRX`, `ParamBrowLForm`, `ParamBrowRForm` | -1…1 | 0 | Brow horizontal shift and arch (`brow.shape`) |
| `ParamBrowLSpring`, `ParamBrowRSpring` | -1…1 | 0 | Brow spring (`brow.spring`, physics output) |
| `ParamMouthForm` | -1…1 | 0 | Mouth form (frown … smile) |
| `ParamMouthOpenY`, `ParamBreath` | 0…1 | 0 | Mouth open, breathing |
| `ParamA`, `ParamI`, `ParamU`, `ParamE`, `ParamO` | 0…1 | 0 | Five vowel mouth shapes (`mouth.vowel`) |
| `ParamMouthX`, `ParamMouthCornerL`, `ParamMouthCornerR`, `ParamMouthPuckerWidenL`, `ParamMouthPuckerWidenR`, `ParamMouthPuckerWiden`, `ParamMouthPressLipOpen` | -1…1 | 0 | Face-tracking mouth extensions (`mouth.capture`) |
| `ParamMouthFunnel`, `ParamMouthShrug`, `ParamCheekPuff`, `ParamJawOpen` | 0…1 | 0 | Funnel, mouth shrug, cheek puff, closed-lip jaw open (`mouth.capture`) |
| `ParamTongueOut` | 0…1 | 0 | Tongue out (`mouth.tongue`) |
| `ParamMouthSpring` | -1…1 | 0 | Jaw spring (`mouth.spring`, physics output) |
| `ParamCheek`, `ParamGloom` | 0…1 | 0 | Blush, gloom (`expression.cheek` / `expression.gloom`) |
| `ParamHairFront`, `ParamHairBack` | -1…1 | 0 | Legacy global front/back hair sway |
| `ParamHair<Kind><n>[L/C/R]<seg>`, `ParamHair<Kind><n>Y`, `ParamCloth<Kind><n>…` | -1…1 | 0 | Hair strand / outfit pendulum chains (`hair/chains`, `outfit.*`, physics output) |
| `ParamPartEar<n>…`, `ParamPartAnimalTail<n>…`, `ParamPartWing<n>…` | -1…1 | 0 | Animal ears, tail, wings sway (`outfit.creature`, physics output) |
| `ParamArmLSwing`, `ParamArmRSwing` | -1…1 | 0 | Arm physics swing (`body.arms`, physics output) |
| `ParamBustY`, `ParamBustX` | -1…1 | 0 | Bust vertical bounce and sway (`body.bust`, physics output) |

## Tool Comparison and Gaps

The table below compares common Cubism Editor deformation and keyform editing capabilities (status distinguishes only **Implemented** and **Planned**; see [Roadmap](../ROADMAP.md) for planned items):

| Category | General Capability | PSD2Live Capability & Entry | Status |
| --- | --- | --- | --- |
| Selection | Click, marquee, lasso, brush select, all/invert/connected | Select (`V`), Lasso (`L`), Brush Select (`W`), `Ctrl+A` / `Ctrl+I` / `Shift+L`, hold `Z` for temporary select; vertex/edge/face modes | Implemented |
| Transform | Move, scale, rotate, pivot | Transform (`T`), with `Alt` center scale, `Shift` aspect/15° snap, X/Y constraints, and exact numeric transform | Implemented |
| Soft Selection | Falloff-weighted follow editing | Soft Selection (`O`) with adjustable radius/falloff curve and red canvas ring preview | Implemented |
| Deform Brushes | Push/pull, smooth, inflate/deflate | Push/Pull (`B`), Smooth (`Shift+B`), Inflate/Deflate (`I`), 3 brush tips and 8 falloffs | Implemented |
| Temporary Deform | One-shot freeform lattice | Temporary Deform Grid (`Shift+T`), 1×1–4×4 bilinear lattice, single history step on release | Implemented |
| Warp Deformer | Create, subdivision adjust, Bezier edit | Create Warp (`C`), vertex/Bezier two-level editing, and `warp_set_topology` subdivision migration | Implemented |
| Rotation Deformer | Create, origin & angle/scale handles | Create Rotation (`R`), with `Shift` 15° snap and `Alt` scale | Implemented |
| Deform Path | Path binding and deformation | Deform Path (`P` / `D`), baked into mesh keyforms on export | Implemented |
| Glue | Glue binding and weights | Glue (`G`), including glue brush, weight brush, and merge-by-distance | Implemented |
| Keyform Copy/Paste | Shape & channel copy, blend factor, flip, target mapping | Context menu "Keyform → Copy/Paste" (`Ctrl+Alt+C` / `Ctrl+Alt+V`) and "Paste Special…"; MCP `keyform_apply op=copy/paste` | Implemented |
| Keyform Reset/Interpolate/Seed | Reset to default, interpolate neighbors, add key at current pose | Reset (`Ctrl+Alt+X`), Interpolate (`Ctrl+Alt+I`), Reset All Keys; MCP `op=reset/interpolate/seed` | Implemented |
| Mirror & Multi-Key Edit | Keyform mirror; batch edit channels across keys | Mirror Keyform (`Shift+M`); "Multi-Key Edit…" for opacity/draw order/color (MCP `op=multi_key`); synchronized multi-key geometry editing not yet available | Implemented |
| Skeleton & Sim Weights | Bone posing/binding, simulation weight painting | Pose Bones (`Shift+W`), Edit Bones (`Alt+W`); Weight Brush (`Shift+V`), Weight Gradient (`Alt+V`) | Implemented |
| Parameter Keys | Add/remove, drag, distribute evenly, unbind | Full operations in the Parameter panel | Implemented |
| Symmetry Edit / 4-Corner Synthesis / Extended Interpolation / Per-Vertex Lock & Hide | Live symmetry, corner synthesis, non-linear parameter interpolation, vertex-level lock | Currently covered by post-edit mirror, per-corner authoring, linear interpolation, and layer/selection visibility | Planned |

Keyform copy/paste, reset, interpolate, multi-key edit, and mirror all expand into plain `set` commands on commit (replay does not depend on other keys), shared by GUI and MCP via `keyform_apply`. Geometry edits on generator-owned keyforms are recorded as `generated_override`.

Source entry points: [RigBuilder / StandardParameters](../../../src/main/kotlin/io/github/psd2live/core/RigBuilder.kt) · [PSD2LivePipeline](../../../src/main/kotlin/io/github/psd2live/core/PSD2LivePipeline.kt) · [PuppetModel](../../../umamo/src/main/kotlin/org/umamo/runtime/model/PuppetModel.kt)
