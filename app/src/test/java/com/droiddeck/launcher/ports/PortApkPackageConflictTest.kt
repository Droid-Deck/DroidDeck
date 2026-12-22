package com.droiddeck.launcher.ports

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortApkPackageConflictTest {
    @Test fun anotherAppWithThePlaceholderPackageIsNotAnInstalledPort() {
        assertTrue(PortApk.isPackageConflict("com.company.game", PortApk.Trust.UNKNOWN_SIGNER))
    }

    @Test fun warningFollowsOnlyTheSelectedPackage() {
        val conflicts = setOf("com.company.game")
        assertTrue(PortApk.hasPackageConflict(conflicts, "com.company.game"))
        assertFalse(PortApk.hasPackageConflict(conflicts, "org.example.port"))
        assertFalse(PortApk.hasPackageConflict(conflicts, null))
        assertFalse(PortApk.hasPackageConflict(emptySet(), "com.company.game"))
    }

    @Test fun recognizedOrOrdinarilyNamedPortsKeepExistingBehavior() {
        assertFalse(PortApk.isPackageConflict("com.company.game", PortApk.Trust.OK))
        assertFalse(PortApk.isPackageConflict("com.company.game", PortApk.Trust.OLD_KEY))
        assertFalse(PortApk.isPackageConflict("com.company.game", PortApk.Trust.UNVERIFIED))
        assertFalse(PortApk.isPackageConflict("org.example.port", PortApk.Trust.UNKNOWN_SIGNER))
    }
}
