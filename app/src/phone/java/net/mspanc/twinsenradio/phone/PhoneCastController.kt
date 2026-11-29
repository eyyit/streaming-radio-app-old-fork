package net.mspanc.twinsenradio.phone

import android.content.Context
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
    private val scheduleDelayed: (Long, () -> Unit) -> () -> Unit = defaultDelayedScheduler()
) {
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

    internal data class AdoptedMediaRecord(
        val attachmentGeneration: Int,
        val client: RemoteMediaClient,
        val mediaItemId: Int?,
        val uri: String,
        val stationId: String?,
        val title: String?
    )

    private data class CorrelatedTransition(
        val sourceSession: CastSession?,
        val uri: String,
        val stationId: String?,
        val title: String?,
        val shouldPlay: Boolean,
        val intentEpoch: Long,
        val createdAtMs: Long,
        val allowStrippedAdoption: Boolean,
        val allowResumeInitialLoad: Boolean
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
    private var loadedUri: String? = null
    private var loadedStationId: String? = null
    private var loadedTitle: String? = null
    private var adoptedMedia: AdoptedMediaRecord? = null
    private var correlatedTransition: CorrelatedTransition? = null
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
            captureCorrelatedTransition(
                allowStrippedAdoption = true,
                allowResumeInitialLoad = true
            )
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
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionStarted(session: CastSession, sessionId: String) =
            attach(session, authSource = LoadAuthSource.USER_SELECTED_RECEIVER)
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            if (attachedSession != null && session !== attachedSession) return
            clearRemote()
        }
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionEnded(session: CastSession, error: Int) = endSession(session)
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            val transition = freshCorrelatedTransition()
            val authSource = if (transition != null &&
                (wasSuspended || transition.allowResumeInitialLoad)
            ) LoadAuthSource.CORRELATED_TRANSITION else LoadAuthSource.NONE
            attach(session, authSource = authSource)
        }
        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            if (attachedSession != null && session !== attachedSession) return
            clearRemote()
        }
        override fun onSessionSuspended(session: CastSession, reason: Int) {
            if (!active) return
            if (attachedSession != null && session !== attachedSession) return
            captureCorrelatedTransition(
                allowStrippedAdoption = true,
                allowResumeInitialLoad = true
            )
            cancelStatusAttempt()
            requestGeneration += 1
            pendingPlay = false
            pendingStop = false
            awaitingFormat = null
            pendingUri = null
            pendingStationId = null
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
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        cancelStatusAttempt()
        requestGeneration += 1
        pendingPlay = false
        pendingStop = false
        awaitingFormat = null
        pendingUri = null
        pendingStationId = null
        pendingLease?.close()
        pendingLease = null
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
                captureCorrelatedTransition(
                    allowStrippedAdoption = true,
                    allowResumeInitialLoad = true
                )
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
            captureCorrelatedTransition(
                allowStrippedAdoption = true,
                allowResumeInitialLoad = true
            )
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
            loadedTitle = null
            adoptedMedia = null
            pendingUri = null
            pendingStationId = null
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
        captureCorrelatedTransition(
            allowStrippedAdoption = true,
            allowResumeInitialLoad = true
        )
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

    fun isRemotePlaying(): Boolean =
        if (pendingUri != null || pendingStop || pendingPlay || (awaitingFormat != null && loadedUri != null)) {
            remoteShouldPlay
        } else remoteInPlayMode()

    internal fun isOwnedRemoteMedia(client: RemoteMediaClient, info: MediaInfo? = client.mediaInfo): Boolean {
        val owner = info?.customData?.optString(CUSTOM_OWNER)
        if (PhoneCastPolicy.ownsRemoteMedia(owner)) return true
        if (!owner.isNullOrBlank()) return false
        return isValidAdoptedMedia(client, info)
    }

    internal fun adoptedStationInfo(client: RemoteMediaClient?): Pair<String?, String?>? {
        if (client == null) return null
        val record = adoptedMedia ?: return null
        if (!isValidAdoptedMedia(client, client.mediaInfo)) return null
        return record.stationId to record.title
    }

    private fun isValidAdoptedMedia(client: RemoteMediaClient, info: MediaInfo?): Boolean {
        val record = adoptedMedia ?: return false
        if (record.attachmentGeneration != attachmentGeneration || record.client !== client) return false
        if (info == null) return false
        val owner = info.customData?.optString(CUSTOM_OWNER)
        if (!owner.isNullOrBlank()) return false
        if (info.contentId != record.uri) return false
        val statusItemId = client.mediaStatus?.currentItemId?.takeIf { it != 0 }
        if (record.mediaItemId != null && statusItemId != null && statusItemId != record.mediaItemId) {
            return false
        }
        return true
    }

    private fun syncAdoptedMedia(client: RemoteMediaClient) {
        val record = adoptedMedia ?: return
        val info = client.mediaInfo
        if (!isValidAdoptedMedia(client, info)) {
            adoptedMedia = null
            return
        }
        val statusItemId = client.mediaStatus?.currentItemId?.takeIf { it != 0 }
        if (record.mediaItemId == null && statusItemId != null) {
            adoptedMedia = record.copy(mediaItemId = statusItemId)
        }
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
                intentEpoch += 1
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

    private fun captureCorrelatedTransition(
        allowStrippedAdoption: Boolean,
        allowResumeInitialLoad: Boolean
    ) {
        if (attachedSession != null && attachedSession === userEndedSession) return
        val uri = pendingUri ?: loadedUri ?: return
        val stationId = pendingStationId ?: loadedStationId
        val title = loadedTitle ?: remoteClient?.mediaInfo?.metadata?.getString(MediaMetadata.KEY_TITLE)
        val shouldPlay = isRemotePlaying() || remoteShouldPlay
        val existing = freshCorrelatedTransition()
        if (existing != null && existing.intentEpoch == intentEpoch) {
            correlatedTransition = existing.copy(
                uri = uri,
                stationId = stationId ?: existing.stationId,
                title = title ?: existing.title,
                shouldPlay = shouldPlay,
                allowStrippedAdoption = existing.allowStrippedAdoption || allowStrippedAdoption,
                allowResumeInitialLoad = existing.allowResumeInitialLoad || allowResumeInitialLoad
            )
            return
        }
        correlatedTransition = CorrelatedTransition(
            sourceSession = attachedSession,
            uri = uri,
            stationId = stationId,
            title = title,
            shouldPlay = shouldPlay,
            intentEpoch = intentEpoch,
            createdAtMs = clockMs(),
            allowStrippedAdoption = allowStrippedAdoption,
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

    private fun attach(session: CastSession, authSource: LoadAuthSource = LoadAuthSource.NONE) {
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
        loadedTitle = null
        adoptedMedia = null
        pendingUri = null
        pendingStationId = null
        requestGeneration += 1
        attachmentGeneration += 1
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
                    syncAdoptedMedia(client)
                    val status = client.mediaStatus
                    val receiverIdle = status?.playerState == MediaStatus.PLAYER_STATE_IDLE ||
                        (status == null && client.mediaInfo == null &&
                            runCatching { !client.hasMediaSession() }.getOrDefault(false))
                    if (unconfirmedStop && pendingUri == null && !pendingStop && receiverIdle) {
                        loadedUri = null
                        loadedStationId = null
                        loadedTitle = null
                        adoptedMedia = null
                        remoteShouldPlay = false
                    } else {
                        // Same-attachment recovery when onDeviceNameChanged() is followed by empty/idle or stripped receiver.
                        val transition = freshCorrelatedTransition()
                        if (transition != null &&
                            transition.allowResumeInitialLoad &&
                            pendingUri == null &&
                            !pendingStop &&
                            receiverIdle &&
                            status?.idleReason != MediaStatus.IDLE_REASON_ERROR
                        ) {
                            loadedUri = null
                            loadedStationId = null
                            loadedTitle = null
                            adoptedMedia = null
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
                            loadedTitle = null
                            adoptedMedia = null
                            pendingPlay = false
                            remoteShouldPlay = false
                            onMessage("Could not play this station on the Cast device.")
                            if (resumePhone) {
                                localController()?.takeIf { !it.playWhenReady }?.play()
                            }
                        } else if (!pendingPlay || state == MediaStatus.PLAYER_STATE_IDLE) {
                            pendingPlay = false
                            remoteShouldPlay = remoteInPlayMode()
                        }
                    }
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
        if (hasMedia) {
            adoptOwnedRemoteMedia(client, requestGeneration)
            if (loadedUri != null) remoteShouldPlay = remoteInPlayMode()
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
        loadedTitle = null
        adoptedMedia = null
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
        onLocalPlaybackChanged()
    }

    private fun adoptOwnedRemoteMedia(client: RemoteMediaClient, generation: Int) {
        if (!active || remoteClient !== client || generation != requestGeneration ||
            pendingUri != null || pendingStop) return
        val info = client.mediaInfo ?: return
        val custom = info.customData
        val owner = custom?.optString(CUSTOM_OWNER)
        if (PhoneCastPolicy.ownsRemoteMedia(owner)) {
            if (loadedUri != null) return
            adoptedMedia = null
            loadedUri = info.contentId
            loadedStationId = custom?.optString(CUSTOM_STATION_ID)?.takeIf { it.isNotBlank() }
            loadedTitle = info.metadata?.getString(MediaMetadata.KEY_TITLE)?.takeIf { it.isNotBlank() }
            mayLoadForSession = true
            remoteShouldPlay = remoteInPlayMode()
            correlatedTransition = null
            return
        }
        if (!owner.isNullOrBlank()) return
        // Stripped customData adoption requires a strictly correlated transition with matching URI.
        val transition = freshCorrelatedTransition() ?: return
        if (!transition.allowStrippedAdoption || info.contentId != transition.uri) return
        val stationId = transition.stationId
        val title = info.metadata?.getString(MediaMetadata.KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: transition.title
        adoptedMedia = AdoptedMediaRecord(
            attachmentGeneration = attachmentGeneration,
            client = client,
            mediaItemId = client.mediaStatus?.currentItemId?.takeIf { it != 0 },
            uri = info.contentId,
            stationId = stationId,
            title = title
        )
        loadedUri = info.contentId
        loadedStationId = stationId
        loadedTitle = title
        mayLoadForSession = true
        remoteShouldPlay = remoteInPlayMode()
        correlatedTransition = null
        recoveryLoadAllowedGeneration = null
    }

    private fun relinquishForeignRemoteMedia(client: RemoteMediaClient): Boolean {
        if (pendingUri != null || pendingStop || loadedUri == null) return false
        val info = client.mediaInfo ?: return false
        if (isOwnedRemoteMedia(client, info)) return false
        loadedUri = null
        loadedStationId = null
        loadedTitle = null
        adoptedMedia = null
        mayLoadForSession = false
        return true
    }

    private fun loadCurrentStation(
        forceReload: Boolean = false,
        explicitAction: Boolean = false
    ) {
        val client = remoteClient ?: return
        syncAdoptedMedia(client)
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
        val station = currentStation() ?: return
        val local = localController() ?: return
        val localItem = local.currentMediaItem ?: return
        val itemStation = localItem.mediaId.let(Station::idFromMediaId)
        if (itemStation != station.id) return
        val uri = localItem.localConfiguration?.uri?.toString() ?: station.stream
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
        val hasRecoveryGrant = recoveryLoadAllowedGeneration == attachmentGeneration && matchingTransition != null

        if (!isExplicitOrPickerLoad && !hasRecoveryGrant) {
            return
        }

        val shouldLoad = forceReload || requestedChange ||
            (mayLoadForSession && loadedUri == null && (isExplicitOrPickerLoad || hasRecoveryGrant))
        if (!shouldLoad || (uri == pendingUri && station.id == pendingStationId)) return

        val variantLabel = station.variants().firstOrNull { it.url == uri }?.label.orEmpty()
        val selectedAudio = local.currentTracks?.groups.orEmpty().firstNotNullOfOrNull { group ->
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

        val loadIntentEpoch = intentEpoch
        val previousLocalPlaying = localController()?.playWhenReady == true
        val initialLoad = loadedUri == null
        val transferWantsPlay = matchingTransition?.shouldPlay == true
        val autoplay = if (initialLoad) (previousLocalPlaying || transferWantsPlay || explicitPlay) else remoteShouldPlay
        val shouldPlayAfterLoad: (Boolean) -> Boolean = { phoneWantsPlay ->
            if (intentEpoch != loadIntentEpoch) false
            else if (initialLoad && phoneWantsPlay != previousLocalPlaying) phoneWantsPlay
            else remoteShouldPlay && (!initialLoad || phoneWantsPlay || transferWantsPlay || explicitPlay)
        }
        remoteShouldPlay = autoplay
        val token = ++requestGeneration
        pendingPlay = false
        pendingStop = false
        unconfirmedStop = false
        pendingUri = uri
        pendingStationId = station.id
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
            putString(MediaMetadata.KEY_TITLE, station.name)
            if (station.genre.isNotBlank()) putString(MediaMetadata.KEY_SUBTITLE, station.genre)
        }
        val mediaInfo = MediaInfo.Builder(uri)
            .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
            .setContentType(contentType)
            .setMetadata(metadata)
            .setCustomData(JSONObject().put(CUSTOM_OWNER, PhoneCastPolicy.OWNER_MARKER)
                .put(CUSTOM_STATION_ID, station.id))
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
            if (!active) {
                pendingUri = null
                pendingStationId = null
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
            correlatedTransition = null
            if (result.status.isSuccess) {
                lease?.close()
                adoptedMedia = null
                loadedUri = uri
                loadedStationId = station.id
                loadedTitle = station.name
                failedUri = null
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
                        loadedTitle = null
                        failedUri = uri
                        remoteShouldPlay = false
                    } else if (shouldPlay) {
                        pendingPlay = true
                        client.play()
                        if (client.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_PLAYING) {
                            pendingPlay = false
                        }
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
                    loadedTitle = null
                    adoptedMedia = null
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
        requestGeneration += 1
        attachmentGeneration += 1
        loadedUri = null
        loadedStationId = null
        loadedTitle = null
        adoptedMedia = null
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
        if (attachedSession != null && session !== attachedSession) return
        if (session === userEndedSession) {
            userEndedSession = null
            correlatedTransition = null
            clearRemote()
            return
        }
        // Generic session end preserves play intent ONLY for immediate manual re-selection
        // (never authorizes stripped customData adoption or passive resume auto-load).
        if (loadedUri != null && freshCorrelatedTransition() == null) {
            captureCorrelatedTransition(
                allowStrippedAdoption = false,
                allowResumeInitialLoad = false
            )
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
        const val TRANSFER_TTL_MS = 30_000L
        const val STATUS_RETRY_DELAY_MS = 1_000L
        const val STATUS_WATCHDOG_MS = 2_500L
        const val MAX_STATUS_RETRIES = 1

        private fun defaultDelayedScheduler(): (Long, () -> Unit) -> () -> Unit = { delayMs, task ->
            val handler = Handler(Looper.getMainLooper())
            val runnable = Runnable { task() }
            handler.postDelayed(runnable, delayMs)
            val cancel: () -> Unit = { handler.removeCallbacks(runnable) }
            cancel
        }
    }
}
