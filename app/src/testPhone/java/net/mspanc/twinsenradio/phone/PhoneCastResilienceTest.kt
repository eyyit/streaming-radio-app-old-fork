package net.mspanc.twinsenradio.phone

import android.app.Application
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.SessionTransferCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class PhoneCastResilienceTest {

    private fun strippedRemoteInfo(uri: String, title: String? = null): MediaInfo {
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
            if (title != null) putString(MediaMetadata.KEY_TITLE, title)
        }
        return MediaInfo.Builder(uri)
            .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
            .setContentType("audio/mpeg")
            .setMetadata(meta)
            .build()
    }

    @Test
    fun transferToEmptyNewSpeakerGroupAutoLoadsAndPlaysWhenPhonePaused() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)
        assertTrue(rig.controller.isCasting())
        assertTrue(rig.controller.isRemotePlaying())

        // Google Home initiates transfer, ends old group, and resumes empty new group while phone is paused.
        rig.transferCallback().onTransferring(SessionTransferCallback.TRANSFER_TYPE_UNKNOWN)
        rig.listener().onSessionEnded(oldSession, 0)
        assertFalse(rig.controller.isCasting())

        val newClient = rig.remoteClient(initiallyPlaying = false)
        val newSession = rig.session(newClient)
        val load = rig.loadResult(newClient)
        `when`(rig.manager.currentCastSession).thenReturn(newSession)
        rig.listener().onSessionResumed(newSession, false)
        rig.confirmEmptyReceiver(newClient)

        assertEquals(STREAM, rig.loadRequest(newClient).mediaInfo!!.contentId)
        assertFalse(rig.loadRequest(newClient).autoplay == true)
        rig.completeLoad(load, success = true)

        assertTrue(rig.controller.isCasting())
        assertTrue("Transferred stream must auto-play even though local phone was paused", rig.remoteIsPlaying(newClient))
        verify(newClient).play()
    }

    @Test
    fun sameAttachmentDeviceNameChangePreservesHealthyPlaybackAndRecoversOnEmptyReceiver() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = session)
        rig.completeStatus(client, success = true, hasMediaSession = true)
        assertTrue(rig.controller.isCasting())

        // Same-session speaker expansion fires onDeviceNameChanged without client swap or SessionTransferCallback.
        rig.castListener().onDeviceNameChanged()
        assertTrue("Healthy playback stays undisturbed", rig.controller.isCasting())
        verify(client, never()).load(Mockito.any(MediaLoadRequestData::class.java))

        // If the expanded group then reports empty/idle without error, controller recovers the stream.
        val load = rig.loadResult(client)
        `when`(client.mediaInfo).thenReturn(null)
        `when`(client.mediaStatus).thenReturn(null)
        `when`(client.hasMediaSession()).thenReturn(false)
        rig.remoteStatusUpdated(client)

        assertEquals(STREAM, rig.loadRequest(client).mediaInfo!!.contentId)
        rig.completeLoad(load, success = true)
        assertTrue(rig.controller.isCasting())
        assertTrue(rig.remoteIsPlaying(client))
    }

    @Test
    fun sameAttachmentDeviceNameChangeAdoptsStrippedMetadataAndPreservesStationHandoff() {
        val rig = Rig(station = station("one", STREAM), localPlaying = true)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = session)
        rig.completeStatus(client, success = true, hasMediaSession = true)

        // Device name changes and receiver drops customData while keeping contentId.
        rig.castListener().onDeviceNameChanged()
        `when`(client.mediaInfo).thenReturn(strippedRemoteInfo(STREAM, title = "Station one"))
        `when`(client.mediaStatus!!.currentItemId).thenReturn(42)
        rig.remoteStatusUpdated(client)

        assertTrue("Stripped metadata from correlated expansion must stay owned", rig.controller.isCasting())
        assertTrue(rig.controller.isOwnedRemoteMedia(client))
        assertEquals("one", rig.controller.adoptedStationInfo(client)?.first)

        // Exact-item paused-remote / playing-phone handoff still reloads & pauses phone before playing remote.
        val reload = rig.loadResult(client)
        rig.remoteState(client, MediaStatus.PLAYER_STATE_PAUSED)
        rig.controller.toggleRemotePlayback()
        assertTrue(rig.phonePlaying)
        rig.completeLoad(reload, success = true)
        assertFalse(rig.phonePlaying)
        assertTrue(rig.remoteIsPlaying(client))
    }

    @Test
    fun unmarkedSameUrlForeignMediaIsRejectedAndSessionIdChangeRevokesAdoption() {
        // Cold start with unmarked same-URL media must NEVER be adopted.
        val coldRig = Rig(station = station("one", STREAM), localPlaying = false)
        val foreignClient = coldRig.remoteClient(initiallyPlaying = true)
        val foreignSession = coldRig.session(foreignClient)
        `when`(foreignClient.mediaInfo).thenReturn(strippedRemoteInfo(STREAM))
        coldRig.start(currentSession = foreignSession)
        coldRig.completeStatus(foreignClient, success = true, hasMediaSession = true)
        assertFalse("Unmarked same-URL foreign media must not be adopted on cold start", coldRig.controller.isCasting())
        assertFalse(coldRig.controller.isOwnedRemoteMedia(foreignClient))

        // After valid correlated stripped adoption, a currentItemId change revokes ownership immediately.
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = session)
        rig.completeStatus(client, success = true, hasMediaSession = true)
        rig.castListener().onDeviceNameChanged()
        `when`(client.mediaInfo).thenReturn(strippedRemoteInfo(STREAM))
        `when`(client.mediaStatus!!.currentItemId).thenReturn(100)
        rig.remoteStatusUpdated(client)
        assertTrue(rig.controller.isOwnedRemoteMedia(client))

        `when`(client.mediaStatus!!.currentItemId).thenReturn(101)
        rig.remoteStatusUpdated(client)
        assertFalse("Different currentItemId must revoke stripped adoption", rig.controller.isOwnedRemoteMedia(client))
        assertFalse(rig.controller.isCasting())
    }

    @Test
    fun userEndedCastSuppressesRecaptureAndDoesNotAutoLoadOnResume() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)

        rig.controller.onUserEndedCast()
        rig.listener().onSessionEnded(oldSession, 0)

        val newClient = rig.remoteClient()
        val newSession = rig.session(newClient)
        `when`(rig.manager.currentCastSession).thenReturn(newSession)
        rig.listener().onSessionResumed(newSession, true)
        rig.confirmEmptyReceiver(newClient)

        verify(newClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        assertFalse(rig.controller.isCasting())
    }

    @Test
    fun mismatchedTargetBlocksRecoveryLoadEvenAfterEarlierPickerLoad() {
        val rig = Rig(station = station("one", STREAM), localPlaying = true)
        val client = rig.remoteClient()
        val session = rig.session(client)
        val initialLoad = rig.loadResult(client)
        `when`(rig.manager.currentCastSession).thenReturn(session)
        rig.start()
        rig.listener().onSessionStarted(session, "picked")
        rig.confirmEmptyReceiver(client)
        rig.completeLoad(initialLoad, success = true)
        assertTrue(rig.controller.isCasting())

        // Phone selection changes to a different station before same-attachment expansion empties receiver.
        rig.castListener().onDeviceNameChanged()
        rig.select(station("other", "https://radio.test/other.mp3"))
        `when`(client.mediaInfo).thenReturn(null)
        `when`(client.mediaStatus).thenReturn(null)
        `when`(client.hasMediaSession()).thenReturn(false)
        rig.remoteStatusUpdated(client)

        // Must NOT auto-load "other" using either recovery or stale initialLoadAllowedGeneration.
        verify(client, Mockito.times(1)).load(Mockito.any(MediaLoadRequestData::class.java))
    }

    @Test
    fun suspendedSessionInvalidatesInFlightStopAndNullClientRebindsSession() {
        val rig = Rig(station = station("unknown", "https://radio.test/live"), durable = true)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        val stop = rig.stopResult(oldClient)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "old"))
        rig.start(currentSession = oldSession)
        rig.selectStationOnCast(oldClient, "unknown")
        verify(oldClient).stop()

        // Session suspends / transitions to a new session with temporarily null RemoteMediaClient.
        val newSession = mock<com.google.android.gms.cast.framework.CastSession>()
        `when`(newSession.remoteMediaClient).thenReturn(null)
        `when`(rig.manager.currentCastSession).thenReturn(newSession)
        rig.controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.DEVICE_OR_APP_CHANGED)

        // Late STOP completion from old client during null-client interval must be ignored.
        rig.completeStop(stop, success = true)
        assertFalse("Old STOP must not resume phone during null-client interval", rig.phonePlaying)
        verify(rig.player, never()).play()
    }

    @Test
    fun expiredTransitionTtlRevokesRecoveryPermission() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)

        rig.transferCallback().onTransferring(SessionTransferCallback.TRANSFER_TYPE_UNKNOWN)
        rig.listener().onSessionEnded(oldSession, 0)

        // Repeated callbacks must not renew TTL; expire past 30s.
        rig.nowMs += PhoneCastController.TRANSFER_TTL_MS + 1_000L

        val newClient = rig.remoteClient()
        val newSession = rig.session(newClient)
        `when`(rig.manager.currentCastSession).thenReturn(newSession)
        rig.listener().onSessionResumed(newSession, true)
        rig.confirmEmptyReceiver(newClient)

        verify(newClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
    }

    @Test
    fun failedTransferLoadAllowsDeliberatePlayRetryAndStartsPlayback() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)

        rig.transferCallback().onTransferring(SessionTransferCallback.TRANSFER_TYPE_UNKNOWN)
        rig.listener().onSessionEnded(oldSession, 0)

        val newClient = rig.remoteClient()
        val newSession = rig.session(newClient)
        val firstLoad = rig.loadResult(newClient)
        `when`(rig.manager.currentCastSession).thenReturn(newSession)
        rig.listener().onSessionResumed(newSession, false)
        rig.confirmEmptyReceiver(newClient)
        rig.completeLoad(firstLoad, success = false)
        assertFalse(rig.controller.isCasting())

        // Automatic local event stays suppressed by failedUri.
        rig.controller.onLocalPlaybackChanged()
        verify(newClient, Mockito.times(1)).load(Mockito.any(MediaLoadRequestData::class.java))

        // Deliberate Play tap clears failedUri, forces reload, AND plays on receiver even while phone is paused.
        val retryLoad = rig.loadResult(newClient)
        rig.controller.toggleRemotePlayback()
        rig.completeLoad(retryLoad, success = true)
        assertTrue(rig.controller.isCasting())
        assertTrue("Deliberate Play retry must start remote playback", rig.remoteIsPlaying(newClient))
        verify(newClient).play()
    }

    @Test
    fun statusRequestRetryAndPlayTapDuringOutstandingStatusRequestStartsPlayback() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)

        rig.transferCallback().onTransferring(SessionTransferCallback.TRANSFER_TYPE_UNKNOWN)
        rig.listener().onSessionEnded(oldSession, 0)

        val newClient = rig.remoteClient()
        val newSession = rig.session(newClient)
        val load = rig.loadResult(newClient)
        `when`(rig.manager.currentCastSession).thenReturn(newSession)
        rig.listener().onSessionResumed(newSession, false)

        // First status request fails transiently; user taps Play while retry is scheduled.
        rig.completeStatusResultOnly(newClient, success = false, index = 0)
        rig.controller.toggleRemotePlayback()

        // Advance timer to run the bounded retry.
        rig.advanceTimeAndRunDueTasks(PhoneCastController.STATUS_RETRY_DELAY_MS)
        `when`(newClient.mediaInfo).thenReturn(null)
        `when`(newClient.mediaStatus).thenReturn(null)
        rig.completeStatus(newClient, success = true, hasMediaSession = false, index = 1)
        rig.completeLoad(load, success = true)

        assertTrue(rig.controller.isCasting())
        assertTrue(rig.remoteIsPlaying(newClient))
        verify(newClient).play()
    }

    @Test
    fun managerSessionSwapBeforeOldStatusCompletionRejectsObsoleteResolution() {
        val rig = Rig(station = station("one", STREAM), localPlaying = true)
        val oldClient = rig.remoteClient()
        val oldSession = rig.session(oldClient)
        val otherSession = mock<com.google.android.gms.cast.framework.CastSession>()
        rig.start()
        rig.listener().onSessionStarted(oldSession, "old")

        // Manager switches to a different currentCastSession before oldClient status resolves.
        `when`(rig.manager.currentCastSession).thenReturn(otherSession)
        rig.confirmEmptyReceiver(oldClient)

        verify(oldClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        assertNull(rig.controller.adoptedStationInfo(oldClient))
    }

    @Test
    fun deviceIdChangeTriggersReconcileWithoutResettingDifferentDeviceOnly() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        val devA = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("group-a") }
        val devB = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("group-b") }
        `when`(session.castDevice).thenReturn(devA)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = session)
        rig.completeStatus(client, success = true, hasMediaSession = true)
        assertTrue(rig.controller.isCasting())

        // Group deviceId changes in-place (dynamic group formation) -> re-attaches and requests status.
        `when`(session.castDevice).thenReturn(devB)
        rig.castListener().onDeviceNameChanged()
        rig.statusRequest(client, index = 1)
    }
}
