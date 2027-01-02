<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/P2LRT_V2.md) · [English](../../en/spec/P2LRT_V2.md) · [한국어](../../ko/spec/P2LRT_V2.md) · **日本語**

# `.p2lrt` 2.0 形式

[ランタイム](RUNTIME.md)

状態：コンテナ、コアチャンク（ネイティブプリミティブ `BONE` v2・`INFL` v1–2・`SLCE` および `PHYS` v1–3 を含む）、`PGUI`、`META`、拡張チャンク `BONE` v1・`SKIN`・`COLL`・`SIMS`・`MCOL` / `MCSM`・`WALL`・`SURF`・`TOCH`・`GRPH`、および付帯チャンク `EXPR`・`HITA`・`UDAT`・`POSE`・`CEXT` がすべて実装済みで、書き出しは既定でバージョン 2 です。リーダーはすべての圧縮方式、配列エンコーディング、テクスチャページ種別に対応します。ライターは deflate / zstd 圧縮および任意のコンパクト浮動小数点符号化（`compact_floats`：`f16` / `unorm16`）に対応し、テクスチャページは埋め込み PNG で書き出します。

## 目標

- **拡張規則を一度で確定する**：2.0 以降の機能追加はチャンク追加のみで行い、既存レコードレイアウトは変更せず、メジャーバージョンを上げません。
- **コア層は Cubism と等価**：コアチャンクを読むだけで完全再生でき、v1 とビット単位で一致し、意味論は moc3 と一対一に対応します。
- **拡張層は任意**：ランタイムスキニング、頂点シミュレーション、コリジョンなどの高度データは任意チャンクに置き、非対応ランタイムは Cubism 相当へフォールバックします（単一ファイル・デュアルモード）。
- **読み込みやすさ**：ランダムアクセス、オンデマンド読み込み、配列のゼロコピーに対応し、単一ファイルに既存サイドカー内容を格納できます。
- **再現性**：同一 IR からはバイト単位で完全一致する出力を得られ、タイムスタンプなど可変データを含みません。

非目標：汎用シーン形式、編集可能プロジェクト形式（プロジェクトは引き続き `.psd2live`）、暗号化や難読化。

## コンテナ

リトルエンディアン。ファイルはヘッダ、チャンク目次（TOC）、チャンクデータで構成されます。

```
Header  (32 バイト)
  u8[8]  magic        "P2LRT\0\0\0"
  u16    major        = 2
  u16    minor        ライターが知る最高マイナーバージョン（情報用のみ）
  u32    flags        bit0 名称除去済み。残りは予約、0 を書く
  u32    chunk_count
  u32    toc_offset   = 32
  u32    reserved[2]  0 を書く
TOC     chunk_count × 40 バイト
  u8[4]  tag          4 文字 ASCII。大文字は標準チャンク、小文字はベンダー/独自チャンク
  u16    version      チャンクバージョン（レイアウトと評価意味論）
  u16    flags        bit0 必須、bit1 CRC あり、bit2–3 圧縮方式（下記）、残りは 0
  u64    offset       ファイル先頭からのチャンクデータオフセット（16 バイト境界整列）
  u64    length       ファイル上の格納バイト数（パディング除外。圧縮時は圧縮後長）
  u64    raw_length   展開後バイト数。非圧縮時は length と同値
  u32    crc32        格納バイト（圧縮後）に対する IEEE CRC32（bit1=0 のときは 0）
  u32    reserved     0 を書く
Chunks  各チャンクデータ。チャンク間は 0 埋めで 16 バイト境界へ整列
```

- ヘッダ `magic` の先頭 5 バイトは v1 と共通です。v1 は `magic` の直後に `u32 version = 1`、v2 は同位置に `u16 major = 2, u16 minor` を置きます。リーダーは u32 として読み、値が 1 なら v1、下位 16 ビットが 2 なら v2 として解析し、それ以外は拒否します。
- 同一の標準タグは 1 ファイル内に最大 1 回のみ出現できます。ファイル内のチャンク順は任意ですが、ライターは本書の「コアチャンク」表の順で書き出します。
- チャンク同士の重複は禁止され、すべてのチャンクはファイル範囲内に収まる必要があります。最終チャンク（パディング含む）の後ろに余剰データがあってはいけません。
- オフセットと長さは u64 であり、自身のアドレス幅（WASM32 など）を超える場合、リーダーは切り詰めずファイルを拒否します。

### チャンク圧縮

| flags bit2–3 | 方式 | 格納内容 |
| --- | --- | --- |
| 0 | なし | 生チャンクデータ |
| 1 | deflate | zlib ストリーム（RFC 1950） |
| 2 | zstd | 単一 zstd フレーム（RFC 8878）、外部辞書なし |
| 3 | 予約 | リーダーは拒否 |

- リーダーは deflate と zstd の双方に対応する必要があります。展開後長は `raw_length` と一致しなければ拒否し、展開結果は 16 バイト整列バッファへ格納して非圧縮チャンクと同様に解析します。
- 圧縮は格納形式のみを変え、チャンク内容を変えません。チャンク内のオフセットと配列整列はすべて展開後データ基準です。
- 圧縮チャンクはゼロコピーできません。メモリマップやストリーミング読み込みを行うホストは非圧縮ファイルを選択してください。
- ライターは既定で非圧縮です。書き出しオプションで圧縮を有効にすると、サイズが小さくなるチャンクのみ圧縮します。すでに圧縮済みのテクスチャペイロード（PNG、KTX2）を含む `TEXR` は圧縮しません。圧縮後に小さくならないチャンクは非圧縮で書き出します。
- バイト単位の安定性は同一ライターバージョン・同一圧縮設定下で保証され、一致比較は展開後のチャンク内容で行います。

