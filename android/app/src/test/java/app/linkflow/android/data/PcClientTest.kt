package app.linkflow.android.data

import android.content.Context
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcClientTest {

    private lateinit var mockServer: MockWebServer
    private lateinit var pcIdentity: TlsHelper.DeviceTlsIdentity
    private lateinit var androidIdentity: TlsHelper.DeviceTlsIdentity
    private lateinit var authStore: AuthStore
    private lateinit var pcClient: PcClient

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("pc_client_test_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        pcIdentity = TlsHelper.generateSelfSignedIdentity()
        androidIdentity = TlsHelper.generateSelfSignedIdentity()

        mockServer = MockWebServer()
        mockServer.useHttps(TlsHelper.createIdentitySslSocketFactory(pcIdentity), false)
        mockServer.start()

        authStore = AuthStore(prefs)
        val networkMonitor = NetworkMonitor(context)
        pcClient = PcClient(
            authStore = authStore,
            networkMonitor = networkMonitor,
            tlsIdentityProvider = { androidIdentity },
            portOverride = mockServer.port,
        )
    }

    @After
    fun tearDown() {
        pcClient.stop()
        mockServer.shutdown()
    }

    @Test
    fun pair_sendsPinnedHttpsRequestAndPersistsAuth() = runBlocking {
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"authToken":"tok-64hex","pcId":"pc-uuid","pcName":"WORK-PC","pcTailscaleIp":"100.64.0.2"}""",
                ),
        )

        val payload = Protocol.PairingPayload(
            version = 1,
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            hosts = listOf("127.0.0.1"),
            port = mockServer.port,
            pairToken = "pair-token-abc",
            certFingerprint = pcIdentity.fingerprint,
        )

        val result = pcClient.pair(payload)
        assertTrue(result.isSuccess)
        assertTrue(authStore.isPaired())
        assertEquals("tok-64hex", authStore.authToken)
        assertEquals("WORK-PC", authStore.pcName)
        assertEquals("100.64.0.2", authStore.pcTailscaleIp)

        val recorded = mockServer.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/pair", recorded.path)
        val reqJson = JSONObject(recorded.body.readUtf8())
        assertEquals("pair-token-abc", reqJson.getString("pairToken"))
        assertEquals(androidIdentity.fingerprint, reqJson.getString("androidCertFingerprint"))
        assertEquals(51821, reqJson.getInt("androidPort"))
    }

    @Test
    fun sendUrlToPc_sendsBearerTokenAndJson() = runBlocking {
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"url":"https://example.com/news"}"""),
        )

        val res = pcClient.sendUrlToPc("https://example.com/news")
        assertTrue(res.isSuccess)
        assertEquals("https://example.com/news", res.getOrThrow().url)

        val recorded = mockServer.takeRequest()
        assertEquals("/api/open-url", recorded.path)
        assertEquals("Bearer bearer-secret", recorded.getHeader("Authorization"))
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("https://example.com/news", body.getString("url"))
    }

    @Test
    fun uploadToPc_sendsRequiredHeadersAndBinaryBody() = runBlocking {
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"transferId":"tx-1","savedPath":"C:\\Users\\test\\photo.jpg"}"""),
        )

        val content = "binary-image-bytes".toByteArray(StandardCharsets.UTF_8)
        val res = pcClient.uploadToPc(
            transferId = "tx-1",
            fileName = "夏休み 写真.jpg",
            mimeType = "image/jpeg",
            kind = Protocol.TransferKind.PHOTO,
            size = content.size.toLong(),
            streamProvider = { ByteArrayInputStream(content) },
        )

        assertTrue(res.isSuccess)
        assertEquals("tx-1", res.getOrThrow().transferId)

        val recorded = mockServer.takeRequest()
        assertEquals("/api/upload", recorded.path)
        assertEquals("Bearer bearer-secret", recorded.getHeader("Authorization"))
        assertEquals("tx-1", recorded.getHeader("X-Transfer-Id"))
        assertEquals("photo", recorded.getHeader("X-Transfer-Kind"))
        assertEquals("image/jpeg", recorded.getHeader("X-Mime-Type"))
        assertEquals(content.size.toString(), recorded.getHeader("X-File-Size"))
        assertEquals("binary-image-bytes", recorded.body.readUtf8())
    }

    @Test
    fun phase2ClipboardAndRemoteInputRestFallback_sendExpectedPayloads() = runBlocking {
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )

        val clipText = "テストクリップボード"
        val clipHash = Protocol.sha256Hex(clipText)
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"hash":"$clipHash"}"""),
        )
        val textRes = pcClient.sendClipboardText(clipText, clipHash)
        assertTrue(textRes.isSuccess)
        assertEquals(clipHash, textRes.getOrThrow())

        val clipTextReq = mockServer.takeRequest()
        assertEquals("/api/clipboard", clipTextReq.path)
        assertEquals("Bearer bearer-secret", clipTextReq.getHeader("Authorization"))
        val clipTextBody = JSONObject(clipTextReq.body.readUtf8())
        assertEquals("text", clipTextBody.getString("kind"))
        assertEquals("android", clipTextBody.getString("origin"))
        assertEquals(clipText, clipTextBody.getString("text"))

        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val pngHash = Protocol.sha256Hex(fakePng)
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"hash":"$pngHash"}"""),
        )
        val imgRes = pcClient.sendClipboardImage(fakePng, pngHash)
        assertTrue(imgRes.isSuccess)
        val clipImgReq = mockServer.takeRequest()
        assertEquals("/api/clipboard", clipImgReq.path)
        assertEquals("image/png", clipImgReq.getHeader("Content-Type"))
        assertEquals(pngHash, clipImgReq.getHeader("X-Clipboard-Hash"))
        assertEquals("android", clipImgReq.getHeader("X-Clipboard-Origin"))

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true}"""),
        )
        val remoteRes = pcClient.sendRemoteInput(Protocol.RemoteInputCommand.KeyPress("enter"))
        assertTrue(remoteRes.isSuccess)
        val remoteReq = mockServer.takeRequest()
        assertEquals("/api/remote-input", remoteReq.path)
        assertEquals("Bearer bearer-secret", remoteReq.getHeader("Authorization"))
        val remoteBody = JSONObject(remoteReq.body.readUtf8())
        assertEquals("key_press", remoteBody.getString("action"))
        assertEquals("enter", remoteBody.getString("key"))
    }

    @Test
    fun uploadBytes_setsScanRequestIdHeaderWhenProvided() = runBlocking {
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"transferId":"tx-scan-1","savedPath":"C:\\scans\\doc.pdf"}"""),
        )

        val payload = "%PDF-1.4\n...".toByteArray(StandardCharsets.UTF_8)
        val res = pcClient.uploadBytes(
            bytes = payload,
            fileName = "20261202_090000_scan.pdf",
            mimeType = "application/pdf",
            kind = Protocol.TransferKind.FILE,
            transferId = "tx-scan-1",
            scanRequestId = "scan-req-999",
        )
        assertTrue(res.isSuccess)

        val recorded = mockServer.takeRequest()
        assertEquals("/api/upload", recorded.path)
        assertEquals("scan-req-999", recorded.getHeader(Protocol.HEADER_SCAN_REQUEST_ID))
        assertEquals("application/pdf", recorded.getHeader("X-Mime-Type"))
        assertEquals("file", recorded.getHeader("X-Transfer-Kind"))
    }
}
