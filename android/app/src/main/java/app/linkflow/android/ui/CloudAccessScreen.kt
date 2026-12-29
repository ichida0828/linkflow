package app.linkflow.android.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.CardGiftcard
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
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
    // 何も選んでいないうちは、先頭（月払い）を選んだことにする
    var planId by rememberSaveable { mutableStateOf<String?>(null) }
    val plan = state.plans.firstOrNull { it.id == planId } ?: state.plans.firstOrNull()
    val offer = purchaseOffer(plan)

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
                ListCard(
                    rows = listOf(
                        {
                            ListRow(
                                icon = Icons.Default.Check,
                                label = if (subscribed) "定期購入中" else "無料コード入力済み",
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
                // 無料期間は、Google Play がこの人に使えると返したときだけ出す
                offer.trialLabel?.let { label ->
                    ListCard(rows = listOf({ ListRow(icon = Icons.Outlined.CardGiftcard, label = label) }))
                }
                if (plan == null) {
                    ListCard(
                        rows = listOf({
                            ListRow(icon = Icons.Outlined.Schedule, label = "価格", value = "確認中", valueColor = extra.mute)
                        }),
                    )
                } else {
                    LfCard(radius = 22.dp) {
                        Column(Modifier.selectableGroup()) {
                            state.plans.forEachIndexed { index, item ->
                                if (index > 0) ListDivider()
                                PlanRow(
                                    plan = item,
                                    savingPercent = planSavingPercent(item, state.plans),
                                    selected = item.id == plan.id,
                                    onSelect = { planId = item.id },
                                )
                            }
                        }
                    }
                }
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
                val canStart = offer.terms != null && state.status != SubscriptionBilling.Status.PENDING
                LfButton(
                    onClick = { if (plan != null) (context as? Activity)?.let { billing.launchPurchase(it, plan.id) } },
                    enabled = canStart,
                    height = 52.dp,
                    radius = 16.dp,
                    container = MaterialTheme.colorScheme.primary,
                    content = MaterialTheme.colorScheme.onPrimary,
                    border = null,
                    modifier = Modifier.fillMaxWidth().dimmedUnless(canStart),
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

/** 月払い・年払いを選ぶ 1 行 */
@Composable
private fun PlanRow(
    plan: SubscriptionBilling.Plan,
    savingPercent: Int?,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(
                selectedColor = MaterialTheme.colorScheme.primary,
                unselectedColor = extra.off,
            ),
        )
        Text(text = planLabel(plan), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = savingPercent?.let { "$it% お得" }.orEmpty(),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = extra.okText,
            modifier = Modifier.weight(1f),
        )
        Text(text = plan.priceText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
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
        val action = freeCodeAction(input = code, saved = authStore.freeCode)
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
            enabled = action.enabled,
            height = 52.dp,
            radius = 16.dp,
            container = MaterialTheme.colorScheme.primary,
            content = MaterialTheme.colorScheme.onPrimary,
            border = null,
            modifier = Modifier.fillMaxWidth().dimmedUnless(action.enabled),
        ) {
            LfButtonIcon(Icons.Default.Check)
            LfButtonLabel(action.label, size = 15)
        }
    }
}

/** 押せないボタンを薄く見せる */
private fun Modifier.dimmedUnless(enabled: Boolean): Modifier = if (enabled) this else alpha(0.4f)