### 互換ルール

| 状況 | リーダーの動作 |
| --- | --- |
| `major` が 1 でも 2 でもない | 拒否 |
| 既知タグで `version` ≤ 対応バージョン | 対応バージョンで解析し、ちょうど `length` バイト読み切る |
| 既知タグで `version` が上位 | 未知チャンクとして扱う |
| 未知チャンク、非必須 | スキップ |
| 未知チャンク、必須 | 拒否し、エラーメッセージにタグを記載（「機能 XXXX が必要」） |
| 必須コアチャンクの欠落 | 拒否 |
| CRC 不一致（ホストが検証を要求した場合のみ） | 拒否 |
| 予約圧縮方式、展開失敗、または展開長 ≠ `raw_length` | 拒否 |

`minor` は判定に使わず診断用のみとします。

### 拡張ルール

1. 同一メジャーバージョン内で、公開済みチャンクバージョンのレイアウトと評価意味論は変更しません。
2. 既存オブジェクトに属性を足す場合は、元レコードを変えずオブジェクト添字で対応する「並列チャンク」を追加します（例：メッシュにスキニングを足す際は `MESH` を変えず `SKIN` チャンクを追加）。
3. チャンク内に「フラグが 1 なら追加バイトを読む」といった条件付きフィールドは置かず、任意内容は独立チャンクまたは明示長で包みます。
4. チャンクの評価意味論を変える場合はチャンクバージョンを上げ、旧バージョンは旧意味論で評価します。
5. コアチャンクは拡張チャンクに一切依存しません。拡張チャンクはコアチャンクおよび先に定義された拡張チャンクのみ参照できます。
6. ベンダー・実験チャンクは小文字タグかつ非必須とし、標準チャンクは大文字タグとします。

## 基本エンコーディング

| 名称 | エンコーディング |
| --- | --- |
| `u8/u16/u32/i32/f32` | リトルエンディアン。f32 は有限値必須 |
| `ref` | u32 添字。null 許容参照は i32（-1 が null） |
| `sref` | u32 文字列テーブル添字（`STRS`）、`0xFFFFFFFF` が空 |
| `rgb` | 3 × f32 |
| `str` | `STRS` 内部のみで使用。他の文字列はすべて `sref` |
| `array<T>` | まずチャンク内 4 バイト境界まで 0 埋めし、`u8 codec, u8 reserved[3], u32 count` に続けて `count` 要素を格納 |
| `grid<F>` | v1 と同様：`u16 axes`（`0xFFFF` はグリッドなし）× `{ ref parameter, array<f32> keys }`、`u32 cells` × `{ u16 coordinate[axes], F }` |
| `channels` | v1 と同様：`u8 n` × `{ u8 channel, u8 kind, grid<value> }`。channel は順に DrawOrder、Opacity、MultiplyColor、ScreenColor、FlipX、FlipY、GlueIntensity。kind は 0 スカラー、1 色、2 フラグ |
| `bindings<S>` | v1 と同様：`u16 n` × `{ ref parameter, array<f32> keys, u32 neutral, u8 present + S（各キー）, u16 n × { ref limit_parameter, u16 n × { f32 value, f32 weight } } }` |

配列エンコーディング（`codec`）：

| 値 | 要素 | 用途 |
| --- | --- | --- |
| 0 | f32 | 既定。すべての整合性テストで使用 |
| 1 | f16 | 任意のサイズ最適化（位置、オフセット） |
| 2 | unorm16 | 任意のサイズ最適化（UV、範囲 [0,1]） |
| 16 | u16 | インデックス（頂点数 ≤ 65535 時） |
| 17 | u32 | インデックス |
| 32 | u8 | バイト列（テクスチャペイロード） |

浮動小数点配列の codec 1・2 はホストが「配布サイズ最適化」を明示選択した場合のみ書き出します。リーダーは全 codec に対応し、デコード後は f32 と同等に扱います。配列は自己整列（ヘッダがチャンク内 4 バイト境界開始・8 バイト長のため要素も 4 バイト整列、チャンク自体が 16 バイト整列）するため、codec 0/16/17 の配列はスライスとして直接参照できます。配列前パディング以外のレコード内パディングはなく、スカラーは非整列になり得ます。

## コアチャンク

すべて必須チャンク（フラグ bit0）で、バージョンは `PHYS` を除き 1 です。評価意味論は[ランタイム](RUNTIME.md)の「評価規則」「物理」「モーションクリップ」各節に従います。フィールド順と件数幅は v1 と同じで、文字列が `sref`、浮動小数点配列・インデックス・バイト列が `array<T>`、テクスチャページに種別追加という点のみ異なります。

| タグ | 内容 | 必須存在 |
| --- | --- | --- |
| `STRS` | 文字列テーブル | はい |
| `CANV` | キャンバス：f32 width, height, originX, originY, pixelsPerUnit（-1 でなし） | はい |
| `PARM` | パラメータ | はい（0 件可） |
| `DEFM` | デフォーマ（親が先） | はい（0 件可） |
| `BONE`（v2） | ネイティブボーン階層・ローカルポーズ・バインド変換（コアプリミティブ） | いいえ |
| `PART` | パーツ | はい |
| `MESH` | メッシュ | はい |
| `INFL`（v1–2） | メッシュ変形影響（ボーンスキニングウェイトおよび影響プリミティブ。v2 は強度モジュレータパラメータを含む） | いいえ |
| `SLCE` | 前後分割スライス（SurfaceSlice） | いいえ |
| `GLUE` | Glue | いいえ（省略時 0 件） |
| `DRAW` | 描画ツリー | はい |
| `TEXR` | テクスチャページ | いいえ（省略時なし） |
| `PHYS` | 物理グループ | いいえ |
| `CLIP` | モーションクリップ | いいえ |
| `ROLE` | パラメータロール | いいえ |

