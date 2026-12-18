package dev.lework.ui

import dev.lework.platform.copyRichTableToClipboard
import dev.lework.platform.copyTextToClipboard

internal const val INLINE_CODE_THIN_SPACE: Char = '\u2009'

/**
 * Removes visual-only thin spaces (`U+2009`) inserted around inline code spans so copied
 * commands, identifiers, and spreadsheet cells remain clean plain text.
 */
internal fun cleanInlineCopyText(raw: String): String =
    if (raw.indexOf(INLINE_CODE_THIN_SPACE) >= 0) {
        raw.replace(INLINE_CODE_THIN_SPACE.toString(), "")
    } else {
        raw
    }

/**
 * Strips inline Markdown syntax (bold, italic, code ticks, links, inline math) into clean
 * human-readable text suitable for spreadsheet cells (TSV / CSV / HTML) and plain copy.
 */
internal fun stripInlineMarkdownToPlainText(raw: String): String {
    if (raw.isEmpty()) return ""
    return cleanInlineCopyText(parseEverforestInline(raw).text)
}

internal enum class MarkdownTableCopyFormat(
    val menuLabel: String,
    val toastLabel: String,
) {
    UNIVERSAL(
        menuLabel = "通用表格（Excel / 飞书）",
        toastLabel = "已复制表格（Excel / 飞书通用）",
    ),
    MARKDOWN(
        menuLabel = "Markdown 表格",
        toastLabel = "已复制 Markdown 表格",
    ),
    CSV(
        menuLabel = "CSV 逗号分隔",
        toastLabel = "已复制 CSV 表格",
    ),
}

internal fun copyMarkdownTable(
    table: MdBlock.Table,
    format: MarkdownTableCopyFormat = MarkdownTableCopyFormat.UNIVERSAL,
): Boolean = when (format) {
    MarkdownTableCopyFormat.UNIVERSAL -> copyRichTableToClipboard(
        plainTsv = formatMarkdownTableAsTsv(table),
        htmlTable = formatMarkdownTableAsHtml(table),
    )
    MarkdownTableCopyFormat.MARKDOWN -> copyTextToClipboard(formatMarkdownTableAsMarkdown(table))
    MarkdownTableCopyFormat.CSV -> copyTextToClipboard(formatMarkdownTableAsCsv(table))
}

internal fun normalizedTableColumnCount(table: MdBlock.Table): Int =
    maxOf(
        table.headers.size,
        table.rows.maxOfOrNull { it.size } ?: 0,
    ).coerceAtLeast(1)

/**
 * Formats a Markdown table into universal Tab-Separated Values (TSV).
 * Excel, Google Sheets, Apple Numbers, Feishu Sheets, and Notion all parse TSV directly
 * into cells & rows on paste, and cells containing tabs, newlines, or quotes are safely
 * RFC-quoted so multi-line `<br>` cells never break column alignment.
 */
internal fun formatMarkdownTableAsTsv(table: MdBlock.Table): String {
    val colCount = normalizedTableColumnCount(table)
    val lines = ArrayList<String>(1 + table.rows.size)
    lines.add(formatRowAsTsv(table.headers, colCount))
    for (row in table.rows) {
        lines.add(formatRowAsTsv(row, colCount))
    }
    return lines.joinToString("\n")
}

internal fun formatTableRowAsTsv(cells: List<String>, colCount: Int = cells.size): String =
    formatRowAsTsv(cells, colCount.coerceAtLeast(cells.size))

private fun formatRowAsTsv(cells: List<String>, colCount: Int): String =
    (0 until colCount).joinToString("\t") { c ->
        val plain = stripInlineMarkdownToPlainText(cells.getOrElse(c) { "" })
        escapeSpreadsheetCell(plain, delimiter = '\t')
    }

/**
 * Formats a Markdown table as RFC 4180 CSV.
 */
internal fun formatMarkdownTableAsCsv(table: MdBlock.Table): String {
    val colCount = normalizedTableColumnCount(table)
    val lines = ArrayList<String>(1 + table.rows.size)
    lines.add(formatRowAsCsv(table.headers, colCount))
    for (row in table.rows) {
        lines.add(formatRowAsCsv(row, colCount))
    }
    return lines.joinToString("\n")
}

private fun formatRowAsCsv(cells: List<String>, colCount: Int): String =
    (0 until colCount).joinToString(",") { c ->
        val plain = stripInlineMarkdownToPlainText(cells.getOrElse(c) { "" })
        escapeSpreadsheetCell(plain, delimiter = ',')
    }

private fun escapeSpreadsheetCell(value: String, delimiter: Char): String {
    val normalized = value.replace("\r\n", "\n").replace('\r', '\n')
    val needsQuotes = normalized.indexOf(delimiter) >= 0 ||
        normalized.indexOf('\n') >= 0 ||
        normalized.indexOf('"') >= 0
    if (!needsQuotes) return normalized
    return buildString(normalized.length + 4) {
        append('"')
        for (ch in normalized) {
            if (ch == '"') append("\"\"") else append(ch)
        }
        append('"')
    }
}

/**
 * Formats a Markdown table into clean GFM pipe-table syntax, preserving column alignment
 * and escaping raw `|` characters & line breaks cleanly.
 */
