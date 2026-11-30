package net.mspanc.twinsenradio.phone

import android.content.Context
import android.os.Build
import android.os.Process
import com.google.android.gms.cast.framework.CastContext
import net.mspanc.twinsenradio.BuildConfig
import net.mspanc.twinsenradio.data.Prefs
import net.mspanc.twinsenradio.data.StationRepository
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Bounded in-memory diagnostic ring buffer + process logcat exporter for phone troubleshooting. */
internal object PhoneDiagnosticLog {
    private const val MAX_EVENTS = 200
    private const val MAX_LOGCAT_LINES = 400
    private val events = ArrayDeque<String>(MAX_EVENTS)

    @Synchronized
    fun record(tag: String, message: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        if (events.size >= MAX_EVENTS) events.removeFirst()
        events.addLast("$ts [$tag] $message")
    }

    @Synchronized
    fun snapshotEvents(): List<String> = events.toList()

    @Synchronized
    fun clearForTest() {
        events.clear()
    }

    /** Must be called on the main thread because CastContext.getSharedInstance requires it. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun captureCastSummary(context: Context): String {
        val app = context.applicationContext
        val sb = StringBuilder()
        runCatching {
            val castCtx = CastContext.getSharedInstance(app)
            val session = castCtx.sessionManager.currentCastSession
            sb.appendLine("CastState: ${castCtx.castState}")
            sb.appendLine(
                "CurrentCastSession: connected=${session?.isConnected} " +
                    "device=${session?.castDevice?.friendlyName} " +
                    "id=${session?.castDevice?.deviceId} " +
                    "hasClient=${session?.remoteMediaClient != null}"
            )
        }.onFailure {
            sb.appendLine("CastContext error: ${it.javaClass.simpleName}: ${it.message}")
        }
        runCatching {
            val routing = PhoneCastRouting.currentOrNull()
            sb.appendLine(
                "Controller: isCasting=${routing?.controller?.isCasting()} " +
                    "isRemotePlaying=${routing?.controller?.isRemotePlaying()} " +
                    "canRetryCast=${routing?.controller?.canRetryCast()}"
            )
        }
        return sb.toString().trimEnd()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun buildReport(context: Context, mainThreadCastSummary: String? = null): String {
        val app = context.applicationContext
        val sb = StringBuilder()
        sb.appendLine("=== Streaming Radio Diagnostic Log ===")
        sb.appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("Cast Receiver App ID: ${PhoneCastOptionsProvider.RECEIVER_APPLICATION_ID}")
        val castSummary = mainThreadCastSummary ?: captureCastSummary(app)
        if (castSummary.isNotBlank()) sb.appendLine(castSummary)
        runCatching {
            val prefs = Prefs(app)
            val repo = StationRepository.get(app)
            sb.appendLine("OnlineArtworkEnabled: ${prefs.onlineArtworkEnabled}, Stations: ${repo.all().size}")
        }

        sb.appendLine()
        sb.appendLine("=== Recent Cast & App Events (${snapshotEvents().size}) ===")
        snapshotEvents().forEach { sb.appendLine(it) }

        sb.appendLine()
        sb.appendLine("=== Process Logcat (last $MAX_LOGCAT_LINES lines) ===")
        val logcat = runCatching {
            val proc = ProcessBuilder("logcat", "-d", "-v", "time", "--pid=${Process.myPid()}")
                .redirectErrorStream(true)
                .start()
            val lines = proc.inputStream.bufferedReader().readLines()
            proc.waitFor()
            lines.takeLast(MAX_LOGCAT_LINES)
        }.getOrElse { listOf("logcat unavailable: ${it.message}") }
        logcat.forEach { line ->
            // Strip any embedded URL credentials if present.
            sb.appendLine(line.replace(Regex("https?://[^\\s/:@]+:[^\\s/@]+@"), "https://<redacted>@"))
        }
        return sb.toString()
    }
}
