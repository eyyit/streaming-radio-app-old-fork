package net.mspanc.twinsenradio.phone

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.ref.WeakReference
import android.view.ViewGroup
import androidx.appcompat.view.ContextThemeWrapper
import androidx.mediarouter.app.MediaRouteButton
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.google.android.gms.cast.ApplicationMetadata
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.SessionState
import com.google.android.gms.common.images.WebImage
import org.json.JSONArray
import org.json.JSONObject
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionTransferCallback
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.cast.framework.media.RemoteMediaClient.Callback
import com.google.android.gms.cast.MediaLoadRequestData
import net.mspanc.twinsenradio.R
import net.mspanc.twinsenradio.data.Station

/** Phone-flavor Cast routing. Local playback remains the fallback until remote load succeeds. */
class PhoneCastController(
    private val activity: Context,
    private val localController: () -> MediaController?,
    private val currentStation: () -> Station?,
    private val onMessage: (String) -> Unit,
    private val onPlaybackChanged: () -> Unit,
    private val handoffLease: () -> PhoneCastHandoffLease? = { null },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val scheduleDelayed: (Long, () -> Unit) -> () -> Unit = defaultDelayedScheduler(),
    private val nowPlayingSnapshot: () -> NowPlayingCastPayload? = { null },
    private val stationById: (String) -> Station? = { null }
) {
    data class NowPlayingCastPayload(
        val stationId: String,
        val stationName: String,
        val title: String?,
        val artist: String?,
        val subtitle: String?,
        val artworkUrl: String?,
        val streamQuality: String? = null
    ) {
        fun toJson(): String = JSONObject().apply {
            put("stationId", stationId)
            put("stationName", stationName)
            put("title", title?.takeIf { it.isNotBlank() } ?: stationName)
            put("artist", artist.orEmpty())
            put("subtitle", subtitle.orEmpty())
            put("streamQuality", streamQuality.orEmpty())
            put("artworkUrl", artworkUrl?.takeIf(::isSafeHttpsUrl).orEmpty())
        }.toString()
    }
    internal enum class ReconcileTrigger {
        DEVICE_OR_APP_CHANGED,
        ROUTE_CHANGED,
        TRANSFER_COMPLETED,
        TRANSFER_FAILED
    }

    private enum class LoadAuthSource {
        NONE,
        USER_SELECTED_RECEIVER,
        CORRELATED_TRANSITION,
        EXPLICIT_USER_ACTION
    }

    private data class CorrelatedTransition(
        val sourceSession: CastSession?,
        val uri: String,
        val stationId: String?,
        val shouldPlay: Boolean,
        val intentEpoch: Long,
        val createdAtMs: Long,
        val allowResumeInitialLoad: Boolean,
        val fromPlannedMigration: Boolean = false
    )

    private data class PlannedMigration(
        val opId: Long,
        val sourceSession: CastSession?,
        val targetAliases: Set<String>,
        val targetName: String,
        val uri: String,
        val stationId: String?,
        val shouldPlay: Boolean,
        val intentEpoch: Long,
        val createdAtMs: Long,
        val deadlineMs: Long
    )

    private data class StatusAttempt(
        val attachmentGeneration: Int,
        val attemptToken: Int,
        var intentEpoch: Long,
        var authSource: LoadAuthSource,
        val retryCount: Int = 0,
        var resultSucceeded: Boolean = false,
        var callbackObserved: Boolean = false,
        var requestedPlayState: Boolean? = null
    )

    private val castContext by lazy { CastContext.getSharedInstance(activity) }
    private var active = false
    private var sessionListenerRegistered = false
    private var attachedSession: CastSession? = null
    private var attachedDeviceId: String? = null
    private var remoteClient: RemoteMediaClient? = null
    private var remoteCallback: Callback? = null
    private var pendingLease: PhoneCastHandoffLease? = null
    private var pendingUri: String? = null
    private var pendingStationId: String? = null
    private var pendingLoadIntentEpoch = 0L
    private var pendingLoadMigrationOpId: Long? = null
    private var loadedUri: String? = null
    private var loadedStationId: String? = null
    private var correlatedTransition: CorrelatedTransition? = null
    private var nextMigrationOpId = 0L
    private var plannedMigration: PlannedMigration? = null
    private var plannedMigrationAttachmentGeneration: Int? = null
    private var confirmedMigrationAttachmentGeneration: Int? = null
    private var pendingMigrationExpectedPlay: Boolean? = null
    private var pendingMigrationCommandPending = false
    private var revokedMigrationTargetAliases: Set<String>? = null
    private var revokedMigrationUntilMs = 0L
    private val revokedMigrationSessions = mutableListOf<WeakReference<CastSession>>()
    private val endedSessions = ArrayDeque<Int>()
    private var intentEpoch = 0L
    private var userEndedSession: CastSession? = null
    private var remoteShouldPlay = true
    private var pendingPlay = false
    private var pendingStop = false
    private var awaitingFormat: PlaybackTarget? = null
    private var unconfirmedStop = false
    private var requestGeneration = 0
    private var attachmentGeneration = 0
    private var statusAttemptToken = 0
    private var currentStatusAttempt: StatusAttempt? = null
    private var cancelStatusTimer: (() -> Unit)? = null
    private var statusResolvedGeneration: Int? = null
    private var initialLoadAllowedGeneration: Int? = null
    private var recoveryLoadAllowedGeneration: Int? = null
    private var explicitPlayRequestedGeneration: Int? = null
    private var explicitStationSelection: String? = null
    private var explicitQueueNavigationPending = false
    private var explicitQueueTarget: PlaybackTarget? = null
    private var unavailable = false
    private var mayLoadForSession = false
    private var castButton: WeakReference<MediaRouteButton>? = null
    private var failedUri: String? = null
    private var lastLoggedRemoteStatus: String? = null
    private var lastSentNowPlayingJson: String? = null

    private data class PlaybackTarget(val mediaId: String?, val uri: String?)

    private val castListener = object : Cast.Listener() {
        override fun onDeviceNameChanged() {
            reconcileCurrentSession(ReconcileTrigger.DEVICE_OR_APP_CHANGED)
        }

        override fun onApplicationMetadataChanged(applicationMetadata: ApplicationMetadata?) {
            reconcileCurrentSession(ReconcileTrigger.DEVICE_OR_APP_CHANGED)
        }

        override fun onApplicationStatusChanged() {
            reconcileCurrentSession(ReconcileTrigger.DEVICE_OR_APP_CHANGED)
        }
    }

    private val transferCallback = object : SessionTransferCallback() {
        override fun onTransferring(transferType: Int) {
            if (!active) return
            captureCorrelatedTransition(allowResumeInitialLoad = true)
        }

        override fun onTransferred(transferType: Int, sessionState: SessionState) {
            if (!active) return
            reconcileCurrentSession(ReconcileTrigger.TRANSFER_COMPLETED)
        }

        override fun onTransferFailed(transferType: Int, reason: Int) {
            if (!active) return
            correlatedTransition = null
            recoveryLoadAllowedGeneration = null
            if (currentStatusAttempt?.authSource == LoadAuthSource.CORRELATED_TRANSITION) {
                cancelStatusAttempt()
            }
            reconcileCurrentSession(ReconcileTrigger.TRANSFER_FAILED)
        }
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {
            PhoneDiagnosticLog.record("Cast", "onSessionStarting device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)}")
        }
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            PhoneDiagnosticLog.record(
                "Cast",
                "onSessionStarted device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)} id=${PhoneDiagnosticLog.redactIdentity(sessionId)}"
            )
            unmarkEndedSession(session)
            val planned = freshPlannedMigration()
            if (planned != null) {
                when {
                    session === planned.sourceSession -> attach(session, authSource = LoadAuthSource.NONE)
                    matchesPlannedTarget(session, planned) ->
                        attach(session, authSource = LoadAuthSource.CORRELATED_TRANSITION, matchedMigration = planned)
                    else -> {
                        revokePlannedMigration(recordTombstone = true, rejectedSession = session)
                        attach(session, authSource = LoadAuthSource.NONE)
                    }
                }
                return
            }
            if (isRevokedMigrationSession(session)) {
                attach(session, authSource = LoadAuthSource.NONE)
                return
            }
            attach(session, authSource = LoadAuthSource.USER_SELECTED_RECEIVER)
        }
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            PhoneDiagnosticLog.record("Cast", "onSessionStartFailed device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)} error=$error")
            android.util.Log.w("PhoneCastController", "Cast session start failed: code=$error")
            if (freshPlannedMigration() != null) {
                revokePlannedMigration(recordTombstone = true)
                onPlaybackChanged()
            }
            if (attachedSession != null && session !== attachedSession) return
            clearRemote()
            onMessage("Could not connect to Cast device (error $error).")
        }
        override fun onSessionEnding(session: CastSession) {
            PhoneDiagnosticLog.record("Cast", "onSessionEnding device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)}")
        }
        override fun onSessionEnded(session: CastSession, error: Int) {
            PhoneDiagnosticLog.record("Cast", "onSessionEnded device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)} error=$error")
            endSession(session)
        }
        override fun onSessionResuming(session: CastSession, sessionId: String) {
            PhoneDiagnosticLog.record("Cast", "onSessionResuming id=${PhoneDiagnosticLog.redactIdentity(sessionId)}")
        }
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            PhoneDiagnosticLog.record("Cast", "onSessionResumed device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)} wasSuspended=$wasSuspended")
            unmarkEndedSession(session)
            val planned = freshPlannedMigration()
            if (planned != null && session !== planned.sourceSession) {
                if (matchesPlannedTarget(session, planned)) {
                    attach(session, authSource = LoadAuthSource.CORRELATED_TRANSITION, matchedMigration = planned)
                } else {
                    revokePlannedMigration(recordTombstone = true, rejectedSession = session)
                    attach(session, authSource = LoadAuthSource.NONE)
                }
                return
            }
            if (isRevokedMigrationSession(session)) {
                attach(session, authSource = LoadAuthSource.NONE)
                return
            }
            val transition = freshCorrelatedTransition()
            val authSource = if (transition != null &&
                (wasSuspended || transition.allowResumeInitialLoad)
            ) LoadAuthSource.CORRELATED_TRANSITION else LoadAuthSource.NONE
            attach(session, authSource = authSource)
        }
        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            PhoneDiagnosticLog.record("Cast", "onSessionResumeFailed error=$error")
            if (freshPlannedMigration() != null) {
                revokePlannedMigration(recordTombstone = true)
                onPlaybackChanged()
            }
            if (attachedSession != null && session !== attachedSession) return
            clearRemote()
            onMessage("Could not resume Cast session (error $error).")
        }
        override fun onSessionSuspended(session: CastSession, reason: Int) {
            PhoneDiagnosticLog.record("Cast", "onSessionSuspended reason=$reason")
            if (!active) return
            if (attachedSession != null && session !== attachedSession) return
            captureCorrelatedTransition(allowResumeInitialLoad = true)
            cancelStatusAttempt()
            requestGeneration += 1
            attachmentGeneration += 1
            remoteClient?.let { old -> remoteCallback?.let(old::unregisterCallback) }
            remoteCallback = null
            statusResolvedGeneration = null
            initialLoadAllowedGeneration = null
            recoveryLoadAllowedGeneration = null
            explicitPlayRequestedGeneration = null
            pendingPlay = false
            pendingStop = false
            awaitingFormat = null
            pendingUri = null
            pendingStationId = null
            pendingLoadMigrationOpId = null
            pendingLease?.close()
            pendingLease = null
            onPlaybackChanged()
        }
    }

    fun createButton(parent: ViewGroup): MediaRouteButton = MediaRouteButton(
        ContextThemeWrapper(parent.context, R.style.ThemeOverlay_StreamingRadioPhone_CastButton)
    ).also { button ->
            castButton = WeakReference(button)
            button.contentDescription = "Cast to a device"
            val size = activity.resources.displayMetrics.density.let { (48 * it).toInt() }
            button.minimumWidth = size
            button.minimumHeight = size
            button.setPadding(size / 6, size / 6, size / 6, size / 6)
            parent.addView(button)
            try {
                CastButtonFactory.setUpMediaRouteButton(parent.context, button)
                button.dialogFactory = PhoneCastReceiverDialogFactory
            } catch (_: RuntimeException) {
                markUnavailable()
            }
        }

    fun onStart() {
        active = true
        if (unavailable) return
        runCatching {
            if (!sessionListenerRegistered) {
                castContext.sessionManager.addSessionManagerListener(sessionListener, CastSession::class.java)
                runCatching { castContext.addSessionTransferCallback(transferCallback) }
                sessionListenerRegistered = true
            }
            val session = castContext.sessionManager.currentCastSession
            if (session == null) clearRemote() else attach(session, authSource = LoadAuthSource.NONE)
        }.onFailure {
            markUnavailable()
            onPlaybackChanged()
        }
    }

    fun onStop() {
        active = false
        cancelStatusAttempt()
        if (!unavailable && sessionListenerRegistered) runCatching {
            castContext.sessionManager.removeSessionManagerListener(sessionListener, CastSession::class.java)
            runCatching { castContext.removeSessionTransferCallback(transferCallback) }
            sessionListenerRegistered = false
        }
        attachedSession?.let { session -> runCatching { session.removeCastListener(castListener) } }
        remoteClient?.let { client -> remoteCallback?.let(client::unregisterCallback) }
        remoteCallback = null
    }

    /** Called before user-initiated disconnect/stop so the ending session never triggers recovery. */
    fun onUserEndedCast() {
        intentEpoch += 1
        userEndedSession = attachedSession
        correlatedTransition = null
        clearPlannedMigrationState()
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        cancelStatusAttempt()
        requestGeneration += 1
        pendingPlay = false
        pendingStop = false
        awaitingFormat = null
        pendingUri = null
        pendingStationId = null
        pendingLoadMigrationOpId = null
        pendingLease?.close()
        pendingLease = null
    }

    /**
     * Registers destination-specific migration/switch intent BEFORE route selection so playback
     * state, station/URI, and destination checks survive any callback order (including transient
     * null sessions or onSessionResumed(false) without onTransferring).
     */
    internal fun preparePlannedMigration(
        targetAliases: Set<String>,
        targetName: String,
        deadlineMs: Long = MIGRATION_TTL_MS
    ): Boolean {
        if (!active) return false
        val source = attachedSession ?: return false
        if (source === userEndedSession) return false
        val uri = pendingUri ?: loadedUri ?: return false
        val cleanAliases = targetAliases.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (cleanAliases.isEmpty()) return false
        val now = clockMs()
        val shouldPlay = isRemotePlaying()
        val stationId = pendingStationId ?: loadedStationId
        val planned = PlannedMigration(
            opId = ++nextMigrationOpId,
            sourceSession = source,
            targetAliases = cleanAliases,
            targetName = targetName,
            uri = uri,
            stationId = stationId,
            shouldPlay = shouldPlay,
            intentEpoch = intentEpoch,
            createdAtMs = now,
            deadlineMs = deadlineMs.coerceAtLeast(1_000L)
        )
        plannedMigration = planned
        plannedMigrationAttachmentGeneration = null
        confirmedMigrationAttachmentGeneration = null
        pendingMigrationExpectedPlay = null
        pendingMigrationCommandPending = false
        pendingLoadMigrationOpId = null
        revokedMigrationTargetAliases = null
        revokedMigrationUntilMs = 0L
        revokedMigrationSessions.clear()
        correlatedTransition = CorrelatedTransition(
            sourceSession = source,
            uri = uri,
            stationId = stationId,
            shouldPlay = shouldPlay,
            intentEpoch = intentEpoch,
            createdAtMs = now,
            allowResumeInitialLoad = true,
            fromPlannedMigration = true
        )
        return true
    }

    internal fun endCastSessionWithGuard(stopApplication: Boolean, endAction: () -> Unit): Boolean {
        val prevUserEnded = userEndedSession
        userEndedSession = attachedSession
        val ended = runCatching { endAction() }.isSuccess
        if (ended) {
            onUserEndedCast()
        } else {
            userEndedSession = prevUserEnded
        }
        return ended
    }

    internal fun cancelPlannedMigration() {
        revokePlannedMigration(recordTombstone = true)
    }

    internal fun isConfirmedMigrationSession(session: CastSession?): Boolean =
        session != null &&
            session === attachedSession &&
            confirmedMigrationAttachmentGeneration == attachmentGeneration &&
            isCasting()

    internal fun hasActivePlannedMigration(): Boolean = freshPlannedMigration() != null

    internal fun currentAttachedSession(): CastSession? = attachedSession

    internal fun currentRawCastSession(): CastSession? =
        runCatching { castContext.sessionManager.currentCastSession }.getOrNull()

    internal fun endedSessionTokens(): Set<Int> = endedSessions.toSet()

    private fun recordEndedSession(session: CastSession) {
        val token = System.identityHashCode(session)
        endedSessions.remove(token)
        endedSessions.addLast(token)
        while (endedSessions.size > MAX_ENDED_SESSION_HISTORY) {
            endedSessions.removeFirst()
        }
    }

    private fun unmarkEndedSession(session: CastSession) {
        endedSessions.remove(System.identityHashCode(session))
    }

    private fun clearPlannedMigrationState() {
        revokePlannedMigration(recordTombstone = false)
    }

    private fun revokePlannedMigration(
        recordTombstone: Boolean,
        rejectedSession: CastSession? = null
    ) {
        val old = plannedMigration
        val oldAttachGen = plannedMigrationAttachmentGeneration
        plannedMigration = null
        plannedMigrationAttachmentGeneration = null
        confirmedMigrationAttachmentGeneration = null
        pendingMigrationExpectedPlay = null
        pendingMigrationCommandPending = false
        if (correlatedTransition?.fromPlannedMigration == true) {
            correlatedTransition = null
        }
        val hadMigrationLoad = pendingLoadMigrationOpId != null &&
            (old == null || pendingLoadMigrationOpId == old.opId)
        if (hadMigrationLoad || (oldAttachGen != null && oldAttachGen == attachmentGeneration && pendingUri != null)) {
            requestGeneration += 1
            pendingUri = null
            pendingStationId = null
            pendingLoadMigrationOpId = null
            pendingPlay = false
            pendingLease?.close()
            pendingLease = null
        }
        if (oldAttachGen != null && oldAttachGen == attachmentGeneration) {
            recoveryLoadAllowedGeneration = null
            if (currentStatusAttempt?.attachmentGeneration == oldAttachGen &&
                currentStatusAttempt?.authSource == LoadAuthSource.CORRELATED_TRANSITION
            ) {
                cancelStatusAttempt()
            }
            if (loadedUri == null) {
                mayLoadForSession = false
                initialLoadAllowedGeneration = null
            }
        }
        if (rejectedSession != null) {
            markRevokedMigrationSession(rejectedSession)
        }
        if (recordTombstone && old != null) {
            revokedMigrationTargetAliases = old.targetAliases
            revokedMigrationUntilMs = clockMs() + REVOKED_MIGRATION_GRACE_MS
            val currentAttached = attachedSession
            if (currentAttached != null && currentAttached !== old.sourceSession &&
                matchesPlannedTarget(currentAttached, old)
            ) {
                markRevokedMigrationSession(currentAttached)
            }
        }
    }

    private fun markRevokedMigrationSession(session: CastSession) {
        revokedMigrationSessions.removeAll { it.get() == null || it.get() === session }
        revokedMigrationSessions.add(WeakReference(session))
        while (revokedMigrationSessions.size > MAX_ENDED_SESSION_HISTORY) {
            revokedMigrationSessions.removeAt(0)
        }
    }

    private fun clearRevokedMigrationSession(session: CastSession) {
        revokedMigrationSessions.removeAll { it.get() == null || it.get() === session }
    }

    private fun isRevokedMigrationSession(session: CastSession?): Boolean {
        if (session == null) return false
        revokedMigrationSessions.removeAll { it.get() == null }
        if (revokedMigrationSessions.any { it.get() === session }) return true
        val revokedAliases = revokedMigrationTargetAliases ?: return false
        if (clockMs() > revokedMigrationUntilMs) {
            revokedMigrationTargetAliases = null
            revokedMigrationUntilMs = 0L
            return false
        }
        val deviceId = runCatching { session.castDevice?.deviceId }.getOrNull()?.trim().orEmpty()
        if (deviceId.isEmpty()) return false
        val matched = PhoneCastSpeakerState.routeMatchesAliases(deviceId, setOf(deviceId), revokedAliases)
        if (matched) {
            markRevokedMigrationSession(session)
        }
        return matched
    }

    private fun freshPlannedMigration(): PlannedMigration? {
        val planned = plannedMigration ?: return null
        if (planned.intentEpoch != intentEpoch || clockMs() - planned.createdAtMs > planned.deadlineMs) {
            revokePlannedMigration(recordTombstone = true)
            return null
        }
        return planned
    }

    private fun matchesPlannedTarget(session: CastSession?, planned: PlannedMigration): Boolean {
        if (session == null || session === planned.sourceSession) return false
        val deviceId = runCatching { session.castDevice?.deviceId }.getOrNull()?.trim().orEmpty()
        if (deviceId.isEmpty()) return false
        return PhoneCastSpeakerState.routeMatchesAliases(deviceId, setOf(deviceId), planned.targetAliases)
    }

    internal fun reconcileCurrentSession(trigger: ReconcileTrigger) {
        if (!active || unavailable) return
        val currentSession = runCatching { castContext.sessionManager.currentCastSession }.getOrNull()
        if (currentSession == null) {
            if (attachedSession != null || remoteClient != null) clearRemote()
            return
        }
        val currentClient = currentSession.remoteMediaClient
        val currentDeviceId = currentSession.castDevice?.deviceId

        // Branch A: Same healthy attachment — never reset active playback.
        if (currentSession === attachedSession &&
            currentClient === remoteClient &&
            currentClient != null &&
            currentDeviceId == attachedDeviceId
        ) {
            if (trigger == ReconcileTrigger.DEVICE_OR_APP_CHANGED) {
                captureCorrelatedTransition(allowResumeInitialLoad = true)
                if (statusResolvedGeneration == attachmentGeneration &&
                    loadedUri != null &&
                    currentClient.mediaStatus == null
                ) {
                    runCatching { currentClient.requestStatus() }
                }
            }
            onPlaybackChanged()
            return
        }

        // Branch B: Temporarily null RemoteMediaClient — fully invalidate in-flight work and bind listener to currentSession.
        if (currentClient == null) {
            val plannedBeforeNull = freshPlannedMigration()
            val unrelatedDuringMigration = plannedBeforeNull != null &&
                currentSession !== plannedBeforeNull.sourceSession &&
                !matchesPlannedTarget(currentSession, plannedBeforeNull)
            if (unrelatedDuringMigration) {
                revokePlannedMigration(recordTombstone = true, rejectedSession = currentSession)
            }
            if (!unrelatedDuringMigration && !isRevokedMigrationSession(currentSession)) {
                captureCorrelatedTransition(allowResumeInitialLoad = true)
            }
            cancelStatusAttempt()
            requestGeneration += 1
            attachmentGeneration += 1
            pendingPlay = false
            pendingStop = false
            awaitingFormat = null
            unconfirmedStop = false
            pendingLease?.close()
            pendingLease = null
            remoteClient?.let { old -> remoteCallback?.let(old::unregisterCallback) }
            remoteClient = null
            remoteCallback = null
            loadedUri = null
            loadedStationId = null
            pendingUri = null
            pendingStationId = null
            pendingLoadMigrationOpId = null
            statusResolvedGeneration = null
            initialLoadAllowedGeneration = null
            recoveryLoadAllowedGeneration = null
            explicitPlayRequestedGeneration = null
            if (currentSession !== attachedSession) {
                attachedSession?.let { old -> runCatching { old.removeCastListener(castListener) } }
                attachedSession = currentSession
                runCatching { currentSession.addCastListener(castListener) }
            }
            attachedDeviceId = currentDeviceId
            onPlaybackChanged()
            return
        }

        // Branch C: Changed session, client, or device ID.
        val planned = freshPlannedMigration()
        if (planned != null && currentSession !== planned.sourceSession) {
            if (matchesPlannedTarget(currentSession, planned)) {
                attach(currentSession, authSource = LoadAuthSource.CORRELATED_TRANSITION, matchedMigration = planned)
            } else {
                revokePlannedMigration(recordTombstone = true, rejectedSession = currentSession)
                attach(currentSession, authSource = LoadAuthSource.NONE)
            }
            return
        }
        if (isRevokedMigrationSession(currentSession)) {
            attach(currentSession, authSource = LoadAuthSource.NONE)
            return
        }
        captureCorrelatedTransition(allowResumeInitialLoad = true)
        val transition = freshCorrelatedTransition()
        val authSource = if (transition != null && transition.allowResumeInitialLoad) {
            LoadAuthSource.CORRELATED_TRANSITION
        } else LoadAuthSource.NONE
        attach(currentSession, authSource = authSource)
    }

    /** Called when the existing RadioService queue advances or its active item changes. */
    fun onLocalPlaybackChanged() {
        if (!mayLoadForSession) return
        if (currentStatusAttempt?.attachmentGeneration == attachmentGeneration ||
            statusResolvedGeneration != attachmentGeneration) return

        val explicitStation = explicitStationSelection
        if (explicitStation != null) {
            if (currentStation()?.id != explicitStation) return
            explicitStationSelection = null
            loadCurrentStation(explicitAction = true)
            return
        }

        val target = explicitQueueTarget
        if (explicitQueueNavigationPending) {
            val currentTarget = playbackTarget() ?: return
            if (currentTarget == target) return
            explicitQueueNavigationPending = false
            explicitQueueTarget = null
            loadCurrentStation(explicitAction = true)
            return
        }

        val waiting = awaitingFormat
        if (waiting != null) {
            if (waiting == playbackTarget()) {
                loadCurrentStation()
                return
            }
            awaitingFormat = null
        }

        if (initialLoadAllowedGeneration == attachmentGeneration ||
            recoveryLoadAllowedGeneration == attachmentGeneration
        ) {
            loadCurrentStation()
        }
    }

    fun onExplicitStationSelection(stationId: String) {
        intentEpoch += 1
        correlatedTransition = null
        clearPlannedMigrationState()
        recoveryLoadAllowedGeneration = null
        failedUri = null
        mayLoadForSession = true
        awaitingFormat = null
        explicitStationSelection = stationId
        explicitQueueTarget = null
        explicitQueueNavigationPending = false
        ensureStatusAttemptForExplicitAction(requestedPlayState = null)
        onPlaybackChanged()
    }

    fun onExplicitQueueNavigation() {
        intentEpoch += 1
        correlatedTransition = null
        clearPlannedMigrationState()
        recoveryLoadAllowedGeneration = null
        failedUri = null
        mayLoadForSession = true
        awaitingFormat = null
        explicitStationSelection = null
        explicitQueueNavigationPending = true
        explicitQueueTarget = playbackTarget()
        ensureStatusAttemptForExplicitAction(requestedPlayState = null)
    }

    internal fun pendingTargetStationId(): String? {
        if (!mayLoadForSession || currentStatusAttempt?.attachmentGeneration == attachmentGeneration ||
            statusResolvedGeneration != attachmentGeneration) return null
        val busStation = net.mspanc.twinsenradio.playback.PlaybackStatusBus.stationId.value
        val navigatedStation = if (explicitQueueNavigationPending) {
            val previousId = explicitQueueTarget?.mediaId?.let(Station::idFromMediaId)
            busStation?.takeIf { it != previousId }
                ?: currentStation()?.id?.takeIf { it != previousId }
        } else null
        return pendingStationId
            ?: awaitingFormat?.mediaId?.let(Station::idFromMediaId)
            ?: explicitStationSelection
            ?: navigatedStation
    }

    private fun playbackTarget(): PlaybackTarget? = localController()?.currentMediaItem?.let {
        PlaybackTarget(it.mediaId, it.localConfiguration?.uri?.toString())
    }

    fun isCasting(): Boolean = remoteClient != null && loadedUri != null

    internal fun activeLoadedUri(): String? = loadedUri

    internal fun activeLoadedStationId(): String? = loadedStationId

    /** True when connected to an empty/owned receiver after a failed Cast load so UI Play can retry. */
    fun canRetryCast(): Boolean {
        val client = remoteClient ?: return false
        if (!active || loadedUri != null || failedUri == null || !mayLoadForSession) return false
        if (statusResolvedGeneration != attachmentGeneration) return false
        val info = client.mediaInfo
        if (info != null && !isOwnedRemoteMedia(client, info)) return false
        return isCurrentActiveAttachment(client)
    }

    fun isRemotePlaying(): Boolean =
        if (pendingUri != null || pendingStop || pendingPlay || (awaitingFormat != null && loadedUri != null)) {
            remoteShouldPlay
        } else remoteInPlayMode()

    internal fun isOwnedRemoteMedia(client: RemoteMediaClient, info: MediaInfo? = client.mediaInfo): Boolean =
        PhoneCastPolicy.ownsRemoteMedia(info?.customData?.optString(CUSTOM_OWNER))

    internal fun sendNowPlayingUpdate(payload: NowPlayingCastPayload?) {
        if (!active || !isCasting() || payload == null) return
        if (payload.stationId != loadedStationId) return
        val session = attachedSession ?: return
        if (session.isDisconnected) return
        val json = payload.toJson()
        if (json == lastSentNowPlayingJson) return
        lastSentNowPlayingJson = json
        runCatching { session.sendMessage(NOW_PLAYING_NAMESPACE, json) }
    }

    private fun remoteInPlayMode(): Boolean = when (remoteClient?.mediaStatus?.playerState) {
        MediaStatus.PLAYER_STATE_PLAYING,
        MediaStatus.PLAYER_STATE_BUFFERING -> true
        else -> false
    }

    fun toggleRemotePlayback() {
        val client = remoteClient ?: return
        if (!active) return
        val currentlyPlaying = isRemotePlaying()
        val desiredPlay = !currentlyPlaying

        if (statusResolvedGeneration != attachmentGeneration) {
            if (!desiredPlay) {
                intentEpoch += 1
                correlatedTransition = null
                recoveryLoadAllowedGeneration = null
            }
            ensureStatusAttemptForExplicitAction(requestedPlayState = desiredPlay)
            onPlaybackChanged()
            return
        }

        if (!mayLoadForSession && loadedUri == null && failedUri == null) return

        if (pendingUri != null || pendingStop || (awaitingFormat != null && loadedUri != null)) {
            remoteShouldPlay = !remoteShouldPlay
            if (!remoteShouldPlay) {
                correlatedTransition = null
                recoveryLoadAllowedGeneration = null
            }
            if (!remoteShouldPlay && pendingUri == null && !pendingStop && remoteInPlayMode()) {
                client.pause()
            }
            onPlaybackChanged()
            return
        }
        val remoteInfo = client.mediaInfo
        if (remoteInfo != null && !isOwnedRemoteMedia(client, remoteInfo)) return
        if (loadedUri == null) {
            if (desiredPlay && failedUri != null) {
                failedUri = null
                mayLoadForSession = true
                explicitPlayRequestedGeneration = attachmentGeneration
                loadCurrentStation(forceReload = true, explicitAction = true)
                onPlaybackChanged()
            }
            return
        }
        if (remoteInPlayMode() || pendingPlay) {
            intentEpoch += 1
            correlatedTransition = null
            clearPlannedMigrationState()
            recoveryLoadAllowedGeneration = null
            pendingPlay = false
            remoteShouldPlay = false
            client.pause()
        } else {
            remoteShouldPlay = true
            val local = localController() ?: run {
                remoteShouldPlay = false
                onPlaybackChanged()
                return
            }
            val item = local.currentMediaItem
            val itemStation = item?.mediaId?.let(Station::idFromMediaId)
            val matches = itemStation == loadedStationId && currentStation()?.id == itemStation &&
                item?.localConfiguration?.uri?.toString() == loadedUri
            val unloaded = client.mediaStatus == null || client.mediaStatus?.playerState ==
                MediaStatus.PLAYER_STATE_IDLE
            if (local.playWhenReady && item == null) {
                remoteShouldPlay = false
                onPlaybackChanged()
                return
            }
            val localNeedsExactItemRecovery = local.playWhenReady && matches
            if (unloaded || localNeedsExactItemRecovery) {
                failedUri = null
                loadCurrentStation(forceReload = true, explicitAction = true)
                onPlaybackChanged()
                return
            }
            client.play()
        }
        onPlaybackChanged()
    }

    private fun ensureStatusAttemptForExplicitAction(requestedPlayState: Boolean?) {
        val client = remoteClient ?: return
        if (statusResolvedGeneration == attachmentGeneration) return
        val existing = currentStatusAttempt
        if (existing != null && existing.attachmentGeneration == attachmentGeneration) {
            existing.intentEpoch = intentEpoch
            existing.authSource = LoadAuthSource.EXPLICIT_USER_ACTION
            if (requestedPlayState != null) {
                existing.requestedPlayState = requestedPlayState
            }
            return
        }
        requestInitialReceiverStatus(
            client = client,
            generation = attachmentGeneration,
            authSource = LoadAuthSource.EXPLICIT_USER_ACTION,
            requestedPlayState = requestedPlayState
        )
    }

    private fun captureCorrelatedTransition(allowResumeInitialLoad: Boolean) {
        if (attachedSession != null && attachedSession === userEndedSession) return
        val uri = pendingUri ?: loadedUri ?: return
        val stationId = pendingStationId ?: loadedStationId
        val shouldPlay = isRemotePlaying() || remoteShouldPlay
        val existing = freshCorrelatedTransition()
        if (existing != null && existing.intentEpoch == intentEpoch) {
            correlatedTransition = existing.copy(
                uri = uri,
                stationId = stationId ?: existing.stationId,
                shouldPlay = shouldPlay,
                allowResumeInitialLoad = existing.allowResumeInitialLoad || allowResumeInitialLoad
            )
            return
        }
        correlatedTransition = CorrelatedTransition(
            sourceSession = attachedSession,
            uri = uri,
            stationId = stationId,
            shouldPlay = shouldPlay,
            intentEpoch = intentEpoch,
            createdAtMs = clockMs(),
            allowResumeInitialLoad = allowResumeInitialLoad
        )
    }

    private fun freshCorrelatedTransition(): CorrelatedTransition? {
        val transition = correlatedTransition ?: return null
        if (transition.intentEpoch != intentEpoch) {
            correlatedTransition = null
            return null
        }
        if (clockMs() - transition.createdAtMs > TRANSFER_TTL_MS) {
            correlatedTransition = null
            return null
        }
        return transition
    }

    private fun cancelStatusAttempt() {
        cancelStatusTimer?.invoke()
        cancelStatusTimer = null
        currentStatusAttempt = null
        statusAttemptToken += 1
    }

    private fun attach(
        session: CastSession,
        authSource: LoadAuthSource = LoadAuthSource.NONE,
        matchedMigration: PlannedMigration? = null
    ) {
        if (!active) return
        if (session === userEndedSession) userEndedSession = null
        cancelStatusAttempt()
        pendingPlay = false
        pendingStop = false
        awaitingFormat = null
        unconfirmedStop = false
        pendingLease?.close()
        pendingLease = null
        remoteClient?.let { client -> remoteCallback?.let(client::unregisterCallback) }
        if (attachedSession !== session) {
            attachedSession?.let { old -> runCatching { old.removeCastListener(castListener) } }
            attachedSession = session
            runCatching { session.addCastListener(castListener) }
        }
        attachedDeviceId = session.castDevice?.deviceId
        val client = session.remoteMediaClient ?: run {
            clearRemote()
            return
        }
        remoteClient = client

        loadedUri = null
        loadedStationId = null
        lastSentNowPlayingJson = null
        pendingUri = null
        pendingStationId = null
        requestGeneration += 1
        attachmentGeneration += 1
        plannedMigrationAttachmentGeneration = if (matchedMigration != null) attachmentGeneration else null
        confirmedMigrationAttachmentGeneration = null
        pendingMigrationExpectedPlay = null
        pendingMigrationCommandPending = false
        mayLoadForSession = authSource == LoadAuthSource.USER_SELECTED_RECEIVER ||
            authSource == LoadAuthSource.CORRELATED_TRANSITION ||
            authSource == LoadAuthSource.EXPLICIT_USER_ACTION
        failedUri = null
        remoteShouldPlay = remoteInPlayMode()
        val statusGeneration = attachmentGeneration
        statusResolvedGeneration = null
        initialLoadAllowedGeneration = null
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        explicitStationSelection = null
        explicitQueueNavigationPending = false
        explicitQueueTarget = null
        remoteCallback = object : Callback() {
            override fun onStatusUpdated() {
                if (!active || remoteClient !== client || attachmentGeneration != statusGeneration) return
                val attempt = currentStatusAttempt
                if (attempt != null && attempt.attachmentGeneration == statusGeneration) {
                    attempt.callbackObserved = true
                    if (attempt.resultSucceeded) {
                        resolveInitialReceiverStatus(client, attempt)
                    }
                }
                if (statusResolvedGeneration == statusGeneration) {
                    val status = client.mediaStatus
                    val statusSummary = "state=${status?.playerState} idle=${status?.idleReason} cmds=${status?.supportedMediaCommands}"
                    if (statusSummary != lastLoggedRemoteStatus) {
                        lastLoggedRemoteStatus = statusSummary
                        PhoneDiagnosticLog.record("CastStatus", statusSummary)
                    }
                    val receiverIdle = status?.playerState == MediaStatus.PLAYER_STATE_IDLE ||
                        (status == null && client.mediaInfo == null &&
                            runCatching { !client.hasMediaSession() }.getOrDefault(false))
                    if (unconfirmedStop && pendingUri == null && !pendingStop && receiverIdle) {
                        loadedUri = null
                        loadedStationId = null
                        remoteShouldPlay = false
                    } else {
                        // Same-attachment recovery when onDeviceNameChanged() is followed by empty/idle receiver.
                        val transition = freshCorrelatedTransition()
                        if (transition != null &&
                            transition.allowResumeInitialLoad &&
                            isCurrentActiveAttachment(client) &&
                            pendingUri == null &&
                            !pendingStop &&
                            receiverIdle &&
                            status?.idleReason != MediaStatus.IDLE_REASON_ERROR
                        ) {
                            loadedUri = null
                            loadedStationId = null
                            mayLoadForSession = true
                            recoveryLoadAllowedGeneration = statusGeneration
                            loadCurrentStation()
                        } else {
                            adoptOwnedRemoteMedia(client, requestGeneration)
                            if (relinquishForeignRemoteMedia(client)) unconfirmedStop = false
                        }
                    }
                    if (pendingPlay && status?.playerState == MediaStatus.PLAYER_STATE_PLAYING) {
                        pendingPlay = false
                    }
                    if (pendingUri == null && !pendingStop && awaitingFormat == null &&
                        loadedUri != null && status != null) {
                        val state = status.playerState
                        if (state == MediaStatus.PLAYER_STATE_IDLE &&
                            status.idleReason == MediaStatus.IDLE_REASON_ERROR) {
                            val resumePhone = remoteShouldPlay || pendingPlay
                            failedUri = loadedUri
                            loadedUri = null
                            loadedStationId = null
                            pendingPlay = false
                            remoteShouldPlay = false
                            revokePlannedMigration(recordTombstone = false)
                            onMessage("Could not play this station on the Cast device.")
                            if (resumePhone) {
                                localController()?.takeIf { !it.playWhenReady }?.play()
                            }
                        } else if (!pendingPlay || state == MediaStatus.PLAYER_STATE_IDLE) {
                            pendingPlay = false
                            remoteShouldPlay = remoteInPlayMode()
                        }
                    }
                    reconcilePendingMigrationPlayback(client)
                }
                onPlaybackChanged()
            }
        }.also(client::registerCallback)
        requestInitialReceiverStatus(client, statusGeneration, authSource)
        onPlaybackChanged()
    }

    private fun requestInitialReceiverStatus(
        client: RemoteMediaClient,
        generation: Int,
        authSource: LoadAuthSource,
        retryCount: Int = 0,
        requestedPlayState: Boolean? = null
    ) {
        cancelStatusTimer?.invoke()
        cancelStatusTimer = null
        val token = ++statusAttemptToken
        val attempt = StatusAttempt(
            attachmentGeneration = generation,
            attemptToken = token,
            intentEpoch = intentEpoch,
            authSource = authSource,
            retryCount = retryCount,
            requestedPlayState = requestedPlayState
        )
        currentStatusAttempt = attempt
        val request = try {
            client.requestStatus()
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Initial Cast status request failed", error)
            handleStatusRequestFailure(client, attempt)
            return
        }
        try {
            request.setResultCallback { result ->
                val current = currentStatusAttempt
                if (!active || remoteClient !== client || attachmentGeneration != generation ||
                    current == null || current.attemptToken != token) return@setResultCallback
                if (!result.status.isSuccess) {
                    handleStatusRequestFailure(client, current)
                    return@setResultCallback
                }
                current.resultSucceeded = true
                if (current.callbackObserved) {
                    resolveInitialReceiverStatus(client, current)
                } else {
                    scheduleMissingCallbackWatchdog(client, current)
                }
            }
        } catch (error: RuntimeException) {
            if (currentStatusAttempt?.attemptToken == token) {
                android.util.Log.w("PhoneCastController", "Initial Cast status callback failed", error)
                handleStatusRequestFailure(client, attempt)
            }
        }
    }

    private fun handleStatusRequestFailure(client: RemoteMediaClient, attempt: StatusAttempt) {
        if (currentStatusAttempt?.attemptToken != attempt.attemptToken) return
        cancelStatusTimer?.invoke()
        cancelStatusTimer = null
        val canRetry = attempt.retryCount < MAX_STATUS_RETRIES &&
            attempt.authSource == LoadAuthSource.CORRELATED_TRANSITION &&
            freshCorrelatedTransition()?.allowResumeInitialLoad == true
        if (canRetry) {
            val expectedGeneration = attempt.attachmentGeneration
            val expectedToken = attempt.attemptToken
            cancelStatusTimer = scheduleDelayed(STATUS_RETRY_DELAY_MS) {
                val activeAttempt = currentStatusAttempt ?: return@scheduleDelayed
                if (!active || remoteClient !== client || attachmentGeneration != expectedGeneration ||
                    activeAttempt.attemptToken != expectedToken) return@scheduleDelayed
                requestInitialReceiverStatus(
                    client = client,
                    generation = expectedGeneration,
                    authSource = activeAttempt.authSource,
                    retryCount = activeAttempt.retryCount + 1,
                    requestedPlayState = activeAttempt.requestedPlayState
                )
            }
            return
        }
        currentStatusAttempt = null
        onMessage("Could not check the Cast device. Reconnect to retry.")
    }

    private fun scheduleMissingCallbackWatchdog(client: RemoteMediaClient, attempt: StatusAttempt) {
        cancelStatusTimer?.invoke()
        val expectedGeneration = attempt.attachmentGeneration
        val expectedToken = attempt.attemptToken
        cancelStatusTimer = scheduleDelayed(STATUS_WATCHDOG_MS) {
            val activeAttempt = currentStatusAttempt ?: return@scheduleDelayed
            if (!active || remoteClient !== client || attachmentGeneration != expectedGeneration ||
                activeAttempt.attemptToken != expectedToken || activeAttempt.callbackObserved) {
                return@scheduleDelayed
            }
            if (activeAttempt.retryCount < MAX_STATUS_RETRIES) {
                requestInitialReceiverStatus(
                    client = client,
                    generation = expectedGeneration,
                    authSource = activeAttempt.authSource,
                    retryCount = activeAttempt.retryCount + 1,
                    requestedPlayState = activeAttempt.requestedPlayState
                )
            } else {
                resolveInitialReceiverStatus(client, activeAttempt)
            }
        }
    }

    private fun isCurrentActiveAttachment(client: RemoteMediaClient): Boolean {
        val session = attachedSession ?: return false
        if (session.isDisconnected) return false
        if (session.remoteMediaClient !== client) return false
        val managerSession = runCatching { castContext.sessionManager.currentCastSession }.getOrNull()
        if (managerSession != null && managerSession !== session) return false
        return true
    }

    private fun resolveInitialReceiverStatus(
        client: RemoteMediaClient,
        attempt: StatusAttempt
    ) {
        if (!active || remoteClient !== client || attachmentGeneration != attempt.attachmentGeneration ||
            currentStatusAttempt?.attemptToken != attempt.attemptToken) return
        cancelStatusTimer?.invoke()
        cancelStatusTimer = null
        currentStatusAttempt = null

        if (!isCurrentActiveAttachment(client)) return

        val epochValid = attempt.intentEpoch == intentEpoch
        val effectiveAuth = when {
            !epochValid -> LoadAuthSource.NONE
            attempt.authSource == LoadAuthSource.CORRELATED_TRANSITION -> {
                val transition = freshCorrelatedTransition()
                if (transition != null && transition.allowResumeInitialLoad) {
                    LoadAuthSource.CORRELATED_TRANSITION
                } else LoadAuthSource.NONE
            }
            else -> attempt.authSource
        }
        val requestedPlay = if (epochValid) attempt.requestedPlayState else null
        attempt.requestedPlayState = null

        val hasMedia = try {
            client.hasMediaSession() || client.mediaStatus != null || client.mediaInfo != null
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Initial Cast status unavailable", error)
            return
        }
        val plannedForAttachment = freshPlannedMigration()?.takeIf {
            plannedMigrationAttachmentGeneration == attachmentGeneration
        }
        if (hasMedia) {
            if (plannedForAttachment != null) {
                val info = client.mediaInfo
                val matchingOwned = info != null &&
                    isOwnedRemoteMedia(client, info) &&
                    info.contentId == plannedForAttachment.uri &&
                    (plannedForAttachment.stationId == null ||
                        info.customData?.optString(CUSTOM_STATION_ID) == plannedForAttachment.stationId)
                if (matchingOwned) {
                    adoptOwnedRemoteMedia(client, requestGeneration)
                    if (loadedUri != null) {
                        val expectedPlay = plannedForAttachment.shouldPlay
                        if (expectedPlay != remoteInPlayMode()) {
                            if (expectedPlay) {
                                pendingPlay = true
                                remoteShouldPlay = true
                            } else {
                                remoteShouldPlay = false
                            }
                            issueMigrationPlaybackCommand(client, attachmentGeneration, wantPlay = expectedPlay)
                        } else {
                            confirmPlannedMigrationComplete()
                            remoteShouldPlay = remoteInPlayMode()
                        }
                    }
                } else {
                    // Reject unexpected/foreign media on migration target without hijacking or overwriting.
                    revokePlannedMigration(recordTombstone = false)
                    mayLoadForSession = false
                }
            } else {
                adoptOwnedRemoteMedia(client, requestGeneration)
                if (loadedUri != null) remoteShouldPlay = remoteInPlayMode()
            }
            statusResolvedGeneration = attachmentGeneration
            val allowPauseLocal = effectiveAuth == LoadAuthSource.USER_SELECTED_RECEIVER ||
                effectiveAuth == LoadAuthSource.CORRELATED_TRANSITION
            if (allowPauseLocal && loadedUri != null && remoteInPlayMode()) {
                localController()?.takeIf { it.playWhenReady }?.pause()
            }
            if (loadedUri != null && requestedPlay != null) {
                if (requestedPlay && !remoteInPlayMode()) toggleRemotePlayback()
                else if (!requestedPlay && remoteInPlayMode()) toggleRemotePlayback()
            }
            onPlaybackChanged()
            onLocalPlaybackChanged()
            return
        }

        // Receiver is empty after confirmed status resolution.
        loadedUri = null
        loadedStationId = null
        remoteShouldPlay = false
        statusResolvedGeneration = attachmentGeneration
        when (effectiveAuth) {
            LoadAuthSource.USER_SELECTED_RECEIVER, LoadAuthSource.EXPLICIT_USER_ACTION -> {
                mayLoadForSession = true
                initialLoadAllowedGeneration = attachmentGeneration
            }
            LoadAuthSource.CORRELATED_TRANSITION -> {
                mayLoadForSession = true
                recoveryLoadAllowedGeneration = attachmentGeneration
            }
            LoadAuthSource.NONE -> {
                mayLoadForSession = false
            }
        }
        if (requestedPlay == true) {
            failedUri = null
            mayLoadForSession = true
            initialLoadAllowedGeneration = attachmentGeneration
            explicitPlayRequestedGeneration = attachmentGeneration
            loadCurrentStation(forceReload = true, explicitAction = true)
            onPlaybackChanged()
            return
        }
        if (plannedForAttachment != null && recoveryLoadAllowedGeneration == attachmentGeneration) {
            loadCurrentStation()
            onPlaybackChanged()
            return
        }
        onLocalPlaybackChanged()
    }

    private fun adoptOwnedRemoteMedia(client: RemoteMediaClient, generation: Int) {
        if (!active || remoteClient !== client || generation != requestGeneration ||
            pendingUri != null || pendingStop || loadedUri != null) return
        val info = client.mediaInfo ?: return
        val custom = info.customData
        if (!PhoneCastPolicy.ownsRemoteMedia(custom?.optString(CUSTOM_OWNER))) return
        loadedUri = info.contentId
        loadedStationId = custom?.optString(CUSTOM_STATION_ID)?.takeIf { it.isNotBlank() }
        mayLoadForSession = true
        remoteShouldPlay = remoteInPlayMode()
        correlatedTransition = null
    }

    private fun relinquishForeignRemoteMedia(client: RemoteMediaClient): Boolean {
        if (pendingUri != null || pendingStop || loadedUri == null) return false
        val info = client.mediaInfo ?: return false
        if (isOwnedRemoteMedia(client, info)) return false
        loadedUri = null
        loadedStationId = null
        mayLoadForSession = false
        return true
    }

    private fun loadCurrentStation(
        forceReload: Boolean = false,
        explicitAction: Boolean = false
    ) {
        val client = remoteClient ?: return
        if (relinquishForeignRemoteMedia(client)) {
            onPlaybackChanged()
            return
        }
        val currentInfo = client.mediaInfo
        val hasRemoteSession = try {
            client.hasMediaSession()
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Cast ownership unavailable", error)
            return
        }
        if ((hasRemoteSession || currentInfo != null) && !isOwnedRemoteMedia(client, currentInfo)) {
            mayLoadForSession = false
            explicitStationSelection = null
            explicitQueueNavigationPending = false
            explicitQueueTarget = null
            initialLoadAllowedGeneration = null
            recoveryLoadAllowedGeneration = null
            onPlaybackChanged()
            return
        }
        val plannedForLoad = freshPlannedMigration()?.takeIf {
            plannedMigrationAttachmentGeneration == attachmentGeneration &&
                recoveryLoadAllowedGeneration == attachmentGeneration &&
                isCurrentActiveAttachment(client) &&
                matchesPlannedTarget(attachedSession, it)
        }
        val local = localController()
        val localItem = local?.currentMediaItem
        val station: Station
        val uri: String
        if (plannedForLoad != null) {
            val resolvedStation = plannedForLoad.stationId?.let(stationById)
                ?: currentStation()?.takeIf { plannedForLoad.stationId == null || it.id == plannedForLoad.stationId }
                ?: run {
                    clearPlannedMigrationState()
                    return
                }
            station = resolvedStation
            uri = plannedForLoad.uri
        } else {
            station = currentStation() ?: return
            if (local == null || localItem == null) return
            val itemStation = localItem.mediaId.let(Station::idFromMediaId)
            if (itemStation != station.id) return
            uri = localItem.localConfiguration?.uri?.toString() ?: station.stream
        }
        if (failedUri == uri && !forceReload) return
        if (failedUri != null && failedUri != uri) failedUri = null

        val requestedChange = PhoneCastPolicy.shouldLoadCurrentStream(
            userSelectedReceiver = false,
            ownsRemoteMedia = loadedUri != null,
            remoteUri = loadedUri,
            requestedUri = uri,
            remoteStationId = loadedStationId,
            requestedStationId = station.id
        )
        val hasInitialPickerGrant = initialLoadAllowedGeneration == attachmentGeneration
        val isExplicitOrPickerLoad = forceReload || explicitAction || requestedChange || hasInitialPickerGrant
        val matchingTransition = freshCorrelatedTransition()?.takeIf {
            it.intentEpoch == intentEpoch &&
                it.uri == uri &&
                (it.stationId == null || it.stationId == station.id)
        }
        val hasRecoveryGrant = recoveryLoadAllowedGeneration == attachmentGeneration &&
            (matchingTransition != null || plannedForLoad != null)

        if (!isExplicitOrPickerLoad && !hasRecoveryGrant) {
            return
        }

        val shouldLoad = forceReload || requestedChange ||
            (mayLoadForSession && loadedUri == null && (isExplicitOrPickerLoad || hasRecoveryGrant))
        if (!shouldLoad) return
        if (uri == pendingUri && station.id == pendingStationId) {
            // Reusing the in-flight load for a deliberate same-station reselection preserves play intent.
            pendingLoadIntentEpoch = intentEpoch
            return
        }

        val variantLabel = station.variants().firstOrNull { it.url == uri }?.label.orEmpty()
        val selectedAudio = local?.currentTracks?.groups.orEmpty().firstNotNullOfOrNull { group ->
            (0 until group.length).firstNotNullOfOrNull { index ->
                group.getTrackFormat(index)
                    .takeIf { group.isTrackSelected(index) && it.sampleMimeType?.startsWith("audio/") == true }
            }
        }
        val contentType = PhoneCastPolicy.contentType(
            uri, variantLabel, sampleMimeType = selectedAudio?.sampleMimeType,
            containerMimeType = selectedAudio?.containerMimeType
        )
        val ambiguousLiveFlac = contentType == "audio/flac" && selectedAudio == null &&
            !uri.substringBefore('?').lowercase(java.util.Locale.ROOT).endsWith(".flac")
        if ((contentType == null || ambiguousLiveFlac) && selectedAudio == null &&
            local != null && localItem != null &&
            local.playerError == null && local.playbackState != Player.STATE_ENDED
        ) {
            if (pendingUri != null) {
                pendingLease?.close()
                pendingLease = null
                pendingUri = null
                pendingStationId = null
                requestGeneration += 1
            }
            if (local.playbackState == Player.STATE_IDLE) {
                local.prepare()
            }
            awaitingFormat = PlaybackTarget(localItem.mediaId, uri)
            onPlaybackChanged()
            return
        }
        awaitingFormat = null
        if (contentType == null) {
            if (loadedUri != null) {
                pendingLease?.close()
                val lease = handoffLease()
                pendingLease = lease
                pendingUri = uri
                pendingStationId = station.id
                stopOldRemoteThenResumeLocal(client, uri, station.id, lease)
            }
            return
        }

        // Consume single-use load grants on dispatch.
        if (hasInitialPickerGrant) initialLoadAllowedGeneration = null
        if (recoveryLoadAllowedGeneration == attachmentGeneration) recoveryLoadAllowedGeneration = null
        val explicitPlay = explicitPlayRequestedGeneration == attachmentGeneration
        if (explicitPlay) explicitPlayRequestedGeneration = null

        pendingLoadIntentEpoch = intentEpoch
        val previousLocalPlaying = localController()?.playWhenReady == true
        val initialLoad = loadedUri == null
        val transferWantsPlay = plannedForLoad?.shouldPlay ?: (matchingTransition?.shouldPlay == true)
        val autoplay = when {
            plannedForLoad != null -> plannedForLoad.shouldPlay
            initialLoad -> (previousLocalPlaying || transferWantsPlay || explicitPlay)
            else -> remoteShouldPlay
        }
        val shouldPlayAfterLoad: (Boolean) -> Boolean = { phoneWantsPlay ->
            if (intentEpoch != pendingLoadIntentEpoch) false
            else if (plannedForLoad != null) plannedForLoad.shouldPlay && remoteShouldPlay
            else if (initialLoad && phoneWantsPlay != previousLocalPlaying) phoneWantsPlay
            else remoteShouldPlay && (!initialLoad || phoneWantsPlay || transferWantsPlay || explicitPlay)
        }
        remoteShouldPlay = autoplay
        val token = ++requestGeneration
        val loadMigrationOpId = plannedForLoad?.opId
        pendingPlay = false
        pendingStop = false
        unconfirmedStop = false
        pendingUri = uri
        pendingStationId = station.id
        pendingLoadMigrationOpId = loadMigrationOpId
        lastSentNowPlayingJson = null
        val snap = nowPlayingSnapshot()?.takeIf { it.stationId == station.id }
        val artUrl = listOfNotNull(snap?.artworkUrl, station.logoUrl, station.standbyArtUrl)
            .firstOrNull(::isSafeHttpsUrl)
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
            putString(MediaMetadata.KEY_TITLE, snap?.title?.takeIf { it.isNotBlank() } ?: station.name)
            val artist = snap?.artist?.takeIf { it.isNotBlank() } ?: station.genre.takeIf { it.isNotBlank() }
            if (artist != null) putString(MediaMetadata.KEY_ARTIST, artist)
            putString(MediaMetadata.KEY_SUBTITLE, station.name)
            snap?.subtitle?.takeIf { it.isNotBlank() }?.let { putString(MediaMetadata.KEY_ALBUM_TITLE, it) }
            if (artUrl != null) {
                runCatching { addImage(WebImage(Uri.parse(artUrl))) }
            }
        }
        val fallbackUrls = JSONArray().apply {
            station.variants()
                .filter { variant ->
                    variant.url != uri && isSafeHttpsUrl(variant.url) &&
                        PhoneCastPolicy.contentType(variant.url, variant.label) == contentType
                }
                .map { it.url }
                .distinct()
                .forEach { put(it) }
        }
        val customData = JSONObject()
            .put(CUSTOM_OWNER, PhoneCastPolicy.OWNER_MARKER)
            .put(CUSTOM_STATION_ID, station.id)
            .put(CUSTOM_STATION_NAME, station.name)
        val quality = snap?.streamQuality?.takeIf { it.isNotBlank() }
            ?: PhoneCastMetadataPoller.formatQuality(
                PhoneCastMetadataPoller.codecFromContentType(contentType),
                station.variants().firstOrNull { it.url == uri }?.kbps ?: 0
            )
        if (!quality.isNullOrBlank()) {
            customData.put(CUSTOM_STREAM_QUALITY, quality)
        }
        if (fallbackUrls.length() > 0) {
            customData.put(CUSTOM_FALLBACK_URLS, fallbackUrls)
        }
        val mediaInfo = MediaInfo.Builder(uri)
            .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
            .setContentType(contentType)
            .setMetadata(metadata)
            .setCustomData(customData)
            .build()

        pendingLease?.close()
        val lease = handoffLease()
        pendingLease = lease
        val request = MediaLoadRequestData.Builder().setMediaInfo(mediaInfo).setAutoplay(false).build()
        val pending = try {
            client.load(request)
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Cast load request failed", error)
            handleLoadFailure(client, uri, station.id, lease)
            onPlaybackChanged()
            return
        }
        onPlaybackChanged()
        pending.setResultCallback { result ->
            if (token != requestGeneration || pendingUri != uri || pendingStationId != station.id) {
                lease?.close()
                return@setResultCallback
            }
            if (loadMigrationOpId != null) {
                val livePlanned = freshPlannedMigration()
                if (livePlanned == null || livePlanned.opId != loadMigrationOpId ||
                    plannedMigrationAttachmentGeneration != attachmentGeneration
                ) {
                    pendingUri = null
                    pendingStationId = null
                    pendingLoadMigrationOpId = null
                    pendingPlay = false
                    lease?.close()
                    if (pendingLease === lease) pendingLease = null
                    onPlaybackChanged()
                    return@setResultCallback
                }
            }
            if (!active) {
                pendingUri = null
                pendingStationId = null
                pendingLoadMigrationOpId = null
                correlatedTransition = null
                if (result.status.isSuccess) {
                    if (lease != null) lease.confirm(uri, station.id) { phoneWantsPlay ->
                        val shouldPlay = shouldPlayAfterLoad(phoneWantsPlay)
                        if (shouldPlay) client.play()
                    }
                    else if (autoplay) client.pause()
                } else if (loadedUri != null) {
                    stopOldRemoteThenResumeLocal(client, uri, station.id, lease)
                } else lease?.close()
                return@setResultCallback
            }
            pendingUri = null
            pendingStationId = null
            pendingLoadMigrationOpId = null
            correlatedTransition = null
            if (result.status.isSuccess) {
                lease?.close()
                loadedUri = uri
                loadedStationId = station.id
                failedUri = null
                val confirmingMigration = plannedForLoad != null &&
                    plannedMigrationAttachmentGeneration == attachmentGeneration
                val current = localController()
                val currentUri = current?.currentMediaItem?.localConfiguration?.uri?.toString()
                val currentStationId = current?.currentMediaItem?.mediaId?.let(Station::idFromMediaId)
                if (current != null && currentStationId == station.id && currentStation()?.id == station.id &&
                    PhoneCastPolicy.shouldPauseLocalAfterLoad(true, currentUri, uri)) {
                    val shouldPlay = shouldPlayAfterLoad(current.playWhenReady)
                    remoteShouldPlay = shouldPlay
                    current.pause()
                    if (current.playWhenReady) {
                        loadedUri = null
                        loadedStationId = null
                        failedUri = uri
                        remoteShouldPlay = false
                        if (confirmingMigration) revokePlannedMigration(recordTombstone = false)
                    } else if (shouldPlay) {
                        pendingPlay = true
                        if (confirmingMigration) {
                            issueMigrationPlaybackCommand(client, attachmentGeneration, wantPlay = true)
                        } else {
                            client.play()
                            if (client.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_PLAYING) {
                                pendingPlay = false
                            }
                        }
                    } else if (confirmingMigration) {
                        pendingMigrationExpectedPlay = false
                        pendingMigrationCommandPending = false
                        reconcilePendingMigrationPlayback(client)
                    }
                } else if (confirmingMigration) {
                    val shouldPlay = shouldPlayAfterLoad(false)
                    remoteShouldPlay = shouldPlay
                    if (shouldPlay) {
                        pendingPlay = true
                        issueMigrationPlaybackCommand(client, attachmentGeneration, wantPlay = true)
                    } else {
                        pendingMigrationExpectedPlay = false
                        pendingMigrationCommandPending = false
                        reconcilePendingMigrationPlayback(client)
                    }
                } else if (current != null && currentStationId != null && currentStationId != station.id) {
                    pendingPlay = remoteShouldPlay
                    loadCurrentStation()
                }
            } else {
                handleLoadFailure(client, uri, station.id, lease)
            }
            onPlaybackChanged()
        }
    }

    private fun confirmPlannedMigrationComplete() {
        confirmedMigrationAttachmentGeneration = attachmentGeneration
        plannedMigration = null
        plannedMigrationAttachmentGeneration = null
        pendingMigrationExpectedPlay = null
        pendingMigrationCommandPending = false
        if (correlatedTransition?.fromPlannedMigration == true) {
            correlatedTransition = null
        }
    }

    private fun issueMigrationPlaybackCommand(
        client: RemoteMediaClient,
        generation: Int,
        wantPlay: Boolean
    ) {
        pendingMigrationExpectedPlay = wantPlay
        val pending: com.google.android.gms.common.api.PendingResult<RemoteMediaClient.MediaChannelResult>? = try {
            @Suppress("UNCHECKED_CAST", "USELESS_CAST")
            (if (wantPlay) client.play() else client.pause()) as Any? as
                com.google.android.gms.common.api.PendingResult<RemoteMediaClient.MediaChannelResult>?
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Migration playback command failed", error)
            revokePlannedMigration(recordTombstone = false)
            if (wantPlay) {
                pendingPlay = false
                remoteShouldPlay = false
            }
            onPlaybackChanged()
            return
        }
        if (pending != null) {
            pendingMigrationCommandPending = true
            try {
                pending.setResultCallback { cmdResult ->
                    if (!active || remoteClient !== client || attachmentGeneration != generation ||
                        pendingMigrationExpectedPlay != wantPlay
                    ) return@setResultCallback
                    pendingMigrationCommandPending = false
                    if (!cmdResult.status.isSuccess) {
                        revokePlannedMigration(recordTombstone = false)
                        if (wantPlay) {
                            pendingPlay = false
                            remoteShouldPlay = false
                        }
                        onPlaybackChanged()
                        return@setResultCallback
                    }
                    if (wantPlay && client.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_PLAYING) {
                        pendingPlay = false
                    }
                    reconcilePendingMigrationPlayback(client)
                    onPlaybackChanged()
                }
            } catch (error: RuntimeException) {
                android.util.Log.w("PhoneCastController", "Migration playback callback failed", error)
                revokePlannedMigration(recordTombstone = false)
                if (wantPlay) {
                    pendingPlay = false
                    remoteShouldPlay = false
                }
                onPlaybackChanged()
            }
        } else {
            pendingMigrationCommandPending = false
            if (wantPlay && client.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_PLAYING) {
                pendingPlay = false
            }
            reconcilePendingMigrationPlayback(client)
        }
    }

    private fun reconcilePendingMigrationPlayback(client: RemoteMediaClient) {
        val expectedPlay = pendingMigrationExpectedPlay ?: return
        if (plannedMigrationAttachmentGeneration != attachmentGeneration || loadedUri == null) return
        if (freshPlannedMigration() == null) return
        if (pendingMigrationCommandPending) return
        val observedState = client.mediaStatus?.playerState
        val observedPlaying = observedState == MediaStatus.PLAYER_STATE_PLAYING ||
            observedState == MediaStatus.PLAYER_STATE_BUFFERING
        if (expectedPlay == observedPlaying) {
            if (expectedPlay) pendingPlay = false
            remoteShouldPlay = expectedPlay
            confirmPlannedMigrationComplete()
        }
    }

    private fun handleLoadFailure(
        client: RemoteMediaClient,
        uri: String,
        stationId: String,
        lease: PhoneCastHandoffLease?
    ) {
        pendingPlay = false
        pendingUri = null
        pendingStationId = null
        correlatedTransition = null
        clearPlannedMigrationState()
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        failedUri = uri
        onMessage("Could not start this station on the Cast device.")
        if (loadedUri != null) {
            stopOldRemoteThenResumeLocal(client, uri, stationId, lease)
        } else lease?.close()
    }

    private fun stopOldRemoteThenResumeLocal(
        client: RemoteMediaClient,
        requestedUri: String,
        stationId: String,
        lease: PhoneCastHandoffLease? = null
    ) {
        pendingPlay = false
        pendingStop = true
        val stopToken = ++requestGeneration
        runCatching {
            client.stop().setResultCallback { result ->
                if (stopToken != requestGeneration) {
                    lease?.close()
                    return@setResultCallback
                }
                val resumePhone = remoteShouldPlay
                pendingUri = null
                pendingStationId = null
                pendingStop = false
                if (result.status.isSuccess) {
                    loadedUri = null
                    loadedStationId = null
                    remoteShouldPlay = false

                    if (!active) {
                        if (resumePhone) lease?.resume(requestedUri, stationId) else lease?.close()
                        return@setResultCallback
                    }
                    lease?.close()
                    val current = localController()
                    val currentItem = current?.currentMediaItem
                    val currentStationId = currentItem?.mediaId?.let(Station::idFromMediaId)
                    val currentUri = currentItem?.localConfiguration?.uri?.toString()
                    if (resumePhone && current != null && currentStationId == stationId &&
                        currentStation()?.id == stationId && currentUri == requestedUri &&
                        !current.playWhenReady) {
                        current.play()
                    }
                } else {
                    lease?.close()
                    reconcileFailedStop(client)
                }
                if (active) onPlaybackChanged()
            }
        }.onFailure {
            pendingUri = null
            pendingStationId = null
            pendingStop = false

            lease?.close()
            reconcileFailedStop(client)
            if (active) onPlaybackChanged()
        }
    }

    private fun reconcileFailedStop(client: RemoteMediaClient) {
        if (!active || remoteClient !== client) return
        unconfirmedStop = true
        onMessage("Could not confirm Cast stopped. Phone playback wasn't resumed.")
        runCatching { client.requestStatus() }.onFailure { error ->
            android.util.Log.w("PhoneCastController", "Could not refresh receiver status after failed stop", error)
        }
    }

    private fun clearRemote() {
        cancelStatusAttempt()
        pendingPlay = false
        pendingStop = false
        awaitingFormat = null
        unconfirmedStop = false
        pendingLease?.close()
        pendingLease = null
        attachedSession?.let { old -> runCatching { old.removeCastListener(castListener) } }
        attachedSession = null
        attachedDeviceId = null
        remoteClient?.let { client -> remoteCallback?.let(client::unregisterCallback) }
        remoteClient = null
        remoteCallback = null
        pendingUri = null
        pendingStationId = null
        pendingLoadMigrationOpId = null
        requestGeneration += 1
        attachmentGeneration += 1
        loadedUri = null
        loadedStationId = null
        lastSentNowPlayingJson = null
        failedUri = null
        statusResolvedGeneration = null
        initialLoadAllowedGeneration = null
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        explicitStationSelection = null
        explicitQueueNavigationPending = false
        explicitQueueTarget = null
        onPlaybackChanged()
        mayLoadForSession = false
    }

    private fun endSession(session: CastSession) {
        recordEndedSession(session)
        clearRevokedMigrationSession(session)
        if (attachedSession != null && session !== attachedSession) {
            onPlaybackChanged()
            return
        }
        if (session === userEndedSession) {
            userEndedSession = null
            correlatedTransition = null
            clearRemote()
            return
        }
        // Generic session end preserves play intent ONLY for immediate manual re-selection
        // (never authorizes passive resume auto-load).
        if (loadedUri != null && freshCorrelatedTransition() == null) {
            captureCorrelatedTransition(allowResumeInitialLoad = false)
        }
        clearRemote()
    }

    private fun markUnavailable() {
        unavailable = true
        castButton?.get()?.apply {
            isEnabled = false
            contentDescription = "Cast unavailable: Google Play services required"
            tooltipText = contentDescription
        }
    }

    internal companion object {
        const val CUSTOM_OWNER = "app"
        const val CUSTOM_STATION_ID = "stationId"
        const val CUSTOM_STATION_NAME = "stationName"
        const val CUSTOM_STREAM_QUALITY = "streamQuality"
        const val CUSTOM_FALLBACK_URLS = "fallbackUrls"
        const val NOW_PLAYING_NAMESPACE = "urn:x-cast:com.impostorlabs.streamingradio.nowplaying"
        const val TRANSFER_TTL_MS = 30_000L
        const val MIGRATION_TTL_MS = 15_000L
        const val REVOKED_MIGRATION_GRACE_MS = 15_000L
        const val STATUS_RETRY_DELAY_MS = 1_000L
        const val STATUS_WATCHDOG_MS = 2_500L
        const val MAX_STATUS_RETRIES = 1
        private const val MAX_ENDED_SESSION_HISTORY = 16

        private fun isSafeHttpsUrl(url: String?): Boolean =
            !url.isNullOrBlank() && url.trim().startsWith("https://", ignoreCase = true)

        private fun defaultDelayedScheduler(): (Long, () -> Unit) -> () -> Unit = { delayMs, task ->
            val handler = Handler(Looper.getMainLooper())
            val runnable = Runnable { task() }
            handler.postDelayed(runnable, delayMs)
            val cancel: () -> Unit = { handler.removeCallbacks(runnable) }
            cancel
        }
    }
}
