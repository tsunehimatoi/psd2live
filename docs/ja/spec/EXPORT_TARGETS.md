<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/EXPORT_TARGETS.md) · [English](../../en/spec/EXPORT_TARGETS.md) · [한국어](../../ko/spec/EXPORT_TARGETS.md) · **日本語**

# 中立リグ IR と書き出し先

[ドキュメント目次](../README.md) · [ランタイム](RUNTIME.md) · [`.p2lrt` 2.0 形式](P2LRT_V2.md) · [開発と CLI](../guide/DEVELOPMENT.md)

すべての書き出しは同一の中立リグ IR（`RigIR`）から出発します。エディタがコミット済みの Rig を IR にコンパイルし、各書き出し先が自身の形式へダウングレードして、ロスレス保持できない機能を明記した構造化損失レポートを出力します。

## モジュールとライセンス境界

| モジュール | 内容 | ライセンス |
| --- | --- | --- |
| `:format-model` | 中立リグ IR（`RigIR`）：パラメータ、パーツ、Warp/回転デフォーマ、メッシュ、キーフォーム、チャンネル、ブレンドシェイプ、Glue、描画ツリー、テクスチャページ、物理グループ、モーションクリップ、ヒットエリア、表情/ポーズ、エディタメタデータ | MIT |
| `:format-compile` | 書き出しフレームワーク（`ExportTarget`、`CapabilityProfile`、`LossEntry`、`ExportReport`、`Compiler`）、パラメータベイクと交差項誤差計測（`ParameterBake`）、キー削減（`KeyReduction`）、ソフトウェアラスタライザ（`SoftwareRasterizer`）、ホストインターフェース（`FrameRenderer`、`GeometryEvaluator`） | MIT |
| `:format-eval` | Rust ランタイムの JVM バインディング（JNA）。ホストジオメトリ評価器として動作 | MIT |
| `:targets:runtime` | `p2lrt`：PSD2Live ランタイムモデル（[ランタイム](RUNTIME.md)参照） | MIT |
| `:targets:web` | `web`：スタンドアロン Web プレーヤー（WASM + WebGL + ページとモデル） | MIT |
| `:targets:raster` | `png-sequence`、`sprite-sheet`、`gif`、および ffmpeg エンコードの `mp4`、`webm`、`mov`、`apng`、`webp` | MIT |
| `:targets:spine` | `spine`：Spine 4.2 スケルトン（JSON / `.skel`）+ アトラス | MIT |
| `:targets:dragonbones` | `dragonbones`：DragonBones 5.5 スケルトン JSON + アトラス | MIT |
| `:targets:gltf` | `gltf`：glTF 2.0 バイナリ（`.glb`） | MIT |
| `:targets:unity` | `unity`：Unity 6.0+ プレハブパッケージ（`.p2lunity` + テクスチャ + インポートスクリプト） | MIT |
| `:targets:cubism` | Cubism 向けダウングレード、`moc3`、`cmo3`（`.can3` 含む）、`vtube-studio` コンパイル、サイドカー書き出し | GPL-3 |
| `:targets:psd` | `psd-pose`：指定ポーズのレイヤー分け PSD | GPL-3 |
| ルートプロジェクト | `RigIrCompiler`、`IrFrameRenderer`、`ExportService`、CLI、UI | GPL-3 |

MIT モジュールは GPL モジュールに依存できず、Gradle の依存境界によりコンパイル時に保証されます。

## IR 規約

- **ローカル座標系**：メッシュ静止位置とデフォーマキーフォームは親デフォーマ空間にあります（ルートはキャンバスピクセル・Y 下向き、Warp 子オブジェクトは `0..1` 格子空間、回転子オブジェクトはローカルピクセル座標）。
- **安定性**：すべてのオブジェクト ID とパラメータ ID は決定的かつ安定です。モーションクリップは制御点時間制限付きベジェ/線形/ステップカーブへコンパイルされます（Cubism の `AreBeziersRestricted` と一致）。
- **サイドカーデータ**：表情、ポーズ、クリップイベントはプロジェクト由来（`RigEditOverlay.expressions` / `pose`、`MotionClip.events`）であり、コンパイル時に存在しないパラメータやパーツ参照を除外します。
- **`restPose`**：キャンバス空間のベースメッシュを必要とする書き出し先（Spine など）向けにベイク済み静止ポーズを提供します。
- **`PuppetIr` 往復境界**：双方向マッピングは `PuppetModel` が保持するフィールドに限定されます。テクスチャページ、物理、モーション、パラメータロール、高度ランタイムデータは呼び出し側が明示的に渡すか保持します。

## 書き出し先一覧

