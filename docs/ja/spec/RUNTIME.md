<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/RUNTIME.md) · [English](../../en/spec/RUNTIME.md) · [한국어](../../ko/spec/RUNTIME.md) · **日本語**

# PSD2Live ランタイム

[ドキュメント目次](../README.md) · [`.p2lrt` 2.0 形式](P2LRT_V2.md) · [書き出し先](EXPORT_TARGETS.md)

`runtime/` は独立した Rust ライブラリ（MIT）であり、PSD2Live がコンパイルした `.p2lrt` モデル（パラメータ駆動変形、物理、モーションクリップ）を再生し、C ABI を通じて他言語やゲームエンジンへ提供します。エディタも `:format-eval`（JDK 25 Foreign Function & Memory API）経由で同一ライブラリを呼び出します。

## 構成と 3 層アーキテクチャ

### 3 層設計の概要

`.p2lrt` と `p2l-runtime` は、拡張とホスト上書きを無効化したときにコア評価とビット単位で一致する 3 層構造を採用しています。

1. **コア等価層と付随データ（Cubism-equivalent Core + Sidecars）**：パラメータ、Warp／回転／ブレンドシェイプデフォーマ、メッシュ、Glue、描画ツリー、振り子物理（`PHYS`）、モーションクリップ、プロシージャル動作、付随チャンク（`EXPR`/`HITA`/`UDAT`/`POSE`/`CEXT`）を網羅します。拡張と上書きをオフにすると `.moc3` 評価とビット単位で一致し、任意のクリーンルーム `cubism-host` により同一 API からユーザー提供コアの `.moc3` モデルも読み込めます。
2. **ホスト上書き・細粒度制御層（Low-level Host Overrides）**：ホスト制御とエディタ直結向けに、段階更新（`p2l_update_stages`）、パラメータ上書き（`p2l_set_parameter_override`）、`Rig`/`Part`/`Mesh` の不透明度・色上書き、メッシュの描画順・タッチポリシー上書き、一括解除とパラメータリセット（`p2l_clear_overrides`、`p2l_reset_parameters`）、O(1) `*_index` 参照、占有矩形クラスタ（`p2l_occupied_rects`）、省電力テレメトリ（`p2l_frame_telemetry`）、カスタムアロケータ（`p2l_set_allocator`）を提供します。
3. **任意高度拡張と横断レンダラ（Optional Extensions & Renderers）**：[P2LRT_V2.md](P2LRT_V2.md) の `H1`–`H6` フック上でネイティブボーン・スキニング（`BONE`/`SKIN`）、XPBD クロスシミュレーション・衝突（`SIMS`/`COLL`/`MCOL`/`WALL`）、ロジックグラフ VM（`GRPH`）、動的外部サーフェス（`SURF`）を接続し、CPU ソフトラスタ（`p2l_render`）と 6 種のネイティブ GPU バックエンドで統一描画します。

### コンポーネントとビルド

| 要素 | 場所 | ライセンス |
| --- | --- | --- |
| `.p2lrt` 書き出しと書き出し先 `p2lrt` | `:targets:runtime`（`P2lrt`、`P2lrtTarget`） | MIT |
| 読み込み、評価、物理、モーションクリップ、C ABI | `runtime/`（crate `p2l-runtime`、cdylib + staticlib） | MIT |
| C ヘッダ | `runtime/include/p2l_runtime.h` | MIT |
| JVM バインディング | `:format-eval`（`P2lRuntime`、`NativeGeometryEvaluator`） | MIT |
| Web プレーヤー | `:targets:web`（書き出し先 `web`：ページ、`p2l.js`、WASM ビルド） | MIT |
| Godot 4 ノード `P2LCharacter` | `runtime/godot/`（GDExtension、Godot 4.3+）、デモ `runtime/godot/demo/` | MIT |

