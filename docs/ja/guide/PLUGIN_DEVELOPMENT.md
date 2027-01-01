# アルゴリズムプラグイン開発とホットリロードガイド

**プラグイン開発者**と **AI コーディングエージェント**向けに、ランタイム選定、多言語開発、ホットリロード反復、パッケージ化、信頼モデルを解説します。

> 既存プラグインの導入・利用方法は [アルゴリズムプラグイン](ALGORITHM_PLUGINS.md)、プロトコル仕様は [アルゴリズムプラグインプロトコル](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) を参照してください。

---

## 1. ランタイムモードの選択

| ランタイムモード（`runtimeMode`） | 主な言語 / 用途 | 隔離と性能 | v3 自動埋め込み（≤10 MB） | 推奨シーン |
| --- | --- | --- | --- | --- |
| **`jvm-inprocess-v1`** | Kotlin / Java 幾何・数値アルゴリズム | ホスト内子優先 `URLClassLoader` + Windows Shadow Copy（ファイルロック回避） | 可 | 低遅延・`:algorithm-api` / `:format-model` の直接活用 |
| **`wasm-inprocess-v1`** | Rust / C / C++ / AssemblyScript の `.wasm` | 純 JVM Chicory インタープリタでメモリ実行（ホストインポート・ファイルロックなし） | 可 | クロスプラットフォーム配布・高隔離の軽量アルゴリズム |
| **`external-service-v1`** | Python / PyTorch / ONNX / GPU 推論 | 独立子プロセス隔離（クラッシュや VRAM OOM がホストに影響しない） | 不可（通常 `external-only`） | 重量級 AI 推論や独立 Python/ネイティブ環境 |
| **従来型外部ワーカー**（省略または `jvm-worker`） | Rust / Python / C / C++ / C# / Kotlin プロセス | 常駐子プロセスプール（`protocol: 2` バイナリフレーム / `protocol: 1` NDJSON） | サイズ依存 | `extensions/plugin-sdk/` を使った多言語プロトタイプ |

---

## 2. 開発フロー：雛形生成からパッケージ化まで

### 2.1 ホスト契約と SDK の確認

MCP `plugin_dev(op=contract)` で以下を取得できます：

- `host_api_version`、対応 `protocol`（`1..2`）、`context_version`（`1..2`）；
- ローカル JDK 25+ / Gradle 検出結果；
- ホスト SDK JAR 展開先（`~/.psd2live/extensions/plugin-sdk/<host_api_version>/`、`-Dpsd2live.sdkDir` / `PSD2LIVE_SDK_DIR` で上書き可）；
- 対応 `targets`、`components`、`config_schema_keywords`、`ui_field_types`、`minimal_example`。

### 2.2 パターン A：Kotlin マネージドビルド（`managed_build`）

1. **雛形生成**：`plugin_dev(op=scaffold)` で空ディレクトリに独立 Gradle プロジェクトを生成（`plugin-meta.json`、`PluginWorker.kt`、`workerJar`、`pluginPackage` タスク）。
   > 注：既定雛形は外部 JVM ワーカー（`protocol: 1`、`worker.jar`）向けです。`jvm-inprocess-v1` にする場合は `InProcessModifierModule` を実装し、`plugin.json` に `runtimeMode: "jvm-inprocess-v1"` と `entrypointClass` を宣言します。
2. **開発ソース登録**：`plugin_dev(op=register, mode="managed_build", profile_id="custom-plugin")` で決定的な `source_id` を `~/.psd2live/dev-sources.json` に保存。
3. **ビルド**：`plugin_dev(op=build)`（非同期ジョブ）で `pluginPackage --no-daemon` を実行し、SHA-256 検証後に `CANDIDATE` アーティファクト（`art_<digest>`）を封印。

### 2.3 パターン B：多言語ビルド済みパッケージ（`built_package`：Rust / Python / WASM / C / C++ / C#）

1. **SDK とサンプル**：[`extensions/plugin-sdk/`](../../../extensions/plugin-sdk/README.md)（Python / Rust SDK と `pack.py`）、[`extensions/examples/`](../../../extensions/examples/README.md)（6 言語サンプルとテストハーネス）、`extensions/native-core/`（Rust マルチアルゴリズム実装）。
2. **パッケージ化**：`python extensions/plugin-sdk/pack.py <dir>` で SHA-256 マップ付き `plugin.json` と `.zip` を生成。
3. **ローカルプロトコル検証**：`python extensions/examples/test_fade.py -- <cmd>` でフレームとコマンド出力を確認。
4. **開発ソース登録**：`plugin_dev(op=register, mode="built_package", path="<dir-or-zip>")` で以下のホットリロード循環に組み込み。

