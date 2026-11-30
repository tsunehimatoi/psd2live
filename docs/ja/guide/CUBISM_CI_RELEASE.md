<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CUBISM_CI_RELEASE.md) · [English](../../en/guide/CUBISM_CI_RELEASE.md) · [한국어](../../ko/guide/CUBISM_CI_RELEASE.md) · **日本語**

# Cubism CI とリリースワークフロー

[ドキュメント目次](../README.md) · [Cubism Native プレビュー](CUBISM_SDK_SETUP.md)

このページでは、リポジトリ内の 2 つの GitHub Actions ワークフロー（SDK を含まない公開テストと、任意の Cubism プレビュー付きパッケージング）について説明します。Live2D のライセンスを代替するものではなく、プロプライエタリなコンポーネントの再配布を許諾するものでもありません。

## 2 つのワークフロー

| ワークフロー | ファイル | 役割 |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | `master`（および `main`）への `push` / `pull_request` 時に、Linux・Windows・macOS の x64 / arm64 で `./gradlew test`（x64 は加えて `pluginBuildTest`）を実行し、ネイティブランタイムをビルドしてパッケージ済みランチャーとアルゴリズムワーカーを検証します（macOS は DMG をビルドして検証）。Cubism SDK はダウンロードせず、`PSD2LIVE_INCLUDE_CUBISM` も設定しません。 |
| **Release Cubism** | `.github/workflows/release-cubism.yml` | 手動 `workflow_dispatch` または `v*` タグのプッシュ時に、Windows・Linux・macOS の x64 と ARM64 向けパッケージを作成し、必要に応じて GitHub Release を作成します。Windows x64 と Linux はプライベートソースから SDK を取得してプレビューブリッジをビルドします。Windows ARM64 と macOS は組み込みプレビューを使用します。 |

## 公開リポジトリと SDK 漏洩防止（必読）

**公開リポジトリでは、GitHub Release の添付ファイルは既定ですべての人に公開されます。** `CubismSdkForNative-*.zip` をこの公開アプリリポジトリの Release に添付しないでください。

ワークフローはプライベートソースから SDK を取得してプレビューブリッジをビルドし、公開 Release にはアプリインストーラー・ポータブルパッケージ・チェックサムファイルのみをアップロードします。SDK ソースは次の手順で設定してください。

1. **プライベートの兄弟リポジトリ** に SDK zip を置き、プレリリース / タグ（例：`internal-sdk/cubism-5-r.5`）を付けます。既定の添付ファイル名は `CubismSdkForNative-5-r.5.zip` です。
2. このリポジトリの変数 `CUBISM_SDK_SOURCE_REPO` にそのプライベートリポジトリ（`owner/name`）を設定します。
3. シークレット `SDK_FETCH_TOKEN` に、そのプライベートリポジトリの Release を読み取れる PAT（または fine-grained token）を設定します。未設定の場合は `GITHUB_TOKEN` にフォールバックしますが、通常は別のプライベートリポジトリを読み取れません。

代替手段として、他のプライベートストレージに zip を置き、ワークフローの取得処理を変更することもできます（現行実装は `gh release download` を使用）。

## 変数とシークレット

| 名称 | 種別 | 既定値 | 説明 |
| --- | --- | --- | --- |
| `CUBISM_SDK_SOURCE_REPO` | Repository variable | 現在のリポジトリ `github.repository` | SDK Release を置いたリポジトリ。**公開アプリリポジトリでは必ずプライベートリポジトリへ変更してください。** |
| `CUBISM_SDK_RELEASE_TAG` | Repository variable | `internal-sdk/cubism-5-r.5` | プライベート SDK Release / タグ名 |
| `CUBISM_SDK_ASSET_NAME` | Repository variable | `CubismSdkForNative-5-r.5.zip` | 添付ファイル名 |
| `SDK_FETCH_TOKEN` | Secret | （空の場合は `GITHUB_TOKEN`） | プライベート SDK リポジトリ取得用トークン |

## Environment 保護

ジョブ `build-windows`、`build-linux`、`release` は GitHub Environment **`release-cubism`** を使用します。リポジトリの Settings → Environments でこの環境を作成し、必須レビュアーやデプロイブランチ制限を設定して、任意のコラボレーターが SDK 入りパッケージを直接ビルドできないようにしてください。

## バージョンのリリース手順

リリース前に `release-cubism` 環境、SDK ソース、アクセストークンを設定しておきます。以下では対象バージョン番号を `<version>`（例：`3.9.0`）と表記します。

