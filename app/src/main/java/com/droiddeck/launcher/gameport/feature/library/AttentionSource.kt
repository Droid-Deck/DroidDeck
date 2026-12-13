package com.droiddeck.launcher.gameport.feature.library

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/library/app/gameport/feature/library/AttentionSource.kt

import com.droiddeck.launcher.gameport.core.sync.GameIssuesRepository
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow

/** The games that need the player's attention (see GameIssuesRepository). */
fun interface AttentionSource {
    fun observe(): Flow<Set<Int>>

    /** Among them, the games with a patch to apply: they get a wrench, the others an exclamation mark. */
    fun observePatches(): Flow<Set<Int>> = kotlinx.coroutines.flow.flowOf(emptySet())

    /** The games that have a question for the player: they get a blue question mark until it is answered. */
    fun observeQuestions(): Flow<Set<Int>> = kotlinx.coroutines.flow.flowOf(emptySet())
}

internal class InstallAttentionSource @Inject constructor(
    private val issues: GameIssuesRepository,
) : AttentionSource {
    override fun observe(): Flow<Set<Int>> = issues.observeAttention()

    override fun observePatches(): Flow<Set<Int>> = issues.observePatchesToApply()

    override fun observeQuestions(): Flow<Set<Int>> = issues.observeQuestions()
}

