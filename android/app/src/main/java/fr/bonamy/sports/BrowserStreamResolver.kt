package fr.bonamy.sports

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ConsoleMessage
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import fr.bonamy.sports.core.PageClient
import fr.bonamy.sports.core.BrowserPlayer
import fr.bonamy.sports.core.ResolvedStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** A disposable resolver only. Media3 always owns visible playback. */
internal object BrowserStreamResolver {
    @SuppressLint("SetJavaScriptEnabled") // Provider verification needs JS; this view exposes no app bridge.
    suspend fun resolve(activity: Activity, target: BrowserPlayer): ResolvedStream? = withContext(Dispatchers.Main) {
        withTimeoutOrNull(35_000) {
            coroutineScope {
                val scope = this
                suspendCancellableCoroutine { continuation ->
                    val handler = Handler(Looper.getMainLooper())
                    val finished = AtomicBoolean(false)
                    val checking = AtomicBoolean(false)
                    val hosts = ConcurrentHashMap<String, Boolean>()
                    val http = PageClient()
                    val view = WebView(activity)
                    val cookies = CookieManager.getInstance()
                    fun close() {
                        if (!finished.compareAndSet(false, true)) return
                        view.stopLoading()
                        (view.parent as? ViewGroup)?.removeView(view)
                        view.destroy()
                        cookies.removeAllCookies(null)
                    }
                    continuation.invokeOnCancellation { handler.post { close() } }
                    view.apply {
                        alpha = 0f
                        isFocusable = false
                        isFocusableInTouchMode = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            allowFileAccess = false
                            allowContentAccess = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(true)
                            mediaPlaybackRequiresUserGesture = false
                        }
                        webChromeClient = object : WebChromeClient() {
                            // Provider console messages can contain signed request URLs.
                            override fun onConsoleMessage(message: ConsoleMessage): Boolean = true
                        }
                        setDownloadListener { _, _, _, _, _ -> }
                    }
                    cookies.setAcceptThirdPartyCookies(view, true)
                    val userAgent = view.settings.userAgentString
                    view.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            request.isForMainFrame || !PageClient.acceptsPlayerDestination(request.url.toString())

                        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
                            handler.cancel()
                        }

                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                            fun blocked() = WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                            val url = request.url.toString()
                            if (!PageClient.acceptsPlayerDestination(url)) return blocked()
                            val host = request.url.host ?: return blocked()
                            if (!hosts.containsKey(host)) {
                                if (hosts.size >= 48) return blocked()
                                hosts[host] = PageClient.hasPublicPlayerAddress(url)
                            }
                            if (hosts[host] != true) return blocked()
                            if (request.method != "GET" || !target.matchesMedia(url) || !checking.compareAndSet(false, true)) return null
                            val headers = request.requestHeaders.filterKeys { name ->
                                name.equals("Referer", true) || name.equals("Origin", true) || name.equals("User-Agent", true) ||
                                    name.equals("Authorization", true) || name.startsWith("X-", true)
                            }.toMutableMap()
                            val origin = URI(target.pageUrl).let { "${it.scheme}://${it.rawAuthority}" }
                            if (headers.keys.none { it.equals("Origin", true) }) headers["Origin"] = origin
                            if (headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = "$origin/"
                            if (headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = userAgent
                            cookies.getCookie(url)?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val manifest = http.getPlayerPage(url, headers)
                                    if (manifest.body.trimStart().startsWith("#EXTM3U")) {
                                        val expiry = runCatching { URI(url).rawQuery.orEmpty() }.getOrDefault("")
                                            .let { Regex("(?:^|&)expires=(\\d{1,12})(?:&|$)").find(it)?.groupValues?.get(1)?.toLongOrNull()?.times(1000) }
                                        withContext(Dispatchers.Main) {
                                            if (continuation.isActive) {
                                                close()
                                                continuation.resume(ResolvedStream(url, headers, expiry))
                                            }
                                        }
                                    } else {
                                        android.util.Log.d("SportsSource", "Browser handoff: invalid HLS response from $host")
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (e: Exception) {
                                    val reason = if (e is fr.bonamy.sports.core.SourceUnavailable) e.message else e.javaClass.simpleName
                                    android.util.Log.d("SportsSource", "Browser handoff at $host: $reason")
                                }
                                finally { checking.set(false) }
                            }
                            return null
                        }
                    }
                    // A real iframe preserves the selected wrapper's embedding/referrer requirements.
                    // Keep the resolver behind native views, outside focus and accessibility navigation.
                    (activity.window.decorView as ViewGroup).addView(view, 0, ViewGroup.LayoutParams(-1, -1))
                    val selected = target.pageUrl.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
                    view.loadDataWithBaseURL(target.parentUrl, "<html><body style=\"margin:0\"><iframe allow=\"autoplay; encrypted-media\" src=\"$selected\" style=\"width:100vw;height:100vh;border:0\"></iframe></body></html>", "text/html", "UTF-8", null)
                }
            }
        }
    }
}
