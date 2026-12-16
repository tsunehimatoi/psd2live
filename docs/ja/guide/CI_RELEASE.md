<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CI_RELEASE.md) · [English](../../en/guide/CI_RELEASE.md) · [한국어](../../ko/guide/CI_RELEASE.md) · **日本語**

# CI とリリースワークフロー

[ドキュメント目次](../../README.md) · [外部ランタイムと Host 設定](EXTERNAL_SDK_SETUP.md)

本ページでは、継続的インテグレーション（CI）テストとマルチプラットフォーム配布パッケージの作成手順を説明します。配布パッケージおよびビルド済みランタイムはクリーンルーム MIT Host 層を既定で有効化しており、サードパーティ製の専有バイナリは一切同梱しません。

## ワークフロー概要

| ワークフロー | ファイル | 役割 |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | `master`（および `main`）への `push` / `pull_request` 時に、Linux・Windows・macOS の x64 / arm64 で `./gradlew test`（x64 は `pluginBuildTest` も実行）を実行し、`runtime/` の単体既定ビルド（純粋 `.p2lrt`）と Host 層ビルドの双方およびパッケージのスモークテストを検証します。 |
| **Release** | `.github/workflows/release.yml` | 手動 `workflow_dispatch` または `v*` タグのプッシュ時に、Windows・Linux・macOS の x64 / ARM64 パッケージをビルドして GitHub Release を作成します。 |
| **Runtime Prebuilt** | `.github/workflows/runtime-prebuilt.yml` | Rust ツールチェーン未導入のソースビルド向けに、Linux x86_64 / aarch64 の `p2l_runtime` 共有ライブラリをソースハッシュ付きで公開します。 |

## リリース手順

以下では `<version>` を対象バージョン番号（例：`3.15.0`）とします。

1. **バージョンの更新**：`build.gradle.kts` の `version` を更新し、4 言語の `Messages*.properties` 内の `cli.usage` および `src/main/resources/whatsnew/<言語>.md` の最新項目を同期します（`VersionConsistencyTest` で自動検証）。`docs/ja/CHANGELOG.md` と `.github/release-notes.md` を更新してコミット・プッシュします。
2. Actions → **Release** → **Run workflow** を開いて `version` に `<version>`（`v` なし）を入力するか、タグ `v<version>` をプッシュします。
3. 完了後、以下の配布物と `SHA256SUMS.txt` がアップロードされます：
   - `PSD2Live-<version>-windows-x64-setup.exe`、`PSD2Live-<version>-windows-x64-portable.zip`
   - `PSD2Live-<version>-windows-x64-setup-ffmpeg.exe`、`PSD2Live-<version>-windows-x64-portable-ffmpeg.zip`
   - `PSD2Live-<version>-windows-arm64-setup.exe`、`PSD2Live-<version>-windows-arm64-portable.zip`
   - `PSD2Live-<version>-linux-x64.deb`、`PSD2Live-<version>-linux-arm64.deb`、`PSD2Live-<version>-linux-x64.tar.gz`、`PSD2Live-<version>-linux-arm64.tar.gz`
   - `PSD2Live-<version>-macos-x86_64.dmg`、`PSD2Live-<version>-macos-arm64.dmg`

サードパーティ製コンポーネントおよびライセンスに関する注意事項は [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) を参照してください。
