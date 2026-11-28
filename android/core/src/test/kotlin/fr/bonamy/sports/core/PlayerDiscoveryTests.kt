package fr.bonamy.sports.core

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.test.*

class PlayerDiscoveryTests {
    @Test fun `HLS config supplies a relative expiry for its selected manifest`() = runBlocking {
        val fixture = javaClass.getResourceAsStream("/streams/relative-expiry-case.json")!!.bufferedReader().use {
            com.google.gson.JsonParser.parseReader(it).asJsonObject
        }
        val page = fixture["pageUrl"].asString
        val manifest = fixture["manifestUrl"].asString
        val lifetime = fixture["lifetimeSeconds"].asLong * 1000
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val body = when (request.url.toString()) {
                page -> fixture["html"].asString
                manifest -> "#EXTM3U\n#EXTINF:6,\nsegment.ts"
                else -> error("Unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val started = System.currentTimeMillis()
        val stream = StreamResolver(PageClient(client)).resolve(StreamLink("Stream 1", page))
        assertTrue(assertNotNull(stream.expiresAtMillis) in started + lifetime..System.currentTimeMillis() + lifetime)
        assertEquals(listOf(page, manifest), requests.map { it.url.toString() })
        assertEquals("https://player.test/", requests.last().header("Referer"))
        assertEquals("https://player.test", requests.last().header("Origin"))
    }

    @Test fun `portal player resolves authenticated protobuf media without executing WASM`() = runBlocking {
        val fixture = javaClass.getResourceAsStream("/streams/portal-player-case.json")!!.bufferedReader().use {
            com.google.gson.JsonParser.parseReader(it).asJsonObject
        }
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); requests += request
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            when (request.url.toString()) {
                fixture["pageUrl"].asString -> response.body(fixture["html"].asString.toResponseBody())
                fixture["endpoint"].asString -> {
                    assertEquals("POST", request.method)
                    val sink = okio.Buffer(); request.body!!.writeTo(sink)
                    assertContentEquals(java.util.Base64.getDecoder().decode(fixture["requestBase64"].asString), sink.readByteArray())
                    assertEquals("application/octet-stream", request.body!!.contentType().toString())
                    response.header("island", fixture["key"].asString).body(java.util.Base64.getDecoder().decode(fixture["responseBase64"].asString).toResponseBody())
                }
                fixture["expectedUrl"].asString -> response.body("#EXTM3U\n#EXTINF:6,\nsegment.ts".toResponseBody())
                else -> error("Unexpected request")
            }.build()
        }.build()
        val result = StreamResolver(PageClient(client)).resolve(StreamLink("Stream 1", fixture["pageUrl"].asString))
        assertEquals(fixture["expectedUrl"].asString, result.url)
        assertEquals(listOf("GET", "POST", "GET"), requests.map { it.method })
        assertEquals("https://portal.test/", result.headers["Referer"])
        assertEquals("https://portal.test", result.headers["Origin"])
    }

    @Test fun `Canal stream one retries only its published same-media CDN mirror`() = runBlocking {
        val fixtures = javaClass.getResourceAsStream("/streams/mirror-cases.json")!!.bufferedReader().use {
            com.google.gson.JsonParser.parseReader(it).asJsonObject.getAsJsonArray("cases")
        }
        for (entry in fixtures) {
            val fixture = entry.asJsonObject
            val mirrors = fixture.getAsJsonArray("expected").map { it.asString }
            val selected = "https://wrapper.test/stream-one"; val player = "https://player.test/channel"
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request(); val url = request.url.toString(); requests += url
                val body = when (url) {
                    selected -> """<a href="/stream-two">Stream 2</a><iframe src="$player"></iframe>"""
                    player -> fixture["html"].asString
                    mirrors[0] -> throw java.net.SocketTimeoutException("Connection timed out")
                    else -> {
                        assertEquals(mirrors.getOrNull(1), url, "Unexpected mirror request")
                        assertEquals("https://player.test/", request.header("Referer"))
                        assertEquals("https://player.test", request.header("Origin"))
                        "#EXTM3U\n#EXTINF:6,\nsegment.ts"
                    }
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
            }.build()
            val resolver = StreamResolver(PageClient(client))
            if (mirrors.size > 1) {
                val stream = resolver.resolve(StreamLink("Stream 1", selected))
                assertEquals(mirrors[1], stream.url)
                assertEquals(fixture["expiry"]?.asLong, stream.expiresAtMillis)
            }
            else assertFailsWith<SourceUnavailable> { resolver.resolve(StreamLink("Stream 1", selected)) }
            assertEquals(listOf(selected, player) + mirrors, requests, fixture["name"].asString)
        }
    }

