package net.mspanc.twinsenradio.phone

import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import net.mspanc.twinsenradio.App
import net.mspanc.twinsenradio.data.ListeningTimeTracker
import net.mspanc.twinsenradio.data.Prefs
import net.mspanc.twinsenradio.data.Station
import net.mspanc.twinsenradio.data.StationRepository
import net.mspanc.twinsenradio.playback.MetadataFactory
import net.mspanc.twinsenradio.playback.PlaybackStatusBus
import net.mspanc.twinsenradio.playback.RadioService

@OptIn(UnstableApi::class)
class PhoneApp : App() {
    override fun handleRemoteMediaButton(event: android.view.KeyEvent): Boolean =
        PhoneCastRouting.get(this).mediaButton(event)

    override fun onCreate() {
        super.onCreate()
        PhoneCastRouting.get(this)
    }
}

/** The single owner survives activity navigation and output-picker background events. */
@UnstableApi
class PhoneCastRouting private constructor(private val context: Context) {
    val listeners = mutableSetOf<() -> Unit>()
    private var local: MediaController? = null
    private val prefs = Prefs(context)
    private val repo = StationRepository.get(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeningTracker = ListeningTimeTracker(
        onAccumulated = { stationId, deltaMs -> prefs.addListeningTimeMs(stationId, deltaMs) },
        nowMs = { android.os.SystemClock.elapsedRealtime() }
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val castMetadataPoller = PhoneCastMetadataPoller(
        context = context,
        scope = scope,
        onMetadataUpdated = {
            if (controller.isCasting() && controller.pendingTargetStationId() == null) {
                controller.sendNowPlayingUpdate(nowPlayingPayload())
            }
            listeners.toList().forEach { it() }
        }
    )
    val controller = PhoneCastController(
        activity = context,
        localController = { local },
        currentStation = { local?.currentMediaItem?.mediaId?.let(repo::byMediaId) },
        onMessage = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
        onPlaybackChanged = ::changed,
        handoffLease = { PhoneCastHandoffLease.connect(context) },
        nowPlayingSnapshot = ::nowPlayingPayload,
        stationById = repo::byId
    )
    private val native = PhoneCastNativeSession(
        context = context,
        ownsMedia = { controller.isCasting() },
        playing = { controller.isRemotePlaying() },
        toggle = { controller.toggleRemotePlayback() },
        ownsRemoteClient = { client -> client != null && controller.isOwnedRemoteMedia(client) },
        onDeviceChanged = {
            controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.DEVICE_OR_APP_CHANGED)
            changed()
        },
        onUserEndedCast = {
            speakerCoordinator.interruptForSupersedingAction()
            controller.onUserEndedCast()
        }
    )

    internal data class FullSpeakerSnapshot(
        val owned: Boolean,
        val session: CastSession?,
        val controllerId: String?,
        val state: PhoneCastSpeakerState.Snapshot,
        val selectableMr2Count: Int,
        val deselectableMr2Count: Int,
        val axDiscoveredCount: Int,
        val selectedAxId: String? = null
    )

    private var dialogObserverCount = 0
    private var coordinatorActiveDiscovery = false
    private var activeScanCallbackRegistered = false
    private var mr2Bridge: Any? = null

    private val activeScanCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) {
            val dyn = route.mediaRouteDescriptor?.isDynamicGroupRoute == true || route.id.endsWith("-groupRoute")
            if (dyn) {
                PhoneDiagnosticLog.record(
                    "CastAX",
                    "routeAdded route=${PhoneDiagnosticLog.redactIdentity(route.id)} dynamicGroup=true selected=${route.isSelected}"
                )
            }
            onSpeakerEnvironmentUpdated()
        }
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
            val dyn = route.mediaRouteDescriptor?.isDynamicGroupRoute == true || route.id.endsWith("-groupRoute")
            if (dyn) {
                PhoneDiagnosticLog.record(
                    "CastAX",
                    "routeRemoved route=${PhoneDiagnosticLog.redactIdentity(route.id)} dynamicGroup=true"
                )
            }
            onSpeakerEnvironmentUpdated()
        }
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = onSpeakerEnvironmentUpdated()
        override fun onRouteVolumeChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = onSpeakerEnvironmentUpdated()
        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
            PhoneDiagnosticLog.record(
                "CastAX",
                "routeSelected route=${PhoneDiagnosticLog.redactIdentity(route.id)} reason=$reason"
            )
            onSpeakerEnvironmentUpdated()
        }
    }

    internal val speakerCoordinator: PhoneCastSpeakerCoordinator = PhoneCastSpeakerCoordinator(
        gateway = object : PhoneCastSpeakerCoordinator.Gateway {
            override fun readSnapshot(): PhoneCastSpeakerCoordinator.EnvironmentSnapshot {
                val full = readSpeakerSnapshot()
                val session = full.session
                val rawSession = controller.currentRawCastSession()
                val rawToken = rawSession?.let(System::identityHashCode) ?: 0
                val deviceId = runCatching { session?.castDevice?.deviceId }.getOrNull()
                return PhoneCastSpeakerCoordinator.EnvironmentSnapshot(
                    owned = full.owned,
                    sessionToken = System.identityHashCode(session),
                    deviceId = deviceId,
                    isRemotePlaying = controller.isRemotePlaying(),
                    controllerId = full.controllerId,
                    activeSpeakers = full.state.activeSpeakers,
                    addableSpeakers = full.state.addableSpeakers,
                    isMigrationTargetSession = controller.isConfirmedMigrationSession(session),
                    isIndividualMembershipKnown = full.state.isIndividualMembershipKnown,
                    rawCastSessionToken = rawToken,
                    endedCastSessionTokens = controller.endedSessionTokens(),
                    plannedMigrationActive = controller.hasActivePlannedMigration()
                )
            }

            override fun selectMr2Route(controllerId: String, routeId: String): Boolean {
                if (Build.VERSION.SDK_INT < 30) return false
                return (mr2Bridge as? SharedMr2Bridge)?.addSpeaker(controllerId, routeId) == true
            }

            override fun deselectMr2Route(controllerId: String, routeId: String): Boolean {
                if (Build.VERSION.SDK_INT < 30) return false
                return (mr2Bridge as? SharedMr2Bridge)?.removeSpeaker(controllerId, routeId) == true
            }

            override fun preparePlannedMigration(
                targetAliases: Set<String>,
                targetName: String,
                deadlineMs: Long
            ): Boolean = controller.preparePlannedMigration(targetAliases, targetName, deadlineMs)

            override fun cancelPlannedMigration() {
                controller.cancelPlannedMigration()
            }

            override fun selectAxRoute(routeId: String): Boolean = selectVerifiedAxRoute(routeId)

            override fun endCastForLocalHandoff(): Boolean =
                controller.endCastSessionWithGuard(true) {
                    CastContext.getSharedInstance(context).sessionManager.endCurrentSession(true)
                }

            override fun startLocalPlayback(stationId: String): Boolean {
                val targetStation = repo.byId(stationId) ?: return false
                val player = local ?: return false
                val browseParent = prefs.activeBrowseParent.ifBlank { RadioService.NODE_ALL }
                val started = startLocalStationPlayback(targetStation, player, browseParent)
                if (started) {
                    speakerCoordinator.onLocalHandoffPlaybackUpdate(
                        isActuallyPlaying = runCatching { player.isPlaying }.getOrDefault(false),
                        playbackState = player.playbackState,
                        playWhenReady = player.playWhenReady,
                        hasError = player.playerError != null,
                        currentStationId = player.currentMediaItem?.mediaId?.let(Station::idFromMediaId)
                    )
                }
                return started
            }

            override fun setActiveDiscoveryEnabled(enabled: Boolean) {
                coordinatorActiveDiscovery = enabled
                syncDiscoveryObservers()
            }

            override fun onStateChanged() {
                listeners.toList().forEach { it() }
            }

            override fun onUserNotice(message: String, isError: Boolean) {
                if (dialogObserverCount <= 0) {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
        },
        scheduleDelayed = { delayMs, task ->
            val runnable = Runnable { task() }
            mainHandler.postDelayed(runnable, delayMs)
            val cancel: () -> Unit = { mainHandler.removeCallbacks(runnable) }
            cancel
        }
    )

    private val routeCallback = object : MediaRouter.Callback() {
        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
            controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
            native.sync()
            onSpeakerEnvironmentUpdated()
        }

        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
            if (route.isSelected) {
                controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
                native.sync()
                onSpeakerEnvironmentUpdated()
            }
        }
    }
    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            controller.onLocalPlaybackChanged()
            val stationId = player.currentMediaItem?.mediaId?.let(Station::idFromMediaId)
            speakerCoordinator.onLocalHandoffPlaybackUpdate(
                isActuallyPlaying = runCatching { player.isPlaying }.getOrDefault(false),
                playbackState = player.playbackState,
                playWhenReady = player.playWhenReady,
                hasError = player.playerError != null,
                currentStationId = stationId
            )
        }
    }

    init {
        val pending = MediaController.Builder(context,
            SessionToken(context, ComponentName(context, RadioService::class.java))).buildAsync()
        pending.addListener({
            try {
                local = pending.get().also { it.addListener(playerListener) }
                controller.onLocalPlaybackChanged()
            } catch (error: Exception) {
                android.util.Log.e("PhoneCastRouting", "Local session unavailable", error)
            }
        }, ContextCompat.getMainExecutor(context))
        runCatching {
            val selector = CastContext.getSharedInstance(context).mergedSelector
            if (selector != null) {
                MediaRouter.getInstance(context).addCallback(selector, routeCallback)
            }
        }
        scope.launch {
            combine(
                PlaybackStatusBus.stationId,
                PlaybackStatusBus.nowPlaying,
                PlaybackStatusBus.coverArtUrl,
                PlaybackStatusBus.trackInfo,
                PlaybackStatusBus.onAir
            ) { _, _, _, _, _ -> Unit }.collect {
                if (controller.isCasting()) {
                    controller.sendNowPlayingUpdate(nowPlayingPayload())
                }
            }
        }
        controller.onStart()
    }

    internal fun registerSpeakerDialogObserver() {
        dialogObserverCount += 1
        syncDiscoveryObservers()
    }

    internal fun unregisterSpeakerDialogObserver() {
        dialogObserverCount = (dialogObserverCount - 1).coerceAtLeast(0)
        syncDiscoveryObservers()
    }

    private fun syncDiscoveryObservers() {
        val needDiscovery = dialogObserverCount > 0 || coordinatorActiveDiscovery
        if (needDiscovery) {
            if (!activeScanCallbackRegistered) {
                runCatching {
                    val selector = CastContext.getSharedInstance(context).mergedSelector
                    if (selector != null) {
                        MediaRouter.getInstance(context).addCallback(
                            selector,
                            activeScanCallback,
                            MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN
                        )
                        activeScanCallbackRegistered = true
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 30 && mr2Bridge == null) {
                runCatching {
                    val bridge = SharedMr2Bridge(context) { onSpeakerEnvironmentUpdated() }
                    bridge.start()
                    mr2Bridge = bridge
                }
            }
        } else {
            if (activeScanCallbackRegistered) {
                runCatching { MediaRouter.getInstance(context).removeCallback(activeScanCallback) }
                activeScanCallbackRegistered = false
            }
            if (Build.VERSION.SDK_INT >= 30) {
                runCatching { (mr2Bridge as? SharedMr2Bridge)?.stop() }
            }
            mr2Bridge = null
        }
    }

    private fun onSpeakerEnvironmentUpdated() {
        speakerCoordinator.onEnvironmentChanged()
        listeners.toList().forEach { it() }
    }

    private fun currentOwnedSession(): CastSession? = runCatching {
        val session = CastContext.getSharedInstance(context).sessionManager.currentCastSession ?: return null
        val remote = session.remoteMediaClient ?: return null
        val state = remote.mediaStatus?.playerState
        val owns = PhoneCastPolicy.ownsRemoteMedia(remote.mediaInfo?.customData?.optString("app")) ||
            controller.isOwnedRemoteMedia(remote)
        session.takeIf {
            it.isConnected &&
                state in listOf(
                    MediaStatus.PLAYER_STATE_PLAYING,
                    MediaStatus.PLAYER_STATE_PAUSED,
                    MediaStatus.PLAYER_STATE_BUFFERING
                ) &&
                owns &&
                it.volume.isFinite()
        }
    }.getOrNull()

    internal fun readSpeakerSnapshot(explicitSession: CastSession? = null, explicitOwned: Boolean? = null): FullSpeakerSnapshot {
        val session = explicitSession ?: currentOwnedSession()
        val owned = explicitOwned ?: (session != null)
        val deviceId = runCatching { session?.castDevice?.deviceId }.getOrNull()
        val deviceName = runCatching { session?.castDevice?.friendlyName }.getOrNull()

        val discoveredAx = mutableListOf<PhoneCastSpeakerState.RouteRecord>()
        val verifiedAxMemberIds = linkedSetOf<String>()
        var selectedAxId: String? = null
        runCatching {
            val router = MediaRouter.getInstance(context)
            val selector = runCatching { CastContext.getSharedInstance(context).mergedSelector }.getOrNull()
            val selected = router.selectedRoute
            if (!selected.isDefault) {
                selectedAxId = selected.id
                val verifiedSelectedCast = owned &&
                    selector != null &&
                    selected.matchesSelector(selector)
                if (verifiedSelectedCast) {
                    verifiedAxMemberIds.add(selected.id)
                    selected.mediaRouteDescriptor?.deduplicationIds?.forEach { dupId ->
                        if (dupId.isNotBlank()) verifiedAxMemberIds.add(dupId)
                    }
                }
            }
            router.routes.forEach { route ->
                if (!route.isDefault && route.isEnabled &&
                    (selector != null && route.matchesSelector(selector))
                ) {
                    discoveredAx.add(axRouteToRecord(route, isSelected = route.id == selectedAxId))
                }
            }
        }

        var activeMr2ControllerId: String? = null
        var selectedMr2 = emptyList<PhoneCastSpeakerState.RouteRecord>()
        var deselectableIds = emptySet<String>()
        var selectableMr2 = emptyList<PhoneCastSpeakerState.RouteRecord>()

        if (Build.VERSION.SDK_INT >= 30) {
            (mr2Bridge as? SharedMr2Bridge)?.snapshot(deviceId, verifiedAxMemberIds)?.let { snap ->
                activeMr2ControllerId = snap.controllerId
                selectedMr2 = snap.selected
                deselectableIds = snap.deselectableIds
                selectableMr2 = snap.selectable
            }
        }

        val state = PhoneCastSpeakerState.build(
            selectedMr2 = selectedMr2,
            deselectableIds = deselectableIds,
            selectableMr2 = selectableMr2,
            discoveredAx = discoveredAx,
            selectedAxId = selectedAxId,
            fallbackActiveName = deviceName,
            fallbackActiveId = deviceId
        )
        return FullSpeakerSnapshot(
            owned = owned,
            session = session,
            controllerId = activeMr2ControllerId,
            state = state,
            selectableMr2Count = selectableMr2.size,
            deselectableMr2Count = deselectableIds.size,
            axDiscoveredCount = discoveredAx.size,
            selectedAxId = selectedAxId
        )
    }

    internal fun selectVerifiedAxRoute(routeId: String): Boolean = runCatching {
        val router = MediaRouter.getInstance(context)
        val selector = CastContext.getSharedInstance(context).mergedSelector ?: return false
        val matches = router.routes.filter {
            !it.isDefault && it.isEnabled && it.matchesSelector(selector) && it.id == routeId
        }
        val target = matches.singleOrNull() ?: return false
        PhoneDiagnosticLog.record("CastSpeakers", "switchTo=${PhoneDiagnosticLog.redactIdentity(target.id)}")
        target.select()
        true
    }.getOrDefault(false)

    internal fun setVerifiedMemberVolume(
        controllerId: String?,
        memberRouteId: String,
        writableAxRouteId: String,
        value: Int
    ): Boolean = runCatching {
        val router = MediaRouter.getInstance(context)
        val selector = CastContext.getSharedInstance(context).mergedSelector ?: return false
        val selected = router.selectedRoute
        if (selected.isDefault) return false
        val isVerifiedActive = selected.id == writableAxRouteId ||
            (Build.VERSION.SDK_INT >= 30 && controllerId != null &&
                (mr2Bridge as? SharedMr2Bridge)?.hasSelectedRoute(controllerId, memberRouteId) == true)
        if (!isVerifiedActive) return false
        val target = router.routes.filter { route ->
            !route.isDefault &&
                route.isEnabled &&
                route.matchesSelector(selector) &&
                route.id == writableAxRouteId &&
                route.volumeHandling == MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE &&
                route.volumeMax > 0
        }.singleOrNull() ?: return false
        val clamped = value.coerceIn(0, target.volumeMax)
        target.requestSetVolume(clamped)
        true
    }.getOrDefault(false)

    internal fun activeCastMetadata(stationId: String?): PhoneCastMetadataPoller.CastPolledMetadata? {
        if (stationId.isNullOrBlank()) return null
        if (!controller.isCasting() || controller.pendingTargetStationId() != null) return null
        return castMetadataPoller.snapshotFor(stationId, controller.activeLoadedUri())
    }

    internal fun activeCastQuality(stationId: String?): String? {
        if (stationId.isNullOrBlank()) return null
        if (!controller.isCasting() || controller.pendingTargetStationId() != null) return null
        val loadedUri = controller.activeLoadedUri()
        castMetadataPoller.snapshotFor(stationId, loadedUri)?.qualityLabel?.let { return it }
        val station = repo.byId(stationId) ?: return null
        val variant = loadedUri?.let { u -> station.variants().firstOrNull { it.url == u } }
        return PhoneCastMetadataPoller.formatQuality(
            PhoneCastMetadataPoller.codecFromContentType(
                loadedUri?.let { PhoneCastPolicy.contentType(it, variant?.label.orEmpty()) }
            ),
            variant?.kbps ?: 0
        )
    }

    private fun nowPlayingPayload(): PhoneCastController.NowPlayingCastPayload? {
        val stationId = controller.activeLoadedStationId()
            ?: PlaybackStatusBus.stationId.value
            ?: local?.currentMediaItem?.mediaId?.let(Station::idFromMediaId)
            ?: return null
        val station = repo.byId(stationId) ?: return null
        val loadedUri = controller.activeLoadedUri()
        val polled = castMetadataPoller.snapshotFor(station.id, loadedUri)
        val busMatchesStation = PlaybackStatusBus.stationId.value == station.id
        val polledTrack = polled?.nowPlaying
        val busTrack = if (busMatchesStation) {
            PlaybackStatusBus.nowPlaying.value.takeUnless { PlaybackStatusBus.joining() }
        } else null
        // When the poller has observed a track, never borrow mismatched artwork/album from the paused local bus.
        val busMatchesPolledTrack = busMatchesStation &&
            (polledTrack == null || (busTrack != null && busTrack.raw == polledTrack.raw))
        val nowPlaying = polledTrack ?: busTrack
        val trackInfo = if (polledTrack != null) {
            polled.trackInfo ?: if (busMatchesPolledTrack) PlaybackStatusBus.trackInfo.value else null
        } else if (busMatchesStation) {
            PlaybackStatusBus.trackInfo.value
        } else null
        val onAir = if (busMatchesStation) PlaybackStatusBus.onAir.value else null
        val text = MetadataFactory.forPhone(
            nowPlaying,
            trackInfo,
            onAir,
            prefs.presentation,
            prefs.enrichWithYear
        )
        val onlineArt = prefs.onlineArtworkEnabled
        val explicitlyCleared = polled?.artworkExplicitlyCleared == true
        val artworkUrl = listOfNotNull(
            if (onlineArt && !explicitlyCleared) polled?.coverArtUrl else null,
            if (onlineArt && !explicitlyCleared) trackInfo?.artworkUrl else null,
            if (onlineArt && !explicitlyCleared && busMatchesPolledTrack) PlaybackStatusBus.coverArtUrl.value else null,
            station.logoUrl,
            station.standbyArtUrl
        ).firstOrNull { it.trim().startsWith("https://", ignoreCase = true) }
        val subtitle = listOfNotNull(
            trackInfo?.album?.takeIf { it.isNotBlank() },
            trackInfo?.year?.takeIf { it > 0 }?.toString(),
            onAir?.name?.takeIf { it.isNotBlank() }
        ).joinToString(" • ").ifBlank { null }
        val variant = loadedUri?.let { u -> station.variants().firstOrNull { it.url == u } }
        val streamQuality = polled?.qualityLabel
            ?: PhoneCastMetadataPoller.formatQuality(
                PhoneCastMetadataPoller.codecFromContentType(
                    loadedUri?.let { PhoneCastPolicy.contentType(it, variant?.label.orEmpty()) }
                ),
                variant?.kbps ?: 0
            )
            ?: if (busMatchesStation) PlaybackStatusBus.quality.value?.technicalLabel()?.takeIf { it.isNotBlank() } else null
        return PhoneCastController.NowPlayingCastPayload(
            stationId = station.id,
            stationName = station.name,
            title = text.title.ifBlank { station.name },
            artist = text.artist.ifBlank { station.genre.ifBlank { null } },
            subtitle = subtitle,
            artworkUrl = artworkUrl,
            streamQuality = streamQuality
        )
    }

    private fun changed() {
        native.sync()
        val castingAndPlaying = controller.isCasting() &&
            controller.isRemotePlaying() &&
            controller.pendingTargetStationId() == null
        val castStation = controller.activeLoadedStationId()?.let(repo::byId)
        castMetadataPoller.sync(castingAndPlaying, castStation, controller.activeLoadedUri())
        if (controller.isCasting() && controller.pendingTargetStationId() == null) {
            controller.sendNowPlayingUpdate(nowPlayingPayload())
        }
        val castStationId = if (controller.isCasting() && controller.isRemotePlaying()) {
            displaySnapshot()?.stationId
        } else null
        listeningTracker.update(castStationId)
        speakerCoordinator.onEnvironmentChanged()
        listeners.toList().forEach { it() }
    }

    fun notification(): Notification = native.notification()
    internal fun nowPlayingSummary(): PhoneCastController.NowPlayingCastPayload? = nowPlayingPayload()

    internal fun playLocallyFromCast(): Boolean {
        val targetStationId = displaySnapshot()?.stationId ?: controller.activeLoadedStationId()
        val targetStation = targetStationId?.let(repo::byId) ?: return false
        if (local == null) return false
        return speakerCoordinator.requestLocalHandoff(targetStation.id, targetStation.name)
    }

    internal fun displaySnapshot(): PhoneCastNativeSession.DisplaySnapshot? {
        val snapshot = native.displaySnapshot() ?: return null
        val pendingId = controller.pendingTargetStationId() ?: return snapshot
        if (pendingId == snapshot.stationId) return snapshot
        val pendingStation = repo.byId(pendingId)
        return snapshot.copy(
            title = pendingStation?.name ?: snapshot.title,
            stationId = pendingId
        )
    }
    fun action(value: String?) = native.action(value)
    fun mediaButton(event: android.view.KeyEvent): Boolean = native.mediaButton(event)

    @RequiresApi(30)
    private class SharedMr2Bridge(
        context: Context,
        private val onChanged: () -> Unit
    ) {
        data class Mr2Snapshot(
            val controllerId: String,
            val selected: List<PhoneCastSpeakerState.RouteRecord>,
            val deselectableIds: Set<String>,
            val selectable: List<PhoneCastSpeakerState.RouteRecord>
        )

        private val router = MediaRouter2.getInstance(context)
        private val executor = ContextCompat.getMainExecutor(context)
        private var lastLoggedControllerSig: String? = null
        private val routeCallback = object : MediaRouter2.RouteCallback() {
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesAdded(routes: List<MediaRoute2Info>) = onChanged()
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesRemoved(routes: List<MediaRoute2Info>) = onChanged()
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesChanged(routes: List<MediaRoute2Info>) = onChanged()
            override fun onRoutesUpdated(routes: List<MediaRoute2Info>) = onChanged()
        }
        private val controllerCallback = object : MediaRouter2.ControllerCallback() {
            override fun onControllerUpdated(controller: MediaRouter2.RoutingController) {
                logControllerState("onControllerUpdated", controller)
                onChanged()
            }
        }
        private val transferCallback = object : MediaRouter2.TransferCallback() {
            override fun onTransfer(
                oldController: MediaRouter2.RoutingController,
                newController: MediaRouter2.RoutingController
            ) {
                val sel = PhoneDiagnosticLog.redactIdList(newController.selectedRoutes.map(MediaRoute2Info::getId))
                PhoneDiagnosticLog.record(
                    "MR2",
                    "onTransfer oldController=${PhoneDiagnosticLog.redactIdentity(oldController.id)} " +
                        "newController=${PhoneDiagnosticLog.redactIdentity(newController.id)} selected=$sel"
                )
                lastLoggedControllerSig = null
                onChanged()
            }

            override fun onTransferFailure(requestedRoute: MediaRoute2Info) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "onTransferFailure route=${PhoneDiagnosticLog.redactIdentity(requestedRoute.id)}"
                )
                onChanged()
            }

            override fun onStop(controller: MediaRouter2.RoutingController) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "onStop stoppedController=${PhoneDiagnosticLog.redactIdentity(controller.id)}"
                )
                lastLoggedControllerSig = null
                onChanged()
            }
        }

        private fun logControllerState(event: String, ctrl: MediaRouter2.RoutingController) {
            if (ctrl.isReleased || ctrl.selectedRoutes.all(MediaRoute2Info::isSystemRoute)) return
            val selIds = ctrl.selectedRoutes.map(MediaRoute2Info::getId)
            val deselIds = ctrl.deselectableRoutes.map(MediaRoute2Info::getId)
            val selCount = ctrl.selectableRoutes.size
            val sig = "${ctrl.id}|${selIds.joinToString(",")}|${deselIds.joinToString(",")}|$selCount"
            if (sig == lastLoggedControllerSig) return
            lastLoggedControllerSig = sig
            PhoneDiagnosticLog.record(
                "MR2",
                "$event controller=${PhoneDiagnosticLog.redactIdentity(ctrl.id)} selected=${PhoneDiagnosticLog.redactIdList(selIds)} " +
                    "deselectable=${PhoneDiagnosticLog.redactIdList(deselIds)} selectableCount=$selCount"
            )
        }

        fun start() {
            val pref = RouteDiscoveryPreference.Builder(
                listOf("com.google.android.gms.cast.CATEGORY_CAST/${PhoneCastOptionsProvider.RECEIVER_APPLICATION_ID}"),
                true
            ).build()
            router.registerRouteCallback(executor, routeCallback, pref)
            router.registerControllerCallback(executor, controllerCallback)
            router.registerTransferCallback(executor, transferCallback)
        }

        fun stop() {
            runCatching { router.unregisterRouteCallback(routeCallback) }
            runCatching { router.unregisterControllerCallback(controllerCallback) }
            runCatching { router.unregisterTransferCallback(transferCallback) }
            lastLoggedControllerSig = null
        }

        private fun activeController(
            deviceId: String?,
            verifiedAxMemberIds: Set<String>
        ): MediaRouter2.RoutingController? {
            val nonSystem = router.controllers.filterNot {
                it.isReleased || it.selectedRoutes.all(MediaRoute2Info::isSystemRoute)
            }
            if (nonSystem.isEmpty()) return null
            val candidates = nonSystem.map { ctrl ->
                val hasCastFeat = ctrl.selectedRoutes.any { route ->
                    route.features.any { it.startsWith("com.google.android.gms.cast.CATEGORY_CAST") }
                }
                PhoneCastSpeakerState.Mr2ControllerCandidate(
                    controllerId = ctrl.id,
                    selectedRouteIds = ctrl.selectedRoutes.map(MediaRoute2Info::getId),
                    hasCastFeature = hasCastFeat
                )
            }
            val matchedId = PhoneCastSpeakerState.matchMr2ControllerId(
                candidates = candidates,
                castDeviceId = deviceId,
                verifiedAxMemberIds = verifiedAxMemberIds
            ) ?: return null
            return nonSystem.firstOrNull { it.id == matchedId && !it.isReleased }
        }

        private fun controllerById(controllerId: String): MediaRouter2.RoutingController? =
            router.controllers.firstOrNull { !it.isReleased && it.id == controllerId }

        fun snapshot(deviceId: String?, verifiedAxMemberIds: Set<String>): Mr2Snapshot? {
            val ctrl = activeController(deviceId, verifiedAxMemberIds) ?: return null
            val selected = ctrl.selectedRoutes.map(::toRecord)
            val deselectable = ctrl.deselectableRoutes.map { it.id }.toSet()
            val selectable = ctrl.selectableRoutes.map(::toRecord)
            return Mr2Snapshot(ctrl.id, selected, deselectable, selectable)
        }

        fun hasSelectedRoute(controllerId: String, routeId: String): Boolean {
            val ctrl = controllerById(controllerId) ?: return false
            return ctrl.selectedRoutes.any {
                it.id == routeId || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(it.id) &&
                    PhoneCastSpeakerState.isVerifiedGmsCastRouteId(routeId) &&
                    PhoneCastSpeakerState.canonicalKey(it.id) == PhoneCastSpeakerState.canonicalKey(routeId))
            }
        }

        fun addSpeaker(controllerId: String, routeId: String): Boolean {
            val ctrl = controllerById(controllerId)
            if (ctrl == null) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "selectRoute failed reason=controllerNotFound controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} route=${PhoneDiagnosticLog.redactIdentity(routeId)}"
                )
                return false
            }
            val matches = ctrl.selectableRoutes.filter {
                it.id == routeId || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(it.id) &&
                    PhoneCastSpeakerState.isVerifiedGmsCastRouteId(routeId) &&
                    PhoneCastSpeakerState.canonicalKey(it.id) == PhoneCastSpeakerState.canonicalKey(routeId))
            }
            val target = matches.singleOrNull()
            if (target == null) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "selectRoute failed reason=${if (matches.isEmpty()) "notSelectable" else "ambiguous:${matches.size}"} " +
                        "controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} route=${PhoneDiagnosticLog.redactIdentity(routeId)} selectableCount=${ctrl.selectableRoutes.size}"
                )
                return false
            }
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "selectRoute=${PhoneDiagnosticLog.redactIdentity(target.id)} controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} selectableCount=${ctrl.selectableRoutes.size}"
            )
            ctrl.selectRoute(target)
            return true
        }

        fun removeSpeaker(controllerId: String, routeId: String): Boolean {
            val ctrl = controllerById(controllerId)
            if (ctrl == null) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "deselectRoute failed reason=controllerNotFound controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} route=${PhoneDiagnosticLog.redactIdentity(routeId)}"
                )
                return false
            }
            val matches = ctrl.deselectableRoutes.filter {
                it.id == routeId || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(it.id) &&
                    PhoneCastSpeakerState.isVerifiedGmsCastRouteId(routeId) &&
                    PhoneCastSpeakerState.canonicalKey(it.id) == PhoneCastSpeakerState.canonicalKey(routeId))
            }
            val target = matches.singleOrNull()
            if (target == null) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "deselectRoute failed reason=${if (matches.isEmpty()) "notDeselectable" else "ambiguous:${matches.size}"} " +
                        "controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} route=${PhoneDiagnosticLog.redactIdentity(routeId)} deselectableCount=${ctrl.deselectableRoutes.size}"
                )
                return false
            }
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "deselectRoute=${PhoneDiagnosticLog.redactIdentity(target.id)} controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} deselectableCount=${ctrl.deselectableRoutes.size}"
            )
            ctrl.deselectRoute(target)
            return true
        }

        private fun toRecord(info: MediaRoute2Info): PhoneCastSpeakerState.RouteRecord {
            val isTv = Build.VERSION.SDK_INT >= 34 && info.type == MediaRoute2Info.TYPE_REMOTE_TV
            val isGroup = Build.VERSION.SDK_INT >= 34 && info.type == MediaRoute2Info.TYPE_GROUP
            val kind = PhoneCastSpeakerState.classifyKind(isGroup, isTv, info.description?.toString())
            val variable = info.volumeHandling == MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE && info.volumeMax > 0
            val extras = if (Build.VERSION.SDK_INT >= 34) info.deduplicationIds else emptySet()
            return PhoneCastSpeakerState.RouteRecord(
                id = info.id,
                name = info.name.toString(),
                kind = kind,
                volume = if (variable) info.volume else null,
                volumeMax = if (variable) info.volumeMax else 0,
                subtitle = info.description?.toString()?.takeIf { it.isNotBlank() },
                aliases = PhoneCastSpeakerState.normalizedAliases(info.id, extras),
                isAggregateOrGroupRoute = isGroup,
                isDynamicGroupRoute = info.id.endsWith("-groupRoute"),
                isVerifiedCastRoute = PhoneCastSpeakerState.isVerifiedGmsCastRouteId(info.id)
            )
        }
    }

    companion object {
        private var instance: PhoneCastRouting? = null
        internal fun currentOrNull(): PhoneCastRouting? = instance
        fun get(context: Context): PhoneCastRouting = instance ?: PhoneCastRouting(context.applicationContext)
            .also { instance = it }

        internal fun axRouteToRecord(
            route: MediaRouter.RouteInfo,
            isSelected: Boolean = false
        ): PhoneCastSpeakerState.RouteRecord {
            val desc = route.mediaRouteDescriptor
            val isDynamicGroup = desc?.isDynamicGroupRoute == true || route.id.endsWith("-groupRoute")
            val isGroup = route.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_GROUP || isDynamicGroup
            val isTv = route.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_TV
            val kind = PhoneCastSpeakerState.classifyKind(isGroup, isTv, route.description)
            val variableVol = route.volumeHandling == MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE &&
                route.volumeMax > 0
            val sub = when {
                kind == PhoneCastSpeakerState.SpeakerKind.GROUP -> "Speaker group"
                else -> route.description?.takeIf { it.isNotBlank() }
            }
            val dedup = desc?.deduplicationIds.orEmpty()
            return PhoneCastSpeakerState.RouteRecord(
                id = route.id,
                name = route.name.orEmpty(),
                kind = kind,
                volume = if (variableVol) route.volume else null,
                volumeMax = if (variableVol) route.volumeMax else 0,
                subtitle = sub,
                aliases = PhoneCastSpeakerState.normalizedAliases(route.id, dedup),
                isAggregateOrGroupRoute = isGroup,
                isDynamicGroupRoute = isDynamicGroup,
                isSelectedRoute = isSelected,
                hasWritableVolume = variableVol,
                isVerifiedCastRoute = true
            )
        }

        internal fun startLocalStationPlayback(
            targetStation: Station?,
            player: Player?,
            browseParent: String
        ): Boolean {
            if (player == null || targetStation == null) return false
            return runCatching {
                val currentId = player.currentMediaItem?.mediaId?.let(Station::idFromMediaId)
                val route = browseParent.ifBlank { RadioService.NODE_ALL }
                val reloadStation = {
                    val mediaId = Station.contextualMediaId(targetStation.mediaId, route)
                    player.setMediaItem(androidx.media3.common.MediaItem.Builder().setMediaId(mediaId).build())
                    player.prepare()
                    player.play()
                }
                if (currentId == targetStation.id) {
                    when (player.playbackState) {
                        Player.STATE_IDLE -> {
                            player.prepare()
                            player.play()
                        }
                        Player.STATE_ENDED -> {
                            if (player.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)) {
                                player.seekToDefaultPosition()
                                player.prepare()
                                player.play()
                            } else {
                                reloadStation()
                            }
                        }
                        else -> {
                            if (!player.playWhenReady) player.play()
                        }
                    }
                } else {
                    reloadStation()
                }
                true
            }.getOrDefault(false)
        }

        internal fun handoffToLocalPlayer(
            targetStation: Station?,
            player: Player?,
            browseParent: String,
            markUserEndedCast: () -> Unit,
            endCastSession: () -> Unit
        ): Boolean {
            if (player == null || targetStation == null) return false
            markUserEndedCast()
            val ended = runCatching { endCastSession() }.isSuccess
            if (!ended) return false
            return startLocalStationPlayback(targetStation, player, browseParent)
        }
    }
}

@UnstableApi
class PhoneCastPlaybackService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(7601, PhoneCastRouting.get(this).notification())
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
}

@UnstableApi
class PhoneCastNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = PhoneCastRouting.get(context).action(intent.action)
}
