package com.droiddeck.launcher.ui

/** A section header sitting before the tile at [index] of the flattened list; a header that can't take focus is only a label. */
internal class LibraryBoundary(val key: String, val index: Int, val focusable: Boolean = true)

internal sealed class LibraryStop {
    class Tile(val index: Int) : LibraryStop()
    class Header(val key: String) : LibraryStop()
}

/**
 * Focus movement across a library grid split by section headers. [bounds] are ordered by position; the tiles between
 * two neighbouring headers form one section, which may be empty.
 */
internal object LibrarySections {
    private fun sectionOf(bounds: List<LibraryBoundary>, index: Int) = bounds.count { it.index <= index }
    private fun start(bounds: List<LibraryBoundary>, section: Int) = if (section == 0) 0 else bounds[section - 1].index
    private fun end(bounds: List<LibraryBoundary>, section: Int, size: Int) = if (section >= bounds.size) size else bounds[section].index

    /** The grid item holding tile [index], counting every header before it. */
    fun itemOf(bounds: List<LibraryBoundary>, leading: Int, index: Int) = leading + index + bounds.count { it.index <= index }

    /** The grid item holding header number [header]. */
    fun headerItem(bounds: List<LibraryBoundary>, leading: Int, header: Int) = leading + bounds[header].index + header

    fun fromTile(bounds: List<LibraryBoundary>, size: Int, columns: Int, index: Int, direction: Int): LibraryStop? {
        if (index !in 0 until size || columns < 1 || direction !in listOf(-1, 1)) return null
        val section = sectionOf(bounds, index)
        val start = start(bounds, section)
        val end = end(bounds, section, size)
        val local = index - start
        val within = start + local + columns * direction
        if (within in start until end) return LibraryStop.Tile(within)
        val column = local % columns
        if (direction > 0) {
            for (next in section + 1..bounds.size) {
                val header = bounds[next - 1]
                if (header.focusable) return LibraryStop.Header(header.key)
                val first = start(bounds, next)
                val count = end(bounds, next, size) - first
                if (count > 0) return LibraryStop.Tile(first + minOf(column, count - 1))
            }
            return null
        }
        if (local >= columns) return null
        for (previous in section - 1 downTo 0) {
            val header = bounds[previous]
            if (header.focusable) return LibraryStop.Header(header.key)
            val first = start(bounds, previous)
            val last = end(bounds, previous, size) - 1 - first
            if (last >= 0) return LibraryStop.Tile(first + (last / columns) * columns + column.coerceAtMost(last % columns))
        }
        return null
    }

    fun fromHeader(bounds: List<LibraryBoundary>, size: Int, columns: Int, header: Int, direction: Int): LibraryStop? {
        if (header !in bounds.indices || direction !in listOf(-1, 1)) return null
        if (direction > 0) {
            for (section in header + 1..bounds.size) {
                if (end(bounds, section, size) > start(bounds, section)) return LibraryStop.Tile(start(bounds, section))
                bounds.getOrNull(section)?.takeIf { it.focusable }?.let { return LibraryStop.Header(it.key) }
            }
            return null
        }
        for (section in header downTo 0) {
            val start = start(bounds, section)
            val end = end(bounds, section, size)
            if (end > start) {
                val last = end - 1 - start
                return LibraryStop.Tile(start + last - last % columns.coerceAtLeast(1))
            }
            bounds.getOrNull(section - 1)?.takeIf { it.focusable }?.let { return LibraryStop.Header(it.key) }
        }
        return null
    }
}
