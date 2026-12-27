package app.linkflow.android.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import app.linkflow.android.data.PresentationAction
import app.linkflow.android.data.PresentationController
import app.linkflow.android.data.PresentationKeys
import app.linkflow.android.data.PresentationSettings
import app.linkflow.android.ui.theme.LinkFlowTheme
import kotlin.math.roundToInt

/**
 * リモコンの「発表」画面。スマホをレーザーポインターにして、スライドを前後に送る。
 * 画面を開いている間だけ本体ボタン（音量・シャッター等）を MainActivity から受け取る。
 */
@Composable
internal fun PresentationSection(
    isPaired: Boolean,
    controller: PresentationController,
    onPointerBusyChange: (Boolean) -> Unit,
    pointerPadModifier: Modifier = Modifier,
) {
    val extra = LinkFlowTheme.extra
    val settings = controller.settings
    val view = LocalView.current
    val haptic = LocalHapticFeedback.current

    val pointerActive by controller.pointerActive.collectAsState()
    val bindings by controller.bindings.collectAsState()
    val capturing by controller.capturing.collectAsState()
    val sensorSupported = controller.isSensorSupported

    var displayTarget by remember { mutableStateOf(settings.displayTarget) }
    var sensitivityDeg by remember { mutableFloatStateOf(settings.sensitivityDeg) }
    var showKeySettings by remember { mutableStateOf(false) }
    var overlayEnabled by remember { mutableStateOf(settings.overlayEnabled) }
    var quietNotifications by remember { mutableStateOf(settings.quietNotifications) }
    val context = LocalContext.current
    // 設定から戻ってきたら許可の状態を読み直す
    var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) overlayAllowed = Settings.canDrawOverlays(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 画面を開いている間だけ本体ボタンを受け取り、画面を消さない（消えると本体ボタンが届かない）。
    // 離れるときは必ずポインターを止める（controller.setScreenOpen(false) が laser_stop まで行う）
    DisposableEffect(controller) {
        controller.setScreenOpen(true)
        view.keepScreenOn = true
        onDispose {
            controller.setScreenOpen(false)
            view.keepScreenOn = false
            onPointerBusyChange(false)
        }
    }

    LaunchedEffect(pointerActive) { onPointerBusyChange(pointerActive) }

    // Android 16（targetSdk 36）以降は「戻る」が KeyEvent として届かないため、割り当て待ちの取り消しはここで受ける
    BackHandler(enabled = capturing != null) { controller.cancelCapture() }

    // 触覚フィードバック（押した瞬間・前へ/次へを送るたび）
    LaunchedEffect(controller) {
        controller.haptics.collect { kind ->
            when (kind) {
                PresentationController.Haptic.POINTER ->
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                // 出しっぱなしのポインターを消したときは、裏と同じく短く 2 回
                PresentationController.Haptic.POINTER_OFF -> {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    delay(90)
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                }
                PresentationController.Haptic.SLIDE ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!sensorSupported) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "この端末にはジャイロセンサーがありません。ポインターは使えませんが、前へ・次へは使えます。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        // 押している間ポインター。画面を見ずに親指で押さえられるよう広く取る
        val padEnabled = sensorSupported && isPaired
        Box(
            modifier = pointerPadModifier
                .fillMaxWidth()
                .height(300.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(if (pointerActive) extra.priSoft else extra.pad)
                .border(
                    width = 2.dp,
                    color = if (pointerActive) extra.priText else extra.padLine,
                    shape = RoundedCornerShape(20.dp),
                )
                .semantics {
                    contentDescription = "ポインター（押している間）"
                    stateDescription = if (pointerActive) "ポインター動作中" else "停止中"
                }
                .pointerInput(padEnabled) {
                    if (!padEnabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        controller.setTouchPressed(true)
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                                if (event.changes.none { it.pressed }) break
                            }
                        } finally {
                            controller.setTouchPressed(false)
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(24.dp),
            ) {
                Text(
                    text = when {
                        !sensorSupported -> "ポインターは使えません"
                        !isPaired -> "先に PC とペアリングしてください"
                        pointerActive -> "ポインター動作中"
                        else -> "押してポインター"
                    },
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (pointerActive) extra.priText else extra.padInk,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "押している間、スマホを振るとポインターが動きます",
                    fontSize = 13.sp,
                    color = if (pointerActive) extra.priText else extra.padMute,
                    textAlign = TextAlign.Center,
                )
            }
        }

        // 前へ・次へ
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LfButton(
                onClick = { controller.sendSlide(next = false) },
                height = 72.dp,
                radius = 16.dp,
                enabled = isPaired,
                description = "前へ（スライドを戻す）",
                modifier = Modifier.weight(1f),
            ) {
                LfButtonIcon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, size = 26.dp)
                LfButtonLabel("前へ", size = 18)
            }
            LfButton(
                onClick = { controller.sendSlide(next = true) },
                height = 72.dp,
                radius = 16.dp,
                enabled = isPaired,
                description = "次へ（スライドを送る）",
                container = extra.priSoft,
                content = extra.priText,
                border = null,
                modifier = Modifier.weight(1f),
            ) {
                LfButtonLabel("次へ", size = 18)
                LfButtonIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, size = 26.dp)
            }
        }

        // 出す画面
        LfCard {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(text = "ポインターを出す画面", fontSize = 15.sp)
                LfSegmented(
                    segments = listOf(LfSegment("外部画面"), LfSegment("メイン画面")),
                    selectedIndex = if (displayTarget == PresentationSettings.DISPLAY_PRIMARY) 1 else 0,
                    onSelect = {
                        displayTarget = if (it == 1) {
                            PresentationSettings.DISPLAY_PRIMARY
                        } else {
                            PresentationSettings.DISPLAY_EXTERNAL
                        }
                        settings.displayTarget = displayTarget
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "外部画面がないときは PC のメイン画面に出ます",
                    fontSize = 12.sp,
                    color = extra.mute,
                )
            }
        }

        // 感度
        LfCard {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val degLabel = "${sensitivityDeg.roundToInt()}°"
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "感度", fontSize = 15.sp, modifier = Modifier.weight(1f))
                    Text(text = "左右 $degLabel で画面の幅", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
                Slider(
                    value = sensitivityDeg,
                    onValueChange = { sensitivityDeg = it },
                    onValueChangeFinished = { settings.sensitivityDeg = sensitivityDeg },
                    valueRange = 15f..60f,
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = extra.surface2,
                    ),
                    modifier = Modifier.semantics { stateDescription = "左右 $degLabel で画面の幅" },
                )
                Text(
                    text = "角度が小さいほど、少し振るだけで大きく動きます",
                    fontSize = 12.sp,
                    color = extra.mute,
                )
            }
        }

        // 発表中は PC に LinkFlow の通知を出さない
        LfCard {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SwitchRow(text = "発表中は PC の通知を止める", checked = quietNotifications) {
                    quietNotifications = it
                    controller.setQuietNotifications(it)
                }
                Text(
                    text = "この画面を開いている間と、別のアプリの上のボタンで操作している間、PC に LinkFlow の通知を出しません。" +
                        "スマホの通知と、PC のほかのアプリの通知は止まりません",
                    fontSize = 12.sp,
                    color = extra.mute,
                )
            }
        }

        // 別のアプリの上に操作ボタンを重ねる
        LfCard {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SwitchRow(text = "別のアプリの上にボタンを表示する", checked = overlayEnabled) {
                    overlayEnabled = it
                    settings.overlayEnabled = it
                }
                Text(
                    text = "この画面を開いたまま原稿などのアプリに移ると、画面の端に操作ボタンが出ます。" +
                        "丸いボタンを押している間ポインター、上下のボタンで前へ・次へ。上のつまみで位置を動かせます。" +
                        "常駐サービスが OFF のときは使えません",
                    fontSize = 12.sp,
                    color = extra.mute,
                )
                if (overlayEnabled && !overlayAllowed) {
                    Text(
                        text = "「他のアプリの上に重ねて表示」の許可が必要です",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                    LfButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:" + context.packageName),
                                    ),
                                )
                            }
                        },
                        description = "重ねて表示を許可する設定を開く",
                    ) {
                        LfButtonLabel("許可する")
                    }
                }
            }
        }

        // 本体ボタンの割り当て（ダイアログだと本体ボタンが Activity に届かないため、画面内に出す）
        LfCard {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "本体ボタンの割り当て", fontSize = 15.sp, modifier = Modifier.weight(1f))
                    LfButton(
                        onClick = {
                            showKeySettings = !showKeySettings
                            if (!showKeySettings) controller.cancelCapture()
                        },
                        height = 36.dp,
                    ) { LfButtonLabel(if (showKeySettings) "閉じる" else "設定", size = 13) }
                }
                if (!showKeySettings) {
                    Text(
                        text = "初期設定は 音量−：ポインター、音量＋：次へ（すばやく 2 回で前へ）。シャッターなどにも割り当てられます",
                        fontSize = 12.sp,
                        color = extra.mute,
                    )
                } else {
                    PresentationAction.entries.forEach { action ->
                        KeyBindingRow(
                            action = action,
                            hint = when (action) {
                                PresentationAction.POINTER ->
                                    "1 回押すと表示、もう 1 回で消す。長押しの間だけ表示も可"
                                PresentationAction.NEXT ->
                                    if (bindings.prev == PresentationKeys.NONE) {
                                        "前へが割り当てなしのとき、2 回すばやく押すと前へ"
                                    } else {
                                        null
                                    }
                                PresentationAction.PREV ->
                                    if (bindings.prev == PresentationKeys.NONE) {
                                        "割り当てなしでも、次へを 2 回すばやく押すと前へになります"
                                    } else {
                                        null
                                    }
                            },
                            keyCode = bindings.keyFor(action),
                            waiting = capturing == action,
                            enabled = capturing == null || capturing == action,
                            onStart = { controller.startCapture(action) },
                            onCancel = { controller.cancelCapture() },
                            onClear = { controller.clearBinding(action) },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "初期設定は 音量−：ポインター、音量＋：次へ、前へ：割り当てなし",
                            fontSize = 12.sp,
                            color = extra.mute,
                            modifier = Modifier.weight(1f),
                        )
                        LfButton(
                            onClick = { controller.resetBindings() },
                            enabled = capturing == null,
                            height = 36.dp,
                        ) { LfButtonLabel("初期設定に戻す", size = 13) }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyBindingRow(
    action: PresentationAction,
    hint: String?,
    keyCode: Int,
    waiting: Boolean,
    enabled: Boolean,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onClear: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = action.label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = PresentationKeys.keyLabel(keyCode) { KeyEvent.keyCodeToString(it) },
                    fontSize = 13.sp,
                    color = extra.mute,
                )
                if (hint != null) {
                    Text(text = hint, fontSize = 12.sp, color = extra.mute)
                }
            }
            if (!waiting) {
                LfButton(onClick = onStart, enabled = enabled, height = 36.dp) {
                    LfButtonLabel("変更", size = 13)
                }
            }
        }
        if (waiting) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = extra.priSoft,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "割り当てたいボタンを押してください",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = extra.priText,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LfButton(onClick = onCancel, height = 36.dp) { LfButtonLabel("キャンセル", size = 13) }
                        LfButton(onClick = onClear, height = 36.dp) { LfButtonLabel("割り当てなしにする", size = 13) }
                    }
                }
            }
        }
    }
}

/** 行のどこを押しても切り替わる、文字とスイッチの行 */
@Composable
private fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text = text, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = LinkFlowTheme.extra.off,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}
