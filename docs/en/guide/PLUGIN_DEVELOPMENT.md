# Algorithm Plugin Development & Hot-Reload Guide

This guide is for **plugin authors** and **AI coding agents**. It covers runtime selection, multi-language authoring, live hot-reload iteration, packaging, and trust/distribution.

> Looking only to install and use existing plugins? Start with [Algorithm Plugins](ALGORITHM_PLUGINS.md). For wire-level schemas and binary framing, see [Algorithm Plugin Protocol](../spec/ALGORITHM_PLUGIN_PROTOCOL.md).

---

## 1. Choosing a Runtime Mode

| Runtime Mode (`runtimeMode`) | Typical Stack | Isolation & Performance | Auto-Embed in v3 (≤10 MB) | When to Choose |
| --- | --- | --- | --- | --- |
| **`jvm-inprocess-v1`** | Kotlin / Java geometry & numeric algorithms | In-process child-first `URLClassLoader` + Windows Shadow Copy (no file locks) | Yes | Lowest latency; direct `:algorithm-api` & `:format-model` reuse |
| **`wasm-inprocess-v1`** | Rust / C / C++ / AssemblyScript `.wasm` | Pure-JVM Chicory interpreter loaded in memory; zero host imports, zero file locks | Yes | Portable, isolated lightweight algorithms |
| **`external-service-v1`** | Python / PyTorch / ONNX / GPU inference | Isolated child process (crashes/OOM never crash host); SHA-256 `externalArtifacts` cache | No (typically `external-only`) | Heavy AI/ML or custom Python/native runtimes |
| **Legacy External Worker** (omitted or `jvm-worker`) | Rust / Python / C / C++ / C# / Kotlin process | Pooled persistent child process (`protocol: 2` binary frames or `protocol: 1` NDJSON) | Size-dependent | Fast multi-language prototypes with `extensions/plugin-sdk/` |

---

## 2. Development Workflow: Scaffold to Package

### 2.1 Inspect Host Contract & Staged SDK

Call MCP `plugin_dev(op=contract)` (or `plugin_dev_contract`) to retrieve:

- Current `host_api_version`, supported `protocol` (`1..2`), and `context_version` (`1..2`);
- Local JDK 25+ and Gradle detection status;
- Host SDK JAR staging directory (`~/.psd2live/extensions/plugin-sdk/<host_api_version>/`, overridable via `-Dpsd2live.sdkDir` or `PSD2LIVE_SDK_DIR`);
- Supported `targets`, `components`, `config_schema_keywords`, `ui_field_types`, and a `minimal_example`.

### 2.2 Path A: Managed Kotlin Build (`managed_build`)

1. **Scaffold**: Call `plugin_dev(op=scaffold)` with an empty directory, plugin ID, and package name to generate a standalone Gradle project (`plugin-meta.json`, `PluginWorker.kt`, `workerJar`, and `pluginPackage` task).
   > Note: The default scaffold targets external JVM worker mode (`protocol: 1`, `worker.jar`). For `jvm-inprocess-v1`, implement `InProcessModifierModule` and declare `runtimeMode: "jvm-inprocess-v1"` plus `entrypointClass` in `plugin.json` (see Protocol Spec).
2. **Register source**: Call `plugin_dev(op=register, mode="managed_build", profile_id="custom-plugin")`, persisting a deterministic `source_id` in `~/.psd2live/dev-sources.json`.
3. **Build**: Call `plugin_dev(op=build)` (async job). The host fingerprints the source tree (ignoring `build/`, `.gradle/`, `.git/`), runs `pluginPackage --no-daemon`, verifies `build/plugin/plugin.json` + file SHA-256s, and seals a `CANDIDATE` artifact (`art_<digest>`).

### 2.3 Path B: Pre-Built Multi-Language Package (`built_package`: Rust / Python / WASM / C / C++ / C#)

1. **SDKs & examples**:
   - Python / Rust SDK and packager: [`extensions/plugin-sdk/`](../../../extensions/plugin-sdk/README.md) (`python/psd2live_plugin.py`, `rust/psd2live_plugin_sdk/`, `pack.py`);
   - 6-language examples & protocol harness: [`extensions/examples/`](../../../extensions/examples/README.md);
   - Native Rust multi-algorithm reference: `extensions/native-core/`.
2. **Package**: Run `python extensions/plugin-sdk/pack.py <plugin-dir>` to generate `plugin.json` (with SHA-256 `files` map) and a `.zip`.
3. **Local protocol test (external workers)**: Run `python extensions/examples/test_fade.py -- <command>` to verify framing and command output.
4. **Register dev source**: Call `plugin_dev(op=register, mode="built_package", path="<dir-or-zip>")` to plug directly into the hot-reload loop below.

