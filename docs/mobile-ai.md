# DroidDeck AIアシスタント試用版

ゲーム中に右側のチャットでゲームについて質問できる試用版。対象ブランチは `ai-assistant`。

- 導入方法: [実機導入](mobile-ai-install.md)。AIサーバー設定: [AIサーバー](../tools/assistant/README.md)。
- アプリID: `com.droiddeck.launcher.mobileai`、表示名: `DroidDeck Mobile AI Dev`（`local.properties` で指定）。公式版と併存する。

## できること

AIは必要な場合に画面参照を要求し、利用者が許可してからゲームSurfaceを1枚取得して同じ質問を継続する。手動添付も残す。ゲームIDはSteamの地図登録と一致する形式にし、実行プログラムのパスはIDへ含めない。

通常は全画面で、必要時だけ右チャットを表示する。回答を移動・折畳み可能な小窓へ固定でき、チャット外のゲーム領域と外部パッドでプレイを続けられる。地図登録CLIでゲーム・地域・利用可能な元地図・出典・寸法を指定でき、地点ごとの出典をAndroid画面から開ける。

## 必要な設定と未確認事項

AIには別PCのAPIキー、HTTPS接続先とBearerトークンが必要。APKにAPIキーは含めず、Androidの接続トークンはメモリだけに保持する。対象ゲームの元地図は利用可能な素材を登録する。未登録時は架空の地図を作らない。一般DNS名の内部IP解決や画像リダイレクトまで統制する画像プロキシは含めない。

実ゲーム中のPixelCopy、物理マウス/キーボード、Claude実通信、地図位置精度は実機で未確認。

## 実機テストの手順（2026-11-09）

### APKを作る（WSL Ubuntu）

Windowsではランタイム準備が通らないため、WSLで`tools/build_local.sh`を使う。

- 必要なもの: docker.io（ユーザーをdockerグループへ）、`gh auth login`、openjdk-17、golang-go、build-essential・patch・file・jq・meson・ninja・pkg-config・zstd・unzip、Android SDK（`platform-tools`、`platforms;android-34`、`build-tools;34.0.0`と`35.0.0`、`ndk;27.3.13750724`、`cmake;3.22.1`）。
- リポジトリは`/mnt/c`ではなくWSL内（例: `~/dd-build`）にcloneし、`external/MaliBridge`をsubmodule initする。
- 環境変数: `ANDROID_HOME=~/Android/Sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 DROIDDECK_BUILD_VARIANT=debug DROIDDECK_GITHUB_REPOSITORY=Droid-Deck/DroidDeck DROIDDECK_SKIP_RUST=1`
- `local.properties`に`droiddeck.debugApplicationIdSuffix=.mobileai`と`droiddeck.debugAppName=DroidDeck Mobile AI Dev`を書くと公式版と共存する。Windowsの`debug.keystore`をWSLへコピーすると、既存の試用版に上書きできる。
- x86ではXboxパックのqemu上のテストが落ちる。ビルド用の複製の中だけ、`tools/xbox/build-local.sh`のdocker runに`-e CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_RUNNER=true`を足す（コミットしない）。
- Dockerがrootで作った出力でrmが失敗したら、ビルド用の複製と`~/.cache`の持ち主を戻す。
- 名前解決や配布元の504で落ちることがある。工程はキャッシュされるので再実行すればよい。

### 自分のスマホに入れる

USB接続が最も確実。ワイヤレスなら、Tailscaleをオンにしてワイヤレスデバッグで`adb pair`（初回）→`adb connect`。Wi‑Fiが切れるとワイヤレスデバッグは自動でオフになり、ポートも変わる。Steamの起動には開発者向けオプションの「子プロセスの制限を無効にする」が必要。

### Samsung Remote Test Lab（クラウドの実機）

- 端末一覧から選んで、RTLの案内からSamsungアカウントでログインする。Galaxy S25 Ultra（Snapdragon、Adreno）がある。15分で1クレジット。
- 同意文により、端末にアカウント情報やパスワードを入れてはいけない。Steamにはログインできない。
- Remote Debug Bridge: Webの左メニューからrdb.zipを入れ、`platform-tools`をPATHに通して`rdb.exe`を起動し、WebでConnectすると`adb -s localhost:<port>`で操作できる。端末の設定を変えるコマンドを送ると切断される。
- 開発者向けオプションがロックされていて、子プロセスの制限を外せない。Steamは起動できないが、デスクトップモードなら起動して、AIアシスタントの画面を確認できる。プロセスが増えるとAndroidに強制終了される（終了コード137）。
- 片付け: `adb uninstall com.droiddeck.launcher.mobileai`、`adb logcat -c`、RDBをCtrl+C。

### 確認のしかた

- 画面: `adb exec-out screencap -p > screen.png`
- クラッシュ: `adb logcat -d -b crash`
- アプリのエラー: `adb logcat -d --pid=<pid> *:E`
- ホーム右下の`LOCAL | <コミット> <ブランチ>`で、入れたAPKの版を確認できる。
