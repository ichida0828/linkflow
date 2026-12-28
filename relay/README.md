# LinkFlow 軽量 WebSocket 中継サーバー (`relay/`)

Tailscale を使わずに外出先から PC ↔ スマートフォン間を接続するための、**Cloudflare Workers + SQLite-backed Durable Objects** 製・軽量 WebSocket 中継サーバーです。  
通信内容の暗号化・復号（E2E AES-256-GCM）は PC とスマートフォン側で行われるため、中継サーバーは暗号文バイナリの中身を読まずにそのまま転送します。

> **E2E プロトコル v2（Android 1.0.3 以降）**: 接続ごとに両端末が 32 バイトの乱数を交換（HELLO パケット）し、方向別のセッション鍵を導出して暗号化します。再接続のたびに鍵が変わるため、nonce の衝突や、悪意ある中継による過去セッションの再生を防げます。HELLO も暗号文も中継から見ればただのバイナリなので、**中継サーバー側の変更・再デプロイは不要**です（`roomId` / `authProof` の導出は従来のまま）。v1 とは互換性がないため、PC アプリと Android アプリは両方更新してください。詳細は `docs/protocol.md` の 10.3 を参照。

---

## 主な特徴・無料枠への最適化

1. **WebSocket Hibernation API 利用 (`RelayRoom`)**
   - 通信がないアイドル時は Durable Object が自動で休止（Hibernate）し、課金・インスタンス時間を消費しません。
2. **`ping` → `pong` の自動応答 (`setWebSocketAutoResponse`)**
   - クライアントからの 30 秒間隔のテキスト `'ping'` に対して、Durable Object を起床させずに `'pong'` を返します。
3. **エントリ側での事前バリデーション**
   - 不正な `room`・`role`・`Authorization`・`Upgrade` リクエストは Worker エントリ (`src/index.ts`) で弾き、Durable Object を起こしません。
4. **Cloudflare Workers 無料枠対応**
   - `wrangler.jsonc` で `new_sqlite_classes: ["RelayRoom"]` を指定しており、Paid プラン不要の **Workers Free Plan** のみでそのままデプロイできます。

---

## エンドポイント仕様

### 1. `GET /health`
疎通確認用エンドポイント。

- **レスポンス (`200 OK`)**:
  ```json
  {"ok":true,"service":"linkflow-relay","version":1}
  ```

### 2. `GET /ws?room=<roomId>&role=pc|android`
1対1の中継ルームへ WebSocket 接続します。

- **必須パラメータ・ヘッダ**:
  - `room`: 64 桁の小文字 16 進文字列（`^[0-9a-f]{64}$`）— 不正時は `400`
  - `role`: `pc` または `android` のみ許可 — 不正時は `400`
  - `Authorization: Bearer <authProof>`: 64 桁の小文字 16 進文字列（`^[0-9a-f]{64}$`）— 欠落・不正時は `401`
    - ※ URL クエリ文字列に `authProof` を含めることは禁止（含めた場合は `400` で拒否）
  - `Upgrade: websocket` ヘッダ必須 — 欠落時は `426`
- **任意パラメータ `purpose=pair`（ペアリング用の部屋）**:
  - QR の合言葉で入る、最初のペアリング専用の部屋です。通常の部屋とは別の Durable Object になります。
  - 利用資格（`ENTITLEMENT_MODE`）を問わない代わりに、最初の接続から 6 分で全員を閉じ（以降は `410`）、1 接続あたり合計 256 KiB を超えると `1008` で切ります。
  - `pair` 以外の値は `400`。
- **ルーム乗っ取り防止 (`403 Forbidden`)**:
  - ルームの最初の接続時に `authProof` の SHA-256 hex (`authHash`) を記録し、ルームにアクティブな接続が残っている間は異なる `authHash` からの接続を `403` で拒否します。
  - ルーム内の全ソケットが切断されると `authHash` の束縛は解放されます。
- **同一 `role` の置換**:
  - 既に接続中の同じ `role`（例: 新しい `pc` 接続）が来た場合、古い接続をコード `1000` (`replaced`) で閉じて新しい接続へ切り替えます。
- **在室ステータス通知（テキスト JSON）**:
  - 接続直後および相手側の入退室時に、接続中のソケットへ以下のテキスト JSON を送信します。
    ```json
    {"relay":"status","peerOnline":true}
    ```