- **ビルドとフィーチャ構成**：`runtime/` で `cargo build --release` を実行すると動的ライブラリが生成されます（Windows は `p2l_runtime.dll`、リリースプロファイルは既定で LTO と `strip = "symbols"` を有効化）。既定フィーチャは `["host-allocator", "gpu-all"]` で、`gpu-all` は 6 種の細粒度 GPU バックエンド（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`）を含みます。`--no-default-features` で必要なバックエンドだけを選択したり、`--features host-allocator` のみで GPU バックエンドを含まない `-lite` ビルドを作成できます（無効化された `p2l_gpu_create_*` も ABI 互換スタブとしてエクスポートされ `NULL` を返します）。Godot 4 拡張（`runtime/godot/Cargo.toml`）は `default-features = false` を使用します。Gradle の `buildRuntime` は `cargo` がある場合に自動ビルド・同梱し、ない場合は `fetchPrebuiltRuntime` でハッシュ一致のビルド済みライブラリを取得するかエディタ評価器へフォールバックします。`P2lRuntime.locate()` はシステムプロパティ `psd2live.runtime.library`、環境変数 `PSD2LIVE_RUNTIME`、システムプロパティ `psd2live.runtime.dir`、アプリリソースディレクトリ、`java.library.path` 内の絶対パスのディレクトリの順に探索します（カレントディレクトリは探索しません）。
- **エディタ統合と独立デスクトップホスト（`native/desktop-host`）**：
  - 書き出しベイク（Spine、DragonBones、glTF、Unity）は `NativeGeometryEvaluator` を優先使用します。ソフトウェアプレビューは `NativePreview` がバックグラウンドコンパイル後にランタイムへ切り替えます（`-Dpsd2live.preview.runtime=false` で無効化可）。
  - デスクトップの編集キャンバスとプレビュービューポートは純粋な `p2l-runtime` のネイティブ GPU バックエンド（Windows Direct3D 12 / Direct3D 11、macOS Metal、OpenGL 3.3 / ES 3.0、Vulkan 1.1+、およびソフトウェアフォールバック）によって 2D レイヤーメッシュシーンを描画します。デスクトップ GUI 専用の Skiko ウィンドウ連携プローブとゼロコピー GPU 編集オーバーレイは独立した `native/desktop-host/` クレート（`psd2live_desktop_host`、`buildDesktopHost` / `fetchPrebuiltDesktopHost` で構築・取得）に分離されており、デスクトップ版のみに同梱され、ヘッドレス配布物や MIT `p2l-runtime` には一切含まれません。高度モードでスキニングと精密リンクを有効化し、プレビュー物理トグルが `p2l_update_stages(dt, P2L_STAGE_SIM)` でリアルタイムシミュレーションを進めます（ワークスペース側で合成済みの物理は重複計算せずそのまま保持）。
  - また、`p2l-runtime` を基盤とした軽量・独立型のマルチプラットフォームプレビューア [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)（MIT、JVM 不要）も提供しています。

## `.p2lrt` 形式の概要

リトルエンディアンのバイナリ形式で、コンパイル済み IR（キャンバス、パラメータ、親先順デフォーマ、パーツ、メッシュ、Glue、描画ツリー、テクスチャページ、物理グループ、モーションクリップ、パラメータロール）をコンパクトに格納し、オブジェクト参照はすべて添字です。

- 既定はバージョン 2（チャンク目次、16 バイト整列、CRC、文字列テーブル、エンコード配列、`PGUI` / `META`、コアネイティブプリミティブ `BONE` v2 / `INFL` / `SLCE`、任意拡張チャンク。完全仕様は [P2LRT_V2.md](P2LRT_V2.md) 参照）。
- 書き出しオプション `v1` でバージョン 1 の単一順次ストリーム、`compress`（`zstd` 併用で zstd）で縮小可能なチャンクを圧縮、`compact_floats` で `f16` / `unorm16` による座標・UV 圧縮、`strip_names` で表示名を除去し、`hidden_parts` / `hidden_meshes` / `guide_parts` は共有可視性カリングで非表示オブジェクトを除外できます。
- リーダー（`runtime/src/rig/`、`container.rs`）は v1 と v2 の双方に対応して同一メモリ構造 `Rig` へ解析し、越境・整列・長さを厳密検証した上で未知の任意チャンクをスキップし未知の必須チャンクを拒否します。

## 評価規則

各メッシュのキャンバスピクセル座標（Y 下向き）における頂点、不透明度、乗算/スクリーン色、描画順を出力します。

- **パラメータ**：合法範囲へクランプします。リピートパラメータは範囲外の値のみラップし、両端値はそのまま保持します。
- **キーフォームグリッド**：多重線形補間を行います。キー点との距離が 0.001 未満ならその点を直接採用し、スパースグリッドの欠損点はゼロ形状として扱いウェイト再配分しません。フラグチャンネルは現在値以下のキー点を採用します。
- **Warp**：単位正方形内はバイリニアまたは `(1,0)–(0,1)` 対角三角形補間、外側の `[-2, 3]²` 内は仮想外周セルで外挿し、さらに遠方は 4 隅平均のアフィンフレームへフォールバックします。
- **回転デフォーマ**：角度はキーフォーム角度＋基準角です。親が回転の場合は変換・角度・スケールを合成します（親が垂直反転または負スケールのときは追加で 180° 回転）。親が Warp の場合は剛体フレームを保ち、原点を格子写像し、角度は原点上 0.1 の v 方向へ追従、スケールは上位直近の回転を継承します。
- **ブレンドシェイプ**：パラメータに沿って隣接キー間を線形ブレンドし（中立・空キーは寄与なし）、制限パラメータの区分線形係数を乗じて既定ポーズからの差分を加算します。
- **不透明度・Glue・描画順**：通常デフォーマの階層カスケードでは非負の累乗不透明度を保持し（途中で上限クランプしない）、ブレンドシェイプデフォーマおよび最終メッシュ／スライス出力時に `[0, 1]` へクランプします（パーツ不透明度はメッシュへ乗算せず、不透明度ゼロのオフスクリーン隔離グループは直接カリング）。Glue は全変形後にウェイト×強度で頂点を引き合います（Cubism v5+ のグルーブレンドシェイプに対応）。描画ツリーは各グループ子要素の評価後描画順（+0.001 して切り捨て、同値はツリー順維持）で整列し、非表示メッシュは描画しません。

## 高度モード・物理・モーション・プロシージャル動作

- **高度モード**（既定オフ、`p2l_set_advanced` で有効化。オフ時はコア評価とビット単位一致。レイアウトは [P2LRT_V2.md](P2LRT_V2.md) 参照）：
  - ランタイムスキニング（`P2L_SKIN`）：2 ボーン線形ブレンド＋キー間円弧補正で、キー上はベイクと完全一致。仮想ボーンと `p2l_bone_*` 照会に対応。
  - 精密リンク（`P2L_EXACT_LINKS`）：同一円周上のピボットを円弧補間。
  - リアルタイムシミュレーションとコリジョン（`P2L_SIM` / `P2L_COLLISION`）：エディタと同一の XPBD ソルバでベイク済みシミュレーションをリアルタイム実行します。円・テーパードカプセル・ArtMesh CCD コリジョンと 3 つのモード（`Exclude` スイープ 2D 排斥、`SideEnvelope` 2.5D 側面エンベロープ、`OneWayFloor` 片面サポート）に対応し、メッシュ追従コリジョン端点はメッシュ回転に連動するローカルオフセットで不完全メッシュ外側へ延長可能です。対話型ソフト掴み（`p2l_sim_grab_*`）と自動減衰外力慣性（`p2l_inject_external_force`）も備えます。
- **物理**：Cubism `physics3.json` 意味論に準拠（中点正規化、固定ステップ補間、角度出力のみスケール適用、5 秒超でリセット）し、縦（Y）入出力（`PHYS` v2）、カスタム重力 / 風力（`PHYS` v3）、ランタイム風力上書き（`p2l_physics_wind`）、安定化（`p2l_physics_stabilize`）に対応します。
- **モーションクリップ**：線形、制限付きベジェ、ステップ、逆ステップカーブに対応します。単層再生ではコサインイージングのクロスフェード、多層再生では最大 `P2L_MAX_LAYERS`（16）層と優先度管理に対応します。
- **プロシージャル動作とロジックグラフ**：瞬き（`EyeBlink`、`p2l_blink_settings`。表情閉眼時は自動抑制）、呼吸（`Breath`）、視線追従（`look_at`。大角度回転時は自動減衰）、リップシンク（`lip_sync` / `p2l_lip_sync_samples`）に加え、任意のロジックグラフ VM（`GRPH`）がゼロヒープ確保で AOT バイトコードと状態遷移を実行します。更新順はモーションクリップ → ロジックグラフ → 表情 → プロシージャル動作 → 物理 → 変形・リアルタイムシミュレーションです。

## C ABI（現行バージョン 1.10）

ヘッダで `P2L_ABI_VERSION_MAJOR = 1`、`P2L_ABI_VERSION_MINOR = 10` を定義し、ホストは `P2L_ABI_COMPATIBLE(p2l_abi_version())` で互換性を確認します（計 219 個の純粋な C 関数をエクスポートし、Skiko や編集オーバーレイ等のデスクトップ専用フックは一切含みません）。

- **基本フロー（1.0）**：`p2l_rig_load` / `p2l_rig_load_ex` → ポーズ設定（`p2l_parameter_values` / `p2l_set_parameter`）→ `p2l_update(dt)` または `p2l_evaluate` → 頂点・色・不透明度・描画順・テクスチャ（`p2l_texture_png` / `p2l_texture_info`）の取得。表情（`p2l_expression`）、ヒット判定（`p2l_hit_test`）、ユーザーデータ（`p2l_mesh_user_data`）、パーツ排他ポーズ（`p2l_pose_show`）に対応。
- **ABI 1.1**：モデルとインスタンスの分離（スレッド間読み取り共有の `p2l_model_load` ＋ 独立ハンドルの `p2l_rig_create`、単一ハンドルは非スレッドセーフ）、段階更新（`p2l_update_stages`）、ホストパラメータ上書き層（`p2l_set_parameter_override`）、パーツ・隔離グループコマンド列（`p2l_render_commands` / `p2l_part_*`）、および `PGUI` / `META` 照会。
- **ABI 1.2**：多層モーションと優先度（`p2l_play_layer` / `p2l_set_layer_weight`）、`CEXT` イベントと非パラメータカーブ（`p2l_event_*`）、複数表情の重ね合わせ（`p2l_expression_add` / `remove`）、全体不透明度・色上書き、物理風力/安定化、動作パラメータ制御。
- **ABI 1.3**：組み込み CPU ソフトウェアレンダリング（`p2l_render`、`p2l_render_texture`）。
- **ABI 1.4**：メッシュ別変更フラグ（`p2l_mesh_changes`、Cubism dynamic flags 相当）、ログコールバック（`p2l_set_log`）、およびカスタムホストアロケータ（`p2l_set_allocator`、初回確保前にシングルスレッドで呼び出し、既定 feature `host-allocator` で提供）。
- **ABI 1.5–1.6**（任意有効化・未使用機能ゼロコスト・ホットパスゼロ確保）：
  - **深度順ヒット判定と透過抜粋**：`p2l_hit_test_ex`（描画順透過、1-bit 遅延アルファマスク、`OCCLUDER` 遮蔽）、`p2l_set_mesh_touch_policy` / `p2l_mesh_touch_policy`、GPU リードバック不要の占有矩形クラスタ（`p2l_occupied_rects`）、メッシュ境界（`p2l_mesh_bounds`）。
  - **ロジックグラフとステートマシン VM**：`p2l_graph_*` 入力と `p2l_state_machine_*` 状態照会・遷移（エディタの二モードロジックグラフパネルと対応）。
  - **対話型クロス物理とコリジョン**：瞬間外力慣性（`p2l_inject_external_force`）、ソフト掴み（`p2l_sim_grab_begin` / `move` / `end` / `tension`）、ArtMesh CCD 登録（`p2l_sim_add_mesh_collider` / `clear`）。
  - **埋め込み動的サーフェスとシェーダ**：ゼロコピー外部テクスチャ結合（`p2l_surface_bind_texture`）、3×3 平面ホモグラフィ（`p2l_surface_homography`）、遮蔽対応スクリーン/UV 双方向投影（`p2l_surface_screen_to_uv` / `uv_to_screen`）、OpenGL 3.3 Core / ES 3.0 組み込みシェーダ（`p2l_gl_shader_source`）。
  - **常駐省電力テレメトリ**：`p2l_frame_telemetry` で収束状態、次回内部イベントまでの起床ミリ秒、ダーティ矩形を取得。
- **ABI 1.7–1.8（ネイティブマルチプラットフォーム GPU 描画とモバイル Host）**：
  - **ABI 1.7**：同一デバイス／同一キューで動作するネイティブ **Metal** および **Direct3D 12** GPU 描画バックエンド（ならびにヘッドレス／ドライバレス環境向けのリファレンスソフトウェア GPU バックエンド）を追加し、ゼロコピーモデルプレビューとバイナリキャンバス／アトラスシーンストリームに対応（事前コンパイル済み DXBC および `.metallib` シェーダ）。
  - **ABI 1.8**：ネイティブ **OpenGL 3.3 Core / OpenGL ES 3.0**（標準 `p2l_gpu_target_gl_framebuffer` を含む）、**Direct3D 11**、**Vulkan 1.1+** GPU 描画バックエンドを追加し、純粋な 2D レイヤーメッシュシーンへ特化するとともに **iOS Metal** および Android / iOS / HarmonyOS NEXT 向けの任意 Cubism Host サポートを補完。
- **ABI 1.9**：
  - **完全な行列による描画**：`p2l_gpu_draw_rig_transform` を追加。`p2l_render` と同じ完全な行列（`[a, b, c, d, tx, ty]`）でモデルを GPU 描画し、任意の位置・大きさ・角度と反転に対応します。行列に NaN または無限大が含まれる場合は `false` を返します。拡大率とオフセットを受け取る `p2l_gpu_draw_rig` は従来どおりです。
  - **表情の優先度**（`p2l_set_expression_priority`）：開始した順序にかかわらず（ロジックグラフが開始した表情も含む）、優先度の低いものから高いものへ順に適用し、同じ優先度（既定値 0）では後から開始したものを後に適用。優先度はリグごとに保持され、表情の再生中に変更してもフェードは最初からやり直しになりません。`p2l_expressions_playing` は従来どおり開始した順に返します。
  - **フェードアウト中の表情の再開始**：`p2l_expression`、`p2l_expression_add`、ロジックグラフのいずれで開始しても、残っているウェイトから続き、いったん下がることなくフェードイン時間全体をかけて 1 まで上がります。停止と再開始の間に `p2l_update` を呼んでいなければ、停止しなかったものとして再生を続けます。ただし、同じ優先度の別の表情が後から開始され、まだ再生中またはフェードアウト中の場合は、0 からフェードインして後から開始された表情の上に適用され、残っていた分は元の位置でフェードアウトを続けます。
  - **無効状態のマスク**（`p2l_mesh_changes` の `P2L_MESH_INACTIVE`）：値がメッシュの形状、上位デフォーマ、所属パーツのいずれかのキー範囲外にあるとき、または上位ボーンが無効なとき、そのメッシュは無効状態となり、何もマスクしません。`p2l_render`・GPU・Web・Godot で結果は同じです。マスクを自前で描画するホストは、このメッシュを除外してください。非表示または透明なメッシュは引き続きマスクとして働きます。Cubism の `.moc3` モデルはこのフラグを報告せず、マスクは値にかかわらずクリップします。
- **ABI 1.10**：
  - **メッシュ単位の不透明度・描画順上書き**：`p2l_set_mesh_opacity` / `p2l_mesh_host_opacity` と `p2l_set_mesh_draw_order` / `p2l_mesh_host_draw_order` を追加し、元キーフォームを変更せずに単一メッシュの不透明度や描画順を上書き可能にします（`NaN` を渡すと上書きを解除して評価順へ復帰し、隔離グループ境界クランプと変更フラグを維持）。
  - **上書きの一括解除とパラメータリセット**：`p2l_clear_overrides(rig, mask)`（`P2L_OVERRIDE_PARAMETERS`、`P2L_OVERRIDE_OPACITY`、`P2L_OVERRIDE_COLORS`、`P2L_OVERRIDE_DRAW_ORDER`、`P2L_OVERRIDE_TOUCH`、`P2L_OVERRIDE_ALL` ビットフラグ）と `p2l_reset_parameters(rig)` を追加し、ホスト上書きの一括解除と全パラメータの既定値復帰に対応します。
  - **O(1) ID→添字ルックアップ群**：`p2l_clip_index`、`p2l_mesh_index`、`p2l_part_index`、`p2l_bone_index`、`p2l_expression_index`、`p2l_hit_area_index`、`p2l_surface_index` を追加し、既存の `p2l_parameter_index` / `p2l_graph_input_index` とあわせて遅延ハッシュ表による O(1) 検索へ統一します（重複時は先頭一致を維持）。
  - **ホスト色・表情状態の取得**：乗算/スクリーン色上書きを読む `p2l_mesh_host_colors` / `p2l_part_host_colors` と、現在のフェード重み・ホスト優先度を読む `p2l_expression_weight` / `p2l_expression_priority` を追加します。
  - **Unity / .NET ラッパー拡張**：`P2l.cs` の `P2lRig` にパラメータ上書き、一括解除、O(1) 添字検索、多層モーション、表情重み・優先度、パーツ／メッシュの不透明度・色・描画順上書き、ヒットテスト等のヘルパーを追加します。
- **安全境界**：全関数が null ハンドルを安全に受け付けます。内部 panic は FFI 境界を越えず、ハンドルを失効状態にして `p2l_rig_failure` で理由を返します（WASM ターゲット除く）。

## 描画設計・ソフトウェアレンダリング・各プラットフォーム統合

- **描画方式**：内蔵のマルチプラットフォームネイティブ GPU バックエンド（`p2l_gpu_*`：Direct3D 12、Direct3D 11、macOS/iOS Metal、OpenGL 3.3 Core / OpenGL ES 3.0、Vulkan 1.1+、およびリファレンスソフトウェア GPU バックエンド）で直接描画するか、ホスト側で評価済みジオメトリを取得し `p2l_runtime.h` 冒頭のプリマルチプライ浮動小数点合成規則に従って描画する 2 経路に対応します（`:format-compile` の `SoftwareRasterizer` と一致し、全 18 種の色ブレンドモード、Porter-Duff アルファモード、テクスチャアルファによる正反マスク、入れ子隔離グループを網羅）。
- **CPU ソフトウェアレンダリング（`p2l_render`）**：直近の評価結果を RGBA8 バッファへラスタライズします。非インターレース PNG デコードを内蔵し、KTX2 や外部テクスチャページは `p2l_render_texture` で供給します。独自 GPU レンダラを持たないホストやサムネイル・検証用途に適します。
- **ビルド済み配布物**：
  - **独立 MIT リリース（[`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest)）**：各バージョンで標準純 `.p2lrt` 版と `-cubism-host` 版の双方を提供し、フル版（`gpu-all`）および軽量 `-lite`（評価＋CPU `p2l_render`、内蔵 GPU バックエンド非搭載）デスクトップ C/C++ SDK（Windows x64/arm64、macOS universal2、Linux x86_64/aarch64 glibc・静的 `musl`）、Android NDK（`arm64-v8a`、`armeabi-v7a`、`x86_64`）、iOS `P2lRuntime.xcframework`（`arm64` 実機＋`arm64`/`x86_64` ユニバーサルシミュレータ）、Web/WASM、Godot 4.3+ アドオン（デスクトップ＋Android、`default-features = false` 軽量ビルド）、Unity UPM（デスクトップ＋Android＋iOS）を網羅します。
  - **PSD2Live 同梱およびソースキャッシュ**：PSD2Live のデスクトップ版はネイティブ `p2l_runtime`（`cubism-host` 込み）と独立した `psd2live_desktop_host` を同梱し、6 プラットフォーム向けヘッドレスポータブル版は `p2l_runtime` のみを同梱します（`psd2live_desktop_host` は含みません）。メインリポジトリのローリングプレリリース `runtime-prebuilt` では、`cargo` 未導入のソースビルド向けに Windows / Linux / macOS（`x86_64`・`aarch64`）全 6 ターゲットの `p2l_runtime` と `psd2live_desktop_host` 共有ライブラリを自動取得用に公開しています。
