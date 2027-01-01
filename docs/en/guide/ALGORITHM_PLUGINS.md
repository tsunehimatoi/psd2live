<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/ALGORITHM_PLUGINS.md) · **English** · [한국어](../../ko/guide/ALGORITHM_PLUGINS.md) · [日本語](../../ja/guide/ALGORITHM_PLUGINS.md)

# Algorithm Plugins

[Documentation](../README.md) · [User Guide](USER_GUIDE.md) · [Plugin Protocol & Contract](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP Interface](../agent/MCP_AUTHORING.md)

Every modifier in a preset is evaluated through an algorithm plugin. Built-in and lightweight JVM plugins hot-load directly in-process; WebAssembly plugins run inside a memory-safe sandbox without file or network access; heavy AI, Python, and GPU plugins run in isolated external processes. A single package can provide multiple algorithms.

---

## 1. Installing and Managing Plugins

Open **Settings → Algorithm Plugins**. Three sources are supported:

- **ZIP Package**: Click **Browse** to choose a trusted `.zip` archive, then click **Install**.
- **Local Directory**: Enter the path to a prebuilt plugin directory directly.
- **Git URL**: Supports `https://`, `ssh://`, or `git://`, with an optional branch, tag, or full commit hash. The repository root must contain a prebuilt plugin package (submodules are not fetched, install scripts are not executed, and source code is not compiled locally).

> [!NOTE]
> - Private HTTPS repositories require a non-interactive Git credential helper configured in advance; SSH requires the application process to have access to your identity file (or `SSH_AUTH_SOCK`) and `known_hosts`.
> - Plugins run local code. Process isolation is not a security sandbox—only install packages from trusted sources.

### Enabling, Disabling, and Uninstalling

- **Install Directory & Shared Pools**: External plugins install to `~/.psd2live/plugins` by default, with enable states stored in local preferences. Heavy AI and Python plugins share local model weights and runtimes under `~/.psd2live/models` and `~/.psd2live/runtimes` rather than duplicating them inside project files.
- **Lightweight Project Embedding**: When saving a v3 `.psd2live` project, lightweight third-party plugins (up to 10 MB) are automatically carried inside the project archive so recipients do not have to install them separately. Heavy external plugins store only resource references.
- **Untrusted Embedded Plugin Confirmation**: Opening a project with embedded plugins not listed in the verified registry opens safely in materialized mode without executing any plugin code, and shows the **Untrusted Embedded Plugins** dialog with each plugin's ID, version, and SHA-256. Choose **Keep Materialized Only** (to preview, edit other parts, and export safely) or **Trust & Enable** by SHA-256 if you trust the source.
- **Uninstalling, Missing Plugins, and Heavy Plugin Fallback**: After uninstalling a regular plugin, its modifier instances and overrides remain in the project marked **Plugin Missing** while downstream dependents pause; reinstalling the same version and digest restores them. For external-only heavy plugins whose local model or runtime is not installed, the project uses saved materialized output so preview, editing other parts, and export work normally; install local resources only when you need to re-run that modifier.
- **Built-in Algorithms**: Bundled built-in algorithm packages (covering `binding`, `physics`, `motion`, `swing`, `simulation`, `geometry`, and `shadow`) can be toggled individually, but their bundled files cannot be deleted.
- **Automatic Refresh**: Installing, toggling, or uninstalling a plugin automatically refreshes evaluation for open projects in the background without adding a history node.

### Adding to a Model

1. Select the target object (such as a mesh) in the **Edit** workspace.
2. Open **Presets → Add Preset → Algorithm Plugins** (or **Custom Extensions**) on the right, pick an enabled plugin, and confirm.
3. If the status shows **Auto-Disabled on Error**, open the instance details to inspect the error log. While experimenting, simply press `Ctrl+Z` to undo.

---

## 2. Writing Your First Plugin from a Template

The built-in MCP dev tools let you scaffold, build, and hot-reload Kotlin plugins quickly (requires JDK 25 and Gradle installed locally; if Gradle is not detected, set the `PSD2LIVE_GRADLE_BIN` environment variable and restart the app).

1. Get the local connection details from **Settings → MCP** and configure `tools/mcp_proxy.py` as described in [MCP Interface](../agent/MCP_AUTHORING.md).
2. Inspect the dev contract and scaffold a plugin template (replace the path with a non-existent or empty absolute directory):
   ```bash
   python3 tools/mcp_proxy.py call plugin_dev_contract '{"include_example":true}'
   python3 tools/mcp_proxy.py call plugin_dev_scaffold '{"target_dir":"/absolute/path/learn-fade","plugin_id":"learn.fade","name":"Practice Fade"}'
   ```
3. Register the source directory and build it (the first build prepares the plugin SDK automatically):
   ```bash
   python3 tools/mcp_proxy.py call plugin_dev_register '{"source":"/absolute/path/learn-fade","mode":"managed_build"}'
   python3 tools/mcp_proxy.py call plugin_dev_build '{"source_id":"<source_id returned above>"}'
   ```
