<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/ANIMATION.md) · **English** · [한국어](../../ko/guide/ANIMATION.md) · [日本語](../../ja/guide/ANIMATION.md)

# Animation & Baking

[Documentation](../README.md) · [Physics](PHYSICS.md) · [Simulation & Baking](SIMULATION.md) · [MCP Authoring](../agent/MCP_AUTHORING.md)

PSD2Live provides four animation authoring and baking workflows:

- **Parameter Controller & Recording**: Map multiple parameters to a 2D control pad (X/Y), drag to preview live, and record directly into an editable motion clip.
- **Animation Templates**: Export an existing motion as a reusable cross-model parameter template that automatically rescales to each target model's default values and ranges.
- **Physics Baking**: Sample active physics groups (including baked hair/cloth simulations) directly into an animation timeline.
- **WAV Lip-Sync Baking**: Generate mouth-open curves automatically from local PCM WAV volume, with optional timecoded vowel cues via MCP.

All four workflows share the same animation curves and undo history across the desktop GUI, CLI, and local MCP server.

---

## Entry Points & Defaults

| Feature | Desktop GUI | CLI Subcommand | MCP Operation |
| --- | --- | --- | --- |
| Parameter Controller & Recording | Motion panel / Animation Editor menu → **Parameter Controller & Record…** | `psd2live animation record` | — (use `motion_put` to author curves) |
| Save / Apply Animation Template | Right-click clip → **Save as Animation Template…**; menu → **Apply Animation Template…** | `save-template` / `apply-template` | — |
| Physics Baking | Right-click custom clip or Animation Editor menu → **Bake Physics to Animation…** | `psd2live animation bake-physics` | `motion_bake_physics` |
| WAV Lip-Sync Baking | Motion panel / Animation Editor menu → **Bake WAV Lip-Sync…** | `psd2live animation bake-lip` | `motion_bake_lip_sync` |

### Default Differences Across Entry Points

Defaults differ slightly between entry points. Pass explicit values when comparing outputs across GUI, CLI, and MCP:

| Setting | Desktop GUI | CLI | MCP |
| --- | --- | --- | --- |
| Physics bake FPS (`fps`) | 60 | 60 | 60 |
| Physics bake tail (`tail_seconds`) | **0.5 s** | **0 s** (when omitted) | **0 s** (when omitted) |
| Lip-sync bake FPS (`fps`) | 30 | 30 | 30 |
| Lip-sync sensitivity (`gain`) | **3.0** | **3.0** | **1.0** |
| Lip-sync closed value (`closed_value`) | Parameter minimum | Parameter minimum (`min`) | Value closest to `0` within parameter range |

---

## 1. Parameter Controller & Recording

### Desktop GUI

1. Open **Parameter Controller & Record…** from the **Motion** panel or the **Animation Editor** new/tools menu.
2. Add target parameters to the **Horizontal (X)** and **Vertical (Y)** axes, setting each parameter's negative, center, and positive values (swap negative and positive to invert).
3. Drag the control pad to preview poses live, or click **Center (0, 0)** to return to neutral.
4. Set the clip name and FPS (default 30), click **Start Recording**, perform your motion on the pad, and click **Stop & Save**.

The recording becomes a standard custom animation that can be refined in the Animation Editor and undone cleanly.

### CLI Usage

Use `animation list` to inspect clips and parameter IDs in a project, then use `animation record` to build a new project from JSON samples (the output path must be a new file):

```sh
psd2live animation list character.psd2live
psd2live animation record character.psd2live take.json character-take.psd2live
```

The input may be a `.psd2live` project or a layered `.psd` (which is automatically rigged with recommended presets). Example `take.json`:

```json
{
  "name": "Head Turn Take",
  "fps": 30,
  "duration": 1.5,
  "controller": {
    "horizontal": [
      {"parameter": "ParamAngleX", "negative": -25, "center": 0, "positive": 25}
    ],
    "vertical": [
      {"parameter": "ParamAngleY", "negative": -12, "center": 0, "positive": 12}
    ]
  },
  "samples": [
    {"time": 0.0, "x": 0.0, "y": 0.0},
    {"time": 0.45, "x": -0.8, "y": 0.25},
    {"time": 0.9, "x": 0.8, "y": -0.25},
    {"time": 1.4, "x": 0.0, "y": 0.0}
  ]
}
```

- `x` and `y` range from `-1` to `1`, with `0` mapped to the configured center.
- Samples can also specify absolute parameter values directly: `{"time": 0.5, "values": {"ParamAngleX": 20}}`.
- Times are in seconds; samples landing on the same frame are merged, and values hold across gaps.

---

## 2. Animation Templates

Templates store standard parameter curves and timeline events for reuse across characters. When applied, keyframes and Bezier handles are automatically rescaled to the target model's default values and ranges (looping parameters are converted by revolution count).

### Desktop GUI

- **Save Template**: Right-click a clip in the Motion panel, choose **Save as Animation Template…**, and save as `.json`.
- **Apply Template**: Choose **Apply Animation Template…** from the Motion panel or Animation Editor menu, pick the template file, review or adjust the source-to-target parameter mapping (identical IDs match automatically), and click **Generate Clip**.

### CLI Usage

Matching parameter IDs map automatically; pass `SourceID=TargetID` pairs to remap renamed parameters:

