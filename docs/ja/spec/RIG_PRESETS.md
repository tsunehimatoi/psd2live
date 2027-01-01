<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/RIG_PRESETS.md) · [English](../../en/spec/RIG_PRESETS.md) · [한국어](../../ko/spec/RIG_PRESETS.md) · **日本語**

# Rig プリセット設計：部位・基礎アルゴリズム・モジュール

[ドキュメント目次](../README.md) · [デフォーマとパラメータ](DEFORMER_AND_PARAMETER_SPEC.md) · [ドキュメント層](DOCUMENT_LAYER.md) · [PSD 素材と命名](PSD_LAYER_SPEC.md)

本ページでは、自動 Rig 生成を部位ごとの**基礎アルゴリズム**と積み上げ可能な**モジュール**へ分割する設計、および登録・レシピ保存・特徴フィッティング・リプレイ規則を定義します。

## コア概念

| 用語 | 意味 | コード記号 |
| --- | --- | --- |
| 部位（Area） | 1 枚のカードで管理する生成範囲（左右両側をまとめて扱う） | `RigArea` |
| 基礎アルゴリズム（Base） | 部位内で排他的な主アルゴリズム。ID は `<部位>/<名称>`、バージョンとノブを持つ | `RigBase` |
| モジュール（Module） | 部位内に積み上げ可能な独立機能。ID は `<部位>.<名称>` | `RigModule` |
| ノブ（Knob） | 基礎アルゴリズムやモジュールの調整値（単位、範囲、既定値、高度設定フラグ） | `RecipeKnob` |
| レシピ（Recipe） | プロジェクトで選択した基礎アルゴリズム、オフにしたモジュール、変更済みノブ、特徴ハンドル変位。`settings.rig` に保存 | `RigRecipe` |
| パーツロール（Part Role） | セマンティック部位内での細分化役割（ハイライト、下まつ毛、スカートなど） | `PartRole` |
| クイックプリセット | スタートページとプリセットパネルの一括構成（最小 / 標準 / フルなど） | `StartQuickPreset` |
| Rig 数値 | 従来基礎アルゴリズムのパラメータ最大幅テーブル | `RigTuning` |

## レジストリとレシピ規則

`modules/app-core/src/main/kotlin/io/github/psd2live/core/recipe/RigModules.kt` が唯一の正規レジストリです。

- **基礎アルゴリズム**：各部位の先頭は `<部位>/legacy` に固定され、新アルゴリズムをその後に登録し、末尾が新規プロジェクトの既定となります。
- **モジュールメタデータ**：各モジュールは重要度（`CORE` / `MAJOR` / `MINOR`）、依存（`requires`）、素材適用条件（`applies`）、追加パラメータ、オフ時のコスト見積もり、物理グループ、任意の旧スイッチ対応を宣言します。
- **旧スイッチを引き継ぐモジュール**：`eye.see-through`（`seeThroughEyes`）、`eye.jelly`（`physicsEyeJelly`）、`brow.see-through`（`seeThroughBrows`）、`mouth.outline`（`mouthOutlineEnabled`）。これらは独立ノブを持たず従来の設定キーを直接読み書きします。
- **コスト計測**：モジュール有効時は `ModuleCost.measure` が生成後 Rig から追加パラメータ・キーフォーム・ブレンドシェイプ・物理グループ数を実測します。無効時は見積もり値を表示します（パネル上に `≈` 表示）。

### レシピ保存と互換性

- **新規プロジェクト**：`settings.rig` を書き込みます（空オブジェクト `{}` はすべて既定基礎アルゴリズム＋適用可能モジュール全有効）。既定値と異なる項目（無効モジュールと変更値）のみ永続化します。
- **旧プロジェクト**：`settings.rig` キーがない場合は `RigRecipe.Legacy`（すべて `legacy` 基礎アルゴリズム、旧スイッチモジュールのみ）として読み込み、生成結果とリビジョン識別子の不変性を保ちます。`rig: {}` で取り消し可能なアップグレード、`rig: null` で旧レシピへ戻せます。
- **変更パッチ（`changes.rig`）**：UI と MCP `settings_update` が同一経路を共用します。
  - `bases: {<部位>: {base, values}}`（`null` で既定復元）。
  - `modules: {<モジュール>: {on, values}}`（`null` で有効化＋既定値復元）。
  - `moves`（特徴ハンドルのピクセル変位）と `eyeParts`（目構造補正）。
  - 未知 ID・範囲外数値・不正キーはコミット時に拒否します。旧/新プロジェクト読み込み時は未知フィールドをスキップし数値を合法範囲へクランプします。
