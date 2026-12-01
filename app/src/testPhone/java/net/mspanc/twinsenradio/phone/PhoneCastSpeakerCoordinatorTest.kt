package net.mspanc.twinsenradio.phone

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneCastSpeakerCoordinatorTest {

    private class FakeGateway : PhoneCastSpeakerCoordinator.Gateway {
        var snap = PhoneCastSpeakerCoordinator.EnvironmentSnapshot(
            owned = true,
            sessionToken = 1,
            deviceId = "east-1",
            isRemotePlaying = true,
            controllerId = "ctrl-1",
            activeSpeakers = listOf(
                PhoneCastSpeakerState.ActiveSpeaker(
                    id = "com.google.android.gms/.cast:east-1",
                    name = "East Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canDeselect = false,
                    volume = 28,
                    volumeMax = 50,
                    migrationTargetRouteId = "com.google.android.gms/.cast:kids-1",
                    migrationTargetAliases = setOf("com.google.android.gms/.cast:kids-1"),
                    migrationTargetName = "Kids Speaker",
                    aliases = setOf("com.google.android.gms/.cast:east-1")
                ),
                PhoneCastSpeakerState.ActiveSpeaker(
                    id = "com.google.android.gms/.cast:kids-1",
                    name = "Kids Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canDeselect = true,
                    volume = 24,
                    volumeMax = 50,
                    aliases = setOf("com.google.android.gms/.cast:kids-1")
                )
            ),
            addableSpeakers = listOf(
                PhoneCastSpeakerState.AvailableSpeaker(
                    id = "com.google.android.gms/.cast:north-1",
                    name = "North Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canAddToGroup = true,
                    subtitle = "Nest Audio",
                    aliases = setOf("com.google.android.gms/.cast:north-1")
                ),
                PhoneCastSpeakerState.AvailableSpeaker(
                    id = "com.google.android.gms/.cast:south-1",
                    name = "South Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canAddToGroup = true,
                    subtitle = "Nest Audio",
                    aliases = setOf("com.google.android.gms/.cast:south-1")
                ),
                PhoneCastSpeakerState.AvailableSpeaker(
                    id = "com.google.android.gms/.cast:west-1",
                    name = "West Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canAddToGroup = true,
                    subtitle = "Nest Audio",
                    aliases = setOf("com.google.android.gms/.cast:west-1")
                )
            ),
            isMigrationTargetSession = false,
            isIndividualMembershipKnown = true
        )

        val selectedMr2Calls = mutableListOf<Pair<String, String>>()
        val deselectedMr2Calls = mutableListOf<Pair<String, String>>()
        val selectedAxCalls = mutableListOf<String>()
        val startedLocalStations = mutableListOf<String>()
        var preparedMigrations = 0
        var cancelledMigrations = 0
        var endCastCalls = 0
        var discoveryActive = false
        val notices = mutableListOf<Pair<String, Boolean>>()
        var selectMr2Result: (String, String) -> Boolean = { _, _ -> true }
        var selectAxResult: (String) -> Boolean = { true }
        var endCastResult: () -> Boolean = { true }
        var startLocalResult: (String) -> Boolean = { true }

        override fun readSnapshot() = snap
        override fun selectMr2Route(controllerId: String, routeId: String): Boolean {
            selectedMr2Calls.add(controllerId to routeId)
            return selectMr2Result(controllerId, routeId)
        }
        override fun deselectMr2Route(controllerId: String, routeId: String): Boolean {
            deselectedMr2Calls.add(controllerId to routeId)
            return true
        }
        override fun preparePlannedMigration(targetAliases: Set<String>, targetName: String, deadlineMs: Long): Boolean {
            preparedMigrations++
            return true
        }
        override fun cancelPlannedMigration() {
            cancelledMigrations++
        }
        override fun selectAxRoute(routeId: String): Boolean {
            selectedAxCalls.add(routeId)
            return selectAxResult(routeId)
        }
        override fun endCastForLocalHandoff(): Boolean {
            endCastCalls++
            return endCastResult()
        }
        override fun startLocalPlayback(stationId: String): Boolean {
            startedLocalStations.add(stationId)
            return startLocalResult(stationId)
        }
        override fun setActiveDiscoveryEnabled(enabled: Boolean) {
            discoveryActive = enabled
        }
        override fun onStateChanged() {}
        override fun onUserNotice(message: String, isError: Boolean) {
            notices.add(message to isError)
        }
    }

    private fun createCoordinator(
        gw: FakeGateway,
        memberSettleMs: Long = 0L
    ): Pair<PhoneCastSpeakerCoordinator, MutableList<Pair<Long, () -> Unit>>> {
        var nowMs = 1_000L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        val coord = PhoneCastSpeakerCoordinator(
            gateway = gw,
            clockMs = { nowMs },
            scheduleDelayed = { delay, fn ->
                val item = (nowMs + delay) to fn
                tasks.add(item)
                val cancel: () -> Unit = { tasks.remove(item) }
                cancel
            },
            memberSettleMs = memberSettleMs
        )
        return coord to tasks
    }

    @Test
    fun bulkAddQueuesSequentiallyAndHandlesLateCompletionAfterCancel() {
        val gw = FakeGateway()
        val (coord, tasks) = createCoordinator(gw)
        val targets = gw.snap.addableSpeakers.map {
            PhoneCastSpeakerCoordinator.TargetItem(it.id, it.name, it.aliases)
        }

        assertTrue(coord.requestBulkAdd(targets))
        assertTrue(gw.discoveryActive)
        assertEquals(1, gw.selectedMr2Calls.size)
        assertEquals("com.google.android.gms/.cast:north-1", gw.selectedMr2Calls[0].second)
        assertTrue(coord.isRouteAdding("com.google.android.gms/.cast:north-1"))

        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers + PhoneCastSpeakerState.ActiveSpeaker(
                id = "com.google.android.gms/.cast:north-1",
                name = "North Speaker",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                canDeselect = true,
                volume = 25,
                volumeMax = 50
            ),
            addableSpeakers = gw.snap.addableSpeakers.drop(1)
        )
        coord.onEnvironmentChanged()
        assertEquals(2, gw.selectedMr2Calls.size)
        assertEquals("com.google.android.gms/.cast:south-1", gw.selectedMr2Calls[1].second)

        coord.cancelBulkAddRemaining()
        assertTrue(coord.isBusy())
        assertTrue(coord.isRouteAdding("com.google.android.gms/.cast:south-1"))

        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers + PhoneCastSpeakerState.ActiveSpeaker(
                id = "com.google.android.gms/.cast:south-1",
                name = "South Speaker",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                canDeselect = true,
                volume = 25,
                volumeMax = 50
            ),
            addableSpeakers = gw.snap.addableSpeakers.drop(1)
        )
        coord.onEnvironmentChanged()

        assertFalse("Coordinator must settle to Idle after observing cancelled in-flight speaker", coord.isBusy())
        assertFalse("Active discovery must stop when coordinator returns to Idle", gw.discoveryActive)
        assertEquals("West must never be requested after cancel", 2, gw.selectedMr2Calls.size)
        assertEquals("Added 2 of 3 speakers", gw.notices.last().first)
        assertTrue(tasks.size <= 1)
    }

    @Test
    fun twoSpeakerMigrationRequiresVerifiedIndividualMembershipPlayStateAndRemovedAbsent() {
        val gw = FakeGateway()
        val (coord, _) = createCoordinator(gw)
        val east = gw.snap.activeSpeakers.first()

        assertTrue(coord.requestMigrateOffSpeaker(east))
        assertEquals(1, gw.preparedMigrations)
        assertEquals(listOf("com.google.android.gms/.cast:kids-1"), gw.selectedAxCalls)
        assertTrue(coord.isRouteMigrating(east.id))
        assertTrue(gw.discoveryActive)

        // Transient disconnected state during transfer must NOT abort migration.
        gw.snap = gw.snap.copy(owned = false, sessionToken = 0, activeSpeakers = emptyList(), isIndividualMembershipKnown = false)
        coord.onEnvironmentChanged()
        assertTrue("Transient null session during migration must stay in progress", coord.isBusy())

        // Destination connected BUT membership unknown (aggregate/fallback only) -> MUST stay pending!
        gw.snap = gw.snap.copy(
            owned = true,
            sessionToken = 2,
            deviceId = "kids-1",
            isRemotePlaying = true,
            isMigrationTargetSession = true,
            isIndividualMembershipKnown = false,
            activeSpeakers = listOf(
                PhoneCastSpeakerState.ActiveSpeaker(
                    id = "kids-1",
                    name = "Kids Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.GROUP,
                    canDeselect = false,
                    volume = 24,
                    volumeMax = 50
                )
            )
        )
        coord.onEnvironmentChanged()
        assertTrue("Unknown/aggregate membership must NOT satisfy removed-speaker-absent", coord.isBusy())

        // Standalone verified AndroidX fallback while MR2 membership is temporarily unavailable -> MUST stay pending!
        gw.snap = gw.snap.copy(
            isIndividualMembershipKnown = false,
            activeSpeakers = listOf(
                PhoneCastSpeakerState.ActiveSpeaker(
                    id = "com.google.android.gms/.cast:kids-1",
                    name = "Kids Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canDeselect = false,
                    volume = 24,
                    volumeMax = 50,
                    aliases = setOf("com.google.android.gms/.cast:kids-1")
                )
            )
        )
        coord.onEnvironmentChanged()
        assertTrue("Standalone AndroidX fallback without MR2 membership must remain pending", coord.isBusy())

        // Verified individual membership arrives, BUT playback is still paused when expectedPlaying=true -> MUST stay pending!
        gw.snap = gw.snap.copy(
            isIndividualMembershipKnown = true,
            isRemotePlaying = false,
            activeSpeakers = listOf(
                PhoneCastSpeakerState.ActiveSpeaker(
                    id = "com.google.android.gms/.cast:kids-1",
                    name = "Kids Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canDeselect = false,
                    volume = 24,
                    volumeMax = 50,
                    aliases = setOf("com.google.android.gms/.cast:kids-1")
                )
            )
        )
        coord.onEnvironmentChanged()
        assertTrue("Migration must wait until expected play state is restored", coord.isBusy())

        // Verified individual membership + East absent + expectedPlaying restored -> completes cleanly!
        gw.snap = gw.snap.copy(isRemotePlaying = true)
        coord.onEnvironmentChanged()
        assertFalse(coord.isBusy())
        assertFalse(gw.discoveryActive)
        assertTrue(gw.notices.isEmpty())
    }

    @Test
    fun threeSpeakerHostMigrationReconcilesSurvivorsAndReportsPartialRestorationOnTimeout() {
        val gw = FakeGateway()
        val east = PhoneCastSpeakerState.ActiveSpeaker(
            id = "com.google.android.gms/.cast:east-1",
            name = "East Speaker",
            kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = false,
            volume = 28,
            volumeMax = 50,
            migrationTargetRouteId = "com.google.android.gms/.cast:kids-1",
            migrationTargetAliases = setOf("com.google.android.gms/.cast:kids-1"),
            migrationTargetName = "Kids Speaker",
            migrationSurvivorIds = listOf(
                "com.google.android.gms/.cast:north-1",
                "com.google.android.gms/.cast:south-1"
            ),
            aliases = setOf("com.google.android.gms/.cast:east-1")
        )
        val kids = PhoneCastSpeakerState.ActiveSpeaker(
            id = "com.google.android.gms/.cast:kids-1",
            name = "Kids Speaker",
            kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true,
            volume = 24,
            volumeMax = 50,
            aliases = setOf("com.google.android.gms/.cast:kids-1")
        )
        val north = PhoneCastSpeakerState.ActiveSpeaker(
            id = "com.google.android.gms/.cast:north-1",
            name = "North Speaker",
            kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true,
            volume = 24,
            volumeMax = 50,
            aliases = setOf("com.google.android.gms/.cast:north-1")
        )
        val south = PhoneCastSpeakerState.ActiveSpeaker(
            id = "com.google.android.gms/.cast:south-1",
            name = "South Speaker",
            kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true,
            volume = 24,
            volumeMax = 50,
            aliases = setOf("com.google.android.gms/.cast:south-1")
        )
        gw.snap = gw.snap.copy(activeSpeakers = listOf(east, kids, north, south))
        val (coord, tasks) = createCoordinator(gw)

        assertTrue(coord.requestMigrateOffSpeaker(east))

        gw.snap = gw.snap.copy(
            owned = true,
            sessionToken = 2,
            deviceId = "kids-1",
            controllerId = "ctrl-2",
            isRemotePlaying = true,
            isMigrationTargetSession = true,
            isIndividualMembershipKnown = true,
            activeSpeakers = listOf(kids.copy(canDeselect = false), north),
            addableSpeakers = listOf(
                PhoneCastSpeakerState.AvailableSpeaker(
                    id = "com.google.android.gms/.cast:south-1",
                    name = "South Speaker",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canAddToGroup = true,
                    subtitle = "Nest Audio",
                    aliases = setOf("com.google.android.gms/.cast:south-1")
                )
            )
        )
        coord.onEnvironmentChanged()

        assertEquals(listOf("ctrl-2" to "com.google.android.gms/.cast:south-1"), gw.selectedMr2Calls)
        assertTrue(coord.state is PhoneCastSpeakerCoordinator.OpState.Migrating)
        assertEquals(
            PhoneCastSpeakerCoordinator.MigrationPhase.READDING_SURVIVORS,
            (coord.state as PhoneCastSpeakerCoordinator.OpState.Migrating).phase
        )

        tasks.last().second.invoke()
        assertFalse(coord.isBusy())
        assertEquals(
            "Moved playback to Kids Speaker (1 of 2 other speakers reconnected)",
            gw.notices.last().first
        )
        assertTrue(gw.notices.last().second)
    }

    @Test
    fun singleRemoveTimeoutReportsUnconfirmedWithoutRetry() {
        val gw = FakeGateway()
        val (coord, tasks) = createCoordinator(gw)
        assertTrue(coord.requestRemoveSpeaker("com.google.android.gms/.cast:kids-1", "Kids Speaker"))
        assertEquals(1, gw.deselectedMr2Calls.size)
        assertTrue(coord.isRouteRemoving("com.google.android.gms/.cast:kids-1"))

        tasks.last().second.invoke()
        assertFalse(coord.isBusy())
        assertEquals(1, gw.deselectedMr2Calls.size)
        assertEquals("Couldn't confirm removing Kids Speaker", gw.notices.last().first)
        assertTrue(gw.notices.last().second)
    }

    @Test
    fun twoPhaseLocalHandoffWaitsForCastEndAndHandlesBufferingThenError() {
        val gw = FakeGateway()
        val (coord, tasks) = createCoordinator(gw)

        // Phase 1: Still-connected source session temporarily loses ownership/status (owned=false, sessionToken=0,
        // but rawCastSessionToken STILL equals source token 1, no end callback!) -> MUST stay in ENDING_CAST!
        assertTrue(coord.requestLocalHandoff("station-a", "Radio A"))
        assertEquals(1, gw.endCastCalls)
        assertTrue("Local playback must wait until Cast session ends", gw.startedLocalStations.isEmpty())
        assertEquals(
            PhoneCastSpeakerCoordinator.LocalHandoffPhase.ENDING_CAST,
            (coord.state as PhoneCastSpeakerCoordinator.OpState.LocalHandoff).phase
        )

        gw.snap = gw.snap.copy(owned = false, sessionToken = 0, rawCastSessionToken = 1, endedCastSessionTokens = emptySet())
        coord.onEnvironmentChanged()
        assertTrue("Still-connected source losing media status/ownership must NOT start local playback", gw.startedLocalStations.isEmpty())
        assertEquals(
            PhoneCastSpeakerCoordinator.LocalHandoffPhase.ENDING_CAST,
            (coord.state as PhoneCastSpeakerCoordinator.OpState.LocalHandoff).phase
        )

        // Transient null raw session WITHOUT source-session end callback -> MUST still wait!
        gw.snap = gw.snap.copy(owned = false, sessionToken = 0, rawCastSessionToken = 0, endedCastSessionTokens = emptySet())
        coord.onEnvironmentChanged()
        assertTrue("Missing onSessionEnded callback must NOT start local playback", gw.startedLocalStations.isEmpty())

        // Missing Cast-end callback -> times out cleanly without ever starting overlapping local playback!
        tasks.last().second.invoke()
        assertFalse(coord.isBusy())
        assertTrue(gw.startedLocalStations.isEmpty())
        assertEquals("Couldn't stop Cast session", gw.notices.last().first)

        // Unexpected replacement Cast session appears during ENDING_CAST -> cancels immediately without starting local!
        gw.snap = gw.snap.copy(owned = true, sessionToken = 10, rawCastSessionToken = 10, endedCastSessionTokens = emptySet())
        assertTrue(coord.requestLocalHandoff("station-a", "Radio A"))
        gw.snap = gw.snap.copy(owned = true, sessionToken = 11, rawCastSessionToken = 11, endedCastSessionTokens = emptySet())
        coord.onEnvironmentChanged()
        assertFalse("Replacement Cast session must cancel local handoff", coord.isBusy())
        assertTrue("Replacement Cast session must never start overlapping local audio", gw.startedLocalStations.isEmpty())
        assertEquals("Couldn't stop Cast session", gw.notices.last().first)
        assertTrue(gw.notices.last().second)

        // Retry: Source Cast session actually ends (raw=0 + sourceToken in endedCastSessionTokens) ->
        // Phase 2 starts local -> BUFFERING must NOT complete -> error caught!
        gw.snap = gw.snap.copy(owned = true, sessionToken = 1, rawCastSessionToken = 1, endedCastSessionTokens = emptySet())
        assertTrue(coord.requestLocalHandoff("station-a", "Radio A"))
        gw.snap = gw.snap.copy(owned = false, sessionToken = 0, rawCastSessionToken = 0, endedCastSessionTokens = setOf(1))
        coord.onEnvironmentChanged()
        assertEquals(listOf("station-a"), gw.startedLocalStations)
        assertEquals(
            PhoneCastSpeakerCoordinator.LocalHandoffPhase.STARTING_LOCAL,
            (coord.state as PhoneCastSpeakerCoordinator.OpState.LocalHandoff).phase
        )

        coord.onLocalHandoffPlaybackUpdate(
            isActuallyPlaying = false,
            playbackState = Player.STATE_BUFFERING,
            playWhenReady = true,
            hasError = false,
            currentStationId = "station-a"
        )
        assertTrue("STATE_BUFFERING must NOT complete local handoff early", coord.isBusy())

        coord.onLocalHandoffPlaybackUpdate(
            isActuallyPlaying = false,
            playbackState = Player.STATE_IDLE,
            playWhenReady = true,
            hasError = true,
            currentStationId = "station-a"
        )
        assertFalse(coord.isBusy())
        assertEquals("Couldn't resume playback on this device", gw.notices.last().first)
        assertTrue(gw.notices.last().second)

        // Local command exception caught cleanly!
        gw.snap = gw.snap.copy(owned = true, sessionToken = 2, rawCastSessionToken = 2, endedCastSessionTokens = emptySet())
        gw.startLocalResult = { throw IllegalStateException("Binder died") }
        assertTrue(coord.requestLocalHandoff("station-a", "Radio A"))
        gw.snap = gw.snap.copy(owned = false, sessionToken = 0, rawCastSessionToken = 0, endedCastSessionTokens = setOf(2))
        coord.onEnvironmentChanged()
        assertFalse(coord.isBusy())
        assertEquals("Couldn't resume playback on this device", gw.notices.last().first)

        // Full happy path: Source Cast session ends -> local starts -> BUFFERING -> actual READY/playing -> Idle with no notice!
        gw.snap = gw.snap.copy(owned = true, sessionToken = 3, rawCastSessionToken = 3, endedCastSessionTokens = emptySet())
        gw.startLocalResult = { true }
        assertTrue(coord.requestLocalHandoff("station-a", "Radio A"))
        gw.snap = gw.snap.copy(owned = false, sessionToken = 0, rawCastSessionToken = 0, endedCastSessionTokens = setOf(3))
        coord.onEnvironmentChanged()
        coord.onLocalHandoffPlaybackUpdate(
            isActuallyPlaying = true,
            playbackState = Player.STATE_READY,
            playWhenReady = true,
            hasError = false,
            currentStationId = "station-a"
        )
        assertFalse(coord.isBusy())
        assertNull(coord.activeNotice())
    }

    @Test
    fun switchKeepsMatchingDestinationPendingUntilConfirmationOrFailure() {
        val gw = FakeGateway()
        val (coord, _) = createCoordinator(gw)
        val groupRoute = "com.google.android.gms/.cast.media.CastMediaRouteProviderService:all-grp"

        // Case 1: Intended destination becomes owned BEFORE status/play confirmation completes ->
        // Switch must STAY pending (never call cancelPlannedMigration!) until confirmed + expectedPlaying matches.
        assertTrue(coord.requestSwitchDestination(groupRoute, "All Speakers", setOf(groupRoute)))
        assertEquals(1, gw.preparedMigrations)
        assertEquals(0, gw.cancelledMigrations)

        gw.snap = gw.snap.copy(
            owned = true,
            sessionToken = 2,
            deviceId = "all-grp",
            isRemotePlaying = false,
            isMigrationTargetSession = false,
            plannedMigrationActive = true
        )
        coord.onEnvironmentChanged()
        assertTrue("Matching owned destination awaiting confirmation must keep Switch pending", coord.state is PhoneCastSpeakerCoordinator.OpState.Switching)
        assertEquals("Matching destination must not cancel planned migration", 0, gw.cancelledMigrations)

        // Controller confirms playback restoration -> Switch completes cleanly!
        gw.snap = gw.snap.copy(
            isRemotePlaying = true,
            isMigrationTargetSession = true,
            plannedMigrationActive = false
        )
        coord.onEnvironmentChanged()
        assertFalse(coord.isBusy())
        assertNull(coord.activeNotice())
        assertEquals(0, gw.cancelledMigrations)

        // Case 2: Explicit migration/play failure while Switch pending -> fails fast!
        gw.snap = gw.snap.copy(
            owned = true,
            sessionToken = 3,
            deviceId = "east-1",
            isRemotePlaying = true,
            isMigrationTargetSession = false,
            plannedMigrationActive = true
        )
        assertTrue(coord.requestSwitchDestination(groupRoute, "All Speakers", setOf(groupRoute)))
        gw.snap = gw.snap.copy(
            owned = true,
            sessionToken = 4,
            deviceId = "all-grp",
            isRemotePlaying = false,
            isMigrationTargetSession = false,
            plannedMigrationActive = false
        )
        coord.onEnvironmentChanged()
        assertFalse(coord.isBusy())
        assertEquals("Couldn't switch playback to All Speakers", gw.notices.last().first)
        assertTrue(gw.notices.last().second)

        // Case 3: Unrelated owned destination arrives -> cancels migration and fails immediately!
        gw.snap = gw.snap.copy(
            owned = true,
            sessionToken = 5,
            deviceId = "east-1",
            isRemotePlaying = true,
            isMigrationTargetSession = false,
            plannedMigrationActive = true
        )
        assertTrue(coord.requestSwitchDestination(groupRoute, "All Speakers", setOf(groupRoute)))
        gw.snap = gw.snap.copy(
            owned = true,
            sessionToken = 6,
            deviceId = "other-tv",
            activeSpeakers = emptyList(),
            isMigrationTargetSession = false,
            plannedMigrationActive = true
        )
        coord.onEnvironmentChanged()
        assertFalse(coord.isBusy())
        assertEquals(1, gw.cancelledMigrations)
        assertEquals("Couldn't switch playback to All Speakers", gw.notices.last().first)
    }

    @Test
    fun addingAndRemovingAbsorbMr2BouncesAndCatchEarlyReverts() {
        val gw = FakeGateway()
        var nowMs = 1_000L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        val coord = PhoneCastSpeakerCoordinator(
            gateway = gw,
            clockMs = { nowMs },
            scheduleDelayed = { delay, fn ->
                val item = (nowMs + delay) to fn
                tasks.add(item)
                val cancel: () -> Unit = { tasks.remove(item) }
                cancel
            },
            memberSettleMs = PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        )
        val northId = "com.google.android.gms/.cast:north-1"
        val northActive = PhoneCastSpeakerState.ActiveSpeaker(
            id = northId,
            name = "North Speaker",
            kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true,
            volume = 25,
            volumeMax = 50
        )

        // 1. Add North -> +130ms optimistic active -> +210ms MR2 bounce OUT -> +770ms active again ->
        //    must NOT finish on the optimistic blip; finishes only after 750ms continuous stability!
        assertTrue(coord.requestAddSpeaker(northId, "North Speaker"))
        assertTrue(northId in coord.pendingVisualOverride().holdInAvailableIds)

        nowMs += 130L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        coord.onEnvironmentChanged()
        assertTrue("Optimistic 130ms MR2 callback must still wait for settle window", coord.isBusy())
        assertTrue("Visual hold keeps row steady while settling", northId in coord.pendingVisualOverride().holdInAvailableIds)

        // Bounce OUT 80ms later -> resets settle window, stays Adding!
        nowMs += 80L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()
        assertTrue("Bounce out must remain in Adding state", coord.state is PhoneCastSpeakerCoordinator.OpState.Adding)
        assertNull((coord.state as PhoneCastSpeakerCoordinator.OpState.Adding).confirmingSinceMs)

        // Re-appears at +770ms -> waits 750ms -> settles cleanly!
        nowMs += 560L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        coord.onEnvironmentChanged()
        assertTrue(coord.isBusy())

        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.last().second.invoke()
        assertFalse("After 750ms continuous presence, Adding settles to Idle", coord.isBusy())
        assertTrue(gw.notices.isEmpty())

        // 2. Remove North -> +180ms optimistic removal -> +200ms MR2 bounce BACK -> +290ms removed -> 750ms settle!
        assertTrue(coord.requestRemoveSpeaker(northId, "North Speaker"))
        assertTrue(northId in coord.pendingVisualOverride().holdInActiveIds)

        nowMs += 180L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()
        assertTrue("Optimistic removal must wait for settle window", coord.isBusy())

        nowMs += 20L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        coord.onEnvironmentChanged()
        assertNull((coord.state as PhoneCastSpeakerCoordinator.OpState.Removing).confirmingSinceMs)

        nowMs += 90L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.last().second.invoke()
        assertFalse(coord.isBusy())

        // 3. Early revert inside 750ms settle window (e.g. 505ms drop) never declares success; times out with error!
        val southId = "com.google.android.gms/.cast:south-1"
        val southActive = northActive.copy(id = southId, name = "South Speaker")
        assertTrue(coord.requestAddSpeaker(southId, "South Speaker"))
        nowMs += 196L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + southActive)
        coord.onEnvironmentChanged()
        nowMs += 505L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == southId })
        coord.onEnvironmentChanged()
        assertTrue(coord.isBusy())
        // Deadline expires without South returning -> honest error notice!
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_OP_TIMEOUT_MS
        tasks.first().second.invoke()
        assertFalse(coord.isBusy())
        assertEquals("Couldn't confirm adding South Speaker", gw.notices.last().first)
        assertTrue(gw.notices.last().second)
    }

    @Test
    fun postSettleRollbackDetectsSilentProviderDropWithinSixSeconds() {
        val gw = FakeGateway()
        var nowMs = 1_000L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        val coord = PhoneCastSpeakerCoordinator(
            gateway = gw,
            clockMs = { nowMs },
            scheduleDelayed = { delay, fn ->
                val item = (nowMs + delay) to fn
                tasks.add(item)
                val cancel: () -> Unit = { tasks.remove(item) }
                cancel
            },
            memberSettleMs = PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        )
        val northId = "com.google.android.gms/.cast:north-1"
        val northActive = PhoneCastSpeakerState.ActiveSpeaker(
            id = northId,
            name = "North Speaker",
            kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true,
            volume = 25,
            volumeMax = 50
        )

        assertTrue(coord.requestAddSpeaker(northId, "North Speaker"))
        nowMs += 125L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.last().second.invoke()
        assertFalse(coord.isBusy())
        assertTrue(gw.notices.isEmpty())

        // Short post-settlement bounce (105ms) that recovers MUST NOT post a false rollback error!
        nowMs += 1_000L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()
        assertTrue("Single contradictory snapshot must wait for sustained rollback", gw.notices.isEmpty())
        nowMs += 105L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertTrue("Recovered short bounce must not produce rollback notice", gw.notices.isEmpty())

        // Unknown membership (isIndividualMembershipKnown=false) must NEVER confirm rollback!
        nowMs += 500L
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId },
            isIndividualMembershipKnown = false
        )
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertTrue("Unknown membership must not confirm rollback", gw.notices.isEmpty())

        // Sustained drop on known membership (3.2s after settle, held for 750ms) confirms rollback!
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId },
            isIndividualMembershipKnown = true
        )
        coord.onEnvironmentChanged()
        assertTrue("Rollback must still wait for settle confirmation", gw.notices.isEmpty())
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertEquals("North Speaker disconnected from the speaker group", gw.notices.last().first)
        assertTrue(gw.notices.last().second)

        // Symmetric removal rollback: short rejoin bounce recovers cleanly; sustained rejoin reports error!
        gw.notices.clear()
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        assertTrue(coord.requestRemoveSpeaker(northId, "North Speaker"))
        nowMs += 150L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertFalse(coord.isBusy())

        // 105ms rejoin bounce recovers -> no error
        nowMs += 500L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        coord.onEnvironmentChanged()
        nowMs += 105L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertTrue("Recovered removal bounce must not report error", gw.notices.isEmpty())

        // Sustained rejoin for 750ms -> reports rejoined error
        nowMs += 400L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertEquals("North Speaker rejoined the speaker group", gw.notices.last().first)
        assertTrue(gw.notices.last().second)
    }

    @Test
    fun rapidAddTapsPromoteToQueuedBulkAddWithoutDroppingTaps() {
        val gw = FakeGateway()
        var nowMs = 1_000L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        val coord = PhoneCastSpeakerCoordinator(
            gateway = gw,
            clockMs = { nowMs },
            scheduleDelayed = { delay, fn ->
                val item = (nowMs + delay) to fn
                tasks.add(item)
                val cancel: () -> Unit = { tasks.remove(item) }
                cancel
            },
            memberSettleMs = PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        )
        val northId = "com.google.android.gms/.cast:north-1"
        val southId = "com.google.android.gms/.cast:south-1"

        assertTrue(coord.requestAddSpeaker(northId, "North Speaker"))
        assertTrue(coord.canQueueAddWhileBusy())
        // User taps South 200ms later while North is still settling -> promoted to BulkAdding(2)!
        nowMs += 200L
        assertTrue(coord.requestAddSpeaker(southId, "South Speaker"))
        assertTrue(coord.state is PhoneCastSpeakerCoordinator.OpState.BulkAdding)
        assertTrue(coord.isRouteAdding(northId))
        assertTrue(coord.isRouteAdding(southId))
        assertEquals("South must wait for North to settle before selectRoute", 1, gw.selectedMr2Calls.size)

        // North settles -> South automatically selected next!
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers + PhoneCastSpeakerState.ActiveSpeaker(
                id = northId, name = "North Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                canDeselect = true, volume = 25, volumeMax = 50
            ),
            addableSpeakers = gw.snap.addableSpeakers.filterNot { it.id == northId }
        )
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertEquals(2, gw.selectedMr2Calls.size)
        assertEquals(southId, gw.selectedMr2Calls[1].second)

        // South settles -> Idle cleanly!
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers + PhoneCastSpeakerState.ActiveSpeaker(
                id = southId, name = "South Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                canDeselect = true, volume = 25, volumeMax = 50
            ),
            addableSpeakers = gw.snap.addableSpeakers.filterNot { it.id == southId }
        )
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertFalse(coord.isBusy())
        assertTrue(gw.notices.isEmpty())

        // Even after South settled second, sustained drop of North within 6s still reports North's disconnect!
        nowMs += 1_500L
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId }
        )
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        tasks.toList().filter { it.first <= nowMs }.forEach { task ->
            if (tasks.remove(task)) task.second.invoke()
        }
        assertEquals(listOf("North Speaker disconnected from the speaker group" to true), gw.notices)
    }

    @Test
    fun rollbackDuringLongRunningBulkAddSurvivesWatchExpiryAndPreventsFalseSuccess() {
        val gw = FakeGateway()
        var nowMs = 1_000L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        fun runDue() {
            while (true) {
                val due = tasks.filter { it.first <= nowMs }.minByOrNull { it.first } ?: break
                tasks.remove(due)
                due.second.invoke()
            }
        }
        val coord = PhoneCastSpeakerCoordinator(
            gateway = gw,
            clockMs = { nowMs },
            scheduleDelayed = { delay, fn ->
                val item = (nowMs + delay) to fn
                tasks.add(item)
                val cancel: () -> Unit = { tasks.remove(item) }
                cancel
            },
            memberSettleMs = PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        )
        val northId = "com.google.android.gms/.cast:north-1"
        val southId = "com.google.android.gms/.cast:south-1"
        val northActive = PhoneCastSpeakerState.ActiveSpeaker(
            id = northId, name = "North Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true, volume = 25, volumeMax = 50
        )
        val southActive = northActive.copy(id = southId, name = "South Speaker")

        assertTrue(
            coord.requestBulkAdd(
                listOf(
                    PhoneCastSpeakerCoordinator.TargetItem(northId, "North Speaker"),
                    PhoneCastSpeakerCoordinator.TargetItem(southId, "South Speaker")
                )
            )
        )
        // North settles at t = 1875 (6s watch expires at 7875); South starts at t = 1875 (8s deadline = 9875).
        nowMs += 125L
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers + northActive,
            addableSpeakers = gw.snap.addableSpeakers.filterNot { it.id == northId }
        )
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        runDue()
        assertEquals(1, (coord.state as PhoneCastSpeakerCoordinator.OpState.BulkAdding).completedCount)

        // 3.2s later while South is STILL pending, North drops and stays dropped for 750ms!
        nowMs += 3_200L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        runDue()
        assertEquals(
            "Mid-bulk rollback of North must decrement BulkAdding completedCount",
            0,
            (coord.state as PhoneCastSpeakerCoordinator.OpState.BulkAdding).completedCount
        )

        // Advance past North's original 6s watch expiry (t = 8200 > 7875), THEN South settles!
        nowMs = 8_200L
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers + southActive,
            addableSpeakers = gw.snap.addableSpeakers.filterNot { it.id == southId }
        )
        coord.onEnvironmentChanged()
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        runDue()
        assertFalse(coord.isBusy())
        assertTrue("Bulk completion must preserve North's disconnect as an error", gw.notices.last().second)
        assertTrue(gw.notices.last().first.contains("Added 1 of 2 speakers"))
        assertTrue(gw.notices.last().first.contains("North Speaker disconnected from the speaker group"))
    }

    @Test
    fun settlingAnotherMemberBetweenWatchExpiryAndRollbackConfirmationPreservesPendingRollback() {
        val gw = FakeGateway()
        var nowMs = 0L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        fun runDue() {
            while (true) {
                val due = tasks.filter { it.first <= nowMs }.minByOrNull { it.first } ?: break
                tasks.remove(due)
                due.second.invoke()
            }
        }
        val coord = PhoneCastSpeakerCoordinator(
            gateway = gw,
            clockMs = { nowMs },
            scheduleDelayed = { delay, fn ->
                val item = (nowMs + delay) to fn
                tasks.add(item)
                val cancel: () -> Unit = { tasks.remove(item) }
                cancel
            },
            memberSettleMs = PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        )
        val northId = "com.google.android.gms/.cast:north-1"
        val southId = "com.google.android.gms/.cast:south-1"
        val northActive = PhoneCastSpeakerState.ActiveSpeaker(
            id = northId, name = "North Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true, volume = 25, volumeMax = 50
        )
        val southActive = northActive.copy(id = southId, name = "South Speaker")

        assertTrue(
            coord.requestBulkAdd(
                listOf(
                    PhoneCastSpeakerCoordinator.TargetItem(northId, "North Speaker"),
                    PhoneCastSpeakerCoordinator.TargetItem(southId, "South Speaker")
                )
            )
        )
        // North settles at t = 750ms -> 6s watch expires at t = 6,750ms; South starts at t = 750ms.
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers + northActive,
            addableSpeakers = gw.snap.addableSpeakers.filterNot { it.id == northId }
        )
        coord.onEnvironmentChanged()
        nowMs = 750L
        runDue()
        assertEquals(1, (coord.state as PhoneCastSpeakerCoordinator.OpState.BulkAdding).completedCount)

        // South begins confirming at t = 6,100ms (will settle at t = 6,850ms — AFTER North's 6,750ms expiry!).
        nowMs = 6_100L
        gw.snap = gw.snap.copy(
            activeSpeakers = gw.snap.activeSpeakers + southActive,
            addableSpeakers = gw.snap.addableSpeakers.filterNot { it.id == southId }
        )
        coord.onEnvironmentChanged()

        // North disappears at t = 6,650ms (100ms BEFORE expiry at 6,750ms -> rollback confirms at 7,400ms!).
        nowMs = 6_650L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()

        // South settles at t = 6,850ms (AFTER North's 6,750ms expiry, BEFORE North's 7,400ms rollback confirmation!).
        nowMs = 6_850L
        runDue()
        assertFalse(coord.isBusy())

        // At t = 7,400ms, North's preserved rollback confirmation timer fires and MUST report North's disconnect!
        nowMs = 7_400L
        runDue()
        assertEquals(
            "Settling South after North's expiry must not discard North's pending rollback confirmation",
            listOf("North Speaker disconnected from the speaker group" to true),
            gw.notices
        )
    }

    @Test
    fun deadlineEnforcesFullSettlementPredicateAndBoundedFinalGrace() {
        val gw = FakeGateway()
        var nowMs = 1_000L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        val coord = PhoneCastSpeakerCoordinator(
            gateway = gw,
            clockMs = { nowMs },
            scheduleDelayed = { delay, fn ->
                val item = (nowMs + delay) to fn
                tasks.add(item)
                val cancel: () -> Unit = { tasks.remove(item) }
                cancel
            },
            memberSettleMs = PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        )
        val northId = "com.google.android.gms/.cast:north-1"
        val southId = "com.google.android.gms/.cast:south-1"
        val northActive = PhoneCastSpeakerState.ActiveSpeaker(
            id = northId, name = "North Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true, volume = 25, volumeMax = 50
        )
        val southActive = northActive.copy(id = southId, name = "South Speaker")

        // Case 1: Momentary snapshot at exact 8s deadline with confirmingSinceMs == null MUST NOT declare settled!
        assertTrue(coord.requestAddSpeaker(northId, "North Speaker"))
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_OP_TIMEOUT_MS
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        val timeout1 = tasks.removeAt(0)
        timeout1.second.invoke()
        assertFalse(coord.isBusy())
        assertEquals("Couldn't confirm adding North Speaker", gw.notices.last().first)
        assertTrue(gw.notices.last().second)

        // Case 2: Appears 50ms before deadline (7950ms) -> deadline at 8000ms enters bounded final grace (700ms);
        // bouncing out during final grace fails immediately!
        gw.notices.clear()
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        assertTrue(coord.requestAddSpeaker(northId, "North Speaker"))
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_OP_TIMEOUT_MS - 50L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + northActive)
        coord.onEnvironmentChanged()
        assertNotNull((coord.state as PhoneCastSpeakerCoordinator.OpState.Adding).confirmingSinceMs)

        // Deadline fires 50ms later -> must NOT settle after only 50ms; enters finalSettleGrace!
        nowMs += 50L
        val opDeadline = tasks.minByOrNull { it.first }!!
        tasks.remove(opDeadline)
        opDeadline.second.invoke()
        assertTrue("Must remain busy in bounded final settle grace", coord.isBusy())
        assertTrue((coord.state as PhoneCastSpeakerCoordinator.OpState.Adding).finalSettleGrace)

        // Bounce out during final grace -> immediate failure!
        nowMs += 100L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == northId })
        coord.onEnvironmentChanged()
        assertFalse(coord.isBusy())
        assertEquals("Couldn't confirm adding North Speaker", gw.notices.last().first)

        // Case 3: Appears 50ms before deadline -> stays present for full 750ms -> settles cleanly via grace timer!
        gw.notices.clear()
        tasks.clear()
        assertTrue(coord.requestAddSpeaker(southId, "South Speaker"))
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_OP_TIMEOUT_MS - 50L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + southActive)
        coord.onEnvironmentChanged()
        nowMs += 50L
        val opDeadline3 = tasks.minByOrNull { it.first }!!
        tasks.remove(opDeadline3)
        opDeadline3.second.invoke()
        assertTrue((coord.state as PhoneCastSpeakerCoordinator.OpState.Adding).finalSettleGrace)

        nowMs += 700L // full 50 + 700 = 750ms continuous presence
        val graceDeadline = tasks.minByOrNull { it.first }!!
        tasks.remove(graceDeadline)
        graceDeadline.second.invoke()
        assertFalse("Full 750ms across deadline must settle cleanly via grace timer", coord.isBusy())
        assertTrue(gw.notices.isEmpty())

        // Case 4: Reverse timer order — onEnvironmentChanged settles at exact 750ms BEFORE grace timer fires;
        // stale grace timer firing afterward must be a clean no-op!
        gw.notices.clear()
        tasks.clear()
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers.filterNot { it.id == southId })
        assertTrue(coord.requestAddSpeaker(southId, "South Speaker"))
        nowMs += PhoneCastSpeakerCoordinator.MEMBER_OP_TIMEOUT_MS - 50L
        gw.snap = gw.snap.copy(activeSpeakers = gw.snap.activeSpeakers + southActive)
        coord.onEnvironmentChanged()
        nowMs += 50L
        val opDeadline4 = tasks.minByOrNull { it.first }!!
        tasks.remove(opDeadline4)
        opDeadline4.second.invoke()
        assertTrue((coord.state as PhoneCastSpeakerCoordinator.OpState.Adding).finalSettleGrace)

        nowMs += 700L
        val savedGraceTimer = tasks.minByOrNull { it.first }!!
        coord.onEnvironmentChanged()
        assertFalse("Environment update at full 750ms must settle cleanly before grace timer", coord.isBusy())
        assertTrue(gw.notices.isEmpty())
        // Stale grace timer firing afterwards must not emit an error or alter state.
        savedGraceTimer.second.invoke()
        assertFalse(coord.isBusy())
        assertTrue(gw.notices.isEmpty())
    }
}
