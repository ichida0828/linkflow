# リリースビルド (R8) でリフレクション・シリアライズ関連が削られないようにする設定

# アプリ内の列挙型（通信経路や転送種別の名前などを保持）
-keepclassmembers enum app.linkflow.android.** {
    <fields>;
}

# BouncyCastle（証明書生成）
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.openssl.** { *; }

# NanoHTTPD（ローカル HTTPS サーバー）
-keep class fi.iki.elonen.** { *; }
-dontwarn fi.iki.elonen.**

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# ZXing QR スキャナ
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-dontwarn com.google.zxing.**
