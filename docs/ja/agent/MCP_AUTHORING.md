<!-- lang: zh en ko ja -->
> [中文](../../zh/agent/MCP_AUTHORING.md) · [English](../../en/agent/MCP_AUTHORING.md) · [한국어](../../ko/agent/MCP_AUTHORING.md) · **日本語**

# MCP の利用とインターフェース

[ドキュメント目次](../README.md) · [設計と受け入れ](AGENT_DESIGN.md) · [ロードマップ](../ROADMAP.md)

本ページでは PSD2Live ローカル MCP サーバーの接続方法、ツールセットの仕組み、共通契約、およびドメイン別の操作一覧を説明します。すべての操作は `domain_operation` 形式で命名されており、各フィールド定義・列挙値・出力契約は、実行時に **`workspace_list_operations`** と **`workspace_get_operation`** が返す JSON Schema を唯一の正とします。

---

## 1. 接続と設定

1. デスクトップアプリを起動し、ワークスペースを読み込むか新規作成します。
2. **設定 → MCP**（タイトルバー右側の歯車）を開き、ホストに合わせて設定をコピーします（Claude Code コマンド、Codex TOML、汎用 `mcpServers` JSON、ネイティブ Stdio コマンド）。「セットアッププロンプトをコピー」を使うと、Agent へ自動設定を指示する短いプロンプトを生成できます。
3. **Streamable HTTP**（`/mcp`）と Bearer トークンを優先して使用してください。非推奨の `/sse` エンドポイントは使用しません。
4. **Stdio のみ対応のホストおよびコマンドライン呼び出し**：
   - **ネイティブ Stdio ブリッジ（Python 依存なし、推奨）**：`p2l-mcp stdio` または `p2l mcp stdio [--instance ID | --project PATH] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]` で、起動中のデスクトップ / コンパニオン / ヘッドレスインスタンスを自動検出します。
   - **シェル優先 CLI スイート**：`p2l server start --daemon` でバックグラウンド常駐インスタンスを起動し、`p2l call <操作> [--body-json @ファイル | --stdin] [--out-dir ディレクトリ]` で `state` / `project_id` / `request_id` を自動補完しつつ PNG を保存できます。`p2l help <操作またはキーワード>` で契約とマニュアルをオフライン参照できます（旧コマンド `psd2live` も互換維持）。
   - **Python プロキシスクリプト**：`tools/mcp_proxy.py` も Python SDK（`from mcp_proxy import Client`）またはスクリプト呼び出しとして引き続き利用できます。環境変数 `P2L_MCP_ENDPOINT` / `P2L_MCP_TOKEN`（および旧 `PSD2LIVE_MCP_*`、未設定時は `~/.psd2live/preferences.json` を自動読み込み）を参照します。
5. 接続後、まず `workspace_overview` または `workspace_inspect` を呼び出して、実際のオブジェクト ID、パラメータ、現在の `project_id`、および不透明トークン `state` を取得します。
6. **デスクトップコンパニオンモード（メインウィンドウなし・オンデマンド表示）**：Agent 主導で作業しつつ、必要なときだけリアルタイムプレビューや単一の Dock モジュールをデスクトップにポップアウトしたい場合は、デスクトップ版をコンパニオンモードで起動します。
   - フォアグラウンド：`p2l companion` または `p2l server start --companion [--open <ファイル>]`
   - バックグラウンド常駐：`p2l server start --companion --daemon [--open <ファイル>]`
   - コンパニオンモードはフルエディタウィンドウを開かず、人間向けのスタート画面や導入ガイドをスキップしてシステムトレイに常駐します。Agent は `stage_*` で任意の Dock モジュール（`preview`、`parameters`、`physics`、`history`、`atlas` など）を独立ウィンドウとして開閉でき、ユーザーはいつでも「エディタを開く」からメインウィンドウへシームレスに展開できます。完全ヘッドレスの `p2l mcp` ではデスクトップウィンドウは利用できません（`workspace_capabilities` は `stage_windows: false` を返します）。

同じ設定パネルで有効 / 無効、ポート（`1024–65535`、既定 `23871`）、アクセストークン（`32–256` 文字の ASCII 英数字 / `-` / `_`）、ツール形態（`minimal` / `grouped` / `flat`）、機能範囲（`cubism` / `p2lrt` / `all`）、厳格スコープ制限（`strict_scope`）を変更できます。適用するとエンドポイントが再起動しますが、プロセス内のジョブとリクエスト重複排除記録は維持されます。接続済みホストは再接続が必要で、ポートやトークンを変更した場合はホスト側の設定も合わせて更新してください。

> [!NOTE]
> アクセストークンは現在のワークスペースを編集する権限を持つため、ローカルのホスト設定内にのみ保管してください。PSD2Live 自体は画像生成モデルを内蔵していません。新規アート素材はローカルファイル、内蔵ペイント、またはホスト側の画像生成器から用意します。

---

## 2. ツール形態と機能範囲（直交設定）

MCP エンドポイントでは「**ツール公開形態（Shape）**」と「**機能範囲（Scope）**」を 2 つの独立した軸に分離しています。**設定 → MCP**、CLI オプション（`--shape` / `--scope` / `--strict-scope`）、環境変数（`P2L_MCP_*` / `PSD2LIVE_MCP_*`）、またはセッション単位の HTTP ヘッダー（`X-P2L-Shape`、`X-P2L-Scope`、`X-P2L-Strict-Scope`。旧ヘッダー `X-PSD2Live-*` も互換維持）から必要に応じて上書きできます。

### ツール形態（`shape`）

形態は `tools/list` の組織粒度のみを決めます。引数検証と実行セマンティクスは 3 形態すべてで完全に同一です。

- **ミニマル形態（`minimal`）**：約 10 個のコア / メタツール（`workspace_overview`、`workspace_inspect`、`workspace_apply_edits`、`workspace_preview_edits`、`view`、`history`、およびオンデマンド探索用の `workspace_list_operations` / `workspace_get_operation` / `workspace_call`）のみを公開します。初期コンテキスト消費が最も小さく、コンテキストが厳しい環境や複数 MCP 共存時に適します。
- **グループ形態（`grouped`、旧名 `core` 互換、既定）**：コア直出し＋機能範囲で絞り込んだファミリー集約ツール＋`workspace_call` を組み合わせ、低いコールドスタートコストとコンテキスト容量を両立します。
  - **単体ツール**：`workspace_overview`、`workspace_inspect`、`workspace_list_operations`、`workspace_get_operation`、`workspace_apply_edits`、`workspace_preview_edits`、`rig_deform`、`keyform_apply`、およびインテントツール `author_axis`、`author_physics`、`author_compile`。
  - **ファミリーツール**：`view`、`parameter`、`motion`、`expression`、`hit_area`、`pose`、`skeleton`、`path`、`physics`、`simulation`、`swing`、`modifier`、`plugin_dev`、`source_paint`、`snapshot`、`history`、`project`、`job`、`stage` など。呼び出し形式は `{"op": "<サブ操作>", "request": {...}, "wait_ms": 20000}` で `<ファミリー>_<サブ操作>` に対応し、実行時は対象操作の厳密なスキーマで検証されます。
  - **汎用入口**：その他の操作は `workspace_call` 経由で `{"operation": "<操作ID>", "request": {...}, "wait_ms": 20000}` として呼び出します。
  - **自動コンテキスト補完と待機**：`minimal` と `grouped` 形態では `request_id` と `project_id` を省略可能です（現在読み込み中のプロジェクトを自動取得し、操作と正規化済み引数から `request_id` を導出。前回の同一引数呼び出しが失敗していた場合は新しい試行として自動実行。`state` は引き続き必須）。バックグラウンド操作は外側の `wait_ms`（`0–30000`、既定 `20000`）に対応し、時間内に完了すれば終端結果を直接返し、タイムアウト時はジョブハンドルを返します。
