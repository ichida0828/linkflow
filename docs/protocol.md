# LinkFlow 共通通信プロトコル仕様（Phase 1 / v1）

PC（Windows / Electron）とスマホ（Android / Kotlin）間で厳密に一致させる通信契約です。

## 1. ポート・役割

| 役割 | プロトコル | ポート | バインド |
|---|---|---|---|
| PC 側サーバー | HTTPS + WSS | `51820` | `0.0.0.0` |
| Android 側サーバー | HTTPS | `51821`（Git 版）／`51822`（公開版） | `0.0.0.0` |

## 2. TLS・証明書ピンニング・認証

- 双方とも初回起動時に自己署名 X.509 証明書（RSA-2048）を生成し、DER バイト列の SHA-256 を **コロンなし小文字64桁 hex** とした値を `certFingerprint` として保持する。
- TLS 接続時はホスト名検証の代わりに **相手証明書の SHA-256 フィンガープリント完全一致（証明書ピンニング）** を行う（LAN IP / テザリング IP が変化しても安全に接続するため）。
- `/api/health` と `/api/pair` を除く全 HTTP エンドポイントおよび `/ws` 接続では `Authorization: Bearer <authToken>` ヘッダが必須。トークン不一致または欠落時は `401 Unauthorized`（JSON: `{"error":"unauthorized"}`）を返す。

## 3. QR ペアリング仕様

PC が生成し、Android が読み取る（または文字列貼り付けで入力する）ペアリング URI 形式：

`linkflow://pair?data=<base64url>`

`<base64url>` は UTF-8 JSON をパディングなし Base64URL エンコードした文字列：

```json
{
  "v": 1,
  "pcId": "<uuid>",
  "pcName": "<hostname>",
  "hosts": ["192.168.x.x"],
  "port": 51820,
  "pairToken": "<32byte hex, 5分有効・1回限り>",
  "certFingerprint": "<64hex>",
  "relayUrl": "https://linkflow-relay.example.workers.dev",
  "relayPair": true
}
```
※ `relayUrl` は任意。PC 側に中継サーバー URL が設定されている場合に含まれ、Android は読み取り時に自動保存する。
※ `relayPair` は任意。PC が中継でペアリングの待機をしているときだけ `true`（下の「中継でのペアリング」）。

### ペアリング実行手順
1. Android は `hosts` の各候補に対し `POST https://<host>:51820/api/pair` を試行する（TLS は `certFingerprint` と完全一致検証）。
2. リクエストボディ（JSON）：
   ```json
   {
     "pairToken": "<32byte hex>",
     "deviceId": "<android-uuid>",
     "deviceName": "<例: Android Smartphone>",
     "androidPort": 51821,
     "androidCertFingerprint": "<64hex>"
   }
   ```
3. PC は `pairToken`（5分以内かつ未使用）を検証し、成功時に 256bit（64hex）の `authToken` を発行して双方が永続保存する。
4. レスポンス（`200 OK`, JSON）：
   ```json
   {
     "authToken": "<64hex>",
     "pcId": "<uuid>",
     "pcName": "<hostname>"
   }
   ```
   ※ 旧バージョンとの後方互換のため、`tailscaleIp` / `pcTailscaleIp` フィールドが含まれていても双方は無視できる。
5. `pairToken` 不正・期限切れ・使用済みの場合は `401 Unauthorized` を返す。

### 中継でのペアリング（同じ Wi-Fi でないとき）
最初の 1 回も、PC とスマホが同じ Wi-Fi でなくてよい。QR の `pairToken` を、10 章の `authToken` の代わりに信頼の起点として使う。
1. PC は QR を作るとき、中継が使える設定なら、`pairToken` から 10.1 と同じ導出で `roomId` / `authProof` / 鍵を作り、`/ws?room=<roomId>&role=pc&purpose=pair` で待機する（QR に `relayPair: true` を入れる）。待機は、新しい QR を作った・`pairToken` が消費された・期限が切れた・アプリを終了したときに閉じる。
2. Android はまず `hosts` へ直接 `POST /api/pair` を試す（`relayPair` があるときは接続待ちを短くする）。全部届かず、`relayPair: true` かつ `relayUrl` があれば、同じ導出で `role=android&purpose=pair` の部屋に入る。
3. 10.3 の E2E ハンドシェイクのあと、10.4 の HTTP トンネルで同じ `POST /api/pair` を送る。PC は自分の HTTPS サーバーで受けるので、検証・台数制限・応答は直接のときと同じ。トンネル経由のときは相手の IP が 127.0.0.1 になるため、`lastLanIp` は保存しない。
4. PC が対応していれば（QR の `pairProof: 1`）、Android は要求に使い捨ての P-256 公開鍵 `pairKey`（SPKI の base64）を足し、PC は次の返事を返す。Android は、確かめられない返事では登録しない。
   ```json
   { "proof": { "payload": "<JSON 文字列>", "cert": "<証明書 DER の base64>", "signature": "<base64>" } }
   ```
   - `payload` の中身: `{"v":1,"pcId","pcName","key":"<PC の使い捨て公開鍵>","sealedToken":"<base64(IV 12B || 暗号文 || タグ 16B)>"}`
   - 署名: PC の証明書の秘密鍵で、RSA PKCS#1 v1.5 + SHA-256。対象は `"linkflow-pair-proof-v1\n" + hex(SHA-256(要求の本文)) + "\n" + payload`
   - `sealedToken` は `authToken` の AES-256-GCM。鍵は `HKDF-SHA256(ikm = ECDH の共有値, salt = SHA-256(要求の本文), info = "linkflow-pair-seal-v1", 32)`
   - Android は、`cert` の SHA-256 が QR の `certFingerprint` と同じこと、署名が正しいことを確かめてから `payload` を読む
