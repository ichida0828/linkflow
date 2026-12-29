package app.linkflow.android.update

import android.content.Context
import app.linkflow.android.data.AppUpdater
import app.linkflow.android.data.NoAppUpdater

/** play 版: 更新は Google Play に任せる */
@Suppress("UNUSED_PARAMETER")
fun createAppUpdater(context: Context, canStart: () -> Boolean): AppUpdater = NoAppUpdater()