1. **先にバージョン番号を上げる**。`build.gradle.kts` の `version` を更新します（インストーラーと `psd2live/version.properties` がこの値を使用します）。あわせて 4 言語の `Messages*.properties` にある `cli.usage` のバージョン番号と、4 言語の `src/main/resources/whatsnew/<言語>.md` の最新バージョンも更新します（`VersionConsistencyTest` が整合性を検証します）。`docs/zh/CHANGELOG.md` に本バージョンの項目を追加し、`.github/release-notes.md` を更新します（中国語を先頭に、英語を折りたたみの `<details><summary>English</summary>` 内に記載）。リリース時に `.github/scripts/release_notes.py` が添付ファイルからダウンロード欄を生成します。これらをコミットしてプッシュします。
2. Actions → **Release Cubism** → **Run workflow** を開き、`version` に `<version>`（`v` なし）を入力します。
3. 必要に応じて `create_github_release` を選択します（既定でオン。オフの場合はビルド成果物のみ生成）。プレリリース版の場合は `prerelease` にチェックを入れます（最新リリースとしてはマークされません）。
4. `release-cubism` 環境に必須レビュアーが設定されている場合は承認します。すべてのプラットフォームのビルド完了を待ちます。
5. リリース作成を有効にすると、タグ `v<version>` の GitHub Release が作成または更新されます。公開種別は `prerelease` で決まり、添付ファイルは次のとおりです。
   - `PSD2Live-<version>-windows-x64-setup.exe`、`PSD2Live-<version>-windows-x64-portable.zip`
   - 上記 2 つの ffmpeg 同梱版：`PSD2Live-<version>-windows-x64-setup-ffmpeg.exe`、`PSD2Live-<version>-windows-x64-portable-ffmpeg.zip`
   - `PSD2Live-<version>-windows-arm64-setup.exe`、`PSD2Live-<version>-windows-arm64-portable.zip`：Windows ARM64 版。Cubism なし（Live2D が同プラットフォーム向け Cubism Core を提供していないため）、ffmpeg 版なし
   - `PSD2Live-<version>-linux-x64.deb`、`PSD2Live-<version>-linux-arm64.deb`、および同内容の `PSD2Live-<version>-linux-x64.tar.gz`、`PSD2Live-<version>-linux-arm64.tar.gz`
   - `PSD2Live-<version>-macos-x86_64.dmg`、`PSD2Live-<version>-macos-arm64.dmg`、および `SHA256SUMS.txt`

   3.4.0 以前のバージョンでは旧命名規則（`PSD2Live-<version>.exe`、`-windows-x86_64-portable.zip`、`-linux-amd64.deb` など）を使用していました。

タグ `v<version>` を直接プッシュしても同じワークフローが起動します。フルビルドマトリックスの重複実行を避けるため、どちらか一方のみを使ってください。

既存の正式 Release について Cubism 入りパッケージのみ再ビルドしたい場合は、`workflow_dispatch` で元のバージョン番号を入力し `refresh_cubism` をオンにします。そのバージョンのリリースノートを用意したうえで実行すると、元タグから Windows x64 と Linux パッケージを再ビルドして添付ファイルとチェックサムを更新します（Windows ARM64 と macOS は既存添付ファイルを維持）。

## 成果物とプラットフォーム制限

- Linux プレビューには X11/GLX（XWayland / `xvfb-run` を含む）が必要です。純粋な Wayland や musl/Alpine には対応していません。詳細は [CUBISM_SDK_SETUP](CUBISM_SDK_SETUP.md) を参照してください。
- ARM64 パッケージは実機テスト未実施です。添付ファイルに ARM64 パッケージが含まれる場合、`release_notes.py` がダウンロード欄にこの制限を明記します。Linux ARM64 ビルドで使用する Cubism Core は SDK の実験版です。
- v1 では不安定な GUI スモークテストを行わず、Linux 側は `.deb` が存在して空でないことを基準とします。
- Windows パッケージは 2 回ビルドします。2 回目は `-Ppsd2live.ffmpegDir=<ディレクトリ>` を付けて、固定バージョンの Gyan.dev ffmpeg essentials ビルド（GPLv3。ダウンロード後に SHA-256 検証および動画・アニメ画像書き出し用エンコーダー確認を実施）を `LICENSE.txt`・`README.txt` とともにアプリの `resources/ffmpeg/` へ同梱します。ffmpeg を更新するときはワークフロー内の `FFMPEG_URL` と `FFMPEG_SHA256` を同時に更新してください。Linux パッケージには ffmpeg を同梱しません。
- **Windows インストーラー**：`packageExe` が Inno Setup 6（`packaging/windows/psd2live.iss`）を使ってアプリイメージから作成します。`ISCC.exe` は `-Ppsd2live.iscc`、環境変数 `ISCC`、既定インストール先の順に探索します。
  - 既定では全ユーザー向けインストールで、ダイアログまたは `/CURRENTUSER` で現在ユーザーのみインストールも可能です。アップグレード時は `app/` と `runtime/` を上書きし、インストール先内のユーザーファイルは保持します。ffmpeg あり / なしのパッケージは同じ AppId を共有し相互に上書き可能です。
  - 旧 3.1.x 以前の MSI インストールを検出した場合はディレクトリを自動移行して旧 MSI をサイレントアンインストールします。アンインストール時にユーザーデータも削除するか選択でき（`--clear-user-data` を呼び出し、コマンドラインでは `/CLEARUSERDATA=1`）、インストール・アンインストールログは `%TEMP%\Setup Log *.txt` に出力されます。
- Cubism プレビューブリッジを含むアプリパッケージはライセンスの許諾範囲内で配布してください。SDK 圧縮ファイル・ヘッダー・ライブラリ・サンプルはプライベートビルドのみに使用します。

## ライセンスに関する注意

リポジトリ内のブリッジコードは GPL です。Live2D Cubism Core / Framework / シェーダーは Live2D 社のプロプライエタリソフトウェアであり、各自で入手してライセンスを遵守する必要があります。詳細は [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) を参照してください。

[ローカル SDK 設定](CUBISM_SDK_SETUP.md) · [native スクリプト](../../../native/README.md)
