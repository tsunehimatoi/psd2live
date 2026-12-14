<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [English](../../en/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [한국어](../../ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · **日本語**

# アルゴリズムプラグインプロトコルと契約

[ドキュメント目次](../README.md) · [アルゴリズムプラグインガイド](../guide/ALGORITHM_PLUGINS.md) · [プロジェクト形式 v3](PROJECT_FORMAT.md) · [中立リグ IR と書き出しターゲット](EXPORT_TARGETS.md)

本仕様は、PSD2Live の統一 3 モードプラグインランタイム、凍結ホスト ABI、マニフェスト・ワーカー通信プロトコル、パッケージングと共有リソースプール方針、および SHA-256 信頼検証契約を定義します。

---

## 1. 統一 3 モードプラグインランタイム

プラグインは `plugin.json` の `runtimeMode` で実行モードを宣言し、ホストが統一境界のもとでスケジューリングと検証を行います。

| ランタイムモード | 主な用途 | 分離・ロード機構 |
| --- | --- | --- |
| `jvm-inprocess-v1` | 公式組み込みパッケージおよび軽量 JVM/Kotlin プラグイン | **薄型 JAR + Shadow Copy ホットプラグ + `libs/*.jar` 分離**：`(id, version, digest)` ごとに一時ディレクトリへシャドーコピー（Windows のファイルロックを回避し、再起動なしのホットアンロード・差し替えを実現）し、子優先 `URLClassLoader` で固有依存を分離ロード。凍結ホスト ABI パッケージのみ親優先委譲し、プロセス内ゼロ IPC でメモリ参照渡し |
| `wasm-inprocess-v1` | クロス言語サンドボックスプラグイン（Rust / C / C++ / Zig 等を `.wasm` へコンパイル） | **純 JVM WebAssembly サンドボックス（Chicory）**：ネイティブライブラリ不要、ホストファイルシステム・ネットワークインポートなし。`.wasm` はヒープへ一括ロードされディスクロックなし。必須エクスポートは `memory`、`psd2live_alloc(i32) -> i32`、`psd2live_execute(i32, i32) -> i64`（上位 32bit ポインタ・下位 32bit 長さ）、任意で `psd2live_dealloc(i32, i32)` |
| `external-service-v1` | 重型 AI・Python・ONNX・GPU 推論プラグイン | **独立子プロセス / サービス分離**：ネイティブクラッシュ、Python 例外、GPU OOM を該当インスタンス内に閉じ込め、ホスト JVM を落とさない。起動前に共有プールを SHA-256 検証付きで解決し、`PSD2LIVE_EXTERNAL_ARTIFACTS`、`PSD2LIVE_MODELS_DIR`、`PSD2LIVE_RUNTIMES_DIR` を注入 |

従来のワーカープロセス（`jvm-worker` および `runtimeMode` 未指定の外部プロセスプラグイン）も常駐ワーカープールで継続サポートされます。

### モジュール境界

- **MIT 契約層**：`:algorithm-api` は `:format-model` と `kotlinx-serialization-json` のみに依存し、アプリ本体・Compose・プロジェクト・履歴に依存しません。`:algorithm-worker` は独立常駐 JVM ワーカーのエントリーポイントを提供します。
- **組み込みアルゴリズムモジュール**：`binding`（共有ランタイム）、`physics`、`motion`、`swing`、`simulation`、`geometry`、`shadow` を網羅します。各モジュールは `:format-model` 経由で IR を共有し、`:targets:cubism` やプロプライエタリ Cubism SDK に依存しません。

---

## 2. 凍結 `SourceArtwork` ABI v1

ホストは読み取り専用の純データビュー `source_artwork/1`（コンテキストキー `source_artwork_v1`、`abiVersion = 1`）を通じてソースレイヤー情報を公開します。

- **内部型の厳格隔離**：ホスト内部の解析・分類クラスはプラグイン境界を越えません。
- **純データスナップショット**：`SourceArtworkViewV1` はキャンバス幅・高さおよび `SourceLayerSnapshotV1` 一覧（`layerId`、`name`、ピクセル座標系の `SourceLayerBoundsV1`、`semanticTags`、`parentId`、`opacity`、`visible`、`anchorX`、`anchorY`）を保持します。
- **追加専用進化**：`abiVersion == 1` の間は既存フィールド名・型・意味を凍結し、将来は既定値付き任意フィールドの追加のみ許可します。

---

## 3. プラグインマニフェスト（`plugin.json`）

パッケージルートに `plugin.json` が必須です。

- **識別子とモード**：`protocol`（`1` または `2`）、`id`、`version`（SemVer）、`name`、任意 `runtimeMode`（`jvm-inprocess-v1` / `wasm-inprocess-v1` / `external-service-v1`）、`entrypointClass`（`jvm-inprocess-v1` で必須、`InProcessModifierModule` 実装クラス）、`libs`（`jvm-inprocess-v1` 用の任意追加 JAR）、`wasmModule`（複数 `.wasm` を含む場合に指定）。
- **埋め込みと外部アーティファクト**：任意 `embedPolicy`（`auto`（既定、10 MB 以下で自動埋め込み）、`embed`、重型プラグイン用の `external-only`）および `externalArtifacts`（`artifactId`、`sha256`、`sourceRef`、`sizeBytes`、`kind`）。
- **起動コマンド（`commands`）**：外部プロセス向けにプラットフォームキー（`windows-x86_64`、`linux-x86_64`、`macos-aarch64` 等）または汎用 `jvm` / `python` の引数配列を宣言し、`$JAVA`・`$PYTHON` ホストインタプリタトークンに対応、シェルを介さず直接実行します。
- **ファイル完全性（`files`）**：全ペイロードの相対パスと SHA-256。パストラバーサル、シンボリックリンク、未記載ファイルは拒否されます。
- **アルゴリズム宣言（`algorithms`）**：
  - `type` は `<パッケージID>/` で開始。任意で `aliases` と整数 `version`。
  - `targets`、`requires`、`provides`、`exclusiveFamily`。
  - `reads`、`writes`、`composableKinds`（`mesh`、`deformer`、`parameter`、`part`、`hierarchy`、`relations`、`glue`、`physics`、`motion`、`textures`、`canvas`、`authoring`、`hit_areas`、`rest_pose`、`advanced`、`*`）。
  - `configSchema`、`defaults`、任意 `contextVersion`（`2` で明示的な上流ケイパビリティスナップショットを受信）、`parameters`、`derivedOutputs`。
- **パッケージ関係**：任意 `dependencies`、`conflicts`（`minimum` / `maximum` / `exact` の SemVer 範囲）。

---

## 4. パッケージング方針とグローバル共有リソースプール

- **軽量埋め込み（マニフェスト `auto` / `embed`、v3 アーカイブ方針 `embed-if-lightweight` に対応）**：10 MB 以下の非組み込みプラグインは v3 保存時に `plugins/<sha256>.p2lplugin` へ重複排除格納され、必要時のみ遅延読み込みし、GC で未参照ブロブを整理します（[プロジェクト形式 v3](PROJECT_FORMAT.md#軽量埋め込みプラグインと外部専用重型プラグイン)）。
- **外部専用重型プラグイン（`external-only`）**：AI 重み、ONNX モデル、Python/CUDA 環境は `.psd2live` に同梱せず、宣言的 `externalArtifacts` のみ記録します。
- **グローバル共有プール**：
  - `~/.psd2live/models/`：AI モデル・重み・チェックポイント；
  - `~/.psd2live/runtimes/`：Python 環境・CUDA/ROCm・ONNX ランタイム（`kind` が `runtime`/`python`/`venv`/`conda`/`cuda`/`rocm`/`ort-runtime`）。
  - すべてサイズと SHA-256 で厳格検証し、欠損・不一致時は起動を拒否してマテリアライズ済みフォールバックを維持します。
- **マテリアライズ済みフォールバック**：外部専用プラグインやローカル資源が未導入でも、保存済みマテリアライズ出力によりプレビュー・他部位編集・書き出しが正常に動作します。再実行が必要な時だけローカル導入を求めます。

---

## 5. 信頼レジストリと未信頼プラグイン確認

ホストはオフライン優先の SHA-256 検証済み信頼レジストリを備え、5 段階の信頼状態を管理します。

| 状態 | 意味 | 実行可否 | プロジェクト共有時に検証済みを維持 |
| --- | --- | --- | --- |
| `VERIFIED_OFFICIAL` | 公式組み込み・公式検証済みリスト掲載プラグイン | 可 | はい |
| `VERIFIED_COMMUNITY` | コミュニティ検証済みリスト掲載プラグイン | 可 | はい |
| `USER_TRUSTED` | ユーザーが本機で SHA-256 指定信頼したプラグイン（`~/.psd2live/trusted-plugins.json`） | 可 | いいえ（本機限定） |
| `DEV_LOCAL` | ローカル開発モードで登録したソースディレクトリ | 可 | いいえ（他機では未信頼） |
| `UNTRUSTED` | 検証済みリスト・ローカル信頼ストアのいずれにも未登録 | 不可（マテリアライズのみ） | いいえ |

- **オフライン優先 + 署名付き差分更新**：同梱の `verified-plugins.json` を基準とし、Ed25519 署名検証済みの差分マニフェストオーバーレイを読み込めます。
- **未信頼埋め込みプラグイン確認フロー**：未信頼の埋め込みプラグインを含む v3 プロジェクトを開く際、ホストは**埋め込みコードを一切実行せず**、マテリアライズ済みモードで安全に開いた上で ID・バージョン・SHA-256 を提示します。ユーザーは **マテリアライズ済みのまま維持** または SHA-256 単位で **信頼して有効化** を選択できます。

---

## 6. ワーカー通信プロトコルとコマンド契約

常駐ワーカー（`external-service-v1` および従来外部プロセス）はコマンドとパッケージダイジェストごとにプールされます。標準出力はプロトコル専用とし、ログは標準エラーへ出力します。

- **`protocol: 1`（NDJSON + リソースディレクトリ）**：1 リクエスト/レスポンス 1 行の UTF-8 JSON。バイナリは `PSD2LIVE_PLUGIN_RESOURCES` に保存し `{"sha256": "...", "bytes": N}` で参照。
- **`protocol: 2`（バイナリフレーミング、一時ファイル不要）**：ホストが `PSD2LIVE_PLUGIN_PROTOCOL=2` を設定。`[u32le headerLen][UTF-8 JSON header][u32le blobCount]([u32le keyLen][UTF-8 key][u32le dataLen][bytes])*` 形式で、`{"inline": "<key>", "bytes": N}` によりインライン参照。
- **排他的レスポンス**：`commands`、`objects`（単一 64 MiB / 合計 512 MiB）、`changes`（`model_changes_v1`/`v2`）、`error` のいずれか 1 つを返します。
- **`wasm-inprocess-v1`（Chicory JSON ペイロード）**：リクエスト JSON は `protocol`、`runtimeMode`、`type`、`version`、`instance`、`config`、`targets`、`parameters`、`declared_parameters`、`meshes`、`context` を含み、レスポンスは `{"commands": [...]}` または `{"error": "..."}`（リクエスト・レスポンス各 16 MiB 上限）。
- **多言語共通コマンド**：`structure`、`set`/`copy`/`delete`/`parameter_keys`、`mesh_opacity`/`mesh_positions`/`canvas_geometry`/`canvas_topology`/`canvas_create_warp`/`canvas_create_rotation`/`warp`、`canvas_create_glue`/`canvas_glue_edit`/`path_put`/`path_delete`、`vertex_group_put`/`vertex_group_delete`、`physics`/`motion`。非共有の新規オブジェクトは決定論的 ID `modifier:<インスタンスID>:<ローカル名UTF-8 16進>`（またはマニフェスト承認済み `derivedOutputs`）を使用します。

---

## 7. JVM 契約進化インターフェース（`:algorithm-api`）

| インターフェース / 契約 | ケイパビリティ | 主な責務 |
| --- | --- | --- |
| `InProcessModifierModule` | `jvm-inprocess-v1` | プロセス内 JVM プラグインのエントリーポイント（Kotlin `object` シングルトンまたは引数なしコンストラクタ）。`entrypointClass` で宣言 |
| `ModifierAlgorithmPlugin` | 基本 | 読み取り専用 `RigIR`、`RigModifierInstance`、`checkpoint` を受け取り、入力を破壊せず候補 `RigIR` を返す |
| `ContextualModifierAlgorithmPlugin` | `author_context_v1` | 不変 `ModifierAlgorithmContext` を受け取る（`values` 上限 1 MiB、`resources` 単体 64 MiB・最大 10000 件・合計 512 MiB） |
| `ChangingModifierAlgorithmPlugin` | `model_changes_v1` | `ModifierModelChanges` を返す（追加/更新/削除/再利用と期待旧値、最大 10000 操作・単体 64 MiB） |
| `ModifierSourceInputs` | `source_layers/1` | ソースレイヤーメタデータ、非プリマルチプライ RGBA8 ピクセル、`to_model` アフィン行列を渡す |
| `SourceArtworkViewV1` | `source_artwork/1` | 凍結済み読み取り専用ソースアートワークメタデータ（`source_artwork_v1`） |
| `ReadingModifierAlgorithmPlugin` | `input_reads_v1` / `input_mesh_ids_v1` | `ModifierEvaluationInput` でオンデマンド読み込みし精密な `reads` 集合を記録してキャッシュ再利用 |
| 明示的上流ケイパビリティ | `contextVersion: 2` | `ModifierAlgorithmContext.upstream` で解決済み上流プロバイダ識別子・設定・パッケージ参照を渡す |
| 生成画像出力 | `model_changes_v2` | `ModifierModelChanges.rasters` で新規メッシュ・RGBA8・パスを提出しホストがアトラス配置（単体 64 MiB、バッチ 256 MiB） |

---

## 8. 分離・キャッシュ・障害セマンティクス

- **検証とコミット**：プラグイン結果をマージ後、ホストが構造・数値・書き込み範囲・出力 ID・競合・上書きを一括検証し、隔離候補と CAS トランザクションでコミットします。
- **障害分離**：未確定インスタンスの失敗または外部サービスのクラッシュ時は、そのインスタンスのみ結果を公開せず下流依存を一時停止し、無関係なインスタンスは評価を継続します。無効リクエスト・キャンセル・確定契約破壊はコミット全体を拒否します。
- **キャッシュ境界**：カタログスナップショット、依存解決、読み取り集合キャッシュはすべて内容ダイジェストと実測読み取り値で検証され、アンインストール・無効化・信頼取り消しをすり抜けません。
