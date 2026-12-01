package app.linkflow.android.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.ui.ClipboardSyncActivity

/**
 * クイック設定パネルからワンタップでスマホのクリップボードを PC へ送信するタイルサービス。
 */
class ClipboardSyncTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val app = applicationContext as? LinkFlowApp
        val tile = qsTile ?: return
        val paired = app?.authStore?.isPaired() == true
        tile.state = if (paired) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, ClipboardSyncActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
