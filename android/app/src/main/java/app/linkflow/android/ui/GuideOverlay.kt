package app.linkflow.android.ui

import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.BuildConfig
import app.linkflow.android.ui.theme.LinkFlowTheme
import coil.compose.AsyncImage
import kotlin.math.roundToInt

/**
 * ガイドで明るくする場所などを、本物の画面から案内へ伝える入れ物（位置はウィンドウ座標）。
 * 段が変わるたびに新しく作る。
 */
@Stable
internal class GuideTarget {
    /** 触ってもらう場所。まだ画面が出ていないときは null */
    var bounds by mutableStateOf<Rect?>(null)

    /** 写真の枚数。読み込み終えるまで null */
    var photoCount by mutableStateOf<Int?>(null)

    /** 指の動きの見本に使う写真と、その場所 */
    var samplePhoto by mutableStateOf<Uri?>(null)
    var sampleBounds by mutableStateOf<Rect?>(null)

    /** 失敗した写真をもう一度送る（写真の id を渡す） */
    var resend: ((String) -> Unit)? = null
}

/** この部品の場所を、ガイドで明るくする場所として伝える */
internal fun Modifier.guideTarget(target: GuideTarget?): Modifier =
    if (target == null) this else onGloballyPositioned { target.bounds = it.boundsInWindow() }

/** 案内のボタンを押したときの動き */
internal class GuideActions(
    val onQuit: () -> Unit,
    val onNext: () -> Unit,
    val onRequestPermission: () -> Unit,
    val onResend: () -> Unit,
    val onReconnect: () -> Unit,
    val onOpenCloud: () -> Unit,
    val onLater: () -> Unit,
)

private val FilmColor = Color(0xA808090E)

/** 本物の画面の上に、暗い膜・明るい穴・指の動きの見本・下の案内を重ねる。穴の外は押せない */
@Composable
internal fun GuideOverlay(
    step: GuideStep,
    panel: GuidePanel,
    target: GuideTarget,
    failureText: String,
    /** 触っている間・触ったあとは、見本を消す */
    showHint: Boolean,
    actions: GuideActions,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(Size.Zero) }
    var panelTop by remember { mutableStateOf(Float.MAX_VALUE) }

    val hasHole = when (panel) {
        GuidePanel.PHOTO, GuidePanel.SENT, GuidePanel.FAILED,
        GuidePanel.PAD, GuidePanel.MIRROR, GuidePanel.PRESENT,
        -> true
        else -> false
    }
    val pad = with(density) { 10.dp.toPx() }
    val gap = with(density) { 12.dp.toPx() }
    // 小さい画面では、明るい場所が案内の下に隠れないように切り詰める
    val hole = target.bounds?.takeIf { hasHole && size.width > 0f }?.let { b ->
        val r = b.translate(-origin).inflate(pad)
        Rect(
            left = r.left.coerceAtLeast(0f),
            top = r.top.coerceAtLeast(0f),
            right = r.right.coerceAtMost(size.width),
            bottom = minOf(r.bottom, panelTop - gap, size.height),
        ).takeIf { it.width > 0f && it.height > 0f }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned {
                origin = it.positionInWindow()
                size = Size(it.size.width.toFloat(), it.size.height.toFloat())
            },
    ) {
        // 触っても下の画面に届かないようにする板（穴のまわりの 4 枚。穴がなければ全面）
        if (hole == null) {
            Box(Modifier.fillMaxSize().blockTouches())
        } else {
            Blocker(Rect(0f, 0f, size.width, hole.top))
            Blocker(Rect(0f, hole.bottom, size.width, size.height))
            Blocker(Rect(0f, hole.top, hole.left, hole.bottom))
            Blocker(Rect(hole.right, hole.top, size.width, hole.bottom))
        }

        Canvas(Modifier.fillMaxSize()) {
            if (hole == null) {
                drawRect(FilmColor)
            } else {
                val radius = CornerRadius(26.dp.toPx())
                val round = Path().apply { addRoundRect(RoundRect(hole, radius)) }
                val film = Path().apply {
                    fillType = PathFillType.EvenOdd
                    addRect(Rect(Offset.Zero, this@Canvas.size))
                    addRoundRect(RoundRect(hole, radius))
                }
                drawPath(film, FilmColor)
                drawPath(round, Color.White, style = Stroke(3.dp.toPx()))
            }
        }

        if (hole != null && showHint) {
            when (panel) {
                GuidePanel.PHOTO -> PhotoHint(target, origin)
                GuidePanel.PAD -> SwipeHint(hole)
                GuidePanel.MIRROR -> TapHint(hole)
                GuidePanel.PRESENT -> WaveHint(hole)
                else -> Unit
            }
        }

        GuidePanelCard(
            step = step,
            panel = panel,
            failureText = failureText,
            actions = actions,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, bottom = 16.dp)
                .onGloballyPositioned { panelTop = it.boundsInWindow().top - origin.y },
        )
    }
}

