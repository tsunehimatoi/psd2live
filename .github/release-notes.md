## v4.1.4 · 2026-12-27

- **闭嘴图层分类修复（[#115](https://github.com/tsunehimatoi/psd2live/pull/115)）**：在闭嘴姿态下保留牙齿与舌头标签，并扩展闭嘴描述组件的匹配覆盖范围（感谢 [@softsock](https://github.com/softsock)）。
- **MCP 模拟与物理编辑增强（[#116](https://github.com/tsunehimatoi/psd2live/issues/116)）**：统一模拟与物理修改器在查看和编辑时的字段定义；自动权重支持可选静息位置，补齐障碍物、边界墙与碰撞绘制字段，并放开物理参数范围限制。
- **工程保存并发与命令行路径检测修复**：修复后台统计历史体积与增量保存并发时可能干扰 `.psd2live` 归档的问题；修复路径含尾部斜杠或 macOS 符号链接目录时 `p2l` 命令行入口状态识别异常的问题。
- **文档与多语整理**：仓库主说明默认切换为英文并统一四语导航，同步更新四语使用指南、规格文档与 `p2l-runtime` 发行文档。

完整说明见 [更新日志](https://github.com/tsunehimatoi/psd2live/blob/v4.1.4/docs/zh/CHANGELOG.md#v414--2026-12-27) 与 [提交对比](https://github.com/tsunehimatoi/psd2live/compare/v4.1.3...v4.1.4)。

<details>
<summary>English</summary>

## v4.1.4 · 2026-12-27

- **Closed-Mouth Layer Classification Fixes ([#115](https://github.com/tsunehimatoi/psd2live/pull/115)).** Preserved teeth and tongue tags in closed-mouth poses and generalized closed-mouth component matching across naming variations (thanks to [@softsock](https://github.com/softsock)).
- **MCP Simulation & Physics Editing Improvements ([#116](https://github.com/tsunehimatoi/psd2live/issues/116)).** Unified simulation and physics modifier field definitions across inspection and editing operations; added optional rest positions for automatic weights, full obstacle/wall/collision-paint fields, and unconstrained physics bounds.
- **Project Archive Concurrency & CLI Path Detection Fixes.** Prevented background project history size checks from interfering with incremental `.psd2live` archive saves, and fixed `p2l` CLI launcher detection when PATH entries contain trailing slashes or macOS symlinked directories.
- **Documentation & Multilingual Polish.** Defaulted the root README to English with unified four-language navigation, and refreshed guides, specifications, and `p2l-runtime` documentation across all four languages.

See the [Changelog](https://github.com/tsunehimatoi/psd2live/blob/v4.1.4/docs/en/CHANGELOG.md#v414--2026-12-27) and [Full Diff](https://github.com/tsunehimatoi/psd2live/compare/v4.1.3...v4.1.4) for details.

</details>
