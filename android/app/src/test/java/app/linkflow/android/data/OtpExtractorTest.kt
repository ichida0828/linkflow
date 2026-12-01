package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtpExtractorTest {

    @Test
    fun extractsJapaneseOtpPatterns() {
        assertEquals(
            "482910",
            OtpExtractor.extract("SMS", "あなたの認証コードは 482910 です。有効期限は5分です。"),
        )
        assertEquals(
            "1234",
            OtpExtractor.extract("本人確認", "確認コード：【1234】を入力してください"),
        )
        assertEquals(
            "87654321",
            OtpExtractor.extract("銀行", "ワンタイムパスワード: 87654321"),
        )
        assertEquals(
            "901234",
            OtpExtractor.extract("ログイン", "セキュリティコードは「９０１２３４」です"),
        )
        assertEquals(
            "554433",
            OtpExtractor.extract("通知", "554433 があなたの認証コードです"),
        )
    }

    @Test
    fun extractsEnglishOtpPatterns() {
        assertEquals(
            "739201",
            OtpExtractor.extract("Google", "G-739201 is your Google verification code."),
        )
        assertEquals(
            "482910",
            OtpExtractor.extract("Instagram", "482910 is your Instagram verification code"),
        )
        assertEquals(
            "654321",
            OtpExtractor.extract("GitHub", "Your security code: 654321"),
        )
        assertEquals(
            "246810",
            OtpExtractor.extract("Auth", "Your one-time passcode is 246810. Do not share it."),
        )
        assertEquals(
            "123456",
            OtpExtractor.extract("Service", "Verification code: 123-456"),
        )
    }

    @Test
    fun ignoresNonOtpNumbersWithoutAuthContext() {
        // 電話番号
        assertNull(OtpExtractor.extract("連絡先", "お急ぎの場合は 090-1234-5678 までお電話ください"))
        assertNull(OtpExtractor.extract("サポート", "TEL: 03-5555-6666 へご連絡ください"))

        // 金額
        assertNull(OtpExtractor.extract("お支払い", "ご請求金額は 1,200円 です"))
        assertNull(OtpExtractor.extract("決済完了", "¥5000 の決済が完了しました"))

        // 時刻・日付・年号
        assertNull(OtpExtractor.extract("予定", "2026年12月1日 12:30 に会議があります"))
        assertNull(OtpExtractor.extract("リマインダー", "2026年の年間目標を確認しましょう"))

        // URL 内数字
        assertNull(OtpExtractor.extract("リンク", "詳細は https://example.com/orders/987654/detail?id=12345 を確認"))

        // 認証文脈なし
        assertNull(OtpExtractor.extract("注文確認", "注文番号 849201 を受け付けました"))
    }

    @Test
    fun extractsCorrectOtpEvenWhenPhoneAmountTimeYearAndUrlCoexist() {
        val body = """
            2026年12月1日 12:30 発行
            お支払い予定: ¥5000 (1,200円割引)
            お問合せ: 090-1234-5678
            URL: https://example.com/verify/999999?code=888888
            認証コード: 314159 をご入力ください。
        """.trimIndent()
        assertEquals("314159", OtpExtractor.extract("本人確認", body))
    }
}
