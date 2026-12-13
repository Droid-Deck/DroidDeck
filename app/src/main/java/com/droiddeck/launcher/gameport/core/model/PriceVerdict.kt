package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/PriceVerdict.kt

/** What the history of a price says of the price now, from the best to the one to wait out. */
enum class PriceVerdict { LOWEST, GREAT, GOOD, FAIR, WAIT, USUAL }
