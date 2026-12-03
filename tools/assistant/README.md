# DroidDeck AIアシストPCサーバー

Claude Agent SDKをAndroidへ埋め込まず、PCのPythonから利用する小さいHTTPブリッジ。Steam操作・ファイル操作・ゲーム操作ツールは提供しない。実API/課金・外部サーバー公開・実ゲーム画像送信は未検証。SDK 0.2.170の実型によるオプション生成と同梱CLI 2.1.306の起動はAPI通信なしで検証済み。

## 起動

Python 3.10以上とSDKの実行環境が必要。APIキーを端末・APKへ入れない。

```powershell
python -m venv tools/assistant/.venv
tools/assistant/.venv/Scripts/python -m pip install -r tools/assistant/requirements.txt
# ANTHROPIC_API_KEY と DROIDDECK_ASSISTANT_TOKEN を運用環境で設定する。
# トークンは暗号学的乱数の十分な長さの値を使う。ファイル・ログ・履歴へ記録しない。
tools/assistant/.venv/Scripts/python tools/assistant/server.py
```

APIキーと16文字以上のBearerトークンを必須とし、未設定なら起動を拒否。127.0.0.1:8765だけで待ち受け、Androidから使う場合は自分で管理するHTTPSリバースプロキシを前に置く。HTTPのLAN公開やAndroidの平文通信許可は追加しない。プロキシ側でもリクエスト6MiB上限・レート制限を設定し、Authorization・本文をアクセスログへ残さない。

`DROIDDECK_SEARCH_DOMAINS` はカンマ区切りの検索/取得許可ドメイン。空なら検索ツール自体を無効化する。要求の `allow_search=true` も必要。WebSearchには許可ドメインを強制し、WebFetchはHTTPS・許可ドメイン・公開IPのみ認める。取得はSDKのWebFetchに委譲するため、SDKサービスによるリダイレクト先の検証は未確認。APIの利用先はドメイン制限とは別のAnthropic接続。

`DROIDDECK_MAX_BUDGET_USD` は1要求のSDK費用推定上限（既定0.25、最大5）。推定値のため厳密な課金上限ではない。最大6ターン、同時2要求、最大128件の冪等性記録。容量到達時503を返し、自動削除・自動再送はしない。再起動で記録・回答が消えるため、運用時は結果不明要求を無条件再送しない。

## AndroidとのAPI契約

全エンドポイントで `Authorization: Bearer <token>`、POSTで `Content-Type: application/json` が必要。単一利用者専用で、複数利用者・共有トークンによる会話分離には対応しない。

`POST /v1/chat` は最大120秒待機してJSONを返す。`POST /v1/requests` は即時202を返す。どちらも同じ処理とrequest_idを使う。

```json
{
  "request_id": "unique-request-id",
  "game_id": "steam:42",
  "conversation_id": "steam:42",
  "permission_epoch": 1,
  "question": "この素材はどこにある？",
  "allow_search": false,
  "history": [{"role":"user","content":"北の洞窟にいる"}],
  "screenshot": {
    "capture_id":"capture-1",
    "game_id":"steam:42",
    "permission_epoch":1,
    "mime_type":"image/png",
    "data_base64":"単発のPNG/JPEG画像のbase64",
    "captured_at":1792500000000,
    "width":1920,
    "height":1080
  }
}
```

`screenshot` は任意。Androidで許可を確認した質問だけに添付する。時刻はepochミリ秒、取得60秒以内・未来時刻不可。最大4096px/辺、8388608画素、画像4MiB。game_id/permission_epochを付けた場合は質問と一致必須。ブリッジは生画像を実行中メモリだけに持ち、完了後に破棄。CLIにはno-session-persistenceと一時CLAUDE_CONFIG_DIRを指定する。実SDKを使った残留ファイル検査は未確認。SDKやAPI事業者側の保存期間は別途利用条件を確認する。会話コンテキストはAndroidから最大20件のhistoryとして渡し、SDKの保存済み会話・PCの設定・MCPサーバーを再利用しない。

```json
{
  "request_id":"unique-request-id",
  "game_id":"steam:42",
  "conversation_id":"steam:42",
  "permission_epoch":1,
  "status":"completed",
  "answer":"北の洞窟の候補を確認して。",
  "sources":[{"title":"攻略の根拠","url":"https://example.org/guide"}]
}
```

statusは `running` / `awaiting_capture` / `completed` / `failed` / `cancelled`。failedには安全な `error` コードだけを付け、生のSDK例外・資格情報は返さない。`answer` はcompleted時だけ存在する。同期応答でrunningなら成功として表示せず照合する。

- `awaiting_capture` は `capture_reason` と同じrequest_id/game_id/permission_epochを返す。Androidは理由付き確認画面を出し、許可まで画像を取得しない。許可後 `POST /v1/requests/{request_id}/capture` に `{"screenshot":{...}}` を送り、同じ質問・履歴に単発画像を追加してSDKへ問い合わせる。これは2回目のSDK実行なので利用費用は最初の画像不要判定と別に発生する。1要求につき最大1回の添付。拒否・撤回・ゲーム変更は取消。画面付き要求から再び添付を求めることはできない。添付の同一JSONは再実行せず結果照合、異なる添付への差替えは409。通信切断時はGET照合し画像を自動再送しない。待機中は元の質問のみメモリ保持し、取消/完了後破棄する。
- `GET /v1/requests/{request_id}`: 同じ要求の結果照合。存在しなければ404。未知IDを先に取消した場合は取消記録を保持し、後から同IDの送信が届いても実行しない。切断時は自動再送しない。
- `POST /v1/requests/{request_id}/cancel` + `{}`: 新しいツール実行と結果反映を止める。発生済みの課金・外部処理停止は保証しない。遅い完了でcancelledがcompletedへ復活することはない。
- `POST /v1/conversations/{conversation_id}/context` + `{"game_id":"steam:42","permission_epoch":2}`: 画面参照撤回やゲーム変更時に更新し、古い実行中要求を取消。世代番号を逆行できない。Android側でも現在ゲーム/世代/要求IDを確認する。

