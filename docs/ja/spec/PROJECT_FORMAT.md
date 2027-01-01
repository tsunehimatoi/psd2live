<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/PROJECT_FORMAT.md) · [English](../../en/spec/PROJECT_FORMAT.md) · [한국어](../../ko/spec/PROJECT_FORMAT.md) · **日本語**

# プロジェクト形式 v3

[ドキュメント目次](../README.md) · [ドキュメント層](DOCUMENT_LAYER.md) · [アルゴリズムプラグインプロトコル](ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP 契約](../agent/MCP_AUTHORING.md)

`.psd2live` は非暗号化のプロジェクトコンテナであり、編集を継続するために必要な全ソース素材・編集状態・分岐履歴・軽量埋め込みプラグインを内包し、外部の元 PSD パスに依存しません。書き出しレポート `.psd2live.json` はプロジェクトアーカイブではありません。

## コンテナ符号化と差分保存

- **外層 `STORED` ZIP**：v3 外層 ZIP の全エントリは `STORED` 方式で書き込まれ、二重圧縮を排除しつつ O(1) のランダムシークを実現します。エントリは名前順に整列し、`manifest.json` を常に末尾へ配置します。クラシック ZIP 上限を超える場合は自動で ZIP64 を使用します。
- **Seekable Zstd Packfile**：コンテンツアドレス指定のオブジェクトは `objects/pack/pack-<id>.p2lp`（データフレーム）および `.p2li`（256 バケットファンアウト整列インデックス）に格納されます。フレーム圧縮には Zstd を使用し、ネイティブ JNI が利用できない場合は純 JVM Deflate へ自動フォールバックします。浮動小数点配列は IEEE-754 バイトシャッフル（`BINARY_FLOAT_JSON`）で圧縮率を高めます。
- **差分保存と自動再パック**：開いている v3 プロジェクトへの上書き保存では **Append-Only ZIP（末尾追記）** を使用し、未変更の大容量エントリ（元 PSD・既存 Packfile・`assets/` 等）を動かさずに新規差分オブジェクト・更新メタデータ・新 Central Directory・EOCD のみを末尾へ追記して差分検証します。Packfile 数が 8 を超える、ルーズオブジェクト比率が 20% を超える、または死領域比率が 20%（かつ 1 MiB 以上）を超えると自動で完全再パックされます。
- **アトミック確定とクラッシュ復旧**：完全書き換え・再パック時は同一ディレクトリの一時ファイルへ書き込み、`fsync` と全量 SHA-256 検証を経てアトミック置換します。末尾追記は確定済みバイト列を上書きせず、中断時は同一ディレクトリの復旧ジャーナルと EOCD 末尾スキャンにより直前の完全コミットへ自動切り詰め復旧します。

## アーカイブ構成（v3）

| パス | 内容 |
| --- | --- |
| `manifest.json` | 3 層バージョン統治マニフェスト、プロジェクト UUID、プラグイン参照、全エントリの SHA-256 一覧 |
| `objects/pack/pack-<id>.p2lp` / `.p2li` | コミット・ツリー・ドキュメントブロブ・ジャーナルチャンク・ベイクを格納する Seekable Zstd Packfile とインデックス |
| `objects/loose/` | 任意。Packfile 未統合のルーズオブジェクト |
| `history/index.p2li` | 事前計算済みのコミットトポロジー索引（`HEAD` のみ復号する高速コールドオープンを実現） |
| `refs/HEAD` | 現在のヘッドノード、アクティブブランチ、ノード順序 |
| `refs/heads/<ブランチ>` / `refs/tags/<タグ>` | Git 互換のブランチおよびタグ参照 |
| `refs/reflog.json` | 履歴復旧および GC 用の参照更新ログ |
| `plugins/index.json` | プロジェクト参照プラグイン一覧（埋め込みポリシーと外部宣言アーティファクト参照を含む） |
| `plugins/<sha256>.p2lplugin` | SHA-256 重複排除済みの軽量埋め込みプラグイン（上限 10 MB、必要時のみ遅延読み込み） |
| `source/original.psd` または `original.cmo3` | インポート元のオリジナルファイル（画像作成プロジェクトはルート履歴から PSD を合成） |
| `assets/` | 重複排除 RGBA ラスタ（PNG、透明ピクセル下の RGB を保持） |
| `auxiliary/` | 一時素材、観測ビュー対応、参照位置合わせ、タスク記録 |
| `workspace.json` | 永続 UI 状態、元ソース記述子、素材カタログ、タイムライン補助 |
| `images/<hash>.png` | ジャーナル画像 |
| `rig/objects/<sha256>.bin` | 確定ポイントおよびオーサリングリグのバイナリオブジェクト（`RigIrBinary`） |
| `rig/revisions/<revision>.json` | 任意。リビジョンごとのオーサリングリグ索引 |
| `cache/head/` | 任意。再構築可能なヘッドキャッシュ（読み込み高速化専用、リビジョン識別子には非関与） |
| `thumbnail.png` | 任意。スタートページ用サムネイル（静止ポーズ、長辺 ≤ 256 px、開く際は読み込まない） |