`spine`、`dragonbones`、`gltf` は実験的ターゲット（`ExportService.experimental`）であり、「ファイル → 書き出し」メニューには表示されず CLI のみ対応します（`p2l targets` で experimental 表示。旧名 `psd2live` も互換維持）。`unity` は書き出しメニューに表示されます。

| ID | 種別 | 出力内容 | 主な損失の説明 |
| --- | --- | --- | --- |
| `moc3` | 構造化リグ | `.moc3`、model3、physics3、motion3、exp3、pose3、cdi3、userdata3、テクスチャ | 対象 Cubism バージョンに応じて非対応機能を除去（Cubism v5+ のグルーブレンドシェイプに対応）。ネイティブボーン・変形影響・前後分割スライスは遅延ダウングレードまたはベイク出力。5.3 未満では拡張ブレンドモードを旧モード近似し個別に `blend_mode` 損失を記録。複数メッシュのヒットエリアは同名複数エントリへ分割 |
| `cmo3` | 構造化リグ | `.cmo3` プロジェクト。モーションがある場合は対応 `.can3` を同時出力 | ジェネレータ意図、表情とポーズ、頂点ウェイトグループは非保持。ネイティブボーン・変形影響・スライスはダウングレードまたはベイク出力。Animator は瞬き/口パク効果カーブ非対応。5.3 未満ではパラメータ `isRepeat` を除去 |
| `vtube-studio` | 構造化リグ | `moc3` 全ファイル、`.vtube.json`、512×512 モデルアイコン PNG | `moc3` と同様。トラッキングマッピングとモーション/表情ホットキーを自動生成 |
| `p2lrt` | 構造化リグ | `.p2lrt`（既定バージョン 2） | エディタメタデータは非出力。コア Cubism 等価評価、ネイティブボーン / 変形影響 / スライス、任意の高度拡張チャンクに対応。共有ランタイム可視性カリングおよび死ピクセル / 冗長デフォーマ整理を実施 |
| `web` | 構造化リグ | `index.html`、`p2l.js`、`p2l_runtime.wasm`、`.p2lrt` | WebGL が全ブレンドモードと隔離グループを実装（FBO 生成不可時は隔離グループを素通し）。共有ランタイム可視性カリングを実施。HTTP 経由でのアクセスが必要 |
| `unity` | 構造化リグ | `.p2lunity`、テクスチャページ、初回導入スクリプト（インポーター v9、Unity 6.0+ 必要） | ネイティブボーン階層・bindposes・Bone4 スキニングウェイト・スライスサブメッシュを出力。パラメータキーを Blend Shape にベイク（複合ポーズは加算近似）。マスク、通常以外のブレンド、スクリーン色、不透明度カーブ、物理は非対応 |
| `spine` | 実験的 | Spine 4.2 JSON / `.skel`、`.atlas`、テクスチャページ | 回転デフォーマをボーンチェーン化、その他変形はパラメータベイク。マスクはポリゴンクリッピング化（反転は破棄）。ボーン回転のみ駆動する振り子は物理コンストレイント近似 |
| `dragonbones` | 実験的 | `_ske.json`、`_tex_<i>.json`、テクスチャ | ネイティブボーンスキニングとスライス出力に対応し、その他パラメータは変形アニメ化。16 bit オフセット超過時は許容誤差を自動拡大して削減。マスク、スクリーン色、物理なし |
| `gltf` | 実験的 | `.glb`（`KHR_materials_unlit`＋ネイティブボーンスキニングとモーフターゲット） | ネイティブボーンスキニングとスライスに対応し、残余ウェイトは静的ルートジョイントへ帰属。パラメータキーをモーフターゲット化（加算近似）。静止描画順で深度配置。マスク、ブレンドモード、不透明度カーブ、物理なし |
| `psd-pose` | 合成 | 可視メッシュごとに 1 レイヤー、静止描画順 | デフォーマとパラメータは非保持。Cubism 旧加算/乗算を覆い焼き（リニア）/乗算で近似。over 以外のアルファ合成は over へ降格 |
| `png-sequence` / `sprite-sheet` / `gif` | ラスター | 連番 PNG / スプライトシート＋TexturePacker JSON / 256 色 GIF | 構造をすべてピクセルへベイク。`sprite-sheet` は 16384 px 超を拒否 |
| `mp4` / `webm` / `mov` / `apng` / `webp` | ラスター動画 | ffmpeg エンコード（`mp4` は透過なし、`webm`/`mov` は透過あり） | 構造をすべてピクセルへベイク。`webp` は非可逆圧縮 |

ラスター系と `psd-pose` はホスト `FrameRenderer`（`IrFrameRenderer` + `:format-compile` の `SoftwareRasterizer`）経由で、`p2l_runtime.h` と同一のプリマルチプライ浮動小数点合成規則で描画し、フレーム間で振り子物理を進めます。

