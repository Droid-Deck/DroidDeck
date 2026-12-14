package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/ExpansionCheck.kt

/**
 * Tells when an installed game may be missing its expansion files, which GamePort cannot look for: Android hides other apps' `Android/obb` folders. What it can compare
 * is what Steam says the game weighs once installed with what the install itself holds. A game that weighs far more on Steam than its APK has something besides the APK; if
 * nothing was noted about it at the install, whether that something is on the device is not known.
 */
object ExpansionCheck {
}
