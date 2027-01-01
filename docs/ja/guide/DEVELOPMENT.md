<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/DEVELOPMENT.md) · [English](../../en/guide/DEVELOPMENT.md) · [한국어](../../ko/guide/DEVELOPMENT.md) · **日本語**

# 開発とコマンドライン

[ドキュメント目次](../README.md) · [操作リファレンス](USER_GUIDE.md) · [書き出しターゲット](../spec/EXPORT_TARGETS.md) · [外部ランタイムと Host 設定](EXTERNAL_SDK_SETUP.md)

このページは、ソースコードからの実行、コマンドライン（CLI）利用、または開発に参加する方向けです。リリース版にはランタイムが同梱されているため、通常のデスクトップ利用では読む必要はありません。

---

## 1. 環境準備

- **JDK 25**：Windows では **JetBrains Runtime（JBR）25** の使用を推奨します（最大化・スナップ・端ドラッグのリサイズなど標準ウィンドウ枠を保ちつつ独自タイトルバーを描画できるため）。他の JDK 25 でもビルド・テスト・実行は可能です。
  - Windows パッケージング（`createDistributable`、`packageExe`）は既定で JBR 25 SDK と Windows SDK の `mt.exe` を要求します。非 JBR でパッケージ化する場合は `-Ppsd2live.allowNonJbr=true` を付けてください。
  - macOS の `packageDmg` は Swift シェルでシステムウィンドウ枠を保持するため、Gradle を実行できる任意の JDK 25 でビルドできます。
- **Gradle**：リポジトリ同梱の Wrapper を使用します。Windows は `.\gradlew.bat`、Linux / macOS は `./gradlew` を実行してください（以下 `./gradlew` に統一）。
- **任意コンポーネント**：
  - **`.moc3` 比較プレビューと Host 層**：アプリ本体の Gradle ビルドは既定で Host 層を有効化します（導入手順は [外部ランタイムと Host 設定](EXTERNAL_SDK_SETUP.md)）。`runtime/` 単体の `cargo build` は既定で Host 層を含みません。
  - **Rust ランタイム（`runtime/`）および独立デスクトップホスト（`native/desktop-host/`）**：要件を満たす `cargo` がインストールされていれば `p2l_runtime`（`buildRuntime`）とデスクトップ GUI 専用の `psd2live_desktop_host`（`buildDesktopHost`、Skiko ウィンドウ連携とゼロコピー GPU ベクターオーバーレイを担当し、ヘッドレス配布物や MIT `p2l-runtime` には一切含まれません）を自動ビルドします。Windows / Linux / macOS で `cargo` がない場合は既定で CI ビルド済みバイナリ（`runtime-prebuilt`）をソースハッシュ単位でダウンロードし SHA-256 検証します（`fetchPrebuiltRuntime` / `fetchPrebuiltDesktopHost`、`-Ppsd2live.prebuiltRuntime=false` で無効化）。オフラインや未検出時は組み込み評価器にフォールバックします。ネイティブコードの開発反復時は `-Ppsd2live.fastRuntime=true` で LTO を切って高速ビルドできます（配布用パッケージには使用しないでください）。

---

## 2. 実行とコマンドライン（CLI）

```bash
./gradlew run                                     # 引数なし：GUI を起動（Windows は tools/run-gui.bat も可）
./gradlew run --args="--help"                     # CLI ヘルプを表示
python tools/examples/fetch.py --case tml         # 固定サンプル素材をダウンロード
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
```

### PSD 直接書き出しオプション

既定値は [`Main.kt`](../../../src/main/kotlin/io/github/psd2live/Main.kt) を正とします（注：GUI の初期メッシュ間隔は `PipelineConfig` の `40`、CLI の既定は `64`）。

