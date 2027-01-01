<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/RIG_PRESETS.md) · **English** · [한국어](../../ko/spec/RIG_PRESETS.md) · [日本語](../../ja/spec/RIG_PRESETS.md)

# Rig Preset Architecture: Areas, Bases, and Modules

[Documentation](../README.md) · [Deformers & Parameters](DEFORMER_AND_PARAMETER_SPEC.md) · [Document Layer](DOCUMENT_LAYER.md) · [PSD Assets & Naming](PSD_LAYER_SPEC.md)

This page specifies how automatic rig generation is organized per area into **base algorithms** and stackable **modules**, along with registration, recipe storage, feature fitting, and replay rules.

## Core Concepts

| Term | Meaning | Code Symbol |
| --- | --- | --- |
| Area | Generation scope managed by one preset card (covers both left and right sides) | `RigArea` |
| Base | Mutually exclusive primary algorithm within an area, ID `<area>/<name>`, with version and knobs | `RigBase` |
| Module | Independent stackable capability within an area, ID `<area>.<name>` | `RigModule` |
| Knob | Tunable parameter on a base or module (unit, range, default, advanced flag) | `RecipeKnob` |
| Recipe | Project's chosen bases, disabled modules, modified knobs, and feature handle offsets stored in `settings.rig` | `RigRecipe` |
| Part Role | Fine-grained role of a layer within its semantic area (e.g., highlight, lower lash, skirt) | `PartRole` |
| Quick Preset | Combined tier on the Start page and Preset panel (Minimal / Default / Full, etc.) | `StartQuickPreset` |
| Rig Tuning | Full-range amplitude table for legacy base algorithms | `RigTuning` |

## Registry and Recipe Rules

`modules/app-core/src/main/kotlin/io/github/psd2live/core/recipe/RigModules.kt` is the single authoritative registry.

- **Base algorithms**: The first entry in every area is `<area>/legacy`; newer algorithms register after it, and the last entry is the default for new projects.
- **Module metadata**: Each module declares importance (`CORE` / `MAJOR` / `MINOR`), dependencies (`requires`), artwork applicability (`applies`), added parameters, estimated disabled cost, physics groups, and optional legacy toggle mapping.
- **Legacy-toggle modules**: `eye.see-through` (`seeThroughEyes`), `eye.jelly` (`physicsEyeJelly`), `brow.see-through` (`seeThroughBrows`), and `mouth.outline` (`mouthOutlineEnabled`) read and write their original setting keys directly without separate knobs.
- **Cost accounting**: When enabled, `ModuleCost.measure` measures actual added parameters, keyforms, blend shapes, and physics groups from the generated rig; when disabled, estimates are shown (prefixed with `≈` in the panel).

### Recipe Storage and Compatibility

- **New projects**: Write `settings.rig` (an empty object `{}` means default bases and all applicable modules enabled). Only deviations from defaults (disabled modules and modified knob values) are persisted.
- **Legacy projects**: Missing `settings.rig` reads as `RigRecipe.Legacy` (all `legacy` bases and legacy-toggle modules only), keeping generated output and revision identity unchanged. Writing `rig: {}` upgrades undoably; writing `rig: null` reverts to the legacy recipe.
- **Patching (`changes.rig`)**: UI and MCP `settings_update` share one path:
  - `bases: {<area>: {base, values}}` (`null` resets to default);
  - `modules: {<module>: {on, values}}` (`null` resets to enabled with defaults);
  - `moves` (feature handle pixel offsets) and `eyeParts` (eye structure corrections).
  - Unknown IDs, out-of-range values, or invalid keys are rejected on commit; loading older/newer projects skips unknown fields and clamps values to valid ranges.
- **Rebuild and replay**: The recipe is part of generation settings (`RigBuilder.stageConfig` and `RigGenerationChange`). Editing it triggers base-rig regeneration, three-way merge with the current authored state, and a `rig_checkpoint`.

## Areas and Module Catalog

Nine areas are currently registered (`face`, `eye`, `brow`, `mouth`, `hair`, `body`, `outfit`, `expression`, `motion`):