同じrequest_idと同じ正規化JSONの再送は同じ要求を返し、再実行しない。同じIDで質問・画面・ゲーム・世代などを変えると409。サーバーの応答を受ける前に切断しても、同じIDでGET照合する。既存要求の明示的な再試行は新IDを作る。エラーは `{"error":"code"}`。入力不正400、未認証401、ID競合/旧文脈409、実行中上限429、記録上限503。

## 実地図へのピン

初期状態で地図カタログは空。画像生成や架空のマップを代用しない。対応ゲーム・地域が決まったら、利用権と情報源を確認した実地図だけを運用者がJSON登録し `--maps <path>` で指定する。

```json
{
  "real-map-id": {
    "game_id":"steam:42",
    "image_url":"https://publisher.example/maps/original.png",
    "source_url":"https://publisher.example/maps",
    "title":"地域と階層・ゲーム版を含む実地図名",
    "width":2048,
    "height":1024
  }
}
```

これらのURLは契約例で、実データではない。ゲームID・寸法・元画像と出典を運用者が確認する。モデルは登録map_idと正規化ピンだけを選び、画像URL/元寸法を変更できない。返却mapには `map_id,image_url,source_url,title,width,height,pins`。各pinは `x,y` が0..1、`label`、`kind` が `listed`(根拠に明記) / `candidate`(候補) / `estimated`(推定)、`source_url` が必須。経路の生成・ゲーム内へのピン登録・現在地の断定は行わない。証拠が足りなければmapを返さず確認質問にする。ソースの事実精度や位置照合は実ゲーム未検証。

## ローカル試験

```powershell
python -m unittest discover -s tools/assistant -v
```

標準ライブラリのみで動き、SDKはスタブに置換する。実API・画像送信・SDKインストールを行わず、認証・HTTP契約・冪等性・取消・古いゲーム/許可・画像上限・SDKツール権限・地図の元素材制約を検証する。

公式SDK参照: https://code.claude.com/docs/en/agent-sdk/python （2026-10-21確認）。SDK実型のオプション生成・応答受理と同梱CLIのversion起動を検証済み。実API/検索・HTTPSプロキシ・スマホ接続・位置精度は未確認。


## スマホから試す接続手順

1. PCで上記の仮想環境と依存を用意する。鍵をファイル・APKへ書かず、管理している実行環境に `ANTHROPIC_API_KEY` と `DROIDDECK_ASSISTANT_TOKEN` を設定する。端末のAI接続トークンはこのBearerトークンと同じ値。
2. `server.py` を起動し、既存のTLSリバースプロキシで `https://自分の管理ドメイン` から `http://127.0.0.1:8765` へ転送する。端末が信頼する認証局の証明書を使用し、Authorizationを上流へ転送する。POSTは6MiB、応答待ちは130秒以上に設定する。管理ドメイン・証明書・APIキーはこのリポジトリでは提供しない。LANのHTTP URLや自己署名証明書の検証無効化では接続できない。
3. スマホでゲームを起動 → メニュー → AIアシスト → 接続。HTTPSのルートURL（末尾 `/v1/chat` は不要）とBearerトークンを設定する。設定だけでは通信しない。アプリ終了後は再設定する。
4. 最初は画面添付OFF・Web検索OFFで質問する。AIが画面を必要と判断した場合、理由を確認して「取得して継続」を押す。許可すると現在のゲームSurfaceだけを1枚送る。「送信せず取消」なら画像を取得しない。手動「この質問にゲーム画面1枚を添付」も使える。
5. Web検索はPCの `DROIDDECK_SEARCH_DOMAINS` とAndroidの検索チェックを両方設定して利用する。回答固定/地図表示は受信した回答のボタンから開く。

## 元地図の登録

AndroidのAI接続画面にも登録手順への案内がある。対象ゲームIDはSteamなら `steam:アプリID`。公開されているだけでは利用許可とは限らないため、元地図の利用権・AIへURLを渡すこと・地域/階層/ゲーム版・正しいピクセル寸法を確認する。次の例はURLをダウンロードせず、ローカルの指定カタログに1件登録する。同じmap-idへの上書きは拒否する。

```powershell
python tools/assistant/register_map.py --catalog C:/project/DroidDeck/maps.json --map-id north-v1 --game-id steam:42 --region "北部・地上・版1" --title "北部地図" --image-url https://publisher.example/maps/north.png --source-url https://publisher.example/maps --width 2048 --height 1024 --rights-confirmed
python tools/assistant/server.py --maps C:/project/DroidDeck/maps.json
```

例のURL・アプリIDは説明用で実地図ではない。未登録ゲームでは地図を捏造せず元地図の用意を依頼する。ゲーム全体が同じでも地域別にmap-idを分ける。登録時の元画像寸法とAndroid表示時の縦横比を合わせて、正規化座標のピンが同じ地点を示す。ピンの根拠となる場所情報は検索結果などの出典が別途必要。

## SDKを実通信なしで確認

```powershell
tools/assistant/.venv/Scripts/python tools/assistant/check_sdk.py
```

本物のSDKをimportして実際の型でオプション/応答を生成し、同梱Claude CLIを `--version` で起動する。通信クライアントだけをオフライン実装へ差し替え、APIキー取得・会話送信・実画像送信はしない。標準ライブラリの単体試験は `python -m unittest discover -s tools/assistant -v`。
