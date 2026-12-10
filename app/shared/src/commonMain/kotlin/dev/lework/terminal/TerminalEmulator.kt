package dev.lework.terminal

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal const val TERMINAL_COLOR_DEFAULT: Int = 0
internal const val TERMINAL_ATTR_BOLD: Int = 1 shl 0
internal const val TERMINAL_ATTR_DIM: Int = 1 shl 1
internal const val TERMINAL_ATTR_ITALIC: Int = 1 shl 2
internal const val TERMINAL_ATTR_UNDERLINE: Int = 1 shl 3
internal const val TERMINAL_ATTR_INVERSE: Int = 1 shl 4
internal const val TERMINAL_ATTR_STRIKETHROUGH: Int = 1 shl 5

private const val DEFAULT_MAX_SCROLLBACK = 5_000
private const val MAX_ESCAPE_PARAM_CHARS = 512
private const val MAX_OSC_CHARS = 8_192

// Everforest Dark 16-color ANSI palette (0xFFRRGGBB packed as Int)
private val EVERFOREST_ANSI_16 = intArrayOf(
    0xFF475258.toInt(), // 0: Black (Everforest Bg3)
    0xFFE67E80.toInt(), // 1: Red
    0xFFA7C080.toInt(), // 2: Green
    0xFFDBBC7F.toInt(), // 3: Yellow
    0xFF7FBBB3.toInt(), // 4: Blue
    0xFFD699B6.toInt(), // 5: Purple / Magenta
    0xFF83C092.toInt(), // 6: Aqua / Cyan
    0xFFD8CAAC.toInt(), // 7: White (Everforest Fg)
    0xFF7A8478.toInt(), // 8: Bright Black (Grey0)
    0xFFE67E80.toInt(), // 9: Bright Red
    0xFF83C995.toInt(), // 10: Bright Green (CodeGreen accent)
    0xFFE6C384.toInt(), // 11: Bright Yellow (BoldGold accent)
    0xFF7FBBB3.toInt(), // 12: Bright Blue
    0xFFD699B6.toInt(), // 13: Bright Magenta
    0xFF83C092.toInt(), // 14: Bright Cyan
    0xFFE5DCC8.toInt(), // 15: Bright White (BoldFg)
)

internal fun ansi256ToArgb(index: Int): Int {
    val idx = index.coerceIn(0, 255)
    if (idx < 16) return EVERFOREST_ANSI_16[idx]
    if (idx < 232) {
        val cube = idx - 16
        val rIdx = cube / 36
        val gIdx = (cube / 6) % 6
        val bIdx = cube % 6
        val levels = intArrayOf(0, 95, 135, 175, 215, 255)
        return packRgb(levels[rIdx], levels[gIdx], levels[bIdx])
    }
    val gray = 8 + (idx - 232) * 10
    return packRgb(gray, gray, gray)
}

internal fun packRgb(r: Int, g: Int, b: Int): Int =
    (0xFF shl 24) or
        ((r.coerceIn(0, 255)) shl 16) or
        ((g.coerceIn(0, 255)) shl 8) or
        (b.coerceIn(0, 255))

internal data class TerminalSearchMatch(
    val absoluteLine: Int,
    val startCol: Int,
    val endColExclusive: Int,
)

internal data class TerminalGridCoord(
    val absoluteLine: Int,
    val col: Int,
) : Comparable<TerminalGridCoord> {
    override fun compareTo(other: TerminalGridCoord): Int {
        val lineCmp = absoluteLine.compareTo(other.absoluteLine)
        return if (lineCmp != 0) lineCmp else col.compareTo(other.col)
    }
}

internal class TerminalLine(cols: Int) {
    var chars: Array<String> = Array(cols) { " " }
        private set
    var widths: IntArray = IntArray(cols) { 1 }
        private set
    var fgColors: IntArray = IntArray(cols)
        private set
    var bgColors: IntArray = IntArray(cols)
        private set
    var flags: IntArray = IntArray(cols)
        private set
    var softWrapped: Boolean = false

    val length: Int
        get() = chars.size

    fun resize(newCols: Int) {
        if (newCols == chars.size) return
        val nextChars = Array(newCols) { i -> if (i < chars.size) chars[i] else " " }
        val nextWidths = IntArray(newCols) { i -> if (i < widths.size) widths[i] else 1 }
        val nextFg = IntArray(newCols) { i -> if (i < fgColors.size) fgColors[i] else TERMINAL_COLOR_DEFAULT }
        val nextBg = IntArray(newCols) { i -> if (i < bgColors.size) bgColors[i] else TERMINAL_COLOR_DEFAULT }
        val nextFlags = IntArray(newCols) { i -> if (i < flags.size) flags[i] else 0 }
        // Prevent dangling half of a wide glyph at the truncated right edge
        if (newCols > 0 && nextWidths[newCols - 1] == 2) {
            nextChars[newCols - 1] = " "
            nextWidths[newCols - 1] = 1
        }
        chars = nextChars
        widths = nextWidths
        fgColors = nextFg
        bgColors = nextBg
        flags = nextFlags
    }

    fun clearRange(startCol: Int, endColExclusive: Int, bgColor: Int = TERMINAL_COLOR_DEFAULT, attrFlags: Int = 0) {
        val from = startCol.coerceIn(0, chars.size)
        val to = endColExclusive.coerceIn(from, chars.size)
        if (from >= to) return
        healWideBoundaryBeforeWrite(from)
        if (to < chars.size && widths[to] == 0 && to > 0) {
            chars[to] = " "
            widths[to] = 1
        }
        for (c in from until to) {
            chars[c] = " "
            widths[c] = 1
            fgColors[c] = TERMINAL_COLOR_DEFAULT
            bgColors[c] = bgColor
            flags[c] = attrFlags and TERMINAL_ATTR_INVERSE.inv()
        }
    }

