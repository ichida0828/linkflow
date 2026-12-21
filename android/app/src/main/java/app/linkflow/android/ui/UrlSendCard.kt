package app.linkflow.android.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.data.PcClient
import app.linkflow.android.ui.theme.LinkFlowTheme
import kotlinx.coroutines.launch

/**
 * 「URL を PC のブラウザで開く」（以前は接続シートにあった機能。設定の「送受信」に置く）。
 * 画面を開いたとき、クリップボードに URL があり入力欄が空なら自動で入れる。
 */
@Composable
internal fun UrlSendCard(pcClient: PcClient) {
    val extra = LinkFlowTheme.extra
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var urlInput by remember { mutableStateOf("") }
    var isSending by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    LaunchedEffect(Unit) {
        if (urlInput.isBlank()) {
            val url = readClipboardText(context)?.let { extractFirstHttpUrl(it) }
            if (url != null && urlInput.isBlank()) {
                urlInput = url
                feedback = null
            }
        }
    }

    LfCard(radius = 22.dp) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                LfTextField(
                    value = urlInput,
                    onValueChange = {
                        urlInput = it
                        feedback = null
                    },
                    placeholder = "https://...",
                    height = 48.dp,
                    containerColor = MaterialTheme.colorScheme.background,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    contentDescription = "PC で開く URL",
                    modifier = Modifier.weight(1f),
                )
                LfButton(
                    onClick = {
                        val clip = readClipboardText(context).orEmpty().trim()
                        if (clip.isNotEmpty()) {
                            urlInput = clip
                            feedback = null
                        }
                    },
                    enabled = !isSending,
                    height = 48.dp,
                    container = Color.Transparent,
                    description = "貼り付け",
                    horizontalPadding = 0.dp,
                    modifier = Modifier.width(48.dp),
                ) { LfButtonIcon(Icons.Default.ContentPaste) }
                LfButton(
                    onClick = {
                        if (isSending) return@LfButton
                        scope.launch {
                            isSending = true
                            val result = pcClient.sendUrlToPc(urlInput)
                            isSending = false
                            feedback = if (result.isSuccess) {
                                urlInput = ""
                                true to "PC で URL を開きました"
                            } else {
                                false to (result.exceptionOrNull()?.message ?: "送信に失敗しました")
                            }
                        }
                    },
                    enabled = !isSending && urlInput.isNotBlank(),
                    height = 48.dp,
                    container = MaterialTheme.colorScheme.primary,
                    content = MaterialTheme.colorScheme.onPrimary,
                    border = null,
                ) {
                    if (isSending) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                    LfButtonLabel("PC で開く")
                }
            }
            val fb = feedback
            Text(
                text = fb?.second ?: "スマホのクリップボードに URL があると自動で入ります",
                fontSize = 12.sp,
                fontWeight = if (fb != null) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    fb == null -> extra.mute
                    fb.first -> extra.okText
                    else -> MaterialTheme.colorScheme.error
                },
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

internal fun readClipboardText(context: Context): String? = runCatching {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
}.getOrNull()
