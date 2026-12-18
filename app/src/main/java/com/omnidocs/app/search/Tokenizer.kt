package com.omnidocs.app.search

/**
 * Single shared tokenizer for all retrieval paths (BM25, FTS gate, snippet
 * extraction, block scoring). Previously four divergent implementations
 * (~120 / ~60 / 16 / 0 stopwords) caused inconsistent recall across paths.
 * Pure Kotlin, no Android dependencies.
 */
object Tokenizer {

    /**
     * True function words only: articles, prepositions, conjunctions,
     * pronouns, auxiliaries, quantifiers. Content verbs ("call", "find",
     * "need") and descriptors ("new", "first") are deliberately NOT stopped —
     * queries like "call Alice" or "new hires" lose their head term otherwise.
     * Negations (not/no/nor) stay stopped: lexical retrieval has no exclusion
     * semantics, so they would only add noise.
     */
    val STOP_WORDS = setOf(
        "the", "a", "an", "is", "are", "was", "were", "be", "been", "being",
        "have", "has", "had", "do", "does", "did", "will", "would", "could",
        "should", "may", "might", "shall", "can", "must", "to", "of", "in",
        "for", "on", "with", "at", "by", "from", "as", "into", "through",
        "during", "before", "after", "and", "but", "or", "nor", "not", "so",
        "yet", "both", "either", "neither", "each", "every", "all", "any",
        "few", "more", "most", "other", "some", "such", "no", "only", "own",
        "than", "too", "that", "this", "these", "those",
        "i", "me", "my", "we", "our", "you", "your", "he", "him", "his",
        "she", "her", "it", "its", "they", "them", "their", "what", "which",
        "who", "whom", "when", "where", "why", "how", "if", "then", "else",
        "because", "about", "also", "like", "over", "one", "two", "am", "up", "us", "go"
    )

    private fun isCjkCode(code: Int): Boolean =
        code in 0x4E00..0x9FFF || code in 0x3040..0x30FF || code in 0xAC00..0xD7AF

    private fun isAsciiWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    private fun isVowel(c: Char): Boolean =
        c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u'

    fun isCjk(text: String): Boolean {
        for (i in 0 until text.length) {
            if (isCjkCode(text[i].code)) return true
        }
        return false
    }

    fun isStopWord(term: String): Boolean = term.lowercase() in STOP_WORDS

    /**
     * Light symmetric suffix-fold for Latin terms (Porter-lite, no dictionary).
     * Only folds tokens long enough that the stem stays meaningful; short
     * tokens ("day", "bus", "red") pass through untouched. Applied to both
     * documents and queries, so variants always meet in the middle.
     */
    fun stemTerm(term: String): String {
        var w = term
        // -ies → -y (economies → economy), -es/-s plurals (boxes → box, notes → note)
        if (w.length > 5 && w.endsWith("ies")) {
            w = w.dropLast(3) + "y"
        } else if (w.length > 5 && (w.endsWith("ses") || w.endsWith("xes") || w.endsWith("zes") ||
                    w.endsWith("ches") || w.endsWith("shes"))
        ) {
            w = w.dropLast(2)
        } else if (w.length > 4 && w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us")) {
            w = w.dropLast(1)
        }
        // -ing / -ed (skateboarding → skateboard, indexed → index)
        if (w.length > 6 && w.endsWith("ing")) {
            w = w.dropLast(3)
        } else if (w.length > 5 && w.endsWith("ed") && !w.endsWith("eed")) {
            w = w.dropLast(2)
        }
        // -ical / -ic adjectives (economical/economic → econom)
        if (w.length > 6 && w.endsWith("ical")) {
            w = w.dropLast(4)
        } else if (w.length > 5 && w.endsWith("ic")) {
            w = w.dropLast(2)
        }
        // Trailing -y after a consonant (economy → econom); guarded so
        // short words ("day") and vowel endings ("boy") survive.
        if (w.length > 5 && w.endsWith("y") && !isVowel(w[w.length - 2])) {
            w = w.dropLast(1)
        }
        return w
    }

