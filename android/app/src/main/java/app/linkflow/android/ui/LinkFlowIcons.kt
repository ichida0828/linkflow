package app.linkflow.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * モック（Main.dc.html）の SVG をそのまま移した専用アイコン。
 * 標準アイコンに無い形（マウスの左右・再生/一時停止など）だけをここに置く。
 * 色は Icon の tint で決まるので、ここでは黒で描く。
 */
internal object LinkFlowIcons {

    private fun build(
        name: String,
        strokes: List<String> = emptyList(),
        fills: List<String> = emptyList(),
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        fills.forEach { d ->
            addPath(pathData = addPathNodes(d), fill = SolidColor(Color.Black))
        }
        strokes.forEach { d ->
            addPath(
                pathData = addPathNodes(d),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
    }.build()

    private const val MOUSE_BODY = "M12 2.5a7 7 0 0 1 7 7v5a7 7 0 0 1-7 7a7 7 0 0 1-7-7v-5a7 7 0 0 1 7-7z"

    /** 左半分を塗ったマウス（左クリック） */
    val MouseLeft: ImageVector by lazy {
        build(
            "MouseLeft",
            strokes = listOf(MOUSE_BODY, "M5 10h14"),
            fills = listOf("M12 2.5V10H5V9.5A7 7 0 0 1 12 2.5z"),
        )
    }

    /** 右半分を塗ったマウス（右クリック） */
    val MouseRight: ImageVector by lazy {
        build(
            "MouseRight",
            strokes = listOf(MOUSE_BODY, "M5 10h14"),
            fills = listOf("M12 2.5V10H19V9.5A7 7 0 0 0 12 2.5z"),
        )
    }

    /** ダブルクリック（カーソルと波紋） */
    val DoubleClick: ImageVector by lazy {
        build(
            "DoubleClick",
            strokes = listOf(
                "M9 9l5 12 1.8-5.2L21 14z",
                "M7.2 2.2L8 5.1",
                "M5.1 8L2.2 7.2",
                "M14 4.1L12 6.2",
                "M6.2 12L4.1 14",
            ),
        )
    }

    /** ドラッグ固定（四方向の矢印） */
    val DragLock: ImageVector by lazy {
        build(
            "DragLock",
            strokes = listOf(
                "M5 9l-3 3 3 3",
                "M9 5l3-3 3 3",
                "M15 19l-3 3-3-3",
                "M19 9l3 3-3 3",
                "M2 12h20",
                "M12 2v20",
            ),
        )
    }

    val Enter: ImageVector by lazy {
        build("Enter", strokes = listOf("M9 10l-5 5 5 5", "M20 4v7a4 4 0 0 1-4 4H4"))
    }

    val Escape: ImageVector by lazy {
        build(
            "Escape",
            strokes = listOf("M21 12a9 9 0 1 1-18 0a9 9 0 0 1 18 0z", "M15 9l-6 6", "M9 9l6 6"),
        )
    }

    val AltTab: ImageVector by lazy {
        build(
            "AltTab",
            strokes = listOf(
                "M4 7h9a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2z",
                "M9 4h11a2 2 0 0 1 2 2v8",
                "M17 20l3-3-3-3",
            ),
        )
    }

    /** 再生と一時停止を合わせた形 */
    val PlayPause: ImageVector by lazy {
        build(
            "PlayPause",
            fills = listOf("M5 5v14l9-7z", "M15 5h2.4v14H15z", "M19 5h2.4v14H19z"),
        )
    }

    /** 書類スキャン */
    val Scan: ImageVector by lazy {
        build(
            "Scan",
            strokes = listOf(
                "M3 7V5a2 2 0 0 1 2-2h2",
                "M17 3h2a2 2 0 0 1 2 2v2",
                "M21 17v2a2 2 0 0 1-2 2h-2",
                "M7 21H5a2 2 0 0 1-2-2v-2",
                "M8.5 6.5h7a1 1 0 0 1 1 1v9a1 1 0 0 1-1 1h-7a1 1 0 0 1-1-1v-9a1 1 0 0 1 1-1z",
                "M10 10h4",
                "M10 13h4",
            ),
        )
    }

    /** 「PC へ送る」トレイと上矢印 */
    val SendToPc: ImageVector by lazy {
        build(
            "SendToPc",
            strokes = listOf(
                "M5 12h14a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2z",
                "M12 15V3",
                "M8 7l4-4 4 4",
            ),
        )
    }

    /** リモコンのパッド切替アイコン */
    val Pad: ImageVector by lazy {
        build(
            "Pad",
            strokes = listOf(
                "M6 4h12a3 3 0 0 1 3 3v10a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3V7a3 3 0 0 1 3-3z",
                "M3 15h18",
                "M12 15v5",
            ),
        )
    }

    /** リモコンのミラー切替アイコン */
    val Mirror: ImageVector by lazy {
        build(
            "Mirror",
            strokes = listOf(
                "M5 4h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z",
                "M8 21h8",
                "M12 17v4",
            ),
        )
    }

    /** リモコンの発表切替アイコン（スクリーンと脚） */
    val Present: ImageVector by lazy {
        build(
            "Present",
            strokes = listOf(
                "M3 4h18",
                "M5 4v10a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1V4",
                "M12 15v4",
                "M9 21l3-2 3 2",
            ),
        )
    }

    val Moon: ImageVector by lazy {
        build("Moon", strokes = listOf("M21 13A9 9 0 1 1 11 3a7 7 0 0 0 10 10z"))
    }
}
