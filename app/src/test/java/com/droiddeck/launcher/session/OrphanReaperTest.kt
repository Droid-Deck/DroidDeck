package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Test

class OrphanReaperTest {
    @Test fun resolvesDirectExecutableName() {
        assertEquals("/data/app/lib/arm64/libsyncthingnative.so",
            OrphanReaper.programName("/data/app/lib/arm64/libsyncthingnative.so\u0000serve\u0000--no-browser\u0000"))
    }

    @Test fun resolvesLinker64TargetName() {
        assertEquals("/data/user/0/com.droiddeck.launcher/files/addons/syncthing/abc/libsyncthingnative.so",
            OrphanReaper.programName("/system/bin/linker64\u0000/data/user/0/com.droiddeck.launcher/files/addons/syncthing/abc/libsyncthingnative.so\u0000serve\u0000"))
    }

    @Test fun handlesEmptyAndBareLinkerCmdline() {
        assertEquals("?", OrphanReaper.programName(""))
        assertEquals("/system/bin/linker64", OrphanReaper.programName("/system/bin/linker64"))
    }
}
