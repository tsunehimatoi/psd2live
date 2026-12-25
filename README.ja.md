<div align="center">

<!-- lang: zh en ko ja -->
<sub>[中文](README.md) · [English](README.en.md) · [한국어](README.ko.md) · **日本語**</sub>

# PSD2Live

**自由でオープンソースの 2D リギング＆アニメーションスイート**<br>
クリエイター・AI・開発者に、開かれた完全な基盤機能を提供<br>
軽量な自動セットアップを添えてデスクトップエディタで単独制作できるほか、<br>
ヘッドレスエンジンとして Agent パイプラインへ接続し、オープンランタイムをアプリや描画ホストへ組み込み可能 —— Cubism エコシステム互換

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?style=flat-square&label=%E3%83%AA%E3%83%AA%E3%83%BC%E3%82%B9&labelColor=1f2937&color=2563eb)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/tsunehimatoi/psd2live/total?style=flat-square&label=%E3%83%80%E3%82%A6%E3%83%B3%E3%83%AD%E3%83%BC%E3%83%89&labelColor=1f2937&color=059669)](https://github.com/tsunehimatoi/psd2live/releases)
[![Stars](https://img.shields.io/github/stars/tsunehimatoi/psd2live?style=flat-square&label=Stars&labelColor=1f2937&color=d97706)](https://github.com/tsunehimatoi/psd2live/stargazers)
[![License](https://img.shields.io/badge/GPL--3.0%20%2F%20MIT-475569?style=flat-square&label=%E3%83%A9%E3%82%A4%E3%82%BB%E3%83%B3%E3%82%B9&labelColor=1f2937)](#ライセンス)

[**ダウンロード**](https://github.com/tsunehimatoi/psd2live/releases/latest) &nbsp;·&nbsp; [クイックスタート](#クイックスタート) &nbsp;·&nbsp; [ドキュメント](docs/ja/README.md) &nbsp;·&nbsp; [更新履歴](docs/ja/CHANGELOG.md) &nbsp;·&nbsp; [Discussions](https://github.com/tsunehimatoi/psd2live/discussions) &nbsp;·&nbsp; [**README4AGENT**](README4AGENT.md)

<br>

<img src="docs/imgs/readme/workspace-edit.webp" alt="PSD2Live デスクトップエディター：統合リギングキャンバス、階層ツリーと関係バッジ、非破壊モディファイアスタック、レイヤーパネル" width="900">

</div>

## エコシステム全体像

PSD2Live は中立リグ IR と単一のヘッドレスコアエンジンを基盤に、制作・AI 自動化・組み込みランタイム・日常プレビューの各コンポーネントへ疎結合に分割されています。

| コンポーネント | 役割と主な機能 | 入口 / リポジトリ | ライセンス |
| --- | --- | --- | --- |
| **`p2l-desktop`** | 本格的なデスクトップ 2D リギング＆アニメーションエディター。必要な Dock だけを表示する **`p2l companion`** トレイモードも内蔵 | `p2l` / `p2l-desktop`（本リポジトリ） | GPL-3.0 |
| **`p2l-cli`** | 純粋なヘッドレス CLI エンジン：複数インスタンス管理（`server`）、コマンド実行（`call`）、オフライン検索（`help`）、バッチ書き出し・リップシンク | `p2l` / `p2l-cli`（本リポジトリ） | GPL-3.0 |
| **`p2l-mcp`** | AI Agent 向けローカル MCP 接続層（Streamable HTTP / ネイティブ Stdio）。エディターと分岐履歴・原子的バッチコミットを共有 | `p2l mcp` / `p2l-mcp`（[README4AGENT](README4AGENT.md)） | GPL-3.0 |
| **`p2l-runtime`** | 純 Rust 製の軽量組み込みランタイム＆統一 C ABI（1.8）。`.p2lrt` と任意の `.moc3` Host 読み込みに対応し、多バックエンド GPU／ソフトウェア描画を内蔵 | [`runtime/`](runtime/) · [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT |
| **`p2l-player`** | `p2l-runtime` ベースの軽量クロスプラットフォーム単体ビューアー。`.p2lrt`・Cubism モデル再生、透過デスクトップ、最前面固定、パラメータ調整に対応 | [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player) | MIT |
| **拡張と周辺エコシステム** | 独立プラグイン SDK（[`plugin-sdk/`](plugin-sdk/)）、ComfyUI ブリッジ（[`bridges/`](bridges/comfyui-psd2live-bridge/README.md)）、コミュニティ作例集 | [`psd2live-examples`](https://github.com/tsunehimatoi/psd2live-examples) | MIT / GPL-3.0 |

```mermaid
flowchart LR
    subgraph EXP["フロントエンドと接続口"]
        GUI["p2l-desktop（デスクトップエディター · companion）"]
        CLI["p2l-cli（バッチ · server · call）"]
        MCP["p2l-mcp（HTTP / Stdio）"]
        CLI --> MCP
    end

    subgraph IN["入力と拡張"]
        SRC["空キャンバス · 画像 / SVG · PSD · .cmo3"]
        PLG["plugin-sdk · ComfyUI ブリッジ"]
    end

    subgraph CORE["ヘッドレスコアエンジン"]
        API["統一コマンドインターフェース"]
        IR["中立リグ IR · モディファイアスタック · 分岐履歴"]
        API <--> IR
    end

    subgraph OUT["ランタイム・ビューアー・マルチターゲット書き出し"]
        direction TB
        O1[".p2lrt → p2l-runtime（MIT · マルチ GPU）"]
        O4["p2l-player（軽量ビューアー）· Web · Godot · Unity"]
        O2[".moc3 / .cmo3 → Cubism · VTS"]
        O3["動画 · 連番 · PSD · オープン形式"]
        O1 --> O4
        O2 -.->|"任意 cubism-host"| O1
    end

    GUI <-.-> API
    CLI <--> API
    MCP <--> API
    SRC --> IR
    PLG -.-> IR
    IR --> O1
    IR --> O2
    IR --> O3
```

| 対象 | おすすめの入口 | ジャンプ |
| --- | --- | --- |
| **クリエイター** | `p2l-desktop` で 2D リギング、布シミュレーション、ロジックグラフ、アニメーションを単独完結（軽量な自動セットアップ併用可） | [デスクトップエディター](#デスクトップエディター) |
| **AI と自動化** | `p2l-cli` / `p2l-mcp` または `p2l companion` から共通の基盤エンジンと分岐履歴を操作 | [ヘッドレスエンジンと Agent](#ヘッドレスエンジンと-agent) · [README4AGENT](README4AGENT.md) |
| **開発者と日常プレビュー** | MIT ライセンスの `p2l-runtime` を組み込み、`p2l-player` でモデル確認、または Cubism 等へ書き出し | [p2lrt ランタイムとビューアー](#p2lrt-ランタイムとビューアー) · [書き出しと互換性](#書き出しと互換性) |

> [!NOTE]
> **デモ素材について**：本ページに掲載するキャラクター例とインタラクティブデモは、パイプラインおよびランタイム機能を示す目的で AI または自動処理により直接生成したもので、手作業による調整は行っていません。実際の制作では、仕上がり品質を高めるために人手による調整・仕上げが不可欠であり、これらのデモはモデル品質の上限を示すものではありません。

---

## デスクトップエディター

独立して完結する 2D リギング＆アニメーション制作環境（CLI 入口 `p2l` / `p2l-desktop`）——空キャンバス、単体／複数画像、SVG、階層 PSD、`.cmo3` から開始でき、すべての編集を再再生可能な分岐履歴として保存します。

<table>
<tr>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="アニメーションワークスペース：マルチトラックドープシート、カーブ、リアルタイムプレビュー"><br><sub><b>アニメーション＆タイムライン</b>：マルチトラック編集、録画、WAV リップシンク</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-logic.webp" alt="ロジックノードグラフエディター、ステートマシン、ボーンオーバーレイ"><br><sub><b>ロジックグラフ＆状態機械</b>：ノード／スクリプト両対応、ランタイムへコンパイル</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="テクスチャワークスペース：アトラス配置とメモリ予算パネル"><br><sub><b>テクスチャアトラス＆予算</b>：複数ページ配置、レイヤー別密度と VRAM 見積もり</sub></td>
</tr>
</table>

- **素材管理と内蔵ペイント**：パーツ追加・ネイティブ SVG・ポーズ参考画像を随時ドロップでき、ブラシ、選択、輪郭線、テクスチャ強化を内蔵。
- **非破壊モディファイアと分岐履歴**：モディファイアを自由に重ねて調整・アップグレードし、確定時にネイティブ要素へ適用可能。Git 風の分岐比較と巻き戻しに対応。
- **高効率なキャンバスと階層管理**：オブジェクト／要素フォーカス、ラジアルメニュー、ベジェメッシュ分割、マスク・グルー・前後分割の三視点関係管理。
- **ネイティブ GPU プレビュー**：Direct3D 12、Metal、OpenGL、ソフトウェア描画を `p2l-runtime` で統一駆動し、ローカル導入した公式 SDK との比較表示にも対応。
- **バッチ処理とカスタマイズ**：画像一括書き出し／差し替え（CLI・アセットブリッジ・ComfyUI ブリッジ）、ショートカット設定、ドッキングレイアウト、`F1` チュートリアル。

### 適応流線メッシュ

統一流線トポロジーエンジンが暗部シワ中心線・ホモトピー骨格・切り抜きゼロの外包を組み合わせ、低ポリゴンと複雑な輪郭追従を両立。取り込み時・キャンバス上でレイヤー別に主幹とエッジ帯密度を調整できます。

![代表的な Live2D パーツに対する適応流線メッシュのトポロジー例：眉、顔、瞳孔と虹彩、ロング後髪、襟付きトップス、プリーツスカート、袖付き腕、湾曲テール](docs/imgs/readme/mesh-showcase.webp)

![主幹予算と多層輪郭エッジ帯の分離比較：プリーツスカートの主幹予算 50% / 100% / 200%、顔の 1 / 2 / 3 層エッジ帯](docs/imgs/readme/mesh-budgets.webp)

### 物理と 2D 布シミュレーション

メッシュ上に固定ウェイトと空間コライダーを直接ペイントし、髪・スカート・袖・リボンの自然な遅れ揺れと揺り戻しを駆動。Cubism 書き出し時はネイティブキーフォームと振り子へ自動ベイクされ、`.p2lrt` 拡張モードでは `p2l-runtime` のリアルタイム XPBD ソルバーが直接計算します。

![2D 布・髪シミュレーション比較（上から：tml / ds、左から：OFF / Cubism ベイク / p2lrt 拡張モードリアルタイム XPBD / 頂点固定ウェイトマップ）](docs/imgs/readme/sim-strip.webp)

### 軽量な自動セットアップ

素早く土台を作りたいときは、階層 PSD（中・英・日・韓のレイヤー名を自動認識）を取り込むだけで適応メッシュ、VTS 基準の頭部回転（`AngleX ±30°` / `AngleY ±20°`）、表情パラメータ、自動シャドウ、基本モーションと物理を生成できます。内蔵プリセットはすべて元画像のメッシュとデフォーマで駆動され、手動調整は再生成後も保持されます。

![頭部パラメータ空間：サンプル 2 体の AngleX ±30・AngleY ±20 の 9 組み合わせにおける自動セットアップ結果](docs/imgs/readme/rig-head.webp)

<details>
<summary>表情パラメータ自動セットアップの比較を開く</summary>

<br>

![表情パラメータ：ニュートラル、まばたき、笑顔、驚き、怒り、悲しみの 6 状態](docs/imgs/readme/rig-face.webp)

</details>

---

## ヘッドレスエンジンと Agent

> [!NOTE]
> PSD2Live は**完全な基盤機能のみを提供し、モデリング用 Skill・美的方針・画像生成モデルは内蔵しません**。任意の Agent や外部 Skill と組み合わせつつ、同じ分岐履歴ツリー上でいつでもレビュー・引き継ぎ・復元できます。AI Agent 向けのリリース選定・CLI / MCP 操作・マルチプロセス管理は [**README4AGENT.md**](README4AGENT.md) をご覧ください。

デスクトップ・コンパニオン・純粋ヘッドレスの 3 形態で、完全に同一の編集コマンド・ステートマシン・分岐履歴を共有し、統一ランチャー群（`p2l` 自動判定、`p2l-desktop` GUI、`p2l-cli` ヘッドレス、`p2l-mcp` MCP 入口）から呼び出せます。

| 実行形態 | 主な用途 | 接続方法 |
| --- | --- | --- |
| **デスクトップ協調（`p2l-desktop`）** | クリエイターがリアルタイム画面を見ながら AI と共同編集 | ローカル MCP を既定で待ち受け。**設定 → MCP** から設定をコピー |
| **デスクトップコンパニオン（`p2l companion`）** | Agent 主導で必要なときだけプレビューや単体パネルを表示 | トレイ常駐し、オンデマンド表示からフルエディターへ展開 |
| **純粋ヘッドレス（`p2l-cli` / `p2l-mcp`）** | サーバー、CI、コンテナ、クラウド Agent | ヘッドレスポータブル版または Fat JAR。ソフトウェア描画とネイティブ `p2l-mcp stdio` に対応 |

- **監査可能で安全な協業**：人と AI の編集が同じ分岐履歴に入り、ドライラン検証・原子的バッチコミット・差分比較・即時ロールバックに対応。
- **完全な CLI と MCP**：複数インスタンスのデーモン管理（`server`）、コマンド実行（`call`）、オフラインマニュアル検索（`help`）、ネイティブ Stdio 接続を標準搭載（詳細は [MCP 利用と API](docs/ja/agent/MCP_AUTHORING.md)）。
- **コードプラグイン拡張**：JAR・WebAssembly・外部プロセスで独自のリギング、ジオメトリ、物理、バッチ処理プラグインを作成しホットリロード可能。

---

## p2lrt ランタイムとビューアー

モデル形式・コアライブラリ・サードパーティ互換・ホスト統合・単体ビューアーを明確に分離するため、PSD2Live のランタイム体系は独立した層で構成されています（いずれも MIT ライセンスで提供され、納品モデルは PSD2Live に依存しません）。

```mermaid
flowchart LR
    subgraph FMT["1. モデルファイル"]
        direction TB
        F1[".p2lrt チャンクコンテナ（コア層 + 拡張ブロック）"]
        F2[".moc3 / .model3.json（外部モデル）"]
    end

    subgraph CORE["2. p2l-runtime コアライブラリ（MIT · Rust · C ABI 1.8）"]
        direction TB
        R1["評価 · 物理 · XPBD 模擬 · ロジックグラフ · ヒット判定"]
        R2["ネイティブ GPU（D3D12 / D3D11 / Metal / OpenGL·ES / Vulkan）＆ ソフトウェア描画"]
        H1["3. オプション .moc3 Host アダプター（自前 Cubism Core 連携）"]
    end

    subgraph BIND["4. ビューアー・言語バインディング・ホスト統合"]
        direction TB
        B0["p2l-player（単体軽量クロスプラットフォームビューアー）"]
        B1["C / C++ · .NET / Unity · Android / iOS / HarmonyOS NEXT"]
        B2["Web プレイヤー（WASM + WebGL）· Godot 4 ノード"]
        B3["p2l-desktop エディター リアルタイムプレビュー"]
    end

    F1 --> R1
    F2 -.-> H1
    H1 -.-> R1
    R1 --> R2 --> BIND
    R1 --> BIND
```

| 層 | 役割と位置づけ | ライセンスと境界 |
| --- | --- | --- |
| **`.p2lrt` モデルファイル** | コンパイル済みチャンクバイナリ形式。Cubism 互換コア層に加え、リアルタイムスキニング・XPBD 模擬・コライダー・ロジックグラフ・動的サーフェスを任意拡張ブロックとして格納（単一ファイル両モード対応） | オープン仕様。編集用プロジェクト状態は含まない（作業保存は `.psd2live`） |
| **`p2l-runtime` コアライブラリ** | [`runtime/`](runtime/) の純 Rust ライブラリと統一 C ABI 1.8（[`p2l_runtime.h`](runtime/include/p2l_runtime.h)）。変形評価・振り子物理・リアルタイム XPBD・ロジックグラフ・ヒット判定、および **Direct3D 12・Direct3D 11・Metal（macOS / iOS）・OpenGL 3.3 / ES 3.0・Vulkan 1.1+・ソフトウェア描画**を内蔵 | MIT。標準ビルドはサードパーティ SDK 依存ゼロ |
| **`.moc3` Host アダプター層** | オプションのコンパイル機能（既定オフ）。同一の C ABI / WASM インターフェースに載せ、利用者が独自入手した公式 `Live2DCubismCore` と組んで Windows / macOS / Linux / Android / iOS / HarmonyOS NEXT で `.p2lrt` と `.moc3` の両方を読み込み可能 | MIT クリーンルーム実装。公式 SDK バイナリは非配布 |
| **`p2l-player` 単体ビューアー** | 独立リポジトリ [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player)：`p2l-runtime` ベースの純 Rust 軽量クロスプラットフォームビューアー。`.p2lrt` と `.moc3` / `.model3.json` / `.zip` の再生、透過デスクトップ、最前面固定、パラメータ調整・アニメーション再生を `p2l-desktop` 統一 UI で提供 | MIT。プレビュー・パラメータ・再生に特化 |
| **言語バインディング＆ホスト統合** | C / C++ SDK、.NET / Unity、Android / iOS、Web プレイヤー（WASM + WebGL）、Godot 4 `P2LCharacter`（[`runtime/godot/`](runtime/godot/)）を提供し、[`p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) へ同期配布 | MIT（詳細は[言語バインディング一覧](runtime/bindings/README.md)） |

### リアルタイムインタラクティブデモ

単一の `.p2lrt` モデルを `p2l-runtime` で直接駆動したデモです。**Web（WASM / WebGL）・デスクトップ・Unity・Godot・Android** で統一して組み込めます（図中のカーソルは仮想マウス）：

<table>
<tr>
<td width="42%" align="center" valign="middle"><img src="docs/imgs/readme/runtime-interactive.webp" alt="p2l-runtime ランタイム総合デモ：外部動的テクスチャサーフェス、XPBD 布つまみ操作と衝突、ピクセル精度ヒットテスト、内蔵ロジックグラフ" width="310"></td>
<td width="58%" valign="top">

- **動的外部テクスチャサーフェス**：外部フレームストリームをモデルパーツへ直接投影し、変形・ブレンドモード・マスク切り抜き・UV クリック返却にネイティブ参加（操作可能な画面・状態パネル・瞳の映り込みなど）。
- **インタラクティブ布＆衝突**：リアルタイム XPBD の髪・布シミュレーションとソフトつまみ操作、2.5D コライダーによる貫通防止。
- **高精度ピックと内蔵ロジック**：ピクセル単位のアルファヒット判定を内蔵ロジックグラフおよびステートマシンへ直結し、モデル内部で表情・口形・状態遷移を制御。
- **純 Rust / WASM 統一パイプライン**：評価・操作・描画を単一パイプラインで完結させ、外部 DOM オーバーレイや不要な読み戻しを排除。

</td>
</tr>
</table>

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="ブラウザ上の Web プレイヤーでサンプルキャラクターを再生"><br><sub>Web プレイヤー（WebAssembly + WebGL）</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot 4 の P2LCharacter ノードでサンプルキャラクターを表示"><br><sub>Godot 4 ノード</sub></td>
</tr>
</table>

<details>
<summary>p2l-runtime の評価一致性と 18 種ブレンドモードのホスト比較を開く</summary>

<br>

![ランタイムとエディター評価器の一致性比較](docs/imgs/readme/runtime-conformance.webp)

![18 種カラーブレンド、マスク、隔離グループ、アルファ合成のホスト間一致性比較](docs/imgs/readme/runtime-blend.webp)

</details>

仕様詳細は[ランタイム仕様](docs/ja/spec/RUNTIME.md)と [`.p2lrt` 2.0 フォーマット](docs/ja/spec/P2LRT_V2.md)を参照してください。

---

## 書き出しと互換性

すべての書き出しは中立 IR を経由してコンパイルされ、損失レポートを生成します。`Ctrl+G` で Cubism 形式（3.0–5.3、既定 5.0）を書き出し、その他の形式は **ファイル → 形式を指定して書き出し** または `p2l export` から利用できます。

| 出力先 | 出力内容 |
| --- | --- |
| **Cubism Editor** | `.cmo3` プロジェクト（モーションあり時は `.can3` 同梱）。公式エディターで継続編集可能 |
| **Cubism ランタイム / VTS** | `.model3.json` + `.moc3` 一式。VTube Studio 向けは `.vtube.json` とホットキーを自動生成 |
| **独自アプリ / エンジン / Web** | `.p2lrt` モデルまたはそのまま開ける WebGL 再生ページ |
| **画像・動画・階層 PSD** | PNG 連番、スプライトシート、GIF、ffmpeg 経由の APNG / WebP / MP4 / WebM / ProRes 4444、ポーズ済み／元レイヤー PSD |
| **実験的** | Spine 4.2、DragonBones 5.5、glTF 2.0（CLI）；Unity プレハブ（GUI） |

`.moc3` / `.cmo3` 書き出し時の互換レベル（ダウングレード項目は損失レポートに記録されます）：

| 段階 | 意味 | 対象機能 |
| :---: | --- | --- |
| **無損失** | Cubism ネイティブ対応、または編集時のみ作用 | メッシュ、デフォーマ、パラメータ、振り子物理、モーション；ペイント、分割、自動セットアップ |
| **ベイク** | 書き出し時にネイティブキーフォームや振り子へ焼き込み | 布・髪シミュレーション、揺れ生成、ジオメトリモディファイア、自動シャドウ |
| **ランタイム専用** | ベイク不可。`.p2lrt` / `p2l-runtime`・Web・Godot・ラスタ書き出しで動作 | 深度対応タッチと遮蔽、ロジックグラフと状態機械、2.5D 衝突とソフトつまみ、動的外部テクスチャサーフェス |

> 日常の作業には `.psd2live` プロジェクト（元素材と全分岐履歴を保持）を保存してください。書き出し時の `.psd2live.json` は診断レポートです。全対応表は[書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md)を参照してください。

---

## ダウンロード

最新版は [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest) から取得できます。変更内容は[更新履歴](docs/ja/CHANGELOG.md)をご覧ください。

| プラットフォーム | パッケージ | 備考 |
| --- | --- | --- |
| Windows x64 / ARM64 | ポータブル ZIP、EXE、ヘッドレス ZIP | ランタイム同梱。インストーラーで `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` を PATH 登録可能。動画書き出しは PATH 上の FFmpeg を自動検出、または設定 / `p2l ffmpeg` から任意導入。ヘッドレス版は CLI / MCP 自動化向け |
| Linux x86_64 / arm64 | Deb、tar.gz、ヘッドレス tar.gz | ランタイム同梱。X11 とネイティブ Wayland に対応 |
| macOS 13 以降 | DMG、ヘッドレス tar.gz | ランタイム同梱。未公証時は Finder から右クリックで起動 |
| クロスプラットフォームヘッドレス | `PSD2Live-*-headless.jar` | ローカル Java 25+ が必要。CI・サーバー・Agent パイプライン向け |

<details>
<summary>アップグレードとアンインストールについて</summary>

- **アップグレード**：既存フォルダへ上書きインストールするだけで更新できます（3.1.x 以前の導入も自動移行）。
- **アンインストール**：既定で設定とプロジェクトファイルを保持します（アプリデータの削除も選択可能）。

</details>

## クイックスタート

1. **開始点を選ぶ**：スタート画面で **空のキャンバスから始める** を選んで素材を自由に組むか、`.psd2live` / `.cmo3` / 階層 `.psd` を開きます（試用には [TML サンプル ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip) の `tml/psd-input/tml.psd` を利用可能）。
2. **ウィザードで準備**：PSD 取り込み時に自動生成／手動制作を選び、分割・部位判定・メッシュ密度を事前調整します。
3. **プレビューと仕上げ**：プレビューでモーションやインタラクションを確認し、編集キャンバスでメッシュ・ウェイト・デフォーマを精修します。
4. **保存と書き出し**：`Ctrl+S` で `.psd2live` 保存、`Ctrl+G` で `.cmo3` / `.moc3` 書き出し、**ファイル → 形式を指定して書き出し** で `.p2lrt`・Web・動画を出力します。

`F1` で内蔵インタラクティブチュートリアルを開けます。詳細は[ユーザーガイド](docs/ja/guide/USER_GUIDE.md)と [PSD レイヤー仕様](docs/ja/spec/PSD_LAYER_SPEC.md)を参照してください。

## ソースからビルド

JDK 25（Windows リリースは JetBrains Runtime 25 同梱）と付属の Gradle Wrapper を使用します。Rust 1.87+ がある環境ではネイティブ `p2l-runtime` ライブラリが自動ビルドされ、未導入時は内蔵評価器へフォールバックします。

```bash
# デスクトップエディターを起動（Windows：.\gradlew.bat run または run-gui.bat）
./gradlew run

# サンプルを取得して CLI から生成・書き出し
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# テスト実行 / 現在 OS 向けインストーラー生成
./gradlew test
./gradlew packageDistributionForCurrentOS
```

ビルド引数やモジュール構成は[開発と CLI](docs/ja/guide/DEVELOPMENT.md)を参照してください。

## ドキュメント

- **入門と編集**：[ユーザーガイド](docs/ja/guide/USER_GUIDE.md) · [キャンバス編集](docs/ja/guide/CANVAS_EDITOR.md) · [素材と Layout](docs/ja/guide/LAYOUT.md) · [前後分割](docs/ja/guide/DEPTH_SPLIT.md) · [アニメーションとベイク](docs/ja/guide/ANIMATION.md) · [プリセットとモディファイア](docs/ja/guide/MODIFIERS.md)
- **リギング・物理・拡張**：[スケルトンとポーズ](docs/ja/guide/SKELETON.md) · [揺れ生成](docs/ja/guide/SWING.md) · [物理](docs/ja/guide/PHYSICS.md) · [シミュレーションとベイク](docs/ja/guide/SIMULATION.md) · [MCP 利用と API](docs/ja/agent/MCP_AUTHORING.md) · [アルゴリズムプラグイン](docs/ja/guide/ALGORITHM_PLUGINS.md) · [プラグイン開発](docs/ja/guide/PLUGIN_DEVELOPMENT.md)
- **フォーマットと技術仕様**：[PSD レイヤー仕様](docs/ja/spec/PSD_LAYER_SPEC.md) · [デフォーマとパラメータ](docs/ja/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md) · [ランタイム](docs/ja/spec/RUNTIME.md) · [`.p2lrt` 2.0](docs/ja/spec/P2LRT_V2.md) · [プロジェクト形式](docs/ja/spec/PROJECT_FORMAT.md) · [プラグインプロトコル](docs/ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

全一覧は[ドキュメント目次](docs/ja/README.md)、サンプルと事例は[サンプルリポジトリ](https://github.com/tsunehimatoi/psd2live-examples)、今後の計画は[ロードマップ](docs/ja/ROADMAP.md)をご覧ください。

## コントリビューション

- **[GitHub Issues](https://github.com/tsunehimatoi/psd2live/issues)**：再現可能な不具合や書き出し／リギングの退行報告（バージョン・OS・再現手順・ログを添えてください）。
- **[GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)**：利用相談（`Q&A`）、作品共有（`Showcase`）、プラグイン交流（`Plugins & Modifiers`）、設計提案（`RFCs`）。
- **おすすめの貢献領域**：`plugin-sdk` による独立アルゴリズム／モディファイアプラグイン開発、`p2lrt` の軽量ホスト実装例、[サンプルリポジトリ](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)へのオープン素材・トポロジー基準の投稿、4 言語ドキュメント改善。
- **プルリクエスト**：事前に [CONTRIBUTING.md](CONTRIBUTING.md) を確認し、関連テスト（`./gradlew test`）を実行してください。新しい編集機能はプロジェクト保存と再再生に対応する必要があります。
- **スポンサー・寄付**：このツールがお役に立ちましたら、[スポンサー・寄付](docs/ja/SPONSOR.md)をご覧ください。

## ライセンス

| 対象 | ライセンス |
| --- | --- |
| アプリ本体、アルゴリズム契約と内蔵モジュール（`algorithm-api`、`algorithm-worker`、`algorithms/*`）、Cubism・PSD 書き出しターゲット（`targets/cubism`、`targets/psd`） | [GPL-3.0](LICENSE) |
| 中立リグ IR `format-model`、参照評価器 `format-eval`、書き出しコンパイラ `format-compile`、その他書き出しターゲット（`targets/raster`、`targets/runtime`、`targets/web`、`targets/spine`、`targets/dragonbones`、`targets/gltf`、`targets/unity`）、Rust ランタイム `runtime/`（`runtime/godot/` 含む） | MIT（単独再利用可） |

アプリ全体は GPL-3.0 で配布されます。各モジュールの `LICENSE`、[書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md)、および [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。

### サードパーティ形式とコンポーネントに関する注記（Notice）

本プロジェクトは独立したオープンソースツールであり、Live2D Inc. とは一切の提携・後援・公認関係にありません。本リポジトリおよびリリース物には、Live2D Cubism SDK のバイナリ・ヘッダー・プロプライエタリコンポーネントは一切含まれず、配布も行いません。`Live2D`・`Cubism` 等の名称および標章は Live2D Inc. の商標であり、形式互換の説明のみを目的として記載しています。

本プロジェクトは、いかなる第三者ソフトウェアや商用配布ライセンスも代替するものではありません。公式ランタイムライブラリをご自身で組み込む場合（詳細は [外部 SDK セットアップ](docs/ja/guide/EXTERNAL_SDK_SETUP.md)）や `.moc3` 等の関連形式を利用する場合は、必ず公式チャネルから入手し、Live2D Inc. の該当ライセンス契約および著作権規定を遵守してください。

- `PSD → PSD2Live → .p2lrt`（`p2l-runtime` は MIT ライセンス）
- `PSD → PSD2Live → .moc3`（該当 EULA が適用されます）
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt`（該当 EULA が適用されます）
