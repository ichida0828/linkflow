package app.linkflow.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

class RelayClientTest {

    private val authToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val bearerToken = "local-http-bearer-token-xyz"

    private lateinit var mockRelayServer: MockWebServer
    private lateinit var localIdentity: TlsHelper.DeviceTlsIdentity
    private lateinit var localServer: LocalHttpServer
    private var uploadedBytesToLocal: ByteArray = ByteArray(0)
    private var uploadedFilenameToLocal: String? = null

    private val fakePhotoItem = Protocol.PhotoItem(
        id = "42",
        name = "test.jpg",
        mimeType = "image/jpeg",
        size = 6,
        takenAt = 1733000000000L,
        width = 800,
        height = 600,
    )
    private val fakeThumb = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x12, 0x34, 0xFF.toByte(), 0xD9.toByte())

    @Before
    fun setUp() {
        localIdentity = TlsHelper.generateSelfSignedIdentity()
        localServer = LocalHttpServer(
            port = 0,
            sslServerSocketFactory = TlsHelper.createServerSslSocketFactory(localIdentity),
            pcTokensProvider = { mapOf("pc-1" to bearerToken) },
            deviceIdProvider = { "android-dev-1" },
            deviceNameProvider = { "Pixel Test" },
            isMeteredProvider = { false },
            photoProvider = object : PhotoProvider {
                override fun getRecentPhotos(limit: Int) = listOf(fakePhotoItem)
                override fun loadThumbnailJpeg(photoId: String, maxEdgePx: Int) =
                    if (photoId == "42") fakeThumb else null
                override fun openOriginalPhoto(photoId: String): Pair<Protocol.PhotoItem, InputStream>? =
                    if (photoId == "42") fakePhotoItem to ByteArrayInputStream(fakeThumb) else null
            },
            onKnock = { _, _, _, _ -> },
            onUpload = { transferId, fileName, _, _, _, stream ->
                uploadedFilenameToLocal = fileName
                uploadedBytesToLocal = stream.readBytes()
                Protocol.UploadResponse(ok = true, transferId = transferId, savedPath = "content://saved")
            },
            onOpenUrl = {},
        )
        localServer.startServer()

        mockRelayServer = MockWebServer()
        mockRelayServer.start()
    }

    @After
    fun tearDown() {
        localServer.stop()
        mockRelayServer.shutdown()
    }

    @Test
    fun relayClient_handlesE2eWsScreenAndBidirectionalChunkedHttpTunnel() = runBlocking {
        val keys = RelayCrypto.deriveKeys(authToken)
        // モック PC 側の E2E セッション（Android からの HELLO に返信してハンドシェイクを完了させる）
        val pcCipher = RelayCrypto.RelaySession(
            helloMacKey = keys.helloMacKey,
            baseKey = keys.baseKey,
            localRole = RelayCrypto.ROLE_PC,
        )

        val peerOnlineReady = CompletableDeferred<Unit>()
        val serverWsDeferred = CompletableDeferred<WebSocket>()
        var serverWsRef: WebSocket? = null
        val receivedWsByPc = CopyOnWriteArrayList<String>()
        val receivedScreenCtrlByPc = CopyOnWriteArrayList<String>()
        val receivedOutboundReqChunks = ByteArrayOutputStream()
        var receivedOutboundChunkCount = 0
        val outboundUploadDoneByPc = CompletableDeferred<Unit>()

        val inboundPhotosResult = CompletableDeferred<Pair<Int, ByteArray>>()
        val inboundThumbResult = CompletableDeferred<Pair<Int, ByteArray>>()
        val inboundUploadResult = CompletableDeferred<Pair<Int, ByteArray>>()

        val activeInboundResMap = mutableMapOf<String, Pair<Int, ByteArrayOutputStream>>()

        mockRelayServer.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverWsRef = webSocket
                        serverWsDeferred.complete(webSocket)
                        webSocket.send("""{"relay":"status","peerOnline":true}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text == "ping") {
                            webSocket.send("pong")
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val packet = bytes.toByteArray()
                        if (RelayCrypto.looksLikeHello(packet)) {
                            pcCipher.handleHello(packet).reply?.let { webSocket.send(it.toByteString()) }
                            return
                        }
                        val plain = pcCipher.decrypt(packet)
                        val frame = RelayCrypto.unpackFrame(plain)
                        when (frame.type) {
                            RelayCrypto.FRAME_WS_JSON -> {
                                receivedWsByPc.add(String(frame.payload, StandardCharsets.UTF_8))
                            }
                            RelayCrypto.FRAME_PC_SCREEN_CTRL -> {
                                receivedScreenCtrlByPc.add(String(frame.payload, StandardCharsets.UTF_8))
                            }
                            RelayCrypto.FRAME_HTTP_REQ_START -> {
                                val json = JSONObject(String(frame.payload, StandardCharsets.UTF_8))
                                val reqId = json.getString("id")
                                val resStart = JSONObject()
                                    .put("id", reqId)
                                    .put("status", 200)
                                    .put("headers", JSONObject().put("content-type", "application/json"))
                                    .toString()
                                val resBody = """{"ok":true,"transferId":"tx-relay","savedPath":"C:\\relay.bin"}"""
                                val resEnd = JSONObject().put("id", reqId).toString()

                                // 後続の CHUNK / END を受け取った後に応答するため ID を記憶する
                                receivedOutboundReqChunks.reset()
                                receivedOutboundChunkCount = 0
                                webSocket.send(
                                    pcCipher.encrypt(
                                        RelayCrypto.packFrame(
                                            RelayCrypto.FRAME_HTTP_RES_START,
                                            resStart.toByteArray(StandardCharsets.UTF_8),
                                        ),
                                    ).let { it.toByteString(0, it.size) },
                                )
                                webSocket.send(
                                    pcCipher.encrypt(
                                        RelayCrypto.packHttpChunkFrame(
                                            RelayCrypto.FRAME_HTTP_RES_CHUNK,
                                            reqId,
                                            resBody.toByteArray(StandardCharsets.UTF_8),
                                        ),
                                    ).let { it.toByteString(0, it.size) },
                                )
                                // END 受信後に RES_END を返すよう記録
                                outboundUploadDoneByPc.invokeOnCompletion {
                                    // no-op
                                }
                                synchronized(activeInboundResMap) {
                                    activeInboundResMap["__pending_outbound__"] = 200 to ByteArrayOutputStream().apply {
                                        write(resEnd.toByteArray(StandardCharsets.UTF_8))
                                    }
                                }
                            }
                            RelayCrypto.FRAME_HTTP_REQ_CHUNK -> {
                                val chunk = RelayCrypto.unpackHttpChunkPayload(frame.payload)
                                receivedOutboundChunkCount++
                                receivedOutboundReqChunks.write(chunk.data)
                            }
                            RelayCrypto.FRAME_HTTP_REQ_END -> {
                                val json = JSONObject(String(frame.payload, StandardCharsets.UTF_8))
                                val reqId = json.getString("id")
                                val resEnd = JSONObject().put("id", reqId).toString()
                                val enc = pcCipher.encrypt(
                                    RelayCrypto.packFrame(
                                        RelayCrypto.FRAME_HTTP_RES_END,
                                        resEnd.toByteArray(StandardCharsets.UTF_8),
                                    ),
                                )
                                webSocket.send(enc.toByteString(0, enc.size))
                                outboundUploadDoneByPc.complete(Unit)
                            }
                            RelayCrypto.FRAME_HTTP_RES_START -> {
                                val json = JSONObject(String(frame.payload, StandardCharsets.UTF_8))
                                val id = json.getString("id")
                                activeInboundResMap[id] = json.getInt("status") to ByteArrayOutputStream()
                            }
                            RelayCrypto.FRAME_HTTP_RES_CHUNK -> {
                                val chunk = RelayCrypto.unpackHttpChunkPayload(frame.payload)
                                activeInboundResMap[chunk.id]?.second?.write(chunk.data)
                            }
                            RelayCrypto.FRAME_HTTP_RES_END -> {
                                val json = JSONObject(String(frame.payload, StandardCharsets.UTF_8))
                                val id = json.getString("id")
                                val entry = activeInboundResMap.remove(id) ?: return
                                val pair = entry.first to entry.second.toByteArray()
                                when (id) {
                                    "req-photos" -> inboundPhotosResult.complete(pair)
                                    "req-thumb" -> inboundThumbResult.complete(pair)
                                    "req-upload" -> inboundUploadResult.complete(pair)
                                }
                            }
                        }
                    }
                },
            ),
        )

        val receivedWsByAndroid = CopyOnWriteArrayList<String>()
        val receivedScreenFramesByAndroid = CopyOnWriteArrayList<ByteArray>()
        val baseHttpUrl = mockRelayServer.url("/").toString().trimEnd('/')

        val relayClient = RelayClient(
            relayUrl = baseHttpUrl,
            authToken = authToken,
            tlsIdentityProvider = { localIdentity },
            localPortProvider = { localServer.listeningPort },
            onWsJsonReceived = { receivedWsByAndroid.add(it) },
            onScreenFrameReceived = { receivedScreenFramesByAndroid.add(it) },
            onPeerOnlineChanged = { online ->
                if (online) peerOnlineReady.complete(Unit)
            },
        )

        val loopJob = launch {
            relayClient.connectAndWait()
        }

        try {
            withTimeout(5_000L) {
                peerOnlineReady.await()
            }
            val serverWs = serverWsDeferred.await()

            // 1. WS_JSON & PC_SCREEN_CTRL / PC_SCREEN_FRAME 双方向確認
            assertTrue(relayClient.sendWsJson("""{"type":"hello","transport":"relay"}"""))
            assertTrue(relayClient.sendScreenControl("start", Protocol.SCREEN_QUALITY_LOW))

            val pcWsEnc = pcCipher.encrypt(
                RelayCrypto.packFrame(
                    RelayCrypto.FRAME_WS_JSON,
                    """{"type":"open_url","url":"https://example.com"}""".toByteArray(StandardCharsets.UTF_8),
                ),
            )
            serverWs.send(pcWsEnc.toByteString(0, pcWsEnc.size))

            val screenPayload = Protocol.packScreenFrame(320, 180, fakeThumb)
            val pcScreenEnc = pcCipher.encrypt(
                RelayCrypto.packFrame(RelayCrypto.FRAME_PC_SCREEN_FRAME, screenPayload),
            )
            serverWs.send(pcScreenEnc.toByteString(0, pcScreenEnc.size))

            // 2. PC -> Android: GET /api/photos/recent (LocalHttpServer へ TLS ピンニング転送)
            fun sendPcHttpRequest(id: String, method: String, path: String, headers: Map<String, String>, body: ByteArray? = null) {
                val startJson = JSONObject().apply {
                    put("id", id)
                    put("method", method)
                    put("path", path)
                    put("headers", JSONObject().apply { headers.forEach { (k, v) -> put(k, v) } })
                    if (body != null) put("contentLength", body.size.toLong())
                }.toString()
                val startEnc = pcCipher.encrypt(
                    RelayCrypto.packFrame(RelayCrypto.FRAME_HTTP_REQ_START, startJson.toByteArray(StandardCharsets.UTF_8)),
                )
                serverWs.send(startEnc.toByteString(0, startEnc.size))
                if (body != null && body.isNotEmpty()) {
                    var offset = 0
                    while (offset < body.size) {
                        val end = minOf(offset + RelayCrypto.MAX_HTTP_CHUNK_BYTES, body.size)
                        val chunkEnc = pcCipher.encrypt(
                            RelayCrypto.packHttpChunkFrame(
                                RelayCrypto.FRAME_HTTP_REQ_CHUNK,
                                id,
                                body.copyOfRange(offset, end),
                            ),
                        )
                        serverWs.send(chunkEnc.toByteString(0, chunkEnc.size))
                        offset = end
                    }
                }
                val endJson = JSONObject().put("id", id).toString()
                val endEnc = pcCipher.encrypt(
                    RelayCrypto.packFrame(RelayCrypto.FRAME_HTTP_REQ_END, endJson.toByteArray(StandardCharsets.UTF_8)),
                )
                serverWs.send(endEnc.toByteString(0, endEnc.size))
            }

            sendPcHttpRequest(
                id = "req-photos",
                method = "GET",
                path = "/api/photos/recent?limit=10",
                headers = mapOf("Authorization" to "Bearer $bearerToken"),
            )
            val (photosStatus, photosBody) = withTimeout(5_000L) { inboundPhotosResult.await() }
            assertEquals(200, photosStatus)
            assertEquals(1, JSONObject(String(photosBody, StandardCharsets.UTF_8)).getJSONArray("items").length())

            // 3. PC -> Android: GET /api/photos/42/thumb
            sendPcHttpRequest(
                id = "req-thumb",
                method = "GET",
                path = "/api/photos/42/thumb",
                headers = mapOf("Authorization" to "Bearer $bearerToken"),
            )
            val (thumbStatus, thumbBody) = withTimeout(5_000L) { inboundThumbResult.await() }
            assertEquals(200, thumbStatus)
            assertArrayEquals(fakeThumb, thumbBody)

            // 4. PC -> Android: POST /api/upload (1.1 MiB 複数チャンク分割)
            val bigInboundPayload = ByteArray(1_150_000) { (it % 239).toByte() }
            sendPcHttpRequest(
                id = "req-upload",
                method = "POST",
                path = "/api/upload",
                headers = mapOf(
                    "Authorization" to "Bearer $bearerToken",
                    "Content-Type" to "application/octet-stream",
                    "X-Transfer-Id" to "tx-in-big",
                    "X-File-Name" to "big_file.bin",
                    "X-Transfer-Kind" to "file",
                    "X-File-Size" to bigInboundPayload.size.toString(),
                ),
                body = bigInboundPayload,
            )
            val (uploadStatus, _) = withTimeout(10_000L) { inboundUploadResult.await() }
            assertEquals(200, uploadStatus)
            assertEquals("big_file.bin", uploadedFilenameToLocal)
            assertArrayEquals(bigInboundPayload, uploadedBytesToLocal)

            // 5. Android -> PC: POST /api/upload (1.1 MiB 複数チャンク分割送信)
            val bigOutboundPayload = ByteArray(1_150_000) { (it % 199).toByte() }
            val outboundRes = relayClient.sendHttpRequest(
                method = "POST",
                path = "/api/upload",
                headers = mapOf("Authorization" to "Bearer $bearerToken"),
                contentLength = bigOutboundPayload.size.toLong(),
                bodyStreamProvider = { ByteArrayInputStream(bigOutboundPayload) },
            )
            withTimeout(5_000L) { outboundUploadDoneByPc.await() }
            assertEquals(200, outboundRes.status)
            assertEquals(3, receivedOutboundChunkCount)
            assertArrayEquals(bigOutboundPayload, receivedOutboundReqChunks.toByteArray())

            // WS と映像フレームも届いていること
            assertTrue(receivedWsByPc.any { it.contains("hello") })
            assertTrue(receivedScreenCtrlByPc.any { it.contains("start") && it.contains("low") })
            assertTrue(receivedWsByAndroid.any { it.contains("open_url") })
            assertEquals(1, receivedScreenFramesByAndroid.size)
            assertArrayEquals(screenPayload, receivedScreenFramesByAndroid[0])

            // 接続リクエストのヘッダ・クエリ確認
            val upgradeReq = mockRelayServer.takeRequest()
            assertEquals("/ws?room=${keys.roomId}&role=android", upgradeReq.path)
            assertEquals("Bearer ${keys.authProof}", upgradeReq.getHeader("Authorization"))
        } finally {
            runCatching { serverWsRef?.close(1000, "test_done") }
            relayClient.close()
            loopJob.cancel()
            kotlinx.coroutines.withTimeoutOrNull(1_000L) { loopJob.join() }
        }
    }

    @Test
    fun relayClient_isNotConnectedUntilHandshakeCompletes() = runBlocking {
        val keys = RelayCrypto.deriveKeys(authToken)
        val pcSession = RelayCrypto.RelaySession(
            helloMacKey = keys.helloMacKey,
            baseKey = keys.baseKey,
            localRole = RelayCrypto.ROLE_PC,
        )
        val helloReceived = CompletableDeferred<ByteArray>()
        val serverWsDeferred = CompletableDeferred<WebSocket>()
        val dataFromAndroid = CopyOnWriteArrayList<String>()

        mockRelayServer.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverWsDeferred.complete(webSocket)
                        webSocket.send("""{"relay":"status","peerOnline":true}""")
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val packet = bytes.toByteArray()
                        if (RelayCrypto.looksLikeHello(packet)) {
                            // 2 通目からは、PC の返信に対する Android の返事
                            if (!helloReceived.complete(packet)) pcSession.handleHello(packet)
                            return
                        }
                        val plain = runCatching { pcSession.decrypt(packet) }.getOrNull() ?: return
                        val frame = RelayCrypto.unpackFrame(plain)
                        if (frame.type == RelayCrypto.FRAME_WS_JSON) {
                            dataFromAndroid.add(String(frame.payload, StandardCharsets.UTF_8))
                        }
                    }
                },
            ),
        )

        val onlineEvents = CopyOnWriteArrayList<Boolean>()
        val relayClient = RelayClient(
            relayUrl = mockRelayServer.url("/").toString().trimEnd('/'),
            authToken = authToken,
            tlsIdentityProvider = { localIdentity },
            localPortProvider = { localServer.listeningPort },
            onWsJsonReceived = {},
            onPeerOnlineChanged = { onlineEvents.add(it) },
        )
        val loopJob = launch { relayClient.connectAndWait() }

        try {
            // Android から HELLO（seen=0）が届く。PC がまだ返信していないので通信不可
            val hello = withTimeout(5_000L) { helloReceived.await() }
            val parsed = RelayCrypto.parseHello(keys.helloMacKey, hello, RelayCrypto.ROLE_ANDROID)
            assertTrue(parsed != null)
            assertArrayEquals(ByteArray(32), parsed!!.seenPeerNonce)
            assertEquals(false, relayClient.isPeerOnline())
            assertEquals(RelayClient.RelayState.WAITING_PEER, relayClient.currentStatus().state)
            assertEquals(false, relayClient.sendWsJson("""{"type":"early"}"""))
            assertTrue(onlineEvents.isEmpty())

            // PC が HELLO に返信すると確立し、以後は送信できる
            val reply = pcSession.handleHello(hello).reply!!
            serverWsDeferred.await().send(reply.toByteString(0, reply.size))
            val deadline = System.currentTimeMillis() + 5_000L
            while (!relayClient.isPeerOnline() && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(10L)
            }
            assertTrue(relayClient.isPeerOnline())
            assertEquals(RelayClient.RelayState.CONNECTED, relayClient.currentStatus().state)
            assertEquals(listOf(true), onlineEvents.toList())
            assertTrue(relayClient.sendWsJson("""{"type":"after"}"""))
            val deadline2 = System.currentTimeMillis() + 5_000L
            while (dataFromAndroid.isEmpty() && System.currentTimeMillis() < deadline2) {
                kotlinx.coroutines.delay(10L)
            }
            assertEquals(listOf("""{"type":"after"}"""), dataFromAndroid.toList())
        } finally {
            runCatching { serverWsDeferred.getCompleted().close(1000, "test_done") }
            relayClient.close()
            loopJob.cancel()
            kotlinx.coroutines.withTimeoutOrNull(1_000L) { loopJob.join() }
        }
    }

    @Test
    fun relayClient_sharedHttpClientIsNotShutDownOnClose() = runBlocking {
        val keys = RelayCrypto.deriveKeys(authToken)
        val pcSession = RelayCrypto.RelaySession(
            helloMacKey = keys.helloMacKey,
            baseKey = keys.baseKey,
            localRole = RelayCrypto.ROLE_PC,
        )
        val serverWsDeferred = CompletableDeferred<WebSocket>()
        mockRelayServer.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverWsDeferred.complete(webSocket)
                        webSocket.send("""{"relay":"status","peerOnline":true}""")
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val packet = bytes.toByteArray()
                        if (RelayCrypto.looksLikeHello(packet)) {
                            pcSession.handleHello(packet).reply?.let { webSocket.send(it.toByteString()) }
                        }
                    }
                },
            ),
        )

        val sharedClient = okhttp3.OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        val relayClient = RelayClient(
            relayUrl = mockRelayServer.url("/").toString().trimEnd('/'),
            authToken = authToken,
            tlsIdentityProvider = { localIdentity },
            localPortProvider = { localServer.listeningPort },
            onWsJsonReceived = {},
            sharedRelayHttpClient = sharedClient,
        )
        val loopJob = launch { relayClient.connectAndWait() }
        try {
            val deadline = System.currentTimeMillis() + 5_000L
            while (!relayClient.isPeerOnline() && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(10L)
            }
            assertTrue(relayClient.isPeerOnline())
        } finally {
            runCatching { serverWsDeferred.getCompleted().close(1000, "test_done") }
            relayClient.close()
            kotlinx.coroutines.withTimeoutOrNull(2_000L) { loopJob.join() }
            assertEquals(false, sharedClient.dispatcher.executorService.isShutdown)
            sharedClient.dispatcher.executorService.shutdown()
        }
    }
}
