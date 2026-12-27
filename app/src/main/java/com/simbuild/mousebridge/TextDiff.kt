package com.simbuild.mousebridge

/**
 * Turns an IME composing-text update into the edit the PC needs: how many
 * characters to backspace, then what to type.
 */
internal object TextDiff {
    fun between(old: String, new: String): Pair<Int, String> {
        var same = 0
        val max = minOf(old.length, new.length)
        while (same < max && old[same] == new[same]) same++
        // Never split a surrogate pair (emoji) down the middle.
        if (same > 0 && Character.isHighSurrogate(old[same - 1])) same--
        return old.codePointCount(same, old.length) to new.substring(same)
    }
}
