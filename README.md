# LinkFlow

Windows PC と Android（Xperia 1 VI）をワイヤレスでシームレスに連携させる個人用システムです。

## 構成

- `docs/protocol.md` — PC・Android 共通の通信プロトコル仕様
- `pc/` — Windows 向け Electron（TypeScript + React）常駐アプリ
- `android/` — Android 向け Kotlin + Jetpack Compose アプリ

## 主な機能（Phase 1）

- QRコード／コード貼り付けによる初回ペアリング（自己署名TLS + 証明書ピンニング + Bearer認証）
- 3段階自動接続（同一Wi-Fi mDNS → スマホテザリング直結 → Tailscale経由）
- スマホ→PC：ギャラリー上スワイプ送信／共有メニュー送信／PC受信時の自動クリップボードコピー（設定でON/OFF切替可）
- PC→スマホ：画面端エッジドロップゾーン（ON/OFF・左右位置変更可）／ホットキー（ON/OFF・キー変更可）／ファイル・写真ドロップ送信
- 最新写真トレイ（5G従量回線時の同期モードを「サムネイルのみ／通常通り自動同期／手動のみ」から設定変更可）
- URL ワンタップ引き継ぎ
- APK ワンクリックワイヤレス転送（ADB サイレント導入切替対応）

## 設定カスタマイズ方針（今後のPhase含む）

- **Phase 1**：受信画像の自動クリップボードコピー、エッジドロップゾーンの有無・左右位置、クイック送信ホットキーの有無・キー割り当て、5G従量回線時の同期モード（3択）、Windows自動起動、ADBサイレント導入をすべて設定画面から変更可能。
- **Phase 2（予定）**：通知ミラーリングの対象範囲（全アプリ／許可アプリ限定）およびプライバシーモードのON/OFFを設定可能にする。
- **Phase 4（予定）**：シームレスカーソル共有の切替方法（ホットキーのみ／画面端押し当て／画面端即移動）およびスマホ配置（左右）を設定可能にする。

## 開発・実行手順

### PC 側 (`linkflow/pc/`)
```powershell
cd linkflow\pc
npm install
npm run typecheck
npm run build
npm test
npm run dev   # 開発起動（Vite + Electron）
# またはビルド後に npm start
```

### Android 側 (`linkflow/android/`)
```powershell
cd linkflow\android
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\jbr-21.0.11"
.\gradlew.bat testDebugUnitTest --no-daemon --console=plain
.\gradlew.bat assembleDebug assembleRelease --no-daemon --console=plain
```

- ビルド成果物（`.gitignore` 対象）:
  - Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk`
  - Release APK: `android/app/build/outputs/apk/release/app-release.apk`
  - まとめ配布用: `android/dist/LinkFlow-phase1-debug.apk` / `android/dist/LinkFlow-phase1-release.apk`

## 初回ペアリングと接続の使い方

1. PC 側を起動（`npm run dev` または `npm run build` 後の `npm start`）し、「ペアリング」タブで QR コード・ペアリングコードを表示します。
2. Android 側に APK をインストールして起動し、必要な権限（通知・写真・ローカルネットワーク等）を許可した上で、QR コードをスキャン（またはコードを貼り付け）します。
3. ペアリング後は、**同一 Wi-Fi（mDNS） → スマホテザリング（自動検出） → Tailscale（100.64.0.0/10）** の優先順で自動接続されます。
4. 大学やカフェなどの公衆 Wi-Fi で端末間通信がブロックされる環境や、スマホ 5G ＋ PC 別 Wi-Fi で使う場合は、両端末に Tailscale を入れてサインインしておくと自動接続されます。
