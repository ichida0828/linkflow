package app.linkflow.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.ui.theme.LinkFlowTheme

/** 高さ・角丸を指定できる 1 行の入力欄（モックの input に合わせた見た目） */
@Composable
internal fun LfTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    height: Dp = 46.dp,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    contentDescription: String? = null,
) {
    val extra = LinkFlowTheme.extra
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        keyboardOptions = keyboardOptions,
        textStyle = TextStyle(
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = modifier
            .height(height)
            .then(if (contentDescription != null) Modifier.semantics { this.contentDescription = contentDescription } else Modifier),
        decorationBox = { inner ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(12.dp))
                    .background(containerColor)
                    .border(1.dp, extra.line, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(
                        text = placeholder,
                        color = extra.mute.copy(alpha = 0.8f),
                        fontSize = 16.sp,
                        maxLines = 1,
                    )
                }
                inner()
            }
        },
    )
}

/** 角丸の押せるボタン。見た目をモックの 1 つ 1 つのボタンに合わせるための共通部品 */
@Composable
internal fun LfButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 44.dp,
    radius: Dp = 12.dp,
    container: Color = MaterialTheme.colorScheme.surface,
    content: Color = MaterialTheme.colorScheme.onSurface,
    border: Color? = LinkFlowTheme.extra.line,
    enabled: Boolean = true,
    description: String? = null,
    horizontalPadding: Dp = 12.dp,
    body: @Composable RowScope.() -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(radius),
        color = container,
        contentColor = content,
        border = border?.let { BorderStroke(1.dp, it) },
        modifier = modifier
            .height(height)
            // 幅の指定（fillMaxWidth / weight / width）が無いときは中身の幅に合わせる。
            // 中の Row が fillMaxSize なので、これが無いと横並びの行を1つのボタンが占領する。
            .width(IntrinsicSize.Max)
            .semantics {
                role = Role.Button
                if (description != null) contentDescription = description
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            body()
        }
    }
}

@Composable
internal fun LfButtonIcon(icon: ImageVector, size: Dp = 18.dp) {
    Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(size))
}

@Composable
internal fun LfButtonLabel(text: String, size: Int = 14, weight: FontWeight = FontWeight.SemiBold) {
    Text(text = text, fontSize = size.sp, fontWeight = weight, maxLines = 1)
}

data class LfSegment(val label: String, val icon: ImageVector? = null)

/** 2〜3 個の選択肢を横に並べる切替（モックの背景付きセグメント） */
@Composable
internal fun LfSegmented(
    segments: List<LfSegment>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    segmentHeight: Dp = 38.dp,
    outerRadius: Dp = 14.dp,
    innerRadius: Dp = 10.dp,
    selectedColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val extra = LinkFlowTheme.extra
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(outerRadius))
            .background(extra.surface2)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        segments.forEachIndexed { index, segment ->
            val selected = index == selectedIndex
            Surface(
                onClick = { onSelect(index) },
                shape = RoundedCornerShape(innerRadius),
                color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
                contentColor = if (selected) selectedColor else extra.mute,
                modifier = Modifier
                    .weight(1f)
                    .height(segmentHeight)
                    .semantics {
                        role = Role.Tab
                        this.selected = selected
                    },
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (segment.icon != null) {
                        Icon(segment.icon, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                    Text(
                        text = segment.label,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** 枠線付きの角丸カード（設定の各カードなど） */
@Composable
internal fun LfCard(
    modifier: Modifier = Modifier,
    radius: Dp = 20.dp,
    container: Color = MaterialTheme.colorScheme.surface,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(radius),
        color = container,
        border = BorderStroke(1.dp, LinkFlowTheme.extra.line),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column { content() }
    }
}
