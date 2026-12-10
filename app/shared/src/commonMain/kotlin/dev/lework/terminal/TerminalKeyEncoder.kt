package dev.lework.terminal

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.utf16CodePoint

internal object TerminalKeyEncoder {
    /**
     * Encodes non-printable, navigation, and modifier key combinations into standard xterm
     * sequences. Returns `null` for ordinary printable keystrokes (which are delivered through
     * the IME-aware text input channel so macOS Pinyin/CJK composition works natively).
     */
    fun encodeSpecialKey(
        event: KeyEvent,
        applicationCursorKeys: Boolean,
    ): String? {
        if (event.isMetaPressed) return null

        val shift = event.isShiftPressed
        val alt = event.isAltPressed
        val ctrl = event.isCtrlPressed

        // 1. Ctrl + key combinations (Ctrl+A..Z -> 0x01..0x1A, Ctrl+[ / \ / ] / _ / Space)
        if (ctrl && !alt) {
            val ctrlSeq = encodeCtrlCombination(event)
            if (ctrlSeq != null) return ctrlSeq
        }

        // 2. Navigation, function & control keys
        val modCode = xtermModifierParam(shift = shift, alt = alt, ctrl = ctrl)
        return when (event.key) {
            Key.Enter, Key.NumPadEnter -> if (alt) "\u001b\r" else "\r"
            Key.Backspace -> if (alt) "\u001b\u007f" else "\u007f"
            Key.Tab -> if (shift) "\u001b[Z" else "\t"
            Key.Escape -> "\u001b"
            Key.Delete -> if (modCode > 1) "\u001b[3;${modCode}~" else "\u001b[3~"
            Key.Insert -> if (modCode > 1) "\u001b[2;${modCode}~" else "\u001b[2~"
            Key.PageUp -> if (modCode > 1) "\u001b[5;${modCode}~" else "\u001b[5~"
            Key.PageDown -> if (modCode > 1) "\u001b[6;${modCode}~" else "\u001b[6~"
            Key.MoveHome -> encodeCursorOrHomeEnd('H', modCode, applicationCursorKeys)
            Key.MoveEnd -> encodeCursorOrHomeEnd('F', modCode, applicationCursorKeys)
            Key.DirectionUp -> encodeCursorOrHomeEnd('A', modCode, applicationCursorKeys)
            Key.DirectionDown -> encodeCursorOrHomeEnd('B', modCode, applicationCursorKeys)
            Key.DirectionRight -> {
                if (alt && !shift && !ctrl) "\u001bf" else encodeCursorOrHomeEnd('C', modCode, applicationCursorKeys)
            }
            Key.DirectionLeft -> {
                if (alt && !shift && !ctrl) "\u001bb" else encodeCursorOrHomeEnd('D', modCode, applicationCursorKeys)
            }
            Key.F1 -> encodeSs3OrCsiFunction('P', modCode)
            Key.F2 -> encodeSs3OrCsiFunction('Q', modCode)
            Key.F3 -> encodeSs3OrCsiFunction('R', modCode)
            Key.F4 -> encodeSs3OrCsiFunction('S', modCode)
            Key.F5 -> encodeTildeFunction(15, modCode)
            Key.F6 -> encodeTildeFunction(17, modCode)
            Key.F7 -> encodeTildeFunction(18, modCode)
            Key.F8 -> encodeTildeFunction(19, modCode)
            Key.F9 -> encodeTildeFunction(20, modCode)
            Key.F10 -> encodeTildeFunction(21, modCode)
            Key.F11 -> encodeTildeFunction(23, modCode)
            Key.F12 -> encodeTildeFunction(24, modCode)
            else -> {
                // Alt + ASCII printable char (readline / tmux meta key, e.g. Alt+. or Alt+D)
                val cp = event.utf16CodePoint
                if (alt && !ctrl && cp in 0x20..0x7E) {
                    "\u001b${cp.toChar()}"
                } else {
                    null
                }
            }
        }
    }

    fun formatPastePayload(rawText: String, bracketedPasteMode: Boolean): String {
        if (rawText.isEmpty()) return ""
        return if (bracketedPasteMode) {
            // Strip ESC bytes from pasted text so untrusted clipboard text can never inject `\x1b[201~`
            val safe = rawText.replace("\r\n", "\n").replace("\u001b", "")
            "\u001b[200~$safe\u001b[201~"
        } else {
            rawText.replace("\r\n", "\r").replace('\n', '\r')
        }
    }

    private fun encodeCtrlCombination(event: KeyEvent): String? {
        val letterIndex = when (event.key) {
            Key.A -> 1
            Key.B -> 2
            Key.C -> 3
            Key.D -> 4
            Key.E -> 5
            Key.F -> 6
            Key.G -> 7
            Key.H -> 8
            Key.I -> 9
            Key.J -> 10
            Key.K -> 11
            Key.L -> 12
            Key.M -> 13
            Key.N -> 14
            Key.O -> 15
            Key.P -> 16
            Key.Q -> 17
            Key.R -> 18
            Key.S -> 19
            Key.T -> 20
            Key.U -> 21
            Key.V -> 22
            Key.W -> 23
            Key.X -> 24
            Key.Y -> 25
            Key.Z -> 26
            else -> -1
        }
        if (letterIndex in 1..26) {
            return letterIndex.toChar().toString()
        }
        return when (event.key) {
            Key.Spacebar -> "\u0000"
            Key.LeftBracket -> "\u001b"
            Key.Backslash -> "\u001c"
            Key.RightBracket -> "\u001d"
            Key.Minus -> if (event.isShiftPressed) "\u001f" else null
            Key.Slash -> "\u001f"
            else -> null
        }
    }

    private fun xtermModifierParam(shift: Boolean, alt: Boolean, ctrl: Boolean): Int {
        var mod = 1
        if (shift) mod += 1
        if (alt) mod += 2
        if (ctrl) mod += 4
        return mod
    }

    private fun encodeCursorOrHomeEnd(letter: Char, modCode: Int, appCursor: Boolean): String =
        if (modCode > 1) {
            "\u001b[1;${modCode}$letter"
        } else if (appCursor) {
            "\u001bO$letter"
        } else {
            "\u001b[$letter"
        }

    private fun encodeSs3OrCsiFunction(letter: Char, modCode: Int): String =
        if (modCode > 1) "\u001b[1;${modCode}$letter" else "\u001bO$letter"

    private fun encodeTildeFunction(code: Int, modCode: Int): String =
        if (modCode > 1) "\u001b[$code;${modCode}~" else "\u001b[${code}~"
}