- **フラット形態（`flat`、旧名 `full` 互換）**：許可範囲内の公開操作をそれぞれ独立した同名ツールとして公開し、完全かつ厳密な入出力 `outputSchema` を付与します。`request_id` / `project_id` の自動導出は行わず、バックグラウンド操作は即座にジョブハンドルを返します。型厳格なスクリプトや操作ごとの静的契約が必要なクライアント向けです。

### 機能範囲（`scope`）と厳格ガード（`strict_scope`）

- **`cubism`**：プロジェクト基礎機能と Cubism 互換機能（`.cmo3` / `.moc3` / `model3` 等へ写像可能な機能）のみを含み、`p2lrt` 専用拡張やプラグイン開発ツールを非表示にします。
- **`p2lrt`**：`cubism` に加えて `p2lrt` ネイティブ拡張（動的サーフェス `surface_*`、深度タッチポリシー `touch_policy_*`、ロジックグラフ `logic_graph_*`、コリジョン `collider_*`、リアルタイムシミュレーション、影など）を開放します。
- **`all`（既定）**：アルゴリズムプラグインのホットリロード開発ツール（`plugin_*` / `plugin_dev_*`）を含む全機能を開放します。
- **厳格スコープ（`strict_scope`）**：有効にすると `tools/list` から範囲外ツールを隠すだけでなく、`workspace_call` や `workspace_apply_edits` でも範囲外呼び出しを `capability_disabled` で拒否し、純粋な Cubism 納品プロジェクトへのランタイム専用機能の誤書き込みを防ぎます。

---

## 3. 共通契約

### 3.1 リクエスト構造・コンテキスト・重複排除

- すべてのツール引数は `{"request": {...}}` でラップします（ファミリーツールと `workspace_call` は `{"op"/"operation": "...", "request": {...}}`）。外側・業務オブジェクトともに未知のフィールドは拒否されます。
- 成功時は `{"ok": true, "operation": "...", "data": {...}}`、失敗時は `{"ok": false, "operation": "...", "error": {"code": "...", "message": "...", ...}}` を返します。レンダリング画像やプレビュー画像は MCP の `ImageContent`（PNG）として結果に添付されます。
- すべての書き込み操作と、読み取り専用のバックグラウンドサンプリング（`physics_simulate`、`simulation_simulate`、`simulation_compare`、`view_sample_motion`、`atlas_render_page`）には `request_id` が必要です。ワークスペースに紐づく書き込み操作にはさらに `project_id` と `state` が必要です（コンパクトモードでは前 2 者を省略可）。
- `state` はロード世代と永続バージョンを含む不透明トークンであり、`history_node_id` で代用できません。ドキュメント書き込みが成功すると新しい `state` と `history_node_id` が返ります。論理的な変化がない場合は `applied: false` となり、履歴ノードは追加されません。
- **リクエスト重複排除**：同一プロジェクト内で同じ `request_id`・操作・引数・作成者によるリトライは元の結果をそのまま返します（バックグラウンドジョブは元のハンドルを返します）。プロセス内では直近 512 件を保持します。引数や意図を変えた場合は必ず新しい `request_id` を使ってください。
- **結果契約**：レジストリが実行および重複排除境界で業務結果を検証し、MCP 層がラッパー全体を検証します。サーバー実装と宣言が食い違った場合は `output_contract` を返します。このエラーは変更がロールバックされた証拠にはならないため、先に実際のプロジェクトまたはジョブ状態を確認してください。

### 3.2 バックグラウンドジョブ（`job_*`）

時間のかかる操作（読み込み / 開く / 保存 / 書き出し、再生成、モディファイア、物理 / シミュレーション / ベイク、ペイント、分割、プラグインビルドなど。メタデータに `job_backed: true` を付与）はアプリプロセス内で非同期実行されます。接続が切れて再接続してもジョブは中断されません（アプリ終了時は保持されません）。

- 開始時は `{"id": "job-...", "status": "...", "terminal": false, ...}` を返します。`job_wait`（`timeout_ms` `0–30000`）または `job_get` で終端状態と `data.result` を取得します。
- 状態遷移：
  - 非終端（`terminal: false`）：`queued`、`running`、`cancelling`（`result` / `error` は含まない）。
  - 終端（`terminal: true`）：`completed`（`job_result_schema` に準拠した `result` を含む）、`failed`（構造化 `error` を含み `result` なし）、`cancelled`（`result` / `error` なし）。
- **照会成功 ≠ 業務成功**：ジョブが失敗していても `job_get` / `job_wait` 自体は `ok: true` を返します。必ず `data.status` と `data.error` を確認してください。
- **コミット境界**：CAS コミット前のキャンセルや競合では元のワークスペースが維持されます。CAS 成功後に遅れて届いたキャンセルや UI 更新例外では、`completed` と実際のコミット結果が保持されます。

### 3.3 アトミック一括編集とドライラン

- **`workspace_apply_edits`**：単一の `state` 上で、`batchable: true` が付いたドキュメント操作を `1–128` 件順番に実行します。各要素の `request` には業務フィールドのみを記述します（`state` / `project_id` / `request_id` は繰り返しません）。後続項目は先行項目の候補モデル上で評価され、すべて成功した場合のみ CAS で **1 つ** の履歴ノードとしてコミットされます。1 件でも失敗またはキャンセルされると全体が無効になります。結果には `changed`（新規 / 変更オブジェクトの `kind:id` ハンドル）が返ります。
- **`workspace_preview_edits`**：`1–128` 件のジオメトリ編集操作を読み取り専用バックグラウンドでドライランします。本コミットと同一の候補再構築とジオメトリ安全性検査を行い、`dry_run: true`、`revision`、`candidate_revision`、`would_change`、`would_commit`、`changed`、`diagnostics` を返しますが、状態や履歴は一切更新しません。ワープ / 回転 / グルーを作成する場合は候補リビジョンを再現できるよう `id` を明示してください。
- **`workspace_preview_regeneration`**：再生成を伴うドキュメント操作（`settings_update`、`layer_classify`、`source_split_*`、`rig_update_generation`、`modifier_*` など。リソースレイヤー操作を除く）を読み取り専用バックグラウンドでドライランし、書き込み予定の確定ポイント `checkpoints`（マージ問題 `issues` を含む）と増減オブジェクトハンドル `added` / `removed` を返します。明示的モディファイアスタックのプロジェクトでは `modifiers` 候補レポートも返します。

### 3.4 ジオメトリ安全性検査と生成複製ルール

