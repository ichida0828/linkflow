package app.linkflow.android.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.ClipboardHelper
import kotlinx.coroutines.launch

/**
 * クイック設定タイルまたは常駐通知アクションから起動され、
 * ウィンドウフォーカス取得後にクリップボードを読み取って PC へ送信し即終了する透明 Activity。
 */
class ClipboardSyncActivity : ComponentActivity() {

    private var dispatched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || dispatched) return
        dispatched = true

        window.decorView.post {
            syncAndFinish()
        }
    }

    private fun syncAndFinish() {
        val app = application as LinkFlowApp
        if (!app.authStore.isPaired()) {
            Toast.makeText(this, "PC とペアリングされていません", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        lifecycleScope.launch {
            val result = app.clipboardHelper.syncCurrentClipboardToPc(
                pcClient = app.pcClient,
                force = true,
            )
            val message = when (result) {
                is ClipboardHelper.SyncResult.SentText -> "クリップボードのテキストを PC へ送信しました"
                is ClipboardHelper.SyncResult.SentImage -> "クリップボードの画像を PC へ送信しました"
                ClipboardHelper.SyncResult.Empty -> "送信できるテキストまたは画像がありません"
                ClipboardHelper.SyncResult.IgnoredByLoopGuard -> "直前に受信したクリップボード内容と同一です"
                ClipboardHelper.SyncResult.SkippedSensitive -> "機密の印が付いた内容のため送信しませんでした"
                is ClipboardHelper.SyncResult.Failed -> "クリップボード送信に失敗: ${result.reason}"
            }
            Toast.makeText(this@ClipboardSyncActivity, message, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