- **再構築とリプレイ**：レシピは生成設定の一部として `RigBuilder.stageConfig` と `RigGenerationChange` に入ります。レシピ変更は基礎 Rig の再生成と現在オーサリング態との 3 方向マージ、`rig_checkpoint` 書き込みを引き起こします。

## 部位とモジュール一覧

現在 9 部位（`face`、`eye`、`brow`、`mouth`、`hair`、`body`、`outfit`、`expression`、`motion`）が登録されています。

| 部位 | 基礎アルゴリズム | 登録済みモジュール |
| --- | --- | --- |
| `face` | `face/legacy` | `face.depth-turn`（立体振り向き）、`face.skin-clip`（顔影とディテールのクリッピング）、`face.neck`（首の傾き分担と影クリッピング） |
| `eye` | `eye/legacy`、`eye/fitted` | `eye.see-through`、`eye.smile`、`eye.wide`、`eye.emotion`、`eye.gaze-lid`、`eye.lid-fade`、`eye.highlight`、`eye.jelly`、`eye.aftershock`、`eye.squash` |
| `brow` | `brow/legacy`、`brow/fitted` | `brow.see-through`、`brow.shape`、`brow.lid-coupling`、`brow.blink`、`brow.spring` |
| `mouth` | `mouth/legacy`、`mouth/fitted` | `mouth.outline`、`mouth.vowel`、`mouth.capture`、`mouth.tongue`、`mouth.jaw`、`mouth.cheek-lid`、`mouth.interior-depth`、`mouth.spring` |
| `hair` | `hair/legacy`、`hair/chains` | （`hair/chains` が前後髪全体揺れに代わる髪束段階振り子チェーンを提供。布シミュレーション有効済みの髪は影響を受けない） |
| `body` | `body/legacy` | `body.bust`（胸部の上下・揺れ）、`body.arms`（垂れ腕の揺れ、スケルトン有効時はスケルトンが担当） |
| `outfit` | `outfit/legacy` | `outfit.skirt`（スカート 3 分割振り子チェーン）、`outfit.ribbons`（リボン・ペンダント揺れ）、`outfit.creature`（獣耳・尻尾・翼の揺れ） |
| `expression` | `expression/legacy` | `expression.cheek`（照れ）、`expression.gloom`（青ざめ）、`expression.toggles`（差分の滑らか遷移と物理インパルス） |
| `motion` | `motion/legacy`、`motion/natural` | （`motion/natural` が自然な瞬きリズム、待機視線移動、発話モーションを提供） |

- **有効数値のフィルタリング**：モジュールや新基礎アルゴリズムが対応変形を引き継ぐ場合、パネルは `RigTuning.replacedBy` / `RigModules.tuningInEffect` により置換済み旧 `RigTuning` 項目を非表示にします（プロジェクトファイルと MCP では全フィールドを受理）。
- **パネルと MCP 照会**：パネルは部位カード単位で適用モジュール・コスト・パラメータ予算トリミングを表示し、MCP は読み取り専用 `module_catalog` で全部位・モジュール・適用可否および `eye_structure` を返します。

## パーツロール（`PartRole`）

パーツロールはセマンティックタグの細分化語としてレイヤータグ（`LayerTags`）に書き込まれ、許可されたセマンティック部位でのみ有効です。旧レシピはロールを読み取りません。

現在 **24** 個のロール語が登録されています。