- **検査対象**：`rig_deform`、`keyform_apply`、`rig_edit_structure`、`object_edit_appearance`、`canvas_warp`、`canvas_rotation`、`canvas_glue`、`canvas_topology`、`canvas_deform_stroke`、`path_deform`、および `layer_place`（`parent_deformer_id` または `anchor_layer_id` 指定時）は、完全再構築後・CAS コミット前にジオメトリ安全性検査を受けます。一括編集時は最終候補のみを検査するため、途中ステップで一時的に退化しても後続ステップで修復できれば通ります。
- **ブロックと警告**：
  - 非有限座標、不正トポロジー、新規ゼロ面積退化（符号付き面積の絶対値 `< 1e-12` または面積比 `≤ 1e-6`）はコミットをブロックし、`geometry_unsafe` と `diagnostics.violations` を返します。
  - 新規の局所反転や、基準形状の `1%` 未満への局所潰れは `diagnostics.warnings` に記録され、既定ではコミットをブロックしません。
  - ブレンドシェイプの直積が `16384` を超える場合は決定的な分散サンプリングを行い、レポートの `scope` にサンプリング範囲を明記します。
  - オーサリングログの追記のみの場合は比較範囲を自動縮小（`coverage.mode = "scoped"`）し、構造変更やログ外変更では全量比較（`"full"`）へ戻ります。
- **生成複製と前髪透けウィンドウ**：前髪越し透け表示の複製（`<元ID>_SeeThrough`）はビルドごとに動的生成されるため、いずれのドキュメント操作でも参照フィールドで直接指定すると `generated_copy` で拒否されます（元オブジェクトを編集するか `seeThrough*` 設定を調整してください）。目が前髪に開ける反転マスクは完成リグにのみ存在します（`topologyInfo.seeThroughWindow` 参照）。前髪ドキュメントの `masked_by` に書き戻さないでください。

### 3.5 エラーコードとリカバリ

すべてのエラーフィールドは `error` オブジェクトのトップレベルにフラットに統合されます（例：`error.code`、`error.target`、`error.edit_index`）。`cancelled` はエラーコードではなくジョブ状態です。

| `error.code` | 追加フィールド | 意味と対処 |
| --- | --- | --- |
| `invalid_request` | `field` | リクエストが JSON Schema に違反。`workspace_get_operation` でフィールドを確認 |
| `output_contract` | `operation`, `field` | サーバー出力が宣言契約と不一致。ロールバックを決めつけず、先に実状態を確認 |
| `invalid_argument` | — | 業務引数が不正。`message` に沿って修正し、新しい `request_id` で再試行 |
| `invalid_edit` | `edit_index`, `edit_operation` | アトミック一括内の要素が失敗し、一括全体が未コミット |
| `not_found` | `target`（一括時は `edit_*` も含む） | 指定したオブジェクト・キーポイント・項目が存在しない |
| `id_conflict` | `target`（一括時は `edit_*` も含む） | 新規または変換後の ID が使用中（削除済みパラメータのモーション / 表情参照残存を含む） |
| `owned_by_generator` | `target`（一括時は `edit_*` も含む） | 揺れ・シミュレーション・内部造形・ボーンが所有するオブジェクト。対応するジェネレーター操作を使用 |
| `key_incomplete` | `target`（一括時は `edit_*` も含む） | キーフォーム編集の `key` に対象へ直接バインドされたパラメータ軸が不足 |
| `topology_refused` | `target`（一括時は `edit_*` も含む） | 現在のメッシュと選択範囲に対してトポロジー操作を適用できない |
| `generated_copy` | `target`, `original`（一括時は `edit_*` も含む） | 動的生成された前髪透け複製を直接編集しようとした。`error.original` を編集する |
| `not_generated` | （一括時は `edit_*`） | プロジェクトまたはレイヤーのリグが未生成。先に `rig_generate` を実行 |
| `geometry_unsafe` | `diagnostics` | 候補ジオメトリに非有限座標・不正トポロジー・新規ゼロ面積退化あり。`diagnostics.violations` に沿って修正 |
| `tile_collides` | `layer_ids` | テクスチャアトラスのタイル移動・回転・密度変更後に領域外またはメッシュと衝突。`atlas_check_placement` で事前確認するか同一バッチでコミット |
| `modifier_conversion_mismatch` | `fields`, `objects`（一括時は `edit_*` も含む） | 旧プロジェクトの明示的モディファイアスタック変換で元モデル / 書き出しと不一致。元プロジェクトは未変更 |
| `state_conflict` | `expected_state`, `actual_state` | プロジェクト状態が更新済み。再度 `workspace_inspect` して最新 `state` で再送 |
| `project_conflict` | `expected_project`, `actual_project` | 指定プロジェクト ID が現在読み込み中のプロジェクトと不一致 |
| `request_id_reused` | — | 同じ `request_id` を別の操作・引数・作成者に再利用した。新しい ID を使用 |
| `unsaved_changes` | — | プロジェクト切替 / 新規作成時に未保存変更あり。保存するか `discard_unsaved: true` を明示 |
| `workspace_busy` | — | ワークスペースが処理中。完了を待ってから状態を再取得 |
| `mesh_check_timeout` | — | 分断メッシュ検査がタイムアウト |
| `stage_unavailable` | `operation`, `recovery_hint` | 完全ヘッドレス起動のためデスクトップウィンドウ非対応。`psd2live companion` / `server start --companion` を起動するか `view_render_model` にフォールバック |
| `out_of_memory` / `stack_overflow` | `exception_type` | リソース枯渇。キャンバス・レイヤー規模や階層深度を下げて再試行 |
| `io_error` / `permission_denied` | — | ローカルファイルパス、権限、ディスク I/O の問題 |
| `invalid_state` / `operation_failed` | — | 前提条件未達（プロジェクト未読み込みなど）やその他の実行失敗 |

---

## 4. インテントツール

インテントツールは [WorkspaceIntentOperations.kt](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceIntentOperations.kt) で定義されており、どちらのツールセットでも直接呼び出せます。書き込み系はキャプチャした `state` 上で標準の一括編集メンバーへコンパイルされ、`workspace_apply_edits` と同じ隔離再構築・ジオメトリ検査・CAS を通じて単一の履歴ノードとしてコミットされます。

| ツール | 種別 | 説明 |
| --- | --- | --- |
| `workspace_overview` | 読み取り専用 | 1 回のキャプチャでキャンバス、パラメータ（`kind` とループフラグ `repeat` 含む）、レイヤー、デフォーマ階層、メッシュ数、物理グループ、モーション一覧を取得。各配列は `total` を持ち、`limit`（`1–500`、既定 `200`）で上限指定可 |
| `author_axis` | バックグラウンド一括 | `parameter_create`（未存在時）→ `keyform_apply seed`（既定値の中立形）→ `rig_deform` → 任意の `keyform_apply mirror`（`mirror: true` 時に `2×既定値 − value` へ反転）へコンパイル。`value` は既定値と異なる値が必要 |
| `author_physics` | バックグラウンド一括 | `physics_put` → `physics_fit`（`fit_target` `10–300`、既定 `100`、`null` でフィッティング省略）へコンパイル。`id` と `fit_target` のみ渡すと既存グループを再フィッティング。出力パラメータには既存のオーサリング形状が必要 |
| `author_compile` | 読み取り専用 | 指定 `state` でインテントをメンバー配列へコンパイルして返す（プロジェクトは変更しない）。内容を確認・調整して `workspace_preview_edits` や `workspace_apply_edits` へ渡せる |

---

