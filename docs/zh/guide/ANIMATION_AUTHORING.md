# 参数操作与动画模板

命令行可用现有 `.psd2live` 工程，或直接用分层 PSD 生成角色。用 `animation list` 查看工程里的动画、参数 ID 和范围。

```sh
psd2live animation list character.psd2live
psd2live animation record character.psd2live take.json character-take.psd2live
```

把下例保存为 `take.json`，按实际模型调整参数 ID 和端点。X、Y 定义为 −1 到 1，0 对应配置的中心。单轴也可以绑定多个参数，交换某个目标的两端即可反相。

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

也可直接记录 `{"time": 0.5, "values": {"ParamAngleX": 20}}`。时间以秒计，同帧的操作合并，操作间隔内延续上一帧的值。生成的动画可在动画工作区编辑和撤销，保存位置需要使用新的文件名。

模板保存普通参数曲线和时间轴事件。同名参数自动匹配，异名参数可用 `源ID=目标ID` 逐项指定。模板会按模型的中立值和可动范围换算关键帧及控制点。循环参数之间按圈数换算。

```sh
psd2live animation save-template character-take.psd2live "Head Turn Take" head-turn.json
psd2live animation apply-template other.psd2live head-turn.json other-take.psd2live ParamAngleX=ParamHeadX
```

## 物理烘焙

选择一条已有动作。命令从源动作首帧姿态预热物理组，再把一次播放的结果写入新工程的时间轴。可选尾段保持源动作末帧姿态。CLI 和本地 MCP 的 `motion_bake_physics` 使用同一个工程操作。桌面默认 60 FPS，尾段为 0.5 秒。CLI 和 MCP 默认也是 60 FPS，省略尾段时为 0 秒。要与桌面默认设置对照，在 CLI 末尾填写 `60 0.5`。要保留源动作时长，将尾段设为 0 秒。

```sh
psd2live animation bake-physics character-take.psd2live "Head Turn Take" character-baked.psd2live 60 0.5
psd2live export character-baked.psd2live --target moc3 --set physics=false --output cubism-baked
```

查看烘焙轨时关闭预览中的实时物理。若 Cubism 播放端还会运行同组物理，导出时可关闭实时物理。[物理烘焙指南](ANIMATION_BAKE.md)

## 音频口型烘焙

命令读取本地整数 PCM WAV，将张合写入新工程。末尾可选帧率、增益和开口参数 ID，默认是 30 FPS 和 3 倍增益。增益缩放根据音量得到的开口值。静音落在开口参数最小值，录音和动作一起从零秒开始播放。需要按时码加元音形状时，可用同一烘焙操作的本地 MCP 入口。[口型烘焙指南](AUDIO_LIP_SYNC_BAKE.md)

```sh
psd2live animation bake-lip character-baked.psd2live dialogue.wav character-dialogue.psd2live 30 3
```
