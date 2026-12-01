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
    private val scheduleDelayed: (Long, () -> Unit) -> () -> Unit,
    private val memberSettleMs: Long = MEMBER_SETTLE_MS
) {
    data class TargetItem(
        val routeId: String,
        val name: String,
        val aliases: Set<String> = emptySet()
    )

    /**
     * Tells the dialog which in-flight add/remove routes should remain visually anchored in their
     * pre-settled section while MR2 finishes bouncing/settling.
     */
    data class PendingVisualOverride(
        val holdInAvailableIds: Set<String> = emptySet(),
        val holdInActiveIds: Set<String> = emptySet()
    )

    private data class RecentMemberChange(
        val routeId: String,
        val name: String,
        val added: Boolean,
        val sessionToken: Int,
        val settledAtMs: Long,
        val expiresAtMs: Long,
        val pendingContradictionSinceMs: Long? = null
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
            val deadlineMs: Long,
            val confirmingSinceMs: Long? = null,
            val startedAtMs: Long = 0L,
            val finalSettleGrace: Boolean = false
        ) : OpState()

        data class Removing(
            val routeId: String,
            val name: String,
            val sessionToken: Int,
            val controllerId: String,
            val deadlineMs: Long,
            val confirmingSinceMs: Long? = null,
            val startedAtMs: Long = 0L,
            val finalSettleGrace: Boolean = false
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
            val deadlineMs: Long,
            val inFlightConfirmingSinceMs: Long? = null,
            val startedAtMs: Long = 0L,
            val inFlightFinalSettleGrace: Boolean = false,
            val completedRouteIds: Set<String> = emptySet()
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
    private var cancelSettleTimer: (() -> Unit)? = null
    private var cancelRollbackTimer: (() -> Unit)? = null
    private var cancelNoticeTimer: (() -> Unit)? = null
    private val recentSettledChanges = mutableListOf<RecentMemberChange>()
    private val deferredRollbackNotices = mutableListOf<String>()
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
        is OpState.BulkAdding -> op.inFlight?.let { sameRoute(it.routeId, routeId) } == true ||
            op.remainingQueue.any { sameRoute(it.routeId, routeId) }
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

    fun canQueueAddWhileBusy(): Boolean = when (val op = state) {
        is OpState.Adding -> true
        is OpState.BulkAdding -> !op.cancelledRemaining
        else -> false
    }

    fun pendingVisualOverride(): PendingVisualOverride = when (val op = state) {
        is OpState.Adding -> PendingVisualOverride(holdInAvailableIds = setOf(op.routeId))
        is OpState.BulkAdding -> PendingVisualOverride(
            holdInAvailableIds = buildSet {
                op.inFlight?.let { add(it.routeId) }
                op.remainingQueue.forEach { add(it.routeId) }
            }
        )
        is OpState.Removing -> PendingVisualOverride(holdInActiveIds = setOf(op.routeId))
        else -> PendingVisualOverride()
    }

    fun statusSummaryForLog(): String = when (val op = state) {
        is OpState.Idle -> "idle"
        is OpState.Adding -> "Adding(${if (op.confirmingSinceMs != null) "confirming" else "pending"})"
        is OpState.Removing -> "Removing(${if (op.confirmingSinceMs != null) "confirming" else "pending"})"
        is OpState.BulkAdding -> "BulkAdding(${op.completedCount}/${op.totalCount})"
        is OpState.Switching -> "Switching"
        is OpState.Migrating -> "Migrating(${op.phase.name})"
        is OpState.LocalHandoff -> "LocalHandoff(${op.phase.name})"
    }

    fun requestAddSpeaker(routeId: String, name: String): Boolean {
        val snap = gateway.readSnapshot()
        val ctrlId = snap.controllerId
        if (!snap.owned || ctrlId == null) return false
        val current = state
        if (current is OpState.Adding) {
            if (sameRoute(current.routeId, routeId) || current.sessionToken != snap.sessionToken) return false
            val targetAvail = snap.addableSpeakers.firstOrNull { sameRoute(it.id, routeId) } ?: return false
            removeRollbackWatch(targetAvail.id)
            val promoted = OpState.BulkAdding(
                sessionToken = current.sessionToken,
                remainingQueue = listOf(TargetItem(targetAvail.id, targetAvail.name, targetAvail.aliases)),
                completedCount = 0,
                totalCount = 2,
                inFlight = TargetItem(current.routeId, current.name),
                cancelledRemaining = false,
                deadlineMs = current.deadlineMs,
                inFlightConfirmingSinceMs = current.confirmingSinceMs,
                startedAtMs = current.startedAtMs,
                inFlightFinalSettleGrace = current.finalSettleGrace
            )
            state = promoted
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "op=BulkAdding promoted opRoute=${PhoneDiagnosticLog.redactIdentity(targetAvail.id)} total=2"
            )
            gateway.onStateChanged()
            return true
        }
        if (current is OpState.BulkAdding) {
            if (current.cancelledRemaining || current.sessionToken != snap.sessionToken) return false
            if (isRouteAdding(routeId)) return false
            val targetAvail = snap.addableSpeakers.firstOrNull { sameRoute(it.id, routeId) } ?: return false
            removeRollbackWatch(targetAvail.id)
            val updated = current.copy(
                remainingQueue = current.remainingQueue + TargetItem(targetAvail.id, targetAvail.name, targetAvail.aliases),
                totalCount = current.totalCount + 1
            )
            state = updated
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "op=BulkAdding queued opRoute=${PhoneDiagnosticLog.redactIdentity(targetAvail.id)} total=${updated.totalCount}"
            )
            gateway.onStateChanged()
            return true
        }
        if (current !is OpState.Idle) return false
        if (snap.addableSpeakers.none { sameRoute(it.id, routeId) }) return false
        removeRollbackWatch(routeId)
        clearNotice()
        if (!gateway.selectMr2Route(ctrlId, routeId)) {
            postNotice("Couldn't add $name", isError = true)
            return false
        }
        val now = clockMs()
        val deadline = now + MEMBER_OP_TIMEOUT_MS
        PhoneDiagnosticLog.record(
            "CastSpeakers",
            "op=Adding start opRoute=${PhoneDiagnosticLog.redactIdentity(routeId)} controller=${PhoneDiagnosticLog.redactIdentity(ctrlId)}"
        )
        setState(
            OpState.Adding(routeId, name, snap.sessionToken, ctrlId, deadline, confirmingSinceMs = null, startedAtMs = now),
            MEMBER_OP_TIMEOUT_MS
        )
        return true
    }

    fun requestRemoveSpeaker(routeId: String, name: String): Boolean {
        if (state !is OpState.Idle) return false
        val snap = gateway.readSnapshot()
        val ctrlId = snap.controllerId
        if (!snap.owned || ctrlId == null) return false
        val active = snap.activeSpeakers.firstOrNull { sameRoute(it.id, routeId) } ?: return false
        if (!active.canDeselect) return false
        removeRollbackWatch(routeId)
        clearNotice()
        if (!gateway.deselectMr2Route(ctrlId, routeId)) {
            postNotice("Couldn't remove $name", isError = true)
            return false
        }
        val now = clockMs()
        val deadline = now + MEMBER_OP_TIMEOUT_MS
        PhoneDiagnosticLog.record(
            "CastSpeakers",
            "op=Removing start opRoute=${PhoneDiagnosticLog.redactIdentity(routeId)} controller=${PhoneDiagnosticLog.redactIdentity(ctrlId)}"
        )
        setState(
            OpState.Removing(routeId, name, snap.sessionToken, ctrlId, deadline, confirmingSinceMs = null, startedAtMs = now),
            MEMBER_OP_TIMEOUT_MS
        )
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
        valid.forEach { target -> removeRollbackWatch(target.routeId) }
        clearNotice()
        val now = clockMs()
        val initial = OpState.BulkAdding(
            sessionToken = snap.sessionToken,
            remainingQueue = valid,
            completedCount = 0,
            totalCount = valid.size,
            inFlight = null,
            cancelledRemaining = false,
            deadlineMs = now + MEMBER_OP_TIMEOUT_MS,
            inFlightConfirmingSinceMs = null,
            startedAtMs = now
        )
        state = initial
        gateway.setActiveDiscoveryEnabled(true)
        PhoneDiagnosticLog.record("CastSpeakers", "op=BulkAdding start total=${valid.size}")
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
        clearAllRollbackWatches()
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
        clearAllRollbackWatches()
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
        clearAllRollbackWatches()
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
        clearAllRollbackWatches()
        cancelSettleTimer?.invoke()
        cancelSettleTimer = null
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
        val snap = gateway.readSnapshot()
        checkPostSettleRollback(snap)
        when (val current = state) {
            is OpState.Idle -> Unit
            is OpState.Adding -> handleAddingUpdate(current, snap)
            is OpState.Removing -> handleRemovingUpdate(current, snap)
            is OpState.BulkAdding -> handleBulkAddingUpdate(current, snap)
            is OpState.Switching -> handleSwitchingUpdate(current, snap)
            is OpState.Migrating -> handleMigratingUpdate(current, snap)
            is OpState.LocalHandoff -> handleLocalHandoffEnvUpdate(current, snap)
        }
    }

    private fun isMemberSettled(confirmingSinceMs: Long?, now: Long): Boolean =
        memberSettleMs <= 0L || (confirmingSinceMs != null && now - confirmingSinceMs >= memberSettleMs)

    private fun isRouteMutatingInCurrentOp(routeId: String): Boolean = when (val op = state) {
        is OpState.Idle -> false
        is OpState.Adding -> sameRoute(op.routeId, routeId)
        is OpState.Removing -> sameRoute(op.routeId, routeId)
        is OpState.BulkAdding -> op.inFlight?.let { sameRoute(it.routeId, routeId) } == true ||
            op.remainingQueue.any { sameRoute(it.routeId, routeId) }
        is OpState.Switching, is OpState.Migrating, is OpState.LocalHandoff -> true
    }

    private fun removeRollbackWatch(routeId: String) {
        if (recentSettledChanges.removeAll { sameRoute(it.routeId, routeId) }) {
            rescheduleRollbackTimer(clockMs())
        }
    }

    private fun clearAllRollbackWatches() {
        recentSettledChanges.clear()
        deferredRollbackNotices.clear()
        cancelRollbackTimer?.invoke()
        cancelRollbackTimer = null
    }

    private fun rescheduleRollbackTimer(now: Long) {
        cancelRollbackTimer?.invoke()
        cancelRollbackTimer = null
        if (memberSettleMs <= 0L) return
        val nextDue = recentSettledChanges
            .mapNotNull { watch -> watch.pendingContradictionSinceMs?.let { since -> since + memberSettleMs } }
            .minOrNull() ?: return
        val delay = (nextDue - now).coerceAtLeast(1L)
        cancelRollbackTimer = scheduleDelayed(delay) {
            cancelRollbackTimer = null
            onEnvironmentChanged()
        }
    }

    private fun checkPostSettleRollback(snap: EnvironmentSnapshot) {
        if (recentSettledChanges.isEmpty()) return
        val now = clockMs()
        if (!snap.owned) {
            if (snap.rawCastSessionToken != 0) {
                recentSettledChanges.removeAll { it.sessionToken != snap.rawCastSessionToken }
            }
            // Unknown/unowned snapshot cannot confirm sustained rollback; clear pending contradiction clocks.
            for (i in recentSettledChanges.indices) {
                if (recentSettledChanges[i].pendingContradictionSinceMs != null) {
                    recentSettledChanges[i] = recentSettledChanges[i].copy(pendingContradictionSinceMs = null)
                }
            }
            recentSettledChanges.removeAll { now > it.expiresAtMs }
            rescheduleRollbackTimer(now)
            return
        }
        recentSettledChanges.removeAll { it.sessionToken != snap.sessionToken }
        if (!snap.isIndividualMembershipKnown) {
            // Distinguish unknown membership from confirmed absence/rejoin: never start or confirm rollback.
            for (i in recentSettledChanges.indices) {
                if (recentSettledChanges[i].pendingContradictionSinceMs != null) {
                    recentSettledChanges[i] = recentSettledChanges[i].copy(pendingContradictionSinceMs = null)
                }
            }
            recentSettledChanges.removeAll { now > it.expiresAtMs }
            rescheduleRollbackTimer(now)
            return
        }

        val confirmedRollbacks = mutableListOf<RecentMemberChange>()
        val updated = mutableListOf<RecentMemberChange>()
        for (watch in recentSettledChanges) {
            if (isRouteMutatingInCurrentOp(watch.routeId)) {
                if (now <= watch.expiresAtMs) updated.add(watch.copy(pendingContradictionSinceMs = null))
                continue
            }
            val present = snap.activeSpeakers.any { sameRoute(it.id, watch.routeId) }
            val contradicted = (watch.added && !present) || (!watch.added && present)
            if (!contradicted) {
                // Recovered (or stayed consistent); drop if watch window expired cleanly.
                if (now <= watch.expiresAtMs) {
                    updated.add(watch.copy(pendingContradictionSinceMs = null))
                }
            } else {
                // Contradiction observed on a known-membership snapshot.
                if (watch.pendingContradictionSinceMs == null && now > watch.expiresAtMs) {
                    // Watch expired before any contradiction was seen.
                    continue
                }
                val since = watch.pendingContradictionSinceMs ?: now
                if (memberSettleMs <= 0L || now - since >= memberSettleMs) {
                    confirmedRollbacks.add(watch)
                } else {
                    updated.add(watch.copy(pendingContradictionSinceMs = since))
                }
            }
        }
        recentSettledChanges.clear()
        recentSettledChanges.addAll(updated)
        rescheduleRollbackTimer(now)

        var stateMutated = false
        for (rolledBack in confirmedRollbacks) {
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "rollback action=${if (rolledBack.added) "add" else "remove"} " +
                    "opRoute=${PhoneDiagnosticLog.redactIdentity(rolledBack.routeId)} elapsedMs=${now - rolledBack.settledAtMs}"
            )
            val msg = if (rolledBack.added) {
                "${rolledBack.name} disconnected from the speaker group"
            } else {
                "${rolledBack.name} rejoined the speaker group"
            }
            val current = state
            if (current is OpState.BulkAdding && rolledBack.added &&
                current.completedRouteIds.any { sameRoute(it, rolledBack.routeId) }
            ) {
                state = current.copy(
                    completedCount = (current.completedCount - 1).coerceAtLeast(0),
                    completedRouteIds = current.completedRouteIds.filterNot { sameRoute(it, rolledBack.routeId) }.toSet()
                )
                stateMutated = true
            }
            if (state is OpState.Idle) {
                postNotice(msg, isError = true)
            } else if (msg !in deferredRollbackNotices) {
                deferredRollbackNotices.add(msg)
            }
        }
        if (stateMutated) {
            gateway.onStateChanged()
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
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "op=Adding failed reason=sessionChanged opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)}"
            )
            finishOp("Couldn't confirm adding ${op.name}", isError = true)
            return
        }
        val present = snap.activeSpeakers.any { sameRoute(it.id, op.routeId) }
        val now = clockMs()
        if (present) {
            if (isMemberSettled(op.confirmingSinceMs, now)) {
                recordSettledChange(op.routeId, op.name, added = true, sessionToken = op.sessionToken, now = now)
                PhoneDiagnosticLog.record(
                    "CastSpeakers",
                    "op=Adding settled opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)} elapsedMs=${now - op.startedAtMs}"
                )
                finishOp(message = null, isError = false)
                return
            }
            if (op.confirmingSinceMs == null) {
                state = op.copy(confirmingSinceMs = now)
                PhoneDiagnosticLog.record(
                    "CastSpeakers",
                    "op=Adding confirming opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)} elapsedMs=${now - op.startedAtMs}"
                )
                scheduleSettleCheck(opToken, memberSettleMs)
                gateway.onStateChanged()
            }
        } else if (op.confirmingSinceMs != null) {
            cancelSettleTimer?.invoke()
            cancelSettleTimer = null
            if (op.finalSettleGrace) {
                PhoneDiagnosticLog.record(
                    "CastSpeakers",
                    "op=Adding bouncedInFinalGrace opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)} elapsedMs=${now - op.startedAtMs}"
                )
                finishOp("Couldn't confirm adding ${op.name}", isError = true)
                return
            }
            state = op.copy(confirmingSinceMs = null)
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "op=Adding bounced opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)} elapsedMs=${now - op.startedAtMs}"
            )
            gateway.onStateChanged()
        }
    }

    private fun handleRemovingUpdate(op: OpState.Removing, snap: EnvironmentSnapshot) {
        if (!snap.owned || snap.sessionToken != op.sessionToken) {
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "op=Removing failed reason=sessionChanged opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)}"
            )
            finishOp("Couldn't confirm removing ${op.name}", isError = true)
            return
        }
        val absent = snap.isIndividualMembershipKnown && snap.activeSpeakers.none { sameRoute(it.id, op.routeId) }
        val now = clockMs()
        if (absent) {
            if (isMemberSettled(op.confirmingSinceMs, now)) {
                recordSettledChange(op.routeId, op.name, added = false, sessionToken = op.sessionToken, now = now)
                PhoneDiagnosticLog.record(
                    "CastSpeakers",
                    "op=Removing settled opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)} elapsedMs=${now - op.startedAtMs}"
                )
                finishOp(message = null, isError = false)
                return
            }
            if (op.confirmingSinceMs == null) {
                state = op.copy(confirmingSinceMs = now)
                PhoneDiagnosticLog.record(
                    "CastSpeakers",
                    "op=Removing confirming opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)} elapsedMs=${now - op.startedAtMs}"
                )
                scheduleSettleCheck(opToken, memberSettleMs)
                gateway.onStateChanged()
            }
        } else if (op.confirmingSinceMs != null) {
            cancelSettleTimer?.invoke()
            cancelSettleTimer = null
            if (op.finalSettleGrace) {
                PhoneDiagnosticLog.record(
                    "CastSpeakers",
                    "op=Removing bouncedInFinalGrace opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)} elapsedMs=${now - op.startedAtMs}"
                )
                finishOp("Couldn't confirm removing ${op.name}", isError = true)
                return
            }
            state = op.copy(confirmingSinceMs = null)
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "op=Removing bounced opRoute=${PhoneDiagnosticLog.redactIdentity(op.routeId)} elapsedMs=${now - op.startedAtMs}"
            )
            gateway.onStateChanged()
        }
    }

    private fun handleBulkAddingUpdate(op: OpState.BulkAdding, snap: EnvironmentSnapshot) {
        if (!snap.owned || snap.sessionToken != op.sessionToken) {
            finishOp("Added ${op.completedCount} of ${op.totalCount} speakers", isError = true)
            return
        }
        val inFlight = op.inFlight
        if (inFlight != null) {
            val present = snap.activeSpeakers.any { sameRoute(it.id, inFlight.routeId) }
            val now = clockMs()
            if (present) {
                if (!isMemberSettled(op.inFlightConfirmingSinceMs, now)) {
                    if (op.inFlightConfirmingSinceMs == null) {
                        state = op.copy(inFlightConfirmingSinceMs = now)
                        PhoneDiagnosticLog.record(
                            "CastSpeakers",
                            "op=BulkAdding confirming opRoute=${PhoneDiagnosticLog.redactIdentity(inFlight.routeId)}"
                        )
                        scheduleSettleCheck(opToken, memberSettleMs)
                        gateway.onStateChanged()
                    }
                    return
                }
                cancelSettleTimer?.invoke()
                cancelSettleTimer = null
                recordSettledChange(inFlight.routeId, inFlight.name, added = true, sessionToken = op.sessionToken, now = now)
                val updated = op.copy(
                    completedCount = op.completedCount + 1,
                    inFlight = null,
                    inFlightConfirmingSinceMs = null,
                    inFlightFinalSettleGrace = false,
                    completedRouteIds = op.completedRouteIds + inFlight.routeId
                )
                if (updated.cancelledRemaining || updated.remainingQueue.isEmpty()) {
                    val partial = updated.completedCount < updated.totalCount
                    PhoneDiagnosticLog.record("CastSpeakers", "op=BulkAdding finished completed=${updated.completedCount}/${updated.totalCount}")
                    finishOp(
                        message = if (partial || updated.cancelledRemaining) {
                            "Added ${updated.completedCount} of ${updated.totalCount} speakers"
                        } else null,
                        isError = partial && !updated.cancelledRemaining
                    )
                } else {
                    advanceBulkAdd(updated, snap)
                }
            } else if (op.inFlightConfirmingSinceMs != null) {
                cancelSettleTimer?.invoke()
                cancelSettleTimer = null
                if (op.inFlightFinalSettleGrace) {
                    PhoneDiagnosticLog.record(
                        "CastSpeakers",
                        "op=BulkAdding bouncedInFinalGrace opRoute=${PhoneDiagnosticLog.redactIdentity(inFlight.routeId)}"
                    )
                    val updated = op.copy(
                        inFlight = null,
                        inFlightConfirmingSinceMs = null,
                        inFlightFinalSettleGrace = false
                    )
                    if (!updated.cancelledRemaining && updated.remainingQueue.isNotEmpty()) {
                        advanceBulkAdd(updated, snap)
                    } else {
                        val partial = updated.completedCount < updated.totalCount
                        finishOp(
                            message = "Added ${updated.completedCount} of ${updated.totalCount} speakers",
                            isError = partial && !updated.cancelledRemaining
                        )
                    }
                    return
                }
                state = op.copy(inFlightConfirmingSinceMs = null)
                PhoneDiagnosticLog.record(
                    "CastSpeakers",
                    "op=BulkAdding bounced opRoute=${PhoneDiagnosticLog.redactIdentity(inFlight.routeId)}"
                )
                gateway.onStateChanged()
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
        val completedIds = op.completedRouteIds.toMutableSet()
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (snap.activeSpeakers.any { sameRoute(it.id, next.routeId) }) {
                completed += 1
                completedIds.add(next.routeId)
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
                    inFlightConfirmingSinceMs = null,
                    inFlightFinalSettleGrace = false,
                    completedRouteIds = completedIds,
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

    private fun recordSettledChange(routeId: String, name: String, added: Boolean, sessionToken: Int, now: Long) {
        recentSettledChanges.removeAll {
            (now > it.expiresAtMs && it.pendingContradictionSinceMs == null) || sameRoute(it.routeId, routeId)
        }
        recentSettledChanges.add(
            RecentMemberChange(
                routeId = routeId,
                name = name,
                added = added,
                sessionToken = sessionToken,
                settledAtMs = now,
                expiresAtMs = now + ROLLBACK_WATCH_MS
            )
        )
        rescheduleRollbackTimer(now)
    }

    private fun scheduleSettleCheck(expectedToken: Int, delayMs: Long) {
        cancelSettleTimer?.invoke()
        cancelSettleTimer = scheduleDelayed(delayMs) {
            if (opToken == expectedToken) {
                onEnvironmentChanged()
            }
        }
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
        val snap = gateway.readSnapshot()
        checkPostSettleRollback(snap)
        val current = state
        val now = clockMs()
        when (current) {
            is OpState.Adding -> {
                val present = snap.owned && snap.sessionToken == current.sessionToken &&
                    snap.activeSpeakers.any { sameRoute(it.id, current.routeId) }
                if (present && isMemberSettled(current.confirmingSinceMs, now)) {
                    recordSettledChange(current.routeId, current.name, added = true, sessionToken = current.sessionToken, now = now)
                    PhoneDiagnosticLog.record(
                        "CastSpeakers",
                        "op=Adding settledAtDeadline opRoute=${PhoneDiagnosticLog.redactIdentity(current.routeId)}"
                    )
                    finishOp(null, isError = false)
                } else if (present && current.confirmingSinceMs != null && !current.finalSettleGrace) {
                    val remaining = (memberSettleMs - (now - current.confirmingSinceMs)).coerceAtLeast(1L)
                    PhoneDiagnosticLog.record(
                        "CastSpeakers",
                        "op=Adding finalSettleGrace opRoute=${PhoneDiagnosticLog.redactIdentity(current.routeId)} remainingMs=$remaining"
                    )
                    setState(current.copy(finalSettleGrace = true, deadlineMs = now + remaining), remaining)
                } else {
                    PhoneDiagnosticLog.record(
                        "CastSpeakers",
                        "op=Adding timeout opRoute=${PhoneDiagnosticLog.redactIdentity(current.routeId)} elapsedMs=${now - current.startedAtMs}"
                    )
                    finishOp("Couldn't confirm adding ${current.name}", isError = true)
                }
            }
            is OpState.Removing -> {
                val absent = snap.owned && snap.sessionToken == current.sessionToken &&
                    snap.isIndividualMembershipKnown &&
                    snap.activeSpeakers.none { sameRoute(it.id, current.routeId) }
                if (absent && isMemberSettled(current.confirmingSinceMs, now)) {
                    recordSettledChange(current.routeId, current.name, added = false, sessionToken = current.sessionToken, now = now)
                    PhoneDiagnosticLog.record(
                        "CastSpeakers",
                        "op=Removing settledAtDeadline opRoute=${PhoneDiagnosticLog.redactIdentity(current.routeId)}"
                    )
                    finishOp(null, isError = false)
                } else if (absent && current.confirmingSinceMs != null && !current.finalSettleGrace) {
                    val remaining = (memberSettleMs - (now - current.confirmingSinceMs)).coerceAtLeast(1L)
                    PhoneDiagnosticLog.record(
                        "CastSpeakers",
                        "op=Removing finalSettleGrace opRoute=${PhoneDiagnosticLog.redactIdentity(current.routeId)} remainingMs=$remaining"
                    )
                    setState(current.copy(finalSettleGrace = true, deadlineMs = now + remaining), remaining)
                } else {
                    PhoneDiagnosticLog.record(
                        "CastSpeakers",
                        "op=Removing timeout opRoute=${PhoneDiagnosticLog.redactIdentity(current.routeId)} elapsedMs=${now - current.startedAtMs}"
                    )
                    finishOp("Couldn't confirm removing ${current.name}", isError = true)
                }
            }
            is OpState.BulkAdding -> {
                val inFlight = current.inFlight
                var inFlightSucceeded = false
                var nextCompletedIds = current.completedRouteIds
                if (inFlight != null && snap.owned &&
                    snap.sessionToken == current.sessionToken &&
                    snap.activeSpeakers.any { sameRoute(it.id, inFlight.routeId) }
                ) {
                    if (isMemberSettled(current.inFlightConfirmingSinceMs, now)) {
                        inFlightSucceeded = true
                        recordSettledChange(
                            inFlight.routeId,
                            inFlight.name,
                            added = true,
                            sessionToken = current.sessionToken,
                            now = now
                        )
                        nextCompletedIds = current.completedRouteIds + inFlight.routeId
                    } else if (current.inFlightConfirmingSinceMs != null && !current.inFlightFinalSettleGrace) {
                        val remaining = (memberSettleMs - (now - current.inFlightConfirmingSinceMs)).coerceAtLeast(1L)
                        PhoneDiagnosticLog.record(
                            "CastSpeakers",
                            "op=BulkAdding finalSettleGrace opRoute=${PhoneDiagnosticLog.redactIdentity(inFlight.routeId)} remainingMs=$remaining"
                        )
                        setState(current.copy(inFlightFinalSettleGrace = true, deadlineMs = now + remaining), remaining)
                        return
                    }
                }
                val completed = if (inFlightSucceeded) current.completedCount + 1 else current.completedCount
                val updated = current.copy(
                    completedCount = completed,
                    inFlight = null,
                    inFlightConfirmingSinceMs = null,
                    inFlightFinalSettleGrace = false,
                    completedRouteIds = nextCompletedIds
                )
                if (!updated.cancelledRemaining && updated.remainingQueue.isNotEmpty() &&
                    snap.owned && snap.sessionToken == updated.sessionToken
                ) {
                    advanceBulkAdd(updated, snap)
                } else {
                    val partial = completed < updated.totalCount
                    PhoneDiagnosticLog.record("CastSpeakers", "op=BulkAdding timeout completed=$completed/${updated.totalCount}")
                    finishOp(
                        message = if (partial || updated.cancelledRemaining) {
                            "Added $completed of ${updated.totalCount} speakers"
                        } else null,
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
        cancelSettleTimer?.invoke()
        cancelSettleTimer = null
        val token = ++opToken
        state = newState
        gateway.setActiveDiscoveryEnabled(newState !is OpState.Idle)
        cancelOpTimer = scheduleDelayed(timeoutMs) { handleTimeout(token) }
        gateway.onStateChanged()
    }

    private fun finishOp(message: String?, isError: Boolean) {
        cancelOpTimer?.invoke()
        cancelOpTimer = null
        cancelSettleTimer?.invoke()
        cancelSettleTimer = null
        opToken += 1
        state = OpState.Idle
        gateway.setActiveDiscoveryEnabled(false)
        val deferred = if (deferredRollbackNotices.isNotEmpty()) {
            deferredRollbackNotices.joinToString(" · ").also { deferredRollbackNotices.clear() }
        } else null
        val finalMessage = when {
            !message.isNullOrBlank() && deferred != null -> "$message · $deferred"
            !message.isNullOrBlank() -> message
            else -> deferred
        }
        val finalError = isError || deferred != null
        if (!finalMessage.isNullOrBlank()) {
            postNotice(finalMessage, finalError)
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
        const val MEMBER_SETTLE_MS = 750L
        const val ROLLBACK_WATCH_MS = 6_000L
        const val TRANSFER_TIMEOUT_MS = 15_000L
        const val SURVIVOR_READY_TIMEOUT_MS = 10_000L
        const val CAST_END_HANDOFF_TIMEOUT_MS = 5_000L
        const val HANDOFF_TIMEOUT_MS = 8_000L
        const val NOTICE_TTL_MS = 4_500L
    }
}
