package net.mspanc.twinsenradio.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
