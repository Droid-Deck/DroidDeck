package com.droiddeck.launcher.session.xr

import org.junit.Assert.assertEquals
import org.junit.Test

class XrPcTextTest {
    private class Field : XrKeyTarget {
        val text = StringBuilder()
        var entered = 0
        override fun type(text: String) { this.text.append(text) }
        override fun backspace() { if (text.isNotEmpty()) text.setLength(text.length - 1) }
        override fun enter() { entered++ }
    }

    private fun XrPcText.tap(code: Int) { key(code, true); key(code, false) }

    @Test
    fun pcKeysTypeIntoAPanelField() {
        val field = Field()
        val keys = XrPcText(field)
        keys.key(42, true); keys.tap(35); keys.key(42, false)
        keys.tap(18); keys.tap(57); keys.key(54, true); keys.tap(2); keys.key(54, false)
        assertEquals("He !", field.text.toString())
        keys.tap(58); keys.tap(30); keys.tap(58); keys.tap(30)
        assertEquals("He !Aa", field.text.toString())
        keys.tap(14); keys.tap(28)
        assertEquals("He !A", field.text.toString())
        assertEquals(1, field.entered)
    }

    private class FakeTimer : XrTimer {
        var pending: (() -> Unit)? = null
        override fun after(ms: Long, action: () -> Unit): () -> Unit {
            pending = action
            return { if (pending === action) pending = null }
        }
        fun fire() = pending!!.invoke()
    }

    @Test
    fun holdingBackspaceKeepsDeletingUntilItIsLetGo() {
        val field = Field().apply { text.append("hello") }
        val timer = FakeTimer()
        val keys = XrPcText(field, timer)
        keys.key(14, true)
        assertEquals("hell", field.text.toString())
        timer.fire(); timer.fire()
        assertEquals("he", field.text.toString())
        keys.key(14, false)
        assertEquals(null, timer.pending)
        assertEquals("he", field.text.toString())
    }

    @Test
    fun anotherKeyLetGoLeavesBackspaceRepeating() {
        val field = Field().apply { text.append("hello") }
        val timer = FakeTimer()
        val keys = XrPcText(field, timer)
        keys.key(14, true)
        keys.key(30, false)
        timer.fire()
        assertEquals("hel", field.text.toString())
    }

    @Test
    fun keysWithNoCharacterTypeNothing() {
        val field = Field()
        val keys = XrPcText(field)
        for (code in listOf(1, 59, 29, 56, 103, 105, 15, 111)) keys.tap(code)
        assertEquals("", field.text.toString())
    }
}
