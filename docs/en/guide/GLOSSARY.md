# Glossary

This glossary defines the core concepts used across the PSD2Live UI, documentation, CLI, MCP server, and algorithm plugins so newcomers, Cubism users, plugin authors, and AI agents share the same terminology.

---

## 1. 2D Rigging Fundamentals

| Term | Alias / Identifier | Meaning |
| --- | --- | --- |
| **ArtMesh** | Mesh | A 2D triangle mesh bound to a Texture Atlas region—the fundamental deformable drawing unit. |
| **Layer** | Layer | A source artwork layer from PSD or the canvas carrying semantic tags, visibility, and paint pixels; generates its ArtMesh. |
| **Warp Deformer** | Warp | A 2D lattice deformer with Bezier controls that smoothly bends child objects such as faces, hair, and clothing. |
| **Rotation Deformer** | Rotation | A rigid pivot-based deformer controlling translation, rotation, and scale for joints (head, torso, limbs). |
| **Deform Path** | Path | A curve-based deformer that bends an ArtMesh along control handles, suited to strands and ribbons. |
| **Part** | Part | A logical hierarchy folder that groups objects and controls group opacity without deforming geometry. |
| **Parameter / Axis** | Parameter | A numeric channel driving rig deformation (e.g., `ParamAngleX`, `ParamEyeLOpen`) with min, default, and max bounds. |
| **Keyform** | Keyform | A saved deformed shape of a rig object at a specific parameter value (or parameter combination). **Distinct from timeline Keyframes.** |
| **Keyframe** | Keyframe | A parameter value sample at a specific timestamp on an animation timeline (Motion Clip). |
| **Blend Shape** | Blend Shape | An additive delta parameter channel layered on top of base deformation without combinatorial keyform explosion. |
| **Texture Atlas** | Atlas | Packed texture pages holding rasterized ArtMesh image regions for rendering and export. |
| **Glue** | Glue | A weighted boundary bond between two ArtMeshes that prevents seams or gaps when bending or opening mouths. |
| **Draw Order** | Draw Order | An integer depth ordering for ArtMeshes (higher draws in front); can vary with parameters. |
| **Clipping Mask / Clipping ID / Inverted Mask** | Clipping Mask | Restricts an ArtMesh to render inside (or outside, when inverted) one or more mask ArtMeshes referenced by Clipping ID (e.g., iris clipped to sclera). |
| **Hit Area** | Hit Area | An ArtMesh region exposed to host apps (games, VTuber trackers) for pointer hit-testing. |

---

## 2. PSD2Live-Specific Concepts

| Term | Identifier | Meaning |
| --- | --- | --- |
| **Workspace Document** | `WorkspaceDocument` | The persistent source of truth inside a `.psd2live` project: source artwork/layers, layer overrides, replayable `RigEditOverlay`, settings, and mesh overrides. |
| **Rebuild + Replay** | Rebuild + Replay | On reopen or history checkout, PSD2Live rebuilds the base rig and replays `RigEditOverlay` and modifiers deterministically, enabling safe branching undo/redo. |
| **Layout Project** | Layout Project | A pre-rig draft project for arranging layers, painting, or importing AI/bridge assets; convert to a full rig anytime with **Generate Rig** (`rig_generate`). |
| **Modifier Stack** | Modifier Stack | An ordered stack of algorithmic nodes (physics, swing, cloth simulation, custom plugins) that can be reordered, toggled, tuned, or baked via **Apply up to here**. |
| **Materialized Rig** | Materialized Rig | A safe snapshot mode that renders saved geometry and parameters without executing plugin code (used when opening v3 projects with untrusted embedded plugins). |
| **Checkpoint** | Checkpoint | A named milestone in project history for quick comparison or rollback during manual refinement or AI collaboration. |
| **Pin Weight** | Pin Weight | Per-vertex constraint weight in 2D cloth/hair simulation (`1.0` fully pinned, `0.0` free to move). |
| **Texture Enhance** | Texture Enhance | Generates high-resolution vectorized candidates for selected layers with side-by-side comparison before adopting or reverting. |
| **Asset Bridge** | Asset Bridge | Extensible workflow connecting external drawing or AI generation tools directly to project layers. |
| **Neutral Rig IR** | `RigIR` | Target-agnostic intermediate representation compiled into all export formats (Cubism, Spine, Unity, Web, video, etc.). |
| **Open Runtime Format** | `p2lrt` | PSD2Live's compact binary runtime format with official Rust, Web, and Godot runtimes. |

---

## 3. AI / MCP Authoring Concepts

| Term | Identifier | Meaning |
| --- | --- | --- |
| **State Token** | `state` | An opaque optimistic-concurrency (CAS) token representing the current project revision. Every write must pass the latest `state` or fails with `state_conflict`. |
| **History Node** | `history_node_id` | Identifier of a node in the branching history tree. Checking out another node preserves all branches for non-destructive comparison. |
| **Target Addressing** | `kind:id` | Canonical object selector used in operation requests: `mesh:`, `warp:`, `rotation:`, `part:`, `glue:`. |
| **Toolset Profile** | `core` / `full` | MCP exposure mode: `core` folds related operations into family tools to save context tokens; `full` exposes every public operation directly. |
| **Background Job** | Job (`job_id`) | Async handle returned by long-running operations (import, rig generation, simulation bake, plugin build, export); poll via `job_get`. |
| **Dry Run** | `dry_run` | Evaluates and replays candidate edits on an isolated copy, returning diagnostics and change summaries without mutating the project. |
| **Idempotency Key** | `request_id` | Client-supplied unique ID preventing duplicate history commits on retries. |

---

## 4. Algorithm Plugins & Hot-Reload Concepts

| Term | Identifier | Meaning |
| --- | --- | --- |
| **JVM In-Process Plugin** | `jvm-inprocess-v1` | Low-latency thin JAR implementing `InProcessModifierModule` inside a child-first `URLClassLoader`, using Shadow Copy on Windows to avoid file locks. |
| **WASM In-Process Plugin** | `wasm-inprocess-v1` | Pure-JVM Chicory-interpreted WebAssembly module loaded into memory with zero host imports and zero file locks. |
| **External Service Plugin** | `external-service-v1` | Isolated child process for heavy Python / AI / ONNX / GPU inference; crashes or VRAM OOMs never crash the host JVM. |
| **Candidate / Adopted Artifact** | `CANDIDATE` / `ADOPTED` | Dev builds start as `CANDIDATE` (24h TTL) and promote to permanent `ADOPTED` once applied via `modifier_code_apply`, preserving undo/redo and reopen replay. |
| **Code-Swap Plan Token** | `plan_token` | Short-lived (5 min) HMAC-SHA256 signed token issued by `modifier_code_plan` and consumed by `modifier_code_apply` for atomic hot reload. |
| **Trust Tiers** | `PluginTrustLevel` | Offline-first SHA-256 trust levels: `VERIFIED_OFFICIAL`, `VERIFIED_COMMUNITY`, `USER_TRUSTED`, `DEV_LOCAL`, and `UNTRUSTED`. |
| **Embed Policy** | `embedPolicy` | Controls whether non-builtin plugins (default ≤ 10 MB) are embedded inside v3 `.psd2live` archives or kept `external-only`. |

---

Related: [Workflows](WORKFLOWS.md) · [User Guide](USER_GUIDE.md) · [MCP Authoring](../agent/MCP_AUTHORING.md) · [Plugin Development & Hot Reload](PLUGIN_DEVELOPMENT.md)
