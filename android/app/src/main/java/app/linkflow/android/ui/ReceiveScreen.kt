package app.linkflow.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.linkflow.android.BuildConfig
import app.linkflow.android.data.ClipboardHelper
import app.linkflow.android.data.FileReceiver
import app.linkflow.android.data.ReceiveLog
import app.linkflow.android.data.ReceivedFileIcon
import app.linkflow.android.data.receivedFileIconFor
import app.linkflow.android.ui.theme.LinkFlowTheme
import java.io.File

/**
 * 受け取る：PC でコピーした文字と、PC から届いたファイル。
 * 受信のしかた（保存先・通知）は今までどおりで、ここは届いたものを見て開くだけ。
 */
@Composable
internal fun ReceiveScreen(
    receiveLog: ReceiveLog,
    clipboardHelper: ClipboardHelper,
    onNotice: (text: String, tone: NoticeTone) -> Unit,
) {
    val context = LocalContext.current
    val extra = LinkFlowTheme.extra
    val clip by receiveLog.clip.collectAsState()
    val files by receiveLog.files.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageTitle(text = "受け取る")

        // PC でコピーした文字
        SectionIcon(Icons.Outlined.ContentPaste, "PC でコピーした文字")
        val current = clip
        LfCard(radius = 22.dp) {
            if (current == null) {
                Text(
                    text = "PC でコピーした文字が、ここに届きます",
                    fontSize = 14.sp,
                    color = extra.mute,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                val url = extractFirstHttpUrl(current.text)
                Column(
                    modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 10.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = current.text,
                        fontSize = 15.sp,
                        maxLines = 8,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = 6.dp),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        SquareIconButton(
                            icon = Icons.Outlined.ContentCopy,
                            description = "コピー",
                            onClick = {
                                val ok = runCatching { clipboardHelper.applyRemoteText(current.text, current.hash) }.isSuccess
                                if (ok) {
                                    onNotice("スマホにコピーしました", NoticeTone.SUCCESS)
                                } else {
                                    onNotice("コピーできませんでした（文字が大きすぎます）", NoticeTone.ERROR)
                                }
                            },
                        )
                        if (url != null) {
                            SquareIconButton(
                                icon = Icons.AutoMirrored.Outlined.OpenInNew,
                                description = "開く",
                                highlighted = true,
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        // 届いたファイル
        SectionIcon(Icons.Outlined.Folder, "届いたファイル")
        LfCard(radius = 22.dp) {
            if (files.isEmpty()) {
                Text(
                    text = "PC から届いたファイルが、ここに並びます",
                    fontSize = 14.sp,
                    color = extra.mute,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                files.forEachIndexed { index, file ->
                    if (index > 0) ListDivider()
                    ReceivedFileRow(
                        file = file,
                        onOpen = {
                            if (!openReceivedFile(context, file)) {
                                onNotice("開けるアプリが見つかりません", NoticeTone.ERROR)
                            }
                        },
                    )
                }
            }
        }
    }
}

/** 見出しの代わりに置く小さなアイコン（読み上げ用に名前を付ける） */
@Composable
private fun SectionIcon(icon: ImageVector, name: String) {
    Icon(
        imageVector = icon,
        contentDescription = name,
        tint = LinkFlowTheme.extra.mute,
        modifier = Modifier
            .padding(top = 4.dp, start = 2.dp)
            .size(22.dp)
            .semantics { heading() },
    )
}

@Composable
private fun SquareIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    highlighted: Boolean = false,
) {
    val extra = LinkFlowTheme.extra
    // 押せる大きさは 48dp
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (highlighted) extra.priSoft else MaterialTheme.colorScheme.surface)
            .then(
                if (highlighted) Modifier else Modifier.border(1.dp, extra.line, RoundedCornerShape(14.dp)),
            )
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (highlighted) extra.priText else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun ReceivedFileRow(file: ReceiveLog.ReceivedFile, onOpen: () -> Unit) {
    val extra = LinkFlowTheme.extra
    val icon = when (receivedFileIconFor(file.name, file.mimeType, file.kind)) {
        ReceivedFileIcon.DOCUMENT -> Icons.Outlined.Description
        ReceivedFileIcon.IMAGE -> Icons.Outlined.Image
        ReceivedFileIcon.APK -> Icons.Outlined.FileDownload
        ReceivedFileIcon.OTHER -> Icons.Outlined.InsertDriveFile
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        IconBox(icon, extra.okSoft, extra.okText, size = 40.dp, iconSize = 22.dp, radius = 12.dp)
        Text(
            text = file.name,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        SquareIconButton(
            icon = Icons.AutoMirrored.Outlined.OpenInNew,
            description = "${file.name} を開く",
            onClick = onOpen,
        )
    }
}

/** 届いたファイルを、端末のアプリで開く。開けたら true */
internal fun openReceivedFile(context: Context, file: ReceiveLog.ReceivedFile): Boolean = runCatching {
    // 公開版は APK のインストール画面を開けないので、保存した場所（ダウンロード）を見せる
    if (BuildConfig.STORE_EDITION && FileReceiver.isApk(file.name, file.mimeType, file.kind)) {
        context.startActivity(FileReceiver.downloadsIntent())
        return@runCatching true
    }
    val uri = if (file.location.startsWith("content://")) {
        Uri.parse(file.location)
    } else {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(file.location))
    }
    val mime = file.mimeType.ifBlank { "*/*" }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
    true
}.getOrDefault(false)