5. 直接・中継のどちらでも、返事の `pcId` が QR と違えば登録しない。
6. 成功したら、発行された `authToken` で通常の接続（同じ Wi-Fi・テザリング・中継）に移り、ペアリング用の部屋は閉じる。

QR（または文字のコード）を持つ人だけが登録でき、`pairToken` は 5 分・1 回限り。4 の署名で、直接のときの証明書の確認と同じく、QR を出した PC 本人からの返事だと確かめる。QR に `pairProof` がない 3.5.0 以前の PC とは、署名なしで今までどおりペアリングする。中継には `pairToken` そのものを送らない。中継を使わない設定の PC、`relayPair` を知らない古い PC では、今までどおり同じ Wi-Fi が必要。

## 4. 3段階自動接続フロー（対称接続）

1. **LAN（同一Wi-Fi）**:
   - PC が mDNS（`_linkflow._tcp`, ポート `51820`）で広告（TXT レコードに `pcId`, `v=1`）。
   - Android が `NsdManager` で発見し、`wss://<pcIp>:51820/ws` へ接続。
2. **テザリング直結（ギガ消費 0）**:
   - PC が Wi-Fi インターフェースのデフォルトゲートウェイ IP（スマホ側ルーター IP）を自動検出する。
   - PC が `POST https://<gatewayIp>:51821/api/knock` へ自身の到達可能アドレスを通知。
   - Android は受信後即座に `wss://<pcIp>:51820/ws` へ接続する（PC からも `:51821` へ直接送信・写真取得が可能）。
3. **クラウド自動中継（E2E 暗号化・別回線・公衆 Wi-Fi）**:
   - LAN / テザリングで直接到達できない場合かつ双方で「外出先の自動接続（クラウド中継）」が ON ＆ `relayUrl` が設定されている場合のみ、Cloudflare Workers + Durable Objects 等の中継サーバーへ WebSocket 接続して通信を橋渡しする（第 10 節参照）。
   - LAN / テザリングに直結できた場合（自宅 Wi-Fi 復帰・ノック・mDNS 発見＋`/api/health` 疎通確認）は **即座にクラウド中継を切断して直結へ昇格** し、中継サーバーの負荷と通信量をゼロにする。
   - 中継・P2P の間も、Android は Wi-Fi などにつながっていれば間隔を空けながら LAN を試し直す。ファイルの送受信中は、終わるのを待ってから切り替える。

## 5. REST エンドポイント一覧

### `GET /api/health`（PC・Android 共通 / 無認証）
- レスポンス `200 OK`:
  ```json
  {
    "service": "linkflow",
    "role": "pc",
    "deviceId": "<uuid>",
    "deviceName": "<name>",
    "protocolVersion": 1
  }
  ```
  ※ `role` は `"pc"` または `"android"`。

### `POST /api/pair`（PC のみ / `pairToken` 認証）
- 第3節のとおり。

### `POST /api/knock`（Android のみ / `Bearer` 認証必須）
- リクエストボディ:
  ```json
  {
    "pcHosts": ["192.168.1.10"],
    "pcPort": 51820
  }
  ```
- Android はリクエスト元のリモート IP も候補に加えて WebSocket 接続を試行する。
- レスポンス `200 OK`: `{ "ok": true, "androidPort": 51821 }`

### `POST /api/upload`（PC・Android 双方 / `Bearer` 認証必須）
- リクエストボディ: ファイルの生バイナリストリーム（`application/octet-stream` 等）
- 必須／推奨ヘッダ:
  - `X-Transfer-Id`: 転送識別子（UUID 等）
  - `X-File-Name`: UTF-8 ファイル名を URL エンコード（`encodeURIComponent` / `URLEncoder`）した文字列
  - `X-Mime-Type`: MIME タイプ（例 `image/jpeg`, `application/vnd.android.package-archive`, `application/octet-stream`）
  - `X-Transfer-Kind`: `"photo"` | `"file"` | `"apk"`
  - `X-File-Size`: バイト数（整数文字列）
- レスポンス `200 OK`:
  ```json
  {
    "ok": true,
    "transferId": "<id>",
    "savedPath": "<保存先パスまたはURI>"
  }
  ```

### `POST /api/open-url`（PC・Android 双方 / `Bearer` 認証必須）
- リクエストボディ: `{ "url": "https://example.com" }`
- `http://` または `https://` スキームのみ許可（それ以外は `400 Bad Request`）。
- レスポンス `200 OK`: `{ "ok": true, "url": "https://example.com" }`

### `GET /api/photos/recent?limit=24`（Android のみ / `Bearer` 認証必須）
- レスポンス `200 OK`:
  ```json
  {
    "isMetered": false,
    "items": [
      {
        "id": "12345",
        "name": "DSC_0001.jpg",
        "mimeType": "image/jpeg",
        "size": 4521000,
        "takenAt": 1733000000000,
        "width": 4000,
        "height": 3000
      }
    ]
  }
  ```

### `GET /api/photos/:id/thumb`（Android のみ / `Bearer` 認証必須）
- 長辺最大 `320px` の JPEG サムネイル（`Content-Type: image/jpeg`）を返す。存在しない場合は `404`。

### `GET /api/photos/:id/full`（Android のみ / `Bearer` 認証必須）
- 原本バイナリを元の MIME タイプ（例 `image/jpeg`）で返す。存在しない場合は `404`。

## 6. WebSocket イベント（`wss://<pc>:51820/ws`）

接続ヘッダに `Authorization: Bearer <authToken>` 必須。メッセージはすべて UTF-8 JSON テキストフレーム。

