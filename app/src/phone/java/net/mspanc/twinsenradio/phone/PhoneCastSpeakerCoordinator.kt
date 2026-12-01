package net.mspanc.twinsenradio.phone

import androidx.media3.common.Player

/**
 * Application-scoped coordinator for asynchronous Cast speaker operations:
 * single Add/Remove confirmation, sequential Add All queue with honest cancellation,
 * capability-gated host migration (including 3+ survivor restoration), Switch tracking,
 * and two-phase local handoff (confirmed Cast session end -> confirmed local playback).
 *
 * Holds zero Dialog or Activity references; survives dialog dismissal/reopen.
 */
internal class PhoneCastSpeakerCoordinator(
    private val gateway: Gateway,
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val scheduleDelayed: (Long, () -> Unit) -> () -> Unit
) {
    data class TargetItem(
        val routeId: String,
        val name: String,
        val aliases: Set<String> = emptySet()
    )

    data class EnvironmentSnapshot(
        val owned: Boolean,
        val sessionToken: Int,
        val deviceId: String?,
        val isRemotePlaying: Boolean,
        val controllerId: String?,
        val activeSpeakers: List<PhoneCastSpeakerState.ActiveSpeaker>,
        val addableSpeakers: List<PhoneCastSpeakerState.AvailableSpeaker>,
        val isMigrationTargetSession: Boolean,
        val isIndividualMembershipKnown: Boolean = false,
        val rawCastSessionToken: Int = if (owned) sessionToken else 0,
        val endedCastSessionTokens: Set<Int> = emptySet(),
        val plannedMigrationActive: Boolean = true
    )

    enum class MigrationPhase {
        REQUESTING_TRANSFER,
        VERIFYING_DESTINATION,
        READDING_SURVIVORS
    }

    enum class LocalHandoffPhase {
        ENDING_CAST,
        STARTING_LOCAL
    }

    sealed class OpState {
        object Idle : OpState()

        data class Adding(
            val routeId: String,
            val name: String,
            val sessionToken: Int,
            val controllerId: String,
            val deadlineMs: Long
        ) : OpState()

        data class Removing(
            val routeId: String,
            val name: String,
            val sessionToken: Int,
            val controllerId: String,
            val deadlineMs: Long
        ) : OpState()

        data class Switching(
            val routeId: String,
            val name: String,
            val sourceSessionToken: Int,
            val targetAliases: Set<String>,
            val expectedPlaying: Boolean,
            val deadlineMs: Long
        ) : OpState()

        data class Migrating(
            val removedRouteId: String,
            val removedName: String,
            val sourceSessionToken: Int,
            val targetRouteId: String,
            val targetName: String,
            val targetAliases: Set<String>,
            val expectedPlaying: Boolean,
            val phase: MigrationPhase,
            val remainingSurvivors: List<TargetItem>,
            val totalSurvivors: Int,
            val reconnectedSurvivors: Int,
            val inFlightSurvivor: TargetItem?,
            val deadlineMs: Long
        ) : OpState()

        data class BulkAdding(
            val sessionToken: Int,
            val remainingQueue: List<TargetItem>,
            val completedCount: Int,
            val totalCount: Int,
            val inFlight: TargetItem?,
            val cancelledRemaining: Boolean,
            val deadlineMs: Long
        ) : OpState()

        data class LocalHandoff(
            val sourceSessionToken: Int,
            val targetStationId: String,
            val targetStationName: String,
            val phase: LocalHandoffPhase,
            val deadlineMs: Long
        ) : OpState()
    }

    data class StatusNotice(
        val message: String,
        val isError: Boolean,
        val expiresAtMs: Long
    )

    interface Gateway {
        fun readSnapshot(): EnvironmentSnapshot
        fun selectMr2Route(controllerId: String, routeId: String): Boolean
        fun deselectMr2Route(controllerId: String, routeId: String): Boolean
        fun preparePlannedMigration(targetAliases: Set<String>, targetName: String, deadlineMs: Long): Boolean
        fun cancelPlannedMigration()
        fun selectAxRoute(routeId: String): Boolean
        fun endCastForLocalHandoff(): Boolean
        fun startLocalPlayback(stationId: String): Boolean
        fun setActiveDiscoveryEnabled(enabled: Boolean)
        fun onStateChanged()
        fun onUserNotice(message: String, isError: Boolean)
    }

    var state: OpState = OpState.Idle
        private set

    var notice: StatusNotice? = null
        private set

    private var cancelOpTimer: (() -> Unit)? = null
    private var cancelNoticeTimer: (() -> Unit)? = null
    private var opToken = 0

    fun activeNotice(): StatusNotice? {
        val current = notice ?: return null
        if (clockMs() >= current.expiresAtMs) {
            notice = null
            return null
        }
        return current
    }

    fun isRouteAdding(routeId: String): Boolean = when (val op = state) {
        is OpState.Adding -> sameRoute(op.routeId, routeId)
        is OpState.BulkAdding -> op.inFlight?.let { sameRoute(it.routeId, routeId) } == true
        else -> false
    }

    fun isRouteRemoving(routeId: String): Boolean = when (val op = state) {
        is OpState.Removing -> sameRoute(op.routeId, routeId)
        else -> false
    }

    fun isRouteMigrating(routeId: String): Boolean = when (val op = state) {
        is OpState.Migrating -> sameRoute(op.removedRouteId, routeId)
        else -> false
    }

    fun isRouteSwitching(routeId: String): Boolean = when (val op = state) {
        is OpState.Switching -> sameRoute(op.routeId, routeId)
        else -> false
    }

    fun isBusy(): Boolean = state !is OpState.Idle

    fun requestAddSpeaker(routeId: String, name: String): Boolean {
        if (state !is OpState.Idle) return false
        val snap = gateway.readSnapshot()
        val ctrlId = snap.controllerId
        if (!snap.owned || ctrlId == null) return false
        if (snap.addableSpeakers.none { sameRoute(it.id, routeId) }) return false
        clearNotice()
        if (!gateway.selectMr2Route(ctrlId, routeId)) {
            postNotice("Couldn't add $name", isError = true)
            return false
        }
        val deadline = clockMs() + MEMBER_OP_TIMEOUT_MS
        setState(OpState.Adding(routeId, name, snap.sessionToken, ctrlId, deadline), MEMBER_OP_TIMEOUT_MS)
        return true
    }

    fun requestRemoveSpeaker(routeId: String, name: String): Boolean {
        if (state !is OpState.Idle) return false
        val snap = gateway.readSnapshot()
        val ctrlId = snap.controllerId
        if (!snap.owned || ctrlId == null) return false
        val active = snap.activeSpeakers.firstOrNull { sameRoute(it.id, routeId) } ?: return false
        if (!active.canDeselect) return false
        clearNotice()
        if (!gateway.deselectMr2Route(ctrlId, routeId)) {
            postNotice("Couldn't remove $name", isError = true)
            return false
        }
        val deadline = clockMs() + MEMBER_OP_TIMEOUT_MS
        setState(OpState.Removing(routeId, name, snap.sessionToken, ctrlId, deadline), MEMBER_OP_TIMEOUT_MS)
        return true
    }

    fun requestBulkAdd(targets: List<TargetItem>): Boolean {
        if (state !is OpState.Idle || targets.isEmpty()) return false
        val snap = gateway.readSnapshot()
        if (!snap.owned || snap.controllerId == null) return false
        val valid = targets.filter { target ->
            snap.addableSpeakers.any { sameRoute(it.id, target.routeId) }
        }
        if (valid.isEmpty()) return false
        clearNotice()
        val initial = OpState.BulkAdding(
            sessionToken = snap.sessionToken,
            remainingQueue = valid,
            completedCount = 0,
            totalCount = valid.size,
            inFlight = null,
            cancelledRemaining = false,
            deadlineMs = clockMs() + MEMBER_OP_TIMEOUT_MS
        )
        state = initial
        gateway.setActiveDiscoveryEnabled(true)
        advanceBulkAdd(initial, snap)
        return true
    }

    /** Cancels remaining unissued additions while continuing to observe the in-flight request honestly. */
    fun cancelBulkAddRemaining() {
        val op = state as? OpState.BulkAdding ?: return
        if (op.cancelledRemaining) return
        val updated = op.copy(remainingQueue = emptyList(), cancelledRemaining = true)
        if (updated.inFlight == null) {
            finishOp(
                message = "Added ${updated.completedCount} of ${updated.totalCount} speakers",
                isError = updated.completedCount < updated.totalCount
            )
            return
        }
        state = updated
        gateway.onStateChanged()
    }

    fun requestSwitchDestination(routeId: String, name: String, targetAliases: Set<String>): Boolean {
        if (state is OpState.Migrating || state is OpState.Switching) return false
        if (state !is OpState.Idle) interruptForSupersedingAction()
        val snap = gateway.readSnapshot()
        if (!snap.owned) return false
        clearNotice()
        val aliases = PhoneCastSpeakerState.normalizedAliases(routeId, targetAliases)
        if (!gateway.preparePlannedMigration(aliases, name, TRANSFER_TIMEOUT_MS)) {
            postNotice("Couldn't switch playback to $name", isError = true)
            return false
        }
        if (!gateway.selectAxRoute(routeId)) {
            gateway.cancelPlannedMigration()
            postNotice("Couldn't switch playback to $name", isError = true)
            return false
        }
        val deadline = clockMs() + TRANSFER_TIMEOUT_MS
        setState(
            OpState.Switching(
                routeId = routeId,
                name = name,
                sourceSessionToken = snap.sessionToken,
                targetAliases = aliases,
                expectedPlaying = snap.isRemotePlaying,
                deadlineMs = deadline
            ),
            TRANSFER_TIMEOUT_MS
        )
        return true
    }

    fun requestMigrateOffSpeaker(speaker: PhoneCastSpeakerState.ActiveSpeaker): Boolean {
        if (state !is OpState.Idle) return false
        val targetRouteId = speaker.migrationTargetRouteId ?: return false
        val targetName = speaker.migrationTargetName ?: return false
        val snap = gateway.readSnapshot()
        if (!snap.owned) return false
        clearNotice()
        val survivors = speaker.migrationSurvivorIds.mapNotNull { survivorId ->
            snap.activeSpeakers.firstOrNull { sameRoute(it.id, survivorId) }?.let { active ->
                TargetItem(active.id, active.name, active.aliases)
            }
        }
        val aliases = PhoneCastSpeakerState.normalizedAliases(targetRouteId, speaker.migrationTargetAliases)
        if (!gateway.preparePlannedMigration(aliases, targetName, TRANSFER_TIMEOUT_MS)) {
            postNotice("Couldn't move playback to $targetName", isError = true)
            return false
        }
        val requesting = OpState.Migrating(
            removedRouteId = speaker.id,
            removedName = speaker.name,
            sourceSessionToken = snap.sessionToken,
            targetRouteId = targetRouteId,
            targetName = targetName,
            targetAliases = aliases,
            expectedPlaying = snap.isRemotePlaying,
            phase = MigrationPhase.REQUESTING_TRANSFER,
            remainingSurvivors = survivors,
            totalSurvivors = survivors.size,
            reconnectedSurvivors = 0,
            inFlightSurvivor = null,
            deadlineMs = clockMs() + TRANSFER_TIMEOUT_MS
        )
        state = requesting
        gateway.setActiveDiscoveryEnabled(true)
        if (!gateway.selectAxRoute(targetRouteId)) {
            gateway.cancelPlannedMigration()
            finishOp("Couldn't move playback to $targetName", isError = true)
            return false
        }
        val verifying = requesting.copy(phase = MigrationPhase.VERIFYING_DESTINATION)
        setState(verifying, TRANSFER_TIMEOUT_MS)
        return true
    }

    /**
     * Two-phase local handoff:
     * 1) ENDING_CAST: end the owned Cast session and wait for actual source-session lifecycle termination.
     * 2) STARTING_LOCAL: only after Cast ends (with no active replacement Cast session), start local
     *    playback and wait for actual playback (isPlaying or playWhenReady && STATE_READY).
     */
    fun requestLocalHandoff(stationId: String, stationName: String): Boolean {
        if (stationId.isBlank()) return false
        if (state !is OpState.Idle) interruptForSupersedingAction()
        val snap = gateway.readSnapshot()
        if (!snap.owned) return false
        val sourceToken = if (snap.rawCastSessionToken != 0) snap.rawCastSessionToken else snap.sessionToken
        if (sourceToken == 0) return false
        clearNotice()
        val ending = OpState.LocalHandoff(
            sourceSessionToken = sourceToken,
            targetStationId = stationId,
            targetStationName = stationName,
            phase = LocalHandoffPhase.ENDING_CAST,
            deadlineMs = clockMs() + CAST_END_HANDOFF_TIMEOUT_MS
        )
        setState(ending, CAST_END_HANDOFF_TIMEOUT_MS)
        val endedCallOk = runCatching { gateway.endCastForLocalHandoff() }.getOrDefault(false)
        if (!endedCallOk) {
            finishOp("Couldn't stop Cast session", isError = true)
            return false
        }
        // Re-check immediately in case Cast session ended synchronously during endCurrentSession.
        onEnvironmentChanged()
        return true
    }

    fun onLocalHandoffPlaybackUpdate(
        isActuallyPlaying: Boolean,
        playbackState: Int,
        playWhenReady: Boolean,
        hasError: Boolean,
        currentStationId: String?
    ) {
        val op = state as? OpState.LocalHandoff ?: return
        if (op.phase != LocalHandoffPhase.STARTING_LOCAL) return
        if (hasError) {
            finishOp("Couldn't resume playback on this device", isError = true)
            return
        }
        // Require actual confirmed playback (NOT STATE_BUFFERING!) so buffering->error is never missed.
        val confirmedPlaying = currentStationId == op.targetStationId &&
            (isActuallyPlaying || (playWhenReady && playbackState == Player.STATE_READY))
        if (confirmedPlaying) {
            finishOp(message = null, isError = false)
        }
    }

    fun interruptForSupersedingAction() {
        val current = state
        if (current is OpState.Migrating || current is OpState.Switching) {
            gateway.cancelPlannedMigration()
        }
        if (current !is OpState.Idle) {
            cancelOpTimer?.invoke()
            cancelOpTimer = null
            opToken += 1
            state = OpState.Idle
            gateway.setActiveDiscoveryEnabled(false)
            gateway.onStateChanged()
        }
    }

    fun onEnvironmentChanged() {
        val current = state
        if (current is OpState.Idle) return
        val snap = gateway.readSnapshot()
        when (current) {
            is OpState.Adding -> handleAddingUpdate(current, snap)
            is OpState.Removing -> handleRemovingUpdate(current, snap)
            is OpState.BulkAdding -> handleBulkAddingUpdate(current, snap)
            is OpState.Switching -> handleSwitchingUpdate(current, snap)
            is OpState.Migrating -> handleMigratingUpdate(current, snap)
            is OpState.LocalHandoff -> handleLocalHandoffEnvUpdate(current, snap)
            is OpState.Idle -> Unit
        }
    }

    private fun handleLocalHandoffEnvUpdate(op: OpState.LocalHandoff, snap: EnvironmentSnapshot) {
        if (op.phase != LocalHandoffPhase.ENDING_CAST) return
        if (snap.rawCastSessionToken != 0 && snap.rawCastSessionToken != op.sourceSessionToken) {
            // An unexpected replacement Cast session appeared while waiting for the source session to end.
            finishOp("Couldn't stop Cast session", isError = true)
            return
        }
        if (snap.rawCastSessionToken == op.sourceSessionToken) {
            // Source Cast session is still connected (even if media status/ownership temporarily flickered).
            return
        }
        if (op.sourceSessionToken !in snap.endedCastSessionTokens) {
            // No source-session termination lifecycle callback observed yet.
            return
        }
        val starting = op.copy(
            phase = LocalHandoffPhase.STARTING_LOCAL,
            deadlineMs = clockMs() + HANDOFF_TIMEOUT_MS
        )
        setState(starting, HANDOFF_TIMEOUT_MS)
        val started = runCatching { gateway.startLocalPlayback(op.targetStationId) }.getOrDefault(false)
        if (!started) {
            finishOp("Couldn't resume playback on this device", isError = true)
        }
    }

    private fun handleAddingUpdate(op: OpState.Adding, snap: EnvironmentSnapshot) {
        if (!snap.owned || snap.sessionToken != op.sessionToken) {
            finishOp("Couldn't confirm adding ${op.name}", isError = true)
            return
        }
        if (snap.activeSpeakers.any { sameRoute(it.id, op.routeId) }) {
            finishOp(message = null, isError = false)
        }
    }

    private fun handleRemovingUpdate(op: OpState.Removing, snap: EnvironmentSnapshot) {
        if (!snap.owned || snap.sessionToken != op.sessionToken) {
            finishOp("Couldn't confirm removing ${op.name}", isError = true)
            return
        }
        if (snap.isIndividualMembershipKnown && snap.activeSpeakers.none { sameRoute(it.id, op.routeId) }) {
            finishOp(message = null, isError = false)
        }
    }

    private fun handleBulkAddingUpdate(op: OpState.BulkAdding, snap: EnvironmentSnapshot) {
        if (!snap.owned || snap.sessionToken != op.sessionToken) {
            finishOp("Added ${op.completedCount} of ${op.totalCount} speakers", isError = true)
            return
        }
        val inFlight = op.inFlight
        if (inFlight != null) {
            if (snap.activeSpeakers.any { sameRoute(it.id, inFlight.routeId) }) {
                val updated = op.copy(completedCount = op.completedCount + 1, inFlight = null)
                if (updated.cancelledRemaining || updated.remainingQueue.isEmpty()) {
                    val partial = updated.completedCount < updated.totalCount
                    finishOp(
                        message = if (partial || updated.cancelledRemaining) {
                            "Added ${updated.completedCount} of ${updated.totalCount} speakers"
                        } else null,
                        isError = partial && !updated.cancelledRemaining
                    )
                } else {
                    advanceBulkAdd(updated, snap)
                }
            }
            return
        }
        advanceBulkAdd(op, snap)
    }

    private fun advanceBulkAdd(op: OpState.BulkAdding, snap: EnvironmentSnapshot) {
        if (op.cancelledRemaining) {
            finishOp("Added ${op.completedCount} of ${op.totalCount} speakers", isError = false)
            return
        }
        val ctrlId = snap.controllerId
        if (!snap.owned || ctrlId == null) {
            finishOp("Added ${op.completedCount} of ${op.totalCount} speakers", isError = true)
            return
        }
        val queue = ArrayDeque(op.remainingQueue)
        var completed = op.completedCount
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (snap.activeSpeakers.any { sameRoute(it.id, next.routeId) }) {
                completed += 1
                continue
            }
            if (snap.addableSpeakers.none { sameRoute(it.id, next.routeId) }) {
                continue
            }
            if (gateway.selectMr2Route(ctrlId, next.routeId)) {
                val nextState = op.copy(
                    remainingQueue = queue.toList(),
                    completedCount = completed,
                    inFlight = next,
                    deadlineMs = clockMs() + MEMBER_OP_TIMEOUT_MS
                )
                setState(nextState, MEMBER_OP_TIMEOUT_MS)
                return
            }
        }
        val partial = completed < op.totalCount
        finishOp(
            message = if (partial) "Added $completed of ${op.totalCount} speakers" else null,
            isError = partial
        )
    }

    private fun handleSwitchingUpdate(op: OpState.Switching, snap: EnvironmentSnapshot) {
        if (!snap.isMigrationTargetSession && !snap.plannedMigrationActive) {
            finishOp("Couldn't switch playback to ${op.name}", isError = true)
            return
        }
        if (!snap.owned) return
        // Reject unrelated owned session if it replaced the source without matching destination.
        if (snap.sessionToken != op.sourceSessionToken && !snap.isMigrationTargetSession &&
            !matchesTargetDestination(snap, op.targetAliases)
        ) {
            gateway.cancelPlannedMigration()
            finishOp("Couldn't switch playback to ${op.name}", isError = true)
            return
        }
        // Keep matching destination pending until controller confirms status + play/pause state.
        if (snap.isMigrationTargetSession &&
            snap.isRemotePlaying == op.expectedPlaying &&
            matchesTargetDestination(snap, op.targetAliases)
        ) {
            finishOp(message = null, isError = false)
        }
    }

    private fun handleMigratingUpdate(op: OpState.Migrating, snap: EnvironmentSnapshot) {
        when (op.phase) {
            MigrationPhase.REQUESTING_TRANSFER -> Unit
            MigrationPhase.VERIFYING_DESTINATION -> {
                if (!snap.isMigrationTargetSession && !snap.plannedMigrationActive) {
                    finishOp("Couldn't move playback to ${op.targetName}", isError = true)
                    return
                }
                if (!snap.owned) return
                // Reject unrelated owned session if it replaced the source without matching destination.
                if (snap.sessionToken != op.sourceSessionToken && !snap.isMigrationTargetSession &&
                    !matchesTargetDestination(snap, op.targetAliases)
                ) {
                    gateway.cancelPlannedMigration()
                    finishOp("Couldn't move playback to ${op.targetName}", isError = true)
                    return
                }
                val destinationConfirmed = snap.isMigrationTargetSession &&
                    snap.isRemotePlaying == op.expectedPlaying &&
                    matchesTargetDestination(snap, op.targetAliases)
                if (!destinationConfirmed) return

                // Unknown/aggregate/empty membership MUST remain pending rather than falsely proving
                // the removed speaker is absent!
                if (!snap.isIndividualMembershipKnown || snap.activeSpeakers.isEmpty()) return
                val removedAbsent = snap.activeSpeakers.none {
                    sameRoute(it.id, op.removedRouteId) ||
                        PhoneCastSpeakerState.routeMatchesAliases(it.id, it.aliases, setOf(op.removedRouteId))
                }
                if (!removedAbsent) return

                // Reconcile actual surviving members: skip any already present!
                val alreadyPresent = op.remainingSurvivors.count { survivor ->
                    snap.activeSpeakers.any { active ->
                        sameRoute(active.id, survivor.routeId) ||
                            PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, survivor.aliases)
                    }
                }
                val missing = op.remainingSurvivors.filter { survivor ->
                    snap.activeSpeakers.none { active ->
                        sameRoute(active.id, survivor.routeId) ||
                            PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, survivor.aliases)
                    }
                }
                if (missing.isEmpty()) {
                    finishOp(message = null, isError = false)
                    return
                }
                val readdState = op.copy(
                    sourceSessionToken = snap.sessionToken,
                    phase = MigrationPhase.READDING_SURVIVORS,
                    remainingSurvivors = missing,
                    reconnectedSurvivors = op.reconnectedSurvivors + alreadyPresent,
                    inFlightSurvivor = null,
                    deadlineMs = clockMs() + SURVIVOR_READY_TIMEOUT_MS
                )
                advanceSurvivorReadd(readdState, snap)
            }
            MigrationPhase.READDING_SURVIVORS -> {
                if (!snap.owned || snap.sessionToken != op.sourceSessionToken) {
                    finishOp(
                        "Moved playback to ${op.targetName} (${op.reconnectedSurvivors} of ${op.totalSurvivors} other speakers reconnected)",
                        isError = true
                    )
                    return
                }
                val inFlight = op.inFlightSurvivor
                if (inFlight != null) {
                    val confirmed = snap.isIndividualMembershipKnown && snap.activeSpeakers.any { active ->
                        sameRoute(active.id, inFlight.routeId) ||
                            PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, inFlight.aliases)
                    }
                    if (confirmed) {
                        val nextOp = op.copy(
                            reconnectedSurvivors = op.reconnectedSurvivors + 1,
                            inFlightSurvivor = null
                        )
                        advanceSurvivorReadd(nextOp, snap)
                    }
                    return
                }
                advanceSurvivorReadd(op, snap)
            }
        }
    }

    private fun advanceSurvivorReadd(op: OpState.Migrating, snap: EnvironmentSnapshot) {
        val queue = ArrayDeque(op.remainingSurvivors)
        var reconnected = op.reconnectedSurvivors
        while (queue.isNotEmpty()) {
            val next = queue.first()
            val alreadyIn = snap.isIndividualMembershipKnown && snap.activeSpeakers.any { active ->
                sameRoute(active.id, next.routeId) ||
                    PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, next.aliases)
            }
            if (alreadyIn) {
                queue.removeFirst()
                reconnected += 1
                continue
            }
            val ctrlId = snap.controllerId
            val addable = snap.addableSpeakers.firstOrNull { cand ->
                sameRoute(cand.id, next.routeId) ||
                    PhoneCastSpeakerState.routeMatchesAliases(cand.id, cand.aliases, next.aliases)
            }
            if (ctrlId == null || addable == null) {
                // Wait for MR2 controller/selectableRoutes to appear until survivor-ready deadline.
                val waiting = op.copy(
                    remainingSurvivors = queue.toList(),
                    reconnectedSurvivors = reconnected,
                    inFlightSurvivor = null
                )
                if (state != waiting) {
                    val remainingMs = (waiting.deadlineMs - clockMs()).coerceAtLeast(1L)
                    setState(waiting, remainingMs)
                }
                return
            }
            queue.removeFirst()
            if (gateway.selectMr2Route(ctrlId, addable.id)) {
                val issued = op.copy(
                    remainingSurvivors = queue.toList(),
                    reconnectedSurvivors = reconnected,
                    inFlightSurvivor = next.copy(routeId = addable.id),
                    deadlineMs = clockMs() + MEMBER_OP_TIMEOUT_MS
                )
                setState(issued, MEMBER_OP_TIMEOUT_MS)
                return
            }
        }
        val partial = reconnected < op.totalSurvivors
        finishOp(
            message = if (partial) {
                "Moved playback to ${op.targetName} ($reconnected of ${op.totalSurvivors} other speakers reconnected)"
            } else null,
            isError = partial
        )
    }

    private fun handleTimeout(expectedToken: Int) {
        if (opToken != expectedToken) return
        val current = state
        val snap = gateway.readSnapshot()
        when (current) {
            is OpState.Adding -> {
                if (snap.owned && snap.activeSpeakers.any { sameRoute(it.id, current.routeId) }) {
                    finishOp(null, isError = false)
                } else {
                    finishOp("Couldn't confirm adding ${current.name}", isError = true)
                }
            }
            is OpState.Removing -> {
                if (snap.owned && snap.isIndividualMembershipKnown &&
                    snap.activeSpeakers.none { sameRoute(it.id, current.routeId) }
                ) {
                    finishOp(null, isError = false)
                } else {
                    finishOp("Couldn't confirm removing ${current.name}", isError = true)
                }
            }
            is OpState.BulkAdding -> {
                val completed = if (current.inFlight != null && snap.owned &&
                    snap.activeSpeakers.any { sameRoute(it.id, current.inFlight.routeId) }
                ) current.completedCount + 1 else current.completedCount
                val updated = current.copy(completedCount = completed, inFlight = null)
                if (!updated.cancelledRemaining && updated.remainingQueue.isNotEmpty() &&
                    snap.owned && snap.sessionToken == updated.sessionToken
                ) {
                    advanceBulkAdd(updated, snap)
                } else {
                    val partial = completed < updated.totalCount
                    finishOp(
                        message = "Added $completed of ${updated.totalCount} speakers",
                        isError = partial && !updated.cancelledRemaining
                    )
                }
            }
            is OpState.Switching -> {
                if (snap.owned && snap.isMigrationTargetSession &&
                    snap.isRemotePlaying == current.expectedPlaying &&
                    matchesTargetDestination(snap, current.targetAliases)
                ) {
                    finishOp(null, isError = false)
                } else {
                    gateway.cancelPlannedMigration()
                    finishOp("Couldn't switch playback to ${current.name}", isError = true)
                }
            }
            is OpState.Migrating -> {
                if (current.phase != MigrationPhase.READDING_SURVIVORS) {
                    gateway.cancelPlannedMigration()
                    finishOp("Couldn't move playback to ${current.targetName}", isError = true)
                } else {
                    val reconnected = if (current.inFlightSurvivor != null && snap.owned &&
                        snap.isIndividualMembershipKnown &&
                        snap.activeSpeakers.any { active ->
                            sameRoute(active.id, current.inFlightSurvivor.routeId) ||
                                PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, current.inFlightSurvivor.aliases)
                        }
                    ) current.reconnectedSurvivors + 1 else current.reconnectedSurvivors
                    val updated = current.copy(reconnectedSurvivors = reconnected, inFlightSurvivor = null)
                    if (updated.inFlightSurvivor == null && updated.remainingSurvivors.isNotEmpty() &&
                        current.inFlightSurvivor != null && snap.owned &&
                        snap.sessionToken == updated.sourceSessionToken
                    ) {
                        advanceSurvivorReadd(updated.copy(deadlineMs = clockMs() + SURVIVOR_READY_TIMEOUT_MS), snap)
                    } else {
                        finishOp(
                            "Moved playback to ${current.targetName} ($reconnected of ${current.totalSurvivors} other speakers reconnected)",
                            isError = reconnected < current.totalSurvivors
                        )
                    }
                }
            }
            is OpState.LocalHandoff -> {
                val msg = if (current.phase == LocalHandoffPhase.ENDING_CAST) {
                    "Couldn't stop Cast session"
                } else {
                    "Couldn't resume playback on this device"
                }
                finishOp(msg, isError = true)
            }
            is OpState.Idle -> Unit
        }
    }

    private fun setState(newState: OpState, timeoutMs: Long) {
        cancelOpTimer?.invoke()
        val token = ++opToken
        state = newState
        gateway.setActiveDiscoveryEnabled(newState !is OpState.Idle)
        cancelOpTimer = scheduleDelayed(timeoutMs) { handleTimeout(token) }
        gateway.onStateChanged()
    }

    private fun finishOp(message: String?, isError: Boolean) {
        cancelOpTimer?.invoke()
        cancelOpTimer = null
        opToken += 1
        state = OpState.Idle
        gateway.setActiveDiscoveryEnabled(false)
        if (!message.isNullOrBlank()) {
            postNotice(message, isError)
        } else {
            gateway.onStateChanged()
        }
    }

    private fun postNotice(message: String, isError: Boolean) {
        cancelNoticeTimer?.invoke()
        val expires = clockMs() + NOTICE_TTL_MS
        notice = StatusNotice(message, isError, expires)
        cancelNoticeTimer = scheduleDelayed(NOTICE_TTL_MS) {
            if (notice?.expiresAtMs == expires) {
                notice = null
                gateway.onStateChanged()
            }
        }
        gateway.onUserNotice(message, isError)
        gateway.onStateChanged()
    }

    private fun clearNotice() {
        cancelNoticeTimer?.invoke()
        cancelNoticeTimer = null
        notice = null
    }

    private fun matchesTargetDestination(snap: EnvironmentSnapshot, targetAliases: Set<String>): Boolean {
        val devId = snap.deviceId?.takeIf { it.isNotBlank() }
        if (devId != null && PhoneCastSpeakerState.routeMatchesAliases(devId, setOf(devId), targetAliases)) {
            return true
        }
        return snap.activeSpeakers.any { active ->
            PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, targetAliases)
        }
    }

    private fun sameRoute(a: String, b: String): Boolean =
        a == b || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(a) &&
            PhoneCastSpeakerState.isVerifiedGmsCastRouteId(b) &&
            PhoneCastSpeakerState.canonicalKey(a) == PhoneCastSpeakerState.canonicalKey(b))

    companion object {
        const val MEMBER_OP_TIMEOUT_MS = 8_000L
        const val TRANSFER_TIMEOUT_MS = 15_000L
        const val SURVIVOR_READY_TIMEOUT_MS = 10_000L
        const val CAST_END_HANDOFF_TIMEOUT_MS = 5_000L
        const val HANDOFF_TIMEOUT_MS = 8_000L
        const val NOTICE_TTL_MS = 4_500L
    }
}
