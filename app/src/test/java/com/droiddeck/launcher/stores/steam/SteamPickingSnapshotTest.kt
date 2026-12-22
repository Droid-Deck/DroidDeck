package com.droiddeck.launcher.stores.steam

import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.StateObject
import com.droiddeck.launcher.stores.StoresState
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SteamPickingSnapshotTest {
    @Test
    fun theInstallPickerIsReadableInASnapshotOpenedBeforeTheSteamEngineStarts() {
        StoresState.steamPicking = null
        val snapshot = Snapshot.takeMutableSnapshot()
        try {
            thread { SteamStore.hashCode() }.join()
            assertNull(snapshot.enter { StoresState.steamPicking })
        } finally {
            snapshot.dispose()
        }
    }

    @Test
    fun theSteamEngineHoldsNoComposeState() {
        val stateFields = SteamStore::class.java.declaredFields.filter {
            StateObject::class.java.isAssignableFrom(it.type) || State::class.java.isAssignableFrom(it.type)
        }
        assertTrue(stateFields.joinToString { it.name }, stateFields.isEmpty())
    }
}
