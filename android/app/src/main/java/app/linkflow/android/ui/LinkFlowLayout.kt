package app.linkflow.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.ui.theme.LinkFlowTheme

private fun MainPage.icon(): ImageVector = when (this) {
    MainPage.SEND -> Icons.Outlined.FileUpload
    MainPage.RECEIVE -> Icons.Outlined.FileDownload
    MainPage.CONTROL -> Icons.Outlined.TouchApp
    MainPage.SETTINGS -> Icons.Outlined.Settings
}

/** 画面の下のナビ。アイコンだけで、選んでいるものは淡い青の丸背景。名前は読み上げ用に付ける */
@Composable
internal fun MainNavBar(
    selected: MainPage,
    onSelect: (MainPage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LinkFlowTheme.extra
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(extra.line))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .height(56.dp)
                .selectableGroup(),
        ) {
            MainPage.entries.forEach { page ->
                val isSelected = page == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = { onSelect(page) },
                        )
                        .semantics { contentDescription = page.label },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 64.dp, height = 36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(if (isSelected) extra.priSoft else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            page.icon(),
                            contentDescription = null,
                            tint = if (isSelected) extra.priText else extra.mute,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 各ページの大きな見出し（送る・受け取る・操作する・設定） */
@Composable
internal fun PageTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = 30.sp,
        lineHeight = 38.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier,
    )
}

/** 戻るボタン（押せる大きさは 48dp、見た目は設計書の角丸の四角） */
@Composable
internal fun BackButton(onClick: () -> Unit, modifier: Modifier = Modifier, onDark: Boolean = false) {
    val extra = LinkFlowTheme.extra
    Box(
        modifier = modifier
            .size(48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "戻る" },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (onDark) Color(0x33FFFFFF) else MaterialTheme.colorScheme.surface)
                .then(
                    if (onDark) Modifier else Modifier.border(1.dp, extra.line, RoundedCornerShape(12.dp)),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = null,
                tint = if (onDark) Color.White else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** 「戻る」＋見出しの行（設定の詳細・接続・外出先など） */
@Composable
internal fun SubHeader(title: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BackButton(onClick = onBack)
        Text(
            text = title,
            fontSize = 26.sp,
            lineHeight = 34.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 角丸の淡い色の箱に入れたアイコン（一覧の行の先頭・お知らせの先頭） */
@Composable
internal fun IconBox(
    icon: ImageVector,
    background: Color,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 36.dp,
    iconSize: Dp = 20.dp,
    radius: Dp = 11.dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(radius))
            .background(background),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(iconSize))
    }
}

/** 一覧の 1 行（アイコン・名前・値・>）。[onClick] が null なら押せない行 */
@Composable
internal fun ListRow(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    value: String? = null,
    valueIcon: ImageVector? = null,
    valueColor: Color = LinkFlowTheme.extra.mute,
    iconBackground: Color = LinkFlowTheme.extra.priSoft,
    iconTint: Color = LinkFlowTheme.extra.priText,
    showChevron: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val extra = LinkFlowTheme.extra
    val clickModifier = if (onClick != null) {
        Modifier.clickable(role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .then(clickModifier)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        IconBox(icon, iconBackground, iconTint)
        Text(
            text = label,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        if (value != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                // 値に重みを付けると右に空きが残り、矢印が右端に寄らないため、幅の上限だけ決める
                modifier = Modifier.widthIn(max = 200.dp),
            ) {
                if (valueIcon != null) {
                    Icon(valueIcon, contentDescription = null, tint = valueColor, modifier = Modifier.size(16.dp))
                }
                Text(
                    text = value,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = valueColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (showChevron && onClick != null) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = extra.mute,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** カードの中の区切り線 */
@Composable
internal fun ListDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(LinkFlowTheme.extra.line),
    )
}

/** 角丸の枠付きカードに行を並べる（行の間に区切り線） */
@Composable
internal fun ListCard(
    modifier: Modifier = Modifier,
    rows: List<@Composable () -> Unit>,
) {
    LfCard(modifier = modifier, radius = 22.dp) {
        rows.forEachIndexed { index, row ->
            if (index > 0) ListDivider()
            row()
        }
    }
}

/** 画面の下（接続チップの上）に重ねるお知らせの種類 */
internal enum class NoticeTone { ERROR, WARNING, SUCCESS }

/**
 * 画面の下に浮かべるお知らせ。[onDismiss] があれば右に × を出し、[onClick] があれば全体を押せる（>を出す）。
 * [subText] は小さい 2 行目。
 */
@Composable
internal fun BottomNotice(
    text: String,
    icon: ImageVector,
    tone: NoticeTone,
    modifier: Modifier = Modifier,
    subText: String? = null,
    onClick: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val extra = LinkFlowTheme.extra
    val (bg, fg) = when (tone) {
        NoticeTone.ERROR -> extra.errSoft to extra.errText
        NoticeTone.WARNING -> extra.warnSoft to extra.warnText
        NoticeTone.SUCCESS -> extra.okSoft to extra.okText
    }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, extra.line),
        shadowElevation = 6.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .then(
                    if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier,
                )
                .padding(start = 12.dp, end = if (onDismiss != null) 0.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            IconBox(icon, bg, fg, size = 40.dp, iconSize = 22.dp, radius = 12.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(text = text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                if (subText != null) {
                    Text(text = subText, fontSize = 12.sp, color = extra.mute)
                }
            }
            if (onDismiss != null) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .semantics { contentDescription = "お知らせを閉じる" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Close, contentDescription = null, tint = extra.mute, modifier = Modifier.size(20.dp))
                }
            } else if (onClick != null) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = extra.mute,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** アイコンだけの切り替え（操作する画面の上と下）。名前は読み上げ用に付ける。選んでいるものは白地・青の文字色 */
@Composable
internal fun LfIconSegmented(
    items: List<Pair<ImageVector, String>>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 48.dp,
) {
    val extra = LinkFlowTheme.extra
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(extra.surface2)
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items.forEachIndexed { index, (icon, name) ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(height)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) MaterialTheme.colorScheme.surface else Color.Transparent)
                    .then(
                        if (selected) Modifier.border(1.dp, extra.line, RoundedCornerShape(12.dp)) else Modifier,
                    )
                    .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(index) })
                    .semantics { contentDescription = name },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = if (selected) extra.priText else extra.mute,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}
