# エンドツーエンド・ワークフローガイド

PSD2Live の代表的な 6 つのワークフローを **GUI**・**CLI**・**MCP** の対応入口付きで整理します。

---

## 1. PSD 自動リグから書き出しまで（最頻出）

```mermaid
flowchart LR
    A["PSD をインポート"] --> B["自動リグとプレビュー"]
    B --> C["キャンバス・キーフォーム調整"]
    C --> D["物理・クロスシミュレーションをベイク"]
    D --> E["書き出しとレポート確認"]
```

1. **インポートとベースリグ生成**
   - **GUI**：スタート画面で **PSD を開く** を選び、リグプリセット（標準 / 完全）を選択。
   - **CLI**：`psd2live --input character.psd --output out/`（直接 Cubism 生成）、または `.psd2live` 保存後に `psd2live export` でマルチターゲット書き出し。
   - **MCP**：`project_import_psd` → `job_get` で完了待ち → `project_status` で最新 `state` 取得。
2. **階層・メッシュ・標準パラメータを確認**
   - **GUI**：**プレビュー / 編集 / テクスチャ** ワークスペースを切り替え、パラメータスライダーで破綻を確認。襟や肩の重なりは深度分割で解消。
   - **MCP**：`view_inspect` / `view_render` で確認 → `author_axis` や `keyform_apply` で調整。
3. **物理・揺れ・2D クロスシミュレーションを追加**
   - **GUI**：モディファイアスタックに物理/揺れ/シミュレーションを追加し、Pin Weight をペイントして **ベイク**。
   - **MCP**：`modifier` / `simulation` ファミリーで設定 → `simulation(op=bake)`。
4. **書き出しと検証**
   - **GUI**：**ファイル → 書き出し** からターゲット（`moc3`、`cmo3`、`vtube-studio`、`p2lrt`、`web`、`unity`、`spine`、動画など）を選び劣化警告を確認。
   - **CLI**：`psd2live targets` → `psd2live export model.psd2live --target p2lrt --output dist/`。
   - **MCP**：`project_export_target` → `<name>.<target>.report.json` を確認。

---

## 2. 白紙 / Layout プロジェクトからリグ作成

1. **空の Layout プロジェクト作成**：GUI **新規白紙プロジェクト**、または MCP `project_create`。
2. **レイヤー描画・配置**：ペイントモード、アセットブリッジ、または MCP `asset_import_png` + `layer_place` で配置・描画順を調整。
3. **完全リグへ変換**：GUI **リグ生成**、または MCP `rig_generate`。既存のベースメッシュは保持され、生成バインドと 3-way マージされます。
4. **ワークフロー 1 に沿って仕上げと書き出し**。

---

## 3. 既存 `.cmo3` のインポートと再編集

1. **`.cmo3` をインポート**：GUI **ファイル → .cmo3 をインポート**、または MCP `project_import_cmo3`。
2. **`.psd2live` として保存**：分岐履歴とモディファイアスタックを利用可能にする。
3. **拡張編集**：2D クロスシミュレーション、タイムラインアニメーション、テクスチャ高解像度化を追加。
4. **書き出し**：`.cmo3` への書き戻しや `moc3` / `p2lrt` / Web / Unity / 動画へ出力。

---

## 4. AI / MCP 協調ループ

```mermaid
flowchart LR
    A["ローカル MCP 接続"] --> B["state とマニフェスト取得"]
    B --> C["view_render で視覚確認"]
    C --> D["dry_run / アトミック編集・一括適用"]
    D --> E["再レンダリング検証"]
    E -->|やり直し| F["history_checkout で巻き戻し"]
    E -->|承認| G["保存または書き出し"]
```

1. **起動と接続**
   - デスクトップ：**設定 → AI / MCP** で有効化し、クライアント設定（Claude Code / Codex / JSON / Stdio プロキシ）をコピー。
   - ヘッドレス：`psd2live mcp --port 0 --profile core` を起動し、標準出力の `endpoint` と `token` を取得。
2. **読み込み先行**
   - `psd2live://project/current/manifest` とヘルプリソース（`psd2live://docs/workflows`、`psd2live://docs/errors`）を参照；
   - `project_status` で最新 `state` を取得し、不明な操作は `workspace_list_operations` / `workspace_get_operation` でスキーマ確認。
3. **視覚ループとアトミックコミット**
   - 関連変更は `workspace_batch` で 1 履歴ノードにまとめ、大規模変更前は `dry_run: true` で事前検証；
   - `state_conflict` 時は `project_status` で最新 `state` を再取得してリトライ；
   - 視覚変更ごとに `view_render` で確認し、必要なら `history_checkout` で復元。

---

## 5. アルゴリズムプラグイン開発とホットリロード

1. **ホスト契約確認**：MCP `plugin_dev(op=contract)` で `host_api_version` と JDK/Gradle 環境を確認。
2. **作成または登録**：
   - Kotlin マネージドビルド：`plugin_dev(op=scaffold)` → `plugin_dev(op=register, mode=managed_build)`；
   - Rust / Python / WASM / 独自ビルド：`plugin_dev(op=register, mode=built_package)`。
3. **ビルド＆ホットリロード循環**：コード編集 → `plugin_dev(op=build)`（`CANDIDATE`）→ `modifier(op=code_plan)`（`plan_token`）→ `modifier(op=code_apply)`（1 履歴ノードで原子切替。GUI はモディファイアカードの **コードを更新…**）。
4. **パッケージ配布**：`plugin_dev(op=export)` または `python plugin-sdk/pack.py` で SHA-256 検証済み `.zip` を作成。

詳細は [プラグイン開発とホットリロード](PLUGIN_DEVELOPMENT.md) を参照してください。

---

## 6. 本体コントリビューションの流れ

1. **構成と境界の確認**：[`CONTRIBUTING.md`](../../../CONTRIBUTING.md) と [開発ガイド](DEVELOPMENT.md)（MIT/GPL と `application`/`ui` 境界）を確認。
2. **実装と検証**：`./gradlew :test --tests "..."` と `./gradlew unitTest` を実行。編集機能はアンドゥ/リドゥ再生・保存再オープン・書き出し読戻しを確認。
3. **4 言語同期**：`Messages{,_zh_CN,_ja,_ko}.properties`、`manual/`、`docs/{zh,en,ja,ko}/` を同期。
4. **PR 作成**：`type(scope): summary` 形式でコミットし、`.github/PULL_REQUEST_TEMPLATE.md` のチェックリストを完了。

---

関連：[用語集](GLOSSARY.md) · [ユーザーガイド](USER_GUIDE.md) · [MCP オーサリング](../agent/MCP_AUTHORING.md) · [プラグイン開発とホットリロード](PLUGIN_DEVELOPMENT.md) · [開発ガイド](DEVELOPMENT.md)
