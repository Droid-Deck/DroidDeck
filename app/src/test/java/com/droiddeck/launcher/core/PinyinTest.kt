package com.droiddeck.launcher.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class PinyinTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test @Config(qualifiers = "en-rAU")
    fun englishWithoutChineseInputSkipsThePack() {
        assertFalse(Pinyin.requested(context))
    }

    @Test @Config(qualifiers = "en-rAU")
    fun chineseAppLanguageRequestsThePack() {
        context.getSharedPreferences("language", Context.MODE_PRIVATE).edit().putString("app_language", "zh-TW").commit()
        assertTrue(Pinyin.requested(context))
    }

    @Test @Config(qualifiers = "zh-rCN")
    fun chineseSystemLanguageWithEnglishAppRequestsThePack() {
        context.getSharedPreferences("language", Context.MODE_PRIVATE).edit().putString("app_language", "en").commit()
        assertTrue(Pinyin.requested(context))
    }

    @Test fun recognisesModernAndLegacyKeyboardLocales() {
        assertTrue(Pinyin.chineseSubtype("zh-Hans-CN", ""))
        assertTrue(Pinyin.chineseSubtype("", "zh_TW"))
        assertFalse(Pinyin.chineseSubtype("en-AU", ""))
        assertFalse(Pinyin.chineseSubtype("", ""))
    }
}