- **目と眉**：`highlight`、`pupil`、`lower`、`lid`、`shadow`、`eye-detail`、`brow-detail`
- **口**：`upperlip`、`lowerlip`、`closedline`、`upperline`、`lowerline`
- **顔と髪**：`blush`、`side`、`ahoge`、`ponytail`、`braid`
- **衣装と装飾**：`animal`、`ribbon`、`pendant`、`rigid`、`rear-headwear`、`sleeve`、`skirt`

推定と上書き規則（`PartRoles`）：

1. レイヤー名と親グループの多言語キーワード照合。
2. 同部位レイヤー同士の相対位置・サイズ・ブレンドモードからの推定（虹彩内の小ハイライト層を `highlight`、分岐のない広がりボトムスを `skirt` とするなど）。
3. ユーザー手動タグを優先。推定ロールを明示削除すると `PartRole.PLAIN` と記録され解析で再上書きされません。MCP `layer_classify` の `part` はロール語、`none`、または `auto` を受け付けます。

## 特徴フィッティングと組み込みモデル（`core/fit`）

顔パーツと振り向きアルゴリズムは固定座標式に頼らず、原画の幾何特徴抽出とパラメトリックフィッティングで実現されています。

### 目と眉

- **座標系と抽出（`EyeFitting`）**：両白目中心を結ぶ線を頭部水平軸とし、目頭/目尻と上下まぶた縁（各 17 点）を抽出し、目幅正規化ローカル空間でモデル化します。検出不合格時は従来アルゴリズムへ自動フォールバックします。
- **擬似 3D まぶたと補間（`EyelidModel`、`ThinPlateSpline`、`BiharmonicField`）**：まぶたは目角軸まわりに回転する球面截線として動き、テンプレートを薄板スプラインで特徴点へ整合させ、二重線と影は双調和変位場で滑らかに追従させます。
- **ストローク分解と閉眼（`EyeRig`、`EyeArtworkFitting`）**：`eye/fitted` は主線帯、独立束、側縁、接合域を区別し、通常閉眼と笑顔閉眼を別生成しつつ中立原画キーを厳密に保持します。
- **見開き拡張（`eye.wide`）**：開閉パラメータを `0..2` に拡張し、`1..2` 区間は 4 次チェビシェフ曲線（バイナリリソースは `:algorithms:binding` の `rig/eye-opening.bin`）を Clenshaw 漸化式で評価します。値 `1` が原画に厳密一致し、`> 1` で閉じ目線は非表示、虹彩は原画サイズ・位置を保ちます。
- **独立視線（`eye.gaze-lid`）**：共有視線パラメータを維持したまま `ParamEyeBallLX/LY/RX/RY` を追加し、左右独立で虹彩とまぶた連動を駆動します。
- **眉（`BrowRig`）**：頭部ローカル座標系で 17 点中心線に沿ってフィットさせ、回転は中点まわりの弧で展開し、左右変位・湾曲・瞬き連動下げをブレンドシェイプで重ねます。

### 目構造の補正

