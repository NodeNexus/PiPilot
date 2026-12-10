package ai.pipilot.feature.terminal

/** One character cell. Colours are ANSI indexes (0–255) or -1 for the default. */
data class Cell(val ch: Char = ' ', val fg: Int = -1, val bg: Int = -1, val bold: Boolean = false, val inverse: Boolean = false)

/**
 * Small VT100/xterm-subset emulator, enough for bash, top, less, nano and htop on a phone:
 * UTF-8 decoding across chunks, cursor movement, erase, SGR colours (16/256), scroll regions,
 * alternate screen, insert/delete lines and chars, and a bounded scrollback. Pure Kotlin: unit-tested.
 */
class TerminalEmulator(cols: Int, rows: Int, private val maxScrollback: Int = 1000) {
    var cols = cols; private set
    var rows = rows; private set
    var cursorX = 0; private set
    var cursorY = 0; private set
    var cursorVisible = true; private set
    var title: String? = null; private set

    private var screen = blank(rows)
    private var savedMain: Array<Array<Cell>>? = null
    val scrollback = ArrayDeque<Array<Cell>>()

    private var top = 0
    private var bottom = rows - 1
    private var cur = Cell()
    private var savedX = 0
    private var savedY = 0
    private var wrapPending = false

    // parser state
    private enum class St { GROUND, ESC, CSI, OSC, OSC_ESC, CHARSET }
    private var st = St.GROUND
    private val params = StringBuilder()
    private val osc = StringBuilder()

    // UTF-8 decoder state
    private var utfNeed = 0
    private var utfCode = 0

    private fun blankRow() = Array(cols) { Cell() }
    private fun blank(n: Int) = Array(n) { blankRow() }

    fun lines(): List<Array<Cell>> = screen.toList()
    fun lineText(y: Int): String = String(CharArray(cols) { screen[y][it].ch }).trimEnd()

    fun resize(newCols: Int, newRows: Int) {
        if (newCols == cols && newRows == rows) return
        val old = screen
        val oldRows = rows
        cols = newCols; rows = newRows
        screen = blank(newRows)
        // keep the bottom-most rows (where the cursor usually is)
        val shift = (cursorY + 1 - newRows).coerceAtLeast(0)
        for (y in 0 until minOf(newRows, oldRows - shift)) for (x in 0 until minOf(newCols, old[y + shift].size)) screen[y][x] = old[y + shift][x]
        cursorY = (cursorY - shift).coerceIn(0, newRows - 1)
        cursorX = cursorX.coerceIn(0, newCols - 1)
        top = 0; bottom = newRows - 1
        wrapPending = false
    }

    fun feed(bytes: ByteArray) { for (b in bytes) decode(b.toInt() and 0xff) }
    fun feed(text: String) = feed(text.toByteArray(Charsets.UTF_8))

    private fun decode(b: Int) {
        if (utfNeed > 0) {
            if (b and 0xC0 == 0x80) {
                utfCode = (utfCode shl 6) or (b and 0x3f)
                if (--utfNeed == 0) emit(if (utfCode > 0xFFFF) '�' else utfCode.toChar())
                return
            }
            utfNeed = 0
            emit('�')
        }
        when {
            b < 0x80 -> emit(b.toChar())
            b and 0xE0 == 0xC0 -> { utfNeed = 1; utfCode = b and 0x1f }
            b and 0xF0 == 0xE0 -> { utfNeed = 2; utfCode = b and 0x0f }
            b and 0xF8 == 0xF0 -> { utfNeed = 3; utfCode = b and 0x07 }
            else -> emit('�')
        }
    }

    private fun emit(c: Char) {
        when (st) {
            St.GROUND -> ground(c)
            St.ESC -> esc(c)
            St.CSI -> if (c in '@'..'~') { csi(c); st = St.GROUND } else params.append(c)
            St.OSC -> when (c) {
                '\u0007' -> { endOsc(); st = St.GROUND }
                '\u001b' -> st = St.OSC_ESC
                else -> if (osc.length < 512) osc.append(c)
            }
            St.OSC_ESC -> { endOsc(); st = if (c == '\\') St.GROUND else St.GROUND }
            St.CHARSET -> st = St.GROUND
        }
    }

    private fun endOsc() {
        val s = osc.toString()
        if (s.startsWith("0;") || s.startsWith("2;")) title = s.substring(2)
        osc.clear()
    }

    private fun ground(c: Char) {
        when (c) {
            '\u001b' -> st = St.ESC
            '\r' -> { cursorX = 0; wrapPending = false }
            '\n', '\u000b', '\u000c' -> lineFeed()
            '\b' -> { if (cursorX > 0) cursorX--; wrapPending = false }
            '\t' -> { cursorX = minOf(cols - 1, (cursorX / 8 + 1) * 8); wrapPending = false }
            '\u0007', '\u0000', '\u000e', '\u000f' -> {}
            else -> if (c >= ' ') put(c)
        }
    }