- **`hello`（Android → PC 接続直後）**:
  ```json
  {
    "type": "hello",
    "deviceId": "<uuid>",
    "deviceName": "<name>",
    "transport": "lan",
    "isMetered": false,
    "androidPort": 51821
  }
  ```
  ※ `transport` は `"lan"` | `"tethering"` | `"relay"`。
  ※ `lanIps`（省略可、文字列の配列）: 中継・P2P でつながっている間だけ、Android が Wi-Fi などの今の IPv4 を入れる（`network_status` も同じ）。PC は自分と同じサブネットの IP があれば、それを端末の LAN IP として覚え直し、すぐ `/api/knock` を送って直結へ戻す。中継サーバーには E2E 暗号化されて見えない。
- **`network_status`（Android → PC ネットワーク変化時）**:
  ```json
  {
    "type": "network_status",
    "transport": "relay",
    "isMetered": true
  }
  ```
- **`photo_added`（Android → PC 新規撮影・スクショ検知時）**:
  ```json
  {
    "type": "photo_added",
    "item": {
      "id": "12346",
      "name": "Screenshot_20261201.png",
      "mimeType": "image/png",
      "size": 980123,
      "takenAt": 1733000010000,
      "width": 1080,
      "height": 2340
    }
  }
  ```
- **`open_url`（双方向）**:
  ```json
  {
    "type": "open_url",
    "url": "https://example.com"
  }
  ```
- **`ping` / `pong`（キープアライブ）**:
  ```json
  { "type": "ping", "ts": 1733000000000, "nextPingInMs": 15000 }
  ```
  - `nextPingInMs`（省略可・スマートフォン → PC）: 何も通信がなければ、次の ping をこの時間後に送るという予告。
  - PC は、予告から 3 秒過ぎても何も届かないとき（予告がなければ 30 秒）に ping を送り、5 秒（予告がない・長いときは 10 秒）以内に何も届かなければ直結を切って中継へ移る。
  ```json
  { "type": "pong", "ts": 1733000000000 }
  ```

---

## 7. Phase 2 拡張仕様（ユニバーサルクリップボード・通知・リモコン・ステータス）

Phase 1（v1）と完全後方互換を保ったまま、以下の REST エンドポイントおよび WebSocket イベントを追加する。すべての保護エンドポイントは Phase 1 同様 `Authorization: Bearer <authToken>` 必須（不正時は `401 Unauthorized`）。

### 7.1 ユニバーサルクリップボード（双方向・ループ防止付き）

- ループ防止のため、すべてのクリップボード同期メッセージに `origin`（`"pc"` または `"android"`）と `hash`（コンテンツの SHA-256 小文字64桁 hex）を付与する。受信側は「直前に相手から適用した `hash` と一致する変化」を 3 秒間無視する。
- **WebSocket `clipboard_sync`（双方向・テキスト用）**:
  ```json
  {
    "type": "clipboard_sync",
    "kind": "text",
    "text": "同期するテキスト（UTF-8 最大 256KB）",
    "hash": "<64hex>",
    "origin": "pc",
    "ts": 1733000000000
  }
  ```
  ※ テキストの SHA-256 は `UTF-8` バイト列から算出する。
- **REST `POST /api/clipboard`（PC `:51820`・Android `:51821` 双方 / `Bearer` 認証必須）**:
  - **テキスト送信時（`Content-Type: application/json`）**:
    ```json
    {
      "kind": "text",
      "text": "同期するテキスト",
      "hash": "<64hex>",
      "origin": "pc"
    }
    ```
  - **画像送信時（`Content-Type: image/png`、生 PNG バイナリ最大 8MB）**:
    - ヘッダ `X-Clipboard-Hash: <64hex>`（省略時は受信側が PNG バイト列の SHA-256 を算出）
    - ヘッダ `X-Clipboard-Origin: pc` | `android`
  - **レスポンス `200 OK`**:
    ```json
    { "ok": true, "hash": "<64hex>" }
    ```

### 7.2 通知ミラーリング・認証コード（OTP）自動抽出・簡易返信

- **WebSocket `notification_posted`（Android → PC）**:
  ```json
  {
    "type": "notification_posted",
    "key": "<sbn.key>",
    "packageName": "jp.naver.line.android",
    "appName": "LINE",
    "title": "送信者名",
    "text": "メッセージ本文",
    "otpCode": "123456",
    "canReply": true,
    "postedAt": 1733000000000
  }
  ```
  ※ `otpCode` は認証コード未検出時 `null`。
- **WebSocket `notification_removed`（Android → PC）**:
  ```json
  {
    "type": "notification_removed",
    "key": "<sbn.key>"
  }
  ```
- **WebSocket `notification_reply`（PC → Android）** ＆ **REST フォールバック `POST /api/notifications/reply`（Android `:51821` / `Bearer` 認証必須）**:
  - WebSocket メッセージ:
    ```json
    {
      "type": "notification_reply",
      "key": "<sbn.key>",
      "text": "了解！"
    }
    ```
  - REST `POST /api/notifications/reply`:
    - リクエスト JSON: `{ "key": "<sbn.key>", "text": "了解！" }`
    - レスポンス `200 OK`: `{ "ok": true }`（返信対象が見つからない・送信失敗時は `404` または `400`）

### 7.3 スマホ → PC リモコン

