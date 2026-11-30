<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/PROJECT_FORMAT.md) · [English](../../en/spec/PROJECT_FORMAT.md) · [한국어](../../ko/spec/PROJECT_FORMAT.md) · **日本語**

# プロジェクト形式 v2

[ドキュメント目次](../README.md) · [ドキュメント層](DOCUMENT_LAYER.md) · [MCP 契約](../agent/MCP_AUTHORING.md)

`.psd2live` は非暗号化の ZIP アーカイブで、JSON は UTF-8、ラスターリソースは PNG です。保存後のプロジェクトは編集継続に必要なすべてのソース素材と分岐履歴を内包しており、外部の元 PSD パスに依存しません。書き出しレポートの `.psd2live.json` はプロジェクトアーカイブではありません。

## ZIP エンコーディングと決定性

- **圧縮戦略**：PNG（`assets/`、`images/`）と CMO3 ソースファイルはすでに圧縮済みのため `STORED` で書き込みます。1 MiB 以上のその他非 JSON ファイル（元 PSD など）はサンプルテストを行い、圧縮後に元サイズの半分未満になる場合のみ DEFLATE、それ以外は `STORED` とします。JSON など残りのエントリは通常の DEFLATE です。
- **決定的なレイアウト**：エントリは名前順に整列し、更新日時は一律 `1980-01-01`、`manifest.json` を末尾エントリに固定します。従来 ZIP 上限を超える場合は ZIP64 で書き出します。読み込み側は任意の圧縮方式とエントリ順を受け入れ、マニフェストハッシュは常に展開後バイト列で計算します。
- **アトミック保存**：不変状態をキャプチャして同ディレクトリの一時ファイルへ書き込み、マニフェストと CRC/長さを検証した上で対象ファイルをアトミック置換します。失敗時は元ファイルを保持します。

## 保存状態と未保存境界

| 変更種別 | 未保存（`*`）を付けるか |
| --- | --- |
| ソース画像、モデル編集、生成/書き出し設定、出力先、履歴切替 | はい |
| パラメータポーズとロック、スナップショット、履歴コメント、タイムライン補助、キャンバスレイヤー/デフォーマ可視性、素材とタスク記録 | はい |
| ワークスペースの追加/削除/改名/並べ替え、キャンバストグル | はい |
| 選択とホバー、検索、カメラ、フォーカス、編集/プレビューモード、レイアウト、パネル開閉と表示オプション | いいえ（手動保存時に復元可能な UI 状態として併せて記録） |
| 再生状態、トラッキングトグル、リアルタイムプレビューフレーム、観測ログ | いいえ |

## アーカイブレイアウト（v2）

各履歴リビジョンは内容アドレス指定で独立したドキュメントノードへ分割され、未変更部分はリビジョン間で共有されます。各ノードは独自のスキーマバージョンを持ちます。

