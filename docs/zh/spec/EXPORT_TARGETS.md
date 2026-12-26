<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/EXPORT_TARGETS.md) · [한국어](../../ko/spec/EXPORT_TARGETS.md) · [日本語](../../ja/spec/EXPORT_TARGETS.md)

# 中立绑定 IR 与导出目标

[文档目录](../../README.md) · [运行时](RUNTIME.md) · [`.p2lrt` 2.0 格式](P2LRT_V2.md) · [开发与命令行](../guide/DEVELOPMENT.md)

所有导出均从同一份中立绑定 IR（`RigIR`）出发：编辑器将当前已提交的 Rig 编译为 IR，各导出目标将 IR 降级为自身格式，并写出结构化损失报告，明确列出无法无损保留的特性。

## 模块与许可证边界

| 模块 | 内容 | 许可证 |
| --- | --- | --- |
| `:format-model` | 中立绑定 IR（`RigIR`）：参数、部件、Warp/旋转变形器、网格、关键形、通道、混合形、Glue、绘制树、贴图页、物理组、动作片段、点击区域、表情/姿势与编辑器元数据 | MIT |
| `:format-compile` | 导出框架（`ExportTarget`、`CapabilityProfile`、`LossEntry`、`ExportReport`、`Compiler`）、参数烘焙与交叉项误差测量（`ParameterBake`）、关键帧精简（`KeyReduction`）、软件光栅器（`SoftwareRasterizer`）与宿主接口（`FrameRenderer`、`GeometryEvaluator`） | MIT |
| `:format-eval` | Rust 运行时的 JVM 绑定（JNA），作为宿主几何求值器 | MIT |
| `:targets:runtime` | `p2lrt`：PSD2Live 运行时模型（见[运行时](RUNTIME.md)） | MIT |
| `:targets:web` | `web`：独立网页播放器（WASM + WebGL + 页面与模型） | MIT |
| `:targets:raster` | `png-sequence`、`sprite-sheet`、`gif`，及经 ffmpeg 编码的 `mp4`、`webm`、`mov`、`apng`、`webp` | MIT |
| `:targets:spine` | `spine`：Spine 4.2 骨骼（JSON / `.skel`）+ 图集 | MIT |
| `:targets:dragonbones` | `dragonbones`：DragonBones 5.5 骨骼 JSON + 图集 | MIT |
| `:targets:gltf` | `gltf`：glTF 2.0 二进制（`.glb`） | MIT |
| `:targets:unity` | `unity`：Unity 6.0+ 预制体包（`.p2lunity` + 贴图 + 导入脚本） | MIT |
| `:targets:cubism` | Cubism 目标降级、`moc3`、`cmo3`（含 `.can3`）、`vtube-studio` 编译与旁车文件写出 | GPL-3 |
| `:targets:psd` | `psd-pose`：指定姿势的分层 PSD | GPL-3 |
| 根项目 | `RigIrCompiler`、`IrFrameRenderer`、`ExportService`、CLI 与界面 | GPL-3 |

MIT 模块不得依赖任何 GPL 模块，由 Gradle 依赖边界在编译期保证。

## IR 约定

- **局部坐标系**：网格静止位置与变形器关键形位于父变形器空间——根部为画布像素（y 向下），Warp 子对象为 `0..1` 格子空间，旋转子对象为局部像素坐标。
- **稳定性**：所有对象与参数 ID 确定且稳定；动作片段已编译为限制控制点时间的 Bezier/线性/阶梯曲线（与 Cubism `AreBeziersRestricted` 一致）。
- **边车数据**：表情、姿势与片段事件来自工程（`RigEditOverlay.expressions` / `pose`、`MotionClip.events`），编译时剔除不存在的参数与部件引用。
- **`restPose`**：为需要画布空间基础网格的目标（如 Spine）提供烘焙静止姿态。
- **`PuppetIr` 往返边界**：双向映射限于 `PuppetModel` 持有字段；贴图页、物理、动作、参数角色与高级运行时数据由调用方显式传入或保留。

## 导出目标总览