- **バイナリ無改変中継**:
  - バイナリフレームを受け取ると、相手 `role` のソケットへ内容を一切改変せずそのまま転送します。
  - 相手不在時はドロップします（エラー返信・課金増は発生しません）。
  - 単一フレームの上限は **2 MiB (`2 * 1024 * 1024` bytes)** です。超過した場合は送信側をコード `1009` (`payload too large`) で切断します。

---

### 3. `POST /feedback`
アプリから送られたご意見を D1 に保存します。詳しくは下の「ご意見の受付」と `docs/protocol.md` の 14 章を見てください。

## ファイル構成

```text
relay/
├── .gitignore
├── package.json
├── tsconfig.json          # Node / テスト / mockServer 用型チェック設定
├── tsconfig.worker.json   # Cloudflare Workers / DO 用型チェック設定
├── vitest.config.ts
├── wrangler.jsonc         # Workers Free Plan + SQLite DO 設定
├── README.md
├── src/
│   ├── protocol.ts        # 共通定数・バリデーション・SHA-256 ヘルパー
│   ├── index.ts           # Worker エントリ (/health, /ws, /feedback)
│   ├── feedback.ts        # ご意見の受付（検証・回数制限・D1 への保存）
│   ├── relayRoom.ts       # RelayRoom Durable Object (Hibernation API)
│   └── mockServer.ts      # ローカル統合テスト用純粋 Node WS 中継サーバー
└── tests/
    ├── cfWorkersMock.ts   # Vitest 用 cloudflare:workers シム
    └── relay.test.ts      # 単体テスト + mockServer 統合テスト
```

---

## ローカル検証・テスト

PowerShell での実行例:

```powershell
cd linkflow\relay
npm install
npm run typecheck
npm test
```

### ローカル統合テスト用モックサーバー (`src/mockServer.ts`)

Cloudflare DO と同一プロトコルを実装した純粋 Node（`http` + `ws`）サーバーを、PC 側テストなどからインポートして利用できます。

```ts
import { startMockRelayServer } from '../relay/src/mockServer';

const relay = await startMockRelayServer();
// relay.httpUrl -> http://127.0.0.1:<port>
// relay.wsUrl   -> ws://127.0.0.1:<port>
await relay.close();
```

---

## Cloudflare Workers 無料枠へのデプロイ手順

事前に Cloudflare アカウント（無料プランで可）を用意してください。`wrangler` は `npx` 経由でそのまま実行できます。

1. **依存関係のインストール**
   ```powershell
   cd linkflow\relay
   npm install
   ```

2. **Cloudflare へログイン**
   ```powershell
   npx wrangler login
   ```
   ブラウザが開くので、Cloudflare アカウントで認証を許可してください。  
   ※ 初回のみ、Cloudflare ダッシュボードの **Workers & Pages** でサブドメイン（`<your-subdomain>.workers.dev`）の有効化が必要になる場合があります。

3. **Worker 名の確認（任意）**
   `wrangler.jsonc` の `"name": "linkflow-relay"` をそのまま使うか、公開 URL を分けたい場合は任意の半角英数字・ハイフン名に変更してください。

4. **デプロイ実行**
   ```powershell
   npx wrangler deploy
   ```
   完了すると `https://linkflow-relay.<your-subdomain>.workers.dev` のような URL が表示されます。

5. **疎通確認**
   ```powershell
   curl.exe https://linkflow-relay.<your-subdomain>.workers.dev/health
   ```
   `{"ok":true,"service":"linkflow-relay","version":1}` が返ればデプロイ成功です。

6. **LinkFlow アプリへの設定**
   - PC アプリの「設定」→「中継サーバー URL」に、発行された `https://...workers.dev` URL を入力してください。
   - PC とスマートフォンをペアリング（QR コード読み取り）すると、外出先でも同じ `relayUrl` 経由で自動接続されます。


---

## 外出先の通信の利用資格（定期購入・無料コード）

仕様は `docs/protocol.md` の「12. 外出先の通信の利用資格」にあります。環境変数 `ENTITLEMENT_MODE` で動きを切り替えます。

| 値 | 動き |
|---|---|
| `off`（既定） | 何も確かめない（D1 も Google も触らない）。今までどおり |
| `log` | 確かめるが止めない。結果の件数だけを `wrangler tail` に出す（トークン・コード・deviceId は出さない） |
| `enforce` | 資格がなければ HTTP 402 `{"ok":false,"error":"entitlement required"}` で止める |

