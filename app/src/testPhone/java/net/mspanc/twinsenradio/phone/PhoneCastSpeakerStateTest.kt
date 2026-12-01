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

    @Test
    fun capabilityGatesHostMigrationAndWritableVolumeOnUniqueVerifiedStandaloneRoutes() {
        val eastId = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:east1"
        val kidsId = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:kids1"
        val kidsAx = "com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids1"
        val groupAx = "com.google.android.gms/.cast.media.CastMediaRouteProviderService:dyn-group"

        val snap = PhoneCastSpeakerState.build(
            selectedMr2 = listOf(
                PhoneCastSpeakerState.RouteRecord(id = eastId, name = "East Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER),
                PhoneCastSpeakerState.RouteRecord(id = kidsId, name = "Kids Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER)
            ),
            deselectableIds = setOf(kidsId),
            selectableMr2 = emptyList(),
            discoveredAx = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = groupAx,
                    name = "East Speaker + 1",
                    kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                    isAggregateOrGroupRoute = true,
                    isSelectedRoute = true
                ),
                PhoneCastSpeakerState.RouteRecord(
                    id = kidsAx,
                    name = "Kids Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    volume = 24,
                    volumeMax = 50,
                    hasWritableVolume = true
                )
            ),
            selectedAxId = groupAx,
            fallbackActiveName = "East Speaker + 1",
            fallbackActiveId = "dyn-group"
        )

        assertTrue(snap.isIndividualMembershipKnown)
        val east = snap.activeSpeakers[0]
        val kids = snap.activeSpeakers[1]
        assertFalse(east.canDeselect)
        assertEquals(kidsAx, east.migrationTargetRouteId)
        assertEquals("Kids Speaker", east.migrationTargetName)
        assertNull("East has no writable AX route in fixture", east.writableAxRouteId)
        assertEquals(kidsAx, kids.writableAxRouteId)
        assertEquals(50, kids.writableVolumeMax)

        // When Kids has NO standalone AX route (only aggregate route present), host migration stays disabled!
        val lockedSnap = PhoneCastSpeakerState.build(
            selectedMr2 = listOf(
                PhoneCastSpeakerState.RouteRecord(id = eastId, name = "East Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER),
                PhoneCastSpeakerState.RouteRecord(id = kidsId, name = "Kids Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER)
            ),
            deselectableIds = setOf(kidsId),
            selectableMr2 = emptyList(),
            discoveredAx = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = groupAx,
                    name = "East Speaker + 1",
                    kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                    isAggregateOrGroupRoute = true,
                    isSelectedRoute = true
                )
            ),
            selectedAxId = groupAx,
            fallbackActiveName = "East Speaker + 1",
            fallbackActiveId = "dyn-group"
        )
        assertNull(lockedSnap.activeSpeakers[0].migrationTargetRouteId)

        // Static group fallback must NOT claim individual membership is known!
        val staticGroupSnap = PhoneCastSpeakerState.build(
            selectedMr2 = emptyList(),
            deselectableIds = emptySet(),
            selectableMr2 = emptyList(),
            discoveredAx = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = "ax:all-speakers",
                    name = "All Speakers",
                    kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                    isAggregateOrGroupRoute = true,
                    isSelectedRoute = true
                )
            ),
            selectedAxId = "ax:all-speakers",
            fallbackActiveName = "All Speakers",
            fallbackActiveId = "all-speakers"
        )
        assertFalse(staticGroupSnap.isIndividualMembershipKnown)

        // Non-empty MR2 selection containing a GROUP/aggregate record must NOT claim individual membership is known!
        val mr2GroupSnap = PhoneCastSpeakerState.build(
            selectedMr2 = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:grp-1",
                    name = "Downstairs Group",
                    kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                    isAggregateOrGroupRoute = true
                )
            ),
            deselectableIds = emptySet(),
            selectableMr2 = emptyList(),
            discoveredAx = emptyList(),
            selectedAxId = null,
            fallbackActiveName = "Downstairs Group",
            fallbackActiveId = "grp-1"
        )
        assertFalse(mr2GroupSnap.isIndividualMembershipKnown)

        // Same-suffix different-provider route must NEVER be laundered into verified migration/volume aliases!
        val differentProviderSnap = PhoneCastSpeakerState.build(
            selectedMr2 = listOf(
                PhoneCastSpeakerState.RouteRecord(id = eastId, name = "East Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER),
                PhoneCastSpeakerState.RouteRecord(id = kidsId, name = "Kids Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER)
            ),
            deselectableIds = setOf(kidsId),
            selectableMr2 = emptyList(),
            discoveredAx = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = "com.vendor.miracast/provider:kids1",
                    name = "Kids Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    volume = 22,
                    volumeMax = 50,
                    hasWritableVolume = true,
                    isVerifiedCastRoute = true
                )
            ),
            selectedAxId = groupAx,
            fallbackActiveName = "East + 1",
            fallbackActiveId = "dyn-grp"
        )
        assertNull("Different-provider same-suffix route must never unlock host migration", differentProviderSnap.activeSpeakers[0].migrationTargetRouteId)
        assertNull("Different-provider same-suffix route must never enable writable volume", differentProviderSnap.activeSpeakers[1].writableAxRouteId)

        // Symmetric routeMatchesAliases matches raw Cast device ID against qualified GMS ID in both directions,
        // while rejecting non-GMS provider suffixes.
        assertTrue(
            PhoneCastSpeakerState.routeMatchesAliases(
                routeId = "kids1",
                routeAliases = setOf("kids1"),
                targetAliases = setOf(kidsAx)
            )
        )
        assertTrue(
            PhoneCastSpeakerState.routeMatchesAliases(
                routeId = kidsAx,
                routeAliases = setOf(kidsAx),
                targetAliases = setOf("kids1")
            )
        )
        assertFalse(
            PhoneCastSpeakerState.routeMatchesAliases(
                routeId = "kids1",
                routeAliases = setOf("kids1"),
                targetAliases = setOf("com.vendor.miracast/provider:kids1")
            )
        )

        // Temporarily unavailable MR2 membership with a standalone verified AndroidX fallback
        // must NEVER claim individual multi-speaker membership is completely known!
        val axFallbackSnap = PhoneCastSpeakerState.build(
            selectedMr2 = emptyList(),
            deselectableIds = emptySet(),
            selectableMr2 = emptyList(),
            discoveredAx = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = kidsAx,
                    name = "Kids Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    volume = 24,
                    volumeMax = 50,
                    hasWritableVolume = true,
                    isVerifiedCastRoute = true,
                    isSelectedRoute = true
                )
            ),
            selectedAxId = kidsAx,
            fallbackActiveName = "Kids Speaker",
            fallbackActiveId = "kids1"
        )
        assertEquals(1, axFallbackSnap.activeSpeakers.size)
        assertFalse(
            "Standalone AndroidX fallback without MR2 selectedRoutes must keep isIndividualMembershipKnown=false",
            axFallbackSnap.isIndividualMembershipKnown
        )

        // Ephemeral dynamic Cast group routes (`-groupRoute` or isDynamicGroupRoute=true) must NEVER
        // flash into SWITCH DEVICE OR GROUP, while real saved speaker groups remain switchable!
        val dynGroupSnap = PhoneCastSpeakerState.build(
            selectedMr2 = listOf(
                PhoneCastSpeakerState.RouteRecord(id = eastId, name = "East Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER),
                PhoneCastSpeakerState.RouteRecord(id = kidsId, name = "Kids Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER)
            ),
            deselectableIds = setOf(kidsId),
            selectableMr2 = emptyList(),
            discoveredAx = listOf(
                PhoneCastSpeakerState.RouteRecord(
                    id = "com.google.android.gms/.cast.media.CastMediaRouteProviderService:07417940-groupRoute",
                    name = "East Speaker + 1",
                    kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                    isAggregateOrGroupRoute = true,
                    isDynamicGroupRoute = true,
                    isSelectedRoute = false
                ),
                PhoneCastSpeakerState.RouteRecord(
                    id = "com.google.android.gms/.cast.media.CastMediaRouteProviderService:saved-all-speakers",
                    name = "All Speakers",
                    kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                    isAggregateOrGroupRoute = true,
                    isDynamicGroupRoute = false,
                    isSelectedRoute = false
                )
            ),
            selectedAxId = null,
            fallbackActiveName = "East Speaker + 1",
            fallbackActiveId = "dyn"
        )
        assertEquals(listOf("All Speakers"), dynGroupSnap.switchableSpeakers.map { it.name })
    }

    @Test
    fun handoffToLocalPlayerRecoversSameStationWhenIdleOrEnded() {
        val stationA = Station(id = "station-a", name = "Station A", genre = "Jazz", stream = "https://radio.test/a.mp3")
        val sameItem = MediaItem.Builder().setMediaId(Station.contextualMediaId(stationA.mediaId, RadioService.NODE_ALL)).build()

        // Same station in STATE_IDLE even when playWhenReady is already true -> must call prepare() + play() without setMediaItem!
        val idlePlayer = mock(Player::class.java)
        `when`(idlePlayer.currentMediaItem).thenReturn(sameItem)
        `when`(idlePlayer.playbackState).thenReturn(Player.STATE_IDLE)
        `when`(idlePlayer.playWhenReady).thenReturn(true)
        assertTrue(PhoneCastRouting.handoffToLocalPlayer(stationA, idlePlayer, RadioService.NODE_ALL, {}, {}))
        verify(idlePlayer, never()).setMediaItem(org.mockito.ArgumentMatchers.any(MediaItem::class.java))
        verify(idlePlayer).prepare()
        verify(idlePlayer).play()

        // Same station in STATE_ENDED with seek command available -> seekToDefaultPosition() + prepare() + play().
        val endedSeekable = mock(Player::class.java)
        `when`(endedSeekable.currentMediaItem).thenReturn(sameItem)
        `when`(endedSeekable.playbackState).thenReturn(Player.STATE_ENDED)
        `when`(endedSeekable.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)).thenReturn(true)
        assertTrue(PhoneCastRouting.handoffToLocalPlayer(stationA, endedSeekable, RadioService.NODE_ALL, {}, {}))
        verify(endedSeekable, never()).setMediaItem(org.mockito.ArgumentMatchers.any(MediaItem::class.java))
        verify(endedSeekable).seekToDefaultPosition()
        verify(endedSeekable).prepare()
        verify(endedSeekable).play()

        // Same station in STATE_ENDED without seek command -> reloads MediaItem + prepare() + play().
        val endedReload = mock(Player::class.java)
        `when`(endedReload.currentMediaItem).thenReturn(sameItem)
        `when`(endedReload.playbackState).thenReturn(Player.STATE_ENDED)
        `when`(endedReload.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)).thenReturn(false)
        assertTrue(PhoneCastRouting.handoffToLocalPlayer(stationA, endedReload, RadioService.NODE_ALL, {}, {}))
        verify(endedReload).setMediaItem(org.mockito.ArgumentMatchers.any(MediaItem::class.java))
        verify(endedReload).prepare()
        verify(endedReload).play()
    }
}
