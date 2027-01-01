<!-- lang: zh en ko ja -->
> [中文](../README.md) · [English](../en/README.md) · [한국어](../ko/README.md) · **日本語**

# ドキュメント目次

[プロジェクトトップ](../../README.ja.md) · [更新履歴](CHANGELOG.md) · [ロードマップ](ROADMAP.md) · [スポンサー・寄付](SPONSOR.md)

基本操作を学ぶには、まずアプリ内ヘルプページの **チュートリアル**（`F1`）をお試しください。未経験者向けコース 18 レッスン、Cubism 経験者向けコース 13 レッスンを用意しています。以下のドキュメントは操作の振り返りや、コアフォーマット・インターフェースの確認用です。

## 役割別スタートガイド

| 役割 | 推奨ルート |
| --- | --- |
| **初心者 / 初回 PSD** | アプリ内 `F1` チュートリアル → [ワークフローガイド](./guide/WORKFLOWS.md) → [操作クイックガイド](./guide/USER_GUIDE.md) → [用語集](./guide/GLOSSARY.md) |
| **Cubism 経験者** | [用語集](./guide/GLOSSARY.md) → [操作クイックガイド](./guide/USER_GUIDE.md) → [プリセットとモディファイア](./guide/MODIFIERS.md) |
| **AI / MCP ユーザー・エージェント** | [MCP オーサリング](./agent/MCP_AUTHORING.md) → [ワークフローガイド](./guide/WORKFLOWS.md) → [エージェント設計](./agent/AGENT_DESIGN.md) |
| **プラグイン開発者** | [プラグイン開発とホットリロード](./guide/PLUGIN_DEVELOPMENT.md) → [アルゴリズムプラグインプロトコル](./spec/ALGORITHM_PLUGIN_PROTOCOL.md) → [アルゴリズムプラグイン](./guide/ALGORITHM_PLUGINS.md) |
| **本体コントリビューター / Coding Agent** | [コントリビューションガイド（1分リポジトリ地図付き）](../../.github/CONTRIBUTING.md) → [開発とコマンドライン](./guide/DEVELOPMENT.md) → [セキュリティポリシー](../../.github/SECURITY.md) |

## ディレクトリ構成

`en/`、`ja/`、`ko/` は `zh/` と 1 対 1 で対応しています。以下は日本語版を中心とした構成です（他言語も同一のパス構成です）。

```text
docs/
├─ README.md            # 中国語ドキュメント総目次
├─ branding/            # アプリアイコンリソース
├─ imgs/                # README および図解チュートリアル用スクリーンショット（WebP）
├─ zh/                  # 中文（マスター）
├─ en/                  # English
├─ ja/                  # 日本語
│  ├─ README.md         # 日本語ドキュメント目次（本ファイル）
│  ├─ CHANGELOG.md      # バージョン更新履歴
│  ├─ ROADMAP.md        # 今後の計画
│  ├─ SPONSOR.md        # スポンサー・寄付
│  ├─ guide/            # 利用ガイド、開発・ビルドドキュメント
│  ├─ spec/             # フォーマット仕様とコアアーキテクチャ契約
│  └─ agent/            # MCP インターフェースと Agent 連携境界
└─ ko/                  # 한국어
```

## 利用ガイド

| ドキュメント | 内容 |
| --- | --- |
| [更新履歴](CHANGELOG.md) | 各バージョンでユーザーが体感できる変更点 |
| [ワークフローガイド](./guide/WORKFLOWS.md) | 主要 6 ワークフローの GUI / CLI / MCP 対応入口 |
| [用語集](./guide/GLOSSARY.md) | 2D リギング・モディファイアスタック・MCP・プラグインの統一用語集 |
| [操作クイックガイド](./guide/USER_GUIDE.md) | アプリ内チュートリアル対応のテキスト版、主要ショートカット、ワークスペースとテクスチャワークスペース |
| [キャンバス編集](./guide/CANVAS_EDITOR.md) | モードメニュー、変形、メッシュトポロジー、グルー、ウェイト、ペイントセッション |
| [素材と Layout](./guide/LAYOUT.md) | 素材ライブラリ、配置してから生成、再生成、セマンティックタグ |
| [前後分割ガイド](./guide/DEPTH_SPLIT.md) | 襟と首、髪と肩飾りなどの前後遮蔽、複製・グルー・消しゴムによる仕上げ |
| [ボーンとポーズ](./guide/SKELETON.md) | スケルトン推定、バインド、IK、プリセットモーション、ベイク構造 |
| [揺れ生成](./guide/SWING.md) | 左右 / 上下の揺れ、キャンバスハンドル、振り子、ベイク |
| [物理演算](./guide/PHYSICS.md) | 物理グループの由来、振り子キャンバス、入出力、プリセット、書き出し |
| [シミュレーションとベイク](./guide/SIMULATION.md) | 布 / 髪の 2D シミュレーション、頂点ウェイトグループ、グルー役割、カプセル障害物、ベイク |
| [シミュレーション図解チュートリアル](./guide/SIMULATION_TUTORIAL.md) | 髪と服のプリセットから始め、固定点ウェイトの調整・再ベイク・書き出し確認まで |
| [アニメーション録画・テンプレート・ベイク](./guide/ANIMATION.md) | パラメータコントローラー録画、モーションテンプレート再割り当て、物理ベイク、WAV 音声リップシンクベイク |
| [プリセットとモディファイア](./guide/MODIFIERS.md) | プリセットとモディファイアスタックの使い方 |
| [変形パス（実験的）](./guide/DEFORM_PATHS.md) | パスの作成、バインド、書き出し方法 |
| [アルゴリズムプラグイン](./guide/ALGORITHM_PLUGINS.md) | アルゴリズムプラグインの導入、管理、開発入門 |

