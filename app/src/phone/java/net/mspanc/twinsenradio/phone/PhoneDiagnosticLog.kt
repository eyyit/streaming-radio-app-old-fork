// Modified for Streaming Radio by Impostor Labs.
package net.mspanc.twinsenradio.phone

import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.Process
import com.google.android.gms.cast.framework.CastContext
import net.mspanc.twinsenradio.BuildConfig
import net.mspanc.twinsenradio.data.Prefs
import net.mspanc.twinsenradio.data.StationRepository
import net.mspanc.twinsenradio.playback.DiagnosticUrls
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Bounded in-memory diagnostic ring buffer + process logcat exporter. */
internal object PhoneDiagnosticLog {
    private const val MAX_EVENTS = 300
    private const val MAX_EVENT_CHARS = 2048
    internal const val MAX_LOGCAT_LINES = 400
    internal const val MAX_LOGCAT_BYTES = 256 * 1024
    private val events = ArrayDeque<String>(MAX_EVENTS)
    private val exporting = AtomicBoolean(false)

    fun tryBeginExport(): Boolean = exporting.compareAndSet(false, true)
    fun finishExport() { exporting.set(false) }

    private val identitySalt = UUID.randomUUID().toString()
    private val receiverFields = Regex(
        "(?i)\\b(device|friendlyName|deviceId|id|selectRoute|deselectRoute|switchTo|migrateTo|route|controller|oldController|newController|stoppedController|axSelected|opRoute|target)=([^\\r\\n]*?)(?=\\s+[A-Za-z][A-Za-z0-9]*=|[\\r\\n]|$)"
    )
    private val receiverTokens = Regex("\\[receiver:[0-9a-f]{64}]")

    private fun receiverToken(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((identitySalt + value).toByteArray(Charsets.UTF_8))
        return "[receiver:" + digest.joinToString("") { "%02x".format(it) } + "]"
    }

