<!-- lang: zh en ko ja -->
> [中文](../zh/ROADMAP.md) · **English** · [한국어](../ko/ROADMAP.md) · [日本語](../ja/ROADMAP.md)

# Roadmap

[Project Home](../../README.en.md) · [Documentation](README.md) · [Changelog](CHANGELOG.md)

This page records planned directions only and makes no schedule commitments. Completed capabilities are removed from this page and recorded in the [Changelog](CHANGELOG.md).

## Ownership & Priorities

Each planned item is categorized by its relationship to Cubism:

| Tier | Meaning |
| --- | --- |
| `p2lrt` | Not supported by Cubism and cannot be baked; active only in `p2lrt`, web, Godot, and raster exports |
| `compat` | Not native to Cubism, but can be baked into keyforms, parameters, pendulums, or textures (interpolation between keys may approximate) |
| `p2leditor` | Natively supported losslessly by Cubism, or editor-only tooling |

Priority markers:

- **[Next]**: prioritized for the current phase.
- **[Later]**: after the current phase, or depends on earlier capabilities landing first.
- **[Long-term]**: larger scope or exploratory directions.
- **[Ongoing]**: improved continuously across releases without a single finish line.
- **[TBD]**: not yet decided whether to include.

Current product sequence: **auto face/head rigging quality & semi-automatic guidance → beginner onboarding & distribution trust chain → general geometric modifiers & deeper lighting/runtime rendering**.

## Facial Rigging, Default Rig & Simulation Quality

