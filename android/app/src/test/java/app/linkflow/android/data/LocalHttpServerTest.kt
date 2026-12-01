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
    private var openedUrl: String? = null
    private var uploadedFileName: String? = null
    private var uploadedBytes: ByteArray = ByteArray(0)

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
            authTokenProvider = { expectedToken },
            deviceIdProvider = { "android-dev-1" },
            deviceNameProvider = { "Xperia 1 VI" },
            tailscaleIpProvider = { "100.64.0.99" },
            isMeteredProvider = { true },
            photoProvider = fakePhotoProvider,
            onKnock = { hosts, _, _ -> knockedHosts = hosts },
            onUpload = { transferId, fileName, _, _, _, stream ->
                uploadedFileName = fileName
                uploadedBytes = stream.readBytes()
                Protocol.UploadResponse(ok = true, transferId = transferId, savedPath = "content://saved/1")
            },
            onOpenUrl = { url -> openedUrl = url },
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
            assertEquals("100.64.0.99", json.getString("tailscaleIp"))
            assertTrue("192.168.1.10" in knockedHosts)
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
}
