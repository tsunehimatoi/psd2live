<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/WORKFLOWS.md) · [English](../../en/guide/WORKFLOWS.md) · [한국어](../../ko/guide/WORKFLOWS.md) · **日本語**

# エンドツーエンド・ワークフローガイド

[ドキュメント目次](../README.md) · [操作リファレンス](USER_GUIDE.md) · [MCP インターフェース](../agent/MCP_AUTHORING.md) · [開発と CLI](DEVELOPMENT.md)

本ページでは、実際の利用シーンに沿って PSD2Live の 6 つの主要ワークフローを整理し、各ステップに対応する **GUI 入口**・**CLI コマンド**・**MCP 操作** を並記します。人間と AI Agent の双方が手順を追えるガイドとして利用してください。

---

## 1. PSD 自動リグから書き出しまで（最頻出）

```mermaid
flowchart LR
    A["PSD をインポート"] --> B["自動リグとプレビュー"]
    B --> C["キャンバス・パラメータ仕上げ"]
    C --> D["物理 / クロスシミュレーションをベイク"]
    D --> E["ターゲット書き出しとレポート確認"]
```

1. **インポートとベースモデル生成**
   - **GUI**：スタートページで **開く**（または `Ctrl+Shift+O`）を選んで PSD を読み込み、ガイドに沿って分割・ストリームラインメッシュプレビュー・バインド・プリセット選択を完了します。
   - **CLI**：`p2l --input character.psd --output out/`（直接 Cubism ファイルを生成）、または `.psd2live` 保存後に `p2l export` でマルチターゲット書き出し。
   - **MCP**：`asset_import_psd` → バックグラウンドジョブ完了を待機 → `workspace_overview` で最新 `state` を取得。
2. **階層・メッシュ・標準パラメータを確認**
   - **GUI**：**プレビュー / 編集 / テクスチャ** ワークスペースを切り替え、パラメータパネルで角度や顔パーツを動かして破綻を確認。襟や肩の重なりは前後分割で解消します。
   - **MCP**：`workspace_inspect` / `view_render_model` でレンダリング確認 → `author_axis`、`rig_deform`、`keyform_apply` で仕上げ。
3. **物理・揺れ・2D クロスシミュレーションを追加**
   - **GUI**：プリセット（モディファイアスタック）パネルに物理 / 揺れ / シミュレーションノードを追加し、ウェイトブラシで Pin Weight をペイントして **ベイク** をクリック。
   - **MCP**：`modifier` / `simulation` ファミリーツールで設定 → `simulation(op=bake)` でベイク。
4. **書き出しと検証**
   - **GUI**：**ファイル → 書き出し** からターゲット（`p2lrt`、`moc3`、`cmo3`、`vtube-studio`、`web`、`unity`、画像 / 動画、PSD など）を選び、劣化警告を確認。
   - **CLI**：`p2l targets` で全ターゲット確認 → `p2l export model.psd2live --target p2lrt --output dist/`。
   - **MCP**：`project_export_target` → `<name>.<target>.report.json` を確認。

---

## 2. ゼロから作成 / Layout プロジェクトからリグ作成

描きながらレイヤーを分ける場合や、AI 素材を使ってレイヤーごとにキャラクターを組み立てる場合に適しています。

1. **空の Layout プロジェクトを作成**：GUI で **空のキャンバスから開始**、または MCP `project_create`。
2. **レイヤーのインポートまたは描画**：ペイントモード・テクスチャ高解像度化・素材ブリッジを使うか、MCP `asset_import_png` + `layer_place` でレイヤーごとに配置して描画順や不透明度を調整。
3. **完全なリグモデルへ変換**：GUI で **リグ生成** をクリック、または MCP で `rig_generate` を実行。既存のベースメッシュは保持され、新規生成のバインドおよびパラメータと 3-way マージされます。
4. **ワークフロー 1 に沿って仕上げと書き出し**。

---

## 3. 既存 `.cmo3` のインポートと再編集

Cubism Editor プロジェクトを PSD2Live へ移行し、クロスシミュレーション・アニメーション制作・テクスチャ高解像度化・AI 仕上げ・マルチプラットフォーム書き出しを行う場合に適しています。

1. **`.cmo3` をインポート**：GUI **ファイル → 新規 → CMO3 から新規プロジェクト…**（またはスタートページの統一「開く」）、あるいは MCP `asset_import_cmo3`。
2. **`.psd2live` として保存**：分岐履歴とモディファイアスタックを利用可能にします。
3. **シミュレーション / アニメーション / テクスチャ高解像度化を追加**：必要に応じてクロスシミュレーション、タイムラインアニメーション、またはテクスチャ高解像度化比較（`Ctrl+U`）を活用。
4. **`.cmo3` へ書き戻しまたはマルチターゲット書き出し**：新しい `.cmo3`、`moc3`、`p2lrt`、Web、Unity などへ出力できます。

