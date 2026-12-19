package com.droiddeck.launcher.input

object SteamTouchFrame {
    data class Box(val left: Float, val top: Float, val width: Float, val height: Float)

    fun resolve(left: Float?, top: Float?, right: Float?, bottom: Float?, viewWidth: Float, viewHeight: Float): Box {
        if (left != null && top != null && right != null && bottom != null &&
            right > left && bottom > top && left >= 0f && top >= 0f && right <= viewWidth && bottom <= viewHeight) {
            return Box(left, top, right - left, bottom - top)
        }
        return Box(0f, 0f, viewWidth, viewHeight)
    }

    fun toX(box: Box, normalized: Float) = box.left + normalized * box.width

    fun toY(box: Box, normalized: Float) = box.top + normalized * box.height

    fun normalizeX(box: Box, x: Float) = (x - box.left) / box.width

    fun normalizeY(box: Box, y: Float) = (y - box.top) / box.height
}