## 細粒度 Merkle ツリーとジャーナル分割

各リビジョンスナップショットはコンテンツアドレス指定の Merkle ツリーへ分割され、未変更サブツリーはコミット間でそのまま共有されます。

- **ルートツリー**：`document`、`source`（および追加ソース）、`layers`、`settings`、`layout`、`materials`、`rig`。
- **`rig` サブツリー**：`core`、`importedCmo3`、`modifierStack`（インスタンス単位で分割）、`meshSeeds`（レイヤー単位で確定されたコンテンツアドレス指定の基礎メッシュ）、`landmarks`（ファーストクラス `MetaRigLandmarks` 特徴ランドマーク）、`physics`、`warps`、`swings`、`interiorEffects`、`keyformSetEdits`、`hitAreas`、`clips`、`simulations`（外部化 `bakes` を含む）、`journal`、`overrides` に分割。
- **ジャーナル分割**：オーサリングジャーナルは 64 エントリ単位の `JOURNAL_CHUNK` として保存され、編集追記時に過去チャンクを書き換えません。
- **セッションアンドゥと軽量マイルストーン保存**：メモリ上のセッションアンドゥ（Session Undo）と永続マイルストーン（Milestone）を分離しています。既定の保存では軽量マイルストーンのみを書き出して一時ドラフトノードを省き、アーカイブサイズを大幅に削減します。全セッション履歴を残したい場合は保存設定またはプロジェクトストレージパネルで明示的に有効化できます。
- **4 台帳ストレージ統治と回収**：アーカイブ内のオブジェクトは埋め込みプラグイン・削除済みレイヤーのラスタ・確定リグオブジェクト・Merkle コンテンツチャンクの 4 台帳で到達可能性を追跡します。保存整理や回収を実行すると到達不能オブジェクトが自動削除され、ドッキング可能な **プロジェクトストレージ** パネルから容量内訳の確認とワンクリックでのキャッシュ削除／冗長回収を行えます。

## 3 層バージョン統治

`manifest.json` は 3 つの独立レイヤーで前方・後方互換性を管理します。

1. **コンテナバージョン（`containerVersion` / `minReaderVersion`）**：現在は `3`。非互換なコンテナまたは Packfile 構造変更時のみ増加し、`minReaderVersion` 未満のリーダーは読み込みを拒否してアップグレードを案内します。
2. **ケイパビリティ宣言（`requiredCapabilities` / `optionalCapabilities`）**：
   - `requiredCapabilities`（未知の値は厳格拒否）：`pack.zstd.v1`、`pack.deflate.v1`、`tree.rig-split.v1`、`journal.chunked.v1`、`encoding.binary-float.v1`。
   - `optionalCapabilities`（未知の値は安全に無視）：`cache.head.v1`、`index.history.v1`、`refs.git.v1`、`embedded_plugins_v1`。
3. **サブツリースキーマレジストリ（`schemaRegistry`）**：各論理サブツリー（`document`、`source`、`layers`、`settings`、`layout`、`materials`、`rig.core`、`rig.modifiers`、`rig.physics`、`rig.clips`、`rig.simulations`、`rig.journal`、`rig.overrides` など）ごとに独立した単調増加整数バージョンを管理し、サポート上限を超える場合はデータを黙って捨てず拒否します。

## 軽量埋め込みプラグインと外部専用重型プラグイン

v3 プロジェクトは `plugins/index.json` で 2 種類のプラグインを区別します。

- **軽量埋め込みプラグイン（`embed-if-lightweight`）**：非組み込みかつ 10 MB 以下のプラグインは保存時に `plugins/<sha256>.p2lplugin` へ遅延パッケージ化されます。開く際に事前展開せず、信頼済みかつ評価が必要な時だけ遅延読み込みします。履歴 GC または再パック時にどの到達可能コミットからも参照されないブロブを自動削除します。
- **外部専用重型プラグイン（`external-only`）**：AI モデル・Python ランタイム・10 MB 超のパッケージは `.psd2live` へ埋め込まず、プラグイン識別子・SHA-256 と宣言的 `externalArtifacts`（`artifactId`、`sha256`、`sourceRef`、`sizeBytes`、`kind`）のみ記録します。ローカル資源が未導入でも、マテリアライズ済み結果によりプレビュー・他部位編集・書き出しが可能です。

