package fr.bonamy.sports.core

import com.google.gson.JsonParser
import org.jsoup.Jsoup
import java.net.URI

/** An inspected browser-verification player; this is not a general browsing fallback. */
data class BrowserPlayer(val pageUrl: String, val parentUrl: String, val mediaUrl: String) {
    fun matchesMedia(url: String): Boolean = runCatching {
        val expected = URI(mediaUrl); val actual = URI(url)
        PlayerDestination.accepts(url) && expected.scheme == actual.scheme && expected.rawAuthority == actual.rawAuthority && expected.rawPath == actual.rawPath
    }.getOrDefault(false)

    companion object {
        internal fun parse(html: String, pageUrl: String, parentUrl: String): BrowserPlayer? = runCatching {
            val doc = Jsoup.parse(html, pageUrl)
            if (!doc.select("script[src]").any { script ->
                runCatching { URI(script.absUrl("src")) }.getOrNull()?.let {
                    it.scheme == "https" && it.host == "challenges.cloudflare.com" && it.path == "/turnstile/v0/api.js"
                } == true
            }) return null
            fun literal(name: String): String = JsonParser.parseString(Regex("""\bconst\s+$name\s*=\s*("(?:[^"\\]|\\.){1,16384}")\s*;""")
                .find(html)!!.groupValues[1]).asString
            val media = literal("SRC"); val channel = literal("CHANNEL")
            require(PlayerDestination.accepts(pageUrl) && PlayerDestination.accepts(parentUrl) && PlayerDestination.accepts(media))
            require(Regex("^[A-Za-z0-9_-]{1,128}$").matches(channel))
            require(URI(media).path.endsWith("/$channel/index.m3u8"))
            require(Regex("""\bconst\s+CHAL\s*=\s*\{""").containsMatchIn(html) && literal("TSITE").isNotBlank())
            BrowserPlayer(pageUrl, parentUrl, media)
        }.getOrNull()
    }
}