## 5. ドメイン別の公開操作一覧

以下に全公開操作の主な用途と制約をドメイン別にまとめます。完全なフィールド・型・範囲は `workspace_get_operation` で確認してください。

### 5.1 プロジェクト・発見・履歴・ジョブ

| 操作 | 説明と主な制約 |
| --- | --- |
| `workspace_list_operations` / `workspace_get_operation` | `domain`、`kind`、`query` でページング検索。`id` 指定で完全な入出力スキーマと `job_backed` / `batchable` メタデータを取得 |
| `workspace_inspect` | `scope`（`project` / `settings` / `preview` / `generation` / `objects` / `layers` / `parameters` / `physics` / `swings` / `paths` / `simulations` / `interiors` / `vertex_groups`）または `target`（`kind:id`）で同一キャプチャ版を照会。`scope=project` は 3 つの観察品質レポートを含む：`quality.overrides`（版 4：上書き競合・孤立、`SUPERSEDED_ENTRY_SKIPPED`、`SEE_THROUGH_DROPPED`）、`quality.regeneration`（版 2：再生成マージ問題と `REGENERATION_REPAIR_AVAILABLE`）、`quality.skeleton`（版 1：`SKELETON_BINDING_INEFFECTIVE`、`SKELETON_TORSO_BYPASSED`、`SKELETON_BINDING_MISSING`）。いずれも操作をブロックしない（`can_proceed: true`）。`scope=layers` はインポートしたモデルのメッシュも列挙する（`mesh` 設定なし） |
| `workspace_apply_edits` / `workspace_preview_edits` / `workspace_preview_regeneration` | アトミック一括コミット、ジオメトリドライラン、再生成 / モディファイアのドライラン（いずれもバックグラウンドジョブ） |
| `project_import_psd` | 絶対 PSD パスから新規プロジェクト作成（バックグラウンドジョブ）。任意の `modifiers`（`recommended` 既定 / `empty` / `minimal` / `default` / `full` / `custom`）。`preset` は `custom` 時のみ指定可 |
| `project_reload_psd` | 絶対 PSD パスから外部画像を現在プロジェクトへ再読み込み（バックグラウンドジョブ）。オーサリングリグ・プロジェクトパス・履歴を保持し、変更レイヤーのローカルペイントを置換。新ピクセルがはみ出すメッシュは自動再構築してリグデータを移行。非互換なキャンバス / 構造変更は拒否 |
| `project_create_artwork` | `1–32` 個のローカル PNG / WebP / TIFF / BMP レイヤーから配置付きで新規プロジェクト作成（バックグラウンドジョブ） |
| `project_create` / `project_import_layout` | 未生成の空プロジェクト作成、または [Layout マニフェスト](../spec/LAYOUT_MANIFEST.md)（`.json` / `.zip`）から未生成 Layout プロジェクトを作成（バックグラウンドジョブ） |
| `project_import_cmo3` | 絶対パスから CMO3 を読み込み（`mode: new | replace`、バックグラウンドジョブ）。PSD 自動リグやモーションプリセットは適用しない |
| `project_open` / `project_save` / `project_save_as` | `.psd2live` アーカイブを開く / 保存する（バックグラウンドジョブ）。未保存変更がある場合、`discard_unsaved: true` がなければ切替を拒否 |
| `project_export_model` / `project_export_target` / `project_export_psd` | モデルファイル群の書き出し（`.psd2live.json` を出力）、指定ターゲットへの書き出し（`<name>.<target>.report.json` を出力、`settings` キー一覧はスキーマ説明に内包）、または PSD 書き出し（`scale: 1|2|4`）。いずれもバックグラウンドジョブ |
| `history_checkpoint` / `history_list` / `history_checkout` | チェックポイント作成、分岐履歴の一覧取得、`HEAD` 切替（過去ノードから編集すると分岐を作成） |
| `history_log` / `history_status` / `history_diff` | コミットチェーンに沿った履歴ログ取得、アクティブブランチ / 分離 HEAD とストレージ統計（Packfile 数・ルーズ比率・整理しきい値）の照会、任意 2 ノード間の Merkle ツリー差分比較 |
| `history_branch` / `history_tag` | Git 互換ブランチ（`list` / `create` / `rename` / `delete`）およびマイルストーンタグの管理（保護参照は GC で保持） |
| `history_cherry_pick` / `history_reset` / `history_squash` / `history_gc` | 指定コミットの編集差分を `HEAD` へ適用、`HEAD`（およびアクティブブランチ）を指定参照へリセット、線形区間を等価な単一コミットへ統合（ホット領域とマイルストーンを保持）、到達可能性 GC・孤立ノード削除および任意の v3 Packfile 再パック（`history_gc` はバックグラウンドジョブ） |
| `history_annotation_put` / `history_annotation_delete` / `history_annotation_get` | 履歴ノードの表示タイトル・メモ・非表示フラグを読み書き（補助データであり履歴木やリビジョンを変えない） |
| `job_get` / `job_wait` / `job_list` / `job_cancel` | プロセス内バックグラウンドジョブの照会、待機、ページング一覧、キャンセル要求 |

### 5.2 素材ライブラリ・Layout・参照画像

詳しいワークフローは[素材と Layout](../guide/LAYOUT.md)および [Layout マニフェスト](../spec/LAYOUT_MANIFEST.md)を参照してください。ドキュメント系操作はすべて `workspace_apply_edits` に入れられ、単独呼び出し時はバックグラウンドジョブハンドルを返します。

| 操作 | 説明と主な制約 |
| --- | --- |
| `material_import` / `material_add` | `1–64` 個のローカルパス（画像 / PSD / CMO3 / SVG / Layout マニフェスト / フォルダー、単画像 ≤16MP）を素材ライブラリへ読み込み。任意の `folder_id`、`as_reference`、`reference_under`。`material_add` は内部ステージング用コミットメンバー |
| `material_list` / `material_get` / `material_preview` | フォルダー / 素材一覧（`query` / `kind` / `unused` 絞り込み可）、詳細取得（SVG は `include_svg` 可）、プレビュー PNG 描画 |
| `material_folder_create` / `material_move` / `material_rename` / `material_delete` / `material_tag` | 素材フォルダーとタグの整理。削除されていないレイヤーから参照中の素材は削除拒否 |
| `material_set_resolution` / `material_paint` / `material_adjust` / `material_set_pixels` | SVG テクスチャ解像度変更（長辺 ≤4096）、素材ピクセル座標での直接ペイント（1–512 ストローク）、反転・色調補正。該当素材を使うレイヤーも同期更新 |
| `material_crop` / `material_set_placement` / `material_peel` | 新規素材の非破壊トリミング、既定キャンバス位置設定、パーツ除去済み生成画像 `revealed` に基づくパーツと下地の分離 |
| `material_draw` / `layout_set_drawing_kit` | SVG `viewBox`（キャンバス座標）によるベクターパーツの描画・差分編集、および共有パレット・スタイルシート・`<defs>` の設定 |
| `material_fork` / `material_unlink` / `material_adopt_layers` / `material_mark_reference` | 共有素材を使うレイヤー向けに独立コピーを分岐（`material_unlink` は互換旧名で引き続き利用可）、旧プロジェクトの未登録レイヤーを素材登録、既定の参照属性を付与 |
| `material_export_png` / `material_export_psd` | 素材の元画像 PNG 書き出し、またはフォルダーの PSD 書き出し（バックグラウンド） |
| `layout_set_reference` / `layout_add_reference` / `layout_order_reference` | キャンバス参照画像の管理（位置、回転、不透明度、前景 / 背景、キーフォーム固定点 `points` / `pin`） |
| `reference_set_mode` / `reference_set_opacity` / `reference_place_grid` | `background` / `layer` / `foreground` の参照モード切替、不透明度変更、キーフォームグリッド画像の均等切り出しと参照レイヤー固定 |
| `reference_sample` / `reference_trace` / `reference_snap` | 参照画像からのスポイト / パレット抽出、自動選択トレース（多角形と SVG パスを返却）、線中心へのスナップ |
| `layer_place` | 素材またはフォルダーを新しいソースレイヤーとして配置。`rect` / `at` / `layer_id` / `reference`、および `parent_deformer_id`・`anchor_layer_id`・`in_front` に対応（親またはアンカー指定時は `workspace_preview_edits` 対応） |
| `layer_tag` / `layer_set_variant` / `layer_mark_reference` / `layer_pin_reference` / `layer_reorder` | セマンティックタグ、スイッチ / 差分属性、参照レイヤー状態とキーフォーム固定点、未生成レイヤーの上下順を設定 |
| `rig_generate` | 未生成プロジェクトのリグ構築、または新規配置レイヤーと保留中分類の既存リグへの 3 方向マージ。任意の `refresh_geometry` と `preset_group`（明示スタック既定 `modern-standard`、`none` で追加なし） |

