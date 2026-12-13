<div align="center">

<!-- lang: zh en ko ja -->
> [中文](README.md) · [English](README.en.md) · [한국어](README.ko.md) · **日本語**

<img src="docs/branding/psd2live-icon-mesh.png" width="112" alt="PSD2Live アイコン">

# PSD2Live

**オープンソースの 2D キャラクターリギング＆アニメーションエディター**

レイヤー分けされた PSD から動かせる初版を自動生成し、同じワークスペースで変形・ボーン・物理とシミュレーション・アニメーションを仕上げ、<br>
Cubism、VTube Studio、組み込みランタイム、Web、ゲームエンジン、動画へ書き出せます。

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?label=%E3%83%80%E3%82%A6%E3%83%B3%E3%83%AD%E3%83%BC%E3%83%89)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![License](https://img.shields.io/badge/license-GPL--3.0%20%2F%20MIT-blue)](#ライセンス)
[![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20Linux%20%7C%20macOS-lightgrey)](#ダウンロード)
[![Cubism](https://img.shields.io/badge/Cubism-3.0%20%E2%80%93%205.3-ff6b9d)](#書き出しと再生)
[![MCP](https://img.shields.io/badge/MCP-Local%20Server-8a63d2)](#agentmcp-との接続)

[ダウンロード](https://github.com/tsunehimatoi/psd2live/releases/latest) · [クイックスタート](#クイックスタート) · [ドキュメント](docs/ja/README.md) · [更新履歴](docs/ja/CHANGELOG.md) · [ロードマップ](docs/ja/ROADMAP.md)

</div>

PSD2Live は 2D キャラクターリギングのための統合ツールチェーンです。レイヤー分けされた PSD からメッシュ・デフォーマ・パラメータ・モーション・物理演算を自動生成し、デスクトップエディターで細かく調整したうえで、Cubism、組み込みランタイム p2lrt、各種汎用フォーマットへコンパイルできます。独自の評価エンジン・プロジェクト形式・分岐履歴を備えており、ワンクリック生成はあくまで出発点です。手動の編集はすべて再再生可能なコマンドとして保存されるため、再生成しても失われません。

> [!NOTE]
> Cubism は最優先の書き出し先ですが、機能の上限ではありません。ボーン、2D シミュレーション、非破壊モディファイアなど Cubism にない機能は、書き出し時にネイティブのデフォーマ・パラメータ・キーフォーム・振り子へベイクされます。納品するモデルは PSD2Live に依存しません。

## 対象ユーザー

| 目的・立場 | PSD2Live でできること |
| --- | --- |
| **未経験で、まず動くモデルが欲しい** | 命名ルールに沿ってレイヤーを分け、読み込んでプリセットを選ぶだけで、数分で待機・まばたき・うなずき・髪物理付きのモデルを作成し、VTube Studio や Web へそのまま書き出せます |
| **モデリングに不慣れで AI に任せたい** | ローカル MCP サーバーにより、Claude Code や Codex などの Agent がプロジェクトを直接読み取り・編集できます。すべての操作は同じ履歴に記録され、画面で確認や取り消しができます |
| **経験者で、反復作業を減らしたい** | メッシュ・デフォーマ階層・顔パラメータ・影・物理を自動生成し、キャンバス上で個別に仕上げられます。手動の修正は再再生可能な編集として保存され、再生成後も維持されます |
| **オープンソースの代替を探している** | エディター、エンジン、プロジェクト形式がすべてオープンソースです。公式 SDK なしで編集・プレビュー・`.moc3` / `.cmo3` の書き出しを行えます |
| **Cubism 以上の表現を使いたい** | ボーンと IK、2D 布・髪シミュレーション、ワールドライトによる自動影、モディファイアやカスタムアルゴリズムプラグインを備え、書き出し時にネイティブ構造へベイクします |
| **自作アプリやゲームに組み込みたい** | オープンソースの Rust ランタイム p2lrt により、C / C++、.NET、Android、Web、Godot へ組み込めます（ソフトウェアレンダラー内蔵）。動画・連番画像・Spine・glTF・Unity（実験的）への書き出しにも対応します |

## 主な機能

| モジュール | 内容 |
| --- | --- |
| **自動生成** | 日・英・中・韓のレイヤー名を認識し、適応メッシュ、頭・体のデフォーマ階層、顔パラメータ、待機 / まばたき / うなずき / 首振りモーション、髪物理、布シミュレーションを自動生成 |
| **ワールドライトと影** | ワールド光源球（方位角・仰角・スタイル・自動肌色）を備え、投影影と立体影を自動生成。手動調整や確定に対応し、ソフトマスクがプレビュー・ラスタ・ランタイムで一致 |
| **キャンバス編集** | 選択・変形・編集・シミュレーション・ボーン・ペイント・プレビューの 7 モード。変形ブラシ、メッシュトポロジー編集、前後分割、ワープ / 回転、グルー。ペイントは選択範囲・単色輪郭塗り・縁取り・適用時のメッシュ再構築に対応 |
| **モディファイアとプラグイン** | 決定論的 DAG 並列評価を備えた非破壊モディファイアスタック。プロセス内ホットプラグ JVM・WebAssembly サンドボックス・分離外部 AI/Python の統一 3 モードプラグイン、v3 プロジェクトへの軽量プラグイン埋め込み、SHA-256 信頼検証、明示的・可逆アップグレードに対応 |
| **ボーンとシミュレーション** | 自動スケルトン、FK / IK、プリセットポーズ。XPBD による布・髪シミュレーション（キャンバス上のカプセル障害物・布の織り目方向ペイント対応）。すべて Cubism ネイティブ構造へベイク可能 |
| **アニメーションと物理** | タイムライン・キーフレーム・カーブ編集。パラメータコントローラー録画、モーションテンプレートの再割り当て。モデル物理とローカル WAV 音声リップシンクを編集可能なトラックへベイク。視覚的な振り子編集（Cubism Native Framework 準拠の評価） |
| **テクスチャ** | テクスチャアトラス配置、レイヤーごとのテクスチャ密度設定、SVG ベクター高解像度化・パーツ分割 |
| **コンパイルと書き出し** | すべての書き出し先を共通の中立リグ IR からコンパイルし、毎回ロスレポートを出力 |
| **p2lrt ランタイム** | オープンソースの Rust ランタイム：C ABI、ソフトウェアレンダラー、WebAssembly Web プレイヤー、Godot 4 ノード、.NET / Android ビルド。エディターとポーズ単位で一致 |
| **Agent（MCP）** | ローカル MCP サーバー。UI と編集コマンド・履歴を共有し、アトミックな一括コミットとドライランに対応 |

## 機能検証

以下の画像は[サンプルリポジトリ](https://github.com/tsunehimatoi/psd2live-examples)の 2 つの PSD をもとにしています（膝の曲げテストと体の動きのアニメーションには別の長身キャラクタープロジェクトを使用）。いずれも読み込み時に「フル」プリセットを選んだのみで手動修正は行っておらず、髪とスカートはベイク済みのシミュレーションです。テスト画像は CLI の書き出し結果から生成し、UI スクリーンショットは実際のエディターウィンドウの描画フレームです。

### エディター

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="アニメーションワークスペース：モーション一覧、プレビューキャンバス、パラメータパネル、アニメーションエディターのトラック"><br><sub><b>アニメーション</b>：モーション一覧・タイムライン・カーブ編集。プレビューとパラメータが再生ヘッドに同期</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/skeleton-ds.webp" alt="ボーンモード：自動推定された胴体・四肢・尻尾のボーンを重ねた表示"><br><sub><b>ボーン</b>：キャンバス上で関節を調整し、FK / IK でポーズ付け</sub></td>
</tr>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="テクスチャワークスペース：アトラスページ上のタイル配置、モデルプレビュー、テクスチャパネル"><br><sub><b>テクスチャ</b>：アトラス上にタイルを配置し、レイヤーごとのテクスチャ密度を設定</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/start-screen.webp" alt="スタート画面：左ナビゲーション、中央のプリセットと最近のファイル、右のプロパティ"><br><sub><b>スタート</b>：プリセットを選んで PSD をドラッグ＆ドロップで自動生成。レイアウト作成や最近のプロジェクトもここから開けます</sub></td>
</tr>
</table>

### 物理とシミュレーション

体の角度を上下・左右・楕円の順に 1 周ずつ動かしています。髪・スカート・袖・リボンはベイク済みシミュレーションで駆動され、上下動や向き変更に遅れて揺れ、停止後に揺り戻ります。左側は各パーツの固定点ウェイトです（1 は体に固定、0 は完全自由、中間値は割合に応じて追従）。

<p align="center"><img src="docs/imgs/readme/star-orbit.webp" alt="左：各シミュレーションパーツ（後ろ髪・前髪・スカート・袖・リボン）の固定点ウェイト。右：体の角度で上下・左右・楕円に動かしたときの髪と布の追従と揺れ" width="785"></p>

<p align="center"><img src="docs/imgs/readme/sim-skirt.webp" alt="スカートの拡大比較：同じ体の X / Y 運動に対し、左はシミュレーションオフで剛体的に追従、右はベイク済み布シミュレーションで遅れて揺り戻る" width="660"></p>

### 自動リギング

読み込むだけで頭部と顔パーツの完全なリグが得られます。顔のワープ、顔パーツ平面、髪と体の追従が同じ生成デフォーマ階層で連動します。

![頭部パラメータ空間：2 体のサンプルキャラクターにおける AngleX ±45・AngleY ±30 の 9 ポーズ（自動生成・手動修正なし）](docs/imgs/readme/rig-head.webp)

![顔パラメータ：通常・まばたき・笑顔・驚き・怒り・悲しみの 6 状態](docs/imgs/readme/rig-face.webp)

### 自動メッシュトポロジー

メッシュはテクスチャ輪郭に沿って生成され、穴・細い橋・先端も個別にループ化されます。パラメータは全体とレイヤー個別の 2 段階で調整できます。

![トポロジー負荷テスト：20 個の円穴・28 本の放射スロット・6 穴ハブ・12 本の細いスポーク・4 本の先細り触手を含む合成レイヤーへの自動メッシュ追従と拡大](docs/imgs/readme/mesh-stress.webp)

![エッジリング数と内部充填のパラメータ行列：行は 1 / 2 / 3 層の輪郭リング、列は段階ポアソン・適応四分木・輪郭敷き詰め・三角フラクタルの 4 充填方式](docs/imgs/readme/mesh-params.webp)

![ラップパラメータ：間隔 2–10 ピクセルの 26 本の髪束に対するラップ幅 0 / 3 / 8 / 20 のメッシュ比較。幅が大きいほど狭い隙間が統合され頂点数が減少](docs/imgs/readme/mesh-wrap.webp)

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/mesh-real.webp" alt="エディター内のサンプルキャラクターのロングカール髪に対する自動メッシュ"><br><sub><b>実素材</b>：ロングカールの髪束ごとに輪郭ループが生成される</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/sim-weights-hair.webp" alt="シミュレーションモードでの後ろ髪の固定点ウェイト表示（上部が赤＝固定、下部に向かって青＝自由）"><br><sub><b>頂点ウェイト</b>：シミュレーションモードで同じメッシュ上に固定点ウェイトを表示・ペイント（赤が固定、青が自由）</sub></td>
</tr>
</table>

### 自動スケルトン

レイヤーのタグから胴体・四肢・尻尾を推定し、ネイティブのデフォーマとキーフォームへベイクします。膝や肘は人体関節として造形され、外側に膝の輪郭を出しつつ内側を折りたたみ、太ももの剛体部分がふくらはぎに引きずられません。同じプリセットポーズを異なる体型に適用できます。

![膝関節の曲げテスト：長身キャラクターの片脚を 0°・60°・120° に曲げた様子と、0°・30°・120° の膝の拡大](docs/imgs/readme/rig-knee.webp)

![スケルトンプリセットポーズ：2 体のサンプルキャラクターにおける静止および手振り・歓声・しゃがみ・重心移動・照れ・首かしげの最大振幅ポーズ](docs/imgs/readme/rig-body.webp)

### p2lrt ランタイムの一致性

Rust ランタイムはエディターの基準ポーズと軌跡を忠実に再現します。ジオメトリ・物理・シミュレーションが一致し、異なる圧縮エンコーディングでも同じ結果が得られます。

![ランタイムとエディター評価器の一致性：リグの最大頂点誤差分布と物理・シミュレーションの一致](docs/imgs/readme/runtime-conformance.webp)

![各ホスト間のブレンドモード一致性：18 種のカラーブレンドモード、乗算 / スクリーン色、マスクと反転マスク、隔離パーツグループ、5 種のアルファ合成モード](docs/imgs/readme/runtime-blend.webp)

## Cubism との関係

PSD2Live は Cubism Editor や SDK なしで動作しつつ、Cubism 形式との互換性を保ちます。各機能は Cubism への対応度に応じて 3 段階に分かれます。

| 区分 | 意味 | 例 |
| :---: | --- | --- |
| **ロスレス** | Cubism がネイティブ対応、または編集工程のみに影響 | メッシュ、デフォーマ、パラメータ、物理、モーション、ブラシ、分割、自動生成 |
| **ベイク** | Cubism にはないが、キーフォーム・パラメータ・振り子へベイク可能 | ボーンと IK、布 / 髪シミュレーション、揺れ生成、ジオメトリモディファイア、自動影 |
| **ランタイム専用** | ベイク不可。p2lrt ランタイム、Web、Godot、ラスタ書き出しのみで有効 | 計画中の動的ライトやスタイル化表現（[ロードマップ](docs/ja/ROADMAP.md)を参照） |

`.moc3` / `.cmo3` へ書き出す際、後者 2 区分は対象バージョン（Cubism 3.0 – 5.3）に合わせて降格され、ロスレポートに記録されます。

## ダウンロード

最新版は [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest) からダウンロードできます。各バージョンの変更点は[更新履歴](docs/ja/CHANGELOG.md)をご覧ください。

| プラットフォーム | パッケージ | 説明 |
| --- | --- | --- |
| Windows 10 / 11 x64 | ポータブル ZIP、EXE | Java ランタイム同梱。展開またはインストール後すぐ起動できます。ffmpeg 同梱の `-ffmpeg` 版もあります |
| Windows 11 ARM64 | ポータブル ZIP、EXE | Java ランタイム同梱。Cubism ネイティブプレビューは非同梱（Live2D が同プラットフォーム向け Cubism Core を提供していないため）、プレビューには PSD2Live ランタイムを使用します |
| Linux x86_64 / arm64 | Deb、tar.gz | ランタイムと Cubism ネイティブプレビュー同梱（arm64 は実験的）。X11 / GLX（XWayland 可）が必要。tar.gz は展開後 `PSD2Live/bin/PSD2Live` を実行 |
| macOS 13 以降 | DMG | Java ランタイム同梱。開いて「アプリケーション」へドラッグします。未公証のため、ダウンロード後は Finder で右クリックして開いてください |

<details>
<summary>アップグレード、アンインストール、Linux での注意点</summary>

- **アップグレード**：既存インストール先へそのまま上書きでき、パスを再指定する必要はありません。3.1.x 以前の EXE / MSI 版は自動で削除され、同じディレクトリを引き継ぎます。
- **アンインストール**：既定では設定とワークスペースデータを保持します。アンインストール時に PSD2Live データを併せて削除することも選べます。保存済みプロジェクトやインストール先に置いたユーザーファイルは常に保持されます。
- **Linux**：ネイティブプレビューは XWayland のない純粋な Wayland 環境および musl 環境（Alpine など）には非対応で、自動的に組み込みレンダリングへフォールバックします。詳しくは [Cubism Native プレビュー](docs/ja/guide/CUBISM_SDK_SETUP.md)を参照してください。

</details>

## クイックスタート

1. **レイヤー分けされた PSD を用意する**。手元に素材がない場合は、[TML サンプル ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip) をダウンロード・展開し、`tml/psd-input/tml.psd` を使ってください。
2. **読み込んでプリセットを選ぶ**。「スタート → PSD から生成」で「PSD を読み込む…」をクリックするか、PSD をウィンドウへドラッグ＆ドロップします。読み込みウィザードで分割・部位と左右の割り当て・プリセット・顔のスタイルを順に確認します。初回は「スタイル化（推奨）」と「標準」のまま、「顔のスタイル」ページで「完了」を押してプロジェクトを作成します。
3. **モーションを試し、1 か所編集する**。「プレビュー」ワークスペースに切り替えて **Nod**（うなずき）や **Blink**（まばたき）を再生し、「編集」へ戻ってメッシュを 1 つ選び、インスペクターで不透明度スライダーを動かしてみます。
4. **保存・再読み込み・書き出し**。`Ctrl+S` で `.psd2live` を保存し、「ファイル → プロジェクトを開く」（`Ctrl+O`）で同じファイルを開いて先ほどの変更が残っていることを確認します。`Ctrl+G` で Live2D を書き出せます。Cubism Editor では `.cmo3` を、Cubism プレイヤーでは `.model3.json` からフォルダー全体を読み込みます。

アプリ内で `F1` を押すと「ヘルプ」からインタラクティブチュートリアルを開けます。詳しい手順やよくあるつまずきは[操作クイックガイド](docs/ja/guide/USER_GUIDE.md)をご覧ください。一通り試したら[アルゴリズムプラグイン](docs/ja/guide/ALGORITHM_PLUGINS.md)も試せます。

### 素材の準備

自動生成の品質は PSD のレイヤー分けに大きく左右されます。

- 白目・瞳孔・上まつげを分け、瞳孔はまぶたに隠れる部分まで描いておく
- 開き口素材を用意する（または上歯・下歯・舌を分ける）
- 前髪と後ろ髪を分け、隠れる部分に描き足しを残す
- 体はほぼ正面直立とし、レイヤー効果やテキストは事前にラスタライズしておく

完全な命名一覧は [PSD 素材と命名規則](docs/ja/spec/PSD_LAYER_SPEC.md)を参照してください。自動認識されなかったレイヤーも保持され、画面上で手動指定できます。

## 書き出しと再生

| 出力先 | 出力内容 |
| --- | --- |
| **Cubism Editor** | `.cmo3` モデルプロジェクト（モーションありの場合は `.can3` 同梱）。公式エディターでの確認・仕上げ用 |
| **Cubism ランタイム** | `.model3.json` + `.moc3` + テクスチャ・物理・モーションなどのファイル群。`.model3.json` から読み込み |
| **VTube Studio** | `.moc3` ファイル群と `.vtube.json`。フェイストラッキングを標準パラメータへ割り当て、各モーションにホットキーを設定 |
| **自作アプリ / エンジン / Web** | `.p2lrt` モデル。C / C++、.NET、Unity、Godot、Android で利用可能。ブラウザーで直接開ける WebGL プレイヤーも出力可能 |
| **画像と動画** | PNG 連番、スプライトシート、GIF、さらに ffmpeg 経由の APNG、アニメーション WebP、MP4、WebM、ProRes 4444 |
| **PSD** | 現在のポーズでのレイヤー付き PSD、または生成レイヤーを含むソース PSD |
| **実験的** | Spine 4.2、DragonBones 5.5、glTF 2.0（CLI から書き出し）、Unity プレハブ（**ファイル → 別形式で書き出し**） |

`Ctrl+G` で Cubism 形式（対象バージョン 3.0 – 5.3、既定 5.0）を書き出せます。その他の形式は **ファイル → 別形式で書き出し** から選べます。詳しくは[書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md)を参照してください。

> [!IMPORTANT]
> 作業を続ける場合は必ず `.psd2live` プロジェクトとして保存してください。元の PSD、素材、設定、すべての編集、履歴分岐が含まれます。書き出し時に添えられる `.psd2live.json` は診断レポートにすぎません。正式納品の前に対象エディターや実行環境で必ず確認してください（対応範囲は[書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md)を参照）。

組み込みレンダリングに公式 SDK は不要です。[Cubism Native プレビュー](docs/ja/guide/CUBISM_SDK_SETUP.md)は公式ランタイムの描画や物理と比較確認したい場合のオプションです。

## p2lrt ランタイム

[`runtime/`](runtime/) は書き出した `.p2lrt` モデルを再生するオープンソース（MIT）の Rust ランタイムです。エディターのソフトウェアプレビューも同じライブラリで評価しています。

| 項目 | 内容 |
| --- | --- |
| **コア評価** | Cubism と等価のワープ / 回転変形、ブレンドシェイプ、グルー、パーツと描画順、不透明度・カラーチャンネル。エディターとポーズ単位で一致 |
| **物理とモーション** | `physics3.json` 準拠の振り子物理（風力・安定化対応）。最大 16 レイヤーの優先度付きモーション重ね合わせ、イベント、パーツ / 全体不透明度カーブ、複数表情の同時適用 |
| **プロシージャル挙動** | まばたき、呼吸、視線追従、リップシンク（音声駆動対応）。ホスト側からモーションの上に外部パラメータを重ね可能 |
| **高度な拡張** | オプションで有効化：関節ランタイムスキニング、精密リンク、XPBD リアルタイム布・髪と衝突。無効時はコア評価と一致 |
| **レンダリング** | ヘッダーの描画ルールに従ってホスト側で描画するか、内蔵ソフトウェアレンダラー `p2l_render` で RGBA 画像を出力。全ブレンドモード・マスク・隔離グループ・カリングに対応 |
| **ホスト統合** | 読み取り専用モデルを複数インスタンスで共有可能。段階更新、当たり判定領域、ログ、カスタムアロケーターに対応。内部エラーはそのハンドルのみを無効化 |
| **ファイル形式** | `.p2lrt` 2.0 チャンクコンテナ。コアチャンクは moc3 と 1 対 1 対応、拡張チャンクは任意。deflate / zstd 圧縮と決定的な書き出しに対応 |
| **導入方法** | C / C++ [`p2l_runtime.h`](runtime/include/p2l_runtime.h)（Unreal でも利用可能）、.NET / Unity バインディング、Android、WebAssembly Web プレイヤー、Godot 4 ノード `P2LCharacter`（[`runtime/godot/`](runtime/godot/)）。詳しくは[他言語・プラットフォームバインディング](runtime/bindings/README.md)を参照 |

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="ブラウザー上でサンプルキャラクターを再生する Web プレイヤー（下部にモーション・表情・リップシンク操作）"><br><sub>Web プレイヤー（WebAssembly + WebGL）</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot 4 の P2LCharacter ノードで表示したサンプルキャラクター"><br><sub>Godot 4 ノード</sub></td>
</tr>
</table>

仕様と評価ルールは[ランタイム](docs/ja/spec/RUNTIME.md)および [`.p2lrt` 2.0 フォーマット](docs/ja/spec/P2LRT_V2.md)を参照してください。

## Agent（MCP）との接続

1. MCP サーバーは既定で有効になっており、PSD2Live の起動と同時に `http://127.0.0.1:23871/mcp` で待ち受けます。**設定 → MCP**（タイトルバー右側の歯車）から無効化したり、ポート・アクセストークン・公開ツールセット（既定はコンパクト）を変更できます。アクセストークンはローカルのユーザー設定に保存されます。
2. 利用するホストに合わせたコマンドや設定（Claude Code、Codex、汎用 JSON）をコピーします。Stdio のみ対応のホストでは [`tools/mcp_proxy.py`](tools/mcp_proxy.py) を使います。
3. Agent には最初に `workspace_overview` でプロジェクト概要を、`workspace_inspect` で個別オブジェクトを取得させます。ツール一覧に出ていない操作は `workspace_list_operations` で探し、`workspace_call` 経由で呼び出します。

複数の編集は `workspace_apply_edits` でアトミックにコミットでき、事前に `workspace_preview_edits` でドライランすることもできます。インターフェースの詳細は [MCP の利用とインターフェース](docs/ja/agent/MCP_AUTHORING.md)、モディファイアスタックの使い方は[プリセットとモディファイア](docs/ja/guide/MODIFIERS.md)を参照してください。

> [!NOTE]
> MCP 自体は画像生成を行いません。新規イラスト素材の生成にはホスト側の画像生成機能が必要です。

## ソースからのビルド

JDK 21 が必要です（Windows 配布パッケージは JetBrains Runtime 21 を使用。詳細は[開発とコマンドライン](docs/ja/guide/DEVELOPMENT.md)）。Gradle はリポジトリ同梱の Wrapper を使います。Rust（cargo、rustc 1.87 以上）がインストールされていれば Rust ランタイムも同時にビルドされ、未導入時は組み込み評価器へフォールバックします。macOS 13 以降では `./gradlew packageDmg` でランタイム同梱の DMG を作成できます。

```bash
# GUI を起動（Windows: .\gradlew.bat run または run-gui.bat）
./gradlew run

# CLI で PSD からモデルを直接生成
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"

# プロジェクトを他形式（例：GIF）へ書き出し
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# テスト実行 / 現在の OS 向けパッケージ作成
./gradlew test
./gradlew packageDistributionForCurrentOS
```

ソースビルドは既定で組み込みレンダリングを使用します。公式 Cubism SDK は各自で入手し、ブリッジライブラリを別途ビルドしてください。CLI 引数・パッケージ作成・ネイティブプレビューのビルド手順は[開発とコマンドライン](docs/ja/guide/DEVELOPMENT.md)を参照してください。

## ドキュメント

| 入門・基本操作 | リギング・アニメーション | リファレンス |
| --- | --- | --- |
| [操作クイックガイド](docs/ja/guide/USER_GUIDE.md) | [ボーンとポーズ](docs/ja/guide/SKELETON.md) | [PSD 素材と命名規則](docs/ja/spec/PSD_LAYER_SPEC.md) |
| [キャンバス編集](docs/ja/guide/CANVAS_EDITOR.md) | [揺れ生成](docs/ja/guide/SWING.md) | [デフォーマとパラメータ](docs/ja/spec/DEFORMER_AND_PARAMETER_SPEC.md) |
| [素材と Layout](docs/ja/guide/LAYOUT.md) | [物理演算](docs/ja/guide/PHYSICS.md) | [書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md) |
| [前後分割](docs/ja/guide/DEPTH_SPLIT.md) | [シミュレーションとベイク](docs/ja/guide/SIMULATION.md) | [ランタイム](docs/ja/spec/RUNTIME.md) · [`.p2lrt` 2.0](docs/ja/spec/P2LRT_V2.md) |
| [アニメーション録画・テンプレート・ベイク](docs/ja/guide/ANIMATION.md) | [アルゴリズムプラグイン](docs/ja/guide/ALGORITHM_PLUGINS.md) | [プロジェクト形式](docs/ja/spec/PROJECT_FORMAT.md) · [ドキュメント層](docs/ja/spec/DOCUMENT_LAYER.md) |
| [プリセットとモディファイア](docs/ja/guide/MODIFIERS.md) | [MCP の利用とインターフェース](docs/ja/agent/MCP_AUTHORING.md) | [アルゴリズムプラグインプロトコル](docs/ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md) |
| [開発とコマンドライン](docs/ja/guide/DEVELOPMENT.md) | | [Rig プリセットアーキテクチャ](docs/ja/spec/RIG_PRESETS.md) |

すべてのドキュメントは[ドキュメント目次](docs/ja/README.md)、サンプル素材・プロジェクト・制作事例・Prompt / Skill は[サンプルリポジトリ](https://github.com/tsunehimatoi/psd2live-examples)、今後の方向性は[ロードマップ](docs/ja/ROADMAP.md)をご覧ください。

## コントリビュート

Issue 報告、再現可能な PSD の提供、ドキュメント修正、コード改善を歓迎します。

素材・プロジェクト・制作ノウハウ・Prompt・Skill の共有は[サンプルリポジトリへの投稿](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)でも受け付けています。

- **不具合報告**：バージョン、OS、再現手順、期待される結果と実際の結果、ログパネルの関連記録を添えてください。
- **コードの提出**：変更に関連するテスト（`./gradlew test`）を実行してください。新しい編集機能はプロジェクトへ保存でき、再読み込み後に再再生できる必要があります（[開発とコマンドライン](docs/ja/guide/DEVELOPMENT.md)を参照）。

## ライセンス

| 対象 | ライセンス |
| --- | --- |
| アプリ本体、エンジン `umamo`、IR ブリッジ `umamo-ir-bridge`、アルゴリズム契約と組み込みアルゴリズムモジュール（`algorithm-api`、`algorithm-worker`、`algorithms/*`）、Cubism / PSD 書き出しターゲット（`targets/cubism`、`targets/psd`） | [GPL-3.0](LICENSE) |
| 中立リグ IR `format-model`、参照評価器 `format-eval`、書き出しコンパイル基盤 `format-compile`、その他の書き出しターゲット（`targets/raster`、`targets/runtime`、`targets/web`、`targets/spine`、`targets/dragonbones`、`targets/gltf`、`targets/unity`）、Rust ランタイム `runtime/`（`runtime/godot/` を含む） | MIT（単独再利用可） |

アプリ全体は GPL-3.0 で配布されます。各モジュールのライセンスは各 `LICENSE` および[書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md)を参照してください。サードパーティ製コンポーネントは [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)、サンプル素材の利用条件は各説明に従ってください。

<sub>PSD2Live は独立したプロジェクトであり、Live2D Inc. との提携・協賛関係はありません。本リポジトリには Live2D Cubism SDK のプロプライエタリコンポーネントを含まず、再配布も行いません。Live2D および Cubism は Live2D Inc. の商標です。</sub>
