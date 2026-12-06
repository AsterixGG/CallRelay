package com.example

import java.util.Locale
import kotlin.math.min

/**
 * Lightweight offline matcher for Indian & Nepali names across Romanized input
 * (e.g. "Anurag", "Tribhuwan", "Bikash", "Geeta", "Tejal") and Devanagari transcripts
 * produced by `vosk-model-small-hi-0.22` / `vosk-model-hi-0.22` (as well as `vosk-model-en-in-0.5`).
 *
 * Combines:
 * 1) Roman-to-Devanagari transliteration candidates
 * 2) Devanagari-to-phonetic-Latin normalization (folding Nepali/Hindi accent equivalences like v/w/b, s/sh, i/ee, u/oo)
 * 3) Phonetic syllable splitting and sliding-window fuzzy edit-distance matching
 */
class DevanagariMatcher(rawTrigger: String) {

    private val rawNormalized: String = normalizeLatin(rawTrigger)
    private val targetDevanagariForms: Set<String>
    private val targetPhoneticForms: Set<String>
    private val targetSyllables: List<String>

    init {
        val trimmed = rawTrigger.trim()
        val devForms = linkedSetOf<String>()
        val phoneticForms = linkedSetOf<String>()

        if (containsDevanagari(trimmed)) {
            devForms.add(normalizeDevanagari(trimmed))
            phoneticForms.add(toPhoneticSkeleton(devanagariToLatin(trimmed)))
        } else {
            val lower = trimmed.lowercase(Locale.ROOT)
            phoneticForms.add(toPhoneticSkeleton(lower))

            // Add curated common Nepali / Indian spelling & pronunciation forms if present
            COMMON_NAME_VARIANTS[lower]?.forEach { variant ->
                if (containsDevanagari(variant)) {
                    devForms.add(normalizeDevanagari(variant))
                    phoneticForms.add(toPhoneticSkeleton(devanagariToLatin(variant)))
                } else {
                    phoneticForms.add(toPhoneticSkeleton(variant))
                }
            }

            // Generate rule-based Roman -> Devanagari transliteration
            val generatedDev = romanToDevanagari(lower)
            if (generatedDev.isNotBlank()) {
                devForms.add(normalizeDevanagari(generatedDev))
                phoneticForms.add(toPhoneticSkeleton(devanagariToLatin(generatedDev)))
            }
        }

        targetDevanagariForms = devForms.filter { it.isNotEmpty() }.toSet()
        targetPhoneticForms = phoneticForms.filter { it.isNotEmpty() }.toSet()
        targetSyllables = splitPhoneticSyllables(targetPhoneticForms.firstOrNull().orEmpty())
    }

    /**
     * Builds a Vosk dynamic restricted grammar JSON array containing Devanagari transliterations,
     * Romanized trigger forms, and `[unk]` so Vosk focuses decoding on the user's custom name(s)
     * while rejecting unrelated room chatter.
     */
    fun buildVoskGrammarJson(): String {
        val entries = linkedSetOf<String>()
        targetDevanagariForms.forEach { dev ->
            if (dev.isNotBlank()) entries.add(dev)
            dev.split(" ").filter { it.length >= 2 }.forEach { entries.add(it) }
        }
        if (rawNormalized.isNotBlank()) {
            entries.add(rawNormalized)
            rawNormalized.split(" ").filter { it.length >= 2 }.forEach { entries.add(it) }
        }
        COMMON_NAME_VARIANTS[rawNormalized]?.forEach { variant ->
            val cleaned = variant.trim().lowercase(Locale.ROOT)
            if (cleaned.isNotBlank()) entries.add(cleaned)
        }
        entries.add("[unk]")

        return entries.joinToString(prefix = "[", postfix = "]") { token ->
            val escaped = token.replace("\\", "").replace("\"", "")
            "\"$escaped\""
        }
    }

