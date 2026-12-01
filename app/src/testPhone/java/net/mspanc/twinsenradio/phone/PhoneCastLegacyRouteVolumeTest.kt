package net.mspanc.twinsenradio.phone

import android.app.Application
import android.content.Context
import android.content.IntentFilter
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.SeekBar
import androidx.fragment.app.FragmentActivity
import androidx.mediarouter.app.MediaRouteControllerDialogFragment
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteProvider
import androidx.mediarouter.media.MediaRouteProviderDescriptor
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import net.mspanc.twinsenradio.R
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// Keep AndroidX router statics in this fixture's platform-service sandbox.
@Config(application = Application::class, sdk = [28],
    instrumentedPackages = ["androidx.mediarouter"])
class PhoneCastLegacyRouteVolumeTest {
    @org.junit.Before fun freshPublicRouter() {
        // AndroidX's singleton can outlive Robolectric's platform service reset between tests.
        org.robolectric.RuntimeEnvironment.getApplication()
            .getSystemService(Context.MEDIA_ROUTER_SERVICE)
        MediaRouter.resetGlobalRouter()
    }

    @org.junit.After fun releasePublicRouter() { MediaRouter.resetGlobalRouter() }

    private class Provider(context: Context) : MediaRouteProvider(context) {
        override fun onCreateRouteController(routeId: String): RouteController = object : RouteController() {}
    }

