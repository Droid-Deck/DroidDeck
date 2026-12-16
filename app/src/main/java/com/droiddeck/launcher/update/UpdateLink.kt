package com.droiddeck.launcher.update

import android.net.Uri

/**
 * A link that asks for one published build: `https://droid-deck.dev/install/?build=<build>` or
 * `droiddeck://update/<build>`, where the build is `pr-<N>`, `main-<commit>`, `preview` or `stable`.
 */
sealed class UpdateLink {
    abstract val build: String
    abstract fun find(catalog: AppUpdates.Catalog): AppUpdates.Release?
    abstract fun follow(): AppUpdates.Follow

    data class Test(val pr: Int) : UpdateLink() {
        override val build get() = "pr-$pr"
        override fun find(catalog: AppUpdates.Catalog) = catalog.tests.firstOrNull { it.pr == pr }
        override fun follow() = AppUpdates.Follow(AppUpdates.Channel.TEST, pr)
    }

    data class Preview(val commit: String?) : UpdateLink() {
        override val build get() = commit?.let { "main-$it" } ?: "preview"
        override fun find(catalog: AppUpdates.Catalog) =
            if (commit == null) catalog.preview
            else catalog.previewBuilds.firstOrNull { it.commit.startsWith(commit, ignoreCase = true) }
        override fun follow() = AppUpdates.Follow(AppUpdates.Channel.NIGHTLY)
    }

    data object Stable : UpdateLink() {
        override val build get() = "stable"
        override fun find(catalog: AppUpdates.Catalog) = catalog.stable
        override fun follow() = AppUpdates.Follow(AppUpdates.Channel.STABLE)
    }

    companion object {
        const val HOST = "droid-deck.dev"
        const val PATH = "/install"
        private val testBuild = Regex("pr-([1-9][0-9]{0,8})")
        private val previewBuild = Regex("main-([0-9a-fA-F]{7,40})")

        fun parse(uri: Uri?): UpdateLink? {
            uri ?: return null
            val build = when {
                uri.scheme == "droiddeck" && uri.host == "update" -> uri.pathSegments.singleOrNull()
                uri.scheme == "https" && uri.host == HOST && uri.path?.trimEnd('/') == PATH ->
                    runCatching { uri.getQueryParameter("build") }.getOrNull()
                else -> null
            }
            return build(build)
        }

        fun build(value: String?): UpdateLink? {
            val build = value?.trim()?.lowercase() ?: return null
            testBuild.matchEntire(build)?.let { return Test(it.groupValues[1].toInt()) }
            previewBuild.matchEntire(build)?.let { return Preview(it.groupValues[1]) }
            return when (build) {
                "preview" -> Preview(null)
                "stable" -> Stable
                else -> null
            }
        }
    }
}
