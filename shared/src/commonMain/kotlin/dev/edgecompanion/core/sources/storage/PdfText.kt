package dev.edgecompanion.core.sources.storage

/**
 * Text-PDF intake limits. These are the P2-03 proposed ceilings, enforced before and during
 * processing; see docs/P2_PDF_INGESTION_RESULTS.md for the evidence behind each value.
 */
object PdfLimits {
    const val FILE_BYTES = DocumentLimits.FILE_BYTES
    const val PAGES = 100
    /** UTF-16 code units of normalized text across all pages, checked while extracting. */
    const val TEXT_UTF16_UNITS = 500_000
    /** Whole extraction, including protected-FD setup, document open and every page. */
    const val EXTRACT_MILLIS = 120_000L
    /** Whole provider stream into protected storage. */
    const val INTAKE_MILLIS = 120_000L
    const val MIME_TYPE = "application/pdf"
    const val NORMALIZATION = "pdf-text-v1"
    const val PAGE_SEPARATOR = "\n\n"
}

/** Typed, user-visible outcomes of a failed import. None of them resets stored data. */
enum class ImportFailure {
    TOO_LARGE, SIZE_MISMATCH, EMPTY, UNSUPPORTED_TYPE, UNSUPPORTED_VERSION, PASSWORD_PROTECTED, MALFORMED,
    TOO_MANY_PAGES, TEXT_LIMIT, INDEX_CAPACITY, NO_TEXT_LAYER, QUOTA, INTEGRITY, STORAGE, PROVIDER, TIMEOUT, BUSY, INTERRUPTED,
}
class ImportException(val failure: ImportFailure, cause: Throwable? = null) : Exception(failure.name, cause)

fun DocumentError.toImportFailure(): ImportFailure = when (this) {
    DocumentError.LIMIT -> ImportFailure.TOO_LARGE
    DocumentError.SIZE_MISMATCH -> ImportFailure.SIZE_MISMATCH
    DocumentError.UNSUPPORTED -> ImportFailure.EMPTY
    DocumentError.INTEGRITY -> ImportFailure.INTEGRITY
    DocumentError.BUSY -> ImportFailure.BUSY
    DocumentError.QUOTA -> ImportFailure.QUOTA
    DocumentError.STORAGE, DocumentError.KEY_UNAVAILABLE, DocumentError.MISSING -> ImportFailure.STORAGE
}

/** How this device can extract PDF text. Never inferred from the build's compile SDK. */
enum class PdfSupport { PLATFORM, PLATFORM_EXTENSION, UNSUPPORTED }

/** One parser page in document order; [text] is the parser's raw text, not yet normalized. */
data class PdfRawPage(val number: Int, val text: String)
data class PdfProgress(val pagesDone: Int, val pageCount: Int)

/**
 * Extracts text from a document already published in protected storage. Implementations must
 * authenticate the whole document before a parser sees it, never write plaintext to disk, enforce
 * [PdfLimits.PAGES]/[PdfLimits.TEXT_UTF16_UNITS], and release parser, descriptor and reader on
 * every outcome including cancellation. Failures are [ImportException]s.
 */
interface PdfTextExtractor {
    /** Stable identity of the extraction path for this extractor instance. */
    val version: String
    fun support(): PdfSupport
    suspend fun extract(binding: DocumentBinding, plaintextBytes: Long,
        progress: (PdfProgress) -> Unit = {}): List<PdfRawPage>
}

/**
 * Per-page extraction status. [SEARCH_DEGRADED] pages keep their full extracted text but split words into single
 * glyphs ([PdfTextRules.searchDegraded]), so keyword search may miss words there; [NO_TEXT] pages have no text layer.
 */
enum class PdfPageStatus { TEXT, SEARCH_DEGRADED, NO_TEXT }
/** UTF-16 span [startUtf16, endUtf16) of one page inside the immutable normalized revision text. */
data class PdfPageSpan(val number: Int, val startUtf16: Int, val endUtf16: Int, val status: PdfPageStatus)
data class PdfRevisionText(val text: String, val pages: List<PdfPageSpan>, val extractor: String? = null) {
    val noTextPages: List<Int> get() = pages.filter { it.status == PdfPageStatus.NO_TEXT }.map { it.number }
    val degradedSearchPages: List<Int>
        get() = pages.filter { it.status == PdfPageStatus.SEARCH_DEGRADED }.map { it.number }
}

/** Version-pinned normalization ([PdfLimits.NORMALIZATION]); changing it requires a new version name. */
object PdfTextRules {
    /**
     * CR, CRLF, VT, FF, U+2028 and U+2029 become LF. Other C0 controls except LF and TAB,
     * all DEL/C1 controls (including NEL U+0085), and U+FFFE/U+FFFF are removed.
     * Lone surrogates become U+FFFD, trailing line whitespace is trimmed and blank runs collapse
     * to one empty line. No general noncharacter filter or Unicode case/compatibility fold is applied.
     */
    fun normalizePage(raw: String): String {
        val cleaned = StringBuilder(raw.length)
        var index = 0
        while (index < raw.length) {
            val char = raw[index]
            when {
                char == '\r' -> { cleaned.append('\n'); if (index + 1 < raw.length && raw[index + 1] == '\n') index++ }
                char == ' ' || char == ' ' || char == '\u000C' || char == '\u000B' -> cleaned.append('\n')
                char == '\n' || char == '\t' -> cleaned.append(char)
                char.code < 0x20 || char.code in 0x7F..0x9F || char == '￾' || char == '￿' -> Unit
                char.isHighSurrogate() -> if (index + 1 < raw.length && raw[index + 1].isLowSurrogate()) {
                    cleaned.append(char).append(raw[index + 1]); index++
                } else cleaned.append('�')
                char.isLowSurrogate() -> cleaned.append('�')
                else -> cleaned.append(char)
            }
            index++
        }
        val lines = cleaned.split('\n').map { it.trimEnd() }
        val result = StringBuilder(cleaned.length)
        var blank = 0
        for (line in lines) {
            if (line.isBlank()) { blank++; continue }
            if (result.isNotEmpty()) result.append(if (blank > 0) "\n\n" else "\n")
            blank = 0
            result.append(line)
        }
        return result.toString().trim()
    }

