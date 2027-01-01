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

PSD2Live does not bundle or redistribute FFmpeg in release packages. Video and animated image export (`mp4`, `webm`, `mov`, `apng`, `webp`) runs an external `ffmpeg` executable discovered from the user's `PATH`, `P2L_FFMPEG` / `PSD2LIVE_FFMPEG`, or an optional user-installed copy under `~/.psd2live/ffmpeg` (downloaded or imported on demand via Settings → Files & Data or `p2l ffmpeg download` / `p2l ffmpeg install`). Upstream FFmpeg builds are licensed under their respective GPL/LGPL terms and preserve their license notices under `~/.psd2live/ffmpeg/licenses/`.

## MHR joint reference cages

`modules/app-core/src/main/resources/skinning/mhr-joints.tsv` contains modified, sampled sagittal surface cages
derived from Meta's [MHR v1.0.1 model assets](https://github.com/facebookresearch/MHR/releases/tag/v1.0.1).
The model and its assets are licensed under Apache-2.0; the asset license is reproduced in
`docs/licenses/MHR.txt`. The original model is not distributed with PSD2Live.
`tools/research/extract_mhr_joint_templates.py` records the sampling procedure. These small
pose references guide local knee and elbow deformation; they do not constitute a biomechanical model.

## Third-Party Format & Component Notice (Live2D / Cubism)

1. **No Affiliation or Trademark Grant.** PSD2Live is an independent open-source project unaffiliated with, and not sponsored, endorsed, or authorized by, Live2D Inc. `Live2D`, `Cubism`, `.cmo3`, `.moc3`, and related marks are trademarks or registered trademarks of Live2D Inc., referenced solely to describe format interoperability. Any use of those trademarks in third-party projects is unrelated to PSD2Live or its contributors.
2. **No Proprietary SDK Distribution.** Neither this repository nor any release artifact contains or distributes any Live2D Cubism SDK binaries, headers, or proprietary code. Prebuilt distributions and `p2l_runtime.wasm` include only the clean-room MIT Host layer; standalone `cargo build` of `runtime/` omits it by default (`--features cubism-host` to opt in).
3. **Third-Party License Applicability.** This project does not grant, waive, or supersede any third-party license. Whenever any stage of a workflow involves Live2D software, SDKs, or proprietary formats, users must independently verify and comply with the applicable Live2D Inc. terms and bear all resulting responsibility:
   - **Loading `.moc3` / Cubism SDK:** Independently obtain official `Live2DCubismCore` / `live2dcubismcore.min.js` from Live2D Inc. and comply with the applicable **Cubism SDK License / Publication License**.
   - **Using `Live2D Cubism Editor`:** Any asset created, modified, or processed through `Live2D Cubism Editor` (including `.cmo3` round-trips) remains subject to the **Live2D Cubism Editor EULA**, regardless of final output format.
4. **Pure Open-Source Scope.** Workflows involving no Live2D software, SDKs, proprietary formats, or trademarks (e.g. `PSD → PSD2Live → .p2lrt` run with `p2lrt`) do not implicate Live2D agreements; the `p2lrt` runtime and `.p2lrt` compiler modules are licensed under **MIT** (PSD2Live desktop application: **GPL-3.0**).

| Workflow | Applicable Terms |
| --- | --- |
| `PSD → PSD2Live → .p2lrt` (`p2lrt` runtime) | **MIT** (`p2lrt` & exporter) / **GPL-3.0** (app). No Live2D terms implicated. |
| `PSD → PSD2Live → .moc3` (user-supplied Cubism Core) | **Live2D Cubism SDK / Publication License & EULA** apply. |
| Any workflow involving `Live2D Cubism Editor` (e.g. `… → .cmo3 → Editor → … → .p2lrt`) | **Live2D Cubism Editor EULA** applies regardless of final format. |

---

### 第三方格式与组件说明（Notice）

1. **独立性与商标无关**：本项目为独立开源软件，与 Live2D Inc. 无任何隶属、赞助、背书或授权关系。`Live2D`、`Cubism`、`.cmo3`、`.moc3` 及相关标识为 Live2D Inc. 的商标或注册商标，仅用于客观描述格式互通性。用户项目若使用上述商标，与本项目及贡献者无关。
2. **不分发专有 SDK**：本仓库及全部发行包均不包含、亦不分发任何 Live2D Cubism SDK 二进制文件、头文件或专有代码。预编译发行包与 `p2l_runtime.wasm` 仅含净室开源 Host 层（MIT）；独立 `cargo build` 编译 `runtime/` 默认不含 Host 层（需通过 `--features cubism-host` 开启）。
3. **第三方许可适用边界**：本项目不授予、不豁免亦不替代任何第三方许可。凡制作、集成或分发的任一环节引入 Live2D 软件、SDK 或专有格式的，用户均须自行核实并遵守 Live2D Inc. 对应条款，独立承担一切合规责任：
   - **加载 `.moc3` / 使用 Cubism SDK**：自行从 Live2D 官方渠道获取 `Live2DCubismCore` / `live2dcubismcore.min.js`，并遵守适用的 **Cubism SDK 许可及商业发行协议（Publication License）**。
   - **使用 `Live2D Cubism Editor`**：凡经由 `Live2D Cubism Editor` 创建、编辑或处理的资产（含 `.cmo3` 往返），无论最终输出为何种格式，均仍受 **Live2D Cubism Editor EULA** 约束。
4. **纯开源边界**：全程未引入任何 Live2D 软件、SDK、专有格式及商标的流程（如 `PSD → PSD2Live → .p2lrt` 并由 `p2lrt` 运行），不涉及 Live2D 协议；`p2lrt` 运行时与导出模块适用 **MIT** 许可（PSD2Live 主程序适用 **GPL-3.0**）。

| 流程 | 适用条款 |
| --- | --- |
| `PSD → PSD2Live → .p2lrt`（`p2lrt` 运行） | **MIT**（`p2lrt` 及导出模块）/ **GPL-3.0**（主程序），不涉及 Live2D 协议。 |
| `PSD → PSD2Live → .moc3`（用户自备 Cubism Core） | 适用 **Live2D Cubism SDK / 发行许可及 EULA**。 |
| 任一环节经由 `Live2D Cubism Editor`（如 `… → .cmo3 → Editor → … → .p2lrt`） | 无论最终格式为何，均适用 **Live2D Cubism Editor EULA**。 |

Optional Host build & local SDK setup guide:
- [中文](docs/zh/guide/EXTERNAL_SDK_SETUP.md) · [English](docs/en/guide/EXTERNAL_SDK_SETUP.md) · [한국어](docs/ko/guide/EXTERNAL_SDK_SETUP.md) · [日本語](docs/ja/guide/EXTERNAL_SDK_SETUP.md)
