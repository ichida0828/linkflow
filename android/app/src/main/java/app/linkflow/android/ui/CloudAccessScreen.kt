package app.linkflow.android.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.CardGiftcard
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.SubscriptionBilling
import app.linkflow.android.ui.theme.LinkFlowTheme

private const val PAGE_MAIN = "main"
private const val PAGE_CODE = "code"

/**
 * 外出先の画面（公開版）。買う前・使っているとき・無料コードの入力の 3 つ。
 * 購入の状態は [billing]、無料コードは [authStore] に保存する（保存の形は今までどおり）。
 */
@Composable
internal fun CloudAccessPages(
    authStore: AuthStore,
    pcClient: PcClient,
    billing: SubscriptionBilling,
    onBack: () -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(PAGE_MAIN) }
    BackHandler(enabled = page == PAGE_CODE) { page = PAGE_MAIN }
    if (page == PAGE_CODE) {
        FreeCodePage(authStore = authStore, pcClient = pcClient, onBack = { page = PAGE_MAIN })
    } else {
        CloudMainPage(
            authStore = authStore,
            billing = billing,
            onBack = onBack,
            onEnterCode = { page = PAGE_CODE },
        )
    }
}

@Composable
private fun CloudMainPage(
    authStore: AuthStore,
    billing: SubscriptionBilling,
    onBack: () -> Unit,
    onEnterCode: () -> Unit,
) {
    val context = LocalContext.current
    val extra = LinkFlowTheme.extra
    val state by billing.state.collectAsState()
    val hasFreeCode = authStore.freeCode != null
    val active = cloudAccessActive(state.status, hasFreeCode)
    val subscribed = state.status == SubscriptionBilling.Status.ACTIVE
    val offer = purchaseOffer(state)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SubHeader(title = "外出先", onBack = onBack)

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (active) {
                // 使っているとき
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(start = 4.dp),
                ) {
                    Box(Modifier.size(10.dp).background(extra.ok, CircleShape))
                    Text(text = "使えます", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = extra.okText)
                }
                ListCard(
                    rows = listOf(
                        {
                            ListRow(
                                icon = Icons.Outlined.MonitorHeart,
                                label = "状態",
                                value = if (subscribed) "定期購入中" else "無料コード入力済み",
                                valueColor = MaterialTheme.colorScheme.onSurface,
                            )
                        },
                        {
                            ListRow(
                                icon = Icons.Default.Check,
                                label = "使っているもの",
                                value = if (subscribed) "定期購入" else "無料コード",
                                valueColor = MaterialTheme.colorScheme.onSurface,
                            )
                        },
                    ),
                )
            } else {
                // 買う前
                LfCard(radius = 22.dp) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        IconBox(
                            Icons.Outlined.Cloud,
                            extra.priSoft,
                            extra.priText,
                            size = 56.dp,
                            iconSize = 30.dp,
                            radius = 18.dp,
                        )
                        Text(text = "外出先でもつなぐ", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = "Wi-Fi の外でも PC とつながります。",
                            fontSize = 14.sp,
                            color = extra.mute,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                ListCard(
                    rows = buildList<@Composable () -> Unit> {
                        // 無料期間は、Google Play がこの人に使えると返したときだけ出す
                        if (offer.trialLabel != null) {
                            add {
                                ListRow(
                                    icon = Icons.Outlined.CardGiftcard,
                                    label = "最初の ${offer.trialLabel}",
                                    value = "無料",
                                    valueColor = extra.okText,
                                )
                            }
                        }
                        add {
                            ListRow(
                                icon = Icons.Outlined.Schedule,
                                label = if (offer.trialLabel != null) "そのあと" else "価格",
                                value = state.priceText ?: "確認中",
                                valueColor = extra.mute,
                            )
                        }
                    },
                )
            }

            // 同一 Wi-Fi とテザリングは、いつでも無料
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 4.dp),
            ) {
                Icon(Icons.Outlined.Wifi, contentDescription = null, tint = extra.ok, modifier = Modifier.size(18.dp))
                Icon(
                    Icons.Outlined.WifiTethering,
                    contentDescription = null,
                    tint = extra.tethering.color,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "同一 Wi-Fi とテザリングは、いつでも無料です",
                    fontSize = 13.sp,
                    color = extra.mute,
                )
            }
            state.message?.let {
                Text(text = it, fontSize = 13.sp, color = extra.mute, modifier = Modifier.padding(horizontal = 4.dp))
            }
        }

        // 下のボタン
        if (subscribed) {
            val manageUrl = billing.manageSubscriptionUrl()
            if (manageUrl != null) {
                LfButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(manageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    },
                    height = 52.dp,
                    radius = 16.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    LfButtonIcon(Icons.AutoMirrored.Outlined.OpenInNew)
                    LfButtonLabel("購入の管理（Google Play）", size = 15)
                }
            }
        } else {
            if (!active) {
                // 自動で請求されること・価格・期間・解約のしかたは、押す前に必ず見える場所に出す
                offer.terms?.let {
                    Text(
                        text = it,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    )
                }
                LfButton(
                    onClick = { (context as? Activity)?.let { billing.launchPurchase(it) } },
                    enabled = offer.terms != null && state.status != SubscriptionBilling.Status.PENDING,
                    height = 52.dp,
                    radius = 16.dp,
                    container = MaterialTheme.colorScheme.primary,
                    content = MaterialTheme.colorScheme.onPrimary,
                    border = null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    LfButtonIcon(Icons.Outlined.Cloud)
                    LfButtonLabel(offer.buttonLabel, size = 15)
                }
            }
            LfButton(
                onClick = onEnterCode,
                height = 52.dp,
                radius = 16.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                LfButtonIcon(Icons.Outlined.Keyboard)
                LfButtonLabel(if (hasFreeCode) "無料コードを変える" else "無料コードを入れる", size = 15)
            }
        }
    }
}

@Composable
private fun FreeCodePage(
    authStore: AuthStore,
    pcClient: PcClient,
    onBack: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    var code by remember { mutableStateOf(authStore.freeCode.orEmpty()) }
    var message by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SubHeader(title = "無料コード", onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = "無料コードをお持ちの場合は入れてください。", fontSize = 14.sp, color = extra.mute)
            LfTextField(
                value = code,
                onValueChange = {
                    code = it
                    message = null
                },
                placeholder = "XXXX-XXXX-XXXX-XXXX",
                height = 56.dp,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                contentDescription = "無料コード",
                modifier = Modifier.fillMaxWidth(),
            )
            Text(text = "16 文字。ハイフンはなくても入れられます。", fontSize = 12.sp, color = extra.mute)
            Text(
                text = "コードは、最初に使ったこのスマホにだけ結び付きます。",
                fontSize = 12.sp,
                color = extra.mute,
            )
            message?.let {
                Text(
                    text = it,
                    fontSize = 14.sp,
                    color = extra.priText,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        Spacer(Modifier.height(0.dp))
        LfButton(
            onClick = {
                authStore.freeCode = code
                code = authStore.freeCode.orEmpty()
                // 資格が変わったので、中継へつなぎ直す
                pcClient.onEntitlementChanged()
                if (code.isEmpty()) {
                    message = "無料コードを消しました"
                } else {
                    onBack()
                }
            },
            enabled = code.isNotBlank() || authStore.freeCode != null,
            height = 52.dp,
            radius = 16.dp,
            container = MaterialTheme.colorScheme.primary,
            content = MaterialTheme.colorScheme.onPrimary,
            border = null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            LfButtonIcon(Icons.Default.Check)
            LfButtonLabel(if (code.isBlank()) "コードを消す" else "有効にする", size = 15)
        }
    }
}