信頼検証と未信頼プラグイン承認フローは [アルゴリズムプラグインプロトコルと契約](ALGORITHM_PLUGIN_PROTOCOL.md#5-信頼レジストリと未信頼プラグイン確認) を参照してください。

## 確定ポイント・オーサリングリグ・中核サブ構造

- **確定ポイント（`rig_checkpoint`）**：オーサリングリグ索引とマージ問題をジャーナルへ永続化し、参照オブジェクトはドキュメント内容として `rig/objects/` に格納されます（[ドキュメント層](DOCUMENT_LAYER.md#確定ポイントと再生成マージ)）。
- **オーサリングリグ（`rig/revisions/`）**：ヘッドおよびブランチ先端のオーサリングリグ索引を保持し、オフラインプレビュー・マテリアライズ済みフォールバック・書き出しを支えます（`-Dpsd2live.materializedRigs=false` で無効化可）。CMO3 読み込みモデルでは出力しません。
- **バイナリオブジェクト符号化（`RigIrBinary`）**：SHA-256 で共有、バージョン 4–7 互換。バージョン 7 でモーションイベント・非パラメータトラック・トラック別フェードに対応（新規フィールドなしはバージョン 6 維持）。
- **パック済み JSON（`PackedJson`）**：マジック `P2LJ`、バージョン 1。シミュレーションベイク内の大規模 float32 配列を可逆保存します。
- **ヘッドキャッシュ（`cache/head/`）**：ヘッドリビジョンのスケルトンベイク（上限 64 MB）を保持し、リビジョンやコンパイラ版と不一致なら破棄して再構築します（`-Dpsd2live.headCache=false` で無効化可）。

## WAL クラッシュ復旧と未保存境界

- **ローカルワークスペース WAL（`refs/WAL`）**：コミットごとに CRC32 検証付き NDJSON 行（`<crc32>|<json>\n`）を追記します。異常終了後の再起動時は有効行を順にリプレイし、末尾の途中書き込み・破損行を自動無視します。正常保存時に切り詰めます。
- **復旧チェックポイント**：`recovery.json` に読み込み識別子・HEAD・永続ポーズ・タスクを記録し、正常保存または破棄終了時に削除します。
- **未保存境界（`*`）**：ソース画像・モデル編集・生成/書き出し設定・履歴切替・パラメータポーズ/ロック・スナップショット・キャンバス表示状態・素材・ワークスペース構成の変更は未保存扱いとなります。選択・カメラ・編集/プレビューモード・レイアウト・再生状態・リアルタイムフレームは対象外です。

## 旧 v1 / v2 互換性と無損失マイグレーション

- **ストリーミング無損失移行**：すべての v1・v2（全履歴ノード・リビジョンスキーマ）から v3 へ無損失アップグレードできます。トポロジー順に 1 リビジョンずつストリーミング復号・パックするためメモリ使用量を抑えます。
- **完全検証とアトミック確定**：一時 v3 ファイル作成後、全エントリの SHA-256 検証と再オープンによる HEAD（およびルート/サンプル）スナップショットの論理等価性確認を通過した場合のみ対象ファイルを置換します。
- **旧ファイルの扱い**：
  - **バックアップを残す（既定）**：元ファイルを `<ファイル名>.v1.psd2live` または `<ファイル名>.v2.psd2live` として保存し、いつでも元に戻せます。
  - **検証後に削除**：整合性と等価性検証がすべて通過した場合のみ旧ファイルを削除します。
  - **互換モードで開く**：ディスク上の旧ファイルを一切変更せず閲覧・編集できます。

## 検証境界と入口

- **検証境界**：オープン時にコンテナバージョン（1 / 2 / 3）、3 層統治宣言、全ファイル・オブジェクトハッシュ、参照整合性、HEAD を検証します。重複エントリとパストラバーサルを拒否し、展開上限は 1,000,000 エントリ・実展開サイズ 64 GiB です。
- **UI 入口**：PSD インポート（`Ctrl+Shift+O`）、開く（`Ctrl+O`）、保存 / 名前を付けて保存（`Ctrl+S` / `Ctrl+Shift+S`）、ドッキング可能な **プロジェクトストレージ** パネル（容量内訳の確認・キャッシュ削除・冗長回収）、および **設定 → プロジェクトと履歴** のマイルストーン／完全履歴方針・再パック・未使用ブランチ削除・コールド履歴統合。
- **MCP 入口**：`project_save`、`project_save_as`、`project_open`、`history_checkpoint`、`history_list`、`history_checkout`、および Git 履歴操作 `history_log`、`history_status`、`history_branch`、`history_tag`、`history_diff`、`history_cherry_pick`、`history_reset`、`history_squash`、`history_gc`。

実装：[ProjectFormatV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectFormatV3.kt) · [PackFileV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/PackFileV3.kt) · [MerkleTreeV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/MerkleTreeV3.kt) · [ProjectVersionGovernance](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectVersionGovernance.kt) · [ProjectEmbeddedPlugins](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectEmbeddedPlugins.kt) · [ProjectMigrationGateway](../../../modules/app-core/src/main/kotlin/io/github/psd2live/migration/ProjectMigrationGateway.kt) · [LegacyProjectConverter](../../../modules/app-core/src/main/kotlin/io/github/psd2live/migration/legacy/LegacyProjectConverter.kt) · [ProjectRepository](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectRepository.kt)
