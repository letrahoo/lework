package dev.lework

import dev.lework.protocol.ToolKind
import dev.lework.protocol.ToolStatus
import dev.lework.store.ChatTimelineItem
import dev.lework.ui.CliToolCategory
import dev.lework.ui.parseCliTool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PiToolRenderingTest {
    @Test
    fun synthesizesUnifiedDiffForPiEditOldTextNewTextAndRecognizesFindLs() {
        val editItem = ChatTimelineItem.Tool(
            id = "pi_edit_1",
            title = "edit",
            kind = ToolKind.EDIT,
            status = ToolStatus.COMPLETED,
            input = """{"path":"src/auth.ts","oldText":"const ok = false","newText":"const ok = true"}""",
            output = "Updated src/auth.ts",
        )
        val parsedEdit = parseCliTool(editItem)
        assertEquals(CliToolCategory.EDIT, parsedEdit.category)
        assertEquals("修改", parsedEdit.badge)
        assertTrue(parsedEdit.fullCommandOrDetail?.contains("-const ok = false") == true)
        assertTrue(parsedEdit.fullCommandOrDetail?.contains("+const ok = true") == true)

        val findItem = ChatTimelineItem.Tool(
            id = "pi_find_1",
            title = "find",
            kind = ToolKind.OTHER,
            status = ToolStatus.COMPLETED,
            input = """{"pattern":"*.kt"}""",
        )
        val parsedFind = parseCliTool(findItem)
        assertEquals(CliToolCategory.SEARCH, parsedFind.category)
        assertEquals("搜索", parsedFind.badge)

        val lsItem = ChatTimelineItem.Tool(
            id = "pi_ls_1",
            title = "ls",
            kind = ToolKind.OTHER,
            status = ToolStatus.COMPLETED,
            input = """{"path":"hub/src"}""",
        )
        val parsedLs = parseCliTool(lsItem)
        assertEquals(CliToolCategory.SEARCH, parsedLs.category)
    }
}
