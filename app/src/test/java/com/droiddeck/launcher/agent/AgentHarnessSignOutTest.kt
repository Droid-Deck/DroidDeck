package com.droiddeck.launcher.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentHarnessSignOutTest {
    @Test fun browserBasedHarnessesUseTheirOwnLogoutCommands() {
        assertEquals(listOf(Codex.binary, "logout"), Codex.signOut)
        assertEquals(listOf(ClaudeCode.binary, "auth", "logout"), ClaudeCode.signOut)
    }

    @Test fun openCodeUsesPerProviderKeyRemovalInsteadOfAnAccountLogout() {
        assertNull(OpenCode.signOut)
    }
}
