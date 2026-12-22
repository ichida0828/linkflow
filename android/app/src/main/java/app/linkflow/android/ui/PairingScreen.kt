package app.linkflow.android.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.linkflow.android.BuildConfig
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.Protocol
import app.linkflow.android.ui.theme.LinkFlowTheme
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import kotlinx.coroutines.launch

private const val MODE_INTRO = "intro"
private const val MODE_SCAN = "scan"
private const val MODE_TEXT = "text"
private const val MODE_GET_PC = "get_pc"

/**
 * PC とつなぐ。はじめて開いたとき（Phone-First）、QR を読み取る（Phone-Scan）、文字でつなぐ。
 * [onBack] が null のときは戻る先がない（未ペアリングで開いた直後）ので、戻るでアプリを閉じる。
 * [onQuitGuide] は使い方ガイドの 1 段目として出すときだけ渡す。
 */
@Composable
fun PairingScreen(
    pcClient: PcClient,
    onPairedSuccess: () -> Unit,
    onBack: (() -> Unit)?,
    onQuitGuide: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val pcDownloadUrl = remember { pcDownloadUrl(BuildConfig.BILLING_ENABLED) }
    var mode by rememberSaveable { mutableStateOf(MODE_INTRO) }
    var rawCode by remember { mutableStateOf("") }
    var isPairing by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var usingRelay by remember { mutableStateOf(false) }
    // 読み取りに失敗したあと、もう一度読み取りを始めるための合図
    var scanAttempt by remember { mutableStateOf(0) }

    // 端末の「戻る」は、読み取り・文字入力からは最初の画面へ、最初の画面からは前の画面へ（無ければアプリを閉じる）
    BackHandler(enabled = mode != MODE_INTRO || onBack != null) {
        if (mode != MODE_INTRO) {
            mode = MODE_INTRO
            errorMessage = null
        } else {
            onBack?.invoke()
        }
    }

    fun executePairing(code: String) {
        if (isPairing) return
        val payload = runCatching { Protocol.parsePairingUri(code) }.getOrElse { err ->
            errorMessage = err.message ?: "ペアリングコードの解析に失敗しました"
            scanAttempt++
            return
        }
        errorMessage = null
        scope.launch {
            isPairing = true
            usingRelay = false
            val result = pcClient.pair(payload, onRelayFallback = { usingRelay = true })
            isPairing = false
            usingRelay = false
            if (result.isSuccess) {
                onPairedSuccess()
            } else {
                errorMessage = result.exceptionOrNull()?.message ?: "ペアリングに失敗しました"
                scanAttempt++
            }
        }
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            mode = MODE_SCAN
        } else {
            errorMessage = "QR の読み取りにはカメラの許可が必要です。「文字でつなぐ」でも接続できます。"
        }
    }

    fun startScan() {
        errorMessage = null
        val hasCamera = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasCamera) mode = MODE_SCAN else cameraPermLauncher.launch(Manifest.permission.CAMERA)
    }

    when (mode) {
        MODE_SCAN -> ScanPage(
            isPairing = isPairing,
            usingRelay = usingRelay,
            errorMessage = errorMessage,
            scanAttempt = scanAttempt,
            onResult = { text ->
                rawCode = text
                executePairing(text)
            },
            onBack = {
                mode = MODE_INTRO
                errorMessage = null
            },
        )

        MODE_TEXT -> TextPairPage(
            rawCode = rawCode,
            onRawCodeChange = {
                rawCode = it
                errorMessage = null
            },
            isPairing = isPairing,
            usingRelay = usingRelay,
            errorMessage = errorMessage,
            onPaste = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                if (clipText.isNotBlank()) {
                    rawCode = clipText.trim()
                    errorMessage = null
                }
            },
            onPair = { executePairing(rawCode) },
            onBack = {
                mode = MODE_INTRO
                errorMessage = null
            },
        )

        MODE_GET_PC -> GetPcAppPage(
            url = pcDownloadUrl.orEmpty(),
            onBack = { mode = MODE_INTRO },
        )

        else -> IntroPage(
            isPairing = isPairing,
            errorMessage = errorMessage,
            onBack = onBack,
            onQuitGuide = onQuitGuide,
            onGetPcApp = if (pcDownloadUrl != null) {
                {
                    errorMessage = null
                    mode = MODE_GET_PC
                }
            } else {
                null
            },
            onScan = { startScan() },
            onText = {
                errorMessage = null
                mode = MODE_TEXT
            },
        )
    }
}