    fun matches(transcript: String): Boolean {
        if (transcript.isBlank()) return false
        if (targetDevanagariForms.isEmpty() && targetPhoneticForms.isEmpty()) return false

        // 1) Direct Devanagari substring/word check
        if (containsDevanagari(transcript)) {
            val cleanDev = normalizeDevanagari(transcript)
            if (targetDevanagariForms.any { dev -> cleanDev.contains(dev) }) {
                return true
            }
        }

        // 2) Direct Latin check (for vosk-model-en-in-0.5 or Roman output)
        val cleanLatin = normalizeLatin(transcript)
        if (rawNormalized.isNotEmpty() && " $cleanLatin ".contains(" $rawNormalized ")) {
            return true
        }

        // 3) Unified phonetic comparison (converts Devanagari transcript -> Latin -> phonetic skeleton)
        val latinTranscript = if (containsDevanagari(transcript)) {
            devanagariToLatin(transcript)
        } else {
            cleanLatin
        }
        val words = latinTranscript.split(MULTI_SPACE_REGEX).filter { it.isNotBlank() }
        if (words.isEmpty()) return false

        // Check single words and joined 2-word / 3-word windows (handles Vosk splitting names like "tri bhuwan" or "anu rag")
        val candidates = ArrayList<String>(words.size * 3)
        for (i in words.indices) {
            candidates.add(words[i])
            if (i + 1 < words.size) {
                candidates.add(words[i] + words[i + 1])
            }
            if (i + 2 < words.size) {
                candidates.add(words[i] + words[i + 1] + words[i + 2])
            }
        }

        for (candidate in candidates) {
            val candSkeleton = toPhoneticSkeleton(candidate)
            if (candSkeleton.length < 3) continue

            for (target in targetPhoneticForms) {
                if (candSkeleton == target) return true
                if (target.length >= 4 && candSkeleton.contains(target)) return true

                val maxDistance = when {
                    target.length <= 4 -> 0
                    target.length <= 7 -> 1
                    else -> 2
                }
                if (maxDistance > 0 && levenshteinDistance(candSkeleton, target) <= maxDistance) {
                    return true
                }
            }

            // 4) Phonetic syllable overlap check for longer multi-syllable names (e.g., tri-bhu-wan, a-nu-rag)
            if (targetSyllables.size >= 3) {
                val candSyllables = splitPhoneticSyllables(candSkeleton)
                val matchedSyllables = targetSyllables.count { targetSyl ->
                    candSyllables.any { candSyl ->
                        candSyl == targetSyl ||
                            (targetSyl.length >= 3 && levenshteinDistance(candSyl, targetSyl) <= 1)
                    }
                }
                if (matchedSyllables >= targetSyllables.size - 1 &&
                    candSkeleton.length >= (targetPhoneticForms.first().length - 2)
                ) {
                    return true
                }
            }
        }

        return false
    }

