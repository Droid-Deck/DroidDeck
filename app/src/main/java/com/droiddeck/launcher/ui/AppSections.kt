package com.droiddeck.launcher.ui

/**
 * The Apps grid's tiles. With [favorites] above zero they are two sections, each under a full-width header and starting a
 * new row: the first [favorites] entries, then the rest. Entries and the values returned index the whole list of [total].
 */
internal data class AppSections(val favorites: Int, val total: Int) {
    /** Where an entry sits among the grid's items, headers included, not counting anything above the first header. */
    fun gridIndex(entry: Int): Int = entry + when {
        favorites == 0 -> 0
        entry < favorites -> 1
        else -> 2
    }

    /** The entries of the section [entry] is in. */
    fun sectionOf(entry: Int): IntRange = if (entry < favorites) 0 until favorites else favorites until total

    /** The entry the A–Z scroller marks when grid item [item] is first in view, or null over the favorites. */
    fun entryAt(item: Int): Int? = when {
        total == 0 -> null
        favorites == 0 -> item.coerceIn(0, total - 1)
        item <= favorites || favorites == total -> null
        else -> (item - 2).coerceIn(favorites, total - 1)
    }

    /** The entry straight below, the last one of a row too short to have one, or null from the last row. */
    fun below(from: Int, columns: Int): Int? {
        val start = if (from < favorites) 0 else favorites
        val end = if (from < favorites) favorites else total
        return when {
            (from - start) / columns < (end - 1 - start) / columns -> minOf(from + columns, end - 1)
            end < total -> minOf(end + (from - start) % columns, total - 1)
            else -> null
        }
    }

    /** The entry straight above, with the same rule for a short row, or null from the first row. */
    fun above(from: Int, columns: Int): Int? {
        val start = if (from < favorites) 0 else favorites
        return when {
            from - start >= columns -> from - columns
            start == 0 -> null
            else -> minOf((start - 1) / columns * columns + (from - start), start - 1)
        }
    }
}

/** [all] with the keys of [section] put in that order, in the places those keys already had; every other key stays put. */
internal fun arrangeSection(all: List<String>, section: List<String>): List<String> {
    val members = section.toSet()
    val next = section.iterator()
    return all.map { if (it in members) next.next() else it }
}
