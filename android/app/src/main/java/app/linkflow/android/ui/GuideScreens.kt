package app.linkflow.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkflow.android.ui.theme.LinkFlowTheme

/** 1 画面を使う案内の枠。上の段・まん中（入りきらなければスクロール）・下のボタン */
@Composable
internal fun GuideFullPage(
    top: (@Composable () -> Unit)? = null,
    spacing: Dp = 28.dp,
    foot: @Composable ColumnScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding()
            .padding(horizontal = 24.dp),
    ) {
        if (top != null) Box(Modifier.padding(top = 8.dp)) { top() }
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
                    .padding(vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(spacing, Alignment.CenterVertically),
                content = body,
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            content = foot,
        )
    }
}

/** 大きな見出しと、その下の 1 文 */
@Composable
internal fun GuideHeading(title: String, text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            fontSize = 28.sp,
            lineHeight = 36.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(text = text, fontSize = 15.sp, color = LinkFlowTheme.extra.mute)
    }
}

@Composable
private fun QuietButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(16.dp))
            .semantics { role = Role.Button }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = LinkFlowTheme.extra.mute)
    }
}

/** ようこそ（初めて開いたとき） */
@Composable
internal fun GuideWelcomeScreen(onStart: () -> Unit, onSkipGuide: () -> Unit) {
    val extra = LinkFlowTheme.extra
    GuideFullPage(
        spacing = 32.dp,
        foot = {
            GuideButton("始める", onStart, Modifier.fillMaxWidth())
            QuietButton("ガイドなしで使う", onSkipGuide)
        },
    ) {
        PhoneToPcArt()
        GuideHeading("LinkFlow へようこそ", "スマホと PC をつなぐアプリです。")
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            listOf(
                Icons.Outlined.PhotoLibrary to "写真を PC へ送る",
                LinkFlowIcons.Pad to "スマホで PC を操作する",
                LinkFlowIcons.Mirror to "PC の画面をスマホで見る",
                LinkFlowIcons.Present to "発表のポインターにする",
            ).forEach { (icon, label) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    IconBox(icon, extra.priSoft, extra.priText, size = 52.dp, iconSize = 27.dp, radius = 16.dp)
                    Text(label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
                }
            }
        }
    }
}

/**
 * クリップボードと最近の写真を自動で送る前の説明（公開版）。ペアリングの直後に出す。
 * どちらかのボタンを押すまでは同期を始めない。戻るなどで閉じても、同意とは扱わない。
 */
@Composable
internal fun SyncConsentScreen(onAnswer: (Boolean) -> Unit) {
    val extra = LinkFlowTheme.extra
    GuideFullPage(
        spacing = 20.dp,
        foot = {
            GuideButton("同意する", { onAnswer(true) }, Modifier.fillMaxWidth())
            GuideButton("同意しない", { onAnswer(false) }, Modifier.fillMaxWidth(), primary = false)
        },
    ) {
        GuideHeading("自動で PC へ送るもの", "ペアリングした PC だけに送ります。")
        listOf(
            Triple(
                Icons.Outlined.ContentPaste,
                "クリップボード",
                "コピーした文字や画像を、LinkFlow を開いたときに PC へ送ります。" +
                    "LinkFlow キーボードで自動送信をオンにすると、アプリを閉じていても、コピーしたときに送ります。" +
                    "パスワードなどをコピーしていると、それも送ります。PC でコピーした内容もスマホに入ります。",
            ),
            Triple(
                Icons.Outlined.PhotoLibrary,
                "最近の写真",
                "写真へのアクセスを許可すると、スクリーンショットを含む最近の写真を PC の一覧に出します。" +
                    "アプリを閉じている間に撮った写真も含みます。",
            ),
        ).forEach { (icon, title, text) ->
            LfCard {
                Row(
                    modifier = Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    IconBox(icon, extra.priSoft, extra.priText, size = 48.dp, iconSize = 25.dp, radius = 14.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(text, fontSize = 14.sp, lineHeight = 21.sp, color = extra.mute)
                    }
                }
            }
        }
        Text(
            text = "外出先では暗号化して中継サーバーを通し、開発者は中身を読めません。" +
                "同意しなくても、自分で選んだ写真やファイルは送れます。あとから設定で 1 つずつ変えられます。",
            fontSize = 13.sp,
            lineHeight = 20.sp,
            color = extra.mute,
        )
    }
}

/** おわり。[askNotification] が true なら、ここで通知の許可を聞く */
@Composable
internal fun GuideDoneScreen(
    askNotification: Boolean,
    onAllowNotification: () -> Unit,
    onFinish: () -> Unit,
) {
    val extra = LinkFlowTheme.extra
    GuideFullPage(
        foot = {
            if (askNotification) {
                GuideButton(
                    "通知を許可する", onAllowNotification, Modifier.fillMaxWidth(),
                    icon = Icons.Outlined.Notifications,
                )
                QuietButton("あとで", onFinish)
            } else {
                GuideButton("使い始める", onFinish, Modifier.fillMaxWidth())
            }
        },
    ) {
        Box(
            modifier = Modifier
                .size(92.dp)
                .clip(CircleShape)
                .background(extra.okSoft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Check, contentDescription = null, tint = extra.okText, modifier = Modifier.size(46.dp))
        }
        GuideHeading("準備ができました", "もう一度見るときは、設定の「ガイド」から。")
        if (askNotification) {
            LfCard {
                Row(
                    modifier = Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    IconBox(
                        Icons.Outlined.Notifications, extra.priSoft, extra.priText,
                        size = 48.dp, iconSize = 25.dp, radius = 14.dp,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("通知を許可してください", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "つながりの状態や、届いたファイルを知らせます。",
                            fontSize = 14.sp, lineHeight = 21.sp, color = extra.mute,
                        )
                    }
                }
            }
        }
    }
}
