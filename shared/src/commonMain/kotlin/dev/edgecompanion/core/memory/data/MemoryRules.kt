package dev.edgecompanion.core.memory.data

import dev.edgecompanion.core.conversation.session.GroundedPrompt
import dev.edgecompanion.core.memory.model.*

object MemoryRules {
    // Small English function-word list: these words never select memories on their own.
    private val stopWords = setOf("a", "an", "the", "what", "which", "who", "where", "when", "why", "how",
        "is", "are", "was", "were", "be", "do", "does", "did", "can", "could", "would", "should", "will",
        "i", "me", "my", "mine", "we", "our", "you", "your", "it", "its", "of", "for", "to", "in", "on", "at",
        "and", "or", "with", "please", "tell", "about", "that", "this", "there", "have", "has", "had")
    private val word = Regex("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}]*")
    private val draftInputLimit = MemoryLimits.TEXT_UTF8_BYTES * 4

    /** UTF-8 size after the save-time whitespace folding. Null means the raw draft exceeds the input bound. */
    fun draftUtf8Bytes(value: String): Int? =
        if (value.length > draftInputLimit) null else foldedText(value).encodeToByteArray().let { bytes ->
            try { bytes.size } finally { bytes.fill(0) }
        }

    /**
     * One reviewed fact: whitespace runs fold to single spaces (line breaks included), other control
     * characters, invalid surrogates, chat control sequences and prompt structure markers are rejected,
     * so a saved memory can always be recalled under the same prompt rules.
     */
    internal fun text(value: String): String {
        if (value.length > draftInputLimit) throw MemoryException(MemoryError.LIMIT)
        if (GroundedPrompt.hasFormatCharacter(value) || value.any { it.category == CharCategory.CONTROL && !foldedControl(it) })
            throw MemoryException(MemoryError.INVALID_TEXT)
        val folded = foldedText(value)
        if (folded.isEmpty()) throw MemoryException(MemoryError.INVALID_TEXT)
        val bytes = try { folded.encodeToByteArray(throwOnInvalidSequence = true) }
            catch (failure: CharacterCodingException) { throw MemoryException(MemoryError.INVALID_TEXT, failure) }
        try { if (bytes.size > MemoryLimits.TEXT_UTF8_BYTES) throw MemoryException(MemoryError.LIMIT) } finally { bytes.fill(0) }
        if (!GroundedPrompt.usable(folded)) throw MemoryException(MemoryError.INVALID_TEXT)
        return folded
    }

    private fun foldedControl(value: Char) = value in '\u0009'..'\u000D' || value == '\u0085'

    private fun foldedText(value: String) = buildString(value.length) {
        var spacePending = false
        for (character in value) {
            if (foldedControl(character) || character.isWhitespace() || character in '\u2028'..'\u2029') {
                spacePending = isNotEmpty()
            } else {
                if (spacePending) append(' ')
                append(character)
                spacePending = false
            }
        }
    }

    /** Literal AND terms for the Memory screen search; never passes user FTS operators to SQLite. */
    internal fun query(value: String): String? {
        if (value.length > MemoryLimits.QUERY_UTF16_UNITS) throw MemoryException(MemoryError.SEARCH_LIMIT)
        val terms = word.findAll(value).map { it.value }.take(MemoryLimits.QUERY_TERMS + 1).toList()
        if (terms.isEmpty()) return null
        if (terms.size > MemoryLimits.QUERY_TERMS) throw MemoryException(MemoryError.SEARCH_LIMIT)
        return terms.joinToString(" ") { "\"$it\"" }
    }

    /**
     * Distinct lower-case content terms of a chat message, bounded; empty means no recall. Preserve
     * combining marks in the phrase handed to FTS, which applies its own Unicode case and diacritic rules.
     */
    internal fun recallTerms(message: String): List<String> = word.findAll(message.take(4_096)).map { it.value.lowercase() }
        .filter { it !in stopWords && (it.length > 1 || it.first().isDigit()) }.distinct()
        .take(MemoryLimits.QUERY_TERMS).toList()

    /** One literal FTS phrase per recall term. Quotes and operators never reach this call as syntax. */
    internal fun recallPhrase(term: String): String = "\"$term\""
}
