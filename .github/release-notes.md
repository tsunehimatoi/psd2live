## v3.10.0 · 2026-12-12

### 新功能

- **高清矢量试转、原稿对照与笔序查看**：支持在层级树为单个、多选或整工程位图层生成可逆的 2× 高清 SVG 候选，在保持原图显示与已有绑定几何不变的前提下暂存复核；新增原稿与 SVG 对照弹窗（支持定格姿态、1×/2×/4× 局部放大、在模型上试用、显式采用或随时还原原始位图，保存重开后仍可还原）、逐步回放的「查看 SVG 笔序与原稿」视图，以及在「拆分 SVG 部件…」中按具名分组确认提取。
- **高帧率实时合成引擎与省电图形选项**：重构预览求值与 GPU 实时合成链路，使参数滑块拖动、画布平移缩放与工具拖拽、时间轴播放与拖动、物理摆锤与响应曲线、图集、模拟浮层及检视器控件直接刷新而不触发界面卡顿；图形设置中默认关闭垂直同步且不限制帧率，并新增「省电模式」（前台 30 FPS / 后台 10 FPS）与「后台暂停预览」开关。
- **修改器插件参考图钉上下文**：声明 `reference_pins/1` 契约的修改器插件可直接获取工作区固定的参考图层画布坐标与 PNG 贴图。

### 改进与修复

- **引擎内化与运行稳定性**：将求值、渲染与 Cubism CMO3/MOC3 格式统一至内置引擎并启用分代 ZGC；加固 GPU 上下文生命周期与窗口销毁流程，修复 ViewModel 死锁、拖动滑块跳变、合成孔洞闪烁、Windows 圆角边框对齐以及并发打开工程重入问题。
- **绑定、拆分与嘴部拟合修复**：拟合嘴部输入现在接受细节部位角色并统一轮廓单位比例（[#102](https://github.com/tsunehimatoi/psd2live/issues/102)）；支持带符号的转头面部表面在 `-1..1` 区间求值并对齐偏航侧锁关键点；单侧图层拆分保留原有左右侧而不误拆并改进眼睑推断；手臂摆动接受插件提供的面部或身体绑定。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.10.0 · 2026-12-12

### New

- **Reversible HD vectorization, original/SVG review, and paint order viewer.** Measure quality-gated 2× HD SVG candidates for single, selected, or all raster layers while keeping the original artwork visible and preserving fitted rig geometry. Added an original/SVG comparison dialog (freeze pose, inspect 1×/2×/4× regions, try on the live model, and explicitly adopt or restore the original raster even after reopening), a step-by-step **Review SVG paint order** viewer, and artist-confirmed named-group extraction in **Split SVG parts…**.
- **High-frame-rate live compositing & power-saving graphics options.** Rebuilt preview evaluation and GPU compositing so parameter scrubbing, canvas pan/zoom/tool drags, timeline playback and scrubbing, physics pendulums and response graphs, the texture atlas, simulation overlays, and inspector controls update smoothly without UI layout stalls. Graphics settings now default to VSync off with an unlimited frame rate, and add **Power saving mode** (30 FPS active / 10 FPS background) and **Pause live preview rendering while window is inactive**.
- **Workspace reference pins context for modifier plugins.** Modifier plugins declaring the `reference_pins/1` contract now receive pinned workspace reference layers as canvas rectangles and PNG textures directly from the project.

### Improvements and fixes

- **Internalized engine & desktop stability.** Unified rig evaluation, rendering, and Cubism CMO3/MOC3 formats onto the internalized engine with generational ZGC enabled; hardened GPU context lifecycle and window disposal, and fixed ViewModel deadlocks, slider scrub jumps, compositor hole flashes, Windows rounded border chrome alignment, and concurrent project-open re-entry.
- **Rigging, splitting, and mouth fitting fixes.** Fitted mouth inputs now accept detail roles with aligned outline unit scaling ([#102](https://github.com/tsunehimatoi/psd2live/issues/102)); signed head-turn face surfaces evaluate across `-1..1` with aligned yaw side-lock keys; single-side layer splits preserve their existing side without unintended L/R splitting and guard eyelid inference; arm swing now accepts plugin-provided face or body bindings.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
