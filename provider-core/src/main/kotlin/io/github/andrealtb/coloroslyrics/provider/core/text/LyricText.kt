/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.core.text

/**
 * Text rules shared by every lyric lane. Whitespace is classified per character on purpose:
 * `\s` matches U+3000 in Android's ICU regex engine but not on the JVM, so a regex would
 * make the published text depend on the platform.
 */
object LyricText {
    private const val TRANSLATION_PLACEHOLDER = "//"
    private val TIME_TAG = Regex("""[\[<][0-9]{1,3}:[0-9]{2}(?:[.:][0-9]{1,3})?[\]>]""")

    /** Visible text only: no time tags, no zero-width marks, single ASCII spaces, trimmed. */
    fun clean(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        val source = if (text.any { it == '[' || it == '<' }) TIME_TAG.replace(text, "") else text
        return buildString(source.length) {
            var pendingSpace = false
            source.forEach { character ->
                when {
                    isIgnorable(character) -> Unit
                    character.isWhitespace() -> pendingSpace = isNotEmpty()
                    else -> {
                        if (pendingSpace) append(' ')
                        pendingSpace = false
                        append(character)
                    }
                }
            }
        }
    }

    /** The translation worth showing under [primary] (already clean), or null. */
    fun usableTranslation(translation: String?, primary: String): String? =
        clean(translation).takeIf {
            it.isNotEmpty() && it != TRANSLATION_PLACEHOLDER && it != primary
        }

    /** `[ti:]` and `[ar:]` lines that go in front of a lane, or an empty string. */
    fun metadataHeader(title: String?, artist: String?): String = buildString {
        val cleanTitle = clean(title)
        val cleanArtist = clean(artist)
        if (cleanTitle.isNotEmpty()) append("[ti:").append(cleanTitle).append("]\n")
        if (cleanArtist.isNotEmpty()) append("[ar:").append(cleanArtist).append("]\n")
    }

    fun isIgnorable(character: Char): Boolean =
        character == '\u200B' || character == '\u2060' || character == '\uFEFF'

    fun isAsciiWord(character: Char): Boolean =
        character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9'
}
