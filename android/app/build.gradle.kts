import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * アプリ専用の署名鍵の設定。どこでビルドしても同じ鍵で署名し、スマホで上書き更新できるようにする。
 * - 手元: linkflow/android/keystore.properties（git 管理外）
 * - CI: 環境変数 SIGNING_STORE_FILE / SIGNING_STORE_PASSWORD / SIGNING_KEY_ALIAS / SIGNING_KEY_PASSWORD
 * どちらも無いときはデバッグ用の鍵で署名する。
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

android {
    namespace = "app.linkflow.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.linkflow.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 210
        versionName = "2.0.10"
        // 画面は日本語のみなので、不要な他言語リソースを省く
        resourceConfigurations += listOf("ja", "en")
    }

    signingConfigs {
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

    buildTypes {
        // デバッグ版とリリース版を同じ鍵で署名し、どちらからでも上書きできるようにする
        debug {
            signingConfig = appSigning
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = appSigning
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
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

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
