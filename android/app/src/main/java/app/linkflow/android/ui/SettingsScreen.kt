package app.linkflow.android.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.PcClient
import app.linkflow.android.service.LinkFlowAccessibilityService
import app.linkflow.android.service.LinkFlowNotificationListener

@Composable
fun SettingsScreen(
    authStore: AuthStore,
    pcClient: PcClient,
    deviceFingerprint: String,
    isPaired: Boolean,
    onServiceToggle: (Boolean) -> Unit,
    onMeteredSyncModeChanged: (AuthStore.MeteredSyncMode) -> Unit = {},
    onOpenPairing: () -> Unit,
    onPairingCleared: () -> Unit,
) {
    val context = LocalContext.current

    var deviceName by remember { mutableStateOf(authStore.getDeviceName()) }
    var manualIp by remember { mutableStateOf(authStore.manualPcIp.orEmpty()) }
    var tailscaleIp by remember { mutableStateOf(authStore.pcTailscaleIp.orEmpty()) }
    var meteredSyncMode by remember { mutableStateOf(authStore.meteredSyncMode) }
    var serviceEnabled by remember { mutableStateOf(authStore.serviceEnabled) }
    var clipboardSyncEnabled by remember { mutableStateOf(authStore.clipboardSyncEnabled) }
    var notificationMirrorEnabled by remember { mutableStateOf(authStore.notificationMirrorEnabled) }
    var notificationFilterMode by remember { mutableStateOf(authStore.notificationFilterMode) }
    var allowedPackages by remember { mutableStateOf(authStore.allowedNotificationPackages.toList().sorted()) }
    var packageInput by remember { mutableStateOf("") }
    var hasNotificationAccess by remember {
        mutableStateOf(LinkFlowNotificationListener.isNotificationAccessEnabled(context))
    }
    var hasAccessibilityAccess by remember {
        mutableStateOf(LinkFlowAccessibilityService.isServiceEnabled(context))
    }
    var savedMessage by remember { mutableStateOf<String?>(null) }
    var showUnpairDialog by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotificationAccess = LinkFlowNotificationListener.isNotificationAccessEnabled(context)
                hasAccessibilityAccess = LinkFlowAccessibilityService.isServiceEnabled(context)
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "設定",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )

        // デバイス名・接続先 IP 設定
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "端末・PC アドレス設定",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )

                OutlinedTextField(
                    value = deviceName,
                    onValueChange = {
                        deviceName = it
                        savedMessage = null
                    },
                    label = { Text("このスマホの表示名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = manualIp,
                    onValueChange = {
                        manualIp = it
                        savedMessage = null
                    },
                    label = { Text("PC の手動 IP（任意・例 192.168.1.10）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = tailscaleIp,
                    onValueChange = {
                        tailscaleIp = it
                        savedMessage = null
                    },
                    label = { Text("PC の Tailscale IP（任意・例 100.64.0.5）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Button(
                    onClick = {
                        authStore.setDeviceName(deviceName.ifBlank { "Android 端末" })
                        authStore.manualPcIp = manualIp
                        authStore.pcTailscaleIp = tailscaleIp
                        savedMessage = "設定を保存しました"
                        pcClient.reconnectNow()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("入力内容を保存して再接続")
                }

                if (savedMessage != null) {
                    Text(
                        text = savedMessage!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        // モバイル回線（5G＋Tailscale）時の同期モード（3択）
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "モバイル回線（5G＋Tailscale）時の同期モード",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                AuthStore.MeteredSyncMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = meteredSyncMode == mode,
                                onClick = {
                                    meteredSyncMode = mode
                                    authStore.meteredSyncMode = mode
                                    onMeteredSyncModeChanged(mode)
                                    pcClient.notifyNetworkStatus()
                                },
                                role = Role.RadioButton,
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        RadioButton(
                            selected = meteredSyncMode == mode,
                            onClick = null,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = mode.label,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = mode.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        // 常駐サービス設定
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "バックグラウンド常駐サービス",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "PC からのファイル・APK 受信や自動接続を常時待機します",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = serviceEnabled,
                        onCheckedChange = { checked ->
                            serviceEnabled = checked
                            authStore.serviceEnabled = checked
                            onServiceToggle(checked)
                        },
                    )
                }
            }
        }

        // ユニバーサルクリップボード同期設定
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "ユニバーサルクリップボード同期",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "PC とスマホ間でテキスト・画像を自動同期し、アプリ復帰時にも変化を送信します",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = clipboardSyncEnabled,
                        onCheckedChange = { checked ->
                            clipboardSyncEnabled = checked
                            authStore.clipboardSyncEnabled = checked
                        },
                    )
                }
            }
        }

        // 通知ミラーリング・OTP 連携設定
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "通知ミラーリング・認証コード連携",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "通知アクセス権限",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (hasNotificationAccess) "許可済み" else "未許可（通知の転送には許可が必要です）",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hasNotificationAccess) Color(0xFF15803D) else MaterialTheme.colorScheme.error,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    },
                                )
                            }
                        },
                    ) {
                        Text("権限設定を開く")
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "通知ミラーリング",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "受信通知・OTP 認証コードを PC へ転送し、簡易返信に対応します",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = notificationMirrorEnabled,
                        onCheckedChange = { checked ->
                            notificationMirrorEnabled = checked
                            authStore.notificationMirrorEnabled = checked
                        },
                    )
                }

                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "転送対象の範囲",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    listOf(
                        AuthStore.FILTER_MODE_ALL to "すべてのアプリ",
                        AuthStore.FILTER_MODE_ALLOWLIST to "許可アプリ限定",
                    ).forEach { (modeValue, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = notificationFilterMode == modeValue,
                                    onClick = {
                                        notificationFilterMode = modeValue
                                        authStore.notificationFilterMode = modeValue
                                    },
                                    role = Role.RadioButton,
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = notificationFilterMode == modeValue,
                                onClick = null,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(text = label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }

                if (notificationFilterMode == AuthStore.FILTER_MODE_ALLOWLIST) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = packageInput,
                            onValueChange = { packageInput = it },
                            label = { Text("パッケージ名（例 jp.naver.line.android）") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = {
                                val pkg = packageInput.trim()
                                if (pkg.isNotEmpty()) {
                                    val updated = (authStore.allowedNotificationPackages + pkg).toSortedSet()
                                    authStore.allowedNotificationPackages = updated
                                    allowedPackages = updated.toList()
                                    packageInput = ""
                                }
                            },
                            enabled = packageInput.isNotBlank(),
                        ) {
                            Icon(Icons.Default.Add, contentDescription = "追加")
                        }
                    }

                    if (allowedPackages.isEmpty()) {
                        Text(
                            text = "許可パッケージが未登録のため通知は転送されません",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            allowedPackages.forEach { pkg ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = pkg,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(
                                        onClick = {
                                            val updated = (authStore.allowedNotificationPackages - pkg).toSortedSet()
                                            authStore.allowedNotificationPackages = updated
                                            allowedPackages = updated.toList()
                                        },
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "削除",
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // PC からのスマホ画面操作（PayPay 両立・ワイヤレス ADB 案内＋ユーザー補助）
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "PC からのスマホ画面操作・シームレスカーソル",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "※ PayPay や銀行アプリ等はユーザー補助が ON だと利用制限が出るため、通常は OFF のままにし、PC 側の「ワイヤレス ADB / scrcpy（UHID）」を使うのがおすすめです。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "ワイヤレスデバッグ設定",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "開発者向けオプション → ワイヤレスデバッグを ON にして PC と連携できます",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            val openedDev = runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    },
                                )
                                true
                            }.getOrDefault(false)
                            if (!openedDev) {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        },
                                    )
                                }
                            }
                        },
                    ) {
                        Text("開発者オプション")
                    }
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "ユーザー補助サービス（代替モード）",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (hasAccessibilityAccess) {
                                "ON（PayPay 等で制限が出る場合は OFF にしてください）"
                            } else {
                                "OFF（PayPay 等の金融アプリを問題なく使える推奨状態です）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hasAccessibilityAccess) MaterialTheme.colorScheme.error else Color(0xFF15803D),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    },
                                )
                            }
                        },
                    ) {
                        Text("ユーザー補助設定")
                    }
                }
            }
        }

        // ペアリング・セキュリティ情報
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "端末・ペアリング情報",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "端末 ID: ${authStore.getOrCreateDeviceId()}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "自端末 TLS 指紋: ${deviceFingerprint.take(16)}...",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (isPaired) {
                    Text(
                        text = "ペアリング先 PC: ${authStore.pcName ?: "-"}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "PC TLS 指紋: ${authStore.pcCertFingerprint?.take(16) ?: "-"}...",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Text(
                        text = "状態: 未ペアリング",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onOpenPairing,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (isPaired) "再ペアリング" else "ペアリングする")
                    }
                    if (isPaired) {
                        Button(
                            onClick = { showUnpairDialog = true },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("ペアリング解除")
                        }
                    }
                }
            }
        }
    }

    if (showUnpairDialog) {
        AlertDialog(
            onDismissRequest = { showUnpairDialog = false },
            title = { Text("ペアリングを解除しますか？") },
            text = { Text("保存されている PC 情報と認証トークンを削除します。再度連携するには QR ペアリングが必要です。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnpairDialog = false
                        authStore.clearPairing()
                        manualIp = ""
                        tailscaleIp = ""
                        pcClient.reconnectNow()
                        onPairingCleared()
                    },
                ) {
                    Text("解除する", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnpairDialog = false }) {
                    Text("キャンセル")
                }
            },
        )
    }
}