- **言語・プラットフォームバインディング**（詳細は [`runtime/bindings/README.md`](../../../runtime/bindings/README.md) 参照）：
  - **C/C++**：ヘッダと `runtime/examples/c/render_example.c`。
  - **.NET / Unity**：`bindings/csharp/P2lNative.cs`（全 219 個の P/Invoke 宣言を自動生成）、`P2l.cs`、ソフトウェア描画コンポーネント `bindings/unity/P2LCharacter.cs`。
  - **Android / iOS**：`runtime/build_android.sh` が NDK で `arm64-v8a` / `armeabi-v7a` / `x86_64` 向け `libp2l_runtime.so` をビルドし、CI で iOS XCFramework も同期ビルドします。
  - **Web**：書き出し先 `web` が `index.html`、`p2l.js`（ES モジュール `P2LPlayer`）、`p2l_runtime.wasm` を出力（ランタイム変更後は `./gradlew :targets:web:updateWasm` で更新）。WebGL が全ブレンドモード、マスク、隔離グループ、高度モード切替を完全実装。
  - **Godot 4**：`runtime/godot/` が `P2LCharacter` ノードを提供し、ヘッダ規則に沿ってシェーダとオフスクリーンビューポートで全ブレンドモード、通常/反転マスク、入れ子隔離グループを実装。

