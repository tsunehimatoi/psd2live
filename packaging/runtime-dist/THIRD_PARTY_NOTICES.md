# Third-Party Notices (`p2l-runtime`)

`p2l-runtime` itself is licensed under the MIT License (see `LICENSE`).

## Embedded Rust Crate Dependencies

- **miniz_oxide** — MIT / Zlib / Apache-2.0 (DEFLATE / zlib chunk decompression)
- **ruzstd** — MIT (Zstandard chunk decompression)
- **godot-rust (`godot`)** (in `godot/` GDExtension only) — MPL-2.0

## Optional External Cubism SDK Notice

The optional `cubism-host` build feature provides clean-room dynamic-loading hooks for user-supplied official **Live2D Cubism SDK for Native / Web** Core libraries (`Live2DCubismCore`).

- This repository and its release packages **do not** bundle, distribute, or include any Live2D Cubism SDK binaries, headers, or proprietary code.
- If you choose to load `.moc3` / `.model3.json` models via the optional `cubism-host` variant, you are responsible for obtaining the official Live2D Cubism SDK directly from Live2D Inc. and complying with the Live2D Cubism SDK License Agreement.