`spine`、`dragonbones`、`gltf` 为实验性目标（`ExportService.experimental`），从「文件 → 导出」菜单隐藏，仅通过 CLI 导出（`p2l targets` 标为 experimental；旧名 `psd2live` 保留兼容）。`unity` 在导出菜单中可见。

| ID | 类别 | 输出内容 | 主要损失说明 |
| --- | --- | --- | --- |
| `moc3` | 结构化绑定 | `.moc3`、model3、physics3、motion3、exp3、pose3、cdi3、userdata3、贴图 | 按目标 Cubism 版本剥离不支持特性（支持 Cubism v5+ 胶水混合形状）；原生骨骼、形变影响与前后分层切片经延迟降级或烘焙输出；早于 5.3 时扩展混合模式近似为旧模式并逐项记 `blend_mode` 损失；多网格点击区域拆为同名多项 |
| `cmo3` | 结构化绑定 | `.cmo3` 工程；有动作时另写配套 `.can3` | 生成器意图、表情与姿势、顶点权重组不保留；原生骨骼、形变影响与切片经降级或烘焙输出；Animator 不支持眨眼/口型效果曲线；早于 5.3 时去掉参数 `isRepeat` |
| `vtube-studio` | 结构化绑定 | 全部 `moc3` 文件、`.vtube.json`、512×512 模型图标 PNG | 同 `moc3`；自动生成面捕映射与动作/表情热键 |
| `p2lrt` | 结构化绑定 | `.p2lrt`（默认版本 2） | 编辑器元数据不写入；支持核心 Cubism 等价求值、原生骨骼/形变影响/切片与可选高级扩展块；共享运行时可见性裁剪与死像素/冗余变形器裁剪 |
| `web` | 结构化绑定 | `index.html`、`p2l.js`、`p2l_runtime.wasm`、`.p2lrt` | WebGL 实现全部混合模式与隔离组（无法建帧缓冲时隔离组直通）；共享运行时可见性裁剪；需经 HTTP 访问 |
| `unity` | 结构化绑定 | `.p2lunity`、贴图页、一次性安装脚本（导入器 v9，需 Unity 6.0+） | 输出原生骨骼层级、bindposes、Bone4 蒙皮权重与切片子网格；参数关键点烘焙为 Blend Shape（组合姿势为叠加近似）；不支持遮罩、非普通混合、屏幕色、不透明度曲线与物理 |
| `spine` | 实验性 | Spine 4.2 JSON / `.skel`、`.atlas`、贴图页 | 旋转变形器转骨骼链，其余变形按参数烘焙；遮罩转多边形裁剪（丢弃反相）；仅驱动骨骼旋转的摆锤近似为物理约束 |
| `dragonbones` | 实验性 | `_ske.json`、`_tex_<i>.json`、贴图 | 支持原生骨骼蒙皮与切片输出，其余参数转为变形动画；16 位偏移超限时自动放大容差精简；无遮罩、屏幕色与物理 |
| `gltf` | 实验性 | `.glb`（`KHR_materials_unlit` + 原生骨骼蒙皮与变形目标） | 支持原生骨骼蒙皮与切片，残余权重归入静态根关节；参数关键点转变形目标（叠加近似）；按静止绘制顺序深度分层；无遮罩、混合模式、不透明度曲线与物理 |
| `psd-pose` | 合成 | 每个可见网格一层，按静止绘制顺序 | 不保留变形器与参数；Cubism 旧加算/乘算近似为线性减淡/正片叠底；非 over Alpha 混合降为 over |
| `png-sequence` / `sprite-sheet` / `gif` | 光栅 | 编号 PNG / 精灵表 + TexturePacker JSON / 256 色 GIF | 结构全部烘焙为像素；`sprite-sheet` 尺寸超 16384 px 拒绝 |
| `mp4` / `webm` / `mov` / `apng` / `webp` | 光栅视频 | 经 ffmpeg 编码（`mp4` 无透明；`webm`/`mov` 带透明） | 结构全部烘焙为像素；`webp` 有损压缩 |

光栅类与 `psd-pose` 经宿主 `FrameRenderer`（`IrFrameRenderer` + `:format-compile` 的 `SoftwareRasterizer`）按与 `p2l_runtime.h` 一致的预乘浮点合成规则渲染，并在帧间推进摆锤物理。