モーションクリップのイベント、非パラメータカーブ、カーブ別フェードは非必須の付帯チャンク `CEXT` に格納されます（後述「付帯チャンク」参照）。

「必須存在」が「いいえ」のチャンクは欠落時に空集合として扱います。存在する場合でもコア評価に参加するため必須フラグを付けます。

### `STRS`

```
u32 count
u32 offsets[count + 1]   各文字列の blob 内開始・終了オフセット
u8  blob[...]            UTF-8、終端 0 なし
```

ライターは重複排除します。ヘッダ flags bit0（名称除去済み）が 1 のとき、すべての `name` フィールドは空 `sref` になりますが `id` は保持され、ホストは id でパラメータやメッシュを検索します。

### `PARM`

`u32 n` × `{ sref id, sref name, f32 min, max, default, u8 flags (1 blend, 2 repeat) }`

### `DEFM`

`u32 n` × デフォーマ（親は子より先に配置）：

```
u8 kind (0 Warp, 1 Rotation), sref id, i32 parent, i32 part,
u8 flags (1 visible, 2 enabled, 4 flipX, 8 flipY, 16 bilinear),
f32 opacity, rgb multiply, rgb screen
Warp:     u32 columns, rows, grid<array<f32> points>, channels,
          bindings<{ array<f32> points, f32 opacity, rgb multiply, rgb screen }>
Rotation: f32 baseAngle, grid<{ f32 x, y, angle, scale }>, channels,
          bindings<{ f32 x, y, angle, scale, u8 flipX, u8 flipY, f32 opacity, rgb multiply, rgb screen }>
```

### `PART`

```
u32 n × { sref id, sref name, u8 flags (1 visible, 2 sketch), u8 groupMode, i32 drawOrder,
          u32 n × { u8 kind (0 part, 1 mesh), ref target },
          channels, composite,
          bindings<{ f32 drawOrder, f32 opacity, rgb multiply, rgb screen }> }
composite = { u8 blend, u8 alphaBlend, u32 n × ref maskMesh, u32 n × ref maskPart,
              u8 invertMask, f32 opacity, rgb multiply, rgb screen }
```

### `MESH`

```
u32 n × { sref id, sref name, i32 parent, u8 blend, u8 alphaBlend, u32 n × ref maskMesh,
          u8 flags (1 invertMask, 2 culling, 4 visible, 8 geometry), i32 texturePage,
          [geometry] array<f32> positions, array<f32> uvs, array<u16|u32> indices,
          grid<array<f32> deltas>, channels,
          f32 drawOrder, f32 opacity, rgb multiply, rgb screen,
          bindings<{ array<f32> deltas, f32 drawOrder, f32 opacity, rgb multiply, rgb screen }> }
```

`[geometry]` は flags bit3 が 1 の場合のみ出現し、`CLIP` のベジェ制御点もセグメント種別が 1 の場合のみ出現します。この 2 箇所は v1 との一対一対応のため残した条件付きフィールドであり、拡張ルール 3 の唯一の例外です。

### `GLUE`

`u32 n × { sref id, ref meshA, ref meshB, f32 intensity, u32 n × { u32 a, u32 b, f32 weightA, f32 weightB }, channels }`

### `DRAW`

描画ツリーのルートグループ（再帰）：`{ i32 part, i32 drawOrder, channels, u8 hasComposite, [composite], u32 n × { u8 kind (0 group, 1 mesh), group | ref mesh } }`

### `TEXR`

```
u32 n × { u8 kind, u32 width, height, payload }
kind 0  PNG         payload = array<u8> png      全ランタイム対応必須
kind 1  KTX2        payload = array<u8> ktx2     任意。非対応ランタイムは利用不可を報告
kind 2  外部ファイル  payload = sref uri           モデルファイルからの相対パス、ホストが読み込み
```

`p2l_texture_png` は非 PNG ページに対して空を返します。新規の `p2l_texture_info(i)` は kind、幅・高さ、uri を返します。

### `PHYS`

`f32 fps (0 はランタイム既定), u32 n × { sref id, sref name, inputs, outputs, segments, normalization }`（各フィールドは v1 と同様）。

入出力の `u8 source` は 0 横（X）、1 角度、2 縦（Y、Cubism physics3 の `Y`）です。チャンクバージョン 2 で縦（Y）を許可し、チャンクバージョン 3 でチャンク内にカスタム重力・風力ベクトル（`gravityX/Y`、`windX/Y`）を追加出力します。ライターは必要に応じてバージョン 1・2・3 を選択し、未対応の旧ランタイムは誤読せず必要なバージョンを報告できます。縦入力は正規化値をルートの y 変位へ加算し、縦出力はその頂点の前頂点に対する y オフセットを読みます（横と同様、並進出力のスケールは 0、Cubism 準拠）。バージョン 1 ファイル（書き出しオプション `v1`）は縦入出力とカスタム力場を書かず損失レポートに記載します。

### `CLIP`

