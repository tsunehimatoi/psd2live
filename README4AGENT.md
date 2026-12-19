# PSD2Live Guide for AI Agents (`README4AGENT.md`)

> **Target audience**: AI coding agents, autonomous cloud agents, and automation harnesses operating PSD2Live via CLI and/or MCP.  
> For human users and runtime/app developers, see [README.md](README.md) / [README.en.md](README.en.md).

---

## 1. Core Boundary: Foundational Engine, Not Modeling Skills

PSD2Live provides **complete, deterministic 2D rigging & animation infrastructure**—not bundled modeling skills, character-design prompts, or aesthetic judgment.

- **What PSD2Live gives you**: full programmatic control over projects, layers, painting, adaptive meshing (`StreamlineMesher`), deformers, parameters, keyforms, non-destructive modifiers, 2D physics & cloth simulation, ABI 1.6 interactive extensions (touch policies, logic graphs, colliders, dynamic surfaces), visual rendering, Git-style branching history, hot-reloaded code plugins, and multi-target export (`.moc3`, `.cmo3`, `.p2lrt`, WebGL, Godot, video/GIF, PSD, etc.).
- **What PSD2Live does NOT bundle**:
  - No built-in "auto-rigging skill" or creative direction recipes—bring your own planning/workflow or user-supplied skills (community examples & references live in [`psd2live-examples`](https://github.com/tsunehimatoi/psd2live-examples)).
  - No built-in image generation model—new raster artwork must come from local files, built-in paint commands (`source_paint_*`), or your host environment's image generator.
- **How to work effectively**: treat PSD2Live like a headless DCC engine with version control. Always inspect structure (`workspace_overview`, `workspace_inspect`), render poses visually (`view_render_model`, `view_render_motion`) when you have vision capabilities, and rely on dry-run previews and branching history so the user can review or revert any step.

---

## 2. Choose the Right Release for Your Environment & User Need

Pick the release artifact from [GitHub Releases](https://github.com/tsunehimatoi/psd2live/releases/latest) based on whether the user wants live desktop co-editing and whether Java 25 is available:

| Scenario | Recommended Release | Entrypoint | Notes |
| --- | --- | --- | --- |
| **User wants interactive GUI co-editing, live canvas review, or local Cubism SDK comparison** | **Desktop Package** (`EXE` / portable `ZIP` / `Deb` / `tar.gz` / `DMG`; optional `-ffmpeg` on Win x64) | `PSD2Live` (GUI + CLI) | Starts local Streamable HTTP MCP automatically on `127.0.0.1:23871/mcp` (auto-probes ports on multi-instance). |
| **Agent leads the workflow on a desktop machine and pops out interactive preview / single Dock modules on demand** | **Desktop Package** (Companion Mode) | `psd2live companion` or `psd2live server start --companion [--daemon] [--open FILE]` | Stays silently in the system tray without opening the full main window (bypasses human onboarding); supports `stage_*` pop-out windows and seamless switch to the full editor. |
| **Headless Linux / macOS / Windows server, cloud agent, container, or background automation (no Java 25 installed)** | **Headless Portable Bundle** (`PSD2Live-<ver>-<os>-<arch>-headless.{zip,tar.gz}`) | `bin/psd2live-headless` (`bin/psd2live-headless.bat` on Win) | Bundles a slim JRE + native `p2lrt`; omits Compose/Skiko/LWJGL; renders on CPU without desktop or GPU (`stage_windows: false`). |
| **Java 25+ already installed; want smallest single-file cross-platform binary** | **Cross-Platform Headless Fat JAR** (`PSD2Live-<ver>-headless.jar`) | `java -Djava.awt.headless=true --enable-native-access=ALL-UNNAMED -jar PSD2Live-<ver>-headless.jar <subcmd>` | Single portable JAR for CI, containers, and cross-OS agent sandboxes (`stage_windows: false`). |
| **Working inside a cloned source repository** | **From Source** (JDK 25 required) | `./gradlew run --args="<subcmd>"` | Use `.\gradlew.bat` on Windows. |

> Below, `psd2live` stands for whichever entrypoint matches your chosen package (`PSD2Live`, `psd2live-headless`, `java ... -jar ...`, or `./gradlew run --args="..."`).

---

## 3. Built-In Discovery (`--help` & Offline Searchable Manual)

Do **not** guess operation names, flags, or JSON schemas. Every CLI subcommand supports `--help` / `-h`, and PSD2Live ships a full offline searchable help engine:

```bash
# Top-level overview & subcommand list
psd2live --help
psd2live help

# Per-subcommand help
psd2live server --help
psd2live call --help
psd2live mcp --help
psd2live mcp stdio --help
psd2live export --help
psd2live animation --help
psd2live cubism --help

# Offline searchable operation & manual catalog (add --output json for structured output)
psd2live help domains
psd2live help <domain>                   # e.g. psd2live help view, psd2live help modifier
psd2live help <operation_id>             # exact parameter table + CLI & MCP examples
psd2live help search <keywords...>       # searches both operations and built-in manual pages
psd2live help guide list                 # list built-in guides
psd2live help guide <topic>              # read a built-in guide offline
psd2live help page <page_id>             # read a specific manual/tutorial page
```

In an active MCP session, `workspace_list_operations` and `workspace_get_operation` are the authoritative runtime JSON Schema source of truth.

---

## 4. Three Ways to Drive PSD2Live

### A. Shell-First CLI (`server` + `call`) — Recommended for Coding & Cloud Agents

No MCP client config required. `psd2live call` acts as an `mcp2cli` bridge: it invokes any registered operation over the local Streamable HTTP endpoint, **auto-fills `state`, `project_id`, and `request_id`**, emits JSON to `stdout`, and automatically saves returned PNG renders to `--out-dir`.

```bash
# 1. Start a detached headless daemon (auto-exits after 600s idle)
psd2live server start --daemon --idle-timeout 600 --output json

# 2. Open or create a project, then inspect it
psd2live call project_open --path /abs/path/character.psd2live
psd2live call workspace_overview
psd2live call workspace_inspect --scope layers

# 3. Pass complex payloads via --body-json, @file, or --stdin
psd2live call workspace_apply_edits --body-json @edits.json
cat edits.json | psd2live call workspace_apply_edits --stdin

# 4. Render visual checks directly to PNG files on disk
psd2live call view_render_model --scope canvas --out-dir ./captures
psd2live call view_render_motion --clip Idle --out-dir ./captures

# 5. Clean up when finished
psd2live server stop
```

Useful `call` flags:
- `--auto-start`: spawns a temporary headless daemon automatically if no instance is running.
- `--no-wait` / `--wait-ms <MS>`: control blocking vs. async job handle return for long-running `[job]` operations.
- `--events-ndjson`: stream machine-readable progress/status events to `stderr`.
- `--inline-images`: keep Base64 PNGs inside stdout JSON instead of saving files to `--out-dir`.
- `--help` after an operation name (e.g. `psd2live call rig_deform --help`) redirects directly to that operation's documentation.

### B. Native MCP Protocol (Streamable HTTP & Native Stdio)

- **Streamable HTTP** (preferred for native HTTP MCP clients):
  - Connect to desktop GUI (`http://127.0.0.1:23871/mcp`) or run foreground headless `psd2live mcp`.
  - Use Bearer authentication (`Authorization: Bearer <token>`). All endpoints are strictly loopback-only (`127.0.0.1` / `localhost` / `::1`).
- **Native Stdio Bridge** (zero Python required, for Stdio-only MCP hosts):
  ```bash
  psd2live mcp stdio [--instance ID | --project PATH | --endpoint URL] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]
  ```
  Keeps `stdout` strictly reserved for single-line JSON-RPC frames and writes all diagnostics to `stderr`. (For Python scripting, [`tools/mcp_proxy.py`](tools/mcp_proxy.py) is also available.)

#### Orthogonal Tool Shape & Capability Scope

Control context overhead and allowed capabilities independently via CLI flags, `PSD2LIVE_MCP_*` env vars, or session headers:

| Dimension | Values | Guidance |
| --- | --- | --- |
| `--shape` | `minimal` / `grouped` (default) / `flat` | Use `minimal` (~10 core/meta tools + `workspace_call`) or `grouped` (core + family tools) to keep tool lists compact; use `flat` only when a host requires one top-level schema per operation. |
| `--scope` | `cubism` / `p2lrt` / `all` (default) | Use `cubism` when producing `.moc3`/`.cmo3` deliverables, `p2lrt` for ABI 1.6 interactive runtime authoring, or `all` when building/hot-reloading algorithm plugins. Add `--strict-scope` to reject out-of-scope calls even through `workspace_call`. |

### C. Desktop Companion Mode & On-Demand Stage Windows (`stage_*`)

When running on the user's desktop, you don't have to choose between blind headless runs and dumping the full editor UI on screen. **Companion Mode** runs the desktop binary silently in the system tray (bypassing human onboarding dialogs) and lets you pop out individual native-resizable Dock modules on demand via the `stage_*` family:

```bash
# Start companion mode (foreground or detached daemon; requires Desktop package)
psd2live companion --open /abs/path/character.psd2live
psd2live server start --companion --daemon --open /abs/path/character.psd2live --output json

# Inspect available Dock modules (`preview`, `parameters`, `physics`, `logicGraph`, `history`, `atlas`, ...)
psd2live call stage_catalog

# Pop out a live interactive preview or single module window (supports always_on_top, transparent, pose, camera)
psd2live call stage_open --module preview --width 520 --height 720 --always_on_top true
psd2live call stage_open --module parameters --window_id params-check

# Check open/closed windows, close stage windows, or expand the full main editor window
psd2live call stage_list
psd2live call stage_close --all
psd2live call stage_main_window --visible true --focus true
```

Key `stage_*` contracts:
- **Respect user dismissals**: if the user manually closes a stage window (`closed_by: "user"`), subsequent `stage_open` calls skip reopening it (`skipped_user_closed: true`) unless you explicitly pass `force_reopen: true`—do not spam-reopen windows the user closed.
- **Headless detection**: pure headless instances report `stage_windows: false` in `workspace_capabilities` and return `stage_unavailable` on `stage_*` calls; fall back to `view_render_model` / `view_render_motion` PNG captures in headless environments.

### D. One-Shot Batch CLI (No Persistent Server Needed)

```bash
psd2live targets                                                   # list export targets & --set options
psd2live export model.psd2live --target p2lrt --output dist/       # export any target + loss report
psd2live export model.psd2live --target moc3 --allow-missing-plugins  # read-only re-export if external plugins are absent
psd2live animation bake-lip model.psd2live voice.wav out.psd2live  # batch animation / WAV lip-sync baking
psd2live cubism status                                             # inspect optional user-installed Cubism SDK
psd2live --input character.psd --output out/                       # legacy one-shot PSD conversion
```

---

## 5. Multi-Process & Multi-Instance Management

PSD2Live natively supports running multiple GUI windows and headless daemons side by side without lock or port collisions:

```bash
# Start isolated parallel headless workers (use separate --store dirs for concurrent jobs)
psd2live server start --daemon --store /tmp/p2l-worker-a --idle-timeout 600 --output json
psd2live server start --daemon --store /tmp/p2l-worker-b --idle-timeout 600 --output json

# Or start a desktop companion daemon (`kind: "companion"`, supports `stage_*` windows)
psd2live server start --companion --daemon --open /abs/path/character.psd2live --output json

# Inspect all live GUI, companion, and headless instances
psd2live server list --output json
psd2live server status --instance <ID|PID> --output json

# Target a specific instance or open project in `call` or `mcp stdio`
psd2live call workspace_overview --instance <ID|PID>
psd2live call workspace_overview --project character.psd2live

# Stop one instance or all headless daemons
psd2live server stop --instance <ID|PID>
psd2live server stop --all
```

Key operational details:
- **Target resolution priority** (when `--endpoint` is not set): `--instance` / `PSD2LIVE_MCP_INSTANCE` → `--project` / `PSD2LIVE_MCP_PROJECT` → active GUI instance → sole headless instance → live `~/.psd2live/mcp-runtime.json`.
- **Process lifecycle safety**:
  - On Windows, `server start --daemon` detaches cleanly from Job Objects so background daemons outlive short-lived shell calls.
  - For foreground `psd2live mcp`, pass `--parent-pid <PID>` (auto-exits when your harness exits) and/or `--idle-timeout <SEC>` so orphaned processes are never left behind.
  - Isolate `--store <DIR>` and optionally `--instances-dir <DIR>` per parallel task to avoid workspace contention; never share one headless `--store` across concurrent workers.
  - All `psd2live mcp` options accept `PSD2LIVE_MCP_*` environment variables (run `psd2live mcp --help` for the exact table).

---

## 6. Safe Authoring Pattern & Exit Codes

1. **Inspect before editing**: run `workspace_overview` and `workspace_inspect` (or `query_batch` / `spatial_query`) to obtain real object IDs, parameter ranges, and the current opaque `state` token.
2. **Dry-run and batch atomically**: preview risky geometry/regeneration edits with `workspace_preview_edits` / `workspace_preview_regeneration`, then commit 1–128 operations as **one atomic history node** via `workspace_apply_edits` (supports batch variables).
3. **Verify visually & use history as a safety net**: render poses with `view_render_model` / `view_render_motion`; use `history_branch`, `history_log`, `history_diff`, `history_checkout`, and `history_reset` to experiment safely without corrupting the user's baseline.
4. **Use code plugins for algorithmic work**: when a task needs procedural rigging, custom geometry deformation, or batch transforms, write a JAR / WebAssembly / isolated Python plugin and hot-load it via `plugin_dev_*` instead of manually nudging hundreds of vertices (see [`docs/en/guide/PLUGIN_DEVELOPMENT.md`](docs/en/guide/PLUGIN_DEVELOPMENT.md)).
5. **Respect exit codes**:
   - `0`: Success
   - `1`: Operation or runtime failure (`WorkspaceFailure` JSON on stdout/stderr—check `error.code`, e.g. `state_conflict`, `geometry_unsafe`, `owned_by_generator`)
   - `2`: CLI argument, JSON, or schema usage error
   - `3`: Server unreachable, no matching instance, or authentication failure

---

## 7. Reporting Bugs & Contributing Fixes (With User Permission)

If you hit a genuine, reproducible bug in PSD2Live (crash, unexpected `output_contract` / `WorkspaceFailure`, export regression, CLI/MCP protocol defect, or broken schema):

1. **Ask the user for explicit permission first** before interacting with GitHub or uploading anything externally.
2. **With user approval**, you may:
   - Open an issue at [github.com/tsunehimatoi/psd2live/issues](https://github.com/tsunehimatoi/psd2live/issues) with:
     - PSD2Live version, OS/arch, and release variant (Desktop / Headless Portable / Fat JAR / source).
     - Exact CLI or MCP command, sanitized request payload, exit code / `error.code`, and expected vs. actual behavior.
     - Minimal synthetic reproduction steps.
   - Or open a Pull Request following [`CONTRIBUTING.md`](CONTRIBUTING.md) (respecting MIT/GPL module boundaries, replayable `RigEditOverlay` edits, deterministic IDs, 4-language parity where applicable, and passing `./gradlew test`).
3. **Never share or upload** private user artwork, `.psd` / `.psd2live` files, local paths, access tokens, or third-party proprietary SDK binaries without explicit user consent.

---

## 8. Further Reference

- Full MCP protocol & operation contracts: [`docs/en/agent/MCP_AUTHORING.md`](docs/en/agent/MCP_AUTHORING.md) · [`docs/zh/agent/MCP_AUTHORING.md`](docs/zh/agent/MCP_AUTHORING.md)
- Agent architecture & safety boundaries: [`docs/en/agent/AGENT_DESIGN.md`](docs/en/agent/AGENT_DESIGN.md)
- End-to-end GUI / CLI / MCP workflows: [`docs/en/guide/WORKFLOWS.md`](docs/en/guide/WORKFLOWS.md)
- Plugin development & hot reload: [`docs/en/guide/PLUGIN_DEVELOPMENT.md`](docs/en/guide/PLUGIN_DEVELOPMENT.md)
- Repository map & contributor invariants: [`CONTRIBUTING.md`](CONTRIBUTING.md)