### 5.3 ソースレイヤー・分割・ペイント・テクスチャアトラス

| 操作 | 説明と主な制約 |
| --- | --- |
| `layer_classify` / `layer_mesh_update` | レイヤー種別、セマンティック役割、左右、`part` サブ役割、差分パラメータを更新。または適応メッシュパラメータ（`wrap` 含む）をレイヤー単位で上書き / リセット。生成済みレイヤーの分類変更は `pending: true` となり次回 `rig_generate` で反映 |
| `layer_import_images` | `1–128` 枚のローカル画像を独立メッシュレイヤーとして一括読み込み（1 ファイル ≤64 MiB / 16MP、バッチ合計 ≤32MP。一括編集不可） |
| `layer_transform` / `layer_draw_order` | 任意レイヤーへのキャンバスアフィン変換（`matrix` または `translate` / `scale` / `rotate` / `pivot`、ピクセルと UV は無変更）、または `0–1000` の明示的描画順設定（`null` でリセット） |
| `layer_mesh_rebuild` / `layer_mesh_fill_stroke` | 現在のピクセルに合わせてメッシュを再構築しバインドを移行、またはトポロジーを保ったままメッシュ輪郭沿いにソーステクスチャへ塗りつぶし / 縁取り |
| `layer_mesh_structure` / `layer_mesh_structure_preview` | テクスチャ内のしわ・明暗・模様線に沿ってメッシュ内部頂点を再構築（外周リングは維持、内部造形あり時は自動再ベイク）。`preview` は読み取り専用で検出線と候補メッシュを返す |
| `layer_delete` / `layer_restore` | ソースレイヤーとそのメッシュ・参照を完全削除（最後の 1 層は不可、取り消しは `history_checkout`）。`layer_restore` は旧バージョンの論理削除レイヤー復元専用 |
| `source_sample_color` | ソースレイヤーの指定キャンバス整数座標の RGBA を取得 |
| `source_get_components` / `source_split_components` / `source_split_polygon` / `source_split_depth` | 分割可能な連結成分の照会、連結成分分割、多角形（`3–32` 点）分割、前後深度遮蔽分割（[前後分割](../guide/DEPTH_SPLIT.md)参照）。同一バッチの後続参照用に新オブジェクト ID を事前指定可能 |
| `source_paint_brush` / `source_paint_pencil` / `source_paint_eraser` / `source_paint_bucket` / `source_paint_shape` / `source_paint_clear` | キャンバス座標でレイヤー固有ラスタ密度へ単発描画（既定 `rebuild_mesh: false` はメッシュを保ちはみ出しを新レイヤーへ切り出し、`true` は拡張してバインド移行）。インポートしたモデルのメッシュは、表示しているアトラスページに描画する：メッシュ外の描画は失われ、同じピクセルを表示するメッシュも変わり、`rebuild_mesh` は拒否される |
| `paint_session_begin` / `paint_session_list` / `paint_session_control` / `paint_session_commit` | 複数ストロークの対話ドラフトセッション（`layer_id` または `material_id` 対応）。選択範囲、`contour_fill_stroke`、`transform`、`blur`、`fill`、`gradient`、`symmetry`、`lock_alpha` に対応し、確定時に 1 履歴としてコミット |
| `layer_get_texture` / `atlas_get` / `atlas_check_placement` / `atlas_render_page` | レイヤーのキャンバス矩形・ラスタ・タイル照会、アトラス予算と占有率照会、配置衝突チェック、またはアトラスページ PNG のバックグラウンド描画。インポートしたモデルのメッシュでは、ラスタは表示しているアトラスページの部分 |
| `layer_set_canvas_rect` / `layer_replace_image` / `layer_set_pixel_density` / `atlas_set_tile` / `atlas_set_budget` / `atlas_pack` | 一括編集可能な 6 種のアトラス操作：キャンバス矩形変更、画像差し替え（一括時は `png_base64` のみ）、密度 / ロック設定、タイル配置 / 回転、予算と自動配置設定、メッシュまたは矩形基準での一括パッキング |
| `asset_prepare_reference` / `asset_import_png` / `asset_register` / `asset_preview_composite` / `asset_inspect` / `asset_reprocess` / `layer_add_from_asset` / `layer_set_placement` / `layer_finalize_placement` | 旧参照パッケージ位置合わせと前景抜きワークフロー（通常画像は `material_import` → `layer_place` を優先） |

### 5.4 リグプリセット・設定・明示的モディファイアスタック

アーキテクチャ契約は [Rig プリセットアーキテクチャ](../spec/RIG_PRESETS.md) および[プリセットとモディファイア](../guide/MODIFIERS.md)を参照してください。