- **WebSocket `remote_input`（Android → PC）** ＆ **REST フォールバック `POST /api/remote-input`（PC `:51820` / `Bearer` 認証必須）**:
  - リクエスト JSON / WS ペイロード（`type` は `"remote_input"`、REST 時は `type` 省略可）：
    - マウス相対移動: `{ "type": "remote_input", "action": "mouse_move", "dx": 12, "dy": -8 }`
    - クリック: `{ "type": "remote_input", "action": "mouse_click", "button": "left" | "right" | "middle", "doubleClick": false }`
    - スクロール: `{ "type": "remote_input", "action": "mouse_scroll", "dx": 0, "dy": -120 }`
    - テキスト入力（日本語・Unicode 可）: `{ "type": "remote_input", "action": "text_input", "text": "こんにちは" }`
    - 特殊キー: `{ "type": "remote_input", "action": "key_press", "key": "enter" | "backspace" | "tab" | "escape" | "up" | "down" | "left" | "right" | "space" | "copy" | "paste" | "undo" | "select_all" | "alt_tab" | "win_d" }`
    - メディア／音量: `{ "type": "remote_input", "action": "media", "command": "play_pause" | "next" | "prev" | "vol_up" | "vol_down" | "vol_mute" }`
    - 電源: `{ "type": "remote_input", "action": "power", "command": "lock" | "sleep" }`
    - 発表モードのレーザーポインター（PC は選んだ画面に透明な重ね窓を出して赤い点を描く。本物のマウスカーソルは動かさない）:
      - 表示開始: `{ "type": "remote_input", "action": "laser_start", "display": "external" | "primary" }`（`external` は外部ディスプレイ（プライマリ以外で面積最大）、なければプライマリ。点は画面中央から始まる。表示中に別の `display` で再度送ると、その画面の中央へ移る）
      - 移動: `{ "type": "remote_input", "action": "laser_move", "dx": 0.012, "dy": -0.004 }`（画面の幅・高さに対する割合の移動量。有限数で -1〜1 のみ有効、範囲外は `400`。点の位置は 0〜1 に収める）
      - 消す: `{ "type": "remote_input", "action": "laser_stop" }`（点をフェードアウトし、約 3 秒後に重ね窓を hide する）
      - スライドの送り・戻しは、既存の `key_press` の `right` / `left` を使う。
  - REST レスポンス `200 OK`: `{ "ok": true }`（不正 action や無効化中 `power` は `400` / `403`）

### 7.4 ステータス連携（電池残量・スマホを探す）

- **WebSocket `device_status`（Android → PC）**:
  ```json
  {
    "type": "device_status",
    "batteryLevel": 78,
    "isCharging": true,
    "ts": 1733000000000
  }
  ```
- **WebSocket `presentation_state`（Android → PC）**: 発表モードの開始・終了。発表中、PC は LinkFlow の通知（ポップアップ）を出さない。通知の一覧への追加や認証コードの自動コピーは続ける。
  ```json
  {
    "type": "presentation_state",
    "active": true
  }
  ```
  - スマホは発表の画面を開いている間（別のアプリの上のボタンで操作している間も含む）、開始時・再接続時・1 分ごとに `active: true` を、終わったら `active: false` を送る。
  - PC は最後の `active: true` から 3 分で発表が終わったとみなす（切断やアプリの終了で `false` が届かなくても通知が戻る）。
- **WebSocket `find_phone`（PC → Android）** ＆ **REST フォールバック `POST /api/find-phone`（Android `:51821` / `Bearer` 認証必須）**:
  - WebSocket メッセージ:
    ```json
    {
      "type": "find_phone",
      "action": "start"
    }
    ```
    ※ `action` は `"start"` または `"stop"`。
  - REST `POST /api/find-phone`:
    - リクエスト JSON: `{ "action": "start" | "stop" }`
    - レスポンス `200 OK`: `{ "ok": true, "active": true | false }`

---

## 8. Phase 3 拡張仕様（双方向リモート画面操作）

Phase 1・2 と完全後方互換を保ったまま、ADB 不要の双方向画面ミラーリング＆操作（＋ PC 側の `scrcpy` 連携）を追加する。すべての保護エンドポイント・WS エンドポイントは `Authorization: Bearer <authToken>` 必須。

### 8.1 バイナリ映像フレーム共通フォーマット

`/ws/phone-screen` および `/ws/pc-screen` で流すバイナリ WebSocket フレームは以下の固定 8 バイトヘッダ＋JPEG バイト列とする：

- `[0..3]`: `width`（符号なし 32bit 整数・Big Endian）
- `[4..7]`: `height`（符号なし 32bit 整数・Big Endian）
- `[8..]`: JPEG エンコード済みフレームデータ

### 8.2 PC → スマホ画面操作（ワイヤレス ADB / `scrcpy` 一本化）

金融・決済系アプリとの完全両立のため、Android 側ユーザー補助サービスおよび旧 `MediaProjection` 経路は廃止し、PC 側からワイヤレス ADB + `scrcpy`（60fps ミラーリングおよび Headless UHID）で直接制御する構成に統一している。

※ Android API 上の後方互換メッセージ定義（`phone_screen_control`, `phone_control` 等）はプロトコルパーサには残置されているが、実運用では使用しない。

### 8.3 スマホ → PC 画面ミラーリング＆タッチ操作

- **映像配信 WS `wss://<pc>:51820/ws/pc-screen`（PC → Android、Bearer 認証必須）**:
  - Android が接続している間のみ PC 側が第 8.1 節のバイナリ JPEG フレームを配信する（接続数 0 のときはキャプチャを完全停止）。
  - 接続直後に Android から `{ "type": "pc_screen_quality", "quality": "normal" | "low" }` の JSON テキストフレームを送って画質切替できる。
- **REST 単発取得フォールバック `GET /api/screen/pc/frame?quality=normal|low`（PC `:51820` / Bearer 認証必須）**:
  - レスポンス `200 OK`: `Content-Type: image/jpeg`、ヘッダ `X-Screen-Width`, `X-Screen-Height`。
- **`remote_input` 拡張（正規化絶対座標 `0.0..1.0`）**:
  - 絶対位置移動: `{ "type": "remote_input", "action": "mouse_abs_move", "xRatio": 0.5, "yRatio": 0.5 }`
  - 絶対位置クリック: `{ "type": "remote_input", "action": "mouse_abs_click", "xRatio": 0.5, "yRatio": 0.5, "button": "left" | "right", "doubleClick": false }`
  - ドラッグ: `{ "type": "remote_input", "action": "mouse_drag", "startXRatio": 0.2, "startYRatio": 0.2, "endXRatio": 0.6, "endYRatio": 0.6 }`

---