4. Select a mesh in the editor, add "Practice Fade" via **Presets → Add Preset → Custom Extensions** (default `factor = 0.5`, halving the selected mesh's opacity), verify the result, and save your practice project.
5. Edit `PluginWorker.kt` in the generated directory (for example, change `mesh.opacity * factor` to `mesh.opacity * factor * factor`), then return to the modifier details and click **Update Code… → Build & Apply**.
   - If the build fails, inspect the build log, fix the error, and retry. The previous version stays active until the new candidate passes evaluation and commits.
   - Version switches support `Ctrl+Z` / `Ctrl+Shift+Z` undo/redo and persist across save and reopen.

### Building and Installing Multi-Language Examples

The repository provides six-language Fade examples (version `1.0.1`) in [extensions/examples/](../../../extensions/examples/README.md) as well as the [Ribbon Curl example](../../../extensions/examples/ribbon-curl/README.md). Using the Kotlin example:

```bash
./gradlew buildPluginExample
python3 extensions/examples/package.py --payload build/plugin-example --output build/plugins/kotlin.zip --language kotlin --platform jvm -- '$JAVA' -jar worker.jar
```

On Windows, use `.\gradlew.bat` and `python`, keeping `$JAVA` literal (PSD2Live substitutes the bundled Java path automatically). Then install `build/plugins/kotlin.zip` in **Settings → Algorithm Plugins**.

---

## 3. Packaging, Sharing, and Cross-Version Recovery

### Sharing Development Builds

Use `plugin_dev_export` to export a built `artifact_id` as a distributable ZIP:

- The ZIP preserves the original `plugin.json`, payload, version, and content digest, and stores the dependency lock in the ZIP comment.
- Recipients should install any required dependency packages first, then install the exported ZIP via **Settings → Algorithm Plugins** or `plugin_install`.
- If a project's undo branches reference multiple historical versions of a plugin package, export and ship all of them alongside the project. Platform compatibility depends on the binaries and launch command inside the package.

### Cross-Version Reopen & Troubleshooting

- When opening an older project where `modifier_stack` reports `missing_plugin`, check the required package ID, version, and digest first, then check for `missing_dependency`.
- Use `plugin_inspect` to verify the digest and dependencies of a candidate ZIP or directory before installing. Two builds with the same version number but different digests will not automatically replace each other.

---

## 4. Dependencies, Versioning, and Conflicts

The plugin system uses three independent version dimensions:

| Dimension | Location | Meaning |
| --- | --- | --- |
| `protocol` | `plugin.json` root | Worker communication protocol version (`1` or `2`) |
| Package `version` | `plugin.json` root | Semantic version (e.g. `1.2.3`, `1.2.3-rc.1+build.7`) used for dependency resolution |
| Algorithm `version` | `algorithms[]` | Integer revision that, together with the algorithm type, uniquely identifies a persisted entry point |

### Declaring Dependencies and Conflicts

`dependencies` declares package-level code prerequisites and `conflicts` declares mutually exclusive package versions (distinct from algorithm-level `requires`, which requires upstream algorithm outputs in the modifier stack):

```json
{
  "dependencies": [
    {"id": "geometry-core", "version": {"minimum": "1.2.0", "maximum": "2.0.0"}}
  ],
  "conflicts": [
    {"id": "other-cloth", "version": {"exact": "1.0.0"}}
  ]
}
```

- `minimum` is inclusive, `maximum` is exclusive; `exact` cannot be combined with a range; omitting `version` matches any version.
- Installation automatically picks the highest enabled version matching the range and locks the full transitive dependency set. Missing dependencies, circular dependencies, or conflicts cause installation or enabling to be rejected (dependencies are never downloaded automatically).
- Conflict checks apply bidirectionally. Disabling or uninstalling a depended-on package pauses downstream plugins until the original package is restored.
- Projects record `dependencyDigests` (`<packageId>@<version>` → digest) in instance references, so installing a newer version later will not silently swap out an older project's dependencies.

---

## 5. MCP Plugin Management Operations

The GUI and MCP share the same plugin management service. Common operations (no open project required):

| Operation | Purpose |
| --- | --- |
| `plugin_list` | List installed packages, availability (`available` / `issues`), algorithms, and config schemas |
| `plugin_inspect` | Inspect the manifest, digest, and dependencies of a ZIP, directory, or Git source without installing |
| `plugin_install` | Install a plugin package (supports `source` and Git `ref`), returning a background job |
| `plugin_enable` / `plugin_disable` | Enable or disable a specific package by `id` and `digest` |
| `plugin_uninstall` | Uninstall an external plugin package by `id` and `digest` |
| `plugin_dev_*` | Scaffold, register, build, list, and export development plugin packages |

Adding and editing external modifiers uses standard operations such as `modifier_plan`, `modifier_add`, and `modifier_update`. See [MCP Interface](../agent/MCP_AUTHORING.md) for details.

---

## 6. Further Development

- **JVM Contract Module (MIT)**: `:algorithm-api` (currently `1.10.0`) depends only on `:format-model` and serialization libraries; build its API and sources JARs with `./gradlew :algorithm-api:build`. `:algorithm-worker` provides the persistent JVM worker host shell.
- **Multi-Language SDKs**: [extensions/plugin-sdk/](../../../extensions/plugin-sdk/README.md) provides Python and Rust SDKs along with packaging scripts; [extensions/examples/](../../../extensions/examples/README.md) provides complete six-language examples.
- **Full Protocol & Contract**: See [Plugin Protocol & Contract](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) for manifest fields, `protocol: 1` / `protocol: 2` wire frames, structured mutations, context, read tracking, and image output boundaries.
