package fr.bonamy.sports.core

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import java.net.URI

/** A fresh playlist and the request context required for playlists, keys and media segments. */
data class ResolvedStream(val url: String, val headers: Map<String, String>, val expiresAtMillis: Long?,
    val format: String = "hls", val clearKeys: Map<String, String> = emptyMap())

object PlayerPageParser {
    internal fun tokenLifetimeSeconds(html: String, playlist: String): Long? =
        Regex("""\bstreamUrl\s*:\s*(['"])(https?[^'"\s]+)\1\s*,\s*channelSlug\s*:\s*(['"])[A-Za-z0-9_-]{1,128}\3\s*,\s*tokenExpiresIn\s*:\s*(\d{1,5})\s*[,}]""")
            .findAll(html)
            .firstOrNull { it.groupValues[2].replace("\\/", "/").replace("&amp;", "&") == playlist }
            ?.groupValues?.get(4)?.toLongOrNull()?.takeIf { it in 1..86400 }

    fun playlist(html: String): String? {
        BarecropConfigParser.playlist(html)?.takeIf { isHls(it) }?.let { return it }
        IndexedPlaylistParser.parse(html)?.takeIf { isHls(it) }?.let { return it }
        // Bind a literal array to the exact index selected by the player. This is the
        // player form used by in-stream; never fall back to a different array entry.
        val indexedSource = Regex("""\b(?:source|file|src)\s*:\s*([A-Za-z_$][\w$]*)\s*\[\s*(\d{1,4})\s*]\s*[,}]""")
        for (source in indexedSource.findAll(html)) {
            arrayEntry(html, source.groupValues[1], source.groupValues[2].toInt())?.let { return it }
        }
        // Read the initial source from a literal getter, without executing fallback logic.
        for (source in Regex("""\b(?:source|file|src)\s*:\s*([A-Za-z_$][\w$]*)\(\s*\)\s*[,}]""").findAll(html)) {
            val name = Regex.escape(source.groupValues[1])
            val getter = Regex("""\bfunction\s+$name\(\s*\)\s*\{\s*return\s+([A-Za-z_$][\w$]*)\[\s*([A-Za-z_$][\w$]*)\s*\]\s*;?\s*\}""").find(html) ?: continue
            val indexName = Regex.escape(getter.groupValues[2])
            val index = Regex("""\b(?:var|let|const)\s+$indexName\s*=\s*(\d{1,4})\s*;""").find(html)?.groupValues?.get(1)?.toInt() ?: continue
            arrayEntry(html, getter.groupValues[1], index)?.let { return it }
        }
        // Parse data only. Never evaluate JavaScript or load the provider's advertising scripts.
        val expression = Regex("""return\s*\(\s*(\[\s*".*?])\.join\(\s*""\s*\)(.*?)\)\s*;""", RegexOption.DOT_MATCHES_ALL)
            .find(html)
        if (expression != null) {
            val base = decodeArray(expression.groupValues[1]) ?: return null
            var suffix = expression.groupValues[2]
            var value = base
            val variable = Regex("""^\s*\+\s*(\w+)\.join\(\s*""\s*\)""")
            val element = Regex("""^\s*\+\s*document\.getElementById\(['"]([^'"]+)['"]\)\.innerHTML""")
            while (suffix.isNotBlank()) {
                val v = variable.find(suffix)
                val e = element.find(suffix)
                when {
                    v != null -> {
                        val declaration = Regex("""\b(?:var|let|const)\s+${Regex.escape(v.groupValues[1])}\s*=\s*(\[.*?]);""", RegexOption.DOT_MATCHES_ALL).find(html)
                            ?: return null
                        value += decodeArray(declaration.groupValues[1]) ?: return null
                        suffix = suffix.substring(v.value.length)
                    }
                    e != null -> {
                        value += Jsoup.parse(html).getElementById(e.groupValues[1])?.html() ?: return null
                        suffix = suffix.substring(e.value.length)
                    }
                    else -> return null // A changed expression needs an explicit parser update.
                }
            }
            if (isHls(value)) return value
        }
        val direct = Regex("""\b(?:source|file|src|streamUrl)\s*[:=]\s*['"](https?[^'"\s]+)['"]""")
            .findAll(html).map { it.groupValues[1].replace("\\/", "/").replace("&amp;", "&") }
            .firstOrNull { isHls(it) }
        if (direct != null) return direct
        // Players may bind source/file/src to a separately declared literal URL.
        return Regex("""\b(?:source|file|src)\s*:\s*([A-Za-z_$][\w$]*)\s*[,}]""")
            .findAll(html).mapNotNull { source ->
                val name = Regex.escape(source.groupValues[1])
                Regex("""\b(?:var|let|const)\s+$name\s*=\s*(['"])(https?[^'"\s]+)\1\s*;""")
                    .find(html)?.groupValues?.get(2)?.replace("\\/", "/")?.replace("&amp;", "&")
            }.firstOrNull { isHls(it) }
    }

