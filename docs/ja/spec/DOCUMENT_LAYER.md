<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DOCUMENT_LAYER.md) · [English](../../en/spec/DOCUMENT_LAYER.md) · [한국어](../../ko/spec/DOCUMENT_LAYER.md) · **日本語**

# ドキュメント層：ジェネレータ、オーバーライド、再構築の不変条件

[ドキュメント目次](../README.md) · [プロジェクト形式](PROJECT_FORMAT.md) · [デフォーマとパラメータ](DEFORMER_AND_PARAMETER_SPEC.md) · [モディファイアと手動編集](MODIFIER_AUTHORING_AND_APPLY.md)

PSD2Live はプロジェクトを「意図＋ユーザーオーバーライド」としてモデル化します。`PuppetModel` は永続状態ではなく、`WorkspaceDocument`（ソース画像、レイヤーオーバーライド、`RigEditOverlay`、設定、メッシュオーバーライド）から決定的な再構築とリプレイによって派生する結果です。

## ボーンスキニング

明示的なスタックでは、編集用の関節と静止空間のウェイトを `rigEdits.skeleton` に保存し、`skeleton.skin` の位置でスキニングを評価します。旧スタックには読み込み時にこのノードを追加します。スタックを持たない文書には以下の従来の再生順序が適用されます。バインド結果から診断と高度なランタイムに渡す折り畳まれた回転ボーンが得られます。

## コアインフラストラクチャ

| モジュール / クラス | 場所 | 責務 |
| --- | --- | --- |
| `ContentHash` | `:format-compile`（MIT） | 各部の正規テキストと IR 値の長さ区切り SHA-256 ハッシュ |
| `GeneratorGraph` | `:format-compile`（MIT） | ジェネレータの読み書き依存宣言、トポロジカルソート、非循環検証、単一所有者制約 |
| `GenerationCache` | `:format-compile`（MIT） | 入力内容ハッシュによる LRU キャッシュ。ミス時はロック外で計算 |
| `ThreeWayMerge` | `:format-compile`（MIT） | キー単位の 3 方向マージ：未変更はジェネレータ追従、ジェネレータ未変更はユーザー値保持、双方競合はユーザー値保持の上で報告 |
| `DocumentGenerators` | ルート `core` | プロジェクトのジェネレータ依存グラフ登録、無効化範囲計算、オブジェクト単位の出力再利用（`GeneratorReuse`） |
| `GeneratedOverrides` | ルート `core` | ジェネレータ所有キーフォームへの編集を `generated_override` として捕捉し、全ジェネレータ後に 3 方向マージ |
| `RigCheckpoint` / `RigRegeneration` | ルート `core` | オーサリング態 Rig の固定点、再生成 3 方向マージ、マージ品質レポート |
| `MaterializedRigStore` | ルート `project` | リビジョン単位でのオーサリング態 Rig オブジェクトの保存と再利用 |

`:format-compile` のフレームワークコンポーネントは MIT ライセンスを維持し、いかなる GPL モジュールにも依存しません。

## ジェネレータ依存グラフとリプレイ順

`DocumentGenerators.graph` はプロジェクト再構築を順序付きノードに分解します（オブジェクト ID 規約：`document:<部>`、`rig:<段階>`、`parameter:<ID>`、`keyform:<warp|mesh>:<対象>@<パラメータ>`）。

