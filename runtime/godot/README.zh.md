<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <strong>中文</strong> · <a href="README.ja.md">日本語</a> · <a href="README.ko.md">한국어</a></sub></p>

# Godot 4 的 `P2LCharacter` 节点

基于 GDExtension（`godot-rust`，Godot 4.3+），通过 `p2l-runtime` 在 Godot 中播放由 [PSD2Live](https://github.com/tsunehimatoi/psd2live) 导出的 `.p2lrt` 模型。采用 MIT 许可。

```bash
cargo build --release          # 生成 target/release/p2l_godot.{dll,so,dylib}
```

将 `demo/p2l.gdextension` 复制到你的工程中并将其库路径指向编译产物，随后添加 `P2LCharacter` 节点并将 **Rig Path** 设为导出的 `.p2lrt` 文件。

| 成员 | 说明 |
| --- | --- |
| `rig_path`、`load(path)` | 待播放的模型路径；加载完成后触发 `rig_loaded` 信号 |
| `centered` | 画布以节点中心对齐（默认）或从左上角绘制 |
| `autoplay`、`play(id)`、`stop()`、`get_clip_ids()` | 动作片段播放与交叉淡入淡出 |
| `behaviors` | 行为位掩码：`1` 眨眼、`2` 呼吸、`4` 视线、`8` 口型同步（默认开启眨眼与呼吸） |
| `look_at_mouse`、`look_at_point(global)` | 视线追踪鼠标或指定全局坐标 |
| `lip_sync(level)` | 口型开合度 `0..1` |
| `set_parameter(id, value)`、`get_parameter(id)`、`get_parameter_ids()` | 读写动作与行为之下的基础参数姿态 |
| `advance(delta)`、`reset_physics()` | 手动步进（默认每帧自动步进）；重置物理时也会重置实时布料状态 |
| `get_expression_ids()`、`set_expression(id)` | 在动作之上淡入表情；传入空字符串则淡出 |
| `hit_test(global)` | 检测全局点命中的点击区域（如 `HitAreaHead`、`HitAreaBody`），未命中返回空字符串 |
| `advanced_features`、`get_advanced_available()`、`set_advanced(features)` | 启用模型提供的高级特性：`1` 弧线蒙皮、`2` 精确联动、`4` 实时布料与头发、`8` 碰撞；`0`（默认）按 Cubism 等价模式播放 |
| `get_pose_group_sizes()`、`show_pose(group, entry)` | 部件姿态切换：每组仅显示指定项，其余项平滑淡出 |
| `get_bone_ids()`、`get_bone_transform(id)` | 获取节点坐标系下的骨骼变换，便于挂接外部物件 |

节点严格按 `include/p2l_runtime.h` 顶部定义的规则绘制：每个网格按渲染顺序作为独立 CanvasItem 绘制，通过着色器对预乘纹理应用乘算色、屏幕色、不透明度与遮罩覆盖率，并按颜色/Alpha 混合模式合成。常规 Over 下的 Normal、Cubism 的 Add 与 Multiply（任意 Alpha 模式）及 Out 直接使用硬件混合；其余需要读取下层颜色的颜色模式以及 Atop / Conjoint / Disjoint Over 通过读取下层缓冲合成。

离屏隔离组会将其网格绘制到与目标视口同尺寸的离屏 Viewport 图层中，画布映射与目标视口完全一致；隔离组在排序位置通过单个 CanvasItem 按自身混合模式、不透明度、乘算/屏幕色与遮罩合成输出，支持多层嵌套。由于 Godot 在 Forward+ 与 Mobile 渲染器下复制后缓冲会丢失 Alpha，隔离组内需要读取下层颜色的图元会开启独立子视口拷贝当前图层结果；组外则直接读取屏幕拷贝（其 Alpha 视为不透明，在不透明场景下精确，在透明窗口下为近似值）。

遮罩覆盖率 Viewport 用单个颜色通道存储一组遮罩网格的未遮盖比例（每个 Viewport 最多容纳 3 组）。每个遮罩将对应通道乘以自身纹理的 `1 - alpha`；网格或图层在自身像素采样组合覆盖率，反相遮罩直接取未遮盖比例。每个隔离图层、图层内读取下层的图元以及覆盖率 Viewport 都会占用一张屏幕尺寸渲染目标与一次每帧渲染通道。

`demo/` 目录中的示例支持命令行直接加载模型：

```bash
godot --path demo -- --rig model.p2lrt                     # 窗口模式，视线跟随鼠标
godot --path demo -- --rig model.p2lrt --shot frame.png    # 运行 1 秒后截图并退出
godot --headless --path demo --script smoke_test.gd -- model.p2lrt
```

编辑器测试中的 `GodotLayerSamplesTool`（需设置 `PSD2LIVE_TOOLS=1`）会生成覆盖全部颜色/Alpha 混合组合、背景与嵌套隔离组、乘算/屏幕色、不透明度及正反相网格/部件遮罩的纯色测试模型，并在采样点给出期望色值；可用 `--resolution 800x600 ... --shot` 渲染并与期望像素逐点比对。