v1 と同様（文字列は `sref`）。

### `ROLE`

`u32 n × { sref role, u32 n × ref parameter }`

## パラメータ UI チャンク `PGUI`（非必須）

ホストがパラメータパネルを表示するためのメタデータであり、評価には関与しません。非対応または不要なランタイムはスキップします。チャンクバージョン 1：

```
u32 n × { ref parameter, array<f32> keys }        スナップ値：持つパラメータのみ、keys 昇順
u32 n × { ref horizontal, ref vertical }          2D ジョイスティック：2 パラメータの平面操作
u32 n × node                                      パラメータグループツリー（先行順展開）
node = { u8 kind (0 パラメータ, 1 グループ), u8 open, u8 label (0 なし, 1 プリセット, 2 カスタム), u8 reserved,
         i32 parameter (グループ時は -1), sref id, sref name, sref preset, u32 argb, u32 children }
```

- ノードは固定長レコードで全フィールドを常に出力します。パラメータノードでは `id`・`name`・`preset` が空、グループノードでは `parameter` が -1、`label` が 1 以外なら `preset` が空、2 以外なら `argb` が 0 です。`children` は直後に続く直接子ノード数です。
- ヘッダ flags bit0（名称除去済み）が 1 のとき、グループ `name` は空になります。
- グループツリーに含まれないパラメータは、ホストが `PARM` 順で末尾に配置します。
- `RigIR.restPose` はキャンバス空間ベースメッシュを持つ形式（Spine など）専用であり、p2lrt はパラメータから直接評価するため書き出しません。

## 情報チャンク `META`（非必須）

`u32 n × { sref key, sref value }`。標準キーは `generator`、`generator_version`、`source_hash`（キャッシュ・診断用のソースハッシュ）、`capabilities`（読み込み前表示用のスペース区切り拡張タグ一覧）。再現性のためタイムスタンプは書きません。

## 評価段階と拡張フック

コア評価は次の段階に固定され、拡張チャンクは明示されたフックでのみ作用します。各チャンク仕様には接続先フックと置換対象を明記する必要があります。

| 番号 | 段階 | コア内容 | 拡張フック |
| --- | --- | --- | --- |
| 1 | パラメータ | モーションクリップ → プロシージャル動作 → Cubism 振り子 → クランプ / ラップ | **H1 パラメータ上書き**：置換対象パラメータを既定値とし、置換対象振り子グループをスキップ |
| 2 | デフォーマ | 親が先、Warp / 回転フレーム | **H2 フレーム置換**：指定デフォーマを精密合成フレームで置換（折りたたみリンクなど） |
| 3 | ボーンフレーム | なし（コア層にボーンなし） | **H3 ボーンフレーム**：デフォーマフレームまたは仮想フレームから各ボーンのキャンバス変換を求め、H4・コリジョン・ホスト装着へ提供 |
| 4 | メッシュ | 静止位置 + キーフォーム変位 + ブレンドシェイプ → 親変換 | **H4 メッシュ寄与置換**：指定メッシュの指定寄与（スキニング軸キーフォーム、指定ブレンドシェイプ）を拡張計算で置換し、残りは通常評価 |
| 5 | Glue | 頂点ペアの引き合い | なし |
| 6 | 時間ステップ後処理 | なし | **H6 頂点シミュレーション**：dt を使い今回の評価頂点を目標に固定ステップ計算し、対象メッシュ頂点を上書き。コリジョンもここで解決 |
| 7 | 描画順 | 描画ツリー整列 | なし |

フック共通ルール：

- 拡張が無効なとき全フックは無操作となり、コア評価と同一コードパスを通ります。
- H1 の上書きは評価全体に作用します。ライターは置換対象ジオメトリのみ駆動するパラメータ（`ParamSim*` など）しか列挙できないため、チャンネルへ影響しません。
- `p2l_evaluate`（dt なし）は H6 を進めず、シミュレーションメッシュは直前のシミュレーション状態（未実行時は目標形状）を表示します。

### 拡張チャンクの共通ヘッダ

各拡張チャンクのペイロード先頭には統一の上書き宣言を置き、内容を理解しないリーダーでも置換対象を把握できるようにします（診断・`META` 表示用）。

```
u16 feature_bit           p2l_set_advanced の機能ビットに対応
u16 hooks                 ビット集合：H1=1, H2=2, H3=4, H4=8, H6=32
u32 n × ref parameter     H1 で既定値に上書きするパラメータ
u32 n × ref physicsGroup  H1 でスキップする振り子グループ
u32 n × ref deformer      H2 でフレーム置換するデフォーマ
u32 n × { ref mesh, u32 n × ref axisParameter, u32 n × u32 binding }
                          H4 で置換する寄与（対象軸を既定値にし、対象ブレンドシェイプを除外）
u32 n × u8[4] depends_on  依存する他の拡張チャンクタグ
```

この直後にチャンク固有データが並びます。依存チャンクが欠落または無効な場合、その拡張は自動で無効化されます。

### 機能ビットとモード切替

| ビット | チャンク | 説明 |
| --- | --- | --- |
| 1 | `SKIN`（仮想ボーン参照時は `BONE` 必要） | ランタイムスキニング |
| 2 | `BONE` の円弧 | 精密リンク（円弧補間ピボット） |
| 4 | `SIMS` | 頂点単位リアルタイムシミュレーション |
| 8 | `COLL`（`SIMS` 必要。シミュレーションと同時に有効化） | コリジョン |

