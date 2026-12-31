<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/MODIFIER_AUTHORING_AND_APPLY.md) · **English** · [한국어](../../ko/spec/MODIFIER_AUTHORING_AND_APPLY.md) · [日本語](../../ja/spec/MODIFIER_AUTHORING_AND_APPLY.md)

# Modifier Stack, Manual Editing Coexistence, and Apply Specification

[Documentation](../README.md) · [Document Layer](DOCUMENT_LAYER.md) · [Project Format](PROJECT_FORMAT.md) · [Modifiers Guide](../guide/MODIFIERS.md)

This page defines the current contracts for the modifier stack, manual sculpting, and applying (baking) modifiers. The goal is non-destructive coexistence between ordinary edits and modifiers, with an inspectable, undoable apply path when detaching from generation logic — neither implicitly baking nor silently discarding manual edits.

## Geometry Modifier Stack and Evaluation Contract

- **Document storage**: The modifier stack is stored in `WorkspaceDocument.rigEdits.modifierStack`, recording each node's ID, order, enabled state, targets, config, algorithm version, and plugin package identity. Source layers, base meshes, manual keyforms, and override records remain owned by the document; legacy projects without a modifier stack keep their original generation and override order.
- **Staged evaluation and deterministic DAG parallel bus**: Base authored edits in `RigEditOverlay` replay first, then `RigModifierEvaluator` evaluates active modifiers. `ModifierDagScheduler` partitions the stack into deterministic wave levels based on `requires`, read/write domains, targets, shared parameters, and `exclusiveFamily`: independent nodes within the same wave execute in parallel and merge deterministically in stack order, while any overlap or missing disjoint metadata conservatively inserts a dependency edge to preserve serial order. After each node completes, corrections attributed to that node are applied before passing output downstream.
- **Dependency graph projection**: `DocumentGenerators` projects active nodes as `modifier:<id>`: the first reads `rig:authored`, and subsequent nodes read the previous node's output. Caching and apply planning both rely on actual read and write records. Disabled nodes retain their config and correction records.
- **Built-in geometry modifier (`geometry.bend`)**:
  - Entry: "Bend" in the Modifier panel for mesh targets, or MCP `modifier_plan` / `modifier_add` (algorithm type `geometry.bend`).
  - Behavior: Bends neutral geometry along the mesh's parent local Y axis, pinning the minimum local-Y edge; default angle 15°, range −90° to 90°, 0° preserves original geometry; existing per-vertex parameter deltas are preserved.
  - Export: The authoring stack keeps the recipe, while Cubism and `.p2lrt` consume the recomputed `RigIR` neutral geometry and existing keyforms.

## Unified Editing Contract

Vertex drag, transform box, deform brushes, temporary deform grid, paths and handles, numeric inputs, keyform operations, and MCP commands all obey the same editing contract (interactive tools sample input, while the model layer prepares keyforms, attributes ownership, replays, and validates; bone posing only outputs parameter values and is exempt):

- **Transactional consistency**: Each edit fixes document revision, targets, pose, channels, execution stage, and merge mode; display, picking, snapping, preview, and commit share the exact same stage model and coordinates. If the document changes mid-edit, commit is rejected without producing partial models or history nodes.
- **Off-key values and common keyforms**: By default, required keyforms are prepared at the current parameter values from interpolated results; users may explicitly choose the nearest common keyform (intersecting key values per parameter across selected objects; if the intersection is empty, snapping is blocked with a reason). Pose and merge mode stay fixed for the duration of a gesture.
- **Preserve child appearance**: When parent corrections enable child compensation, keyforms are prepared for children not bound to the current parameter, and intermediate values of independent parameters are adaptively subdivided and verified (up to 8 rounds, up to 16,384 sampled poses per round). If convergence fails within limits, the entire edit is rejected rather than silently approximated.

### Execution Stage, Explicit Manual Stages, and Stage Cursor