/** スマホ - - - PC の絵 */
@Composable
internal fun PhoneToPcArt() {
    val extra = LinkFlowTheme.extra
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            Icons.Outlined.PhoneAndroid,
            contentDescription = "スマホ",
            tint = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.size(56.dp),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(2.dp)
                .drawBehind {
                    drawLine(
                        color = extra.off,
                        start = Offset(0f, size.height / 2),
                        end = Offset(size.width, size.height / 2),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 7.dp.toPx())),
                    )
                },
        )
        Icon(
            Icons.Outlined.DesktopWindows,
            contentDescription = "PC",
            tint = extra.off,
            modifier = Modifier.size(56.dp),
        )
    }
}

/** はじめて開いたとき：スマホ - - - PC の絵、手順、下のボタン。ガイド中は上に進み具合を出す */
@Composable
private fun IntroPage(
    isPairing: Boolean,
    errorMessage: String?,
    onBack: (() -> Unit)?,
    onQuitGuide: (() -> Unit)?,
    onGetPcApp: (() -> Unit)?,
    onScan: () -> Unit,
    onText: () -> Unit,
) {
    GuideFullPage(
        top = when {
            onQuitGuide != null -> ({ GuideProgressRow(GuideStep.CONNECT.number, onQuitGuide) })
            // 設定から「端末を追加」で開いたときだけ戻れる
            onBack != null -> ({ BackButton(onClick = onBack) })
            else -> null
        },
        foot = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LfButton(
                    onClick = onScan,
                    enabled = !isPairing,
                    height = 56.dp,
                    radius = 18.dp,
                    container = MaterialTheme.colorScheme.primary,
                    content = MaterialTheme.colorScheme.onPrimary,
                    border = null,
                    modifier = Modifier.weight(1.15f),
                ) {
                    LfButtonIcon(Icons.Outlined.CameraAlt)
                    LfButtonLabel("QR を読み取る", size = 15, weight = FontWeight.Bold)
                }
                LfButton(
                    onClick = onText,
                    enabled = !isPairing,
                    height = 56.dp,
                    radius = 18.dp,
                    modifier = Modifier.weight(1f),
                ) {
                    LfButtonIcon(Icons.Outlined.TextFields)
                    LfButtonLabel("文字でつなぐ", size = 14, weight = FontWeight.Bold)
                }
            }
        },
    ) {
        PhoneToPcArt()
        GuideHeading("PC とつなぐ", "一度つなぐと、次からは自動でつながります。")
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            StepRow(number = 1, text = "PC の LinkFlow を開きます")
            StepRow(number = 2, text = "下のボタンで、PC の QR を読み取ります")
        }
        if (onGetPcApp != null) GetPcAppButton(onGetPcApp)
        if (errorMessage != null) ErrorBanner(errorMessage)
    }
}