    companion object {
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val LATIN_NON_ALPHA = Regex("[^a-z0-9\\s]")

        // Curated high-frequency Nepali & Indian name variants for instant zero-miss recognition
        private val COMMON_NAME_VARIANTS: Map<String, List<String>> = mapOf(
            "anurag" to listOf("अनुराग", "अनूराग", "अन्नुराग", "anuraag"),
            "tribhuwan" to listOf("त्रिभुवन", "त्रिभुबन", "त्रिभुवान", "tribhuvan", "tribhuban"),
            "tribhuvan" to listOf("त्रिभुवन", "त्रिभुबन", "tribhuwan", "tribhuban"),
            "rahul" to listOf("राहुल", "राहूल", "raahul"),
            "rohit" to listOf("रोहित", "रोहीत", "roheet"),
            "geeta" to listOf("गीता", "गिता", "gita"),
            "gita" to listOf("गीता", "गिता", "geeta"),
            "tejal" to listOf("तेजल", "तेजाल", "tejaal"),
            "bikash" to listOf("बिकास", "विकास", "बिकाश", "विकाश", "vikash", "bikas", "vikas"),
            "vikash" to listOf("विकास", "बिकास", "विकाश", "bikash", "vikas"),
            "sita" to listOf("सीता", "सिता", "seeta"),
            "seeta" to listOf("सीता", "सिता", "sita"),
        )

        fun containsDevanagari(text: String): Boolean {
            return text.any { ch -> ch in '\u0900'..'\u097F' }
        }

        fun normalizeDevanagari(text: String): String {
            return text
                .replace('\u093C', ' ') // nukta normalization
                .replace("़", "")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }

        fun normalizeLatin(text: String): String {
            return text
                .lowercase(Locale.ROOT)
                .replace(LATIN_NON_ALPHA, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }

        /**
         * Lightweight rule-based Roman-to-Devanagari transliterator tuned for Nepali/Hindi names.
         */
        fun romanToDevanagari(input: String): String {
            val words = normalizeLatin(input).split(" ").filter { it.isNotBlank() }
            return words.joinToString(" ") { word -> transliterateWordToDevanagari(word) }
        }

        private fun transliterateWordToDevanagari(word: String): String {
            val out = StringBuilder()
            var i = 0
            var lastWasConsonant = false

            while (i < word.length) {
                val rem = word.substring(i)

                // Check multi-char consonant conjuncts & aspirated consonants first
                val consonantMatch = ROMAN_CONSONANTS.firstOrNull { rem.startsWith(it.first) }
                if (consonantMatch != null) {
                    if (lastWasConsonant && i > 0) {
                        // Implicit schwa between consonants unless part of a known cluster like tr/pr/kr/sh
                        val prevChar = word[i - 1]
                        if ((prevChar == 't' || prevChar == 'p' || prevChar == 'k' || prevChar == 'b' || prevChar == 'd') &&
                            consonantMatch.first == "r"
                        ) {
                            out.append('्')
                        }
                    }
                    out.append(consonantMatch.second)
                    i += consonantMatch.first.length
                    lastWasConsonant = true
                    continue
                }

                // Check vowels (matra if following consonant, independent vowel otherwise)
                val vowelMatch = ROMAN_VOWELS.firstOrNull { rem.startsWith(it.first) }
                if (vowelMatch != null) {
                    val token = if (lastWasConsonant) vowelMatch.third else vowelMatch.second
                    out.append(token)
                    i += vowelMatch.first.length
                    lastWasConsonant = false
                    continue
                }

                i++
                lastWasConsonant = false
            }

            return out.toString()
        }

        /**
         * Converts Devanagari Unicode text into a readable Latin phonetic string so transcripts
         * from `vosk-model-small-hi-0.22` can be matched cleanly against Romanized names.
         */
        fun devanagariToLatin(text: String): String {
            val out = StringBuilder(text.length * 2)
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                if (ch.isWhitespace()) {
                    out.append(' ')
                    i++
                    continue
                }

                val cons = DEV_CONSONANTS[ch]
                if (cons != null) {
                    out.append(cons)
                    val next = text.getOrNull(i + 1)
                    when {
                        next == '्' -> {
                            // Halant suppresses inherent 'a'
                            i += 2
                        }
                        next != null && DEV_MATRAS.containsKey(next) -> {
                            out.append(DEV_MATRAS[next])
                            i += 2
                        }
                        else -> {
                            // Inherent schwa (skip on word-final consonant for Hindi/Nepali pronunciation)
                            val isWordEnd = next == null || next.isWhitespace()
                            if (!isWordEnd) {
                                out.append('a')
                            }
                            i++
                        }
                    }
                    continue
                }

                val indepVowel = DEV_VOWELS[ch]
                if (indepVowel != null) {
                    out.append(indepVowel)
                    i++
                    continue
                }

                if (ch == 'ं' || ch == 'ँ') {
                    out.append('n')
                } else if (ch in 'a'..'z' || ch in 'A'..'Z') {
                    out.append(ch.lowercaseChar())
                }
                i++
            }
            return out.toString().replace(MULTI_SPACE_REGEX, " ").trim()
        }

        /**
         * Collapses Nepali/Indian phonetic spelling equivalences into a canonical form:
         * w/v -> b (Tribhuwan/Tribhuvan/Tribhuban, Bikash/Vikash),
         * sh -> s (Bikash/Bikas), ee/ii -> i, oo/uu -> u, ph -> f, c/q -> k, aa -> a,
         * and collapses repeated characters.
         */
        fun toPhoneticSkeleton(raw: String): String {
            var s = raw.lowercase(Locale.ROOT).replace(Regex("[^a-z]"), "")
            if (s.isEmpty()) return ""
            s = s
                .replace("chh", "ch")
                .replace("sh", "s")
                .replace("ph", "f")
                .replace("bh", "b")
                .replace("dh", "d")
                .replace("gh", "g")
                .replace("jh", "j")
                .replace("kh", "k")
                .replace("th", "t")
                .replace("aa", "a")
                .replace("ee", "i")
                .replace("ii", "i")
                .replace("oo", "u")
                .replace("uu", "u")
                .replace("w", "b")
                .replace("v", "b")
                .replace("z", "j")
                .replace("q", "k")
                .replace("c", "k")
                .replace("y", "i")

            // Deduplicate consecutive identical letters (e.g., "annurag" -> "anurag")
            val dedup = StringBuilder(s.length)
            var prev = '\u0000'
            for (ch in s) {
                if (ch != prev) {
                    dedup.append(ch)
                    prev = ch
                }
            }
            return dedup.toString()
        }

        /**
         * Splits a phonetic word into lightweight CV/CVC syllables (e.g., "tribuban" -> ["tri", "bu", "ban"]).
         */
        fun splitPhoneticSyllables(phonetic: String): List<String> {
            if (phonetic.length <= 2) return if (phonetic.isEmpty()) emptyList() else listOf(phonetic)
            val vowels = setOf('a', 'e', 'i', 'o', 'u')
            val syllables = mutableListOf<String>()
            val current = StringBuilder()

            for (i in phonetic.indices) {
                val ch = phonetic[i]
                current.append(ch)
                if (ch in vowels && i < phonetic.lastIndex) {
                    val next = phonetic[i + 1]
                    if (next !in vowels) {
                        syllables.add(current.toString())
                        current.setLength(0)
                    }
                }
            }
            if (current.isNotEmpty()) {
                if (syllables.isNotEmpty() && current.length == 1 && current[0] !in vowels) {
                    syllables[syllables.lastIndex] = syllables.last() + current.toString()
                } else {
                    syllables.add(current.toString())
                }
            }
            return syllables
        }

        private fun levenshteinDistance(a: String, b: String): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length

            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)

