package app.linkflow.android.data

/**
 * 日本語・英語の SMS / メール / 認証通知から 4〜8 桁の認証コード（OTP）を抽出するユーティリティ。
 * 電話番号・金額・時刻・日付/年号・URL 内の数字列は事前に除外し、認証文脈がない通知からは抽出しない。
 */
object OtpExtractor {

    private val URL_REGEX = Regex("""(?:https?://|www\.)\S+""", RegexOption.IGNORE_CASE)

    // 電話番号（日本の固定/携帯、国際番号、TEL表記）
    private val PHONE_HYPHEN_REGEX = Regex("""(?<!\d)(?:0\d{1,4}|\+\d{1,3})[-ー‐\s]?\d{1,4}[-ー‐\s]\d{3,4}(?!\d)""")
    private val PHONE_PLAIN_REGEX = Regex("""(?<!\d)0\d{9,10}(?!\d)""")
    private val PHONE_LABEL_REGEX = Regex("""(?:TEL|電話|お問合せ|お問い合わせ)[:：\s]*[\d\-ー‐()+]{7,}""", RegexOption.IGNORE_CASE)

    // 郵便番号（例: 〒100-0001 / 100-0001）
    private val POSTAL_REGEX = Regex("""〒?\s*(?<!\d)\d{3}-\d{4}(?!\d)""")

    // 時刻（例: 12:30, 12:30:45, 12時30分）
    private val TIME_COLON_REGEX = Regex("""(?<!\d)\d{1,2}:\d{2}(?::\d{2})?(?!\d)""")
    private val TIME_JP_REGEX = Regex("""\d{1,2}\s*時\s*\d{1,2}\s*分(?:\s*\d{1,2}\s*秒)?""")

    // 日付・年号（例: 2026年, 2026/12/01, 2026-12-01, 12月1日）
    private val DATE_FULL_REGEX = Regex("""(?:19|20)\d{2}\s*[年/\-.]\s*\d{1,2}(?:\s*[月/\-.]\s*\d{1,2}\s*日?)?""")
    private val YEAR_JP_REGEX = Regex("""(?:19|20)\d{2}\s*年""")
    private val MONTH_DAY_REGEX = Regex("""\d{1,2}\s*月\s*\d{1,2}\s*日""")

    // 金額・ポイント（例: ¥5000, 1,200円, $1234, 5000pt）
    private val CURRENCY_PREFIX_REGEX = Regex("""[¥￥$€£]\s*\d[\d,]*(?:\.\d+)?""")
    private val COMMA_NUMBER_REGEX = Regex("""(?<!\d)\d{1,3}(?:,\d{3})+(?:\.\d+)?(?:\s*(?:円|JPY|USD|EUR|ドル|pt|pts|ポイント))?""", RegexOption.IGNORE_CASE)
    private val AMOUNT_SUFFIX_REGEX = Regex("""(?<!\d)\d+\s*(?:円|JPY|USD|EUR|ドル|pt|pts|ポイント)\b""", RegexOption.IGNORE_CASE)

    private const val KEYWORDS_PATTERN =
        """認証コード|確認コード|セキュリティコード|ワンタイムパスワード|ワンタイムコード|パスコード|ログインコード|本人確認コード|認証番号|確認番号|暗証番号|アクセスコード|verification\s+code|security\s+code|confirmation\s+code|login\s+code|auth(?:entication)?\s+code|one[-\s]?time\s+(?:pass(?:word|code)|code)|pass\s*code|passcode|otp|2fa(?:\s+code)?|mfa(?:\s+code)?|pin(?:\s+code)?"""

    // パターンA: キーワードが先、コードが後（文末や句点を跨がない）
    private val KEYWORD_BEFORE_CODE_REGEX = Regex(
        """(?:$KEYWORDS_PATTERN)[^\d\r\n。！？!?]{0,24}?(?:G-)?(?<![0-9A-Za-z])(\d{4,8})(?![0-9A-Za-z])""",
        RegexOption.IGNORE_CASE,
    )

