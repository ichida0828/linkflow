# LinkFlow

Windows PC と Android スマートフォンをワイヤレスでつなぎ、写真・ファイル・クリップボード・通知などをやり取りするアプリです。

同じ Wi-Fi にいるときは直接、スマホのテザリング中もそのまま、外出先ではアプリに組み込まれた暗号化中継を通して、自動でつながります。VPN や別のアプリを入れる必要はありません。

> 個人で開発しているアプリです。動作を確かめている環境は限られていて、予告なく仕様が変わることがあります。

## デモ

<table>
  <tr>
    <th>スマホの写真を PC へ送る</th>
    <th>PC のファイルをスマホへ送る</th>
  </tr>
  <tr>
    <td align="center"><img src="docs/demo/send-photo-to-pc.gif" alt="スマホの写真を長押しして上へドラッグし、PC へ送るところ" width="240"></td>
    <td align="center"><img src="docs/demo/send-file-to-phone.gif" alt="PC のファイルを画面右端の帯へドラッグし、スマホへ送るところ" width="480"></td>
  </tr>
  <tr>
    <th>シームレスカーソル（β版）</th>
    <th>発表モード</th>
  </tr>
  <tr>
    <td align="center"><img src="docs/demo/seamless-cursor.gif" alt="PC のマウスを画面の端から外へ動かし、そのままスマホを操作するところ" width="400"></td>
    <td align="center"><img src="docs/demo/presentation-mode.gif" alt="スマホでスライドを送り、レーザーポインターで指し示すところ" width="400"></td>
  </tr>
</table>

> **デモ動画についての注意**
> - 実際の画面の録画ではなく、アプリの画面（色・文言・動き）をもとに描いたイメージです。アイコンや細かな見た目、動きの速さは実物と違うところがあります。
> - 映っている写真・ファイル名・スライド・メモなどはすべて架空のものです。スマホのホーム画面やメモのアプリ、PC のウィンドウも説明用に描いたもので、実在のアプリではありません。
> - シームレスカーソルは β 版で、スマホを同じ Wi-Fi・テザリング・USB でつなぎ、ワイヤレスデバッグと scrcpy の設定をしたときだけ使えます（下の「β版機能を使うための設定」）。
> - 発表モードのポインターはスマホのジャイロセンサーを使います。センサーのない端末では、前へ・次へだけが使えます。

## 構成と技術

- **PC 版**: Electron・React・TypeScript
- **スマホ版**: Kotlin・Jetpack Compose
- **中継サーバー**: Cloudflare Workers・Durable Objects（無料枠で動く）

工夫した点:

- つながる道（同じ Wi-Fi・テザリング・中継）を自動で選び、直接つながったら中継はすぐ切る
- 中継を通るデータは PC とスマホの間で暗号化し、中継サーバーには中身もペアリングの鍵も渡さない
- スマホ側でユーザー補助や画面収録の権限を使わず、それを嫌う決済アプリなどと両立させる

## できること

**ファイル・写真**
- スマホの写真を長押しして上へスワイプするだけで PC へ送る。Android の共有メニューからも送れる
- PC の画面端に出る細い帯へファイルをドラッグするとスマホへ送る。ホットキーやドラッグ＆ドロップでも送れる
- スマホの最新の写真を PC の写真一覧に表示。クリックでコピー、ドラッグで保存
- URL をワンタップで相手の端末のブラウザで開く

**クリップボード・通知**
- PC とスマホでクリップボード（文字。スマホ→PC は画像も）を共有
- スマホの通知を PC に表示し、PC から返信・消去。認証コードは自動でコピー
- 通知を出すアプリを選べる。プライバシーモードで通知の中身を隠せる

**操作**
- スマホをタッチパッド・キーボード・メディアリモコンにして PC を操作
- PC の画面をスマホで見ながら操作
- 発表モード（スマホをレーザーポインターに。スライド送り・戻し。原稿など別のアプリの上にも操作ボタンを重ねられる）
- スマホを鳴らして探す、電池が減ったら PC に知らせる
- スマホのカメラで書類を撮って PC へ送る（そのまま・白黒くっきり・PDF）