| ノード | 主な読み取り | 所有する出力 |
| --- | --- | --- |
| `rig.footprints` | ソース画像、設定、レイヤー別メッシュ設定 | `rig:footprints` |
| `rig.scaffold` | `rig:footprints`、レイヤー分類、設定、スケルトン定義 | `rig:scaffold` |
| `mesh:<レイヤー>` | `rig:scaffold`、該当レイヤーピクセル、分類、メッシュ設定 | `rig:mesh:<レイヤー>` |
| `rig` | 各レイヤーメッシュ、`rig:scaffold`、ソース画像、設定、分類 | `rig:base` |
| `skeleton` | `rig:base`、スケルトン定義 | `rig:skeleton` |
| `journal` | `rig:skeleton`、オーサリング編集ログ | `rig:authored` |
| `skeleton.skin` | `rig:authored`、スケルトン定義（ログ配置のボーンバインドメッシュのみ） | 該当メッシュのボーン・ポーズパラメータ上のキーフォーム |
| `swing:<ID>` | `rig:authored`、該当揺れ設定 | 揺れパラメータおよび対象 Warp 上のキーフォーム |
| `simulation:<ID>` | `rig:authored`、該当シミュレーション設定とベイク | モードパラメータおよびベイク対象メッシュ上のキーフォーム |
| `interiorEffect:<ID>` | `rig:authored`、内部造形設定 | 効果パラメータと対象メッシュ軸 |
| `overrides` | 全生成キーフォーム、オーバーライド記録、ジェネレータ集合 | `rig:final` |
| `seeThrough` | `rig:final`、透け設定 | `rig:seeThrough`（眉目の透け複製と前髪窓抜き） |
| `physics` | `rig:final`、`rig:seeThrough`、生成パラメータ、物理・スケルトン設定 | `physics` |
| `motions` | `rig:final`、`rig:seeThrough`、`physics`、モーション・スケルトン設定 | `motions` |

主な不変条件：

- **単一所有者**：同一パラメータが複数のジェネレータに宣言された場合、先に宣言した側が所有権を保持し、競合はジェネレータが報告します。
- **トポロジカルリプレイ**：`RigEditOverlay.applyTo` は 2 段階で動作します。まずオーサリング段階（`replayAuthored`）を完了し、次にグラフのトポロジカル順で `skeleton.skin`、揺れ、シミュレーション、内部造形、オーバーライドマージ、透け複製、遅延パネル編集（`finish`）を実行します。
- **最小無効化集合**：`DocumentGenerators.stale(before, after)` は変更箇所を読み取るノードとその下流のみをマークします。実行時はさらに `GeneratorReuse` がオブジェクト単位の読み取り集合に基づき、未変更ジェネレータの出力パッチを再利用します。
- **透け複製の境界**：`SeeThroughLayers` は完成 Rig 段階でのみ複製と前髪窓抜きを生成します。複製はオーサリング態 Rig に存在せず、それを参照するドキュメント編集は `generated_copy` で拒否されます。プレビュードラッグ時は `SeeThroughLayers.refresh` で外観を同期します。

## 固定点と再生成マージ

ログのリプレイには安定した基礎生成結果が必要です。生成入力が変化したときやログが閾値に達したとき、システムは固定点（`rig_checkpoint`）を用いて、変化後の基礎 Rig 上で古いログをリプレイする事態を避けます。

- **再生成マージ**：生成設定、レイヤー分類、スケルトン、親/描画順オーバーライド、または分割によって基礎 Rig が変化した（`G → G′`）場合、旧基礎 `G`・新基礎 `G′`・現在オーサリング態 `M` で 3 方向マージ（`RigRegeneration.merge`）を行い、結果と `G′` スナップショットを `rig_checkpoint` に書き込みます。マージ上の問題は `RegenerationQuality` 経由で `workspace_inspect` の `quality.regeneration` に出力されます。コミット前に `workspace_preview_regeneration` で試運転できます。
- **定期固定点**：生成モデルの初回編集時、および最後の固定点から `RigEditOverlay.CHECKPOINT_INTERVAL`（32）件のログに達した時点で、今回の新規エントリの直前に現在のオーサリング態 Rig の固定点を自動書き込みします。以降の構築は最後の固定点から後続エントリのみをリプレイし、基礎 Rig は再生成しません。
- **仕上げ段階の不変性**：固定点を経由しても、`generated_override` と遅延パネル編集はログ全体を走査し、全ジェネレータ後に適用されます。
- **プリセット設定ドラフト**：UI のスライダー、数値欄、トグルは `WorkspaceSettingsIntent.patchSettings` と `WorkspaceSettingsDraft` で連続サンプルを集約し、コミット時に `WorkspaceDraftQueue` とランタイム CAS を経て単一の履歴ノードとして公開します。変更がなければ履歴を追加しません。

## 生成結果オーバーライド