    private fun put(c: Char) {
        if (wrapPending) { cursorX = 0; lineFeed(); wrapPending = false }
        screen[cursorY][cursorX] = cur.copy(ch = c)
        if (cursorX == cols - 1) wrapPending = true else cursorX++
    }

    private fun lineFeed() {
        wrapPending = false
        if (cursorY == bottom) scrollUp(1) else if (cursorY < rows - 1) cursorY++
    }

    private fun scrollUp(n: Int) {
        repeat(n) {
            val gone = screen[top]
            if (top == 0 && savedMain == null) {
                scrollback.addLast(gone)
                while (scrollback.size > maxScrollback) scrollback.removeFirst()
            }
            for (y in top until bottom) screen[y] = screen[y + 1]
            screen[bottom] = blankRow()
        }
    }

    private fun scrollDown(n: Int) {
        repeat(n) {
            for (y in bottom downTo top + 1) screen[y] = screen[y - 1]
            screen[top] = blankRow()
        }
    }

    private fun esc(c: Char) {
        st = St.GROUND
        when (c) {
            '[' -> { params.clear(); st = St.CSI }
            ']' -> { osc.clear(); st = St.OSC }
            '(', ')', '*', '+' -> st = St.CHARSET
            '7' -> { savedX = cursorX; savedY = cursorY }
            '8' -> { cursorX = savedX; cursorY = savedY; wrapPending = false }
            'D' -> lineFeed()
            'E' -> { cursorX = 0; lineFeed() }
            'M' -> { if (cursorY == top) scrollDown(1) else if (cursorY > 0) cursorY-- }
            'c' -> reset()
            else -> {}
        }
    }

    private fun reset() {
        screen = blank(rows); cursorX = 0; cursorY = 0; cur = Cell(); top = 0; bottom = rows - 1; wrapPending = false; savedMain = null
    }

    private fun csi(final: Char) {
        val raw = params.toString()
        val private = raw.startsWith("?") || raw.startsWith(">")
        val ps = raw.trimStart('?', '>', '=').split(';').map { it.toIntOrNull() }
        fun p(i: Int, def: Int) = ps.getOrNull(i)?.takeIf { it != 0 } ?: def
        wrapPending = false
        when (final) {
            'A' -> cursorY = (cursorY - p(0, 1)).coerceAtLeast(if (cursorY >= top) top else 0)
            'B', 'e' -> cursorY = (cursorY + p(0, 1)).coerceAtMost(if (cursorY <= bottom) bottom else rows - 1)
            'C', 'a' -> cursorX = (cursorX + p(0, 1)).coerceAtMost(cols - 1)
            'D' -> cursorX = (cursorX - p(0, 1)).coerceAtLeast(0)
            'E' -> { cursorY = (cursorY + p(0, 1)).coerceAtMost(rows - 1); cursorX = 0 }
            'F' -> { cursorY = (cursorY - p(0, 1)).coerceAtLeast(0); cursorX = 0 }
            'G', '`' -> cursorX = (p(0, 1) - 1).coerceIn(0, cols - 1)
            'd' -> cursorY = (p(0, 1) - 1).coerceIn(0, rows - 1)
            'H', 'f' -> { cursorY = (p(0, 1) - 1).coerceIn(0, rows - 1); cursorX = (p(1, 1) - 1).coerceIn(0, cols - 1) }
            'J' -> eraseDisplay(ps.getOrNull(0) ?: 0)
            'K' -> eraseLine(ps.getOrNull(0) ?: 0)
            'X' -> { val n = p(0, 1); for (x in cursorX until minOf(cols, cursorX + n)) screen[cursorY][x] = Cell(bg = cur.bg) }
            'P' -> { val n = p(0, 1); val row = screen[cursorY]; for (x in cursorX until cols) row[x] = if (x + n < cols) row[x + n] else Cell(bg = cur.bg) }
            '@' -> { val n = p(0, 1); val row = screen[cursorY]; for (x in cols - 1 downTo cursorX) row[x] = if (x - n >= cursorX) row[x - n] else Cell() }
            'L' -> if (cursorY in top..bottom) { val saved = top; top = cursorY; scrollDown(p(0, 1)); top = saved }
            'M' -> if (cursorY in top..bottom) { val saved = top; top = cursorY; scrollUp(p(0, 1)); top = saved }
            'S' -> scrollUp(p(0, 1))
            'T' -> scrollDown(p(0, 1))
            'r' -> { top = (p(0, 1) - 1).coerceIn(0, rows - 1); bottom = (p(1, rows) - 1).coerceIn(top, rows - 1); cursorX = 0; cursorY = 0 }
            's' -> { savedX = cursorX; savedY = cursorY }
            'u' -> { cursorX = savedX; cursorY = savedY }
            'm' -> sgr(ps)
            'h', 'l' -> if (private) mode(ps, final == 'h')
            else -> {}
        }
    }

