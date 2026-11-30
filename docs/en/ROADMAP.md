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

Current product sequence: **cross-platform custom plugin loop → built-in style fitting quality & general geometric modifiers → auto-shadows & new effects**.

## Modifier Stack & Plugins

The part and algorithm modifier plugin stack, modifier/manual-edit coexistence (see [Modifier Authoring & Apply](spec/MODIFIER_AUTHORING_AND_APPLY.md)), and the first non-destructive geometric modifier `geometry.bend` have shipped. Next steps:

- [ ] [Next] **Cross-platform custom plugin verification & sharing** (compat · deepen): complete shareable plugin ZIP packaging, exact history replay, HTTPS / SSH credential installation, and cross-language geometry samples across Windows, macOS, and Linux.
- [ ] [Next] **General geometric modifiers (Phase 2)** (compat · refactor): express Lattice and Rotation under the same document evaluation contract, add equivalent adapters and explicit conversion for legacy objects, and add Twist, Wave, and along-path evaluation; introduce error-bounded Cubism sampling baking and loss reporting for pose-dependent nonlinear deformation.
- [ ] [Later] **General geometric modifiers (Phase 3) & baking generated parts** (compat · refactor): bring skeletal skinning and internal form into the modifier contract; bring rasters, meshes, clipping, and draw order of auto-generated parts such as lip lines under an undoable **Apply** that turns them into ordinary paintable layers ([#54](https://github.com/tsunehimatoi/psd2live/issues/54)).
- [ ] [Later] **2D Geometry Nodes** (p2leditor / compat · refactor): node-graph procedural part generation; static output is lossless, while procedural animation requires baking.
- [ ] [Later] **Legacy fallback cleanup & scheduling optimization** (compat · refactor): remove residual legacy template fallbacks in the host without breaking exact replay of historical projects; explore parallel evaluation by read/write dependencies and cancellation of stale candidates.
- [ ] [Long-term] **Deformer-like generators** (compat · refactor): arrays / instancing, rough edges, stroke-generated parts, and morphing.
- [ ] [Ongoing] **Preset modularization** (compat · deepen): connect physics, swing, simulation, and motion recipes to the module registry (see [Rig Presets Architecture](spec/RIG_PRESETS.md)), and complete blend-shape degradation plus versioned "Update Generated Results".

## Lighting & Shadows

The initial **Shadow** panel, world light sphere, cast shadows, and form shadows shipped in v3.9.0. Next directions:

- [ ] [Later] **Auto-shadow refinement for complex scenes** (compat · deepen): improve visual quality for multi-caster / multi-receiver occlusion, Cubism 4.x merged-silhouette compatibility, and automatic skin-tone adjustment.
- [ ] [Later] **Angle-reactive artist shadow / highlight layers** (compat · new): recognize clipped Multiply / Screen layers or `SHADOW` / `HIGHLIGHT` tags and move/fade them with the world light.
- [ ] [Later] **Static key-light extensions** (compat · new): contact shadows, angel-ring hair highlights, and far-side darkening baked into shadow-layer keyforms and deformer color keyforms.
- [ ] [Long-term] **Runtime dynamic lighting** (p2lrt · new): per-pixel normal-map lighting; degrades to static lighting with a loss report on Cubism export.
- [ ] [Long-term] **Hair volume shells & inverse lighting bake** (compat · new): separate or press bangs against the forehead on head pitch; infer normals from painted shading for static key lighting.

## Default Rig & Simulation Quality

- [ ] [Later] **3D-projection presets based on internal form** (compat · deepen): spherical eye sliding and edge compression, torso-twist clothing crease shift, and surface-space textures; planned after internal form moves into the modifier stack.
- [ ] [Later] **Auto-generation detail polish** (compat · deepen): brow springs and emotion fan-out, segmented dental arch and mouth-cavity shading, head-attached clipped neck shadow, front/back hair draw-order swaps on head turn, hair-stiffness knob linked to pendulums, rigid accessories pinned to cloth with auto-Glue, VBridger vowel mapping, and re-baselining absolute blend shapes after editing base keyforms.
- [ ] [TBD] **Rigid-body preservation** (p2leditor · optimize): automatically insert Rotation deformers for buttons, glasses, and similar rigid props.
- [ ] [Long-term] **Deformation-aware texture density & missing-region hints** (p2leditor · new): automatically raise resolution in stretched areas and highlight unpainted regions exposed at extreme angles.
- [ ] [Long-term] **Multi-angle turnaround** (compat · new): morphing and cross-fading across front, 3/4, and side artwork sets.
- [ ] [Ongoing] **Simulation quality & performance** (compat · optimize): reduce baking time for long hair and complex garments, and improve modal fitting and drag amplitude consistency on thin strands.

## Editing Tools

See [Deformers & Parameters](spec/DEFORMER_AND_PARAMETER_SPEC.md#tool-comparison-and-gaps) for the deform-tool comparison.

- [ ] [Ongoing] **Painting tools** (p2leditor · deepen): tablet pressure, canvas rotate/flip view, smudge and watercolor blending, selection transform and liquify, merged-canvas eyedropper, brush presets, and flow.
- [ ] [Ongoing] **Mesh & deform tools** (p2leditor · deepen): mesh presets, ribbon-stroke vertex placement, custom symmetry axes; multi-key geometry editing, live symmetry, automatic four-corner synthesis, cross-parent paste, path and perspective modes for temporary deform, and per-vertex lock/hide.
- [ ] [Later] **Texture mapping (UV transform) editing** (p2leditor · deepen): UV transform editing at per-layer pixel dimensions.
- [ ] [Ongoing] **Blend Shape & Glue workflows** (p2leditor · deepen): Blend Shape weight-limit curves and authoring UI; expanded Glue pairing and repair diagnostics; cleaner canvas-visibility vs. export-visibility controls.
- [ ] [TBD] **Appearance refit on hierarchy drag-and-drop** (p2leditor · deepen): optional appearance-preserving deform refit when reparenting.

## Skeleton, Physics & Animation

- [ ] [Next] **External host verification of baked physics & WAV lip sync** (compat · deepen): verify exported physics and lip-sync keyframe tracks in target players and external hosts.
- [ ] [TBD] **Skeleton & skinning gap audit** (compat · deepen): audit gaps against mainstream 2D skeletal tools and prioritize them.
- [ ] [Long-term] **Soft bodies, rigid chains & bone constraints** (compat · deepen): surface attachment, contact constraints, foot locking, center-of-mass balance, and gaze locking, solved and baked into combined keyforms.
- [ ] [Long-term] **Shape animation, image-sequence tracks & 3D motion retargeting** (compat / p2leditor · new): flipbook atlas tracks with frame stepping; BVH / VMD conversion to `motion3` curves.
- [ ] [Ongoing] **Physics & animation details** (p2leditor · deepen): global physics settings such as wind with export, part-opacity curve editing in motions, and undoable upgrades for default motions.

## Layout, Export & Performance

- [ ] [Next] **Hardware verification of asset follow under Native Preview** (p2leditor · deepen): verify placed-asset motion follow and first-switch responsiveness under Cubism Native Preview on desktop hardware.
- [ ] [Later] **AI assistance in Layout** (p2leditor · new): alignment, matting, and occlusion-inpainting assistance on top of the existing asset library and layered import.
- [ ] [Later] **Newer Cubism format features** (p2leditor · deepen): offscreen drawing and draw-order groups, extended interpolation types, model templates, and CSV exchange.
- [ ] [Long-term] **ArtPath** (p2leditor · new): vector stroke objects.
- [ ] [Ongoing] **Export & project performance** (p2leditor · optimize): improve loss-report presentation and version checks, raster vs. native rendering fidelity comparisons, CLI batching, and unified sidecar model-reference maintenance; advance incremental rebuilds on edit commit (reducing atlas waits during batch texture swaps) and optional history compaction.

## Runtime & Stylization

- [ ] [Later] **Flipbook animated texture atlases** (compat / p2lrt · new): play frame animations in the runtime, degrading to multi-mesh switching in Cubism.
- [ ] [TBD] **Screen-space stylized post-processing** (p2lrt · new): pixel art, halftone/screentone, ASCII art, etc. (to be aligned with the "Not Planned" boundary).
- [ ] [Long-term] **Extended runtime effects** (p2lrt / compat · new): gradient-map recoloring, runtime texture drawing (doodles/stickers), particles, AOV render passes (depth / normal / UV / motion vectors), and 3D prop sockets.

## Minimalist Workspace & Mobile

A streamlined entry point for beginners and touch devices that hides complex panels and keeps only auto-generation, gesture preview, a touch-friendly depth-split wizard, facial landmark tweaking, and part correction, while delegating advanced edits to MCP—built on the same `.psd2live` projects and `WorkspaceHost` command channel.

- [ ] [Later] **Phase 1: Desktop minimalist mode** (p2leditor · new): toggleable minimalist view on desktop validating the four-step loop ("import & generate → gesture preview → depth-split wizard / landmark tweak → one-click export") and quick MCP connection.
- [ ] [Later] **Phase 2: Narrow-screen & touch-only interaction** (p2leditor · new): single-layer contextual bottom bar with no right-click, hover, or shortcut dependency, large touch handles, and fast part correction.
- [ ] [Long-term] **Phase 3: Mobile form factor** (p2leditor / p2lrt · new): evaluate phone/tablet deployment (lightweight frontend connected to desktop `WorkspaceHost`, or trimmed local execution on `.p2lrt`).

## Agent & Quality Verification

- [ ] [Ongoing] **Agent collaboration** (p2leditor · deepen): improve tool discovery, targeting, occlusion understanding, and workflow hints; explore cross-tool transactions, structured history diffs, and resumable task execution.
- [ ] [Ongoing] **Official round-trip & device verification** (p2leditor · deepen): continuous Cubism Editor / Viewer and VTube Studio round-trip checks, desktop visual regression, cross-platform packaging tests, and syncing four-language docs with the in-app tutorial.

## Not Planned

| Tier | Capabilities |
| --- | --- |
| `p2lrt` | Screen-space textures, Matcap, UV flow, auto-ink outlines, sticker paper texture & misregistration, color-script LUTs, LED / neon / shadow-puppet / frosted-glass / glitch / ukiyo-e / blueprint styles, AI style repaint, temporal echo |
| `compat` | Back-face UVs, mouth volume, neck bridging, outline reconstruction, sticker white borders, papercut style, Grease Pencil live lines, line-width preservation, squash & stretch, constraints / drivers, RBF pose interpolation, response curves, procedural finger rigs, growth animation |
| `p2leditor` | Parallax eyes, automatic occlusion ordering, volume-proxy side-view panel, mixed frame rates, alpha-edge bleed repair, small-size output optimization, multi-angle consistent painting, component rig recipes, rig transfer, character mirroring, pose inversion from reference images, cross-model motion transfer, cross-version rig diff/merge, export optimizer |

Out of scope for a rigging editor (belongs in players or applications): live-stream events and audience interaction, emotion/LLM-driven behavior, runtime state machines, touch and multi-character interaction, AR, camera/stage scripting, backgrounds/scenes, face capture, beat-driven animation, sticker-pack export, and reverse VRM export.
