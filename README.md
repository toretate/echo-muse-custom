# Echo Muse Custom

[Echo Muse](https://github.com/nuitsjp/echo-muse) に、通話中の画像表示、Codex・agy の作業通知と読み上げ、Echo Show の画面キャプチャを追加したカスタム版です。

## カスタム版の変更点

| 機能 | 使い方 |
| --- | --- |
| [通話中の画像表示（#1）](https://github.com/toretate/echo-muse-custom/pull/1) | 音声・ビデオ通話中に、Muse の VM で `workspace/` 直下にある PNG・JPEG をアバター領域に表示できます。タップで拡大し、Muse に消去を頼むか通話を終えると閉じます。 |
| [Codex・agy の通知（#2）](https://github.com/toretate/echo-muse-custom/pull/2) | PC から ADB 経由で短い作業状況を Echo に表示します。`-ViaMuse` を付けると、通話中を除き、接続中の Muse のメインチャットにも通知を送り、返答を画面に表示します。 |
| [通知の読み上げ（#3）](https://github.com/toretate/echo-muse-custom/pull/3) | 標準では文字表示のみです。Kome-TTS を導入すると、Echo が元の通知をオフラインで読み上げます。Muse の返答は読み上げません。通話中やメディアのミュート中は音声を再生しません。 |
| [画面キャプチャ（#4）](https://github.com/toretate/echo-muse-custom/pull/4) | [capture-screen.ps1](scripts/capture-screen.ps1) で画面を PNG として `diagnostics/` に保存します。複数端末の選択には `-Serial`、保存先の指定には `-OutputPath` を使います。Wi-Fi 接続では、事前にペアリングしてから `-ConnectAddress '<IP>:<接続ポート>'` を指定します。 |

## セットアップ

カスタム版は `echo-muse-custom` ブランチから取得します。

```powershell
git clone --branch echo-muse-custom https://github.com/toretate/echo-muse-custom.git C:\echo-muse-custom
cd C:\echo-muse-custom
```

必要な環境、ビルド、インストール、初回ペアリング、基本操作は [fork 元の README](https://github.com/nuitsjp/echo-muse/blob/main/README.md) を参照してください。取得手順は上記を使い、手順中の `C:\echo-muse` は `C:\echo-muse-custom` に読み替えてください。

### 読み上げを有効にする場合

ビルド前に一度だけセットアップを実行し、生成した APK を Echo にインストールします。

```powershell
.\scripts\setup-kome-tts.ps1
.\gradlew.bat :app:assembleDebug
```

スクリプトが [ランタイム・モデル・ライセンス文書](third_party/kome-tts/README.md) を Git 管理外の `downloads/kome-tts/` に取得します。取得時とビルド時に SHA-256 を検証し、確認済みのファイルを APK に同梱します。ファイルが欠けた場合はセットアップを再実行してください。文字表示のみに戻すには、このフォルダーをリネームして再ビルドし、APK を入れ替えます。

### 通知を試す

ADB で Echo を接続し、PowerShell 7 から実行します。複数の端末が接続されている場合は `-Serial <シリアル番号>` を追加してください。

```powershell
.\scripts\notify-echo-muse.ps1 -Source Codex -Message 'テスト通知'
```

<details>
<summary>Codex・agy から自動で通知する</summary>

自動通知スクリプトは `-ViaMuse` を使います。通話中や Muse に接続できないときは、通知を端末内で処理します。

- **Codex のターン完了** — ユーザーの `%USERPROFILE%\.codex\config.toml` に次の設定を追加します。既存の通知コマンドも使う場合は [codex-notify.ps1](scripts/codex-notify.ps1) の `-ForwardCommand` と `-ForwardArgument` に指定します。

```toml
notify = [
  'pwsh', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File',
  'C:\echo-muse-custom\scripts\codex-notify.ps1'
]
```

- **Codex の承認待ち** — [フックの設定例](docs/codex-hooks.json.example) のスクリプトパスを取得先に合わせ、`%USERPROFILE%\.codex\hooks.json` に統合します。
- **agy の終了** — [agy-with-notify.ps1](scripts/agy-with-notify.ps1) 経由で agy を起動すると、コマンド終了時に通知します。

</details>