- **捕捉規則**：編集対象キーフォームの座標に既定値から外れたジェネレータ所有パラメータが含まれる場合、コミット時に `GeneratedOverrides.capture` が `generated_override` に書き換えます（キャンバスジオメトリ、ベジェ、回転補正、キーフォーム `set`、チャンネルキーフォームに対応）。既定値での編集は静止形状に作用するため通常ログとして記録されます。
- **書き換え非対応の操作**：子の位置保持編集、生成グリッド点をまたぐコピー/ペースト、ジェネレータ軸上のキー追加/削除はオーバーライドとして表現できないため、記録時に `GeneratedOverrides.ownedWrites` が拒否します。
- **パラメータの取り込み**：別オブジェクトで生成パラメータを使う場合、`GeneratedParameterAdoption` がまず現在定義でそのパラメータをログに作成し、以降ドキュメント所有としてジェネレータが流用します。
- **問題報告**：リプレイ時に未適用となったオーバーライドは `GeneratedOverrideIssue`（`conflict` または `orphaned`、理由は `missing_keyform` / `shape_mismatch` / `superseded`）として記録され、`GeneratedOverrideQuality`（バージョン 4、ドメイン `overrides`）により構造化所見（`GENERATED_OVERRIDE_CONFLICT`、`GENERATED_OVERRIDE_ORPHANED`、`SUPERSEDED_ENTRY_SKIPPED`、`SEE_THROUGH_DROPPED`）へ変換され、インスペクタと `workspace_inspect` の `quality.overrides` に表示されます。

## 決定性・キャッシュ・段階境界

- **決定的な ID**：ID 未指定の新規オブジェクトは `StableIds` がリクエスト内容から決定的に導出します（重複時は `_2`、`_3` を付与）。目や唇の変形パスはメッシュ ID とロールから導出し、ランダム UUID は禁止です。
- **Rig 段階キャッシュ**：`RigBuilder.build` はフットプリント（`footprint`）、骨格、デフォーマ（`deformers`）、顔前傾（`lean`）、レイヤー別メッシュ（`mesh:<レイヤー>`）、チャンネル（`channels`）、唇（`lips`）、バインド済みスケルトン（`bound`）に分かれ、`RigStageCache` が各段階の最小読み取り集合と `RasterDigest` でキャッシュします。
- **未バインド Rig とスケルトンキャッシュ**：`RigBuilder` はまずキャンバス単位オフセットの未バインド Rig を出力し、その上でスケルトンをベイクしてから、`UvBinding` / `LayerTexture` で現在のアトラスページ UV へ写像します。アトラス配置変更ではスケルトン再ベイクは発生しません。
- **スケルトン 2 段階キャッシュ**：`SkeletonRig` は読み取り集合ごとに全体ベイク（`BAKE_VERSION = "skeleton-7"`）と単一メッシュスキニング（`SKIN_VERSION = "skin-4"`）をキャッシュし、関節細分化（`SkeletonMeshRefine`）も独立キャッシュします。ARAP は逆 Cuthill-McKee 並べ替えとエンベロープ Cholesky 分解を用い、並列サンプリング後に確定順で書き戻すため、スレッド数に依存しません。
- **ログ配置のメッシュ**：ボーンバインドされているがログで非ボーンデフォーマ配下に置かれたメッシュ（`SkeletonCanvasSkin`）は、ベイク段階では親付け替えを行わず関節細分化と溶接のみ保持し、ログ後の `skeleton.skin` ノードでキャンバス空間評価して最終親空間へ逆写像します。
- **モーションと書き出しキャッシュ**：生成モーションはプリセットとスケルトン定義で `GenerationCache` に接続されます。`Moc3Target` は未変更の物理/モーションサイドカーテキストをキャッシュします。エディタプレビューは遅延ストライプ PNG エンコード（`AtlasPage.previewPng`）、書き出しは正規 PNG エンコード（`AtlasPage.png`）を使いますが、デコード後のピクセルは完全一致します。

## レイヤー別サイズ・テクスチャアトラス・ペイント

