package app.linkflow.android.update

import android.content.Context
import app.linkflow.android.BuildConfig
import app.linkflow.android.data.AppUpdater
import app.linkflow.android.data.FileReceiver
import java.io.File

/**
 * git 版: GitHub のリリースから更新する。
 * [canStart] は、確認や更新を始めてよいか（発表中・送受信中は false）
 */
fun createAppUpdater(context: Context, canStart: () -> Boolean): AppUpdater {
    val app = context.applicationContext
    return GitHubAppUpdater(
        currentVersion = BuildConfig.VERSION_NAME,
        prefs = app.getSharedPreferences("linkflow_update", Context.MODE_PRIVATE),
        // FileProvider で渡せるのは cache/apks の下だけ（res/xml/file_paths.xml）
        downloadDir = File(app.cacheDir, "apks/update"),
        canStart = canStart,
        verify = { file -> ApkVerifier.isTrustedUpdate(app, file) },
        launchInstaller = { file -> app.startActivity(FileReceiver.apkInstallIntent(app, file)) },
    )
}
