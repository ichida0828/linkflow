package app.linkflow.android.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.Protocol
import app.linkflow.android.service.ScreenCaptureService

/**
 * PC からの画面ミラーリング開始要求時に、Android システムの画面収録許可ダイアログ
 * （MediaProjectionManager.createScreenCaptureIntent）を表示して結果を ScreenCaptureService へ渡す透明 Activity。
 */
class ScreenMirrorConsentActivity : ComponentActivity() {

    companion object {
        const val EXTRA_QUALITY = "extra_quality"

        @Volatile
        var isConsentPromptActive: Boolean = false
            private set

        fun createLaunchIntent(context: Context, quality: String): Intent =
            Intent(context, ScreenMirrorConsentActivity::class.java).apply {
                putExtra(EXTRA_QUALITY, Protocol.normalizeScreenQuality(quality))
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }

        fun launch(context: Context, quality: String): Boolean = runCatching {
            context.startActivity(createLaunchIntent(context, quality))
            true
        }.getOrDefault(false)
    }

    private var requestedQuality: String = Protocol.SCREEN_QUALITY_NORMAL
    private var handledResult = false

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        handledResult = true
        isConsentPromptActive = false
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            ScreenCaptureService.startCapture(
                context = this,
                resultCode = result.resultCode,
                resultData = data,
                quality = requestedQuality,
            )
        } else {
            (application as? LinkFlowApp)?.pcClient?.sendPhoneScreenState(
                active = false,
                width = 0,
                height = 0,
                reason = "user_denied",
            )
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isConsentPromptActive = true
        ScreenCaptureService.cancelConsentNotification(this)
        requestedQuality = Protocol.normalizeScreenQuality(intent?.getStringExtra(EXTRA_QUALITY))

        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            (application as? LinkFlowApp)?.pcClient?.sendPhoneScreenState(
                active = false,
                width = 0,
                height = 0,
                reason = "media_projection_unavailable",
            )
            isConsentPromptActive = false
            finish()
            return
        }

        runCatching {
            projectionLauncher.launch(manager.createScreenCaptureIntent())
        }.onFailure {
            (application as? LinkFlowApp)?.pcClient?.sendPhoneScreenState(
                active = false,
                width = 0,
                height = 0,
                reason = "consent_launch_failed",
            )
            isConsentPromptActive = false
            finish()
        }
    }

    override fun onDestroy() {
        isConsentPromptActive = false
        if (!handledResult && isFinishing) {
            (application as? LinkFlowApp)?.pcClient?.sendPhoneScreenState(
                active = false,
                width = 0,
                height = 0,
                reason = "user_cancelled",
            )
        }
        super.onDestroy()
    }
}
