<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <a href="README.zh.md">中文</a> · <strong>日本語</strong> · <a href="README.ko.md">한국어</a></sub></p>

# Godot 4 向け `P2LCharacter` ノード

GDExtension（`godot-rust`、Godot 4.3+）として実装され、[PSD2Live](https://github.com/tsunehimatoi/psd2live) から書き出した `.p2lrt` リグを `p2l-runtime` 経由で再生します。MIT ライセンス。

```bash
cargo build --release          # target/release/p2l_godot.{dll,so,dylib} を生成
```

`demo/p2l.gdextension` をプロジェクトへコピーし、ライブラリパスをビルド成果物へ向けた上で、`P2LCharacter` ノードを追加して **Rig Path** に `.p2lrt` ファイルを指定します。

| メンバー | 説明 |
| --- | --- |
| `rig_path`、`load(path)` | 再生するリグパス。読み込み完了時に `rig_loaded` を送出 |
| `centered` | キャンバスをノード中央基準で描画（既定）または左上基準で描画 |
| `autoplay`、`play(id)`、`stop()`、`get_clip_ids()` | クリップの再生・クロスフェード |
| `behaviors` | 挙動ビットマスク：`1` まばたき、`2` 呼吸、`4` 視線、`8` リップシンク（既定はまばたき＋呼吸） |
| `look_at_mouse`、`look_at_point(global)` | マウスまたは指定グローバル座標へ視線追従 |
| `lip_sync(level)` | 口の開き具合 `0..1` |
| `set_parameter(id, value)`、`get_parameter(id)`、`get_parameter_ids()` | クリップおよび挙動の下にある基本ポーズパラメータ |
| `advance(delta)`、`reset_physics()` | 手動ステップ（通常は毎フレーム自動進行）。リセット時はリアルタイムクロスも初期化 |
| `get_expression_ids()`、`set_expression(id)` | モーション上に表情をフェードイン（空文字列でフェードアウト） |
| `hit_test(global)` | グローバル座標下のヒットエリア（`HitAreaHead`、`HitAreaBody` 等）、非該当時は空文字列 |
| `advanced_features`、`get_advanced_available()`、`set_advanced(features)` | リグが備える拡張機能を有効化：`1` 弧線スキニング、`2` 厳密リンク、`4` リアルタイムクロス＆髪、`8` 衝突。`0`（既定）は Cubism 互換モード |
| `get_pose_group_sizes()`、`show_pose(group, entry)` | パーツポーズ切替：各グループで指定パーツを表示し他をフェードアウト |
| `get_bone_ids()`、`get_bone_transform(id)` | ノード空間におけるスケルトンボーンの変換を取得（アクセサリ装着等に使用） |

ノードは `include/p2l_runtime.h` 冒頭の規則に従って描画します。各メッシュはリグの描画順に個別の CanvasItem として描画され、乗算色・スクリーン色・不透明度・マスク被覆率を乗算済みテクスチャへ適用するシェーダーで合成します。Over での Normal、Cubism の Add／Multiply（任意の Alpha モード）、Out はハードウェアブレンドを使用し、下層色を読み取るその他のカラーモードや Atop / Conjoint / Disjoint Over は下層バッファを参照します。

分離グループはターゲットビューポートと同解像度のオフスクリーン Viewport レイヤーへ所属メッシュを描画し、グループの描画順位置で単一の CanvasItem としてブレンドモード・不透明度・乗算／スクリーン色・マスク付きで合成します（入れ子対応）。Godot の Forward+ / Mobile レンダラーではバックバッファコピー時に Alpha が失われるため、レイヤー内で下層色を読むアイテムは独自サブビューポートでここまでのレイヤーを複製して参照します。グループ外では画面コピーを参照します（不透明シーン上では厳密、透過ウィンドウ上では近似）。

被覆率ビューポートはマスクメッシュ集合ごとに 1 カラーチャンネルへ未遮蔽率を保持します（1 ビューポートあたり最大 3 集合）。各マスクはテクスチャの `1 - alpha` を該当チャンネルに乗算し、メッシュやレイヤーは自ピクセルで合成被覆率をサンプルします（反転マスクでは未遮蔽率を使用）。各分離レイヤー、レイヤー内で下層を読むアイテム、および被覆率ビューポートは画面サイズのレンダーターゲットと 1 フレームあたり 1 パスを消費します。

`demo/` のサンプルはコマンドライン引数からリグを読み込めます：

```bash
godot --path demo -- --rig model.p2lrt                     # ウィンドウ表示・マウス視線追従
godot --path demo -- --rig model.p2lrt --shot frame.png    # 1 秒後のフレームを保存して終了
godot --headless --path demo --script smoke_test.gd -- model.p2lrt
```

エディター側テストの `GodotLayerSamplesTool`（`PSD2LIVE_TOOLS=1`）は、背景および入れ子分離グループ上の全カラー／Alpha ブレンド組、色・不透明度・正反マスク（メッシュ／パーツ単位）を網羅するテストリグと期待サンプル色を出力します。`--resolution 800x600 ... --shot` で描画結果と比較検証できます。
