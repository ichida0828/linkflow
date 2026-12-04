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
│   ├── index.ts           # Worker エントリ (/health, /ws)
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
