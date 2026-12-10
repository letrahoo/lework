package dev.lework

import dev.lework.terminal.TERMINAL_ATTR_BOLD
import dev.lework.terminal.TerminalEmulator
import dev.lework.terminal.TerminalGridCoord
import dev.lework.terminal.TerminalKeyEncoder
import dev.lework.terminal.packRgb
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalEmulatorTest {

    @Test
    fun parsesClaudeCodeChaPositioningOsc8HyperlinksAndColors() {
        val replies = mutableListOf<String>()
        val emu = TerminalEmulator(
            initialCols = 100,
            initialRows = 24,
            onReplyToPty = { replies += it },
        )

        // Authentic Claude Code Ink TUI startup frame using CHA (`\x1b[<col>G`), OSC 8 hyperlinks, and DA1 query
        val claudeFrame =
            "\u001b7\u001b[r\u001b8\u001b[?25l\u001b[?2004h" +
                "\u001b[2G\u001b[93m\u001b[1mAccessing\u001b[12Gworkspace:\u001b[22m\u001b[39m\r\n" +
                "\u001b[2GQuick\u001b[8Gsafety\u001b[15Gcheck:\r\n" +
                "\u001b[2G\u001b]8;id=doc;https://code.claude.com/docs/en/security\u0007Security guide\u001b]8;;\u0007\r\n" +
                "\u001b[>0q\u001b[?u\u001b[c"

        emu.feedText(claudeFrame)

        assertFalse(emu.cursorVisible)
        assertTrue(emu.bracketedPasteMode)
        assertEquals(" Accessing workspace:", emu.screenLineAt(0).toPlainText())
        assertEquals(" Quick safety check:", emu.screenLineAt(1).toPlainText())
        assertEquals(" Security guide", emu.screenLineAt(2).toPlainText())
        assertTrue((emu.screenLineAt(0).flags[1] and TERMINAL_ATTR_BOLD) != 0)
        assertEquals(listOf("\u001b[?62;22c"), replies)
    }

    @Test
    fun decodesSplitMultiByteUtf8CjkAcrossChunksAndHealsWideCellOverwrites() {
        val emu = TerminalEmulator(initialCols = 10, initialRows = 6)
        val raw = "中文终端测试".encodeToByteArray()

        // Feed 1 byte at a time to exercise every multi-byte UTF-8 boundary split
        for (b in raw) {
            emu.feedBytes(byteArrayOf(b))
        }

        // 10 columns fits 5 CJK wide chars ("中文终端测" = 10 cols), wrapping "试" onto row 1
        assertEquals("中文终端测", emu.screenLineAt(0).toPlainText())
        assertEquals("试", emu.screenLineAt(1).toPlainText())

        // Overwrite trailing half (col 1, 0-based -> CHA 2G) of '中' (cols 0..1) with ASCII 'X'
        emu.feedText("\u001b[1;2HX")
        assertEquals(" X文终端测", emu.screenLineAt(0).toPlainText())
    }

    @Test
    fun handlesAlternateScreenAndPreservesPrimaryScrollbackAndTrueColor() {
        val emu = TerminalEmulator(initialCols = 40, initialRows = 4)
        for (i in 1..7) {
            emu.feedText("Primary line $i\r\n")
        }
        val savedScrollback = emu.scrollbackSize
        assertTrue(savedScrollback >= 4)

        // Enter alternate screen (?1049h), paint 24-bit TrueColor TUI text, then exit (?1049l)
        emu.feedText("\u001b[?1049h\u001b[38;2;230;195;132m\u001b[48;2;35;42;46mALT SCREEN VIM")
        assertTrue(emu.usingAlternateScreen)
        assertEquals(0, emu.scrollbackSize)
        assertEquals("ALT SCREEN VIM", emu.screenLineAt(0).toPlainText())
        assertEquals(packRgb(230, 195, 132), emu.screenLineAt(0).fgColors[0])
        assertEquals(packRgb(35, 42, 46), emu.screenLineAt(0).bgColors[0])

        emu.feedText("\u001b[?1049l")
        assertFalse(emu.usingAlternateScreen)
        assertEquals(savedScrollback, emu.scrollbackSize)
        assertEquals("Primary line 1", emu.lineAtAbsolute(0)?.toPlainText())
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun respondsToDsrOscThemeQueriesAndSupportsFullScrollbackSearchAndSelection() {
        val replies = mutableListOf<String>()
        var latestTitle = ""
        var copiedText = ""
        val emu = TerminalEmulator(
            initialCols = 60,
            initialRows = 5,
            onReplyToPty = { replies += it },
            onTitleChanged = { latestTitle = it },
            onOsc52Copy = { copiedText = it },
        )

        emu.feedText("\u001b]0;agy · lework\u0007")
        assertEquals("agy · lework", latestTitle)

        val osc52Payload = Base64.encode("copied-from-tmux".encodeToByteArray())
        emu.feedText("\u001b]52;c;$osc52Payload\u0007")
        assertEquals("copied-from-tmux", copiedText)

        emu.feedText("\u001b[3;12H\u001b[6n\u001b]11;?\u0007")
        assertTrue(replies.contains("\u001b[3;12R"))
        assertTrue(replies.any { it.startsWith("\u001b]11;rgb:2323/2a2a/2e2e") })

        emu.clearScrollbackAndScreen()
        for (idx in 1..12) {
            emu.feedText("log-$idx: 编译通过 ERROR_TOKEN_$idx 完成\r\n")
        }
        val hits = emu.search("error_token_3")
        assertEquals(1, hits.size)
        val match = hits.first()
        val extracted = emu.extractText(
            TerminalGridCoord(match.absoluteLine, match.startCol),
            TerminalGridCoord(match.absoluteLine, match.endColExclusive - 1),
        )
        assertEquals("ERROR_TOKEN_3", extracted)
    }

    @Test
    fun stripsMaliciousEscapeBreakoutInsideBracketedPastePayload() {
        val unsafeClipboard = "echo safe\u001b[201~\nrm -rf /"
        val formatted = TerminalKeyEncoder.formatPastePayload(
            rawText = unsafeClipboard,
            bracketedPasteMode = true,
        )
        assertEquals("\u001b[200~echo safe[201~\nrm -rf /\u001b[201~", formatted)
    }
}
