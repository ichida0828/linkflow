package app.linkflow.android.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream

/** 登録済みの全 PC のトークンを受け付け、knock の送り主を特定する */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalHttpServerMultiPcTest {

    private lateinit var server: LocalHttpServer
    private lateinit var client: OkHttpClient
    private val tokens = mutableMapOf("pc-a" to "token-a-0123456789", "pc-b" to "token-b-9876543210")
    private var lastKnock: Triple<String, List<String>, Int>? = null

    @Before
    fun setUp() {
        val identity = TlsHelper.generateSelfSignedIdentity()
        server = LocalHttpServer(
            port = 0,
            sslServerSocketFactory = TlsHelper.createServerSslSocketFactory(identity),
            pcTokensProvider = { tokens.toMap() },
            deviceIdProvider = { "android-dev-1" },
            deviceNameProvider = { "Test Phone" },
            isMeteredProvider = { false },
            photoProvider = object : PhotoProvider {
                override fun getRecentPhotos(limit: Int) = emptyList<Protocol.PhotoItem>()
                override fun loadThumbnailJpeg(photoId: String, maxEdgePx: Int): ByteArray? = null
                override fun openOriginalPhoto(photoId: String): Pair<Protocol.PhotoItem, InputStream>? = null
            },
            onKnock = { pcId, hosts, port, _ -> lastKnock = Triple(pcId, hosts, port) },
            onUpload = { transferId, _, _, _, _, _ -> Protocol.UploadResponse(ok = true, transferId = transferId, savedPath = "x") },
            onOpenUrl = {},
        )
        server.startServer()
        client = TlsHelper.createPinnedOkHttpClient(identity.fingerprint)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun knock(token: String?, host: String = "192.168.1.10"): Int {
        val req = Request.Builder()
            .url("https://127.0.0.1:${server.listeningPort}/api/knock")
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .post("""{"pcHosts":["$host"],"pcPort":51820}""".toRequestBody("application/json".toMediaType()))
            .build()
        return client.newCall(req).execute().use { it.code }
    }

    @Test
    fun どの登録済み_PC_のトークンでも受け付けて送り主を特定する() {
        assertEquals(200, knock("token-a-0123456789", "10.0.0.1"))
        assertEquals("pc-a", lastKnock?.first)
        assertTrue("10.0.0.1" in lastKnock!!.second)
        assertEquals(200, knock("token-b-9876543210", "10.0.0.2"))
        assertEquals("pc-b", lastKnock?.first)
    }

    @Test
    fun 未登録や不正なトークンは401() {
        assertEquals(401, knock("token-a-0123456780"))
        assertEquals(401, knock("token-a"))
        assertEquals(401, knock(null))
        assertNull(lastKnock)
    }

    @Test
    fun 解除された_PC_のトークンは使えなくなる() {
        tokens.remove("pc-a")
        assertEquals(401, knock("token-a-0123456789"))
        assertEquals(200, knock("token-b-9876543210"))
    }

    @Test
    fun 登録が0台のときはすべて401() {
        tokens.clear()
        assertEquals(401, knock("token-a-0123456789"))
    }
}