## 目标设置键

| 目标 | 设置键 |
| --- | --- |
| `moc3` | `physics`、`user_data`、`display_info`、`hidden_parts`、`hidden_meshes`、`guide_parts`（布尔）、`pixels_per_unit`（正数） |
| `vtube-studio` | 继承 `moc3` 全部设置，另含：`vts_mouth`（`standard` / `voice` / `voice_hybrid` / `vbridger`）、`vts_gaze`（`independent` / `shared` / `mouse`）、`vts_brows`（`independent` / `shared`）、`vts_position`（默认关，映射 `ParamFacePositionX/Y/Z`）、`vts_angry`（默认关，映射实验性 FaceAngry） |
| `cmo3` | `timestamp`（毫秒，默认 0）、`clips`（是否写 `.can3`，默认 true）；内部项 `layer_art`（默认 `canvas`，可选未实测的 `native`） |
| `p2lrt` | `v1`（写出版本 1，默认 false）、`compress`（deflate 压缩，默认 false）、`zstd`（配合 `compress` 用 zstd，默认 false）、`compact_floats`（`f16`/`unorm16` 紧凑浮点编码，默认 false）、`strip_names`（剥离显示名，默认 false）、`advanced`（写出高级扩展块，默认 true）、`hidden_parts`、`hidden_meshes`、`guide_parts`（共享可见性裁剪）、`pose_groups`（部件互斥组表达式） |
| `spine` | `binary`（写 `.skel`，默认 false）、`clip_fps`（默认 15）、`clips`（默认 true）、`key_tolerance`（像素，默认 0.25）、`sample_pairs` |
| `unity` | `clips`（默认 true）、`clip_fps`（默认 30）、`pixels_per_unit`（默认 100）、`sample_pairs` |
| `psd-pose` | `clip` 与 `time`（秒），或 `pose`（`ParamAngleX=20,ParamEyeLOpen=0`）；`scale`（0.25–2，默认 1） |
| 光栅 / 视频类 | `clip`、`fps`、`size`（默认 1024）、`background`（ARGB 十六进制）、`physics`（默认 true）；`gif` 另有 `dither`；视频类另有 `ffmpeg`（缺省依次取 `P2L_FFMPEG` / `PSD2LIVE_FFMPEG`、用户安装的 `~/.psd2live/ffmpeg`、`PATH` 与系统默认目录） |

## 关键目标细则

### VTube Studio 模型包

- 将导出目录整体放入 VTube Studio 的 `Live2DModels` 即可加载；`<名称>.icon.png` 由默认姿势居中缩放生成（全透明时跳过）。
- 动作与表情热键引用实际写出的文件，键盘字段留空且 `Triggers.ScreenButton` 写 `-1`（与官方未分配值一致）。
- 参数映射覆盖官方 33 项头部、视线、嘴部、鼠标与语音输入；每个输出参数只映射一次，不存在的模型参数不生成映射；自定义模型可通过 `Param<输入名>` 接入官方输入；`vbridger` 模式需配合 VBridger 插件。

### CMO3 与 Cubism Animator（`.can3`）

- **纹理与元数据**：导出前将网格纹理来源物化为贴图页与图块；保留 Glue 的已有 ID；运行时顶点权重组不可存入 CMO3，按网格记 `structure` / `dropped` 损失。`layer_art=canvas` 下高密度图层降采样写入图层艺术，高分辨率保留在贴图页并报告 `TEXTURE_SIZE` / `APPROXIMATED`。
- **`.can3` 配套规则**：采用与 `.cmo3` 相同的 CAFF 容器，按同目录文件名关联 `.cmo3`，部件透明度轨道绑定当次导出的部件 GUID（故 `.can3` 只与同一次导出的 `.cmo3` 配套）。每个动作片段对应一个场景，眨眼/口型效果曲线与悬空引用记为 `timeline` / `dropped`。

### 表情、姿势与动作事件

由 `core/ModelSidecars.kt` 定义，经 `RigIrCompiler` 编译进 IR：