/** 触った合図をここで受け止め、下に重なった画面へ渡さない（中のボタンは今までどおり押せる） */
private fun Modifier.blockTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent()
    }
}

@Composable
private fun Blocker(rect: Rect) {
    if (rect.width <= 0f || rect.height <= 0f) return
    val density = LocalDensity.current
    Box(
        Modifier
            .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
            .size(with(density) { rect.width.toDp() }, with(density) { rect.height.toDp() })
            .blockTouches(),
    )
}

/* ---------- 指の動きの見本 ---------- */

/** 0→1 を繰り返す時計 */
@Composable
private fun hintClock(millis: Int, mode: RepeatMode = RepeatMode.Restart): Float {
    val transition = rememberInfiniteTransition(label = "guideHint")
    val value by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(millis, easing = LinearEasing), mode),
        label = "guideHintClock",
    )
    return value
}

private fun smooth(t: Float): Float = t.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }

/** 白い丸に入った指。[center] は案内の中の座標 */
@Composable
private fun Finger(center: Offset, scale: Float = 1f, alpha: Float = 1f) {
    val half = with(LocalDensity.current) { 29.dp.toPx() }
    Box(
        modifier = Modifier
            .offset { IntOffset((center.x - half).roundToInt(), (center.y - half).roundToInt()) }
            .size(58.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            }
            .shadow(6.dp, CircleShape)
            .background(Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Outlined.TouchApp,
            contentDescription = null,
            tint = Color(0xFF1450C8),
            modifier = Modifier.size(30.dp),
        )
    }
}

private fun DrawScope.arrow(path: Path) {
    val style = { width: Float -> Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round) }
    // 明るい写真の上でも見えるよう、薄い影のような縁を付ける
    drawPath(path, Color(0x66000000), style = style(8.dp.toPx()))
    drawPath(path, Color.White, style = style(5.dp.toPx()))
}

/** 写真をつまんで、上の枠まで動かす見本 */
@Composable
private fun PhotoHint(target: GuideTarget, origin: Offset) {
    val photo = target.sampleBounds?.translate(-origin) ?: return
    val top = target.bounds?.translate(-origin)?.top ?: return
    val t = hintClock(2600)
    val density = LocalDensity.current
    // 長押し → 上へ → 枠の上で少し止まる
    val move = smooth((t - 0.22f) / 0.5f)
    val end = Offset(photo.center.x, top + with(density) { 46.dp.toPx() })
    val at = Offset(photo.center.x, photo.center.y + (end.y - photo.center.y) * move)
    val fade = if (t > 0.9f) (1f - t) / 0.1f else 1f
    val side = photo.width * 1.04f

    Canvas(Modifier.fillMaxSize()) {
        val x = photo.right + 14.dp.toPx()
        val head = 12.dp.toPx()
        val y1 = top + 30.dp.toPx()
        arrow(
            Path().apply {
                moveTo(x, photo.center.y)
                lineTo(x, y1)
                moveTo(x - head, y1 + head)
                lineTo(x, y1)
                lineTo(x + head, y1 + head)
            },
        )
    }
    AsyncImage(
        model = target.samplePhoto,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .offset { IntOffset((at.x - side / 2).roundToInt(), (at.y - side / 2).roundToInt()) }
            .size(with(density) { side.toDp() })
            .graphicsLayer {
                rotationZ = -3f * move
                alpha = fade
            }
            .shadow(10.dp, RoundedCornerShape(16.dp))
            .background(LinkFlowTheme.extra.surface2, RoundedCornerShape(16.dp))
            .border(3.dp, Color.White, RoundedCornerShape(16.dp)),
    )
    Finger(at + Offset(side * 0.32f, side * 0.32f), scale = if (t < 0.22f) 0.88f else 1f, alpha = fade)
}