### プラットフォームと GPU バックエンド互換マトリックス（ABI 1.10）

| バックエンド | Windows | Linux | macOS | Android | iOS | HarmonyOS NEXT | Web |
| --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Direct3D 12** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Direct3D 11** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Metal** | — | — | ◇<sup>3</sup> | — | ~<sup>5</sup> | — | — |
| **OpenGL 3.3 / ES 3.0** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ◐<sup>6</sup> |
| **Vulkan 1.1+** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3,7</sup> | ◐<sup>4</sup> | ~<sup>5,7</sup> | ~<sup>5</sup> | — |
| **ソフトウェア** *（`p2l_render` / SW GPU）* | ●<sup>1</sup> | ●<sup>2</sup> | ◇<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ~<sup>6</sup> |

> **凡例：** `●` 実機 + CI 検証済み · `◐` 実機検証済み（CI ビルド確認） · `◇` CI 検証のみ · `~` 理論対応（実装・ビルド可、実機検証待ち） · `—` 非対応 / 非互換。
>
> <sup>1</sup> **Windows**：独立・内蔵 GPU の双方で実機検証済み。CI でも WARP 上の D3D12 / D3D11 とソフトウェア描画を自動検証。  
> <sup>2</sup> **Linux**：独立 GPU 環境で実機検証済み。CI では x86_64・ARM64 上で Xvfb（Mesa llvmpipe）および Mesa Lavapipe により自動検証。  
> <sup>3</sup> **macOS**：CI の Apple Silicon（Metal API Validation 有効）および Intel ランナー上で Metal とソフトウェア描画を検証。macOS の OpenGL は非推奨のため Metal を推奨。  
> <sup>4</sup> **Android**：`arm64-v8a` 実機で検証済み（任意の `cubism-host` 動的読み込み含む）。リリース CI で `arm64-v8a`・`armeabi-v7a`・`x86_64` をクロスコンパイル。  
> <sup>5</sup> **iOS・HarmonyOS NEXT**：iOS はリリース CI で `P2lRuntime.xcframework`（実機＋シミュレータ）をクロスコンパイル。HarmonyOS NEXT は GLES 3.0 / Vulkan / ソフトウェアと任意 Host 経路を実装済み（いずれも実機検証待ち）。  
> <sup>6</sup> **Web**：実ブラウザで `p2l.js`（WebGL）+ `p2l_runtime.wasm` を検証済み（CI で WASM32 ビルドを確認）。ネイティブ `p2l_gpu_*` は WASM32 非対象、CPU `p2l_render` は WASM32 でビルド・エクスポート済み。  
> <sup>7</sup> **MoltenVK**：macOS / iOS 上の Vulkan は MoltenVK 経由（`libMoltenVK.dylib` / `libvulkan.1.dylib` またはホスト提供の `vkGetInstanceProcAddr`）。