- `module_catalog.eye_structure` は各目のコンポーネント ID、パス、上下帰属、幾何種別、接合域、由来ダイジェスト（`sourceStamp`）を返します。
- `settings.rig.eyeParts[layerId][componentId]` で `side`、`region`、`primitive`、`contacts`、`path`（目ローカル座標、一致する `sourceStamp` 必須）を上書きできます。原画変更でダイジェストが不一致になると上書きは保持しつつ無効化され、`null` でリセットします。`eyeParts` を含む `settings` ノードは schema 5 で保存されます（[プロジェクト形式](PROJECT_FORMAT.md#ノードとリビジョンのスキーマ)参照）。

### 立体振り向き（`HeadTurn` / `face.depth-turn`）

- **パラメトリック曲面モデル**：顔輪郭（弧長等分 24 点）、各パーツの相対変位と線形スケール、耳飾り・前後髪場パラメータを 4 次チェビシェフ曲面で表現します（独立変数は左右振り向きと上下俯仰、静止姿勢で恒等ゼロ）。顔の曲面は左右それぞれ（signed、-1..1）または左右共通のミラー（unsigned、0..1）で保持でき、対称・非対称どちらの顔も表せます。事前計算係数テーブルは `:algorithms:binding` の `rig/head-turn-style.bin` に格納されます。
- **スタイルと表現スライダー**：`style` ノブで複数の振り向きスタイル（標準、強立体、誇張、大幅、うなずき、ソフト）を選べます。立体感、パース、視線維持、頬ライン揺れ、対角ロール、俯仰奥行き、アクセサリ追従、髪追従/毛先先行/後髪視差の各スライダーで微調整できます。
- **局所連動と制約**：
  - 顔肌は薄板スプラインで自身の輪郭を保持し、各パーツデフォーマはそれぞれのメタ変形で配置します。奥側の目は顔縁の余裕が狭い場合、目頭を基準に横開口を縮めて輪郭からはみ出さないようにします。
  - 額輪郭は前髪の覆いに連動して収束し、口と鼻は口幅/目線顔幅比と顎余白で制約されます。
  - 前後髪は連続的で滑らかな変位場で移動して額の段差を避け、横髪は大幅な横向き時に顔裏へ回り込みます。

### 口（`MouthFitting` / `MouthRig`）

- **3 層評価**：正規化した唇縁輪郭（上下各 49 点サンプリング）、変形部分空間、ユーザーパラメータで評価し、原画開口の中立姿勢を保ったまま閉口時に上下唇縁を隙間なく合わせます。
- **レイヤー分け口と輪郭線**：
  - 唇原画のない単一口腔レイヤーにのみ輪郭線を生成し、唇線・唇肌・閉口線・重複完全口形差分がある場合は追加しません。
  - レイヤー分け口（`upperlip` / `lowerlip` / `upperline` / `lowerline` 付き）は接線・法線に沿って唇線の太さを保ち口角で自然に融合させます。口腔レイヤー（不透明度 0 でも可）が歯・舌・口腔奥のクリッピングマスクになります。
- **追加口形と舌出し**：`mouth.vowel` は `ParamA/I/U/E/O`（開口増大に応じて自動減衰）を提供、`mouth.capture` は口歪み・片側口角・すぼめ/広げ・漏斗口・頬膨らみ・閉口顎開きなどのトラッキングパラメータを提供、`mouth.tongue` は決定的 ID の随伴メッシュ `<舌メッシュ ID>_Out`（口腔クリッピングなし、下唇の上・上唇の下）を生成します。
- **既知の制限**：厚塗り唇肌で最大口歪みと最大開口を同時適用すると、口周囲の肌メッシュが局所的に裏返る場合があります。

### 特徴ハンドルと髪束チェーン

- **特徴ハンドル（`FeatureHandles`）**：キャンバス上で目角/まぶた中点、眉端/眉山、口角/唇中点を微調整でき、変位は `settings.rig.moves` に保存されて再フィットに参加します。
- **髪束チェーン（`HairChains`）**：髪片カテゴリと幅に応じて分割・束分けしてブレンドシェイプと振り子物理グループを生成し、髪の柔らかさが曲げ分布と振り子減衰を同時制御します。髪の影とハイライトは所属する髪束チェーンへ自動追従します。

## Cubism ブレンドシェイプ正規化と決定性

`CubismBlendShapes` は基礎 Rig 組み立て後に実行され、すべての生成結果が Cubism 仕様へ適合することを保証します。

- ブレンドシェイプのみで使われ既定値が 0 のパラメータをブレンドシェイプパラメータへ変換します。
- キーフォーム軸も兼ねるパラメータ（振り向き、目/口開閉、視線、眉高さ/角度、口形）は、メッシュキーフォーム数 ≤ 256 かつ頂点数が上限内ならメッシュキーフォームへ折り畳み、超過時は専用の親 Warp（`<メッシュ ID>_Turn` / `<メッシュ ID>_Shape<n>`、最小二乗フィット）へ分離します。
- 色と不透明度の変化はメッシュチャンネルへ折り畳み、生成形状は描画順を変更しません。
- 生成パラメータは Cubism 標準名または一般的なトラッキング名を優先採用し、新規オブジェクト ID はモジュールと対象から決定的に導出します。
