<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <a href="README.zh.md">中文</a> · <strong>日本語</strong> · <a href="README.ko.md">한국어</a></sub></p>

# 他言語・各プラットフォームからの `p2l-runtime` 利用ガイド

`p2l-runtime` は [PSD2Live](https://github.com/tsunehimatoi/psd2live) エコシステム（`p2l-desktop`、`p2l-cli` / `p2l-mcp`、`p2l-runtime`、独立軽量ビューアー [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)）の MIT ライセンス再生コアです。`include/p2l_runtime.h` を通じて後方互換の単一 **C ABI 1.10** を公開します。以下のパス・コマンドは `runtime/` ディレクトリ（または `p2l-runtime` リポジトリルート）基準です。

**組み込みに Rust ツールチェーンは不要です**：[`tsunehimatoi/p2l-runtime` Releases](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) からビルド済み SDK（Windows `x64`/`arm64`、macOS `universal2`、Linux `x86_64`/`aarch64` glibc・静的 `musl`、Android NDK、iOS `P2lRuntime.xcframework`、Web/WASM、Godot 4 デスクトップ+Android、Unity UPM —— 純 `.p2lrt` 版と `-cubism-host` 版、さらに内蔵 GPU バックエンドを省いた軽量 **`-lite`** C/C++ SDK アーカイブ）をそのまま利用できます。`cargo build --release` によるソースビルドは細粒度フィーチャの調整または静的リンク時のみ必要です。起動時に `P2L_ABI_COMPATIBLE(p2l_abi_version())` を検証した上で、以下のいずれかで描画します：
- 内蔵ハードウェア GPU バックエンド（`p2l_gpu_*`：**Direct3D 12**、**Direct3D 11**、macOS & iOS 向け **Metal**、`p2l_gpu_target_gl_framebuffer` を含む **OpenGL 3.3 Core / OpenGL ES 3.0**、**Vulkan 1.1+**）または内蔵ソフトウェアレンダラー（`p2l_render`）で純粋な 2D レイヤーメッシュシーンを直接描画する；
- `include/p2l_runtime.h` 冒頭の合成規則に従い、評価済みメッシュを任意のエンジン側で描画する。

> 完成形のネイティブ Rust + GPU リファレンスホストを見たい場合は [`p2l-player`](https://github.com/tsunehimatoi/p2l-player) を参照してください。D3D12・D3D11・Metal・OpenGL 3.3・Vulkan・Software の全バックエンドを `p2l_gpu_*` で統合しています。

## 既定 `.p2lrt` ビルド、細粒度 GPU フィーチャ、任意 `.moc3` Host 層

既定ビルド（`cargo build --release`、`strip = "symbols"` および既定フィーチャ `["host-allocator", "gpu-all"]`）は `.moc3` Host 層を含まない純 `.p2lrt` ランタイムです（`p2l_cubism_host_enabled()` は `0` を返します）。バイナリサイズを最小化したい場合は既定フィーチャを無効化し、必要な GPU バックエンド（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`）だけを選択するか、GPU バックエンドを含めない `-lite`（評価＋CPU `p2l_render`）ビルドを使用できます（無効化された `p2l_gpu_create_*` も ABI 互換スタブとしてエクスポートされ `NULL` を返します）。Godot 4 拡張（`godot/Cargo.toml`）は既定で `default-features = false` を使用します。

既存の `p2l_rig_load` / `p2l_model_load` / `p2l_rig_load_file` / `p2l_model_load_file` 呼び出しから `.p2lrt` と `.moc3` / `.model3.json` / `.zip` を同一 C ABI で自動判別・読み込みしたい場合は、コンパイル時に `--features cubism-host`（動的読み込み）または `--features cubism-sdk`（ユーザー自身が取得した **Cubism SDK for Native** とのビルド時リンク）を指定します：

```bash
# 軽量 -lite ビルド（評価＋CPU p2l_render のみ、内蔵 GPU バックエンドなし）：
cargo build --release --no-default-features --features host-allocator

# 単一 GPU バックエンド指定ビルド（例：OpenGL のみ）：
cargo build --release --no-default-features --features host-allocator,gpu-opengl

# 実行時動的読み込みの任意 Host 層：
cargo build --release --features cubism-host
# 実行時に公式 Core ライブラリを p2l_set_cubism_core(...) へ渡すか、CUBISM_CORE_LIBRARY / CUBISM_SDK_ROOT を設定します。

# またはダウンロード済みの公式 SDK をローカル配置してコンパイル時リンク：
./install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/.cubism-sdk" cargo build --release --features cubism-sdk
```

Windows PowerShell の場合：

```powershell
.\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\.cubism-sdk"
cargo build --release --features cubism-sdk
```

サードパーティ形式およびライセンス注記は [THIRD_PARTY_NOTICES.md](https://github.com/tsunehimatoi/psd2live/blob/master/THIRD_PARTY_NOTICES.md) を参照してください。

## C / C++ および Unreal Engine

`examples/c/render_example.c` はカスタムアロケータとロガーを登録し、共有モデル経由で `.p2lrt` / `.moc3` / `.model3.json` を読み込み、クリップを 1 秒再生してソフトウェアレンダラーのフレームを BMP に書き出します。`examples/c/build_example.bat` は MSVC（`/W4 /WX`）で C と C++ 双方としてビルドし `target/release/p2l_runtime.dll.lib` にリンクします：

```powershell
examples\c\build_example.bat
examples\c\render_example_c.exe model.p2lrt frame.bmp 512
```

Unreal Engine モジュールでは同一ヘッダーとライブラリをサードパーティモジュールとして組み込みます（`PublicIncludePaths`、インポートライブラリ用 `PublicAdditionalLibraries`、DLL 用 `RuntimeDependencies`）。毎フレーム `p2l_render` のピクセルを `UTexture2D` へ転送するか、`p2l_mesh_vertices` からプロシージャルメッシュを構築してヘッダーのブレンド／マスク規則に沿うマテリアルで描画します。

## .NET と Unity

`bindings/csharp/P2lNative.cs` はすべての P/Invoke エントリポイントを宣言しており、`bindings/csharp/generate.py` が `include/p2l_runtime.h` から生成します（不整合があると `cargo test` が失敗します）。`bindings/csharp/P2l.cs` は文字列ヘルパーと自動解放ハンドル `P2lRig`（メモリバイト列および `.p2lrt` / `.model3.json` / `.moc3` / `.zip` ファイルパス対応）を提供します。`bindings/csharp/Smoke.cs` は全エントリポイントを `Marshal.Prelink` で解決し、読み込み・再生・描画を検証します。

Visual Studio Build Tools の Roslyn コンパイラによるビルド例：

```powershell
csc /langversion:6 /platform:x64 /out:Smoke.exe bindings\csharp\P2lNative.cs bindings\csharp\P2l.cs bindings\csharp\Smoke.cs
Smoke.exe model.p2lrt
```

Unity への組み込み手順：
1. `bindings/csharp/P2lNative.cs`、`bindings/csharp/P2l.cs`、`bindings/unity/P2LCharacter.cs` を `Assets/` へコピーします。
2. 各プラットフォームのランタイムライブラリ（`.moc3` を扱う場合は公式 `Live2DCubismCore` も）を `Assets/Plugins/` へ配置します。
3. 書き出した `.p2lrt`（または `.moc3.zip`）の拡張子を `.bytes` に変更し、`P2LCharacter` を Quad にアタッチします。

`P2LCharacter` は毎フレーム `p2l_render` でリグを描画し、パラメータ・表情・モーショングループ・ヒットエリア・視線・リップシンク用の `Rig` を公開します。

## Android、iOS、HarmonyOS NEXT

`build_android.sh` は NDK の clang を使い `arm64-v8a`、`armeabi-v7a`、`x86_64` 向け `libp2l_runtime.so` を `target/android/<abi>/` にビルドします（Unity：`Assets/Plugins/Android/libs/<abi>/`、Android アプリ：`jniLibs/<abi>/`）：

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
ANDROID_NDK_HOME=/path/to/ndk ./build_android.sh
```

- **iOS**：macOS 上で `cargo build --release --lib --target aarch64-apple-ios` により静的ライブラリ（`libp2l_runtime.a`）をビルドします（`p2l_gpu_create_metal` によるネイティブ iOS Metal、OpenGL ES 3.0、Vulkan/MoltenVK、Software に対応。`--features cubism-host` / `--features cubism-sdk` は iOS 向け `Live2DCubismCore` アーカイブも解決）。
- **HarmonyOS NEXT（`ohos`）**：OpenGL ES 3.0、Vulkan、Software 描画に加え、任意の `--features cubism-host` 動的 Core 検出に対応します。

## WebAssembly と Godot

Web プレーヤー（`web/` / `modules/targets/web`）および Godot 4 ノード（[`godot/README.ja.md`](../godot/README.ja.md)）が同梱されています。ランタイム仕様の詳細は各言語ドキュメントを参照してください：[中文](https://github.com/tsunehimatoi/psd2live/blob/master/docs/zh/spec/RUNTIME.md) · [English](https://github.com/tsunehimatoi/psd2live/blob/master/docs/en/spec/RUNTIME.md) · [한국어](https://github.com/tsunehimatoi/psd2live/blob/master/docs/ko/spec/RUNTIME.md) · [日本語](https://github.com/tsunehimatoi/psd2live/blob/master/docs/ja/spec/RUNTIME.md)。
