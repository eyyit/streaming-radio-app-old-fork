package net.mspanc.twinsenradio.phone

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.ViewCompat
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
import java.util.Locale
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
internal class PhoneCastReceiverDialog(context: Context) :
    MediaRouteControllerDialog(context, R.style.ThemeOverlay_StreamingRadioPhone_CastController) {

    private var cast: CastSession? = null
    private var client: RemoteMediaClient? = null
    private var slider: SeekBar? = null
    private var label: TextView? = null
    private var volumePct: TextView? = null
    private var activeBadge: TextView? = null
    private var nowTitle: TextView? = null
    private var nowSubtitle: TextView? = null
    private var transportBtn: ImageButton? = null
    private var opBanner: LinearLayout? = null
    private var opBannerSpinner: ProgressBar? = null
    private var opBannerText: TextView? = null
    private var opBannerCancelWrap: FrameLayout? = null
    private var activeSectionLabel: TextView? = null
    private var activeContainer: LinearLayout? = null
    private var addHeaderRow: LinearLayout? = null
    private var addSectionSub: TextView? = null
    private var addAllWrap: FrameLayout? = null
    private var addAllPill: TextView? = null
    private var addContainer: LinearLayout? = null
    private var switchHeaderCol: LinearLayout? = null
    private var switchContainer: LinearLayout? = null
    private var emptyStateView: TextView? = null
    private var disconnectBtn: TextView? = null
    private var stopCastingBtn: TextView? = null
    internal var memberVolumeHandlerForTest: ((String?, String, String, Int) -> Boolean)? = null
    internal var snapshotOverrideForTest: ((CastSession?, Boolean) -> PhoneCastRouting.FullSpeakerSnapshot)? = null
    private var playHereWrap: FrameLayout? = null
    private var playHerePill: TextView? = null
    private var footerActionRow: LinearLayout? = null

    private var routingListener: (() -> Unit)? = null
    private var fallbackAxRouter: MediaRouter? = null
    private var fallbackAxCallback: MediaRouter.Callback? = null
    private var chromeAdapter: AndroidXChromeAdapter? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var volumeAttachmentEpoch = 0
    private var groupTouchInProgress = false
    private var groupTouchInvalidated = false
    private var groupDragSession: CastSession? = null
    private var groupDragClient: RemoteMediaClient? = null
    private var groupVolumeOptimisticValue = 0
    private var groupVolumeSettleUntilMs = 0L
    private var groupSettleSession: CastSession? = null
    private var groupSettleClient: RemoteMediaClient? = null
    private var groupVolumeSettleRunnable: Runnable? = null

    private data class ActiveMemberDrag(
        val session: CastSession?,
        val client: RemoteMediaClient?,
        val controllerId: String?,
        val writableAxRouteId: String,
        val volMax: Int
    )

    private val memberTouchInProgress = linkedSetOf<String>()
    private val activeMemberDrags = mutableMapOf<String, ActiveMemberDrag>()
    private val boundMemberDragIdentities = mutableMapOf<String, ActiveMemberDrag>()
    private val memberSettleUntilMs = mutableMapOf<String, Long>()
    private val memberPendingVolumeRunnables = mutableMapOf<String, Runnable>()
    private val memberLastWriteMs = mutableMapOf<String, Long>()

    private val activeRowHolders = linkedMapOf<String, ActiveRowHolder>()
    private val addRowHolders = linkedMapOf<String, AvailableRowHolder>()
    private val switchRowHolders = linkedMapOf<String, AvailableRowHolder>()
    private var displayedActiveIds: List<String> = emptyList()
    private var displayedAddIds: List<String> = emptyList()
    private var displayedSwitchIds: List<String> = emptyList()
    private val cachedActiveById = linkedMapOf<String, PhoneCastSpeakerState.ActiveSpeaker>()
    private val cachedAvailableById = linkedMapOf<String, PhoneCastSpeakerState.AvailableSpeaker>()
    private var scrollView: AnchoredScrollView? = null
    private var bodyContentView: LinearLayout? = null
    private var pendingScrollAnchorListener: ViewTreeObserver.OnPreDrawListener? = null
    private var lastLoggedSpeakersSummary: String? = null
    private var localErrorNotice: String? = null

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

    private fun rippleSurface(content: Drawable, rippleColor: Int = RIPPLE_COLOR): Drawable =
        RippleDrawable(ColorStateList.valueOf(rippleColor), content, content)

    private fun applyButtonSemantics(view: View) {
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
    }

    override fun onCreateMediaControlView(savedInstanceState: Bundle?): View {
        val accentColor = accent()
        val largeFont = context.resources.configuration.fontScale >= 1.3f

        // Header (sticky)
        val headerWrap = PhoneUi.column(context).apply {
            setPadding(dp(16), dp(16), dp(10), dp(12))
        }
        val headerTop = PhoneUi.row(context)
        val heading = PhoneUi.text(context, context.getString(R.string.cast_speakers_title), 22f).apply {
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val badge = TextView(context).apply {
            tag = "cast_active_count_badge"
            text = context.resources.getQuantityString(R.plurals.cast_speakers_connected_count, 1, 1)
            textSize = 12f
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(onAccent())
            background = PhoneUi.shape(context, accentColor, 999)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        activeBadge = badge
        val closeBtn = ImageButton(context).apply {
            tag = "cast_dialog_close_btn"
            setImageResource(R.drawable.phone_ic_close)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rippleSurface(PhoneUi.shape(context, Color.TRANSPARENT, 999))
            contentDescription = context.getString(R.string.cast_speakers_close)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { dismiss() }
        }
        if (largeFont) {
            val titleStack = PhoneUi.column(context)
            titleStack.addView(heading)
            titleStack.addView(badge, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
            headerTop.addView(titleStack, LinearLayout.LayoutParams(0, -2, 1f))
            headerTop.addView(closeBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        } else {
            headerTop.addView(heading)
            headerTop.addView(badge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            headerTop.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            headerTop.addView(closeBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        headerWrap.addView(headerTop)

        // Sticky operation status / Cancel banner (stays visible when scrolled)
        val banner = PhoneUi.row(context).apply {
            tag = "cast_operation_banner"
            background = borderedShape(MODAL_ROW, MODAL_BORDER, 12, strokeWidthDp = 1)
            setPadding(dp(12), dp(6), dp(6), dp(6))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        val spinner = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accentColor)
        }
        val bannerTv = PhoneUi.text(context, "", 13f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val (cancelWrap, _) = buildPillButton(
            text = context.getString(R.string.cast_speakers_action_cancel),
            bgColor = MODAL_CARD,
            textColor = PhoneUi.TEXT,
            strokeColor = null,
            a11yDesc = context.getString(R.string.cast_speakers_action_cancel)
        ) {
            PhoneCastRouting.currentOrNull()?.speakerCoordinator?.cancelBulkAddRemaining()
            refresh()
        }
        cancelWrap.tag = "cast_bulk_cancel_btn"
        cancelWrap.visibility = View.GONE
        opBanner = banner
        opBannerSpinner = spinner
        opBannerText = bannerTv
        opBannerCancelWrap = cancelWrap
        banner.addView(spinner, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
        banner.addView(bannerTv, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        banner.addView(cancelWrap)
        headerWrap.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); marginEnd = dp(6) })

        val headerDivider = View(context).apply {
            setBackgroundColor(MODAL_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
        }

        // Scrollable middle body
        val bodyCol = PhoneUi.column(context).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        // Compact Now Playing card with properly scaled 48dp Play/Pause button
        val nowCard = PhoneUi.row(context).apply {
            background = PhoneUi.shape(context, MODAL_CARD, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val nowTextCol = PhoneUi.column(context)
        val titleTv = PhoneUi.text(context, context.getString(R.string.app_name), 15f).apply {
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
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rippleSurface(PhoneUi.shape(context, accentColor, 999))
            contentDescription = context.getString(R.string.cast_speakers_pause)
            isEnabled = false
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener {
                if (ownedReceiver() != null) {
                    PhoneCastRouting.currentOrNull()?.controller?.toggleRemotePlayback()
                    refresh()
                }
            }
        }
        transportBtn = playPause
        nowCard.addView(nowTextCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        nowCard.addView(playPause, LinearLayout.LayoutParams(dp(48), dp(48)))
        bodyCol.addView(nowCard)

        // VOLUME / GROUP VOLUME section (preserves cast_receiver_volume & cast_receiver_volume_label tags)
        val volLabel = sectionHeader(context.getString(R.string.cast_speakers_volume_group)).apply {
            tag = "cast_receiver_volume_label"
        }
        label = volLabel
        bodyCol.addView(volLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        val volCard = PhoneUi.row(context).apply {
            background = PhoneUi.shape(context, MODAL_CARD, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val volIcon = ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_volume)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        }
        val volSeek = SeekBar(context).apply {
            tag = "cast_receiver_volume"
            contentDescription = context.getString(R.string.cast_speakers_volume_desc)
            max = 50
            isEnabled = false
            progressTintList = ColorStateList.valueOf(accentColor)
            thumbTintList = ColorStateList.valueOf(accentColor)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser) {
                        if (groupTouchInProgress) {
                            val dragSession = groupDragSession
                            val dragClient = groupDragClient
                            if (groupTouchInvalidated ||
                                verifyLiveMutationOwnership(dragSession, dragClient) == null
                            ) {
                                groupTouchInvalidated = true
                                groupDragSession = null
                                groupDragClient = null
                                refresh()
                                return
                            }
                            groupVolumeOptimisticValue = value
                            volumePct?.text = "${value * 2}%"
                            writeVolumeForBound(dragSession, dragClient, value)
                        } else {
                            // Discrete keyboard / accessibility adjustment (no active touch gesture).
                            val live = ownedReceiver()
                            val remote = client
                            if (live == null || remote == null ||
                                verifyLiveMutationOwnership(live, remote) == null
                            ) {
                                refresh()
                                return
                            }
                            groupVolumeOptimisticValue = value
                            volumePct?.text = "${value * 2}%"
                            writeVolumeForBound(live, remote, value)
                            scheduleGroupVolumeSettle(live, remote)
                        }
                    } else if (!groupTouchInProgress && SystemClock.elapsedRealtime() >= groupVolumeSettleUntilMs) {
                        volumePct?.text = "${value * 2}%"
                    }
                }
                override fun onStartTrackingTouch(view: SeekBar) {
                    groupTouchInProgress = true
                    val live = ownedReceiver()
                    val remote = client
                    if (live == null || remote == null) {
                        groupTouchInvalidated = true
                        groupDragSession = null
                        groupDragClient = null
                        refresh()
                        return
                    }
                    groupTouchInvalidated = false
                    groupDragSession = live
                    groupDragClient = remote
                    groupVolumeOptimisticValue = view.progress
                    groupVolumeSettleRunnable?.let { mainHandler.removeCallbacks(it) }
                }
                override fun onStopTrackingTouch(view: SeekBar) {
                    val dragSession = groupDragSession
                    val dragClient = groupDragClient
                    val wasValid = groupTouchInProgress && !groupTouchInvalidated
                    groupTouchInProgress = false
                    groupTouchInvalidated = false
                    groupDragSession = null
                    groupDragClient = null
                    if (!wasValid || verifyLiveMutationOwnership(dragSession, dragClient) == null) {
                        invalidateGroupVolumeGesture()
                        refresh()
                        return
                    }
                    groupVolumeOptimisticValue = view.progress
                    volumePct?.text = "${view.progress * 2}%"
                    writeVolumeForBound(dragSession, dragClient, view.progress)
                    scheduleGroupVolumeSettle(dragSession!!, dragClient!!)
                }
            })
        }
        val pctTv = PhoneUi.text(context, "0%", 13f, muted = true).apply {
            tag = "cast_receiver_volume_pct"
            gravity = Gravity.END
            minWidth = dp(48)
        }
        slider = volSeek
        volumePct = pctTv
        volCard.addView(volIcon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
        volCard.addView(volSeek, LinearLayout.LayoutParams(0, -2, 1f))
        volCard.addView(pctTv, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        bodyCol.addView(volCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // PLAYING NOW section
        val playingLabel = sectionHeader(context.getString(R.string.cast_speakers_playing_now))
        activeSectionLabel = playingLabel
        bodyCol.addView(playingLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        val activeCol = PhoneUi.column(context).apply { tag = "cast_active_speakers_list" }
        activeContainer = activeCol
        bodyCol.addView(activeCol, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // ADD SPEAKERS section + queued Add all · N pill
        val addHeader = PhoneUi.row(context).apply { visibility = View.GONE }
        val addTitleCol = PhoneUi.column(context)
        addTitleCol.addView(sectionHeader(context.getString(R.string.cast_speakers_add_section)))
        val addSub = PhoneUi.text(context, context.getString(R.string.cast_speakers_add_subtitle), 12f, muted = true)
        addSectionSub = addSub
        addTitleCol.addView(addSub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val (addAllButtonWrap, addAllButtonPill) = buildPillButton(
            text = context.getString(R.string.cast_speakers_add_all, 0),
            bgColor = MODAL_ROW,
            textColor = accentColor,
            strokeColor = accentColor,
            a11yDesc = context.getString(R.string.cast_speakers_add_all_desc, 0)
        ) {
            triggerBulkAdd()
        }
        addAllButtonWrap.tag = "cast_add_all_btn"
        addAllButtonWrap.visibility = View.GONE
        addAllWrap = addAllButtonWrap
        addAllPill = addAllButtonPill
        addHeaderRow = addHeader
        addHeader.addView(addTitleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        addHeader.addView(addAllButtonWrap)
        bodyCol.addView(addHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        val addCol = PhoneUi.column(context).apply { tag = "cast_available_speakers_list" }
        addContainer = addCol
        bodyCol.addView(addCol, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // SWITCH DEVICE OR GROUP section
        val switchHeader = PhoneUi.column(context).apply { visibility = View.GONE }
        switchHeader.addView(sectionHeader(context.getString(R.string.cast_speakers_switch_section)))
        switchHeader.addView(
            PhoneUi.text(context, context.getString(R.string.cast_speakers_switch_subtitle), 12f, muted = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
        )
        switchHeaderCol = switchHeader
        bodyCol.addView(switchHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        val switchCol = PhoneUi.column(context).apply { tag = "cast_switch_speakers_list" }
        switchContainer = switchCol
        bodyCol.addView(switchCol, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // Explicit unavailable/empty explanation
        val emptyTv = PhoneUi.text(context, "", 13f, muted = true).apply {
            tag = "cast_speakers_empty_state"
            setPadding(dp(4), dp(8), dp(4), dp(4))
            visibility = View.GONE
        }
        emptyStateView = emptyTv
        bodyCol.addView(emptyTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val scrollBody = AnchoredScrollView(context).apply {
            tag = "cast_speakers_scroll_body"
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setBackgroundColor(Color.TRANSPARENT)
            onExplicitRevealRequest = { clearPendingScrollAnchor() }
            addView(bodyCol, ViewGroup.LayoutParams(-1, -2))
        }
        scrollView = scrollBody
        bodyContentView = bodyCol

        // Sticky Footer
        val footerDivider = View(context).apply {
            setBackgroundColor(MODAL_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
        }
        val footerWrap = PhoneUi.column(context).apply {
            tag = "cast_speakers_footer"
            setPadding(dp(16), dp(10), dp(16), dp(14))
        }

        val phoneRow = PhoneUi.row(context).apply {
            background = PhoneUi.shape(context, MODAL_ROW, 14)
            setPadding(dp(12), dp(6), dp(8), dp(6))
        }
        phoneRow.addView(ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_phone_device)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
        val phoneLabels = PhoneUi.column(context)
        phoneLabels.addView(PhoneUi.text(context, context.getString(R.string.cast_speakers_this_phone), 14f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        phoneLabels.addView(
            PhoneUi.text(context, context.getString(R.string.cast_speakers_this_phone_subtitle), 12f, muted = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        phoneRow.addView(phoneLabels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        val (playWrap, playPill) = buildPillButton(
            text = context.getString(R.string.cast_speakers_action_play_here),
            bgColor = MODAL_CARD,
            textColor = PhoneUi.TEXT,
            strokeColor = null,
            a11yDesc = "${context.getString(R.string.cast_speakers_action_play_here)} — ${context.getString(R.string.cast_speakers_this_phone_subtitle)}"
        ) {
            if (ownedReceiver() != null) {
                invalidateGroupVolumeGesture()
                cancelPendingMemberVolumes()
                val routing = PhoneCastRouting.currentOrNull()
                if (routing?.playLocallyFromCast() == true) {
                    localErrorNotice = null
                    refresh()
                } else {
                    localErrorNotice = context.getString(R.string.cast_speakers_err_handoff_failed)
                    refresh()
                }
            } else {
                refresh()
            }
        }
        playWrap.tag = "cast_play_here_chip"
        playHereWrap = playWrap
        playHerePill = playPill
        phoneRow.addView(playWrap)
        footerWrap.addView(phoneRow)

        val actions = LinearLayout(context).apply {
            orientation = if (largeFont) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val discBtn = TextView(context).apply {
            tag = "cast_disconnect_btn"
            text = context.getString(R.string.cast_speakers_action_disconnect)
            textSize = 14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.TEXT)
            background = rippleSurface(PhoneUi.shape(context, MODAL_CARD, 14))
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
            applyButtonSemantics(this)
            setOnClickListener {
                if (ownedReceiver() != null) {
                    cancelPendingMemberVolumes()
                    val routing = PhoneCastRouting.currentOrNull()
                    routing?.speakerCoordinator?.interruptForSupersedingAction()
                    val endAction = {
                        CastContext.getSharedInstance(context).sessionManager.endCurrentSession(false)
                    }
                    val ended = routing?.controller?.endCastSessionWithGuard(false, endAction)
                        ?: runCatching(endAction).isSuccess
                    if (ended) {
                        dismiss()
                    } else {
                        localErrorNotice = context.getString(R.string.cast_speakers_err_disconnect_failed)
                        refresh()
                    }
                }
            }
        }
        val stopBtn = TextView(context).apply {
            tag = "cast_stop_casting_btn"
            text = context.getString(R.string.cast_speakers_action_stop)
            textSize = 14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.WARNING)
            background = rippleSurface(borderedShape(MODAL_ROW, PhoneUi.WARNING, 14))
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            applyButtonSemantics(this)
            setOnClickListener {
                if (ownedReceiver() != null) {
                    cancelPendingMemberVolumes()
                    val routing = PhoneCastRouting.currentOrNull()
                    routing?.speakerCoordinator?.interruptForSupersedingAction()
                    val endAction = {
                        CastContext.getSharedInstance(context).sessionManager.endCurrentSession(true)
                    }
                    val ended = routing?.controller?.endCastSessionWithGuard(true, endAction)
                        ?: runCatching(endAction).isSuccess
                    if (ended) {
                        dismiss()
                    } else {
                        localErrorNotice = context.getString(R.string.cast_speakers_err_stop_failed)
                        refresh()
                    }
                }
            }
        }
        disconnectBtn = discBtn
        stopCastingBtn = stopBtn
        footerActionRow = actions
        if (largeFont) {
            actions.addView(discBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            actions.addView(stopBtn, LinearLayout.LayoutParams(-1, -2))
        } else {
            actions.addView(discBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            actions.addView(stopBtn, LinearLayout.LayoutParams(0, -2, 1f))
        }
        footerWrap.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val panel = ModalPanelLayout(
            context = context,
            headerView = headerWrap,
            headerDivider = headerDivider,
            scrollBody = scrollBody,
            bodyContent = bodyCol,
            footerDivider = footerDivider,
            footerView = footerWrap,
            largeFont = largeFont
        ).apply {
            tag = "cast_speakers_modal_panel"
            background = borderedShape(MODAL_SURFACE, MODAL_BORDER, radiusDp = 24, strokeWidthDp = 1)
            clipToOutline = true
            elevation = dp(12).toFloat()
            ViewCompat.setAccessibilityPaneTitle(this, context.getString(R.string.cast_speakers_title))
        }

        return FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(panel, FrameLayout.LayoutParams(-1, -2))
        }
    }

    private fun sectionHeader(text: String): TextView =
        PhoneUi.text(context, text, 11f, muted = true).apply {
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            ViewCompat.setAccessibilityHeading(this, true)
        }

    private fun buildPillButton(
        text: String,
        bgColor: Int,
        textColor: Int,
        strokeColor: Int? = null,
        a11yDesc: String = text,
        onClick: () -> Unit
    ): Pair<FrameLayout, TextView> {
        val pill = TextView(context).apply {
            this.text = text
            textSize = 12f
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textColor)
            background = rippleSurface(
                if (strokeColor != null) borderedShape(bgColor, strokeColor, 999)
                else PhoneUi.shape(context, bgColor, 999)
            )
            setPadding(dp(12), dp(7), dp(12), dp(7))
            minimumHeight = dp(34)
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val wrap = FrameLayout(context).apply {
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = a11yDesc
            applyButtonSemantics(this)
            addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            setOnClickListener { onClick() }
        }
        return wrap to pill
    }

    override fun onStart() {
        super.onStart()
        applyModalWindowAndChrome()
        slider = mediaControlView?.findViewWithTag("cast_receiver_volume")
        label = mediaControlView?.findViewWithTag("cast_receiver_volume_label")
        rebindCurrentSession()
        startRouteObservers()
        runCatching {
            val routing = PhoneCastRouting.currentOrNull()
            if (routing != null) {
                routing.registerSpeakerDialogObserver()
                val listener = { rebindAndRefresh() }
                routingListener = listener
                routing.listeners.add(listener)
            }
        }
        refresh()
    }

    internal fun stopForTest() = onStop()

    internal fun startForTest() = onStart()

    internal fun rebindCurrentSessionForTest() = rebindCurrentSession()

    override fun onStop() {
        chromeAdapter?.detach()
        chromeAdapter = null
        clearPendingScrollAnchor()
        scrollView?.clearFocusSuppression()
        volumeAttachmentEpoch += 1
        invalidateGroupVolumeGesture()
        cancelPendingMemberVolumes()
        routingListener?.let { listener ->
            runCatching {
                PhoneCastRouting.currentOrNull()?.let { routing ->
                    routing.listeners.remove(listener)
                    routing.unregisterSpeakerDialogObserver()
                }
            }
        }
        routingListener = null
        stopFallbackRouteObservers()
        detachListeners()
        cast = null
        client = null
        groupTouchInProgress = false
        groupTouchInvalidated = false
        groupDragSession = null
        groupDragClient = null
        memberTouchInProgress.clear()
        activeMemberDrags.clear()
        boundMemberDragIdentities.clear()
        memberSettleUntilMs.clear()
        displayedActiveIds = emptyList()
        displayedAddIds = emptyList()
        displayedSwitchIds = emptyList()
        cachedActiveById.clear()
        cachedAvailableById.clear()
        localErrorNotice = null
        super.onStop()
    }

    private fun clearPendingScrollAnchor() {
        val listener = pendingScrollAnchorListener ?: return
        pendingScrollAnchorListener = null
        runCatching {
            scrollView?.viewTreeObserver?.let { vto ->
                if (vto.isAlive) vto.removeOnPreDrawListener(listener)
            }
        }
    }

    private fun invalidateGroupVolumeGesture() {
        volumeAttachmentEpoch += 1
        if (groupTouchInProgress) {
            groupTouchInvalidated = true
        }
        groupDragSession = null
        groupDragClient = null
        groupVolumeSettleUntilMs = 0L
        groupSettleSession = null
        groupSettleClient = null
        groupVolumeSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        groupVolumeSettleRunnable = null
    }

    private fun invalidateMemberVolumeGestures() {
        volumeAttachmentEpoch += 1
        activeMemberDrags.clear()
        boundMemberDragIdentities.clear()
        memberSettleUntilMs.clear()
        cancelPendingMemberVolumes()
    }

    private fun scheduleGroupVolumeSettle(boundSession: CastSession, boundClient: RemoteMediaClient) {
        groupSettleSession = boundSession
        groupSettleClient = boundClient
        groupVolumeSettleUntilMs = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
        groupVolumeSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        val reconcile = Runnable {
            groupVolumeSettleUntilMs = 0L
            groupSettleSession = null
            groupSettleClient = null
            refresh()
        }
        groupVolumeSettleRunnable = reconcile
        mainHandler.postDelayed(reconcile, VOLUME_SETTLE_MS)
    }

    private fun applyModalWindowAndChrome() {
        runCatching {
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0.60f)
            }
            chromeAdapter?.detach()
            chromeAdapter = AndroidXChromeAdapter(this).also { it.attach() }
        }
    }

    private fun startRouteObservers() {
        if (PhoneCastRouting.currentOrNull() != null) return
        runCatching {
            val router = MediaRouter.getInstance(context)
            fallbackAxRouter = router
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
            fallbackAxCallback = cb
            router.addCallback(selector, cb, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        }
    }

    private fun stopFallbackRouteObservers() {
        runCatching {
            val router = fallbackAxRouter
            val cb = fallbackAxCallback
            if (router != null && cb != null) router.removeCallback(cb)
        }
        fallbackAxRouter = null
        fallbackAxCallback = null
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
            // Mark any active touch gestures as invalidated without resetting touch-in-progress state,
            // so continued MOVE/UP events from the old gesture are rejected until finger release.
            invalidateGroupVolumeGesture()
            invalidateMemberVolumeGestures()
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

    private fun readDialogSnapshot(receiver: CastSession?, owned: Boolean): PhoneCastRouting.FullSpeakerSnapshot {
        snapshotOverrideForTest?.let { return it(receiver ?: cast, owned) }
        PhoneCastRouting.currentOrNull()?.let { routing ->
            return routing.readSpeakerSnapshot(explicitSession = receiver ?: cast, explicitOwned = owned)
        }
        val deviceId = runCatching { receiver?.castDevice?.deviceId ?: cast?.castDevice?.deviceId }.getOrNull()
        val deviceName = runCatching { receiver?.castDevice?.friendlyName ?: cast?.castDevice?.friendlyName }.getOrNull()
        val discoveredAx = mutableListOf<PhoneCastSpeakerState.RouteRecord>()
        var selectedAxId: String? = null
        runCatching {
            val router = fallbackAxRouter ?: MediaRouter.getInstance(context)
            val selector = runCatching { CastContext.getSharedInstance(context).mergedSelector }.getOrNull()
            val selected = router.selectedRoute
            if (!selected.isDefault) selectedAxId = selected.id
            router.routes.forEach { route ->
                if (!route.isDefault && route.isEnabled &&
                    (selector == null || route.matchesSelector(selector))
                ) {
                    discoveredAx.add(PhoneCastRouting.axRouteToRecord(route, isSelected = route.id == selectedAxId))
                }
            }
        }
        val state = PhoneCastSpeakerState.build(
            selectedMr2 = emptyList(),
            deselectableIds = emptySet(),
            selectableMr2 = emptyList(),
            discoveredAx = discoveredAx,
            selectedAxId = selectedAxId,
            fallbackActiveName = deviceName,
            fallbackActiveId = deviceId
        )
        return PhoneCastRouting.FullSpeakerSnapshot(
            owned = owned,
            session = receiver ?: cast,
            controllerId = null,
            state = state,
            selectableMr2Count = 0,
            deselectableMr2Count = 0,
            axDiscoveredCount = discoveredAx.size
        )
    }

    private fun refresh() {
        chromeAdapter?.enforceHidden()
        val receiver = ownedReceiver()
        val owned = receiver != null
        val routing = PhoneCastRouting.currentOrNull()
        val coordinator = routing?.speakerCoordinator
        val full = readDialogSnapshot(receiver, owned)
        val snapshot = full.state

        if (!owned) {
            invalidateGroupVolumeGesture()
            invalidateMemberVolumeGestures()
        }

        // Master volume section (preserves exact cast_receiver_volume & cast_receiver_volume_label contract)
        slider?.isEnabled = owned
        val singleVolume = snapshot.activeSpeakers.size <= 1
        label?.text = when {
            !owned -> context.getString(R.string.cast_speakers_volume_unavailable)
            singleVolume -> context.getString(R.string.cast_speakers_volume_single)
            else -> context.getString(R.string.cast_speakers_volume_group)
        }
        if (receiver != null) {
            try {
                val vol = (receiver.volume * 50).roundToInt().coerceIn(0, 50)
                val sameDrag = groupTouchInProgress && !groupTouchInvalidated &&
                    groupDragSession === receiver && groupDragClient === client
                val sameSettle = SystemClock.elapsedRealtime() < groupVolumeSettleUntilMs &&
                    groupSettleSession === receiver && groupSettleClient === client
                val settling = sameDrag || sameSettle
                if (!settling) {
                    slider?.progress = vol
                    volumePct?.text = "${vol * 2}%"
                } else {
                    volumePct?.text = "${groupVolumeOptimisticValue * 2}%"
                }
            } catch (error: RuntimeException) {
                slider?.isEnabled = false
                android.util.Log.w("PhoneCastReceiverDialog", "Receiver volume unavailable", error)
            }
        } else {
            volumePct?.text = "—"
        }

        // Now Playing header + Play/Pause
        val payload = routing?.nowPlayingSummary()
        val fallbackTitle = client?.mediaInfo?.metadata
            ?.getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE)
            ?.takeIf { it.isNotBlank() }
        nowTitle?.text = payload?.title?.takeIf { it.isNotBlank() }
            ?: fallbackTitle
            ?: context.getString(R.string.app_name)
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
            contentDescription = context.getString(
                if (remotePlaying) R.string.cast_speakers_pause else R.string.cast_speakers_play
            )
        }

        // Sticky operation / notice banner
        renderOperationBanner(coordinator)

        // Sticky footer buttons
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
        playHereWrap?.apply {
            isEnabled = owned
            alpha = if (owned) 1f else 0.4f
        }

        // Speaker lists (stable in-place updates)
        refreshSpeakers(receiver, owned, full, coordinator)
    }

    private fun renderOperationBanner(coordinator: PhoneCastSpeakerCoordinator?) {
        val banner = opBanner ?: return
        val spinner = opBannerSpinner ?: return
        val textTv = opBannerText ?: return
        val cancelWrap = opBannerCancelWrap ?: return

        val op = coordinator?.state ?: PhoneCastSpeakerCoordinator.OpState.Idle
        val notice = coordinator?.activeNotice()
        when (op) {
            is PhoneCastSpeakerCoordinator.OpState.BulkAdding -> {
                val shownIdx = (op.completedCount + if (op.inFlight != null) 1 else 0)
                    .coerceIn(1, op.totalCount.coerceAtLeast(1))
                banner.visibility = View.VISIBLE
                spinner.visibility = View.VISIBLE
                textTv.setTextColor(PhoneUi.TEXT)
                textTv.text = context.getString(
                    if (op.cancelledRemaining) R.string.cast_speakers_status_cancelling_bulk
                    else R.string.cast_speakers_status_adding_bulk,
                    shownIdx,
                    op.totalCount
                )
                cancelWrap.visibility = if (op.cancelledRemaining) View.GONE else View.VISIBLE
                return
            }
            is PhoneCastSpeakerCoordinator.OpState.Migrating -> {
                banner.visibility = View.VISIBLE
                spinner.visibility = View.VISIBLE
                textTv.setTextColor(PhoneUi.TEXT)
                textTv.text = if (op.phase == PhoneCastSpeakerCoordinator.MigrationPhase.READDING_SURVIVORS) {
                    val idx = (op.reconnectedSurvivors + 1).coerceAtMost(op.totalSurvivors.coerceAtLeast(1))
                    context.getString(R.string.cast_speakers_status_reconnecting, idx, op.totalSurvivors)
                } else {
                    context.getString(R.string.cast_speakers_status_moving, op.targetName)
                }
                cancelWrap.visibility = View.GONE
                return
            }
            is PhoneCastSpeakerCoordinator.OpState.Switching -> {
                banner.visibility = View.VISIBLE
                spinner.visibility = View.VISIBLE
                textTv.setTextColor(PhoneUi.TEXT)
                textTv.text = context.getString(R.string.cast_speakers_status_switching, op.name)
                cancelWrap.visibility = View.GONE
                return
            }
            is PhoneCastSpeakerCoordinator.OpState.LocalHandoff -> {
                banner.visibility = View.VISIBLE
                spinner.visibility = View.VISIBLE
                textTv.setTextColor(PhoneUi.TEXT)
                textTv.text = context.getString(R.string.cast_speakers_status_handoff)
                cancelWrap.visibility = View.GONE
                return
            }
            else -> Unit
        }
        val msg = localErrorNotice ?: notice?.message
        val isErr = localErrorNotice != null || notice?.isError == true
        if (!msg.isNullOrBlank()) {
            banner.visibility = View.VISIBLE
            spinner.visibility = View.GONE
            textTv.setTextColor(if (isErr) PhoneUi.WARNING else PhoneUi.TEXT)
            textTv.text = msg
            cancelWrap.visibility = View.GONE
        } else {
            banner.visibility = View.GONE
        }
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

    private fun triggerBulkAdd() {
        val routing = PhoneCastRouting.currentOrNull() ?: return
        val receiver = ownedReceiver() ?: return
        val snap = routing.readSpeakerSnapshot(explicitSession = receiver, explicitOwned = true)
        val targets = snap.state.addableSpeakers.map {
            PhoneCastSpeakerCoordinator.TargetItem(it.id, it.name, it.aliases)
        }
        if (targets.isNotEmpty()) {
            localErrorNotice = null
            routing.speakerCoordinator.requestBulkAdd(targets)
            refresh()
        }
    }

    internal fun applySpeakerSnapshotForTest(
        full: PhoneCastRouting.FullSpeakerSnapshot,
        coordinator: PhoneCastSpeakerCoordinator? = null
    ) {
        val receiver = ownedReceiver()
        refreshSpeakers(receiver, receiver != null, full, coordinator)
    }

    private fun refreshSpeakers(
        receiver: CastSession?,
        owned: Boolean,
        full: PhoneCastRouting.FullSpeakerSnapshot,
        coordinator: PhoneCastSpeakerCoordinator?
    ) {
        val activeCol = activeContainer ?: return
        val addCol = addContainer ?: return
        val switchCol = switchContainer ?: return
        val rawSnapshot = full.state

        val activeIdsRedacted = PhoneDiagnosticLog.redactIdList(rawSnapshot.activeSpeakers.map { it.id })
        val controllerRedacted = PhoneDiagnosticLog.redactIdentity(full.controllerId ?: "none")
        val axSelectedRedacted = PhoneDiagnosticLog.redactIdentity(full.selectedAxId ?: "none")
        val telemetry = "controller=$controllerRedacted active=${rawSnapshot.activeSpeakers.size} " +
            "activeIds=$activeIdsRedacted selectable=${full.selectableMr2Count} " +
            "deselectable=${full.deselectableMr2Count} add=${rawSnapshot.addableSpeakers.size} " +
            "switch=${rawSnapshot.switchableSpeakers.size} ax=${full.axDiscoveredCount} " +
            "axSelected=$axSelectedRedacted op=${coordinator?.statusSummaryForLog() ?: "none"}"
        if (telemetry != lastLoggedSpeakersSummary) {
            lastLoggedSpeakersSummary = telemetry
            PhoneDiagnosticLog.record("CastSpeakers", telemetry)
        }

        val visualOverride = coordinator?.pendingVisualOverride() ?: PhoneCastSpeakerCoordinator.PendingVisualOverride()
        val snapshot = stabilizeDisplaySnapshot(
            raw = rawSnapshot,
            override = visualOverride,
            cachedActive = cachedActiveById,
            cachedAvailable = cachedAvailableById,
            previousActiveOrder = displayedActiveIds
        )
        snapshot.activeSpeakers.forEach { cachedActiveById[it.id] = it }
        snapshot.addableSpeakers.forEach { cachedAvailableById[it.id] = it }

        val targetActiveOrder = snapshot.activeSpeakers.map { it.id }
        val targetAddOrder = snapshot.addableSpeakers.map { it.id }
        val targetSwitchOrder = snapshot.switchableSpeakers.map { it.id }
        val structureChanged = displayedActiveIds != targetActiveOrder ||
            displayedAddIds != targetAddOrder ||
            displayedSwitchIds != targetSwitchOrder
        val scrollAnchor = if (structureChanged) {
            captureScrollAnchor(targetActiveOrder.toSet(), targetAddOrder.toSet(), targetSwitchOrder.toSet())
        } else null

        val count = snapshot.activeSpeakers.size.coerceAtLeast(if (owned) 1 else 0)
        activeBadge?.text = context.resources.getQuantityString(R.plurals.cast_speakers_connected_count, count, count)
        activeBadge?.visibility = if (count > 0) View.VISIBLE else View.GONE

        val boundSession = receiver
        val boundClient = if (owned) client else null
        val boundControllerId = full.controllerId
        val showIndividualSliders = snapshot.activeSpeakers.size > 1
        val coordinatorBusy = coordinator?.isBusy() == true

        if (structureChanged) {
            scrollView?.beginReconcileFocusSuppression()
        }

        // Reconcile PLAYING NOW rows stably in place without removeAllViews()
        activeSectionLabel?.visibility = if (snapshot.activeSpeakers.isEmpty()) View.GONE else View.VISIBLE
        reconcileActiveRows(
            container = activeCol,
            speakers = snapshot.activeSpeakers,
            isIndividualKnown = snapshot.isIndividualMembershipKnown,
            showSliders = showIndividualSliders,
            owned = owned,
            coordinator = coordinator,
            coordinatorBusy = coordinatorBusy,
            boundSession = boundSession,
            boundClient = boundClient,
            boundControllerId = boundControllerId
        )

        // ADD SPEAKERS section
        val addable = snapshot.addableSpeakers
        addHeaderRow?.visibility = if (addable.isNotEmpty()) View.VISIBLE else View.GONE
        addCol.visibility = if (addable.isNotEmpty()) View.VISIBLE else View.GONE
        val showAddAll = owned && addable.size >= 2 && boundControllerId != null && !coordinatorBusy
        addAllWrap?.visibility = if (showAddAll) View.VISIBLE else View.GONE
        addAllWrap?.contentDescription = context.getString(R.string.cast_speakers_add_all_desc, addable.size)
        addAllPill?.text = context.getString(R.string.cast_speakers_add_all, addable.size)
        reconcileAvailableRows(
            container = addCol,
            holders = addRowHolders,
            speakers = addable,
            owned = owned,
            coordinator = coordinator,
            coordinatorBusy = coordinatorBusy,
            boundSession = boundSession,
            boundClient = boundClient,
            boundControllerId = boundControllerId
        )

        // SWITCH DEVICE OR GROUP section
        val switchable = snapshot.switchableSpeakers
        switchHeaderCol?.visibility = if (switchable.isNotEmpty()) View.VISIBLE else View.GONE
        switchCol.visibility = if (switchable.isNotEmpty()) View.VISIBLE else View.GONE
        reconcileAvailableRows(
            container = switchCol,
            holders = switchRowHolders,
            speakers = switchable,
            owned = owned,
            coordinator = coordinator,
            coordinatorBusy = coordinatorBusy,
            boundSession = boundSession,
            boundClient = boundClient,
            boundControllerId = boundControllerId
        )

        displayedActiveIds = targetActiveOrder
        displayedAddIds = targetAddOrder
        displayedSwitchIds = targetSwitchOrder

        // Explicit empty/unavailable state
        emptyStateView?.apply {
            val msg = when {
                !owned -> context.getString(R.string.cast_speakers_session_ended)
                addable.isEmpty() && switchable.isEmpty() ->
                    context.getString(R.string.cast_speakers_empty_none)
                else -> null
            }
            text = msg.orEmpty()
            visibility = if (msg == null) View.GONE else View.VISIBLE
        }

        if (structureChanged) {
            scrollView?.finishReconcilePass()
        }

        if (scrollAnchor != null) {
            restoreScrollAnchorOnPreDraw(scrollAnchor.first, scrollAnchor.second)
        }
    }

    private fun topRelativeToBody(view: View, body: View): Int {
        var top = 0
        var cur: View? = view
        while (cur != null && cur !== body) {
            top += cur.top
            cur = cur.parent as? View
        }
        return top
    }

    private fun captureScrollAnchor(
        targetActiveIds: Set<String>,
        targetAddIds: Set<String>,
        targetSwitchIds: Set<String>
    ): Pair<View, Int>? {
        val sv = scrollView ?: return null
        val body = bodyContentView ?: return null
        if (sv.scrollY <= 0) return null
        val candidates = mutableListOf<View>()
        activeRowHolders.forEach { (id, holder) ->
            if (id in targetActiveIds && holder.root.visibility == View.VISIBLE) candidates.add(holder.root)
        }
        addHeaderRow?.takeIf { it.visibility == View.VISIBLE && targetAddIds.isNotEmpty() }?.let(candidates::add)
        addRowHolders.forEach { (id, holder) ->
            if (id in targetAddIds && holder.root.visibility == View.VISIBLE) candidates.add(holder.root)
        }
        switchHeaderCol?.takeIf { it.visibility == View.VISIBLE && targetSwitchIds.isNotEmpty() }?.let(candidates::add)
        switchRowHolders.forEach { (id, holder) ->
            if (id in targetSwitchIds && holder.root.visibility == View.VISIBLE) candidates.add(holder.root)
        }
        val scrollY = sv.scrollY
        var bestVisible: Pair<View, Int>? = null
        var bestVisibleTop = Int.MAX_VALUE
        var bestIntersecting: Pair<View, Int>? = null
        var bestIntersectingTop = Int.MAX_VALUE
        for (view in candidates) {
            val top = topRelativeToBody(view, body)
            val bottom = top + view.height
            if (bottom <= scrollY) continue
            val offset = top - scrollY
            if (top < bestIntersectingTop) {
                bestIntersectingTop = top
                bestIntersecting = view to offset
            }
            if (top >= scrollY && top < bestVisibleTop) {
                bestVisibleTop = top
                bestVisible = view to offset
            }
        }
        return bestVisible ?: bestIntersecting
    }

    private fun restoreScrollAnchorOnPreDraw(anchorView: View, viewportOffset: Int) {
        val sv = scrollView ?: return
        val body = bodyContentView ?: return
        clearPendingScrollAnchor()
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (sv.viewTreeObserver.isAlive) {
                    sv.viewTreeObserver.removeOnPreDrawListener(this)
                }
                if (pendingScrollAnchorListener !== this) return true
                pendingScrollAnchorListener = null
                sv.clearFocusSuppression()
                if (anchorView.visibility == View.VISIBLE && anchorView.parent != null) {
                    val newTop = topRelativeToBody(anchorView, body)
                    val maxScroll = (body.height - sv.height).coerceAtLeast(0)
                    val targetY = (newTop - viewportOffset).coerceIn(0, maxScroll)
                    if (targetY != sv.scrollY) {
                        sv.scrollTo(0, targetY)
                    }
                }
                return true
            }
        }
        pendingScrollAnchorListener = listener
        sv.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun reconcileActiveRows(
        container: LinearLayout,
        speakers: List<PhoneCastSpeakerState.ActiveSpeaker>,
        isIndividualKnown: Boolean,
        showSliders: Boolean,
        owned: Boolean,
        coordinator: PhoneCastSpeakerCoordinator?,
        coordinatorBusy: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?
    ) {
        val toKeep = speakers.map { it.id }.toSet()
        activeRowHolders.keys.filter { it !in toKeep }.forEach { evictedId ->
            activeRowHolders.remove(evictedId)?.let { holder ->
                if (holder.root.hasFocus()) holder.root.clearFocus()
                container.removeView(holder.root)
            }
            boundMemberDragIdentities.remove(evictedId)
            activeMemberDrags.remove(evictedId)
            memberTouchInProgress.remove(evictedId)
            memberSettleUntilMs.remove(evictedId)
            memberPendingVolumeRunnables.remove(evictedId)?.let { mainHandler.removeCallbacks(it) }
        }

        speakers.forEachIndexed { idx, speaker ->
            val holder = activeRowHolders.getOrPut(speaker.id) { createActiveRowHolder(speaker) }
            val lp = (holder.root.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(-1, -2)
            val desiredTop = if (idx > 0) dp(8) else 0
            if (lp.topMargin != desiredTop) {
                lp.topMargin = desiredTop
                holder.root.layoutParams = lp
            }
            val currentIdx = container.indexOfChild(holder.root)
            if (currentIdx == -1) {
                container.addView(holder.root, idx.coerceAtMost(container.childCount), lp)
            } else if (currentIdx != idx) {
                if (holder.root.hasFocus()) holder.root.clearFocus()
                container.removeView(holder.root)
                container.addView(holder.root, idx.coerceAtMost(container.childCount), lp)
            }
            bindActiveRowHolder(
                holder = holder,
                speaker = speaker,
                totalActive = speakers.size,
                isIndividualKnown = isIndividualKnown,
                showSlider = showSliders,
                owned = owned,
                coordinator = coordinator,
                coordinatorBusy = coordinatorBusy,
                boundSession = boundSession,
                boundClient = boundClient,
                boundControllerId = boundControllerId
            )
        }
    }

    private fun createActiveRowHolder(speaker: PhoneCastSpeakerState.ActiveSpeaker): ActiveRowHolder {
        val accentColor = accent()
        val card = PhoneUi.column(context).apply {
            background = borderedShape(MODAL_CARD, accentColor, 14, strokeWidthDp = 1)
            setPadding(dp(12), dp(10), dp(10), dp(10))
        }
        val topRow = PhoneUi.row(context)
        val icon = ImageView(context).apply {
            imageTintList = ColorStateList.valueOf(PhoneUi.TEXT)
        }
        val labelCol = PhoneUi.column(context)
        val nameTv = PhoneUi.text(context, speaker.name, 14f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = PhoneUi.text(context, "", 12f, muted = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        labelCol.addView(nameTv)
        labelCol.addView(subTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        val check = CheckBox(context).apply {
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            gravity = Gravity.CENTER
            buttonTintList = ColorStateList.valueOf(accentColor)
        }
        val passivePill = TextView(context).apply {
            text = context.getString(R.string.cast_speakers_badge_active)
            textSize = 12f
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PhoneUi.TEXT)
            background = PhoneUi.shape(context, PASSIVE_PILL_BG, 999)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
        }
        val pendingRow = PhoneUi.row(context).apply {
            background = borderedShape(MODAL_ROW, accentColor, 999, strokeWidthDp = 1)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
        }
        val pendingSpinner = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accentColor)
        }
        val pendingTv = PhoneUi.text(context, "", 12f).apply {
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }
        pendingRow.addView(pendingSpinner, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(6) })
        pendingRow.addView(pendingTv)

        topRow.addView(icon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
        topRow.addView(labelCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        topRow.addView(check)
        topRow.addView(passivePill)
        topRow.addView(pendingRow)
        card.addView(topRow)

        val volRow = PhoneUi.row(context).apply { visibility = View.GONE }
        val volIcon = ImageView(context).apply {
            setImageResource(R.drawable.phone_ic_volume)
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        }
        val pctTv = PhoneUi.text(context, "0%", 12f, muted = true).apply {
            gravity = Gravity.END
            minWidth = dp(44)
        }
        val seek = SeekBar(context).apply {
            tag = "cast_member_volume_${PhoneCastSpeakerState.canonicalKey(speaker.id)}"
            progressTintList = ColorStateList.valueOf(accentColor)
            thumbTintList = ColorStateList.valueOf(accentColor)
            val speakerId = speaker.id
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                // Per-SeekBar gesture state persists even if the row is evicted, replaced, or rebound
                // mid-touch, so continued MOVE/UP events from an invalidated finger never leak into the
                // discrete keyboard/accessibility path or write to a replacement attachment.
                private var touchInProgress = false
                private var touchDrag: ActiveMemberDrag? = null
                private var touchEpoch = -1

                override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    if (touchInProgress) {
                        val drag = touchDrag
                        val liveHolderMatch = activeRowHolders[speakerId]?.seekBar === view
                        val currentBound = boundMemberDragIdentities[speakerId]
                        if (drag == null ||
                            !liveHolderMatch ||
                            touchEpoch != volumeAttachmentEpoch ||
                            currentBound != drag ||
                            verifyLiveMutationOwnership(drag.session, drag.client) == null
                        ) {
                            touchDrag = null
                            activeMemberDrags.remove(speakerId)
                            memberPendingVolumeRunnables.remove(speakerId)?.let { mainHandler.removeCallbacks(it) }
                            refresh()
                            return
                        }
                        pctTv.text = "${((value.toFloat() / drag.volMax) * 100f).roundToInt()}%"
                        scheduleCoalescedMemberVolume(
                            boundSession = drag.session,
                            boundClient = drag.client,
                            boundControllerId = drag.controllerId,
                            memberRouteId = speakerId,
                            writableAxRouteId = drag.writableAxRouteId,
                            value = value,
                            immediate = false
                        )
                    } else {
                        // Discrete keyboard / accessibility adjustment (no active touch gesture).
                        if (activeRowHolders[speakerId]?.seekBar !== view) return
                        val bound = boundMemberDragIdentities[speakerId]
                        if (bound == null || verifyLiveMutationOwnership(bound.session, bound.client) == null) {
                            refresh()
                            return
                        }
                        pctTv.text = "${((value.toFloat() / bound.volMax) * 100f).roundToInt()}%"
                        memberSettleUntilMs[speakerId] = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
                        scheduleCoalescedMemberVolume(
                            boundSession = bound.session,
                            boundClient = bound.client,
                            boundControllerId = bound.controllerId,
                            memberRouteId = speakerId,
                            writableAxRouteId = bound.writableAxRouteId,
                            value = value,
                            immediate = true
                        )
                        mainHandler.postDelayed({
                            if (speakerId !in memberTouchInProgress) {
                                memberSettleUntilMs.remove(speakerId)
                                refresh()
                            }
                        }, VOLUME_SETTLE_MS)
                    }
                }

                override fun onStartTrackingTouch(view: SeekBar) {
                    touchInProgress = true
                    val bound = boundMemberDragIdentities[speakerId]
                    if (activeRowHolders[speakerId]?.seekBar === view &&
                        bound != null &&
                        verifyLiveMutationOwnership(bound.session, bound.client) != null
                    ) {
                        touchDrag = bound
                        touchEpoch = volumeAttachmentEpoch
                        memberTouchInProgress.add(speakerId)
                        activeMemberDrags[speakerId] = bound
                    } else {
                        touchDrag = null
                        touchEpoch = -1
                        activeMemberDrags.remove(speakerId)
                        refresh()
                    }
                }

                override fun onStopTrackingTouch(view: SeekBar) {
                    val drag = touchDrag
                    val epoch = touchEpoch
                    touchInProgress = false
                    touchDrag = null
                    touchEpoch = -1
                    memberTouchInProgress.remove(speakerId)
                    activeMemberDrags.remove(speakerId)
                    val liveHolderMatch = activeRowHolders[speakerId]?.seekBar === view
                    if (drag == null ||
                        !liveHolderMatch ||
                        epoch != volumeAttachmentEpoch ||
                        boundMemberDragIdentities[speakerId] != drag ||
                        verifyLiveMutationOwnership(drag.session, drag.client) == null
                    ) {
                        memberPendingVolumeRunnables.remove(speakerId)?.let { mainHandler.removeCallbacks(it) }
                        refresh()
                        return
                    }
                    memberSettleUntilMs[speakerId] = SystemClock.elapsedRealtime() + VOLUME_SETTLE_MS
                    scheduleCoalescedMemberVolume(
                        boundSession = drag.session,
                        boundClient = drag.client,
                        boundControllerId = drag.controllerId,
                        memberRouteId = speakerId,
                        writableAxRouteId = drag.writableAxRouteId,
                        value = view.progress,
                        immediate = true
                    )
                    mainHandler.postDelayed({
                        if (speakerId !in memberTouchInProgress) {
                            memberSettleUntilMs.remove(speakerId)
                            refresh()
                        }
                    }, VOLUME_SETTLE_MS)
                }
            })
        }
        volRow.addView(volIcon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
        volRow.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
        volRow.addView(pctTv, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        card.addView(volRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        return ActiveRowHolder(
            root = card,
            icon = icon,
            name = nameTv,
            subtitle = subTv,
            checkBox = check,
            passivePill = passivePill,
            pendingRow = pendingRow,
            pendingText = pendingTv,
            volRow = volRow,
            seekBar = seek,
            pct = pctTv
        )
    }

    private fun bindActiveRowHolder(
        holder: ActiveRowHolder,
        speaker: PhoneCastSpeakerState.ActiveSpeaker,
        totalActive: Int,
        isIndividualKnown: Boolean,
        showSlider: Boolean,
        owned: Boolean,
        coordinator: PhoneCastSpeakerCoordinator?,
        coordinatorBusy: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?
    ) {
        val accentColor = accent()
        holder.icon.setImageResource(iconForKind(speaker.kind))
        holder.name.text = speaker.name

        val isRemoving = coordinator?.isRouteRemoving(speaker.id) == true
        val isMigrating = coordinator?.isRouteMigrating(speaker.id) == true
        val canMigrate = !speaker.canDeselect &&
            totalActive >= 2 &&
            speaker.migrationTargetRouteId != null &&
            speaker.migrationTargetName != null

        val subText = when {
            isRemoving -> context.getString(R.string.cast_speakers_action_removing)
            isMigrating -> context.getString(R.string.cast_speakers_action_moving)
            totalActive == 1 && speaker.kind == PhoneCastSpeakerState.SpeakerKind.GROUP ->
                context.getString(R.string.cast_speakers_active_group)
            totalActive == 1 && isIndividualKnown ->
                context.getString(R.string.cast_speakers_only_active)
            canMigrate && totalActive == 2 ->
                context.getString(R.string.cast_speakers_remove_moves_to, speaker.migrationTargetName)
            canMigrate && totalActive >= 3 ->
                context.getString(R.string.cast_speakers_remove_moves_multi)
            !speaker.canDeselect && totalActive >= 2 ->
                context.getString(R.string.cast_speakers_cant_remove)
            else -> null
        }
        holder.subtitle.text = subText.orEmpty()
        holder.subtitle.visibility = if (subText == null) View.GONE else View.VISIBLE

        holder.checkBox.setOnCheckedChangeListener(null)
        when {
            isRemoving || isMigrating -> {
                holder.checkBox.visibility = View.GONE
                holder.passivePill.visibility = View.GONE
                holder.pendingRow.visibility = View.VISIBLE
                holder.pendingText.text = context.getString(
                    if (isMigrating) R.string.cast_speakers_action_moving
                    else R.string.cast_speakers_action_removing
                )
            }
            totalActive >= 2 && (speaker.canDeselect || canMigrate) -> {
                holder.pendingRow.visibility = View.GONE
                holder.passivePill.visibility = View.GONE
                holder.checkBox.visibility = View.VISIBLE
                holder.checkBox.isChecked = true
                val canTap = owned && !coordinatorBusy && (if (speaker.canDeselect) boundControllerId != null else true)
                holder.checkBox.isEnabled = canTap
                holder.checkBox.buttonTintList = ColorStateList.valueOf(if (canTap) accentColor else PhoneUi.MUTED)
                holder.checkBox.contentDescription = if (canMigrate) {
                    context.getString(R.string.cast_speakers_move_off_desc, speaker.name, speaker.migrationTargetName)
                } else {
                    context.getString(R.string.cast_speakers_remove_desc, speaker.name)
                }
                holder.checkBox.setOnCheckedChangeListener { box, checked ->
                    if (!checked) {
                        // Keep confirmed selection visual intact until provider confirms removal/migration!
                        box.isChecked = true
                        if (verifyLiveMutationOwnership(boundSession, boundClient) == null) {
                            refresh()
                            return@setOnCheckedChangeListener
                        }
                        localErrorNotice = null
                        if (speaker.canDeselect) {
                            coordinator?.requestRemoveSpeaker(speaker.id, speaker.name)
                        } else if (canMigrate) {
                            cancelPendingMemberVolumes()
                            coordinator?.requestMigrateOffSpeaker(speaker)
                        }
                        refresh()
                    }
                }
            }
            else -> {
                holder.pendingRow.visibility = View.GONE
                holder.checkBox.visibility = View.GONE
                holder.passivePill.visibility = View.VISIBLE
            }
        }

        val writableId = speaker.writableAxRouteId
        val volMax = if (writableId != null && speaker.writableVolumeMax > 0) {
            speaker.writableVolumeMax
        } else {
            speaker.volumeMax
        }
        val canShowSlider = showSlider && speaker.volume != null && volMax > 0
        holder.volRow.visibility = if (canShowSlider) View.VISIBLE else View.GONE
        if (!canShowSlider) {
            boundMemberDragIdentities.remove(speaker.id)
            if (speaker.id in memberTouchInProgress) {
                activeMemberDrags.remove(speaker.id)
                memberPendingVolumeRunnables.remove(speaker.id)?.let { mainHandler.removeCallbacks(it) }
            }
            return
        }

        val writableTarget = writableId?.takeIf { owned && speaker.writableVolumeMax > 0 && !isMigrating && !isRemoving }
        val writable = writableTarget != null
        val newIdentity = writableTarget?.let {
            ActiveMemberDrag(
                session = boundSession,
                client = boundClient,
                controllerId = boundControllerId,
                writableAxRouteId = it,
                volMax = volMax
            )
        }
        if (newIdentity != null) {
            boundMemberDragIdentities[speaker.id] = newIdentity
        } else {
            boundMemberDragIdentities.remove(speaker.id)
        }

        if (speaker.id in memberTouchInProgress) {
            val liveDrag = activeMemberDrags[speaker.id]
            val sameActiveDrag = liveDrag != null &&
                newIdentity != null &&
                liveDrag.session === newIdentity.session &&
                liveDrag.client === newIdentity.client &&
                liveDrag.controllerId == newIdentity.controllerId &&
                liveDrag.writableAxRouteId == newIdentity.writableAxRouteId &&
                liveDrag.volMax == newIdentity.volMax
            if (sameActiveDrag) {
                // Keep ongoing gesture listener and thumb undisturbed while attachment & route still match.
                return
            }
            // Attachment/session/route changed mid-touch: drop activeDrag so listener's local
            // touchInProgress rejects continued MOVE/UP events until finger release.
            activeMemberDrags.remove(speaker.id)
            memberSettleUntilMs.remove(speaker.id)
            memberPendingVolumeRunnables.remove(speaker.id)?.let { mainHandler.removeCallbacks(it) }
        }

        val clamped = speaker.volume!!.coerceIn(0, volMax)
        if (holder.seekBar.max != volMax) holder.seekBar.max = volMax
        holder.seekBar.isEnabled = writable
        holder.seekBar.alpha = if (writable) 1f else 0.45f
        holder.seekBar.contentDescription = context.getString(R.string.cast_speakers_volume_member_desc, speaker.name)
        val isSettling = (speaker.id in memberTouchInProgress && activeMemberDrags[speaker.id] != null) ||
            SystemClock.elapsedRealtime() < (memberSettleUntilMs[speaker.id] ?: 0L)
        if (!isSettling) {
            holder.seekBar.progress = clamped
            holder.pct.text = "${((clamped.toFloat() / volMax) * 100f).roundToInt()}%"
        }
    }

    private fun scheduleCoalescedMemberVolume(
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?,
        memberRouteId: String,
        writableAxRouteId: String,
        value: Int,
        immediate: Boolean
    ) {
        memberPendingVolumeRunnables.remove(memberRouteId)?.let { mainHandler.removeCallbacks(it) }
        val execute = Runnable {
            memberPendingVolumeRunnables.remove(memberRouteId)
            if (verifyLiveMutationOwnership(boundSession, boundClient) == null) {
                refresh()
                return@Runnable
            }
            val wrote = memberVolumeHandlerForTest?.invoke(
                boundControllerId, memberRouteId, writableAxRouteId, value
            ) ?: run {
                val routing = PhoneCastRouting.currentOrNull() ?: return@Runnable
                routing.setVerifiedMemberVolume(boundControllerId, memberRouteId, writableAxRouteId, value)
            }
            memberLastWriteMs[memberRouteId] = SystemClock.elapsedRealtime()
            if (!wrote) {
                memberSettleUntilMs.remove(memberRouteId)
                refresh()
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - (memberLastWriteMs[memberRouteId] ?: 0L)
        if (immediate || elapsed >= MEMBER_VOLUME_COALESCE_MS) {
            execute.run()
        } else {
            memberPendingVolumeRunnables[memberRouteId] = execute
            mainHandler.postDelayed(execute, MEMBER_VOLUME_COALESCE_MS - elapsed)
        }
    }

    private fun cancelPendingMemberVolumes() {
        memberPendingVolumeRunnables.values.forEach { mainHandler.removeCallbacks(it) }
        memberPendingVolumeRunnables.clear()
        memberLastWriteMs.clear()
    }

    private fun reconcileAvailableRows(
        container: LinearLayout,
        holders: MutableMap<String, AvailableRowHolder>,
        speakers: List<PhoneCastSpeakerState.AvailableSpeaker>,
        owned: Boolean,
        coordinator: PhoneCastSpeakerCoordinator?,
        coordinatorBusy: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?
    ) {
        val toKeep = speakers.map { it.id }.toSet()
        holders.keys.filter { it !in toKeep }.forEach { evictedId ->
            holders.remove(evictedId)?.let { holder ->
                if (holder.root.hasFocus()) holder.root.clearFocus()
                container.removeView(holder.root)
            }
        }

        speakers.forEachIndexed { idx, speaker ->
            val holder = holders.getOrPut(speaker.id) { createAvailableRowHolder(speaker) }
            val lp = (holder.root.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(-1, -2)
            val desiredTop = if (idx > 0) dp(6) else 0
            if (lp.topMargin != desiredTop) {
                lp.topMargin = desiredTop
                holder.root.layoutParams = lp
            }
            val currentIdx = container.indexOfChild(holder.root)
            if (currentIdx == -1) {
                container.addView(holder.root, idx.coerceAtMost(container.childCount), lp)
            } else if (currentIdx != idx) {
                if (holder.root.hasFocus()) holder.root.clearFocus()
                container.removeView(holder.root)
                container.addView(holder.root, idx.coerceAtMost(container.childCount), lp)
            }
            bindAvailableRowHolder(
                holder = holder,
                speaker = speaker,
                owned = owned,
                coordinator = coordinator,
                coordinatorBusy = coordinatorBusy,
                boundSession = boundSession,
                boundClient = boundClient,
                boundControllerId = boundControllerId
            )
        }
    }

    private fun createAvailableRowHolder(speaker: PhoneCastSpeakerState.AvailableSpeaker): AvailableRowHolder {
        val accentColor = accent()
        val row = PhoneUi.row(context).apply {
            background = PhoneUi.shape(context, MODAL_ROW, 14)
            setPadding(dp(12), dp(6), dp(8), dp(6))
        }
        val icon = ImageView(context).apply {
            imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        }
        val labels = PhoneUi.column(context)
        val nameTv = PhoneUi.text(context, speaker.name, 14f).apply {
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = PhoneUi.text(context, "", 12f, muted = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        labels.addView(nameTv)
        labels.addView(subTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })

        val (actionWrap, actionPill) = buildPillButton(
            text = "",
            bgColor = MODAL_ROW,
            textColor = accentColor,
            strokeColor = accentColor,
            a11yDesc = speaker.name
        ) {}

        val pendingPill = PhoneUi.row(context).apply {
            background = borderedShape(MODAL_SURFACE, accentColor, 999, strokeWidthDp = 1)
            setPadding(dp(10), dp(7), dp(12), dp(7))
            minimumHeight = dp(34)
            visibility = View.GONE
        }
        val pendingSpin = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accentColor)
        }
        val pendingTv = PhoneUi.text(context, "", 12f).apply {
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }
        pendingPill.addView(pendingSpin, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(6) })
        pendingPill.addView(pendingTv)

        row.addView(icon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        row.addView(actionWrap)
        row.addView(pendingPill)

        return AvailableRowHolder(
            root = row,
            icon = icon,
            name = nameTv,
            subtitle = subTv,
            actionWrap = actionWrap,
            actionPill = actionPill,
            pendingPill = pendingPill,
            pendingText = pendingTv
        )
    }

    private fun bindAvailableRowHolder(
        holder: AvailableRowHolder,
        speaker: PhoneCastSpeakerState.AvailableSpeaker,
        owned: Boolean,
        coordinator: PhoneCastSpeakerCoordinator?,
        coordinatorBusy: Boolean,
        boundSession: CastSession?,
        boundClient: RemoteMediaClient?,
        boundControllerId: String?
    ) {
        val accentColor = accent()
        holder.icon.setImageResource(iconForKind(speaker.kind))
        holder.name.text = speaker.name
        holder.subtitle.text = speaker.subtitle.orEmpty()
        holder.subtitle.visibility = if (speaker.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE

        val isAdding = coordinator?.isRouteAdding(speaker.id) == true
        val isSwitching = coordinator?.isRouteSwitching(speaker.id) == true
        if (isAdding || isSwitching) {
            holder.actionWrap.visibility = View.GONE
            holder.pendingPill.visibility = View.VISIBLE
            holder.pendingText.text = context.getString(
                if (isAdding) R.string.cast_speakers_action_adding else R.string.cast_speakers_action_switching
            )
            return
        }

        holder.pendingPill.visibility = View.GONE
        holder.actionWrap.visibility = View.VISIBLE

        if (speaker.canAddToGroup) {
            val enabled = owned && boundControllerId != null &&
                (!coordinatorBusy || coordinator?.canQueueAddWhileBusy() == true)
            holder.actionWrap.tag = "cast_add_speaker_${PhoneCastSpeakerState.canonicalKey(speaker.id)}"
            holder.actionWrap.contentDescription = context.getString(R.string.cast_speakers_add_desc, speaker.name)
            holder.actionWrap.isEnabled = enabled
            holder.actionWrap.alpha = if (enabled) 1f else 0.45f
            holder.actionPill.text = context.getString(R.string.cast_speakers_action_add)
            holder.actionPill.setTextColor(accentColor)
            holder.actionPill.background = rippleSurface(borderedShape(MODAL_ROW, accentColor, 999))
            holder.actionWrap.setOnClickListener {
                if (verifyLiveMutationOwnership(boundSession, boundClient) != null &&
                    boundControllerId != null && Build.VERSION.SDK_INT >= 30
                ) {
                    localErrorNotice = null
                    coordinator?.requestAddSpeaker(speaker.id, speaker.name)
                    refresh()
                } else {
                    refresh()
                }
            }
        } else {
            val enabled = owned && !coordinatorBusy
            holder.actionWrap.tag = "cast_switch_speaker_${PhoneCastSpeakerState.canonicalKey(speaker.id)}"
            holder.actionWrap.contentDescription = context.getString(R.string.cast_speakers_switch_desc, speaker.name)
            holder.actionWrap.isEnabled = enabled
            holder.actionWrap.alpha = if (enabled) 1f else 0.45f
            holder.actionPill.text = context.getString(R.string.cast_speakers_action_switch)
            holder.actionPill.setTextColor(PhoneUi.TEXT)
            holder.actionPill.background = rippleSurface(PhoneUi.shape(context, MODAL_CARD, 999))
            holder.actionWrap.setOnClickListener {
                if (verifyLiveMutationOwnership(boundSession, boundClient) != null) {
                    localErrorNotice = null
                    cancelPendingMemberVolumes()
                    coordinator?.requestSwitchDestination(speaker.id, speaker.name, speaker.aliases)
                    refresh()
                } else {
                    refresh()
                }
            }
        }
    }

    private fun iconForKind(kind: PhoneCastSpeakerState.SpeakerKind): Int = when (kind) {
        PhoneCastSpeakerState.SpeakerKind.DISPLAY -> R.drawable.phone_ic_tv_display
        PhoneCastSpeakerState.SpeakerKind.GROUP -> R.drawable.phone_ic_speaker_group
        PhoneCastSpeakerState.SpeakerKind.SPEAKER -> R.drawable.phone_ic_speaker
    }

    private fun writeVolumeForBound(
        expectedSession: CastSession?,
        expectedClient: RemoteMediaClient?,
        value: Int
    ) {
        val receiver = verifyLiveMutationOwnership(expectedSession, expectedClient)
        if (receiver == null) {
            invalidateGroupVolumeGesture()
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
            groupVolumeOptimisticValue = value
            view.progress = value
            volumePct?.text = "${value * 2}%"
            writeVolume(value)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) true
        else super.onKeyUp(keyCode, event)

    /**
     * Bounds total dialog height inside MediaRouteControllerDialog's wrap_content container using
     * actual window/inset bounds. Keeps header and footer pinned at full accessible control height
     * on standard viewports, and automatically moves footer controls into the scroll area on
     * constrained-height / large-font viewports so no button is ever clipped or compressed.
     */
    private class ModalPanelLayout(
        context: Context,
        private val headerView: View,
        private val headerDivider: View,
        private val scrollBody: ScrollView,
        private val bodyContent: LinearLayout,
        private val footerDivider: View,
        private val footerView: View,
        private val largeFont: Boolean
    ) : LinearLayout(context) {
        private var footerSticky = true
        private var pendingModeSwitch = false

        init {
            orientation = VERTICAL
            addView(headerView, LayoutParams(-1, -2))
            addView(headerDivider, LayoutParams(-1, PhoneUi.dp(context, 1)))
            addView(scrollBody, LayoutParams(-1, -2))
            val initialAvail = computeAvailableHeightPx()
            val constrainedInitially = initialAvail < PhoneUi.dp(context, 520) ||
                (largeFont && initialAvail < PhoneUi.dp(context, 680))
            if (constrainedInitially) {
                footerSticky = false
                bodyContent.addView(
                    footerDivider,
                    LayoutParams(-1, PhoneUi.dp(context, 1)).apply { topMargin = PhoneUi.dp(context, 12) }
                )
                bodyContent.addView(footerView, LayoutParams(-1, -2))
            } else {
                footerSticky = true
                addView(footerDivider, LayoutParams(-1, PhoneUi.dp(context, 1)))
                addView(footerView, LayoutParams(-1, -2))
            }
        }

        private fun computeAvailableHeightPx(): Int {
            val usablePx = if (Build.VERSION.SDK_INT >= 30) {
                runCatching {
                    val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                    val metrics = wm?.currentWindowMetrics
                    if (metrics != null) {
                        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                        )
                        (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(0)
                    } else 0
                }.getOrDefault(0)
            } else {
                val frame = Rect()
                runCatching { getWindowVisibleDisplayFrame(frame) }
                if (frame.height() > 0) frame.height() else 0
            }
            val fallbackPx = context.resources.displayMetrics.heightPixels
            val basePx = if (usablePx > 0) minOf(usablePx, fallbackPx) else fallbackPx
            return (basePx - PhoneUi.dp(context, 32)).coerceAtLeast(PhoneUi.dp(context, 240))
        }

        private fun scheduleFallbackToScrollingFooter() {
            if (pendingModeSwitch || !footerSticky) return
            pendingModeSwitch = true
            post {
                pendingModeSwitch = false
                if (!footerSticky) return@post
                footerSticky = false
                removeView(footerDivider)
                removeView(footerView)
                bodyContent.addView(
                    footerDivider,
                    LayoutParams(-1, PhoneUi.dp(context, 1)).apply { topMargin = PhoneUi.dp(context, 12) }
                )
                bodyContent.addView(footerView, LayoutParams(-1, -2))
                requestLayout()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val verticalBudget = computeAvailableHeightPx()
            val specMode = MeasureSpec.getMode(heightMeasureSpec)
            val specSize = MeasureSpec.getSize(heightMeasureSpec)
            val maxHeight = if (specMode == MeasureSpec.UNSPECIFIED || specSize <= 0) {
                verticalBudget
            } else {
                minOf(specSize, verticalBudget)
            }
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val widthSize = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val childWidthSpec = if (widthMode != MeasureSpec.UNSPECIFIED && widthSize > 0) {
                MeasureSpec.makeMeasureSpec(widthSize, MeasureSpec.EXACTLY)
            } else {
                MeasureSpec.makeMeasureSpec(widthSize, widthMode)
            }
            val atMostMax = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
            headerView.measure(childWidthSpec, atMostMax)
            headerDivider.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(PhoneUi.dp(context, 1), MeasureSpec.EXACTLY))

            if (footerSticky) {
                footerDivider.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(PhoneUi.dp(context, 1), MeasureSpec.EXACTLY))
                // Measure footer at full accessible height (no artificial 44% cap that clips stacked buttons).
                footerView.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))

                val fixedHeight = headerView.measuredHeight +
                    headerDivider.measuredHeight +
                    footerDivider.measuredHeight +
                    footerView.measuredHeight +
                    paddingTop + paddingBottom
                val remainingForBody = (maxHeight - fixedHeight).coerceAtLeast(0)
                if (remainingForBody < PhoneUi.dp(context, 120)) {
                    scheduleFallbackToScrollingFooter()
                }
                scrollBody.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(remainingForBody, MeasureSpec.AT_MOST))
                val totalHeight = (fixedHeight + scrollBody.measuredHeight).coerceAtMost(maxHeight)
                val measuredW = maxOf(
                    headerView.measuredWidth,
                    scrollBody.measuredWidth,
                    footerView.measuredWidth
                ) + paddingLeft + paddingRight
                setMeasuredDimension(
                    resolveSize(measuredW, widthMeasureSpec),
                    resolveSize(totalHeight, heightMeasureSpec)
                )
            } else {
                val fixedHeight = headerView.measuredHeight +
                    headerDivider.measuredHeight +
                    paddingTop + paddingBottom
                val remainingForScroll = (maxHeight - fixedHeight).coerceAtLeast(0)
                scrollBody.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(remainingForScroll, MeasureSpec.AT_MOST))
                val totalHeight = (fixedHeight + scrollBody.measuredHeight).coerceAtMost(maxHeight)
                val measuredW = maxOf(headerView.measuredWidth, scrollBody.measuredWidth) +
                    paddingLeft + paddingRight
                setMeasuredDimension(
                    resolveSize(measuredW, widthMeasureSpec),
                    resolveSize(totalHeight, heightMeasureSpec)
                )
            }
        }
    }

    /**
     * Narrow compatibility adapter for AndroidX MediaRouteControllerDialog's internal chrome.
     * Hides stock title/controls/buttonPanel (including guarding against update() resurrecting
     * AndroidX's Disconnect button) and clears opaque container backgrounds.
     */
    private class AndroidXChromeAdapter(private val dialog: MediaRouteControllerDialog) {
        private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        private var attachedDecor: View? = null

        private val hiddenResourceNames = listOf(
            "mr_title_bar",
            "mr_default_control",
            "mr_control_divider",
            "mr_volume_control",
            "mr_control_playback_ctrl",
            "buttonPanel"
        )
        private val transparentContainerNames = listOf(
            "mr_expandable_area",
            "mr_dialog_area",
            "mr_custom_control"
        )

        fun attach() {
            enforceHidden()
            val decor = dialog.window?.decorView ?: return
            attachedDecor = decor
            val listener = ViewTreeObserver.OnPreDrawListener {
                enforceHidden()
                true
            }
            preDrawListener = listener
            decor.viewTreeObserver.addOnPreDrawListener(listener)
        }

        fun detach() {
            val decor = attachedDecor
            val listener = preDrawListener
            if (decor != null && listener != null && decor.viewTreeObserver.isAlive) {
                decor.viewTreeObserver.removeOnPreDrawListener(listener)
            }
            preDrawListener = null
            attachedDecor = null
        }

        fun enforceHidden() {
            val ctx = dialog.context
            hiddenResourceNames.forEach { name ->
                val id = ctx.resources.getIdentifier(name, "id", ctx.packageName)
                if (id != 0) {
                    dialog.findViewById<View>(id)?.let { view ->
                        if (view.visibility != View.GONE) view.visibility = View.GONE
                    }
                }
            }
            val dialogAreaId = ctx.resources.getIdentifier("mr_dialog_area", "id", ctx.packageName)
            listOf(android.R.id.button1, android.R.id.button2, android.R.id.button3).forEach { id ->
                dialog.findViewById<View>(id)?.let { view ->
                    if (view.visibility != View.GONE) view.visibility = View.GONE
                    (view.parent as? View)?.let { parent ->
                        if (parent.id != android.R.id.content && parent.id != dialogAreaId &&
                            parent.visibility != View.GONE
                        ) {
                            parent.visibility = View.GONE
                        }
                    }
                }
            }
            transparentContainerNames.forEach { name ->
                val id = ctx.resources.getIdentifier(name, "id", ctx.packageName)
                if (id != 0) {
                    dialog.findViewById<View>(id)?.let { view ->
                        if (view.background !is ColorDrawable ||
                            (view.background as? ColorDrawable)?.color != Color.TRANSPARENT
                        ) {
                            view.setBackgroundColor(Color.TRANSPARENT)
                        }
                    }
                }
            }
        }
    }

    /**
     * Suppresses reconciliation-induced focus-jump scrolling across the active row update and its
     * ensuing layout pass, while preserving explicit rectangle/accessibility reveal requests
     * (`ACTION_SHOW_ON_SCREEN` / `requestChildRectangleOnScreen`) and normal DPAD/keyboard focus
     * scrolling once layout finishes.
     */
    private class AnchoredScrollView(context: Context) : ScrollView(context) {
        var onExplicitRevealRequest: (() -> Unit)? = null
        private var suppressFocusScrollUntilPostLayout = false
        private var inExplicitRectRequest = false

        fun beginReconcileFocusSuppression() {
            suppressFocusScrollUntilPostLayout = true
        }

        fun finishReconcilePass() {
            if (!isLayoutRequested) {
                suppressFocusScrollUntilPostLayout = false
            }
        }

        fun clearFocusSuppression() {
            suppressFocusScrollUntilPostLayout = false
        }

        override fun requestChildRectangleOnScreen(
            child: View,
            rectangle: Rect,
            immediate: Boolean
        ): Boolean {
            onExplicitRevealRequest?.invoke()
            inExplicitRectRequest = true
            return try {
                super.requestChildRectangleOnScreen(child, rectangle, immediate)
            } finally {
                inExplicitRectRequest = false
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            suppressFocusScrollUntilPostLayout = false
        }

        override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int =
            if (suppressFocusScrollUntilPostLayout && !inExplicitRectRequest) 0
            else super.computeScrollDeltaToGetChildRectOnScreen(rect)
    }

    private data class ActiveRowHolder(
        val root: LinearLayout,
        val icon: ImageView,
        val name: TextView,
        val subtitle: TextView,
        val checkBox: CheckBox,
        val passivePill: TextView,
        val pendingRow: LinearLayout,
        val pendingText: TextView,
        val volRow: LinearLayout,
        val seekBar: SeekBar,
        val pct: TextView
    )

    private data class AvailableRowHolder(
        val root: LinearLayout,
        val icon: ImageView,
        val name: TextView,
        val subtitle: TextView,
        val actionWrap: FrameLayout,
        val actionPill: TextView,
        val pendingPill: LinearLayout,
        val pendingText: TextView
    )

    internal companion object {
        val MODAL_SURFACE = PhoneUi.SURFACE
        val MODAL_CARD = PhoneUi.CONTROL
        val MODAL_ROW = PhoneUi.FIELD
        const val MODAL_BORDER = 0xff55606e.toInt()
        val MODAL_DIVIDER = PhoneUi.CONTROL
        const val PASSIVE_PILL_BG = 0xff424b57.toInt()
        const val RIPPLE_COLOR = 0x33ffffff
        const val VOLUME_SETTLE_MS = 700L
        const val MEMBER_VOLUME_COALESCE_MS = 80L

        private fun matchesRouteId(a: String, b: String): Boolean =
            a == b || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(a) &&
                PhoneCastSpeakerState.isVerifiedGmsCastRouteId(b) &&
                PhoneCastSpeakerState.canonicalKey(a) == PhoneCastSpeakerState.canonicalKey(b))

        /**
         * Keeps speakers with an in-flight add/remove settlement visually anchored in their
         * pre-settled section so GMS/MR2 optimistic membership bounces never yank rows back and
         * forth between PLAYING NOW and ADD SPEAKERS.
         */
        internal fun stabilizeDisplaySnapshot(
            raw: PhoneCastSpeakerState.Snapshot,
            override: PhoneCastSpeakerCoordinator.PendingVisualOverride,
            cachedActive: Map<String, PhoneCastSpeakerState.ActiveSpeaker>,
            cachedAvailable: Map<String, PhoneCastSpeakerState.AvailableSpeaker>,
            previousActiveOrder: List<String> = emptyList()
        ): PhoneCastSpeakerState.Snapshot {
            if (override.holdInAvailableIds.isEmpty() && override.holdInActiveIds.isEmpty()) {
                return raw
            }

            val active = raw.activeSpeakers.toMutableList()
            val addable = raw.addableSpeakers.toMutableList()

            if (override.holdInAvailableIds.isNotEmpty()) {
                val heldFromActive = active.filter { sp ->
                    override.holdInAvailableIds.any { matchesRouteId(sp.id, it) }
                }
                // Never strip activeSpeakers down to empty; only hold optimistically added rows out
                // of activeSpeakers while at least one other active speaker remains visible.
                val removableFromActive = if (active.size > heldFromActive.size) heldFromActive else emptyList()
                if (removableFromActive.isNotEmpty()) {
                    active.removeAll { sp -> removableFromActive.any { it.id == sp.id } }
                }
                var addableModified = false
                override.holdInAvailableIds.forEach { heldId ->
                    val stillShownActive = active.any { matchesRouteId(it.id, heldId) }
                    if (!stillShownActive && addable.none { matchesRouteId(it.id, heldId) }) {
                        val moved = removableFromActive.firstOrNull { matchesRouteId(it.id, heldId) }
                        val restored = cachedAvailable[heldId]
                            ?: cachedAvailable.values.firstOrNull { matchesRouteId(it.id, heldId) }
                            ?: moved?.let {
                                PhoneCastSpeakerState.AvailableSpeaker(
                                    id = it.id,
                                    name = it.name,
                                    kind = it.kind,
                                    canAddToGroup = true,
                                    subtitle = null,
                                    aliases = it.aliases
                                )
                            }
                        if (restored != null) {
                            addable.add(restored)
                            addableModified = true
                        }
                    }
                }
                if (addableModified) {
                    addable.sortWith(
                        compareBy<PhoneCastSpeakerState.AvailableSpeaker>(
                            { it.name.lowercase(Locale.ROOT) },
                            { it.id }
                        )
                    )
                }
            }

            if (override.holdInActiveIds.isNotEmpty()) {
                fun previousIndexOf(routeId: String): Int {
                    val idx = previousActiveOrder.indexOfFirst { matchesRouteId(it, routeId) }
                    return if (idx >= 0) idx else Int.MAX_VALUE
                }
                val toRestore = override.holdInActiveIds
                    .filter { heldId -> active.none { matchesRouteId(it.id, heldId) } }
                    .mapNotNull { heldId ->
                        val restored = cachedActive[heldId]
                            ?: cachedActive.values.firstOrNull { matchesRouteId(it.id, heldId) }
                        restored?.let { previousIndexOf(it.id) to it }
                    }
                    .sortedBy { it.first }

                var restoredAnyActive = false
                for ((prevIdx, restored) in toRestore) {
                    if (prevIdx == Int.MAX_VALUE) {
                        active.add(restored)
                    } else {
                        val insertIdx = active.indexOfFirst { existing -> previousIndexOf(existing.id) > prevIdx }
                        if (insertIdx >= 0) {
                            active.add(insertIdx, restored)
                        } else {
                            active.add(prevIdx.coerceAtMost(active.size), restored)
                        }
                    }
                    restoredAnyActive = true
                }
                override.holdInActiveIds.forEach { heldId ->
                    addable.removeAll { matchesRouteId(it.id, heldId) }
                }
                if (restoredAnyActive) {
                    for (i in active.indices) {
                        val sp = active[i]
                        if (!sp.canDeselect && sp.migrationTargetRouteId == null) {
                            val prev = cachedActive[sp.id]
                                ?: cachedActive.values.firstOrNull { matchesRouteId(it.id, sp.id) }
                            if (prev?.migrationTargetRouteId != null && prev.migrationTargetName != null) {
                                active[i] = sp.copy(
                                    migrationTargetRouteId = prev.migrationTargetRouteId,
                                    migrationTargetName = prev.migrationTargetName,
                                    migrationTargetAliases = prev.migrationTargetAliases,
                                    migrationSurvivorIds = prev.migrationSurvivorIds
                                )
                            }
                        }
                    }
                }
            }

            return raw.copy(
                activeSpeakers = active,
                addableSpeakers = addable
            )
        }
    }
}
