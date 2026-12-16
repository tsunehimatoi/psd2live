<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · **English** · [한국어](../../ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [日本語](../../ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

# Algorithm Plugin Protocol & Contract

[Documentation](../README.md) · [Algorithm Plugins Guide](../guide/ALGORITHM_PLUGINS.md) · [Project Format v3](PROJECT_FORMAT.md) · [Neutral Rig IR & Export Targets](EXPORT_TARGETS.md)

This specification defines PSD2Live's unified 3-mode plugin runtime, frozen Host ABI, manifest and worker protocols, packaging and shared resource pool policies, and SHA-256 trust verification contract.

---

## 1. Unified 3-Mode Plugin Runtime

Plugins declare their execution mode via `runtimeMode` in `plugin.json`, scheduled and validated under one unified host boundary:

| Runtime Mode | Target Use Case | Core Isolation & Loading Mechanism |
| --- | --- | --- |
| `jvm-inprocess-v1` | Official built-ins and lightweight JVM/Kotlin third-party plugins | **Thin JAR + Shadow Copy hot-plug + `libs/*.jar` isolation**: each `(id, version, digest)` is shadow-copied into a temporary directory (avoiding Windows file locks for restart-free hot-unload/swap) and loaded in a child-first `URLClassLoader` isolating private dependencies while delegating parent-first only for frozen host ABI packages; zero-IPC direct memory invocation |
| `wasm-inprocess-v1` | Cross-language sandboxed plugins (Rust / C / C++ / Zig compiled to `.wasm`) | **Pure-JVM WebAssembly sandbox (Chicory)**: zero native library dependencies and zero host filesystem or network imports; `.wasm` binaries load into heap memory as immutable modules (zero disk locks); requires exports `memory`, `psd2live_alloc(i32) -> i32`, `psd2live_execute(i32, i32) -> i64` (high 32-bit pointer, low 32-bit length), and optional `psd2live_dealloc(i32, i32)` |
| `external-service-v1` | Heavy AI, Python, ONNX, or GPU inference plugins | **Isolated child process / service**: native crashes, Python tracebacks, or GPU OOMs are strictly contained to the plugin instance and never crash the host JVM; resolves shared pools with SHA-256 checks before launch and injects `PSD2LIVE_EXTERNAL_ARTIFACTS`, `PSD2LIVE_MODELS_DIR`, and `PSD2LIVE_RUNTIMES_DIR` |

Legacy worker processes (`jvm-worker` and external process plugins without `runtimeMode`) remain supported through the pooled persistent worker backend.

### Module Boundaries

- **MIT contract layer**: `:algorithm-api` depends only on `:format-model` and `kotlinx-serialization-json`, never on the main app, Compose, project, or history modules. `:algorithm-worker` provides the standalone persistent JVM worker entry point.
- **Built-in algorithm modules**: Cover `binding` (shared runtime), `physics`, `motion`, `swing`, `simulation`, `geometry`, and `shadow`. Modules exchange IR through `:format-model` without depending on `:targets:cubism` or third-party proprietary SDKs.

---

## 2. Frozen `SourceArtwork` ABI v1

The host exposes read-only source artwork metadata through a frozen pure-data view under schema `source_artwork/1` (context key `source_artwork_v1`, `abiVersion = 1`):

- **Strict internal isolation**: Host-internal types (source parsing and classification internals) never cross the plugin boundary.
- **Pure-data snapshot**: `SourceArtworkViewV1` carries canvas dimensions and a list of `SourceLayerSnapshotV1` items (`layerId`, `name`, pixel-space `SourceLayerBoundsV1`, `semanticTags`, `parentId`, `opacity`, `visible`, `anchorX`, `anchorY`).
- **Additive-only evolution**: Within `abiVersion == 1`, existing field names, types, and semantics are frozen; future revisions may only append optional fields with defaults.

---

## 3. Plugin Manifest (`plugin.json`)

The package root must contain `plugin.json`:

- **Identity and mode**: `protocol` (`1` or `2`), `id`, `version` (SemVer), `name`, optional `runtimeMode` (`jvm-inprocess-v1` / `wasm-inprocess-v1` / `external-service-v1`), `entrypointClass` (required for `jvm-inprocess-v1`, pointing to an `InProcessModifierModule` implementation), `libs` (optional extra JAR paths for `jvm-inprocess-v1`), and `wasmModule` (required when a WASM package contains multiple `.wasm` files).
- **Embedding and external artifacts**: Optional `embedPolicy` (`auto` by default, embedding when `<= 10 MB`; `embed`; or `external-only` for heavy plugins) and `externalArtifacts` (`artifactId`, `sha256`, `sourceRef`, `sizeBytes`, `kind`).
- **Launch commands (`commands`)**: For external-process plugins, platform-keyed argument arrays (e.g., `windows-x86_64`, `linux-x86_64`, `macos-aarch64`) or generic `jvm` / `python`, supporting the `$JAVA` and `$PYTHON` host interpreter tokens, executed directly without a shell.
- **File integrity (`files`)**: Relative paths and SHA-256 digests of all payload files; path traversal, symlinks, and unlisted files are rejected.
- **Algorithm declarations (`algorithms`)**:
  - `type` must start with `<packageId>/`; optional `aliases` and integer `version`.
  - `targets`, `requires`, `provides`, `exclusiveFamily`.
  - `reads`, `writes`, `composableKinds`: declared read/write domains (`mesh`, `deformer`, `parameter`, `part`, `hierarchy`, `relations`, `glue`, `physics`, `motion`, `textures`, `canvas`, `authoring`, `hit_areas`, `rest_pose`, `advanced`, or `*`).
  - `configSchema`, `defaults`, optional `contextVersion` (`2` receives explicit upstream capability snapshots), `parameters` (shared standard parameters), and `derivedOutputs` (deterministic derived object naming rules).
- **Package relations**: Optional `dependencies` and `conflicts` (`minimum`, `maximum`, `exact` SemVer ranges).

---

## 4. Packaging Policy and Global Shared Resource Pools

- **Lightweight embedding (manifest `auto` / `embed`, mapped to v3 archive policy `embed-if-lightweight`)**: Non-builtin plugins `<= 10 MB` are deduplicated into `plugins/<sha256>.p2lplugin` when saving v3 projects, read lazily on demand, and pruned by GC when unreferenced (see [Project Format v3](PROJECT_FORMAT.md#embedded-lightweight-plugins-vs-external-only-heavy-plugins)).
- **Heavy external-only plugins (`external-only`)**: AI weights, ONNX models, and Python/CUDA runtimes are never bundled into `.psd2live`; only declarative `externalArtifacts` metadata is recorded.
- **Global shared pools**:
  - `~/.psd2live/models/`: shared AI models, weights, and checkpoints;
  - `~/.psd2live/runtimes/`: shared Python environments, CUDA/ROCm, or ONNX runtimes (`kind` in `runtime`, `python`, `venv`, `conda`, `cuda`, `rocm`, `ort-runtime`).
  - Every artifact is strictly verified by size and SHA-256; missing or mismatched artifacts block launch while preserving materialized fallback.
- **Materialized fallback**: When an `external-only` plugin or its local artifacts are missing, preview, editing unrelated parts, and export continue normally from saved materialized output; local installation is required only to re-run that modifier.

---

## 5. Trust Registry and Untrusted Plugin Confirmation

The host maintains an offline-first SHA-256 verified plugin trust registry with five trust levels:

| Status | Meaning | Executable | Stays Verified on Project Share |
| --- | --- | --- | --- |
| `VERIFIED_OFFICIAL` | Official built-in and official registry-verified plugins | Yes | Yes |
| `VERIFIED_COMMUNITY` | Community registry-verified plugins | Yes | Yes |
| `USER_TRUSTED` | Explicitly trusted by the user by SHA-256 (`~/.psd2live/trusted-plugins.json`) | Yes | No (local machine only) |
| `DEV_LOCAL` | Local Dev Mode source directory | Yes | No (untrusted on other machines) |
| `UNTRUSTED` | Not present in the verified registry or local trust store | No (materialized only) | No |

- **Offline-first + signed incremental updates**: Ships with a bundled `verified-plugins.json` baseline and supports Ed25519-signed incremental manifest overlays.
- **Untrusted embedded plugin flow**: Opening a v3 project containing untrusted embedded plugins **never executes embedded code**. The project opens safely in materialized mode and displays each plugin's ID, version, and full SHA-256 so the user can choose **Keep Materialized Only** or **Trust & Enable** by SHA-256.

---

## 6. Worker Communication Protocol and Command Contract

Persistent workers (`external-service-v1` and legacy external workers) are pooled by command and package digest. Standard output is reserved for protocol traffic; logs must go to standard error.

- **`protocol: 1` (NDJSON + resource directory)**: One UTF-8 JSON line per request/response; binary payloads live in `PSD2LIVE_PLUGIN_RESOURCES` referenced as `{"sha256": "...", "bytes": N}`.
- **`protocol: 2` (binary framing, zero temp files)**: Host sets `PSD2LIVE_PLUGIN_PROTOCOL=2`; frame layout is `[u32le headerLen][UTF-8 JSON header][u32le blobCount]([u32le keyLen][UTF-8 key][u32le dataLen][bytes])*`, with inline refs `{"inline": "<key>", "bytes": N}`.
- **Mutually exclusive responses**: Return one of `commands` (declarative edit commands), `objects` (incremental object diffs, 64 MiB per resource / 512 MiB total), `changes` (`model_changes_v1`/`v2`), or `error`.
- **`wasm-inprocess-v1` (Chicory JSON payload)**: Request JSON carries `protocol`, `runtimeMode`, `type`, `version`, `instance`, `config`, `targets`, `parameters`, `declared_parameters`, `meshes`, and `context`; response is `{"commands": [...]}` or `{"error": "..."}` (16 MiB limit per request/response).
- **Cross-language commands**: Cover `structure`, `set`/`copy`/`delete`/`parameter_keys`, `mesh_opacity`/`mesh_positions`/`canvas_geometry`/`canvas_topology`/`canvas_create_warp`/`canvas_create_rotation`/`warp`, `canvas_create_glue`/`canvas_glue_edit`/`path_put`/`path_delete`, `vertex_group_put`/`vertex_group_delete`, and `physics`/`motion`. Non-shared new objects use deterministic IDs `modifier:<instanceId>:<localNameUtf8Hex>` (or manifest-approved `derivedOutputs`).

---

## 7. JVM Evolution Interfaces (`:algorithm-api`)

| Interface / Contract | Capability | Core Responsibility |
| --- | --- | --- |
| `InProcessModifierModule` | `jvm-inprocess-v1` | In-process JVM plugin entrypoint (Kotlin `object` singleton or public no-arg constructor) declared via `entrypointClass` |
| `ModifierAlgorithmPlugin` | Base | Receives read-only `RigIR`, `RigModifierInstance`, and cancellation `checkpoint`; returns candidate `RigIR` without mutating inputs |
| `ContextualModifierAlgorithmPlugin` | `author_context_v1` | Receives immutable `ModifierAlgorithmContext` (`values` ≤ 1 MiB; `resources` ≤ 64 MiB each, max 10,000 items, 512 MiB total) |
| `ChangingModifierAlgorithmPlugin` | `model_changes_v1` | Returns `ModifierModelChanges` (explicit add/update/delete/reuse with expected previous values; max 10,000 ops, 64 MiB per payload) |
| `ModifierSourceInputs` | `source_layers/1` | Provides captured source layer metadata, unpremultiplied RGBA8 pixels, and `to_model` affine matrices |
| `SourceArtworkViewV1` | `source_artwork/1` | Frozen read-only source artwork metadata snapshot (`source_artwork_v1`) |
| `ReadingModifierAlgorithmPlugin` | `input_reads_v1` / `input_mesh_ids_v1` | Reads objects on demand via `ModifierEvaluationInput` and records exact `reads` sets for fine-grained cache reuse |
| Explicit upstream capabilities | `contextVersion: 2` | Passes resolved upstream provider identities, configs, and package refs via `ModifierAlgorithmContext.upstream` |
| Generated image output | `model_changes_v2` | Submits new meshes, RGBA8 rasters, and paths via `ModifierModelChanges.rasters` for host atlas packing (64 MiB per resource, 256 MiB per batch) |

---

## 8. Isolation, Caching, and Failure Semantics

- **Validation and commit**: After merging plugin results, the host validates structure, numerics, write scopes, output IDs, conflicts, and overrides; all mutations commit via isolated candidates and CAS transactions.
- **Failure isolation**: If an unapplied instance fails or an external service crashes, only that instance is withheld and its downstream dependents pause while unrelated instances continue. Invalid requests, cancellations, or mutations breaking applied contracts reject the entire commit.
- **Cache boundaries**: Catalog snapshots, dependency resolution, and read-set evaluation caches validate against content digests and actual read values; uninstalling, disabling, or revoking trust never bypasses availability checks.