---

## 3. Plugin Hot-Reload & Live Iteration

PSD2Live does **not** run background filesystem watchers. All reloads are explicit and command-driven to guarantee atomic builds, undoable history, and clean rollback on failure.

```mermaid
flowchart LR
    A["Edit Plugin Source"] --> B["plugin_dev(op=build)<br/>Seal CANDIDATE Artifact"]
    B --> C["modifier(op=code_plan)<br/>Verify Capabilities/Deps/Schema<br/>Issue plan_token (5m)"]
    C --> D["modifier(op=code_apply)<br/>Bump executionGeneration<br/>Atomic History Swap"]
    D --> E["view_render & Verify"]
    E -->|Rollback| F["Ctrl+Z / history_checkout<br/>Restore Previous Version"]
    E -->|Iterate| A
```

### 3.1 4-Step MCP Hot-Reload Loop (Recommended for Agents & Scripts)

1. **Build new artifact**: `plugin_dev(op=build, source_id="...")`
   - Produces an immutable `artifact_id` (`CANDIDATE`, 24h TTL).
   - Build failures return structured Kotlin diagnostics and a log path under `~/.psd2live/dev-logs/<sourceId>-<ts>.log`.
2. **Plan code swap**: `modifier(op=code_plan, artifact_id="...", instance_ids=[...])`
   - Validates `appliedCapabilities` prefix guard, dependency closure, algorithm type/version/targets, and `configSchema`;
   - Returns an HMAC-SHA256 signed `plan_token` (5 min TTL) and `replayed_instance_ids`.
3. **Apply atomically**: `modifier(op=code_apply, state="...", plan_token="...", request_id="...")`
   - Increments `executionGeneration`, commits `modifier_rebind` in one CAS history node, and replays affected modifier instances;
   - Promotes the artifact from `CANDIDATE` to permanent **`ADOPTED`** so `Ctrl+Z`, redo, and project reopen always replay cleanly.
4. **Verify or roll back**: Call `view_render` to inspect output; undo with `history_checkout` or keep iterating from step 1.

### 3.2 GUI Live Update Flow

- **Attach dev artifact**: In **Modifier Stack → Add Preset → Custom Extension**, select any built dev artifact.
- **Update code**: Click **Update Code…** on a modifier card, choose a registered source (or browse a folder), optionally update all instances sharing the same `pluginId`, and click **Build & Apply**.
- **Manage sources & artifacts**: Open **Settings → Algorithm Plugins** to inspect or **Detach** dev sources and view retained `candidate` / `adopted` artifacts.

### 3.3 How Reloading Avoids Locks & Stale Processes

- **`jvm-inprocess-v1`**: Shadow-copies JARs and `libs/*.jar` to a temp directory before loading to avoid Windows file locks; ref-counted unloading safely closes old classloaders.
- **`wasm-inprocess-v1`**: Reads `.wasm` fully into memory as an immutable `WasmModule` with zero file locks.
- **`external-service-v1` & external workers**: Worker pools are keyed by `(storeRoot, protocol, command, files, dependencies, executionGeneration, extraEnvironment)`. Any code or `executionGeneration` change spawns a fresh worker while retiring old sessions asynchronously.

---

## 4. Packaging, Trust & Distribution

1. **Export shareable `.zip`**:
   - Managed dev artifacts: `plugin_dev(op=export, artifact_id="...", output_path="...")` preserves `plugin.json`, digest, and dependency lock;
   - SDK plugins: `python extensions/plugin-sdk/pack.py <plugin-dir>`.
2. **Pre-install inspection**: Run `plugin_inspect` to validate manifest, SHA-256s, dependencies, and conflicts without executing code.
3. **Trust & v3 embedding**:
   - Local dev builds have `DEV_LOCAL` trust (local-only; treated as `UNTRUSTED` on other machines).
   - Non-builtin plugins ≤ 10 MB (unless `embedPolicy = "external-only"`) embed automatically in v3 `.psd2live` archives. Recipients open safely in **materialized mode** until they explicitly click **Trust & Enable**.
4. **Repository acceptance tests**: When changing the host plugin framework or built-in plugins, run `./gradlew test pluginBuildTest`.

---

Related: [Algorithm Plugins](ALGORITHM_PLUGINS.md) · [Algorithm Plugin Protocol](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP Authoring](../agent/MCP_AUTHORING.md) · [`extensions/plugin-sdk/README.md`](../../../extensions/plugin-sdk/README.md)
