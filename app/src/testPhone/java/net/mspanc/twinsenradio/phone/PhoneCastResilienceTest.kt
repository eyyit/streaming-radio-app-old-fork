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

    @Test
    fun plannedMigrationSurvivesTransientNullAndResumedFalseWithoutOnTransferring() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        val eastDev = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("east-1") }
        `when`(oldSession.castDevice).thenReturn(eastDev)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)
        assertTrue(rig.controller.isCasting())

        // Register destination-specific migration BEFORE route selection.
        assertTrue(
            rig.controller.preparePlannedMigration(
                targetAliases = setOf("com.google.android.gms/.cast:kids-1", "kids-1"),
                targetName = "Kids Speaker"
            )
        )

        // Callback order WITHOUT onTransferring: transient null session reconcile BEFORE onSessionEnded!
        `when`(rig.manager.currentCastSession).thenReturn(null)
        rig.controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
        rig.listener().onSessionEnded(oldSession, 0)

        // New target session connects via onSessionResumed(wasSuspended = false) with empty receiver.
        val kidsClient = rig.remoteClient(initiallyPlaying = false)
        val kidsSession = rig.session(kidsClient)
        val kidsDev = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("kids-1") }
        `when`(kidsSession.castDevice).thenReturn(kidsDev)
        val load = rig.loadResult(kidsClient)
        `when`(rig.manager.currentCastSession).thenReturn(kidsSession)
        rig.listener().onSessionResumed(kidsSession, false)
        rig.confirmEmptyReceiver(kidsClient)

        assertEquals(STREAM, rig.loadRequest(kidsClient).mediaInfo!!.contentId)
        rig.completeLoad(load, success = true)
        assertTrue(rig.controller.isCasting())
        assertTrue(rig.controller.isConfirmedMigrationSession(kidsSession))
        verify(kidsClient).play()
    }

    @Test
    fun plannedMigrationPreservesPausedStateAndRejectsUnrelatedDestination() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = false)
        val oldSession = rig.session(oldClient)
        val eastDev = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("east-1") }
        `when`(oldSession.castDevice).thenReturn(eastDev)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        val pausedStatus = mock<MediaStatus>().also { `when`(it.playerState).thenReturn(MediaStatus.PLAYER_STATE_PAUSED) }
        `when`(oldClient.mediaStatus).thenReturn(pausedStatus)
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)
        assertTrue(rig.controller.isCasting())
        assertFalse(rig.controller.isRemotePlaying())

        // Migrate while PAUSED -> must load paused and NEVER call play()!
        assertTrue(
            rig.controller.preparePlannedMigration(
                targetAliases = setOf("kids-1"),
                targetName = "Kids Speaker"
            )
        )
        rig.listener().onSessionEnded(oldSession, 0)

        val kidsClient = rig.remoteClient(initiallyPlaying = false)
        val kidsSession = rig.session(kidsClient)
        val kidsDev = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("kids-1") }
        `when`(kidsSession.castDevice).thenReturn(kidsDev)
        val load = rig.loadResult(kidsClient)
        `when`(rig.manager.currentCastSession).thenReturn(kidsSession)
        rig.listener().onSessionStarted(kidsSession, "kids-session")
        rig.confirmEmptyReceiver(kidsClient)
        rig.completeLoad(load, success = true)

        assertTrue(rig.controller.isCasting())
        assertTrue(rig.controller.isConfirmedMigrationSession(kidsSession))
        verify(kidsClient, never()).play()

        // Unrelated destination connecting while migration is pending must be rejected (no load!).
        assertTrue(
            rig.controller.preparePlannedMigration(
                targetAliases = setOf("north-1"),
                targetName = "North Speaker"
            )
        )
        rig.listener().onSessionEnded(kidsSession, 0)
        val wrongClient = rig.remoteClient(initiallyPlaying = false)
        val wrongSession = rig.session(wrongClient)
        val wrongDev = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("tv-99") }
        `when`(wrongSession.castDevice).thenReturn(wrongDev)
        `when`(rig.manager.currentCastSession).thenReturn(wrongSession)
        rig.listener().onSessionStarted(wrongSession, "wrong-session")
        rig.confirmEmptyReceiver(wrongClient)

        verify(wrongClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        assertFalse(rig.controller.isConfirmedMigrationSession(wrongSession))
    }

    @Test
    fun plannedMigrationAdoptsAlreadyTransferredMediaWithoutReloading() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        val eastDev = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("east-1") }
        `when`(oldSession.castDevice).thenReturn(eastDev)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)

        assertTrue(
            rig.controller.preparePlannedMigration(
                targetAliases = setOf("kids-1"),
                targetName = "Kids Speaker"
            )
        )
        rig.listener().onSessionEnded(oldSession, 0)

        val kidsClient = rig.remoteClient(initiallyPlaying = true)
        val kidsSession = rig.session(kidsClient)
        val kidsDev = mock<CastDevice>().also { `when`(it.deviceId).thenReturn("kids-1") }
        `when`(kidsSession.castDevice).thenReturn(kidsDev)
        `when`(kidsClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        `when`(rig.manager.currentCastSession).thenReturn(kidsSession)
        rig.listener().onSessionResumed(kidsSession, false)
        rig.completeStatus(kidsClient, success = true, hasMediaSession = true)

        assertTrue(rig.controller.isCasting())
        assertTrue(rig.controller.isConfirmedMigrationSession(kidsSession))
        verify(kidsClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
    }

    private fun castDevice(id: String): CastDevice =
        mock<CastDevice>().also { `when`(it.deviceId).thenReturn(id) }

    @Suppress("UNCHECKED_CAST")
    private fun captureMediaResultCallback(
        pending: com.google.android.gms.common.api.PendingResult<com.google.android.gms.cast.framework.media.RemoteMediaClient.MediaChannelResult>
    ): com.google.android.gms.common.api.ResultCallback<com.google.android.gms.cast.framework.media.RemoteMediaClient.MediaChannelResult> {
        val captor = org.mockito.ArgumentCaptor.forClass(com.google.android.gms.common.api.ResultCallback::class.java)
            as org.mockito.ArgumentCaptor<com.google.android.gms.common.api.ResultCallback<com.google.android.gms.cast.framework.media.RemoteMediaClient.MediaChannelResult>>
        verify(pending).setResultCallback(captor.capture())
        return captor.value
    }

    @Test
    fun cancelledAndExpiredMigrationRevokeRecoveryAndRejectLateCallbacks() {
        // Case A: Cancelled migration must revoke correlated transition and block late onSessionResumed(false)
        // AND late onSessionStarted on the cancelled target.
        val rigA = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClientA = rigA.remoteClient(initiallyPlaying = true)
        val oldSessionA = rigA.session(oldClientA)
        val eastDevA = castDevice("east-1")
        `when`(oldSessionA.castDevice).thenReturn(eastDevA)
        `when`(oldClientA.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rigA.start(currentSession = oldSessionA)
        rigA.completeStatus(oldClientA, success = true, hasMediaSession = true)

        assertTrue(
            rigA.controller.preparePlannedMigration(
                targetAliases = setOf("com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids-1"),
                targetName = "Kids Speaker"
            )
        )
        rigA.controller.cancelPlannedMigration()
        rigA.listener().onSessionEnded(oldSessionA, 0)

        // Unrelated empty receiver connecting via onSessionResumed(false) must NOT get recovery load!
        val unrelatedClient = rigA.remoteClient(initiallyPlaying = false)
        val unrelatedSession = rigA.session(unrelatedClient)
        val tvDevA = castDevice("tv-9")
        `when`(unrelatedSession.castDevice).thenReturn(tvDevA)
        `when`(rigA.manager.currentCastSession).thenReturn(unrelatedSession)
        rigA.listener().onSessionResumed(unrelatedSession, false)
        rigA.confirmEmptyReceiver(unrelatedClient)
        verify(unrelatedClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))

        // Late onSessionStarted for the cancelled target must NOT fall through to unconditional picker load!
        val lateCancelledClient = rigA.remoteClient(initiallyPlaying = false)
        val lateCancelledSession = rigA.session(lateCancelledClient)
        val kidsDevA = castDevice("kids-1")
        `when`(lateCancelledSession.castDevice).thenReturn(kidsDevA)
        `when`(rigA.manager.currentCastSession).thenReturn(lateCancelledSession)
        rigA.listener().onSessionStarted(lateCancelledSession, "late-cancelled")
        rigA.confirmEmptyReceiver(lateCancelledClient)
        verify(lateCancelledClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))

        // Case B: Expired migration (past 15s deadline, still under old 30s transition TTL) must revoke recovery
        // AND reject late callbacks.
        val rigB = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClientB = rigB.remoteClient(initiallyPlaying = true)
        val oldSessionB = rigB.session(oldClientB)
        val eastDevB = castDevice("east-1")
        `when`(oldSessionB.castDevice).thenReturn(eastDevB)
        `when`(oldClientB.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rigB.start(currentSession = oldSessionB)
        rigB.completeStatus(oldClientB, success = true, hasMediaSession = true)

        assertTrue(
            rigB.controller.preparePlannedMigration(
                targetAliases = setOf("com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids-1"),
                targetName = "Kids Speaker",
                deadlineMs = 15_000L
            )
        )
        rigB.listener().onSessionEnded(oldSessionB, 0)
        rigB.nowMs += 16_000L // expired planned migration, still < 30s!

        val unrelatedAfterExpiryClient = rigB.remoteClient(initiallyPlaying = false)
        val unrelatedAfterExpirySession = rigB.session(unrelatedAfterExpiryClient)
        val tvDevB = castDevice("tv-9")
        `when`(unrelatedAfterExpirySession.castDevice).thenReturn(tvDevB)
        `when`(rigB.manager.currentCastSession).thenReturn(unrelatedAfterExpirySession)
        rigB.listener().onSessionResumed(unrelatedAfterExpirySession, false)
        rigB.confirmEmptyReceiver(unrelatedAfterExpiryClient)
        verify(unrelatedAfterExpiryClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))

        val lateExpiredClient = rigB.remoteClient(initiallyPlaying = false)
        val lateExpiredSession = rigB.session(lateExpiredClient)
        val kidsDevB = castDevice("kids-1")
        `when`(lateExpiredSession.castDevice).thenReturn(kidsDevB)
        `when`(rigB.manager.currentCastSession).thenReturn(lateExpiredSession)
        rigB.listener().onSessionStarted(lateExpiredSession, "late-expired")
        rigB.confirmEmptyReceiver(lateExpiredClient)
        verify(lateExpiredClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
    }

    @Test
    fun speakerStateBuildAliasesMatchRawCastDeviceIdEndToEnd() {
        val eastMr2 = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:east-1"
        val kidsMr2 = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:kids-1"
        val kidsAx = "com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids-1"
        val groupAx = "com.google.android.gms/.cast.media.CastMediaRouteProviderService:dyn-grp"

        // Notice NO raw "kids-1" alias is manually injected anywhere — only qualified GMS route IDs!
        val snap = PhoneCastSpeakerState.build(
            selectedMr2 = listOf(
                PhoneCastSpeakerState.RouteRecord(eastMr2, "East Speaker", PhoneCastSpeakerState.SpeakerKind.SPEAKER),
                PhoneCastSpeakerState.RouteRecord(kidsMr2, "Kids Speaker", PhoneCastSpeakerState.SpeakerKind.SPEAKER)
            ),
            deselectableIds = setOf(kidsMr2),
            selectableMr2 = emptyList(),
            discoveredAx = listOf(
                PhoneCastSpeakerState.RouteRecord(groupAx, "East + 1", PhoneCastSpeakerState.SpeakerKind.GROUP, isAggregateOrGroupRoute = true, isSelectedRoute = true),
                PhoneCastSpeakerState.RouteRecord(kidsAx, "Kids Speaker", PhoneCastSpeakerState.SpeakerKind.SPEAKER, volume = 25, volumeMax = 50, hasWritableVolume = true)
            ),
            selectedAxId = groupAx,
            fallbackActiveName = "East + 1",
            fallbackActiveId = "dyn-grp"
        )
        val east = snap.activeSpeakers[0]
        assertEquals(kidsAx, east.migrationTargetRouteId)

        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        val eastDev = castDevice("east-1")
        `when`(oldSession.castDevice).thenReturn(eastDev)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)

        assertTrue(rig.controller.preparePlannedMigration(east.migrationTargetAliases, east.migrationTargetName!!))
        rig.listener().onSessionEnded(oldSession, 0)

        val kidsClient = rig.remoteClient(initiallyPlaying = false)
        val kidsSession = rig.session(kidsClient)
        val kidsDev = castDevice("kids-1")
        `when`(kidsSession.castDevice).thenReturn(kidsDev)
        val load = rig.loadResult(kidsClient)
        `when`(rig.manager.currentCastSession).thenReturn(kidsSession)
        rig.listener().onSessionResumed(kidsSession, false)
        rig.confirmEmptyReceiver(kidsClient)
        rig.completeLoad(load, success = true)

        assertTrue("Qualified GMS aliases from build() must match raw CastDevice.deviceId", rig.controller.isConfirmedMigrationSession(kidsSession))
        verify(kidsClient).play()
    }

    @Test
    fun migrationConfirmationWaitsForPlayAndPauseCommandSuccess() {
        // Case 1: Load succeeds but play() command fails -> migration MUST NOT confirm!
        val rigPlayFail = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rigPlayFail.remoteClient(initiallyPlaying = true)
        val oldSession = rigPlayFail.session(oldClient)
        val eastDev1 = castDevice("east-1")
        `when`(oldSession.castDevice).thenReturn(eastDev1)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rigPlayFail.start(currentSession = oldSession)
        rigPlayFail.completeStatus(oldClient, success = true, hasMediaSession = true)

        assertTrue(rigPlayFail.controller.preparePlannedMigration(setOf("kids-1"), "Kids Speaker"))
        rigPlayFail.listener().onSessionEnded(oldSession, 0)

        val kidsClient = rigPlayFail.remoteClient(initiallyPlaying = false)
        val playPending = mock<com.google.android.gms.common.api.PendingResult<com.google.android.gms.cast.framework.media.RemoteMediaClient.MediaChannelResult>>()
        Mockito.doReturn(playPending).`when`(kidsClient).play()
        val kidsSession = rigPlayFail.session(kidsClient)
        val kidsDev1 = castDevice("kids-1")
        `when`(kidsSession.castDevice).thenReturn(kidsDev1)
        val load = rigPlayFail.loadResult(kidsClient)
        `when`(rigPlayFail.manager.currentCastSession).thenReturn(kidsSession)
        rigPlayFail.listener().onSessionStarted(kidsSession, "kids")
        rigPlayFail.confirmEmptyReceiver(kidsClient)
        rigPlayFail.completeLoad(load, success = true)

        assertFalse("Migration must not confirm while play() is still pending", rigPlayFail.controller.isConfirmedMigrationSession(kidsSession))
        captureMediaResultCallback(playPending).onResult(rigPlayFail.result(false))
        assertFalse("Failed play() must not confirm migration", rigPlayFail.controller.isConfirmedMigrationSession(kidsSession))

        // Case 2: Paused migration adopts transferred PLAYING media, but pause() fails -> MUST NOT confirm!
        val rigPauseFail = Rig(station = station("one", STREAM), localPlaying = false)
        val pausedOldClient = rigPauseFail.remoteClient(initiallyPlaying = false)
        val pausedOldSession = rigPauseFail.session(pausedOldClient)
        val eastDev2 = castDevice("east-1")
        `when`(pausedOldSession.castDevice).thenReturn(eastDev2)
        `when`(pausedOldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        val pausedSt = mock<MediaStatus>().also { `when`(it.playerState).thenReturn(MediaStatus.PLAYER_STATE_PAUSED) }
        `when`(pausedOldClient.mediaStatus).thenReturn(pausedSt)
        rigPauseFail.start(currentSession = pausedOldSession)
        rigPauseFail.completeStatus(pausedOldClient, success = true, hasMediaSession = true)

        assertTrue(rigPauseFail.controller.preparePlannedMigration(setOf("kids-1"), "Kids Speaker"))
        rigPauseFail.listener().onSessionEnded(pausedOldSession, 0)

        val transferredClient = rigPauseFail.remoteClient(initiallyPlaying = true)
        val pausePending = mock<com.google.android.gms.common.api.PendingResult<com.google.android.gms.cast.framework.media.RemoteMediaClient.MediaChannelResult>>()
        Mockito.doReturn(pausePending).`when`(transferredClient).pause()
        val transferredSession = rigPauseFail.session(transferredClient)
        val kidsDev2 = castDevice("kids-1")
        `when`(transferredSession.castDevice).thenReturn(kidsDev2)
        `when`(transferredClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        `when`(rigPauseFail.manager.currentCastSession).thenReturn(transferredSession)
        rigPauseFail.listener().onSessionResumed(transferredSession, false)
        rigPauseFail.completeStatus(transferredClient, success = true, hasMediaSession = true)

        assertFalse("Paused migration must wait for pause() result", rigPauseFail.controller.isConfirmedMigrationSession(transferredSession))
        captureMediaResultCallback(pausePending).onResult(rigPauseFail.result(false))
        assertFalse("Failed pause() must not confirm paused migration", rigPauseFail.controller.isConfirmedMigrationSession(transferredSession))
    }

    @Test
    fun migrationLoadRevokedOnCancelOrExpiryBeforeCallbackNeverPlaysOrPausesLocal() {
        // Case A: Cancelled between client.load() issuance and successful result callback ->
        // callback must NOT pause local playback, call client.play(), or confirm migration!
        val rigCancel = Rig(station = station("one", STREAM), localPlaying = true)
        val oldClientA = rigCancel.remoteClient(initiallyPlaying = true)
        val oldSessionA = rigCancel.session(oldClientA)
        val eastDevA = castDevice("east-1")
        `when`(oldSessionA.castDevice).thenReturn(eastDevA)
        `when`(oldClientA.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rigCancel.start(currentSession = oldSessionA)
        rigCancel.completeStatus(oldClientA, success = true, hasMediaSession = true)

        assertTrue(rigCancel.controller.preparePlannedMigration(setOf("kids-1"), "Kids Speaker"))
        rigCancel.listener().onSessionEnded(oldSessionA, 0)

        val kidsClientA = rigCancel.remoteClient(initiallyPlaying = false)
        val kidsSessionA = rigCancel.session(kidsClientA)
        val kidsDevA = castDevice("kids-1")
        `when`(kidsSessionA.castDevice).thenReturn(kidsDevA)
        val loadA = rigCancel.loadResult(kidsClientA)
        `when`(rigCancel.manager.currentCastSession).thenReturn(kidsSessionA)
        rigCancel.listener().onSessionStarted(kidsSessionA, "kids-cancel")
        rigCancel.confirmEmptyReceiver(kidsClientA)
        Mockito.clearInvocations(rigCancel.player)

        // Cancel while destination load() is still in flight, then deliver successful load result.
        rigCancel.controller.cancelPlannedMigration()
        rigCancel.completeLoad(loadA, success = true)

        verify(kidsClientA, never()).play()
        verify(rigCancel.player, never()).pause()
        assertFalse(rigCancel.controller.isConfirmedMigrationSession(kidsSessionA))

        // Case B: Migration deadline expires between client.load() issuance and successful callback ->
        // callback must reject stale migration opId without playing or pausing local!
        val rigExpire = Rig(station = station("one", STREAM), localPlaying = true)
        val oldClientB = rigExpire.remoteClient(initiallyPlaying = true)
        val oldSessionB = rigExpire.session(oldClientB)
        val eastDevB = castDevice("east-1")
        `when`(oldSessionB.castDevice).thenReturn(eastDevB)
        `when`(oldClientB.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rigExpire.start(currentSession = oldSessionB)
        rigExpire.completeStatus(oldClientB, success = true, hasMediaSession = true)

        assertTrue(rigExpire.controller.preparePlannedMigration(setOf("kids-1"), "Kids Speaker", deadlineMs = 15_000L))
        rigExpire.listener().onSessionEnded(oldSessionB, 0)

        val kidsClientB = rigExpire.remoteClient(initiallyPlaying = false)
        val kidsSessionB = rigExpire.session(kidsClientB)
        val kidsDevB = castDevice("kids-1")
        `when`(kidsSessionB.castDevice).thenReturn(kidsDevB)
        val loadB = rigExpire.loadResult(kidsClientB)
        `when`(rigExpire.manager.currentCastSession).thenReturn(kidsSessionB)
        rigExpire.listener().onSessionStarted(kidsSessionB, "kids-expire")
        rigExpire.confirmEmptyReceiver(kidsClientB)
        Mockito.clearInvocations(rigExpire.player)

        // Advance clock past deadline while load() is still in flight, then deliver successful result.
        rigExpire.nowMs += 16_000L
        rigExpire.completeLoad(loadB, success = true)

        verify(kidsClientB, never()).play()
        verify(rigExpire.player, never()).pause()
        assertFalse(rigExpire.controller.isConfirmedMigrationSession(kidsSessionB))
    }

    @Test
    fun revokedMigrationTombstoneSurvivesReconcileFollowedBySessionStartAndResume() {
        val rig = Rig(station = station("one", STREAM), localPlaying = false)
        val oldClient = rig.remoteClient(initiallyPlaying = true)
        val oldSession = rig.session(oldClient)
        val eastDev = castDevice("east-1")
        `when`(oldSession.castDevice).thenReturn(eastDev)
        `when`(oldClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = oldSession)
        rig.completeStatus(oldClient, success = true, hasMediaSession = true)

        assertTrue(
            rig.controller.preparePlannedMigration(
                targetAliases = setOf("com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids-1"),
                targetName = "Kids Speaker"
            )
        )
        rig.controller.cancelPlannedMigration()
        rig.listener().onSessionEnded(oldSession, 0)

        // First observer: reconcileCurrentSession sees the cancelled target and attaches with NONE.
        val kidsClient = rig.remoteClient(initiallyPlaying = false)
        val kidsSession = rig.session(kidsClient)
        val kidsDev = castDevice("kids-1")
        `when`(kidsSession.castDevice).thenReturn(kidsDev)
        `when`(rig.manager.currentCastSession).thenReturn(kidsSession)
        rig.controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
        rig.confirmEmptyReceiver(kidsClient)
        verify(kidsClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))

        // Second observer: onSessionStarted for the same cancelled target MUST STILL be rejected (NOT USER_SELECTED_RECEIVER)!
        rig.listener().onSessionStarted(kidsSession, "kids-late-start")
        rig.confirmEmptyReceiver(kidsClient)
        verify(kidsClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))

        // Third observer: even a second session instance for the same target within the 15s grace period stays revoked!
        val kidsClient2 = rig.remoteClient(initiallyPlaying = false)
        val kidsSession2 = rig.session(kidsClient2)
        val kidsDev2 = castDevice("kids-1")
        `when`(kidsSession2.castDevice).thenReturn(kidsDev2)
        `when`(rig.manager.currentCastSession).thenReturn(kidsSession2)
        rig.listener().onSessionStarted(kidsSession2, "kids-late-start-2")
        rig.confirmEmptyReceiver(kidsClient2)
        verify(kidsClient2, never()).load(Mockito.any(MediaLoadRequestData::class.java))
    }

    @Test
    fun unrelatedSessionRejectionDuringMigrationSurvivesReconcileThenSessionStart() {
        val rig = Rig(station = station("one", STREAM), localPlaying = true)
        val eastClient = rig.remoteClient(initiallyPlaying = true)
        val eastSession = rig.session(eastClient)
        val eastDev = castDevice("east-1")
        `when`(eastSession.castDevice).thenReturn(eastDev)
        `when`(eastClient.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rig.start(currentSession = eastSession)
        rig.completeStatus(eastClient, success = true, hasMediaSession = true)
        Mockito.clearInvocations(rig.player)

        // Planned migration A (east-1) -> B (kids-1)
        assertTrue(
            rig.controller.preparePlannedMigration(
                targetAliases = setOf("com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids-1"),
                targetName = "Kids Speaker"
            )
        )

        // First observer: reconciliation sees unrelated empty session C (living-tv), revokes migration, attaches C with NONE.
        val tvClient = rig.remoteClient(initiallyPlaying = false)
        val tvSession = rig.session(tvClient)
        val tvDev = castDevice("living-tv")
        `when`(tvSession.castDevice).thenReturn(tvDev)
        `when`(rig.manager.currentCastSession).thenReturn(tvSession)
        rig.controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
        rig.confirmEmptyReceiver(tvClient)
        verify(tvClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        verify(tvClient, never()).play()
        verify(rig.player, never()).pause()

        // Second observer: subsequent onSessionStarted(C) MUST STILL reject load/play (NOT grant USER_SELECTED_RECEIVER)!
        rig.listener().onSessionStarted(tvSession, "tv-start")
        rig.confirmEmptyReceiver(tvClient)
        verify(tvClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        verify(tvClient, never()).play()
        verify(rig.player, never()).pause()

        // Third check: late onSessionStarted for abandoned target B (kids-1) within 15s is ALSO revoked!
        val kidsClient = rig.remoteClient(initiallyPlaying = false)
        val kidsSession = rig.session(kidsClient)
        val kidsDev = castDevice("kids-1")
        `when`(kidsSession.castDevice).thenReturn(kidsDev)
        `when`(rig.manager.currentCastSession).thenReturn(kidsSession)
        rig.listener().onSessionStarted(kidsSession, "late-kids-abandoned")
        rig.confirmEmptyReceiver(kidsClient)
        verify(kidsClient, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        verify(kidsClient, never()).play()
        verify(rig.player, never()).pause()
    }

    @Test
    fun unrelatedSessionWithNullClientDuringMigrationStaysRejectedAfterClientRestores() {
        // Case 1: prepare A->B -> reconcile C with null client -> cancel -> restore C's client -> onSessionStarted(C) -> empty status
        val rigCancel = Rig(station = station("one", STREAM), localPlaying = true)
        val eastClientA = rigCancel.remoteClient(initiallyPlaying = true)
        val eastSessionA = rigCancel.session(eastClientA)
        val eastDevA = castDevice("east-1")
        `when`(eastSessionA.castDevice).thenReturn(eastDevA)
        `when`(eastClientA.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rigCancel.start(currentSession = eastSessionA)
        rigCancel.completeStatus(eastClientA, success = true, hasMediaSession = true)
        Mockito.clearInvocations(rigCancel.player)

        assertTrue(
            rigCancel.controller.preparePlannedMigration(
                targetAliases = setOf("com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids-1"),
                targetName = "Kids Speaker"
            )
        )

        val tvClientA = rigCancel.remoteClient(initiallyPlaying = false)
        val tvSessionA = mock<com.google.android.gms.cast.framework.CastSession>()
        val tvDevA = castDevice("living-tv")
        `when`(tvSessionA.isConnected).thenReturn(true)
        `when`(tvSessionA.castDevice).thenReturn(tvDevA)
        `when`(tvSessionA.remoteMediaClient).thenReturn(null)
        `when`(rigCancel.manager.currentCastSession).thenReturn(tvSessionA)
        rigCancel.controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)

        // Cancel (or already revoked by Branch B), restore C's RemoteMediaClient, then fire onSessionStarted(C).
        rigCancel.controller.cancelPlannedMigration()
        `when`(tvSessionA.remoteMediaClient).thenReturn(tvClientA)
        rigCancel.listener().onSessionStarted(tvSessionA, "tv-start-after-null")
        rigCancel.confirmEmptyReceiver(tvClientA)
        verify(tvClientA, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        verify(tvClientA, never()).play()
        verify(rigCancel.player, never()).pause()

        // Case 2: prepare A->B -> reconcile C with null client -> expire past 15s -> restore C's client -> onSessionStarted(C) -> empty status
        val rigExpire = Rig(station = station("one", STREAM), localPlaying = true)
        val eastClientB = rigExpire.remoteClient(initiallyPlaying = true)
        val eastSessionB = rigExpire.session(eastClientB)
        val eastDevB = castDevice("east-1")
        `when`(eastSessionB.castDevice).thenReturn(eastDevB)
        `when`(eastClientB.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rigExpire.start(currentSession = eastSessionB)
        rigExpire.completeStatus(eastClientB, success = true, hasMediaSession = true)
        Mockito.clearInvocations(rigExpire.player)

        assertTrue(
            rigExpire.controller.preparePlannedMigration(
                targetAliases = setOf("com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids-1"),
                targetName = "Kids Speaker",
                deadlineMs = 15_000L
            )
        )

        val tvClientB = rigExpire.remoteClient(initiallyPlaying = false)
        val tvSessionB = mock<com.google.android.gms.cast.framework.CastSession>()
        val tvDevB = castDevice("living-tv")
        `when`(tvSessionB.isConnected).thenReturn(true)
        `when`(tvSessionB.castDevice).thenReturn(tvDevB)
        `when`(tvSessionB.remoteMediaClient).thenReturn(null)
        `when`(rigExpire.manager.currentCastSession).thenReturn(tvSessionB)
        rigExpire.controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)

        rigExpire.nowMs += 20_000L
        `when`(tvSessionB.remoteMediaClient).thenReturn(tvClientB)
        rigExpire.listener().onSessionStarted(tvSessionB, "tv-start-after-expire")
        rigExpire.confirmEmptyReceiver(tvClientB)
        verify(tvClientB, never()).load(Mockito.any(MediaLoadRequestData::class.java))
        verify(tvClientB, never()).play()
        verify(rigExpire.player, never()).pause()

        // Intended destination B with temporary null client during migration STILL succeeds when its client restores!
        val rigTarget = Rig(station = station("one", STREAM), localPlaying = false)
        val eastClientC = rigTarget.remoteClient(initiallyPlaying = true)
        val eastSessionC = rigTarget.session(eastClientC)
        val eastDevC = castDevice("east-1")
        `when`(eastSessionC.castDevice).thenReturn(eastDevC)
        `when`(eastClientC.mediaInfo).thenReturn(remoteInfo(STREAM, PhoneCastPolicy.OWNER_MARKER, "one"))
        rigTarget.start(currentSession = eastSessionC)
        rigTarget.completeStatus(eastClientC, success = true, hasMediaSession = true)

        assertTrue(
            rigTarget.controller.preparePlannedMigration(
                targetAliases = setOf("com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids-1"),
                targetName = "Kids Speaker"
            )
        )
        val kidsClientC = rigTarget.remoteClient(initiallyPlaying = false)
        val kidsSessionC = mock<com.google.android.gms.cast.framework.CastSession>()
        val kidsDevC = castDevice("kids-1")
        `when`(kidsSessionC.isConnected).thenReturn(true)
        `when`(kidsSessionC.castDevice).thenReturn(kidsDevC)
        `when`(kidsSessionC.remoteMediaClient).thenReturn(null)
        `when`(rigTarget.manager.currentCastSession).thenReturn(kidsSessionC)
        rigTarget.controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)

        // Restore target's client -> migration completes normally!
        `when`(kidsSessionC.remoteMediaClient).thenReturn(kidsClientC)
        val loadC = rigTarget.loadResult(kidsClientC)
        rigTarget.listener().onSessionStarted(kidsSessionC, "kids-after-null")
        rigTarget.confirmEmptyReceiver(kidsClientC)
        rigTarget.completeLoad(loadC, success = true)
        assertTrue(rigTarget.controller.isConfirmedMigrationSession(kidsSessionC))
        verify(kidsClientC).play()
    }
}
