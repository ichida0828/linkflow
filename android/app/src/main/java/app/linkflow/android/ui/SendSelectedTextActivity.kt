package app.linkflow.android.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.ClipboardHelper
import kotlinx.coroutines.launch

/**
 * 文字を選んだときのメニューの「PC へコピー」（ACTION_PROCESS_TEXT）から開く透明な画面。
 * 選んだ文字をスマホのクリップボードに入れ、PC のクリップボードへも送ってすぐ閉じる。
 * 押された時点でこの画面が前にあるので、Android 10 以降のクリップボードの制限にかからない。
 */
class SendSelectedTextActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as LinkFlowApp
        val text = intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()

        if (!app.authStore.isPaired()) {
            toast("PC とペアリングされていません")
            finish()
            return
        }

        lifecycleScope.launch {
            val result = app.clipboardHelper.sendTextToPc(app.pcClient, text.orEmpty(), alsoCopyToPhone = true)
            toast(
                when (result) {
                    is ClipboardHelper.SyncResult.SentText -> "PC へコピーしました"
                    ClipboardHelper.SyncResult.Empty -> "送れる文字がありません（空か、大きすぎます）"
                    is ClipboardHelper.SyncResult.Failed -> "スマホにはコピーしました。PC へは送れませんでした: ${result.reason}"
                    else -> "PC へ送れませんでした"
                },
            )
            finish()
        }
    }

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }
}
