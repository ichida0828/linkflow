# リリースビルド (R8) でリフレクション・シリアライズ関連が削られないようにする設定

# アプリ内の列挙型（通信経路や転送種別の名前などを保持）
-keepclassmembers enum app.linkflow.android.** {
    <fields>;
}

# AndroidManifest 登録コンポーネント・プロトコルモデルを R8 から保護
-keep class app.linkflow.android.service.** { *; }
-keep class app.linkflow.android.ui.ClipboardSyncActivity { *; }
-keep class app.linkflow.android.data.FindPhoneStopReceiver { *; }
-keep class app.linkflow.android.data.PcScreenViewerClient { *; }
-keep class app.linkflow.android.data.PcScreenViewerClient$** { *; }
-keep class app.linkflow.android.data.Protocol$** { *; }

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

# WebRTC（JNI から Java のクラス・メソッドを名前で呼ぶため、R8 で消したり名前を変えたりしない）
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
# WebRTC のネイティブ部品は読み込み時（JNI_OnLoad）に org.jni_zero のクラスも名前で探す。
# ライブラリに R8 の設定が付いていないので、消されると P2P を始めた瞬間にアプリが落ちる
-keep class org.jni_zero.** { *; }
-dontwarn org.jni_zero.**

# ZXing QR スキャナ
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-dontwarn com.google.zxing.**