## 9. Phase 4 拡張仕様（シームレスカーソル・書類スキャナ）

Phase 1〜3 と完全後方互換を保ったまま、PC マウス・キーボードのシームレスカーソル連携および PC からのスマートフォン書類スキャン撮影連携を追加する。すべての保護エンドポイント・WS エンドポイントは `Authorization: Bearer <authToken>` 必須。

### 9.1 真の画面端シームレスカーソル（Headless `scrcpy-server` UHID + Win32 Hook）

- ユーザー補助サービスおよび `scrcpy.exe` の SDL ウィンドウ（左 Alt 切替）を使わず、PC 側から ADB 経由でヘッドレス `scrcpy-server` 5.0.1 に TCP (`adb forward localabstract:scrcpy_<scid8>`) 接続し、以下のバイナリ制御パケットで仮想 HID マウス（5ボタン + 相対 X/Y + 垂直/水平ホイール）および仮想 HID キーボードを直接駆動する：
  - `TYPE_UHID_CREATE (12)`: `[u8 12][u16be id][u16be vendorId][u16be productId][u8 nameLen][utf8 name][u16be descLen][bytes reportDesc]`
  - `TYPE_UHID_INPUT (13)`: `[u8 13][u16be id][u16be reportLen][bytes report]`
  - `TYPE_UHID_DESTROY (14)`: `[u8 14][u16be id]`
- PC 側は Windows 低レベルフック (`WH_MOUSE_LL` / `WH_KEYBOARD_LL`) により設定側の画面端（右端／左端）通過を検知して即座にスマートフォンへ進入し、スマートフォンの反対側の端へ戻すと同じ高さ比率で PC 画面へ自動復帰する（`Esc` または `Ctrl+Alt+Right` による即座のフェイルセーフ復帰付き）。

### 9.2 スマートフォンカメラ書類スキャン

- **撮影リクエスト WS `camera_scan_request`（PC → Android）** ＋ **REST フォールバック `POST /api/camera/scan`（Android `:51821` / Bearer 認証）**:
  ```json
  {
    "type": "camera_scan_request",
    "requestId": "<uuid>",
    "mode": "photo"
  }
  ```
  ※ `mode` は `"photo"` | `"document_bw"` | `"document_pdf"`。REST 時は `type` 省略可、レスポンス `200 OK`: `{ "ok": true, "requestId": "<uuid>" }`。
- **撮影後アップロード（Android → PC）**:
  - 既存の `POST /api/upload`（`kind=photo` または `kind=file`、`X-File-Name`, `X-Transfer-Kind` 等）を再利用し、任意ヘッダ `X-Scan-Request-Id: <requestId>` を付与して PC 側がスキャン要求の完了と紐付けられるようにする。

---

## 10. Tailscale なしモデル拡張仕様（E2E 暗号化クラウド自動中継・フェーズ 1）

外部 VPN アプリ（Tailscale 等）をインストール・常駐させずに外出先接続を実現するための仕様。ペアリング時に共有した 256-bit `authToken`（64桁小文字 hex = 32 バイト）のみを信頼の起点とする。

### 10.1 ゼロ知識鍵導出（`authToken` は中継へ一切送信しない）
- `roomId`（64桁小文字 hex）= `HMAC-SHA256(key = authTokenBytes, data = UTF8("linkflow-relay-room-v1"))`
- `authProof`（64桁小文字 hex）= `HMAC-SHA256(key = authTokenBytes, data = UTF8("linkflow-relay-auth-v1"))`
- `helloMacKey`（32 bytes）= `HKDF-SHA256(ikm = authTokenBytes, salt = 空, info = UTF8("linkflow-relay-hello-v2"), len = 32)`
- `baseKey`（32 bytes）= `HKDF-SHA256(ikm = authTokenBytes, salt = 空, info = UTF8("linkflow-relay-base-v2"), len = 32)`
- 実際のデータ暗号化鍵は `baseKey` から接続ごとに導出するセッション鍵（10.3 参照）。v1 の固定鍵 `e2eKey` は廃止した。`roomId` / `authProof` の導出は v1 から不変（中継サーバーは変更不要）。

### 10.2 中継サーバー WebSocket エンドポイント（`linkflow/relay/`）
- `GET /health`: `200 OK` JSON `{"ok":true,"service":"linkflow-relay","version":1}`（PC 側の接続診断で使用）
- `GET /ws?room=<roomId>&role=pc|android[&purpose=pair]`
  - `purpose=pair` はペアリング用の部屋（3 章「中継でのペアリング」）。通常の部屋とは別の Durable Object になり、利用資格を問わない代わりに、最初の接続から 6 分で全員を閉じ（それ以降は `410`）、1 接続あたり合計 256 KiB を超えたら `1008` で切る。`pair` 以外の値は `400`。
  - ヘッダ `Authorization: Bearer <authProof>` 必須（クエリには含めない）。`roomId`・`authProof` は `^[0-9a-f]{64}$` 検証。
  - ルーム乗っ取り防止: Durable Object (`RelayRoom`) が初回接続の `authProof` の SHA-256 ハッシュを保持し、ルームがアクティブな間に異なる `authProof` で接続しようとした場合は `403 Forbidden` を返す（全クライアント切断で解放）。同一 `role` の新規接続時は旧ソケットを `1000` (`replaced`) で閉じる。
  - 無料枠節約（WebSocket Hibernation API）: `setWebSocketAutoResponse('ping', 'pong')` により 30 秒ごとの `'ping'` に対し Durable Object を起床させず `'pong'` を返却する。
  - 在室通知（テキスト JSON）: `{"relay":"status","peerOnline":true|false}`
  - バイナリ中継: 受信バイナリ（上限 2 MiB、超過は `1009` 切断）を相手 `role` へ無改変転送。

### 10.3 E2E プロトコル v2（HELLO ハンドシェイク + 方向別セッション鍵 + AES-256-GCM）