---

## 3. ホットリロードとライブ反復

PSD2Live は**バックグラウンドのファイル監視を行いません**。すべてのリロードは明示コマンド駆動であり、ビルドの原子性・履歴アンドゥ・失敗時ロールバックを保証します。

```mermaid
flowchart LR
    A["ソース編集"] --> B["plugin_dev(op=build)<br/>CANDIDATE 封印"]
    B --> C["modifier(op=code_plan)<br/>能力/依存/Schema 検証<br/>plan_token 発行 (5分)"]
    C --> D["modifier(op=code_apply)<br/>executionGeneration 増加<br/>単一履歴ノードで切替"]
    D --> E["view_render で検証"]
    E -->|戻す| F["Ctrl+Z / history_checkout<br/>旧版へ無損失復帰"]
    E -->|再調整| A
```

### 3.1 MCP 4 ステップ・ホットリロード循環

1. **新アーティファクト構築**：`plugin_dev(op=build, source_id="...")`
   - 不変の `artifact_id`（`CANDIDATE`、24 時間保持）を生成。失敗時は構造化診断と `~/.psd2live/dev-logs/<sourceId>-<ts>.log` を返却。
2. **切替計画作成**：`modifier(op=code_plan, artifact_id="...", instance_ids=[...])`
   - `appliedCapabilities` プレフィックス、依存閉包、型/バージョン/ターゲット、`configSchema` を検証し、HMAC-SHA256 署名済み `plan_token`（5 分有効）を返却。
3. **アトミック適用**：`modifier(op=code_apply, state="...", plan_token="...", request_id="...")`
   - `executionGeneration` をインクリメントし、1 つの CAS 履歴ノードで `modifier_rebind` とリプレイを実行。成功すると `CANDIDATE` から永続 **`ADOPTED`** へ昇格。
4. **検証またはロールバック**：`view_render` で確認し、必要なら `history_checkout` で戻すかステップ 1 から反復。

### 3.2 GUI ライブ更新フロー

- **開発アーティファクト追加**：**モディファイアスタック → プリセットを追加 → カスタム拡張** から選択。
- **コード更新**：モディファイアカードの **コードを更新…** で開発ソースを選択し（同 `pluginId` の全インスタンス一括更新も可）、**ビルドして適用** を実行。
- **管理**：**設定 → アルゴリズムプラグイン** で開発ソースの **関連付け解除** や `candidate` / `adopted` アーティファクトを確認。

### 3.3 ロックと残留プロセスを防ぐ内部仕組み

- **`jvm-inprocess-v1`**：ロード前に JAR と `libs/*.jar` を一時ディレクトリへ Shadow Copy し Windows ファイルロックを回避。参照カウント＋遅延クローズで安全にアンロード。
- **`wasm-inprocess-v1`**：`.wasm` をメモリへ一括読み込みし不変 `WasmModule` として実行（ファイルロックなし）。
- **`external-service-v1` / 外部ワーカー**：`(storeRoot, protocol, command, files, dependencies, executionGeneration, extraEnvironment)` でプールをキー管理し、更新時は新プロセスを起動して旧セッションを非同期退役。

---

## 4. 配布・信頼モデル・テスト

1. **配布用 `.zip` 出力**：`plugin_dev(op=export, ...)` または `python extensions/plugin-sdk/pack.py <dir>`。
2. **導入前検査**：`plugin_inspect` でコード実行なしにマニフェスト・SHA-256・依存/競合を検査。
3. **信頼と v3 埋め込み**：ローカル開発ビルドは `DEV_LOCAL`（他環境へ渡すと `UNTRUSTED`）。≤10 MB の非組み込みプラグインは v3 工程へ自動埋め込みされ、受取側は **マテリアライズドモード** で安全に開いた後、明示的に **信頼して有効化** を選択します。
4. **リポジトリ受け入れテスト**：`./gradlew test pluginBuildTest`。

---

関連：[アルゴリズムプラグイン](ALGORITHM_PLUGINS.md) · [アルゴリズムプラグインプロトコル](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP オーサリング](../agent/MCP_AUTHORING.md) · [`extensions/plugin-sdk/README.md`](../../../extensions/plugin-sdk/README.md)