| Area | Base Algorithms | Registered Modules |
| --- | --- | --- |
| `face` | `face/legacy` | `face.depth-turn` (3D head turn), `face.skin-clip` (face shadow & detail clipping), `face.neck` (neck tilt share & shadow clip) |
| `eye` | `eye/legacy`, `eye/fitted` | `eye.see-through`, `eye.smile`, `eye.wide`, `eye.emotion`, `eye.gaze-lid`, `eye.lid-fade`, `eye.highlight`, `eye.jelly`, `eye.aftershock`, `eye.squash` |
| `brow` | `brow/legacy`, `brow/fitted` | `brow.see-through`, `brow.shape`, `brow.lid-coupling`, `brow.blink`, `brow.spring` |
| `mouth` | `mouth/legacy`, `mouth/fitted` | `mouth.outline`, `mouth.vowel`, `mouth.capture`, `mouth.tongue`, `mouth.jaw`, `mouth.cheek-lid`, `mouth.interior-depth`, `mouth.spring` |
| `hair` | `hair/legacy`, `hair/chains` | (`hair/chains` builds hierarchical strand pendulum chains replacing global front/back hair sway; cloth-simulated hair is unaffected) |
| `body` | `body/legacy` | `body.bust` (bust bounce & sway), `body.arms` (hanging arm swing; handed to skeleton when enabled) |
| `outfit` | `outfit/legacy` | `outfit.skirt` (3-panel skirt pendulum chains), `outfit.ribbons` (ribbons & pendants sway), `outfit.creature` (animal ears, tail, wings sway) |
| `expression` | `expression/legacy` | `expression.cheek` (blush), `expression.gloom` (gloom), `expression.toggles` (smooth variant transitions & physics impulses) |
| `motion` | `motion/legacy`, `motion/natural` | (`motion/natural` generates natural blink rhythms, idle gaze drift, and talking motions) |

- **Active tuning filter**: When a module or newer base takes over a deformation, the panel hides superseded `RigTuning` sliders via `RigTuning.replacedBy` / `RigModules.tuningInEffect` (project files and MCP still accept all fields).
- **Panel & MCP query**: The panel displays applicable modules, costs, and parameter budget trimming per area card; MCP provides read-only `module_catalog` returning all areas, modules, applicability, and `eye_structure`.

## Part Roles (`PartRole`)

Part roles refine semantic layer tags (`LayerTags`) and apply only to permitted semantic areas. Legacy recipes ignore roles.

**24** roles are currently registered:

- **Eyes & brows**: `highlight`, `pupil`, `lower`, `lid`, `shadow`, `eye-detail`, `brow-detail`
- **Mouth**: `upperlip`, `lowerlip`, `closedline`, `upperline`, `lowerline`
- **Face & hair**: `blush`, `side`, `ahoge`, `ponytail`, `braid`
- **Outfit & accessories**: `animal`, `ribbon`, `pendant`, `rigid`, `rear-headwear`, `sleeve`, `skirt`

Inference and override rules (`PartRoles`):

1. Multilingual keyword matching on layer name and parent group;
2. Relative position, size, and blend-mode inference among sibling layers in the same area (e.g., small bright layer inside iris → `highlight`; unsplit wide lower garment → `skirt`);
3. Manual user tags take precedence; explicitly removing an inferred role writes `PartRole.PLAIN` so analysis does not overwrite it. MCP `layer_classify`'s `part` field accepts a role name, `none`, or `auto`.

## Feature Fitting and Built-in Models (`core/fit`)

Facial features and head turns are driven by geometric feature extraction and parametric fitting rather than hardcoded coordinate formulas.

### Eyes and Brows

- **Coordinate frame & extraction (`EyeFitting`)**: Defines the head horizontal axis from the line connecting left/right sclera centers, extracts inner/outer corners and upper/lower lid rims (17 points each), and models in eye-width-normalized local space; falls back to legacy automatically if detection fails quality checks.
- **Pseudo-3D eyelids & interpolation (`EyelidModel`, `ThinPlateSpline`, `BiharmonicField`)**: Eyelids rotate as spherical sections around the corner axis; templates align to landmarks via thin-plate splines; crease lines and shadows follow smoothly via biharmonic displacement fields.
- **Stroke decomposition & closure (`EyeRig`, `EyeArtworkFitting`)**: `eye/fitted` separates main lash ribbons, independent tips, side rims, and contact zones, generating normal and smile closures separately while keeping the neutral key exact.
- **Wide-open extension (`eye.wide`)**: Extends eye-open to `0..2`, evaluating `1..2` via a degree-4 Chebyshev curve (binary asset `rig/eye-opening.bin` in `:algorithms:binding`) using Clenshaw recurrence; value `1` matches source artwork exactly, closed-eye lines stay hidden for `> 1`, and irises keep rest size/position.
- **Independent gaze (`eye.gaze-lid`)**: Adds `ParamEyeBallLX/LY/RX/RY` alongside shared gaze parameters, independently driving each eye's iris and eyelid coupling.
- **Brows (`BrowRig`)**: Fitted along a 17-point centerline in head local space; rotation unfolds along an arc around the midpoint, while horizontal shift, arch, and blink dip layer as blend shapes.

