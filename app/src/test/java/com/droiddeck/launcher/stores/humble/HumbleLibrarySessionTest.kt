package com.droiddeck.launcher.stores.humble

import android.app.Application
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreLibraryCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = Application::class)
class HumbleLibrarySessionTest {
    private val app: Application = org.robolectric.RuntimeEnvironment.getApplication()
    private fun cached() = mutableMapOf("item" to HumbleLibrary.Cached(1L, emptyList(), "", ""))

    @Test fun aWriteFromAnEarlierSessionLandsNowhere() {
        val old = HumbleAuth.generation
        HumbleAuth.clear(app)
        HumbleLibrary.saveDetails(app, cached(), old)
        assertTrue(HumbleLibrary.loadDetails(app).isEmpty())
        HumbleLibrary.saveDetails(app, cached(), HumbleAuth.generation)
        assertEquals(setOf("item"), HumbleLibrary.loadDetails(app).keys)
    }

    @Test fun anotherAccountsSignInDropsTheOldLibrary() {
        val session = HumbleAuth.generation
        HumbleLibrary.saveDetails(app, cached(), session)
        StoreLibraryCache.save(app, Store.HUMBLE, listOf(CatalogItem(Store.HUMBLE, "g", "Game", null, owned = true))) { true }
        HumbleAuth.clear(app)
        HumbleLibrary.forgetAccount(app)
        assertTrue(HumbleLibrary.loadDetails(app).isEmpty())
        assertNull(StoreLibraryCache.load(app, Store.HUMBLE))
        StoreLibraryCache.save(app, Store.HUMBLE, listOf(CatalogItem(Store.HUMBLE, "g", "Game", null))) { session == HumbleAuth.generation }
        assertNull(StoreLibraryCache.load(app, Store.HUMBLE))
    }
}