## ビルドとリリース

| ドキュメント | 内容 |
| --- | --- |
| [開発とコマンドライン](./guide/DEVELOPMENT.md) | ソースからの起動、CLI 引数、開発レシピ、テストとパッケージ作成、コード構成 |
| [プラグイン開発とホットリロード](./guide/PLUGIN_DEVELOPMENT.md) | ランタイム選定、多言語開発、MCP/GUI ホットリロード、配布 |
| [コントリビューションガイド](../../.github/CONTRIBUTING.md) | コミット規約、MIT/GPL 境界、PR チェックリスト、Coding Agent 向け地図 |
| [セキュリティポリシー](../../.github/SECURITY.md) | 脆弱性報告、ローカル MCP、プラグイン信頼境界 |
| [外部ランタイムと Host 設定](./guide/EXTERNAL_SDK_SETUP.md) | ローカル `.moc3` ランタイム設定と `p2lrt` Host ビルドオプション |
| [CI とリリース](./guide/CI_RELEASE.md) | GitHub Actions CI テストとマルチプラットフォームリリース手順 |

## フォーマットとコア契約

| ドキュメント | 内容 |
| --- | --- |
| [PSD 素材と命名規則](./spec/PSD_LAYER_SPEC.md) | レイヤー分け要件、レイヤー名一覧、左右指定と差分 |
| [デフォーマとパラメータ](./spec/DEFORMER_AND_PARAMETER_SPEC.md) | 自動生成される構造、座標規約、既定パラメータ |
| [プロジェクト形式 v3](./spec/PROJECT_FORMAT.md) | `.psd2live` アーカイブ構造、v1/v2 移行、埋め込みプラグイン、保存と検証 |
| [Layout マニフェスト](./spec/LAYOUT_MANIFEST.md) | レイヤー素材の JSON / ZIP 交換形式 |
| [書き出しターゲット](./spec/EXPORT_TARGETS.md) | 中立リグ IR、各書き出し形式とロスレポート、モジュールライセンス |
| [ランタイム](./spec/RUNTIME.md) | Rust ランタイム、`.p2lrt` 形式、Web プレイヤーと Godot ノード |
| [`.p2lrt` 2.0 フォーマット](./spec/P2LRT_V2.md) | チャンクコンテナ、コア層と拡張層、互換性ルール |
| [ドキュメント層](./spec/DOCUMENT_LAYER.md) | ジェネレーター依存グラフ、生成結果の上書き、キャッシュ |
| [Rig プリセットアーキテクチャ](./spec/RIG_PRESETS.md) | 部位、ベースアルゴリズム、モジュール、レシピ |
| [モディファイアと手動編集の共存](./spec/MODIFIER_AUTHORING_AND_APPLY.md) | モディファイアと手動編集、差分上書き、適用とジオメトリ評価契約 |
| [アルゴリズムプラグインプロトコル](./spec/ALGORITHM_PLUGIN_PROTOCOL.md) | 外部アルゴリズムプラグインのパッケージ構成、プロトコル、セキュリティ制約 |
| [布シミュレーションの織り目方向](./spec/SIM_TEXTURE_DIRECTIONS.md) | 布シミュレーションの織り目方向ペイントデータとベイク契約 |

## Agent（MCP）

| ドキュメント | 内容 |
| --- | --- |
| [MCP の利用とインターフェース](./agent/MCP_AUTHORING.md) | 接続方法、公開操作、アトミック一括・ドライラン、呼び出し例 |
| [Agent 設計と受け入れ](./agent/AGENT_DESIGN.md) | 役割分担、ツール設計原則、タスク受け入れ手順 |

## サブモジュールと補助ドキュメント

- [サンプル素材と出力](../../examples/readme.md)
- [アルゴリズムプラグインサンプル](../../extensions/examples/README.md)
- [独立プラグイン SDK](../../extensions/plugin-sdk/README.md)
- [ネイティブブリッジビルドスクリプト](../../native/README.md)
- [ランタイム多言語・プラットフォームバインディング](../../runtime/bindings/README.md)
- [Godot 4 ランタイムノード](../../runtime/godot/README.md)
- [サードパーティコンポーネント通知](../../THIRD_PARTY_NOTICES.md)

## メンテナンス規約

1. **4 言語の同期維持**：`docs/zh/` をマスター原稿とし、中国語確定後に `docs/en/`、`docs/ja/`、`docs/ko/` およびルート直下の `README.{en,ja,ko}.md` を同期更新します。各ページ先頭に統一の 4 言語切替バーを置きます。
2. **読者向けに書く**：短文と段落分けで読みやすく構成します。利用ガイドは用途・入口・手順・制限のみを書き、技術仕様は現行のアーキテクチャ境界・フォーマット契約・コア不変条件のみを記します。
3. **開発ログを書かない**：正式ドキュメントにはテスト件数、単発の受け入れ報告、ベンチマーク数値、マシンやモデルの型番、commit SHA、ローカル一時パスを記載しません。
4. **ソースコードと一致させる**：チュートリアル順は `InteractiveTutorial.kt`、ショートカットは `ShortcutRegistry.kt`、CLI は `Main.kt`、MCP 操作はアプリケーション層の操作定義と照合します。
