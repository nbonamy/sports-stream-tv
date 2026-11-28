package fr.bonamy.sports.core

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class Page(val url: String, val body: String, val headers: Map<String, String> = emptyMap(),
    val bytes: ByteArray = body.toByteArray(Charsets.UTF_8))
class SourceUnavailable(message: String, val browserPlayer: BrowserPlayer? = null) : IOException(message)

class PageClient(private val client: OkHttpClient) {
    constructor() : this(OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS).callTimeout(18, TimeUnit.SECONDS).build())
    private val playerClient by lazy {
        client.newBuilder().followSslRedirects(false).dns(object : Dns {
            override fun lookup(hostname: String) = client.dns.lookup(hostname).also { addresses ->
                if (addresses.isEmpty() || addresses.any { !PlayerDestination.isPublic(it) })
                    throw UnknownHostException("Player destination is not public")
            }
        }).addNetworkInterceptor { chain ->
            if (!PlayerDestination.accepts(chain.request().url.toString())) throw SourceUnavailable("Invalid player destination.")
            chain.proceed(chain.request())
        }.build()
    }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): Page = request(client, url, headers)

    suspend fun getPlayerPage(url: String, headers: Map<String, String> = emptyMap()): Page {
        if (!PlayerDestination.accepts(url)) throw SourceUnavailable("Invalid player destination.")
        return request(playerClient, url, headers)
    }

    suspend fun postPlayerPage(url: String, headers: Map<String, String>, form: FormBody): Page {
        if (!PlayerDestination.accepts(url) || form.contentLength() > 65536) throw SourceUnavailable("Invalid player request.")
        return request(playerClient, url, headers, form)
    }

    suspend fun postPlayerBytes(url: String, headers: Map<String, String>, body: RequestBody): Page {
        if (!PlayerDestination.accepts(url) || body.contentLength() !in 0..65536) throw SourceUnavailable("Invalid player request.")
        return request(playerClient, url, headers, body)
    }

    private suspend fun request(client: OkHttpClient, url: String, headers: Map<String, String>, form: RequestBody? = null): Page = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .apply { headers.forEach { (key, value) -> header(key, value) }; form?.let { post(it) } }.build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val page = response.use {
                        if (!it.isSuccessful) throw SourceUnavailable("The provider returned HTTP ${it.code}.")
                        val source = it.body?.source() ?: throw SourceUnavailable("Empty response from provider.")
                        val limit = 2L * 1024 * 1024
                        source.request(limit + 1)
                        if (source.buffer.size > limit) throw SourceUnavailable("Unexpected response from provider.")
                        val bytes = source.readByteArray()
                        Page(it.request.url.toString(), String(bytes, Charsets.UTF_8),
                            it.headers.toMultimap().mapKeys { entry -> entry.key.lowercase() }.mapValues { entry -> entry.value.last() }, bytes)
                    }
                    if (continuation.isActive) continuation.resume(page)
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            }
        })
    }
    companion object {
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36"
        fun acceptsPlayerDestination(url: String): Boolean = PlayerDestination.accepts(url)
        /** Call from a worker thread. WebView does not expose a pinned DNS lookup. */
        fun hasPublicPlayerAddress(url: String): Boolean = runCatching {
            PlayerDestination.accepts(url) && java.net.InetAddress.getAllByName(java.net.URI(url).host)
                .let { it.isNotEmpty() && it.all(PlayerDestination::isPublic) }
        }.getOrDefault(false)
    }
}
