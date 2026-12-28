import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * アプリ専用の署名鍵の設定。どこでビルドしても同じ鍵で署名し、スマホで上書き更新できるようにする。
 * 【git 版】
 * - 手元: linkflow/android/keystore.properties（git 管理外）
 * - CI: 環境変数 SIGNING_STORE_FILE / SIGNING_STORE_PASSWORD / SIGNING_KEY_ALIAS / SIGNING_KEY_PASSWORD
 * どちらも無いときはデバッグ用の鍵で署名する。
 * 【play 版】
 * - linkflow/android/keystore-play.properties（git 管理外）があればその鍵で署名する。
 * - 無ければ署名しない（未署名の AAB / APK になる。Play App Signing のアップロード鍵は別に用意する）。
 */
val signingProps: Map<String, String>? = run {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) {
        Properties().apply { file.inputStream().use { load(it) } }
            .let { p -> p.stringPropertyNames().associateWith { p.getProperty(it) } }
    } else {
        System.getenv("SIGNING_STORE_FILE")?.takeIf { it.isNotBlank() }?.let { store ->
            mapOf(
                "storeFile" to store,
                "storePassword" to System.getenv("SIGNING_STORE_PASSWORD").orEmpty(),
                "keyAlias" to System.getenv("SIGNING_KEY_ALIAS").orEmpty(),
                "keyPassword" to System.getenv("SIGNING_KEY_PASSWORD").orEmpty(),
            )
        }
    }
}

/** play 版の署名設定。keystore-play.properties があるときだけ作る（鍵の作成はしない） */
val playSigningProps: Map<String, String>? = run {
    val file = rootProject.file("keystore-play.properties")
    if (file.exists()) {
        Properties().apply { file.inputStream().use { load(it) } }
            .let { p -> p.stringPropertyNames().associateWith { p.getProperty(it) } }
    } else {
        null
    }
}

android {
    namespace = "app.linkflow.android"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        targetSdk = 36
        versionCode = 340
        versionName = "3.4.0"
        buildConfigField("String", "PRIVACY_POLICY_URL", "\"https://ichida0828.github.io/linkflow/privacy-policy\"")
        // 画面は日本語のみなので、不要な他言語リソースを省く
        resourceConfigurations += listOf("ja", "en")
        // WebRTC のネイティブライブラリ（ABI ごとに 7〜16 MB）が APK を膨らませるので、32 ビット x86 は外す
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    // 版の分け方（docs/protocol.md 11 節）。git: GitHub 配布の版 / play: Google Play の公開版
    // STORE_EDITION: ストアの決まりに合わせる版。APK のインストール画面を開かず、通知は同意を得てから PC へ送る
    // PRIVACY_POLICY_URL: 公開したプライバシーポリシーの URL（元の文書は docs/privacy-policy.md）。空なら設定に出さない
    flavorDimensions += "dist"
    productFlavors {
        create("git") {
            dimension = "dist"
            applicationId = "app.linkflow.android"
            resValue("string", "app_name", "LinkFlow（Git）")
            buildConfigField("int", "ANDROID_PORT", "51821")
            buildConfigField("boolean", "BETA_FEATURES", "true")
            buildConfigField("boolean", "BILLING_ENABLED", "false")
            buildConfigField("boolean", "STORE_EDITION", "false")
        }
        create("play") {
            dimension = "dist"
            applicationId = "app.linkflow"
            resValue("string", "app_name", "LinkFlow")
            buildConfigField("int", "ANDROID_PORT", "51822")
            buildConfigField("boolean", "BETA_FEATURES", "false")
            buildConfigField("boolean", "BILLING_ENABLED", "true")
            buildConfigField("boolean", "STORE_EDITION", "true")
        }
    }

    signingConfigs {
        if (playSigningProps != null) {
            create("play") {
                storeFile = file(playSigningProps.getValue("storeFile"))
                storePassword = playSigningProps.getValue("storePassword")
                keyAlias = playSigningProps.getValue("keyAlias")
                keyPassword = playSigningProps.getValue("keyPassword")
            }
        }
        if (signingProps != null) {
            create("app") {
                storeFile = file(signingProps.getValue("storeFile"))
                storePassword = signingProps.getValue("storePassword")
                keyAlias = signingProps.getValue("keyAlias")
                keyPassword = signingProps.getValue("keyPassword")
            }
        }
    }
    val appSigning = signingConfigs.findByName("app") ?: signingConfigs.getByName("debug")
    val playSigning = signingConfigs.findByName("play")

    buildTypes {
        // デバッグ版とリリース版を同じ鍵で署名し、どちらからでも上書きできるようにする
        debug {
            signingConfig = appSigning
        }
        // release の署名は版ごと（git: keystore.properties、play: keystore-play.properties か未署名）に下で決める
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    productFlavors.getByName("git").signingConfig = appSigning
    productFlavors.getByName("play").signingConfig = playSigning

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }
    // 対応している古い OS（minSdk）に無い命令を呼んでいないかだけを調べる。
    // 単体テストは PC の Java で動くので、この間違いには気づけない
    lint {
        checkOnly += "NewApi"
        abortOnError = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Robolectric の Conscrypt プロバイダ登録が他テストへ波及しないようテストクラスごとに隔離する
            it.forkEvery = 1
            it.jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.79")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // 外出先の WebRTC P2P（DataChannel のみ使う。16 KB ページサイズ対応は arm64-v8a / x86_64 の .so で確認済み）
    implementation("io.github.webrtc-sdk:android:150.7871.10")

    // 課金は play 版だけ（git 版の APK には入れない）
    "playImplementation"("com.android.billingclient:billing:9.2.1")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