v1 は全接続・両方向で同一の静的鍵を使っていたため、(1) 何度も再接続すると nonce が衝突しうる、(2) 悪意ある中継が過去のセッションをまるごと再生できる、という弱点があった。v2 では接続ごとに鍵を変え、方向ごとに鍵を分ける。**v1 とは互換性がない**（Android 1.0.3 以降と PC の同時更新が必要。版 `0x01` のパケットは拒否する）。

**セッション鍵**: 各側は中継 WebSocket を開くたび、またセッションを破棄するたびに、32 バイトの乱数 `localNonce` を生成する。両者の nonce が揃ったら、`salt = N_pc || N_android`（64 バイト、常に PC の nonce が先）として次を導出する。
- `kPcToAndroid = HKDF-SHA256(ikm = baseKey, salt, info = UTF8("linkflow-relay-pc-to-android-v2"), 32)`
- `kAndroidToPc = HKDF-SHA256(ikm = baseKey, salt, info = UTF8("linkflow-relay-android-to-pc-v2"), 32)`
- 各側は送信に自分向きの鍵、受信に相手向きの鍵を使う。

**HELLO パケット**（バイナリ WS フレーム、99 バイト）: `[0x02][0xF0][role: 0x00=pc / 0x01=android][myNonce 32B][seenPeerNonce 32B（未知なら全 0）][HMAC-SHA256(helloMacKey, 先頭 67 バイト) 32B]`。MAC は定数時間比較で検証し、MAC 不正・role 不正（相手の role でない）・長さ不正は無視する。

**ハンドシェイク規則**（ループしない）:
1. 中継から `peerOnline: true` を受けたら `HELLO(myNonce, seen = 把握済みの相手 nonce または 0)` を送る。
2. 有効な相手 HELLO(peerN, seenMine) を受けたら、次の順に判断する。
   - 今の相手ではなく、同じ `myNonce` のまま一度使った peerN なら無視する（前の鍵に戻さない）。
   - `seenMine != myNonce` なら、鍵は作らずに `HELLO(myNonce, peerN)` を返信して、返事を求める。
   - `seenMine == myNonce` で peerN が今の相手と同じなら、何もしない。
   - `seenMine == myNonce` で peerN が新しければ、保存してセッション鍵を導出し、送受信カウンタを両方リセットする。peerN を `seen` に入れた HELLO をまだ送っていなければ、1 回だけ返信する。
3. 中継から `peerOnline: false` を受けた、または自分の WS が閉じたら、相手 nonce とセッション鍵を破棄し、`myNonce` も作り直す。在室通知は中継が作るもので、認証されていないため。
4. セッション確立前はデータを送らず、「接続済み」とも扱わない。

HELLO には時刻がなく、録画して送り直せる。`seen` で「今の `myNonce` への返事」だと確かめてから鍵を作ることで、同じ鍵とカウンタの組が二度できないようにしている。パケットの形は 3.5.0 までと同じで、`seen` を確かめない 3.5.0 以前の版ともつながるが、この保護が両方向に効くのは両端が新しい版のとき。

**DATA パケット**: `[0x02][direction: 0x00=PC→Android / 0x01=Android→PC][12B nonce = 4B のゼロ + 8B Big-Endian counter（1 から）][AES-256-GCM 暗号文][16B 認証タグ]`、AAD = 先頭 2 バイト。受信側は方向が相手側であること、counter が現セッションの最後に受理した値より大きいことを要求し、GCM 認証に成功したときだけ counter を更新する。旧セッションのパケットは鍵が異なるため認証に失敗して捨てられる。

### 10.4 復号後の内部多重化フレーム（`[1B frameType][payload...]`）
- `0x01` (`WS_JSON`): 既存のメイン WebSocket メッセージ（UTF-8 JSON）
- `0x02` (`PC_SCREEN_CTRL`): Android → PC `{"action":"start"|"stop"|"quality","quality":"low"|"normal"}`
- `0x03` (`PC_SCREEN_FRAME`): PC → Android `[u32be width][u32be height][JPEG]`（中継時は常に `low` 画質・最大 4fps = 250ms スロットル）
- `0x10`〜`0x16` (`HTTP_REQ_START` / `CHUNK` / `END`, `HTTP_RES_START` / `CHUNK` / `END`, `HTTP_ERR`): 双方向 HTTP トンネル（チャンク最大 512 KiB）。受信側は自身のローカル HTTPS サーバー（`127.0.0.1`）へ自己署名 `certFingerprint` ピンニング付きでループバック転送する。
- 中継中のリモコン `mouse_move`（Android → PC）は 40ms 窓で `dx`/`dy` を合算して送信し、メッセージ数を削減する。
- 発表モードの `laser_move`（Android → PC）は、直結と P2P では約 10ms ごとに送る。中継中は 16ms 窓で `dx`/`dy` を合算して送信する（実際には約 20ms ごと）。PC は届いた位置へ、画面の描き替えごとに補間しながら点を動かす。
- **β 版機能（ADB / `scrcpy` 依存）**: 同一 Wi-Fi / テザリング / USB 接続時のみ利用可能（クラウド中継経由では対象外）。

## 11. 版の分け方（Git 版・公開版）

