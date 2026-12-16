<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/EXTERNAL_SDK_SETUP.md) · [English](../../en/guide/EXTERNAL_SDK_SETUP.md) · [한국어](../../ko/guide/EXTERNAL_SDK_SETUP.md) · **日本語**

# 外部 `.moc3` ランタイム設定と `p2lrt` Host ビルド

[ドキュメント目次](../../README.md) · [CI とリリース](CI_RELEASE.md)

PSD2Live デスクトップアプリ本体、公式配布パッケージ、および同梱のビルド済み WebAssembly ランタイム（`p2l_runtime.wasm`）には、**クリーンルーム実装の MIT Host 層が既定で組み込まれています**（公式 SDK ファイルは一切同梱されません）。そのため**一般ユーザーはコンパイラの導入や再ビルドを一切行う必要がなく**、公式サイトから入手した SDK の ZIP を選ぶだけで 1:1 比較プレビューを即座に有効化できます。

一方、開発者が自作アプリへの組み込みのために **`p2lrt` 単体（`runtime/` の `cargo build`）を手動ビルドする場合は、既定では Host 層を含みません**（`.p2lrt` のみ対応）。`.moc3` 互換が必要な場合に `--features cubism-host` を明示指定して有効化します。

---

## 1. デスクトップエディターでのワンクリック導入（ビルド不要）

1. Live2D 公式サイトから [**Cubism SDK for Native**](https://www.live2d.com/download/cubism-sdk/download-native/)（例：`CubismSdkForNative-5-r.5.zip`、手動解凍不要）をダウンロードします。
2. PSD2Live 内でいずれかの方法で導入します：
   - **設定画面から導入**：**設定 → グラフィックス → Live2D Cubism SDK** で **ZIP / フォルダを導入…** をクリックし、ダウンロードした `.zip`（または展開フォルダ / `Live2DCubismCore` 共有ライブラリ）を選択。
   - **プレビューキャンバスから直接導入**：**プレビュー** モードで左ツールバーの **`C`**（または左下のステータスピルメニューの **Cubism SDK**）をクリックし、`.zip` またはフォルダを選択すると即座に有効化され 1:1 比較プレビューへ切り替わります。
   - **CLI から導入**：
     ```bash
     psd2live cubism install ~/Downloads/CubismSdkForNative-5-r.5.zip
     psd2live cubism status
     psd2live cubism remove
     ```
   - **環境変数での参照**：`P2L_CUBISM_CORE` / `CUBISM_CORE_LIBRARY`（共有ライブラリへのパス）または `CUBISM_SDK_ROOT` / `CUBISM_SDK_PATH`（展開済み SDK ルート）を指定。

**Cubism SDK** 比較プレビュー時は、`p2lrt` の Host 層がローカルの `Live2DCubismCore` を駆動して書き出し済み `.moc3` + `.model3.json` バンドル（書き出し PNG の乗算済みアルファ Mipmap、MSAA/SSAA、`.motion3.json`、`EyeBlink`、`Look`、`Breath`、`.pose3.json`、`.exp3.json`、`.physics3.json`）を評価し、`p2lrt` と 1:1 で比較できます。

---

## 2. 開発者による `p2lrt` 単体手動ビルド（既定は Host なし・任意で有効化）

`runtime/` を直接 `cargo build` する場合、**既定では `.moc3` Host 層はコンパイルされません**（`p2l_cubism_host_enabled() == false`、純粋 `.p2lrt` ランタイム）。既存の `p2l_model_load` / `p2l_rig_load` / `p2l_model_load_file` / `p2l_rig_load_file` コードを変更せずに `.p2lrt` と `.moc3` / `.model3.json` / `.zip` を自動判別して読み込む場合は、`--features cubism-host` または `--features cubism-sdk` を指定します：

```bash
# 手動ビルド既定：Host 層を含まない純粋 .p2lrt ランタイム
cargo build --release --manifest-path runtime/Cargo.toml

# Host 層を有効化（方法 1：実行時にユーザーの Live2DCubismCore を動的ロード）
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-host

# Host 層を有効化（方法 2：ビルド時にローカルの Live2DCubismCore を直接リンク）
./runtime/install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/runtime/.cubism-sdk" cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

Windows PowerShell の場合：

```powershell
.\runtime\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\runtime\.cubism-sdk"
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

- **Web プレイヤー（`p2l_runtime.wasm` + `p2l.js`）**：PSD2Live が同梱・書き出しするビルド済み `p2l_runtime.wasm` は既定で `cubism-host` を有効化しています（`.p2lrt` は外部スクリプト不要でそのまま再生でき、Web 開発者が公式 `live2dcubismcore.min.js` を読み込ませた場合は `P2LPlayer` から `.moc3` / `.zip` も直接再生可能です）。
- **エディター本体の手動ビルド時に Host 層を除外する場合**：`-Ppsd2live.cubismHost=false` を指定すると Host 層を含めずにビルドできます。

---

## サードパーティ形式およびコンポーネントに関する注意事項（Notice）

本プロジェクトは独立したオープンソースツールであり、Live2D Inc. といかなる提携・協賛・許諾関係もありません。本リポジトリおよび配布パッケージには、Live2D Cubism SDK のバイナリ、ヘッダー、その他の専有コンポーネントは一切含まれず、再配布も行いません。

本プロジェクトはいかなるサードパーティ製ソフトウェアや商用配布ライセンスを代替するものでもありません。ご自身で公式ランタイムライブラリを読み込む場合、または `.moc3` などの関連形式を使用する場合は、必ず公式経路からコンポーネントを入手し、Live2D Inc. の適用される許諾契約および著作権規定に準拠してご利用・配布してください。

例：
- `PSD → PSD2Live → .p2lrt`（`p2lrt` ランタイムは MIT ライセンス）
- `PSD → PSD2Live → .moc3`（関連する EULA が適用）
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt`（関連する EULA が適用）

詳細は [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) を参照してください。
