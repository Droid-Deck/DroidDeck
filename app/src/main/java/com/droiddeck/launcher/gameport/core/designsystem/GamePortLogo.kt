package com.droiddeck.launcher.gameport.core.designsystem

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/designsystem/app/gameport/core/designsystem/GamePortLogo.kt

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

/** The GamePort logo, white, for the dark gradient every page sits on. Size it with [modifier]. */
@Composable
fun GamePortLogo(modifier: Modifier = Modifier) {
    Image(painter = painterResource(R.drawable.gp_gameport_logo), contentDescription = null, modifier = modifier)
}