```sh
psd2live animation save-template character-take.psd2live "Head Turn Take" head-turn.json
psd2live animation apply-template other.psd2live head-turn.json other-take.psd2live ParamAngleX=ParamHeadX
```

---

## 3. Baking Physics to the Animation Timeline

Physics baking warms up all enabled physics groups at the source clip's first-frame pose, then records a single playback pass of physics outputs into a new custom animation while preserving the source clip's original curves and events. Existing physics settings and the source clip remain untouched, and the whole bake commits as a single undoable step.

### Prerequisites

- Enable every physics group you want baked. For hair or cloth simulations, bake the simulation first in the **Presets** panel (or **Simulation** panel in older projects) so its physics groups and parameters exist.
- Have a custom driving clip ready (such as a head turn or body sway). If the source is a built-in preset clip, duplicate it as a custom clip in the Motion panel first.

### Desktop GUI

1. Right-click a custom clip in the Motion panel (or open the Animation Editor menu) and choose **Bake Physics to Animation…**.
2. Set **FPS** (default 60) and **Tail Extension** (default 0.5 s; holds the final pose so physics can settle naturally, or set `0` to keep the original duration).
3. Click **Bake Physics**. Once finished, the new clip is selected in the Animation Editor.

### CLI & MCP Usage

**CLI**: Optional `[fps] [tail-seconds]` at the end (`tail-seconds` defaults to `0` when omitted):

```sh
psd2live animation bake-physics character-take.psd2live "Head Turn Take" character-baked.psd2live 60 0.5
psd2live export character-baked.psd2live --target moc3 --set physics=false --output cubism-baked
```

**MCP**: Call `motion_bake_physics` via `workspace_call` (supplying `project_id`, `state`, and a unique `request_id`; see [MCP Authoring](../agent/MCP_AUTHORING.md)):

```json
{
  "operation": "motion_bake_physics",
  "request": {
    "project_id": "from workspace_inspect",
    "state": "from workspace_inspect",
    "request_id": "unique request ID",
    "source_clip_id": "motion_1",
    "name": "Head Turn with Hair",
    "fps": 60,
    "tail_seconds": 0.5
  }
}
```

If a background job handle is returned, wait for it with `job_wait`; the result's `clip_id` is the new clip's ID.

### Preview, Export, and Limits

- **Preview & Export**: Turn off live physics in the preview toolbar when inspecting a baked track. If your Cubism player also runs the same physics groups, disable live physics on export (e.g., `--set physics=false` in CLI) or disable those groups in the player to avoid double-applying physics. Exporting with motions enabled writes `.motion3.json`.
- **Duration Limit**: Up to 4,096 keyframes per curve (including tail). At 60 FPS this is roughly 68 seconds; at 30 FPS roughly 136 seconds.

---

## 4. WAV Lip-Sync Baking

Lip-sync baking reads a local integer PCM WAV file and generates a mouth-open curve from per-frame volume, closing the mouth automatically at the start, end, and silent passages. The standard `ParamMouthOpenY` parameter (even if renamed) is matched automatically; custom rigs can select a parameter manually.

### Audio Requirements

- Local **integer PCM WAV** only: 8 / 16 / 24 / 32-bit depth, 8–192 kHz sample rate, 1–8 channels.
- Convert compressed formats (MP3, OGG, FLAC, etc.) to integer PCM WAV first.
- Projects and `.motion3.json` store only parameter curves; keep the WAV file separately and align it at `t = 0` in your player or video editor.

### Desktop GUI

1. Choose **Bake WAV Lip-Sync…** from the Motion panel or Animation Editor menu.
2. Click **Choose WAV…** to pick a local audio file, then confirm the **Mouth Parameter**, **FPS** (default 30), and **Sensitivity** (`gain`, default 3.0).
3. Click **Generate Lip-Sync**. You can fine-tune the generated keyframes in the Animation Editor.

### CLI & MCP Usage

**CLI**: Optional `[fps] [gain] [mouth-parameter]` at the end (defaults to 30 FPS, gain 3.0, and closed value at parameter minimum):

```sh
psd2live animation bake-lip character-baked.psd2live dialogue.wav character-dialogue.psd2live 30 3
```

**MCP**: Call `motion_bake_lip_sync` (background job; requires `project_id`, `state`, and `request_id`):

```json
{
  "operation": "motion_bake_lip_sync",
  "request": {
    "project_id": "from workspace_inspect",
    "state": "from workspace_inspect",
    "request_id": "unique request ID",
    "audio_path": "/local/dialogue.wav",
    "name": "Dialogue Lip-Sync",
    "fps": 30,
    "gain": 1.0,
    "noise_floor_db": -42
  }
}
```

MCP-only fine-tuning options:

- `noise_floor_db`: Noise gate threshold in dBFS (default `-42`, range `-90` to `-10`). Raise it (e.g. `-35`) for noisier recordings.
- `closed_value` / `open_value`: Custom closed and open endpoints for calibration or inverted parameters.
- `vowel_cues`: Overlay vowel shapes by audio timestamp, e.g. `[{"start": 0.25, "end": 0.42, "vowel": "A"}]` (intervals must be ordered and non-overlapping). Writes to `ParamA` / `ParamI` / `ParamU` / `ParamE` / `ParamO` by default; remap custom names with `"vowel_bindings": {"A": "MouthVowelA"}`.

### Duration Limit

Up to 4,096 keyframes per curve (roughly 136 seconds at 30 FPS). Split longer recordings into segments or lower the sampling FPS.
