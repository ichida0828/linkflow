# LinkFlow

Windows PC と Android（Sony Xperia 1 VI 等）をワイヤレスでシームレスに連携させる個人用アプリケーションです。
同一 Wi-Fi / スマホテザリング / Tailscale の 3 段階自動接続で、ファイル・写真・クリップボード・通知・画面ミラーリング・カーソル共有・書類スキャンまで一括で連携できます。

## リポジトリ構成

- `docs/protocol.md` — PC・Android 共通の通信プロトコル仕様（Phase 1〜4）
- `pc/` — Windows 向け Electron（TypeScript + React）常駐アプリ
- `android/` — Android 向け Kotlin + Jetpack Compose アプリ

## 主な機能（Phase 1〜4）

### Phase 1: 基盤・ペアリング・ファイル／写真／URL／APK 転送
- **初回ペアリング**: QR コード／コード貼り付けによるペアリング（自己署名 TLS + SHA-256 証明書ピンニング + 256bit Bearer トークン認証）
- **3 段階自動接続**: 同一 Wi-Fi（mDNS `_linkflow._tcp`）→ スマホテザリング（自動検出）→ Tailscale（`100.64.0.0/10`）を自動選択・切替
- **スマホ → PC**: ギャラリー一覧からの長押し＋上部スワイプ送信／システム共有メニューからのファイル送信／受信画像の自動クリップボードコピー（設定で ON/OFF 可）
- **PC → スマホ**: 画面端エッジドロップゾーン（ON/OFF・左右位置・上下位置・高さ調節可）／クイック送信ホットキー／ドラッグ＆ドロップ送信
- **最新写真トレイ・URL 引き継ぎ・APK 転送**: 5G 従量回線時の同期モード 3 択（サムネイルのみ／通常通り自動同期／手動のみ）、URL ワンタップ起動、APK 転送＆ADB サイレントインストール対応

### Phase 2: クリップボード・通知・スマホで PC 操作
- **双方向クリップボード同期**: テキスト（PC ↔ Android）／画像 PNG（Android → PC）、Android Quick Settings タイル対応
- **Android 通知ミラーリング＆クイック返信**: PC 側での通知表示・返信・通知消去、許可アプリ限定／全アプリ選択、OTP 自動コピー、プライバシーモード対応
- **スマホで PC リモコン**: タッチパッド・左右クリック・スクロール・キーボード入力・メディア操作・電源操作（安全ロック付き）、「スマホを鳴らす」（Find Phone）、「バッテリー低下通知」

### Phase 3: 双方向リモート画面操作・`scrcpy` 連携
- **PC → スマホ操作（ADB 不要の標準モード）**: Android `MediaProjection` + `AccessibilityService` による低遅延ミラーリング・タップ・長押し・スワイプ・システムキー・文字入力
- **PC → スマホ操作（ADB/`scrcpy` モード）**: `scrcpy.exe` が導入済みの場合の高速ミラーリング起動・停止・音声転送切替
- **スマホ → PC 画面操作**: PC 画面ストリーミング（`desktopCapturer`、画質標準／節約切替）＋スマホ側ピンチズーム＆絶対座標操作

### Phase 4: シームレスカーソル・書類スキャナ・接続診断
- **シームレスカーソル**: PC のマウス・キーボードをそのまま Android 側へ移動・クリック・スクロール・文字入力・戻る/ホーム操作（発動方式を `ホットキーのみ` [既定] / `画面端滞在(400ms)` / `画面端即移動`、左右配置、ホットキー変更可能、WS 切断や `Esc` で安全解除）
- **Xperia カメラ書類スキャン**: PC 画面または Android 側からカメラ撮影を起動し、`そのまま撮影`（JPEG）／`白黒くっきり`（高コントラスト補正 JPEG）／`書類 PDF`（A4 単一ページ PDF）で PC へ送信
- **ネットワーク接続診断**: LAN IP・テザリングゲートウェイ・Tailscale CLI 状態・ポート 51820 ヒント・Android 到達性を一括診断表示

