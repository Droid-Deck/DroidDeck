package com.droiddeck.launcher.update

import android.net.Uri
import com.droiddeck.launcher.update.AppUpdates.Channel
import com.droiddeck.launcher.update.AppUpdates.Follow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UpdateLinkTest {
    private fun parse(link: String) = UpdateLink.parse(Uri.parse(link))

    private fun release(tag: String, commit: String, pr: Int = 0) =
        AppUpdates.Release(tag, tag, "", commit, pr, null, 9, 0L, "", null)

    @Test
    fun readsWebAndAppLinks() {
        assertEquals(UpdateLink.Test(4294), parse("https://droid-deck.dev/install/?build=pr-4294"))
        assertEquals(UpdateLink.Test(4294), parse("https://droid-deck.dev/install?build=PR-4294"))
        assertEquals(UpdateLink.Test(4294), parse("droiddeck://update/pr-4294"))
        assertEquals(UpdateLink.Preview("0745f23"), parse("https://droid-deck.dev/install/?build=main-0745f23"))
        assertEquals(UpdateLink.Preview(null), parse("droiddeck://update/preview"))
        assertSame(UpdateLink.Stable, parse("https://droid-deck.dev/install/?build=stable"))
    }

    @Test
    fun ignoresOtherLinks() {
        assertNull(parse("https://droid-deck.dev/install/"))
        assertNull(parse("https://droid-deck.dev/install/?build=pr-0"))
        assertNull(parse("https://droid-deck.dev/install/?build=main-xyz"))
        assertNull(parse("https://droid-deck.dev/installer/?build=pr-1"))
        assertNull(parse("https://example.com/install/?build=pr-1"))
        assertNull(parse("http://droid-deck.dev/install/?build=pr-1"))
        assertNull(parse("droiddeck://update/pr-1/extra"))
        assertNull(parse("droiddeck://settings/storage"))
        assertNull(UpdateLink.parse(null))
    }

    @Test
    fun findsTheLinkedBuildAndChannel() {
        val test = release("pr-7", "abcdef1234", pr = 7)
        val newest = release("main-1111111", "1111111aaaa")
        val older = release("main-2222222", "2222222bbbb")
        val stable = release("v0.8.0", "3333333cccc")
        val catalog = AppUpdates.Catalog(stable, newest, listOf(test), 0L, previews = listOf(newest, older))

        assertSame(test, UpdateLink.Test(7).find(catalog))
        assertNull(UpdateLink.Test(8).find(catalog))
        assertSame(older, UpdateLink.Preview("2222222").find(catalog))
        assertSame(newest, UpdateLink.Preview(null).find(catalog))
        assertNull(UpdateLink.Preview("4444444").find(catalog))
        assertSame(stable, UpdateLink.Stable.find(catalog))

        assertEquals(Follow(Channel.TEST, 7), UpdateLink.Test(7).follow())
        assertEquals(Follow(Channel.NIGHTLY), UpdateLink.Preview("2222222").follow())
        assertEquals(Follow(Channel.STABLE), UpdateLink.Stable.follow())
        assertEquals("main-2222222", UpdateLink.Preview("2222222").build)
    }
}
