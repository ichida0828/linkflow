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