- **キャンバス矩形とラスターの分離**（`core/LayerSpace.kt`）：キャンバス上の位置は浮動小数点 `rect`、ソース解像度はラスター `W×H` で決まり、ネイティブ密度はその比です。解析・分類・輪郭抽出は `meshTrace = CANVAS` ではキャンバス解像度ビュー（`CanvasDensityLayer`）を読み、`meshTrace = TEXTURE`（新規プロジェクト既定）ではメッシュ輪郭のみ元テクスチャ密度を読みます。サイズ上限（`LayerSizeBudget`）：単一レイヤーのラスターとキャンバスビューは各 ≤ 16 MP、ネイティブ密度は各軸 ≤ 256 px/単位、矩形は各軸 ≥ 0.5 単位。
- **アトラスレイアウト**（`AtlasLayout`、`project/AtlasArrangement.kt`）：自動配置はドキュメント内容のみで決まる決定的な MaxRects（`RectPack`）を使用します。保存済み配置（`atlasArrangement`）がある場合は競合しないタイルを元の位置に維持し、回転およびメッシュ占有セル単位の配置（`atlas_pack`）に対応します。ドラッグや密度調整で維持対象タイルが押し出される場合、`WorkspaceTextureEdits.requireKept` が `tile_collides` でコミットを拒否します。
- **レイヤー全体変形**（`layer_transform`）：レイヤーフレーム（境界と `rect`）がピクセルと UV を固定し、2×3 アフィン変換 `LayerTransform` はレイヤーに記録されてオブジェクトモードのジオメトリ記録として表示されます。基礎 Rig の再生成は引き起こしません。
- **ペイントと画像差し替え**（`core/PaintSpace.kt`、`core/LayerImageReplace.kt`）：ペイントはレイヤー自身のラスター密度空間で行い、キャンバス解像度へダウンサンプリングしません。メッシュ維持のペイントおよび画像差し替えはピクセルのみ置き換えて必要に応じ生成入力を凍結し、既存メッシュ・キーフォーム・バインドを変更しません。

## 分割のマテリアライズと旧版リプレイ境界

- **分割のマテリアライズ（`art_primitive`）**：ポリゴン・連結成分・前後レイヤー分割は元レイヤーをパーツレイヤーへ置換し、再生成 3 方向マージで元メッシュへのユーザー編集をパーツへ移行した上で、`art_primitive` の直後に `rig_checkpoint` を書き込みます。生成由来の元メッシュはバージョン 2 宣言（`authored` 空、パーツは以降の基礎生成とマージに参加）、ログ作成の非生成メッシュはバージョン 1（パーツは完全データを持つユーザーオブジェクト）として記録します。置換済みのレイヤーやメッシュ ID を参照した場合はエラーを返し、現在の代替 ID を列挙します。
- **旧版リプレイの隔離（`core.legacy`）**：固定点を含まない旧ログ（旧形式静的フィールド、バージョン 1 またはオーサリングデータ付きバージョン 2 の `art_primitive`、旧生成移行記録 `rig_generation_*` / `rig_mesh_activation`、旧分割記録 `canvas_source_partition` / `canvas_depth_split`）は `core.legacy`（`ArtPrimitiveReplay`、`ReplayCheckpoints`、`RigGenerationMigration`、`RigGenerationJournal`、`RigGenerationFrames`、`RigGenerationScaffold`、`RigGenerationTextures`、`RigMeshActivation`、`StubTolerance`、`VanishedParent`）で互換リプレイします。読み込みや履歴切替で旧記録は書き換えず、そのログを引き継ぐ初回編集時に旧ログ末尾へ自動で固定点を書き込み、以降は旧版リプレイ経路に入りません（境界は `LegacyReplayBoundaryTest` で保護）。

## 内部造形ジェネレータ

任意の `interiorEffect:<id>` ノードはオーサリングログの後、生成結果オーバーライドの前に実行されます。

- `NativeInteriorEffect` は `rigEdits.interiorEffects` にレシピ、ネイティブブレンドフィールド、物理グループを保存します。
- 既存の入力パラメータは読み取り専用であり、生成パラメータと対象メッシュ軸は単一所有者規則に従います。レシピ変更は無効化伝播に参加します。
- UI と MCP は `interior_put` と `interior_delete` を共用し、一時プレビューはドキュメントに書き込みません。無効化または失効した効果の未使用独自パラメータは、書き出し用コピーでのみ整理されます。