- `p2l_advanced_available()` はファイルが持ちかつランタイムが対応するビットを返します。`p2l_set_advanced(bits)` は実際に有効化したビットを返し、0 は Cubism モード（既定）です。切替時にシミュレーション状態をリセットします。
- `p2l_bone_count / p2l_bone_id / p2l_bone_transform` は H3 のボーンフレームを出力します。
- 時間ステップ拡張は固定ステップ（ステップ幅をチャンク内に記載）・シングルスレッド・固定走査順とし、1 回の更新ステップ数に上限を設けて超過時間を破棄し、最後の 2 ステップ間を補間します（`PHYS` と同じ方式）。

## 拡張チャンク `BONE`（バージョン 1）

```
共通ヘッダ                   feature 2、hooks H2 | H3、deformers = 円弧を持つデフォーマ
u32 n × deformer            仮想ボーン：DEFM 形式の回転デフォーマ記録、i 番目の添字は n_DEFM + i
                            親は DEFM のデフォーマまたは先行する仮想ボーン
u32 n × { ref deformer, sref id }            ホストが装着可能なボーン（DEFM または仮想ボーン）
u32 n × { ref deformer, ref parameter, f32 cx, cy }   円弧
```

- **仮想ボーン**：スケルトンベイク時に直接メッシュがぶら下がらず切り詰め・折りたたまれたボーン。ランタイムスキニングでのみ評価され、コア評価には関与しません。パラメータと角度の関係はベイク前の回転デフォーマと一致します（角度 = パラメータ値 × 方向、ピボットはボーン位置）。
- **円弧**：その回転デフォーマのピボットが `parameter` 1 軸のみにキーを持ち、各キー位置が親空間の点 (cx, cy) を中心とする同一円周上に乗るもの。精密リンク有効時、隣接キー間のピボットは弦ではなく角度と半径で円弧補間します。ライターは 4 キー以上・同一円周上・回転方向一致・各ステップ半周未満を満たすピボットのみ円弧を出力します。
- `p2l_bone_count / p2l_bone_id / p2l_bone_transform` で装着可能ボーンを列挙し、仮想ボーンの変換は現在パラメータから即時計算します。

## 拡張チャンク `SKIN`（バージョン 1）

```
共通ヘッダ                   feature 1、hooks H4、寄与置換なし
u32 n × {
  ref mesh                  親が回転デフォーマかつ bones に含まれる
  u32 n × { ref parameter, array<f32> keys }   スキニング軸：ベイク時にサンプリングしたパラメータとキー
  u32 n × ref deformer      ボーン：DEFM または仮想ボーンの回転デフォーマ
  array<u16|u32> from, array<u16|u32> to, array<f32> weight   頂点別 2 ボーンウェイト（長さ 0 ならランタイム適合）
}
```

評価（H4、メッシュ親空間、親変換の前）：

1. 各ボーン b が静止姿勢から頂点を運ぶ変換：A_b = H⁻¹ · B · B_rest⁻¹ · H_rest（H はメッシュ親フレーム、B はボーンフレーム、いずれも現在パラメータでのキャンバス変換）。
2. 2 ボーン線形ブレンド：LBS(v) = (1 − w) · A_from(v) · p + w · A_to(v) · p（p は静止位置）。
3. メッシュへ LBS(現在値) − Σ_c w_c · LBS(c) を加算（c は現在値を挟むスキニング軸キー組合せ、w_c はベイクと同一の多重線形ウェイト、他パラメータは現在値）。

この補正はすべてのキー組合せ上で厳密に 0 になるため、高度モードはベイクされた各キー上で Cubism モードと完全一致し、キー間ではベイクの弦をボーンの円弧へ置き換えます。ウェイト省略時は有効化時にランタイムが適合計算を行い、全キー組合せ（最大 1024、超過時は軸ごと）でベイク位置を最も再現するボーンペアとウェイトを選びます（同点時は単一ボーンへ剛体追従）。

ライターは、親が回転デフォーマであり、その配下（仮想ボーン含む回転デフォーマ連鎖）にメッシュ軸でキーを持つ回転デフォーマが存在するメッシュに対して `SKIN` を出力します（最大 16 ボーン、8 軸）。脚メッシュは立ちポーズ Warp に付くためベイクのまま維持します。

## 拡張チャンク `COLL`（バージョン 1 / 2）

```
共通ヘッダ                   feature 8、hooks H6
u32 n × { sref id, u8 capsule, i32 deformer, i32 mesh, u32 vertexA, u32 vertexB,
          f32 ax, ay, bx, by, radiusA, radiusB, friction
          [, u8 mode, f32 stiffness, f32 restitution, f32 normalAngle, f32 openArcStart, f32 openArcSweep, u8 inside (v2)] }
```

コリジョン形状は円（capsule=0、a 端のみ使用）または a から b へ半径 radiusA〜radiusB に変化するカプセル（半径はキャンバスピクセル）です。位置は次のいずれかで決まります。

- **メッシュ頂点追従**：mesh ≠ -1 のとき、両端はそのメッシュの vertexA / vertexB の現在評価位置をアンカーとし、`(ax, ay)`・`(bx, by)` がメッシュの 2D 剛体回転に連動するキャンバス空間オフセットになります（ゼロなら頂点直結）。不完全なメッシュ（スカート内の途中までしかない脚など）の外側へコリジョンを滑らかに延長でき、エディタとランタイムで同一の配置・ソルバ計算を行います。
- **デフォーマ追従**：deformer ≠ -1（仮想ボーン可）のとき、(ax, ay)・(bx, by) はそのデフォーマのローカル座標点。
- **固定**：両方 -1 のとき、キャンバス上の固定点。