Editing tools target where edits land using the **Stage Cursor** and explicit reorderable manual stages (`author.edits`):

| Stage | Source Model and Execution Point |
| --- | --- |
| `base` | Authored model before any modifiers |
| `modifier:<id>` | Immediately after the specified active modifier (writes to the following explicit manual stage) |
| `final` | Explicit manual stage at the end of the stack (equivalent to `base` if none are active) |

- Implicit overrides attached to procedural modifiers in legacy projects can be extracted into explicit reorderable manual stages via `modifier_extract_overrides`, or cleaned up with `modifier_prune_orphaned_overrides` if orphaned; opaque automatic attribution is no longer required (`auto` is kept only for legacy callers).
- Explicit stages accept only geometry and keyform-value edits, not topology operations. A single transaction must not mix stages or reference parameters that do not yet exist at that stage; disabled or failed nodes cannot serve as edit sources. `final` is pinned to the stage position when the edit starts, so modifiers added later do not relocate older corrections.

## Correction Attribution, Merging, and Fingerprints

- **Actual-write attribution**: Attribution is determined from actual modification records on objects and existing keyforms; the last writer owns a channel. Algorithm writes and authored corrections are recorded separately, and cache reuse shares the same algorithm-write records as applied replay.
- **Merge modes (`correction_mode`)**:
  - `delta`: Meshes and warps store local coordinate differences before/after editing, replayed once after each generation before passing downstream without accumulating prior offsets.
  - `absolute`: Stores fixed overrides; untouched components follow generated results, while three-way conflicts keep authored values and report a conflict.
  - Rotation corrections (`RotationCorrections`) use local deltas for pivot/angle and ratios for positive scale, or fixed overrides on explicit assignment; channels such as color and opacity keep explicit set semantics. Legacy overrides without a recorded mode retain original three-way merge rules.
- **Binding fingerprint and mismatch**: Geometry corrections store a binding fingerprint (vertex count, connectivity, UVs, and parent chain for meshes; grid rows/columns, interpolation mode, and parent chain for warps). If the binding changes, the record is preserved and reported as mismatched without being applied; topology is never auto-migrated and must be resolved explicitly.

## Apply Mechanism

`modifier_apply_plan` (`ModifierApplyPlan`) provides read-only scope planning shared by GUI and MCP. Before applying, it reports nodes to be applied, disabled, or kept, correction counts, conflicts, mismatched records, and cross-boundary dependencies; after applying, full replay validation runs:

| Scope (`scope`) | Behavior |
| --- | --- |
| `selected` | Applies the selected node in place as an `AppliedModifierNode`, preserving surrounding nodes and original evaluation order without running the original algorithm again |
| `prefix` | Folds the prefix up through the selected node equivalently into the base authored state, keeping suffix nodes |

Core constraints:

- **No reordering non-commutative chains**: For example, in `A → B → C`, `B(A(base))` cannot be folded into base while continuing to run `A`.
- **Clean Apply exit**: After baking and clearing a prefix or the full stack, runtime-only plugin references are filtered out and ghost state / orphaned records from consumed modifiers are purged, returning the detached model to a clean static project; if `selected` is first in the stack (index 0), it automatically promotes to a clean prefix apply.
- **Channel ownership after a prefix apply**: While the stack keeps other modifiers, it records which mesh channel tracks the folded prefix produced (`appliedChannels`). Remaining and later modifiers such as `expression.cheek` and `expression.gloom` continue those tracks and still leave alone the tracks the artist authored.
- **Explicit legacy migration and direct freeze (`modifier_convert` / `modifier_freeze_ir`)**:
  - `modifier_convert_preview` (read-only dry run) and `modifier_convert` support `mode: "stack"` (rebuilds an editable modifier stack) and `mode: "bake"` (freezes the evaluated legacy model directly into ordinary static content with an empty stack, without triggering legacy generator refits). On mismatch, structured object and `objects.rest_pose` diff details are returned; pass `accept_differences: true` after review to commit.
  - For modifier stacks with missing or incompatible plugins, `modifier_freeze_ir` freezes the currently evaluated/recovered IR directly into ordinary static content and clears the stack (single undoable step).
