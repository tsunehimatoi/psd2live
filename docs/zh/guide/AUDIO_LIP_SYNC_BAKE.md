# 从音频烘焙口型

打开已生成绑定的 PSD2Live 工程，确认张嘴参数能驱动嘴部。标准参数是 `ParamMouthOpenY`，改过 ID 的标准参数会自动匹配。其他自定义绑定可指定 `mouth_parameter_id`。

准备本机的整数 PCM WAV。支持 8、16、24、32 位，8–192 kHz，1–8 声道。若手头是压缩音频，先将它转换为 PCM WAV。连接本地 MCP，调用 `workspace_inspect` 获取工程状态，再用 `workspace_call` 启动烘焙。[MCP 连接说明](../agent/MCP_AUTHORING.md)

```json
{
  "operation": "motion_bake_lip_sync",
  "request": {
    "state": "从 workspace_inspect 复制",
    "audio_path": "/本机/对白.wav",
    "name": "对白口型",
    "fps": 30
  }
}
```

结果的 `clip_id` 对应动画编辑器中的新动作，若先返回任务句柄，用 `job_wait` 查看结果。口型由分帧音量驱动，起点、终点和静音段闭嘴。噪声较强时可提高 `noise_floor_db`，默认值为 −42 dBFS。例如设为 `-35` 会过滤更多底噪。可用 `gain` 缩放由音量得到的开口值，默认值为 1。默认闭嘴值是参数范围内最接近 0 的值，最大值为张嘴。用 `closed_value` 和 `open_value` 可校准或反转自定义嘴部参数。

若工程具备元音形状，可以在请求中加入 `"vowel_cues": [{"start": 0.25, "end": 0.42, "vowel": "A"}]`。按音频开始后的秒数填写，区间按时序排列且互不重叠。元音参数默认是 `ParamA`、`ParamI`、`ParamU`、`ParamE`、`ParamO`，改过 ID 的参数可加 `"vowel_bindings": {"A": "MouthVowelA"}`。音频控制张合与发声强度，元音标签由这些提示指定。

在动画编辑器中可直接修改关键帧，保存后重开工程仍能编辑。开启 Cubism 动作导出时可写入 `.motion3.json`。在剪辑或播放端让 WAV 与动作在同一时刻开始，或者在动画时间轴编辑后用相同时码对齐。工程与动作文件保存参数曲线，WAV 需单独保留。每条曲线最多 4096 个键，30 FPS 可容纳约 136 秒，较长录音可分段或降低采样帧率。