    @Test fun `form player rejects unsafe changed and incomplete shared cases`() = runBlocking {
        val fixture = javaClass.getResourceAsStream("/streams/form-player-case.json")!!.bufferedReader().use {
            com.google.gson.JsonParser.parseReader(it).asJsonObject
        }
        val expected = fixture.getAsJsonArray("expectedRequests").map { it.asString }
        for (entry in fixture.getAsJsonArray("rejections")) {
            val rejection = entry.asJsonObject
            val pages = fixture.getAsJsonObject("pages").entrySet().associate { it.key to it.value.asString }.toMutableMap()
            val changed = expected[rejection["pageIndex"].asInt]
            pages[changed] = pages.getValue(changed).replace(rejection["find"].asString, rejection["replacement"].asString)
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val url = chain.request().url.toString(); requests += url
                val body = pages[url] ?: error("Unexpected request")
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            assertFailsWith<SourceUnavailable>(rejection["name"].asString) {
                StreamResolver(PageClient(client)).resolve(StreamLink("Stream 2", fixture["selectedUrl"].asString))
            }
            assertEquals(expected.take(rejection["requestCount"].asInt), requests, rejection["name"].asString)
        }
    }

    @Test fun `form player posts selected payload and resolves DASH ClearKey data`() = runBlocking {
        val fixture = javaClass.getResourceAsStream("/streams/form-player-case.json")!!.bufferedReader().use {
            com.google.gson.JsonParser.parseReader(it).asJsonObject
        }
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val body = fixture.getAsJsonObject("pages")[chain.request().url.toString()]?.asString ?: error("Unexpected request")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val result = StreamResolver(PageClient(client)).resolve(StreamLink("Stream 2", fixture["selectedUrl"].asString))
        assertEquals(fixture.getAsJsonArray("expectedRequests").map { it.asString }, requests.map { it.url.toString() })
        assertEquals("POST", requests[2].method)
        val form = requests[2].body as FormBody
        assertEquals("payload", form.name(0))
        val payload = String(java.util.Base64.getDecoder().decode(form.value(0)), Charsets.UTF_8)
        assertEquals(fixture["payload"], com.google.gson.JsonParser.parseString(payload))
        assertEquals("https://wrapper.test/", requests[2].header("Referer"))
        assertEquals("https://wrapper.test", requests[2].header("Origin"))
        assertEquals(fixture.getAsJsonArray("expectedRequests")[3].asString, result.url)
        assertEquals("https://player.test/", result.headers["Referer"])
        assertEquals("dash", result.format)
        assertEquals(fixture.getAsJsonObject("expectedKeys").entrySet().associate { it.key to it.value.asString },
            result.clearKeys)
    }

    @Test fun `dynamic player rejects unsafe or incomplete shared session cases`() = runBlocking {
        val fixture = javaClass.getResourceAsStream("/streams/session-case.json")!!.bufferedReader().use {
            com.google.gson.JsonParser.parseReader(it).asJsonObject
        }
        val expected = fixture.getAsJsonArray("expectedRequests").map { it.asString }
        for (entry in fixture.getAsJsonArray("rejections")) {
            val rejection = entry.asJsonObject
            val pages = fixture.getAsJsonObject("pages").entrySet().associate { it.key to it.value.asString }.toMutableMap()
            val changed = expected[rejection["pageIndex"].asInt]
            pages[changed] = pages.getValue(changed).replace(rejection["find"].asString, rejection["replacement"].asString)
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val url = chain.request().url.toString()
                requests += url
                val body = pages[url] ?: error("Unexpected request")
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            assertFailsWith<SourceUnavailable>(rejection["name"].asString) {
                StreamResolver(PageClient(client)).resolve(StreamLink("Stream 1", fixture["selectedUrl"].asString))
            }
            assertEquals(expected.take(rejection["requestCount"].asInt), requests, rejection["name"].asString)
        }
    }

    @Test fun `dynamic player session follows shared request and renewal contract`() = runBlocking {
        val fixture = javaClass.getResourceAsStream("/streams/session-case.json")!!.bufferedReader().use {
            com.google.gson.JsonParser.parseReader(it).asJsonObject
        }
        val pages = fixture.getAsJsonObject("pages")
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val body = pages[chain.request().url.toString()]?.asString ?: error("Unexpected request")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val result = StreamResolver(PageClient(client)).resolve(StreamLink("Stream 1", fixture["selectedUrl"].asString))
        assertEquals(fixture.getAsJsonArray("expectedRequests").map { it.asString }, requests.map { it.url.toString() })
        assertEquals(fixture["expectedUrl"].asString, result.url)
        assertEquals(fixture["expectedExpiresAt"].asLong, result.expiresAtMillis)
        fixture.getAsJsonObject("expectedAuthHeaders").entrySet().forEach { (name, value) ->
            assertEquals(value.asString, requests[3].header(name))
        }
        assertEquals(PageClient.USER_AGENT, requests[3].header("User-Agent"))
        fixture.getAsJsonObject("expectedMediaHeaders").entrySet().forEach { (name, value) ->
            assertEquals(value.asString, result.headers[name])
        }
    }