    /**
     * Tokenize text into lowercase terms, supporting Latin words and CJK unigrams/bigrams.
     * Latin terms are suffix-folded ([stemTerm]) so inflections converge
     * ("economic"/"economy"/"economics" → "econom", "skateboarding" → "skateboard").
     * Folding is symmetric (docs and queries alike), so it can only add matches.
     */
    fun tokenize(text: String): List<String> {
        val len = text.length
        if (len == 0) return emptyList()

        val tokens = ArrayList<String>(minOf(len / 5 + 4, 256))
        var cjkChars: StringBuilder? = null
        var wordStart = -1
        var hasUpperInWord = false
        var wordBuf: StringBuilder? = null

        var i = 0
        while (i < len) {
            val ch = text[i]
            val code = ch.code
            if (code >= 128 && isCjkCode(code)) {
                if (cjkChars == null) cjkChars = StringBuilder()
                cjkChars.append(ch)
            }
            val lc = if (ch in 'a'..'z' || ch in '0'..'9') {
                ch
            } else if (ch in 'A'..'Z') {
                (code + 32).toChar()
            } else if (code >= 128) {
                val lower = ch.lowercaseChar()
                if (lower in 'a'..'z' || lower in '0'..'9') lower else '\u0000'
            } else {
                '\u0000'
            }

            if (lc != '\u0000') {
                if (wordStart < 0) {
                    wordStart = i
                    hasUpperInWord = (lc != ch)
                    if (hasUpperInWord) {
                        if (wordBuf == null) wordBuf = StringBuilder(24)
                        wordBuf.setLength(0)
                        wordBuf.append(lc)
                    }
                } else if (hasUpperInWord) {
                    wordBuf!!.append(lc)
                } else if (lc != ch) {
                    hasUpperInWord = true
                    if (wordBuf == null) wordBuf = StringBuilder(24)
                    wordBuf.setLength(0)
                    wordBuf.append(text, wordStart, i)
                    wordBuf.append(lc)
                }
            } else if (wordStart >= 0) {
                if (i - wordStart >= 2) {
                    val word = if (hasUpperInWord) wordBuf!!.toString() else text.substring(wordStart, i)
                    if (word !in STOP_WORDS) {
                        val stemmed = stemTerm(word)
                        if (stemmed.length >= 2 && stemmed !in STOP_WORDS) {
                            tokens.add(stemmed)
                        }
                    }
                }
                wordStart = -1
                hasUpperInWord = false
            }
            i++
        }

        if (wordStart >= 0 && len - wordStart >= 2) {
            val word = if (hasUpperInWord) wordBuf!!.toString() else text.substring(wordStart, len)
            if (word !in STOP_WORDS) {
                val stemmed = stemTerm(word)
                if (stemmed.length >= 2 && stemmed !in STOP_WORDS) {
                    tokens.add(stemmed)
                }
            }
        }

        // CJK unigrams and bigrams
        if (cjkChars != null) {
            val cjkLen = cjkChars.length
            for (k in 0 until cjkLen) {
                tokens.add(cjkChars[k].toString())
            }
            if (cjkLen >= 2) {
                for (k in 0 until cjkLen - 1) {
                    tokens.add(cjkChars.substring(k, k + 2))
                }
            }
        }

        return tokens
    }

    /**
     * Normalize already-lowercased free text for [matchesToken]: folds every
     * Latin word run through [stemTerm] so a folded query term ("econom")
     * matches its inflections in situ ("economy"). CJK runs pass through.
     * Callers must apply this to the TEXT side whenever the TERM side came
     * from [tokenize] (which folds).
     */
    fun normalizeForMatch(lowerText: String): String {
        val len = lowerText.length
        if (len <= 2) return lowerText

        var sb: StringBuilder? = null
        var lastCopied = 0
        var i = 0
        while (i < len) {
            val c = lowerText[i]
            if (c in 'a'..'z' || c in '0'..'9') {
                val start = i
                i++
                while (i < len) {
                    val c2 = lowerText[i]
                    if (c2 in 'a'..'z' || c2 in '0'..'9') i++ else break
                }
                if (i - start > 2) {
                    val word = lowerText.substring(start, i)
                    val stemmed = stemTerm(word)
                    if (stemmed != word) {
                        if (sb == null) sb = StringBuilder(len)
                        sb.append(lowerText, lastCopied, start)
                        sb.append(stemmed)
                        lastCopied = i
                    }
                }
            } else {
                i++
            }
        }

        if (sb == null) return lowerText
        if (lastCopied < len) {
            sb.append(lowerText, lastCopied, len)
        }
        return sb.toString()
    }

    /**
     * Check whether [term] occurs in [text] (both assumed lowercase).
     * Latin terms use word boundaries ("cat" no longer matches "category");
     * CJK terms use substring matching because `\b` has no boundaries
     * between adjacent CJK characters.
     *
     * Folded terms (from [tokenize]) only match folded text: run the text
     * through [normalizeForMatch] first, or inflections ("economy") will
     * never match their stem ("econom").
     */
    fun matchesToken(term: String, text: String): Boolean {
        if (term.isEmpty()) return Regex("""\b\b""").containsMatchIn(text)
        if (isCjk(term)) return text.contains(term)

        var allWordChars = true
        for (i in 0 until term.length) {
            if (!isAsciiWordChar(term[i])) {
                allWordChars = false
                break
            }
        }
        if (!allWordChars) {
            return Regex("""\b${Regex.escape(term)}\b""").containsMatchIn(text)
        }

        val termLen = term.length
        val textLen = text.length
        if (termLen > textLen) return false

        var idx = text.indexOf(term)
        while (idx >= 0) {
            val leftOk = idx == 0 || !isAsciiWordChar(text[idx - 1])
            val end = idx + termLen
            val rightOk = end == textLen || !isAsciiWordChar(text[end])
            if (leftOk && rightOk) return true
            idx = text.indexOf(term, idx + 1)
        }
        return false
    }
}
