<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DOCUMENT_LAYER.md) · [English](../../en/spec/DOCUMENT_LAYER.md) · [한국어](../../ko/spec/DOCUMENT_LAYER.md) · **日本語**

# ドキュメント層：状態、構築経路、生成コンテンツ

[ドキュメント目次](../README.md) · [プロジェクト形式](PROJECT_FORMAT.md) · [デフォーマとパラメータ](DEFORMER_AND_PARAMETER_SPEC.md) · [モディファイアと手動編集](MODIFIER_AUTHORING_AND_APPLY.md)

プロジェクトの実体は `WorkspaceDocument` です。原画、オーサリングリグ、テクスチャアトラス、そしてその上に生成されるすべての設定を含みます。`PuppetModel` は永続状態ではなく、ドキュメントから構築されます。編集はドキュメント自体を変更するため、リプレイする編集ジャーナルはありません。ジャーナルが残るプロジェクトは、開く前に[変換](PROJECT_FORMAT.md#旧-v1--v2-互換性と変換)されます。

## ドキュメントの状態

| 部分 | 内容 |
| --- | --- |
| `source` とその上書き | `assets` を参照するソースレイヤーと、レイヤーごとの分類・表示・親・メッシュ設定 |
| `assets`（`AssetPool`） | すべての画像とベクター描画 |
| `scene`（`SceneState`） | オーサリングリグ：パーツ、デフォーマ、ArtMesh、パラメータとそのツリー、キーフォーム、グルー、変形パス、頂点グループ、参照画像 |
| `atlas`（`AtlasState`） | パッキングのモードと設定、アイランド単位の上書き、求解済みレイアウト |
| `rigEdits`（`RigEditOverlay`） | シーン上に生成される、またはシーンと並んで保持される内容：モディファイアスタック、スケルトン、スイング、シミュレーション、内部造形、生成キーフォームの上書き、モーション、物理、表情、ポーズ |
| `settings`、`layout` | 生成・書き出し設定、タグ、生成状態、参照レイヤー |

ArtMesh のテクスチャ座標は、アトラスページではなく素材のピクセルを単位とします。そのため、アトラスを再パックしてもシーンは変わりません。

## 構築経路

`WorkspacePreviewBuilder` は次の 3 つの経路のいずれかでモデルを構築します。

| ドキュメント | 経路 |
| --- | --- |
| シーンに内容があり、モディファイアのインスタンスがない | `PSD2LivePipeline.buildPreviewFromScene` がシーンをアトラスに対応付けます。`RigBuilder` は実行しません。 |
| それ以外でモディファイアスタックがある | `RigModifierPipeline` がシーン（メッシュがまだない場合は原画）から土台を構築し、その上でモディファイアを評価します |
| シーンもスタックもない | `RigBuilder` が原画と設定からリグを生成します |

- **シーンへの追加**：スタックがなく、アトラスが `EXTERNAL` でない場合、最初の経路はシーンにまだ含まれない内容を追加します。まずスケルトン、次にスイング・シミュレーション・内部造形、続いてそれらのキーフォームに対するユーザーの上書き、最後に前髪の上に重ねる透け複製です。
- **モディファイアスタック**：ステージ、手動編集、適用については[モディファイアと手動編集](MODIFIER_AUTHORING_AND_APPLY.md)を参照してください。`RigModifierPipeline` は `rigEdits` 内のスイング・シミュレーション・内部造形を拒否します。スタックでは、スイングとシミュレーションはモディファイアとして扱います。

## 編集の反映先

- **シーン**：モディファイアのインスタンスがない場合、編集は `SceneMutations` と `SceneCommandApplier` を通じて `scene` を直接変更します。
- **モディファイアのステージ**：インスタンスがある場合、編集はそれを行ったステージに記録されます。どのモディファイアにも属さない編集はシーンに反映します。
- **上書き**：スイング・シミュレーション・内部造形が生成するキーフォームの編集は、上書きとして保持します。[生成結果オーバーライド](#生成結果オーバーライド)を参照してください。
- **透け複製**：`SeeThroughLayers` は前髪の上に重ねる眉と目の複製を構築のたびに作り直します。複製を参照する編集は `generated_copy` で拒否します。
- **内部造形のあるメッシュ**：静止形状やトポロジーを変える編集を行うと、同じステップで効果を再ベイクします。

## ボーンスキニング

- **スタックがある場合**：`rigEdits.skeleton` が関節と静止空間ウェイトを保持し、`skeleton.skin` インスタンスがスタック内のどこでジオメトリに作用するかを決めます。このモディファイアより前に作られたスタックには、削除または適用済みでない限り、プロジェクトの読み込み時にインスタンスを追加します。
- **スタックがない場合**：シーンにボーンがまだ含まれていなければ、`SkeletonRig` がスケルトンをモデルにベイクします。

## ジェネレータと所有権

`DocumentGenerators.graph` は、ドキュメントのジェネレータと、それぞれが読み取るもの・所有するものを一覧にします。スイング・シミュレーション・内部造形の実行順を決め、ユーザーが編集するキーフォームをどのジェネレータが所有するかを示します。何を再構築するかは決めません。オブジェクト名は `document:<部分>`、`rig:<段階>`、`parameter:<id>`、`keyform:<warp|mesh>:<対象>@<パラメータ>` です。

| ノード | 読み取り | 所有 |
| --- | --- | --- |
| `rig.footprints` | 原画、設定、レイヤー別メッシュ設定 | `rig:footprints` |
| `rig.scaffold` | `rig:footprints`、レイヤー分類、設定、スケルトン | `rig:scaffold` |
| `rig.meshes`、またはレイヤー別の `mesh:<layer>` | `rig:scaffold`、レイヤーのピクセル、分類、メッシュ設定 | レイヤーのメッシュ |
| `rig` | レイヤーのメッシュ、`rig:scaffold`、原画、設定、分類 | `rig:base` |
| `skeleton` | `rig:base`、スケルトン | `rig:skeleton` |
| `journal` | `rig:skeleton` | `rig:authored`（ユーザーの編集を含むリグ）。名前は以前の編集ジャーナルに由来します。 |
| `swing:<id>` | `rig:authored`、スイング設定 | 自身のパラメータと、対象ワープ上のそのキーフォーム |
| `simulation:<id>` | `rig:authored`、シミュレーション設定とベイク | 自身のパラメータと、ベイク済みメッシュ上のそのキーフォーム |
| `interiorEffect:<id>` | `rig:authored`、効果設定、ソースパラメータ | 自身のパラメータと、対象メッシュ上のそのキーフォーム |
| `modifier:<id>` | 直前のステージ、モディファイア設定 | 直近の評価でモディファイアが書き込んだ内容 |
| `overrides` | 生成されたキーフォーム、上書き記録 | `rig:final` |
| `seeThrough` | `rig:final`、設定 | `rig:seeThrough` |
| `physics` | `rig:final`、`rig:seeThrough`、生成パラメータ、物理、スケルトン | `physics` |
| `motions` | `rig:final`、`rig:seeThrough`、`physics`、モーション、スケルトン | `motions` |

- **単一所有者**：2 つのスイングまたはシミュレーションが同じパラメータやキーフォームを主張した場合、先のものが所有し続けます。所有者のいるものを内部造形が主張すると拒否します。後段のモディファイアは、自身が書き換えたものを引き継ぎます。
- **再利用**：スイング・シミュレーション・内部造形は、自身の設定と、読み取るリグの部分だけに依存します。どちらも変わらなければ、`GeneratorReuse` が前回の出力を再び適用します。

## 再生成

- **スタックなしの `rig_generate`**：原画からリグを生成し、シーンへマージします。既存のメッシュは ID・ジオメトリ・親を保ち、前回の生成後に配置したレイヤーにはメッシュを作成します。画像を差し替えたレイヤーはメッシュを作り直します。生成したパーツ・デフォーマ・パラメータは同じ ID のものを、生成したキーフォームは同じ対象のものを置き換えます。それ以外は残り、参照画像・当たり判定・モーション・物理も残ります。グルー・変形パス・頂点グループ・パラメータリンクは新しいリグのものになるため、手動で作成したものは失われます。
- **スタックありの `rig_generate`**：メッシュのないレイヤーにメッシュを作成し、まだどのモディファイアも担当していないメッシュに対して、プリセットグループがモディファイアを追加します。
- **レシピ**：スタックのないプロジェクトで `changes.rig` を変更すると、原画からシーンを作り直します。引き継ぐのは参照画像だけで、シーンの手動編集は引き継ぎません。
- **分類**：生成済みレイヤーの新しい分類は `pendingClassifications` に保持され、次の `rig_generate` で反映されます。
- **互換性のために残しているもの**：`rig_update_generation` は受け付けますが何も変更しません。`workspace_inspect` の `quality.regeneration` に検出項目が出ることはありません。

## 生成結果オーバーライド

- **記録**：スイング・シミュレーション・内部造形のパラメータが既定値から外れたキーフォームを編集すると、`generated_override` として `rigEdits.generatorOverrides` に記録します。記録には編集時点の生成形状とユーザーの形状を含みます。ジオメトリ、ベジェハンドル、キーフォームの `set`、不透明度、描画順、色が対象です。モディファイア出力の補正はスタックに保存します。
- **マージ**：ジェネレータの実行後、`GeneratedOverrides` が制御点・頂点・チャンネル成分ごとに各記録をマージします。ユーザーが変更していない点はジェネレータに従い、ジェネレータが変更していない点はユーザーの値を保ちます。双方が変更した点はユーザーの値を優先し、競合として報告します。
- **拒否する編集**：`GeneratedOverrides.ownedWrites` は、上書きとして表せない編集を拒否します。子の位置を保つ編集、生成キーフォームからのコピーまたはそこへのコピー、ジェネレータ自身のパラメータへのキーの追加・削除です。
- **生成パラメータ**：ジェネレータが追加したパラメータは単独では削除できません（`owned_by_generator`）。代わりにジェネレータを削除してください。
- **報告**：`workspace_inspect` の `quality.overrides` は、`GENERATED_OVERRIDE_CONFLICT`、`GENERATED_OVERRIDE_ORPHANED`（理由は `missing_keyform` または `shape_mismatch`）、前髪の上の複製を作れなかった場合の `SEE_THROUGH_DROPPED` を列挙します。いずれも編集や書き出しを妨げません。

## 決定性とキャッシュ

- **決定論的 ID**：リクエストが ID を指定せずにリグオブジェクトを作成する場合、`StableIds` がリクエスト自体から ID を導きます。使用済みの ID には `_2`、`_3` などを付けます。同じドキュメントへの同じリクエストは同じ ID になるため、ドライランとそのコミットは一致します。
- **リグの段階**：`RigBuilder` は段階（`footprint`、`deformers`、`lean`、`mesh`、`channels`、`lips`、`bound`）に分かれて実行されます。`RigStageCache` は各段階が実際に読み取る内容だけをキーとして出力を保持するため、1 つのレイヤーのメッシュ設定を変えると、そのレイヤーのメッシュだけを作り直します。
- **スケルトン**：スケルトンは、`UvBinding` がリグをアトラスページに対応付ける前にベイクします。そのため、アトラスを再パックしても再ベイクは起きません。`SkeletonRig` は全体のベイクとメッシュごとのスキニングを、`SkeletonMeshRefine` は関節に追加した頂点をキャッシュします。
- **モディファイアスタック**：`WorkspaceBuildPlanner` が、再構築時にどのモディファイア出力のキャッシュを確認してよいかを決めます。各キャッシュは自身の完全なキーも比較します。
- **アトラス**：`AtlasBuildCache` は求解・ベイク済みのページを保持します。キーに静止位置・デフォーマ・キーフォーム・パラメータを含まないため、それらを編集してもアトラスは再パックされません。
- **モーションと書き出し**：`MotionPresets` は生成モーションをスケルトンと設定ごとに、`Moc3Target` は変更のない物理・モーション・表情ファイルをキャッシュします。エディタのプレビューは高速にエンコードした `AtlasPage.previewPng` を、書き出しは `AtlasPage.png` を使い、ピクセルは同一です。

## レイヤー別サイズ・テクスチャアトラス・ペイント

- **キャンバス矩形とラスタ**（`LayerSpace`）：レイヤーのキャンバス上の位置は浮動小数の `rect` で、ラスタサイズとは独立しています。両者の比がレイヤーの密度です。解析と分類はキャンバス解像度のレイヤー（`CanvasDensityLayer`）を読み取ります。`meshTrace = CANVAS` ではメッシュ輪郭も同様で、新規プロジェクトの既定である `TEXTURE` ではレイヤー自身のピクセルで輪郭をたどります。制限（`LayerSizeBudget`）：ラスタとキャンバスビューは各 16 MP 以下、密度は軸ごとに 256 px/単位以下、矩形は軸ごとに 0.5 単位以上。
- **アトラスモード**（`AtlasMode`）：`AUTO` はシルエットが変わると再パックします。`MANUAL` は既存の配置を保ち、`atlas_set_tile` と `atlas_pack` はこのモードに切り替えます。`EXTERNAL` は `atlas_take_over` を実行するまで、読み込んだモデルのページをそのまま使います。パッキングはすべて `AtlasEngine` を通ります。維持するタイル同士が衝突する、またはページからはみ出す編集は、`WorkspaceTextureEdits.requireKept` が `tile_collides` で拒否します。
- **レイヤー全体の変換**（`layer_transform`）：レイヤーのメッシュを移動し、2×3 アフィン `LayerTransform` をレイヤーに保存します。ピクセル、アトラスタイル、テクスチャ座標は変わらず、生成処理はこの変換を読み取りません。
- **ペイント**（`PaintSpace`）：レイヤー自身のピクセル上で、レイヤーの密度のまま描画します。
- **画像の差し替え**（`LayerImageReplace`）：レイヤーはキャンバス矩形を保ち、`rebuild_mesh` を指定しない限りメッシュも保ちます。生成済みレイヤーには印を付け、次の `rig_generate` でメッシュを作り直せるようにします。

## レイヤーの分割

- **ポリゴン・連結成分・曲線**（`source_split_polygon`、`source_split_components`、`source_split_curves`）：分割した各部分が元のレイヤーに置き換わります。それぞれが素材と新しいメッシュを持ち、親デフォーマ・パーツ・描画順を引き継ぎます。元のメッシュのキーフォーム、変形パス、頂点グループ、グルーは引き継ぎません。当たり判定とモディファイアの対象は各部分へ移ります。
- **前後分割**（`source_split_depth`）：前後のスライスはどちらもメッシュとピクセルを複製し、頂点ごとに溶接します。キーフォーム、変形パス、頂点グループ、グルーは後ろのスライスに移ります。

## 内部造形

内部造形は、モディファイアスタックのないプロジェクトで使います。

- `NativeInteriorEffect` は 1 つのメッシュのレシピ、ベイク済みブレンドシェイプ、物理グループを `rigEdits.interiorEffects` に保持します。
- 既存のソースパラメータは読み取るだけで、効果が所有するのは自身が作成したパラメータです。
- UI と MCP は `interior_put` と `interior_delete` を共用します。エディタで効果を試しても、ドキュメントには何も書き込みません。
- メッシュ、ピクセル、ソースパラメータのいずれかが変わった効果は適用せず、書き出し時に報告します。無効または失効した効果だけが使うパラメータは書き出しコピーから除きますが、プロジェクトからは除きません。

実装：[WorkspaceDocument](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/WorkspaceDocument.kt) · [WorkspacePreviewBuilder](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/media/WorkspacePreviewBuilder.kt) · [WorkspaceDocumentEdits](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/commands/WorkspaceDocumentEdits.kt) · [DocumentGenerators](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/rig/DocumentGenerators.kt) · [GeneratedOverrides](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/rig/GeneratedOverrides.kt) · [WorkspaceGenerationEdits](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/edits/WorkspaceGenerationEdits.kt)