friction は 0–1 で接触時に打ち消す滑り割合です。非既定モード使用時はバージョン 2（`u8 mode`）、拡張モードや連続物理パラメータ（`stiffness`・`restitution`・`normalAngle`）使用時はバージョン 3 を書き出します。

- `0`（`Exclude`）：全方向 2D 排斥（スイープ線分 CCD によりフレームレート非依存で貫通防止）。
- `1`（`SideEnvelope`）：2.5D 側面エンベロープ（スカートと脚など）。中央粒子を脚の前に重ねたまま、左右のトポロジー外周粒子を全有効エンベロープの結合水平範囲外に拘束します。
- `2`（`OneWayFloor`）：`normalAngle` 方向（既定 `90°`＝上面サポート、任意角度可）の一方向バリア。
- `3`（`Contain`）：内部拘束境界（外側へ抜けた粒子を領域内へ引き戻します）。
- `4`（`ForceField`）：ソフト反発クッション場（滑らかに押し返します）。

コリジョンはシミュレーション内でのみ機能し、`SIMS` の各シミュレーションが回避対象コリジョンを列挙します。

## 拡張チャンク `SIMS`（バージョン 1）

```
共通ヘッダ                   feature 4、hooks H1 | H4 | H6。parameters と physics groups は各シミュレーション置換項の和集合
u32 n × {
  sref id, f32 fps, u32 substeps, f32 gravityX, gravityY, windX, windY, pinCompliance
  u32 n × { ref mesh, u32 vertexCount }                 対象メッシュ（粒子はこの順に並ぶ）
  array<f32> invMass, damping, windFactor, pinWeight, goalCompliance, goalOffsetX, goalOffsetY
  array<u32> anchorMesh (0xFFFFFFFF は自身追従), array<u32> anchorVertex
  array<u32> stretchA, stretchB; array<f32> rest, compliance, compressionCompliance
  array<u32> triA, triB, triC; array<f32> areaCompliance
  array<u32> bendT1, bendT2; array<f32> bendCompliance
  array<u32> weldA, weldB; array<f32> weightA, weightB, weldCompliance
  array<u32> longParticle, longRoot; array<f32> maxDistance
  u32 n × ref parameter                                 このシミュレーションが置換するベイクモードパラメータ
  u32 n × u32 physicsGroup                              このシミュレーションが置換する振り子グループ（PHYS 添字）
  u32 n × { ref parameter, array<f32> keys, u32 n × { ref mesh, keys × array<f32> offsets } }   ベイクが加えた静的補正
  u32 n × u32 collider                                  COLL 添字
}
```

シーンはエディタの XPBD ソルバ（`XpbdSolver`）と項目単位で対応します。ワールド空間はキャンバス x、符号反転したキャンバス y（Y 上向き）です。compliance が負のときは制約なし（エディタ上の無限大）を意味します。

シミュレーション有効時：

- **H1**：置換対象のモードパラメータを既定値に保ち、対応する振り子グループをスキップします。
- **H4**：対象メッシュから静的補正を減算します（キー間は線形補間、ベイクのキーフォーム書き込み方式と一致）。これで得られる対象メッシュが未ベイクのリグとなり各粒子の目標になります。固定粒子は自身または追従先メッシュ頂点の位置に従います。
- **H6**：`p2l_update` はシーン自身の fps で固定ステップ実行します。1 回あたり最大 4 ステップ、超過時間は破棄し、最後の 2 ステップ間を補間描画します。`p2l_evaluate` は前回ステップのみ描画します。初回更新時はその時点のポーズで静止開始します。`p2l_sim_reset` で次回更新から再開し、`p2l_sim_wind` でホストの風を重ねます。

書き出し時（ランタイムおよび Web ターゲットのみ）、エディタは最終リグ上で各ベイク済みシミュレーションを再構築・キャリブレーションします。既定ポーズではモードパラメータが 0、静的補正が静止キーにあるため、ベイク時と同じシーンになります。

## 付帯チャンク（非必須、バージョン 1、共通ヘッダなし）

### `EXPR`

```
u32 n × { sref id, sref name, f32 fadeIn, f32 fadeOut, u32 n × { ref parameter, u8 blend (0 Add, 1 Multiply, 2 Overwrite), f32 value } }
```

表情は Cubism の exp3 と一致します。ウェイト w はサインイージングのフェード係数で、各ブレンド計算は次の通りです。

- Add：値 + v·w
- Multiply：値 · (1 + (v − 1)·w)
- Overwrite：値 · (1 − w) + v·w

複数の表情を同時に再生でき、優先度（`p2l_set_expression_priority`）の順に、同じ優先度では開始した順に適用します。`p2l_expression` は 1 つの表情だけを再生し、他の表情をフェードアウトします。フェードアウト中の表情を再び開始すると、残っているウェイトから続きます（後から開始した同じ優先度の表情がまだ表示されている場合を除く）。更新順はモーションクリップ → ロジックグラフ → 表情 → プロシージャル動作 → 物理です。書き出し時、エディタはリグ内の既存パラメータに応じて笑顔・悲しみ・怒り・驚きの 4 表情を生成し、該当モジュールパラメータがあれば照れ・眠気・青ざめも追加します（フェードイン/アウト各 0.5 秒）。

### `HITA`

```
u32 n × { sref id, sref name, u32 n × ref mesh }
```