| パス | 内容 |
| --- | --- |
| `manifest.json` | 形式名、バージョン `2`、プロジェクト UUID、全ペイロードの SHA-256 マニフェスト |
| `source/original.psd` または `original.cmo3` | インポート時の元ソースファイル（画像作成プロジェクトはルート履歴のソース画像から PSD を生成） |
| `history/HEAD.json` | 現在ノードとノード順序 |
| `history/nodes/` | 不変な親チェーンノードとメタデータ |
| `history/revisions/<key>.json` | リビジョン索引：`{schema, nodes:{種別:ハッシュ}, overrides?, clips?, payloads?, rig?, bakes?}` |
| `document/nodes/<種別>/<sha256>.json` | ドキュメントノード `{schema, kind, value}`（種別は下記） |
| `document/nodes/payload/<sha256>.json` | 512 文字以上の大型ログエントリペイロード（リビジョン schema 2+ の `payloads` に列挙） |
| `document/overrides/<sha256>.json` | 生成結果オーバーライド `generated_override` とログ位置 |
| `document/clips/<sha256>.json` | モーションクリップ（`motions`）、生成モーション設定（`motionPresets`）、モーション由来（`motionSources`）、表情（`expressions`）、ポーズ（`pose`） |
| `document/bakes/<sha256>.bin` | シミュレーションベイク結果（パック JSON `PackedJson`、リビジョン schema 4 の `bakes` に列挙） |
| `assets/` | 重複排除された RGBA ラスター（PNG、透明ピクセル下の RGB も保持） |
| `auxiliary/` | 一時素材（`assets/`）、観測マッピング（`views/`、`view-images/`）、参照位置合わせ（`workflow/`）、タスク記録（`tasks.json`） |
| `workspace.json` | 永続 UI 状態、元ソース記述子（`originalSource`）、素材カタログ（`assetCatalog`）、タイムライン補助（`timelineAids`） |
| `images/<hash>.png` | ログ画像 |
| `rig/objects/<sha256>.bin` | Rig バイナリオブジェクト（固定点参照オブジェクトおよび各リビジョンのオーサリング態 Rig オブジェクト） |
| `rig/revisions/<revision>.json` | 任意、各リビジョンのオーサリング態 Rig 索引 |
| `cache/head/` | 任意、先頭リビジョンの削除・再構築可能なキャッシュ（起動高速化のみ、リビジョン識別には関与しない） |
| `thumbnail.png` | 任意、スタートページ用プレビュー画像（静止ポーズ、長辺 ≤ 256 px、開く際は未読） |

ドキュメントノード種別には、`source`（ソースレイヤーとグループ）、`generation-source` / `mesh-source`（生成・メッシュ入力スナップショット。旧 `placement-source` は読み込み時無視）、`layers`（可視性、論理削除、分類、親、メッシュ・テクスチャオーバーライド）、`settings`、`rig`（パラメータ、スケルトン、揺れ、シミュレーション、物理、ヒットエリア、モディファイアスタック）、`journal`（オーサリング編集ログ、オーバーライド除く）、`layout`（ユーザータグ、素材関連付け、生成状態）、`materials`（素材ライブラリ、フォルダと項目）、`document`（その他のトップレベル項目）があります。`layout` と `materials` は Layout 状態を含む場合のみ書き出されます。

## ノードとリビジョンのスキーマ

ノードおよびリビジョン索引は新規フィールドを含む場合のみスキーマを昇格させ、含まないノードは旧スキーマのままバイト単位で不変に保ちます。

| レベル | 対象ノード / 索引 | 導入フィールド |
| --- | --- | --- |
| ノード 1 | 下記新規フィールドを含まない全ノード | 基本フィールド |
| ノード 2 | `source` / 追加ソース、`layers`、`settings` | レイヤー浮動小数点 `rect`、`textureOverrides`、`atlas`、`atlasArrangement` |
| ノード 3 | `source` / 追加ソース | レイヤー 2×3 アフィン変換 `transform: [a, b, c, d, e, f]`（単位変換は非出力） |
| ノード 4 | `layout` / `materials` | リファレンス画像、リファレンスレイヤーとピン点、ペイント、素材キャンバスと参照マーク |
| ノード 5 | `clips` | `expressions`、`pose`、モーションクリップ `events` |
| ノード 5 | `rig` | `hitAreas`（ヒットエリア一覧） |
| ノード 5 | `settings` | `rig.eyeParts`（目構造補正） |
| ノード 6 | `rig` | `modifierStack`（明示順序モディファイアスタック、アルゴリズムバージョン、設定、休眠オーバーライド、入力フィンガープリント `inputFingerprint` 等） |
| ノード 6 | `clips` | 固定モーションが保持する安定ファイル名 `file` |
| ノード 7 | `clips` | 固定モーションのパラメータ範囲 `captured_ranges`（`{min, max, repeat}`） |
| ノード 8 | `clips` | モーション由来記録 `motionSources` |
| リビジョン 1 | リビジョン索引 | 外部ペイロードなし |
| リビジョン 2 | リビジョン索引 | 外部ログペイロード `payloads`（ログ内では `{"$payload": "<sha256>"}` 参照） |
| リビジョン 3 | リビジョン索引 | 固定点が参照する Rig オブジェクト一覧 `rig`（`rig/objects/` 内） |
| リビジョン 4 | リビジョン索引 | 外部シミュレーションベイク `bakes`（`rig` ノード内で `{"$bake": "<sha256>"}` 参照） |

