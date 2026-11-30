package net.mspanc.twinsenradio.phone

import android.app.Application
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import net.mspanc.twinsenradio.data.Station
import net.mspanc.twinsenradio.playback.RadioService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class PhoneCastSpeakerStateTest {

    @Test
    fun mergesMr2DynamicGroupWithAxPerSpeakerVolumeAndDeduplicatesAvailableRoutes() {
        val mr2Selected = listOf(
            PhoneCastSpeakerState.RouteRecord(
                id = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:hub1",
                name = "Family Room Display",
                kind = PhoneCastSpeakerState.SpeakerKind.DISPLAY
            ),
            PhoneCastSpeakerState.RouteRecord(
                id = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:east1",
                name = "East Speaker",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER
            )
        )
        val mr2Selectable = listOf(
            PhoneCastSpeakerState.RouteRecord(
                id = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:mini1",
                name = "Living Room Mini",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER
            )
        )
        val axDiscovered = listOf(
            PhoneCastSpeakerState.RouteRecord(
                id = "ax:hub1",
                name = "Family Room Display",
                kind = PhoneCastSpeakerState.SpeakerKind.DISPLAY,
                volume = 35,
                volumeMax = 50
            ),
            PhoneCastSpeakerState.RouteRecord(
                id = "ax:east1",
                name = "East Speaker",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                volume = 28,
                volumeMax = 50
            ),
            PhoneCastSpeakerState.RouteRecord(
                id = "ax:mini1",
                name = "Living Room Mini",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER
            ),
            PhoneCastSpeakerState.RouteRecord(
                id = "ax:group1",
                name = "Downstairs Group",
                kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                subtitle = "3 speakers"
            )
        )

        val snap = PhoneCastSpeakerState.build(
            selectedMr2 = mr2Selected,
            deselectableIds = setOf("com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:east1"),
            selectableMr2 = mr2Selectable,
            discoveredAx = axDiscovered,
            selectedAxId = "group-route-id",
            fallbackActiveName = "Family Room Display",
            fallbackActiveId = "hub1"
        )

        assertEquals(2, snap.activeSpeakers.size)
        assertEquals("Family Room Display", snap.activeSpeakers[0].name)
        assertFalse(snap.activeSpeakers[0].canDeselect)
        assertEquals(35, snap.activeSpeakers[0].volume)
        assertEquals(50, snap.activeSpeakers[0].volumeMax)

        assertEquals("East Speaker", snap.activeSpeakers[1].name)
        assertTrue(snap.activeSpeakers[1].canDeselect)
        assertEquals(28, snap.activeSpeakers[1].volume)

        // Selectable speaker appears once as "+ Add"; non-selectable group appears as "Switch".
        assertEquals(2, snap.availableSpeakers.size)
        assertEquals("Living Room Mini", snap.availableSpeakers[0].name)
        assertTrue(snap.availableSpeakers[0].canAddToGroup)
        assertEquals("Downstairs Group", snap.availableSpeakers[1].name)
        assertFalse(snap.availableSpeakers[1].canAddToGroup)
        assertEquals("3 speakers", snap.availableSpeakers[1].subtitle)
    }

    @Test
    fun preservesTwoDistinctDevicesWithIdenticalDisplayNames() {
        val snap = PhoneCastSpeakerState.build(
            selectedMr2 = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = "com.google.android.gms/.cast:bedroom-a",
                    name = "Bedroom Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER
                )
            ),
            deselectableIds = emptySet(),
            selectableMr2 = emptyList(),
            discoveredAx = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = "ax:bedroom-a",
                    name = "Bedroom Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER
                ),
                PhoneCastSpeakerState.RouteRecord(
                    id = "ax:bedroom-b",
                    name = "Bedroom Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER
                )
            ),
            selectedAxId = "ax:bedroom-a",
            fallbackActiveName = "Bedroom Speaker",
            fallbackActiveId = "bedroom-a"
        )
        assertEquals(1, snap.activeSpeakers.size)
        assertEquals(1, snap.availableSpeakers.size)
        assertEquals("ax:bedroom-b", snap.availableSpeakers.single().id)
        assertEquals("Bedroom Speaker", snap.availableSpeakers.single().name)
    }

    @Test
    fun mr2ControllerMatchingRejectsAmbiguousOrUnrelatedProviders() {
        val otherProvider = PhoneCastSpeakerState.Mr2ControllerCandidate(
            controllerId = "ctrl-other",
            selectedRouteIds = listOf("com.other.app/provider:east1"),
            hasCastFeature = false
        )
        val miracastProvider = PhoneCastSpeakerState.Mr2ControllerCandidate(
            controllerId = "ctrl-miracast",
            selectedRouteIds = listOf("com.vendor.miracast/provider:east1"),
            hasCastFeature = true
        )
        val castController = PhoneCastSpeakerState.Mr2ControllerCandidate(
            controllerId = "ctrl-cast",
            selectedRouteIds = listOf("com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:east1"),
            hasCastFeature = true
        )
        // Even with matching deviceId suffix, unrelated/miracast providers are strictly rejected.
        assertNull(
            PhoneCastSpeakerState.matchMr2ControllerId(
                candidates = listOf(otherProvider, miracastProvider),
                castDeviceId = "east1",
                verifiedAxMemberIds = setOf("ax:east1")
            )
        )
        // Mismatched deviceId and no verified AX member match returns null.
        assertNull(
            PhoneCastSpeakerState.matchMr2ControllerId(
                candidates = listOf(otherProvider, miracastProvider, castController),
                castDeviceId = "unknown-id",
                verifiedAxMemberIds = emptySet()
            )
        )
        // Exact deviceId matches genuine GMS Cast controller cleanly.
        assertEquals(
            "ctrl-cast",
            PhoneCastSpeakerState.matchMr2ControllerId(
                candidates = listOf(otherProvider, miracastProvider, castController),
                castDeviceId = "east1",
                verifiedAxMemberIds = emptySet()
            )
        )
        // Verified AX Cast member ID matches GMS Cast controller even when group deviceId differs.
        assertEquals(
            "ctrl-cast",
            PhoneCastSpeakerState.matchMr2ControllerId(
                candidates = listOf(otherProvider, miracastProvider, castController),
                castDeviceId = "group-virtual-id",
                verifiedAxMemberIds = setOf("ax:east1")
            )
        )
    }

    @Test
    fun fallsBackToSelectedAxOrCastDeviceWhenMr2Unavailable() {
        val axDiscovered = listOf(
            PhoneCastSpeakerState.RouteRecord(
                id = "ax:east1",
                name = "East Speaker",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                volume = 20,
                volumeMax = 50
            ),
            PhoneCastSpeakerState.RouteRecord(
                id = "ax:hub1",
                name = "Family Room Display",
                kind = PhoneCastSpeakerState.SpeakerKind.DISPLAY
            )
        )
        val snap = PhoneCastSpeakerState.build(
            selectedMr2 = emptyList(),
            deselectableIds = emptySet(),
            selectableMr2 = emptyList(),
            discoveredAx = axDiscovered,
            selectedAxId = "ax:east1",
            fallbackActiveName = "East Speaker",
            fallbackActiveId = "east1"
        )
        assertEquals(1, snap.activeSpeakers.size)
        assertEquals("East Speaker", snap.activeSpeakers.single().name)
        assertEquals(20, snap.activeSpeakers.single().volume)
        assertEquals(1, snap.availableSpeakers.size)
        assertEquals("Family Room Display", snap.availableSpeakers.single().name)
        assertFalse(snap.availableSpeakers.single().canAddToGroup)
    }

    @Test
    fun handoffToLocalPlayerPreparesRemoteStationWhenLocalHasDifferentOrEmptyQueue() {
        val stationB = Station(
            id = "station-b",
            name = "Station B",
            genre = "Jazz",
            stream = "https://radio.test/b.mp3"
        )
        // Case 1: local has station A while receiver played station B -> sets station B, prepares, plays.
        val playerWithA = mock(Player::class.java)
        `when`(playerWithA.currentMediaItem).thenReturn(
            MediaItem.Builder().setMediaId(Station.contextualMediaId("station:station-a", RadioService.NODE_ALL)).build()
        )
        var userEndedCount = 0
        var endedCast = false
        val ok1 = PhoneCastRouting.handoffToLocalPlayer(
            targetStation = stationB,
            player = playerWithA,
            browseParent = RadioService.NODE_ALL,
            markUserEndedCast = { userEndedCount++ },
            endCastSession = { endedCast = true }
        )
        assertTrue(ok1)
        assertEquals(1, userEndedCount)
        assertTrue(endedCast)
        val itemCaptor = ArgumentCaptor.forClass(MediaItem::class.java)
        verify(playerWithA).setMediaItem(itemCaptor.capture())
        assertEquals("station-b", Station.idFromMediaId(itemCaptor.value.mediaId))
        verify(playerWithA).prepare()
        verify(playerWithA).play()

        // Case 2: empty local queue -> still prepares station B and plays.
        val emptyPlayer = mock(Player::class.java)
        `when`(emptyPlayer.currentMediaItem).thenReturn(null)
        assertTrue(
            PhoneCastRouting.handoffToLocalPlayer(
                targetStation = stationB,
                player = emptyPlayer,
                browseParent = "",
                markUserEndedCast = {},
                endCastSession = {}
            )
        )
        verify(emptyPlayer).setMediaItem(itemCaptor.capture())
        assertEquals("station-b", Station.idFromMediaId(itemCaptor.value.mediaId))
        verify(emptyPlayer).prepare()
        verify(emptyPlayer).play()

        // Case 3: endCastSession throws -> local player MUST NOT start playing!
        val guardedPlayer = mock(Player::class.java)
        assertFalse(
            PhoneCastRouting.handoffToLocalPlayer(
                targetStation = stationB,
                player = guardedPlayer,
                browseParent = RadioService.NODE_ALL,
                markUserEndedCast = {},
                endCastSession = { throw IllegalStateException("Cast disconnect failed") }
            )
        )
        verify(guardedPlayer, never()).play()
        verify(guardedPlayer, never()).prepare()

        // Case 4: missing local player or missing target station -> Cast MUST NOT be stopped!
        var castStoppedWhenMissingPrereq = false
        assertFalse(
            PhoneCastRouting.handoffToLocalPlayer(
                targetStation = stationB,
                player = null,
                browseParent = RadioService.NODE_ALL,
                markUserEndedCast = { castStoppedWhenMissingPrereq = true },
                endCastSession = { castStoppedWhenMissingPrereq = true }
            )
        )
        assertFalse(
            PhoneCastRouting.handoffToLocalPlayer(
                targetStation = null,
                player = guardedPlayer,
                browseParent = RadioService.NODE_ALL,
                markUserEndedCast = { castStoppedWhenMissingPrereq = true },
                endCastSession = { castStoppedWhenMissingPrereq = true }
            )
        )
        assertFalse(castStoppedWhenMissingPrereq)
    }

    @Test
    fun classifiesDisplayGroupAndSpeakerKinds() {
        assertEquals(
            PhoneCastSpeakerState.SpeakerKind.GROUP,
            PhoneCastSpeakerState.classifyKind(isGroup = true, isTvOrDisplay = false, description = null)
        )
        assertEquals(
            PhoneCastSpeakerState.SpeakerKind.GROUP,
            PhoneCastSpeakerState.classifyKind(isGroup = false, isTvOrDisplay = false, description = "Google Cast Group")
        )
        assertEquals(
            PhoneCastSpeakerState.SpeakerKind.DISPLAY,
            PhoneCastSpeakerState.classifyKind(isGroup = false, isTvOrDisplay = false, description = "Google Nest Hub Max")
        )
        assertEquals(
            PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            PhoneCastSpeakerState.classifyKind(isGroup = false, isTvOrDisplay = false, description = "Nest Audio")
        )
    }
}