| | Git 版 | 公開版（スマホは Google Play、PC は GitHub Pages のページ） |
|---|---|---|
| スマホのパッケージ名 | `app.linkflow.android`（今までどおり） | `app.linkflow` |
| スマホのアプリ名 | `LinkFlow（Git）` | `LinkFlow` |
| スマホの受け口のポート | `51821`（今までどおり） | `51822` |
| β 版の機能（ADB / `scrcpy` が要る機能） | あり | なし |
| 定期購入（Play Billing） | なし（無料コードだけ） | あり |
| アプリの更新 | GitHub の最新のリリースから。スマホは同じ署名・大きい `versionCode`・SHA-256 の一致、PC は `latest.yml` の SHA-512 の一致を確かめる | スマホは Google Play に任せる（更新のコードを入れない）。PC は Git 版と同じ仕組みで、`public.yml` を見る |
| 受け取った APK（スマホ） | インストール画面を開く（`REQUEST_INSTALL_PACKAGES`） | ほかのファイルと同じく「ダウンロード」に保存するだけ。権限も持たない |
| 通知を PC へ送る前の、アプリ内の説明と同意（スマホ） | なし | あり。同意するまで、端末の許可があっても送らない |
| クリップボードと最近の写真を自動で送る前の、説明と同意（スマホ） | なし | あり（ペアリングの直後）。答えるまで送らず、`/api/photos/*` は写真がないときと同じに答える |

- ポートはペアリング時に `androidPort` で PC へ伝えるので、PC は版を気にしなくてよい（既存の仕組み）。
- 2 つの版は別のアプリとして並べて入れられる。ポートが違うので同時に動かせる。
- スマホは Gradle の productFlavors（`git` / `play`）、PC はビルド時の `LINKFLOW_EDITION`（`git` / `store`、既定 `git`）で切り替える。

### 11.1 複数端末

- PC 1 台にスマホ・タブレットを 5 台までペアリングできる。全部同時につながり、操作系（送信・写真・スマホを鳴らす・β 版の機能）はアクティブ端末へ、受け身の機能（受信・通知・電池・クリップボード受信）は全端末から受ける。クリップボードは PC → 全端末へ送り、端末間で再転送しない。
- 6 台目の `POST /api/pair` は `409` `{"ok":false,"error":"device_limit_reached","message":"<日本語の説明>"}`。登録済み端末の再ペアリングは満杯でも通る。
- スマホは複数の PC を登録できるが、同時につなぐのは選んだ 1 台だけ。中継は 1 部屋 = 1 ペアのまま。

## 12. 外出先の通信の利用資格（定期購入・無料コード）

- スマホは中継の WebSocket 接続（`GET /ws?...&role=android`）に、利用資格があればヘッダー `X-LinkFlow-Entitlement: <base64url(JSON)>` を付ける。PC は付けない。
  - 定期購入: `{"v":1,"kind":"play","packageName":"app.linkflow","productId":"linkflow_cloud","purchaseToken":"..."}`
  - 無料コード: `{"v":1,"kind":"code","code":"XXXX-XXXX-XXXX-XXXX","deviceId":"<スマホの deviceId>"}`
- 中継サーバーの動き（環境変数 `ENTITLEMENT_MODE`）
  - `off`（既定）: 何も確かめない（今までどおり）。
  - `log`: 確かめるが止めない（結果は件数だけを記録し、トークンやコードは記録しない）。
  - `enforce`: 資格がなければ止める。
- 確かめ方
  - 定期購入: Google Play Developer API `purchases.subscriptionsv2.get` で状態を問い合わせ、`SUBSCRIPTION_STATE_ACTIVE` / `IN_GRACE_PERIOD` / `CANCELED`（期限前）なら有効。期限（`expiryTime`）まで部屋に覚えておく（24 時間ごとに問い合わせ直す）。サービスアカウントの鍵は秘密の設定 `GOOGLE_SERVICE_ACCOUNT_JSON`、パッケージ名は `PLAY_PACKAGE_NAME`。
  - 無料コード: D1（`CODES_DB`）の `codes` 表にコードの SHA-256 を置く。初めて使われたときにその `deviceId` に結び付け、ほかのスマホでは使えない。期限（なしも可）と取り消しを持つ。発行・取り消しは `relay/scripts/codes.mjs`（手元のコマンド）で行う。
- 部屋の資格: スマホが有効な資格で入ると、部屋（Durable Object）に `{kind, expiresAt}` を覚える。PC は部屋に有効な資格があるときだけ入れる。
- `enforce` で資格がないとき: HTTP `402` `{"ok":false,"error":"entitlement required"}`。スマホは「外出先の通信には定期購入か無料コードが必要です」（購入のない Git 版は「無料コードが必要です」）と表示し、PC は 60 秒以上の間隔で再試行する。
- 期限が切れても、つながっている接続は切らない。次につなぐときから止める。

## 13. WebRTC P2P（外出先の直接接続）

- 中継の E2E v2 でつながったあと、スマホと PC が直接つながれるか試す。つながったら、内部多重化フレーム（10.4）を P2P で送り、中継は使わない（中継の WebSocket は閉じずに待機させる。Hibernation の自動応答で費用はほぼかからない。P2P が切れたらすぐ中継に戻る）。
- シグナリング: 内部多重化フレーム `0x20` (`WEBRTC_SIGNAL`)、UTF-8 JSON。
  - Android → PC `{"t":"p2p_hello","v":1}`: P2P を試したい合図。PC が対応していれば PC が offer を作る（PC が offer 側、Android が answer 側）。古い版は未知のフレーム種別を無視する。
  - `{"t":"offer","sdp":"..."}` / `{"t":"answer","sdp":"..."}` / `{"t":"ice","candidate":"...","sdpMid":"...","sdpMLineIndex":0}` / `{"t":"close"}`