    private fun arrayEntry(html: String, name: String, index: Int): String? = runCatching {
        val declaration = Regex("""\b(?:var|let|const)\s+${Regex.escape(name)}\s*=\s*(\[[^]]{0,65536}])\s*;""")
            .find(html)?.groupValues?.get(1) ?: return null
        val values = JsonParser.parseString(declaration).asJsonArray
        require(values.size() <= 128 && values.all { it.isJsonPrimitive && it.asJsonPrimitive.isString })
        if (index in 0 until values.size()) values[index].asString.takeIf { isHls(it) } else null
    }.getOrNull()

    /** Follow an explicit same-media CDN retry, never another numbered feed. */
    fun playlists(html: String): List<String> {
        val initial = playlist(html) ?: return emptyList()
        for (source in Regex("""\b(?:source|file|src)\s*:\s*([A-Za-z_$][\w$]*)\(\s*\)\s*[,}]""").findAll(html)) {
            val getter = Regex("""\bfunction\s+${Regex.escape(source.groupValues[1])}\(\s*\)\s*\{\s*return\s+([A-Za-z_$][\w$]*)\[\s*([A-Za-z_$][\w$]*)\s*\]\s*;?\s*\}""").find(html) ?: continue
            val array = Regex.escape(getter.groupValues[1]); val index = Regex.escape(getter.groupValues[2])
            val start = Regex("""\b(?:var|let|const)\s+$index\s*=\s*(\d{1,4})\s*;""").find(html)?.groupValues?.get(1)?.toInt() ?: continue
            val retry = Regex("""\b$index\+\+\s*;\s*(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*${Regex.escape(source.groupValues[1])}\(\s*\)\s*;""").find(html) ?: continue
            if (!Regex("""\b$index\s*>=\s*$array\.length\s*-\s*1""").containsMatchIn(html) ||
                !Regex("""\.load\(\s*\[\s*\{\s*file\s*:\s*${Regex.escape(retry.groupValues[1])}\s*,\s*type\s*:\s*['"]hls['"]""").containsMatchIn(html)) continue
            val mirrors = runCatching {
                val literal = Regex("""\b(?:var|let|const)\s+$array\s*=\s*(\[[^\]]{0,65536}\])\s*;""").find(html)?.groupValues?.get(1) ?: return@runCatching null
                val values = JsonParser.parseString(literal).asJsonArray
                require(values.size() <= 128 && values.all { it.isJsonPrimitive && it.asJsonPrimitive.isString && isHls(it.asString) })
                val urls = values.map { it.asString }
                require(urls.getOrNull(start) == initial)
                val first = URI(initial)
                require(urls.all { URI(it).let { u -> u.rawPath == first.rawPath && u.rawQuery == first.rawQuery && u.port == first.port && u.rawFragment == first.rawFragment } })
                urls.drop(start).take(4).distinct()
            }.getOrNull()
            if (mirrors != null) return mirrors
        }
        return listOf(initial)
    }

    private fun decodeArray(json: String): String? = runCatching {
        JsonParser.parseString(json).asJsonArray.joinToString("") {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
            it.asString
        }
    }.getOrNull()

    private fun isHls(value: String): Boolean = runCatching {
        val uri = URI(value)
        PlayerDestination.accepts(value) && uri.path.endsWith(".m3u8")
    }.getOrDefault(false)

    fun nextPages(html: String, pageUrl: String): List<String> {
        val doc = Jsoup.parse(html, pageUrl)
        val next = mutableListOf<String>()
        // This provider constructs its iframe from a channel ID and a known embed script.
        val wikiScript = doc.select("script[src]").firstOrNull {
            val raw = runCatching { URI(it.attr("src")) }.getOrNull() ?: return@firstOrNull false
            val source = it.absUrl("src")
            raw.userInfo == null && PlayerDestination.accepts(source) && runCatching {
                URI(source).let { uri -> uri.host == "igniteandship.com" && uri.path == "/wiki.js" }
            }.getOrDefault(false)
        }
        val channel = Regex("""\bfid\s*=\s*['"]([a-zA-Z0-9_-]+)['"]""").find(html)?.groupValues?.get(1)
        if (wikiScript != null && channel != null) next += "https://igniteandship.com/wiki.php?player=desktop&live=$channel"
        SessionPlayer.embed(html, pageUrl)?.let { next += it }
        next += PlayerEmbeds.candidates(doc)
        return next.filter(PlayerDestination::accepts).distinct().take(8)
    }
}