/** 指を左右になぞる見本 */
@Composable
private fun SwipeHint(hole: Rect) {
    val t = smooth(hintClock(1100, RepeatMode.Reverse))
    // 下に並ぶ左右クリックのボタンと、中の説明の文字に重ならない高さ
    val y = hole.top + hole.height * 0.24f
    val c = Offset(hole.center.x, y)
    Canvas(Modifier.fillMaxSize()) {
        val head = 12.dp.toPx()
        val from = 62.dp.toPx()
        val to = 112.dp.toPx()
        listOf(-1f, 1f).forEach { s ->
            arrow(
                Path().apply {
                    moveTo(c.x + s * from, y)
                    lineTo(c.x + s * to, y)
                    moveTo(c.x + s * (to - head), y - head)
                    lineTo(c.x + s * to, y)
                    lineTo(c.x + s * (to - head), y + head)
                },
            )
        }
    }
    val range = with(LocalDensity.current) { 24.dp.toPx() }
    Finger(c + Offset((t - 0.5f) * 2 * range, 0f))
}

/** 映った画面を軽く触る見本 */
@Composable
private fun TapHint(hole: Rect) {
    val t = hintClock(1500)
    val press = if (t < 0.2f) smooth(t / 0.2f) else 1f - smooth((t - 0.2f) / 0.2f)
    val center = Offset(hole.center.x, hole.top + hole.height * 0.45f)
    Canvas(Modifier.fillMaxSize()) {
        val wave = ((t - 0.15f) / 0.6f).coerceIn(0f, 1f)
        if (wave > 0f && wave < 1f) {
            drawCircle(
                color = Color.White.copy(alpha = 1f - wave),
                radius = 29.dp.toPx() + 26.dp.toPx() * wave,
                center = center,
                style = Stroke(4.dp.toPx()),
            )
        }
    }
    Finger(center, scale = 1f - 0.14f * press)
}

/** 押したままスマホを左右に振る見本 */
@Composable
private fun WaveHint(hole: Rect) {
    val t = smooth(hintClock(900, RepeatMode.Reverse))
    val c = Offset(hole.center.x, hole.top + hole.height * 0.2f)
    Canvas(Modifier.fillMaxSize()) {
        fun x(s: Float, v: Float) = c.x + s * v.dp.toPx()
        fun y(v: Float) = c.y + v.dp.toPx()
        listOf(-1f, 1f).forEach { s ->
            arrow(
                Path().apply {
                    moveTo(x(s, 46f), y(-32f))
                    cubicTo(x(s, 66f), y(-14f), x(s, 66f), y(14f), x(s, 48f), y(32f))
                    moveTo(x(s, 62f), y(30f))
                    lineTo(x(s, 48f), y(32f))
                    lineTo(x(s, 47f), y(18f))
                },
            )
        }
    }
    val range = with(LocalDensity.current) { 12.dp.toPx() }
    Finger(c + Offset((t - 0.5f) * 2 * range, 0f), scale = 0.94f)
}

/* ---------- 下の案内 ---------- */

