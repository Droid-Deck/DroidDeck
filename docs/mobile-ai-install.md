# DroidDeck Mobile AI Dev の実機導入

このAPKは公式版と併存する試用版。アプリIDは `com.droiddeck.launcher.mobileai`、表示名は `DroidDeck Mobile AI Dev`。

## インストール

1. `app/build/outputs/apk/debug/app-debug.apk`をスマホへコピーして開く。必要なら、そのファイルを開くアプリの「不明なアプリのインストール」を許可する。
2. ホーム画面の `DroidDeck Mobile AI Dev` を起動する。公式版のデータは引き継がず、別のアプリ領域を使う。
3. 既存のDroidDeckと同様に初期設定でLinuxランタイムを導入し、Steamへログインする。初期ランタイムやSteam本体の取得にはインターネット接続が必要。ストア・購入・ダウンロード管理はSteamを使用する。

USBでADBを使用する場合:

```powershell
adb install -r DroidDeck-Mobile-AI.apk
adb shell am start -W -n com.droiddeck.launcher.mobileai/com.droiddeck.launcher.MainActivity
```

対応範囲は元OSSと同じ。Android 9以降のARM64・対応Adreno端末を想定し、Adreno 730以降または8xxが基準。Adreno 6xxは実験的で、Mali・Xclipse・PowerVR・Adreno 710は元OSSの非対応範囲。初期ランタイムだけで約3GBの空き容量が必要。Android 14以降はSteam起動前に開発者向けオプションの「子プロセスの制限を無効化」を有効にする。詳細はリポジトリのREADMEを参照。

## ゲーム中に試す操作

- 右上のAI、またはメニュー → AIアシスタントからチャットを開く。閉じると全画面へ戻る。チャット外のゲーム領域と外部パッドでプレイを続けられる。

## AIの接続

AIには別PCのClaude Agent SDKサーバー、APIキー、HTTPS接続先、接続用Bearerトークンが必要。APKにはAPIキーを入れていない。詳細は[AIサーバーの準備と地図登録](../tools/assistant/README.md)。コードは`tools/assistant/`にある。

AndroidのAI接続設定へHTTPS接続先とBearerトークンを入力する。トークンはアプリ内メモリのみで、アプリ終了後は再設定する。画面添付は質問ごとの明示許可後だけ。AIから画面参照が必要と返された場合も、許可するまで画像を取得しない。

元地図は対象ゲーム・地域・利用可能な画像URL・出典・ピクセル寸法をPC側の登録ツールで指定する。未登録ゲームの地図を捏造しない。回答カードの固定、移動、折り畳み、地図の地点別出典を試せる。