class StreamResolver(private val http: PageClient = PageClient(), private val trace: (String) -> Unit = {}) {
    /** Discover selectable streams without resolving signed media URLs or running scripts. */
    suspend fun streams(channel: Channel): List<StreamLink> {
        val result = mutableListOf<StreamLink>()
        for (link in channel.links) {
            val found = withTimeoutOrNull(20_000) { discover(link.url, SportsRepository.BASE, mutableSetOf(), 0) }.orEmpty()
            result += found.ifEmpty { listOf(link) }
        }
        return result.distinctBy { it.url }.mapIndexed { index, link -> link.copy(label = "Stream ${index + 1}") }
    }

    private suspend fun discover(url: String, parent: String, visited: MutableSet<String>, depth: Int): List<StreamLink> {
        if (depth > 3 || visited.size >= 12 || !visited.add(url)) return emptyList()
        try {
            val page = http.getPlayerPage(url, mapOf("Referer" to parent))
            val options = streamOptions(page.body, page.url)
            if (options.size > 1) return options
            for (next in PlayerPageParser.nextPages(page.body, page.url)) {
                val found = discover(next, page.url, visited, depth + 1)
                if (found.isNotEmpty()) return found
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Playback still gets a chance with the original channel URL. */ }
        return emptyList()
    }

    companion object {
        fun streamOptions(html: String, pageUrl: String): List<StreamLink> = Jsoup.parse(html, pageUrl)
            .select("a[href]").mapNotNull { anchor ->
                val number = Regex("(?i)^stream\\s*#?\\s*(\\d+)$").matchEntire(anchor.text().trim())?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                val url = anchor.absUrl("href")
                val uri = runCatching { URI(url) }.getOrNull() ?: return@mapNotNull null
                if (!PlayerDestination.accepts(url) || uri.host != URI(pageUrl).host) return@mapNotNull null
                number to StreamLink("Stream $number", url)
            }.sortedBy { it.first }.map { it.second }.distinctBy { it.url }
    }

    suspend fun resolve(link: StreamLink): ResolvedStream = withTimeoutOrNull(60_000) {
        val visited = mutableSetOf<String>()
        walk(link.url, SportsRepository.BASE, visited, 0)
            ?: throw SourceUnavailable("This source is offline or its player is not supported yet. Try another source.")
    } ?: throw SourceUnavailable("The source took too long to respond. Try another source.")

    private suspend fun walk(url: String, parent: String, visited: MutableSet<String>, depth: Int): ResolvedStream? {
        if (depth > 6 || visited.size >= 12 || !visited.add(url)) return null
        try {
            trace("Reading ${URI(url).host}")
            val requestedAt = System.currentTimeMillis()
            val page = http.getPlayerPage(url, mapOf("Referer" to parent))
            FormPlayer.resolve(page.body, page.url, http)?.let { return it }
            PortalPlayer.resolve(page.body, page.url, http)?.let { return it }
            SessionPlayer.resolve(page.body, page.url, http)?.let { return it }
            for (playlist in PlayerPageParser.playlists(page.body)) {
                val origin = URI(page.url).let { "${it.scheme}://${it.rawAuthority}" }
                val headers = mapOf("Referer" to "$origin/", "Origin" to origin, "User-Agent" to PageClient.USER_AGENT)
                val host = URI(playlist).host
                trace("Checking HLS at $host")
                val manifest = try { http.getPlayerPage(playlist, headers) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        trace("HLS at $host: ${if (e is SourceUnavailable) e.message else e.javaClass.simpleName}")
                        continue
                    }
                if (manifest.body.trimStart().startsWith("#EXTM3U")) {
                    val query = playlist.toHttpUrl()
                    val expiry = (query.queryParameter("expires")
                        ?: query.queryParameter("e")?.takeIf { !query.queryParameter("st").isNullOrEmpty() })
                        ?.takeIf { it.matches(Regex("[0-9]{1,12}")) }?.toLong()?.times(1000)
                    val relativeExpiry = if (expiry == null && !query.queryParameter("token").isNullOrEmpty()) {
                        PlayerPageParser.tokenLifetimeSeconds(page.body, playlist)?.let { requestedAt + it * 1000 }
                    } else null
                    return ResolvedStream(playlist, headers, expiry ?: relativeExpiry)
                }
                trace("HLS at $host: response was not an HLS manifest")
            }
            BrowserPlayer.parse(page.body, page.url, parent)?.let {
                throw SourceUnavailable("This source requires browser verification.", it)
            }
            for (next in PlayerPageParser.nextPages(page.body, page.url)) {
                walk(next, page.url, visited, depth + 1)?.let { return it }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e is SourceUnavailable && e.browserPlayer != null) throw e
            trace("${URI(url).host}: ${if (e is SourceUnavailable) e.message else e.javaClass.simpleName}")
        }
        return null
    }
}
