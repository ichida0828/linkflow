package app.linkflow.android.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class LocalHttpServerTest {

    private lateinit var serverIdentity: TlsHelper.DeviceTlsIdentity
    private lateinit var server: LocalHttpServer
    private lateinit var client: OkHttpClient

    private val expectedToken = "test-bearer-token-0123456789abcdef"
    private var knockedHosts: List<String> = emptyList()
    private var knockedPcId: String? = null
    private var openedUrl: String? = null
    private var uploadedFileName: String? = null
    private var uploadedBytes: ByteArray = ByteArray(0)
    private var receivedClipboardText: String? = null
    private var receivedClipboardImage: ByteArray = ByteArray(0)
    private var repliedPair: Pair<String, String>? = null
    private var replyOutcome = LocalHttpServer.NotificationReplyOutcome.SUCCESS
    private var findPhoneActive = false
    private var phoneScreenActive = false
    private var lastScreenControl: Protocol.PhoneScreenControl? = null
    private var lastPhoneControl: Protocol.PhoneControlCommand? = null
    private var phoneControlOutcome = LocalHttpServer.PhoneControlOutcome.SUCCESS
    private var lastCameraScanRequest: Protocol.CameraScanRequest? = null

    private val fakePhotoItem = Protocol.PhotoItem(
        id = "42",
        name = "DSC_0042.jpg",
        mimeType = "image/jpeg",
        size = 5,
        takenAt = 1733000000000L,
        width = 4000,
        height = 3000,
    )
    private val fakeThumbBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
    private val fakeFullBytes = byteArrayOf(10, 20, 30, 40, 50)

    private val fakePhotoProvider = object : PhotoProvider {
        override fun getRecentPhotos(limit: Int): List<Protocol.PhotoItem> = listOf(fakePhotoItem)
        override fun loadThumbnailJpeg(photoId: String, maxEdgePx: Int): ByteArray? =
            if (photoId == "42") fakeThumbBytes else null

        override fun openOriginalPhoto(photoId: String): Pair<Protocol.PhotoItem, InputStream>? =
            if (photoId == "42") fakePhotoItem to ByteArrayInputStream(fakeFullBytes) else null
    }

    @Before
    fun setUp() {
        serverIdentity = TlsHelper.generateSelfSignedIdentity()
        server = LocalHttpServer(
            port = 0,
            sslServerSocketFactory = TlsHelper.createServerSslSocketFactory(serverIdentity),
            pcTokensProvider = { mapOf("pc-1" to expectedToken) },
            deviceIdProvider = { "android-dev-1" },
            deviceNameProvider = { "Test Phone" },
            isMeteredProvider = { true },
            photoProvider = fakePhotoProvider,
            onKnock = { pcId, hosts, _, _ ->
                knockedPcId = pcId
                knockedHosts = hosts
            },
            onUpload = { transferId, fileName, _, _, _, stream ->
                uploadedFileName = fileName
                uploadedBytes = stream.readBytes()
                Protocol.UploadResponse(ok = true, transferId = transferId, savedPath = "content://saved/1")
            },
            onOpenUrl = { url -> openedUrl = url },
            onClipboardText = { text, hash, _ ->
                receivedClipboardText = text
                hash
            },
            onClipboardImage = { bytes, hash, _ ->
                receivedClipboardImage = bytes
                hash ?: Protocol.sha256Hex(bytes)
            },
            onNotificationReply = { key, text ->
                repliedPair = key to text
                replyOutcome
            },
            onFindPhone = { action ->
                findPhoneActive = (action == Protocol.FIND_PHONE_START)
                findPhoneActive
            },
            onPhoneScreenControl = { control ->
                lastScreenControl = control
                phoneScreenActive = (control.action == Protocol.SCREEN_CONTROL_START)
                phoneScreenActive
            },
            onPhoneControlInput = { cmd ->
                lastPhoneControl = cmd
                phoneControlOutcome
            },
            onCameraScanRequest = { req ->
                lastCameraScanRequest = req
            },
        )
        server.startServer()
        client = TlsHelper.createPinnedOkHttpClient(serverIdentity.fingerprint)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun baseUrl(): String = "https://127.0.0.1:${server.listeningPort}"

    @Test
    fun healthEndpoint_succeedsWithoutAuth() {
        val req = Request.Builder().url("${baseUrl()}/api/health").get().build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertEquals("linkflow", json.getString("service"))
            assertEquals("android", json.getString("role"))
            assertEquals("android-dev-1", json.getString("deviceId"))
            assertEquals(1, json.getInt("protocolVersion"))
        }
    }

    @Test
    fun protectedEndpoints_rejectMissingOrInvalidBearerTokenWith401() {
        val jsonMedia = "application/json".toMediaType()
        val targets = listOf(
            Request.Builder().url("${baseUrl()}/api/photos/recent").get().build(),
            Request.Builder().url("${baseUrl()}/api/knock")
                .post("""{"pcHosts":["192.168.1.5"],"pcPort":51820}""".toRequestBody(jsonMedia))
                .build(),
            Request.Builder().url("${baseUrl()}/api/open-url")
                .header("Authorization", "Bearer wrong-token")
                .post("""{"url":"https://example.com"}""".toRequestBody(jsonMedia))
                .build(),
            Request.Builder().url("${baseUrl()}/api/upload")
                .header("Authorization", "Bearer wrong-token")
                .post("abc".toRequestBody("application/octet-stream".toMediaType()))
                .build(),
            Request.Builder().url("${baseUrl()}/api/clipboard")
                .post("""{"kind":"text","text":"abc","origin":"pc"}""".toRequestBody(jsonMedia))
                .build(),
            Request.Builder().url("${baseUrl()}/api/notifications/reply")
                .header("Authorization", "Bearer wrong-token")
                .post("""{"key":"k1","text":"hi"}""".toRequestBody(jsonMedia))
                .build(),
            Request.Builder().url("${baseUrl()}/api/find-phone")
                .post("""{"action":"start"}""".toRequestBody(jsonMedia))
                .build(),
        )

        for (req in targets) {
            client.newCall(req).execute().use { resp ->
                assertEquals("401 が返るべき: ${req.url}", 401, resp.code)
                val body = JSONObject(resp.body!!.string())
                assertEquals("unauthorized", body.getString("error"))
            }
        }
    }

    @Test
    fun uploadEndpoint_decodesJapaneseFilenameAndReadsExactPayload() {
        val payload = "hello-linkflow-binary".toByteArray(StandardCharsets.UTF_8)
        val encodedName = URLEncoder.encode("テスト 写真.jpg", StandardCharsets.UTF_8.name())
            .replace("+", "%20")

        val req = Request.Builder()
            .url("${baseUrl()}/api/upload")
            .header("Authorization", "Bearer $expectedToken")
            .header("X-Transfer-Id", "tx-99")
            .header("X-File-Name", encodedName)
            .header("X-Mime-Type", "image/jpeg")
            .header("X-Transfer-Kind", "photo")
            .header("X-File-Size", payload.size.toString())
            .post(payload.toRequestBody("application/octet-stream".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertEquals("tx-99", json.getString("transferId"))
        }

        assertEquals("テスト 写真.jpg", uploadedFileName)
        assertArrayEquals(payload, uploadedBytes)
    }

    @Test
    fun openUrlAndKnockAndPhotosEndpoints_workWithValidToken() {
        val jsonMedia = "application/json".toMediaType()

        // open-url 有効
        val okUrlReq = Request.Builder()
            .url("${baseUrl()}/api/open-url")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"url":"https://example.com/test"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(okUrlReq).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("https://example.com/test", openedUrl)
        }

        // open-url 不正スキーム -> 400
        val badUrlReq = Request.Builder()
            .url("${baseUrl()}/api/open-url")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"url":"javascript:alert(1)"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(badUrlReq).execute().use { resp ->
            assertEquals(400, resp.code)
        }

        // knock
        val knockReq = Request.Builder()
            .url("${baseUrl()}/api/knock")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"pcHosts":["192.168.1.10"],"pcPort":51820}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(knockReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertTrue("192.168.1.10" in knockedHosts)
            assertEquals("pc-1", knockedPcId)
        }

        // photos/recent
        val recentReq = Request.Builder()
            .url("${baseUrl()}/api/photos/recent?limit=10")
            .header("Authorization", "Bearer $expectedToken")
            .get()
            .build()
        client.newCall(recentReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("isMetered"))
            assertEquals(1, json.getJSONArray("items").length())
        }

        // photos/42/thumb & full & 404
        val thumbReq = Request.Builder()
            .url("${baseUrl()}/api/photos/42/thumb")
            .header("Authorization", "Bearer $expectedToken")
            .get()
            .build()
        client.newCall(thumbReq).execute().use { resp ->
            assertEquals(200, resp.code)
            assertArrayEquals(fakeThumbBytes, resp.body!!.bytes())
        }

        val fullReq = Request.Builder()
            .url("${baseUrl()}/api/photos/42/full")
            .header("Authorization", "Bearer $expectedToken")
            .get()
            .build()
        client.newCall(fullReq).execute().use { resp ->
            assertEquals(200, resp.code)
            assertArrayEquals(fakeFullBytes, resp.body!!.bytes())
        }

        val missingReq = Request.Builder()
            .url("${baseUrl()}/api/photos/999/thumb")
            .header("Authorization", "Bearer $expectedToken")
            .get()
            .build()
        client.newCall(missingReq).execute().use { resp ->
            assertEquals(404, resp.code)
        }
    }

    @Test
    fun phase2ClipboardNotificationReplyAndFindPhone_workWithValidToken() {
        val jsonMedia = "application/json".toMediaType()
        val pngMedia = "image/png".toMediaType()

        // POST /api/clipboard (テキスト)
        val textContent = "PC から同期したテキスト"
        val expectedTextHash = Protocol.sha256Hex(textContent)
        val clipTextReq = Request.Builder()
            .url("${baseUrl()}/api/clipboard")
            .header("Authorization", "Bearer $expectedToken")
            .post(
                JSONObject()
                    .put("kind", "text")
                    .put("text", textContent)
                    .put("hash", expectedTextHash)
                    .put("origin", "pc")
                    .toString()
                    .toRequestBody(jsonMedia),
            )
            .build()
        client.newCall(clipTextReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertEquals(expectedTextHash, json.getString("hash"))
            assertEquals(textContent, receivedClipboardText)
        }

        // POST /api/clipboard (PNG 画像)
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val expectedPngHash = Protocol.sha256Hex(fakePng)
        val clipImgReq = Request.Builder()
            .url("${baseUrl()}/api/clipboard")
            .header("Authorization", "Bearer $expectedToken")
            .header("X-Clipboard-Origin", "pc")
            .post(fakePng.toRequestBody(pngMedia))
            .build()
        client.newCall(clipImgReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertEquals(expectedPngHash, json.getString("hash"))
            assertArrayEquals(fakePng, receivedClipboardImage)
        }

        // POST /api/notifications/reply (200 / 404)
        replyOutcome = LocalHttpServer.NotificationReplyOutcome.SUCCESS
        val replyReq = Request.Builder()
            .url("${baseUrl()}/api/notifications/reply")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"key":"notif-key-1","text":"了解！"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(replyReq).execute().use { resp ->
            assertEquals(200, resp.code)
            assertTrue(JSONObject(resp.body!!.string()).getBoolean("ok"))
            assertEquals("notif-key-1" to "了解！", repliedPair)
        }

        replyOutcome = LocalHttpServer.NotificationReplyOutcome.NOT_FOUND
        client.newCall(replyReq).execute().use { resp ->
            assertEquals(404, resp.code)
        }

        // POST /api/find-phone (start / stop / invalid)
        val findStartReq = Request.Builder()
            .url("${baseUrl()}/api/find-phone")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"action":"start"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(findStartReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertTrue(json.getBoolean("active"))
        }

        val findStopReq = Request.Builder()
            .url("${baseUrl()}/api/find-phone")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"action":"stop"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(findStopReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertEquals(false, json.getBoolean("active"))
        }

        val findBadReq = Request.Builder()
            .url("${baseUrl()}/api/find-phone")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"action":"invalid"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(findBadReq).execute().use { resp ->
            assertEquals(400, resp.code)
        }
    }

    @Test
    fun phase3PhoneScreenControlAndControlInput_handleAuth409And200() {
        val jsonMedia = "application/json".toMediaType()

        // 認証なしは 401
        val unauthCtrl = Request.Builder()
            .url("${baseUrl()}/api/screen/phone/control")
            .post("""{"action":"start","quality":"normal"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(unauthCtrl).execute().use { resp ->
            assertEquals(401, resp.code)
        }

        val unauthInput = Request.Builder()
            .url("${baseUrl()}/api/screen/phone/control-input")
            .post("""{"action":"tap","xRatio":0.5,"yRatio":0.5}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(unauthInput).execute().use { resp ->
            assertEquals(401, resp.code)
        }

        // POST /api/screen/phone/control (start / stop / invalid)
        val startReq = Request.Builder()
            .url("${baseUrl()}/api/screen/phone/control")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"action":"start","quality":"low"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(startReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertTrue(json.getBoolean("active"))
            assertEquals("low", lastScreenControl?.quality)
        }

        val stopReq = Request.Builder()
            .url("${baseUrl()}/api/screen/phone/control")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"action":"stop"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(stopReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertEquals(false, json.getBoolean("active"))
        }

        val badCtrlReq = Request.Builder()
            .url("${baseUrl()}/api/screen/phone/control")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"action":"pause"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(badCtrlReq).execute().use { resp ->
            assertEquals(400, resp.code)
        }

        // POST /api/screen/phone/control-input (409 accessibility_disabled / 200 / 400)
        phoneControlOutcome = LocalHttpServer.PhoneControlOutcome.ACCESSIBILITY_DISABLED
        val tapReq = Request.Builder()
            .url("${baseUrl()}/api/screen/phone/control-input")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"action":"tap","xRatio":0.5,"yRatio":0.5}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(tapReq).execute().use { resp ->
            assertEquals(409, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertEquals("accessibility_disabled", json.getString("error"))
        }

        phoneControlOutcome = LocalHttpServer.PhoneControlOutcome.SUCCESS
        client.newCall(tapReq).execute().use { resp ->
            assertEquals(200, resp.code)
            assertTrue(JSONObject(resp.body!!.string()).getBoolean("ok"))
            assertTrue(lastPhoneControl is Protocol.PhoneControlCommand.Tap)
        }

        val badInputReq = Request.Builder()
            .url("${baseUrl()}/api/screen/phone/control-input")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"action":"tap","xRatio":0.5}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(badInputReq).execute().use { resp ->
            assertEquals(400, resp.code)
        }
    }

    @Test
    fun phase4CameraScan_handlesAuth401And200() {
        val jsonMedia = "application/json".toMediaType()

        // 認証なし -> 401
        val unauthReq = Request.Builder()
            .url("${baseUrl()}/api/camera/scan")
            .post("""{"requestId":"scan-unauth","mode":"photo"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(unauthReq).execute().use { resp ->
            assertEquals(401, resp.code)
            assertEquals("unauthorized", JSONObject(resp.body!!.string()).getString("error"))
        }

        // 不正トークン -> 401
        val wrongTokenReq = Request.Builder()
            .url("${baseUrl()}/api/camera/scan")
            .header("Authorization", "Bearer wrong-token")
            .post("""{"requestId":"scan-wrong","mode":"document_bw"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(wrongTokenReq).execute().use { resp ->
            assertEquals(401, resp.code)
        }

        // 正常リクエスト -> 200
        val okReq = Request.Builder()
            .url("${baseUrl()}/api/camera/scan")
            .header("Authorization", "Bearer $expectedToken")
            .post("""{"requestId":"scan-uuid-100","mode":"document_pdf"}""".toRequestBody(jsonMedia))
            .build()
        client.newCall(okReq).execute().use { resp ->
            assertEquals(200, resp.code)
            val json = JSONObject(resp.body!!.string())
            assertTrue(json.getBoolean("ok"))
            assertEquals("scan-uuid-100", json.getString("requestId"))
            assertEquals("scan-uuid-100", lastCameraScanRequest?.requestId)
            assertEquals("document_pdf", lastCameraScanRequest?.mode)
        }

        // 不正 JSON -> 400
        val badJsonReq = Request.Builder()
            .url("${baseUrl()}/api/camera/scan")
            .header("Authorization", "Bearer $expectedToken")
            .post("{invalid".toRequestBody(jsonMedia))
            .build()
        client.newCall(badJsonReq).execute().use { resp ->
            assertEquals(400, resp.code)
        }
    }
}
