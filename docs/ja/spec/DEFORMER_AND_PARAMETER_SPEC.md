<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [English](../../en/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [한국어](../../ko/spec/DEFORMER_AND_PARAMETER_SPEC.md) · **日本語**

# デフォーマとパラメータリファレンス

[ドキュメント目次](../README.md) · [PSD 素材と命名](PSD_LAYER_SPEC.md) · [Rig プリセット設計](RIG_PRESETS.md)

本ページでは、自動生成される既定のデフォーマ階層、座標規約、パラメータ一覧、および編集機能の対応関係を説明します。実際のオブジェクトは素材、モデルプリセット、以降の編集によって変化するため、階層ツリー、パラメータパネル、または MCP `workspace_inspect` の返却結果を基準にしてください。

## 既定のデフォーマ階層

- **体ルート（`DeformBodyXY`）**：胴体、衣服、腕、スカート、尻尾、首を内包し、髪と脚は含みません。`BodyAngleX` は腰より上を中心線まわりに旋回させつつ腰をわずかに移動し、`BodyAngleY` は肩背の伸びと腰の沈み/持ち上げを制御します。
- **体傾き・頭身比（`DeformBodyLean`）**：`DeformBodyXY` の配下にあり、`ParamBodyLean`（3D 立体パースでの前傾/後傾。骨盤が一部角度を分担しスカートと頭の上下を連動）と `ParamProportion`（正値で頭部を拡大し胴体と四肢を短縮してデフォルメ寄りにする。足元は固定）にバインドされます。
- **腕の垂れ下がり（`DeformArmHang_L/R`）**：スケルトン無効時は `DeformBodyLean` の配下に置かれ、肩に追従して移動・拡縮し、旋回時に肩を支点に逆方向へわずかに揺れます。スケルトン有効時は上腕の回転デフォーマが担います。
- **体傾き Z・呼吸（`DeformBodyZBreath`）**：`ParamBodyAngleZ`（腰より上を腰まわりに傾ける）と `ParamBreath`（肩線と腰線に沿って肩・頭・腕を持ち上げ胸元をわずかに広げる。腰以下は固定）にバインドされ、頭部回転と頭殻追従がその配下に置かれます。
- **脚部ルート（`DeformLegs`）**：立ち全身キャラクターの並列ルートデフォーマ（体 X/Y と頭身比にバインド）。脚と靴のみを保持し、股関節–膝–足首の 2 ボーン IK で膝を曲げて足底を固定します。脚ボーン有効時は脚ボーン配下に立ちポーズ用 Warp を追加して曲げ位置を受け持ちます。
- **顔と髪**：顔の経緯網、顔輪郭、各パーツデフォーマが目・眉・鼻・口・耳を担います。前髪と後髪は強い顔変形から分離され、それぞれ頭殻追従と物理分岐を持ちます。

各部位のパラメータ最大幅は、モデルプリセットの「数値」または MCP `settings.rigTuning` で調整でき、全体の「頭部振幅」「体振幅」で一括スケールされます。

## 座標とキーフォーム規約

- キャンバス原点は左上、X は右向き、Y は下向きです。オブジェクトのジオメトリは親のローカル空間で評価されます。
- Warp の正規化ローカル座標（`0..1`）と回転デフォーマのローカルピクセル座標は混用できません。書き出し時に `restMeshesToCanvasSpace` などの規則で変換されます。
- 直接バインドはオブジェクト自身のキーフォーム軸を決め、親パラメータは階層経由で継承されます。キーフォームはパラメータ座標上の形状であり、タイムラインフレームではありません。

## 前髪越し透け眉目（`SeeThroughLayers`）

既定で眉と目の透け表示が同時に有効です（設定 `seeThroughBrows`、`seeThroughEyes`、`seeThroughOpacity`。CLI は `--no-see-through` / `--no-see-through-eyes` / `--see-through-opacity`）。

- **2 段階メカニズム**：基礎 Rig は静的な重なり候補のみを記録し（`BuiltRig.seeThrough`、マテリアライズ済み Rig とともに `see_through_rules` 付きで保存）、完成 Rig はログ、ジェネレータ、オーバーライド、表示/描画順の適用後に設定に従って複製を生成します（`BuiltRig.seeThroughCopies`）。設定変更はリプレイのみで済み、再生成は発生しません。
- **眉の複製**：前髪に遮られる眉に対して `<元 ID>_SeeThrough` を生成し、覆っている前髪の上に配置して、それらの前髪を通常クリッピングマスクとし、不透明度を `seeThroughOpacity`（既定 50%）倍にします。元の変形と編集にすべて追従します。
- **目の窓抜き**：クリッピングマスクは白目と前髪の両方に同時交差できないため、目レイヤーを覆う前髪は完成 Rig 内で未クリップの目レイヤー（白目、まつ毛、白目クリップなしの虹彩）を**反転クリップ**し（`BuiltRig.seeThroughWindows`）、その上に同マスクの通常クリップ前髪複製（不透明度 `1 − seeThroughOpacity` 倍）を重ねます。閉じ目線は開閉でフェードするため眉方式で複製します。前髪に独自マスクがある場合や書き出し先が Cubism 4.0 未満の場合は窓抜きを行わず、`bangs_clipped` / `target_unsupported` を報告します。
- **境界と制限**：複製と窓抜きは完成 Rig にのみ存在し、オーサリング態 Rig には含まれません（名指し編集は `generated_copy` を返しキャンバス選択不可。インスペクタは `authoredMasksOf` でドキュメント固有マスクを表示・編集）。インポートした CMO3/MOC3 では生成されず、Glue・変形パス・頂点グループも複製されません。元パーツの分割置換や前髪消失時は `SEE_THROUGH_DROPPED`（info）で報告されます。

## 既定パラメータ一覧

下表は `StandardParameters` と組み込み Rig モジュールが生成する標準パラメータの一覧です（実際の集合は素材と有効モジュールに依存します）。

| ID | 範囲 | 既定値 | 由来 / 説明 |
| --- | --- | --- | --- |
| `ParamAngleX` | -30…30 | 0 | 顔の左右回転 |
| `ParamAngleY` | -20…20 | 0 | 顔の上下 |
| `ParamAngleZ` | -30…30 | 0 | 顔の傾き |
| `ParamBodyAngleX`, `ParamBodyAngleY`, `ParamBodyAngleZ`, `ParamBodyLean`, `ParamProportion` | -10…10 | 0 | 体の左右・上下・傾き・前後傾・頭身比 |
| `ParamEyeLOpen`, `ParamEyeROpen` | 0…1（`eye.wide` 時は 0…2） | 1 | 左右の目の開閉（`1..2` 区間は穏やかな見開き、1 が原画に正確一致） |
| `ParamEyeBallX`, `ParamEyeBallY`, `ParamEyeBallForm` | -1…1 | 0 | 共有視線と瞳孔スケール |
| `ParamEyeBallLX`, `ParamEyeBallLY`, `ParamEyeBallRX`, `ParamEyeBallRY` | -1…1 | 0 | 左右独立視線（`eye.gaze-lid`） |
| `ParamEyeLSmile`, `ParamEyeRSmile` | 0…1 | 0 | 笑顔目（`eye.smile`） |
| `ParamEyeLForm`, `ParamEyeRForm` | -1…1 | 0 | 目の感情、−1 哀 … +1 怒（`eye.emotion`） |
| `ParamEyeLSquint`, `ParamEyeRSquint` | 0…1 | 0 | 細目（`eye.emotion`） |
| `ParamEyeLBounce`, `ParamEyeRBounce` | -1…1 | 0 | 瞬き余韻（`eye.aftershock`、物理出力） |
| `ParamBrowLY`, `ParamBrowRY` | -1…1 | 0 | 左右の眉の上下 |
| `ParamBrowLAngle`, `ParamBrowRAngle` | -1…1 | 0 | 眉角度、−1 内側下げ … +1 上げ（`brow.shape`） |
| `ParamBrowLX`, `ParamBrowRX`, `ParamBrowLForm`, `ParamBrowRForm` | -1…1 | 0 | 眉の左右と湾曲（`brow.shape`） |
| `ParamBrowLSpring`, `ParamBrowRSpring` | -1…1 | 0 | 眉の反動（`brow.spring`、物理出力） |
| `ParamMouthForm` | -1…1 | 0 | 口の形（への字 … 笑顔） |
| `ParamMouthOpenY`, `ParamBreath` | 0…1 | 0 | 口の開閉、呼吸 |
| `ParamA`, `ParamI`, `ParamU`, `ParamE`, `ParamO` | 0…1 | 0 | 5 母音口形（`mouth.vowel`） |
| `ParamMouthX`, `ParamMouthCornerL`, `ParamMouthCornerR`, `ParamMouthPuckerWidenL`, `ParamMouthPuckerWidenR`, `ParamMouthPuckerWiden`, `ParamMouthPressLipOpen` | -1…1 | 0 | トラッキング拡張口形（`mouth.capture`） |
| `ParamMouthFunnel`, `ParamMouthShrug`, `ParamCheekPuff`, `ParamJawOpen` | 0…1 | 0 | すぼめ・すくめ・頬膨らみ・閉口顎開き（`mouth.capture`） |
| `ParamTongueOut` | 0…1 | 0 | 舌出し（`mouth.tongue`） |
| `ParamMouthSpring` | -1…1 | 0 | 顎の反動（`mouth.spring`、物理出力） |
| `ParamCheek`, `ParamGloom` | 0…1 | 0 | 照れ、青ざめ（`expression.cheek` / `expression.gloom`） |
| `ParamHairFront`, `ParamHairBack` | -1…1 | 0 | 旧版の前髪・後髪全体の揺れ |
| `ParamHair<Kind><n>[L/C/R]<seg>`, `ParamHair<Kind><n>Y`, `ParamCloth<Kind><n>…` | -1…1 | 0 | 髪束・衣装の振り子チェーン（`hair/chains`、`outfit.*`、物理出力） |
| `ParamPartEar<n>…`, `ParamPartAnimalTail<n>…`, `ParamPartWing<n>…` | -1…1 | 0 | 獣耳・尻尾・翼の揺れ（`outfit.creature`、物理出力） |
| `ParamArmLSwing`, `ParamArmRSwing` | -1…1 | 0 | 腕の物理揺れ（`body.arms`、物理出力） |
| `ParamBustY`, `ParamBustX` | -1…1 | 0 | 胸部の物理上下・揺れ（`body.bust`、物理出力） |

## 変形とキーフォーム編集機能の対応表

一般的な Cubism Editor の変形・キーフォーム機能との対応を示します（状態は**実装済み**と**今後**の 2 区分。今後の項目は[ロードマップ](../ROADMAP.md)を参照）。

| カテゴリ | 一般的な機能 | PSD2Live の機能と入口 | 状態 |
| --- | --- | --- | --- |
| 選択 | クリック、矩形、投げ縄、ブラシ選択、全選択/反転/連結 | 選択（V）、投げ縄（L）、ブラシ選択（W）、`Ctrl+A` / `Ctrl+I` / `Shift+L`、Z 長押しで一時選択。頂点/辺/面選択に対応 | 実装済み |
| 変形 | 移動、拡縮、回転、アンカー | 変形ツール（T）。Alt 中心拡縮、Shift 比率固定/15°、X/Y 軸拘束、数値入力に対応 | 実装済み |
| ソフト選択 | 減衰追従編集 | ソフト選択（O）。半径と減衰カーブ調整可、キャンバスに赤円プレビュー | 実装済み |
| 変形ブラシ | 押し出し、スムーズ、膨張/収縮 | 押し出し（B）、スムーズ（Shift+B）、膨張/収縮（I）。3 種の筆先と 8 種の減衰 | 実装済み |
| 一時変形 | 一回限りの自由変形メッシュ | 一時変形メッシュ（Shift+T）。1×1–4×4 バイリニア格子、離すと 1 履歴に記録 | 実装済み |
| ワープデフォーマ | 作成、分割調整、ベジェ編集 | Warp 作成（C）。頂点/ベジェの 2 段階編集と `warp_set_topology` 分割移行に対応 | 実装済み |
| 回転デフォーマ | 作成、原点・角度/スケールハンドル | 回転作成（R）。Shift 15° と Alt スケールに対応 | 実装済み |
| 変形パス | パスバインドと変形 | 変形パス（P / D）。書き出し時にメッシュキーフォームへベイク | 実装済み |
| Glue | Glue とウェイト | Glue（G）。Glue ブラシ、ウェイトブラシ、距離結合を含む | 実装済み |
| キーフォームのコピー/ペースト | 形状とチャンネルの複製、ブレンド比率、反転、ターゲット写像 | 右クリック「キーフォーム → コピー/ペースト」（`Ctrl+Alt+C` / `Ctrl+Alt+V`）および「オプション付きペースト…」、MCP `keyform_apply op=copy/paste` | 実装済み |
| キーフォームのリセット/補間/サンプリング | 既定キーへリセット、隣接キー補間、現在値にキー追加 | リセット（`Ctrl+Alt+X`）、隣接キー補間（`Ctrl+Alt+I`）、全キーを既定に復元、MCP `op=reset/interpolate/seed` | 実装済み |
| ミラーと複数キー編集 | キーフォーム反転、複数キーチャンネルの一括変更 | キーフォーム反転（`Shift+M`）、「複数キー編集…」で不透明度/描画順/色を変更（MCP `op=multi_key`）。ジオメトリの複数キー同時編集は未対応 | 実装済み |
| スケルトンとシミュレーションウェイト | ボーンポーズとバインド、シミュレーションウェイト描画 | ボーンポーズ（Shift+W）、ボーン編集（Alt+W）、ウェイトブラシ（Shift+V）、ウェイトグラデーション（Alt+V） | 実装済み |
| パラメータキー | 追加/削除、ドラッグ、均等配置、バインド解除 | パラメータパネルで全操作可能 | 実装済み |
| 対称編集 / 四隅自動合成 / 拡張補間 / 単頂点ロック・非表示 | リアルタイム対称、四隅合成、非線形補間、頂点単位ロック | 現在は編集後ミラー、各隅の手動作成、線形補間、レイヤー/選択範囲の表示切替で代替 | 今後 |

キーフォームのコピー/ペースト、リセット、補間、複数キー編集、ミラーはコミット時にすべて通常の `set` に展開され（リプレイは他キーに依存しません）、GUI と MCP で `keyform_apply` を共用します。ジェネレータ所有キーフォーム上のジオメトリ編集は `generated_override` として記録されます。

ソース入口：[RigBuilder / StandardParameters](../../../src/main/kotlin/io/github/psd2live/core/RigBuilder.kt) · [PSD2LivePipeline](../../../src/main/kotlin/io/github/psd2live/core/PSD2LivePipeline.kt) · [PuppetModel](../../../umamo/src/main/kotlin/org/umamo/runtime/model/PuppetModel.kt)
