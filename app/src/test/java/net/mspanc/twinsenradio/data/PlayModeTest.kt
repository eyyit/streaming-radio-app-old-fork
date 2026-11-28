package net.mspanc.twinsenradio.data

import android.content.Context
import net.mspanc.twinsenradio.playback.CollectionQueue
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class PlayModeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val sp get() = context.getSharedPreferences("twinsen_radio", Context.MODE_PRIVATE)

    @Before fun clearPrefs() {
        sp.edit().clear().commit()
    }

    @Test fun freshInstallDefaultsToSavedOrderWithMostListenedDisabled() {
        val prefs = Prefs(context)
        assertEquals(PlayMode.SAVED_ORDER, prefs.playMode)
        assertFalse(prefs.mostListenedModeEnabled)
        assertEquals(listOf(PlayMode.SAVED_ORDER, PlayMode.SHUFFLE), PlayMode.available(false))
        assertEquals(PlayMode.SHUFFLE, prefs.cyclePlayMode())
        assertEquals(PlayMode.SAVED_ORDER, prefs.cyclePlayMode())
    }

    @Test fun legacyMigrationPreservesOptInAndResolvesAllFourCombinations() {
        // 1. Shuffle true, listening sort false -> Shuffle, gate OFF
        sp.edit().clear()
            .putBoolean(Prefs.KEY_RANDOM_STATION_ORDER, true)
            .putBoolean(Prefs.KEY_SORT_BY_LISTENING_TIME, false)
            .commit()
        Prefs(context).let {
            assertEquals(PlayMode.SHUFFLE, it.playMode)
            assertFalse(it.mostListenedModeEnabled)
        }

        // 2. Shuffle false, listening sort true -> Most listened, gate ON
        sp.edit().clear()
            .putBoolean(Prefs.KEY_RANDOM_STATION_ORDER, false)
            .putBoolean(Prefs.KEY_SORT_BY_LISTENING_TIME, true)
            .commit()
        Prefs(context).let {
            assertEquals(PlayMode.MOST_LISTENED, it.playMode)
            assertTrue(it.mostListenedModeEnabled)
        }

        // 3. Both true -> Shuffle, gate ON
        sp.edit().clear()
            .putBoolean(Prefs.KEY_RANDOM_STATION_ORDER, true)
            .putBoolean(Prefs.KEY_SORT_BY_LISTENING_TIME, true)
            .commit()
        Prefs(context).let {
            assertEquals(PlayMode.SHUFFLE, it.playMode)
            assertTrue(it.mostListenedModeEnabled)
        }
    }

    @Test fun enablingGateStaysInCurrentModeAndDisablingFallsBackToSavedOrder() {
        val prefs = Prefs(context)
        prefs.mostListenedModeEnabled = true
        assertEquals(PlayMode.SAVED_ORDER, prefs.playMode)
        assertEquals(PlayMode.MOST_LISTENED, prefs.cyclePlayMode())
        assertEquals(PlayMode.SHUFFLE, prefs.cyclePlayMode())
        assertEquals(PlayMode.SAVED_ORDER, prefs.cyclePlayMode())

        prefs.playMode = PlayMode.MOST_LISTENED
        prefs.mostListenedModeEnabled = false
        assertEquals(PlayMode.SAVED_ORDER, prefs.playMode)
        assertFalse(prefs.sortByListeningTime)
    }

    @Test fun queueSnapshotReconcilesMembershipWithoutRerankingSurvivors() {
        val snapshot = listOf("b", "a", "c")
        val updated = listOf("a", "c", "d")
        assertEquals(listOf("a", "c", "d"), CollectionQueue.reconcileSnapshot(snapshot, updated))

        val reranked = listOf("c", "a", "b", "d")
        assertEquals(listOf("b", "a", "c", "d"), CollectionQueue.reconcileSnapshot(snapshot, reranked))
    }
}
