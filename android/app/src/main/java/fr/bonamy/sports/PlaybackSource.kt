package fr.bonamy.sports

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import fr.bonamy.sports.core.PageClient
import fr.bonamy.sports.core.ResolvedStream
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

@UnstableApi
internal object PlaybackSource {
    fun clearKeyResponse(keys: Map<String, String>): ByteArray {
        fun encoded(hex: String): String {
            require(Regex("(?i)^[0-9a-f]{32}$").matches(hex))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        }
        require(keys.size in 1..16)
        return JSONObject().put("keys", JSONArray(keys.map { (kid, key) ->
            JSONObject().put("kty", "oct").put("kid", encoded(kid)).put("k", encoded(key))
        })).put("type", "temporary").toString().toByteArray(Charsets.UTF_8)
    }

    fun create(stream: ResolvedStream): MediaSource {
        val userAgent = stream.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value ?: PageClient.USER_AGENT
        val http = DefaultHttpDataSource.Factory().setUserAgent(userAgent)
            .setDefaultRequestProperties(stream.headers).setConnectTimeoutMs(12_000).setReadTimeoutMs(15_000)
        if (stream.format == "dash") {
            val factory = DashMediaSource.Factory(http)
            if (stream.clearKeys.isNotEmpty()) {
                val drm = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(true)
                    .build(LocalMediaDrmCallback(clearKeyResponse(stream.clearKeys)))
                factory.setDrmSessionManagerProvider { drm }
            }
            return factory.createMediaSource(MediaItem.Builder().setUri(stream.url).setMimeType(MimeTypes.APPLICATION_MPD).build())
        }
        return HlsMediaSource.Factory(SegmentDataSource.factory(http)).createMediaSource(
            MediaItem.Builder().setUri(stream.url).setMimeType(MimeTypes.APPLICATION_M3U8).build())
    }
}
