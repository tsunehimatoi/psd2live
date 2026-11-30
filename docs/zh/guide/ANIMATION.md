<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/guide/ANIMATION.md) · [한국어](../../ko/guide/ANIMATION.md) · [日本語](../../ja/guide/ANIMATION.md)

# 动画制作与烘焙

[文档目录](../../README.md) · [物理](PHYSICS.md) · [模拟与烘焙](SIMULATION.md) · [MCP 使用与接口](../agent/MCP_AUTHORING.md)

PSD2Live 支持四种动画创作与烘焙能力：

- **参数控制器与录制**：把多个参数映射到 2D 控制板（X/Y），实时拖动预览并录制为可编辑动画。
- **动画模板**：把已有动作导出为跨模型复用的参数模板，按目标模型的中立值与范围自动换算。
- **物理烘焙**：将当前启用的物理组（含已烘焙的头发/布料模拟）采样写入动画时间轴。
- **WAV 音频口型烘焙**：根据本地 PCM WAV 音量自动生成嘴部张合曲线，MCP 入口还支持按时码叠加元音口型。

所有功能在桌面端、命令行（CLI）与本地 MCP 中共用同一套动画曲线和撤销历史。

---

## 入口与默认值对照

| 功能 | 桌面端入口 | CLI 子命令 | MCP 操作 |
| --- | --- | --- | --- |
| 参数控制器与录制 | 动画面板 / 动画编辑器菜单 →「参数控制器与录制…」 | `psd2live animation record` | —（编辑曲线请用 `motion_put`） |
| 保存 / 套用动画模板 | 动作右键「保存为动画模板…」；菜单「套用动画模板…」 | `save-template` / `apply-template` | — |
| 物理烘焙 | 自定义动作右键或动画编辑器菜单 →「物理烘焙为动画…」 | `psd2live animation bake-physics` | `motion_bake_physics` |
| WAV 音频口型烘焙 | 动画面板 / 动画编辑器菜单 →「WAV 音频口型烘焙…」 | `psd2live animation bake-lip` | `motion_bake_lip_sync` |

### 三端默认值差异

不同入口的默认参数略有差别，跨入口比对输出时请显式指定相同参数：

| 项目 | 桌面端 | CLI | MCP |
| --- | --- | --- | --- |
| 物理烘焙帧率（`fps`） | 60 | 60 | 60 |
| 物理烘焙尾段（`tail_seconds`） | **0.5 秒** | **0 秒**（省略时） | **0 秒**（省略时） |
| 口型烘焙帧率（`fps`） | 30 | 30 | 30 |
| 口型灵敏度（`gain`） | **3.0** | **3.0** | **1.0** |
| 口型闭嘴值（`closed_value`） | 参数最小值 | 参数最小值（`min`） | 参数范围内最接近 `0` 的值 |

---

## 1. 参数控制器与录制

### 桌面端操作

1. 在**动画面板**或**动画编辑器**的新建/工具菜单中选择「**参数控制器与录制…**」。
2. 为**水平轴（X）**和**垂直轴（Y）**添加目标参数，并设定各参数的负端、中心与正端值；交换两端即可反相。
3. 拖动控制板实时预览姿态，点「**归中 (0, 0)**」回到中心。
4. 设置动作名称与 FPS（默认 30），点击「**开始录制**」并操作控制板，完成后点击「**停止并保存**」。

录制结果会生成一条普通自定义动画，可在动画编辑器中继续修改并支持撤销。

### CLI 用法

用 `animation list` 查看工程中的动作与参数 ID，再用 `animation record` 从 JSON 采样生成新工程（输出路径必须为新文件名）：

```sh
psd2live animation list character.psd2live
psd2live animation record character.psd2live take.json character-take.psd2live
```

输入可以是 `.psd2live` 工程，也可以是分层 `.psd`（会自动按推荐预设生成绑定）。`take.json` 示例：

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

- `x`、`y` 取值范围为 `-1` 到 `1`，`0` 对应配置的中心。
- 也可在采样中直接写绝对参数值：`{"time": 0.5, "values": {"ParamAngleX": 20}}`。
- 时间以秒计，同帧采样合并，间隔内保持上一帧的值。

---

## 2. 动画模板

模板保存普通参数曲线与时间轴事件，可跨角色复用。应用时会按目标模型的中立值与可动范围自动换算关键帧与控制点，循环参数之间按圈数换算。

### 桌面端操作

- **保存模板**：在动画面板中右键目标动作，选择「**保存为动画模板…**」并保存为 `.json`。
- **套用模板**：在动画面板或动画编辑器菜单中选择「**套用动画模板…**」，选定模板文件后确认或调整每个源参数对应的目标参数（同名参数自动匹配），点击「**生成动作**」。

### CLI 用法

同名参数自动匹配，异名参数用 `源ID=目标ID` 逐项映射：

```sh
psd2live animation save-template character-take.psd2live "Head Turn Take" head-turn.json
psd2live animation apply-template other.psd2live head-turn.json other-take.psd2live ParamAngleX=ParamHeadX
```

---

## 3. 物理烘焙到动画时间轴

物理烘焙会以源动作首帧姿态预热所有启用的物理组，然后把一次播放的物理输出写入新建的自定义动画中，并保留源动作原有曲线和事件。原物理设置与源动作保持不变，整个操作记录为一步可撤销历史。