    @Test fun ordinaryCastButtonShowsActualReceiver16InsteadOfAggregateZero() {
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activity.resources.displayMetrics.heightPixels = (800 * activity.resources.displayMetrics.density).toInt()
        activityController.create().start().resume().visible()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        val router = MediaRouter.getInstance(activity)
        val filter = IntentFilter().apply { addCategory("test.OWNED_CAST") }
        val selector = MediaRouteSelector.Builder().addControlCategory("test.OWNED_CAST").build()
        val provider = Provider(activity)
        val callback = object : MediaRouter.Callback() {}
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        router.addProvider(provider)
        fun descriptor(id: String, volume: Int) = MediaRouteDescriptor.Builder(id, id)
            .addControlFilter(filter)
            .setPlaybackType(MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE)
            .setVolumeHandling(MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE)
            .setVolumeMax(50).setVolume(volume)
            .setConnectionState(MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED)
        provider.descriptor = MediaRouteProviderDescriptor.Builder()
            .addRoute(descriptor("member", 16).build())
            .addRoute(descriptor("group", 0).addGroupMemberId("member").build()).build()
        shadowOf(Looper.getMainLooper()).idle()
        val route = router.routes.single { it.name == "group" }
        route.select()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Fixture must select an ordinary nondefault remote route", router.selectedRoute.isDefault)
        assertEquals(0, router.selectedRoute.volume)
        assertEquals(50, router.selectedRoute.volumeMax)

        val cast = mock(CastSession::class.java)
        val castContext = mock(CastContext::class.java)
        val manager = mock(SessionManager::class.java)
        val remote = mock(RemoteMediaClient::class.java)
        val info = mock(MediaInfo::class.java)
        val status = mock(MediaStatus::class.java)
        `when`(status.playerState).thenReturn(MediaStatus.PLAYER_STATE_PLAYING)
        `when`(remote.mediaStatus).thenReturn(status)
        `when`(castContext.sessionManager).thenReturn(manager)
        `when`(manager.currentCastSession).thenReturn(cast)
        `when`(cast.isConnected).thenReturn(true)
        `when`(cast.volume).thenReturn(0.32)
        `when`(cast.remoteMediaClient).thenReturn(remote)
        `when`(remote.mediaInfo).thenReturn(info)
        `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))
        mockStatic(CastContext::class.java).use { sdk ->
            sdk.`when`<CastContext> { CastContext.getSharedInstance(any(Context::class.java)) }
                .thenReturn(castContext)
            mockStatic(CastButtonFactory::class.java).use { factory ->
                factory.`when`<Unit> {
                    CastButtonFactory.setUpMediaRouteButton(any(Context::class.java), any())
                }.thenAnswer { call ->
                    call.getArgument<androidx.mediarouter.app.MediaRouteButton>(1).routeSelector = selector
                    null
                }
                val controller = PhoneCastController(activity, { null }, { null }, {}, {})
                val button = controller.createButton(root)
                assertTrue("Ordinary public button click must open its dialog", button.performClick())
                activity.supportFragmentManager.executePendingTransactions()
                shadowOf(Looper.getMainLooper()).idle()
                val fragment = activity.supportFragmentManager.fragments
                    .filterIsInstance<MediaRouteControllerDialogFragment>().single()
                val dialog = fragment.dialog!!
                assertTrue("Real AndroidX controller dialog must be showing", dialog.isShowing)
                val slider = dialog.window!!.decorView.findViewWithTag<SeekBar>("cast_receiver_volume")
                assertNotNull("Controller must expose its actual volume slider", slider)
                assertTrue("Controller slider must be visibly shown", slider.isShown)
                assertEquals(View.VISIBLE, slider.visibility)
                assertEquals(50, slider.max)
                assertEquals("Visible slider must match CastSession 0.32, not public aggregate 0",
                    16, slider.progress)
                verify(cast, never()).setVolume(org.mockito.ArgumentMatchers.anyDouble())
                val volumeEvents = org.mockito.ArgumentCaptor.forClass(com.google.android.gms.cast.Cast.Listener::class.java)
                verify(cast).addCastListener(volumeEvents.capture())
                val mediaEvents = org.mockito.ArgumentCaptor.forClass(RemoteMediaClient.Callback::class.java)
                verify(remote).registerCallback(mediaEvents.capture())
                `when`(cast.volume).thenReturn(0.58)
                volumeEvents.value.onVolumeChanged()
                assertEquals(29, slider.progress)
                verify(cast, never()).setVolume(org.mockito.ArgumentMatchers.anyDouble())
                dialog.onKeyDown(android.view.KeyEvent.KEYCODE_VOLUME_UP,
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_VOLUME_UP))
                verify(cast).setVolume(0.60)
                `when`(info.customData).thenReturn(JSONObject().put("app", "foreign-sender"))
                mediaEvents.value.onStatusUpdated()
                assertFalse("Ownership changes disable the visible slider", slider.isEnabled)
                dialog.window!!.decorView.findViewWithTag<View>("cast_stop_casting_btn")?.let {
                    assertFalse("Ownership loss disables Stop Casting", it.isEnabled)
                }
                clearInvocations(cast)
                dialog.onKeyDown(android.view.KeyEvent.KEYCODE_VOLUME_UP,
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_VOLUME_UP))
                verify(cast, never()).setVolume(org.mockito.ArgumentMatchers.anyDouble())
                `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))
                `when`(manager.currentCastSession).thenReturn(mock(CastSession::class.java))
                mediaEvents.value.onStatusUpdated()
                assertFalse("A stale dialog cannot control a replacement session", slider.isEnabled)
                dialog.dismiss()
                verify(cast).removeCastListener(volumeEvents.value)
                verify(remote).unregisterCallback(mediaEvents.value)
            }
        }
        router.removeCallback(callback)
        router.removeProvider(provider)
        activityController.pause().stop().destroy()
    }

    @Test fun restartedDialogRetainsSpeakerViewsAndRebindsAfterStopStart() {
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activity.resources.displayMetrics.heightPixels = (800 * activity.resources.displayMetrics.density).toInt()
        activityController.create().start().resume().visible()

        val cast = mock(CastSession::class.java)
        val castContext = mock(CastContext::class.java)
        val manager = mock(SessionManager::class.java)
        val remote = mock(RemoteMediaClient::class.java)
        val info = mock(MediaInfo::class.java)
        val status = mock(MediaStatus::class.java)
        `when`(status.playerState).thenReturn(MediaStatus.PLAYER_STATE_PLAYING)
        `when`(remote.mediaStatus).thenReturn(status)
        `when`(castContext.sessionManager).thenReturn(manager)
        `when`(manager.currentCastSession).thenReturn(cast)
        `when`(cast.isConnected).thenReturn(true)
        `when`(cast.volume).thenReturn(0.40)
        `when`(cast.remoteMediaClient).thenReturn(remote)
        `when`(remote.mediaInfo).thenReturn(info)
        `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))

        mockStatic(CastContext::class.java).use { sdk ->
            sdk.`when`<CastContext> { CastContext.getSharedInstance(any(Context::class.java)) }
                .thenReturn(castContext)
            val dialog = PhoneCastReceiverDialog(activity)
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            val slider = dialog.window!!.decorView.findViewWithTag<SeekBar>("cast_receiver_volume")
            assertEquals(20, slider.progress)

            // Simulate stop -> start of the same dialog instance with updated volume & metadata.
            dialog.stopForTest()
            `when`(cast.volume).thenReturn(0.70)
            dialog.startForTest()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("Restarted dialog must update volume slider", 35, slider.progress)
            assertNotNull(dialog.window!!.decorView.findViewWithTag<View>("cast_active_speakers_list"))
            assertTrue(dialog.window!!.decorView.findViewWithTag<View>("cast_stop_casting_btn").isEnabled)
            dialog.dismiss()
        }
        activityController.pause().stop().destroy()
    }

    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    @Test fun hidesResurrectedStockDisconnectKeepsFooterVisibleAndLocksVolumePctDuringDrag() {
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activity.resources.displayMetrics.heightPixels = (800 * activity.resources.displayMetrics.density).toInt()
        activityController.create().start().resume().visible()

        val router = MediaRouter.getInstance(activity)
        val filter = IntentFilter().apply { addCategory("test.MANY_CAST") }
        val selector = MediaRouteSelector.Builder().addControlCategory("test.MANY_CAST").build()
        val provider = Provider(activity)
        val callback = object : MediaRouter.Callback() {}
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        router.addProvider(provider)
        val descBuilder = MediaRouteProviderDescriptor.Builder()
        repeat(12) { idx ->
            descBuilder.addRoute(
                MediaRouteDescriptor.Builder("sp-$idx", "Speaker $idx")
                    .addControlFilter(filter)
                    .setPlaybackType(MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE)
                    .setVolumeHandling(MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE)
                    .setVolumeMax(50).setVolume(20)
                    .setCanDisconnect(true)
                    .setConnectionState(MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED)
                    .build()
            )
        }
        provider.descriptor = descBuilder.build()
        shadowOf(Looper.getMainLooper()).idle()
        router.routes.first { it.name == "Speaker 0" }.select()
        shadowOf(Looper.getMainLooper()).idle()

        val cast = mock(CastSession::class.java)
        val castContext = mock(CastContext::class.java)
        val manager = mock(SessionManager::class.java)
        val remote = mock(RemoteMediaClient::class.java)
        val info = mock(MediaInfo::class.java)
        val status = mock(MediaStatus::class.java)
        `when`(status.playerState).thenReturn(MediaStatus.PLAYER_STATE_PLAYING)
        `when`(remote.mediaStatus).thenReturn(status)
        `when`(castContext.sessionManager).thenReturn(manager)
        `when`(castContext.mergedSelector).thenReturn(selector)
        `when`(manager.currentCastSession).thenReturn(cast)
        `when`(cast.isConnected).thenReturn(true)
        `when`(cast.volume).thenReturn(0.30)
        `when`(cast.remoteMediaClient).thenReturn(remote)
        `when`(remote.mediaInfo).thenReturn(info)
        `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))

        mockStatic(CastContext::class.java).use { sdk ->
            sdk.`when`<CastContext> { CastContext.getSharedInstance(any(Context::class.java)) }
                .thenReturn(castContext)
            val dialog = PhoneCastReceiverDialog(activity)
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()

            val decor = dialog.window!!.decorView
            // Transport button must use FIT_CENTER so the 48dp vector never clips inside the circle.
            val transport = decor.findViewWithTag<android.widget.ImageButton>("cast_dialog_transport")
            assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, transport.scaleType)

            // Sticky footer & actions remain visible with full >= 48dp accessible height on portrait viewport.
            val panel = decor.findViewWithTag<View>("cast_speakers_modal_panel")
            val density = activity.resources.displayMetrics.density
            val minTargetPx = (48 * density + 0.5f).toInt()
            panel.measure(
                View.MeasureSpec.makeMeasureSpec((360 * density).toInt(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((760 * density).toInt(), View.MeasureSpec.AT_MOST)
            )
            panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
            val footer = decor.findViewWithTag<View>("cast_speakers_footer")
            val stopBtn = decor.findViewWithTag<View>("cast_stop_casting_btn")
            val playHere = decor.findViewWithTag<View>("cast_play_here_chip")
            val scrollBody = decor.findViewWithTag<View>("cast_speakers_scroll_body")
            assertNotNull(footer)
            assertEquals("Portrait viewport must keep footer sticky in panel", panel, footer.parent)
            assertTrue("Panel must stay within viewport height", panel.measuredHeight <= (760 * density).toInt())
            assertTrue("Footer bottom must stay inside panel bounds", footer.bottom <= panel.measuredHeight)
            assertTrue("Stop Casting must meet 48dp target", stopBtn.measuredHeight >= minTargetPx)
            assertTrue("Play here must meet 48dp target", playHere.measuredHeight >= minTargetPx)
            assertTrue("Scroll body must have positive bounded height", scrollBody.measuredHeight > 0)

            // Simulate AndroidX update() resurrecting stock button1/button2 -> pre-draw guard hides it again!
            val stockBtn1 = dialog.findViewById<View>(android.R.id.button1)
            val stockBtn2 = dialog.findViewById<View>(android.R.id.button2)
            stockBtn1?.visibility = View.VISIBLE
            stockBtn2?.visibility = View.VISIBLE
            decor.viewTreeObserver.dispatchOnPreDraw()
            stockBtn1?.let { assertEquals(View.GONE, it.visibility) }
            stockBtn2?.let { assertEquals(View.GONE, it.visibility) }

            // Drag-time percentage consistency AND immutable session binding on mid-drag session swap!
            val volumeEvents = org.mockito.ArgumentCaptor.forClass(com.google.android.gms.cast.Cast.Listener::class.java)
            verify(cast).addCastListener(volumeEvents.capture())
            val seek = decor.findViewWithTag<SeekBar>("cast_receiver_volume")
            val pct = decor.findViewWithTag<android.widget.TextView>("cast_receiver_volume_pct")
            val listenerField = SeekBar::class.java.getDeclaredField("mOnSeekBarChangeListener").apply {
                isAccessible = true
            }
            val listener = listenerField.get(seek) as SeekBar.OnSeekBarChangeListener
            listener.onStartTrackingTouch(seek)
            listener.onProgressChanged(seek, 40, true)
            assertEquals("80%", pct.text.toString())

            `when`(cast.volume).thenReturn(0.20)
            volumeEvents.value.onVolumeChanged()
            assertEquals("Receiver echo mid-drag must not overwrite percentage", "80%", pct.text.toString())

            // Mid-drag session swap to replacementSession -> continued MOVE and UP events MUST NOT
            // enter the discrete accessibility/keyboard branch or write to replacementSession!
            val replacementSession = mock(CastSession::class.java)
            val replacementRemote = mock(RemoteMediaClient::class.java)
            `when`(replacementSession.isConnected).thenReturn(true)
            `when`(replacementSession.volume).thenReturn(0.25)
            `when`(replacementSession.remoteMediaClient).thenReturn(replacementRemote)
            `when`(replacementRemote.mediaStatus).thenReturn(status)
            `when`(replacementRemote.mediaInfo).thenReturn(info)
            `when`(manager.currentCastSession).thenReturn(replacementSession)
            volumeEvents.value.onDeviceNameChanged()

            // Simulated MOVE during invalidated touch gesture (fromUser = true)
            seek.progress = 42
            listener.onProgressChanged(seek, 42, true)
            verify(replacementSession, never()).setVolume(org.mockito.ArgumentMatchers.anyDouble())

            // Simulated second MOVE + UP during invalidated touch gesture
            seek.progress = 45
            listener.onProgressChanged(seek, 45, true)
            listener.onStopTrackingTouch(seek)
            verify(replacementSession, never()).setVolume(org.mockito.ArgumentMatchers.anyDouble())

            // Once the invalidated finger lifts (onStopTrackingTouch), fresh DPAD input on replacement works!
            val step = seek.keyProgressIncrement
            assertTrue(seek.onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)))
            verify(replacementSession).setVolume(seek.progress / 50.0)
            assertTrue(step > 0)

            dialog.dismiss()
        }
        router.removeCallback(callback)
        router.removeProvider(provider)
        activityController.pause().stop().destroy()
    }

    @Config(qualifiers = "w360dp-h360dp-mdpi")
    @Test fun constrainedHeightLargeFontMovesFooterIntoScrollWithFullAccessibleControlHeights() {
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activity.resources.configuration.fontScale = 1.5f
        activity.resources.displayMetrics.heightPixels = 340
        activityController.create().start().resume().visible()

        val cast = mock(CastSession::class.java)
        val castContext = mock(CastContext::class.java)
        val manager = mock(SessionManager::class.java)
        val remote = mock(RemoteMediaClient::class.java)
        val info = mock(MediaInfo::class.java)
        val status = mock(MediaStatus::class.java)
        `when`(status.playerState).thenReturn(MediaStatus.PLAYER_STATE_PLAYING)
        `when`(remote.mediaStatus).thenReturn(status)
        `when`(castContext.sessionManager).thenReturn(manager)
        `when`(manager.currentCastSession).thenReturn(cast)
        `when`(cast.isConnected).thenReturn(true)
        `when`(cast.volume).thenReturn(0.40)
        `when`(cast.remoteMediaClient).thenReturn(remote)
        `when`(remote.mediaInfo).thenReturn(info)
        `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))

        mockStatic(CastContext::class.java).use { sdk ->
            sdk.`when`<CastContext> { CastContext.getSharedInstance(any(Context::class.java)) }
                .thenReturn(castContext)
            val dialog = PhoneCastReceiverDialog(activity)
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()

            val decor = dialog.window!!.decorView
            val panel = decor.findViewWithTag<View>("cast_speakers_modal_panel")
            val discBtn = decor.findViewWithTag<View>("cast_disconnect_btn")
            discBtn.visibility = View.VISIBLE
            val density = activity.resources.displayMetrics.density
            val minTargetPx = (48 * density + 0.5f).toInt()
            val constrainedBudgetPx = (320 * density).toInt()

            panel.measure(
                View.MeasureSpec.makeMeasureSpec((320 * density).toInt(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(constrainedBudgetPx, View.MeasureSpec.AT_MOST)
            )
            panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
            shadowOf(Looper.getMainLooper()).idle()

            val footer = decor.findViewWithTag<View>("cast_speakers_footer")
            val stopBtn = decor.findViewWithTag<View>("cast_stop_casting_btn")
            val playHere = decor.findViewWithTag<View>("cast_play_here_chip")
            assertTrue("Panel must fit constrained viewport", panel.measuredHeight <= constrainedBudgetPx)
            assertNotEquals("Constrained viewport must move footer into scroll container", panel, footer.parent)
            assertTrue("Stop Casting must stay >= 48dp in constrained viewport", stopBtn.measuredHeight >= minTargetPx)
            assertTrue("Disconnect must stay >= 48dp in constrained viewport", discBtn.measuredHeight >= minTargetPx)
            assertTrue("Play here must stay >= 48dp in constrained viewport", playHere.measuredHeight >= minTargetPx)
            dialog.dismiss()
        }
        activityController.pause().stop().destroy()
    }

    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    @Test fun groupAndMemberSlidersAcceptDpadAndAccessibilityProgressWithoutTouch() {
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activity.resources.displayMetrics.heightPixels = (800 * activity.resources.displayMetrics.density).toInt()
        activityController.create().start().resume().visible()

        val cast = mock(CastSession::class.java)
        val castContext = mock(CastContext::class.java)
        val manager = mock(SessionManager::class.java)
        val remote = mock(RemoteMediaClient::class.java)
        val info = mock(MediaInfo::class.java)
        val status = mock(MediaStatus::class.java)
        `when`(status.playerState).thenReturn(MediaStatus.PLAYER_STATE_PLAYING)
        `when`(remote.mediaStatus).thenReturn(status)
        `when`(castContext.sessionManager).thenReturn(manager)
        `when`(manager.currentCastSession).thenReturn(cast)
        `when`(cast.isConnected).thenReturn(true)
        `when`(cast.volume).thenReturn(0.40) // progress 20 / 50
        `when`(cast.remoteMediaClient).thenReturn(remote)
        `when`(remote.mediaInfo).thenReturn(info)
        `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))

        mockStatic(CastContext::class.java).use { sdk ->
            sdk.`when`<CastContext> { CastContext.getSharedInstance(any(Context::class.java)) }
                .thenReturn(castContext)
            val dialog = PhoneCastReceiverDialog(activity)
            val memberWrites = mutableListOf<Pair<String, Int>>()
            dialog.memberVolumeHandlerForTest = { _, _, axRouteId, value ->
                memberWrites.add(axRouteId to value)
                true
            }
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()

            val decor = dialog.window!!.decorView
            val groupSeek = decor.findViewWithTag<SeekBar>("cast_receiver_volume")
            val groupPct = decor.findViewWithTag<android.widget.TextView>("cast_receiver_volume_pct")
            assertEquals(20, groupSeek.progress)

            // 1. Group slider: DPAD_RIGHT without onStartTrackingTouch must write volume & update pct.
            val groupStep = groupSeek.keyProgressIncrement
            assertTrue(groupStep > 0)
            val expectedGroupAfterDpad = (20 + groupStep).coerceAtMost(50)
            assertTrue(groupSeek.onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)))
            assertEquals(expectedGroupAfterDpad, groupSeek.progress)
            verify(cast).setVolume(expectedGroupAfterDpad / 50.0)
            assertEquals("${expectedGroupAfterDpad * 2}%", groupPct.text.toString())

            // 2. Group slider: Accessibility ACTION_SET_PROGRESS without touch must write volume & update pct.
            val setProgArgs = android.os.Bundle().apply {
                putFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 36f)
            }
            assertTrue(
                groupSeek.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                    setProgArgs
                )
            )
            verify(cast).setVolume(36.0 / 50.0)
            assertEquals("72%", groupPct.text.toString())

            // 3. Group slider: Accessibility ACTION_SCROLL_FORWARD without touch must increment volume.
            val beforeScroll = groupSeek.progress
            assertTrue(
                groupSeek.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                    null
                )
            )
            assertTrue("ACTION_SCROLL_FORWARD must advance group SeekBar", groupSeek.progress > beforeScroll)
            verify(cast).setVolume(groupSeek.progress / 50.0)

            // 4. Member slider: populate 2 active speakers so individual sliders render & bind.
            val eastId = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:east1"
            val kidsId = "com.google.android.gms/.cast.media.CastMediaRoute2ProviderService_Persistent:kids1"
            val kidsAx = "com.google.android.gms/.cast.media.CastMediaRouteProviderService:kids1"
            val state = PhoneCastSpeakerState.Snapshot(
                activeSpeakers = listOf(
                    PhoneCastSpeakerState.ActiveSpeaker(
                        id = eastId,
                        name = "East Speaker",
                        kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                        canDeselect = false,
                        volume = 20,
                        volumeMax = 50,
                        aliases = setOf(eastId)
                    ),
                    PhoneCastSpeakerState.ActiveSpeaker(
                        id = kidsId,
                        name = "Kids Speaker",
                        kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                        canDeselect = true,
                        volume = 24,
                        volumeMax = 50,
                        writableAxRouteId = kidsAx,
                        writableVolumeMax = 50,
                        aliases = setOf(kidsId, kidsAx)
                    )
                ),
                addableSpeakers = emptyList(),
                switchableSpeakers = emptyList(),
                isIndividualMembershipKnown = true
            )
            var activeControllerId = "ctrl-1"
            var activeStateOverride: PhoneCastSpeakerState.Snapshot? = state
            dialog.snapshotOverrideForTest = { liveSession, liveOwned ->
                val curState = activeStateOverride ?: PhoneCastSpeakerState.Snapshot(
                    activeSpeakers = emptyList(),
                    addableSpeakers = emptyList(),
                    switchableSpeakers = emptyList(),
                    isIndividualMembershipKnown = false
                )
                PhoneCastRouting.FullSpeakerSnapshot(
                    owned = liveOwned,
                    session = liveSession,
                    controllerId = activeControllerId,
                    state = curState,
                    selectableMr2Count = 0,
                    deselectableMr2Count = 1,
                    axDiscoveredCount = curState.activeSpeakers.size
                )
            }
            dialog.applySpeakerSnapshotForTest(dialog.snapshotOverrideForTest!!.invoke(cast, true))
            shadowOf(Looper.getMainLooper()).idle()

            val memberSeek = decor.findViewWithTag<SeekBar>("cast_member_volume_kids1")
            assertNotNull("Member SeekBar must render for 2-speaker session", memberSeek)
            assertTrue(memberSeek.isEnabled)
            assertEquals(24, memberSeek.progress)

            // 4a. Member slider: DPAD_RIGHT without onStartTrackingTouch must write member volume.
            val memberStep = memberSeek.keyProgressIncrement
            assertTrue(memberStep > 0)
            val expectedMemberAfterDpad = (24 + memberStep).coerceAtMost(50)
            assertTrue(memberSeek.onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)))
            assertEquals(expectedMemberAfterDpad, memberSeek.progress)
            assertEquals(kidsAx to expectedMemberAfterDpad, memberWrites.last())

            // 4b. Member slider: Accessibility ACTION_SET_PROGRESS without touch must write member volume.
            val memberArgs = android.os.Bundle().apply {
                putFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 35f)
            }
            assertTrue(
                memberSeek.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                    memberArgs
                )
            )
            assertEquals(kidsAx to 35, memberWrites.last())

            // 4c. Member slider: Accessibility ACTION_SCROLL_BACKWARD without touch must decrement member volume.
            val beforeBack = memberSeek.progress
            assertTrue(
                memberSeek.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
                    null
                )
            )
            assertTrue("ACTION_SCROLL_BACKWARD must decrease member SeekBar", memberSeek.progress < beforeBack)
            assertEquals(kidsAx to memberSeek.progress, memberWrites.last())

            // 5a. Retained member slider touch isolation across mid-drag session/client replacement:
            // DOWN -> MOVE -> replacement session rebinds SAME retained SeekBar -> MOVE & UP MUST NOT write!
            val listenerField = SeekBar::class.java.getDeclaredField("mOnSeekBarChangeListener").apply {
                isAccessible = true
            }
            val memberListener = listenerField.get(memberSeek) as SeekBar.OnSeekBarChangeListener
            val writesBeforeTouch = memberWrites.size
            memberListener.onStartTrackingTouch(memberSeek)
            memberListener.onProgressChanged(memberSeek, 28, true)

            val replacementSession = mock(CastSession::class.java)
            val replacementRemote = mock(RemoteMediaClient::class.java)
            `when`(replacementSession.isConnected).thenReturn(true)
            `when`(replacementSession.volume).thenReturn(0.30)
            `when`(replacementSession.remoteMediaClient).thenReturn(replacementRemote)
            `when`(replacementRemote.mediaStatus).thenReturn(status)
            `when`(replacementRemote.mediaInfo).thenReturn(info)
            `when`(manager.currentCastSession).thenReturn(replacementSession)
            activeControllerId = "ctrl-2"
            dialog.rebindCurrentSessionForTest()
            // Rebind the retained member row in-place to the replacement session/controller mid-touch!
            dialog.applySpeakerSnapshotForTest(dialog.snapshotOverrideForTest!!.invoke(replacementSession, true))
            assertEquals("Member SeekBar must be the same retained instance", memberSeek, decor.findViewWithTag<SeekBar>("cast_member_volume_kids1"))
            shadowOf(Looper.getMainLooper()).idle()
            val writesAfterSwap = memberWrites.size

            // Continued MOVE + UP from the old finger gesture MUST NOT enter discrete branch or write to ctrl-2!
            memberSeek.progress = 40
            memberListener.onProgressChanged(memberSeek, 40, true)
            memberSeek.progress = 44
            memberListener.onProgressChanged(memberSeek, 44, true)
            memberListener.onStopTrackingTouch(memberSeek)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Invalidated retained member touch MOVE/UP must not write to replacement attachment", writesAfterSwap, memberWrites.size)
            assertTrue(writesAfterSwap >= writesBeforeTouch)
            assertEquals("Retained member SeekBar remains attached after invalidated lift", memberSeek, decor.findViewWithTag<SeekBar>("cast_member_volume_kids1"))

            // After finger release (onStopTrackingTouch), fresh DPAD input on the retained replacement slider works!
            val afterLiftBeforeDpad = memberWrites.size
            assertTrue(memberSeek.onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Fresh DPAD input after lift must write to replacement attachment", afterLiftBeforeDpad + 1, memberWrites.size)

            // 5b. Evicted & recreated member row mid-touch: old SeekBar's continued MOVE/UP MUST NOT write to new attachment!
            val volumeEvents2 = org.mockito.ArgumentCaptor.forClass(com.google.android.gms.cast.Cast.Listener::class.java)
            verify(replacementSession).addCastListener(volumeEvents2.capture())
            memberListener.onStartTrackingTouch(memberSeek)
            memberListener.onProgressChanged(memberSeek, 30, true)

            val session3 = mock(CastSession::class.java)
            val remote3 = mock(RemoteMediaClient::class.java)
            `when`(session3.isConnected).thenReturn(true)
            `when`(session3.volume).thenReturn(0.35)
            `when`(session3.remoteMediaClient).thenReturn(remote3)
            `when`(remote3.mediaStatus).thenReturn(status)
            `when`(remote3.mediaInfo).thenReturn(info)
            `when`(manager.currentCastSession).thenReturn(session3)
            // Transiently evict kids1 row during swap, then recreate it on ctrl-3!
            activeControllerId = "ctrl-3"
            activeStateOverride = null
            volumeEvents2.value.onDeviceNameChanged()
            activeStateOverride = state
            dialog.applySpeakerSnapshotForTest(dialog.snapshotOverrideForTest!!.invoke(session3, true))
            shadowOf(Looper.getMainLooper()).idle()
            val writesBeforeOldMove = memberWrites.size
            memberListener.onProgressChanged(memberSeek, 41, true)
            memberListener.onStopTrackingTouch(memberSeek)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Evicted member SeekBar MOVE/UP must never write to recreated replacement attachment", writesBeforeOldMove, memberWrites.size)

            dialog.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
        }
        activityController.pause().stop().destroy()
    }

    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    @Test fun scrollAnchorPreservesViewportAndBounceStabilizerHoldsSettlingRowsInPlace() {
        // 1. Pure bounce-stabilization check: while Adding/Removing is settling, row stays calmly in place!
        val eastId = "com.google.android.gms/.cast:east1"
        val kidsId = "com.google.android.gms/.cast:kids1"
        val eastActive = PhoneCastSpeakerState.ActiveSpeaker(
            id = eastId, name = "East Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = false, volume = 25, volumeMax = 50
        )
        val kidsActive = PhoneCastSpeakerState.ActiveSpeaker(
            id = kidsId, name = "Kids Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true, volume = 24, volumeMax = 50
        )
        val kidsAvail = PhoneCastSpeakerState.AvailableSpeaker(
            id = kidsId, name = "Kids Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canAddToGroup = true, subtitle = "Nest Audio"
        )
        // Optimistic MR2 moved Kids to activeSpeakers while Adding is still settling -> hold Kids in addableSpeakers!
        val optimisticAddSnap = PhoneCastSpeakerState.Snapshot(
            activeSpeakers = listOf(eastActive, kidsActive),
            addableSpeakers = emptyList(),
            switchableSpeakers = emptyList(),
            isIndividualMembershipKnown = true
        )
        val stabilizedAdd = PhoneCastReceiverDialog.stabilizeDisplaySnapshot(
            raw = optimisticAddSnap,
            override = PhoneCastSpeakerCoordinator.PendingVisualOverride(holdInAvailableIds = setOf(kidsId)),
            cachedActive = mapOf(eastId to eastActive),
            cachedAvailable = mapOf(kidsId to kidsAvail)
        )
        assertEquals(listOf(eastId), stabilizedAdd.activeSpeakers.map { it.id })
        assertEquals(listOf(kidsId), stabilizedAdd.addableSpeakers.map { it.id })

        // Optimistic MR2 removed Kids while Removing is still settling -> hold Kids in activeSpeakers!
        val optimisticRemoveSnap = PhoneCastSpeakerState.Snapshot(
            activeSpeakers = listOf(eastActive),
            addableSpeakers = listOf(kidsAvail),
            switchableSpeakers = emptyList(),
            isIndividualMembershipKnown = true
        )
        val stabilizedRemove = PhoneCastReceiverDialog.stabilizeDisplaySnapshot(
            raw = optimisticRemoveSnap,
            override = PhoneCastSpeakerCoordinator.PendingVisualOverride(holdInActiveIds = setOf(kidsId)),
            cachedActive = mapOf(eastId to eastActive, kidsId to kidsActive),
            cachedAvailable = emptyMap()
        )
        assertEquals(listOf(eastId, kidsId), stabilizedRemove.activeSpeakers.map { it.id })
        assertTrue(stabilizedRemove.addableSpeakers.isEmpty())

        // 2. Scroll anchoring + in-place diffing check inside live PhoneCastReceiverDialog!
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activity.resources.displayMetrics.heightPixels = (700 * activity.resources.displayMetrics.density).toInt()
        activityController.create().start().resume().visible()

        val cast = mock(CastSession::class.java)
        val castContext = mock(CastContext::class.java)
        val manager = mock(SessionManager::class.java)
        val remote = mock(RemoteMediaClient::class.java)
        val info = mock(MediaInfo::class.java)
        val status = mock(MediaStatus::class.java)
        `when`(status.playerState).thenReturn(MediaStatus.PLAYER_STATE_PLAYING)
        `when`(remote.mediaStatus).thenReturn(status)
        `when`(castContext.sessionManager).thenReturn(manager)
        `when`(manager.currentCastSession).thenReturn(cast)
        `when`(cast.isConnected).thenReturn(true)
        `when`(cast.volume).thenReturn(0.40)
        `when`(cast.remoteMediaClient).thenReturn(remote)
        `when`(remote.mediaInfo).thenReturn(info)
        `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))

        val manyAvail = (1..8).map { i ->
            PhoneCastSpeakerState.AvailableSpeaker(
                id = "com.google.android.gms/.cast:sp$i",
                name = "Speaker $i",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                canAddToGroup = true,
                subtitle = "Nest Audio"
            )
        }
        val state1 = PhoneCastSpeakerState.Snapshot(
            activeSpeakers = listOf(eastActive),
            addableSpeakers = manyAvail,
            switchableSpeakers = emptyList(),
            isIndividualMembershipKnown = true
        )
        val state2 = PhoneCastSpeakerState.Snapshot(
            activeSpeakers = listOf(
                eastActive,
                PhoneCastSpeakerState.ActiveSpeaker(
                    id = "com.google.android.gms/.cast:sp1",
                    name = "Speaker 1",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canDeselect = true,
                    volume = 20,
                    volumeMax = 50
                )
            ),
            addableSpeakers = manyAvail.drop(1),
            switchableSpeakers = emptyList(),
            isIndividualMembershipKnown = true
        )

        mockStatic(CastContext::class.java).use { sdk ->
            sdk.`when`<CastContext> { CastContext.getSharedInstance(any(Context::class.java)) }
                .thenReturn(castContext)
            val dialog = PhoneCastReceiverDialog(activity)
            var currentState = state1
            dialog.snapshotOverrideForTest = { liveSession, liveOwned ->
                PhoneCastRouting.FullSpeakerSnapshot(
                    owned = liveOwned,
                    session = liveSession,
                    controllerId = "ctrl-1",
                    state = currentState,
                    selectableMr2Count = currentState.addableSpeakers.size,
                    deselectableMr2Count = currentState.activeSpeakers.count { it.canDeselect },
                    axDiscoveredCount = 9
                )
            }
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()

            val decor = dialog.window!!.decorView
            val panel = decor.findViewWithTag<View>("cast_speakers_modal_panel")
            val density = activity.resources.displayMetrics.density
            fun layoutPanel() {
                panel.measure(
                    View.MeasureSpec.makeMeasureSpec((360 * density).toInt(), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec((480 * density).toInt(), View.MeasureSpec.AT_MOST)
                )
                panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
            }
            layoutPanel()

            val scroll = decor.findViewWithTag<android.widget.ScrollView>("cast_speakers_scroll_body")
            val addList = decor.findViewWithTag<android.widget.LinearLayout>("cast_available_speakers_list")
            // Scroll down into ADD SPEAKERS so Speaker 4 is visible inside the viewport.
            val row4Before = addList.getChildAt(3)
            val scrollStart = (addList.top + row4Before.top - (40 * density).toInt()).coerceAtLeast(1)
            scroll.scrollTo(0, scrollStart)
            val offsetBefore = (addList.top + row4Before.top) - scroll.scrollY

            // Now Speaker 1 settles into PLAYING NOW (growing PLAYING NOW above viewport + enabling sliders!)
            currentState = state2
            dialog.applySpeakerSnapshotForTest(dialog.snapshotOverrideForTest!!.invoke(cast, true))
            layoutPanel()
            scroll.viewTreeObserver.dispatchOnPreDraw()

            // Surviving row instance must be reused in-place (not recreated) AND stay at the same viewport offset!
            assertEquals("Surviving row must remain the exact same View instance", row4Before, addList.getChildAt(2))
            val offsetAfter = (addList.top + row4Before.top) - scroll.scrollY
            assertEquals("Viewport scroll anchor must keep surviving row stationary when PLAYING NOW grows above", offsetBefore, offsetAfter)

            dialog.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
        }
        activityController.pause().stop().destroy()
    }

    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    @Test fun middleMemberRemovalBouncePreservesOrderFocusAndViewportOffset() {
        val idA = "com.google.android.gms/.cast:spA"
        val idB = "com.google.android.gms/.cast:spB"
        val idC = "com.google.android.gms/.cast:spC"
        val spA = PhoneCastSpeakerState.ActiveSpeaker(
            id = idA, name = "East Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = false, volume = 25, volumeMax = 50
        )
        val spB = PhoneCastSpeakerState.ActiveSpeaker(
            id = idB, name = "Kids Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true, volume = 24, volumeMax = 50
        )
        val spC = PhoneCastSpeakerState.ActiveSpeaker(
            id = idC, name = "North Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = true, volume = 26, volumeMax = 50
        )
        val availB = PhoneCastSpeakerState.AvailableSpeaker(
            id = idB, name = "Kids Speaker", kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canAddToGroup = true, subtitle = "Nest Audio"
        )
        val manyAvail = (1..6).map { i ->
            PhoneCastSpeakerState.AvailableSpeaker(
                id = "com.google.android.gms/.cast:avail$i",
                name = "Extra Speaker $i",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                canAddToGroup = true,
                subtitle = "Nest Audio"
            )
        }

        // Pure stabilizer check: [A, B, C] removing B keeps exact index 1 even when raw drops B!
        val stabilizedMid = PhoneCastReceiverDialog.stabilizeDisplaySnapshot(
            raw = PhoneCastSpeakerState.Snapshot(
                activeSpeakers = listOf(spA, spC),
                addableSpeakers = listOf(availB) + manyAvail,
                switchableSpeakers = emptyList(),
                isIndividualMembershipKnown = true
            ),
            override = PhoneCastSpeakerCoordinator.PendingVisualOverride(holdInActiveIds = setOf(idB)),
            cachedActive = mapOf(idA to spA, idB to spB, idC to spC),
            cachedAvailable = emptyMap(),
            previousActiveOrder = listOf(idA, idB, idC)
        )
        assertEquals(listOf(idA, idB, idC), stabilizedMid.activeSpeakers.map { it.id })

        // Live dialog check: middle-row view identity, focus, and scroll offset stay undisturbed through MR2 bounce!
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activity.resources.displayMetrics.heightPixels = (700 * activity.resources.displayMetrics.density).toInt()
        activityController.create().start().resume().visible()

        val cast = mock(CastSession::class.java)
        val castContext = mock(CastContext::class.java)
        val manager = mock(SessionManager::class.java)
        val remote = mock(RemoteMediaClient::class.java)
        val info = mock(MediaInfo::class.java)
        val status = mock(MediaStatus::class.java)
        `when`(status.playerState).thenReturn(MediaStatus.PLAYER_STATE_PLAYING)
        `when`(remote.mediaStatus).thenReturn(status)
        `when`(castContext.sessionManager).thenReturn(manager)
        `when`(manager.currentCastSession).thenReturn(cast)
        `when`(cast.isConnected).thenReturn(true)
        `when`(cast.volume).thenReturn(0.40)
        `when`(cast.remoteMediaClient).thenReturn(remote)
        `when`(remote.mediaInfo).thenReturn(info)
        `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))

        var currentActive = listOf(spA, spB, spC)
        var currentAddable = manyAvail
        var nowMs = 1_000L
        val coordinator = PhoneCastSpeakerCoordinator(
            gateway = object : PhoneCastSpeakerCoordinator.Gateway {
                override fun readSnapshot() = PhoneCastSpeakerCoordinator.EnvironmentSnapshot(
                    owned = true,
                    sessionToken = 1,
                    deviceId = "dev-a",
                    isRemotePlaying = true,
                    controllerId = "ctrl-1",
                    activeSpeakers = currentActive,
                    addableSpeakers = currentAddable,
                    isMigrationTargetSession = false,
                    isIndividualMembershipKnown = true
                )
                override fun selectMr2Route(controllerId: String, routeId: String) = true
                override fun deselectMr2Route(controllerId: String, routeId: String) = true
                override fun preparePlannedMigration(targetAliases: Set<String>, targetName: String, deadlineMs: Long) = true
                override fun cancelPlannedMigration() = Unit
                override fun selectAxRoute(routeId: String) = true
                override fun endCastForLocalHandoff() = true
                override fun startLocalPlayback(stationId: String) = true
                override fun setActiveDiscoveryEnabled(enabled: Boolean) = Unit
                override fun onStateChanged() = Unit
                override fun onUserNotice(message: String, isError: Boolean) = Unit
            },
            clockMs = { nowMs },
            scheduleDelayed = { _, _ -> {} },
            memberSettleMs = PhoneCastSpeakerCoordinator.MEMBER_SETTLE_MS
        )

        mockStatic(CastContext::class.java).use { sdk ->
            sdk.`when`<CastContext> { CastContext.getSharedInstance(any(Context::class.java)) }
                .thenReturn(castContext)
            val dialog = PhoneCastReceiverDialog(activity)
            fun makeFull() = PhoneCastRouting.FullSpeakerSnapshot(
                owned = true,
                session = cast,
                controllerId = "ctrl-1",
                state = PhoneCastSpeakerState.Snapshot(
                    activeSpeakers = currentActive,
                    addableSpeakers = currentAddable,
                    switchableSpeakers = emptyList(),
                    isIndividualMembershipKnown = true
                ),
                selectableMr2Count = currentAddable.size,
                deselectableMr2Count = currentActive.count { it.canDeselect },
                axDiscoveredCount = 9
            )
            dialog.snapshotOverrideForTest = { _, _ -> makeFull() }
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()

            val decor = dialog.window!!.decorView
            val panel = decor.findViewWithTag<View>("cast_speakers_modal_panel")
            val density = activity.resources.displayMetrics.density
            fun layoutPanel() {
                panel.measure(
                    View.MeasureSpec.makeMeasureSpec((360 * density).toInt(), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec((480 * density).toInt(), View.MeasureSpec.AT_MOST)
                )
                panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
            }
            layoutPanel()

            val scroll = decor.findViewWithTag<android.widget.ScrollView>("cast_speakers_scroll_body")
            val activeList = decor.findViewWithTag<android.widget.LinearLayout>("cast_active_speakers_list")
            val rowABefore = activeList.getChildAt(0)
            val rowBBefore = activeList.getChildAt(1)
            val rowCBefore = activeList.getChildAt(2)
            rowCBefore.isFocusable = true
            rowCBefore.isFocusableInTouchMode = true
            assertTrue(rowCBefore.requestFocus())
            scroll.scrollTo(0, (40 * density).toInt())
            val scrollBefore = scroll.scrollY

            // Start removing middle speaker B; MR2 optimistically drops B -> [A, C]!
            assertTrue(coordinator.requestRemoveSpeaker(idB, "Kids Speaker"))
            nowMs += 150L
            currentActive = listOf(spA, spC)
            currentAddable = listOf(availB) + manyAvail
            coordinator.onEnvironmentChanged()
            dialog.applySpeakerSnapshotForTest(makeFull(), coordinator)
            layoutPanel()
            scroll.viewTreeObserver.dispatchOnPreDraw()

            assertEquals(3, activeList.childCount)
            assertEquals("Row A must stay at index 0", rowABefore, activeList.getChildAt(0))
            assertEquals("Middle Row B must remain at index 1 while settling", rowBBefore, activeList.getChildAt(1))
            assertEquals("Row C must remain at index 2 (no reorder)", rowCBefore, activeList.getChildAt(2))
            assertTrue("Row C must retain focus without detachment", rowCBefore.hasFocus())
            assertEquals("Scroll offset must stay unchanged during held bounce", scrollBefore, scroll.scrollY)

            // MR2 bounces B back -> [A, B, C]; still zero reorder and focus preserved!
            nowMs += 100L
            currentActive = listOf(spA, spB, spC)
            currentAddable = manyAvail
            coordinator.onEnvironmentChanged()
            dialog.applySpeakerSnapshotForTest(makeFull(), coordinator)
            layoutPanel()
            assertEquals(rowBBefore, activeList.getChildAt(1))
            assertEquals(rowCBefore, activeList.getChildAt(2))
            assertTrue(rowCBefore.hasFocus())
            assertEquals(scrollBefore, scroll.scrollY)

            dialog.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
        }
        activityController.pause().stop().destroy()
    }

    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    @Test fun accessibilityShowOnScreenInTouchModeAndDpadNavigationAfterMembershipChangeWork() {
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_StreamingRadioPhone)
        activity.resources.displayMetrics.heightPixels = (700 * activity.resources.displayMetrics.density).toInt()
        activityController.create().start().resume().visible()

        val cast = mock(CastSession::class.java)
        val castContext = mock(CastContext::class.java)
        val manager = mock(SessionManager::class.java)
        val remote = mock(RemoteMediaClient::class.java)
        val info = mock(MediaInfo::class.java)
        val status = mock(MediaStatus::class.java)
        `when`(status.playerState).thenReturn(MediaStatus.PLAYER_STATE_PLAYING)
        `when`(remote.mediaStatus).thenReturn(status)
        `when`(castContext.sessionManager).thenReturn(manager)
        `when`(manager.currentCastSession).thenReturn(cast)
        `when`(cast.isConnected).thenReturn(true)
        `when`(cast.volume).thenReturn(0.40)
        `when`(cast.remoteMediaClient).thenReturn(remote)
        `when`(remote.mediaInfo).thenReturn(info)
        `when`(info.customData).thenReturn(JSONObject().put("app", PhoneCastPolicy.OWNER_MARKER))

        val eastActive = PhoneCastSpeakerState.ActiveSpeaker(
            id = "com.google.android.gms/.cast:east1",
            name = "East Speaker",
            kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
            canDeselect = false,
            volume = 25,
            volumeMax = 50
        )
        val manyAvail = (1..10).map { i ->
            PhoneCastSpeakerState.AvailableSpeaker(
                id = "com.google.android.gms/.cast:sp$i",
                name = "Speaker $i",
                kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                canAddToGroup = true,
                subtitle = "Nest Audio"
            )
        }
        var currentState = PhoneCastSpeakerState.Snapshot(
            activeSpeakers = listOf(eastActive),
            addableSpeakers = manyAvail,
            switchableSpeakers = emptyList(),
            isIndividualMembershipKnown = true
        )

        mockStatic(CastContext::class.java).use { sdk ->
            sdk.`when`<CastContext> { CastContext.getSharedInstance(any(Context::class.java)) }
                .thenReturn(castContext)
            val dialog = PhoneCastReceiverDialog(activity)
            dialog.snapshotOverrideForTest = { liveSession, liveOwned ->
                PhoneCastRouting.FullSpeakerSnapshot(
                    owned = liveOwned,
                    session = liveSession,
                    controllerId = "ctrl-1",
                    state = currentState,
                    selectableMr2Count = currentState.addableSpeakers.size,
                    deselectableMr2Count = currentState.activeSpeakers.count { it.canDeselect },
                    axDiscoveredCount = 11
                )
            }
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()

            val decor = dialog.window!!.decorView
            val panel = decor.findViewWithTag<View>("cast_speakers_modal_panel")
            val density = activity.resources.displayMetrics.density
            fun layoutPanel() {
                panel.measure(
                    View.MeasureSpec.makeMeasureSpec((360 * density).toInt(), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec((460 * density).toInt(), View.MeasureSpec.AT_MOST)
                )
                panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
            }
            layoutPanel()

            val scroll = decor.findViewWithTag<android.widget.ScrollView>("cast_speakers_scroll_body")
            val addList = decor.findViewWithTag<android.widget.LinearLayout>("cast_available_speakers_list")
            assertEquals(0, scroll.scrollY)
            // Explicitly ensure touch mode is active so we verify accessibility reveal in touch mode.
            val attachInfoField = View::class.java.getDeclaredField("mAttachInfo").apply { isAccessible = true }
            val attachInfo = attachInfoField.get(scroll)
            if (attachInfo != null) {
                attachInfo.javaClass.getDeclaredField("mInTouchMode").apply { isAccessible = true }.setBoolean(attachInfo, true)
            }
            assertTrue("Dialog is in touch mode", scroll.isInTouchMode)

            // 1. Accessibility ACTION_SHOW_ON_SCREEN on an off-screen row MUST scroll it into view even in touch mode!
            val offscreenLastRow = addList.getChildAt(addList.childCount - 1)
            assertTrue(
                offscreenLastRow.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id,
                    null
                )
            )
            assertTrue(
                "Accessibility ACTION_SHOW_ON_SCREEN must reveal off-screen row in touch mode",
                scroll.scrollY > 0
            )

            // 2. Scroll back to top, apply a membership change (triggers reconciliation + layout),
            //    verify reconciliation suppresses focus-jump BEFORE layout completes, and confirm
            //    DPAD focus navigation scrolls an off-screen row into view AFTER layout finishes!
            scroll.scrollTo(0, 0)
            currentState = PhoneCastSpeakerState.Snapshot(
                activeSpeakers = listOf(
                    eastActive,
                    PhoneCastSpeakerState.ActiveSpeaker(
                        id = "com.google.android.gms/.cast:sp1",
                        name = "Speaker 1",
                        kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                        canDeselect = true,
                        volume = 20,
                        volumeMax = 50
                    )
                ),
                addableSpeakers = manyAvail.drop(1),
                switchableSpeakers = emptyList(),
                isIndividualMembershipKnown = true
            )
            dialog.applySpeakerSnapshotForTest(dialog.snapshotOverrideForTest!!.invoke(cast, true))
            layoutPanel()
            scroll.viewTreeObserver.dispatchOnPreDraw()

            if (attachInfo != null) {
                attachInfo.javaClass.getDeclaredField("mInTouchMode").apply { isAccessible = true }.setBoolean(attachInfo, false)
            }
            val lastRowAfter = addList.getChildAt(addList.childCount - 1)
            lastRowAfter.isFocusable = true
            scroll.requestChildFocus(addList, lastRowAfter)
            assertTrue(
                "DPAD/keyboard focus scrolling must remain active after membership reconciliation",
                scroll.scrollY > 0
            )

            // 3. Explicit reveal issued while a scroll-anchor pre-draw is pending MUST cancel the pending
            //    anchor restoration so pre-draw never scrolls back and hides the requested row!
            if (attachInfo != null) {
                attachInfo.javaClass.getDeclaredField("mInTouchMode").apply { isAccessible = true }.setBoolean(attachInfo, true)
            }
            scroll.scrollTo(0, (30 * density).toInt())
            assertTrue(scroll.scrollY > 0)
            currentState = PhoneCastSpeakerState.Snapshot(
                activeSpeakers = currentState.activeSpeakers + PhoneCastSpeakerState.ActiveSpeaker(
                    id = "com.google.android.gms/.cast:sp2",
                    name = "Speaker 2",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canDeselect = true,
                    volume = 20,
                    volumeMax = 50
                ),
                addableSpeakers = currentState.addableSpeakers.drop(1),
                switchableSpeakers = emptyList(),
                isIndividualMembershipKnown = true
            )
            // Triggers structureChanged + schedules pending scroll-anchor OnPreDrawListener!
            dialog.applySpeakerSnapshotForTest(dialog.snapshotOverrideForTest!!.invoke(cast, true))
            layoutPanel()

            // Before dispatchOnPreDraw(), issue an immediate explicit accessibility reveal for the bottom row!
            val bottomRow = addList.getChildAt(addList.childCount - 1)
            assertTrue(
                bottomRow.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id,
                    null
                )
            )
            val scrollAfterReveal = scroll.scrollY
            assertTrue("Immediate reveal must scroll to show bottom row", scrollAfterReveal > (30 * density).toInt())

            // Now pre-draw runs — pending anchor MUST have been cancelled so bottom row stays visible!
            scroll.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(
                "Pending scroll anchor must not undo an explicit accessibility reveal on pre-draw",
                scrollAfterReveal,
                scroll.scrollY
            )
            val bottomRowTop = addList.top + bottomRow.top
            val bottomRowBottom = bottomRowTop + bottomRow.height
            assertTrue(
                "Revealed row must remain visible in viewport after pre-draw",
                bottomRowTop >= scroll.scrollY && bottomRowBottom <= scroll.scrollY + scroll.height
            )

            // 4. Reveal issued INSIDE an earlier OnPreDrawListener during copy-on-write dispatchOnPreDraw():
            //    cancelled anchor listener runs later in the same pre-draw pass and MUST early-return!
            scroll.scrollTo(0, (30 * density).toInt())
            var scrollAfterInPassReveal = -1
            val earlierRevealListener = object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    scroll.viewTreeObserver.removeOnPreDrawListener(this)
                    val targetRow = addList.getChildAt(addList.childCount - 1)
                    assertTrue(
                        targetRow.performAccessibilityAction(
                            android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id,
                            null
                        )
                    )
                    scrollAfterInPassReveal = scroll.scrollY
                    return true
                }
            }
            scroll.viewTreeObserver.addOnPreDrawListener(earlierRevealListener)
            currentState = PhoneCastSpeakerState.Snapshot(
                activeSpeakers = currentState.activeSpeakers + PhoneCastSpeakerState.ActiveSpeaker(
                    id = "com.google.android.gms/.cast:sp3",
                    name = "Speaker 3",
                    kind = PhoneCastSpeakerState.SpeakerKind.SPEAKER,
                    canDeselect = true,
                    volume = 20,
                    volumeMax = 50
                ),
                addableSpeakers = currentState.addableSpeakers.drop(1),
                switchableSpeakers = emptyList(),
                isIndividualMembershipKnown = true
            )
            // Registers anchor listener AFTER earlierRevealListener; both sit in ViewTreeObserver's copy-on-write snapshot.
            dialog.applySpeakerSnapshotForTest(dialog.snapshotOverrideForTest!!.invoke(cast, true))
            layoutPanel()
            scroll.viewTreeObserver.dispatchOnPreDraw()

            assertTrue("Earlier pre-draw listener must have scrolled to reveal bottom row", scrollAfterInPassReveal > (30 * density).toInt())
            assertEquals(
                "Cancelled anchor listener invoked later in the same pre-draw pass must not undo reveal",
                scrollAfterInPassReveal,
                scroll.scrollY
            )
            val bottomRowAfter = addList.getChildAt(addList.childCount - 1)
            val bottomAfterTop = addList.top + bottomRowAfter.top
            val bottomAfterBottom = bottomAfterTop + bottomRowAfter.height
            assertTrue(
                "Row revealed inside earlier pre-draw listener must stay visible after same-pass anchor callback",
                bottomAfterTop >= scroll.scrollY && bottomAfterBottom <= scroll.scrollY + scroll.height
            )

            dialog.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
        }
        activityController.pause().stop().destroy()
    }
}
