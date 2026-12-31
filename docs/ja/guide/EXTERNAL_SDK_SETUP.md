<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/EXTERNAL_SDK_SETUP.md) · [English](../../en/guide/EXTERNAL_SDK_SETUP.md) · [한국어](../../ko/guide/EXTERNAL_SDK_SETUP.md) · **日本語**

# 外部 `.moc3` ランタイム設定・マルチプラットフォーム導入ガイド

[ドキュメント目次](../../README.md) · [CI とリリース](CI_RELEASE.md)

PSD2Live デスクトップ配布パッケージおよび書き出される Web ランタイム（`p2l_runtime.wasm`）には、**クリーンルーム実装の MIT Host 層が既定で組み込まれています**（公式 SDK ファイルは一切同梱されません）。多くのユーザーは**コンパイラの導入やビルドを一切行う必要がありません**。目的に応じて以下を参照してください：

| やりたいこと | ビルド要否 | 該当セクション |
| --- | --- | --- |
| PSD2Live デスクトップ版で 1:1 Cubism 比較プレビューを使う | **ビルド不要** | [1. デスクトップエディターでのワンクリック導入](#1-デスクトップエディターでのワンクリック導入ビルド不要) |
| Web ページ上で `.p2lrt` と `.moc3` / `.zip` を共通コードで描画する | **ビルド不要** | [2. Web ページでの互換導入](#2-web-ページでの互換導入ビルド不要) |
| 自作ネイティブアプリ（C / C++ / C# / Godot / Unity / モバイル等）に `p2lrt` を組み込む | **ビルド不要**（ビルド済み SDK） | [3. ネイティブ組み込み：ビルド済み SDK または任意ビルド](#3-ネイティブ組み込みビルド済み-sdk-または任意ビルド) |

---

## 1. デスクトップエディターでのワンクリック導入（ビルド不要）

1. Live2D 公式サイトから [**Cubism SDK for Native**](https://www.live2d.com/download/cubism-sdk/download-native/)（例：`CubismSdkForNative-5-r.5.zip`、手動解凍不要）をダウンロードします。
2. PSD2Live 内でいずれかの方法で導入します：
   - **設定画面から導入**：**設定 → グラフィックス → Live2D Cubism SDK** で **ZIP / フォルダを導入…** をクリックし、ダウンロードした `.zip`（または展開フォルダ / `Live2DCubismCore` 共有ライブラリ）を選択。
   - **プレビューキャンバスから直接導入**：**プレビュー** モードで左ツールバーの **`C`**（または左下のステータスピルメニューの **Cubism SDK**）をクリックし、`.zip` またはフォルダを選択すると即座に有効化されます。
   - **CLI から導入**：
     ```bash
     p2l cubism install ~/Downloads/CubismSdkForNative-5-r.5.zip
     p2l cubism status
     p2l cubism remove
     ```
   - **環境変数での参照**：`P2L_CUBISM_CORE` / `CUBISM_CORE_LIBRARY`（共有ライブラリへのパス）または `CUBISM_SDK_ROOT` / `CUBISM_SDK_PATH`（展開済み SDK ルート）を指定。

**Cubism SDK** プレビューを有効にすると、ローカルの `Live2DCubismCore` を介して書き出し済み `.moc3` + `.model3.json` バンドル（テクスチャ、`.motion3.json`、`EyeBlink`、`Look`、`Breath`、`.pose3.json`、`.exp3.json`、`.physics3.json`）を評価し、`p2lrt` と 1:1 で比較できます。

---

## 2. Web ページでの互換導入（ビルド不要）

PSD2Live から **Web** ターゲットを書き出すと、`p2l.js` とビルド済みの `p2l_runtime.wasm`（`cubism-host` 有効済み）が出力されます。WASM や SDK をビルドし直す必要はなく、同じコードで `.p2lrt` と `.moc3` バンドルの両方を再生できます：

### 必要なファイル

以下を同じ静的配信ディレクトリに配置します：
- `p2l.js`、`p2l_runtime.wasm`（PSD2Live の **Web** 書き出し出力から取得）
- モデルファイル：`.p2lrt`、または `.model3.json`・`.moc3`・テクスチャ・モーションを含む `.zip`
- **`.p2lrt` のみ再生する場合**：追加スクリプトは不要です。
- **`.moc3` / `.zip` にも対応する場合**：Live2D 公式サイトから [**Cubism SDK for Web**](https://www.live2d.com/download/cubism-sdk/download-web/) をご自身で入手し、`Core/live2dcubismcore.min.js` を同じディレクトリに配置します。

### 最小サンプル

```html
<!doctype html>
<meta charset="utf-8">
<canvas id="stage" style="width: 100vw; height: 100vh; display: block;"></canvas>

<!-- .p2lrt のみ再生する場合は省略可。.moc3 / .zip を読み込む場合はご自身で入手した公式 Core を読み込みます -->
<script src="./live2dcubismcore.min.js"></script>

<script type="module">
  import { P2LPlayer } from "./p2l.js";

  const canvas = document.getElementById("stage");
  // 形式を自動判別：.p2lrt でも .moc3 の .zip バンドルでもそのまま渡せます
  const player = await P2LPlayer.create(canvas, "./p2l_runtime.wasm", "./model.p2lrt");
  // .moc3 バンドルを読み込む場合は第 3 引数を変えるだけです：
  // const player = await P2LPlayer.create(canvas, "./p2l_runtime.wasm", "./model.zip");

  // どちらの形式でも操作 API は共通です
  player.play(player.clips[0] ?? null);
  player.expression(player.expressions[0] ?? null);
  player.lipSync(0.5);
  player.lookAt(0.2, 0.1);
</script>
```

### 利用時のポイント

- **HTTP 経由で開く**：`file://` ではブラウザが `fetch` や ES Module をブロックするため、ローカル確認時は静的サーバー（例：`python -m http.server`）経由でアクセスしてください。
- **`.moc3` は `.zip` にまとめる**：単体の `.moc3` にはテクスチャや定義が含まれません。`.model3.json`・`.moc3`・テクスチャ・モーション一式を `.zip` にまとめて `P2LPlayer.create` に渡してください。
- **モデルの動的切り替え**：URL クエリ（`new URLSearchParams(location.search).get("rig")`）や `player.dispose()` 後の再生成で、`.p2lrt` と `.zip` を自在に切り替えられます。

---

## 3. ネイティブ組み込み：ビルド済み SDK または任意ビルド

### 推奨：ビルド済みパッケージを直接利用（Rust / NDK / Xcode 不要）

独立 MIT リポジトリ [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) の各リリースでは、純 `.p2lrt` 標準版と動的ロード用 Host 層入りの `-cubism-host` 版（Cubism SDK バイナリ非同梱）の双方を GitHub Actions で事前ビルドして公開しています：

- **C/C++ デスクトップ SDK**：Windows `x64`/`arm64`、macOS `universal2`、Linux `x86_64`/`aarch64`（glibc および静的 `musl`）—— **フル版（`gpu-all`）**と内蔵 GPU バックエンドを含まない軽量 **`-lite`**（評価＋CPU `p2l_render`）アーカイブを用意
- **モバイル**：Android NDK（`arm64-v8a` / `armeabi-v7a` / `x86_64`）、iOS `P2lRuntime.xcframework`（`arm64` 実機＋`arm64`/`x86_64` ユニバーサルシミュレータ）
- **エンジン・Web**：Godot 4.3+ アドオン（デスクトップ＋Android、`default-features = false` 軽量ビルド）、Unity UPM（デスクトップ＋Android＋iOS）、Web/WASM

`.moc3` も扱う場合は `-cubism-host` 版を入手し、実行時に `p2l_set_cubism_core(...)`、`CUBISM_CORE_LIBRARY`、または `CUBISM_SDK_ROOT` でユーザー自身の公式 `Live2DCubismCore` を指定するだけでビルド不要です。

### 任意：ソースからビルド（独自構成または静的リンク時のみ）

`runtime/` を直接 `cargo build` する場合、**既定では `.moc3` Host 層はコンパイルされません**（既定フィーチャ `["host-allocator", "gpu-all"]`、リリースビルドは `strip = "symbols"`、`p2l_cubism_host_enabled() == false`、純粋 `.p2lrt` ランタイム）。細粒度 GPU バックエンド（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`）の削減やビルド時の静的リンクが必要な場合は feature を明示指定します：

```bash
# 既定：Host 層なし、6 種の GPU バックエンド有効（純粋 .p2lrt ランタイム、MIT）
cargo build --release --manifest-path runtime/Cargo.toml

# 軽量 -lite：評価＋CPU p2l_render のみ（または必要な gpu-* のみ追加）
cargo build --release --manifest-path runtime/Cargo.toml --no-default-features --features host-allocator
cargo build --release --manifest-path runtime/Cargo.toml --no-default-features --features host-allocator,cubism-host

# 方法 1：Host 層を有効化し、実行時にローカルの Live2DCubismCore を動的ロード
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-host

# 方法 2：Host 層を有効化し、ビルド時にローカルの Live2DCubismCore を直接リンク
./runtime/install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/runtime/.cubism-sdk" cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

Windows PowerShell の場合：

```powershell
.\runtime\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\runtime\.cubism-sdk"
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

- **エディター本体のソースビルドで Host 層を除外する場合**：`-Ppsd2live.cubismHost=false` を指定してください。

---

## サードパーティ形式およびコンポーネントに関する注意事項（Notice）

本プロジェクトは Live2D Inc. とは無関係の独立オープンソースソフトウェアであり、Live2D Cubism SDK ファイルを一切同梱・配布しません。Live2D Cubism SDK、Live2D Cubism Editor および関連商標は本プログラムが提供するものではなく、ユーザー自身が導入・利用するものです。ワークフローのいずれかの段階でこれらや専有形式（`.moc3` の読み込みや `Live2D Cubism Editor` での処理を含む）を利用する場合、ユーザーは適用される Live2D の EULA / SDK / 配布ライセンスを遵守し、一切の責任を自ら負うものとします。Live2D 要素を含まない純粋なオープンソース経路（`PSD → PSD2Live → .p2lrt`）には MIT（`p2lrt`）および GPL-3.0（本体）が適用されます。本記載は情報提供のみを目的としており、専門的な法的助言ではありません。

全文は [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) を参照してください。
