<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [English](../../en/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [한국어](../../ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · **日本語**

# アルゴリズムプラグインプロトコルと契約

[ドキュメント目次](../README.md) · [アルゴリズムプラグインガイド](../guide/ALGORITHM_PLUGINS.md) · [中立リグ IR と書き出し先](EXPORT_TARGETS.md)

本仕様では、PSD2Live アルゴリズムプラグインのモジュール境界、マニフェスト形式、ワーカープロセス通信プロトコル、および JVM 契約を定義します。

---

## 1. モジュール境界と組み込みパッケージ構成

- **MIT 契約層**：`:algorithm-api`（バージョン `1.10.0`）は `:format-model` と `kotlinx-serialization-json` のみに依存し、プロダクト本体モジュール、Umamo、Compose、プロジェクト、履歴には依存できません。`:algorithm-worker` は独立した常駐 JVM ワーカープロセスのエントリポイント `AlgorithmWorker.run(...)` を提供します。
- **組み込みアルゴリズムモジュール**：
  - 独立パッケージモジュール：`:algorithms:physics`、`:algorithms:motion`、`:algorithms:swing`、`:algorithms:simulation`、`:algorithms:geometry`（いずれも `:algorithms:<name>:pluginPackage` でビルド）および `:algorithms:shadow`（`:algorithms:shadow:pluginPackages`）。
  - 共有ランタイムバインディングモジュール：`:algorithms:binding` は `:algorithms:binding:pluginPackages` により、単一の共有 `shared/runtime.jar`（エントリ `ExpressionWorker`）と各バインディング種別の軽量 `<slug>/plugin.json` マニフェストを出力します。バインディングモディファイアは正規ファサード `version = 1` を使用します（`rig.scaffold` は `v1` と `v2` を保持）。
  - エンジンに依存する GPL モジュール（`:algorithms:binding`、`:algorithms:swing`、`:algorithms:simulation`）は `:umamo-ir-bridge` の `PuppetIr` 経由で IR を変換し、`:targets:cubism` やプロプライエタリな Cubism SDK には依存しません。
- **実行方式**：同梱パッケージの内容ダイジェストと完全一致する組み込みインスタンスはアプリプロセス内で直接評価されます。旧バージョンパッケージやサードパーティパッケージは常駐ワーカープロセスで評価されます。

---

## 2. プラグインマニフェスト（`plugin.json`）

パッケージルートには `plugin.json` が必須です。

- **識別とプロトコル**：`protocol`（`1` または `2`）、`id`、`version`（セマンティックバージョン）、`name`。
- **起動コマンド（`commands`）**：プラットフォームキー（`windows-x86_64`、`linux-x86_64`、`macos-arm64` など）または共通 `jvm`（例：`["$JAVA", "-jar", "worker.jar"]`）ごとに引数配列を宣言します。シェルを経由せず直接実行されます。
- **ファイル整合性（`files`）**：すべてのペイロードの相対パスと SHA-256 を列挙します。ルート外への越境パス、シンボリックリンク、未記載ファイルは禁止です。
- **アルゴリズム宣言（`algorithms`）**：
  - `type` は `<パッケージ ID>/` で始める必要があります。互換性のある安定型名用の `aliases` と整数の `version` を付与できます。
  - `targets`、`requires`、`provides`（ケイパビリティ別名）、`exclusiveFamily`。
  - `reads`、`writes`、`composableKinds`：読み書きするコンポーネント範囲を宣言します（`mesh`、`deformer`、`parameter`、`part`、`hierarchy`、`relations`、`glue`、`physics`、`motion`、`textures`、`canvas`、`authoring`、`hit_areas`、`rest_pose`、`advanced`、または `*`）。
  - `configSchema` と `defaults`。
  - 任意 `contextVersion`（既定 `1`、`2` にすると明示的な上流ケイパビリティスナップショットを受け取ります）。
  - 任意 `parameters`：共有標準パラメータの `id/name/min/max/default` を宣言します（上流の同名定義と互換である必要があります）。
  - 任意 `derivedOutputs`：決定的な派生オブジェクト命名規則（`kind`、`localName`、`prefix`、`suffixes`、`numbered`）を宣言します。ホストは正規プレフィックスと `_2.._10000` の連番サフィックスのみ受理します。
- **パッケージ間関係**：任意の `dependencies` と `conflicts`（`minimum`、`maximum`、`exact` のセマンティックバージョン範囲に対応）。

---

## 3. ワーカープロセス通信プロトコル

ホストはコマンドとパッケージダイジェスト単位で常駐ワーカープロセスをプールします。同一プロセスはリクエストを直列処理し、タイムアウトや異常時は再生成します。実行中のリクエストをキャンセルするとプロセスを終了し、部分結果はコミットしません。標準出力はプロトコル転送専用とし、ログは標準エラー出力へ書き出します。

### `protocol: 1`（NDJSON + リソースディレクトリ）

- 各リクエストとレスポンスは 1 行の UTF-8 JSON です。
- バイナリペイロードは内容アドレス指定ファイルとして `PSD2LIVE_PLUGIN_RESOURCES` ディレクトリに保存され、`{"sha256": "...", "bytes": N}` 形式で参照します。

### `protocol: 2`（バイナリフレーミング、一時ファイル不要）

- ネイティブバイナリや高性能プラグイン向けです。ホストは起動時に `PSD2LIVE_PLUGIN_PROTOCOL=2` を設定します。
- フレーム形式は `[u32le headerLen][UTF-8 JSON header][u32le blobCount]([u32le keyLen][UTF-8 key][u32le dataLen][bytes])*` です。
- バイナリ参照はインラインキー `{"inline": "<key>", "bytes": N}` となり、ディスク書き出しと重複ハッシュ計算を避けられます。

### リクエストとレスポンス構造

- **リクエスト**：`protocol`、`id`、`method`、`type`、`version`、`instance`（および JVM 向けの完全な `invocation`）、`config`、`targets`、`capabilities`、読み書き範囲でトリミングしたモデル差分インデックス（`reset`/`changed`/`removed`/`mesh_order`/`deformer_order`）、任意のポータブルビュー（`meshes`/`parameters`、リトルエンディアン `f32le` バッファ）、および任意の `context` を含みます。
- **レスポンス**：`protocol` と `id` をエコーし、次の 4 つのうちいずれか 1 つ（排他）を返します。
  1. `commands`：宣言的編集コマンド配列。
  2. `objects`：増分オブジェクト差分（`changed`/`removed`/`mesh_order`/`deformer_order`、単一リソース上限 64 MiB、合計 512 MiB）。
  3. `changes`：構造化モデル変更（`model_changes_v1` または `model_changes_v2` のネゴシエーションが必要）。
  4. `error`：構造化エラー情報。

---

## 4. コマンドプロトコル（多言語共通）

外部ワーカープロセスは隔離された候補コマンドを返します（ドキュメント、履歴、UI を直接変更しません）。ホストが実際の書き込み範囲と不変条件を検証します。

| カテゴリ | コマンド | 主な書き込み範囲 |
| --- | --- | --- |
| 構造とパラメータ | `structure` | `parameter` / `hierarchy` / `relations` / `mesh` / `deformer` / `part` |
| キーフォームとチャンネル | `set` / `copy` / `delete` / `parameter_keys` | `mesh` / `deformer` / `parameter` / `glue` |
| メッシュとデフォーマ | `mesh_opacity` / `mesh_positions` / `canvas_geometry` / `canvas_topology` / `canvas_create_warp` / `canvas_create_rotation` / `warp` | `mesh` / `deformer` / `hierarchy` / `authoring` |
| Glue とパス | `canvas_create_glue` / `canvas_glue_edit` / `path_put` / `path_delete` | `glue` / `authoring` |
| 頂点ウェイトグループ | `vertex_group_put` / `vertex_group_delete` | `authoring` |
| 物理とモーション | `physics` / `motion` | `physics` / `motion` |

非共有の新規オブジェクトには決定的な ID `modifier:<インスタンス ID>:<ローカル名の UTF-8 16 進表記>`（またはマニフェストで承認された `derivedOutputs`）を使用します。

---

## 5. JVM 契約拡張インターフェース（`:algorithm-api`）

| インターフェース / 契約 | ケイパビリティ交渉 | 主な責務 |
| --- | --- | --- |
| `ModifierAlgorithmPlugin` | 基本 | 読み取り専用 `RigIR`、`RigModifierInstance`、キャンセル確認 `checkpoint` を受け取り、候補 `RigIR` を返す（入力配列の破壊的変更は禁止） |
| `ContextualModifierAlgorithmPlugin` | `author_context_v1` | 不変な `ModifierAlgorithmContext` を受け取る（`values` メタデータ上限 1 MiB、`resources` 単項目上限 64 MiB・最大 10000 項目・合計 512 MiB） |
| `ChangingModifierAlgorithmPlugin` | `model_changes_v1` | `ModifierModelChanges` を返す（追加/更新/削除/再利用と期待旧値を明示宣言、オブジェクト操作上限 10000・単一ペイロード上限 64 MiB） |
| `ModifierSourceInputs` | `source_layers/1` | キャプチャ済みソースレイヤーメタデータ、非プリマルチプライ RGBA8 ピクセル、`to_model` アフィン行列（ピクセル座標は Y 下向き）を受け渡す |
| `ReadingModifierAlgorithmPlugin` | `input_reads_v1` / `input_mesh_ids_v1` | `ModifierEvaluationInput` 経由でオブジェクトをオンデマンド読み取りし、正確な `reads` 集合を記録して細粒度キャッシュ再利用を実現（上限 10000 項目） |
| 明示的上流ケイパビリティ | `contextVersion: 2` | `ModifierAlgorithmContext.upstream` 経由で解決済みの上流プロバイダ識別子、設定、パッケージ参照を受け渡す |
| 生成画像出力 | `model_changes_v2` | `ModifierModelChanges.rasters`（`ModifierRasterOutput`）で新規メッシュ、RGBA8 ピクセル、パスを提出し、ホストがアトラスページを一括割り当て（単一リソース 64 MiB・バッチ合計 256 MiB、`mesh`/`part`/`hierarchy`/`textures`/`authoring` の書き込み宣言が必要） |

---

## 6. 隔離・キャッシュ・障害セマンティクス

- **検証とコミット**：ホストはプラグイン結果のマージ後に構造、数値、書き込み範囲、出力 ID、競合、上書きを一括検証します。すべての変更は隔離候補と CAS トランザクションでコミットされます。
- **障害の隔離**：未適用インスタンスの評価が失敗した場合、そのインスタンスのみ結果を公開せず下流依存を一時停止し、無関係なインスタンスは評価を継続します。無効なリクエスト、キャンセル、または適用済み内容を破壊する変更はコミット全体を拒否します。
- **キャッシュ境界**：プラグインカタログのスナップショット、依存解決、読み取り集合に基づく評価キャッシュはいずれも内容ダイジェストと実読み取り値で検証します。プラグインプロセスの終了・無効化・アンインストール時に可用性チェックを回避することはありません。
- **メトリクス境界**：アルゴリズム生成、ワーカープロセス通信、同期ベイクの所要時間は独立した指標であり、キャンバスの GPU リードバックやウィンドウ描画時間と単純合算できません。