    fun writeCell(
        col: Int,
        glyph: String,
        width: Int,
        fg: Int,
        bg: Int,
        attr: Int,
    ) {
        if (col < 0 || col >= chars.size) return
        healWideBoundaryBeforeWrite(col)
        if (width == 2) {
            if (col + 1 >= chars.size) {
                chars[col] = " "
                widths[col] = 1
                return
            }
            healWideBoundaryBeforeWrite(col + 1)
            chars[col] = glyph
            widths[col] = 2
            fgColors[col] = fg
            bgColors[col] = bg
            flags[col] = attr

            chars[col + 1] = ""
            widths[col + 1] = 0
            fgColors[col + 1] = fg
            bgColors[col + 1] = bg
            flags[col + 1] = attr
        } else {
            chars[col] = glyph
            widths[col] = 1
            fgColors[col] = fg
            bgColors[col] = bg
            flags[col] = attr
        }
    }

    fun insertBlanks(atCol: Int, count: Int, bgColor: Int) {
        val size = chars.size
        if (atCol < 0 || atCol >= size || count <= 0) return
        healWideBoundaryBeforeWrite(atCol)
        val shift = count.coerceAtMost(size - atCol)
        for (c in size - 1 downTo atCol + shift) {
            val src = c - shift
            chars[c] = chars[src]
            widths[c] = widths[src]
            fgColors[c] = fgColors[src]
            bgColors[c] = bgColors[src]
            flags[c] = flags[src]
        }
        if (widths[size - 1] == 2) {
            chars[size - 1] = " "
            widths[size - 1] = 1
        }
        clearRange(atCol, atCol + shift, bgColor)
    }

    fun deleteCells(atCol: Int, count: Int, bgColor: Int) {
        val size = chars.size
        if (atCol < 0 || atCol >= size || count <= 0) return
        healWideBoundaryBeforeWrite(atCol)
        val shift = count.coerceAtMost(size - atCol)
        if (atCol + shift < size) {
            healWideBoundaryBeforeWrite(atCol + shift)
        }
        for (c in atCol until size - shift) {
            val src = c + shift
            chars[c] = chars[src]
            widths[c] = widths[src]
            fgColors[c] = fgColors[src]
            bgColors[c] = bgColors[src]
            flags[c] = flags[src]
        }
        clearRange(size - shift, size, bgColor)
    }

    private fun healWideBoundaryBeforeWrite(col: Int) {
        if (col < 0 || col >= chars.size) return
        if (widths[col] == 0) {
            // Overwriting trailing half of a wide glyph: clear its leading cell too
            if (col > 0 && widths[col - 1] == 2) {
                chars[col - 1] = " "
                widths[col - 1] = 1
            }
            chars[col] = " "
            widths[col] = 1
        } else if (widths[col] == 2) {
            // Overwriting leading half of a wide glyph: clear its trailing continuation cell
            if (col + 1 < chars.size && widths[col + 1] == 0) {
                chars[col + 1] = " "
                widths[col + 1] = 1
            }
        }
    }

    fun toPlainText(trimTrailingSpaces: Boolean = true): String {
        val sb = StringBuilder(chars.size)
        for (c in chars.indices) {
            if (widths[c] == 0) continue
            sb.append(chars[c].ifEmpty { " " })
        }
        return if (trimTrailingSpaces) sb.toString().trimEnd(' ') else sb.toString()
    }
}

private enum class ParserState {
    GROUND,
    ESC,
    ESC_CHARSET_G0,
    ESC_CHARSET_G1,
    CSI,
    OSC,
    OSC_ESC,
    STR_IGNORE,
    STR_IGNORE_ESC,
}

private data class SavedCursorState(
    val row: Int = 0,
    val col: Int = 0,
    val fg: Int = TERMINAL_COLOR_DEFAULT,
    val bg: Int = TERMINAL_COLOR_DEFAULT,
    val attr: Int = 0,
    val originMode: Boolean = false,
    val autoWrap: Boolean = true,
    val g0LineDrawing: Boolean = false,
    val g1LineDrawing: Boolean = false,
    val useG1: Boolean = false,
)

/**
 * Pure-Kotlin KMP VT100 / xterm-256color / TrueColor terminal emulator with primary + alternate
 * screen buffers, 5,000-line scrollback, streaming multi-byte UTF-8 decoder, CJK double-width
 * cell tracking, DSR/DA/OSC dark-theme query responses, and full-buffer text search.
 */
