package com.droiddeck.launcher.stores.humble

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = android.app.Application::class)
class HumbleFlightTest {
    @Test fun findsChunksOnceEach() {
        val html = """<script src="/_next/static/chunks/abc-1.js"></script><script src="/_next/static/chunks/abc-1.js"></script><link href="/_next/static/chunks/x_y.js">"""
        assertEquals(listOf("https://www.humblebundle.com/_next/static/chunks/abc-1.js", "https://www.humblebundle.com/_next/static/chunks/x_y.js"), HumbleFlight.chunkUrls(html))
    }

    @Test fun readsTheActionIdByName() {
        val js = """let r=(0,t.createServerReference)("40aa",t.callServer,void 0,t.findSourceMapURL,"saveLibraryShowRedeemed");""" +
            """let q=(0,t.createServerReference)("60e34b173fc8",a0.callServer,void 0,a0.findSourceMapURL,"filterUserLibrary");"""
        assertEquals("60e34b173fc8", HumbleFlight.actionId(js, "filterUserLibrary"))
        assertNull(HumbleFlight.actionId(js, "getSignedUrlsForEntitlements"))
    }

    @Test fun theReplyIsRowOne() {
        val reply = "0:{\"a\":\"\$@1\",\"b\":\"x\"}\n1:{\"products\":[{\"title\":\"Celeste\"}],\"success\":true}\n"
        val payload = HumbleFlight.payload(reply) as JSONObject
        assertTrue(payload.optBoolean("success"))
        assertEquals("Celeste", payload.getJSONArray("products").getJSONObject(0).getString("title"))
    }

    @Test fun pageDataJoinsThePushedRowsAndFindsAnObject() {
        val html = """<script>self.__next_f.push([1,"5:{\"userLibraryItem\":{\"title\":\"A \\\"quoted\\\" {game}\","])</script>""" +
            """<script>self.__next_f.push([1,"\"entitlements\":{\"downloads\":[]}}}\n"])</script>"""
        val data = HumbleFlight.pageData(html)
        val item = HumbleFlight.objectAfter(data, "\"userLibraryItem\":")!!
        assertEquals("A \"quoted\" {game}", item.getString("title"))
        assertTrue(item.getJSONObject("entitlements").has("downloads"))
    }
}
