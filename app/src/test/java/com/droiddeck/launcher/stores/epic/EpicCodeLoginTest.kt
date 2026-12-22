package com.droiddeck.launcher.stores.epic

import org.junit.Assert.assertEquals
import org.junit.Test

class EpicCodeLoginTest {
    private val code = "0123456789abcdef0123456789abcdef"

    @Test fun epicsOwnResponseIsAlwaysTaken() {
        assertEquals("abc", EpicCodeLogin.chooseCode("abc", "{\"authorizationCode\":\"abc\"}", explicit = false))
    }

    @Test fun aClipboardThatIsOnlyTheCodeIsTaken() {
        assertEquals(code, EpicCodeLogin.chooseCode("", code, explicit = false))
        assertEquals(code, EpicCodeLogin.chooseCode("", code, explicit = true))
    }

    @Test fun anUnrelatedValueContainingHexIsLeftAloneByTheAutomaticRead() {
        assertEquals("", EpicCodeLogin.chooseCode("", "checksum: $code", explicit = false))
        assertEquals("", EpicCodeLogin.chooseCode("", "${code}ff", explicit = false))
    }

    @Test fun thePasteButtonTakesACodeFromAnywhereInTheText() {
        assertEquals(code, EpicCodeLogin.chooseCode("", "code: $code.", explicit = true))
        assertEquals("", EpicCodeLogin.chooseCode("", "${code}ff", explicit = true))
    }
}
