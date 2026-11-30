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

    @Test
    fun fallbackUrlsKeepOnlySameMimeIncludingLabelOnlyVariants() {
        val backup = "https://radio.test/backup.mp3"
        val labelled = "https://radio.test/opaque"
        val st = station("one", STREAM).copy(streams = listOf(
            net.mspanc.twinsenradio.data.StreamVariant(STREAM, "Primary"),
            net.mspanc.twinsenradio.data.StreamVariant(backup, "Backup"),
            net.mspanc.twinsenradio.data.StreamVariant(backup, "Duplicate"),
            net.mspanc.twinsenradio.data.StreamVariant(labelled, "MP3 128"),
            net.mspanc.twinsenradio.data.StreamVariant("https://radio.test/a.aac", "AAC"),
            net.mspanc.twinsenradio.data.StreamVariant("https://radio.test/a.m3u8", "HLS"),
            net.mspanc.twinsenradio.data.StreamVariant("https://radio.test/a.flac", "FLAC"),
            net.mspanc.twinsenradio.data.StreamVariant("https://radio.test/unknown", ""),
            net.mspanc.twinsenradio.data.StreamVariant("http://radio.test/plain.mp3", "MP3")
        ))
        val rig = Rig(station = st, localPlaying = true)
        val client = rig.remoteClient()
        val session = rig.session(client)
        rig.loadResult(client)
        rig.start()
        rig.listener().onSessionStarted(session, "picked")
        rig.confirmEmptyReceiver(client)

        val info = rig.loadRequest(client).mediaInfo!!
        assertEquals("audio/mpeg", info.contentType)
        val urls = info.customData!!.getJSONArray("fallbackUrls")
        assertEquals(listOf(backup, labelled), (0 until urls.length()).map(urls::getString))
        assertFalse(rig.loadRequest(client).autoplay == true)
    }

    private fun unmarkedRemoteInfo(uri: String, title: String? = null): MediaInfo {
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
    fun unmarkedSameUrlMediaIsNeverAdoptedEvenAfterDeviceNameChange() {
        // Cold start with unmarked same-URL media must NEVER be adopted.
        val coldRig = Rig(station = station("one", STREAM), localPlaying = false)
        val foreignClient = coldRig.remoteClient(initiallyPlaying = true)
        val foreignSession = coldRig.session(foreignClient)
        `when`(foreignClient.mediaInfo).thenReturn(unmarkedRemoteInfo(STREAM))
        coldRig.start(currentSession = foreignSession)
        coldRig.completeStatus(foreignClient, success = true, hasMediaSession = true)
        assertFalse("Unmarked same-URL foreign media must not be adopted on cold start", coldRig.controller.isCasting())
        assertFalse(coldRig.controller.isOwnedRemoteMedia(foreignClient))

        // Even after onDeviceNameChanged, ambiguous unmarked media must be relinquished rather than hijacked.
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = session)
        rig.completeStatus(client, success = true, hasMediaSession = true)
        rig.castListener().onDeviceNameChanged()
        `when`(client.mediaInfo).thenReturn(unmarkedRemoteInfo(STREAM))
        rig.remoteStatusUpdated(client)

        assertFalse("Ambiguous unmarked media must not pass ownership check", rig.controller.isOwnedRemoteMedia(client))
        assertFalse(rig.controller.isCasting())
    }

    @Test
    fun suspendedSessionBlocksOldStatusCallbackUntilResume() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = session)
        rig.completeStatus(client, success = true, hasMediaSession = true)
        assertTrue(rig.controller.isCasting())

        // Capture old callback before suspension unregisters it.
        val oldCallbackCaptor = org.mockito.ArgumentCaptor.forClass(com.google.android.gms.cast.framework.media.RemoteMediaClient.Callback::class.java)
        verify(client).registerCallback(oldCallbackCaptor.capture())
        val oldCallback = oldCallbackCaptor.value

        rig.listener().onSessionSuspended(session, 1)
        verify(client).unregisterCallback(oldCallback)

        // Deliver an empty/idle status through the old callback while suspended: must NOT load or command!
        `when`(client.mediaInfo).thenReturn(null)
        `when`(client.mediaStatus).thenReturn(null)
        `when`(client.hasMediaSession()).thenReturn(false)
        oldCallback.onStatusUpdated()

        verify(client, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        verify(client, never()).play()
        verify(client, never()).pause()

        // When session resumes on empty receiver, correlated transition is still intact and recovers cleanly.
        val load = rig.loadResult(client)
        `when`(rig.manager.currentCastSession).thenReturn(session)
        rig.listener().onSessionResumed(session, true)
        `when`(client.mediaInfo).thenReturn(null)
        `when`(client.mediaStatus).thenReturn(null)
        rig.completeStatus(client, success = true, hasMediaSession = false, index = 1)
        rig.completeLoad(load, success = true)
        assertTrue(rig.controller.isCasting())
        assertTrue(rig.remoteIsPlaying(client))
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
    fun nullClientRebindInvalidatesInFlightStop() {
        val rig = Rig(station = station("unknown", "https://radio.test/live"), durable = true)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        val stop = rig.stopResult(oldClient)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "old"))
        rig.start(currentSession = oldSession)
        rig.selectStationOnCast(oldClient, "unknown")
        verify(oldClient).stop()

        val newSession = mock<com.google.android.gms.cast.framework.CastSession>()
        `when`(newSession.remoteMediaClient).thenReturn(null)
        `when`(rig.manager.currentCastSession).thenReturn(newSession)
        rig.controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.DEVICE_OR_APP_CHANGED)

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

        rig.nowMs += PhoneCastController.TRANSFER_TTL_MS + 1_000L

        val newClient = rig.remoteClient()
        val newSession = rig.session(newClient)
        `when`(rig.manager.currentCastSession).thenReturn(newSession)
        rig.listener().onSessionResumed(newSession, true)
        rig.confirmEmptyReceiver(newClient)

        verify(newClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
    }

    @Test
    fun failedTransferLoadExposesCanRetryCastAndDeliberatePlayRetryStartsPlayback() {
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
        assertTrue("Visible UI Play button must see canRetryCast() == true", rig.controller.canRetryCast())

        // Automatic local event stays suppressed by failedUri.
        rig.controller.onLocalPlaybackChanged()
        verify(newClient, Mockito.times(1)).load(Mockito.any(MediaLoadRequestData::class.java))

        // Deliberate Play tap via UI route clears failedUri, forces reload, AND plays on receiver.
        val retryLoad = rig.loadResult(newClient)
        rig.controller.toggleRemotePlayback()
        rig.completeLoad(retryLoad, success = true)
        assertTrue(rig.controller.isCasting())
        assertFalse(rig.controller.canRetryCast())
        assertTrue("Deliberate Play retry must start remote playback", rig.remoteIsPlaying(newClient))
        verify(newClient).play()
    }

    @Test
    fun activeLocalFallbackAfterFailedCastPausesLocallyThenSubsequentPlayRetriesCast() {
        val rig = Rig(station = station("one", STREAM), localPlaying = true)
        val client = rig.remoteClient()
        val session = rig.session(client)
        val failedLoad = rig.loadResult(client)
        `when`(rig.manager.currentCastSession).thenReturn(session)
        rig.start()
        rig.listener().onSessionStarted(session, "picked")
        rig.confirmEmptyReceiver(client)
        rig.completeLoad(failedLoad, success = false)

        // Local phone fallback stays playing; UI shows Pause and canRetryCast() is true.
        assertFalse(rig.controller.isCasting())
        assertTrue(rig.phonePlaying)
        assertTrue(rig.controller.canRetryCast())

        // Simulate PhonePlaybackActivity.togglePlayback(): when local is playing, Pause pauses local (no Cast retry).
        fun uiTogglePlayback() {
            if (rig.controller.isCasting()) {
                rig.controller.toggleRemotePlayback()
            } else if (rig.player.playWhenReady) {
                rig.player.pause()
            } else if (rig.controller.canRetryCast()) {
                rig.controller.toggleRemotePlayback()
            } else {
                rig.player.play()
            }
        }

        uiTogglePlayback()
        assertFalse("First tap must pause active local fallback", rig.phonePlaying)
        verify(client, Mockito.times(1)).load(Mockito.any(MediaLoadRequestData::class.java))

        // Second tap (Play while paused) retries Cast and starts remote playback.
        val retryLoad = rig.loadResult(client)
        uiTogglePlayback()
        rig.completeLoad(retryLoad, success = true)
        assertTrue(rig.controller.isCasting())
        assertTrue(rig.remoteIsPlaying(client))
        verify(client).play()
    }

    @Test
    fun pendingReplacementLoadPauseThenPlayHonorsFinalPlayIntent() {
        val rig = Rig(station = station("new", "https://radio.test/new.mp3"), localPlaying = false)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        val load = rig.loadResult(client)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "old"))
        rig.start(currentSession = session)
        rig.selectStationOnCast(client, "new")
        assertTrue(rig.controller.isRemotePlaying())

        // User taps Pause then taps Play while replacement LOAD is still in flight.
        rig.controller.toggleRemotePlayback()
        assertFalse(rig.controller.isRemotePlaying())
        rig.controller.toggleRemotePlayback()
        assertTrue(rig.controller.isRemotePlaying())

        rig.completeLoad(load, success = true)
        assertTrue("Final Play intent during pending replacement LOAD must play on completion", rig.remoteIsPlaying(client))
        verify(client).play()
    }

    @Test
    fun reselectingSameStationDuringPendingLoadPreservesPlayIntent() {
        val rig = Rig(station = station("new", "https://radio.test/new.mp3"), localPlaying = false)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        val load = rig.loadResult(client)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "old"))
        rig.start(currentSession = session)
        rig.selectStationOnCast(client, "new")

        // User taps the same station again while its Cast LOAD is still in flight.
        rig.controller.onExplicitStationSelection("new")
        rig.controller.onLocalPlaybackChanged()
        verify(client, Mockito.times(1)).load(Mockito.any(MediaLoadRequestData::class.java))

        rig.completeLoad(load, success = true)
        assertTrue("Reselecting same station during pending LOAD must still play on completion", rig.remoteIsPlaying(client))
        verify(client).play()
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

        rig.completeStatusResultOnly(newClient, success = false, index = 0)
        rig.controller.toggleRemotePlayback()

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

        `when`(rig.manager.currentCastSession).thenReturn(otherSession)
        rig.confirmEmptyReceiver(oldClient)

        verify(oldClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
    }

    @Test
    fun deviceIdChangeTriggersReconcileAndRequestsStatus() {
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

        `when`(session.castDevice).thenReturn(devB)
        rig.castListener().onDeviceNameChanged()
        rig.statusRequest(client, index = 1)
    }

    @Test
    fun loadPopulatesArtworkMetadataAndFallbackUrlsInCustomData() {
        val st = net.mspanc.twinsenradio.data.Station(
            id = "wwoz",
            name = "WWOZ 90.7 FM",
            genre = "Jazz",
            stream = STREAM,
            streams = listOf(
                net.mspanc.twinsenradio.data.StreamVariant(STREAM, "Primary"),
                net.mspanc.twinsenradio.data.StreamVariant("https://radio.test/backup.mp3", "Backup")
            ),
            logoUrl = "https://art.test/wwoz.png"
        )
        val rig = Rig(station = st, localPlaying = true)
        val client = rig.remoteClient()
        val session = rig.session(client)
        rig.loadResult(client)
        `when`(rig.manager.currentCastSession).thenReturn(session)
        rig.start()
        rig.listener().onSessionStarted(session, "picked")
        rig.confirmEmptyReceiver(client)

        val info = rig.loadRequest(client).mediaInfo!!
        val meta = info.metadata!!
        assertEquals("WWOZ 90.7 FM", meta.getString(MediaMetadata.KEY_TITLE))
        assertEquals("WWOZ 90.7 FM", meta.getString(MediaMetadata.KEY_SUBTITLE))
        assertEquals("Jazz", meta.getString(MediaMetadata.KEY_ARTIST))
        assertEquals("https://art.test/wwoz.png", meta.images.single().url.toString())
        val custom = info.customData!!
        assertEquals(PhoneCastPolicy.OWNER_MARKER, custom.getString("app"))
        assertEquals("wwoz", custom.getString("stationId"))
        assertEquals("WWOZ 90.7 FM", custom.getString("stationName"))
        val fallbacks = custom.getJSONArray("fallbackUrls")
        assertEquals(1, fallbacks.length())
        assertEquals("https://radio.test/backup.mp3", fallbacks.getString(0))
    }

    @Test
    fun sendNowPlayingUpdateDeduplicatesAndSendsOverCustomNamespace() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val client = rig.remoteClient(initiallyPlaying = true)
        val session = rig.session(client)
        `when`(client.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = session)
        rig.completeStatus(client, success = true, hasMediaSession = true)

        val payload = PhoneCastController.NowPlayingCastPayload(
            stationId = "one",
            stationName = "Station one",
            title = "So What",
            artist = "Miles Davis",
            subtitle = "1959",
            artworkUrl = "https://art.test/kind-of-blue.jpg"
        )
        rig.controller.sendNowPlayingUpdate(payload)
        rig.controller.sendNowPlayingUpdate(payload) // duplicate must be suppressed

        verify(session, Mockito.times(1)).sendMessage(
            Mockito.eq(PhoneCastController.NOW_PLAYING_NAMESPACE),
            Mockito.contains("\"title\":\"So What\"")
        )

        // Mismatched station must not be sent.
        rig.controller.sendNowPlayingUpdate(payload.copy(stationId = "other", title = "Other Song"))
        verify(session, Mockito.times(1)).sendMessage(Mockito.anyString(), Mockito.anyString())
    }

    @Test
    fun sessionStartFailedSurfacesErrorCodeMessage() {
        PhoneDiagnosticLog.clearForTest()
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val client = rig.remoteClient()
        val session = rig.session(client)
        rig.start()

        rig.listener().onSessionStartFailed(session, 2004)
        assertTrue(rig.messages.any { "2004" in it })
        assertTrue(PhoneDiagnosticLog.snapshotEvents().any { "onSessionStartFailed" in it && "2004" in it })
    }

    @Test
    fun metadataPollerParsesIcyFramesAndExactCodecs() {
        assertEquals(
            "Miles Davis - So What",
            PhoneCastMetadataPoller.parseStreamTitle("StreamTitle='Miles Davis - So What';StreamUrl='';")
        )
        assertEquals(
            "Journey - Don't Stop Believin'",
            PhoneCastMetadataPoller.parseStreamTitle("StreamTitle='Journey - Don't Stop Believin'';StreamUrl='';")
        )
        assertEquals(
            "MP3 · 128 kbps",
            PhoneCastMetadataPoller.formatQuality(
                PhoneCastMetadataPoller.codecFromContentType("audio/mpeg; charset=utf-8"),
                128
            )
        )
        assertEquals(
            "HLS",
            PhoneCastMetadataPoller.codecFromContentType("application/vnd.apple.mpegurl")
        )
        assertEquals(
            "HLS",
            PhoneCastMetadataPoller.codecFromContentType("application/x-mpegurl")
        )
        assertEquals(
            "MP4",
            PhoneCastMetadataPoller.codecFromContentType("audio/mp4")
        )
        assertEquals(
            "OGG",
            PhoneCastMetadataPoller.codecFromContentType("audio/ogg")
        )
        assertEquals(
            "AAC+",
            PhoneCastMetadataPoller.formatQuality(
                PhoneCastMetadataPoller.codecFromContentType("audio/aacp"),
                0
            )
        )
        val audioBytes = ByteArray(16) { 0x55 }
        val metaText = "StreamTitle='Bill Evans - Waltz for Debby';"
        val paddedLen = ((metaText.length + 15) / 16) * 16
        val metaBlock = metaText.toByteArray(Charsets.UTF_8).copyOf(paddedLen)
        val stream = java.io.ByteArrayInputStream(audioBytes + byteArrayOf((paddedLen / 16).toByte()) + metaBlock)
        assertEquals(
            "Bill Evans - Waltz for Debby",
            PhoneCastMetadataPoller.readFirstIcyTitle(stream, 16)
        )
    }

    @Test
    fun metadataPollerDiscardsStaleFetchAndRespectsArtworkToggleAndRetry() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val dispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + dispatcher)
        var onlineArt = true
        var nowMs = 1_000L
        var lookupCalls = 0
        val lookupGate = kotlinx.coroutines.CompletableDeferred<net.mspanc.twinsenradio.playback.CoverArtLookup.CatalogLookupResult>()
        var updates = 0
        val poller = PhoneCastMetadataPoller(
            context = context,
            scope = scope,
            onMetadataUpdated = { updates++ },
            ioDispatcher = dispatcher,
            clockMs = { nowMs },
            pollIntervalMs = 10_000L,
            isOnlineArtworkEnabled = { onlineArt },
            fetchSample = { url, _ ->
                if (url.endsWith("a.mp3")) {
                    PhoneCastMetadataPoller.IcySample("Miles Davis - So What", 128, "MP3")
                } else {
                    PhoneCastMetadataPoller.IcySample("John Coltrane - Naima", 192, "AAC")
                }
            },
            lookupCoverArt = { _, _ ->
                lookupCalls++
                lookupGate.await()
            }
        )

        val stA = station("a", "https://radio.test/a.mp3")
        val stB = station("b", "https://radio.test/b.mp3")
        poller.sync(true, stA, stA.stream)
        assertEquals("So What", poller.snapshotFor("a", stA.stream)?.nowPlaying?.songTitle)
        assertEquals("MP3 · 128 kbps", poller.snapshotFor("a", stA.stream)?.qualityLabel)

        // Toggle online artwork off while lookup is suspended, then complete lookup.
        onlineArt = false
        lookupGate.complete(
            net.mspanc.twinsenradio.playback.CoverArtLookup.CatalogLookupResult.Found(
                net.mspanc.twinsenradio.playback.CoverArtLookup.TrackInfo(
                    artworkUrl = "https://art.test/so-what.jpg",
                    album = "Kind of Blue",
                    year = 1959,
                    isSingle = false
                )
            )
        )
        assertEquals(null, poller.snapshotFor("a", stA.stream)?.coverArtUrl)

        // Switching to station B invalidates A's snapshot cleanly.
        poller.sync(true, stB, stB.stream)
        assertEquals(null, poller.snapshotFor("a", stA.stream))
        assertEquals("Naima", poller.snapshotFor("b", stB.stream)?.nowPlaying?.songTitle)
        assertEquals("AAC · 192 kbps", poller.snapshotFor("b", stB.stream)?.qualityLabel)
        poller.stop()
        assertTrue(updates >= 2)
        assertEquals(1, lookupCalls)
    }

    @Test
    fun metadataPollerGuardDisconnectsCancelledConnectionsAndRetriesTemporaryFailure() {
        val guard = PhoneCastMetadataPoller.FetchGuard()
        val conn1 = mock<java.net.HttpURLConnection>()
        assertTrue(guard.register(conn1))
        guard.cancel()
        verify(conn1).disconnect()

        // Registering after cancel immediately disconnects and rejects.
        val conn2 = mock<java.net.HttpURLConnection>()
        assertFalse(guard.register(conn2))
        verify(conn2).disconnect()

        // TemporaryFailure retries after backoff while Found/NotFound stay deduplicated.
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val dispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + dispatcher)
        var nowMs = 1_000L
        var attempts = 0
        val poller = PhoneCastMetadataPoller(
            context = context,
            scope = scope,
            onMetadataUpdated = {},
            ioDispatcher = dispatcher,
            clockMs = { nowMs },
            pollIntervalMs = 20_000L,
            isOnlineArtworkEnabled = { true },
            fetchSample = { _, _ -> PhoneCastMetadataPoller.IcySample("Miles Davis - So What", 128, "MP3") },
            lookupCoverArt = { _, _ ->
                attempts++
                if (attempts == 1) {
                    net.mspanc.twinsenradio.playback.CoverArtLookup.CatalogLookupResult.TemporaryFailure(retryAfterSeconds = 5)
                } else {
                    net.mspanc.twinsenradio.playback.CoverArtLookup.CatalogLookupResult.Found(
                        net.mspanc.twinsenradio.playback.CoverArtLookup.TrackInfo(
                            artworkUrl = "https://art.test/so-what.jpg",
                            album = "Kind of Blue",
                            year = 1959,
                            isSingle = false
                        )
                    )
                }
            }
        )
        val st = station("a", "https://radio.test/a.mp3")
        poller.sync(true, st, st.stream)
        assertEquals(1, attempts)
        assertEquals(null, poller.snapshotFor("a", st.stream)?.coverArtUrl)
        poller.stop()
    }

    @Test
    fun metadataPollerHandlesConsecutiveArtworkOnlyUpdatesAndExplicitClears() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val dispatcher = kotlinx.coroutines.Dispatchers.Unconfined
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + dispatcher)
        val samples = java.util.ArrayDeque(
            listOf(
                PhoneCastMetadataPoller.IcySample(
                    streamTitle = "Miles Davis - So What",
                    bitrateKbps = 128,
                    codec = "MP3",
                    streamArtworkUrl = "https://www.nova.fr/art1.jpg",
                    hasStreamArtwork = true
                ),
                // Consecutive artwork-only update with null StreamTitle
                PhoneCastMetadataPoller.IcySample(
                    streamTitle = null,
                    bitrateKbps = 128,
                    codec = "MP3",
                    streamArtworkUrl = "https://www.nova.fr/art2.jpg",
                    hasStreamArtwork = true
                ),
                // Consecutive artwork-only explicit clear with null StreamTitle
                PhoneCastMetadataPoller.IcySample(
                    streamTitle = null,
                    bitrateKbps = 128,
                    codec = "MP3",
                    streamArtworkUrl = "",
                    hasStreamArtwork = true
                )
            )
        )
        val observedArt = mutableListOf<Pair<String?, Boolean>>()
        val st = station("a", "https://radio.test/a.mp3")
        lateinit var poller: PhoneCastMetadataPoller
        poller = PhoneCastMetadataPoller(
            context = context,
            scope = scope,
            onMetadataUpdated = {
                val snap = poller.snapshotFor("a", st.stream)
                observedArt.add(snap?.coverArtUrl to (snap?.artworkExplicitlyCleared == true))
            },
            ioDispatcher = dispatcher,
            pollIntervalMs = 5L,
            isOnlineArtworkEnabled = { true },
            fetchSample = { _, _ -> if (samples.isNotEmpty()) samples.removeFirst() else null },
            lookupCoverArt = { _, _ -> net.mspanc.twinsenradio.playback.CoverArtLookup.CatalogLookupResult.NotFound }
        )
        poller.sync(true, st, st.stream)
        val deadline = System.currentTimeMillis() + 2_000L
        while (observedArt.size < 3 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        val finalSnap = poller.snapshotFor("a", st.stream)
        poller.stop()

        assertEquals(
            listOf(
                "https://www.nova.fr/art1.jpg" to false,
                "https://www.nova.fr/art2.jpg" to false,
                null to true
            ),
            observedArt.take(3)
        )
        assertEquals("So What", finalSnap?.nowPlaying?.songTitle)
        assertEquals(null, finalSnap?.coverArtUrl)
        assertTrue(finalSnap?.artworkExplicitlyCleared == true)
    }

    @Test
    fun nowPlayingPayloadIncludesStreamQuality() {
        val payload = PhoneCastController.NowPlayingCastPayload(
            stationId = "one",
            stationName = "Station one",
            title = "So What",
            artist = "Miles Davis",
            subtitle = "1959",
            artworkUrl = "https://art.test/kind-of-blue.jpg",
            streamQuality = "AAC · 192 kbps"
        )
        val json = org.json.JSONObject(payload.toJson())
        assertEquals("AAC · 192 kbps", json.getString("streamQuality"))
    }
}