| オプション | 既定値 | 説明 |
| --- | --- | --- |
| `--input <path>` | 必須 | 入力のレイヤー付き PSD |
| `--output <path>` | PSD と同じディレクトリの `psd2live-output` | 書き出し先ディレクトリ |
| `--lang <zh\|en\|ja\|ko>` | システム言語 | 出力とログの言語 |
| `--atlas <size>` | `4096` | テクスチャアトラスサイズ |
| `--mesh-spacing <px>` | `64` | メッシュ間隔 |
| `--mesh-pixels` | オフ | 長辺 2048 px 正規化のドキュメント単位ではなく元ピクセル基準でメッシュ長を計算 |
| `--mesh-wrap <単位>` | `0` | ラップトポロジー幅。この値より狭い輪郭の隙間を閉じる |
| `--head-strength <value>` | `1.0` | 頭部の変形強度 |
| `--body-strength <value>` | `1.0` | 身体の変形強度 |
| `--mesh-only` | オフ | メッシュのみ生成 |
| `--no-deformers` | オフ | デフォーマを生成しない |
| `--no-see-through` | オフ | 眉と目を前髪から透かさない（既定はどちらも透過） |
| `--no-see-through-eyes` | オフ | 目のみ前髪から透かさない（`--see-through-eyes` は互換維持） |
| `--see-through-opacity <0..1>` | `0.5` | 眉・目の前髪透過時の不透明度 |
| `--no-motions` / `--no-physics` | オフ | モーションまたは物理生成を無効化 |
| `--no-cmo3` / `--no-moc3` / `--no-json` | オフ | 対応する出力を無効化（3 つのうち最低 1 つは残すこと） |
| `--clear-user-data` | — | 単独使用：現在のユーザー設定・ワークスペース保存先・`~/.psd2live` を消去して終了（エディター起動中は終了コード 1） |

### サブコマンドとインストール版ランチャー

インストール版やヘッドレスポータブル版では統一コマンドライン入口 **`p2l`** を提供しています（専用のショートカット `p2l-desktop`・`p2l-cli`・`p2l-mcp` も同時登録され、旧名 `psd2live` も互換維持されます。ソースコードから実行する場合は `./gradlew run --args="<サブコマンド>"` を使用してください）。

- **バックグラウンドサービスと CLI 呼び出し（`server` / `call` / `help` / `companion`）**：
  ```bash
  p2l server start --daemon --idle-timeout 600   # バックグラウンドでヘッドレスインスタンスを起動（--companion でトレイ常駐コンパニオンモード対応）
  p2l server list                                # 起動中の GUI / コンパニオン / ヘッドレスインスタンスを一覧表示
  p2l call workspace_overview                    # コンテキストを自動補完して任意の公開操作を呼び出し
  p2l help search modifier                       # 操作契約と内蔵マニュアルをオフライン検索
  p2l companion --open ./model.psd2live          # デスクトップコンパニオンモードを起動（トレイ常駐 + オンデマンド表示）
  ```
- **マルチターゲット書き出し（`targets` / `export`）**：中立 IR を経由して `.psd2live` または PSD を書き出し、`<名前>.<ターゲット>.report.json` 損失レポートを出力します（終了コード：`0` 成功、`1` 失敗、`2` 引数エラー）。
  ```bash
  p2l targets
  p2l export model.psd2live --target gif --set clip=Nod --set size=512 --output out/gif
  ```
- **ヘッドレスアニメーション（`animation`）**：参照・録画・テンプレート適用・物理/リップシンクベイクを実行します（出力パスはすべて新規ファイル指定。使用例は [アニメーション制作とベイク](ANIMATION.md) を参照）。
  ```bash
  p2l animation --help
  p2l animation list model.psd2live
  p2l animation bake-physics model.psd2live Nod out.psd2live
  p2l animation bake-lip model.psd2live voice.wav out.psd2live
  ```
- **ヘッドレス MCP サービスとネイティブ Stdio ブリッジ（`mcp`）**：ウィンドウや Compose 状態を作成せず、Streamable HTTP またはネイティブ Stdio MCP エンドポイントを直接公開します（既定ストアは `~/psd2live-mcp` でデスクトップ版と分離。環境変数 `P2L_MCP_*` および旧 `PSD2LIVE_MCP_*` に対応）。
  ```bash
  p2l mcp [--port N] [--token T] [--store DIR] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all] [--strict-scope]
  p2l-mcp stdio [--instance ID | --project PATH] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]
  ```
- **外部コンポーネント管理（`cubism` / `ffmpeg`）**：ユーザー管理のローカル Cubism Core および FFmpeg をオンデマンドでインストール・確認・削除します（SHA-256 検証とミラーに対応）。
  ```bash
  p2l cubism status | install <ZIPまたはディレクトリ> | remove
  p2l ffmpeg status | download | install <パス> | remove
  ```

---

## 3. テストとパッケージング

