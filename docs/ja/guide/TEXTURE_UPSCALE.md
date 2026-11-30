<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/TEXTURE_UPSCALE.md) · [English](../../en/guide/TEXTURE_UPSCALE.md) · [한국어](../../ko/guide/TEXTURE_UPSCALE.md) · **日本語**

# テクスチャ高解像度化

[ドキュメント目次](../README.md) · [操作リファレンス](USER_GUIDE.md) · [開発と CLI](DEVELOPMENT.md)

アプリ内の入門コース第 19 課に対応します。高解像度化はアトラスパッキング前にレイヤー単位でテクスチャを拡大する機能で、既定はオフです。元の PSD・キャンバスサイズ・リグは変更されず、プレビューと書き出しに処理後のテクスチャが使われます。

## 設定と使い方

**モデル → テクスチャ高解像度化…**（既定 `Ctrl+U`）を開いて以下を設定します。

| 項目 | 入力内容 |
| --- | --- |
| Python | nunif 依存関係をインストールした Python 実行ファイルのパス（引数付きコマンド文字列ではない） |
| nunif ディレクトリ | `nunif` と `waifu2x` サブディレクトリを含むローカルソースディレクトリ |
| モデルディレクトリ | Art `.pth` 重みが置かれたディレクトリ。アプリは `swin_unet_v3/art` と `swin_unet/art` を検出可能 |
| 倍率 | 1 でオフ；2× または 4× に拡大 |
| ノイズ除去 | -1 で拡大のみ；0–3 は使用モデル対応のノイズ除去レベル（既定 1） |
| ニューラル Alpha | 既定オン；オフにするとバイリニア補間で Alpha を拡大 |
| 入力タイル | 64–512、既定 256；VRAM 不足時は小さくする |

ローカルに Python・PyTorch・nunif・対応する重みを用意してから適用します。既定ディレクトリ `~/.psd2live/runtime/` に実行環境（`nunif` と Art 重みを含む）をインストール済みの場合は、ダイアログの **ローカルの実行環境を自動入力** をクリックするとパスが自動入力されます。配布パッケージには完全な推論環境は同梱されていません。適用するとプレビューが再構築され、設定はプロジェクトに保存されます（別の PC で開くときはローカルパスを再確認してください）。

4× ではネイティブ 4× 重みを優先し、見つからない場合は対応する 2× モデルを 2 回適用します。適合するモデルがない場合はエラーになり、通常の補間で代替することはありません。

## CLI の例

```powershell
.\gradlew.bat run --args="--input examples/tml/psd-input/tml.psd --output build/upscaled-model --upscale 2 --upscale-python C:/venv/Scripts/python.exe --nunif-dir C:/nunif --upscale-model C:/nunif/waifu2x/pretrained_models/swin_unet_v3/art --upscale-tile 256"
```

ニューラル Alpha をオフにするには `--no-upscale-neural-alpha` を指定します。その他の引数は [CLI 一覧](DEVELOPMENT.md) を参照してください。パスはローカル環境に合わせて置き換え、空白を含む場合はランチャーの引用規則に従ってください。

## 品質とリソース

RGB と Alpha は別々に処理され、透明領域の色拡張によってサンプリング境界のにじみを軽減します。ただしニューラル Alpha でも半透明輪郭が変化することがあるため、暗い背景と明るい背景の両方で髪・まつ毛・唇線・動作時のクリッピング境界を確認してください。

推論はレイヤーごとに直列実行され、出力とアトラスパッキングでシステムメモリも消費します。キャッシュはユーザーディレクトリの `.psd2live/cache/upscale` に保存され（素材・設定・コード・重みの識別子を含む）、アプリ終了後に削除できます。モデルエラー・サイズ超過・タイムアウト時は、アトラスサイズだけを広げて再試行せずログを確認してください。

実装参照：[設定とプロセス管理](../../../src/main/kotlin/io/github/psd2live/core/TextureUpscale.kt)、[nunif ワーカー](../../../src/main/resources/upscale/nunif_worker.py)。
