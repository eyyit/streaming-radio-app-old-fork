package net.mspanc.twinsenradio.phone

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.mspanc.twinsenradio.data.Prefs
import net.mspanc.twinsenradio.data.Station
import net.mspanc.twinsenradio.net.SafeHttp
import net.mspanc.twinsenradio.playback.CoverArtLookup
import net.mspanc.twinsenradio.playback.NowPlaying
import net.mspanc.twinsenradio.playback.PlaybackStatusBus
import java.io.InputStream
import java.net.HttpURLConnection

/**
 * Lightweight ICY metadata + cover art poller active only while casting (when local
 * ExoPlayer is paused and therefore not receiving in-band ICY frames).
 */
internal class PhoneCastMetadataPoller(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onMetadataUpdated: () -> Unit
) {
    data class IcySample(
        val streamTitle: String?,
        val bitrateKbps: Int,
        val codec: String?
    )

    private var job: Job? = null
    private var activeKey: String? = null
    private var lastTrackKey: String? = null
    @Volatile
    var latestQualityLabel: String? = null
        private set

    fun sync(castingAndPlaying: Boolean, station: Station?, streamUri: String?) {
        if (!castingAndPlaying || station == null || streamUri.isNullOrBlank()) {
            stop()
            return
        }
        val key = "${station.id}|$streamUri"
        if (key == activeKey && job?.isActive == true) return
        stop()
        activeKey = key
        lastTrackKey = null
        latestQualityLabel = null
        job = scope.launch {
            while (isActive) {
                try {
                    val sample = withContext(Dispatchers.IO) { fetchIcySample(streamUri) }
                    if (!isActive || activeKey != key) break
                    if (sample != null) {
                        val quality = formatQuality(sample.codec, sample.bitrateKbps)
                        if (quality != null && quality != latestQualityLabel) {
                            latestQualityLabel = quality
                            onMetadataUpdated()
                        }
                        val rawTitle = sample.streamTitle?.takeIf { it.isNotBlank() }
                        if (rawTitle != null) {
                            val now = NowPlaying.parse(rawTitle, station.name)
                            val trackKey = if (now.isRealSong) "${now.artist}|${now.songTitle}" else rawTitle
                            if (trackKey != lastTrackKey) {
                                lastTrackKey = trackKey
                                PlaybackStatusBus.setStation(station.id)
                                PlaybackStatusBus.setNowPlaying(now)
                                if (now.isRealSong && Prefs(context).onlineArtworkEnabled) {
                                    PlaybackStatusBus.setCoverArt(null)
                                    PlaybackStatusBus.setTrackInfo(null)
                                    onMetadataUpdated()
                                    val lookup = withContext(Dispatchers.IO) {
                                        runCatching {
                                            CoverArtLookup.findDetailed(now.artist, now.songTitle)
                                        }.getOrNull()
                                    }
                                    if (!isActive || activeKey != key || lastTrackKey != trackKey) continue
                                    val info = (lookup as? CoverArtLookup.CatalogLookupResult.Found)?.info
                                    PlaybackStatusBus.setCoverArt(info?.artworkUrl)
                                    PlaybackStatusBus.setTrackInfo(info)
                                } else {
                                    PlaybackStatusBus.setCoverArt(null)
                                    PlaybackStatusBus.setTrackInfo(null)
                                }
                                onMetadataUpdated()
                            }
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    // Best-effort metadata poll; never interrupt Cast audio.
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        activeKey = null
        lastTrackKey = null
        latestQualityLabel = null
    }

    internal companion object {
        private const val POLL_INTERVAL_MS = 20_000L
        private const val MAX_METAINT_BYTES = 131_072

        internal fun fetchIcySample(url: String): IcySample? {
            if (!url.startsWith("https://", ignoreCase = true) &&
                !url.startsWith("http://", ignoreCase = true)
            ) return null
            val conn = try {
                SafeHttp.open(url, connectTimeoutMs = 4_000, readTimeoutMs = 5_000) {
                    setRequestProperty("Icy-MetaData", "1")
                    setRequestProperty("User-Agent", "StreamingRadio/0.3 (Android; Impostor Labs)")
                }
            } catch (_: Throwable) {
                return null
            }
            return try {
                val code = conn.responseCode
                if (code !in 200..299) return null
                val br = conn.getHeaderField("icy-br")?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0
                val codec = codecFromContentType(conn.contentType)
                val metaint = conn.getHeaderField("icy-metaint")?.trim()?.toIntOrNull()
                val title = if (metaint != null && metaint in 1..MAX_METAINT_BYTES) {
                    readFirstIcyTitle(conn.inputStream, metaint)
                } else null
                IcySample(streamTitle = title, bitrateKbps = br, codec = codec)
            } finally {
                runCatching { conn.disconnect() }
            }
        }

        internal fun readFirstIcyTitle(input: InputStream, metaint: Int): String? {
            var remaining = metaint
            val buf = ByteArray(4096)
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) return null
                remaining -= n
            }
            val lengthByte = input.read()
            if (lengthByte <= 0) return null
            val metaLen = lengthByte * 16
            if (metaLen > 4096) return null
            val metaBuf = ByteArray(metaLen)
            var offset = 0
            while (offset < metaLen) {
                val n = input.read(metaBuf, offset, metaLen - offset)
                if (n <= 0) break
                offset += n
            }
            val raw = String(metaBuf, 0, offset, Charsets.UTF_8).trimEnd('\u0000')
            return parseStreamTitle(raw)
        }

        internal fun parseStreamTitle(raw: String): String? {
            val match = Regex("StreamTitle='(.*?)';", RegexOption.IGNORE_CASE).find(raw)
                ?: Regex("StreamTitle='([^']*)'", RegexOption.IGNORE_CASE).find(raw)
            return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
        }

        internal fun codecFromContentType(contentType: String?): String? {
            val ct = contentType?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT) ?: return null
            return when {
                "mpeg" in ct || "mp3" in ct -> "MP3"
                "aacp" in ct -> "AAC+"
                "aac" in ct || "mp4" in ct -> "AAC"
                "flac" in ct -> "FLAC"
                "ogg" in ct || "opus" in ct -> "OGG"
                "mpegurl" in ct -> "HLS"
                else -> null
            }
        }

        internal fun formatQuality(codec: String?, bitrateKbps: Int): String? = listOfNotNull(
            codec?.takeIf { it.isNotBlank() },
            bitrateKbps.takeIf { it > 0 }?.let { "$it kbps" }
        ).joinToString(" · ").ifBlank { null }
    }
}
