package app.linkflow.android.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.drawable.toBitmap
import app.linkflow.android.data.AppEntry
import app.linkflow.android.data.AppPickerFilter
import app.linkflow.android.ui.theme.LinkFlowTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 通知を PC へ送るアプリを選ぶ部品。選んだアプリを並べ、「アプリを選ぶ」で端末のアプリ一覧から選び直す。
 * 一覧はホーム画面に出るアプリ（ランチャーから起動できるアプリ）。
 */
@Composable
internal fun NotificationAppPicker(
    selected: Set<String>,
    onChange: (Set<String>) -> Unit,
) {
    val extra = LinkFlowTheme.extra
    val context = LocalContext.current
    var showDialog by remember { mutableStateOf(false) }
    val apps by produceState<List<AppEntry>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { loadLaunchableApps(context) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val entries = AppPickerFilter.selectedEntries(apps.orEmpty(), selected)
        if (entries.isEmpty()) {
            Text(
                text = "アプリを選んでいないため、通知は PC へ送られません",
                fontSize = 13.sp,
                color = extra.mute,
            )
        } else {
            entries.forEach { app ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(extra.surface2)
                        .padding(start = 10.dp, top = 2.dp, bottom = 2.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AppIcon(app.packageName)
                    Text(
                        text = app.label,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { onChange(selected - app.packageName) }) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "${app.label} を外す",
                            tint = extra.mute,
                        )
                    }
                }
            }
        }
        LfButton(
            onClick = { showDialog = true },
            modifier = Modifier.fillMaxWidth(),
            description = "通知を送るアプリを選ぶ",
        ) { LfButtonLabel("アプリを選ぶ") }
    }

    if (showDialog) {
        AppPickerDialog(
            apps = apps,
            initial = selected,
            onDismiss = { showDialog = false },
            onDone = { updated ->
                onChange(updated)
                showDialog = false
            },
        )
    }
}

@Composable
private fun AppPickerDialog(
    apps: List<AppEntry>?,
    initial: Set<String>,
    onDismiss: () -> Unit,
    onDone: (Set<String>) -> Unit,
) {
    val extra = LinkFlowTheme.extra
    var checked by remember { mutableStateOf(initial) }
    var query by remember { mutableStateOf("") }
    // 開いたときの選択で並べ、チェックを付け外ししても行が動かないようにする
    val order = remember(apps) { AppPickerFilter.sortAndFilter(apps.orEmpty(), initial, "") }
    val shown = remember(order, query) {
        val keep = AppPickerFilter.sortAndFilter(order, emptySet(), query).mapTo(HashSet()) { it.packageName }
        order.filter { it.packageName in keep }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxSize(0.88f),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(text = "通知を PC へ送るアプリ", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "チェックしたアプリの通知だけを PC へ送ります（${checked.size} 件選択中）",
                        fontSize = 13.sp,
                        color = extra.mute,
                        modifier = Modifier.weight(1f),
                    )
                    // 表示中（検索で絞り込んだときはその結果）をまとめて選ぶ・外す
                    val allChecked = AppPickerFilter.allSelected(shown, checked)
                    TextButton(
                        onClick = { checked = AppPickerFilter.toggleAll(shown, checked) },
                        enabled = shown.isNotEmpty(),
                    ) { Text(if (allChecked) "すべて外す" else "すべて選ぶ", fontSize = 13.sp) }
                }
                LfTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "アプリ名で探す",
                    height = 44.dp,
                    containerColor = MaterialTheme.colorScheme.background,
                    contentDescription = "アプリ名で探す",
                )
                Box(modifier = Modifier.weight(1f)) {
                    when {
                        apps == null -> Text(text = "アプリの一覧を読み込んでいます…", fontSize = 13.sp, color = extra.mute)
                        shown.isEmpty() -> Text(text = "見つかりませんでした", fontSize = 13.sp, color = extra.mute)
                        else -> LazyColumn {
                            items(shown, key = { it.packageName }) { app ->
                                val isChecked = app.packageName in checked
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable(role = Role.Checkbox) {
                                            checked = if (isChecked) checked - app.packageName else checked + app.packageName
                                        }
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    AppIcon(app.packageName)
                                    Text(
                                        text = app.label,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Checkbox(checked = isChecked, onCheckedChange = null)
                                }
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LfButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { LfButtonLabel("やめる") }
                    LfButton(
                        onClick = { onDone(checked) },
                        modifier = Modifier.weight(1f),
                        container = MaterialTheme.colorScheme.primary,
                        content = MaterialTheme.colorScheme.onPrimary,
                        border = null,
                    ) { LfButtonLabel("決定") }
                }
            }
        }
    }
}

/** アプリのアイコン。読み込めないときは空けておく */
@Composable
private fun AppIcon(packageName: String) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(initialValue = null, packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getApplicationIcon(packageName).toBitmap(96, 96).asImageBitmap()
            }.getOrNull()
        }
    }
    Box(modifier = Modifier.size(32.dp), contentAlignment = Alignment.Center) {
        icon?.let { Image(bitmap = it, contentDescription = null, modifier = Modifier.size(32.dp)) }
    }
}

/** ホーム画面に出るアプリ（自分を除く）。表示名の順 */
private fun loadLaunchableApps(context: Context): List<AppEntry> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return runCatching {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(intent, 0)
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                AppEntry(pkg, info.loadLabel(pm)?.toString()?.trim().orEmpty().ifEmpty { pkg })
            }
            .distinctBy { it.packageName }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }.getOrDefault(emptyList())
}