/** 5 段のうちの何段目かを示す線 */
@Composable
internal fun GuideProgressBar(number: Int, modifier: Modifier = Modifier) {
    val extra = LinkFlowTheme.extra
    Row(
        modifier = modifier.semantics { contentDescription = "$GUIDE_STEP_COUNT 段のうち $number 段目" },
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        repeat(GUIDE_STEP_COUNT) { i ->
            Box(
                Modifier
                    .weight(1f)
                    .height(5.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(if (i < number) MaterialTheme.colorScheme.primary else extra.line),
            )
        }
    }
}

/** 進み具合の線と「ガイドを終わる」 */
@Composable
internal fun GuideProgressRow(number: Int, onQuit: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GuideProgressBar(number, Modifier.weight(1f))
        Box(
            modifier = Modifier
                .height(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .semantics { role = Role.Button }
                .clickable(onClick = onQuit)
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("ガイドを終わる", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = LinkFlowTheme.extra.mute)
        }
    }
}

private class PanelText(val icon: ImageVector, val title: String, val text: String)

private fun panelText(panel: GuidePanel, failureText: String): PanelText = when (panel) {
    GuidePanel.PERMISSION -> PanelText(
        Icons.Outlined.PhotoLibrary, "写真を使えるようにする",
        "送る写真を選ぶために、写真へのアクセスを許可してください。",
    )
    GuidePanel.PHOTO -> PanelText(
        Icons.Outlined.PhotoLibrary, "写真を PC へ送る", "写真を長押しして、上の枠まで動かします。",
    )
    GuidePanel.SENT -> PanelText(Icons.Outlined.Check, "PC に届きました", "次は、スマホで PC を動かします。")
    GuidePanel.FAILED -> PanelText(Icons.Outlined.ErrorOutline, "送れませんでした", failureText)
    GuidePanel.NO_PHOTO -> PanelText(
        Icons.Outlined.PhotoLibrary, "使える写真がありません",
        "写真を撮るか許可すると、「送る」からいつでも送れます。",
    )
    GuidePanel.PAD -> PanelText(
        LinkFlowIcons.Pad, "スマホで PC を動かす", "1本指でなぞるとカーソル、2本指でスクロールします。",
    )
    GuidePanel.MIRROR -> PanelText(
        LinkFlowIcons.Mirror, "PC の画面をスマホで見る", "映った画面に触ると、PC をそのまま操作できます。",
    )
    GuidePanel.PRESENT -> PanelText(
        LinkFlowIcons.Present, "発表のポインターにする",
        "黒い所を押したままスマホを振ると、PC の画面で赤い点が動きます。",
    )
    GuidePanel.CUT -> PanelText(
        Icons.Outlined.ErrorOutline, "PC とつながっていません",
        "PC の LinkFlow を開いてください。つながると続きへ進みます。",
    )
    GuidePanel.CLOUD -> PanelText(
        Icons.Outlined.Cloud, "同一 Wi-Fi につないでください",
        "${cloudRequirementText(BuildConfig.BILLING_ENABLED)}。Wi-Fi につなぐと続きへ進みます。",
    )
}

@Composable
private fun GuidePanelCard(
    step: GuideStep,
    panel: GuidePanel,
    failureText: String,
    actions: GuideActions,
    modifier: Modifier = Modifier,
) {
    val extra = LinkFlowTheme.extra
    val content = panelText(panel, failureText)
    val (soft, tint) = when (panel) {
        GuidePanel.SENT -> extra.okSoft to extra.okText
        GuidePanel.FAILED, GuidePanel.CUT -> extra.errSoft to extra.errText
        GuidePanel.CLOUD -> extra.warnSoft to extra.warnText
        else -> extra.priSoft to extra.priText
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(16.dp, RoundedCornerShape(26.dp))
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(26.dp))
            .blockTouches()
            .semantics { paneTitle = "使い方ガイド" }
            .padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GuideProgressRow(step.number, actions.onQuit)
        Row(
            modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            IconBox(content.icon, background = soft, tint = tint, size = 48.dp, iconSize = 25.dp, radius = 14.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(content.title, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                Text(content.text, fontSize = 15.sp, lineHeight = 22.sp, color = extra.mute)
            }
        }
        if (panel != GuidePanel.SENT) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (panel) {
                    GuidePanel.PERMISSION -> {
                        GuideButton("スキップ", actions.onNext, primary = false)
                        GuideButton("許可へ進む", actions.onRequestPermission, Modifier.weight(1f))
                    }
                    GuidePanel.PHOTO -> GuideButton("スキップ", actions.onNext, Modifier.weight(1f), primary = false)
                    GuidePanel.FAILED -> {
                        GuideButton("スキップ", actions.onNext, primary = false)
                        GuideButton("もう一度送る", actions.onResend, Modifier.weight(1f), icon = Icons.Outlined.Refresh)
                    }
                    GuidePanel.NO_PHOTO -> GuideButton("スキップして次へ", actions.onNext, Modifier.weight(1f))
                    GuidePanel.PAD, GuidePanel.MIRROR, GuidePanel.PRESENT ->
                        GuideButton("できた", actions.onNext, Modifier.weight(1f))
                    GuidePanel.CUT -> {
                        GuideButton("スキップ", actions.onNext, primary = false)
                        GuideButton("再接続", actions.onReconnect, Modifier.weight(1f), icon = Icons.Outlined.Refresh)
                    }
                    GuidePanel.CLOUD -> {
                        GuideButton("外出先を見る", actions.onOpenCloud, primary = false)
                        GuideButton("あとで続ける", actions.onLater, Modifier.weight(1f))
                    }
                    GuidePanel.SENT -> Unit
                }
            }
        }
    }
}

/** ガイドのボタン。[primary] が false なら枠線だけ */
@Composable
internal fun GuideButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    icon: ImageVector? = null,
) {
    LfButton(
        onClick = onClick,
        height = 54.dp,
        radius = 18.dp,
        container = if (primary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
        content = if (primary) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        border = if (primary) null else LinkFlowTheme.extra.line,
        horizontalPadding = 16.dp,
        modifier = modifier,
    ) {
        if (icon != null) LfButtonIcon(icon)
        LfButtonLabel(label, size = if (primary) 16 else 15, weight = FontWeight.Bold)
    }
}
