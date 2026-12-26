package com.droiddeck.launcher.stores.download

import com.droiddeck.launcher.stores.Store


enum class DownloadStage { MANIFEST, DOWNLOAD, VERIFY, INSTALL, DONE }

enum class DownloadState { QUEUED, RUNNING, PAUSED, INSTALLED, FAILED, CANCELLED }

// What a Recomps job does, read from its id: copying game files ("Copying"/"Copied") or fetching a store build into a
// port's folder ("Downloaded" rather than "Installed"). Other entries are store installs.
enum class DownloadVerb { INSTALL, COPY, FETCH }

data class DownloadEntry(
    val store: Store,
    val id: String,
    val name: String,
    val cover: String? = null,
    val state: DownloadState = DownloadState.QUEUED,
    val stage: DownloadStage = DownloadStage.MANIFEST,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val speedBps: Long = 0L,
    val etaSeconds: Long = -1L,
    val detail: String = "",
    val waitingForNetwork: Boolean = false,
    val installPath: String? = null,
    val error: String? = null,
    val queuePosition: Int = 0,
    val finishedAt: Long = 0L,
    val startedAt: Long = 0L,
    val location: String = "",
    val stageDone: Long = 0L,
    val stageTotal: Long = 0L,
    val stageItems: Int = 0,
    val stageItemsTotal: Int = 0,
    val diskBytes: Long = 0L,
    val stagesPassed: Int = 0,
    val interruptible: Boolean = true,
    val reusedBytes: Long = 0L,
    val appliedBytes: Long = 0L,
    /** Set for jobs that are not a store install, e.g. "recomps:<port id>"; such rows open where they came from instead of a game. */
    val origin: String? = null,
) {
    val verb: DownloadVerb get() = when {
        origin == null -> DownloadVerb.INSTALL
        id.startsWith("recomps-data-") -> DownloadVerb.COPY
        id.startsWith("recomps-store-") -> DownloadVerb.FETCH
        else -> DownloadVerb.INSTALL
    }

    fun passed(s: DownloadStage): Boolean = state == DownloadState.INSTALLED || (stagesPassed and (1 shl s.ordinal)) != 0

    val key: String get() = "${store.id}:$id"
    val isActive: Boolean get() = state == DownloadState.QUEUED || state == DownloadState.RUNNING || state == DownloadState.PAUSED
    val stageFraction: Float get() = when {
        state == DownloadState.INSTALLED || stage == DownloadStage.DONE -> 1f
        stage == DownloadStage.DOWNLOAD -> if (bytesTotal > 0L) (bytesDone.toDouble() / bytesTotal).toFloat().coerceIn(0f, 1f) else -1f
        stageTotal > 0L -> (stageDone.toDouble() / stageTotal).toFloat().coerceIn(0f, 1f)
        stageItemsTotal > 0 -> (stageItems.toFloat() / stageItemsTotal).coerceIn(0f, 1f)
        else -> -1f
    }
    val downloadFraction: Float get() = if (bytesTotal > 0L) (bytesDone.toDouble() / bytesTotal).toFloat().coerceIn(0f, 1f) else -1f
    val installFraction: Float get() = when {
        stage != DownloadStage.DOWNLOAD && stage != DownloadStage.INSTALL -> -1f
        stageTotal > 0L -> (stageDone.toDouble() / stageTotal).toFloat().coerceIn(0f, 1f)
        stageItemsTotal > 0 -> (stageItems.toFloat() / stageItemsTotal).coerceIn(0f, 1f)
        else -> -1f
    }
    val streaming: Boolean get() = state == DownloadState.RUNNING && bytesTotal > 0L && bytesDone < bytesTotal && installFraction >= 0f &&
        (stage == DownloadStage.INSTALL || (stage == DownloadStage.DOWNLOAD && passed(DownloadStage.INSTALL)))
    /** Whole job as one bar: downloading fills the first 90%, installing the rest, also when they run together. */
    val overallFraction: Float get() {
        if (state == DownloadState.INSTALLED || stage == DownloadStage.DONE) return 1f
        val downloaded = when {
            bytesTotal > 0L -> downloadFraction
            passed(DownloadStage.DOWNLOAD) -> 1f
            else -> 0f
        }
        val installed = if (stage == DownloadStage.INSTALL || (stage == DownloadStage.DOWNLOAD && passed(DownloadStage.INSTALL))) installFraction.coerceAtLeast(0f) else 0f
        return (0.9f * downloaded + 0.1f * installed).coerceIn(0f, 1f)
    }
    val fraction: Float get() = stageFraction.coerceAtLeast(0f)
    val percent: Int get() = (fraction * 100).toInt()
}
