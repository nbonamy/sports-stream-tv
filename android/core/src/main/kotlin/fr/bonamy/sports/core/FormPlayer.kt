package fr.bonamy.sports.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.FormBody
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URI
import java.util.Base64

/** Read the v4 loader's form and literal player configuration as data only. */
internal object FormPlayer {
    private data class Embed(val url: String, val payload: String)
    private data class Source(val url: String, val format: String, val keys: Map<String, String>)

    private fun embed(html: String, pageUrl: String): Embed? = runCatching {
        val doc = Jsoup.parse(html, pageUrl)
        val script = doc.select("script[data-pldm][data-pid][data-play]").firstOrNull {
            PlayerDestination.accepts(it.absUrl("src")) &&
                URI(it.absUrl("src")).path in setOf("/scripts/v1/embedv4.min.js", "/scripts/v2/embedv4.min.js")
        } ?: return null
        if (doc.select("#video-player,.video-player,.player-embed,.ratio").isEmpty()) return null
        val literal = Regex("""\b(?:const|let|var)\s+siteConfig\s*=\s*(\{[^\n]{1,65536}?\})\s*;""").find(html)?.groupValues?.get(1) ?: return null
        val config = JsonParser.parseString(literal).asJsonObject
        fun value(v: String?): String = requireNotNull(v).also { require(it.isNotBlank() && it.length <= 8192) }
        fun configValue(name: String): String {
            val v = config[name]
            require(v != null && v.isJsonPrimitive && (v.asJsonPrimitive.isString || v.asJsonPrimitive.isNumber))
            return value(v.asString)
        }
        val host = value(script.attr("data-pldm")).trim()
        val category = script.attr("data-gc").trim().ifEmpty { "sports" }
        require(!Regex("""[\s/\\?#@%]""").containsMatchIn(host) && Regex("[A-Za-z0-9_-]+").matches(category))
        val url = "https://$host/vimpl/$category"
        require(PlayerDestination.accepts(url))
        val data = JsonObject().apply {
            addProperty("pid", value(script.attr("data-pid")).trim())
            addProperty("vimg", value(script.attr("data-play")).trim())
            addProperty("player", script.attr("data-player").trim().ifEmpty { "jw" })
            addProperty("csrf", configValue("csrf")); addProperty("csrf_ip", configValue("csrf_ip"))
            addProperty("expires", configValue("sec_expires")); addProperty("sec_hash", configValue("sec_hash"))
        }
        val payload = Base64.getEncoder().encodeToString(data.toString().toByteArray(Charsets.UTF_8))
        require(payload.length <= 60000)
        Embed(url, payload)
    }.getOrNull()

    private fun source(html: String): Source? = runCatching {
        val literal = Regex("""\bwindow\.STUDY_CONFIG\s*=\s*(\{[^\n]{1,65536}?\})\s*;""").find(html)?.groupValues?.get(1) ?: return null
        val config = JsonParser.parseString(literal).asJsonObject
        val source = config.getAsJsonObject("source")
        val format = if (source["dash"]?.isJsonPrimitive == true && source["dash"].asJsonPrimitive.isString) "dash" else "hls"
        val url = source[format].asString
        require(PlayerDestination.accepts(url) && URI(url).path.endsWith(if (format == "dash") ".mpd" else ".m3u8"))
        require(config["headers"] == null || config.getAsJsonObject("headers").size() == 0)
        require(config["additionalMediaOrigins"] == null || config.getAsJsonArray("additionalMediaOrigins").size() == 0)
        val keys = linkedMapOf<String, String>()
        source["drm"]?.let { data ->
            val drm = data.asJsonObject
            val entries = drm.getAsJsonArray("clearkey")
            require(drm.size() == 1 && entries.size() in 1..16)
            for (entry in entries) {
                val kid = entry.asJsonObject["kid"]; val key = entry.asJsonObject["key"]
                require(kid.isJsonPrimitive && kid.asJsonPrimitive.isString && key.isJsonPrimitive && key.asJsonPrimitive.isString)
                require(Regex("(?i)^[0-9a-f]{32}$").matches(kid.asString) && Regex("(?i)^[0-9a-f]{32}$").matches(key.asString))
                require(keys.put(kid.asString.lowercase(), key.asString.lowercase()) == null)
            }
        }
        Source(url, format, keys)
    }.getOrNull()

    suspend fun resolve(html: String, pageUrl: String, http: PageClient): ResolvedStream? {
        val embed = embed(html, pageUrl) ?: return null
        fun headers(url: String): Map<String, String> {
            val origin = URI(url).let { "${it.scheme}://${it.rawAuthority}" }
            return mapOf("Referer" to "$origin/", "Origin" to origin, "User-Agent" to PageClient.USER_AGENT)
        }
        val player = http.postPlayerPage(embed.url, headers(pageUrl), FormBody.Builder().add("payload", embed.payload).build())
        val source = source(player.body) ?: return null
        val headers = headers(player.url)
        val manifest = http.getPlayerPage(source.url, headers)
        val valid = if (source.format == "dash") Jsoup.parse(manifest.body, "", Parser.xmlParser())
            .select("MPD[xmlns=urn:mpeg:dash:schema:mpd:2011] > Period").isNotEmpty()
            else manifest.body.trimStart().startsWith("#EXTM3U")
        require(valid) { "Invalid player manifest" }
        return ResolvedStream(source.url, headers, null, source.format, source.keys)
    }
}
