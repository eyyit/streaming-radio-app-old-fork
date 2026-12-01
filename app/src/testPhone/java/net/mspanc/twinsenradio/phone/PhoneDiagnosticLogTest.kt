package net.mspanc.twinsenradio.phone

import android.app.Application
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class PhoneDiagnosticLogTest {
    @Before fun reset() {
        PhoneDiagnosticLog.clearForTest()
        PhoneDiagnosticLog.finishExport()
    }

    @After fun cleanup() = reset()

    @Test fun sanitizesOnIngestionAndAssignsAliasesOnlyWithinEachReport() {
        val credentialUrl = listOf("https://", "user", ":", "password", "@radio.test/private?token=secret").joinToString("")
        PhoneDiagnosticLog.record("Cast",
            "onSessionStarted device=Kitchen Speaker id=device-secret")
        PhoneDiagnosticLog.record("Cast",
            "failed $credentialUrl#fragment")
        val events = PhoneDiagnosticLog.snapshotEvents().joinToString("\n")
        listOf("Kitchen Speaker", "device-secret", "user:", "password", "private", "token=secret", "fragment")
            .forEach { assertFalse(it, events.contains(it)) }
        assertTrue(events.contains("https://radio.test/[redacted]"))

        val redactor = PhoneDiagnosticLog.ReportRedactor(
            PhoneDiagnosticLog.CastSnapshot("", "Kitchen Speaker", "device-secret")
        )
        val report = redactor.text(events +
            "\nlogcat Kitchen Speaker deviceId=device-secret\n" +
            "url=$credentialUrl")
        assertTrue(report.contains("device=[receiver-1] id=[receiver-1]"))
        assertTrue(report.contains("logcat [receiver-1] deviceId=[receiver-1]"))
        assertFalse(report.contains("[receiver:"))
        assertFalse(report.contains("token=secret"))
        assertEquals("device=[receiver-2]", redactor.text("device=Bedroom Speaker"))

        val nextReport = PhoneDiagnosticLog.ReportRedactor(PhoneDiagnosticLog.CastSnapshot(""))
        assertEquals("device=[receiver-1]", nextReport.text("device=Bedroom Speaker"))
    }

    @Test fun redactsSpeakerRouteAndControllerIdentifiersOnIngestion() {
        PhoneDiagnosticLog.record(
            "CastSpeakers",
            "selectRoute=com.google.android.gms/.cast:east-secret deselectRoute=com.google.android.gms/.cast:kids-secret switchTo=ax:tv-secret controller=ctrl-secret"
        )
        val events = PhoneDiagnosticLog.snapshotEvents().joinToString("\n")
        listOf("east-secret", "kids-secret", "tv-secret", "ctrl-secret").forEach {
            assertFalse("Raw identifier $it must be redacted", events.contains(it))
        }
        assertTrue(events.contains("selectRoute=[receiver:"))
        assertTrue(events.contains("deselectRoute=[receiver:"))
        assertTrue(events.contains("switchTo=[receiver:"))
        assertTrue(events.contains("controller=[receiver:"))
    }

    @Test fun ringAndIndividualEventsAreBounded() {
        repeat(305) { PhoneDiagnosticLog.record("Cast", "event=$it " + "x".repeat(3000)) }
        val events = PhoneDiagnosticLog.snapshotEvents()
        assertEquals(300, events.size)
        assertTrue(events.first().contains("event=5 "))
        assertTrue(events.all { it.length <= 2048 })
    }

    @Test fun captureRejectsBackgroundThreadBeforeCallingCastSdk() {
        var failure: Throwable? = null
        val thread = Thread {
            failure = runCatching {
                PhoneDiagnosticLog.captureCastSummary(RuntimeEnvironment.getApplication())
            }.exceptionOrNull()
        }
        thread.start()
        thread.join(2000)
        assertFalse(thread.isAlive)
        assertTrue(failure is IllegalStateException)
    }

    @Test fun logcatStopsAtLineAndByteLimitsWithoutExportingTruncatedSecrets() {
        val lines = ByteArrayInputStream("line\n".repeat(401).toByteArray())
        assertEquals(400, PhoneDiagnosticLog.readBoundedLogcat(lines).size)
        assertEquals(5, lines.available())
        val huge = ByteArrayInputStream(
            ("safe\nhttps://radio.test/" + "x".repeat(PhoneDiagnosticLog.MAX_LOGCAT_BYTES)).toByteArray()
        )
        assertEquals(listOf("safe"), PhoneDiagnosticLog.readBoundedLogcat(huge))
        assertTrue(huge.available() > 0)
    }

    @Test fun logcatAlwaysDestroysProcessAndClosesStreams() {
        val process = FakeProcess(ByteArrayInputStream("line\n".toByteArray()))
        assertEquals(listOf("line"), PhoneDiagnosticLog.readLogcat { process })
        assertTrue(process.destroyed)
        assertTrue(process.outputClosed)
    }

    @Test fun timeoutDestroysBlockedReaderAndDoesNotWaitForProcessExit() {
        val released = CountDownLatch(1)
        var closed = false
        val blocked = object : InputStream() {
            override fun read(): Int {
                while (released.count > 0) {
                    try { released.await() } catch (_: InterruptedException) { }
                }
                return -1
            }
            override fun close() { closed = true; released.countDown() }
        }
        val process = FakeProcess(blocked)
        assertEquals(listOf("logcat timed out"),
            PhoneDiagnosticLog.readLogcat(timeoutMs = 25) { process })
        assertTrue(process.destroyed)
        assertTrue(closed)
        assertTrue(process.outputClosed)
    }

    @Test fun exportsCannotOverlapAndCanResumeAfterCompletion() {
        assertTrue(PhoneDiagnosticLog.tryBeginExport())
        assertFalse(PhoneDiagnosticLog.tryBeginExport())
        PhoneDiagnosticLog.finishExport()
        assertTrue(PhoneDiagnosticLog.tryBeginExport())
    }

    @Test fun redactsIndividualRouteListsAndNewMr2DiagnosticKeysConsistently() {
        PhoneDiagnosticLog.clearForTest()
        val idList = PhoneDiagnosticLog.redactIdList(listOf("east-secret-id", "kids-secret-id"))
        PhoneDiagnosticLog.record(
            "MR2",
            "onTransfer oldController=ctrl-old-secret newController=ctrl-new-secret selected=$idList"
        )
        PhoneDiagnosticLog.record(
            "CastSpeakers",
            "rollback action=add opRoute=kids-secret-id axSelected=none controller=none stoppedController=ctrl-stop-secret"
        )
        val report = PhoneDiagnosticLog.ReportRedactor(
            PhoneDiagnosticLog.CastSnapshot("CastState: 4", receiverName = "East Speaker", receiverId = "east-secret-id")
        ).text(PhoneDiagnosticLog.snapshotEvents().joinToString("\n"))

        for (raw in listOf("east-secret-id", "kids-secret-id", "ctrl-old-secret", "ctrl-new-secret", "ctrl-stop-secret")) {
            assertFalse("Raw identity $raw must never appear in report", raw in report)
        }
        assertTrue("Selected list must contain consistent [receiver-1] alias for east-secret-id", "selected=[[receiver-1]," in report)
        assertTrue("Literal 'none' sentinels must not waste receiver alias slots", "axSelected=none controller=none" in report)
        // kids-secret-id must map to the SAME [receiver-N] alias in both MR2 selected list and rollback opRoute!
        val listMatch = Regex("selected=\\[\\[receiver-1],(\\[receiver-\\d+])]").find(report)
        val rollbackMatch = Regex("opRoute=(\\[receiver-\\d+])").find(report)
        assertEquals(listMatch?.groupValues?.get(1), rollbackMatch?.groupValues?.get(1))
    }

    @Test fun preRedactsDelimiterContainingRouteIdsWithoutLeakageAndCorrelatesScalarWithLists() {
        PhoneDiagnosticLog.clearForTest()
        val spacedKeyId = "provider:opaque label=PrivateBedroom"
        val newlineId = "provider:line1\nSecretRoom"
        val scalarSpaced = PhoneDiagnosticLog.redactIdentity(spacedKeyId)
        val scalarNewline = PhoneDiagnosticLog.redactIdentity(newlineId)
        val idList = PhoneDiagnosticLog.redactIdList(listOf(spacedKeyId, newlineId))

        PhoneDiagnosticLog.record("MR2", "onTransferFailure route=$scalarSpaced")
        PhoneDiagnosticLog.record("MR2", "onStop stoppedController=$scalarNewline")
        PhoneDiagnosticLog.record("MR2", "onControllerUpdated controller=$scalarNewline selected=$idList")

        val stored = PhoneDiagnosticLog.snapshotEvents().joinToString("\n")
        for (secret in listOf("PrivateBedroom", "SecretRoom", "provider:opaque", "provider:line1")) {
            assertFalse("Stored diagnostic event must not leak $secret", secret in stored)
        }

        val report = PhoneDiagnosticLog.ReportRedactor(
            PhoneDiagnosticLog.CastSnapshot("CastState: 4")
        ).text(stored)
        for (secret in listOf("PrivateBedroom", "SecretRoom", "provider:opaque", "provider:line1")) {
            assertFalse("Exported report must not leak $secret", secret in report)
        }

        val failAlias = Regex("onTransferFailure route=(\\[receiver-\\d+])").find(report)?.groupValues?.get(1)
        val stopAlias = Regex("onStop stoppedController=(\\[receiver-\\d+])").find(report)?.groupValues?.get(1)
        val listMatch = Regex("selected=\\[(\\[receiver-\\d+]),(\\[receiver-\\d+])]").find(report)
        assertNotNull(failAlias)
        assertNotNull(stopAlias)
        assertNotEquals(failAlias, stopAlias)
        assertEquals(failAlias, listMatch?.groupValues?.get(1))
        assertEquals(stopAlias, listMatch?.groupValues?.get(2))
    }

    private class FakeProcess(private val input: InputStream) : Process() {
        var destroyed = false
        var outputClosed = false
        private val output = object : ByteArrayOutputStream() {
            override fun close() { outputClosed = true; super.close() }
        }
        override fun getInputStream() = input
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = output
        override fun waitFor(): Int = throw AssertionError("Unbounded waitFor")
        override fun exitValue() = 0
        override fun destroy() { destroyed = true; input.close() }
        override fun destroyForcibly(): Process = apply { destroy() }
    }
}
