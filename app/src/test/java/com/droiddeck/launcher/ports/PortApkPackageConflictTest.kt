package com.droiddeck.launcher.ports

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortApkPackageConflictTest {
    @Test fun anotherAppWithThePlaceholderPackageIsNotAnInstalledPort() {
        assertTrue(PortApk.isPackageConflict("com.company.game", PortApk.Trust.UNKNOWN_SIGNER))
    }

    @Test fun recognizedOrOrdinarilyNamedPortsKeepExistingBehavior() {
        assertFalse(PortApk.isPackageConflict("com.company.game", PortApk.Trust.OK))
        assertFalse(PortApk.isPackageConflict("com.company.game", PortApk.Trust.OLD_KEY))
        assertFalse(PortApk.isPackageConflict("com.company.game", PortApk.Trust.UNVERIFIED))
        assertFalse(PortApk.isPackageConflict("org.example.port", PortApk.Trust.UNKNOWN_SIGNER))
    }
}