- STUN: `stun:stun.cloudflare.com:3478`、`stun:stun.l.google.com:19302`。TURN は使わない（つながらないときは中継のまま）。
- DataChannel: ラベル `linkflow`、ordered・reliable、バイナリ。1 メッセージ = `[1B 区切り][本体 最大 60 KiB]`。区切りは `0x00`=単独、`0x01`=最初、`0x02`=途中、`0x03`=最後。受信側はつなぎ合わせて 1 つの内部多重化フレームにする（最大 4 MiB）。DTLS で暗号化され、DTLS の指紋は E2E で守られたシグナリングで交換するので、P2P の中身に E2E v2 の暗号はかけない。
- 10 秒以内に DataChannel が開かなければあきらめて中継のまま。次に試すのは 5 分後（もしくは中継につなぎ直したとき）。
- 同じ Wi-Fi・テザリングで直接つながったら、P2P も閉じる（中継と同じ扱い）。
- `transport` に `"p2p"` を足す。P2P のときは PC 画面の画質 `normal` を選べる（既定は `low`）。
- 公開版では P2P も中継と同じく利用資格が要る（シグナリングが中継を通るため、中継で止まる）。
- 細かい取り決め（実装で決めたもの）:
  - `0x20` は必ず中継の WebSocket で送り受けする。P2P の経路から届いた `0x20` は捨てる。
  - Android は中継で相手がオンラインになり鍵の交換が終わったら `p2p_hello` を送り、そこから 10 秒を数える。PC は P2P を試している最中・開いている最中に `p2p_hello` が来たら、今の試みを捨てて最初からやり直す。
  - ICE の集め終わりは `candidate` が空の `ice` で知らせる（受けた側は `addIceCandidate` しない）。`answer` より先に届いた ICE は取っておく。
  - `disconnected` が 5 秒続いたら切れたものとする。一度開いた P2P が切れたときは 5 分待たず、すぐ中継に戻る（Android は 30 秒後にもう一度試す）。中継が切れたら P2P も閉じる。
  - Android も `network_status` の `transport` に `p2p` を入れて送る。PC は自分が見ている P2P の状態を優先する。
  - HTTP トンネル（写真など）は、始めたときの経路のまま最後まで送る。途中で P2P が切れたらその要求は失敗にする。
  - P2P の送信待ちが 512 KiB を超えたら、PC は画面フレームだけ捨てる。
  - DataChannel の送信待ちが 4 MiB を超えたら、送る側は減るまで待つ（PC は手元の列に貯め、1 MiB を下回ったら続きを送る。Android は送るスレッドで待つ。主スレッドは待たない）。送信待ちが約 16 MiB を超えると DataChannel が閉じてしまうため。
  - PC 画面の取り込みは全端末で 1 つなので、P2P の端末が `normal` を選ぶと、中継の端末にも同じ画質で届く（中継の端末の 1 秒 4 コマの制限はそのまま）。

## 14. ご意見の送信（`POST /feedback`）

- スマホ・PC の設定画面から、開発者にご意見を送る。中継サーバー（`linkflow/relay/`）が受け取り、D1（`linkflow-codes`）の `feedback` 表に保存する。通知はしない（読むときは `relay/scripts/feedback.mjs`）。
- 送り先: `{relayUrl}/feedback`、`Content-Type: application/json`。認証はない（ペアリングしていなくても送れる）。中継の E2E 暗号は通さず、HTTPS だけで送る。
- 本体:

  | 項目 | 必須 | 内容 |
  |---|---|---|
  | `platform` | ○ | `"android"` または `"pc"` |
  | `message` | ○ | 本文。前後の空白と制御文字を除いて 1〜4000 文字 |
  | `contact` | | 返事がほしいときの連絡先（200 文字まで） |
  | `appVersion` | | アプリの版（32 文字まで） |
  | `edition` | | `git` / `play` / `store`（16 文字まで） |
  | `device` | | 機種（Android）や CPU の種類（PC）（100 文字まで） |
  | `os` | | OS の名前と版（64 文字まで） |
  | `transport` | | 送ったときの接続（`lan` / `relay` / `p2p` / `usb` / `none` など、16 文字まで） |

  任意の項目は、長すぎれば切り詰め、空や型違いは保存しない。「アプリの版・端末の情報」と「接続の状態」は、送る人が画面で外せる（既定は付ける）。送る前に、付ける値を画面に表示する。
- 応答: `200 {"ok":true}`、`400`（JSON や項目が不正）、`413`（本体が 32 KiB を超える）、`415`（JSON でない）、`429`（同じ IP から 1 分に 3 回まで）、`500`（保存失敗）、`503`（D1 がない）。
- 保存期間: 受け取ってから 1 年（365 日）。過ぎたものは中継サーバーの定期実行（毎日 1 回）で消す。
- 保存しないもの: IP アドレス（回数制限の判定にだけ使い、保存しない）、端末 ID、ペアリングの情報。

## 15. LinkFlow キーボードからの受け取り（スマホの中だけ）

- 別アプリの「LinkFlow キーボード」が、スマホでコピーした文字・画像を LinkFlow に渡す。Android 10 以降、裏にいるアプリはクリップボードを読めないが、既定のキーボードは読めるため。PC との通信は 7.1 と同じで、キーボードは通信しない。
- 窓口: ContentProvider `{LinkFlow の applicationId}.keyboardclip` の `call()`。`checkSignatures` で同じ署名と確かめた相手だけを受け付け、違えば `SecurityException`。
- `status`: 引数なし。`state` に `ready` / `not_paired` / `sync_off`（公開版は同意前も）を返す。
- `send`: `arg` に `text` / `image`、`content` に読み取り用のパイプ（`ParcelFileDescriptor`）を渡す。文字は UTF-8 で 256 KiB まで、画像は元のファイルで 32 MiB まで。PC へは PNG にして 8 MiB 以内で送る。上限を超えたものは一部だけ送らず `unsupported` を返す。送り終わるまで返事をしない（最大 30 秒）。
- `send` の `state`: `sent` / `already_synced`（PC と同じ内容）/ `unsupported` / `failed` と、`status` の `not_paired` / `sync_off`。
- ループ防止: LinkFlow がスマホのクリップボードに書くときは、`ClipDescription.extras` に `app.linkflow.clip.SYNCED = true` を付ける。キーボードはこれが付いたコピーを渡さない。
- キーボードは、機密の印（`EXTRA_IS_SENSITIVE`）が付いたコピーも渡さない。