| 操作 | 説明と主な制約 |
| --- | --- |
| `module_catalog` | 読み取り専用（プロジェクト未開放でも可）：全部位・ベースアルゴリズム・重ね掛けモジュールと数値範囲を一覧表示。プロジェクト開放時は `modern`・有効状態・実測 / 推定コスト・`eye_structure`（`sourceStamp` 含む）も返す |
| `settings_update` | 自動リグ、メッシュ（`meshUnits`、`meshTrace`、`meshWrap`、`meshAlphaCoverage` 含む）、テクスチャ高解像度化、物理、モーション、書き出し設定を更新。`rigTuning` と `rig`（`bases` / `modules` / `moves` / `eyeParts`）のフィールド単位マージ対応 |
| `rig_update_generation` | 互換性のために残しているもので、何も変更しません。モディファイアスタックのあるプロジェクトと CMO3 読み込みモデルでは拒否します。代わりに `rig_generate` を使ってください。 |
| `modifier_catalog` / `modifier_plan` / `modifier_stack` / `modifier_apply_plan` | 登録済みアルゴリズム / プリセット群 / `baselines` / `presets` を照会。追加計画の読み取り専用プレビュー（物理・モーション・シミュレーションプリセット対応）。現在のスタック・寄与・`owned_keyforms`・`override_issues`・`organization` を取得。`modifier_apply`（`scope: prefix | selected`）の影響を読み取り専用プレビュー |
| `modifier_convert` / `modifier_initialize` | 旧プロジェクトを明示的モディファイアスタックへ変換（モデルと書き出しの等価検証を実施し、不一致時は `modifier_conversion_mismatch`）。または空スタック上でソース画像読み込み時の初期化を実行（`modifiers` + 任意 `preset`） |
| `modifier_add` / `modifier_add_group` / `modifier_update` / `modifier_enable` / `modifier_move` / `modifier_organize` / `modifier_remove` | 明示的モディファイアスタックのインスタンス追加、設定変更、有効 / 無効、評価順変更、フォルダー整理（評価順不変）、削除（休眠上書きを保持し ID を退役） |
| `modifier_apply` / `modifier_switch` / `modifier_upgrade` / `modifier_use_opening_artwork` | モディファイアを確定（`scope: "prefix"` は既定で先頭から確定、`"selected"` は選択のみ）。プリセット ID で全体切替（任意 `richness: base | minimal | standard | full`）。単一インスタンス（`instance_id` + 任意 `target_version`）または対象全体（`upgrade_all: true`）を新しいインストール済みプラグイン版へ明示的・可逆的にアップグレード（1 ステップで取り消し可、確定済みノードは除外）。フィッティング口モディファイアが隠した開き口原画と対応する歯・舌を有効化 |
| `modifier_code_plan` / `modifier_code_apply` | 選択モディファイアインスタンスを候補プラグイン開発ビルド成果物へ切り替える計画とアトミック適用（署名付き `plan_token` 使用、バックグラウンドジョブ） |

### 5.5 変形・キーフォーム・トポロジー・オブジェクト・パス

キャンバス操作とパスの詳細は[キャンバス編集](../guide/CANVAS_EDITOR.md)および[変形パス](../guide/DEFORM_PATHS.md)を参照してください。

| 操作 | 説明と主な制約 |
| --- | --- |
| `rig_deform` | 明示的なパラメータキー上で Mesh / Warp に `1–16` 個の変形操作（`translate` / `scale` / `rotate` / `arc` / `curve` / `landmarks`）を適用。`selection.indices` によるソフト選択（`soft_radius` / `falloff`）に対応 |
| `keyform_apply` | キーフォーム一括操作（`1–128` 件）：`seed`、`copy`、`set`（チャンネル / 回転）、`delete`、`mirror`（垂直反転）、`reset`（`all_keys` / `to: rest` 対応）、`interpolate`、`paste`（`ratio` / `flip` / `channels` 対応）、`multi_key`（複数キーのチャンネル一括変更） |
| `rig_create_warp` | 親ワープを共有するメッシュ向けに、外接する独立ワープを作成（`rows` / `columns` 1–32 既定 16、`fit_local` 既定 true） |
| `object_edit_appearance` / `rig_edit_structure` | 名前、表示 / 非表示、親付け替え（メッシュは `space=local|canvas`、デフォーマは `local` のみ）、静的見た目（ブレンドモード・マスク・カリング等）、デフォーマ削除、パラメータフォルダー / 2D 関連付けを順序付きで編集 |
| `object_find` / `object_rename` / `object_paste` / `mesh_duplicate` / `object_convert_id` | 検索・一括リネーム（正規表現、前後綴、左右入替、Cubism 3 標準 ID）、決定的なサブツリー複製、メッシュトポロジー複製、オブジェクト ID の全体変換（キーフォーム・モーション・表情・スナップショット・タイムライン補助も同期更新） |
| `canvas_warp` / `canvas_rotation` / `canvas_glue` / `canvas_topology` | キャンバス上でワープ / 回転デフォーマ（`origin` はキャンバスピクセル） / グルー（異なる 2 メッシュ必須）を作成、またはメッシュトポロジー編集（`merge` / `duplicate` / `delete` / `connect` / `subdivide` / `split` / `knife` / `add_points` / `delete_edges` / `retriangulate`）を実行 |
| `canvas_deform_stroke` / `canvas_glue_edit` / `mesh_get_topology` | キャンバス変形ブラシ（`brush` / `smooth` / `inflate`）、グルーウェイトと接続の編集、メッシュ頂点・三角形・輪郭エッジインデックスのページング取得 |
| `warp_get_controls` / `warp_set_topology` / `warp_bezier_divisions` / `warp_bezier_anchor` / `warp_bezier_handle` / `warp_bezier_reset` | ワープトポロジーの取得・再サンプリング、および永続ベジェ編集制御点（親ローカル座標）の操作 |
| `path_get` / `path_list` / `path_preview` / `path_put` / `path_delete` / `path_deform` | メッシュローカル座標での変形パス照会・プレビュー・バインド・キーフォームベイク |
| `interior_put` / `interior_delete` | 単一メッシュの内部造形生成 / 切替（最大 64 本のガイド線）と削除。ネイティブのコンパクトキーフォームと物理グループを出力 |
| `shadow_world_set` / `shadow_auto_generate` / `shadow_put` / `shadow_delete` / `shadow_apply` | 主光源の方向・色・合成モード設定、投影影と立体影（`cast` / `form`）の自動・手動管理、単体確定 |
| `hit_area_put` / `hit_area_delete` / `hit_area_preset` / `hit_area_list` / `hit_area_test` | `model3.json` および `.p2lrt` に書き出す当たり判定領域の管理、および指定ポーズ・キャンバス点でのヒットテスト |

### 5.6 ボーン・モーション・表情・ポーズ・タイムライン補助

詳細は[ボーンとポーズ](../guide/SKELETON.md)および[アニメーション録画・テンプレート・ベイク](../guide/ANIMATION.md)を参照してください。