---

## 4. AI / MCP 協調ループ

```mermaid
flowchart LR
    A["ローカル MCP / CLI に接続"] --> B["state と概要を取得"]
    B --> C["view_render_model で視覚確認"]
    C --> D["プレビュー / workspace_apply_edits でアトミックコミット"]
    D --> E["再レンダリング検証"]
    E -->|やり直し| F["history_checkout で分岐ロールバック"]
    E -->|承認| G["保存または書き出し"]
```

1. **起動と接続**
   - デスクトップ連携：**設定 → MCP** でサービスを有効化し、クライアント設定をコピー。必要なときだけプレビューや単一パネルをポップアウトしたい場合は `p2l companion` コンパニオンモードを使用。
   - ヘッドレス自動化：`p2l server start --daemon` + `p2l call ...`、または `p2l-mcp stdio` / `p2l mcp --shape grouped --scope all` を直接実行。
2. **読み込み先行**
   - `p2l help search <キーワード>` または `workspace_list_operations` / `workspace_get_operation` で正確な契約を確認；
   - `workspace_overview` と `workspace_inspect` で実際のオブジェクト ID と最新 `state` を取得。
3. **視覚ループとアトミックコミット**
   - 複数ステップの変更は `workspace_apply_edits`（1–128 ステップ、バッチ変数参照対応）で 1 つの履歴ノードにまとめ、大規模変更の前には `workspace_preview_edits` や `workspace_preview_regeneration` で事前検証；
   - `state_conflict` が返った場合は `workspace_overview` / `workspace_inspect` を再取得して `actual_state` で再試行；
   - 視覚的な変更ごとに `view_render_model` または `view_render_motion` で実際のレンダリングフレームを確認し、期待と異なれば `history_checkout` でチェックポイントへ戻す。

---

## 5. アルゴリズムプラグイン開発とホットリロード循環

1. **ホスト契約を確認**：MCP `plugin_dev(op=contract)` で `host_api_version`、対応ランタイム、JDK / Gradle 環境を確認。
2. **プラグインソースの作成または登録**：
   - Kotlin マネージドビルド：`plugin_dev(op=scaffold)` → `plugin_dev(op=register, mode=managed_build)`；
   - Rust / Python / WASM / カスタムビルド：`plugin_dev(op=register, mode=built_package)`。
3. **ビルド＆ホットリロード循環**：コード編集 → `plugin_dev(op=build)` で `CANDIDATE` 成果物を生成 → `modifier(op=code_plan)` で検証し `plan_token` を発行 → `modifier(op=code_apply)` で単一履歴ノードとしてシームレス切替（GUI ではモディファイアスタックの **コードを更新…** をクリック）。
4. **パッケージングと配布**：`plugin_dev(op=export)` または `python extensions/plugin-sdk/pack.py` で SHA-256 マニフェスト付き `.zip` を生成。

詳細は [プラグイン開発とホットリロード](PLUGIN_DEVELOPMENT.md) を参照してください。

---

## 6. 本体ソースコードへのコントリビューション

1. **モジュールと境界を確認**：[`CONTRIBUTING.md`](../../../.github/CONTRIBUTING.md) と [開発ガイド](DEVELOPMENT.md) を読み、MIT / GPL および `application` / `ui` の依存境界を確認。
2. **実装とセルフテスト**：変更後にターゲットテスト `./gradlew :test --tests "..."` と高速回帰 `./gradlew unitTest` を実行。編集機能に関わる変更はアンドゥ / リドゥ、保存再オープン、書き出し読戻しを検証。
3. **4 言語同期**：`Messages{,_zh_CN,_ja,_ko}.properties`、内蔵マニュアル `manual/`、正式ドキュメント `docs/{zh,en,ja,ko}/` を同期。
4. **PR 提出**：`type(scope): summary` 形式でコミットメッセージを記述し、`.github/PULL_REQUEST_TEMPLATE.md` のチェックリストを完了。

---

関連：[用語集](GLOSSARY.md) · [操作リファレンス](USER_GUIDE.md) · [MCP インターフェース](../agent/MCP_AUTHORING.md) · [プラグイン開発とホットリロード](PLUGIN_DEVELOPMENT.md) · [開発と CLI](DEVELOPMENT.md)
