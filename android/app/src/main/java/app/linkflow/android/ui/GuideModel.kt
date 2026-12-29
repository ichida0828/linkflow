package app.linkflow.android.ui

import app.linkflow.android.data.PhotoSendTracker

/**
 * PC 版をダウンロードできるページ。公開版は、β 版の機能がない PC の公開版を配るページ（docs/index.html）、
 * Git 版はリリースの一覧を開く
 */
internal fun pcDownloadUrl(storeEdition: Boolean): String =
    if (storeEdition) "https://ichida0828.github.io/linkflow/" else "https://github.com/ichida0828/linkflow/releases"

/** PC でページを開いたあとの、ダウンロードの手順 */
internal fun pcDownloadStep(storeEdition: Boolean): String =
    if (storeEdition) "「PC 版をダウンロード」を押し、届いたファイルを開きます" else "「LinkFlow-Setup」をダウンロードして開きます"

/** 進み具合の線に出す段の数（つなぐ・写真・タッチパッド・画面ミラー・発表） */
internal const val GUIDE_STEP_COUNT = 5

/** 使い方ガイドの段。[number] は進み具合の線に出す番号（0 は線を出さない画面） */
internal enum class GuideStep(val number: Int) {
    WELCOME(0),
    CONNECT(1),
    PHOTO(2),
    PAD(3),
    MIRROR(4),
    PRESENT(5),
    DONE(0),
    ;

    /** 本物の画面の上に案内を重ねる段か */
    val isOverlay: Boolean get() = this == PHOTO || this == PAD || this == MIRROR || this == PRESENT

    fun next(): GuideStep = entries.getOrElse(ordinal + 1) { DONE }

    companion object {
        fun fromName(name: String?): GuideStep? = entries.firstOrNull { it.name == name }
    }
}

/**
 * アプリを開いたときに始めるガイドの段。null なら自動では出さない。
 * - 終えた・やめた人、すでにペアリング済みで使っている人（途中の記録がない）には出さない
 * - 途中で閉じた人は、その続きから始める
 */
internal fun initialGuideStep(isPaired: Boolean, finished: Boolean, saved: GuideStep?): GuideStep? = when {
    finished -> null
    saved == null -> if (isPaired) null else GuideStep.WELCOME
    !isPaired -> if (saved == GuideStep.WELCOME) saved else GuideStep.CONNECT
    saved == GuideStep.WELCOME || saved == GuideStep.CONNECT -> GuideStep.PHOTO
    else -> saved
}

/** 設定の「ガイド」から始める段。途中の記録があれば続きから、なければ写真の段から */
internal fun guideStepFromSettings(isPaired: Boolean, finished: Boolean, saved: GuideStep?): GuideStep =
    initialGuideStep(isPaired, finished, saved) ?: if (isPaired) GuideStep.PHOTO else GuideStep.CONNECT

/**
 * 写真の段で、ガイド中に送った写真がどうなったか。
 * [ignored] はガイドの前に送り終えていた写真。送り直すと外れる。
 */
internal data class GuidePhotoProgress(
    val ignored: Set<String>,
    val result: Result = Result.WAITING,
    val failedKey: String? = null,
    val error: String? = null,
) {
    enum class Result { WAITING, SENDING, SENT, FAILED }

    fun update(statuses: Map<String, PhotoSendTracker.Status>): GuidePhotoProgress {
        // 一度届いたら、次の段へ移るまで変えない
        if (result == Result.SENT) return this
        val stillIgnored = ignored.filterTo(mutableSetOf()) { key -> statuses[key].isFinished() }
        val mine = statuses.filterKeys { it !in stillIgnored }
        val failed = mine.entries.firstOrNull { it.value.state == PhotoSendTracker.State.FAILED }
        val next = when {
            mine.values.any { it.state == PhotoSendTracker.State.SENT } -> Result.SENT
            mine.values.any { !it.isFinished() } -> Result.SENDING
            failed != null -> Result.FAILED
            else -> Result.WAITING
        }
        return GuidePhotoProgress(
            ignored = stillIgnored,
            result = next,
            failedKey = failed?.key?.takeIf { next == Result.FAILED },
            error = failed?.value?.error?.takeIf { next == Result.FAILED },
        )
    }

    companion object {
        fun start(statuses: Map<String, PhotoSendTracker.Status>): GuidePhotoProgress =
            GuidePhotoProgress(ignored = statuses.filterValues { it.isFinished() }.keys.toSet())

        private fun PhotoSendTracker.Status?.isFinished(): Boolean =
            this?.state == PhotoSendTracker.State.SENT || this?.state == PhotoSendTracker.State.FAILED
    }
}

/** 下に出す案内の種類 */
internal enum class GuidePanel { PERMISSION, PHOTO, SENT, FAILED, NO_PHOTO, PAD, MIRROR, PRESENT, CUT, CLOUD }

/**
 * いま出す案内を決める。
 * 届いた知らせ → 外出先の定期購入がない → つながっていない → その段の案内 の順に優先する。
 * [photoCount] は写真を読み込み終えるまで null。
 */
internal fun guidePanelFor(
    step: GuideStep,
    disconnected: Boolean,
    cloudRequired: Boolean,
    hasMediaPermission: Boolean,
    permissionDenied: Boolean,
    photoCount: Int?,
    photoResult: GuidePhotoProgress.Result,
): GuidePanel = when {
    step == GuideStep.PHOTO && photoResult == GuidePhotoProgress.Result.SENT -> GuidePanel.SENT
    cloudRequired -> GuidePanel.CLOUD
    disconnected -> GuidePanel.CUT
    step == GuideStep.PAD -> GuidePanel.PAD
    step == GuideStep.MIRROR -> GuidePanel.MIRROR
    step == GuideStep.PRESENT -> GuidePanel.PRESENT
    !hasMediaPermission -> if (permissionDenied) GuidePanel.NO_PHOTO else GuidePanel.PERMISSION
    photoCount == 0 -> GuidePanel.NO_PHOTO
    photoResult == GuidePhotoProgress.Result.FAILED -> GuidePanel.FAILED
    else -> GuidePanel.PHOTO
}

/** 写真が届かなかったときの説明。PC が見つからないだけなら直し方を、それ以外は理由を出す */
internal fun guidePhotoFailureText(error: String?): String {
    val notice = app.linkflow.android.data.sendFailureNotice(error)
    return if (notice == "PC が見つかりません") "PC の LinkFlow が開いているか確かめてください。" else notice
}
