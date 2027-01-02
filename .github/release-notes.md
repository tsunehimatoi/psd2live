## v4.2.0 · 2027-01-02

- **即时模式单一权威状态与常驻 GPU 渲染管线**：统一图像资产池、场景与图集为单一权威状态，桌面渲染统一收口至原生 OpenGL / Metal / Direct3D 12 后端，旧版工程在打开时一次性显式迁移为新格式。
- **导入模型网格全链路编辑与绘画**：支持在画布上显示、拾取、保选、按需重排图集（[#118](https://github.com/tsunehimatoi/psd2live/issues/118)，感谢 [@softsock](https://github.com/softsock)）与直接绘画导入模型（`.cmo3` 等）的网格，并支持通过 MCP 列出、查找、动画化与读写纹理（感谢 [@Des1re7](https://github.com/Des1re7)）。
- **Runtime C ABI 1.9（GPU 全矩阵绘制与表情优先级）**：`p2l-runtime` 新增 `p2l_gpu_draw_rig_transform` 与多表情按优先级叠算，修复淡出重触发权重衔接并同步 C# / Godot / Web 播放器（感谢 [@Des1re7](https://github.com/Des1re7)）。
- **裁剪遮罩与可见性全端一致**：统一画布、参考光栅器、Rust GPU、Godot 与 Web 的遮罩生效规则并新增「忽略裁剪遮罩」开关；层级树初始眼睛对齐原文件可见性，隐藏文件夹/部件不再进入缩略图与原始导出（感谢 [@Des1re7](https://github.com/Des1re7)）。
- **变形器保形与渲染稳定性修复**：解绑最后参数轴时保留变形器几何与贝塞尔控制点（[#117](https://github.com/tsunehimatoi/psd2live/issues/117)，感谢 [@softsock](https://github.com/softsock)）；修复 `llvmpipe` MSAA 边缘残留、层级树 CPU 缩略图竞态、独立 `gpu-d3d11` 预编译与 WinGet `1.28.0` 清单兼容。

完整说明见 [更新日志](https://github.com/tsunehimatoi/psd2live/blob/v4.2.0/docs/zh/CHANGELOG.md#v420--2027-01-02) 与 [提交对比](https://github.com/tsunehimatoi/psd2live/compare/v4.1.4...v4.2.0)。

<details>
<summary>English</summary>

## v4.2.0 · 2027-01-02

- **Immediate-Mode Single-Source State & Resident GPU Pipeline.** Unified pixel assets, scene state, and atlas layout onto one authoritative immediate-mode state, unified desktop rendering onto native OpenGL / Metal / Direct3D 12 backends, and migrated older projects cleanly on open.
- **Full Imported-Model Mesh Editing & Painting.** Imported model meshes (`.cmo3`, etc.) now support canvas display, picking, persistent selection, on-demand atlas repacking ([#118](https://github.com/tsunehimatoi/psd2live/issues/118), thanks to [@softsock](https://github.com/softsock)), direct painting, and full MCP listing, querying, animation, and texture export (thanks to [@Des1re7](https://github.com/Des1re7)).
- **Runtime C ABI 1.9 (GPU Full-Matrix Draw & Expression Priorities).** Added `p2l_gpu_draw_rig_transform` and host-ordered expression priorities in `p2l-runtime`, fixed restarting fading-out expressions, and synced C# / Godot / Web bindings (thanks to [@Des1re7](https://github.com/Des1re7)).
- **Cross-Backend Clipping Mask & Visibility Parity.** Aligned effective clipping-mask rules across canvas, reference rasterizer, Rust GPU, Godot, and Web, added a canvas ignore-masks toggle, initialized hierarchy visibility from source files, and kept hidden folders/parts out of thumbnails and raw exports (thanks to [@Des1re7](https://github.com/Des1re7)).
- **Deformer Preservation & Rendering Stability Fixes.** Preserved deformer geometry and Bezier controls when unbinding the last parameter axis ([#117](https://github.com/tsunehimatoi/psd2live/issues/117), thanks to [@softsock](https://github.com/softsock)), and fixed `llvmpipe` MSAA edge remains, hierarchy CPU thumbnail races, standalone `gpu-d3d11` shader precompilation, and WinGet `1.28.0` manifest compatibility.

See the [Changelog](https://github.com/tsunehimatoi/psd2live/blob/v4.2.0/docs/en/CHANGELOG.md#v420--2027-01-02) and [Full Diff](https://github.com/tsunehimatoi/psd2live/compare/v4.1.4...v4.2.0) for details.

</details>
