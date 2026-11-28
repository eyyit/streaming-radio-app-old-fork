package net.mspanc.twinsenradio.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class InfiniteLoadErrorHandlingPolicyTest {
    private val policy = InfiniteLoadErrorHandlingPolicy()

    private fun errorInfo(exception: IOException, errorCount: Int = 1): LoadErrorHandlingPolicy.LoadErrorInfo {
        val dataSpec = DataSpec(Uri.parse("https://radio.example/stream"))
        val loadEventInfo = LoadEventInfo(1L, dataSpec, 0L)
        val mediaLoadData = MediaLoadData(C.DATA_TYPE_MEDIA)
        return LoadErrorHandlingPolicy.LoadErrorInfo(loadEventInfo, mediaLoadData, exception, errorCount)
    }

    private fun httpError(code: Int): HttpDataSource.InvalidResponseCodeException =
        HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP $code",
            null,
            emptyMap(),
            DataSpec(Uri.parse("https://radio.example/stream")),
            ByteArray(0)
        )

    @Test fun permanent4xxErrorsStopSilentLoaderRetries() {
        for (code in listOf(400, 401, 403, 404, 410)) {
            assertEquals("HTTP $code must return TIME_UNSET", C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(httpError(code))))
        }
    }

    @Test fun transient4xxAndNetworkErrorsUseCustomBackoff() {
        assertEquals(500L, policy.getRetryDelayMsFor(errorInfo(httpError(408), 1)))
        assertEquals(1_000L, policy.getRetryDelayMsFor(errorInfo(httpError(429), 2)))
        assertEquals(2_000L, policy.getRetryDelayMsFor(errorInfo(IOException("reset"), 3)))
        assertTrue(policy.getRetryDelayMsFor(errorInfo(httpError(503), 1)) > 0L)
    }

    @Test fun nonRetriableParserExceptionReturnsTimeUnset() {
        val parser = ParserException.createForMalformedManifest("bad manifest", null)
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(errorInfo(parser, 1)))
    }
}