### 1. D1 データベースの作成とマイグレーション（無料コード用）

```powershell
cd linkflow\relay
npx wrangler d1 create linkflow-codes
```

表示された `database_id` を `wrangler.jsonc` の `d1_databases` の `"database_id": "TO_BE_FILLED"` に貼り付けます。続けて表を作ります。

```powershell
npx wrangler d1 execute linkflow-codes --remote --file migrations/0001_codes.sql
```

ローカル確認用の D1 には `--remote` の代わりに `--local` を付けます。

### 2. 秘密の設定（定期購入用）

Google Play Console の API アクセスで作ったサービスアカウント（「財務データの表示」「注文と定期購入の管理」の権限）の JSON 鍵を、ファイルの中身ごと秘密として登録します。

```powershell
npx wrangler secret put GOOGLE_SERVICE_ACCOUNT_JSON
```

プロンプトに JSON 全文を貼り付けます（リポジトリには置かないこと）。パッケージ名は `wrangler.jsonc` の `vars.PLAY_PACKAGE_NAME`（既定 `app.linkflow`）で、スマホが送る `packageName` と一致しないと無効です。

### 3. モードの切り替え

`wrangler.jsonc` の `vars.ENTITLEMENT_MODE` を `off` → `log` → `enforce` の順に変えて `npx wrangler deploy` します。まず `log` で `npx wrangler tail` の `entitlement[log] ... result=ok|denied` を確認してから `enforce` にするのがおすすめです。

- 部屋には有効な資格を覚えます。PC は部屋に有効な資格があるときだけ入れます（`enforce`）。
- 定期購入は 24 時間ごとに Google へ問い合わせ直します。期限が切れても、つながっている接続は切りません（次につなぐときから止めます）。

### 4. 無料コードの発行・取り消し・一覧（`scripts/codes.mjs`）

手元の Node から実行します（`wrangler` のログインが済んでいること）。既定は本番（`--remote`）の D1、`--local` を付けるとローカルの D1 です。コードそのものは保存せず、SHA-256 だけを保存します。

```powershell
# 発行（期限・メモは省略可。期限はその日の終わり(UTC)まで）。コードはこのとき一度だけ表示されます
node scripts/codes.mjs issue --expires 2027-03-31 --note "友人A"

# 取り消し
node scripts/codes.mjs revoke ABCD-EFGH-JKLM-NPQR

# 一覧（ハッシュの先頭・期限・端末との結び付きの有無だけ）
node scripts/codes.mjs list
```

コードは初めて使われたときにそのスマホの `deviceId` に結び付き、ほかのスマホでは使えません。

## ご意見の受付（`POST /feedback`）

仕様は `docs/protocol.md` の「14. ご意見の送信」にあります。スマホ・PC の設定画面から送られたご意見を、D1（`linkflow-codes`）の `feedback` 表に保存します。通知はしません。

### 1. 表を作る

```powershell
npx wrangler d1 execute linkflow-codes --remote --file migrations/0002_feedback.sql
```

### 2. 送りすぎの制限

`wrangler.jsonc` の `ratelimits` で、同じ IP から 1 分に 3 回までにしています（`FEEDBACK_LIMITER`）。IP は判定にだけ使い、保存しません。

### 3. 届いたご意見を読む（`scripts/feedback.mjs`）

手元の Node から実行します（`wrangler` のログインが済んでいること）。時刻は日本時間で表示します。

```powershell
# 新しい順に 20 件（本文は先頭 60 文字）
node scripts/feedback.mjs list

# 日付で絞る・件数を変える
node scripts/feedback.mjs list --since 2027-01-01 --limit 50

# 1 件を全部表示（連絡先・機種・OS を含む）
node scripts/feedback.mjs show 3
```

受け取ってから 1 年を過ぎたご意見は、毎日 3:00（日本時間）の定期実行で自動的に消えます（`src/feedback.ts` の `FEEDBACK_RETENTION_MS`）。消したものは元に戻せません。

連絡先が書かれたご意見は個人情報を含むので、返事が済んだら消すことをおすすめします（`npx wrangler d1 execute linkflow-codes --remote --command "DELETE FROM feedback WHERE id = 3"`）。
