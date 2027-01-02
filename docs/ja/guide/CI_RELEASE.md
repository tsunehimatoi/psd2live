<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CI_RELEASE.md) · [English](../../en/guide/CI_RELEASE.md) · [한국어](../../ko/guide/CI_RELEASE.md) · **日本語**

# CI とリリースワークフロー

[ドキュメント目次](../../README.md) · [外部ランタイムと Host 設定](EXTERNAL_SDK_SETUP.md)

本ページでは、リポジトリの継続的インテグレーション（CI）テスト、ドキュメント検証、およびマルチプラットフォーム配布パッケージのビルド手順を説明します。デスクトップ配布パッケージおよびビルド済みランタイムはオープンソースのクリーンルーム Host 層を既定で有効化しており、サードパーティ製の専有バイナリは一切同梱しません。

## ワークフロー概要

| ワークフロー | ファイル | 役割 |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | 通常の `push` / `pull_request` で 4 プラットフォームマトリックス（Windows x64、Xvfb OpenGL および Vulkan Lavapipe を含む Linux x64 / ARM64、Metal API Validation と描画・契約検証を行う macOS ARM64）、`runtime/` の `--no-default-features` 削減スモーク検査（Windows では各 GPU バックエンド単独でも検査し、Direct3D シェーダーが事前コンパイルされることを確認。Linux では Windows ターゲット向けに 2 つの Direct3D バックエンドもそれぞれ単独で検査）、`native/desktop-host` テスト、`pluginBuildTest`、MIT `p2l-runtime` 純粋性・コンプライアンス配布監査（専有 SDK やデスクトップ専用フック・成果物を拒否。ドキュメントのみおよび `chore(release)` / `chore(sync)` コミットは自動スキップ）を実行。週次スケジュールまたは手動 `workflow_dispatch`（`full_matrix: true`）で完全な 6 プラットフォームマトリックス（Windows ARM64、macOS ARM64/Intel の DMG パッケージング、ランチャー／ワーカーのスモーク検査を含む）へ拡張します。 |
| **Docs Check** | `.github/workflows/docs-check.yml` | ドキュメントや README の変更時に、中・英・日・韓 4 言語のドキュメント篇目整合性とローカル相対リンク（リンク先の見出しを含む）の有効性を検証します（`.github/scripts/check_docs.py`）。 |
| **Release** | `.github/workflows/release.yml` | 手動 `workflow_dispatch` または `v*` タグのプッシュ時に、Windows・Linux・macOS のデスクトップ配布パッケージ、ヘッドレスポータブル版、およびクロスプラットフォーム用ヘッドレス Fat JAR をビルドし（ヘッドレス配布物に Cubism SDK バイナリや `psd2live_desktop_host` が混入していないことを監査）、GitHub Release と `SHA256SUMS.txt` を公開します。 |
| **Runtime Prebuilt** | `.github/workflows/runtime-prebuilt.yml` | Rust ツールチェーン未導入のソースビルド向けに、Windows / Linux / macOS（`x86_64`・`aarch64`）全 6 ターゲットの純粋な `p2l_runtime`（`--features cubism-host`）および `psd2live_desktop_host` 共有ライブラリをソースファイルハッシュ検証付きで公開します。 |
| **Sync runtime distribution** | `.github/workflows/runtime-sync.yml` | `runtime-v*` タグのプッシュまたは手動トリガー時に、`runtime/`・`p2l.js`・多言語バインディングを監査・パッケージ化し、独立した MIT リポジトリ `p2l-runtime` へ同期リリースします。純 `.p2lrt` 版と `-cubism-host` 版の双方でフル版（`gpu-all`）および軽量 `-lite` デスクトップ C/C++ SDK（Windows x64/arm64、macOS universal2、Linux glibc・静的 `musl` x86_64/aarch64）、Android NDK、iOS ユニバーサル XCFramework、Web/WASM、軽量 Godot 4（`default-features = false`、デスクトップ＋Android）、Unity UPM のビルド済み成果物を公開します。 |

## リリース手順

以下では `<version>` を対象バージョン番号（例：`4.1.3`）とします。

1. **バージョンの更新**：`build.gradle.kts` の `version` を更新し、4 言語の `Messages*.properties` 内の `cli.usage` バージョン番号および `src/main/resources/whatsnew/<言語>.md` の最新項目を同期します（`VersionConsistencyTest` で自動検証）。4 言語の `CHANGELOG.md` と `.github/release-notes.md` を更新してコミット・プッシュします。
2. Actions → **Release** → **Run workflow** を開いて `version` に `<version>`（`v` なし）を入力するか、タグ `v<version>` をプッシュします。
3. 完了後、以下の配布物と `SHA256SUMS.txt` がアップロードされます：
   - **Windows**：`PSD2Live-<version>-windows-{x64,arm64}-setup.exe`、`PSD2Live-<version>-windows-{x64,arm64}-portable.zip`、`PSD2Live-<version>-windows-{x64,arm64}-headless.zip`
   - **Linux**：`PSD2Live-<version>-linux-{x64,arm64}.deb`、`PSD2Live-<version>-linux-{x64,arm64}.tar.gz`、`PSD2Live-<version>-linux-{x64,arm64}-headless.tar.gz`
   - **macOS**：`PSD2Live-<version>-macos-{x86_64,arm64}.dmg`、`PSD2Live-<version>-macos-{x86_64,arm64}-headless.tar.gz`
   - **クロスプラットフォーム用ヘッドレス版**：`PSD2Live-<version>-headless.jar`

サードパーティ製コンポーネント、セキュリティ、署名に関する注意事項は [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) および [SECURITY.md](../../../.github/SECURITY.md) を参照してください。
