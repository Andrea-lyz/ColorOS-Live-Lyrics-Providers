/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

/**
 * Text rules shared by every lane. Whitespace is classified per character on purpose:
 * `\s` matches U+3000 in Android's ICU regex engine but not on the JVM, so a regex would
 * make the published text depend on the platform.
 */
internal object NeteaseLyricText {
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

    fun isIgnorable(character: Char): Boolean =
        character == '\u200B' || character == '\u2060' || character == '\uFEFF'

    fun isAsciiWord(character: Char): Boolean =
        character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9'

    /** Letters and digits of scripts that separate words with spaces, such as Latin or Hangul. */
    fun isSpaceDelimitedWord(character: Char): Boolean =
        character.isLetterOrDigit() && !isCjk(character)

    private fun isCjk(character: Char): Boolean =
        character in '\u3000'..'\u31FF' && character !in '\u3130'..'\u318F' ||
            character in '\u3400'..'\u4DBF' ||
            character in '\u4E00'..'\u9FFF' ||
            character in '\uF900'..'\uFAFF' ||
            character in '\uFF66'..'\uFF9F'
}
