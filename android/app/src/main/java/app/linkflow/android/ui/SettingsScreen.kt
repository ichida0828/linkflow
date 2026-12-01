package app.linkflow.android.ui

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.PcClient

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
    var deviceName by remember { mutableStateOf(authStore.getDeviceName()) }
    var manualIp by remember { mutableStateOf(authStore.manualPcIp.orEmpty()) }
    var tailscaleIp by remember { mutableStateOf(authStore.pcTailscaleIp.orEmpty()) }
    var meteredSyncMode by remember { mutableStateOf(authStore.meteredSyncMode) }
    var serviceEnabled by remember { mutableStateOf(authStore.serviceEnabled) }
    var savedMessage by remember { mutableStateOf<String?>(null) }
    var showUnpairDialog by remember { mutableStateOf(false) }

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