## ターゲット設定キー

| ターゲット | 設定キー |
| --- | --- |
| `moc3` | `physics`、`user_data`、`display_info`、`hidden_parts`、`hidden_meshes`、`guide_parts`（真偽値）、`pixels_per_unit`（正数） |
| `vtube-studio` | `moc3` 全設定を継承し、さらに `vts_mouth`（`standard` / `voice` / `voice_hybrid` / `vbridger`）、`vts_gaze`（`independent` / `shared` / `mouse`）、`vts_brows`（`independent` / `shared`）、`vts_position`（既定オフ、`ParamFacePositionX/Y/Z` マッピング）、`vts_angry`（既定オフ、実験的 FaceAngry マッピング） |
| `cmo3` | `timestamp`（ミリ秒、既定 0）、`clips`（`.can3` 出力有無、既定 true）、内部項目 `layer_art`（既定 `canvas`、未検証の `native` 選択可） |
| `p2lrt` | `v1`（バージョン 1 出力、既定 false）、`compress`（deflate 圧縮、既定 false）、`zstd`（`compress` と併用し zstd 使用、既定 false）、`compact_floats`（`f16`/`unorm16` コンパクト浮動小数点符号化、既定 false）、`strip_names`（表示名除去、既定 false）、`advanced`（高度拡張チャンク出力、既定 true）、`hidden_parts`、`hidden_meshes`、`guide_parts`（共有可視性カリング）、`pose_groups`（パーツ排他グループ式） |
| `spine` | `binary`（`.skel` 出力、既定 false）、`clip_fps`（既定 15）、`clips`（既定 true）、`key_tolerance`（ピクセル、既定 0.25）、`sample_pairs` |
| `unity` | `clips`（既定 true）、`clip_fps`（既定 30）、`pixels_per_unit`（既定 100）、`sample_pairs` |
| `psd-pose` | `clip` と `time`（秒）、または `pose`（`ParamAngleX=20,ParamEyeLOpen=0`）、`scale`（0.25–2、既定 1） |
| ラスター / 動画系 | `clip`、`fps`、`size`（既定 1024）、`background`（ARGB 16 進）、`physics`（既定 true）。`gif` は `dither`、動画系は `ffmpeg`（未指定時は `P2L_FFMPEG` / `PSD2LIVE_FFMPEG`、ユーザー導入 `~/.psd2live/ffmpeg`、PATH、システム既定パスの順） |

## 主要ターゲット詳細

### VTube Studio モデルパッケージ

- 書き出しフォルダをそのまま VTube Studio の `Live2DModels` に入れれば読み込めます。`<名称>.icon.png` は既定ポーズを中央配置・拡縮して生成します（完全透明時はスキップ）。
- モーションと表情ホットキーは実際に出力されたファイルを参照し、キーボード欄は空、`Triggers.ScreenButton` は `-1`（公式の未割り当て値と一致）にします。
- パラメータマッピングは公式 33 項目の顔・視線・口・マウス・音声入力をカバーします。各出力パラメータは 1 回のみマッピングし、存在しないパラメータは生成しません。カスタムモデルは `Param<入力名>` で公式入力に接続でき、`vbridger` モードには VBridger プラグインが必要です。

### CMO3 と Cubism Animator（`.can3`）

- **テクスチャとメタデータ**：書き出し前にメッシュのテクスチャソースをテクスチャページとタイルへマテリアライズします。Glue の既存 ID は保持します。実行時頂点ウェイトグループは CMO3 に保存できず、メッシュ単位で `structure` / `dropped` 損失を記録します。`layer_art=canvas` では高密度レイヤーをダウンサンプリングしてレイヤーアートへ書き込み、高解像度はテクスチャページに残して `TEXTURE_SIZE` / `APPROXIMATED` を報告します。
- **`.can3` 連携規則**：`.cmo3` と同じ CAFF コンテナを採用し、同ディレクトリ内のファイル名で `.cmo3` と関連付けます。パーツ不透明度トラックはその回の書き出しパーツ GUID に紐づくため、`.can3` は同一書き出し回の `.cmo3` とのみペアになります。各モーションクリップが 1 シーンに対応し、瞬き/口パク効果カーブと未解決参照は `timeline` / `dropped` として記録されます。

### 表情・ポーズ・モーションイベント

`core/ModelSidecars.kt` で定義され、`RigIrCompiler` 経由で IR へコンパイルされます。