### 准备条件

- 启用需要参与烘焙的物理组。若使用头发或布料模拟，请先在「预设」面板（旧工程在「模拟」面板）完成模拟烘焙，使其生成对应的物理组和参数。
- 准备一条自定义驱动动作（如转头、身体摆动）。若源动作是内置预设，请先在动画面板中复制为自定义动作。

### 桌面端操作

1. 在动画面板右键自定义动作（或在动画编辑器菜单中）选择「**物理烘焙为动画…**」。
2. 设置 **FPS**（默认 60）与**尾段延续**（默认 0.5 秒；尾段保持末帧姿态让物理自然收敛，设为 `0` 则保持原时长）。
3. 点击「**开始烘焙物理**」。完成后在动画编辑器中选中新动作。

### CLI 与 MCP 用法

**CLI**：末尾可选 `[fps] [tail-seconds]`（省略尾段时默认为 `0`）：

```sh
psd2live animation bake-physics character-take.psd2live "Head Turn Take" character-baked.psd2live 60 0.5
psd2live export character-baked.psd2live --target moc3 --set physics=false --output cubism-baked
```

**MCP**：连接本地 Agent 后，通过 `workspace_call` 调用 `motion_bake_physics`（需携带 `project_id`、`state` 与唯一 `request_id`，字段规范见 [MCP 使用与接口](../agent/MCP_AUTHORING.md)）：

```json
{
  "operation": "motion_bake_physics",
  "request": {
    "project_id": "从 workspace_inspect 获取",
    "state": "从 workspace_inspect 获取",
    "request_id": "唯一请求 ID",
    "source_clip_id": "motion_1",
    "name": "转头与发梢",
    "fps": 60,
    "tail_seconds": 0.5
  }
}
```

若返回后台任务句柄，用 `job_wait` 等待完成，结果的 `clip_id` 即新建片段 ID。

### 预览、导出与限制

- **预览与导出**：查看烘焙轨时请在预览工具栏关闭实时物理。若 Cubism 播放端也会运行同组物理，导出时请关闭实时物理（如 CLI 加 `--set physics=false`）或在播放端停用这些物理组，避免双重叠加。启用动作导出时结果为 `.motion3.json`。
- **时长上限**：每条曲线最多 4096 个关键帧（含尾段）。60 FPS 最长约 68 秒，30 FPS 最长约 136 秒。

---

## 4. WAV 音频口型烘焙

口型烘焙读取本地整数 PCM WAV，按分帧音量生成嘴部张合曲线；起点、终点和静音段自动闭嘴。标准口型参数 `ParamMouthOpenY`（含改名后的标准参数）会自动匹配，自定义绑定可手动指定参数。

### 音频格式要求

- 仅支持本地**整数 PCM WAV**：位深 8 / 16 / 24 / 32 位，采样率 8–192 kHz，1–8 声道。
- 压缩音频（MP3、OGG、FLAC 等）请先转换为整数 PCM WAV。
- 工程与 `.motion3.json` 只保存参数曲线，WAV 文件需单独保留并在播放/剪辑端从零秒对齐播放。

### 桌面端操作

1. 在动画面板或动画编辑器菜单中选择「**WAV 音频口型烘焙…**」。
2. 点击「**选择 WAV…**」选取本地音频，确认**口型参数**、**FPS**（默认 30）与**灵敏度**（`gain`，默认 3.0）。
3. 点击「**生成口型动画**」。生成后可在动画编辑器中继续微调关键帧。

### CLI 与 MCP 用法

**CLI**：末尾可选 `[fps] [gain] [mouth-parameter]`（默认 30 FPS、3 倍增益、闭嘴值为参数最小值）：

```sh
psd2live animation bake-lip character-baked.psd2live dialogue.wav character-dialogue.psd2live 30 3
```

**MCP**：调用 `motion_bake_lip_sync`（后台任务，需携带 `project_id`、`state`、`request_id`）：

```json
{
  "operation": "motion_bake_lip_sync",
  "request": {
    "project_id": "从 workspace_inspect 获取",
    "state": "从 workspace_inspect 获取",
    "request_id": "唯一请求 ID",
    "audio_path": "/本机/对白.wav",
    "name": "对白口型",
    "fps": 30,
    "gain": 1.0,
    "noise_floor_db": -42
  }
}
```

MCP 独有微调选项：

- `noise_floor_db`：底噪门限（默认 `-42` dBFS，范围 `-90` 到 `-10`），环境较吵时可提高到 `-35` 等值。
- `closed_value` / `open_value`：自定义闭嘴与张嘴端点，可用于校准或反转参数。
- `vowel_cues`：按音频秒数叠加元音形状，例如 `[{"start": 0.25, "end": 0.42, "vowel": "A"}]`（区间须按时间顺序排列且互不重叠）。默认写入 `ParamA` / `ParamI` / `ParamU` / `ParamE` / `ParamO`，异名参数可用 `"vowel_bindings": {"A": "MouthVowelA"}` 指定。

### 时长上限

每条曲线最多 4096 个关键帧：30 FPS 最长约 136 秒，更长录音可分段处理或降低采样帧率。