    private fun mode(ps: List<Int?>, on: Boolean) {
        for (m in ps) when (m) {
            25 -> cursorVisible = on
            47, 1047, 1049 -> if (on && savedMain == null) {
                savedMain = screen; savedX = cursorX; savedY = cursorY
                screen = blank(rows)
            } else if (!on && savedMain != null) {
                screen = savedMain!!; savedMain = null; cursorX = savedX; cursorY = savedY
            }
        }
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> { eraseLine(0); for (y in cursorY + 1 until rows) screen[y] = blankRow() }
            1 -> { eraseLine(1); for (y in 0 until cursorY) screen[y] = blankRow() }
            2, 3 -> { for (y in 0 until rows) screen[y] = blankRow(); if (mode == 3) scrollback.clear() }
        }
    }

    private fun eraseLine(mode: Int) {
        val row = screen[cursorY]
        val range = when (mode) { 0 -> cursorX until cols; 1 -> 0..cursorX; else -> 0 until cols }
        for (x in range) row[x] = Cell(bg = cur.bg)
    }

    private fun sgr(ps: List<Int?>) {
        if (ps.isEmpty() || (ps.size == 1 && ps[0] == null)) { cur = Cell(); return }
        var i = 0
        while (i < ps.size) {
            when (val n = ps[i] ?: 0) {
                0 -> cur = Cell()
                1 -> cur = cur.copy(bold = true)
                22 -> cur = cur.copy(bold = false)
                7 -> cur = cur.copy(inverse = true)
                27 -> cur = cur.copy(inverse = false)
                in 30..37 -> cur = cur.copy(fg = n - 30)
                39 -> cur = cur.copy(fg = -1)
                in 40..47 -> cur = cur.copy(bg = n - 40)
                49 -> cur = cur.copy(bg = -1)
                in 90..97 -> cur = cur.copy(fg = n - 90 + 8)
                in 100..107 -> cur = cur.copy(bg = n - 100 + 8)
                38, 48 -> {
                    if (ps.getOrNull(i + 1) == 5) {
                        val idx = ps.getOrNull(i + 2) ?: 0
                        cur = if (n == 38) cur.copy(fg = idx) else cur.copy(bg = idx)
                        i += 2
                    } else if (ps.getOrNull(i + 1) == 2) {
                        val c = rgbTo256(ps.getOrNull(i + 2) ?: 0, ps.getOrNull(i + 3) ?: 0, ps.getOrNull(i + 4) ?: 0)
                        cur = if (n == 38) cur.copy(fg = c) else cur.copy(bg = c)
                        i += 4
                    }
                }
                else -> {}
            }
            i++
        }
    }

    companion object {
        fun rgbTo256(r: Int, g: Int, b: Int): Int {
            fun q(v: Int) = ((v.coerceIn(0, 255) * 5) + 127) / 255
            return 16 + 36 * q(r) + 6 * q(g) + q(b)
        }

        /** ANSI index → ARGB. */
        fun color(index: Int): Long {
            val base = longArrayOf(
                0xFF1A1E25, 0xFFEF4444, 0xFF22C55E, 0xFFF59E0B, 0xFF3B82F6, 0xFFC084FC, 0xFF22D3EE, 0xFFD1D5DB,
                0xFF4B5563, 0xFFF87171, 0xFF4ADE80, 0xFFFBBF24, 0xFF60A5FA, 0xFFD8B4FE, 0xFF67E8F9, 0xFFF9FAFB,
            )
            return when {
                index in 0..15 -> base[index]
                index in 16..231 -> {
                    val i = index - 16
                    val steps = intArrayOf(0, 95, 135, 175, 215, 255)
                    0xFF000000 or (steps[i / 36].toLong() shl 16) or (steps[(i / 6) % 6].toLong() shl 8) or steps[i % 6].toLong()
                }
                index in 232..255 -> { val v = (8 + (index - 232) * 10).toLong(); 0xFF000000 or (v shl 16) or (v shl 8) or v }
                else -> 0xFFE6E9EF
            }
        }
    }
}

/** Key sequences sent for the special-key bar. */
object Keys {
    const val ESC = "\u001b"
    const val TAB = "\t"
    const val CTRL_C = "\u0003"
    const val CTRL_D = "\u0004"
    const val CTRL_Z = "\u001a"
    const val CTRL_L = "\u000c"
    const val UP = "\u001b[A"
    const val DOWN = "\u001b[B"
    const val RIGHT = "\u001b[C"
    const val LEFT = "\u001b[D"
    const val HOME = "\u001b[H"
    const val END = "\u001b[F"
    const val PGUP = "\u001b[5~"
    const val PGDN = "\u001b[6~"

    /** Ctrl+letter → control character. */
    fun ctrl(c: Char): String = ((c.uppercaseChar().code - 64).coerceIn(0, 31)).toChar().toString()
}