internal class TerminalEmulator(
    initialCols: Int = 100,
    initialRows: Int = 28,
    private val maxScrollback: Int = DEFAULT_MAX_SCROLLBACK,
    private val onReplyToPty: ((String) -> Unit)? = null,
    private val onTitleChanged: ((String) -> Unit)? = null,
    private val onOsc52Copy: ((String) -> Unit)? = null,
) {
    var cols: Int = initialCols.coerceIn(10, 500)
        private set
    var rows: Int = initialRows.coerceIn(4, 300)
        private set

    private val primaryScrollback = ArrayDeque<TerminalLine>()
    private var primaryScreen = Array(rows) { TerminalLine(cols) }
    private var alternateScreen = Array(rows) { TerminalLine(cols) }

    var usingAlternateScreen: Boolean = false
        private set

    var cursorRow: Int = 0
        private set
    var cursorCol: Int = 0
        private set
    private var pendingWrap: Boolean = false

    private var scrollTop: Int = 0
    private var scrollBottom: Int = rows - 1

    private var curFg: Int = TERMINAL_COLOR_DEFAULT
    private var curBg: Int = TERMINAL_COLOR_DEFAULT
    private var curAttr: Int = 0
    private var lastPrintedGlyph: String = " "
    private var lastPrintedWidth: Int = 1

    var cursorVisible: Boolean = true
        private set
    var applicationCursorKeys: Boolean = false
        private set
    var bracketedPasteMode: Boolean = false
        private set
    private var originMode: Boolean = false
    private var autoWrap: Boolean = true

    private var g0LineDrawing: Boolean = false
    private var g1LineDrawing: Boolean = false
    private var useG1: Boolean = false

    private var savedPrimaryCursor = SavedCursorState()
    private var savedAltCursor = SavedCursorState()

    var windowTitle: String = ""
        private set
    var currentDirectoryUri: String = ""
        private set

    /** Monotonic counter incremented whenever buffer content or cursor mutates (drives Compose Canvas invalidation). */
    var renderVersion: Long = 0L
        private set

    // Parser state
    private var state: ParserState = ParserState.GROUND
    private var csiPrefix: Char = '\u0000'
    private val csiBuf = StringBuilder()
    private val oscBuf = StringBuilder()

    // Streaming UTF-8 decoder state across arbitrary chunk boundaries
    private var utf8Acc: Int = 0
    private var utf8Needed: Int = 0
    private var utf8MinCp: Int = 0

    val scrollbackSize: Int
        get() = if (usingAlternateScreen) 0 else primaryScrollback.size

    val totalLines: Int
        get() = scrollbackSize + rows

    private val activeScreen: Array<TerminalLine>
        get() = if (usingAlternateScreen) alternateScreen else primaryScreen

    fun lineAtAbsolute(absIndex: Int): TerminalLine? {
        val sbSize = scrollbackSize
        return when {
            absIndex < 0 -> null
            absIndex < sbSize -> primaryScrollback[absIndex]
            absIndex - sbSize < rows -> activeScreen[absIndex - sbSize]
            else -> null
        }
    }

    fun screenLineAt(row: Int): TerminalLine = activeScreen[row.coerceIn(0, rows - 1)]

    @OptIn(ExperimentalEncodingApi::class)
    fun feedBase64(dataBase64: String) {
        if (dataBase64.isEmpty()) return
        val bytes = runCatching { Base64.decode(dataBase64) }.getOrNull() ?: return
        feedBytes(bytes)
    }

    fun feedText(text: String) {
        if (text.isEmpty()) return
        feedBytes(text.encodeToByteArray())
    }

    fun feedBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            decodeUtf8Byte(b)
        }
        renderVersion++
    }

    fun clearScrollbackAndScreen() {
        primaryScrollback.clear()
        for (r in 0 until rows) {
            activeScreen[r].clearRange(0, cols)
            activeScreen[r].softWrapped = false
        }
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
        renderVersion++
    }

    fun resize(newCols: Int, newRows: Int) {
        val targetCols = newCols.coerceIn(10, 500)
        val targetRows = newRows.coerceIn(4, 300)
        if (targetCols == cols && targetRows == rows) return

        for (line in primaryScrollback) {
            line.resize(targetCols)
        }
        for (line in primaryScreen) {
            line.resize(targetCols)
        }
        for (line in alternateScreen) {
            line.resize(targetCols)
        }

        if (targetRows != rows) {
            primaryScreen = resizeScreenRows(primaryScreen, targetCols, targetRows, pushOverflowToScrollback = true)
            alternateScreen = resizeScreenRows(alternateScreen, targetCols, targetRows, pushOverflowToScrollback = false)
        }

        cols = targetCols
        rows = targetRows
        scrollTop = 0
        scrollBottom = rows - 1
        cursorRow = cursorRow.coerceIn(0, rows - 1)
        cursorCol = cursorCol.coerceIn(0, cols - 1)
        pendingWrap = false
        renderVersion++
    }

    private fun resizeScreenRows(
        oldScreen: Array<TerminalLine>,
        targetCols: Int,
        targetRows: Int,
        pushOverflowToScrollback: Boolean,
    ): Array<TerminalLine> {
        if (targetRows > oldScreen.size) {
            val extra = targetRows - oldScreen.size
            // Pull back lines from scrollback if shrinking happened previously and cursor was near bottom
            val pulled = ArrayList<TerminalLine>(extra)
            if (pushOverflowToScrollback && !usingAlternateScreen && primaryScrollback.isNotEmpty()) {
                val pullCount = minOf(extra, primaryScrollback.size)
                repeat(pullCount) {
                    pulled.add(0, primaryScrollback.removeLast())
                }
                cursorRow = (cursorRow + pullCount).coerceAtMost(targetRows - 1)
            }
            return Array(targetRows) { idx ->
                when {
                    idx < pulled.size -> pulled[idx].also { it.resize(targetCols) }
                    idx - pulled.size < oldScreen.size -> oldScreen[idx - pulled.size]
                    else -> TerminalLine(targetCols)
                }
            }
        }
        // Shrinking rows: trim trailing blank lines first; push non-blank top lines to scrollback
        val dropTotal = oldScreen.size - targetRows
        var trailingBlank = 0
        for (r in oldScreen.size - 1 downTo (cursorRow + 1).coerceAtLeast(targetRows)) {
            if (trailingBlank >= dropTotal) break
            if (oldScreen[r].toPlainText().isEmpty()) {
                trailingBlank++
            } else {
                break
            }
        }
        val pushTop = dropTotal - trailingBlank
        if (pushOverflowToScrollback && pushTop > 0) {
            for (r in 0 until pushTop) {
                appendScrollback(oldScreen[r])
            }
            if (!usingAlternateScreen) {
                cursorRow = (cursorRow - pushTop).coerceAtLeast(0)
            }
        }
        return Array(targetRows) { idx -> oldScreen[pushTop + idx] }
    }

    fun search(query: String, ignoreCase: Boolean = true): List<TerminalSearchMatch> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val matches = ArrayList<TerminalSearchMatch>()
        val total = totalLines
        for (absLine in 0 until total) {
            val line = lineAtAbsolute(absLine) ?: continue
            // Build character-offset -> grid-column mapping so wide CJK chars align to exact columns
            val sb = StringBuilder(cols)
            val charIdxToCol = IntArray(cols * 2 + 2)
            var outLen = 0
            for (c in 0 until line.length) {
                if (line.widths[c] == 0) continue
                val g = line.chars[c].ifEmpty { " " }
                for (ch in g) {
                    if (outLen < charIdxToCol.size) {
                        charIdxToCol[outLen] = c
                    }
                    sb.append(ch)
                    outLen++
                }
            }
            if (outLen < charIdxToCol.size) {
                charIdxToCol[outLen] = line.length
            }
            val text = sb.toString().trimEnd(' ')
            if (text.isEmpty()) continue
            var searchFrom = 0
            while (searchFrom < text.length) {
                val found = text.indexOf(needle, startIndex = searchFrom, ignoreCase = ignoreCase)
                if (found < 0) break
                val startCol = charIdxToCol[found.coerceAtMost(outLen)]
                val endCharIdx = (found + needle.length).coerceAtMost(outLen)
                val rawEndCol = if (endCharIdx < outLen) {
                    charIdxToCol[endCharIdx]
                } else {
                    val lastCol = charIdxToCol[(endCharIdx - 1).coerceAtLeast(0)]
                    (lastCol + line.widths[lastCol.coerceIn(0, line.length - 1)].coerceAtLeast(1))
                        .coerceAtMost(line.length)
                }
                matches.add(
                    TerminalSearchMatch(
                        absoluteLine = absLine,
                        startCol = startCol,
                        endColExclusive = rawEndCol.coerceAtLeast(startCol + 1),
                    ),
                )
                searchFrom = found + needle.length.coerceAtLeast(1)
            }
        }
        return matches
    }

    fun extractText(start: TerminalGridCoord, end: TerminalGridCoord): String {
        val (first, second) = if (start <= end) start to end else end to start
        val total = totalLines
        val fromLine = first.absoluteLine.coerceIn(0, (total - 1).coerceAtLeast(0))
        val toLine = second.absoluteLine.coerceIn(fromLine, (total - 1).coerceAtLeast(0))
        if (total <= 0) return ""

        val out = StringBuilder()
        for (abs in fromLine..toLine) {
            val line = lineAtAbsolute(abs) ?: continue
            val cStart = if (abs == fromLine) first.col.coerceIn(0, line.length) else 0
            val cEnd = if (abs == toLine) (second.col + 1).coerceIn(cStart, line.length) else line.length
            val rowSb = StringBuilder()
            for (c in cStart until cEnd) {
                if (line.widths[c] == 0) continue
                rowSb.append(line.chars[c].ifEmpty { " " })
            }
            val rowStr = if (abs < toLine && line.softWrapped && cEnd == line.length) {
                rowSb.toString()
            } else {
                rowSb.toString().trimEnd(' ')
            }
            out.append(rowStr)
            if (abs < toLine && !line.softWrapped) {
                out.append('\n')
            }
        }
        return out.toString()
    }

    fun dumpScreenPlainText(): String {
        val sb = StringBuilder()
        for (r in 0 until rows) {
            if (r > 0) sb.append('\n')
            sb.append(activeScreen[r].toPlainText())
        }
        return sb.toString()
    }

    // -----------------------------------------------------------------------
    // Streaming UTF-8 -> Unicode Codepoint Decoder
    // -----------------------------------------------------------------------

    private fun decodeUtf8Byte(b: Int) {
        if (utf8Needed > 0) {
            if ((b and 0xC0) == 0x80) {
                utf8Acc = (utf8Acc shl 6) or (b and 0x3F)
                utf8Needed--
                if (utf8Needed == 0) {
                    val cp = if (utf8Acc < utf8MinCp || utf8Acc > 0x10FFFF || utf8Acc in 0xD800..0xDFFF) {
                        0xFFFD
                    } else {
                        utf8Acc
                    }
                    processCodePoint(cp)
                }
                return
            } else {
                // Incomplete sequence interrupted by a non-continuation byte
                utf8Needed = 0
                processCodePoint(0xFFFD)
                // Re-process current byte as a fresh starter
            }
        }

        when {
            b < 0x80 -> processCodePoint(b)
            (b and 0xE0) == 0xC0 -> {
                utf8Acc = b and 0x1F
                utf8Needed = 1
                utf8MinCp = 0x80
            }
            (b and 0xF0) == 0xE0 -> {
                utf8Acc = b and 0x0F
                utf8Needed = 2
                utf8MinCp = 0x800
            }
            (b and 0xF8) == 0xF0 -> {
                utf8Acc = b and 0x07
                utf8Needed = 3
                utf8MinCp = 0x10000
            }
            else -> processCodePoint(0xFFFD)
        }
    }

    // -----------------------------------------------------------------------
    // VT100 / xterm State Machine
    // -----------------------------------------------------------------------

    private fun processCodePoint(cp: Int) {
        // C0 controls execute immediately even inside CSI/ESC (except inside OSC/DCS strings)
        if (cp < 0x20 || cp == 0x7F) {
            when (state) {
                ParserState.OSC -> {
                    if (cp == 0x07) {
                        finishOsc()
                        state = ParserState.GROUND
                        return
                    }
                    if (cp == 0x1B) {
                        state = ParserState.OSC_ESC
                        return
                    }
                    if (cp == 0x18 || cp == 0x1A) {
                        state = ParserState.GROUND
                        return
                    }
                    return
                }
                ParserState.OSC_ESC -> {
                    state = ParserState.GROUND
                    if (cp == 0x1B) state = ParserState.ESC
                    return
                }
                ParserState.STR_IGNORE -> {
                    if (cp == 0x1B) state = ParserState.STR_IGNORE_ESC
                    if (cp == 0x07 || cp == 0x18 || cp == 0x1A) state = ParserState.GROUND
                    return
                }
                ParserState.STR_IGNORE_ESC -> {
                    state = ParserState.GROUND
                    if (cp == 0x1B) state = ParserState.ESC
                    return
                }
                else -> {
                    handleC0Control(cp)
                    return
                }
            }
        }

        when (state) {
            ParserState.GROUND -> printGraphicCodePoint(cp)
            ParserState.ESC -> handleEsc(cp)
            ParserState.ESC_CHARSET_G0 -> {
                g0LineDrawing = cp == '0'.code
                state = ParserState.GROUND
            }
            ParserState.ESC_CHARSET_G1 -> {
                g1LineDrawing = cp == '0'.code
                state = ParserState.GROUND
            }
            ParserState.CSI -> handleCsiChar(cp)
            ParserState.OSC -> {
                if (oscBuf.length < MAX_OSC_CHARS) {
                    oscBuf.append(codePointToString(cp))
                }
            }
            ParserState.OSC_ESC -> {
                if (cp == '\\'.code) {
                    finishOsc()
                }
                state = ParserState.GROUND
            }
            ParserState.STR_IGNORE -> Unit
            ParserState.STR_IGNORE_ESC -> {
                state = if (cp == '\\'.code) ParserState.GROUND else ParserState.STR_IGNORE
            }
        }
    }

    private fun handleC0Control(cp: Int) {
        when (cp) {
            0x1B -> {
                state = ParserState.ESC
            }
            0x18, 0x1A -> {
                state = ParserState.GROUND
            }
            0x07 -> Unit // BEL
            0x08 -> {
                // BS
                pendingWrap = false
                if (cursorCol > 0) cursorCol--
            }
            0x09 -> {
                // HT (8-col tab stop)
                pendingWrap = false
                val nextTab = ((cursorCol / 8) + 1) * 8
                cursorCol = nextTab.coerceAtMost(cols - 1)
            }
            0x0A, 0x0B, 0x0C -> {
                // LF / VT / FF
                pendingWrap = false
                lineFeed()
            }
            0x0D -> {
                // CR
                pendingWrap = false
                cursorCol = 0
            }
            0x0E -> useG1 = true
            0x0F -> useG1 = false
        }
    }

    private fun handleEsc(cp: Int) {
        when (cp.toChar()) {
            '[' -> {
                state = ParserState.CSI
                csiPrefix = '\u0000'
                csiBuf.setLength(0)
            }
            ']' -> {
                state = ParserState.OSC
                oscBuf.setLength(0)
            }
            'P', '^', '_' -> {
                state = ParserState.STR_IGNORE
            }
            '(' -> state = ParserState.ESC_CHARSET_G0
            ')' -> state = ParserState.ESC_CHARSET_G1
            '7' -> {
                saveCursor()
                state = ParserState.GROUND
            }
            '8' -> {
                restoreCursor()
                state = ParserState.GROUND
            }
            'D' -> {
                pendingWrap = false
                lineFeed()
                state = ParserState.GROUND
            }
            'E' -> {
                pendingWrap = false
                cursorCol = 0
                lineFeed()
                state = ParserState.GROUND
            }
            'M' -> {
                // RI: reverse index (scroll down if at scrollTop)
                pendingWrap = false
                if (cursorRow == scrollTop) {
                    scrollDownRegion(scrollTop, scrollBottom, 1)
                } else if (cursorRow > 0) {
                    cursorRow--
                }
                state = ParserState.GROUND
            }
            'c' -> {
                fullReset()
                state = ParserState.GROUND
            }
            else -> state = ParserState.GROUND
        }
    }

    private fun handleCsiChar(cp: Int) {
        if (cp in 0x30..0x3F) {
            val ch = cp.toChar()
            if (csiBuf.isEmpty() && csiPrefix == '\u0000' && (ch == '?' || ch == '>' || ch == '<' || ch == '=')) {
                csiPrefix = ch
            } else if (csiBuf.length < MAX_ESCAPE_PARAM_CHARS) {
                csiBuf.append(ch)
            }
            return
        }
        if (cp in 0x20..0x2F) {
            if (csiBuf.length < MAX_ESCAPE_PARAM_CHARS) {
                csiBuf.append(cp.toChar())
            }
            return
        }
        if (cp in 0x40..0x7E) {
            dispatchCsi(cp.toChar(), csiPrefix, csiBuf.toString())
        }
        state = ParserState.GROUND
    }

    private fun dispatchCsi(finalChar: Char, prefix: Char, rawParams: String) {
        // Strip intermediate bytes (0x20..0x2F like space in `CSI Ps SP q` DECSCUSR)
        val cleanParams = rawParams.filter { it in '0'..'9' || it == ';' || it == ':' }
        val hasIntermediate = rawParams.any { it.code in 0x20..0x2F }
        if (hasIntermediate) {
            return
        }

        if (prefix == '?') {
            val params = parseCsiIntParams(cleanParams)
            when (finalChar) {
                'h' -> setDecPrivateModes(params, enabled = true)
                'l' -> setDecPrivateModes(params, enabled = false)
            }
            return
        }
        if (prefix == '>') {
            if (finalChar == 'c') {
                onReplyToPty?.invoke("\u001b[>0;276;0c")
            }
            return
        }
        if (prefix != '\u0000') {
            return
        }

        val params = parseCsiIntParams(cleanParams)
        val p0 = params.getOrElse(0) { 0 }
        val p1 = params.getOrElse(1) { 0 }

        when (finalChar) {
            'A' -> {
                pendingWrap = false
                val minRow = if (cursorRow >= scrollTop) scrollTop else 0
                cursorRow = (cursorRow - p0.coerceAtLeast(1)).coerceAtLeast(minRow)
            }
            'B' -> {
                pendingWrap = false
                val maxRow = if (cursorRow <= scrollBottom) scrollBottom else rows - 1
                cursorRow = (cursorRow + p0.coerceAtLeast(1)).coerceAtMost(maxRow)
            }
            'C' -> {
                pendingWrap = false
                cursorCol = (cursorCol + p0.coerceAtLeast(1)).coerceAtMost(cols - 1)
            }
            'D' -> {
                pendingWrap = false
                cursorCol = (cursorCol - p0.coerceAtLeast(1)).coerceAtLeast(0)
            }
            'E' -> {
                pendingWrap = false
                cursorCol = 0
                cursorRow = (cursorRow + p0.coerceAtLeast(1)).coerceAtMost(rows - 1)
            }
            'F' -> {
                pendingWrap = false
                cursorCol = 0
                cursorRow = (cursorRow - p0.coerceAtLeast(1)).coerceAtLeast(0)
            }
            'G', '`' -> {
                // CHA / HPA (1-based column) — heavily used by Claude Code / Ink TUI
                pendingWrap = false
                cursorCol = (p0.coerceAtLeast(1) - 1).coerceIn(0, cols - 1)
            }
            'd' -> {
                // VPA (1-based row)
                pendingWrap = false
                val base = if (originMode) scrollTop else 0
                val limit = if (originMode) scrollBottom else rows - 1
                cursorRow = (base + p0.coerceAtLeast(1) - 1).coerceIn(base, limit)
            }
            'H', 'f' -> {
                // CUP / HVP (1-based row;col)
                pendingWrap = false
                val base = if (originMode) scrollTop else 0
                val limit = if (originMode) scrollBottom else rows - 1
                val targetR = base + p0.coerceAtLeast(1) - 1
                val targetC = p1.coerceAtLeast(1) - 1
                cursorRow = targetR.coerceIn(base, limit)
                cursorCol = targetC.coerceIn(0, cols - 1)
            }
            'J' -> {
                pendingWrap = false
                eraseInDisplay(p0)
            }
            'K' -> {
                pendingWrap = false
                eraseInLine(p0)
            }
            'L' -> {
                pendingWrap = false
                if (cursorRow in scrollTop..scrollBottom) {
                    scrollDownRegion(cursorRow, scrollBottom, p0.coerceAtLeast(1))
                }
            }
            'M' -> {
                pendingWrap = false
                if (cursorRow in scrollTop..scrollBottom) {
                    scrollUpRegion(cursorRow, scrollBottom, p0.coerceAtLeast(1), saveToScrollback = false)
                }
            }
            '@' -> {
                pendingWrap = false
                activeScreen[cursorRow].insertBlanks(cursorCol, p0.coerceAtLeast(1), effectiveEraseBg())
            }
            'P' -> {
                pendingWrap = false
                activeScreen[cursorRow].deleteCells(cursorCol, p0.coerceAtLeast(1), effectiveEraseBg())
            }
            'X' -> {
                pendingWrap = false
                val count = p0.coerceAtLeast(1)
                activeScreen[cursorRow].clearRange(cursorCol, (cursorCol + count).coerceAtMost(cols), effectiveEraseBg())
            }
            'S' -> {
                scrollUpRegion(scrollTop, scrollBottom, p0.coerceAtLeast(1), saveToScrollback = scrollTop == 0)
            }
            'T' -> {
                scrollDownRegion(scrollTop, scrollBottom, p0.coerceAtLeast(1))
            }
            'b' -> {
                val repeatCount = p0.coerceIn(1, cols * 2)
                repeat(repeatCount) {
                    writeGlyph(lastPrintedGlyph, lastPrintedWidth)
                }
            }
            'r' -> {
                val top = (p0.coerceAtLeast(1) - 1).coerceIn(0, rows - 1)
                val bottom = ((if (p1 <= 0) rows else p1) - 1).coerceIn(0, rows - 1)
                if (top < bottom) {
                    scrollTop = top
                    scrollBottom = bottom
                } else {
                    scrollTop = 0
                    scrollBottom = rows - 1
                }
                cursorRow = if (originMode) scrollTop else 0
                cursorCol = 0
                pendingWrap = false
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            'm' -> applySgr(cleanParams)
            'c' -> {
                if (p0 == 0) {
                    onReplyToPty?.invoke("\u001b[?62;22c")
                }
            }
            'n' -> {
                when (p0) {
                    5 -> onReplyToPty?.invoke("\u001b[0n")
                    6 -> onReplyToPty?.invoke("\u001b[${cursorRow + 1};${cursorCol + 1}R")
                }
            }
        }
    }

    private fun setDecPrivateModes(modes: IntArray, enabled: Boolean) {
        for (mode in modes) {
            when (mode) {
                1 -> applicationCursorKeys = enabled
                6 -> {
                    originMode = enabled
                    cursorRow = if (enabled) scrollTop else 0
                    cursorCol = 0
                    pendingWrap = false
                }
                7 -> autoWrap = enabled
                25 -> cursorVisible = enabled
                47, 1047 -> switchAlternateScreen(enabled, saveRestoreCursor = false, clearAltOnEnter = true)
                1048 -> if (enabled) saveCursor() else restoreCursor()
                1049 -> switchAlternateScreen(enabled, saveRestoreCursor = true, clearAltOnEnter = true)
                2004 -> bracketedPasteMode = enabled
            }
        }
    }

    private fun switchAlternateScreen(enter: Boolean, saveRestoreCursor: Boolean, clearAltOnEnter: Boolean) {
        if (enter && !usingAlternateScreen) {
            if (saveRestoreCursor) saveCursor()
            usingAlternateScreen = true
            if (clearAltOnEnter) {
                for (r in 0 until rows) {
                    alternateScreen[r].clearRange(0, cols)
                    alternateScreen[r].softWrapped = false
                }
            }
            scrollTop = 0
            scrollBottom = rows - 1
            cursorRow = 0
            cursorCol = 0
            pendingWrap = false
        } else if (!enter && usingAlternateScreen) {
            usingAlternateScreen = false
            scrollTop = 0
            scrollBottom = rows - 1
            pendingWrap = false
            if (saveRestoreCursor) restoreCursor()
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun finishOsc() {
        val payload = oscBuf.toString()
        val semi = payload.indexOf(';')
        if (semi <= 0) return
        val code = payload.substring(0, semi).toIntOrNull() ?: return
        val rest = payload.substring(semi + 1)
        when (code) {
            0, 2 -> {
                val clean = rest.trim()
                windowTitle = clean
                onTitleChanged?.invoke(clean)
            }
            7 -> {
                currentDirectoryUri = rest.trim()
            }
            10 -> {
                if (rest.trim() == "?") {
                    // Report Everforest Dark foreground (#d8caac)
                    onReplyToPty?.invoke("\u001b]10;rgb:d8d8/caca/acac\u001b\\")
                }
            }
            11 -> {
                if (rest.trim() == "?") {
                    // Report Everforest Dark terminal well background (#232a2e) so lipgloss/agy detects dark mode immediately
                    onReplyToPty?.invoke("\u001b]11;rgb:2323/2a2a/2e2e\u001b\\")
                }
            }
            52 -> {
                val secondSemi = rest.indexOf(';')
                if (secondSemi >= 0) {
                    val b64 = rest.substring(secondSemi + 1).trim()
                    if (b64.isNotEmpty() && b64 != "?") {
                        val decoded = runCatching { Base64.decode(b64).decodeToString() }.getOrNull()
                        if (!decoded.isNullOrEmpty()) {
                            onOsc52Copy?.invoke(decoded)
                        }
                    }
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // SGR Color & Attribute Decoding
    // -----------------------------------------------------------------------

    private fun applySgr(cleanParams: String) {
        if (cleanParams.isEmpty()) {
            resetSgr()
            return
        }
        val tokens = cleanParams.split(';')
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            // Handle colon-separated subparams such as `38:2::R:G:B`, `38:5:N`, `4:3`
            if (':' in tok) {
                val subs = tok.split(':')
                val head = subs.getOrNull(0)?.toIntOrNull() ?: 0
                when (head) {
                    0 -> resetSgr()
                    4 -> {
                        val style = subs.getOrNull(1)?.toIntOrNull() ?: 1
                        curAttr = if (style == 0) {
                            curAttr and TERMINAL_ATTR_UNDERLINE.inv()
                        } else {
                            curAttr or TERMINAL_ATTR_UNDERLINE
                        }
                    }
                    38, 48 -> {
                        val mode = subs.getOrNull(1)?.toIntOrNull() ?: 0
                        val color = when (mode) {
                            5 -> ansi256ToArgb(subs.getOrNull(2)?.toIntOrNull() ?: 0)
                            2 -> {
                                val offset = if (subs.size >= 6) 3 else 2
                                val r = subs.getOrNull(offset)?.toIntOrNull() ?: 0
                                val g = subs.getOrNull(offset + 1)?.toIntOrNull() ?: 0
                                val b = subs.getOrNull(offset + 2)?.toIntOrNull() ?: 0
                                packRgb(r, g, b)
                            }
                            else -> null
                        }
                        if (color != null) {
                            if (head == 38) curFg = color else curBg = color
                        }
                    }
                }
                i++
                continue
            }

            val code = tok.toIntOrNull() ?: 0
            when (code) {
                0 -> resetSgr()
                1 -> curAttr = (curAttr or TERMINAL_ATTR_BOLD) and TERMINAL_ATTR_DIM.inv()
                2 -> curAttr = (curAttr or TERMINAL_ATTR_DIM) and TERMINAL_ATTR_BOLD.inv()
                3 -> curAttr = curAttr or TERMINAL_ATTR_ITALIC
                4 -> curAttr = curAttr or TERMINAL_ATTR_UNDERLINE
                7 -> curAttr = curAttr or TERMINAL_ATTR_INVERSE
                9 -> curAttr = curAttr or TERMINAL_ATTR_STRIKETHROUGH
                21, 22 -> curAttr = curAttr and (TERMINAL_ATTR_BOLD or TERMINAL_ATTR_DIM).inv()
                23 -> curAttr = curAttr and TERMINAL_ATTR_ITALIC.inv()
                24 -> curAttr = curAttr and TERMINAL_ATTR_UNDERLINE.inv()
                27 -> curAttr = curAttr and TERMINAL_ATTR_INVERSE.inv()
                29 -> curAttr = curAttr and TERMINAL_ATTR_STRIKETHROUGH.inv()
                in 30..37 -> curFg = EVERFOREST_ANSI_16[code - 30]
                39 -> curFg = TERMINAL_COLOR_DEFAULT
                in 40..47 -> curBg = EVERFOREST_ANSI_16[code - 40]
                49 -> curBg = TERMINAL_COLOR_DEFAULT
                in 90..97 -> curFg = EVERFOREST_ANSI_16[code - 90 + 8]
                in 100..107 -> curBg = EVERFOREST_ANSI_16[code - 100 + 8]
                38, 48 -> {
                    val mode = tokens.getOrNull(i + 1)?.toIntOrNull() ?: 0
                    if (mode == 5) {
                        val idx = tokens.getOrNull(i + 2)?.toIntOrNull() ?: 0
                        val color = ansi256ToArgb(idx)
                        if (code == 38) curFg = color else curBg = color
                        i += 2
                    } else if (mode == 2) {
                        val r = tokens.getOrNull(i + 2)?.toIntOrNull() ?: 0
                        val g = tokens.getOrNull(i + 3)?.toIntOrNull() ?: 0
                        val b = tokens.getOrNull(i + 4)?.toIntOrNull() ?: 0
                        val color = packRgb(r, g, b)
                        if (code == 38) curFg = color else curBg = color
                        i += 4
                    }
                }
            }
            i++
        }
    }

    private fun resetSgr() {
        curFg = TERMINAL_COLOR_DEFAULT
        curBg = TERMINAL_COLOR_DEFAULT
        curAttr = 0
    }

    private fun effectiveEraseBg(): Int = curBg

    // -----------------------------------------------------------------------
    // Printing & Scrolling Operations
    // -----------------------------------------------------------------------

    private fun printGraphicCodePoint(rawCp: Int) {
        val activeLineDrawing = if (useG1) g1LineDrawing else g0LineDrawing
        val cp = if (activeLineDrawing) mapDecSpecialGraphics(rawCp) else rawCp
        val width = codePointDisplayWidth(cp)
        if (width == 0) return

        val glyph = codePointToString(cp)
        lastPrintedGlyph = glyph
        lastPrintedWidth = width
        writeGlyph(glyph, width)
    }

    private fun writeGlyph(glyph: String, width: Int) {
        if (pendingWrap) {
            if (autoWrap) {
                activeScreen[cursorRow].softWrapped = true
                cursorCol = 0
                lineFeed()
            }
            pendingWrap = false
        }

        if (width == 2 && cursorCol == cols - 1) {
            // Wide char doesn't fit in final column: pad final column with space and wrap first
            activeScreen[cursorRow].writeCell(cursorCol, " ", 1, curFg, curBg, curAttr)
            if (autoWrap) {
                activeScreen[cursorRow].softWrapped = true
                cursorCol = 0
                lineFeed()
            } else {
                return
            }
        }

        activeScreen[cursorRow].writeCell(cursorCol, glyph, width, curFg, curBg, curAttr)
        val nextCol = cursorCol + width
        if (nextCol >= cols) {
            cursorCol = cols - 1
            pendingWrap = autoWrap
        } else {
            cursorCol = nextCol
        }
    }

    private fun lineFeed() {
        if (cursorRow == scrollBottom) {
            scrollUpRegion(scrollTop, scrollBottom, 1, saveToScrollback = scrollTop == 0)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    private fun scrollUpRegion(top: Int, bottom: Int, count: Int, saveToScrollback: Boolean) {
        if (top < 0 || bottom >= rows || top > bottom || count <= 0) return
        val screen = activeScreen
        val lines = count.coerceAtMost(bottom - top + 1)
        if (saveToScrollback && !usingAlternateScreen) {
            for (i in 0 until lines) {
                appendScrollback(screen[top + i])
            }
        }
        for (r in top..(bottom - lines)) {
            screen[r] = screen[r + lines]
        }
        val bg = effectiveEraseBg()
        for (r in (bottom - lines + 1)..bottom) {
            val fresh = TerminalLine(cols)
            if (bg != TERMINAL_COLOR_DEFAULT) {
                fresh.clearRange(0, cols, bg)
            }
            screen[r] = fresh
        }
    }

    private fun scrollDownRegion(top: Int, bottom: Int, count: Int) {
        if (top < 0 || bottom >= rows || top > bottom || count <= 0) return
        val screen = activeScreen
        val lines = count.coerceAtMost(bottom - top + 1)
        for (r in bottom downTo (top + lines)) {
            screen[r] = screen[r - lines]
        }
        val bg = effectiveEraseBg()
        for (r in top until (top + lines)) {
            val fresh = TerminalLine(cols)
            if (bg != TERMINAL_COLOR_DEFAULT) {
                fresh.clearRange(0, cols, bg)
            }
            screen[r] = fresh
        }
    }

    private fun appendScrollback(line: TerminalLine) {
        if (maxScrollback <= 0) return
        while (primaryScrollback.size >= maxScrollback) {
            primaryScrollback.removeFirst()
        }
        primaryScrollback.addLast(line)
    }

    private fun eraseInDisplay(mode: Int) {
        val bg = effectiveEraseBg()
        val screen = activeScreen
        when (mode) {
            0 -> {
                screen[cursorRow].clearRange(cursorCol, cols, bg)
                screen[cursorRow].softWrapped = false
                for (r in (cursorRow + 1) until rows) {
                    screen[r].clearRange(0, cols, bg)
                    screen[r].softWrapped = false
                }
            }
            1 -> {
                for (r in 0 until cursorRow) {
                    screen[r].clearRange(0, cols, bg)
                    screen[r].softWrapped = false
                }
                screen[cursorRow].clearRange(0, (cursorCol + 1).coerceAtMost(cols), bg)
            }
            2 -> {
                for (r in 0 until rows) {
                    screen[r].clearRange(0, cols, bg)
                    screen[r].softWrapped = false
                }
            }
            3 -> {
                if (!usingAlternateScreen) {
                    primaryScrollback.clear()
                }
            }
        }
    }

    private fun eraseInLine(mode: Int) {
        val bg = effectiveEraseBg()
        val line = activeScreen[cursorRow]
        when (mode) {
            0 -> {
                line.clearRange(cursorCol, cols, bg)
                line.softWrapped = false
            }
            1 -> line.clearRange(0, (cursorCol + 1).coerceAtMost(cols), bg)
            2 -> {
                line.clearRange(0, cols, bg)
                line.softWrapped = false
            }
        }
    }

    private fun saveCursor() {
        val snap = SavedCursorState(
            row = cursorRow,
            col = cursorCol,
            fg = curFg,
            bg = curBg,
            attr = curAttr,
            originMode = originMode,
            autoWrap = autoWrap,
            g0LineDrawing = g0LineDrawing,
            g1LineDrawing = g1LineDrawing,
            useG1 = useG1,
        )
        if (usingAlternateScreen) savedAltCursor = snap else savedPrimaryCursor = snap
    }

    private fun restoreCursor() {
        val snap = if (usingAlternateScreen) savedAltCursor else savedPrimaryCursor
        cursorRow = snap.row.coerceIn(0, rows - 1)
        cursorCol = snap.col.coerceIn(0, cols - 1)
        curFg = snap.fg
        curBg = snap.bg
        curAttr = snap.attr
        originMode = snap.originMode
        autoWrap = snap.autoWrap
        g0LineDrawing = snap.g0LineDrawing
        g1LineDrawing = snap.g1LineDrawing
        useG1 = snap.useG1
        pendingWrap = false
    }

    private fun fullReset() {
        usingAlternateScreen = false
        for (r in 0 until rows) {
            primaryScreen[r] = TerminalLine(cols)
            alternateScreen[r] = TerminalLine(cols)
        }
        primaryScrollback.clear()
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
        scrollTop = 0
        scrollBottom = rows - 1
        resetSgr()
        cursorVisible = true
        applicationCursorKeys = false
        bracketedPasteMode = false
        originMode = false
        autoWrap = true
        g0LineDrawing = false
        g1LineDrawing = false
        useG1 = false
    }
}

private fun parseCsiIntParams(clean: String): IntArray {
    if (clean.isEmpty()) return intArrayOf(0)
    val parts = clean.split(';')
    return IntArray(parts.size) { idx ->
        parts[idx].substringBefore(':').toIntOrNull() ?: 0
    }
}

private fun codePointToString(cp: Int): String {
    if (cp <= 0xFFFF) return cp.toChar().toString()
    val offset = cp - 0x10000
    val high = (0xD800 + (offset ushr 10)).toChar()
    val low = (0xDC00 + (offset and 0x3FF)).toChar()
    return charArrayOf(high, low).concatToString()
}

private fun mapDecSpecialGraphics(cp: Int): Int = when (cp.toChar()) {
    'j' -> 0x2518 // ┘
    'k' -> 0x2510 // ┐
    'l' -> 0x250C // ┌
    'm' -> 0x2514 // └
    'n' -> 0x253C // ┼
    'q' -> 0x2500 // ─
    't' -> 0x251C // ├
    'u' -> 0x2524 // ┤
    'v' -> 0x2534 // ┴
    'w' -> 0x252C // ┬
    'x' -> 0x2502 // │
    'a' -> 0x2592 // ▒
    '`' -> 0x25C6 // ◆
    else -> cp
}

internal fun codePointDisplayWidth(cp: Int): Int {
    if (cp < 0x20 || cp in 0x7F..0x9F) return 0
    if (
        cp in 0x0300..0x036F ||
        cp in 0x1AB0..0x1AFF ||
        cp in 0x1DC0..0x1DFF ||
        cp in 0x200B..0x200F ||
        cp in 0x20D0..0x20FF ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xFE20..0xFE2F ||
        cp == 0xFEFF
    ) {
        return 0
    }
    if (
        cp in 0x1100..0x115F ||
        cp == 0x2329 || cp == 0x232A ||
        cp in 0x2E80..0x303E ||
        cp in 0x3041..0x33FF ||
        cp in 0x3400..0x4DBF ||
        cp in 0x4E00..0xA4CF ||
        cp in 0xA960..0xA97C ||
        cp in 0xAC00..0xD7A3 ||
        cp in 0xF900..0xFAFF ||
        cp in 0xFE10..0xFE19 ||
        cp in 0xFE30..0xFE6F ||
        cp in 0xFF01..0xFF60 ||
        cp in 0xFFE0..0xFFE6 ||
        cp in 0x1F300..0x1FAFF ||
        cp in 0x20000..0x3FFFD
    ) {
        return 2
    }
    return 1
}
