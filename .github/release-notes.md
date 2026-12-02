## v3.9.1 · 2026-12-02

### 新功能

- **SVG 原生导入、高清化重渲染与部件拆分**：素材库、画布/层级树拖放、图层图片导入与换图及 Layout 清单原生保留 `MaterialKind.VECTOR` 矢量材质，兼容带 BOM、命名空间前缀、CSS `<style>` 变量与后代选择器及 `<circle>`/`<ellipse>` 渐变的外部 SVG；支持在素材或图层右键通过密度预设（`1×` / `2×` / `4×`）或自定义像素尺寸高清重渲染而不改变画布大小，并支持按顶层 `<g>` 分组、叶子元素或显式规则拆分为与原画布坐标对齐的独立矢量部件与图层（GUI 与 MCP `material_split_svg`）。同时移除了旧版基于本地 `nunif` 的纹理高清化管线（旧工程中的相关配置在读取时会自动忽略）。

### 改进与修复

- **统一骨骼架构与修改器栈集成**：将骨骼蒙皮、折叠旋转与跟随物理纳入修改器栈统一求值，修复启用修改器栈的工程无法烘焙骨骼、缺少 `ParamArm*` 参数及招手/欢呼等预设动作失效的问题 ([#100](https://github.com/tsunehimatoi/psd2live/issues/100))；在预设升级、严格转换与冷重开后保留手工骨骼与权重；整合骨骼编辑与时间轴预览打帧、摆姿绘画撤销重载、复合姿态控制、成对翅膀拆分绑定及模拟/关节求解复用。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.9.1 · 2026-12-02

### New

- **Native SVG import, HD re-rendering, and part splitting.** Preserve native `MaterialKind.VECTOR` materials across the material library, drag-and-drop, layer image import/replacement, and Layout manifests, with improved compatibility for external SVGs using UTF-8 BOM, namespace prefixes, CSS `<style>` variables/descendant selectors, and `<circle>`/`<ellipse>` gradients. Re-rasterize vector materials via density presets (`1×` / `2×` / `4×`) or custom pixel dimensions without altering canvas size, and split composite SVGs by top-level `<g>` groups, leaf elements, or explicit rules into aligned vector parts and layers (GUI & MCP `material_split_svg`). Removed the obsolete local `nunif` texture upscaling pipeline (legacy settings are safely ignored on load).

### Improvements and fixes

- **Unified skeleton architecture & modifier stack integration.** Evaluate skeleton skinning, folded rotations, and follow physics inside the modifier stack so skeletons bake reliably in modifier-stack projects, restoring `ParamArm*` parameters and Wave/Cheer preset motions ([#100](https://github.com/tsunehimatoi/psd2live/issues/100)). Preserve authored skeletons and weights across preset upgrades, strict conversions, and cold reopen, and integrate skeleton editing with timeline preview keying, posed painting undo/reload, compound pose controls, paired wing split-and-bind, and simulation/joint solve reuse.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
