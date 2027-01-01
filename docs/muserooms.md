# Echo Show 5 で MuseRooms を試す

Echo Muse Custom と [MuseRooms v0.5.0](https://github.com/muserooms/android/releases/tag/v0.5.0) を同じ端末にインストールし、ADB で切り替えます。MuseRooms は [公式のインストール手順](https://github.com/muserooms/android/blob/v0.5.0/docs/ja/install.md) に従って別アプリとして導入します。コマンドはこのリポジトリのルートから PowerShell で実行します。

## アプリの切り替え

```powershell
.\scripts\switch-muse.ps1 -App Status
.\scripts\switch-muse.ps1 -App MuseRooms
.\scripts\switch-muse.ps1 -App EchoMuse
```

複数の端末がある場合は `-Serial <シリアル番号>` を指定します。実行予定の操作だけ確認するには `-WhatIf` を付けます。

切り替えると、もう一方のアプリを強制停止するため、通話や録音は中断されます。先に通話や録音を終えてください。切り替え先の起動に失敗した場合は、それまで動いていたアプリの再起動を試みます。アプリのデータやホームアプリの設定は変更しません。手動で両方を開いた場合は、使いたい方に再度切り替えてください。

## MuseRooms の初期設定

1. MuseRooms の初回起動時に、位置情報（Android 11 の Bluetooth ペアリング用）とマイクの権限を確認します。
2. [SDK トークンの発行ページ](https://gadgets.muse.ai/settings/sdk-tokens) から MuseRooms 用のトークンを取得します。Echo Show で直接入力するか、[公式の端末管理ツール](https://github.com/muserooms/echo) を使って登録します。PC から登録する場合は対象端末だけを接続し、下記のスクリプトを実行します。トークンは非表示の入力欄に貼り付け、チャットやコマンド引数には記載しないでください。

   ```powershell
   ..\muserooms\echo\scripts\set-sdk-token.ps1 -OpenPairing
   ```

3. スマホの Muse アプリで「設定」→「デバイス」→「開発者モード」からコミュニティデバイスを許可し、新しく表示された端末を追加します。既存の Echo Muse Custom の登録は残します。

両アプリを切り替えるには、MuseRooms のキオスクモードをオフにしておきます。

## ファイルの場所

PC での保存例です。以下のパスは `../muserooms/` からの相対パスです。切り替えだけなら、外部リポジトリの取得は不要です。

| パス | 内容 |
| --- | --- |
| `android/` | [MuseRooms](https://github.com/muserooms/android) のソース（v0.5.0 タグ） |
| `echo/` | [端末管理ツール](https://github.com/muserooms/echo) の独立したリポジトリ |
| `releases/v0.5.0/` | [配布 APK と SHA256SUMS](https://github.com/muserooms/android/releases/tag/v0.5.0) |
| `diagnostics/` | 実機の画面キャプチャ。個人情報を含む場合があるため公開しないでください。 |

端末上では MuseRooms が `io.github.muserooms`、Echo Muse Custom が `jp.nuits.echomuse` です。ペアリング情報、ウェイクワードや設定はそれぞれのアプリ内に保存されます。既存の Codex・agy 通知スクリプトの宛先は Echo Muse Custom のままです。
