package fr.bonamy.sports.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The portal's protobuf/ChaCha20-Poly1305 protocol, without running its JS or WASM. */
internal object PortalPlayer {
    private fun route(html: String, pageUrl: String): String? {
        val uri = URI(pageUrl)
        if (!uri.path.startsWith("/embed/")) return null
        val route = uri.path.removePrefix("/embed/")
        if (route.length !in 1..1024 || !Regex("^[A-Za-z0-9_/-]+$").matches(route)) return null
        val doc = Jsoup.parse(html)
        if (doc.getElementById("player") == null) return null
        return route.takeIf { doc.select("script:not([src])").any { script ->
            val code = script.data()
            code.contains("location.protocol") && code.contains("location.host") &&
                code.contains("document.createElement(\"script\")") && code.contains("document.body.appendChild(") &&
                code.contains("\"/js/bundle-jw.js\"") && code.contains("\"/js/bundle.js\"")
        } }
    }

    private fun message(route: String): ByteArray {
        val value = route.toByteArray(Charsets.UTF_8)
        val output = ByteArrayOutputStream().apply { write(10) }
        var length = value.size
        while (length >= 128) { output.write((length and 127) or 128); length = length ushr 7 }
        output.write(length); output.write(value)
        return output.toByteArray()
    }

    private fun mediaField(bytes: ByteArray): String {
        require(bytes.size in 1..16384)
        var offset = 0
        fun integer(): Int {
            var value = 0
            for (shift in 0..28 step 7) {
                require(offset < bytes.size)
                val byte = bytes[offset++].toInt() and 255
                require(shift < 28 || byte < 8)
                value = value or ((byte and 127) shl shift)
                if (byte < 128) return value
            }
            error("Invalid player data")
        }
        var selected: String? = null
        var fields = 0
        while (offset < bytes.size) {
            require(++fields <= 8)
            val tag = integer(); require(tag > 0 && tag and 7 == 2)
            val length = integer(); require(length <= bytes.size - offset)
            if (tag ushr 3 == 1) {
                require(selected == null)
                selected = String(bytes, offset, length, Charsets.US_ASCII)
                require((offset until offset + length).all { bytes[it].toInt() in 33..126 })
            }
            offset += length
        }
        return requireNotNull(selected)
    }

    internal fun decode(bytes: ByteArray, key: String): String {
        require(key.length == 32 && key.all { it.code in 33..126 })
        val encoded = mediaField(bytes).map { ((it.code - 33 + 71) % 94 + 33).toChar() }.joinToString("")
        require(Regex("^[A-Za-z0-9+/]+={0,2}$").matches(encoded))
        val data = Base64.getDecoder().decode(encoded)
        require(data.size in 29..16384)
        val cipher = runCatching { Cipher.getInstance("ChaCha20-Poly1305") }
            .getOrElse { Cipher.getInstance("ChaCha20/Poly1305/NoPadding") }
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.toByteArray(Charsets.US_ASCII), "ChaCha20"), IvParameterSpec(data.copyOfRange(0, 12)))
        val url = String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
        require(PlayerDestination.accepts(url) && URI(url).path.endsWith(".m3u8"))
        return url
    }

    suspend fun resolve(html: String, pageUrl: String, http: PageClient): ResolvedStream? {
        val route = route(html, pageUrl) ?: return null
        val origin = URI(pageUrl).let { "${it.scheme}://${it.rawAuthority}" }
        val headers = mapOf("Referer" to "$origin/", "Origin" to origin, "User-Agent" to PageClient.USER_AGENT)
        val response = http.postPlayerBytes("$origin/fetch", headers,
            message(route).toRequestBody("application/octet-stream".toMediaType()))
        val url = decode(response.bytes, requireNotNull(response.headers["island"]))
        val manifest = http.getPlayerPage(url, headers)
        require(manifest.body.trimStart().startsWith("#EXTM3U")) { "Invalid player playlist" }
        return ResolvedStream(url, headers, null)
    }
}
