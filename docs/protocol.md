# LinkFlow 共通通信プロトコル仕様（Phase 1 / v1）

PC（Windows / Electron）とスマホ（Android / Kotlin）間で厳密に一致させる通信契約です。

## 1. ポート・役割

| 役割 | プロトコル | ポート | バインド |
|---|---|---|---|
| PC 側サーバー | HTTPS + WSS | `51820` | `0.0.0.0` |
| Android 側サーバー | HTTPS | `51821` | `0.0.0.0` |

## 2. TLS・証明書ピンニング・認証

- 双方とも初回起動時に自己署名 X.509 証明書（RSA-2048）を生成し、DER バイト列の SHA-256 を **コロンなし小文字64桁 hex** とした値を `certFingerprint` として保持する。
- TLS 接続時はホスト名検証の代わりに **相手証明書の SHA-256 フィンガープリント完全一致（証明書ピンニング）** を行う（LAN IP / テザリング IP / Tailscale IP が変化しても安全に接続するため）。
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
  "hosts": ["192.168.x.x", "100.x.y.z"],
  "port": 51820,
  "pairToken": "<32byte hex, 5分有効・1回限り>",
  "certFingerprint": "<64hex>"
}
```

### ペアリング実行手順
1. Android は `hosts` の各候補に対し `POST https://<host>:51820/api/pair` を試行する（TLS は `certFingerprint` と完全一致検証）。
2. リクエストボディ（JSON）：
   ```json
   {
     "pairToken": "<32byte hex>",
     "deviceId": "<android-uuid>",
     "deviceName": "<例: Xperia 1 VI>",
     "androidPort": 51821,
     "androidCertFingerprint": "<64hex>",
     "tailscaleIp": "<100.x.y.z or null>"
   }
   ```
3. PC は `pairToken`（5分以内かつ未使用）を検証し、成功時に 256bit（64hex）の `authToken` を発行して双方が永続保存する。
4. レスポンス（`200 OK`, JSON）：
   ```json
   {
     "authToken": "<64hex>",
     "pcId": "<uuid>",
     "pcName": "<hostname>",
     "pcTailscaleIp": "<100.x.y.z or null>"
   }
   ```
5. `pairToken` 不正・期限切れ・使用済みの場合は `401 Unauthorized` を返す。

## 4. 3段階自動接続フロー（対称接続）

1. **LAN（同一Wi-Fi）**:
   - PC が mDNS（`_linkflow._tcp`, ポート `51820`）で広告（TXT レコードに `pcId`, `v=1`）。
   - Android が `NsdManager` で発見し、`wss://<pcIp>:51820/ws` へ接続。
2. **テザリング直結（ギガ消費 0）**:
   - PC が Wi-Fi インターフェースのデフォルトゲートウェイ IP（スマホ側ルーター IP）を自動検出する。
   - PC が `POST https://<gatewayIp>:51821/api/knock` へ自身の到達可能アドレスを通知。
   - Android は受信後即座に `wss://<pcIp>:51820/ws` へ接続する（PC からも `:51821` へ直接送信・写真取得が可能）。
3. **Tailscale（別回線・公衆 Wi-Fi）**:
   - 双方がローカルインターフェースから `100.64.0.0/10`（CGNAT 帯域: `100.64.0.0`〜`100.127.255.255`）の IP を自動検出し、ペアリング時および WebSocket `hello` / `network_status` で相互共有する。
   - LAN / テザリング未接続時は保存済みの Tailscale IP へ `POST https://<tailscaleIp>:51821/api/knock` および `wss://<pcTailscaleIp>:51820/ws` で自動接続する。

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
    "pcHosts": ["192.168.1.10", "100.64.0.5"],
    "pcPort": 51820
  }
  ```
- Android はリクエスト元のリモート IP も候補に加えて WebSocket 接続を試行する。
- レスポンス `200 OK`: `{ "ok": true, "androidPort": 51821, "tailscaleIp": "<100.x.y.z or null>" }`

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
    "androidPort": 51821,
    "tailscaleIp": "100.64.0.2"
  }
  ```
  ※ `transport` は `"lan"` | `"tethering"` | `"tailscale"`。
- **`network_status`（Android → PC ネットワーク変化時）**:
  ```json
  {
    "type": "network_status",
    "transport": "tailscale",
    "isMetered": true,
    "tailscaleIp": "100.64.0.2"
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
- **`ping` / `pong`（15秒間隔キープアライブ）**:
  ```json
  { "type": "ping", "ts": 1733000000000 }
  ```
  ```json
  { "type": "pong", "ts": 1733000000000 }
  ```
