## v4.1.1 · 2026-12-25

- **高 DPI ArtMesh 实时缩略图图标预览**：新增统一的异步 Skia ArtMesh 缩略图渲染组件（支持 Mipmap 缓存与自适应裁切），用真实贴图预览取代层级树、骨骼面板、面包屑导航、拾取菜单与参数弹窗中的抽象 ArtMesh 线框图标。
- **FFmpeg 9.1 与超分模型下载 SHA-256 完整性校验**：全平台 FFmpeg 下载源固定为经过 SHA-256 与精确字节大小验证的 9.1 归档（替换可变 `latest` 与停用旧源），阻止未固定校验的镜像扩展并为 `p2l ffmpeg` 新增 `--sha256` 选项；同时为素材桥接的 Real-ESRGAN 与 RealCUGAN 下载补齐 SHA-256 校验。
- **四语 README 重组与 `v4.1.0` 更新日志补全**：围绕核心架构与 16 面板工作台重组四语 README、刷新主图截图与许可边界说明，并完整补全 `v4.1.0` 变更记录。

完整说明见 [更新日志](https://github.com/tsunehimatoi/psd2live/blob/v4.1.1/docs/zh/CHANGELOG.md#v411--2026-12-25) 与 [提交对比](https://github.com/tsunehimatoi/psd2live/compare/v4.1.0...v4.1.1)。

<details>
<summary>English</summary>

## v4.1.1 · 2026-12-25

- **DPI-Aware Real ArtMesh Thumbnail Previews.** Added a unified async Skia ArtMesh preview component with mipmap caching and adaptive trimming, replacing generic wireframe ArtMesh icons with live artwork thumbnails across the hierarchy tree, skeleton panel, breadcrumb bar, pick menu, and parameter popups.
- **Pinned SHA-256 Verification for FFmpeg 9.1 & Upscaler Downloads.** Replaced mutable `latest` and retired download URLs with pinned FFmpeg 9.1 archives verified by SHA-256 digest and exact byte size across all platforms, blocked unpinned mirror expansion, added `--sha256` to `p2l ffmpeg`, and pinned SHA-256 checksums for Asset Bridge's Real-ESRGAN and RealCUGAN downloads.
- **Reorganized Four-Language READMEs & Backfilled `v4.1.0` Changelog.** Reorganized all four-language READMEs around core architecture and the 16-panel workbench with refreshed screenshots and clearer license boundaries, and backfilled the full `v4.1.0` changelog.

See the [Changelog](https://github.com/tsunehimatoi/psd2live/blob/v4.1.1/docs/en/CHANGELOG.md#v411--2026-12-25) and [Full Diff](https://github.com/tsunehimatoi/psd2live/compare/v4.1.0...v4.1.1) for details.

</details>