### Eye Structure Corrections

- `module_catalog.eye_structure` returns each eye's component IDs, paths, upper/lower assignment, primitive type, contact zones, and `sourceStamp`.
- Override `side`, `region`, `primitive`, `contacts`, and `path` (in eye-local coordinates, with matching `sourceStamp`) via `settings.rig.eyeParts[layerId][componentId]`. If artwork changes invalidate `sourceStamp`, overrides are kept inactive; passing `null` resets. Overrides are saved with the project in its `settings` subtree (see [Project Format](PROJECT_FORMAT.md#fine-grained-merkle-tree-and-chunked-journal)).

### 3D Head Turn (`HeadTurn` / `face.depth-turn`)

- **Parametric surface model**: Face contour (24 arc-length-spaced points), feature relative offsets and linear scales, ear accessories, and front/back hair fields are represented as degree-4 Chebyshev surfaces over yaw and pitch shares (identically zero at rest). Each face surface holds either the two sides separately (signed, -1..1) or one shared mirrored course (unsigned, 0..1), so both symmetric and asymmetric faces are expressible. Precomputed coefficients live in `rig/head-turn-style.bin` in `:algorithms:binding`.
- **Styles and artistic sliders**: The `style` knob selects preset head-turn profiles (standard, strong depth, expressive, wide, nod, soft); artistic sliders fine-tune depth, perspective, gaze lock, cheek swing, diagonal roll, pitch depth, accessory follow, and hair follow / tip lead / back-hair parallax.
- **Local coupling and constraints**:
  - Face skin preserves its own contour via thin-plate spline while feature deformers follow meta-deformations; when far-side cheek margin is tight, the far eye contracts horizontally anchored at its inner corner without crossing the silhouette.
  - Upper forehead contour couples with front hair coverage; nose and mouth obey mouth-to-eye-line width ratios and chin clearance.
  - Front and back hair move along continuous smooth displacement fields without forehead discontinuities; side hair tucks behind the face on large yaw turns.

### Mouth (`MouthFitting` / `MouthRig`)

- **Three-layer evaluation**: Evaluates from normalized lip contours (49 upper and 49 lower samples), deformation subspace, and user parameters; neutral open-mouth artwork stays exact, and upper/lower lips meet cleanly when closed.
- **Layered mouths and outline**:
  - Auto-outline runs only on single-cavity layers lacking lip artwork; suppressed when lip lines, lip skin, closed seam, or overlapping full mouth-shape variants exist.
  - Layered mouths (`upperlip`, `lowerlip`, `upperline`, `lowerline`) preserve stroke thickness along tangents/normals and blend cleanly at corners; the cavity layer (even at 0 opacity) acts as clipping mask for teeth, tongue, and interior depth.
- **Extended shapes and tongue**: `mouth.vowel` provides `ParamA/I/U/E/O` (auto-attenuating with opening); `mouth.capture` adds yaw, individual corners, pucker/widen, funnel, cheek puff, and closed-lip jaw open; `mouth.tongue` generates a deterministic companion mesh `<tongueMeshId>_Out` (unclipped, above lower lip and below upper lip).
- **Known limitation**: Combining maximum mouth yaw and maximum open simultaneously on painted lip skin can cause local skin-mesh folding around the mouth.

### Feature Handles and Hair Chains

- **Feature handles (`FeatureHandles`)**: Allow dragging eye corners/mid-lids, brow ends/peaks, and mouth corners/mid-lips on canvas; offsets persist in `settings.rig.moves` and feed back into refitting.
- **Hair chains (`HairChains`)**: Segment and group strands by hair category and width into blend shapes and pendulum physics groups; softness tunes both bend distribution and pendulum damping; hair shadows and highlights follow their parent strand chain automatically.

## Cubism Blend Shape Normalization and Determinism

`CubismBlendShapes` runs after base rig assembly to ensure Cubism compliance:

- Parameters used only by blend shapes with default value `0` become blend-shape parameters.
- Parameters that also act as keyform axes (head turn, eye/mouth open, gaze, brow height/angle, mouth form) fold into mesh keyforms when mesh keyform count ≤ 256 and vertex count is within limits, otherwise split into dedicated parent warps (`<meshId>_Turn` / `<meshId>_Shape<n>`, least-squares fitted).
- Color and opacity changes fold into mesh channels; generated shapes never modify draw order.
- All generated parameters prefer Cubism standard names or common face-tracking names, and all new object IDs are derived deterministically from module and target.
