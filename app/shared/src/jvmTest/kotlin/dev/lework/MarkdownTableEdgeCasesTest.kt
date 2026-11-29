package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.ui.EverforestMarkdownContent
import dev.lework.ui.MdBlock
import dev.lework.ui.parseEverforestInline
import dev.lework.ui.parseMarkdownBlocks
import dev.lework.ui.splitTableCells
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarkdownTableEdgeCasesTest {
    @Test
    fun splitTableCellsDoesNotSwallowColumnPipesAfterUnmatchedEmptyBackticks() {
        val row = "| **Android** | `` | `versionName=0.9.3`, `versionCode=90300` |"
        val cells = splitTableCells(row)
        assertEquals(
            listOf("**Android**", "``", "`versionName=0.9.3`, `versionCode=90300`"),
            cells,
        )

        // Matched single- and double-backtick code spans still protect inner pipes
        val singleTick = "| 1 | desc | `hub tokens [list | revoke-all]` |"
        assertEquals(
            listOf("1", "desc", "`hub tokens [list | revoke-all]`"),
            splitTableCells(singleTick),
        )
        val doubleTick = "| 1 | ``a | `b` `` | done |"
        assertEquals(
            listOf("1", "``a | `b` ``", "done"),
            splitTableCells(doubleTick),
        )
    }

    @Test
    fun parseEverforestInlineDoesNotLetUnmatchedDoubleBackticksHijackFollowingCodeSpan() {
        val parsed = parseEverforestInline("`` `versionName=0.9.3`")
        assertTrue(parsed.text.contains("``"))
        assertTrue(parsed.text.contains("versionName=0.9.3"))
        // The valid inline code span must carry its own code style rather than swallowing the space before it
        val versionIdx = parsed.text.indexOf("versionName=0.9.3")
        val styledAtVersion = parsed.spanStyles.any { it.start <= versionIdx && it.end >= versionIdx + "versionName=0.9.3".length && it.item.background.alpha > 0f }
        assertTrue(styledAtVersion, "Expected versionName=0.9.3 to keep inline code styling: $parsed")
    }

    @Test
    fun parseMarkdownBlocksPreservesThreeColumnsForReleaseArtifactsTable() {
        val md = """
            ### Build Artifacts (`v0.9.3`)

            | Platform | Artifact | Version Metadata |
            | --- | --- | --- |
            | **macOS Desktop (Apple Silicon)** | `Lework-v0.9.3-macos-arm64.dmg` | App `v0.9.3` (DMG bundle `1.9.3`) |
            | **Android** | `` | `versionName=0.9.3`, `versionCode=90300` |
            | **Checksums** | `SHA256SUMS.txt` | SHA-256 verification digests |
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        val table = blocks.filterIsInstance<MdBlock.Table>().single()
        assertEquals(listOf("Platform", "Artifact", "Version Metadata"), table.headers)
        assertEquals(3, table.rows.size)
        val androidRow = table.rows[1]
        assertEquals(3, androidRow.size)
        assertEquals("**Android**", androidRow[0])
        assertEquals("``", androidRow[1])
        assertEquals("`versionName=0.9.3`, `versionCode=90300`", androidRow[2])
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun narrowMobileTableCapsFirstColumnWidthSoSecondColumnRemainsVisible() = runComposeUiTest {
        val md = """
            | Platform | Artifact | Version Metadata |
            | --- | --- | --- |
            | **macOS Desktop (Apple Silicon)** | `Lework-v0.9.3-macos-arm64.dmg` | App `v0.9.3` |
            | **Android** | `` | `versionName=0.9.3`, `versionCode=90300` |
        """.trimIndent()

        setContent {
            Box(modifier = Modifier.size(width = 290.dp, height = 420.dp)) {
                EverforestMarkdownContent(markdown = md)
            }
        }
        waitForIdle()

        val col0 = onNodeWithTag("md_table_cell_1_0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val col1Node = onNodeWithTag("md_table_cell_1_1", useUnmergedTree = true).fetchSemanticsNode()
        val col1 = col1Node.boundsInRoot
        val androidCol2Node = onNodeWithTag("md_table_cell_2_2", useUnmergedTree = true).fetchSemanticsNode()

        assertTrue(col0.right < col1.left, "Expected col 0 and col 1 not to overlap: $col0 vs $col1")
        assertTrue(
            col1.left < 200f,
            "Expected col 1 (Artifact) to start well within a 290dp mobile viewport, got left=${col1.left}",
        )
        assertTrue(
            androidCol2Node.size.width > 0 && androidCol2Node.positionInRoot.x > col1Node.positionInRoot.x,
            "Expected Android row to retain distinct 3rd column: col1Pos=${col1Node.positionInRoot}, col2Pos=${androidCol2Node.positionInRoot}, col2Size=${androidCol2Node.size}",
        )
    }
}
