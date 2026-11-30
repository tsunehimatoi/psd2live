## v3.9.0 · 2026-12-01

### 新功能

- **世界光照与自动阴影**：新增「阴影」面板与世界光源球（方位角、仰角、风格与自动肤色），支持自动生成投射阴影与形体阴影、手工新建与调整距离及固化，并在预览、光栅导出与运行时中保持柔边阴影遮罩一致。
- **几何弯曲修改器（Bend）**：在修改器栈中新增非破坏性「弯曲」（`geometry.bend`）修改器，沿父级坐标 Y 方向弯曲中性网格并保留已有关键形位移，支持保存重开与导出。
- **动画录制、模板与烘焙**：动画工作区支持参数控制器录制、重映射并套用动画模板，以及将模型物理和本地 WAV 音频口型烘焙为可编辑关键帧轨道（桌面与 CLI 共用）。对内置动作烘焙物理前，先用「复制为自定义动作」生成可编辑源动作。
- **模拟画布工具**：模拟画布支持添加、移动和删除跟随非模拟目标网格的胶囊障碍物；布料模拟支持在画布绘制或擦除纹理方向，未绘制处继续使用固定点梯度。
- **绘画模式增强**：新增纯色轮廓填充与边缘描边（画布与 MCP 均支持）；应用绘画修改时若像素超出原网格范围，提示并支持直接重建网格。
- **插件构建分享**：支持将固定依赖的开发构建导出为可安装 ZIP，方便在其他环境安装并复现历史。

### 改进与修复

- **Layout、素材与参考图**：支持从文件菜单添加参考图，在各显示模式间切换及转入图层栈后保留旋转；支持将素材直接拖放到层级树指定位置（包括生成变形器下）并一步撤销；待生成图层可随动作预览；兼容复用旧版素材放置记录。
- **嘴部绑定与编辑**：支持主动启用 PSD 中隐藏的拟合张嘴素材；嘴部推拉笔刷的第一拖若只把参数吸附到关键形，再拖一次即可在该键编辑。
- **预览、导出与桌面稳定性**：打开桌面工程时恢复文档设置、图集排布与保存的跟踪状态；修复窗口重建后的 Cubism 预览重绑与上下文清理、图集页复用与去重，以及 Cubism 导出时的对象 ID 映射、物理链接、自定义 Rig 待机动作与修改器参数轨道；修复 Fade 示例写入范围（`1.0.1`）与插件缺失依赖提示。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.9.0 · 2026-12-01

### New

- **World lighting and auto shadows.** Added a Shadow panel and world light sphere (azimuth, elevation, style, and automatic skin tone) to generate cast and form shadows, create or adjust shadow distances manually, and bake them while preserving soft shadow masks across preview, raster export, and the runtime.
- **Geometry Bend modifier.** Added a non-destructive Bend (`geometry.bend`) modifier to the modifier stack, bending neutral meshes along parent Y while preserving existing keyform offsets across save, reopen, and export.
- **Animation recording, templates, and baking.** Record parameter controller gestures, retarget and apply motion templates, and bake model physics or local WAV audio into editable keyframe tracks in both the desktop editor and CLI. Duplicate built-in clips as custom motions before baking physics.
- **Simulation canvas tools.** Add, move, and delete capsule obstacles on the simulation canvas that follow non-simulated target meshes, and paint or erase cloth grain directions directly on the canvas (unpainted regions fall back to pin gradients).
- **Paint mode enhancements.** Added solid contour fill and edge strokes (in both the canvas and MCP), plus an optional mesh rebuild prompt when painted pixels extend beyond the original mesh bounds.
- **Plugin build sharing.** Export pinned development plugin builds as installable ZIPs so they can be installed and replayed in other environments.

### Improvements and fixes

- **Layout, materials, and reference images.** Add reference images from the File menu and preserve rotation across display modes and layer-stack placement; drop materials directly into hierarchy positions (including under generated deformers) in one undoable step; preview pending layers during motion playback; and reuse compatible legacy material placements.
- **Mouth rigging and editing.** Opt in to fitted mouth-open artwork hidden in the PSD, and click-drag once more after the mouth push/pull brush snaps to a keyform to edit directly at that key.
- **Preview, export, and desktop stability.** Restore document settings, atlas arrangement, and saved tracking state when opening desktop projects; fix Cubism preview rebinding and context cleanup after window replacement, atlas page reuse and deduplication, and Cubism export ID remapping, physics links, authored idle clips for custom rigs, and modifier-generated parameter tracks; fix the Fade example write scope (`1.0.1`) and missing plugin dependency reporting.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
