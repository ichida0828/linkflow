package app.linkflow.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.ui.theme.LinkFlowTheme
import kotlinx.coroutines.launch

private class GuideCard(val icon: ImageVector, val title: String, val body: String)

private val guideCards = listOf(
    GuideCard(
        Icons.Default.Link,
        "LinkFlow へようこそ",
        "スマホと PC をつないで、写真・ファイル・クリップボード・通知をやり取りできます。",
    ),
    GuideCard(
        Icons.Default.QrCodeScanner,
        "PC とつなぐ",
        "PC 版の「設定 → ペアリング」に出る QR コードを、このアプリで読み取ります。コードを貼り付けてもつながります。",
    ),
    GuideCard(
        Icons.Default.Wifi,
        "あとは自動でつながる",
        "同じ Wi-Fi、テザリング、暗号化した中継の順に自動で切り替わります。外出先でも使えます。",
    ),
)

private const val GUIDE_PAGE_COUNT = 4

/** 初回起動の使い方ガイド（全画面）。スキップ・あとで・はじめる は onClose、ペアリングへ進むは onOpenPairing */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun OnboardingScreen(
    isPaired: Boolean,
    onClose: () -> Unit,
    onOpenPairing: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    val pagerState = rememberPagerState { GUIDE_PAGE_COUNT }
    val scope = rememberCoroutineScope()
    val isLast = pagerState.currentPage == GUIDE_PAGE_COUNT - 1

    BackHandler(onBack = onClose)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.CenterEnd,
        ) {
            if (!isLast) {
                Text(
                    text = "スキップ",
                    color = extra.mute,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .semantics { role = Role.Button }
                        .clickable(onClick = onClose)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) { index ->
            if (index < guideCards.size) {
                val card = guideCards[index]
                GuidePage(icon = card.icon, title = card.title) {
                    Text(
                        text = card.body,
                        color = extra.mute,
                        fontSize = 15.sp,
                        lineHeight = 23.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                GuidePage(icon = null, title = "画面の紹介") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        TabGuideRow(Icons.Outlined.PhotoLibrary, "送る", "写真やファイルを選んで PC へ送れます。書類のスキャンもできます。")
                        TabGuideRow(Icons.Outlined.Download, "受け取る", "PC でコピーした文字や、PC から届いたファイルを見て開けます。")
                        TabGuideRow(Icons.Outlined.TouchApp, "操作する", "スマホを PC のタッチパッドやキーボードにできます。PC の画面のミラー表示や発表モードもあります。")
                        TabGuideRow(Icons.Outlined.Settings, "設定", "接続先や通知などの設定ができます。このガイドもここから開けます。")
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(GUIDE_PAGE_COUNT) { i ->
                    val current = pagerState.currentPage == i
                    Box(
                        modifier = Modifier
                            .height(8.dp)
                            .width(if (current) 24.dp else 8.dp)
                            .clip(CircleShape)
                            .background(if (current) MaterialTheme.colorScheme.primary else extra.line),
                    )
                }
            }
            when {
                !isLast -> PrimaryAction("次へ") {
                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                }
                isPaired -> PrimaryAction("はじめる", onClose)
                else -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "あとで",
                        color = extra.mute,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .semantics { role = Role.Button }
                            .clickable(onClick = onClose)
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    )
                    PrimaryAction("ペアリングへ進む", onOpenPairing)
                }
            }
        }
    }
}

@Composable
private fun PrimaryAction(label: String, onClick: () -> Unit) {
    LfButton(
        onClick = onClick,
        container = MaterialTheme.colorScheme.primary,
        content = MaterialTheme.colorScheme.onPrimary,
        border = null,
        horizontalPadding = 18.dp,
    ) { LfButtonLabel(label, size = 15) }
}

@Composable
private fun GuidePage(
    icon: ImageVector?,
    title: String,
    content: @Composable () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(112.dp)
                    .clip(RoundedCornerShape(32.dp))
                    .background(extra.priSoft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = extra.priText, modifier = Modifier.size(56.dp))
            }
            Spacer(Modifier.height(32.dp))
        }
        Text(
            text = title,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(if (icon != null) 14.dp else 24.dp))
        content()
    }
}

@Composable
private fun TabGuideRow(icon: ImageVector, name: String, description: String) {
    val extra = LinkFlowTheme.extra
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(extra.surface2)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(extra.priSoft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = extra.priText, modifier = Modifier.size(24.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
            Text(description, fontSize = 13.sp, color = extra.mute, lineHeight = 19.sp)
        }
    }
}