- **表情**：`RigEditOverlay.expressions` 为 `null` 时，生成模型使用标准表情（微笑、悲伤、生气、惊讶，及按需生成的害羞、困倦、阴沉），导入的 CMO3 不自动生成；首次编辑后收归工程列表。`moc3` 写出 `<base>.<id>.exp3.json` 并登记于 `model3.json`；`p2lrt` 写入 `EXPR` 块。
- **姿势**：`moc3` 写出 `<base>.pose3.json`（预览 bundle 不带 pose3 以免隐藏非首项部件）；`p2lrt` 写入 `POSE` 块。
- **事件**：写入 motion3 `UserData`、`.can3` 用户数据帧与 `p2lrt` 的 `CEXT` 块。
- **ID 同步与写出映射**：参数删除同步清理表情条目，缩小范围自动钳制覆盖值；参数或部件改名通过 `ModelSidecars.withIdRenamed`（已接入 `WorkspaceObjectEdits` 与 `AppliedMotionRecords`）同步更新动作、表情与姿势引用。`moc3` 旁车文件经 `Moc3Sidecars.withWrittenIds` 按实际缩短/过滤后的 ID 写出。

### 点击区域

- 文档点击区域（`rigEdits.hitAreas`）按判定顺序编译进 `RigIR.hitAreas`（二进制 IR 自版本 6 起编码）；网格拆分时分片接替原网格位置，图层删除时移出对应网格。
- `moc3` / `vtube-studio` 写入 `model3.json` 的 `HitAreas`（多网格区域拆为同名多项并记 `approximated` 损失）；`p2lrt` v2 写入 `HITA` 块（文档未设置时按语义生成 `HitAreaHead` / `HitAreaBody`）；其余不承载点击区域的目标记 `structure` / `dropped`。
- **命中规则**：按列表顺序取首个命中区域（可见、不透明度 > 0 且三角形含该点）；编辑器单击、MCP `hit_area_test` 与运行时 `p2l_hit_test` 共用同一规则。

### Unity、Spine、DragonBones 与 glTF 要点

- **Unity**：整目录拷入 `Assets` 后，安装脚本将 `Psd2LiveUnityImporter.cs` 装入 `Assets/PSD2Live/Editor` 并自删。同贴图相邻绘制顺序合并为蒙皮网格（跨页拆段保 `sortingOrder`），参数关键点转 Blend Shape，动作进同名 `.controller`（优先 `Idle` 为默认状态），另生成独立 `param_<id>` 片段。
- **Spine**：旋转变形器镜像为骨骼链（原点画布底边中点，y 向上），参数转为 1 秒叠加轨道动画 `param/<ID>`，动作片段经 `KeyReduction` 精简为 `clip/<名称>`；`binary=true` 按 Spine 4.2 `SkeletonBinary` 布局写 `.skel`。
- **DragonBones**：单根骨骼 + 参数变形动画，超 16 位偏移上限时二分增大容差精简并在报告中注明。
- **glTF**：无光照双面半透明平面网格，每层沿观察方向前移 0.5 mm，参数关键点为变形目标（`extras.psd2live.parameters` 记录映射）。

## 损失报告、确定性与入口

- **损失报告**：每次导出在输出旁写出 `<名称>.<目标>.report.json`，含目标名、编译器版本、文件列表及 `losses` 数组（`object`、`feature`、`handling`: `baked` / `approximated` / `dropped`、`note`、可选 `error`）。
- **确定性**：同一份 IR 与编译器版本产出逐字节一致的文件，不引入时间戳或随机数（仅 `cmo3` 对象 GUID 例外）。
- **入口**：UI「文件 → 导出」按 6 类组织全部非实验目标：运行时（`p2lrt`、`moc3`）、Cubism 工程（`cmo3`）、应用与引擎（`vtube-studio`、`web`、`unity`）、图片（`png-sequence`、`sprite-sheet`、`gif`、`apng`、`webp`）、视频（`mp4`、`webm`、`mov`）与 PSD（`psd-pose`、源 PSD）；编辑器预览与导出共用同一次编译，直接写出当前已提交模型而不重新生成基础 Rig。CLI 见[开发与命令行](../guide/DEVELOPMENT.md)。