    @Test fun `invalid and local destinations are rejected before a request is sent`() = runBlocking {
        var requested = false
        val http = PageClient(OkHttpClient.Builder().addInterceptor {
            requested = true; error("No request should be made")
        }.build())
        for (url in listOf("http://public.test/", "https://localhost/", "https://box.local/",
            "https://127.0.0.1/", "https://192.168.1.4/", "https://100.64.0.1/", "https://[::1]/",
            "https://[fd00::1]/", "https://user:password@public.test/", "https:///wiki.php",
            "https://public.test/a bad path", "file:///etc/hosts")) {
            assertFalse(PlayerDestination.accepts(url), url)
            assertFailsWith<SourceUnavailable> { http.getPlayerPage(url) }
        }
        assertFalse(requested)
        assertTrue(PlayerDestination.accepts("https://new-player.test/embed"))
    }

    @Test fun `public hostnames resolving to local addresses are blocked before connecting`() = runBlocking {
        var lookedUp = false
        val client = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookedUp = true
                return listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            }
        }).build()
        try {
            assertFailsWith<UnknownHostException> { PageClient(client).getPlayerPage("https://new-player.test/embed") }
            assertTrue(lookedUp)
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
    @Test fun `unseen domains work through discovery and resolution without changing stream selection`() = runBlocking {
        for (suffix in listOf("first", "rotated")) {
            val channel = "https://catalog.test/channel"
            val wrapper = "https://wrapper-$suffix.test/options"
            val selected = "https://wrapper-$suffix.test/two"
            val embed = "https://player-$suffix.test/embed"
            val media = "https://media-$suffix.test/live.m3u8"
            val requests = mutableListOf<Request>()
            val pages = mapOf(
                channel to """<iframe title="Advertisement" src="https://unrelated.test/ad"></iframe>
                    <iframe allowfullscreen src="$wrapper"></iframe>""",
                wrapper to """<a href="/one">Stream 1</a><a href="/two">Stream 2</a>""",
                selected to """<a href="/one">Stream 1</a><iframe src="$embed"></iframe>""",
                embed to """<script>var media = "$media"; new Clappr.Player({source: media, parentId: "#player"});</script>""",
                media to "#EXTM3U\n#EXTINF:6,\nsegment.ts",
            )
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                requests += chain.request()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body((pages[chain.request().url.toString()] ?: error("Unexpected request")).toResponseBody()).build()
            }.build()
            val resolver = StreamResolver(PageClient(client))
            val options = resolver.streams(Channel("Channel", listOf(StreamLink("Watch", channel))))
            assertEquals(listOf("https://wrapper-$suffix.test/one", selected), options.map { it.url })
            assertEquals(listOf(channel, wrapper), requests.map { it.url.toString() })
            requests.clear()
            val result = resolver.resolve(options[1])
            assertEquals(listOf(selected, embed, media), requests.map { it.url.toString() })
            assertEquals(media, result.url)
            assertEquals(selected, requests[1].header("Referer"))
            assertEquals("https://player-$suffix.test/", result.headers["Referer"])
        }
    }

    @Test fun `player frames precede generic frames and exclude hidden ads and tracking`() {
        val html = """<iframe src="https://generic.test/frame"></iframe>
            <iframe title="Advertisement" src="https://other.test/ad"></iframe>
            <div style="display:none"><iframe src="https://hidden.test/frame"></iframe></div>
            <iframe width="1" height="1" src="https://tracking.test/pixel"></iframe>
            <div class="chat-container"><iframe src="https://chat.test/frame"></iframe></div>
            <iframe id="video-player" allowfullscreen src="https://unseen.test/stream"></iframe>
            <iframe src="about:blank" data-src="https://lazy.test/embed"></iframe>"""
        assertEquals(listOf("https://unseen.test/stream", "https://lazy.test/embed", "https://generic.test/frame"),
            PlayerPageParser.nextPages(html, "https://catalog.test/channel"))
    }

    @Test fun `unknown player scripts do not become streams and traversal remains bounded`() = runBlocking<Unit> {
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString(); requests += url
            val html = (0..19).joinToString("") { """<iframe src="https://unknown$it.test/embed"></iframe>""" } +
                """<script src="https://unrelated.test/run.js"></script>"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(html.toResponseBody()).build()
        }.build()
        assertFailsWith<SourceUnavailable> {
            StreamResolver(PageClient(client)).resolve(StreamLink("Stream 1", "https://catalog.test/channel"))
        }
        assertTrue(requests.size <= 12)
        assertEquals(requests.distinct(), requests)
        assertFalse(requests.any { it.endsWith(".js") })
    }
}