| 操作 | 説明と主な制約 |
| --- | --- |
| `skeleton_get` / `skeleton_propose` / `skeleton_auto` / `skeleton_put` / `skeleton_enable` / `skeleton_bone` / `skeleton_move` / `skeleton_bind` / `skeleton_remove` / `skeleton_delete` / `skeleton_pose` | スケルトンとアートメッシュバインドの取得・推定・編集。`skeleton_pose` はキャンバス目標点から FK / IK パラメータ値を算出（読み取り専用、履歴非追記） |
| `skeleton_draft_open` / `skeleton_draft_list` / `skeleton_draft_get` / `skeleton_draft_edit` / `skeleton_draft_preview_transfer` / `skeleton_draft_commit` / `skeleton_draft_cancel` | ボーンエディターと共有するプライベートスケルトンドラフトセッション（`flex` 柔軟チェーン、`straighten` 直線化、ウェイトペイントと転送に対応。コミット時はドラフト系譜で CAS） |
| `motion_list` / `motion_get` / `motion_sample` / `motion_put` / `motion_create` / `motion_duplicate` / `motion_rename` / `motion_properties` / `motion_delete` / `motion_seed_builtin` / `motion_preset` | モーションクリップ（`MotionClip`）の読み書き、補間ポーズのサンプリング、複製・改名・属性変更、組み込み生成モーションの管理 |
| `motion_set_key` / `motion_delete_key` / `motion_remove_curve` / `motion_pose` / `motion_move_keys` / `motion_delete_keys` / `motion_paste_keys` / `motion_replace_keys` / `motion_close_loop` | パラメータカーブとキーフレームの編集（`LINEAR` / `BEZIER` / `STEPPED` / `INVERSE_STEPPED`、ループパラメータ最大 ±64 周、始端終端シームレス閉ループに対応） |
| `motion_set_event` / `motion_delete_event` / `motion_events` | `motion3` の UserData イベント管理、および全イベントとメッシュユーザーデータの取得 |
| `motion_bake_physics` / `motion_bake_lip_sync` | 元モーションを現在の有効物理で非ループの新クリップへバックグラウンドベイク（任意 `tail_seconds` `0–30`）、またはローカル整数 PCM WAV の振幅と任意 `vowel_cues`（A / I / U / E / O）をリップシンクモーションへベイク |
| `expression_create` / `expression_put` / `expression_update` / `expression_set_entries` / `expression_capture` / `expression_delete` / `expression_duplicate` / `expression_move` / `expression_reset` / `expression_list` / `expression_get` | `exp3` 表情の読み書き（`ADD` / `MULTIPLY` / `OVERWRITE`、フェードイン / アウト、ポーズやスナップショットからのキャプチャ） |
| `pose_put` / `pose_add_group` / `pose_set_group` / `pose_delete_group` / `pose_update` / `pose_clear` / `pose_get` | `pose3` 排他パーツグループ・リンクパーツ・切替フェードの読み書き（同一バッチで複数グループを削除する場合は大きい添字から削除） |
| `timeline_aids_get` / `timeline_bookmark_set` / `timeline_shy_set` / `timeline_freeze_set` / `timeline_marker_put` / `timeline_marker_delete` / `canvas_guides_get` / `canvas_guides_set` | タイムラインブックマーク、シャイ / フリーズトラック、マーカー、キャンバスガイド線（最大 256 本）の読み書き。プロジェクトと共に保存され、履歴と書き出しには含まれない |

### 5.7 揺れ・物理・シミュレーション・モデルプリセット

詳細は[揺れ生成](../guide/SWING.md)、[物理演算](../guide/PHYSICS.md)、[シミュレーションとベイク](../guide/SIMULATION.md)、および[布シミュレーションの織り目方向](../spec/SIM_TEXTURE_DIRECTIONS.md)を参照してください。

| 操作 | 説明と主な制約 |
| --- | --- |
| `swing_put` / `swing_delete` / `swing_preview` / `swing_preview_get` / `swing_preview_render` / `swing_preview_commit` | ワープまたはメッシュ上に左右 / 上下の揺れと振り子を生成（`delete` で通常キーフォームへ `bake` 可能）。プライベート試聴ドラフトとコミットに対応 |
| `physics_put` / `physics_delete` / `physics_simulate` / `physics_fit` / `physics_config` / `physics_import` | Cubism 振り子物理グループ（`1–16` 節、角度出力のみ）の管理、バックグラウンドステップサンプリング、標準揺れまたは `observed_peaks` による自動ゲイン適合、評価順と計算 FPS（`0` または `1–240`）設定、`physics3.json` 読み込み。明示的モディファイアスタック下の未確定生成グループは所属モディファイア経由で設定 |
| `physics_audition` / `physics_audition_step` / `physics_audition_get` | 選択物理グループの対話試聴セッション（ドキュメント・履歴は不変）。返却される `peaks` はそのまま `physics_fit` の `observed_peaks` に渡せる |
| `physics_preset_list` / `physics_preset_put` / `physics_preset_rename` / `physics_preset_delete` / `physics_apply_preset` | グローバル入力 / 振り子プリセットライブラリ（独立した `library_state` を使用）の管理と、ドキュメント物理グループへの適用 |
| `simulation_put` / `simulation_delete` / `simulation_simulate` / `simulation_compare` / `simulation_bake` / `simulation_clear_bake` | メッシュの 2D 布 / 髪シミュレーションとベイク（パラメータ `ParamSim<id>_<k>` / `_Y`、振り子 `PhysicsSim_<id>`）。`obstacles` 衝突体、`texture_directions` 布の織り目方向疎場、`training_clips`、`input_ranges`、`outputs` ゲイン / 範囲上書き、`compare` 視覚誤差比較に対応 |
| `simulation_preview` / `simulation_preview_step` / `simulation_preview_get` / `simulation_preview_render` | 明示的 `dt` でステップ実行・描画できるプライベートリアルタイムシミュレーションセッション |
| `vertex_group_update` / `vertex_group_paint` | ルール（`fill` / `outline` / `gradient` / `glue` / `region`）またはブラシによるエディター内シミュレーション専用頂点ウェイトグループ編集（書き出し対象外） |
| `model_apply_preset` | モデルシミュレーションプリセット（`front_hair`、`back_hair`、`clothing`、`auto_weights`、`classic_front_hair`、`classic_back_hair`、`remove_clothing`）を一括適用し、バックグラウンドでベイクして単一履歴ノードをコミット |

### 5.8 プレビューポーズ・ビュー描画・キャンバス表示

View 系操作はキャプチャしたコミット済みモデルから直接 PNG をレンダリングします。デスクトップのスクリーンショットには依存せず、ユーザー現在のオーサリングポーズも読み書きしません。リクエストで指定しないパラメータは**既定値**で描画され、`include_layer_ids` 省略時はアクティブキャンバスのローカル表示 / ソロ設定に従います。

| 操作 | 説明と主な制約 |
| --- | --- |
| `preview_set` / `preview_reset` / `preview_pose` | コミット済みオーサリングプレビューのパラメータとロックを変更（`set` は `expression` を重ね掛け可）。`preview_pose` は FK / IK 目標と `auto_key` によるアトミック打鍵に対応 |
| `preview_playback` / `preview_playback_get` / `preview_physics` | プロセス内の一時再生クロック、ポインタートラッキング（`smooth`）、物理プレビューステップを制御（ドキュメント状態は進めない） |
| `snapshot_create` / `snapshot_update` / `snapshot_delete` / `snapshot_apply` / `snapshot_get` / `snapshot_list` | 名前付きパラメータスナップショットの保存・編集・適用（ロックを保持し範囲内でクランプ、タイムラインキーは書かない） |
| `canvas_visibility` / `canvas_visibility_get` | `workspace_id` / `canvas_id` / `mode`（`edit` / `preview`）単位でローカルのレイヤー / デフォーマ表示とソロを読み書き（書き出し可視性には影響しない） |
| `view_render_model` / `view_render_layer` / `view_render_context` | `canvas_rect` または `focus_layers` 指定でモデル・単一レイヤー・コンテキストを描画。`view_render_model` は参照画像重ね（`reference`）、座標グリッド（`grid`）、素材輪郭（`outline_material_ids`）、テクスチャ密度ヒートマップ（`density`）に対応 |
| `view_render_poses` | 同一キャプチャ版と固定キャンバス矩形で `1–9` ポーズを比較し、ラベル付きコラージュ画像を出力 |
| `view_check_coverage` / `view_compare_history` / `view_sample_motion` | 指定矩形のアルファ被覆率計測、履歴ノード比較、または書き出しモーションのバックグラウンド時系列サンプリング（`2–32` フレーム、最大 10 秒、`1–9` サンプル点、任意のネイティブランタイムが必要） |

