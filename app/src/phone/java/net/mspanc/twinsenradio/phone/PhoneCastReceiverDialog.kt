package net.mspanc.twinsenradio.phone

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.mediarouter.app.MediaRouteControllerDialog
import androidx.mediarouter.app.MediaRouteControllerDialogFragment
import androidx.mediarouter.app.MediaRouteDialogFactory
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import net.mspanc.twinsenradio.R
import net.mspanc.twinsenradio.data.AppearanceTheme
import kotlin.math.roundToInt

/** Only the controller dialog changes; the SDK chooser and system switcher remain standard. */
internal object PhoneCastReceiverDialogFactory : MediaRouteDialogFactory() {
    override fun onCreateControllerDialogFragment(): MediaRouteControllerDialogFragment =
        PhoneCastReceiverDialogFragment()
}

class PhoneCastReceiverDialogFragment : MediaRouteControllerDialogFragment() {
    override fun onCreateControllerDialog(context: Context, savedInstanceState: Bundle?):
        MediaRouteControllerDialog = PhoneCastReceiverDialog(context)
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PhoneCastReceiverDialog(context: Context) : MediaRouteControllerDialog(context) {
    private var cast: CastSession? = null
    private var client: RemoteMediaClient? = null
    private var slider: SeekBar? = null
    private var label: TextView? = null
    private var volumePct: TextView? = null
    private var activeBadge: TextView? = null
    private var nowTitle: TextView? = null
    private var nowSubtitle: TextView? = null
    private var transportBtn: ImageButton? = null
    private var activeSectionLabel: TextView? = null
    private var activeContainer: LinearLayout? = null
    private var availableContainer: LinearLayout? = null
    private var disconnectBtn: TextView? = null
    private var stopCastingBtn: TextView? = null
    private var playHereChip: TextView? = null

    private var routingListener: (() -> Unit)? = null
    private var axRouter: MediaRouter? = null
    private var axCallback: MediaRouter.Callback? = null
    private var mr2Bridge: Any? = null
    private var trackingGroupVolume = false
    private var trackingMemberVolume = false
    private var lastSnapshotKey: String? = null
    private var lastLoggedSpeakersSummary: String? = null

    private val volumeListener = object : Cast.Listener() {
        override fun onVolumeChanged() = refresh()
        override fun onDeviceNameChanged() = rebindAndRefresh()
        override fun onApplicationStatusChanged() = rebindAndRefresh()
    }
    private val mediaListener = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = refresh()
        override fun onMetadataUpdated() = refresh()
    }

    init {
        setVolumeControlEnabled(false)
    }

    private fun dp(value: Int): Int = PhoneUi.dp(context, value)

    private fun accent(): Int = runCatching { AppearanceTheme.current(context).accent }
        .getOrDefault(0xff159fe0.toInt())

    private fun onAccent(): Int = runCatching { AppearanceTheme.current(context).onAccent }
        .getOrDefault(0xff07151d.toInt())