## PayPay 等と両立するワイヤレス ADB ＋ `scrcpy` 接続手順（推奨）

PayPay や銀行系アプリは「ユーザー補助サービス」が ON のアプリがあると利用制限が出るため、**ユーザー補助は OFF のまま**、Android 正規の「ワイヤレスデバッグ＋ `scrcpy`（UHID 仮想マウス＆キーボード）」を使う構成を標準としています。

1. Xperia の **設定 → 開発者向けオプション → ワイヤレスデバッグ** を ON にします（開発者向けオプションが出ていない場合は「デバイス情報 → ビルド番号を 7 回タップ」）。
2. PC 版 LinkFlow の **「スマホ操作」タブ** で、**「初回のみ: 6桁コードでペアリングする」** を開き、Xperia の「ペアリングコードによるデバイスのペア設定」に表示される `IP:ポート` と 6 桁コードを入力してペアリングします（2 回目以降は不要）。
3. ワイヤレスデバッグ画面の「IP アドレスとポート」を PC 版の「ワイヤレス ADB 接続」欄へ入力して **「接続」** を押します（USB 接続した状態で「USB → Wi-Fi (ポート5555) 固定化」を押すと、同じ IP の `:5555` で次回から繋ぎやすくなります）。
4. 接続できたら、**「スマホ画面ミラーリングを起動」**（60fps 画面＋操作）または **「シームレスカーソルのみ起動（映像なし）」**（Xperia 上に標準マウスカーソルを出して操作、左 Alt キーで PC へ戻る）が使えます。

## Android 側で必要な権限・設定

初回セットアップ時または「設定」タブから、使う機能に応じて許可してください：
1. **通知の送信（Android 13+）・写真/メディアアクセス**: 常駐通知やギャラリー送信に必要
2. **カメラ権限**: QR コードペアリング・書類スキャン撮影に必要
3. **通知へのアクセス（`NotificationListenerService`）**: 通知ミラーリング・OTP 同期に必要
4. **ユーザー補助サービス（`LinkFlowAccessibilityService`）**: **通常は OFF 推奨**（PayPay 等で制限が出るため）。ワイヤレス ADB が使えない環境で PC → スマホ操作を使う場合のみ ON にしてください。
5. **画面共有の許可（`MediaProjection`）**: ユーザー補助モードで PC からスマホ画面を見るときに必要
6. **Quick Settings タイル（任意）**: ステータスバーからクリップボード送信や設定を素早く開けます

## 開発・ビルド・テスト手順

### PC 側 (`linkflow/pc/`)
```powershell
cd linkflow\pc
npm install
npm run typecheck
npm run build
npm test
npm run dev   # 開発起動（Vite + Electron）
# または npm run build 後に npm start
```
- `scrcpy` 連携を使う場合は、Windows 版 `scrcpy.exe` を `linkflow/pc/bin/scrcpy/scrcpy.exe` に配置するか、設定タブで実行ファイルパスを指定し、Android 側の USB デバッグを有効にして接続してください。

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
  - まとめ配布用フォルダ: `android/dist/`

## 初回ペアリングと接続の使い方

1. PC 側を起動（`npm run build` 後に `npm start`、または `npm run dev`）し、「ペアリング」タブで QR コード・ペアリングコードを表示します。
2. Android 側に APK をインストールして起動し、必要な権限を許可した上で、QR コードをスキャン（またはコードを貼り付け）します。
3. ペアリング後は、**同一 Wi-Fi（mDNS） → スマホテザリング（自動検出） → Tailscale（100.64.0.0/10）** の優先順で自動接続されます。
4. 大学やカフェなどの公衆 Wi-Fi で端末間通信がブロックされる環境や、スマホ 5G ＋ PC 別 Wi-Fi で使う場合は、両端末に Tailscale を入れてサインインしておくと自動接続されます。つながらない場合は PC 側「設定」タブの「接続診断を実行」で確認できます。