### 5.9 アルゴリズムプラグインと開発ワークフロー

詳細は[アルゴリズムプラグイン](../guide/ALGORITHM_PLUGINS.md)を参照してください。プラグイン管理と開発スキャフォールドはいずれもプロジェクトを開いていなくても実行できます。

| 操作 | 説明と主な制約 |
| --- | --- |
| `plugin_list` / `plugin_inspect` / `plugin_install` / `plugin_enable` / `plugin_disable` / `plugin_uninstall` | アルゴリズムプラグインの一覧・詳細・インストール（ローカルディレクトリ、ZIP、Git URL + 任意 `ref`）・有効 / 無効・アンインストール（組み込みアルゴリズムは有効 / 無効のみ、アンインストール不可）。`plugin_list` 以外はすべてバックグラウンドジョブ。記述子の `context_version` / `provides` / `requires` がコンテキスト版と依存を宣言 |
| `plugin_dev_contract` / `plugin_dev_scaffold` / `plugin_dev_list` / `plugin_dev_register` / `plugin_dev_build` / `plugin_dev_export` / `plugin_dev_detach` | プラグイン開発の一連ループ：ホスト契約とサンプルの照会、独立 Kotlin / Gradle プロジェクトのバックグラウンド生成、ローカルソースの一覧 / 登録、候補成果物のバックグラウンドビルド封止、インストール可能 ZIP の書き出し（[開発ビルドの共有](../guide/ALGORITHM_PLUGINS.md)）、ソース登録解除 |

### 5.10 デスクトップコンパニオンウィンドウ（`stage_*`）

デスクトップ GUI およびコンパニオンモード（`psd2live companion` / `psd2live server start --companion`）で利用でき、プロジェクトを開いていなくても実行できます。各ウィンドウは単一の Dock モジュールをネイティブリサイズ対応のカスタムタイトルバー殻に収めて表示します。複数モジュールを同時に見たい場合は別の `window_id` で独立ウィンドウを追加します。

| 操作 | 説明と主な制約 |
| --- | --- |
| `stage_catalog` | ポップアウト可能な全 Dock モジュール ID（`preview`、`canvas`、`hierarchy`、`skeleton`、`layers`、`history`、`parameters`、`inspector`、`tools`、`mesh`、`settings`、`animation`、`animationEditor`、`physics`、`simulation`、`interior`、`shadow`、`logicGraph`、`atlas`、`texture`、`materials`、`log`）と、このインスタンスでのデスクトップウィンドウ対応状況を返す |
| `stage_open` | `window_id`（既定は `module` と同じ）を指定して単一モジュールウィンドウを冪等に開く／更新。`title`、`width` / `height`、`always_on_top`、`transparent`、`focus`（初回は既定で前面表示、更新時は既定でフォーカスを奪わない）、および任意の `pose` / `reset_pose` / `camera` に対応。ユーザーが手動で閉じたウィンドウ（`closed_by: "user"`）は `force_reopen: true` がない限り再表示せず `skipped_user_closed: true` を返す |
| `stage_list` | 現在開いているウィンドウと最近閉じたウィンドウの一覧（`closed_by: "user" \| "agent"` を含む）およびメインエディタの表示状態を取得 |
| `stage_close` | `window_id` 指定で単一ウィンドウを閉じる、または `all: true` で全コンパニオンウィンドウを閉じる |
| `stage_main_window` | メインエディタウィンドウの表示・非表示・フォーカスを制御（`visible`、`focus`）し、コンパニオン状態とフルエディタをシームレスに切り替え |

---

## 6. 最小呼び出し例

以下の JSON はいずれもツール引数（HTTP / JSON-RPC 外枠ではない）です。ID、`state`、座標は現在のプロジェクトが返す値に置き換えてください。コンパクトモードでは `project_id` と `request_id` を省略できます。

プロジェクト概要とオブジェクトの照会：

```json
{"request": {"scope": "project"}}
```

固定カメラでの複数ポーズ比較（`view_render_poses`）：

```json
{
  "request": {
    "viewport": {"mode": "canvas_rect", "left": 0, "top": 0, "width": 1000, "height": 1000},
    "poses": [{"ParamAngleX": -30}, {"ParamAngleX": 0}, {"ParamAngleX": 30}],
    "columns": 3,
    "target_long_edge": 1024
  }
}
```

アトミック一括編集（`workspace_apply_edits`）：

```json
{
  "request": {
    "state": "opaque-state-from-inspect",
    "summary": "Create an axis and its motion key",
    "edits": [
      {"operation": "parameter_create", "request": {"parameter_id": "ParamAccessory", "name": "Accessory", "min": -1, "max": 1}},
      {"operation": "motion_put", "request": {"clip": {"id": "accessory", "name": "Accessory", "duration": 1}}},
      {"operation": "motion_set_key", "request": {"id": "accessory", "parameter": "ParamAccessory", "key": {"time": 0, "value": 1}}}
    ]
  }
}
```

---

## 7. レイヤー高解像度候補の比較

`material_vectorize_hd` は `layer_ids` と `density` を受け取ります。静的計測を通過した SVG は候補としてプロジェクトと共に保存され、現在のレイヤーは元の素材を維持します。`material_hd_report` の `route`、`attempts`、`status` で振り分け、下地、ゲート指標、フォールバック理由を確認できます。

`view_compare_hd` は `layer_id`、`scale`（1・2・4）、任意のポーズ `parameters`、局所左上座標 `origin: [x, y]` を受け取ります。返される 2 枚の PNG は現在表示中のレイヤーグループ内で同一ポーズ・128 × 128 キャンバスピクセル領域の原本と候補です。返された `rect` で位置を固定するか、移動して細線・柔らかい光・境界線を確認できます。レイヤーメニューからも比較を開けます。明示採用は `material_adopt_hd`、一時適用して全体モーションを確認する場合は `material_preview_hd`、元に戻す場合は `material_revert_hd` を使います（いずれも元素材への参照を保持します）。

デスクトップ版は既定で `~/.psd2live/locks/unlimited-svg.lock` 経由で直列化します。同一の推論サーバーを共有するプロセスは同じ絶対パスの `PSD2LIVE_SVG_LOCK` を指定してください（`-Dpsd2live.svg.lock=...` が優先）。クライアントは応答受信まで排他ロックを保持し、503 応答時は解放してバックオフします。接続先とタイムアウトは `-Dpsd2live.svg.endpoint=...` と `-Dpsd2live.svg.timeoutMs=...` で設定できます。

## 8. 関連実装

- [アプリケーション層操作総登録](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceOperations.kt)
- [オーサリング操作とスキーマ](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceAuthoringOperations.kt)
- [アトミック一括とドライラン](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceDocumentBatch.kt)
- [インテント操作](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceIntentOperations.kt)
- [補助状態操作](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceAuxiliaryOperations.kt)
- [MCP ツールカタログとファミリー定義](../../../modules/app-core/src/main/kotlin/io/github/psd2live/agent/AgentToolCatalog.kt)
- [コンパニオンステージウィンドウ操作](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceStageOperations.kt)
- [Git 履歴とストレージメンテナンス操作](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceHistoryGitOperations.kt)
- [プロジェクトストレージ](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)
