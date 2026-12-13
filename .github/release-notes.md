## v3.12.0 · 2026-12-13

### 新功能

- **v3 工程存储格式与无损迁移**：推出全新 v3 工程存储格式，大幅缩小工程体积并支持秒开、增量保存与完整性校验；打开旧版 v1/v2 工程时可一键无损升级至 v3（支持保留原文件备份或验证后清理，也支持以兼容模式直接打开）。
- **历史治理、非阻塞压缩提醒与 MCP Git 历史管理**：在 **设置 → 工程与历史** 中新增历史步数/体积压缩阈值、热区保留步数与清理策略；工程历史超限时于状态栏上方展示非阻塞提醒条，支持一键重打包、清理未使用分支、压缩冷历史与另存浅拷贝；MCP 同步新增 Git 兼容的历史分支、日志、对比与压缩操作。
- **9 点风格化转头与 VTS 标准角度映射**：面部与头部绑定升级为 3×3 九点风格化转头网格，并将角度范围重映射至 VTS 标准的 `ParamAngleX`（`-30..30`）与 `ParamAngleY`（`-20..20`），同步缩放预设动作曲线；旧工程中已锁定的历史面部插件仍自动保持原有 `-45..45` / `-30..30` 兼容区间。

### 改进与修复

- **颈部 `ParamAngleZ` 导出与参数类型保护**：修复颈部普通 `ParamAngleZ` 混合绑定在 MOC3 导出时的降级问题，并在编辑与导出阶段对不兼容的参数类型提供保护与提示（[#103](https://github.com/tsunehimatoi/psd2live/issues/103)）。
- **存储、历史与内存稳定性加固**：为 v2 历史缓存引入有界内存回收机制，加固 v3 打包压缩、崩溃恢复与内存上限，消除懒加载历史泄漏，并修复历史压缩与界面线程校验边界问题。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.12.0 · 2026-12-13

### New

- **Project Format v3 & lossless migration.** Introduced the v3 project storage format for significantly smaller archives, near-instant opening, incremental saves, and integrity verification. Opening legacy v1/v2 projects now offers one-click lossless migration to v3 (with options to keep a backup or clean up after verification, or open directly in compatibility mode).
- **History governance, non-blocking compaction & MCP Git history.** Added **Settings → Project & History** for configuring step/size compaction thresholds, hot-zone retention, and cleanup policies, paired with a non-blocking status banner offering one-click Repack, Prune Branches, Squash Cold, and Save Shallow Copy. Expanded MCP with Git-compatible history branching, log, diff, and compaction operations.
- **9-point stylized head turn & VTS angle mapping.** Restored the 3×3 nine-point stylized head/face turn grid and remapped default head angles to VTS-standard `ParamAngleX` (`-30..30`) and `ParamAngleY` (`-20..20`) with rescaled preset motion curves, while preserving `-45..45` / `-30..30` compatibility for historical pinned face plugins in existing projects.

### Improvements and fixes

- **Neck `ParamAngleZ` lowering & parameter kind guards.** Fixed lowering of ordinary `ParamAngleZ` blend bindings on the neck during MOC3 export, and added guards and notices against incompatible parameter kinds during editing and export ([#103](https://github.com/tsunehimatoi/psd2live/issues/103)).
- **Storage, history & memory hardening.** Bounded v2 history cache memory, hardened v3 packfile compression, crash recovery, and memory limits, eliminated lazy-history leaks, and fixed cold-history squash and UI threading edge cases.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