    // パターンA2: キーワード直後の 3-3 ハイフン区切りコード（例: 123-456）
    private val KEYWORD_BEFORE_HYPHEN_CODE_REGEX = Regex(
        """(?:$KEYWORDS_PATTERN)[^\d\r\n。！？!?]{0,20}?(?<![0-9A-Za-z])(\d{3})-(\d{3})(?![0-9A-Za-z\-])""",
        RegexOption.IGNORE_CASE,
    )

    // パターンB: コードが先、キーワードが後（例: "482910 is your verification code" / "123456 が認証コードです"）
    private val CODE_BEFORE_KEYWORD_REGEX = Regex(
        """(?<![0-9A-Za-z])(?:G-)?(\d{4,8})(?![0-9A-Za-z])[^\d\r\n。！？!?]{0,24}?(?:$KEYWORDS_PATTERN)""",
        RegexOption.IGNORE_CASE,
    )

    // 強い認証文脈判定
    private val STRONG_AUTH_CONTEXT_REGEX = Regex(
        """(?:認証|本人確認|ワンタイム|セキュリティコード|パスコード|暗証番号|ログイン|verification|verify|passcode|one[-\s]?time|otp|2fa|two[-\s]?factor|mfa|security\s+code|auth\s+code)""",
        RegexOption.IGNORE_CASE,
    )

    private val STANDALONE_DIGITS_REGEX = Regex("""(?<![0-9A-Za-z.\-])(\d{4,8})(?![0-9A-Za-z.\-])""")

    /**
     * 通知のタイトルと本文から認証コード（4〜8桁）を抽出する。該当なしは null。
     */
    fun extract(title: String?, text: String?): String? {
        val raw = listOfNotNull(title?.trim(), text?.trim())
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        if (raw.isEmpty()) return null

        val normalized = normalizeFullWidthDigits(raw)
        val sanitized = maskNonOtpNumbers(normalized)

        // 1. キーワードが前にあるパターン
        KEYWORD_BEFORE_CODE_REGEX.find(sanitized)?.let { match ->
            return match.groupValues[1]
        }

        // 1b. キーワード直後の 3-3 ハイフン形式（例: 123-456）
        KEYWORD_BEFORE_HYPHEN_CODE_REGEX.find(sanitized)?.let { match ->
            return match.groupValues[1] + match.groupValues[2]
        }

        // 2. コードが前にあり、直後に認証キーワードが続くパターン
        CODE_BEFORE_KEYWORD_REGEX.find(sanitized)?.let { match ->
            return match.groupValues[1]
        }

        // 3. 強い認証文脈がある場合の独立 4〜8 桁数字フォールバック
        if (STRONG_AUTH_CONTEXT_REGEX.containsMatchIn(sanitized)) {
            val candidates = STANDALONE_DIGITS_REGEX.findAll(sanitized)
                .map { it.groupValues[1] }
                .filterNot { isLikelyBareYear(it) }
                .toList()
            if (candidates.isNotEmpty()) {
                // 一般的な 6 桁 OTP を優先し、無ければ先頭候補を返す
                return candidates.firstOrNull { it.length == 6 } ?: candidates.first()
            }
        }

        return null
    }

    private fun normalizeFullWidthDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '０'..'９' -> sb.append(('0'.code + (ch.code - '０'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun maskNonOtpNumbers(input: String): String {
        var out = input
        val patterns = listOf(
            URL_REGEX,
            PHONE_HYPHEN_REGEX,
            PHONE_PLAIN_REGEX,
            PHONE_LABEL_REGEX,
            POSTAL_REGEX,
            TIME_COLON_REGEX,
            TIME_JP_REGEX,
            DATE_FULL_REGEX,
            YEAR_JP_REGEX,
            MONTH_DAY_REGEX,
            CURRENCY_PREFIX_REGEX,
            COMMA_NUMBER_REGEX,
            AMOUNT_SUFFIX_REGEX,
        )
        for (regex in patterns) {
            out = regex.replace(out) { match -> " ".repeat(match.value.length) }
        }
        return out
    }

    private fun isLikelyBareYear(digits: String): Boolean {
        if (digits.length != 4) return false
        val num = digits.toIntOrNull() ?: return false
        return num in 1990..2099
    }
}
