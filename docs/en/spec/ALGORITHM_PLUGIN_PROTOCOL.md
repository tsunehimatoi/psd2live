<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · **English** · [한국어](../../ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [日本語](../../ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

# Algorithm Plugin Protocol and Contract

[Documentation](../README.md) · [Algorithm Plugins Guide](../guide/ALGORITHM_PLUGINS.md) · [Neutral Rig IR and Export Targets](EXPORT_TARGETS.md)

This specification defines the module boundaries, manifest format, worker communication protocol, and JVM contracts for PSD2Live algorithm plugins.

---

## 1. Module Boundaries and Built-in Package Architecture

- **MIT contract layer**: `:algorithm-api` (version `1.10.0`) depends only on `:format-model` and `kotlinx-serialization-json`; it must not depend on the main product module, Umamo, Compose, projects, or history. `:algorithm-worker` provides the standalone persistent JVM worker entry point `AlgorithmWorker.run(...)`.
- **Built-in algorithm modules**:
  - Standalone packaged modules: `:algorithms:physics`, `:algorithms:motion`, `:algorithms:swing`, `:algorithms:simulation`, `:algorithms:geometry` (each built via `:algorithms:<name>:pluginPackage`), and `:algorithms:shadow` (`:algorithms:shadow:pluginPackages`).
  - Shared-runtime binding module: `:algorithms:binding` produces a single shared `shared/runtime.jar` (entry point `ExpressionWorker`) plus lightweight `<slug>/plugin.json` manifests per binding type via `:algorithms:binding:pluginPackages`. Binding modifiers use canonical facade `version = 1` (`rig.scaffold` retains both `v1` and `v2`).
  - Engine-dependent GPL modules (`:algorithms:binding`, `:algorithms:swing`, `:algorithms:simulation`) convert IR through `PuppetIr` in `:umamo-ir-bridge` and do not depend on `:targets:cubism` or the proprietary Cubism SDK.
- **Execution model**: Built-in instances whose package digest matches the bundled package are evaluated in-process; historical package versions and third-party packages are evaluated in persistent worker processes.

---

## 2. Plugin Manifest (`plugin.json`)

The package root must contain `plugin.json`:

- **Identity and protocol**: `protocol` (`1` or `2`), `id`, `version` (SemVer), and `name`.
- **Launch commands (`commands`)**: Argument arrays keyed by platform (such as `windows-x86_64`, `linux-x86_64`, `macos-arm64`) or generic `jvm` (for example `["$JAVA", "-jar", "worker.jar"]`), executed directly without a shell.
- **File integrity (`files`)**: Lists relative paths and SHA-256 digests for all payloads; escaping paths, symlinks, and unlisted files are rejected.
- **Algorithm declarations (`algorithms`)**:
  - `type` must start with `<packageId>/`; may include `aliases` (for stable legacy type names) and an integer `version`.
  - `targets`, `requires`, `provides` (capability aliases), and `exclusiveFamily`.
  - `reads`, `writes`, and `composableKinds`: declare component scopes (such as `mesh`, `deformer`, `parameter`, `part`, `hierarchy`, `relations`, `glue`, `physics`, `motion`, `textures`, `canvas`, `authoring`, `hit_areas`, `rest_pose`, `advanced`, or `*`).
  - `configSchema` and `defaults`.
  - Optional `contextVersion` (default `1`; when set to `2`, receives explicit upstream capability snapshots).
  - Optional `parameters`: declares shared standard parameters (`id/name/min/max/default`), which must be compatible with any upstream definition of the same ID.
  - Optional `derivedOutputs`: declares deterministic derived-object naming rules (`kind`, `localName`, `prefix`, `suffixes`, `numbered`); the host only accepts canonical prefixes and `_2.._10000` numeric suffixes.
- **Package relations**: Optional `dependencies` and `conflicts` (supporting `minimum`, `maximum`, and `exact` SemVer constraints).

---

## 3. Worker Communication Protocol

The host pools persistent worker processes by launch command and package digest. Each process handles requests serially and is recreated on timeout or failure; cancelling an in-flight request terminates the process without committing partial results. Standard output is reserved exclusively for protocol traffic; logs must go to standard error.

### `protocol: 1` (NDJSON + Resource Directory)

- Each request and response is a single line of UTF-8 JSON.
- Binary payloads are stored as content-addressed files in `PSD2LIVE_PLUGIN_RESOURCES` and referenced as `{"sha256": "...", "bytes": N}`.

### `protocol: 2` (Binary Framing, Zero Temp Files)

- Designed for native binaries and high-throughput plugins; the host sets `PSD2LIVE_PLUGIN_PROTOCOL=2` on launch.
- Frame layout: `[u32le headerLen][UTF-8 JSON header][u32le blobCount]([u32le keyLen][UTF-8 key][u32le dataLen][bytes])*`.
- Binary references use inline keys `{"inline": "<key>", "bytes": N}`, avoiding disk writes and repeated hashing.

### Request and Response Structure

- **Request**: Includes `protocol`, `id`, `method`, `type`, `version`, `instance` (and full JVM `invocation`), `config`, `targets`, `capabilities`, a scope-filtered model delta index (`reset`/`changed`/`removed`/`mesh_order`/`deformer_order`), optional portable views (`meshes`/`parameters` with little-endian `f32le` buffers), and optional `context`.
- **Response**: Echoes `protocol` and `id`, and returns exactly one of four mutually exclusive fields:
  1. `commands`: Array of declarative edit commands.
  2. `objects`: Incremental object diff (`changed`/`removed`/`mesh_order`/`deformer_order`; 64 MiB per resource, 512 MiB total).
  3. `changes`: Structured model changes (requires negotiating `model_changes_v1` or `model_changes_v2`).
  4. `error`: Structured error object.

---

## 4. Command Protocol (Language-Agnostic)

External workers may return isolated candidate commands (without directly mutating documents, history, or UI); the host validates actual write scopes and invariants:

| Category | Commands | Primary Write Scopes |
| --- | --- | --- |
| Structure & parameters | `structure` | `parameter` / `hierarchy` / `relations` / `mesh` / `deformer` / `part` |
| Keyforms & channels | `set` / `copy` / `delete` / `parameter_keys` | `mesh` / `deformer` / `parameter` / `glue` |
| Meshes & deformers | `mesh_opacity` / `mesh_positions` / `canvas_geometry` / `canvas_topology` / `canvas_create_warp` / `canvas_create_rotation` / `warp` | `mesh` / `deformer` / `hierarchy` / `authoring` |
| Glue & paths | `canvas_create_glue` / `canvas_glue_edit` / `path_put` / `path_delete` | `glue` / `authoring` |
| Vertex weight groups | `vertex_group_put` / `vertex_group_delete` | `authoring` |
| Physics & motions | `physics` / `motion` | `physics` / `motion` |

Non-shared newly created objects use deterministic IDs: `modifier:<instanceId>:<UTF-8 hex of localName>` (or manifest-approved `derivedOutputs`).

---

## 5. JVM Contract Evolution Interfaces (`:algorithm-api`)

| Interface / Contract | Capability Negotiation | Core Responsibility |
| --- | --- | --- |
| `ModifierAlgorithmPlugin` | Base | Receives read-only `RigIR`, `RigModifierInstance`, and cancellation `checkpoint`; returns candidate `RigIR` (must not mutate input arrays in place) |
| `ContextualModifierAlgorithmPlugin` | `author_context_v1` | Receives immutable `ModifierAlgorithmContext` (`values` metadata up to 1 MiB; `resources` up to 64 MiB each, 10,000 items max, 512 MiB total) |
| `ChangingModifierAlgorithmPlugin` | `model_changes_v1` | Returns `ModifierModelChanges` (explicitly declaring adds, updates, deletes, reuses, and expected previous values; up to 10,000 object ops, 64 MiB per payload) |
| `ModifierSourceInputs` | `source_layers/1` | Passes captured source layer metadata, unpremultiplied RGBA8 pixels, and `to_model` affine matrix (pixel coordinates Y-down) |
| `ReadingModifierAlgorithmPlugin` | `input_reads_v1` / `input_mesh_ids_v1` | Reads objects on demand via `ModifierEvaluationInput` and records an exact `reads` set for fine-grained result caching (up to 10,000 entries) |
| Explicit upstream capabilities | `contextVersion: 2` | Passes resolved upstream provider identities, configs, and package references via `ModifierAlgorithmContext.upstream` |
| Generated image outputs | `model_changes_v2` | Submits newly generated meshes, RGBA8 pixels, and paths via `ModifierModelChanges.rasters` (`ModifierRasterOutput`); the host allocates atlas pages (64 MiB per resource, 256 MiB per batch; requires `mesh`/`part`/`hierarchy`/`textures`/`authoring` write scopes) |

---

## 6. Isolation, Caching, and Failure Semantics

- **Validation and commit**: After merging plugin results, the host validates structure, numerics, write scopes, output IDs, conflicts, and overrides; all mutations commit through isolated candidates and CAS transactions.
- **Failure isolation**: If an unapplied instance fails evaluation, only that instance withholds its output and its downstream dependents pause; unrelated instances continue evaluating. Invalid requests, cancellations, or changes that break applied content reject the entire commit.
- **Cache boundaries**: Plugin catalog snapshots, dependency resolution, and read-set evaluation caches are all keyed by content digests and actual read values; worker exit, disabling, or uninstallation never bypasses availability checks.
- **Metric boundaries**: Algorithm generation, worker IPC, and synchronous bake durations are independent metrics and must not be added directly to canvas GPU readback or window presentation times.
