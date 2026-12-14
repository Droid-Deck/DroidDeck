package com.droiddeck.launcher.ui

import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/** Session menu groups start folded; a test opens the one whose rows it checks. */
internal fun SemanticsNodeInteractionsProvider.openSection(key: String) {
    if (DrawerSectionState.isOpen(key)) return
    onNodeWithTag("drawer-section-$key").performScrollTo().performClick()
}
