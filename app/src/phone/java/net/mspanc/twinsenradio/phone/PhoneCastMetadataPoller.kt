package net.mspanc.twinsenradio.phone

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Cast-scoped ICY metadata + cover art poller active only while casting (when local
 * ExoPlayer is paused and therefore not receiving in-band ICY frames).
 *
 * Keeps its own immutable snapshot rather than mutating [net.mspanc.twinsenradio.playback.PlaybackStatusBus],
 * preventing ownership races with [net.mspanc.twinsenradio.playback.RadioService].
 */
internal class PhoneCastMetadataPoller(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onMetadataUpdated: () -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val isOnlineArtworkEnabled: () -> Boolean = { Prefs(context).onlineArtworkEnabled },
    private val fetchSample: (String, AtomicReference<HttpURLConnection?>) -> IcySample? =
        { url, ref -> fetchIcySample(url, ref) },
    private val lookupCoverArt: suspend (String, String) -> CoverArtLookup.CatalogLookupResult =
        { artist, song -> CoverArtLookup.findDetailed(artist, song) }
) {
    data class IcySample(
        val streamTitle: String?,
        val bitrateKbps: Int,
        val codec: String?
    )

    data class CastPolledMetadata(
        val stationId: String,
        val streamUri: String,
        val nowPlaying: NowPlaying? = null,
        val coverArtUrl: String? = null,
        val trackInfo: CoverArtLookup.TrackInfo? = null,
        val qualityLabel: String? = null
    )

    private var job: Job? = null
    private var activeKey: String? = null
    private var generation: Long = 0L
    private var lastTitleKey: String? = null
    private var resolvedArtworkKey: String? = null
    private var artworkRetryAfterMs: Long = 0L
    private val activeConnection = AtomicReference<HttpURLConnection?>()

    @Volatile
    private var latestSnapshot: CastPolledMetadata? = null

    fun snapshotFor(stationId: String, streamUri: String?): CastPolledMetadata? {
        val snap = latestSnapshot ?: return null
        if (snap.stationId != stationId) return null
        if (!streamUri.isNullOrBlank() && snap.streamUri != streamUri) return null
        return snap
    }

    fun clearArtworkIfDisabled() {
        if (isOnlineArtworkEnabled()) return
        val snap = latestSnapshot ?: return
        if (snap.coverArtUrl != null || snap.trackInfo != null) {
            latestSnapshot = snap.copy(coverArtUrl = null, trackInfo = null)
            resolvedArtworkKey = null
            onMetadataUpdated()
        }
    }

    fun sync(castingAndPlaying: Boolean, station: Station?, streamUri: String?) {
        if (!castingAndPlaying || station == null || streamUri.isNullOrBlank()) {
            stop()
            return
        }
        val key = "${station.id}|$streamUri"
        if (key == activeKey && job?.isActive == true) {
            clearArtworkIfDisabled()
            return
        }
        stop()
        val gen = ++generation
        activeKey = key
        latestSnapshot = CastPolledMetadata(stationId = station.id, streamUri = streamUri)
        job = scope.launch {
            while (isActive && generation == gen && activeKey == key) {
                try {
                    val sample = withContext(ioDispatcher) {
                        fetchSample(streamUri, activeConnection)
                    }
                    if (!isActive || generation != gen || activeKey != key) break
                    if (sample != null) {
                        var changed = false
                        val quality = formatQuality(sample.codec, sample.bitrateKbps)
                        val current = latestSnapshot ?: CastPolledMetadata(station.id, streamUri)
                        if (quality != null && quality != current.qualityLabel) {
                            latestSnapshot = current.copy(qualityLabel = quality)
                            changed = true
                        }
                        val rawTitle = sample.streamTitle?.takeIf { it.isNotBlank() }
                        if (rawTitle != null) {
                            val now = NowPlaying.parse(rawTitle, station.name)
                            if (now != null && !now.isControlMarker) {
                                val titleKey = if (now.isRealSong) {
                                    "${now.artist.orEmpty()}|${now.songTitle.orEmpty()}"
                                } else {
                                    rawTitle
                                }
                                if (titleKey != lastTitleKey) {
                                    lastTitleKey = titleKey
                                    resolvedArtworkKey = null
                                    artworkRetryAfterMs = 0L
                                    latestSnapshot = (latestSnapshot ?: CastPolledMetadata(station.id, streamUri)).copy(
                                        nowPlaying = now,
                                        coverArtUrl = null,
                                        trackInfo = null
                                    )
                                    changed = true
                                }
                                val artist = now.artist?.takeIf { it.isNotBlank() }
                                val song = now.songTitle?.takeIf { it.isNotBlank() }
                                if (!isOnlineArtworkEnabled()) {
                                    val snap = latestSnapshot
                                    if (snap != null && (snap.coverArtUrl != null || snap.trackInfo != null)) {
                                        latestSnapshot = snap.copy(coverArtUrl = null, trackInfo = null)
                                        changed = true
                                    }
                                    resolvedArtworkKey = null
                                } else if (now.isRealSong && artist != null && song != null &&
                                    resolvedArtworkKey != titleKey && clockMs() >= artworkRetryAfterMs
                                ) {
                                    if (changed) {
                                        onMetadataUpdated()
                                        changed = false
                                    }
                                    val lookup = withContext(ioDispatcher) {
                                        runCatching { lookupCoverArt(artist, song) }
                                            .getOrElse { CoverArtLookup.CatalogLookupResult.TemporaryFailure() }
                                    }
                                    if (!isActive || generation != gen || activeKey != key || lastTitleKey != titleKey) {
                                        continue
                                    }
                                    // Recheck preference immediately before publishing after suspension.
                                    if (!isOnlineArtworkEnabled()) {
                                        val snap = latestSnapshot
                                        if (snap != null && (snap.coverArtUrl != null || snap.trackInfo != null)) {
                                            latestSnapshot = snap.copy(coverArtUrl = null, trackInfo = null)
                                            changed = true
                                        }
                                        resolvedArtworkKey = null
                                    } else {
                                        when (lookup) {
                                            is CoverArtLookup.CatalogLookupResult.Found -> {
                                                resolvedArtworkKey = titleKey
                                                artworkRetryAfterMs = 0L
                                                latestSnapshot = (latestSnapshot ?: CastPolledMetadata(station.id, streamUri)).copy(
                                                    coverArtUrl = lookup.info.artworkUrl,
                                                    trackInfo = lookup.info
                                                )
                                                changed = true
                                            }
                                            is CoverArtLookup.CatalogLookupResult.NotFound -> {
                                                resolvedArtworkKey = titleKey
                                                artworkRetryAfterMs = 0L
                                            }
                                            is CoverArtLookup.CatalogLookupResult.TemporaryFailure -> {
                                                val retryDelayMs = ((lookup.retryAfterSeconds ?: 0L) * 1000L)
                                                    .coerceIn(pollIntervalMs, MAX_ARTWORK_BACKOFF_MS)
                                                artworkRetryAfterMs = clockMs() + retryDelayMs
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (changed) {
                            onMetadataUpdated()
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    // Best-effort metadata poll; never interrupt Cast audio.
                }
                delay(pollIntervalMs)
            }
        }
    }

    fun stop() {
        generation++
        job?.cancel()
        job = null
        activeConnection.getAndSet(null)?.let { conn ->
            runCatching { conn.disconnect() }
        }
        activeKey = null
        lastTitleKey = null
        resolvedArtworkKey = null
        artworkRetryAfterMs = 0L
        latestSnapshot = null
    }

    internal companion object {
        private const val POLL_INTERVAL_MS = 20_000L
        private const val MAX_ARTWORK_BACKOFF_MS = 120_000L
        private const val TOTAL_DEADLINE_MS = 8_000L
        private const val MAX_METAINT_BYTES = 131_072

        internal fun fetchIcySample(
            url: String,
            activeConn: AtomicReference<HttpURLConnection?> = AtomicReference()
        ): IcySample? {
            if (!url.startsWith("https://", ignoreCase = true) &&
                !url.startsWith("http://", ignoreCase = true)
            ) return null
            val deadlineNs = System.nanoTime() + TOTAL_DEADLINE_MS * 1_000_000L
            var target = runCatching { SafeHttp.checkedUrl(url, allowHttp = true) }.getOrNull() ?: return null
            val redirects = setOf(301, 302, 303, 307, 308)
            var followed = 0
            while (true) {
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remainingMs <= 0) return null
                val conn = try {
                    (target.openConnection() as HttpURLConnection).apply {
                        connectTimeout = minOf(remainingMs, 4_000)
                        readTimeout = minOf(remainingMs, 5_000)
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        useCaches = false
                        setRequestProperty("Icy-MetaData", "1")
                        setRequestProperty("Accept-Encoding", "identity")
                        setRequestProperty("User-Agent", "StreamingRadio/0.3 (Android; Impostor Labs)")
                    }
                } catch (_: Throwable) {
                    return null
                }
                activeConn.set(conn)
                try {
                    val code = conn.responseCode
                    if (code in redirects) {
                        if (followed++ >= 5) return null
                        val location = conn.getHeaderField("Location") ?: return null
                        target = runCatching {
                            SafeHttp.redirectTarget(target, location, allowHttp = true)
                        }.getOrNull() ?: return null
                        continue
                    }
                    if (code !in 200..299) return null
                    val br = conn.getHeaderField("icy-br")?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0
                    val codec = codecFromContentType(conn.contentType)
                    val metaint = conn.getHeaderField("icy-metaint")?.trim()?.toIntOrNull()
                    val title = if (metaint != null && metaint in 1..MAX_METAINT_BYTES) {
                        conn.inputStream.use { input -> readFirstIcyTitle(input, metaint, deadlineNs) }
                    } else null
                    return IcySample(streamTitle = title, bitrateKbps = br, codec = codec)
                } catch (_: Throwable) {
                    return null
                } finally {
                    activeConn.compareAndSet(conn, null)
                    runCatching { conn.disconnect() }
                }
            }
        }

        internal fun readFirstIcyTitle(
            input: InputStream,
            metaint: Int,
            deadlineNs: Long = Long.MAX_VALUE
        ): String? {
            var remaining = metaint
            val buf = ByteArray(4096)
            while (remaining > 0) {
                if (System.nanoTime() >= deadlineNs) throw IOException("ICY deadline exceeded")
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) return null
                remaining -= n
            }
            if (System.nanoTime() >= deadlineNs) throw IOException("ICY deadline exceeded")
            val lengthByte = input.read()
            if (lengthByte <= 0) return null
            val metaLen = lengthByte * 16
            if (metaLen > 4096) return null
            val metaBuf = ByteArray(metaLen)
            var offset = 0
            while (offset < metaLen) {
                if (System.nanoTime() >= deadlineNs) throw IOException("ICY deadline exceeded")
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
            val ct = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when (ct) {
                "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> "HLS"
                "audio/mpeg", "audio/mp3" -> "MP3"
                "audio/aacp" -> "AAC+"
                "audio/aac", "audio/x-aac" -> "AAC"
                "audio/mp4", "video/mp4" -> "MP4"
                "audio/flac", "audio/x-flac" -> "FLAC"
                "audio/ogg", "application/ogg" -> "OGG"
                "audio/opus" -> "Opus"
                else -> when {
                    "mpegurl" in ct -> "HLS"
                    "aacp" in ct -> "AAC+"
                    "aac" in ct -> "AAC"
                    "mp3" in ct -> "MP3"
                    "flac" in ct -> "FLAC"
                    "opus" in ct -> "Opus"
                    "ogg" in ct -> "OGG"
                    else -> null
                }
            }
        }

        internal fun formatQuality(codec: String?, bitrateKbps: Int): String? = listOfNotNull(
            codec?.takeIf { it.isNotBlank() },
            bitrateKbps.takeIf { it > 0 }?.let { "$it kbps" }
        ).joinToString(" · ").ifBlank { null }
    }
}