internal fun formatMarkdownTableAsMarkdown(table: MdBlock.Table): String {
    val colCount = normalizedTableColumnCount(table)
    fun formatCell(raw: String): String =
        raw.replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\n", "<br>")
            .replace("|", "\\|")
            .trim()

    fun formatRow(cells: List<String>): String =
        (0 until colCount).joinToString(separator = " | ", prefix = "| ", postfix = " |") { c ->
            formatCell(cells.getOrElse(c) { "" })
        }

    val separatorRow = (0 until colCount).joinToString(separator = " | ", prefix = "| ", postfix = " |") { c ->
        when (table.alignments.getOrElse(c) { MdTableAlign.START }) {
            MdTableAlign.START -> "---"
            MdTableAlign.CENTER -> ":---:"
            MdTableAlign.END -> "---:"
        }
    }

    return buildString {
        append(formatRow(table.headers))
        append('\n')
        append(separatorRow)
        for (row in table.rows) {
            append('\n')
            append(formatRow(row))
        }
    }
}

/**
 * Formats a Markdown table as clean semantic HTML (`<table><thead>...<tbody>...</table>`)
 * so rich-text destinations (Feishu Docs, Notion, Excel, Google Sheets, Word, Apple Notes)
 * paste a native structured table with preserved headers, alignment, and `<br>` line breaks.
 */
internal fun formatMarkdownTableAsHtml(table: MdBlock.Table): String {
    val colCount = normalizedTableColumnCount(table)
    fun alignAttr(colIdx: Int): String = when (table.alignments.getOrElse(colIdx) { MdTableAlign.START }) {
        MdTableAlign.START -> ""
        MdTableAlign.CENTER -> " style=\"text-align:center\""
        MdTableAlign.END -> " style=\"text-align:right\""
    }

    fun escapeHtmlCell(raw: String): String {
        val plain = stripInlineMarkdownToPlainText(raw)
        return buildString(plain.length + 16) {
            for (ch in plain) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\n' -> append("<br>")
                    '\r' -> Unit
                    else -> append(ch)
                }
            }
        }
    }

    return buildString {
        append("<table><thead><tr>")
        for (c in 0 until colCount) {
            append("<th")
            append(alignAttr(c))
            append('>')
            append(escapeHtmlCell(table.headers.getOrElse(c) { "" }))
            append("</th>")
        }
        append("</tr></thead><tbody>")
        for (row in table.rows) {
            append("<tr>")
            for (c in 0 until colCount) {
                append("<td")
                append(alignAttr(c))
                append('>')
                append(escapeHtmlCell(row.getOrElse(c) { "" }))
                append("</td>")
            }
            append("</tr>")
        }
        append("</tbody></table>")
    }
}

/**
 * Formats a single parsed [MdBlock] back into clean Markdown syntax (used by block context
 * menus and cross-message structured conversation copy).
 */
internal fun formatMarkdownBlockAsMarkdown(block: MdBlock): String = when (block) {
    is MdBlock.Heading -> "${"#".repeat(block.level.coerceIn(1, 6))} ${block.text}"
    is MdBlock.Paragraph -> block.text
    is MdBlock.CodeFence -> buildString {
        val fence = chooseCodeFenceDelimiter(block.code, block.lang)
        append(fence)
        append(block.lang)
        append('\n')
        append(block.code)
        append('\n')
        append(fence)
    }
    is MdBlock.MathBlock -> "$$\n${block.latex}\n$$"
    is MdBlock.Quote -> buildString {
        if (block.alertKind != null) {
            append("> [!")
            append(block.alertKind)
            append(']')
            if (block.lines.isNotEmpty()) append('\n')
        }
        block.lines.forEachIndexed { idx, line ->
            if (idx > 0) append('\n')
            append("> ")
            append(line)
        }
    }
    is MdBlock.ListGroup -> block.items.joinToString("\n") { item ->
        val indentStr = "  ".repeat(item.indent.coerceIn(0, 4))
        val marker = when {
            item.taskChecked == true -> "- [x] "
            item.taskChecked == false -> "- [ ] "
            item.orderedNumber != null -> "${item.orderedNumber}. "
            else -> "- "
        }
        val lines = item.text.split('\n')
        buildString {
            append(indentStr)
            append(marker)
            append(lines.firstOrNull().orEmpty())
            for (extraIdx in 1 until lines.size) {
                append('\n')
                append(indentStr)
                append("  ")
                append(lines[extraIdx])
            }
        }
    }
    is MdBlock.Table -> formatMarkdownTableAsMarkdown(block)
    MdBlock.ThematicBreak -> "---"
}

/**
 * Formats a [MdBlock.Quote] into clean readable plain text (preserving alert kind if present).
 */
internal fun formatQuoteAsPlainText(quote: MdBlock.Quote): String = buildString {
    if (quote.alertKind != null) {
        append(quote.alertKind)
        if (quote.lines.isNotEmpty()) append('\n')
    }
    append(quote.lines.joinToString("\n") { stripInlineMarkdownToPlainText(it) })
}

private fun chooseCodeFenceDelimiter(code: String, lang: String): String {
    val marker = if (lang.contains('`')) '~' else '`'
    var maxRun = 0
    var curRun = 0
    for (ch in code) {
        if (ch == marker) {
            curRun++
            if (curRun > maxRun) maxRun = curRun
        } else {
            curRun = 0
        }
    }
    return marker.toString().repeat(maxOf(3, maxRun + 1))
}
