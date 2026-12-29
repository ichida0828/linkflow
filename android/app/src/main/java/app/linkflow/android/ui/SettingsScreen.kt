package app.linkflow.android.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Policy
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.linkflow.android.BuildConfig
import app.linkflow.android.R
import app.linkflow.android.data.FeedbackSender
import app.linkflow.android.data.AppUpdater
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.NoAppUpdater
import app.linkflow.android.data.NoSubscriptionBilling
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.Protocol
import app.linkflow.android.data.SubscriptionBilling
import app.linkflow.android.service.LinkFlowNotificationListener
import app.linkflow.android.ui.theme.LinkFlowTheme
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(
    authStore: AuthStore,
    pcClient: PcClient,
    billing: SubscriptionBilling = NoSubscriptionBilling(),
    updater: AppUpdater = NoAppUpdater(),
    deviceFingerprint: String,
    isPaired: Boolean,
    history: List<PcClient.TransferHistoryItem>,
    onServiceToggle: (Boolean) -> Unit,
    onMeteredSyncModeChanged: (AuthStore.MeteredSyncMode) -> Unit = {},
    onOpenPairing: () -> Unit,
    onPairingCleared: () -> Unit,
    onOpenOnboarding: () -> Unit = {},
    backEnabled: Boolean = true,
    resetSignal: Int = 0,
    /** 外から開いてほしい詳細（お知らせの「外出先」など）。開いたら [onExternalSubConsumed] で知らせる */
    externalSub: String? = null,
    onExternalSubConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val extra = LinkFlowTheme.extra

    var subName by rememberSaveable { mutableStateOf<String?>(null) }
    var lastResetSignal by remember { mutableIntStateOf(resetSignal) }
    LaunchedEffect(resetSignal) {
        if (resetSignal != lastResetSignal) {
            lastResetSignal = resetSignal
            subName = null
        }
    }
    LaunchedEffect(externalSub) {
        if (externalSub != null) {
            subName = externalSub
            onExternalSubConsumed()
        }
    }
    val sub = subName?.let { n -> SettingsSub.entries.firstOrNull { it.name == n } }

    var deviceName by remember { mutableStateOf(authStore.getDeviceName()) }
    var manualIp by remember { mutableStateOf(authStore.manualPcIp.orEmpty()) }
    var relayEnabled by remember { mutableStateOf(authStore.relayEnabled) }
    var relayUrl by remember { mutableStateOf(authStore.relayUrl) }
    var meteredSyncMode by remember { mutableStateOf(authStore.meteredSyncMode) }
    var serviceEnabled by remember { mutableStateOf(authStore.serviceEnabled) }
    var clipboardSyncEnabled by remember { mutableStateOf(authStore.clipboardSyncEnabled) }
    var photoListEnabled by remember { mutableStateOf(authStore.photoListEnabled) }
    var notificationMirrorEnabled by remember { mutableStateOf(authStore.notificationMirrorEnabled) }
    var notificationFilterMode by remember { mutableStateOf(authStore.notificationFilterMode) }
    var allowedPackages by remember { mutableStateOf(authStore.allowedNotificationPackages.toList().sorted()) }
    var pointerSensitivity by remember { mutableFloatStateOf(authStore.pointerSensitivity) }
    var hasNotificationAccess by remember {
        mutableStateOf(LinkFlowNotificationListener.isNotificationAccessEnabled(context))
    }
    var notificationConsent by remember { mutableStateOf(authStore.notificationConsentGiven) }
    var showNotificationConsent by rememberSaveable { mutableStateOf(false) }
    // 公開版は、アプリ内の説明に同意するまで「許可済み」と扱わない
    val notificationReady = notificationAccessReady(
        hasNotificationAccess = hasNotificationAccess,
        consentRequired = BuildConfig.STORE_EDITION,
        consentGiven = notificationConsent,
    )
    val openNotificationAccessSettings: () -> Unit = {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }
    var savedMessage by remember { mutableStateOf<String?>(null) }
    var showUnpairDialog by remember { mutableStateOf(false) }

    // 複数 PC：登録済みの一覧とアクティブ PC。個別解除の確認対象
    val activePcId by pcClient.activePcId.collectAsState()
    var pairedPcs by remember { mutableStateOf(authStore.getPairedPcs()) }
    LaunchedEffect(isPaired, activePcId) { pairedPcs = authStore.getPairedPcs() }
    var unpairTarget by remember { mutableStateOf<AuthStore.PairedPc?>(null) }

    // 外出先の通信の利用資格：購入状態と無料コード
    val billingState by billing.state.collectAsState()
    var freeCode by remember { mutableStateOf(authStore.freeCode.orEmpty()) }
    var cloudMessage by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { billing.refresh() }

    val scrollState = rememberScrollState()
    LaunchedEffect(subName) { scrollState.scrollTo(0) }
    // 中継先は PC ごとに違うので、PC を切り替えたら読み直す
    LaunchedEffect(activePcId) { relayUrl = authStore.relayUrl }
    LaunchedEffect(isPaired) {
        manualIp = authStore.manualPcIp.orEmpty()
        relayEnabled = authStore.relayEnabled
        relayUrl = authStore.relayUrl
    }

    // 詳細画面では戻るボタンで一覧へ戻る
    BackHandler(enabled = sub != null && sub != SettingsSub.CLOUD_PLAY && backEnabled) { subName = null }

    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotificationAccess = LinkFlowNotificationListener.isNotificationAccessEnabled(context)
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
        }
    }

    // 外出先（公開版）は、戻る・見出しまで自分で持つ別の画面
    if (sub == SettingsSub.CLOUD_PLAY) {
        CloudAccessPages(
            authStore = authStore,
            pcClient = pcClient,
            billing = billing,
            onBack = { subName = null },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (sub == null) {
            // ===== 一覧 =====
            PageTitle(text = "設定")

            val notifValue = notificationRowValue(notificationMirrorEnabled, notificationReady)
            val cloudValue = cloudRowValue(billingState.status, authStore.freeCode != null)

            @Composable
            fun primaryRow(item: SettingsSub) {
                val icon = when (item) {
                    SettingsSub.DEVICE -> Icons.Outlined.Link
                    SettingsSub.TRANSFER -> Icons.Outlined.Folder
                    SettingsSub.NOTIF -> Icons.Outlined.Notifications
                    SettingsSub.OPERATE -> Icons.Outlined.TouchApp
                    SettingsSub.PHONE -> Icons.Outlined.PhoneAndroid
                    SettingsSub.CLOUD_PLAY -> Icons.Outlined.Cloud
                    SettingsSub.APP -> Icons.Outlined.Settings
                    SettingsSub.GUIDE -> Icons.AutoMirrored.Outlined.HelpOutline
                    SettingsSub.FEEDBACK -> Icons.Outlined.Email
                }
                val value = when (item) {
                    SettingsSub.DEVICE -> deviceCountLabel(pairedPcs.size)
                    SettingsSub.NOTIF -> notifValue.text
                    SettingsSub.OPERATE -> pointerSensitivityLabel(pointerSensitivity)
                    SettingsSub.PHONE -> "β"
                    SettingsSub.CLOUD_PLAY -> cloudValue
                    else -> null
                }
                val warn = item == SettingsSub.NOTIF && notifValue.needsPermission
                ListRow(
                    icon = icon,
                    label = item.title,
                    value = value,
                    valueIcon = if (warn) Icons.Outlined.WarningAmber else null,
                    valueColor = if (warn) extra.warnText else extra.mute,
                    iconBackground = if (warn) extra.warnSoft else extra.priSoft,
                    iconTint = if (warn) extra.warnText else extra.priText,
                    onClick = {
                        if (item == SettingsSub.GUIDE) onOpenOnboarding() else subName = item.name
                    },
                )
            }

            ListCard(
                rows = primarySettingsList(BuildConfig.BETA_FEATURES, BuildConfig.BILLING_ENABLED)
                    .map { item -> @Composable { primaryRow(item) } },
            )
            ListCard(
                rows = secondarySettingsList().map { item -> @Composable { primaryRow(item) } },
            )
        } else {
            // ===== 詳細 =====
            SubHeader(title = sub.title, onBack = { subName = null })

            when (sub) {
                SettingsSub.DEVICE -> {
                    // ペアリング済みの PC（同時につなぐのは選んだ 1 台だけ）
                    if (pairedPcs.isNotEmpty()) {
                        SectionLabel("ペアリング済みの PC（同時につなぐのは選んだ 1 台だけ）")
                        LfCard(radius = 22.dp) {
                            Column {
                                pairedPcs.forEachIndexed { index, pc ->
                                    if (index > 0) RowDivider()
                                    val isActive = pc.pcId == activePcId
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 56.dp)
                                            .padding(start = 16.dp, end = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(if (isActive) extra.ok else extra.off),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = pc.pcName.ifBlank { "PC" },
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = if (isActive) "接続先" else "待機中",
                                                fontSize = 12.sp,
                                                color = extra.mute,
                                            )
                                        }
                                        if (!isActive) {
                                            LfButton(
                                                onClick = { pcClient.switchActivePc(pc.pcId) },
                                                height = 48.dp,
                                                horizontalPadding = 12.dp,
                                                description = "${pc.pcName.ifBlank { "PC" }} に切り替える",
                                            ) { LfButtonLabel("切り替え", size = 13) }
                                        }
                                        LfButton(
                                            onClick = { unpairTarget = pc },
                                            height = 48.dp,
                                            container = Color.Transparent,
                                            content = extra.danger,
                                            border = null,
                                            horizontalPadding = 12.dp,
                                            description = "${pc.pcName.ifBlank { "PC" }} のペアリングを解除",
                                        ) { LfButtonLabel("解除", size = 13) }
                                    }
                                }
                            }
                        }
                    }
                    LfButton(
                        onClick = onOpenPairing,
                        height = 52.dp,
                        radius = 16.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        LfButtonIcon(Icons.Default.Add)
                        LfButtonLabel(if (isPaired) "端末を追加（QR ペアリング）" else "ペアリングする", size = 15)
                    }
                    if (isPaired && pairedPcs.size >= 2) {
                        LfButton(
                            onClick = { showUnpairDialog = true },
                            height = 52.dp,
                            radius = 16.dp,
                            content = extra.danger,
                            modifier = Modifier.fillMaxWidth(),
                        ) { LfButtonLabel("すべてのペアリングを解除", size = 15) }
                    }

                    // PC アドレス・外出先の自動接続（クラウド中継）
                    SectionLabel("PC アドレス")
                    LfCard(radius = 22.dp) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            LabeledField(
                                label = "このスマホの表示名",
                                value = deviceName,
                                onValueChange = {
                                    deviceName = it
                                    savedMessage = null
                                },
                            )
                            LabeledField(
                                label = "PC の手動 IP（任意・例 192.168.1.10）",
                                value = manualIp,
                                placeholder = "自動検出を使用中",
                                onValueChange = {
                                    manualIp = it
                                    savedMessage = null
                                },
                            )
                            SwitchRow(
                                label = "外出先の自動接続（クラウド中継）",
                                description = "同じ Wi-Fi にいないとき E2E 暗号化中継サーバー経由で自動接続します",
                                checked = relayEnabled,
                                onCheckedChange = { checked ->
                                    relayEnabled = checked
                                    authStore.relayEnabled = checked
                                    savedMessage = null
                                    pcClient.onRelaySettingsChanged()
                                },
                            )
                            LabeledField(
                                label = "中継サーバー URL（既定設定済み・自前サーバー可）",
                                value = relayUrl,
                                placeholder = AuthStore.DEFAULT_RELAY_URL,
                                onValueChange = {
                                    relayUrl = it
                                    savedMessage = null
                                },
                            )
                            LfButton(
                                onClick = {
                                    val trimmedRelayUrl = relayUrl.trim()
                                    if (trimmedRelayUrl.isNotEmpty() &&
                                        Protocol.normalizeHttpUrl(trimmedRelayUrl) == null
                                    ) {
                                        savedMessage = "中継サーバー URL は http:// または https:// で始まる有効な URL を入力してください"
                                        return@LfButton
                                    }
                                    authStore.setDeviceName(deviceName.ifBlank { "Android 端末" })
                                    authStore.manualPcIp = manualIp
                                    authStore.relayEnabled = relayEnabled
                                    authStore.relayUrl = trimmedRelayUrl
                                    relayUrl = authStore.relayUrl
                                    savedMessage = "設定を保存しました"
                                    pcClient.reconnectNow()
                                },
                                height = 48.dp,
                                container = MaterialTheme.colorScheme.primary,
                                content = MaterialTheme.colorScheme.onPrimary,
                                border = null,
                                modifier = Modifier.fillMaxWidth(),
                            ) { LfButtonLabel("入力内容を保存して再接続") }
                            if (savedMessage != null) {
                                Text(
                                    text = savedMessage!!,
                                    fontSize = 13.sp,
                                    color = extra.priText,
                                )
                            }
                        }
                    }

                    // 端末・ペアリング情報
                    SectionLabel("端末・ペアリング情報")
                    val infoRows = buildList {
                        add("端末 ID" to authStore.getOrCreateDeviceId())
                        add("自端末 TLS 指紋" to "${deviceFingerprint.take(16)}...")
                        if (isPaired) {
                            add("ペアリング先 PC" to (authStore.pcName ?: "-"))
                            add("PC TLS 指紋" to "${authStore.pcCertFingerprint?.take(16) ?: "-"}...")
                        } else {
                            add("状態" to "未ペアリング")
                        }
                    }
                    LfCard(radius = 22.dp) {
                        Column {
                            infoRows.forEachIndexed { index, (label, value) ->
                                if (index > 0) RowDivider()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Text(text = label, fontSize = 14.sp)
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        text = value,
                                        fontSize = 13.sp,
                                        color = extra.mute,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(2f, fill = false),
                                    )
                                }
                            }
                        }
                    }

                    // Git 版: 外出先の通信（無料コードの任意入力）をここに残す
                    if (deviceDetailHasFreeCode(BuildConfig.BILLING_ENABLED)) {
                        SectionLabel(SettingsSubCloudTitle)
                        LfCard(radius = 22.dp) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = cloudAccessDescription(BuildConfig.BILLING_ENABLED),
                                    fontSize = 13.sp,
                                    color = extra.mute,
                                )
                                LabeledField(
                                    label = "無料コード",
                                    value = freeCode,
                                    placeholder = "XXXX-XXXX-XXXX-XXXX",
                                    onValueChange = {
                                        freeCode = it
                                        cloudMessage = null
                                    },
                                )
                                Text(
                                    text = "コードは、最初に使ったこのスマホにだけ結び付きます。",
                                    fontSize = 13.sp,
                                    color = extra.mute,
                                )
                                LfButton(
                                    onClick = {
                                        authStore.freeCode = freeCode
                                        freeCode = authStore.freeCode.orEmpty()
                                        cloudMessage = if (freeCode.isEmpty()) "無料コードを消しました" else "無料コードを保存しました"
                                        // 資格が変わったので、中継へつなぎ直す
                                        pcClient.onEntitlementChanged()
                                    },
                                    height = 48.dp,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { LfButtonLabel("無料コードを保存") }
                                cloudMessage?.let {
                                    Text(text = it, fontSize = 13.sp, color = extra.priText)
                                }
                            }
                        }
                    }
                }

                SettingsSub.TRANSFER -> {
                    // 以前は接続シートにあった「URL を PC のブラウザで開く」
                    SectionLabel("URL を PC のブラウザで開く")
                    UrlSendCard(pcClient = pcClient)

                    SectionLabel("モバイル回線時の同期")
                    LfCard(radius = 22.dp) {
                        Column(modifier = Modifier.selectableGroup()) {
                            AuthStore.MeteredSyncMode.entries.forEachIndexed { index, mode ->
                                if (index > 0) RowDivider()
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
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    RadioButton(
                                        selected = meteredSyncMode == mode,
                                        onClick = null,
                                        colors = RadioButtonDefaults.colors(
                                            selectedColor = MaterialTheme.colorScheme.primary,
                                            unselectedColor = extra.off,
                                        ),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(text = mode.label, fontWeight = FontWeight.Medium)
                                        Text(text = mode.description, fontSize = 13.sp, color = extra.mute)
                                    }
                                }
                            }
                        }
                    }

                    // 公開版: 最初の説明で選んだ「最近の写真」を、あとから変えられるようにする
                    if (BuildConfig.STORE_EDITION) {
                        LfCard(radius = 22.dp) {
                            SwitchRow(
                                label = "最近の写真を PC に表示",
                                description = "スクリーンショットを含む最近の写真を、ペアリングした PC の一覧に出します。オフでも、選んだ写真は送れます",
                                checked = photoListEnabled,
                                onCheckedChange = { checked ->
                                    photoListEnabled = checked
                                    authStore.photoListEnabled = checked
                                },
                            )
                        }
                    }

                    SectionLabel("送受信履歴")
                    HistoryList(history)
                }

                SettingsSub.NOTIF -> {
                    LfCard(radius = 22.dp) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("通知アクセス権限")
                                    Text(
                                        text = when {
                                            notificationReady -> "許可済み"
                                            hasNotificationAccess -> "説明の確認と同意が必要です"
                                            else -> "未許可（通知の転送には許可が必要です）"
                                        },
                                        fontSize = 13.sp,
                                        color = if (notificationReady) extra.okText else extra.warnText,
                                    )
                                }
                                LfButton(
                                    onClick = {
                                        if (BuildConfig.STORE_EDITION && !notificationConsent) {
                                            showNotificationConsent = true
                                        } else {
                                            openNotificationAccessSettings()
                                        }
                                    },
                                    height = 48.dp,
                                    container = Color.Transparent,
                                    horizontalPadding = 14.dp,
                                ) { LfButtonLabel("権限設定を開く", size = 13) }
                            }
                            RowDivider()
                            SwitchRow(
                                label = "通知ミラーリング",
                                description = "受信通知・OTP 認証コードを PC へ転送し、簡易返信に対応します（音楽・動画再生やサイレント通知は除外）",
                                checked = notificationMirrorEnabled,
                                onCheckedChange = { checked ->
                                    notificationMirrorEnabled = checked
                                    authStore.notificationMirrorEnabled = checked
                                },
                            )
                            RowDivider()
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(text = "転送対象の範囲", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                LfSegmented(
                                    segments = listOf(LfSegment("すべてのアプリ"), LfSegment("選んだアプリだけ")),
                                    selectedIndex = if (notificationFilterMode == AuthStore.FILTER_MODE_ALLOWLIST) 1 else 0,
                                    onSelect = { index ->
                                        val value = if (index == 1) AuthStore.FILTER_MODE_ALLOWLIST else AuthStore.FILTER_MODE_ALL
                                        notificationFilterMode = value
                                        authStore.notificationFilterMode = value
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    segmentHeight = 44.dp,
                                    outerRadius = 12.dp,
                                    innerRadius = 9.dp,
                                )

                                if (notificationFilterMode == AuthStore.FILTER_MODE_ALLOWLIST) {
                                    NotificationAppPicker(
                                        selected = allowedPackages.toSet(),
                                        onChange = { updated ->
                                            authStore.allowedNotificationPackages = updated
                                            allowedPackages = updated.toList().sorted()
                                        },
                                    )
                                }
                            }
                        }
                    }
                    // クリップボード同期（以前の「クリップボード・常駐」の前半）
                    LfCard(radius = 22.dp) {
                        SwitchRow(
                            label = "ユニバーサルクリップボード同期",
                            description = "PC とスマホ間でテキスト・画像を自動同期し、アプリ復帰時にも変化を送信します",
                            checked = clipboardSyncEnabled,
                            onCheckedChange = { checked ->
                                clipboardSyncEnabled = checked
                                authStore.clipboardSyncEnabled = checked
                            },
                        )
                    }
                }

                SettingsSub.OPERATE -> {
                    LfCard(radius = 22.dp) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(text = "ポインタ感度", fontSize = 15.sp)
                            Slider(
                                value = pointerSensitivity,
                                onValueChange = {
                                    pointerSensitivity = it
                                    authStore.pointerSensitivity = it
                                },
                                valueRange = 0.5f..3.0f,
                                colors = SliderDefaults.colors(
                                    thumbColor = MaterialTheme.colorScheme.primary,
                                    activeTrackColor = MaterialTheme.colorScheme.primary,
                                    inactiveTrackColor = extra.surface2,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { stateDescription = "${String.format(Locale.US, "%.1f", pointerSensitivity)} 倍" },
                            )
                            Text(
                                text = pointerSensitivityLabel(pointerSensitivity),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                                modifier = Modifier.width(44.dp),
                            )
                        }
                    }
                }

                SettingsSub.PHONE -> {
                    LfCard(radius = 22.dp) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("ワイヤレスデバッグ設定（β版機能）")
                                Text(
                                    text = "開発者向けオプション → ワイヤレスデバッグを ON",
                                    fontSize = 13.sp,
                                    color = extra.mute,
                                )
                            }
                            LfButton(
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
                                height = 48.dp,
                                container = Color.Transparent,
                                horizontalPadding = 14.dp,
                            ) { LfButtonLabel("開発者オプション", size = 13) }
                        }
                    }
                }

                SettingsSub.APP -> {
                    LfCard(radius = 22.dp) {
                        SwitchRow(
                            label = "バックグラウンド常駐サービス",
                            description = "PC からのファイル受信や自動接続を常時待機します",
                            checked = serviceEnabled,
                            onCheckedChange = { checked ->
                                serviceEnabled = checked
                                authStore.serviceEnabled = checked
                                onServiceToggle(checked)
                            },
                        )
                    }
                    if (updater.supported) UpdateCard(updater)
                    // 公開した URL を入れるまでは出さない（build.gradle.kts の PRIVACY_POLICY_URL）
                    if (BuildConfig.PRIVACY_POLICY_URL.isNotBlank()) {
                        ListCard(
                            rows = listOf(
                                {
                                    ListRow(
                                        icon = Icons.Outlined.Policy,
                                        label = "プライバシーポリシー",
                                        onClick = {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.PRIVACY_POLICY_URL))
                                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                                )
                                            }
                                        },
                                    )
                                },
                            ),
                        )
                    }
                    Text(
                        text = "LinkFlow ${BuildConfig.VERSION_NAME}",
                        fontSize = 12.sp,
                        color = extra.mute,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                SettingsSub.FEEDBACK -> {
                    FeedbackForm(authStore = authStore, pcClient = pcClient)
                }

                // 外出先（公開版）は上で別の画面として開く。ガイドは一覧から直接開く
                SettingsSub.CLOUD_PLAY, SettingsSub.GUIDE -> Unit
            }
        }
    }

    if (showNotificationConsent) {
        NotificationConsentDialog(
            onAgree = {
                showNotificationConsent = false
                authStore.notificationConsentGiven = true
                notificationConsent = true
                if (!hasNotificationAccess) openNotificationAccessSettings()
            },
            onDecline = { showNotificationConsent = false },
        )
    }

    unpairTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { unpairTarget = null },
            title = { Text("${target.pcName.ifBlank { "この PC" }} のペアリングを解除しますか？") },
            text = { Text("この PC の情報と認証トークンを削除します。ほかの PC のペアリングはそのまま残ります。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        unpairTarget = null
                        pcClient.removePairedPc(target.pcId)
                        pairedPcs = authStore.getPairedPcs()
                        if (pairedPcs.isEmpty()) {
                            manualIp = ""
                            relayUrl = authStore.relayUrl
                            onPairingCleared()
                        }
                    },
                ) {
                    Text("解除する", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { unpairTarget = null }) {
                    Text("キャンセル")
                }
            },
        )
    }

    if (showUnpairDialog) {
        AlertDialog(
            onDismissRequest = { showUnpairDialog = false },
            title = { Text("すべてのペアリングを解除しますか？") },
            text = { Text("保存されているすべての PC 情報と認証トークンを削除します。再度連携するには QR ペアリングが必要です。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnpairDialog = false
                        pcClient.removeAllPairedPcs()
                        manualIp = ""
                        relayUrl = authStore.relayUrl
                        pairedPcs = authStore.getPairedPcs()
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

/**
 * 通知へのアクセスを許可する前の説明（公開版）。何を・どこへ・何のために送るかを示して同意を得る。
 * 戻るボタンや枠の外を押して閉じたときは、同意とは扱わない。
 */
@Composable
private fun NotificationConsentDialog(onAgree: () -> Unit, onDecline: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDecline,
        title = { Text("スマホの通知を PC へ送ります") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "通知を PC に表示して返信できるように、LinkFlow はほかのアプリの通知を読み取り、" +
                        "ペアリングした PC へ送ります。アプリを閉じている間や、使っていない間も送ります。",
                )
                Text("送るもの：アプリ名、通知の題名と本文、届いた時刻。メッセージの内容や、ログイン用の認証コードも含みます。")
                Text("送り先：ペアリングした PC だけです。外出先では暗号化して中継サーバーを通し、開発者は中身を読めません。")
                Text("送るアプリは選べます。この画面の「通知ミラーリング」をオフにすると、いつでも止められます。")
            }
        },
        confirmButton = { TextButton(onClick = onAgree) { Text("同意する") } },
        dismissButton = { TextButton(onClick = onDecline) { Text("同意しない") } },
    )
}

private const val SettingsSubCloudTitle = "外出先の通信"

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = LinkFlowTheme.extra.mute,
        modifier = Modifier.padding(start = 4.dp, top = 4.dp),
    )
}

