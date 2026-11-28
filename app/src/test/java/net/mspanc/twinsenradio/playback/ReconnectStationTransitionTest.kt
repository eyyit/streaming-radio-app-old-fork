package net.mspanc.twinsenradio.playback

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import net.mspanc.twinsenradio.data.Station
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ReconnectStationTransitionTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun item(id: String, uri: String): MediaItem =
        MediaItem.Builder().setMediaId(id).setUri(uri).build()

    @Test fun stationTransitionCancelsPendingRetryAndResetsStatus() {
        val player = ExoPlayer.Builder(context).build()
        val statuses = mutableListOf<ReconnectController.Status>()
        val controller = ReconnectController(context, player) { statuses += it }
        try {
            player.setMediaItems(
                listOf(
                    item("st:a", "https://radio.example/a"),
                    item("st:b", "https://radio.example/b")
                ),
                0,
                0
            )
            player.playWhenReady = true
            controller.start()

            controller.onPlayerError(
                PlaybackException("boom", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            )
            assertNotEquals(ReconnectController.Status.OK, controller.status)

            // Transition to station B before A's retry fires.
            player.seekToDefaultPosition(1)
            controller.onMediaItemTransition(player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            assertEquals(ReconnectController.Status.OK, controller.status)

            // Switch back to A (A -> B -> A): old A timer must still be invalidated by generation.
            player.seekToDefaultPosition(0)
            controller.onMediaItemTransition(player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.SECONDS)
            assertEquals(ReconnectController.Status.OK, controller.status)
        } finally {
            controller.stop()
            player.release()
        }
    }

    @Test fun artworkOnlyMediaIdChangeDoesNotResetRecoveryState() {
        val player = ExoPlayer.Builder(context).build()
        val controller = ReconnectController(context, player) { }
        try {
            val base = item("st:a", "https://radio.example/a")
            player.setMediaItem(base)
            player.playWhenReady = true
            controller.start()

            controller.onPlayerError(
                PlaybackException("boom", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            )
            val before = controller.status
            assertNotEquals(ReconnectController.Status.OK, before)

            val tagged = item(Station.withArtworkMediaId("st:a", "https://art.example/cover.jpg"), "https://radio.example/a")
            controller.onMediaItemTransition(tagged, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
            assertEquals(before, controller.status)
        } finally {
            controller.stop()
            player.release()
        }
    }
}