    private fun borderedShape(fill: Int, stroke: Int, radiusDp: Int, strokeWidthDp: Int = 1) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(strokeWidthDp), stroke)
        }

    override fun onCreateMediaControlView(savedInstanceState: Bundle?): View {
        val accentColor = accent()
        val root = PhoneUi.column(context).apply {
            setBackgroundColor(PhoneUi.CANVAS)
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }

        // Subtle drag-handle visual cue
        root.addView(View(context).apply {
            background = PhoneUi.shape(context, PhoneUi.CONTROL, 4)
        }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })

        // Header: "Speakers" + active count pill + Close button
        val header = PhoneUi.row(context)
        val heading = PhoneUi.text(context, "Speakers", 22f).apply {
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }
        val badge = TextView(context).apply {
            tag = "cast_active_count_badge"
            text = "1 playing"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(onAccent())
            background = PhoneUi.shape(context, accentColor, 999)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        activeBadge = badge
        val closeBtn = ImageButton(context).apply {
            setImageResource(R.drawable.phone_ic_close)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
            background = null
            contentDescription = "Close speaker manager"
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { dismiss() }
        }
        header.addView(heading)
        header.addView(badge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        header.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
        root.addView(header)

        // Compact Now Playing card with live Pause/Play button
        val nowCard = PhoneUi.row(context).apply {
            background = PhoneUi.shape(context, PhoneUi.SURFACE, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val nowTextCol = PhoneUi.column(context)
        val titleTv = PhoneUi.text(context, "Streaming Radio", 15f).apply {
            tag = "cast_now_playing_title"
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = PhoneUi.text(context, "", 12f, muted = true).apply {
            tag = "cast_now_playing_subtitle"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        nowTitle = titleTv
        nowSubtitle = subTv
        nowTextCol.addView(titleTv)
        nowTextCol.addView(subTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val playPause = ImageButton(context).apply {
            tag = "cast_dialog_transport"
            setImageResource(R.drawable.ic_transport_pause)
            imageTintList = ColorStateList.valueOf(onAccent())
            background = PhoneUi.shape(context, accentColor, 999)
            contentDescription = "Pause"
            isEnabled = false
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener {
                if (ownedReceiver() != null) {
                    PhoneCastRouting.currentOrNull()?.controller?.toggleRemotePlayback()
                    refresh()
                }
            }
        }
        transportBtn = playPause
        nowCard.addView(nowTextCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        nowCard.addView(playPause, LinearLayout.LayoutParams(dp(40), dp(40)))
        root.addView(nowCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        // GROUP VOLUME section (preserves exact cast_receiver_volume & cast_receiver_volume_label tags)
        val volLabel = sectionHeader("GROUP VOLUME").apply {
            tag = "cast_receiver_volume_label"
        }
        label = volLabel
        root.addView(volLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        val volCard = PhoneUi.row(context).apply {
            background = PhoneUi.shape(context, PhoneUi.SURFACE, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val volIcon = ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_volume)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        }
        val volSeek = SeekBar(context).apply {
            tag = "cast_receiver_volume"
            contentDescription = "Receiver volume"
            max = 50
            isEnabled = false
            progressTintList = ColorStateList.valueOf(accentColor)
            thumbTintList = ColorStateList.valueOf(accentColor)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
                    volumePct?.text = "${value * 2}%"
                    if (fromUser) writeVolume(value)
                }
                override fun onStartTrackingTouch(view: SeekBar) { trackingGroupVolume = true }
                override fun onStopTrackingTouch(view: SeekBar) { trackingGroupVolume = false }
            })
        }
        val pctTv = PhoneUi.text(context, "0%", 13f, muted = true).apply {
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(dp(40), -2)
        }
        slider = volSeek
        volumePct = pctTv
        volCard.addView(volIcon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
        volCard.addView(volSeek, LinearLayout.LayoutParams(0, -2, 1f))
        volCard.addView(pctTv, LinearLayout.LayoutParams(dp(40), -2).apply { marginStart = dp(6) })
        root.addView(volCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // PLAYING NOW section
        val playingLabel = sectionHeader("PLAYING NOW")
        activeSectionLabel = playingLabel
        root.addView(playingLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        val activeCol = PhoneUi.column(context).apply { tag = "cast_active_speakers_list" }
        activeContainer = activeCol
        root.addView(activeCol, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // ADD SPEAKERS & GROUPS section
        root.addView(
            sectionHeader("ADD SPEAKERS & GROUPS"),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        )
        val availCol = PhoneUi.column(context).apply { tag = "cast_available_speakers_list" }
        availableContainer = availCol
        root.addView(availCol, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // "This Phone" local playback handoff row
        val phoneRow = PhoneUi.row(context).apply {
            background = PhoneUi.shape(context, PhoneUi.FIELD, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        phoneRow.addView(ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_phone_device)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
        phoneRow.addView(PhoneUi.text(context, "This Phone", 14f).apply {
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val playHere = pillAction("Play here", PhoneUi.CONTROL, PhoneUi.TEXT) {
            if (ownedReceiver() != null) {
                if (PhoneCastRouting.currentOrNull()?.playLocallyFromCast() == true) {
                    dismiss()
                } else {
                    refresh()
                }
            } else {
                refresh()
            }
        }.apply { tag = "cast_play_here_chip" }
        playHereChip = playHere
        phoneRow.addView(playHere)
        root.addView(phoneRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // Footer: Disconnect (when supported) + Stop Casting
        val footer = PhoneUi.row(context)
        val discBtn = TextView(context).apply {
            tag = "cast_disconnect_btn"
            text = "Disconnect"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.TEXT)
            background = PhoneUi.shape(context, PhoneUi.CONTROL, 12)
            minimumHeight = dp(44)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            setOnClickListener {
                if (ownedReceiver() != null) {
                    PhoneCastRouting.currentOrNull()?.controller?.onUserEndedCast()
                    runCatching {
                        CastContext.getSharedInstance(context).sessionManager.endCurrentSession(false)
                    }
                    dismiss()
                }
            }
        }
        val stopBtn = TextView(context).apply {
            tag = "cast_stop_casting_btn"
            text = "Stop Casting"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.WARNING)
            background = borderedShape(PhoneUi.SURFACE, PhoneUi.WARNING, 12)
            minimumHeight = dp(44)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                if (ownedReceiver() != null) {
                    PhoneCastRouting.currentOrNull()?.controller?.onUserEndedCast()
                    runCatching {
                        CastContext.getSharedInstance(context).sessionManager.endCurrentSession(true)
                    }
                    dismiss()
                }
            }
        }
        disconnectBtn = discBtn
        stopCastingBtn = stopBtn
        footer.addView(discBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        footer.addView(stopBtn, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        return ScrollView(context).apply {
            isFillViewport = true
            setBackgroundColor(PhoneUi.CANVAS)
            addView(root)
        }
    }

    private fun sectionHeader(text: String): TextView =
        PhoneUi.text(context, text, 11f, muted = true).apply {
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
        }

    private fun pillAction(
        text: String,
        bgColor: Int,
        textColor: Int,
        strokeColor: Int? = null,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(textColor)
        background = if (strokeColor != null) {
            borderedShape(bgColor, strokeColor, 999)
        } else {
            PhoneUi.shape(context, bgColor, 999)
        }
        setPadding(dp(12), dp(6), dp(12), dp(6))
        minimumHeight = dp(32)
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    override fun onStart() {
        super.onStart()
        hideRedundantDefaultChrome()
        slider = mediaControlView?.findViewWithTag("cast_receiver_volume")
        label = mediaControlView?.findViewWithTag("cast_receiver_volume_label")
        rebindCurrentSession()
        startRouteObservers()
        runCatching {
            val routing = PhoneCastRouting.currentOrNull()
            if (routing != null) {
                val listener = { rebindAndRefresh() }
                routingListener = listener
                routing.listeners.add(listener)
            }
        }
        refresh()
    }

    internal fun stopForTest() = onStop()

    internal fun startForTest() = onStart()

    override fun onStop() {
        routingListener?.let { listener ->
            runCatching { PhoneCastRouting.currentOrNull()?.listeners?.remove(listener) }
        }
        routingListener = null
        stopRouteObservers()
        detachListeners()
        cast = null
        client = null
        trackingGroupVolume = false
        trackingMemberVolume = false
        lastSnapshotKey = null
        super.onStop()
    }

    private fun hideRedundantDefaultChrome() {
        runCatching {
            window?.setBackgroundDrawable(PhoneUi.shape(context, PhoneUi.CANVAS, 20))
            // Hide legacy default title/buttons/volume so our dark Option 2 panel is clean.
            listOf(
                "mr_title_bar",
                "mr_default_control",
                "mr_control_divider",
                "mr_volume_control",
                "mr_control_playback_ctrl"
            ).forEach { name ->
                val id = context.resources.getIdentifier(name, "id", context.packageName)
                if (id != 0) findViewById<View>(id)?.visibility = View.GONE
            }
            listOf(android.R.id.button1, android.R.id.button2).forEach { id ->
                findViewById<View>(id)?.visibility = View.GONE
            }
        }
    }

    private fun startRouteObservers() {
        runCatching {
            val router = MediaRouter.getInstance(context)
            axRouter = router
            val selector = runCatching {
                CastContext.getSharedInstance(context).mergedSelector
            }.getOrNull() ?: MediaRouteSelector.EMPTY
            val cb = object : MediaRouter.Callback() {
                override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteVolumeChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) =
                    rebindAndRefresh()
            }
            axCallback = cb
            router.addCallback(selector, cb, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                val bridge = Mr2Bridge(context) { refresh() }
                bridge.start()
                mr2Bridge = bridge
            }
        }
    }

    private fun stopRouteObservers() {
        runCatching {
            val router = axRouter
            val cb = axCallback
            if (router != null && cb != null) router.removeCallback(cb)
        }
        axRouter = null
        axCallback = null
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { (mr2Bridge as? Mr2Bridge)?.stop() }
        }
        mr2Bridge = null
    }

    private fun detachListeners() {
        try { cast?.removeCastListener(volumeListener) }
        catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver listener detach failed", error)
        }
        try { client?.unregisterCallback(mediaListener) }
        catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Media listener detach failed", error)
        }
    }

    private fun rebindCurrentSession() {
        try {
            val currentSession = CastContext.getSharedInstance(context).sessionManager.currentCastSession
            val currentClient = currentSession?.remoteMediaClient
            if (currentSession === cast && currentClient === client) return
            detachListeners()
            cast = currentSession
            client = currentClient
            cast?.addCastListener(volumeListener)
            client?.registerCallback(mediaListener)
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver listeners unavailable", error)
        }
    }

    private fun rebindAndRefresh() {
        rebindCurrentSession()
        refresh()
    }

    private fun ownedReceiver(): CastSession? {
        val bound = cast ?: return null
        val remote = client ?: return null
        return try {
            val state = remote.mediaStatus?.playerState
            val owns = PhoneCastPolicy.ownsRemoteMedia(remote.mediaInfo?.customData?.optString("app")) ||
                runCatching { PhoneCastRouting.currentOrNull()?.controller?.isOwnedRemoteMedia(remote) == true }
                    .getOrDefault(false)
            bound.takeIf {
                it.isConnected && it === CastContext.getSharedInstance(context)
                    .sessionManager.currentCastSession && it.remoteMediaClient === remote &&
                    state in listOf(
                        MediaStatus.PLAYER_STATE_PLAYING,
                        MediaStatus.PLAYER_STATE_PAUSED,
                        MediaStatus.PLAYER_STATE_BUFFERING
                    ) &&
                    owns &&
                    it.volume.isFinite()
            }
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver state unavailable", error)
            null
        }
    }

    private fun refresh() {
        val receiver = ownedReceiver()
        val owned = receiver != null
        slider?.isEnabled = owned
        label?.text = if (owned) "GROUP VOLUME" else "Receiver volume unavailable"
        if (receiver != null) {
            try {
                val vol = (receiver.volume * 50).roundToInt().coerceIn(0, 50)
                if (!trackingGroupVolume) slider?.progress = vol
                volumePct?.text = "${vol * 2}%"
            } catch (error: RuntimeException) {
                slider?.isEnabled = false
                android.util.Log.w("PhoneCastReceiverDialog", "Receiver volume unavailable", error)
            }
        } else {
            volumePct?.text = "—"
        }

        // Now Playing header + Play/Pause
        val routing = PhoneCastRouting.currentOrNull()
        val payload = routing?.nowPlayingSummary()
        val fallbackTitle = client?.mediaInfo?.metadata
            ?.getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE)
            ?.takeIf { it.isNotBlank() }
        nowTitle?.text = payload?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle ?: "Streaming Radio"
        val subParts = listOfNotNull(
            payload?.artist?.takeIf { it.isNotBlank() },
            payload?.stationName?.takeIf { it.isNotBlank() && it != payload.title },
            payload?.streamQuality?.takeIf { it.isNotBlank() }
        )
        nowSubtitle?.text = subParts.joinToString(" · ")
        nowSubtitle?.visibility = if (subParts.isEmpty()) View.GONE else View.VISIBLE

        val remotePlaying = routing?.controller?.isRemotePlaying()
            ?: (client?.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_PLAYING)
        transportBtn?.apply {
            isEnabled = owned
            alpha = if (owned) 1f else 0.4f
            setImageResource(if (remotePlaying) R.drawable.ic_transport_pause else R.drawable.ic_transport_play)
            contentDescription = if (remotePlaying) "Pause" else "Play"
        }

        // Footer buttons
        val canDisconnect = owned && runCatching {
            MediaRouter.getInstance(context).selectedRoute
                ?.mediaRouteDescriptor?.canDisconnectAndKeepPlaying() == true
        }.getOrDefault(false)
        disconnectBtn?.apply {
            visibility = if (canDisconnect) View.VISIBLE else View.GONE
            isEnabled = canDisconnect
        }
        stopCastingBtn?.apply {
            isEnabled = owned
            alpha = if (owned) 1f else 0.4f
        }
        playHereChip?.apply {
            isEnabled = owned
            alpha = if (owned) 1f else 0.4f
        }

        refreshSpeakers(receiver, owned)
    }

    private fun verifyLiveMutationOwnership(
        expectedSession: CastSession?,
        expectedClient: RemoteMediaClient?
    ): CastSession? {
        val live = ownedReceiver() ?: return null
        if (expectedSession != null && live !== expectedSession) return null
        if (expectedClient != null && client !== expectedClient) return null
        return live
    }

    private fun refreshSpeakers(receiver: CastSession?, owned: Boolean) {
        val activeCol = activeContainer ?: return
        val availCol = availableContainer ?: return
        val boundSession = receiver
        val boundClient = if (owned) client else null

        val deviceId = runCatching { receiver?.castDevice?.deviceId ?: cast?.castDevice?.deviceId }.getOrNull()
        val deviceName = runCatching { receiver?.castDevice?.friendlyName ?: cast?.castDevice?.friendlyName }.getOrNull()

        val discoveredAx = mutableListOf<PhoneCastSpeakerState.RouteRecord>()
        val verifiedAxMemberIds = linkedSetOf<String>()
        var selectedAxId: String? = null
        runCatching {
            val router = axRouter ?: MediaRouter.getInstance(context)
            val selector = runCatching { CastContext.getSharedInstance(context).mergedSelector }.getOrNull()
            val selected = router.selectedRoute
            if (selected != null && !selected.isDefault) {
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
                    (selector == null || route.matchesSelector(selector))
                ) {
                    discoveredAx.add(axRouteToRecord(route))
                }
            }
        }

        var activeMr2ControllerId: String? = null
        var selectedMr2 = emptyList<PhoneCastSpeakerState.RouteRecord>()
        var deselectableIds = emptySet<String>()
        var selectableMr2 = emptyList<PhoneCastSpeakerState.RouteRecord>()

        if (Build.VERSION.SDK_INT >= 30) {
            (mr2Bridge as? Mr2Bridge)?.snapshot(deviceId, verifiedAxMemberIds)?.let { snap ->
                activeMr2ControllerId = snap.controllerId
                selectedMr2 = snap.selected
                deselectableIds = snap.deselectableIds
                selectableMr2 = snap.selectable
            }
        }

        val snapshot = PhoneCastSpeakerState.build(
            selectedMr2 = selectedMr2,
            deselectableIds = deselectableIds,
            selectableMr2 = selectableMr2,
            discoveredAx = discoveredAx,
            selectedAxId = selectedAxId,
            fallbackActiveName = deviceName,
            fallbackActiveId = deviceId
        )

        val telemetry = "active=${snapshot.activeSpeakers.size} selectable=${selectableMr2.size} deselectable=${deselectableIds.size} avail=${snapshot.availableSpeakers.size}"
        if (telemetry != lastLoggedSpeakersSummary) {
            lastLoggedSpeakersSummary = telemetry
            PhoneDiagnosticLog.record("CastSpeakers", telemetry)
        }

        val count = snapshot.activeSpeakers.size.coerceAtLeast(if (owned) 1 else 0)
        activeBadge?.text = if (count == 1) "1 playing" else "$count playing"
        activeBadge?.visibility = if (count > 0) View.VISIBLE else View.GONE

        // If ownership is lost, always abort member dragging and rebuild disabled controls immediately.
        if (!owned) {
            trackingMemberVolume = false
        } else if (trackingMemberVolume) {
            return
        }

        val renderKey = "$owned|${boundSession?.hashCode()}|${boundClient?.hashCode()}|$activeMr2ControllerId|" +
            snapshot.activeSpeakers.joinToString(",") { "${it.id}:${it.name}:${it.canDeselect}:${it.volume}/${it.volumeMax}" } +
            "|" +
            snapshot.availableSpeakers.joinToString(",") { "${it.id}:${it.name}:${it.canAddToGroup}:${it.subtitle}" }
        if (renderKey == lastSnapshotKey) return
        lastSnapshotKey = renderKey

        activeCol.removeAllViews()
        val showIndividualSliders = snapshot.activeSpeakers.size > 1
        snapshot.activeSpeakers.forEachIndexed { idx, speaker ->
            activeCol.addView(
                buildActiveSpeakerCard(
                    speaker = speaker,
                    boundSession = boundSession,
                    boundClient = boundClient,
                    boundControllerId = activeMr2ControllerId,
                    owned = owned,
                    showSlider = showIndividualSliders
                ),
                LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = dp(8) }
            )
        }
        activeSectionLabel?.visibility = if (snapshot.activeSpeakers.isEmpty()) View.GONE else View.VISIBLE

        availCol.removeAllViews()
        snapshot.availableSpeakers.forEachIndexed { idx, speaker ->
            availCol.addView(
                buildAvailableSpeakerRow(
                    speaker = speaker,
                    boundSession = boundSession,
                    boundClient = boundClient,
                    boundControllerId = activeMr2ControllerId,
                    owned = owned
                ),
                LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = dp(6) }
            )
        }
    }

    private fun buildActiveSpeakerCard(
        speaker: PhoneCastSpeakerState.ActiveSpeaker,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?,
        owned: Boolean,
        showSlider: Boolean
    ): View {
        val accentColor = accent()
        val card = PhoneUi.column(context).apply {
            background = borderedShape(PhoneUi.SURFACE, accentColor, 12, strokeWidthDp = 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val topRow = PhoneUi.row(context)
        topRow.addView(ImageView(context).apply {
            setImageResource(iconForKind(speaker.kind))
            imageTintList = ColorStateList.valueOf(PhoneUi.TEXT)
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
        topRow.addView(PhoneUi.text(context, speaker.name, 14f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val check = CheckBox(context).apply {
            isChecked = true
            isEnabled = owned && speaker.canDeselect && boundControllerId != null
            buttonTintList = ColorStateList.valueOf(if (isEnabled) accentColor else PhoneUi.MUTED)
            contentDescription = if (speaker.canDeselect) "Remove ${speaker.name}" else "${speaker.name} active"
            setOnCheckedChangeListener { box, checked ->
                if (!checked) {
                    val live = verifyLiveMutationOwnership(boundSession, boundClient)
                    if (live == null || boundControllerId == null || !speaker.canDeselect || Build.VERSION.SDK_INT < 30) {
                        box.isChecked = true
                        refresh()
                    } else {
                        val removed = (mr2Bridge as? Mr2Bridge)?.removeSpeaker(boundControllerId, speaker.id) == true
                        if (!removed) {
                            box.isChecked = true
                            refresh()
                        }
                    }
                }
            }
        }
        topRow.addView(check)
        card.addView(topRow)

        if (showSlider && speaker.volume != null && speaker.volumeMax > 0) {
            val volRow = PhoneUi.row(context)
            volRow.addView(ImageView(context).apply {
                setImageResource(R.drawable.phone_ic_volume)
                imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
            val pct = PhoneUi.text(
                context,
                "${((speaker.volume.toFloat() / speaker.volumeMax) * 100f).roundToInt()}%",
                12f,
                muted = true
            ).apply { gravity = Gravity.END }
            val memberSeek = SeekBar(context).apply {
                tag = "cast_member_volume_${PhoneCastSpeakerState.canonicalKey(speaker.id)}"
                max = speaker.volumeMax
                progress = speaker.volume.coerceIn(0, speaker.volumeMax)
                isEnabled = owned
                progressTintList = ColorStateList.valueOf(accentColor)
                thumbTintList = ColorStateList.valueOf(accentColor)
                contentDescription = "${speaker.name} volume"
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
                        pct.text = "${((value.toFloat() / speaker.volumeMax) * 100f).roundToInt()}%"
                        if (fromUser) {
                            if (verifyLiveMutationOwnership(boundSession, boundClient) != null) {
                                setMemberVolume(boundControllerId, speaker.id, value)
                            } else {
                                trackingMemberVolume = false
                                refresh()
                            }
                        }
                    }
                    override fun onStartTrackingTouch(view: SeekBar) {
                        if (verifyLiveMutationOwnership(boundSession, boundClient) != null) {
                            trackingMemberVolume = true
                        } else {
                            refresh()
                        }
                    }
                    override fun onStopTrackingTouch(view: SeekBar) {
                        trackingMemberVolume = false
                        refresh()
                    }
                })
            }
            volRow.addView(memberSeek, LinearLayout.LayoutParams(0, -2, 1f))
            volRow.addView(pct, LinearLayout.LayoutParams(dp(36), -2).apply { marginStart = dp(6) })
            card.addView(volRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        return card
    }

    private fun buildAvailableSpeakerRow(
        speaker: PhoneCastSpeakerState.AvailableSpeaker,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?,
        owned: Boolean
    ): View {
        val accentColor = accent()
        val row = PhoneUi.row(context).apply {
            background = PhoneUi.shape(context, PhoneUi.FIELD, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        row.addView(ImageView(context).apply {
            setImageResource(iconForKind(speaker.kind))
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })

        val labels = PhoneUi.column(context)
        labels.addView(PhoneUi.text(context, speaker.name, 14f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (!speaker.subtitle.isNullOrBlank()) {
            labels.addView(PhoneUi.text(context, speaker.subtitle, 12f, muted = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })

        if (speaker.canAddToGroup) {
            val addBtn = pillAction("+ Add", PhoneUi.SURFACE, accentColor, strokeColor = accentColor) {
                if (verifyLiveMutationOwnership(boundSession, boundClient) != null &&
                    boundControllerId != null && Build.VERSION.SDK_INT >= 30
                ) {
                    (mr2Bridge as? Mr2Bridge)?.addSpeaker(boundControllerId, speaker.id)
                } else {
                    refresh()
                }
            }.apply {
                tag = "cast_add_speaker_${PhoneCastSpeakerState.canonicalKey(speaker.id)}"
                isEnabled = owned && boundControllerId != null
                alpha = if (isEnabled) 1f else 0.4f
            }
            row.addView(addBtn)
        } else {
            val switchBtn = pillAction("Switch", PhoneUi.CONTROL, PhoneUi.TEXT) {
                if (verifyLiveMutationOwnership(boundSession, boundClient) != null) {
                    if (switchToAxRoute(speaker.id)) dismiss()
                } else {
                    refresh()
                }
            }.apply {
                tag = "cast_switch_speaker_${PhoneCastSpeakerState.canonicalKey(speaker.id)}"
                isEnabled = owned
                alpha = if (owned) 1f else 0.4f
            }
            row.addView(switchBtn)
        }
        return row
    }

    private fun iconForKind(kind: PhoneCastSpeakerState.SpeakerKind): Int = when (kind) {
        PhoneCastSpeakerState.SpeakerKind.DISPLAY -> R.drawable.phone_ic_tv_display
        PhoneCastSpeakerState.SpeakerKind.GROUP -> R.drawable.phone_ic_speaker_group
        PhoneCastSpeakerState.SpeakerKind.SPEAKER -> R.drawable.phone_ic_speaker
    }

    private fun axRouteToRecord(route: MediaRouter.RouteInfo): PhoneCastSpeakerState.RouteRecord {
        val desc = route.mediaRouteDescriptor
        val isGroup = route.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_GROUP ||
            desc?.isDynamicGroupRoute == true
        val isTv = route.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_TV
        val kind = PhoneCastSpeakerState.classifyKind(isGroup, isTv, route.description)
        val variableVol = route.volumeHandling == MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE && route.volumeMax > 0
        val sub = when {
            kind == PhoneCastSpeakerState.SpeakerKind.GROUP -> "Speaker group"
            else -> route.description?.takeIf { it.isNotBlank() }
        }
        return PhoneCastSpeakerState.RouteRecord(
            id = route.id,
            name = route.name.orEmpty(),
            kind = kind,
            volume = if (variableVol) route.volume else null,
            volumeMax = if (variableVol) route.volumeMax else 0,
            subtitle = sub
        )
    }

    private fun setMemberVolume(controllerId: String?, routeId: String, value: Int) {
        runCatching {
            val key = PhoneCastSpeakerState.canonicalKey(routeId)
            val router = axRouter ?: MediaRouter.getInstance(context)
            val selected = router.selectedRoute ?: return
            if (selected.isDefault) return
            val isVerifiedActiveMember = PhoneCastSpeakerState.canonicalKey(selected.id) == key ||
                (Build.VERSION.SDK_INT >= 30 && controllerId != null &&
                    (mr2Bridge as? Mr2Bridge)?.hasSelectedRoute(controllerId, routeId) == true)
            if (!isVerifiedActiveMember) return
            val selector = runCatching { CastContext.getSharedInstance(context).mergedSelector }.getOrNull()
            val target = selected.takeIf { PhoneCastSpeakerState.canonicalKey(it.id) == key }
                ?: router.routes.firstOrNull { route ->
                    !route.isDefault &&
                        route.isEnabled &&
                        (selector == null || route.matchesSelector(selector)) &&
                        (PhoneCastSpeakerState.canonicalKey(route.id) == key ||
                            route.mediaRouteDescriptor?.deduplicationIds?.any {
                                PhoneCastSpeakerState.canonicalKey(it) == key
                            } == true)
                }
            target?.requestSetVolume(value)
        }
    }

    private fun switchToAxRoute(routeId: String): Boolean = runCatching {
        val key = PhoneCastSpeakerState.canonicalKey(routeId)
        val router = axRouter ?: MediaRouter.getInstance(context)
        val selector = runCatching { CastContext.getSharedInstance(context).mergedSelector }.getOrNull()
        val target = router.routes.firstOrNull {
            !it.isDefault && it.isEnabled &&
                (selector == null || it.matchesSelector(selector)) &&
                PhoneCastSpeakerState.canonicalKey(it.id) == key
        } ?: return false
        PhoneDiagnosticLog.record("CastSpeakers", "switchTo=${target.id}")
        target.select()
        true
    }.getOrDefault(false)

    private fun writeVolume(value: Int) {
        val receiver = ownedReceiver()
        if (receiver == null) {
            refresh()
            return
        }
        try {
            receiver.volume = value.coerceIn(0, 50) / 50.0
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastReceiverDialog", "Receiver volume command failed", error)
            refresh()
        }
    }

    // The base dialog routes volume keys to the aggregate even when its slider is disabled.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyDown(keyCode, event)
        }
        val view = slider
        if (view?.isEnabled == true) {
            val value = (view.progress + if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1)
                .coerceIn(0, 50)
            view.progress = value
            writeVolume(value)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) true
        else super.onKeyUp(keyCode, event)

    @RequiresApi(30)
    private class Mr2Bridge(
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
            override fun onControllerUpdated(controller: MediaRouter2.RoutingController) = onChanged()
        }

        fun start() {
            val pref = RouteDiscoveryPreference.Builder(
                listOf("com.google.android.gms.cast.CATEGORY_CAST/${PhoneCastOptionsProvider.RECEIVER_APPLICATION_ID}"),
                true
            ).build()
            router.registerRouteCallback(executor, routeCallback, pref)
            router.registerControllerCallback(executor, controllerCallback)
        }

        fun stop() {
            runCatching { router.unregisterRouteCallback(routeCallback) }
            runCatching { router.unregisterControllerCallback(controllerCallback) }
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
            val key = PhoneCastSpeakerState.canonicalKey(routeId)
            return ctrl.selectedRoutes.any { PhoneCastSpeakerState.canonicalKey(it.id) == key }
        }

        fun addSpeaker(controllerId: String, routeId: String): Boolean {
            val ctrl = controllerById(controllerId) ?: return false
            val key = PhoneCastSpeakerState.canonicalKey(routeId)
            val target = ctrl.selectableRoutes.firstOrNull {
                PhoneCastSpeakerState.canonicalKey(it.id) == key
            } ?: return false
            PhoneDiagnosticLog.record("CastSpeakers", "selectRoute=${target.id}")
            ctrl.selectRoute(target)
            return true
        }

        fun removeSpeaker(controllerId: String, routeId: String): Boolean {
            val ctrl = controllerById(controllerId) ?: return false
            val key = PhoneCastSpeakerState.canonicalKey(routeId)
            val target = ctrl.deselectableRoutes.firstOrNull {
                PhoneCastSpeakerState.canonicalKey(it.id) == key
            } ?: return false
            PhoneDiagnosticLog.record("CastSpeakers", "deselectRoute=${target.id}")
            ctrl.deselectRoute(target)
            return true
        }

        private fun toRecord(info: MediaRoute2Info): PhoneCastSpeakerState.RouteRecord {
            val isTv = Build.VERSION.SDK_INT >= 34 && info.type == MediaRoute2Info.TYPE_REMOTE_TV
            val isGroup = Build.VERSION.SDK_INT >= 34 && info.type == MediaRoute2Info.TYPE_GROUP
            val kind = PhoneCastSpeakerState.classifyKind(isGroup, isTv, info.description?.toString())
            val variable = info.volumeHandling == MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE && info.volumeMax > 0
            return PhoneCastSpeakerState.RouteRecord(
                id = info.id,
                name = info.name.toString(),
                kind = kind,
                volume = if (variable) info.volume else null,
                volumeMax = if (variable) info.volumeMax else 0,
                subtitle = info.description?.toString()?.takeIf { it.isNotBlank() }
            )
        }
    }
}