/** 「まだ PC 版アプリをダウンロードしていない方」。押すと PC での入れ方を出す */
@Composable
private fun GetPcAppButton(onClick: () -> Unit) {
    val extra = LinkFlowTheme.extra
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, extra.line),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { role = Role.Button },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Outlined.DesktopWindows, contentDescription = null, tint = extra.priText, modifier = Modifier.size(24.dp))
            Text(
                text = "まだ PC 版アプリを\nダウンロードしていない方",
                fontSize = 15.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = extra.priText,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

/** PC 版の入れ方。PC で開くアドレスを見せ、共有で PC へ送れるようにする */
@Composable
private fun GetPcAppPage(url: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val extra = LinkFlowTheme.extra
    var openFailed by remember { mutableStateOf(false) }
    GuideFullPage(
        top = { BackButton(onClick = onBack) },
        spacing = 24.dp,
        foot = {
            GuideButton(
                "リンクを共有",
                onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
                    runCatching { context.startActivity(Intent.createChooser(send, "リンクを共有")) }
                        .onFailure { openFailed = true }
                },
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Outlined.Share,
            )
            GuideButton(
                "このスマホで開く",
                onClick = {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { openFailed = true }
                },
                modifier = Modifier.fillMaxWidth(),
                primary = false,
                icon = Icons.AutoMirrored.Outlined.OpenInNew,
            )
        },
    ) {
        IconBox(
            Icons.Outlined.DesktopWindows, extra.priSoft, extra.priText,
            size = 72.dp, iconSize = 37.dp, radius = 21.dp,
        )
        GuideHeading("PC でこのページを\n開いてください", "PC 版は、PC でダウンロードします。")
        LfCard {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("PC のブラウザで開くアドレス", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = extra.mute)
                SelectionContainer {
                    Text(
                        text = url.removePrefix("https://"),
                        fontSize = 19.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            StepRow(number = 1, text = "PC で上のアドレスを開きます")
            StepRow(number = 2, text = "「LinkFlow-Setup」をダウンロードして開きます")
            StepRow(number = 3, text = "この画面を戻って、QR を読み取ります")
        }
        if (openFailed) ErrorBanner("開けませんでした。上のアドレスを PC で入力してください。")
    }
}

@Composable
private fun StepRow(number: Int, text: String) {
    val extra = LinkFlowTheme.extra
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(extra.priSoft),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = "$number", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = extra.priText)
        }
        Text(text = text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ErrorBanner(message: String) {
    val extra = LinkFlowTheme.extra
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(extra.errSoft)
            .padding(12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(text = message, fontSize = 14.sp, color = extra.errText)
    }
}

/** QR を読み取る：暗い背景のカメラ、四隅の枠、下に明るさの案内 */
@Composable
private fun ScanPage(
    isPairing: Boolean,
    usingRelay: Boolean,
    errorMessage: String?,
    scanAttempt: Int,
    onResult: (String) -> Unit,
    onBack: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var barcodeView by remember { mutableStateOf<DecoratedBarcodeView?>(null) }
    val latestOnResult by rememberUpdatedStateCompat(onResult)

    // 画面の出入りに合わせてカメラを動かす・止める
    DisposableEffect(lifecycleOwner, barcodeView) {
        val view = barcodeView
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> view?.resume()
                Lifecycle.Event.ON_PAUSE -> view?.pause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view?.resume()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            view?.pause()
        }
    }

    // 1 回読み取ったら止まるので、失敗したあと（scanAttempt が増えたとき）にもう一度始める
    DisposableEffect(barcodeView, scanAttempt) {
        barcodeView?.decodeSingle(object : BarcodeCallback {
            override fun barcodeResult(result: BarcodeResult?) {
                val text = result?.text?.trim()
                if (!text.isNullOrEmpty()) latestOnResult(text)
            }
        })
        onDispose { }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.radialGradient(listOf(Color(0xFF3A3D47), Color(0xFF14151A), Color.Black))),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BackButton(onClick = onBack, onDark = true)
                Text(text = "QR を読み取る", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "PC に出ている QR を枠に合わせます",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White.copy(alpha = 0.8f),
                )
                Spacer(Modifier.height(24.dp))
                Box(
                    modifier = Modifier.size(260.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    AndroidView(
                        factory = { ctx ->
                            DecoratedBarcodeView(ctx).apply {
                                this.barcodeView.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
                                // 設計書の見た目にするため、標準の枠線・文字は隠して自前の四隅の枠を重ねる
                                viewFinder.visibility = View.GONE
                                statusView.visibility = View.GONE
                            }.also { barcodeView = it }
                        },
                        modifier = Modifier
                            .size(240.dp)
                            .clip(RoundedCornerShape(16.dp)),
                    )
                    CornerFrame(modifier = Modifier.size(260.dp))
                    if (isPairing) {
                        Box(
                            modifier = Modifier
                                .size(240.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.Black.copy(alpha = 0.6f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(color = Color.White)
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    text = if (usingRelay) "クラウド中継でつないでいます…" else "つないでいます…",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
                if (errorMessage != null) {
                    Spacer(Modifier.height(16.dp))
                    Box(Modifier.padding(horizontal = 20.dp)) { ErrorBanner(errorMessage) }
                }
            }

            Row(
                modifier = Modifier
                    .padding(horizontal = 20.dp, vertical = 16.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.8f))
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    Icons.Outlined.WbSunny,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = "QR が読み取りにくいときは、PC の画面の明るさを調整してみてください",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
            }
        }
    }
}

/** 四隅だけの白い枠 */
@Composable
private fun CornerFrame(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = 4.dp.toPx()
        val len = 36.dp.toPx()
        val r = 18.dp.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round)
        val c = Color.White
        // 左上
        drawLine(c, Offset(r, stroke / 2), Offset(len, stroke / 2), stroke, StrokeCap.Round)
        drawLine(c, Offset(stroke / 2, r), Offset(stroke / 2, len), stroke, StrokeCap.Round)
        drawArc(c, 180f, 90f, false, Offset(stroke / 2, stroke / 2), androidx.compose.ui.geometry.Size(r * 2, r * 2), style = style)
        // 右上
        drawLine(c, Offset(w - len, stroke / 2), Offset(w - r, stroke / 2), stroke, StrokeCap.Round)
        drawLine(c, Offset(w - stroke / 2, r), Offset(w - stroke / 2, len), stroke, StrokeCap.Round)
        drawArc(c, 270f, 90f, false, Offset(w - r * 2 - stroke / 2, stroke / 2), androidx.compose.ui.geometry.Size(r * 2, r * 2), style = style)
        // 左下
        drawLine(c, Offset(r, h - stroke / 2), Offset(len, h - stroke / 2), stroke, StrokeCap.Round)
        drawLine(c, Offset(stroke / 2, h - len), Offset(stroke / 2, h - r), stroke, StrokeCap.Round)
        drawArc(c, 90f, 90f, false, Offset(stroke / 2, h - r * 2 - stroke / 2), androidx.compose.ui.geometry.Size(r * 2, r * 2), style = style)
        // 右下
        drawLine(c, Offset(w - len, h - stroke / 2), Offset(w - r, h - stroke / 2), stroke, StrokeCap.Round)
        drawLine(c, Offset(w - stroke / 2, h - len), Offset(w - stroke / 2, h - r), stroke, StrokeCap.Round)
        drawArc(c, 0f, 90f, false, Offset(w - r * 2 - stroke / 2, h - r * 2 - stroke / 2), androidx.compose.ui.geometry.Size(r * 2, r * 2), style = style)
    }
}

/** 文字でつなぐ：PC の「URI をコピー」の文字（linkflow://pair?data=...）を貼り付ける */
@Composable
private fun TextPairPage(
    rawCode: String,
    onRawCodeChange: (String) -> Unit,
    isPairing: Boolean,
    usingRelay: Boolean,
    errorMessage: String?,
    onPaste: () -> Unit,
    onPair: () -> Unit,
    onBack: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding()
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SubHeader(title = "文字でつなぐ", onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "PC の LinkFlow で、ペアリングの「URI をコピー」を押し、コピーした文字をここに貼り付けます。",
                fontSize = 14.sp,
                color = extra.mute,
            )
            LfTextField(
                value = rawCode,
                onValueChange = onRawCodeChange,
                placeholder = "linkflow://pair?data=...",
                height = 56.dp,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                contentDescription = "ペアリングの文字",
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "同じ Wi-Fi でなくてもつながります。クラウド中継を使わない設定の PC では、同じ Wi-Fi が必要です。",
                fontSize = 12.sp,
                color = extra.mute,
            )
            if (usingRelay) {
                Text(text = "クラウド中継でつないでいます…", fontSize = 14.sp)
            }
            if (errorMessage != null) {
                ErrorBanner(errorMessage)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LfButton(
                onClick = onPaste,
                enabled = !isPairing,
                height = 56.dp,
                radius = 18.dp,
                modifier = Modifier.weight(1f),
            ) {
                LfButtonIcon(Icons.Outlined.ContentPaste)
                LfButtonLabel("貼り付け", size = 14, weight = FontWeight.Bold)
            }
            LfButton(
                onClick = onPair,
                enabled = !isPairing && rawCode.isNotBlank(),
                height = 56.dp,
                radius = 18.dp,
                container = MaterialTheme.colorScheme.primary,
                content = MaterialTheme.colorScheme.onPrimary,
                border = null,
                modifier = Modifier.weight(1.3f),
            ) {
                if (isPairing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    LfButtonLabel("接続中...", size = 15, weight = FontWeight.Bold)
                } else {
                    LfButtonLabel("ペアリング実行", size = 15, weight = FontWeight.Bold)
                }
            }
        }
    }
}

/** 最新の値を覚えておく（コールバックを作り直さずに最新の関数を呼ぶ） */
@Composable
private fun <T> rememberUpdatedStateCompat(value: T) = androidx.compose.runtime.rememberUpdatedState(value)