ヒットエリアは所属メッシュの描画範囲を覆います。`p2l_hit_test(x, y)` はファイル順でそのキャンバス点を含む可視メッシュを持つ最初の領域を返します。書き出し時はドキュメント設定のヒットエリアを書き込み（[書き出し先](EXPORT_TARGETS.md#ヒットエリア)参照）、未設定時は `HitAreaHead`（顔）と `HitAreaBody`（上衣、なければ首またはボトムス）を生成します。

### `UDAT`

```
u32 n × { u8 kind (0 = メッシュ), ref target, sref value }
```

メッシュのユーザーデータ（インポートした CMO3 由来）で、`p2l_mesh_user_data` で読み取ります。

### `POSE`

```
f32 fadeIn, u32 n × { u32 n × { ref part, u32 n × ref linkedPart } }
```

パーツ排他グループは Cubism の pose3 と一致します。各グループで同時に 1 パーツのみ表示し、切替時に選択パーツが fadeIn 秒でフェードイン、残りは Cubism 規則（φ = 0.5、背面不透明度閾値 0.15）でフェードアウトします。リンクパーツは所属パーツに追従します。

これは評価後のステップであり、メッシュ不透明度に全祖先パーツのポーズ不透明度を乗算します。どのグループにも属さないパーツは 1 となるため、`POSE` を持たないファイルの評価は変わりません（コア評価ではパーツ不透明度をメッシュへ乗算しない仕様を維持）。初期状態では各グループの先頭パーツを表示します。

ホストは `p2l_pose_show(group, entry)` で切り替えます。書き出し設定 `pose_groups` は `パーツ|パーツ; パーツ|パーツ` でグループ、`パーツ+リンクパーツ` でリンクを指定します。

### `CEXT`

```
u32 n × { ref clip,
          u32 n × { f32 time, sref value },                                    イベント（時刻昇順）
          u32 n × { u8 target, i32 part, f32 fadeIn, f32 fadeOut,
                    f32 startTime, f32 startValue, u32 n × segment },          非パラメータカーブ
          u32 n × { u32 curve, f32 fadeIn, f32 fadeOut } }                     クリップ自身カーブのフェード
```

モーションクリップの拡張であり、Cubism motion3 のパラメータカーブ以外の内容に対応します。非必須のため非対応ランタイムは `CLIP` のパラメータカーブのみ再生します。1 クリップあたり最大 1 レコードです。

- **イベント**（motion3 の `UserData`）：再生時刻がイベント時刻を通過すると `p2l_event_count` / `p2l_event` でホストへ通知します。ループクリップは周回ごとに発火し、`p2l_clip_seek` で飛び越えたイベントは発火しません。
- **非パラメータカーブ**：`target` は 1 パーツ不透明度（`part` はパーツ添字）、2 全体不透明度、3 瞬き効果、4 口パク効果（後 3 者は `part` = -1）。セグメント形式は `CLIP` と同一。パーツ不透明度と全体不透明度はフェードせずカーブ値を直接乗数として適用します（Cubism 準拠）。瞬き効果は `EyeBlink` ロールパラメータへ乗算、口パク効果は `LipSync` ロールパラメータへ加算します（クリップに該当パラメータカーブがあればカーブ値へ、なければクリップウェイト付きで現在値へ作用）。
- **フェードイン/アウト**：負値はクリップ既定を継承。`curve` は `CLIP` 内で書き出されたカーブ連番（ファイル内存在パラメータのみ計上）。個別フェードを持つカーブは Cubism 規則でウェイト（カーブまたはクリップのフェードイン係数 × フェードアウト係数）を算出します。

### `TOCH`（非必須、バージョン 1）

```
u32 n × { ref mesh, u8 policy (0 PASSTHROUGH, 1 INTERACTIVE, 2 OCCLUDER) }
```

メッシュ単位のタッチポリシー上書きを疎に記録し、`p2l_hit_test_ex` が描画順の手前から順に評価します。`PASSTHROUGH` は下層へ透過、`INTERACTIVE` は所属 `HITA` をヒット、`OCCLUDER` は下層を遮蔽します（1-bit アルファマスクによる透過抜き対応）。

### `GRPH`（非必須、バージョン 1）

```
u16 registerCount, u16 stateSlots
u32 n × { sref name, f32 defaultValue }          ホスト書込可能入力スロット
u32 n × op                                       フラット AOT バイトコード命令（演算/平滑化/パラメータ・状態入出力）
u32 n × { sref id, u16 initialState,
          u32 s × { sref id, i32 clip, u8 layer, f32 fadeIn, u16 onFinish, i32 expression },
          u32 t × { u16 from (0xFFFF 任意), u16 to, u16 condReg, u8 priority, f32 fadeTime } }
```

エディタの二モードロジックグラフからコンパイルされる AOT バイトコードと状態遷移マシンです。`GRPH` を持たないモデルではゼロコストでスキップされ、存在時は事前確保レジスタ上でゼロヒープ確保実行します。

### `MCOL`（非必須、バージョン 1）

```
u32 n × { ref mesh, f32 friction, f32 margin, u8 mode,
          f32 extendTop, f32 extendBottom, f32 extendLeft, f32 extendRight,
          f32 stiffness, f32 restitution, f32 normalAngle, u32 simMask,
          u8 inside, u32 openCount × u32 edgeIdx }
```

ArtMesh を 2D CCD コリジョン輪郭として登録します（読込時に決定的ソート済み外周エッジを抽出）。モード・4 方向延長量・剛性/反発/角度・`simMask`・内側拘束（`inside`）・開口エッジ一覧（`openEdges`）を備えます。コリジョンが 64 bit `simMask` または明示的な `simIds` を使用する場合は、旧版 `MCOL` v1 リーダーを壊さないよう非必須の伴生チャンク **`MCSM`（バージョン 1）**（`u32 n × { u32 mcolIndex, u64 simMask, u32 idCount × sref simId }`）を追加で書き出します。

### `WALL`（非必須、バージョン 1）

```
u32 n × { sref id, i32 mesh, u32 vertex, array<f32> points,
          u32 openCount × u32 segIdx, u8 twoSided, u8 flipNormal,
          f32 friction, f32 stiffness, f32 restitution, u32 simMask }
```

自由描画の折れ線バリア壁（固定またはメッシュ頂点追従）です。セグメント単位の開口と片面/両面法線をサポートし、`SIMS` バージョン 2 の粒子別ペイント衝突マップ（`collKind` / `collWeight` / `collDirX` / `collDirY`）と組み合わせて自由重ね・実体・方向回避を直接定義できます。

### `SURF`（非必須、バージョン 1）

```
u32 n × { sref id, ref mesh, f32 tlU, tlV, trU, trV, brU, brV, blU, blV }
```

埋め込み動的サーフェス記述子です。4 隅の UV はメッシュ局所正規化座標 `0..1` であり、ランタイムがアトラス内の実 UV 範囲へ自動写像して 3×3 平面ホモグラフィを解き、`SHADER_SURFACE_FS` と遮蔽対応ポインタ/IME 座標変換に用います。

拡張チャンクの共通制約：

- コア評価の特定寄与（補正キーフォーム、`ParamSim*` 駆動形状など）のみを置換・補足し、パラメータ、モーション、動作、Cubism 振り子は通常どおり駆動します。
- 既定はオフ。ホストが `p2l_set_advanced(features)` で有効化し、オフ時はコアチャンクのみのファイルとビット単位で一致します。
- ライターはコアチャンク内に対応する Cubism ベイク結果を常に保持します。

## ランタイムとライター

- **読み込み**：v1 と v2 の双方に対応し、同一のメモリ構造 `Rig` へ解析するため評価コードは 1 系統です。
- **書き出し**：`P2lrtTarget` は既定で v2 を書き出します。書き出しオプション `v1` はコア内容のみの v1 レイアウトを書き出し、拡張データがある場合は `CapabilityScan` がベイク保持を報告します。`compress` は deflate（`zstd` 併用時は zstd）で縮小可能なチャンクを圧縮し、`compact_floats` は `f16`/`unorm16` で座標と UV を圧縮、`strip_names` は表示名を除去、`advanced` は高度拡張チャンクの出力有無を制御し、`hidden_parts` / `hidden_meshes` / `guide_parts` は共有 `RigIrVisibility` で非表示オブジェクトをカリングします。
- **機能照会**：`p2l_format_support()` が対応メジャーバージョンとチャンクタグ・バージョン一覧を返します。`p2l_rig_load_ex(bytes, len, flags)` の flags bit0 で CRC 検証を要求できます。
- **圧縮依存**：Rust 読み込み側は純 Rust の `miniz_oxide`（deflate）と `ruzstd`（zstd デコード）を使用し WASM ビルドに対応します。Kotlin 書き出し側は deflate に JDK `Deflater`、zstd に純 Java の `aircompressor` を使用します。
- **バイト安定性**：同一 IR から 2 回書き出してもバイト列は完全一致し、名称除去や配列エンコーディングは書き出しオプションのみで決まります。

## 検証

- **v1/v2 ビット一致**：`RuntimeConformanceTool` のランダムモデル・サンプル・物理軌道すべてを v1 と v2 で同時出力し、`to_bits()` で比較して頂点・不透明度・色・描画順の完全一致を確認します。
- **リーダー検証**：v1 受理、v2 最小ファイル受理、未知任意チャンクのスキップ、未知必須チャンクの拒否とタグ通知、越境・重複・過読・不足読・標準タグ重複・必須コアチャンク欠落・不正整列・CRC 不一致（検証有効時）の拒否を Rust（`runtime/src/tests.rs`）と Kotlin（`P2lrtTest.kt`）の双方で確認します。
- **再現性**：同一 IR・同一設定の 2 回出力のバイト一致、`STRS` 重複排除後の内容一致を確認します。
- **圧縮**：非圧縮・deflate・zstd で書き出した同一モデルで展開後チャンクのバイト一致と評価ビット一致、`raw_length` 不一致・途切れストリーム・予約方式の拒否を Kotlin 書き出し・Rust/WASM 読み込みで確認します。
- **`PGUI`**：グループツリー・2D ジョイスティック・スナップ値の往復一致、および `PGUI` 除去時に評価が変わらないことを確認します。
- **配列エンコーディング**：f16 / unorm16 モデルと f32 モデルの頂点誤差がエンコード精度内に収まることを個別確認します。
- **クロス言語**：Kotlin 書き出し・Rust 読み込み、および WASM ビルドで同一リーダーテストを通過します。
- **拡張あり時の Cubism モード不変性**：拡張チャンク付きファイルで機能ビット 0 の場合、拡張チャンク除去版とビット単位で一致し、有効化後に再びオフへ戻しても残留状態がないことを確認します。
- **拡張リファレンス実装**：各拡張チャンクに Kotlin リファレンス実装を持ち、整合性コーパスで突き合わせ検証します。
