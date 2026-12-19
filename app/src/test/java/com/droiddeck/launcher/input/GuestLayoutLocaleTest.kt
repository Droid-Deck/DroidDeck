package com.droiddeck.launcher.input

import android.view.KeyEvent
import java.util.Locale
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class GuestLayoutLocaleTest {
    @Test fun keyNamesStayAsciiWhenTheAppStartsInAnotherLocale() {
        val saved = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ar"))
        try {
            val chars = mapOf(KeyEvent.KEYCODE_Q to 0x439, KeyEvent.KEYCODE_1 to '1'.code)
            val symbols = GuestLayout.build(7, null, { it }) { keyCode, meta -> if (meta == 0) chars[keyCode] ?: 0 else 0 }!!.symbols
            assertTrue(symbols, symbols.contains("key <AD01> { [ 0x1000439 ] };"))
            assertTrue(symbols, symbols.contains("key <AE01> { [ 0x31 ] };"))
            assertFalse(symbols, symbols.any { it.code > 0x7e })
        } finally {
            Locale.setDefault(saved)
        }
    }
}