@Composable
private fun RowDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(LinkFlowTheme.extra.line),
    )
}

@Composable
private fun LabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = label, fontSize = 13.sp, color = LinkFlowTheme.extra.mute)
        LfTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            containerColor = MaterialTheme.colorScheme.background,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
            contentDescription = label,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** アプリの更新（Git 版だけ） */
@Composable
private fun UpdateCard(updater: AppUpdater) {
    val state by updater.state.collectAsState()
    var autoCheck by remember { mutableStateOf(updater.autoCheckEnabled) }
    val row = updateRowText(state, BuildConfig.VERSION_NAME)
    val working = state.phase == AppUpdater.Phase.CHECKING || state.phase == AppUpdater.Phase.DOWNLOADING
    ListCard(
        rows = listOf(
            {
                ListRow(
                    icon = Icons.Outlined.SystemUpdate,
                    label = row.label,
                    value = row.value,
                    showChevron = !working,
                    onClick = if (working) {
                        null
                    } else if (state.phase == AppUpdater.Phase.AVAILABLE) {
                        { updater.downloadAndInstall() }
                    } else {
                        { updater.check() }
                    },
                )
            },
            {
                SwitchRow(
                    label = "自動で更新を確認",
                    description = "新しい版が出ていないか、GitHub を 1 日 1 回確認します",
                    checked = autoCheck,
                    onCheckedChange = { checked ->
                        autoCheck = checked
                        updater.autoCheckEnabled = checked
                    },
                )
            },
        ),
    )
    if (row.note != null) {
        Text(
            text = row.note,
            fontSize = 12.sp,
            color = LinkFlowTheme.extra.mute,
            modifier = Modifier
                .padding(horizontal = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun SwitchRow(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label)
            Text(text = description, fontSize = 13.sp, color = extra.mute)
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = extra.off,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
private fun HistoryList(history: List<PcClient.TransferHistoryItem>) {
    val extra = LinkFlowTheme.extra
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    LfCard {
        if (history.isEmpty()) {
            Text(
                text = "まだ送受信の履歴はありません",
                fontSize = 14.sp,
                color = extra.mute,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            Column {
                history.forEachIndexed { index, item ->
                    if (index > 0) RowDivider()
                    val outgoing = item.direction == PcClient.Direction.OUTGOING
                    val chipBg = when {
                        !item.success -> MaterialTheme.colorScheme.errorContainer
                        outgoing -> extra.priSoft
                        else -> extra.okSoft
                    }
                    val chipInk = when {
                        !item.success -> MaterialTheme.colorScheme.error
                        outgoing -> extra.priText
                        else -> extra.ok
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(chipBg)
                                .semantics { stateDescription = item.direction.label },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (outgoing) "↑" else "↓",
                                color = chipInk,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${item.direction.label} / ${item.kindLabel}・${item.detail}",
                                fontSize = 13.sp,
                                color = if (item.success) extra.mute else MaterialTheme.colorScheme.error,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = timeFormat.format(Date(item.timestampMillis)),
                            fontSize = 13.sp,
                            color = extra.mute,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** 「ご意見を送る」の入力画面。送る内容は開発者だけが読む */
@Composable
private fun FeedbackForm(authStore: AuthStore, pcClient: PcClient) {
    val extra = LinkFlowTheme.extra
    val scope = rememberCoroutineScope()
    val connection by pcClient.connectionState.collectAsState()

    var message by rememberSaveable { mutableStateOf("") }
    var contact by rememberSaveable { mutableStateOf("") }
    var attachAppInfo by rememberSaveable { mutableStateOf(true) }
    var attachTransport by rememberSaveable { mutableStateOf(true) }
    var sending by remember { mutableStateOf(false) }
    var resultText by remember { mutableStateOf<String?>(null) }
    var resultIsError by remember { mutableStateOf(false) }

    val appInfo = FeedbackSender.AppInfo(
        appVersion = BuildConfig.VERSION_NAME,
        edition = BuildConfig.FLAVOR,
        device = Build.MODEL.orEmpty(),
        os = "Android " + Build.VERSION.RELEASE,
    )
    val transportValue = FeedbackSender.transportValue(connection.transport)
    val transportLabel = connection.transport.displayLabel
    val canSend = message.isNotBlank() && !sending
    val successText = stringResource(R.string.feedback_success)
    val messageLabel = stringResource(R.string.feedback_message_label)

    LfCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = messageLabel, fontSize = 13.sp, color = extra.mute)
            BasicTextField(
                value = message,
                onValueChange = { message = it.take(FeedbackSender.MAX_MESSAGE_LENGTH) },
                textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontSize = 16.sp),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 140.dp)
                    .semantics { contentDescription = messageLabel },
                decorationBox = { inner ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.background)
                            .border(1.dp, extra.line, RoundedCornerShape(12.dp))
                            .padding(14.dp),
                        contentAlignment = Alignment.TopStart,
                    ) {
                        if (message.isEmpty()) {
                            Text(
                                text = stringResource(R.string.feedback_message_placeholder),
                                color = extra.mute.copy(alpha = 0.8f),
                                fontSize = 16.sp,
                            )
                        }
                        inner()
                    }
                },
            )
            Text(
                text = "${message.length} / ${FeedbackSender.MAX_MESSAGE_LENGTH}",
                fontSize = 12.sp,
                color = extra.mute,
                modifier = Modifier.align(Alignment.End),
            )

            Text(text = stringResource(R.string.feedback_contact_label), fontSize = 13.sp, color = extra.mute)
            LfTextField(
                value = contact,
                onValueChange = { contact = it.take(FeedbackSender.MAX_CONTACT_LENGTH) },
                containerColor = MaterialTheme.colorScheme.background,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                contentDescription = stringResource(R.string.feedback_contact_label),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.feedback_contact_hint),
                fontSize = 12.sp,
                color = extra.mute,
            )
        }
    }

    LfCard {
        Column {
            SwitchRow(
                label = stringResource(R.string.feedback_attach_app_info),
                description = FeedbackSender.describeAppInfo(appInfo),
                checked = attachAppInfo,
                onCheckedChange = { attachAppInfo = it },
            )
            RowDivider()
            SwitchRow(
                label = stringResource(R.string.feedback_attach_transport),
                description = transportLabel,
                checked = attachTransport,
                onCheckedChange = { attachTransport = it },
            )
        }
    }

    Text(
        text = stringResource(R.string.feedback_note),
        fontSize = 12.sp,
        color = extra.mute,
        modifier = Modifier.padding(horizontal = 4.dp),
    )

    LfButton(
        onClick = {
            if (!canSend) return@LfButton
            sending = true
            resultText = null
            val body = FeedbackSender.buildJson(
                message = message,
                contact = contact,
                appInfo = if (attachAppInfo) appInfo else null,
                transport = if (attachTransport) transportValue else null,
            )
            scope.launch {
                // ご意見は開発者あて。PC ごとの中継先の設定には左右されない
                val result = FeedbackSender.send(AuthStore.DEFAULT_RELAY_URL, body)
                sending = false
                val error = FeedbackSender.errorMessage(result)
                if (error == null) {
                    message = ""
                    resultIsError = false
                    resultText = successText
                } else {
                    resultIsError = true
                    resultText = error
                }
            }
        },
        enabled = canSend,
        modifier = Modifier.fillMaxWidth(),
        container = MaterialTheme.colorScheme.primary,
        content = MaterialTheme.colorScheme.onPrimary,
        border = null,
    ) {
        if (sending) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.width(8.dp))
            LfButtonLabel(stringResource(R.string.feedback_sending), size = 15)
        } else {
            LfButtonLabel(stringResource(R.string.feedback_send), size = 15)
        }
    }

    resultText?.let {
        Text(
            text = it,
            fontSize = 14.sp,
            color = if (resultIsError) MaterialTheme.colorScheme.error else extra.priText,
            modifier = Modifier
                .padding(horizontal = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}