- [ ] [Next] **Semi-automatic facial guidance tool** (p2leditor · new): on top of persisted `MetaRigLandmarks`, provide interactive pre-/post-generation facial guide points and lines (such as nose bridge ridge, lip opening line, and orbital rim) for fast semi-automatic precision placement when full automation is not reliable enough ([#61](https://github.com/tsunehimatoi/psd2live/issues/61), [#72](https://github.com/tsunehimatoi/psd2live/issues/72)).
- [ ] [Next] **Next-generation automatic face & head rigging quality** (compat · deepen): improve naturalness of lip lines, nose dimensionality, eye-socket perspective compression, and hair-strand coupling to reduce manual rework after auto-generation.
- [ ] [Later] **3D-projection presets based on internal form** (compat · deepen): spherical eye sliding and edge compression, torso-twist clothing crease shift, and surface-space textures; planned after internal form moves into the modifier stack.
- [ ] [Later] **Auto-generation detail polish** (compat · deepen): brow springs and emotion fan-out, segmented dental arch and mouth-cavity shading, head-attached clipped neck shadow, front/back hair draw-order swaps on head turn, hair-stiffness knob linked to pendulums, rigid accessories pinned to cloth with auto-Glue, VBridger vowel mapping, and re-baselining absolute blend shapes after editing base keyforms.
- [ ] [TBD] **Rigid-body preservation** (p2leditor · optimize): automatically insert Rotation deformers for buttons, glasses, and similar rigid props.
- [ ] [Long-term] **Deformation-aware texture density & missing-region hints** (p2leditor · new): automatically raise resolution in stretched areas and highlight unpainted regions exposed at extreme angles.
- [ ] [Long-term] **Multi-angle turnaround** (compat · new): morphing and cross-fading across front, 3/4, and side artwork sets.
- [ ] [Ongoing] **Simulation quality & performance** (compat · optimize): reduce baking time for long hair and complex garments, and improve modal fitting and drag amplitude consistency on thin strands.

## Modifier Stack & Plugins

The white-box modifier stack, explicit reorderable manual stages, stage cursor, Clean Apply, explicit legacy-project migration gateway, hot reload for in-process / WASM / external plugins, and lightweight embedded v3 plugins have shipped (see [Modifier Authoring & Apply](spec/MODIFIER_AUTHORING_AND_APPLY.md)). Next steps:

- [ ] [Next] **General geometric modifiers expansion** (compat · refactor): build on `geometry.bend` and core primitives to incrementally add Twist, Wave, and along-path evaluation; refine error-bounded Cubism sampling baking and loss reporting for pose-dependent nonlinear deformation.
- [ ] [Later] **Bake generated parts into ordinary layers** (compat · refactor): bring rasters, meshes, clipping, and draw order of auto-generated parts such as lip lines under an undoable **Apply** that turns them into ordinary paintable layers ([#54](https://github.com/tsunehimatoi/psd2live/issues/54)), and move internal form into the modifier contract.
- [ ] [Later] **2D Geometry Nodes** (p2leditor / compat · refactor): node-graph procedural part generation; static output is lossless, while procedural animation requires baking.
- [ ] [Long-term] **Deformer-like generators** (compat · refactor): arrays / instancing, rough edges, stroke-generated parts, and morphing.
- [ ] [Ongoing] **Custom plugin ecosystem & cross-platform experience** (compat · deepen): expand cross-language geometry samples, SSH / private-source installation, preset module registry extensions (see [Rig Presets Architecture](spec/RIG_PRESETS.md)), and community plugin distribution templates.

## Lighting & Shadows

The initial **Shadow** panel, world light sphere, cast shadows, and form shadows have shipped. Next directions:

- [ ] [Later] **Auto-shadow refinement for complex scenes** (compat · deepen): improve visual quality for multi-caster / multi-receiver occlusion, Cubism 4.x merged-silhouette compatibility, and automatic skin-tone adjustment.
- [ ] [Later] **Angle-reactive artist shadow / highlight layers** (compat · new): recognize clipped Multiply / Screen layers or `SHADOW` / `HIGHLIGHT` tags and move/fade them with the world light.
- [ ] [Later] **Static key-light extensions** (compat · new): contact shadows, angel-ring hair highlights, and far-side darkening baked into shadow-layer keyforms and deformer color keyforms.
- [ ] [Long-term] **Runtime dynamic lighting** (p2lrt · new): per-pixel normal-map lighting; degrades to static lighting with a loss report on Cubism export.
- [ ] [Long-term] **Hair volume shells & inverse lighting bake** (compat · new): separate or press bangs against the forehead on head pitch; infer normals from painted shading for static key lighting.

## Editing Tools

See [Deformers & Parameters](spec/DEFORMER_AND_PARAMETER_SPEC.md#tool-comparison-and-gaps) for the deform-tool comparison.

- [ ] [Ongoing] **Painting tools** (p2leditor · deepen): tablet pressure, canvas rotate/flip view, smudge and watercolor blending, selection transform and liquify, merged-canvas eyedropper, brush presets, and flow.
- [ ] [Ongoing] **Mesh & deform tools** (p2leditor · deepen): mesh presets, ribbon-stroke vertex placement, custom symmetry axes; multi-key geometry editing, live symmetry, automatic four-corner synthesis, cross-parent paste, path and perspective modes for temporary deform, and per-vertex lock/hide.
- [ ] [Later] **Texture mapping (UV transform) editing** (p2leditor · deepen): UV transform editing at per-layer pixel dimensions.
- [ ] [Ongoing] **Blend Shape & Glue workflows** (p2leditor · deepen): Blend Shape weight-limit curves authoring UI; expanded Glue pairing and repair diagnostics.
- [ ] [TBD] **Appearance refit on hierarchy drag-and-drop** (p2leditor · deepen): optional appearance-preserving deform refit when reparenting.

## Skeleton, Physics & Animation

- [ ] [Later] **External host verification of baked physics & WAV lip sync** (compat · deepen): continuously verify exported physics and lip-sync keyframe tracks in target players and external hosts.
- [ ] [TBD] **Skeleton & skinning gap audit** (compat · deepen): audit gaps against mainstream 2D skeletal tools and prioritize them.
- [ ] [Long-term] **Soft bodies, rigid chains & bone constraints** (compat · deepen): surface attachment, contact constraints, foot locking, center-of-mass balance, and gaze locking, solved and baked into combined keyforms.
- [ ] [Long-term] **Shape animation, image-sequence tracks & 3D motion retargeting** (compat / p2leditor · new): flipbook atlas tracks with frame stepping; BVH / VMD conversion to `motion3` curves.
- [ ] [Ongoing] **Physics & animation details** (p2leditor · deepen): part-opacity curve editing in motions and undoable upgrades for default motions.

## Layout, Export & Release

- [ ] [Next] **Official Windows code signing & distribution trust chain** (p2leditor · deepen): integrate SignPath Foundation open-source code signing into the Release workflow to eliminate Windows SmartScreen warnings on installers and portable archives.
- [ ] [Later] **Layout & Asset Bridge expansion** (p2leditor · deepen): build alignment, occlusion-inpainting, and auto-part-splitting workflow templates on top of the existing asset library, layered import, and ComfyUI bridge.
- [ ] [Later] **Newer Cubism format features** (p2leditor · deepen): extended interpolation types, model templates, and CSV exchange.
- [ ] [Long-term] **ArtPath** (p2leditor · new): vector stroke objects.
- [ ] [Ongoing] **Export & project performance** (p2leditor · optimize): improve loss-report presentation and version checks, unify sidecar model-reference maintenance, and advance incremental rebuilds on edit commit (reducing atlas waits during batch texture swaps).

## Runtime & Stylization

`p2l-runtime` (ABI 1.8) now includes multi-platform native GPU backends (D3D12 / D3D11 / Metal / OpenGL·ES / Vulkan), mobile support, and the standalone previewer `p2l-player`. Next directions:

- [ ] [Later] **Engine bindings & example ecosystem** (p2lrt · deepen): add Unity, Godot, Web, and mobile integration sample projects and performance benchmark references.
- [ ] [Later] **Flipbook animated texture atlases** (compat / p2lrt · new): play frame animations in the runtime, degrading to multi-mesh switching in Cubism.
- [ ] [TBD] **Screen-space stylized post-processing** (p2lrt · new): pixel art, halftone/screentone, ASCII art, etc. (to be aligned with the "Not Planned" boundary).
- [ ] [Long-term] **Extended runtime effects** (p2lrt / compat · new): gradient-map recoloring, runtime texture drawing (doodles/stickers), particles, AOV render passes (depth / normal / UV / motion vectors), and 3D prop sockets.

## Beginner Onboarding, Minimalist Workspace & Mobile

Lower the barrier for first-time users and touch devices: provide clear beginner guides and a streamlined entry point on desktop that hides complex panels and keeps only auto-generation, gesture preview, a touch-friendly depth-split wizard, facial landmark tweaking, and part correction, while delegating advanced edits to MCP—built on the same `.psd2live` projects and `WorkspaceHost` command channel.

- [ ] [Next] **Beginner-friendly illustrated guides** (p2leditor · new): write four-language step-by-step "From PSD to VTube Studio / Web Player" guides for beginners alongside a common troubleshooting checklist ([#61](https://github.com/tsunehimatoi/psd2live/issues/61)).
- [ ] [Later] **Phase 1: Desktop minimalist mode** (p2leditor · new): toggleable minimalist view on desktop validating the four-step loop ("import & generate → gesture preview → depth-split wizard / landmark tweak → one-click export") and quick MCP connection.
- [ ] [Later] **Phase 2: Narrow-screen & touch-only interaction** (p2leditor · new): single-layer contextual bottom bar with no right-click, hover, or shortcut dependency, large touch handles, and fast part correction.
- [ ] [Long-term] **Phase 3: Mobile editing form factor** (p2leditor / p2lrt · new): evaluate a lightweight phone/tablet editing frontend built on the ready `p2l-runtime` mobile backends (connected to desktop `WorkspaceHost` or running trimmed locally).

## Agent & Quality Verification

- [ ] [Ongoing] **Agent collaboration** (p2leditor · deepen): improve targeting, occlusion understanding, and workflow hints; explore cross-session resumable task execution and richer declarative intent-compilation operations.
- [ ] [Ongoing] **Official round-trip & device verification** (p2leditor · deepen): continuous Cubism Editor / Viewer and VTube Studio round-trip checks, desktop visual regression, cross-platform packaging tests, and syncing four-language docs with the in-app tutorial.

## Not Planned

| Tier | Capabilities |
| --- | --- |
| `p2lrt` | Screen-space textures, Matcap, UV flow, auto-ink outlines, sticker paper texture & misregistration, color-script LUTs, LED / neon / shadow-puppet / frosted-glass / glitch / ukiyo-e / blueprint styles, AI style repaint, temporal echo |
| `compat` | Back-face UVs, mouth volume, neck bridging, outline reconstruction, sticker white borders, papercut style, Grease Pencil live lines, line-width preservation, squash & stretch, constraints / drivers, RBF pose interpolation, response curves, procedural finger rigs, growth animation |
| `p2leditor` | Parallax eyes, automatic occlusion ordering, volume-proxy side-view panel, mixed frame rates, small-size output optimization, multi-angle consistent painting, component rig recipes, rig transfer, character mirroring, pose inversion from reference images, cross-model motion transfer, cross-version rig diff/merge, export optimizer |

Out of scope for a rigging editor (belongs in players or applications): live-stream events and audience interaction, emotion/LLM-driven behavior, multi-character online interaction, AR, camera/stage scripting, backgrounds/scenes, face capture, beat-driven animation, sticker-pack export, and reverse VRM export.
