package io.github.sawaichi9527.eyeshell.terminal.jediterm

import java.io.StringWriter
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The reported "semi freeze" after `apt`/`snap refresh`: a program that owns a scroll region (a
 * status line on the last row) exits without restoring the margins. The shell then writes on the
 * real last row, which is below the bottom margin, so a line feed there cannot scroll: every new
 * line overwrites the last one and `Enter` appears to do nothing. `Reset Terminal` fixed it by hand.
 *
 * These tests drive the **production byte path** through the terminal emulator, because that is what
 * the earlier version of this test got wrong: it called `JediTerminal.index()` directly, but a shell
 * sends `\n`, which `JediEmulator` dispatches to `newLine()` — a method that did not repair anything.
 * The 0.2.7 field dumps showed `cursorBelowRegion=true ... repairs=0` with the tab frozen.
 */
class LineFeedBelowScrollRegionTest {
    @Test
    fun `a line feed below a stale region restores the full height`() {
        val view = onEdt { JediTermTerminalView(columns = 80, rows = 10) }
        try {
            // A program that used rows 1..9 and left the last row for its status line, then quit.
            onEdt { view.feedForTest(DECSTBM_1_9 + CURSOR_ROW_10) }
            assertTrue(state(view).contains("cursorBelowRegion=true"), state(view))
            assertEquals(0L, view.staleRegionRepairCount)

            // The shell prints its next line: without the repair this would overwrite row 10 forever.
            onEdt { view.feedForTest("\n") }

            assertTrue(
                state(view).contains("scrollTop=1 scrollBottom=10"),
                "the margins must be restored so the next line feeds scroll: ${state(view)}",
            )
            assertTrue(state(view).contains("cursorBelowRegion=false"), state(view))
            assertEquals(1L, view.staleRegionRepairCount, "one repair per stale region")
        } finally {
            onEdt { view.close() }
        }
    }

    @Test
    fun `the repaired terminal keeps the lines it scrolls away`() {
        val view = onEdt { JediTermTerminalView(columns = 80, rows = 10) }
        try {
            onEdt { view.feedForTest(DECSTBM_1_9 + CURSOR_ROW_10) }
            onEdt { view.feedForTest("line1\r\nline2\r\nline3\r\n") }

            val output = StringWriter().also { writer -> view.writeAllOutput(writer) }.toString()
            assertEquals(1L, view.staleRegionRepairCount, state(view))
            assertTrue(output.contains("line1"), "the first line must scroll into the buffer: $output")
            assertTrue(output.contains("line3"), "the last line must be visible: $output")
        } finally {
            onEdt { view.close() }
        }
    }

    @Test
    fun `the repaired terminal scrolls on the following line feeds`() {
        val view = onEdt { JediTermTerminalView(columns = 80, rows = 10) }
        try {
            onEdt { view.feedForTest(DECSTBM_1_9 + CURSOR_ROW_10) }
            onEdt { view.feedForTest("\n") }

            repeat(3) { onEdt { view.feedForTest("\n") } }

            assertTrue(
                state(view).contains("scrollTop=1 scrollBottom=10"),
                "a healthy terminal must stay full height: ${state(view)}",
            )
            assertEquals(1L, view.staleRegionRepairCount, "only the first line feed found the stale state")
        } finally {
            onEdt { view.close() }
        }
    }

    @Test
    fun `a program that still owns its region keeps it`() {
        val view = onEdt { JediTermTerminalView(columns = 80, rows = 10) }
        try {
            // The cursor stays inside the region: a progress display scrolling its own area.
            onEdt { view.feedForTest("\u001B[1;5r\u001B[5;1H") }

            onEdt { view.feedForTest("\n") }

            assertTrue(
                state(view).contains("scrollTop=1 scrollBottom=5"),
                "a region the program owns must not be touched: ${state(view)}",
            )
            assertEquals(0L, view.staleRegionRepairCount)
        } finally {
            onEdt { view.close() }
        }
    }

    @Test
    fun `a full-height terminal is never repaired`() {
        val view = onEdt { JediTermTerminalView(columns = 80, rows = 10) }
        try {
            onEdt { view.feedForTest(CURSOR_ROW_10) }

            onEdt { view.feedForTest("\n") }

            assertEquals(0L, view.staleRegionRepairCount, "no region was left behind")
            assertTrue(state(view).contains("scrollTop=1 scrollBottom=10"), state(view))
        } finally {
            onEdt { view.close() }
        }
    }

    @Test
    fun `the other line feed sequences repair the same state`() {
        for (sequence in listOf("\u001BD" to "IND", "\u001BE" to "NEL")) {
            val view = onEdt { JediTermTerminalView(columns = 80, rows = 10) }
            try {
                onEdt { view.feedForTest(DECSTBM_1_9 + CURSOR_ROW_10) }
                onEdt { view.feedForTest(sequence.first) }

                assertEquals(1L, view.staleRegionRepairCount, "${sequence.second} must repair: ${state(view)}")
                assertTrue(state(view).contains("scrollBottom=10"), state(view))
            } finally {
                onEdt { view.close() }
            }
        }
    }

    @Test
    fun `the diagnostics name the stale state`() {
        val view = onEdt { JediTermTerminalView(columns = 80, rows = 10) }
        try {
            onEdt { view.setScrollRegionForTest(top = 1, bottom = 9) }
            onEdt { view.setCursorForTest(x = 3, y = 10) }

            val before = state(view)
            assertTrue(before.contains("scrollBottom=9"), before)
            assertTrue(before.contains("cursorBelowRegion=true"), before)
            assertTrue(before.contains("originMode=false"), before)
            assertTrue(before.contains("repairs=0"), before)
        } finally {
            onEdt { view.close() }
        }
    }

    private fun state(view: JediTermTerminalView): String = view.terminalState()

    private fun <T> onEdt(action: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private companion object {
        /** DECSTBM: rows 1..9 of a 10-row screen, the shape apt and snap leave behind. */
        const val DECSTBM_1_9 = "\u001B[1;9r"

        /** CUP to the real last row, which is below those margins. */
        const val CURSOR_ROW_10 = "\u001B[10;1H"
    }
}
