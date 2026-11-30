package net.mspanc.twinsenradio.phone

import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.mediarouter.media.MediaRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import net.mspanc.twinsenradio.App
import net.mspanc.twinsenradio.data.ListeningTimeTracker
import net.mspanc.twinsenradio.data.Prefs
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
        nowPlayingSnapshot = ::nowPlayingPayload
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
        onUserEndedCast = { controller.onUserEndedCast() }
    )
    private val routeCallback = object : MediaRouter.Callback() {
        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
            controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
            native.sync()
        }

        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
            if (route.isSelected) {
                controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
                native.sync()
            }
        }
    }
    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = controller.onLocalPlaybackChanged()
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
            val selector = com.google.android.gms.cast.framework.CastContext.getSharedInstance(context).mergedSelector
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
            ?: local?.currentMediaItem?.mediaId?.let(net.mspanc.twinsenradio.data.Station::idFromMediaId)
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
        listeners.toList().forEach { it() }
    }

    fun notification(): Notification = native.notification()
    internal fun nowPlayingSummary(): PhoneCastController.NowPlayingCastPayload? = nowPlayingPayload()
    internal fun playLocallyFromCast(): Boolean {
        val targetStationId = displaySnapshot()?.stationId ?: controller.activeLoadedStationId()
        val targetStation = targetStationId?.let(repo::byId)
        val browseParent = prefs.activeBrowseParent.ifBlank { RadioService.NODE_ALL }
        return handoffToLocalPlayer(
            targetStation = targetStation,
            player = local,
            browseParent = browseParent,
            markUserEndedCast = { controller.onUserEndedCast() },
            endCastSession = {
                com.google.android.gms.cast.framework.CastContext.getSharedInstance(context)
                    .sessionManager.endCurrentSession(true)
            }
        )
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

    companion object {
        private var instance: PhoneCastRouting? = null
        internal fun currentOrNull(): PhoneCastRouting? = instance
        fun get(context: Context): PhoneCastRouting = instance ?: PhoneCastRouting(context.applicationContext)
            .also { instance = it }

        internal fun handoffToLocalPlayer(
            targetStation: net.mspanc.twinsenradio.data.Station?,
            player: Player?,
            browseParent: String,
            markUserEndedCast: () -> Unit,
            endCastSession: () -> Unit
        ): Boolean {
            if (player == null || targetStation == null) return false
            markUserEndedCast()
            val ended = runCatching { endCastSession() }.isSuccess
            if (!ended) return false
            val currentId = player.currentMediaItem?.mediaId?.let(net.mspanc.twinsenradio.data.Station::idFromMediaId)
            if (currentId == targetStation.id) {
                if (!player.playWhenReady) player.play()
            } else {
                val route = browseParent.ifBlank { RadioService.NODE_ALL }
                val mediaId = net.mspanc.twinsenradio.data.Station.contextualMediaId(targetStation.mediaId, route)
                player.setMediaItem(androidx.media3.common.MediaItem.Builder().setMediaId(mediaId).build())
                player.prepare()
                player.play()
            }
            return true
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
