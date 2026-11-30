package net.mspanc.twinsenradio.phone

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.mspanc.twinsenradio.data.Prefs
import net.mspanc.twinsenradio.data.Station
import net.mspanc.twinsenradio.net.SafeHttp
import net.mspanc.twinsenradio.playback.CoverArtLookup
import net.mspanc.twinsenradio.playback.IcyArtworkParser
import net.mspanc.twinsenradio.playback.NowPlaying
import net.mspanc.twinsenradio.playback.StreamArtworkPolicy
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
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
    private val fetchDeadlineMs: Long = TOTAL_DEADLINE_MS,
    private val isOnlineArtworkEnabled: () -> Boolean = { Prefs(context).onlineArtworkEnabled },
    private val fetchSample: (String, FetchGuard) -> IcySample? =
        { url, guard -> fetchIcySample(url, guard, fetchDeadlineMs) },
    private val lookupCoverArt: suspend (String, String) -> CoverArtLookup.CatalogLookupResult =
        { artist, song -> CoverArtLookup.findDetailed(artist, song) }
) {
    /** Generation-scoped cancellation & connection ownership guard. */
    internal class FetchGuard {
        private val cancelled = AtomicBoolean(false)
        private val connRef = AtomicReference<HttpURLConnection?>()
        private val childRef = AtomicReference<FetchGuard?>()

        fun isCancelled(): Boolean = cancelled.get()

        fun attachChild(child: FetchGuard?): Boolean {
            if (cancelled.get()) {
                child?.cancel()
                return false
            }
            val prev = childRef.getAndSet(child)
            if (prev !== child) prev?.cancel()
            if (cancelled.get()) {
                childRef.getAndSet(null)?.cancel()
                child?.cancel()
                return false
            }
            return true
        }

        fun register(conn: HttpURLConnection): Boolean {
            if (cancelled.get()) {
                runCatching { conn.disconnect() }
                return false
            }
            connRef.set(conn)
            if (cancelled.get()) {
                connRef.compareAndSet(conn, null)
                runCatching { conn.disconnect() }
                return false
            }
            return true
        }

        fun unregister(conn: HttpURLConnection) {
            connRef.compareAndSet(conn, null)
        }

        fun cancel() {
            cancelled.set(true)
            childRef.getAndSet(null)?.cancel()
            connRef.getAndSet(null)?.let { conn ->
                runCatching { conn.disconnect() }
            }
        }
    }

    data class IcySample(
        val streamTitle: String?,
        val bitrateKbps: Int,
        val codec: String?,
        val streamArtworkUrl: String? = null,
        val hasStreamArtwork: Boolean = false
    )

    data class CastPolledMetadata(
        val stationId: String,
        val streamUri: String,
        val nowPlaying: NowPlaying? = null,
        val coverArtUrl: String? = null,
        val trackInfo: CoverArtLookup.TrackInfo? = null,
        val qualityLabel: String? = null,
        val artworkExplicitlyCleared: Boolean = false
    )

    private var job: Job? = null
    private var activeGuard: FetchGuard? = null
    private var activeKey: String? = null
    private var generation: Long = 0L
    private var lastTitleKey: String? = null
    private var resolvedArtworkKey: String? = null
    private var artworkRetryAfterMs: Long = 0L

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
        val guard = FetchGuard()
        activeGuard = guard
        activeKey = key
        latestSnapshot = CastPolledMetadata(stationId = station.id, streamUri = streamUri)
        job = scope.launch {
            try {
                while (isActive && generation == gen && activeKey == key && !guard.isCancelled()) {
                    try {
                        val pollGuard = FetchGuard()
                        if (!guard.attachChild(pollGuard)) break
                        val sample = coroutineScope {
                            val deadlineJob = launch {
                                delay(fetchDeadlineMs)
                                pollGuard.cancel()
                            }
                            try {
                                withContext(ioDispatcher) {
                                    if (pollGuard.isCancelled()) null else fetchSample(streamUri, pollGuard)
                                }
                            } finally {
                                deadlineJob.cancel()
                                pollGuard.cancel()
                                guard.attachChild(null)
                            }
                        }
                        if (!isActive || generation != gen || activeKey != key || guard.isCancelled()) break
                        if (sample != null) {
                            processSample(station, streamUri, gen, key, guard, sample)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Throwable) {
                        // Best-effort metadata poll; never interrupt Cast audio.
                    }
                    delay(pollIntervalMs)
                }
            } finally {
                guard.cancel()
            }
        }
    }

    private suspend fun processSample(
        station: Station,
        streamUri: String,
        gen: Long,
        key: String,
        guard: FetchGuard,
        sample: IcySample
    ) {
        var changed = false
        val quality = formatQuality(sample.codec, sample.bitrateKbps)
        val current = latestSnapshot ?: CastPolledMetadata(station.id, streamUri)
        if (quality != null && quality != current.qualityLabel) {
            latestSnapshot = current.copy(qualityLabel = quality)
            changed = true
        }
        val rawTitle = sample.streamTitle?.takeIf { it.isNotBlank() }
        val parsedNow = rawTitle?.let { NowPlaying.parse(it, station.name) }?.takeUnless { it.isControlMarker }
        if (parsedNow != null) {
            val titleKey = if (parsedNow.isRealSong) {
                "${parsedNow.artist.orEmpty()}|${parsedNow.songTitle.orEmpty()}"
            } else {
                rawTitle
            }
            if (titleKey != lastTitleKey) {
                lastTitleKey = titleKey
                resolvedArtworkKey = null
                artworkRetryAfterMs = 0L
                latestSnapshot = (latestSnapshot ?: CastPolledMetadata(station.id, streamUri)).copy(
                    nowPlaying = parsedNow,
                    coverArtUrl = null,
                    trackInfo = null,
                    artworkExplicitlyCleared = false
                )
                changed = true
            }
        }
        // Apply embedded artwork updates and explicit clears even on artwork-only ICY frames.
        if (sample.hasStreamArtwork) {
            val embeddedArt = sample.streamArtworkUrl?.takeIf {
                runCatching {
                    SafeHttp.checkedUrl(it, allowHttp = false, allowedHosts = StreamArtworkPolicy.allowedHosts)
                }.isSuccess
            }
            val snap = latestSnapshot ?: CastPolledMetadata(station.id, streamUri)
            if (embeddedArt != null && isOnlineArtworkEnabled()) {
                if (snap.coverArtUrl != embeddedArt || snap.trackInfo != null || snap.artworkExplicitlyCleared) {
                    latestSnapshot = snap.copy(
                        coverArtUrl = embeddedArt,
                        trackInfo = null,
                        artworkExplicitlyCleared = false
                    )
                    changed = true
                }
                if (lastTitleKey != null) resolvedArtworkKey = lastTitleKey
                artworkRetryAfterMs = 0L
            } else if (sample.streamArtworkUrl.isNullOrEmpty()) {
                // Broadcaster explicitly cleared StreamArtwork=''; drop stale artwork and block local-bus fallback.
                if (snap.coverArtUrl != null || snap.trackInfo != null || !snap.artworkExplicitlyCleared) {
                    latestSnapshot = snap.copy(
                        coverArtUrl = null,
                        trackInfo = null,
                        artworkExplicitlyCleared = true
                    )
                    changed = true
                }
                if (lastTitleKey != null) resolvedArtworkKey = lastTitleKey
                artworkRetryAfterMs = 0L
            }
        }
        val activeNow = latestSnapshot?.nowPlaying
        val activeTitleKey = lastTitleKey
        if (activeNow != null && activeTitleKey != null) {
            val artist = activeNow.artist?.takeIf { it.isNotBlank() }
            val song = activeNow.songTitle?.takeIf { it.isNotBlank() }
            if (!isOnlineArtworkEnabled()) {
                val snap = latestSnapshot
                if (snap != null && (snap.coverArtUrl != null || snap.trackInfo != null)) {
                    latestSnapshot = snap.copy(coverArtUrl = null, trackInfo = null)
                    changed = true
                }
                resolvedArtworkKey = null
            } else if (activeNow.isRealSong && artist != null && song != null &&
                latestSnapshot?.artworkExplicitlyCleared != true &&
                resolvedArtworkKey != activeTitleKey && clockMs() >= artworkRetryAfterMs
            ) {
                if (changed) {
                    onMetadataUpdated()
                    changed = false
                }
                val lookup = withContext(ioDispatcher) {
                    runCatching { lookupCoverArt(artist, song) }
                        .getOrElse { CoverArtLookup.CatalogLookupResult.TemporaryFailure() }
                }
                if (generation != gen || activeKey != key || lastTitleKey != activeTitleKey || guard.isCancelled()) {
                    return
                }
                if (!isOnlineArtworkEnabled()) {
                    val snap = latestSnapshot
                    if (snap != null && (snap.coverArtUrl != null || snap.trackInfo != null)) {
                        latestSnapshot = snap.copy(coverArtUrl = null, trackInfo = null)
                        changed = true
                    }
                    resolvedArtworkKey = null
                } else if (latestSnapshot?.artworkExplicitlyCleared == true) {
                    resolvedArtworkKey = activeTitleKey
                    artworkRetryAfterMs = 0L
                } else {
                    when (lookup) {
                        is CoverArtLookup.CatalogLookupResult.Found -> {
                            resolvedArtworkKey = activeTitleKey
                            artworkRetryAfterMs = 0L
                            latestSnapshot = (latestSnapshot ?: CastPolledMetadata(station.id, streamUri)).copy(
                                coverArtUrl = lookup.info.artworkUrl,
                                trackInfo = lookup.info,
                                artworkExplicitlyCleared = false
                            )
                            changed = true
                        }
                        is CoverArtLookup.CatalogLookupResult.NotFound -> {
                            resolvedArtworkKey = activeTitleKey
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
        if (changed) {
            onMetadataUpdated()
        }
    }

    fun stop() {
        generation++
        activeGuard?.cancel()
        activeGuard = null
        job?.cancel()
        job = null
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
            guard: FetchGuard = FetchGuard(),
            deadlineMs: Long = TOTAL_DEADLINE_MS
        ): IcySample? {
            if (guard.isCancelled()) return null
            if (!url.startsWith("https://", ignoreCase = true) &&
                !url.startsWith("http://", ignoreCase = true)
            ) return null
            val deadlineNs = System.nanoTime() + deadlineMs * 1_000_000L
            var target = runCatching { SafeHttp.checkedUrl(url, allowHttp = true) }.getOrNull() ?: return null
            val redirects = setOf(301, 302, 303, 307, 308)
            var followed = 0
            while (true) {
                if (guard.isCancelled()) return null
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remainingMs <= 0) return null
                val conn = try {
                    (target.openConnection() as HttpURLConnection).apply {
                        connectTimeout = minOf(remainingMs, 4_000)
                        readTimeout = remainingMs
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
                if (!guard.register(conn)) return null
                try {
                    val code = conn.responseCode
                    if (guard.isCancelled()) return null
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
                    val update = if (metaint != null && metaint in 1..MAX_METAINT_BYTES) {
                        conn.inputStream.use { input -> readFirstIcyBlock(input, metaint, deadlineNs, guard) }
                    } else null
                    return IcySample(
                        streamTitle = update?.title?.takeIf { it.isNotBlank() },
                        bitrateKbps = br,
                        codec = codec,
                        streamArtworkUrl = update?.artworkUrl,
                        hasStreamArtwork = update?.hasArtwork == true
                    )
                } catch (_: Throwable) {
                    return null
                } finally {
                    guard.unregister(conn)
                    runCatching { conn.disconnect() }
                }
            }
        }

        internal fun readFirstIcyTitle(
            input: InputStream,
            metaint: Int,
            deadlineNs: Long = Long.MAX_VALUE
        ): String? = readFirstIcyBlock(input, metaint, deadlineNs)?.title?.takeIf { it.isNotBlank() }

        internal fun readFirstIcyBlock(
            input: InputStream,
            metaint: Int,
            deadlineNs: Long = Long.MAX_VALUE,
            guard: FetchGuard? = null
        ): IcyArtworkParser.Update? {
            var remaining = metaint
            val buf = ByteArray(4096)
            while (remaining > 0) {
                if (guard?.isCancelled() == true || System.nanoTime() >= deadlineNs) {
                    throw IOException("ICY deadline exceeded")
                }
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) return null
                remaining -= n
            }
            if (guard?.isCancelled() == true || System.nanoTime() >= deadlineNs) {
                throw IOException("ICY deadline exceeded")
            }
            val lengthByte = input.read()
            if (lengthByte <= 0) return null
            val metaLen = lengthByte * 16
            if (metaLen > 4096) return null
            val metaBuf = ByteArray(metaLen)
            var offset = 0
            while (offset < metaLen) {
                if (guard?.isCancelled() == true || System.nanoTime() >= deadlineNs) {
                    throw IOException("ICY deadline exceeded")
                }
                val n = input.read(metaBuf, offset, metaLen - offset)
                if (n <= 0) break
                offset += n
            }
            val raw = String(metaBuf, 0, offset, Charsets.UTF_8).trimEnd('\u0000')
            return IcyArtworkParser.parse(raw)
        }

        internal fun parseStreamTitle(raw: String): String? =
            IcyArtworkParser.parse(raw).title?.takeIf { it.isNotBlank() }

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