```bash
./gradlew unitTest                                 # 高速ユニット・契約テスト（scenario と外部 worker/plugin を除く）
./gradlew integrationTest                          # シナリオおよび外部 worker/plugin 統合テスト
./gradlew test                                     # 日常の完全 JVM 回帰テスト
./gradlew test pluginBuildTest                     # 完全回帰 + 外部プラグインの実ビルド・ホットスワップ検証
./gradlew test --tests "io.github.psd2live.scenario.CatalogContractsTest"
./gradlew createDistributable                      # ランタイム付きアプリディレクトリを生成
./gradlew packageDistributionForCurrentOS          # 実行 OS 向けインストーラー（Win: Inno Setup exe / Linux: deb / macOS: dmg）
./gradlew packageDmg                               # macOS 専用：Swift シェル付き DMG（macOS 13+ 必要）
```

### パッケージングとランタイムのスモークチェック

- **同梱ワーカー確認**：アルゴリズムプラグインはパッケージ内の `java.home/bin/java` で独立 JVM を起動します。パッケージ後にシステム JDK なし環境や空白・非 ASCII パスでの起動を確認します。
  ```bash
  python3 packaging/smoke-test-workers.py build/compose/binaries/main/app/PSD2Live
  ```
- **Linux ランチャー確認**：Linux アプリイメージは長いクラスパス問題を避けるためマニフェスト `Class-Path` JAR を使用しています。JDK やパッケージ設定変更後に実行します。
  ```bash
  python3 packaging/linux/smoke-test.py build/compose/binaries/main/app/PSD2Live
  ```
- **独立ユーザーディレクトリで GUI 起動**（インストール済み環境のワークスペースや `~/.psd2live/preferences.json` に影響を与えない）：
  ```bash
  ./gradlew writeRunArgs
  "$JAVA_HOME/bin/java" "-Duser.home=$PWD/build/gui-check/home" "-Dpsd2live.prefs.dir=$PWD/build/gui-check/home/prefs" @build/run/jvm.args
  ```