    /**
     * Joins normalized pages with [PdfLimits.PAGE_SEPARATOR]. Pages without text keep their identity
     * as an empty span and are never reported as extracted text.
     */
    fun assemble(pages: List<PdfRawPage>, maxUtf16Units: Int = PdfLimits.TEXT_UTF16_UNITS): PdfRevisionText {
        if (pages.isEmpty()) throw ImportException(ImportFailure.MALFORMED)
        if (pages.size > PdfLimits.PAGES) throw ImportException(ImportFailure.TOO_MANY_PAGES)
        require(pages.withIndex().all { (index, page) -> page.number == index + 1 })
        val text = StringBuilder()
        val spans = ArrayList<PdfPageSpan>(pages.size)
        for (page in pages) {
            val normalized = normalizePage(page.text)
            if (normalized.isEmpty()) {
                spans += PdfPageSpan(page.number, text.length, text.length, PdfPageStatus.NO_TEXT)
                continue
            }
            if (text.isNotEmpty()) text.append(PdfLimits.PAGE_SEPARATOR)
            val start = text.length
            if (start + normalized.length > maxUtf16Units) throw ImportException(ImportFailure.TEXT_LIMIT)
            text.append(normalized)
            val status = if (searchDegraded(normalized)) PdfPageStatus.SEARCH_DEGRADED else PdfPageStatus.TEXT
            spans += PdfPageSpan(page.number, start, text.length, status)
        }
        if (text.isEmpty()) throw ImportException(ImportFailure.NO_TEXT_LAYER)
        return PdfRevisionText(text.toString(), spans)
    }

    /**
     * Declared degraded-search rule [SEARCH_DEGRADED_RULE] for one normalized, non-empty page. Some platform
     * PDFium builds read a page as one glyph per line with the spaces dropped (observed on API 37 for a page whose
     * only text is two closely spaced lines). Every glyph is kept, but keyword search cannot match whole words on
     * such a page. A *glyph line* is a trimmed non-blank line of at most [GLYPH_LINE_CODE_POINTS] code points
     * holding at most one letter or digit (so `e` and `e.` count, `ab` does not). The page is flagged only when
     * all of these hold:
     * - at least [MIN_GLYPH_LINES] glyph lines;
     * - glyph lines are at least [GLYPH_LINE_PERCENT]% of the non-blank lines;
     * - the glyph lines include both an upper-case and a lower-case letter, as split cased words do.
     * The last condition keeps digit columns, single-letter indexes and uncased scripts unflagged. This is a
     * search-quality label only: the page text is unchanged and nothing is re-read or recognised (no OCR).
     */
    internal fun searchDegraded(normalized: String): Boolean {
        var lines = 0
        var glyphLines = 0
        var upper = false
        var lower = false
        for (raw in normalized.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            lines++
            if (codePoints(line) > GLYPH_LINE_CODE_POINTS || line.count { it.isLetterOrDigit() } > 1) continue
            glyphLines++
            val letter = line.firstOrNull { it.isLetter() } ?: continue
            if (letter.isUpperCase()) upper = true else if (letter.isLowerCase()) lower = true
        }
        return glyphLines >= MIN_GLYPH_LINES && glyphLines * 100 >= lines * GLYPH_LINE_PERCENT && upper && lower
    }

    private fun codePoints(text: String): Int {
        var count = 0
        var index = 0
        while (index < text.length) {
            index += if (text[index].isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) 2 else 1
            count++
        }
        return count
    }

    /** Identity of [searchDegraded]; changing the rule or a threshold requires a new name and a docs update. */
    const val SEARCH_DEGRADED_RULE = "single-glyph-lines-v1"
    internal const val GLYPH_LINE_CODE_POINTS = 2
    internal const val MIN_GLYPH_LINES = 12
    internal const val GLYPH_LINE_PERCENT = 90

    /** Page-aligned inspection chunks: no chunk crosses a page or splits a surrogate pair. */
    fun chunks(revision: PdfRevisionText, maxUtf16Units: Int): List<Pair<Int, IntRange>> = buildList {
        for (page in revision.pages) {
            var start = page.startUtf16
            while (start < page.endUtf16) {
                var end = minOf(start + maxUtf16Units, page.endUtf16)
                if (end < page.endUtf16 && revision.text[end - 1].isHighSurrogate()) end--
                add(page.number to (start until end))
                start = end
            }
        }
    }

    /** Leading bytes check only; the parser remains the authority on whether the file is a PDF. */
    fun looksLikePdf(prefix: ByteArray): Boolean {
        val marker = "%PDF-".encodeToByteArray()
        val window = prefix.size.coerceAtMost(1024)
        for (offset in 0..window - marker.size) {
            if ((marker.indices).all { prefix[offset + it] == marker[it] }) return true
        }
        return false
    }
}
