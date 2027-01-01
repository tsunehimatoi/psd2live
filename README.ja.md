<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <a href="README.zh.md">中文</a> · <strong>日本語</strong> · <a href="README.ko.md">한국어</a></sub></p>

# <img src="docs/branding/psd2live.svg" alt="" width="34" align="absmiddle">&nbsp; PSD2Live

**自由でオープンソースの 2D リギング＆アニメーションスイート** —— クリエイター・AI・開発者に、開かれた完全な基盤機能を提供。軽量な自動セットアップを添えてデスクトップエディタで単独制作できるほか、ヘッドレスエンジンとして Agent パイプラインへ接続し、オープンランタイムをアプリや描画ホストへ組み込み可能 —— Cubism エコシステム互換。

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?style=flat-square&label=%E3%83%AA%E3%83%AA%E3%83%BC%E3%82%B9&labelColor=1f2937&color=2563eb)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/tsunehimatoi/psd2live/total?style=flat-square&label=%E3%83%80%E3%82%A6%E3%83%B3%E3%83%AD%E3%83%BC%E3%83%89&labelColor=1f2937&color=059669)](https://github.com/tsunehimatoi/psd2live/releases)
[![Stars](https://img.shields.io/github/stars/tsunehimatoi/psd2live?style=flat-square&label=Stars&labelColor=1f2937&color=d97706)](https://github.com/tsunehimatoi/psd2live/stargazers)
[![License](https://img.shields.io/badge/GPL--3.0%20%2F%20MIT-475569?style=flat-square&label=%E3%83%A9%E3%82%A4%E3%82%BB%E3%83%B3%E3%82%B9&labelColor=1f2937)](#ライセンス)<br>
[![p2l-runtime](https://img.shields.io/github/v/release/tsunehimatoi/p2l-runtime?style=flat-square&logo=rust&logoColor=white&label=p2l-runtime%20%C2%B7%20%E3%83%A9%E3%83%B3%E3%82%BF%E3%82%A4%E3%83%A0%20%28MIT%29&labelColor=1f2937&color=ea580c)](https://github.com/tsunehimatoi/p2l-runtime)
[![p2l-player](https://img.shields.io/github/v/release/tsunehimatoi/p2l-player?style=flat-square&logo=github&logoColor=white&label=p2l-player%20%C2%B7%20%E3%83%93%E3%83%A5%E3%83%BC%E3%82%A2%E3%83%BC%20%28MIT%29&labelColor=1f2937&color=7c3aed)](https://github.com/tsunehimatoi/p2l-player)

[**ダウンロード**](https://github.com/tsunehimatoi/psd2live/releases/latest) &nbsp;·&nbsp; [クイックスタート](#クイックスタート) &nbsp;·&nbsp; [全体構成](#全体構成とアーキテクチャ) &nbsp;·&nbsp; [ランタイムとビューアー](#ランタイムとビューアー) &nbsp;·&nbsp; [ドキュメント](#ドキュメント) &nbsp;·&nbsp; [更新履歴](docs/ja/CHANGELOG.md) &nbsp;·&nbsp; [Discussions](https://github.com/tsunehimatoi/psd2live/discussions) &nbsp;·&nbsp; [**README4AGENT**](README4AGENT.md)

<img src="docs/imgs/readme/workspace-edit.webp" alt="PSD2Live デスクトップエディター：キャンバスとマスク関係プレビュー、サムネイル付き階層ツリー、非破壊モディファイアスタック、2D パラメータパネル" width="100%">

| 対象 | 推奨エントリー | ジャンプ |
| --- | --- | --- |
| **クリエイター** | `p2l-desktop` で 2D リギング、クロス模擬、ロジック図、アニメーションを作り込み、必要時に軽量な自動セットアップを併用 | [ダウンロード](#ダウンロード) · [クイックスタート](#クイックスタート) · [デスクトップエディター](#デスクトップエディター) · [機能デモ](#機能デモと一致性検証) |
| **アプリ・エンジン開発者** | MIT ライセンスの `p2l-runtime` を組み込む、`p2l-player` でモデルを確認する、または中立 `RigIR` から各ターゲットへ出力 | [全体構成](#全体構成とアーキテクチャ) · [ランタイムとビューアー](#ランタイムとビューアー) · [読み込みと書き出し](#読み込みと書き出し) · [バインディング](runtime/bindings/README.ja.md) |
| **AI・バッチ自動化** | `p2l-cli`、`p2l-mcp`、または `p2l companion` からヘッドレスコアと巻き戻し可能な編集履歴を操作 | [ヘッドレスエンジンと Agent](#ヘッドレスエンジンと-agent) · [**README4AGENT.md**](README4AGENT.md) |
| **プラグイン開発・コントリビュート** | `plugin-sdk` でアルゴリズム／モディファイアを開発、外部画像パイプラインを接続、またはソースからビルド | [モディファイアとプラグイン](#モディファイアとプラグイン) · [`extensions/plugin-sdk/`](extensions/plugin-sdk/) · [ソースからビルド](#ソースからビルド) |

---

## 全体構成とアーキテクチャ

PSD2Live はヘッドレス編集コアと中立リグ IR（`RigIR`）を基盤とし、デスクトップ制作、CLI・Agent 自動化、ランタイム組み込み、日常プレビュー向けの独立したコンポーネントへ分割されています——用途に応じて組み合わせられ、互いに密結合しません。

- **ヘッドレスコアと共通フロントエンド**：統一された信頼できるピクセル・シーン・アトラス状態（`AssetPool` / `SceneState` / `AtlasSpec`）、非破壊モディファイア、ブランチ型 Merkle 履歴はすべて `Editor Core` 内で直接管理され、旧形式プロジェクトは入口で明示的に一括変換されます。`p2l-desktop`（トレイ常駐 `p2l companion` を含む）、`p2l-cli`、`p2l-mcp` は同一の操作インターフェースを共有します。
- **中立中間表現（`RigIR`）**：手作業の編集とモディファイアの計算結果はまず `RigIR`（`format-model` / `format-compile`、MIT）へ統一コンパイルされ、親子ローカル座標空間（キャンバス、ワープ格子、回転ローカル座標系）、多次元の疎キーフォームグリッド、合成ツリー、拡張原語を統一した上で、各ターゲットから `.p2lrt`、Cubism 形式、画像／動画へ損失レポート付きで出力されます。
- **共通評価とランタイム（`p2l-runtime`）**：独立した純 Rust ライブラリ（MIT）としてパラメータ評価、物理、対話、マルチバックエンド描画を担い、C インターフェース経由で外部ホストや `p2l-player` に組み込まれます。エディター自身も `:format-eval` 経由で同じライブラリを呼び出し、キャンバス評価・リアルタイムプレビュー・オフラインベイクを実行します。

```mermaid
flowchart LR
    subgraph ENTRY["フロントエンドとインターフェース"]
        GUI["p2l-desktop（デスクトップ編集 · companion）"]
        CLI["p2l-cli（バッチ · server · call）"]
        MCP["p2l-mcp（HTTP / Stdio）"]
    end

    subgraph CORE["ヘッドレスコアエンジン"]
        PIPE["Editor Core（統一素材 · シーン · アトラス · 履歴）"]
        MOD["モディファイアスタック（内蔵アルゴリズム · plugin-sdk · ブリッジ）"]
        PIPE <--> MOD
    end

    subgraph IR["中立 IR とコンパイル（MIT）"]
        RIGIR["RigIR → ターゲット変換 / ベイク + 損失レポート"]
    end

    subgraph RT["p2l-runtime（MIT · Rust）"]
        EVAL["評価 · 物理 · インタラクション"]
        RENDER["描画バックエンド · C API · 任意 Host"]
        EVAL --> RENDER
    end

    subgraph OUT["実行・ビューアー・マルチ出力"]
        PLR["p2l-player（独立軽量ビューアー）"]
        APP["自社アプリ · ゲームエンジン · Web"]
        CUB[".cmo3 / .can3 / .moc3 / VTS"]
        MEDIA["連番画像 · 動画 · 分層 PSD"]
    end

    GUI <--> PIPE
    CLI <--> PIPE
    MCP <--> PIPE
    PIPE --> RIGIR
    RIGIR -->|".p2lrt"| EVAL
    RIGIR --> CUB
    RIGIR --> MEDIA
    RENDER --> PLR
    RENDER --> APP
    EVAL -.->|":format-eval キャンバスとプレビュー"| GUI
    CUB -.->|"読み込み / 任意 Host"| PIPE
```

| コンポーネント | 位置付けと役割 | 配置 / 入口 | ライセンス |
| --- | --- | --- | --- |
| **Editor Core** | ヘッドレス核：統一素材／シーン／アトラス状態、変形原語、旧形式移行、ブランチ履歴を管理 | `src/.../{document,rig,core,project,migration,history,application}` | GPL-3.0 |
| **中立 IR とコンパイル層** | `RigIR` モデル、評価ブリッジ、構造化損失レポート付きマルチターゲット書き出し基盤 | `format-model` · `format-compile` · `format-eval` · `targets/*` | MIT（`targets/{cubism,psd}` のコードは GPL-3.0。Cubism 形式に関わる利用は[サードパーティ注記](#サードパーティ形式とコンポーネントに関する注記notice)も要遵守） |
| **モディファイアとプラグイン** | 非破壊モディファイアスタック、内蔵アルゴリズム群、多言語プラグイン SDK／外部ブリッジ | `core/modifier` · `algorithms/*` · [`extensions/plugin-sdk/`](extensions/plugin-sdk/) · [`bridges/`](extensions/comfyui-bridge/README.md) | MIT（SDK/API）/ GPL-3.0 |
| **`p2l-desktop`** | モジュラー型デスクトップ 2D リギング＆アニメーションエディター。`p2l companion` 単一パネル展開に対応 | `p2l` / `p2l-desktop` / `p2l companion` | GPL-3.0 |
| **`p2l-cli`** | ヘッドレス CLI エンジン：デーモン（`server`）、引数呼び出し（`call`）、オフライン検索（`help`）、一括出力 | `p2l` / `p2l-cli` | GPL-3.0 |
| **`p2l-mcp`** | AI Agent 向けローカル MCP 層。デスクトップと同一の操作契約・アトミックコミットを共有 | `p2l mcp` / `p2l-mcp`（[README4AGENT](README4AGENT.md)） | GPL-3.0 |
| **`p2l-runtime`** | 独立した純 Rust 組み込みランタイム：`.p2lrt` 読込、評価、物理、対話、描画バックエンド、C API | [`runtime/`](runtime/) · [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT |
| **`p2l-player`** | `p2l-runtime` ベースの独立軽量クロスプラットフォームモデルビューアー（JVM 不要） | [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player) | MIT |

---

## デスクトップエディター

単独で完結する 2D リギング＆アニメーションワークベンチ（入口 `p2l` / `p2l-desktop`）。キャンバス、階層ツリー、流線メッシュ、テクスチャ予算、モディファイアスタック、レイヤー表、パラメータパネル、素材ライブラリ、モーション＆表情、振り子物理、テクスチャアトラス、クロスシミュレーション、ログ、ロジック図、タイムラインを自由にドッキング・分離可能な 22 個のモジュールへ分けています。

<div align="center">
<img src="docs/imgs/readme/editor-modules-exploded.webp" alt="PSD2Live デスクトップエディターの主要 16 実機パネル：ワークスペースサイドバー、階層ツリー、流線メッシュ、テクスチャ予算、既定リギングキャンバス、モディファイアスタック、レイヤー表、パラメータスライダー、素材ライブラリ、アニメーション、振り子物理、テクスチャアトラス、クロスシミュレーション、ログ、ロジックノード図、マルチトラックタイムライン" width="960">
</div>

- **素材読み込みと内蔵ペイント**：空キャンバス、単一／複数画像、SVG、分層 PSD、`.cmo3` から開始可能。新規パーツやポーズ参考図を随時ドラッグ追加でき、ブラシ・選択・縁取り・テクスチャ補正を内蔵しています。
- **網羅的な変形・アニメーション機能**：メッシュトポロジー編集とベジェ分割、ソフト選択と変形ブラシ、ワープ／回転デフォーマ、多次元パラメータとブレンドシェイプ、正反マスクと前後深度分割、振り子物理、ネイティブボーンと変形影響、クロスシミュレーション、マルチトラックカーブ／リップシンクベイクに対応。
- **軽快なキャンバス操作**：オブジェクト／要素フォーカス、ラジアルパイメニュー、カスタムショートカット、画像一括差し替え、`F1` 対話型チュートリアルを備えます。
- **同一ランタイムによるネイティブ GPU プレビュー**：編集キャンバスとプレビュー画面は `p2l-runtime` ネイティブ GPU バックエンドが統一描画し、ローカルに用意した公式ランタイムとの並列比較にも対応します。

---

## モディファイアとプラグイン

- **非破壊モディファイアと手作業の共存**：流線メッシュ、自動セットアップ、揺れ生成、クロスシミュレーションはすべてモディファイアノードとして動作します。生成結果の上から直接頂点を手直しでき（パラメータ再調整後も手動修正を保持）、仕上げ時には「クリーン適用」で通常のデフォーマとキーフォームへ確定できます。
- **多言語プラグイン拡張**：内蔵アルゴリズムと外部プラグインは同一の公開契約を共有し、[`extensions/plugin-sdk/`](extensions/plugin-sdk/)（Rust / Python / JVM / WebAssembly）や独立プロセスで独自のリギング・幾何・物理・パイプライン拡張（[ComfyUI ブリッジ](extensions/comfyui-bridge/README.md)を含む）を作成できます。
- **未信頼コードの隔離**：プラグインを同梱した外部プロジェクトを開く際、既定では保存済みの静的結果のみを表示し、未信頼のプラグインコードを自動実行しません。

---

## ヘッドレスエンジンと Agent

デスクトップ、コンパニオン、ヘッドレスの 3 形態は、完全に同一のプロジェクトコマンド・パラメータ検証・巻き戻し履歴を共有します。

| 実行形態 | 適した用途 | 接続方法 |
| --- | --- | --- |
| **デスクトップ協調（`p2l-desktop`）** | 画面で確認・手直ししながらスクリプトや AI とリアルタイムキャンバスを共有 | 既定でローカル MCP を待受。**設定 → MCP** から設定をコピー |
| **デスクトップコンパニオン（`p2l companion`）** | 自動化主導のフローで、必要な時だけプレビューや単一編集パネルを展開 | トレイ常駐。単一パネルの呼び出しと主画面へのワンクリック展開に対応 |
| **純ヘッドレス（`p2l-cli` / `p2l-mcp`）** | サーバー、CI、コンテナ、自動ビルドパイプライン | 単体ヘッドレスパッケージまたはクロスプラットフォーム JAR（ソフト描画・ネイティブ Stdio 対応） |

```bash
p2l server start --daemon                      # バックグラウンド無頭インスタンスを起動
p2l call project_open --path ./model.psd2live  # プロジェクトを開く
p2l call workspace_overview                    # 階層とパラメータ構造を確認
p2l help search modifier                       # 操作スキーマと内蔵マニュアルをオフライン検索
p2l export model.psd2live --target p2lrt       # ターゲット形式へ書き出し＋損失レポート出力
p2l-mcp stdio                                  # ネイティブ Stdio MCP サービスを起動
```

> PSD2Live は再現性・事前検証（Dry-run）・ロールバックを備えた基盤編集／コンパイル機能のみを提供し、**モデリング Skill、美的判断ロジック、画像生成モデルは内蔵しません**。パッケージ選定・複数プロセス管理・コンパニオン連携の詳細は [**README4AGENT.md**](README4AGENT.md) を参照してください。

---

## ランタイムとビューアー

[![p2l-runtime](https://img.shields.io/github/v/release/tsunehimatoi/p2l-runtime?style=flat-square&logo=rust&logoColor=white&label=p2l-runtime%20%C2%B7%20%E3%83%A9%E3%83%B3%E3%82%BF%E3%82%A4%E3%83%A0%20%28MIT%29&labelColor=1f2937&color=ea580c)](https://github.com/tsunehimatoi/p2l-runtime)
[![p2l-player](https://img.shields.io/github/v/release/tsunehimatoi/p2l-player?style=flat-square&logo=github&logoColor=white&label=p2l-player%20%C2%B7%20%E3%83%93%E3%83%A5%E3%83%BC%E3%82%A2%E3%83%BC%20%28MIT%29&labelColor=1f2937&color=7c3aed)](https://github.com/tsunehimatoi/p2l-player)

ランタイム体系はフォーマット、コア評価／描画ライブラリ、任意のサードパーティ互換層、単体ビューアー、エンジンバインディングの独立した層に分かれています（すべて MIT ライセンス、モデル実行にエディターは不要）：

| レイヤー | 役割と位置付け | ライセンスと境界 |
| --- | --- | --- |
| **`.p2lrt` モデルコンテナ** | コンパイル済みバイナリ配信形式：コア変形層に加え、ネイティブボーンスキニング、リアルタイムクロス衝突、ロジック図、動的サーフェスが任意拡張として単一ファイルに共存 | オープン仕様。編集用プロジェクト状態は含みません（編集は `.psd2live` で保存） |
| **`p2l-runtime` コアライブラリ** | [`runtime/`](runtime/) の純粋 Rust ライブラリと統一 C ABI 1.9（[`p2l_runtime.h`](runtime/include/p2l_runtime.h)）。純粋な 2D レイヤーメッシュシーンに特化（Skiko や編集オーバーレイ等のフックを含まない）：評価、物理、リアルタイムクロス、ヒットテスト、ロジック図に加え、細粒度 Cargo フィーチャ（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`、既定 `["host-allocator", "gpu-all"]`、`strip = "symbols"`）で取捨選択できる Direct3D 12/11、Metal（macOS/iOS）、OpenGL 3.3 / ES 3.0（`p2l_gpu_target_gl_framebuffer`）、Vulkan 1.1+、CPU ソフトラスタライザを内蔵；評価ジオメトリのみを自前レンダラーへ渡すことも可能 | MIT。既定ビルドは外部専有 SDK 依存ゼロ。フル版（`gpu-all`）および軽量 `-lite` デスクトップ C/C++ SDK、Android、iOS、Web、軽量 Godot（`default-features = false`）、Unity 向けビルド済みパッケージを [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) で公開 |
| **任意 `.moc3` Host 層** | 任意のビルド機能（既定無効）：ユーザー自身が取得した公式 `Live2DCubismCore` と組み合わせることで、デスクトップ・モバイル・Web で同一 API から `.p2lrt` と `.moc3` を読込可能 | MIT クリーンルーム層。公式 SDK は非配布。`.moc3` 読込時は[サードパーティ注記](#サードパーティ形式とコンポーネントに関する注記notice)を要遵守 |
| **`p2l-player` 独立ビューアー** | 独立リポジトリ [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player)：`p2l-runtime` ベースの純 Rust 軽量ビューアー（JVM 不要）。`.p2lrt` と Cubism モデル、透過デスクトップ、最前面固定、パラメータ調整、モーション再生に対応し、UI スタイルは `p2l-desktop` と統一 | MIT。日常のプレビュー・パラメータ確認・再生に特化 |
| **言語バインディングとエンジン統合** | C / C++、Web（WebAssembly + WebGL）、Godot `P2LCharacter` ノード（[`runtime/godot/`](runtime/godot/)）、C# / .NET、モバイル向けネイティブ統合 | MIT。詳細は[多言語バインディング](runtime/bindings/README.ja.md)を参照 |

<details>
<summary><b>プラットフォームと GPU バックエンド互換マトリックス（C ABI 1.9）</b>（<code>●</code> 実機+CI · <code>◐</code> 実機 · <code>◇</code> CI · <code>~</code> 理論対応 · <code>—</code> 非対応）</summary>

<br>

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

詳細は[ランタイム仕様](docs/ja/spec/RUNTIME.md#プラットフォームと-gpu-バックエンド互換マトリックスabi-19)を参照してください。

</details>

---

## 読み込みと書き出し

日常の反復編集は `.psd2live`（または `.p2l`）プロジェクトとして保存してください。すべての書き出しは `RigIR` を経由し、出力先に `<名前>.<ターゲット>.report.json` 損失レポートを生成します。Cubism 形式は `Ctrl+G`、その他は **ファイル → 書き出し** または `p2l export` から実行します。

| ターゲット | 出力内容 |
| --- | --- |
| **自社アプリ / エンジン / Web** | `.p2lrt` ランタイムモデル包、またはそのまま配置して開ける独立 WebGL プレーヤーページ |
| **Cubism Editor** | `.cmo3` プロジェクト（モーションがある場合は対応する `.can3` を同梱）。既存 `.cmo3` の直接読み込みにも対応 |
| **Cubism ランタイム / VTube Studio** | `.moc3` + `.model3.json` 一式。VTube Studio ターゲットは `.vtube.json` 設定とホットキーを自動生成 |
| **画像・動画・分層 PSD** | PNG 連番、スプライトシート、GIF。FFmpeg 経由の WebM / MOV / MP4 / APNG / WebP。指定ポーズまたは元レイヤーでの PSD |

`.moc3` / `.cmo3` への書き出し時は保真方式により 3 段階へ分類されます（降格・除外項目は損失レポートへ記録。全対応表は[書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md)および末尾の[サードパーティ注記](#サードパーティ形式とコンポーネントに関する注記notice)を参照）：

| 区分 | 意味 | 対象機能 |
| :---: | --- | --- |
| **無損失** | 出力先フォーマットがネイティブ対応、または編集時のみ作用 | メッシュ、ワープ／回転デフォーマ、パラメータ、ブレンドシェイプ、マスク、振り子物理、モーション、ペイント、分割、確定済みモディファイア |
| **ベイク** | 書き出し時にサンプリングして標準キーフォーム・パラメータ・振り子へ変換 | ネイティブボーンと変形影響、クロス／髪シミュレーション、揺れ生成、変形パス、幾何モディファイア、自動影 |
| **ランタイム専用** | 静的ベイク不可。`.p2lrt` / `p2l-runtime`、`p2l-player`、Web、Godot で動作 | 遮蔽深度ヒットテスト、モデル内ロジック図＆ステートマシン、リアルタイムクロス軟掴み＆衝突、動的外部テクスチャサーフェス |

---

## 機能デモと一致性検証

> [!NOTE]
> 以下のサンプルキャラクターと対話デモは自動パイプラインのみで直接生成した未加修の素材であり、パイプラインとランタイムの挙動を示すためのものです。実際の制作では人の手による調整と作り込みが最終品質を左右する重要な工程であり、デモは表現品質の上限を示すものではありません。項目をクリックして展開できます：

<details>
<summary><b>デスクトップエディターの専用ワークスペース</b>（アニメーションタイムライン・ロジック図・テクスチャ予算）</summary>

<br>

<table>
<tr>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="アニメーションワークスペース：マルチトラックドープシート、カーブ、リアルタイムプレビュー"><br><sub><b>アニメーション＆タイムライン</b>：マルチトラックドープシート、カーブ収録、音声リップシンクベイク</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-logic.webp" alt="ロジックノード図エディター、ステートマシン、ボーンオーバーレイ"><br><sub><b>ロジック図＆ステートマシン</b>：ノード図／スクリプト両対応、ランタイム実行向けにコンパイル</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="テクスチャワークスペース：アトラス配置とメモリ予算パネル"><br><sub><b>テクスチャアトラス＆予算</b>：複数ページ配置、レイヤー別画素密度、VRAM 見積もり</sub></td>
</tr>
</table>

</details>

<details>
<summary><b>p2l-runtime リアルタイム対話・マルチホスト組み込み・18 種ブレンド合成</b>（動的サーフェス・クロス掴み・Web / Godot）</summary>

<br>

<table>
<tr>
<td width="42%" align="center" valign="middle"><img src="docs/imgs/readme/runtime-interactive.webp" alt="p2l-runtime 総合デモ：動的外部テクスチャサーフェス、リアルタイムクロス引っ張りと衝突、ピクセルヒットテスト、内蔵ロジック図" width="310"></td>
<td width="58%" valign="top">

- **動的外部テクスチャサーフェス**：外部フレームをモデルパーツへ直接投影し、変形・ブレンドモード・マスク切り抜き・UV クリック逆変換に対応（モデル内の操作可能スクリーンや瞳への映り込みなど）。
- **リアルタイムクロスと衝突対話**：実行時のリアルタイムクロス計算により、直接掴んでの反発とコライダーによるめり込み防止をサポート。
- **高精度ピッキングと内蔵ロジック**：ピクセル単位のアルファ遮蔽ヒットテストを内蔵ロジック図・ステートマシンへ直結し、表情・リップシンク・状態遷移を駆動。
- **純 Rust / WASM 単一パイプライン**：評価・対話・合成描画を単一経路で完結し、外部 DOM オーバーレイや余分なリードバックが不要。

</td>
</tr>
</table>

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="ブラウザ上でサンプルモデルを再生する Web プレーヤー"><br><sub>Web（WebAssembly + WebGL）</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot の P2LCharacter ノード"><br><sub>Godot ノード（GDExtension）</sub></td>
</tr>
</table>

![18 種のカラーブレンドモード、正反マスク、オフスクリーン分離グループ、透過合成のホスト間一致検証](docs/imgs/readme/runtime-blend.webp)

</details>

<details>
<summary><b>評価およびフォーマット間の一致性検証指標</b>（頂点・不透明度・描画順・色・物理・RGBA 合成）</summary>

<br>

エディター CPU 評価器、`RigIR` 評価器、および Rust `p2l-runtime`（`.p2lrt` 各圧縮形式、プロジェクト／`.moc3` 往復、任意 Host 経路を含む）について、静止姿勢・パラメータ極値・ランダムな非キーポイント（Off-keyform）姿勢・連続物理ステップで以下の指標を検証しています。

| 指標 | 検証範囲 | 精度と一致性 |
| --- | --- | --- |
| **頂点座標（`VtxNorm` / `VtxPx`）** | 多段 Warp / Rotation 交差ネスト、疎キーフォームグリッド、ブレンドシェイプと制限曲線、格子外挿、およびネイティブボーンキーのランダム非キー姿勢での頂点位置 | 通常キャンバス内姿勢 `< 0.01 px`（正規化誤差 `≤ 10⁻⁵` 台。許容閾値 `≤ 0.02 px` または単精度 `f32` パラメータ微小摂動範囲内） |
| **不透明度（`Opacity`）** | 通常デフォーマの非クランプ累積乗算、ブレンドシェイプ局所 `[0, 1]` 先行クランプ、パーツキー範囲ゲーティング、最終メッシュ出力 | `< 1 × 10⁻⁴`（同精度評価器間では `≤ 10⁻⁶`） |
| **描画値と描画順序（`DrawOrder` / `RenderOrder`）** | 動的描画順補間、ブレンドシェイプ個別丸め（`floor(v + 0.001)`）、同値時のツリー順維持、不透明度ゼロ分離グループの除外 | 描画値誤差 `< 1 × 10⁻³`、実描画シーケンス一致（`1 ULP` 浮動小数点境界タイを除く） |
| **乗算色・スクリーン色（`Color`）** | デフォーマ・パーツ・メッシュの乗算色／スクリーン色補間とカスケード合成 | `< 1 × 10⁻⁴` |
| **物理・動的ステップ（`Physics` / `Sim`）** | 固定および揺らぎ刻み幅での多段振り子鎖の連続ステップ積分、リアルタイムクロスソルバーの連続軌跡 | 振り子出力のフレーム誤差 `≤ 2 × 10⁻⁵`、単体クロスソルバー座標はビット単位完全一致（`0`） |
| **乗算済み RGBA 合成と符号化（`RGBA`）** | D3D12 / D3D11 / Metal / Vulkan / OpenGL·ES / ソフト各バックエンドの 18 種カラーブレンド × アルファブレンド、正反マスク、背面カリング、入れ子分離グループ描画。非圧縮 / deflate / zstd コンテナ展開 | GPU と基準ソフトラスタライザがピクセル単位で整合。各コンテナ展開後の構造と評価値がビット単位一致 |

検証ツール：`RuntimeConformanceTool`、`p2lrt-conformance`、`P2lrtFullFeaturePipelineTest`、`FullPipelineFeatureMatrixTest`、`full_feature_gpu_conformance`、`multi_gpu_backend_conformance`、`CubismParityTool`（仕様は[ランタイム](docs/ja/spec/RUNTIME.md)と[書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md)を参照）。

</details>

<details>
<summary><b>物理と 2D クロスシミュレーション</b>（ベイク書き出し vs. .p2lrt リアルタイム計算）</summary>

<br>

メッシュ上に固定点ウェイトと空間衝突領域を直接ペイントし、髪・スカート・袖・リボンの自然な追従と揺り戻しを駆動します。Cubism 書き出し時は標準キーフォームと振り子鎖へベイクされ、`.p2lrt` では `p2l-runtime` がリアルタイム計算します。

![2D クロス・髪シミュレーション比較（上から tml / ds、左から 無効 / Cubism ベイク出力 / .p2lrt リアルタイム物理 / 頂点固定ウェイト図）](docs/imgs/readme/sim-strip.webp)

</details>

<details>
<summary><b>任意補助：適応流線メッシュ</b>（低ポリゴン輪郭追従と主幹／輪郭帯の密度調整）</summary>

<br>

流線トポロジーエンジンが暗褶中心線・ホモトピー骨格・無欠損外包絡を組み合わせ、低ポリゴン数と複雑な輪郭への追従を両立します。読み込み時およびキャンバス上でレイヤー別に主幹予算と多層輪郭保護帯を調整できます。

![代表的なキャラクターパーツにおける適応流線メッシュのトポロジー例](docs/imgs/readme/mesh-showcase.webp)

![分離された主幹予算（50% / 100% / 200%）と多層輪郭保護帯（1 / 2 / 3 周）の比較](docs/imgs/readme/mesh-budgets.webp)

</details>

<details>
<summary><b>任意補助：軽量な自動初期セットアップ</b>（素早い基礎構築と再調整後の手動編集保持）</summary>

<br>

基礎フレームを素早く組みたい場合、分層 PSD（日・中・英・韓レイヤー名を自動認識）を読み込むことで適応メッシュ、標準頭部 9 軸回転、目口パラメータ、自動影、基本モーションと物理を生成できます。後から加えた手作業の精修はパラメータ再調整後も保持されます。

![頭部パラメータ空間 9 方向の基本ポーズ例](docs/imgs/readme/rig-head.webp)

![顔パーツ基本表情パラメータの初期変形例](docs/imgs/readme/rig-face.webp)

</details>

---

## ダウンロード

[Releases](https://github.com/tsunehimatoi/psd2live/releases/latest) から最新版を入手できます。変更内容は[更新履歴](docs/ja/CHANGELOG.md)をご覧ください。

| プラットフォーム | パッケージ | 備考 |
| --- | --- | --- |
| Windows（x64 / ARM64） | インストーラー EXE、ポータブル ZIP、ヘッドレス ZIP | JRE・ネイティブ `p2l-runtime` 同梱。インストーラーで `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` を `PATH` 登録可能。動画出力は `PATH` 上の FFmpeg 自動検出または設定 / `p2l ffmpeg` から導入 |
| Linux（x86_64 / arm64） | Deb、tar.gz、ヘッドレス tar.gz | JRE・ネイティブ `p2l-runtime` 同梱。X11・ネイティブ Wayland 対応 |
| macOS（ARM64 / x86_64） | DMG、ヘッドレス tar.gz | JRE・ネイティブ `p2l-runtime` 同梱。未公証ビルドの初回起動時は Finder で右クリック →「開く」を実行 |
| クロスプラットフォーム無頭版 | `PSD2Live-*-headless.jar` | ローカル Java 25 環境が必要。サーバー・CI・Agent パイプライン向け |
| 独立ランタイム（`p2l-runtime`） | C/C++ SDK（フル版 & `-lite`）、Android NDK、iOS XCFramework、Web/WASM、Godot 4、Unity UPM | MIT ライセンスで [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) から単独公開（標準 `.p2lrt` 版および `-cubism-host` 版） |

<details>
<summary>アップグレードとアンインストール</summary>

- **アップグレード**：既存のディレクトリへ上書きインストールすれば旧設定とデータは自動移行されます。
- **アンインストール**：既定でユーザー設定とプロジェクトファイルを保持します（必要時のみアプリデータの削除を選択可能）。

</details>

## クイックスタート

1. **開始地点の選択**：スタート画面で **空キャンバスから開始** して自由に素材を組むか、`.psd2live` / `.p2l` / `.cmo3` / 分層 `.psd` を **開く**（試用サンプルは [TML サンプル ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip) の `tml/psd-input/tml.psd` を利用可能）。
2. **ガイド設定**：PSD 読み込み時に手動モデリングまたは軽量自動セットアップを選び、ウィザードで分割・部位タグ・メッシュ密度を事前調整します。
3. **プレビューと作り込み**：プレビュー画面でモーション・物理・対話を確認し、編集キャンバスでメッシュ・ウェイト・モディファイア・デフォーマを仕上げます。
4. **保存と書き出し**：`Ctrl+S` で保存、`Ctrl+G` で `.cmo3` / `.moc3` 書き出し、または **ファイル → 書き出し** から `.p2lrt`・Web・動画を出力します。

`F1` で内蔵チュートリアルを起動できます。詳細は[操作ガイド](docs/ja/guide/USER_GUIDE.md)と [PSD 素材仕様](docs/ja/spec/PSD_LAYER_SPEC.md)を参照してください。

## ソースからビルド

JDK 25 とリポジトリ同梱の Gradle Wrapper が必要です。ローカルに Rust ツールチェーンがある環境では `p2l-runtime` とデスクトップ GUI 専用の独立ホストクレート `native/desktop-host`（`psd2live_desktop_host`、ヘッドレス配布物および MIT `p2l-runtime` には非同梱）が自動ビルドされます（Windows / Linux / macOS で `cargo` がない場合は `runtime-prebuilt` から SHA-256 検証済みバイナリを自動取得し、利用できない場合は内蔵 JVM 評価器へフォールバックします）。

```bash
# デスクトップエディター起動（Windows：.\gradlew.bat run または tools/run-gui.bat）
./gradlew run

# 公開サンプル取得と CLI からの生成・書き出し
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# テスト実行 / 現在の OS 向けパッケージ作成
./gradlew test
./gradlew packageDistributionForCurrentOS
```

ビルド引数やモジュール境界の詳細は[開発とコマンドライン](docs/ja/guide/DEVELOPMENT.md)をご覧ください。

## ドキュメント

- **入門と編集**：[操作ガイド](docs/ja/guide/USER_GUIDE.md) · [キャンバス編集](docs/ja/guide/CANVAS_EDITOR.md) · [素材と Layout](docs/ja/guide/LAYOUT.md) · [前後分割](docs/ja/guide/DEPTH_SPLIT.md) · [アニメーションとベイク](docs/ja/guide/ANIMATION.md) · [プリセットとモディファイア](docs/ja/guide/MODIFIERS.md)
- **リギング・模擬・拡張**：[ボーンとポーズ](docs/ja/guide/SKELETON.md) · [揺れ生成](docs/ja/guide/SWING.md) · [物理](docs/ja/guide/PHYSICS.md) · [シミュレーションとベイク](docs/ja/guide/SIMULATION.md) · [MCP インターフェース](docs/ja/agent/MCP_AUTHORING.md) · [アルゴリズムプラグイン](docs/ja/guide/ALGORITHM_PLUGINS.md) · [プラグイン開発](docs/ja/guide/PLUGIN_DEVELOPMENT.md)
- **フォーマットと技術仕様**：[PSD 素材仕様](docs/ja/spec/PSD_LAYER_SPEC.md) · [デフォーマとパラメータ](docs/ja/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [書き出しターゲット](docs/ja/spec/EXPORT_TARGETS.md) · [ランタイム](docs/ja/spec/RUNTIME.md) · [`.p2lrt` フォーマット](docs/ja/spec/P2LRT_V2.md) · [プロジェクト形式](docs/ja/spec/PROJECT_FORMAT.md) · [プラグインプロトコル](docs/ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

全一覧は[ドキュメント目次](docs/ja/README.md)、公開サンプルは[サンプルリポジトリ](https://github.com/tsunehimatoi/psd2live-examples)、今後の予定は[ロードマップ](docs/ja/ROADMAP.md)をご覧ください。

## コントリビューション

- **[GitHub Issues](https://github.com/tsunehimatoi/psd2live/issues)**：再現可能な不具合や書き出し・リギング回帰の報告（OS・再現手順・ログを添付）。
- **[GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)**：質問相談（`Q&A`）、作品共有（`Showcase`）、プラグイン交流（`Plugins & Modifiers`）、設計提案（`RFCs`）。
- **歓迎する貢献**：`plugin-sdk` を用いた独立アルゴリズム／モディファイア開発、`p2l-runtime` の軽量ホスト組み込み作例、[サンプルリポジトリ](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)へのオープンライセンス立ち絵やトポロジー基準データの投稿、4 言語ドキュメントの改善。
- **コードの提出**：[CONTRIBUTING.md](.github/CONTRIBUTING.md) を読み `./gradlew test` の通過を確認してください。新しい編集機能はプロジェクトへの保存とリプレイに対応する必要があります。
- **スポンサーと寄付**：本ツールが役立ちましたら、[スポンサーと寄付](docs/ja/SPONSOR.md)もぜひご覧ください。

## ライセンス

| 本リポジトリのコード範囲 | オープンソースライセンス |
| --- | --- |
| デスクトップ＆ヘッドレス本体（デスクトップ GUI 専用ネイティブブリッジ `native/desktop-host` 含む）、外部ワーカーと内蔵アルゴリズムモジュール（`algorithm-worker`、`algorithms/*`）、Cubism・PSD ターゲット実装モジュール（`targets/cubism`、`targets/psd`） | [GPL-3.0](LICENSE) |
| 中立リグ IR（`format-model`）、評価ブリッジ（`format-eval`）、コンパイル基盤（`format-compile`）、アルゴリズム契約（`algorithm-api`）、プラグイン SDK（`extensions/plugin-sdk/`）、オープン書き出しターゲット（`targets/runtime`、`targets/web`、`targets/raster` などの MIT ターゲットモジュール）、Rust ランタイム `runtime/`（`runtime/godot/` 含む） | MIT（単独再利用可） |

アプリケーション全体のソースコードは GPL-3.0 で公開されています。各モジュールの境界は対応する `LICENSE`、[書き出しターゲット仕様](docs/ja/spec/EXPORT_TARGETS.md)、[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。なお上表は本リポジトリ自身のコードに対するオープンソースライセンスのみを示しており、ワークフロー内でサードパーティの専有形式・公式エディター・公式 SDK を扱う場合は、以下の第三者規約も別途遵守する必要があります。

### コード署名ポリシー（Code Signing Policy）

Windows 配布パッケージの無償コード署名は [SignPath.io](https://signpath.io/) により提供され、証明書は [SignPath Foundation](https://signpath.org/) により発行されます。

- **コミッターおよびレビュアー（Committers & Reviewers）**：リポジトリメンテナー（`tsunehimatoi`）。
- **署名承認者（Approvers）**：リポジトリオーナー（`tsunehimatoi`）。
- **プライバシー**：PSD2Live はローカル実行を基本としており、ユーザーが明示的に操作した場合（更新確認、任意コンポーネントの取得、MCP クライアントの接続など）を除き、外部ネットワークへデータを送信しません。

### サードパーティ形式とコンポーネントに関する注記（Notice）

本プロジェクトは独立したオープンソースソフトウェアであり、株式会社 Live2D とはいかなる提携・支援・推奨・認可関係もありません。本リポジトリおよび全配布パッケージには Live2D Cubism SDK のバイナリ、ヘッダー、専有コードは含まれておらず配布もしていません。`Live2D`、`Cubism`、`.cmo3`、`.moc3` および関連する名称・標識は株式会社 Live2D の商標または登録商標であり、フォーマット相互運用性の説明のためにのみ記載しています。

本プロジェクトはいかなる第三者ソフトウェアまたは商用配布ライセンスを付与・免除・代替するものではありません。制作・組み込み・配布のいずれかの段階で Live2D ソフトウェア、SDK、または専有形式が関わる場合、ユーザーは公式チャネルから該当コンポーネントを入手し、株式会社 Live2D の適用契約および EULA を遵守する必要があります（ローカル構成手順は[外部 SDK 設定案内](docs/ja/guide/EXTERNAL_SDK_SETUP.md)を参照）：

- `PSD → PSD2Live → .p2lrt`（`p2l-runtime` と書き出しモジュールは MIT ライセンスであり、Live2D 規約は関与しません）
- `PSD → PSD2Live → .moc3`（ユーザー自前の Cubism Core ランタイムを併用する場合、公式の **Cubism SDK ライセンス、商用配布契約（Publication License）、および EULA** の遵守が必要）
- `… → .cmo3 → Live2D Cubism Editor → …`（いずれかの段階で公式エディターを経由した場合、最終出力形式を問わず **Live2D Cubism Editor EULA** の遵守が必要）