- **Git プラグイン配布テスト**：ローカルに Git と `git daemon` が必要です。`PSD2LIVE_PLUGIN_GIT_TEST=1` を設定して `./gradlew test --tests '*ModifierPluginTest.gitTagsAndCommitsInstallPrebuiltPinnedPackages'` を実行します。
- **Host 層と細粒度 GPU バックエンド削減**：アプリ本体の Gradle ビルドとビルド済み WASM は既定で `cubism-host` を有効化します（`-Ppsd2live.cubismHost=false` で除外可）。`runtime/` 単体の手動 `cargo build` は既定フィーチャが `["host-allocator", "gpu-all"]`（`strip = "symbols"` 有効、Host 層なし）であり、`--no-default-features` と細粒度 `gpu-*` フィーチャ（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`）または `--features host-allocator`（`-lite`）で必要な機能だけを選べます（詳細は [外部ランタイムと Host 設定](EXTERNAL_SDK_SETUP.md)）。ネイティブ修正後は `cargo check --locked --manifest-path runtime/Cargo.toml --no-default-features` と `cargo test --locked --manifest-path native/desktop-host/Cargo.toml` で素早く検証できます。
- **外部サンプル素材**：[psd2live-examples](https://github.com/tsunehimatoi/psd2live-examples) と `tools/examples/fixtures.lock.json` でバージョンとハッシュを固定しています。`python tools/examples/fetch.py --case <id>`（または `--all`）で `examples/<id>/` にダウンロードできます。

---

## 4. 開発用検証ツール

`src/test/kotlin/io/github/psd2live/tools/` にある手動目視チェックおよび診断ツールは、`PSD2LIVE_TOOLS=1` 設定時のみコンパイル・実行され（日常の `./gradlew test` では自動スキップ）、出力はすべて `build/tools/` に書き出されます。

```bash
PSD2LIVE_TOOLS=1 PSD2LIVE_SAMPLE=tml ./gradlew test --tests "io.github.psd2live.tools.ExportGoldenTool"
```

| カテゴリ | 代表ツール | 用途 |
| --- | --- | --- |
| 書き出しとゴールデン比較 | `ExportGoldenTool`、`ExportGoldenComparisonTool`、`LayoutGoldenTool`、`SafetyGoldenTool`、`CubismCoreCheckTool` | リファクタリング前後の書き出しダイジェストのバイト単位比較、ジオメトリ安全分類、Cubism Core 整合性確認 |
| 描画と視覚比較 | `MotionSheetTool`、`RigReviewTool`、`FitDetectionTool`、`CubismParityTool`、`ShadowVisualTool`、`P2lrtShadowVisualTool`、`DeformerDeletionVisualTool`、`ArtPrimitiveV2VisualTool` | ポーズ一覧、モーション GIF、特徴点フィッティング重畳図、レンダリング比較画像の出力 |
| メッシュとスケルトン | `MeshTraceTool`、`StructureMeshTool`、`SkeletonAutoViewTool`、`SkeletonBakeDiffTool`、`ModelProfileTool`、`RigStudyTool` | 輪郭トレース、構造再配置、自動スケルトン、完成モデルプロファイルの確認 |
| シミュレーションとランタイム | `SimBakeSuite`、`DirectSimulationReviewTool`、`RuntimeConformanceTool`、`RuntimeSamplesTool`、`DragonBonesFidelityTool`、`WebPlayerCheckTool`、`GodotLayerSamplesTool` | シミュレーションおよび Rust / Web / Godot / DragonBones ランタイム整合性リファレンスデータの生成 |
| UI と E2E | `ExportDialogTool`、`ModalDialogTool`、`CanvasLookSheetTool`、`TextureWorkspaceTool`、`LayoutPanelsTool`、`LayoutWindowTool`、`LinuxWindowModesTool` | ダイアログ、テーマ外観、テクスチャ／素材ワークスペース、Linux ウィンドウモードの確認 |
| 性能診断 | `FirstCorrectFrameTool`、`WindowActivationTool`、`CanvasPerfTool`、`PreviewFpsTool`、`CommitPerfTool`、`ModifierPerfTool`、`OpenPerfTool`、`SavePerfTool`、`ExportPerfTool`、`TexturePerfTool` | 初回フレーム、キャンバス FPS、コミット・オープン・保存・書き出し各フェーズの計測 |
| 長尺 E2E シナリオ | `ExportTargetsScenario`、`GenerateAndRigScenario`、`PaintAndReplaceScenario`、`SplitThenRegenerateScenario`、`Cmo3ImportScenario`、`MotionScenario` | 合成キャラクターでのフルパイプラインおよびコールドリプレイ検証 |

主な環境変数：`PSD2LIVE_SAMPLE`（`tml`/`ds` または PSD パス）、`PSD2LIVE_GOLDEN_LABEL`（ゴールデンラベル）、`PSD2LIVE_TEST_CUBISM_CORE`（公式 Core 共有ライブラリパス）、`-Ppsd2live.testHeap=8g`（大規模モデル用にテストヒープを拡張）。

---

## 5. コード構成とコア不変条件

リポジトリはルートプロジェクトと 21 個の Gradle サブモジュールで構成されます（[`settings.gradle.kts`](../../../settings.gradle.kts) を参照）。

```text
psd2live/
├─ src/main/kotlin/io/github/psd2live/
│  ├─ document/          # 権威ピクセルプール・シーン状態・アトラス規約・値型（core/project/application/ui に非依存）
│  ├─ rig/               # リグモデル・キーフォーム・デフォーマデータ構造
│  ├─ codec/             # ソース画像およびフォーマットコーデック
│  ├─ core/              # 生成パイプライン・モディファイアスタック・プラグイン実行系・品質チェック
│  ├─ project/           # WorkspaceDocument・WorkspaceStore・.psd2live v3 アーカイブ
│  ├─ migration/         # 旧版 v1/v2/legacy プロジェクトの明示的一括変換境界
│  ├─ application/       # WorkspaceRuntime・ホスト・コマンド登録とスキーマ（ui/Compose に非依存）
│  ├─ history/           # ブランチ型 Merkle 取り消し / やり直し
│  ├─ agent/             # ローカル MCP サービスと公開操作
│  ├─ help/              # オフライン検索ヘルプとマニュアル索引
│  ├─ render/            # 編集キャンバスと p2lrt ネイティブ GPU レンダリング
│  ├─ ui/                # Compose Desktop UI・ViewModel・テーマ・ショートカット・対話型チュートリアル
│  ├─ i18n/              # 4 言語メッセージ読み込み（modules/app-core/src/main/resources/i18n/）
│  └─ util/              # 汎用ユーティリティ
├─ format-model/         # 中立リグ IR（MIT）
├─ format-compile/       # 書き出しコンパイル基盤と損失レポート（MIT）
├─ format-eval/          # ランタイム評価バインディング（MIT）
├─ algorithm-api/        # 独立 JVM アルゴリズム契約（MIT）
├─ algorithm-worker/     # 外部アルゴリズム常駐ワーカーホスト
├─ algorithms/           # 組み込みアルゴリズム（binding / geometry / motion / physics / shadow / simulation / swing）
├─ targets/              # 書き出しターゲット（cubism / raster / psd / spine / runtime / web / gltf / unity / dragonbones）
├─ extensions/plugin-sdk/           # Python / Rust プラグイン SDK とパッケージングスクリプト
├─ plugins/              # ネイティブプラグイン（native-core）
├─ runtime/              # 純粋 Rust ランタイム（p2l-runtime、MIT、細粒度 gpu-* 削減対応）、Web / Godot バインディング
├─ native/               # デスクトップ GUI 専用独立ホストクレート（native/desktop-host -> psd2live_desktop_host、ヘッドレス・MIT ランタイム除外）および任意参照ハーネス
└─ packaging/            # Windows / Linux / macOS パッケージングおよびスモークテストスクリプト
```

### コア不変条件

- **モジュールとレイヤー依存**：MIT モジュール（`format-*`、オープンな `targets:*`、`algorithm-api`）は GPL モジュールに依存できません。ルートプロジェクトのパッケージ境界は `LayerDependencyTest` で強制され、パイプラインや業務ロジックを Compose UI に書くことは禁止されています。
- **単一の信頼できる状態と明示的移行**：ピクセルは `AssetPool`、シーン／レイヤー／メッシュ／デフォーマ／リグは `SceneState`、アトラス配置は `AtlasSpec` に一元保持し、構造共有で Merkle 履歴へ保存します。旧形式は `migration/` 入口で一度だけ明示変換し、現行コードに二重コピーや旧リプレイ分岐を残しません（`SingleStateArchitectureContractTest` と `LayerDependencyTest` で強制）。GUI と MCP は同一の操作を共有します。詳細は [ドキュメント層](../spec/DOCUMENT_LAYER.md) を参照してください。
- **4 言語同期**：UI 文言は `Messages{,_zh_CN,_ja,_ko}.properties`（`CatalogContractsTest`）、アプリ内マニュアルは `manual/{zh,en,ja,ko}/`（`ManualTest`）、機能更新は `src/main/resources/whatsnew/<言語>.md`（`WhatsNewTest`）を同期します。
- **納品確認**：ランタイムモデルを書き出す際は `.model3.json` が参照するすべてのファイルを揃えて納品してください。`.psd2live.json` は診断レポート専用であり、継続編集には `.psd2live` プロジェクトを保存します。

### データフローと代表的な開発レシピ

```mermaid
flowchart LR
    Doc["WorkspaceDocument<br/>(AssetPool + SceneState + AtlasSpec + 設定)"] --> Eval["モディファイアスタックとシーン評価<br/>(Immediate-Mode 単一状態)"]
    Eval --> IR["RigIrCompiler -> RigIR"]
    IR --> Export["ExportTarget<br/>(Cubism / p2lrt / Web / Unity / 動画)"]
