# Echo Muse Custom

[`toretate/echo-muse-custom`](https://github.com/toretate/echo-muse-custom) は [`nuitsjp/echo-muse`](https://github.com/nuitsjp/echo-muse) の fork です。この README ではカスタム版で追加・変更する機能を紹介します。

## セットアップ

この fork を使う場合は、`echo-muse-custom` ブランチを取得してください。

```powershell
git clone --branch echo-muse-custom https://github.com/toretate/echo-muse-custom.git C:\echo-muse-custom
cd C:\echo-muse-custom
```

必要な環境、ビルド、インストール、初回ペアリング、基本操作は [fork 元の README](https://github.com/nuitsjp/echo-muse/blob/main/README.md) を参照してください。手順を実行するときは、この fork のチェックアウト内で作業してください。

## カスタム版の変更点

- **通話中の画像表示** ([PR #1](https://github.com/toretate/echo-muse-custom/pull/1)) — Muse から届いた画像を通話中にアバター領域へ表示します。タップで拡大し、画像の消去または通話終了でアバター表示に戻ります。
- **Codex / agy のステータス通知** ([PR #2](https://github.com/toretate/echo-muse-custom/pull/2)) — ADB 経由で短い作業状況を Echo Muse に送り、画面に表示します。通知用スクリプトと Codex / agy 向けのフックを含みます。
- **通知の端末内読み上げ** ([PR #3](https://github.com/toretate/echo-muse-custom/pull/3)) — Kome-TTS と日本語モデルを APK に同梱し、Codex / agy の通知を Echo 上で合成して読み上げます。
- **Echo Show の画面キャプチャ** ([PR #4](https://github.com/toretate/echo-muse-custom/pull/4)) — `scripts/capture-screen.ps1` で画面を PNG 保存します。ADB 端末の自動検出、`-Serial`、`-OutputPath`、Wi‑Fi ADB の `-ConnectAddress` に対応します。Wireless debugging を使う場合は先に端末をペアリングしてください。

各機能の実装と更新内容は、リンク先の PR に記載しています。
