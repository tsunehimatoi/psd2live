<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CUBISM_SDK_SETUP.md) · [English](../../en/guide/CUBISM_SDK_SETUP.md) · [한국어](../../ko/guide/CUBISM_SDK_SETUP.md) · **日本語**

# 任意の Cubism Native プレビュー

[ドキュメント目次](../README.md) · [CI とリリース](CUBISM_CI_RELEASE.md)

組み込みレンダリングと基本書き出しに公式 SDK は不要です。このページでは、公式ランタイムでの描画と物理を確認するためのネイティブプレビューブリッジのみを設定します。エディターの全機能や全ピクセルとの完全一致を保証するものではありません。

## 準備

### Windows x64
- CMake 3.16+
- Visual Studio 2022 C++ / MSVC 143
- ローカルの Cubism 5 SDK for Native（5-r.5 ディレクトリ構成）
- 必要ファイル：`Core/lib/windows/x86_64/143/Live2DCubismCore_MT.lib`

### Linux x86_64 / arm64
- 対応プラットフォーム：X11/GLX を備えた Linux x86_64 および arm64（XWayland、`xvfb-run` を含む）。arm64 は SDK 同梱の実験版 Cubism Core を使用
- 非対応：XWayland なしの純粋な Wayland、musl ベースの Alpine など
- CMake 3.16+
- C++14 対応の GCC または Clang
- OpenGL / GLX 開発パッケージ（Debian/Ubuntu 例：`libgl1-mesa-dev` と `libglx-dev` または `libglx-mesa-dev`；Fedora：`mesa-libGL-devel`）
- X11 開発ライブラリ（`libx11-dev` / `libX11-devel`）
- 実行時に有効な X11 `DISPLAY`（デスクトップセッション、またはヘッドレス環境では `xvfb-run`）
- ローカルの Cubism 5 SDK for Native（5-r.5 ディレクトリ構成）
- 必要ファイル：`Core/lib/linux/x86_64/libLive2DCubismCore.a`（arm64 は `Core/lib/experimental/linux/arm64/libLive2DCubismCore.a`）

## ビルドと配置

### Windows

```powershell
$env:CUBISM_SDK_ROOT = "D:\path\to\CubismSdkForNative-5-r.5"
.\native\build_live2d_renderer.bat -Clean -Deploy
```

リポジトリルートで実行します。`-Deploy` は DLL とシェーダーを以下の gitignored ディレクトリにコピーし、`-Clean` は古いビルドキャッシュを削除して再ビルドします。

```text
src/main/resources/cubism/windows-x86_64/
├── live2d_renderer.dll
└── FrameworkShaders/
```

### Linux

```bash
export CUBISM_SDK_ROOT=/path/to/CubismSdkForNative-5-r.5
./native/build_live2d_renderer.sh --clean --deploy
```

リポジトリルートで実行します。`--deploy` は共有ライブラリとシェーダーを以下の gitignored ディレクトリにコピーし、`--clean` は古いビルドキャッシュを削除して再ビルドします。

```text
src/main/resources/cubism/linux-x86_64/   （arm64 は linux-arm64/）
├── liblive2d_renderer.so
└── FrameworkShaders/
```

## 確認

アプリを起動してモデルを開き、プレビューのレンダラー状態とログを確認します。ネイティブリソースが見つからないか読み込めない場合、プレビューは PSD2Live ランタイム（p2lrt）に切り替わり、ログに Cubism が利用できない理由が記録されます（ランタイムライブラリも使えない場合のみ編集キャンバスの描画へフォールバックします）。画面が表示されただけで SDK が有効になったと判断せず、ログの具体的なエラー有無を確認してください。

## その他のパスとトラブルシューティング

リポジトリの `cubism/windows-x86_64/`（または `cubism/linux-x86_64/`）に配置するか、`CUBISM_SDK_PATH`、`LIVE2D_SDK_PATH`、JVM プロパティ `psd2live.cubism.path` で配置ディレクトリを指定することもできます。これらは実行時パスであり、ビルド用の `CUBISM_SDK_ROOT` は SDK ソースルートディレクトリです。

ネイティブライブラリと `FrameworkShaders` は必ず対になる組み合わせを使用してください。

### Windows
`VCRUNTIME` / `MSVCP` が不足している場合は、誤って `/MD` でビルドしていないか確認してください。現行スクリプトは `/MT` と静的 Core を使用します。`dumpbin /DEPENDENTS` で確認できます。

### Linux
`ldd liblive2d_renderer.so` で依存ライブラリを確認します。想定されるシステムライブラリは `libGL.so`、`libGLX.so`（または Mesa GLX）、`libX11.so`、`libpthread.so`、`libdl.so` です。

オフスクリーンプレビューは GLX コンテキストを作成するため、有効な X11 `DISPLAY` が必要です。GUI のない環境では Xvfb をインストールし、`xvfb-run -a ./gradlew run`（または `xvfb-run -a java -jar …`）のように実行してください。`DISPLAY` がないとネイティブ初期化に失敗し、PSD2Live ランタイムへ切り替わります（ランタイムも使えない場合は編集キャンバス描画へフォールバック）。

環境変数を変更した後は、アプリを起動するプロセスを再起動してください。

リポジトリはオープンソースのブリッジコードのみを提供し、公式 Core・Framework・シェーダーは含みません。SDK は各自で入手しライセンスを遵守してください。このページはライセンス許諾ではありません。

自動ビルドと Cubism 入りリリースフローについては [CUBISM_CI_RELEASE](CUBISM_CI_RELEASE.md) を参照してください（公開リポジトリの公開 Release に SDK zip を添付しないでください）。

[Native build](../../../native/live2d_renderer/README.md) · [ビルドスクリプト](../../../native/) · [Third-party notices](../../../THIRD_PARTY_NOTICES.md)