```

- **編集操作を追加**：`document/scene/` / `core/` に決定的な状態更新を実装 → `application/operations/WorkspaceAuthoringOperations.kt` に操作と厳格なスキーマを登録 → UI は `beginEditorGesture` / `beginEditorField` 経由で同一コマンドを実行 → アンドゥ・保存再オープンをテスト。
- **UI とショートカット追加**：`LocalToolColors` / `LocalToolTypography` / `PanelChrome` / `Compact*` を再利用し、ショートカットは `ui/state/prefs/ShortcutRegistry.kt` に一元登録、4 言語の `Messages*.properties` を更新。
- **ジェネレーター / 書き出しターゲット追加**：ジェネレーターは `core/DocumentGenerators.kt` と `GeneratedOverrides` に登録；書き出しターゲットは `:format-compile` の `ExportTarget` を実装（タイムスタンプやランダム ID 禁止）。
- **主な契約テスト**：`LayerDependencyTest`、`SingleStateArchitectureContractTest`、`CatalogContractsTest`、`ManualTest`、`ProjectFormatV3Test`、`P2lRuntimeValidationTest`、`pluginBuildTest`。

---

関連：[コントリビューションガイド](../../../.github/CONTRIBUTING.md) · [プラグイン開発とホットリロード](PLUGIN_DEVELOPMENT.md) · [外部ランタイムと Host 設定](EXTERNAL_SDK_SETUP.md) · [CI とリリース](CI_RELEASE.md) · [`build.gradle.kts`](../../../build.gradle.kts)