- **Modules that outlive their base**: When a prefix ends between a base such as `eye/fitted` or `mouth/fitted` and its separate modules, the modules keep measuring the artwork through the applied base. While other modifiers remain, the stack also records the rest bounds of the meshes that the folded prefix moved (`appliedSourceBounds`), so the modules see the same artwork as before the apply. It also records the source layers that the prefix generated (`appliedLayers`), such as the ribbons of `mouth.outline`: the document shows them as layers, but the remaining modules do not read them as artwork.
- **Full validation**: Mismatched corrections on enabled nodes or failed dependencies block apply; fixed-override conflicts keep authored values and warn; authored records on disabled nodes remain dormant and can still be restored when re-enabled or applying a prefix.
- **Offline replay and contract guards**: Applied nodes store before/after outputs, capability contracts, actual input reads, and historical plugin identity, removing runtime dependence on the original plugin package. Upstream edits that break an applied node's input contract are rejected with guidance to handle upstream dependencies.

## Dependencies, Content Editing, and Failure Isolation

- **Cross-boundary dependency checks**: Planning inspects configured capabilities, explicit parameter providers, manual structure references, motion inputs, and shared parent/track/simulation inputs; simulation inputs require rebaking if their identity changes. Currently `selected` and `prefix` scopes are offered without automatic minimal dependency closure selection; undeclared implicit plugin reads are still caught by final rebuild validation.
- **Editing applied motions**: Applied motions create independent authored records preserving original clip data (curves, fades, events, and non-parameter tracks). Disabling does not discard original data, curves are restricted to parameters existing at the original node position, duplicating an applied copy stays at the original stage, and prefix apply turns it into a normal motion. Renaming parameters or parts updates references automatically. Objects with events, non-parameter tracks, or per-track fades use `RigIrBinary` version 7 (objects without new fields remain version 6); applied parameter ranges are stored in `clips` schema 7 (see [Project Format](PROJECT_FORMAT.md#three-layer-version-governance)).
- **Editing applied physics**: Applied physics groups integrate with normal tuning, enable/disable, fitting, deletion, and import; applied built-in swing physics validates by ID and output conflicts without locking unrelated physics lists or frame rates.
- **Explicit, reversible modifier upgrade (`modifier_upgrade`)**: Saved projects stay pinned to their original plugin version and digest and never upgrade silently. When a newer compatible version is installed, users or agents can invoke GUI Upgrade or MCP `modifier_upgrade` (either a single `instance_id` with optional `target_version`, or `upgrade_all: true`) to rebind plugin references and algorithm versions, validated by full rebuild and committed as one undoable history step; applied nodes are excluded.
- **Materialized fallback**: When a modifier references an untrusted embedded plugin or an uninstalled `external-only` heavy plugin/artifact, the host serves saved materialized output so preview, editing unrelated parts, and export continue normally without executing unapproved code.
- **Failure isolation and atomicity**:
  - When a modifier fails on current inputs, its output is rolled back and it plus its downstream dependents pause while independent nodes continue; re-enabling a failed node retries it.
  - If an ordinary edit, settings change, or batch command introduces a **new** modifier failure, or deletes/disables a provider or input parameter required by applied content without satisfying downstream contracts, the entire commit is rejected and model/history remain unchanged.
  - Unchanged pre-existing failures do not block unrelated edits; downstream pauses caused by manually disabling a provider remain recoverable.

Primary source entry points: `GeometryEditStages`, `GeneratedOverrides`, `RotationCorrections`, `JournalRecording`, `RigModifierEvaluator`, `ModifierDagScheduler`, `AppliedModifierNode`, `ModifierApplyPlan`, `WorkspaceModifierUpgrade`, `WorkspaceDocumentCommands`.
