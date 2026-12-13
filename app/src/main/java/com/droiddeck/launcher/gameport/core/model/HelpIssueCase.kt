package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/HelpIssueCase.kt

/** How a notice weighs: what needs attention, what only informs, a new version, and a question put to the player. */
enum class IssueTone { ATTENTION, INFO, UPDATE, QUESTION }

/**
 * Every kind of notice a game's page can show, for the legend in Settings > Help. [of] has no fallback branch: a new [GameIssue] does not build until
 * it is placed here, so the legend cannot miss a case.
 */
enum class HelpIssueCase(val tone: IssueTone) {
    UPDATE(IssueTone.UPDATE),
    PATCH_OUTDATED(IssueTone.ATTENTION),
    REFUSED_BY_DEVICE(IssueTone.ATTENTION),
    PROBLEM(IssueTone.ATTENTION),
    STORAGE(IssueTone.ATTENTION),
    SAVE_CONFLICT(IssueTone.ATTENTION),
    SAVE_SYNC_FAILED(IssueTone.ATTENTION),
    CONTROLLER_SILENT(IssueTone.INFO),
    CONTROLLER_MAPPING(IssueTone.INFO),
    REINSTALL(IssueTone.QUESTION),
    EXPANSION_UNCHECKED(IssueTone.INFO),
    EXPANSION_MISSING(IssueTone.ATTENTION),
    SAVES_APART(IssueTone.INFO),
    NO_LONGER_ON_STEAM(IssueTone.ATTENTION),
    ;

    companion object {
        fun of(issue: GameIssue): HelpIssueCase = when (issue) {
            is GameIssue.ControllerMappingAvailable -> CONTROLLER_MAPPING
            is GameIssue.ControllerSilent -> CONTROLLER_SILENT
            GameIssue.UpdateAvailable -> UPDATE
            GameIssue.PatchOutdated -> PATCH_OUTDATED
            GameIssue.RefusedByDevice -> REFUSED_BY_DEVICE
            GameIssue.StoragePermissionMissing -> STORAGE
            GameIssue.SaveConflict -> SAVE_CONFLICT
            is GameIssue.ProblemSuspected -> PROBLEM
            GameIssue.ReinstallMayHelp -> REINSTALL
            GameIssue.ExpansionMayBeMissing -> EXPANSION_UNCHECKED
            is GameIssue.ExpansionMissing -> EXPANSION_MISSING
            is GameIssue.SaveSyncFailed -> SAVE_SYNC_FAILED
            GameIssue.SavesApart -> SAVES_APART
            is GameIssue.NoLongerOnSteam -> NO_LONGER_ON_STEAM
        }
    }
}