読み込み側の対応上限は、汎用ノード 1–4、`settings` 1–5、`rig` 1–6、`clips` 1–8、リビジョン索引 1–4 です。未知のノード種別やより新しいスキーマに遭遇した場合はデータをサイレント破棄せずオープンを拒否します。

## 固定点・オーサリング態 Rig・バイナリエンコーディング

- **固定点（`rig_checkpoint`）**：ログエントリ `{op, v:1, authored:{header, frame, deformers, meshes}, issues}` により、オーサリング態 Rig 索引とマージ問題をログへ永続化します。参照オブジェクトは `rig/objects/` に格納されドキュメント内容の一部となります（仕組みは[ドキュメント層](DOCUMENT_LAYER.md#固定点と再生成マージ)参照）。
- **オーサリング態 Rig（`rig/revisions/`）**：先頭、各ブランチ末端、および固定点なしリビジョンのオーサリング態 Rig 索引を保存します（先頭にはメッシュからテクスチャページ/レイヤー/中立境界への対応、顔パラメータ、バインドキー `binding_key` を含む）。`-Dpsd2live.materializedRigs=false` で読み書きを無効化できます。インポートした CMO3 モデルはオーサリング態 Rig を書き出しません。
- **バイナリオブジェクトエンコーディング（`RigIrBinary` / `RigIrObjects`）**：フレーム、単一デフォーマ、単一メッシュごとのバイナリ IR（浮動小数点は生ビット保存）をバイト SHA-256 名で共有します。
  - `RigIrObjects.MIN_VERSION`（4）以降の全バージョンを読み込み互換とします。
  - バージョン 5 から浮動小数点配列のバイトプレーン配置で DEFLATE 圧縮率を高め、バージョン 6 でヒットエリアを追加、現在の最高バージョンは **7** です（モーションイベント・非パラメータトラック・トラック別フェードを保存。新規フィールドを含まないオブジェクトは互換維持のためバージョン 6 で書き出し）。
- **先頭キャッシュ（`cache/head/`）**：先頭リビジョンのスケルトンベイク（`skeleton-bake.bin`、上限 64 MB）とマニフェスト（revision、`Compiler.version`、`ProjectHeadCache.GENERATOR`、言語、`SkeletonRig.BAKE_VERSION` で検証）を保存します。オープン時に検証不一致なら破棄して完全構築へフォールバックします。`-Dpsd2live.headCache=false` で無効化できます。

## パック JSON と主要サブ構造

- **パック JSON（`PackedJson`、`document/bakes/<sha256>.bin`）**：シミュレーションベイク内の大型浮動小数点配列をロスレス格納します。マジック `P2LJ`、バージョン 1、ビッグエンディアン整数。長さ ≥ 8 の正規 float32 テキスト配列を JSON 内で `{"$f32": 連番}` に置き換え、生浮動小数点をバイトプレーン形式でテキスト末尾に添付します。
- **スケルトンサブ構造（`rigEdits.skeleton`）**：現行バージョンは **11**（アーカイブバージョン 2 とは独立）で、明示的 `connected`、`parameterOverride`、`mirror`、`ik`、`symmetryAxisX`、`savedPoses`、`ikTargets`、三角形補間による `manualWeights` を保存します。旧バージョン欠落時は既定値を補います。
- **テクスチャとアトラスフィールド**（詳細は[ドキュメント層](DOCUMENT_LAYER.md#レイヤー別サイズテクスチャアトラスペイント)参照）：
  - ソースレイヤー `rect: [left, top, width, height]`（浮動小数点キャンバス矩形、整数境界と一致時は非出力）。
  - `textureOverrides: {<レイヤー ID>: {density?, lock?, pin?: {page, x, y}}}`（`layers` ノード内）。
  - `atlas: {pageSize, maxPages, padding}` および `atlasArrangement: {fitStep, tiles: {<レイヤー ID>: {page, x, y, rotation?, footprint?}}}`（`settings` ノード内）。

## オーサリングログとソース画像スナップショット

順序付きログ `rigEdits.authoringJournal` にリプレイ可能な編集コマンドを記録し、旧版の静的フィールドは履歴ノードを書き換えずに元の順序で互換読み込みします。

- **通常・構造コマンド**：パラメータの作成/更新/削除、独立 Warp 作成（`warp`）、チャンネルおよびジオメトリキーフォーム編集（`canvas_geometry` v2 はスパース量子化差分を使用）をコミット順にリプレイします。
- **メッシュ作成と置換**：`canvas_mesh_create` は元生成入力に存在しない新規メッシュ、`canvas_mesh_rebuild` はトポロジ置換と補間元、`mesh_generation_baseline` はメッシュ生成ベースラインを記録します。
- **分割と削除**：生成モデルの分割は `art_primitive` に続けて `rig_checkpoint` を書き込みます。レイヤー完全削除は事前に固定点を書き込んだ上で `layer_delete` を記録します。旧版の `canvas_source_partition` / `canvas_depth_split` と論理削除 `deletedLayerIds`（および `layer_membership` 印）は互換読み込み専用です。
- **追加ソース画像スナップショット**：任意の `generationSource`（凍結された生成入力形状）と `meshSource`（明示的メッシュ再構築・唇輪郭入力）は現在の `source` と重複排除済み PNG blob を共有します。

## v1 互換・作業ディレクトリ・自動復旧

- **v1 移行**：v1（リビジョンごとの全体スナップショットが `workspace/<projectId>/history/snapshots/` に存在）もロスレスで開け、次回保存時に v2 へ自動アップグレードして同ディレクトリに `<名称>.v1.psd2live` バックアップを残します。
- **作業ディレクトリ最適化**：v2 を開く際は先頭リビジョンのみデコードし、他のリビジョンはオンデマンドでデコードします。作業ディレクトリの `archive/` ミラーは分割済み v2 ノードを再利用し、`history/journal/` と `history/bakes/` はリビジョン間でログとベイクをブロック共有します。PNG はハードリンクで再利用し再エンコードを避けます。
- **元ソースと復旧**：PSD/CMO3 インポート時に元バイト列を作業ディレクトリ `sources/<sha256>.<形式>` へコピーし、`workspace.json` に `originalSource` を記録します。自動復旧は `recovery.json`（schema `version: 1`）へ読み込み識別子、HEAD、永続ポーズ、タスク記録を書き込み、通常保存または破棄終了時に削除します。

## 検証境界と入口

- **検証境界**：オープン時にアーカイブバージョン（1 または 2）、マニフェスト、全ファイルおよびノードのハッシュ、スキーマ上限、ペイロード/ベイク/Rig オブジェクト参照、HEAD を検証します。重複エントリと越境パスを拒否し、展開上限は 1,000,000 エントリ・実展開データ 64 GiB です。
- **入口**：UI は PSD インポート（`Ctrl+Shift+O`）、開く（`Ctrl+O`）、保存 / 別名保存（`Ctrl+S` / `Ctrl+Shift+S`）。MCP は `project_save`、`project_save_as`、`project_open`、`history_checkpoint`、`history_list`、`history_checkout` を提供します。

実装：[ProjectArchive](../../../src/main/kotlin/io/github/psd2live/project/ProjectArchive.kt) · [ProjectFormatV2](../../../src/main/kotlin/io/github/psd2live/project/ProjectFormatV2.kt) · [ProjectRepository](../../../src/main/kotlin/io/github/psd2live/project/ProjectRepository.kt) · [WorkspaceStore](../../../src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)
