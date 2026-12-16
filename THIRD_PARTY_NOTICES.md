# Third-party Notices

[Documentation index](docs/README.md) · [Example artwork notices](examples/readme.md)

PSD2Live is licensed under GNU GPL version 3. See [LICENSE](LICENSE).

## Umamo

This project integrates portions of the Umamo project (`format`, `runtime`, `interop`, `render`, and `edit` core modules). Umamo is authored by Alexia E. Smith and contributors, licensed under GNU GPL version 3.


## Stretchy Studio

Copyright (c) 2026 Nguyen Phan. Licensed under the MIT License.

PSD2Live independently implements concepts inspired by See-Through semantic organization, connected-component layer splitting, image analysis, atlas packing, and adaptive mesh generation. It does not embed Stretchy Studio's React/WebGL user interface.

## Model Context Protocol Kotlin SDK and Ktor

The built-in local Agent bridge uses the official Model Context Protocol Kotlin SDK, maintained by the Model Context Protocol project in collaboration with JetBrains. New SDK contributions are licensed under Apache-2.0 and existing portions under MIT. The HTTP transport is provided by Ktor under the Apache-2.0 license.

## Runtime decompression crates

The PSD2Live runtime (`runtime/`, and the `p2l_runtime` library and WebAssembly module built from it) reads compressed `.p2lrt` chunks with [miniz_oxide](https://github.com/Frommi/miniz_oxide) (MIT, Zlib or Apache-2.0) and its dependency adler2 (0BSD, MIT or Apache-2.0), and with [ruzstd](https://github.com/KillingSpark/zstd-rs) (MIT) and its dependency twox-hash (MIT).

## aircompressor

The `.p2lrt` exporter (`:targets:runtime`) writes zstd-compressed chunks with [aircompressor](https://github.com/airlift/aircompressor) (Apache-2.0), a pure-Java implementation.

## FFmpeg

The Windows packages whose names end in `-ffmpeg` include `ffmpeg.exe` from the [Gyan.dev](https://www.gyan.dev/ffmpeg/builds/) essentials build (via [GyanD/codexffmpeg](https://github.com/GyanD/codexffmpeg/releases)), licensed under GNU GPL version 3. It sits in the app's `resources/ffmpeg/` with that build's `LICENSE.txt` and `README.txt`, which names the FFmpeg source commit and the versions of the libraries built in. PSD2Live runs it as a separate program to encode video and animated images; the other packages do not include it.

## MHR joint reference cages

`src/main/resources/skinning/mhr-joints.tsv` contains modified, sampled sagittal surface cages
derived from Meta's [MHR v1.0.1 model assets](https://github.com/facebookresearch/MHR/releases/tag/v1.0.1).
The model and its assets are licensed under Apache-2.0; the asset license is reproduced in
`licenses/MHR.txt`. The original model is not distributed with PSD2Live.
`tools/research/extract_mhr_joint_templates.py` records the sampling procedure. These small
pose references guide local knee and elbow deformation; they do not constitute a biomechanical model.

## Third-Party Format & Component Notice (Live2D / Cubism)

PSD2Live is an independent open-source project and has no affiliation, sponsorship, endorsement, or authorization relationship with Live2D Inc. Neither this repository nor any release package contains or distributes any Live2D Cubism SDK binaries, headers, or proprietary components. `Live2D`, `Cubism`, `.cmo3`, `.moc3`, and related identifiers are trademarks or registered trademarks of Live2D Inc., referenced solely to describe format interoperability.

This project does not replace any third-party software license or commercial publication/distribution agreement. PSD2Live distributions and precompiled `p2l_runtime.wasm` include the clean-room MIT Host layer (with zero proprietary SDK files bundled, so end users never need to compile anything to install their own downloaded SDK), whereas standalone manual `cargo build` of `runtime/` omits the Host layer by default (opt-in via `--features cubism-host`). If you choose to load an official runtime library or use `.moc3` / `.cmo3` and related formats, you must obtain any required official components directly through Live2D Inc.'s official channels and ensure that your use and distribution comply with Live2D Inc.'s applicable license agreements (EULA / SDK / Publication License) and copyright terms.

### Workflow & License Applicability Examples

- `PSD → PSD2Live → .p2lrt` — Pure open-source runtime pipeline (`p2lrt` runtime and `.p2lrt` compiler modules are **MIT**-licensed; no third-party proprietary runtime involved).
- `PSD → PSD2Live → .moc3` — Subject to applicable Live2D **EULA / SDK / Publication License** terms when using or distributing `.moc3` models and official runtime libraries.
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt` — Assets edited or processed through `Live2D Cubism Editor` remain subject to applicable Live2D **EULA** terms.

---

### 第三方格式与组件说明（Notice）

本项目为独立开源工具，与 Live2D Inc. 无任何隶属、赞助或授权关系。本仓库及发行包不包含、亦不分发任何 Live2D Cubism SDK 二进制文件、头文件或专有组件。`Live2D`、`Cubism` 等相关名称与标识为 Live2D Inc. 的商标或注册商标，文中仅用于格式互通说明。

本项目不替代任何第三方软件或商业发行许可。PSD2Live 发行包与预编译 `p2l_runtime.wasm` 默认包含开源净室 Host 层（不含任何专有 SDK，普通用户一键安装自有 SDK 无需编译），独立手动 `cargo build` 编译 `runtime/` 时则默认不编译 Host 层（可通过 `--features cubism-host` 可选开启）。如您选择自行加载官方运行库或使用 `.moc3` / `.cmo3` 等相关格式，请务必自行通过官方渠道获取组件，并确保您的使用及分发行为符合 Live2D Inc. 的适用许可协议及相关版权规定。

示例：
- `PSD → PSD2Live → .p2lrt`（`p2lrt` 运行时为 MIT 许可）
- `PSD → PSD2Live → .moc3`（适用 Live2D 相关 EULA 及许可协议）
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt`（经由官方编辑器处理的资产适用 Live2D 相关 EULA）

Optional Host build & local SDK setup guide:
- [中文](docs/zh/guide/EXTERNAL_SDK_SETUP.md) · [English](docs/en/guide/EXTERNAL_SDK_SETUP.md) · [한국어](docs/ko/guide/EXTERNAL_SDK_SETUP.md) · [日本語](docs/ja/guide/EXTERNAL_SDK_SETUP.md)
