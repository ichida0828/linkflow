# LinkFlow の開発

アプリの概要は [README](../README.md)、使い方は [使い方と機能の詳細](usage.md) を見てください。

## フォルダの構成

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
npm run build        # Git 版（β 版の機能あり）
npm start            # ビルドしたものを起動
npm run pack:git     # Git 版のインストーラー（release/LinkFlow-Setup-<版>.exe）
npm run pack:public  # 公開版のインストーラー（release-public/LinkFlow-Public-Setup.exe）
npm run build:store  # 公開版のビルドだけ（β 版の機能なし。出力は dist-store/ と dist-electron-store/）
```

Git 版のインストーラーの設定は `electron-builder.git.yml` です。署名はしていません。scrcpy は同梱しません。設定とペアリングの保存先は、ソースから動かしたときと同じ（`%APPDATA%\linkflow-pc`）です。

公開版（β 版の機能を出さない版）は、[GitHub Pages のトップページ](https://ichida0828.github.io/linkflow/)で配ります。設定は `electron-builder.public.yml`、ページは `docs/index.html` です。Git 版と同じ `appId` なので、同じ PC に入れるとあとから入れたほうに置き換わります。

Microsoft Store には出さない方針ですが、MSIX を作る仕組みは残しています。MSIX は `npm run pack:store` で作ります（`electron-builder.store.yml`）。Partner Center で決まる `identityName`・`publisher`・`publisherDisplayName` は、今は `<...>` の仮の値です。詳しくは `pc/build-store/README.md` を見てください。

**Android 版**（JDK 21 が必要です）

```powershell
cd android
.\gradlew.bat testGitDebugUnitTest testPlayDebugUnitTest
.\gradlew.bat lintGitRelease lintPlayRelease   # 古い Android に無い命令を呼んでいないか
.\gradlew.bat assembleGitRelease   # Git 版の APK（app.linkflow.android）
.\gradlew.bat bundlePlayRelease    # Google Play 版の AAB（app.linkflow）
```

版は 2 つあります（productFlavors `git` / `play`）。違いは `docs/protocol.md` の 11 節にまとめています。

- Git 版の署名は `android/keystore.properties`、Play 版の署名は `android/keystore-play.properties`（どちらも `storeFile`・`storePassword`・`keyAlias`・`keyPassword`）。Play 版の鍵がなければ未署名の AAB ができます。これらの中身や署名鍵はリポジトリに入れないでください（`.gitignore` で除外しています）。
- Play 版の定期購入の商品 ID は `linkflow_cloud`。Play Console で、月払い（1 か月）と年払い（1 年）の 2 つの基本プランを作り、それぞれに「新規のお客様・2 か月無料」の特典を付けます。画面には、基本プランごとに 1 行ずつ、期間の短い順に出ます。無料期間の表示は Play が返した特典から決めるので、使えない人には出ません。無料期間が終わる 3 日前に、アプリが 1 回知らせます（終わる日は購入日時と期間からの計算。解約済みの人には出しません）。日付はずれることがあるので、利用者には見せません。
- プライバシーポリシーは [privacy-policy.md](privacy-policy.md) を直すと、GitHub Pages の [公開ページ](https://ichida0828.github.io/linkflow/privacy-policy) に反映されます（`main` の `docs/` から作り、ほかの文書は `docs/_config.yml` で除いています）。内容を変えたら施行日も直してください。アプリから開く URL は `android/app/build.gradle.kts` の `PRIVACY_POLICY_URL` です。

**リリース**

PC 版と、スマホの Git 版は、GitHub の最新のリリース（下書き・プレリリースは除く）を見て自動で更新します。リリースには次の 6 つを付けてください。名前は変えないでください。

| ファイル | できる場所 | 使いみち |
|---|---|---|
| `LinkFlow-<版>.apk` | `assembleGitRelease` の APK を、この名前にしたもの | スマホの更新 |
| `LinkFlow-Setup-<版>.exe` | `pc/release/` | PC の更新 |
| `LinkFlow-Setup-<版>.exe.blockmap` | `pc/release/` | 変わった部分だけをダウンロードするため |
| `latest.yml` | `pc/release/` | PC の Git 版が新しい版を見つけるため |
| `LinkFlow-Public-Setup.exe` | `pc/release-public/` | PC の公開版。トップページのダウンロードと更新 |
| `public.yml` | `pc/release-public/` | PC の公開版が新しい版を見つけるため |

- タグは `v<版>`（例 `v3.4.0`）にします。`latest.yml` と `public.yml` にはインストーラーの SHA-512 が入っているので、必ず同じビルドの組で付けます。作り直したら組ごと差し替えてください。
- 6 つがそろうまで下書きにしておき、そろってから公開します。トップページと公開版の更新は「最新のリリース」のファイルを開くので、公開版の 2 つが欠けると、ダウンロードも更新もできなくなります。
- スマホは、今のアプリと同じ署名鍵で、`versionCode` が大きい APK だけを受け付けます。
- PC のインストーラーは署名していないので、更新の安全は GitHub のアカウントが守られていることが前提です。アカウントの 2 段階認証は必ずオンにしておいてください。
- 更新のコードは、PC は `pc/electron/updater.ts`、スマホは `android/app/src/git/` の `update` です。スマホの公開版には入れません。PC でソースから起動したときは動きません。

**中継サーバー**

```powershell
cd relay
npm install
npm run typecheck
npm test
```

中継サーバーの利用資格のチェック（`ENTITLEMENT_MODE`）は、公開版を出すまで `off` にしておきます。無料コードの発行・取り消しは `node scripts/codes.mjs`（wrangler のログインが必要）。詳しくは `relay/README.md` を見てください。

**GitHub Actions**

push やプルリクエストのたびに、変わったフォルダの分だけ自動で確かめます（Actions の画面から手動でも動かせます）。リリースのタグを付けただけでは動きません。

- `android.yml`（`android/` が変わったとき）: 古い Android に無い命令の検査（lint の `NewApi`）、Git 版・Play 版の単体テスト、Git 版 APK・Play 版 AAB の組み立て。CI には署名鍵を置いていないので、Git 版 APK はデバッグ用の鍵で署名され、Play 版 AAB は未署名です。Git 版 APK は動作確認用に 14 日間ダウンロードできます（配布には使わない）。テストで使う Robolectric の部品は、ダウンロードの失敗を減らすため GitHub のキャッシュに保存して使い回します。
- `pc.yml`（`pc/` が変わったとき）: Windows で型チェック・テスト・Git 版と公開版の組み立て（インストーラーと MSIX の生成はしない）。
- `relay.yml`（`relay/` が変わったとき）: 型チェックとテスト。Cloudflare への反映はしません。