- **表情**：`RigEditOverlay.expressions` が `null` のとき、生成モデルは標準表情（笑顔、悲しみ、怒り、驚き、および必要に応じた照れ、眠気、青ざめ）を使用し、インポートした CMO3 では自動生成しません。初回編集後はプロジェクト一覧として保持されます。`moc3` は `<base>.<id>.exp3.json` を出力して `model3.json` に登録し、`p2lrt` は `EXPR` チャンクへ書き込みます。
- **ポーズ**：`moc3` は `<base>.pose3.json` を出力します（プレビューバンドルでは先頭以外のパーツが隠れないよう pose3 を付けません）。`p2lrt` は `POSE` チャンクへ書き込みます。
- **イベント**：motion3 の `UserData`、`.can3` のユーザーデータフレーム、`p2lrt` の `CEXT` チャンクへ書き込みます。
- **ID 同期と出力マッピング**：パラメータ削除時は表情エントリも連動削除され、範囲縮小時は上書き値を自動クランプします。パラメータやパーツのリネームは `ModelSidecars.withIdRenamed`（`WorkspaceObjectEdits` と `AppliedMotionRecords` に接続済み）によりモーション・表情・ポーズ参照を同期更新します。`moc3` サイドカーは `Moc3Sidecars.withWrittenIds` を経由し、実際の短縮・フィルタ後 ID で書き出されます。

### ヒットエリア

- ドキュメントのヒットエリア（`rigEdits.hitAreas`）は判定順に `RigIR.hitAreas` へコンパイルされます（バイナリ IR はバージョン 6 以降でエンコード）。メッシュ分割時は分割片が元の位置を引き継ぎ、レイヤー削除時は該当メッシュを除外します。
- `moc3` / `vtube-studio` は `model3.json` の `HitAreas` に書き込みます（複数メッシュの領域は同名複数項目へ分割し `approximated` 損失を記録）。`p2lrt` v2 は `HITA` チャンクに書き込みます（ドキュメント未設定時は意味分類から `HitAreaHead` / `HitAreaBody` を生成）。ヒットエリアを持たない他ターゲットは `structure` / `dropped` を記録します。
- **ヒット判定規則**：リスト先頭から最初に当たった領域（可視、不透明度 > 0、三角形が点を内包）を返します。エディタクリック、MCP `hit_area_test`、ランタイム `p2l_hit_test` が同一規則を共用します。

### Unity・Spine・DragonBones・glTF の要点

- **Unity**：ディレクトリごと `Assets` にコピーすると、導入スクリプトが `Psd2LiveUnityImporter.cs` を `Assets/PSD2Live/Editor` へ配置し自身を削除します。同一テクスチャの隣接描画順をスキンメッシュへ統合し（ページ跨ぎは `sortingOrder` 維持のため分割）、パラメータキーを Blend Shape 化、モーションを同名 `.controller`（`Idle` を既定ステート優先）に格納し、個別の `param_<id>` クリップも生成します。
- **Spine**：回転デフォーマをボーンチェーンへ写像し（原点はキャンバス底辺中央・Y 上向き）、パラメータを 1 秒加算トラックアニメ `param/<ID>` に変換、モーションクリップは `KeyReduction` で削減して `clip/<名称>` とします。`binary=true` で Spine 4.2 `SkeletonBinary` レイアウトの `.skel` を出力します。
- **DragonBones**：単一ルートボーン＋パラメータ変形アニメ。16 bit オフセット上限超過時は二分探索で許容誤差を拡大して削減し、レポートに記載します。
- **glTF**：アンリット両面半透明の平面メッシュとして出力し、各レイヤーを視線方向へ 0.5 mm ずつ前出しします。パラメータキーはモーフターゲットとなり、`extras.psd2live.parameters` にマッピングを記録します。

## 損失レポート・決定性・入口

- **損失レポート**：各書き出しの出力横に `<名称>.<ターゲット>.report.json` を生成します。ターゲット名、コンパイラバージョン、ファイル一覧、および `losses` 配列（`object`、`feature`、`handling`: `baked` / `approximated` / `dropped`、`note`、任意 `error`）を含みます。
- **決定性**：同一の IR とコンパイラバージョンからはバイト単位で完全一致するファイルが出力され、タイムスタンプや乱数は混入しません（`cmo3` オブジェクト GUID のみ例外）。
- **入口**：UI「ファイル → 書き出し」で全非実験ターゲットを 6 分類（ランタイム：`p2lrt` / `moc3`、Cubism プロジェクト：`cmo3`、アプリとエンジン：`vtube-studio` / `web` / `unity`、画像：`png-sequence` / `sprite-sheet` / `gif` / `apng` / `webp`、動画：`mp4` / `webm` / `mov`、PSD：`psd-pose` / 元の PSD）に分けて表示します。エディタプレビューと書き出しは同一コンパイル結果を共用し、基礎 Rig を再生成せず現在のコミット済みモデルをそのまま書き出します。CLI は[開発と CLI](../guide/DEVELOPMENT.md)を参照してください。