    /** Returns a consistent per-session salted token for a raw device/route/controller ID. */
    internal fun redactIdentity(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "none") return trimmed.ifEmpty { "null" }
        if (receiverTokens.matches(trimmed)) return trimmed
        return receiverToken(trimmed)
    }

    /** Formats a list of raw route/device IDs as individually redacted tokens (`[[receiver-1],[receiver-4]]`). */
    internal fun redactIdList(ids: Collection<String>): String =
        ids.joinToString(prefix = "[", postfix = "]", separator = ",") { redactIdentity(it) }

    private fun sanitize(value: String): String = receiverFields.replace(DiagnosticUrls.text(value)) {
        val identity = it.groupValues[2].trim()
        val safe = if (identity.isEmpty() || identity == "null" || identity == "none" || receiverTokens.matches(identity)) {
            identity
        } else {
            receiverToken(identity)
        }
        "${it.groupValues[1]}=$safe"
    }

    @Synchronized
    fun record(tag: String, message: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        if (events.size >= MAX_EVENTS) events.removeFirst()
        events.addLast(sanitize("$ts [$tag] $message").replace('\n', ' ').replace('\r', ' ')
            .take(MAX_EVENT_CHARS))
    }

    @Synchronized
    fun snapshotEvents(): List<String> = events.toList()

    @Synchronized
    fun clearForTest() {
        events.clear()
    }

    /** Strings only: no Cast SDK or controller objects may escape Main. */
    data class CastSnapshot(
        val summary: String,
        val receiverName: String? = null,
        val receiverId: String? = null
    )

    /** Must be called on Main before dispatching report generation to IO. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun captureCastSummary(context: Context): CastSnapshot {
        check(Looper.myLooper() == Looper.getMainLooper())
        val sb = StringBuilder()
        var receiverName: String? = null
        var receiverId: String? = null
        runCatching {
            val castCtx = CastContext.getSharedInstance(context.applicationContext)
            val session = castCtx.sessionManager.currentCastSession
            receiverName = session?.castDevice?.friendlyName
            receiverId = session?.castDevice?.deviceId
            sb.appendLine("CastState: ${castCtx.castState}")
            sb.appendLine(
                "CurrentCastSession: connected=${session?.isConnected} " +
                    "device=${redactIdentity(receiverName)} id=${redactIdentity(receiverId)} " +
                    "hasClient=${session?.remoteMediaClient != null}"
            )
        }.onFailure {
            sb.appendLine("CastContext error: ${DiagnosticUrls.failure(it)}")
        }
        runCatching {
            val controller = PhoneCastRouting.currentOrNull()?.controller
            sb.appendLine(
                "Controller: isCasting=${controller?.isCasting()} " +
                    "isRemotePlaying=${controller?.isRemotePlaying()} " +
                    "canRetryCast=${controller?.canRetryCast()}"
            )
        }.onFailure {
            sb.appendLine("Controller error: ${DiagnosticUrls.failure(it)}")
        }
        return CastSnapshot(sanitize(sb.toString().trimEnd()), receiverName, receiverId)
    }

    internal class ReportRedactor(snapshot: CastSnapshot) {
        private val aliases = linkedMapOf<String, String>()
        private val identities = listOfNotNull(snapshot.receiverName, snapshot.receiverId)
            .filter { it.isNotBlank() && it != "null" }.distinct().sortedByDescending { it.length }

        init {
            identities.forEach { aliases[receiverToken(it)] = "[receiver-1]" }
        }

        fun text(value: String): String {
            val knownIdentities = Regex(
                (listOf(receiverTokens.pattern) + identities.map { Regex.escape(it) }).joinToString("|")
            )
            val knownRedacted = knownIdentities.replace(value) {
                if (receiverTokens.matches(it.value)) it.value else receiverToken(it.value)
            }
            return receiverTokens.replace(sanitize(knownRedacted)) {
                aliases.getOrPut(it.value) { "[receiver-${aliases.values.distinct().size + 1}]" }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun buildReport(context: Context, mainThreadCastSummary: CastSnapshot): String {
        val app = context.applicationContext
        val sb = StringBuilder()
        sb.appendLine("=== Streaming Radio Diagnostic Log ===")
        sb.appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("Cast Receiver App ID: ${PhoneCastOptionsProvider.RECEIVER_APPLICATION_ID}")
        sb.appendLine(mainThreadCastSummary.summary)
        runCatching {
            val prefs = Prefs(app)
            val repo = StationRepository.get(app)
            sb.appendLine("OnlineArtworkEnabled: ${prefs.onlineArtworkEnabled}, Stations: ${repo.all().size}")
        }

        val capturedEvents = snapshotEvents()
        sb.appendLine()
        sb.appendLine("=== Recent Cast & App Events (${capturedEvents.size}) ===")
        capturedEvents.forEach { sb.appendLine(it) }

        sb.appendLine()
        sb.appendLine("=== Process Logcat (at most $MAX_LOGCAT_LINES lines / $MAX_LOGCAT_BYTES bytes) ===")
        readLogcat().forEach { sb.appendLine(it) }
        return ReportRedactor(mainThreadCastSummary).text(sb.toString())
    }

    internal fun readLogcat(
        timeoutMs: Long = 2000,
        startProcess: () -> java.lang.Process = {
            ProcessBuilder("logcat", "-d", "-t", MAX_LOGCAT_LINES.toString(),
                "-v", "time", "--pid=${Process.myPid()}")
                .redirectErrorStream(true).start()
        }
    ): List<String> {
        var proc: java.lang.Process? = null
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "diagnostic-logcat").apply { isDaemon = true }
        }
        try {
            proc = startProcess()
            val input = proc.inputStream
            val read = executor.submit<List<String>> { readBoundedLogcat(input) }
            return try {
                read.get(timeoutMs, TimeUnit.MILLISECONDS)
            } finally {
                read.cancel(true)
            }
        } catch (_: TimeoutException) {
            return listOf("logcat timed out")
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            return listOf("logcat interrupted")
        } catch (error: Exception) {
            return listOf("logcat unavailable: ${DiagnosticUrls.failure(error)}")
        } finally {
            // Destroy first: closing a stream while its reader is blocked can itself block.
            proc?.let { process ->
                runCatching { process.destroyForcibly() }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
            }
            executor.shutdownNow()
        }
    }

    internal fun readBoundedLogcat(input: InputStream): List<String> {
        val bytes = ByteArrayOutputStream()
        var lines = 0
        while (bytes.size() < MAX_LOGCAT_BYTES && lines < MAX_LOGCAT_LINES) {
            val next = input.read()
            if (next < 0) break
            bytes.write(next)
            if (next == '\n'.code) lines++
        }
        // Never export a partial URL/identity cut by the byte limit.
        val captured = bytes.toByteArray()
        val end = if (captured.size == MAX_LOGCAT_BYTES && captured.last() != '\n'.code.toByte()) {
            captured.indexOfLast { it == '\n'.code.toByte() } + 1
        } else captured.size
        return String(captured, 0, end, Charsets.UTF_8).lineSequence()
            .filter { it.isNotEmpty() }.take(MAX_LOGCAT_LINES).toList()
    }
}