            for (i in 1..a.length) {
                curr[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    curr[j] = min(
                        min(curr[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + cost,
                    )
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[b.length]
        }

        private val ROMAN_CONSONANTS: List<Pair<String, String>> = listOf(
            "chh" to "छ",
            "ksh" to "क्ष",
            "gya" to "ज्ञ",
            "tr" to "त्र",
            "kh" to "ख",
            "gh" to "घ",
            "ch" to "च",
            "jh" to "झ",
            "th" to "थ",
            "dh" to "ध",
            "ph" to "फ",
            "bh" to "भ",
            "sh" to "श",
            "ng" to "ङ",
            "k" to "क",
            "g" to "ग",
            "j" to "ज",
            "t" to "त",
            "d" to "द",
            "n" to "न",
            "p" to "प",
            "f" to "फ",
            "b" to "ब",
            "m" to "म",
            "y" to "य",
            "r" to "र",
            "l" to "ल",
            "v" to "व",
            "w" to "व",
            "s" to "स",
            "h" to "ह",
            "z" to "ज",
            "c" to "क",
        )

        // Triple: (roman, independent Devanagari vowel, matra)
        private val ROMAN_VOWELS: List<Triple<String, String, String>> = listOf(
            Triple("aa", "आ", "ा"),
            Triple("ee", "ई", "ी"),
            Triple("ii", "ई", "ी"),
            Triple("oo", "ऊ", "ू"),
            Triple("uu", "ऊ", "ू"),
            Triple("ai", "ऐ", "ै"),
            Triple("au", "औ", "ौ"),
            Triple("a", "अ", ""),
            Triple("i", "इ", "ि"),
            Triple("u", "उ", "ु"),
            Triple("e", "ए", "े"),
            Triple("o", "ओ", "ो"),
        )

        private val DEV_CONSONANTS: Map<Char, String> = mapOf(
            'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
            'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
            'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
            'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
            'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
            'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "w",
            'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
            'ळ' to "l", '\u095C' to "r", '\u095D' to "rh",
        )

        private val DEV_VOWELS: Map<Char, String> = mapOf(
            'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee",
            'उ' to "u", 'ऊ' to "oo", 'ऋ' to "ri",
            'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au",
        )

        private val DEV_MATRAS: Map<Char, String> = mapOf(
            'ा' to "aa", 'ि' to "i", 'ी' to "ee",
            'ु' to "u", 'ू' to "oo", 'ृ' to "ri",
            'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au",
        )
    }
}