**β版（同じ Wi-Fi・テザリング・USB でつないでいるときだけ使えます）**
- シームレスカーソル：PC のマウスを画面の端から外へ動かすと、そのままスマホの画面を操作できる
- スマホの画面を PC に映して操作する（[scrcpy](https://github.com/Genymobile/scrcpy) を利用）

## 必要なもの

- Windows 11 の PC（Windows 10 は未確認）
- Android 8.0 以降のスマートフォン
- PC 版をビルドするための [Node.js](https://nodejs.org/)（PC 版のインストーラーはまだありません）

## はじめかた

1. **スマホ版を入れる**：[Releases](../../releases) から最新の `LinkFlow-<バージョン>.apk` をダウンロードしてインストールします（「提供元不明のアプリ」の許可が必要です）。
2. **PC 版を起動する**：このリポジトリを取得し、`pc/` で次を実行します。

   ```powershell
   cd pc
   npm install
   npm run build
   npm start
   ```

3. **ペアリングする**：初めて起動すると、PC 版・スマホ版とも短い使い方ガイドが出ます。PC 版の **設定 → ペアリング** に出る QR コードをスマホ版で読み取ります（コードの貼り付けでも可）。
4. あとは自動でつながります。ペアリングは最初の 1 回だけです。

スマホ版では、使う機能に応じて次の許可を求められます。

| 許可 | 使う機能 |
|---|---|
| 通知の送信・写真へのアクセス | 常駐の通知、写真の送信 |
| カメラ | QR コードの読み取り、書類スキャン |
| 通知へのアクセス | 通知の PC 表示、認証コードのコピー |

## つながり方と安全性

PC とスマホは、次の順で自動的につながる道を選びます。直接つながる道が見つかると、中継はすぐ切ります。

1. 同じ Wi-Fi（mDNS で PC を見つけます）
2. スマホのテザリング
3. 暗号化した中継サーバー（外出先など）

- PC とスマホの間は、自己署名の TLS 証明書をペアリング時に固定（ピンニング）し、ペアリングで共有した 256 ビットのトークンで認証しています。
- 中継サーバーを通るデータは、PC とスマホの間で端から端まで暗号化（AES-256-GCM、接続ごとに鍵を交換）しています。中継サーバーには中身が見えず、ペアリングのトークンも送りません。
- 中継サーバーは、開発者が Cloudflare Workers の無料枠で動かしている `https://linkflow-relay.linkflow.workers.dev` が最初から設定されています。**稼働や継続を保証するものではありません。** 自分で中継サーバーを立てて使うこともできます（下の「中継サーバーを自分で立てる」）。中継を使わない設定にもできます。
- 通信の仕組みの詳細は [docs/protocol.md](docs/protocol.md) にあります。

## β版機能を使うための設定

シームレスカーソルとスマホ画面のミラーは、Android の「ワイヤレスデバッグ」と scrcpy を使います。スマホ側にユーザー補助サービスは使わないので、ユーザー補助を検知して制限をかける金融・決済系のアプリとも両立します。

1. scrcpy の Windows 版をダウンロードし、`scrcpy.exe` と `scrcpy-server` を `pc/bin/scrcpy/` に置きます（または PC 版の設定で `scrcpy.exe` の場所を指定します）。
2. スマホの **設定 → 開発者向けオプション → ワイヤレスデバッグ** をオンにします。開発者向けオプションが無い場合は、「デバイス情報」の「ビルド番号」を 7 回タップすると出ます。
3. PC 版の **設定 → ワイヤレス ADB（β版）** で、初回だけスマホに出る 6 桁のコードと `IP:ポート` を入れてペアリングします。
4. ワイヤレスデバッグ画面の「IP アドレスとポート」を入れて「接続」を押します。USB でつないだスマホを Wi-Fi 接続に切り替えるボタンもあります。

## 中継サーバーを自分で立てる

`relay/` は Cloudflare Workers と Durable Objects で動く中継サーバーです。Workers の無料プランで動きます。

```powershell
cd relay
npm install
npx wrangler deploy
```

デプロイしてできた URL を、PC 版の **設定 → 接続と診断** と、スマホ版の **設定 → PC アドレス** の中継サーバー URL に入れます。ペアリングし直すと、PC 版の設定がスマホ版にも反映されます。詳しくは [relay/README.md](relay/README.md) を見てください。

## 開発

| フォルダ | 中身 |
|---|---|
| `pc/` | Windows 版（Electron + React + TypeScript） |
| `android/` | Android 版（Kotlin + Jetpack Compose） |
| `relay/` | 中継サーバー（Cloudflare Workers + Durable Objects） |
| `docs/protocol.md` | PC・Android・中継サーバーの通信仕様 |

**PC 版**

```powershell
cd pc
npm install
npm run typecheck
npm test
npm run dev    # 開発用に起動（Vite + Electron）
```

**Android 版**（JDK 21 が必要です）

```powershell
cd android
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
```

リリース版の APK に署名するには、`android/keystore.properties`（`storeFile`・`storePassword`・`keyAlias`・`keyPassword`）を用意します。この中身や署名鍵はリポジトリに入れないでください（`.gitignore` で除外しています）。

**中継サーバー**

```powershell
cd relay
npm install
npm run typecheck
npm test
```

## ライセンス

[MIT License](LICENSE) で公開しています。

PC 版のスマホ操作・画面ミラー機能が使う [scrcpy](https://github.com/Genymobile/scrcpy)（scrcpy-server）は Apache License 2.0 で、このリポジトリには含めていません。scrcpy-server を同梱して配布する場合は、そのライセンス文も一緒に付けてください。
