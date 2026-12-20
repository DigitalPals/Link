package nl.digitalpals.link.domain

import java.util.Locale

/**
 * The personal vocabulary and a transcript's corrections (docs/transcripts.md, “Corrections”
 * and “Vocabulary”): the term rules Link checks (trimmed, one line, 1 to 80 characters, unique
 * ignoring case, at most 128), the spelling a correction suggests remembering, and every word
 * the editor and the Vocabulary page show. Pure: names pass through and are never logged.
 */
object VocabularyRules {
    const val MAX_LENGTH = 80
    const val MAX_TERMS = 128

    /** A remembered spelling is a name or a few words, never a sentence. */
    const val MAX_WORDS = 6

    sealed interface Check {
        data class Ok(val term: String) : Check

        data class Bad(val why: String) : Check
    }

    /** [raw] as Link would store it, or why it can't be a term. */
    fun check(raw: String): Check {
        val t = raw.trim()
        return when {
            t.isEmpty() -> Check.Bad(EMPTY)
            t.any { it == '\n' || it == '\r' } -> Check.Bad(ONE_LINE)
            t.codePointCount(0, t.length) > MAX_LENGTH -> Check.Bad(TOO_LONG)
            else -> Check.Ok(t)
        }
    }

    /** As [check], and short enough to be a spelling rather than a sentence. */
    fun checkSpelling(raw: String): Check = when (val c = check(raw)) {
        is Check.Bad -> c
        is Check.Ok -> if (c.term.split(WHITESPACE).size > MAX_WORDS) Check.Bad(NOT_A_SENTENCE) else c
    }

    /** True when [terms] already holds [term], ignoring case. */
    fun contains(terms: List<String>, term: String): Boolean {
        val key = key(term)
        return terms.any { key(it) == key }
    }

    sealed interface Change {
        data class Ok(val terms: List<String>) : Change

        /** Nothing to send: already there, or already gone. */
        data object Same : Change

        data class Bad(val why: String) : Change
    }

    /** [raw] added at the end of [terms]. */
    fun add(terms: List<String>, raw: String): Change {
        val term = when (val c = check(raw)) {
            is Check.Bad -> return Change.Bad(c.why)
            is Check.Ok -> c.term
        }
        if (contains(terms, term)) return Change.Same
        if (terms.size >= MAX_TERMS) return Change.Bad(FULL)
        return Change.Ok(terms + term)
    }

    /** [term] taken out of [terms], ignoring case. */
    fun remove(terms: List<String>, term: String): Change {
        val key = key(term)
        val left = terms.filterNot { key(it) == key }
        return if (left.size == terms.size) Change.Same else Change.Ok(left)
    }

    /**
     * The words a correction changed, as the spelling to remember: the corrected words between
     * the common start and end of [before] and [after], without the punctuation around them;
     * null when nothing changed or it reads like a sentence. “De Linde,” → “De Linden,” gives
     * “Linden”.
     */
    fun suggestSpelling(before: String, after: String): String? {
        val a = before.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        val b = after.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        // Words compare without the punctuation around them: “wel,” and “wel.” are the same word.
        val x = a.map(::bare)
        val y = b.map(::bare)
        var start = 0
        while (start < x.size && start < y.size && x[start] == y[start]) start++
        var end = 0
        while (end < x.size - start && end < y.size - start && x[x.size - 1 - end] == y[y.size - 1 - end]) end++
        val changed = b.subList(start, b.size - end)
        if (changed.isEmpty()) return null
        val text = changed.joinToString(" ").trim { !it.isLetterOrDigit() }
        return (checkSpelling(text) as? Check.Ok)?.term
    }

    private fun bare(word: String): String = word.trim { !it.isLetterOrDigit() }

    private fun key(term: String): String = term.trim().lowercase(Locale.ROOT)

    private val WHITESPACE = Regex("\\s+")

    // ---- the words -----------------------------------------------------------------------------

    const val TITLE = "Vocabulary"
    const val ROW = "Vocabulary"
    const val ROW_LINE = "Spelling hints for names and other words"
    const val ABOUT =
        "Link uses these names and words when it transcribes your calls at home. They stay on Link when calls are deleted."
    const val HOME_ONLY = "Your vocabulary can be seen and changed only at home."
    const val EMPTY_LIST = "No names or words yet. Add them here, or remember a spelling when you correct a transcript."
    const val ADD = "Add"
    const val ADD_LABEL = "Name or word"
    const val ADD_TITLE = "Add a name or word"
    const val REMOVE = "Remove"
    fun removeLabel(term: String) = "Remove $term"
    fun count(n: Int) = if (n == 1) "1 name or word" else "$n names and words"

    const val EMPTY = "Type a name or word."
    const val ONE_LINE = "Use one line."
    const val TOO_LONG = "Use at most $MAX_LENGTH characters."
    const val NOT_A_SENTENCE = "Remember a name or a few words, not a sentence."
    const val FULL = "The vocabulary is full: remove a name or word first."
    const val CHANGED = "Your vocabulary changed on another phone. Try again."
    const val CANT_REACH = "Can't reach the Link server."
    const val NOT_OFFERED = "The vocabulary needs a newer Link server"
    const val NOT_TAKEN = "Link didn't take that change."

    /** The transcript's offer for a caller in the phone's contacts: one tap, this name only. */
    fun addCaller(name: String) = "Add “$name” to your vocabulary"
    const val ADD_CALLER_LINE = "Use this spelling as a hint for future calls. Your other contacts stay on this phone."
    fun added(term: String) = "“$term” added to your vocabulary"
    fun removed(term: String) = "“$term” removed"
}
