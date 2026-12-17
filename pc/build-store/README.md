# Store 用パッケージ（MSIX）の設定メモ

- 設定本体は `pc/electron-builder.store.yml`。Partner Center の値（identityName・publisher・publisherDisplayName）は `<...>` のプレースホルダーのまま。提出前に置き換える。
- `npm run build:store` で Store 版の成果物（`dist-store/` と `dist-electron-store/`）を作る。Git 版の `dist/` `dist-electron/` は上書きしない。
- `npm run pack:store` で MSIX を作る。`electron-builder` が未導入なので、先に `npm i -D electron-builder` が必要（未実行）。
- Store 版には scrcpy・adb（`pc/bin/`）を同梱しない。β版機能（ADB・scrcpy・シームレスカーソル）は起動時にも動かない。
- タイルのロゴ画像（`StoreLogo.png`・`Square150x150Logo.png`・`Square44x44Logo.png`・`Wide310x150Logo.png`）は `build-store/appx/` に置くと使われる。まだ用意していない（未用意のままだと electron-builder の既定画像になる）。
- 実機で確かめること: ファイアウォールのプロンプト・mDNS・ログイン時起動・PowerShell 経由の PC 操作と画面端の帯（調査メモ `msix.md` のとおり）。
