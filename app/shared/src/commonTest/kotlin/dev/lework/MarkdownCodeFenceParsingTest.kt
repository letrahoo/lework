package dev.lework

import dev.lework.ui.MdBlock
import dev.lework.ui.formatMarkdownBlockAsMarkdown
import dev.lework.ui.parseMarkdownBlocks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MarkdownCodeFenceParsingTest {

    @Test
    fun indentedCodeFenceWithBlankLinesUnderListItemDoesNotInvertSubsequentBlocks() {
        val md = """
            #### 3. 核心校验逻辑
            - **校验入口**: [deployment.service.ts:120-145](src/deployment.service.ts#L120-L145)
              ```ts
              async validateOfflineChannelCount(deploymentId: string) {
                const count = await this._channelRepo.count(deploymentId);

                if (count >= limit) {
                  throw new Error('limit exceeded');
                }
              }
              ```

            #### 4. 两处校验触发点（及 `preset` 跳过逻辑）
            - **创建 Channel**: [channel.service.ts:353-381](src/channel.service.ts#L353-L381)
              ```ts
              const specPreset = await this._tccService
                .get('special_business_config')
                .then((res) => res.find((item) => item.preset === preset)?.channel_config);

              if (isOfflineEnabled && !specPreset?.ignore_quantity_limit) {
                await this._deploymentService.validateOfflineChannelCount(deployment.id);
              }
              ```

            - **已有 Channel 重新开启离线能力 (`enableOffline`)**: [channel.service.ts:855-872](src/channel.service.ts#L855-L872)
              ```ts
              const specialConfig = await this._channelSpecialConfigRepository.findById(channelId);
              if (!specialConfig?.ignoreQuantityLimit) {
                await this._deploymentService.validateOfflineChannelCount(channel.deploymentId);
              }
              ```

            #### 5. 控制台与更新接口（修改 `300 -> ≤5000`）
            - 后端修改接口：
              - Project: [update-project.command.ts:27-40](src/update-project.command.ts#L27-L40)
              - Deployment: [update-deployment.command.ts:21-30](src/update-deployment.command.ts#L21-L30)

            ---

            ### 二、老控制面（Legacy: `gecko_b`）
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)

        assertIs<MdBlock.Heading>(blocks[0])
        assertIs<MdBlock.ListGroup>(blocks[1])
        val code1 = assertIs<MdBlock.CodeFence>(blocks[2])
        assertEquals("ts", code1.lang)
        assertTrue(code1.code.startsWith("async validateOfflineChannelCount"))
        assertTrue(code1.code.contains("\n\n  if (count >= limit)"))
        assertTrue(code1.code.endsWith("}"))

        val heading4 = assertIs<MdBlock.Heading>(blocks[3])
        assertEquals(4, heading4.level)
        assertTrue(heading4.text.startsWith("4. 两处校验触发点"))

        assertIs<MdBlock.ListGroup>(blocks[4])
        val code2 = assertIs<MdBlock.CodeFence>(blocks[5])
        assertEquals("ts", code2.lang)
        assertTrue(code2.code.startsWith("const specPreset = await this._tccService"))
        assertTrue(code2.code.contains("\n  .get('special_business_config')"))

        assertIs<MdBlock.ListGroup>(blocks[6])
        val code3 = assertIs<MdBlock.CodeFence>(blocks[7])
        assertEquals("ts", code3.lang)
        assertTrue(code3.code.startsWith("const specialConfig = await this._channelSpecialConfigRepository"))

        val heading5 = assertIs<MdBlock.Heading>(blocks[8])
        assertEquals(4, heading5.level)
        assertTrue(heading5.text.startsWith("5. 控制台与更新接口"))

        val list5 = assertIs<MdBlock.ListGroup>(blocks[9])
        assertEquals(3, list5.items.size)
        assertEquals(0, list5.items[0].indent)
        assertEquals(1, list5.items[1].indent)
        assertEquals(1, list5.items[2].indent)

        assertIs<MdBlock.ThematicBreak>(blocks[10])
        val legacyHeading = assertIs<MdBlock.Heading>(blocks[11])
        assertEquals(3, legacyHeading.level)
        assertTrue(legacyHeading.text.contains("老控制面"))
        assertEquals(12, blocks.size)

        // No code block may accidentally swallow headings or list prose
        val codeBlocks = blocks.filterIsInstance<MdBlock.CodeFence>()
        assertEquals(3, codeBlocks.size)
        codeBlocks.forEach { block ->
            assertFalse(block.code.contains("#### "), "Prose heading leaked into code fence: ${block.code}")
        }
    }

    @Test
    fun indentedCodeFenceWithoutBlankLinesUnderListItemIsNotSwallowedIntoListText() {
        val md = """
            - **步骤一**：执行检查
              ```bash
              pnpm -r test
              ```
            - **步骤二**：继续执行
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(3, blocks.size)
        val firstList = assertIs<MdBlock.ListGroup>(blocks[0])
        assertEquals(1, firstList.items.size)
        assertEquals("**步骤一**：执行检查", firstList.items[0].text)

        val code = assertIs<MdBlock.CodeFence>(blocks[1])
        assertEquals("bash", code.lang)
        assertEquals("pnpm -r test", code.code)

        val secondList = assertIs<MdBlock.ListGroup>(blocks[2])
        assertEquals("**步骤二**：继续执行", secondList.items[0].text)
    }

    @Test
    fun nestedSublistIndentedCodeFenceStripsOpeningIndentColumns() {
        val md = """
            - Outer
              - Inner
                ```kotlin
                fun greet() {
                    println("hello")
                }
                ```
              - After
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(3, blocks.size)
        val beforeList = assertIs<MdBlock.ListGroup>(blocks[0])
        assertEquals(2, beforeList.items.size)

        val code = assertIs<MdBlock.CodeFence>(blocks[1])
        assertEquals("kotlin", code.lang)
        assertEquals("fun greet() {\n    println(\"hello\")\n}", code.code)

        val afterList = assertIs<MdBlock.ListGroup>(blocks[2])
        assertEquals(1, afterList.items.size)
        assertEquals(1, afterList.items[0].indent)
        assertEquals("After", afterList.items[0].text)
    }

    @Test
    fun closingFenceRejectsInfoStringAndSelfHealsStrayClosingFence() {
        val md = """
            ```markdown
            ```ts
            const inner = 1;
            ```   

            正文段落。
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(2, blocks.size)
        val code = assertIs<MdBlock.CodeFence>(blocks[0])
        assertEquals("markdown", code.lang)
        // Line ```ts has an info string and must NOT close the outer block
        assertEquals("```ts\nconst inner = 1;", code.code)
        val para = assertIs<MdBlock.Paragraph>(blocks[1])
        assertEquals("正文段落。", para.text)

        // Even if an upstream typo leaves a stray closing fence, subsequent opening fences
        // with language tags do not close it, so parity resyncs at the next bare closing fence.
        val strayMd = """
            ```
            stray text
            ```ts
            const absorbed = true;
            ```

            ### Recovered Heading

            ```kt
            val ok = 42
            ```
        """.trimIndent()

        val recovered = parseMarkdownBlocks(strayMd)
        assertEquals(3, recovered.size)
        assertIs<MdBlock.CodeFence>(recovered[0])
        val heading = assertIs<MdBlock.Heading>(recovered[1])
        assertEquals("Recovered Heading", heading.text)
        val okCode = assertIs<MdBlock.CodeFence>(recovered[2])
        assertEquals("kt", okCode.lang)
        assertEquals("val ok = 42", okCode.code)
    }

    @Test
    fun fourBacktickAndTildeFencesPreserveNestedThreeBacktickFencesAndRoundTripCopy() {
        val md = """
            ````markdown
            示例：
            ```ts
            const x = 1;
            ```
            ````

            ~~~yaml
            snippet: |
              ```sh
              echo hi
              ```
            ~~~

            收尾段落。
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(3, blocks.size)

        val mdCode = assertIs<MdBlock.CodeFence>(blocks[0])
        assertEquals("markdown", mdCode.lang)
        assertTrue(mdCode.code.contains("```ts\nconst x = 1;\n```"))

        // Copy-as-Markdown chooses a 4-backtick delimiter so round-trip parsing stays intact
        val formatted = formatMarkdownBlockAsMarkdown(mdCode)
        assertTrue(formatted.startsWith("````markdown\n"))
        assertTrue(formatted.endsWith("\n````"))
        assertEquals(listOf(mdCode), parseMarkdownBlocks(formatted))

        val yamlCode = assertIs<MdBlock.CodeFence>(blocks[1])
        assertEquals("yaml", yamlCode.lang)
        assertTrue(yamlCode.code.contains("```sh"))

        val tail = assertIs<MdBlock.Paragraph>(blocks[2])
        assertEquals("收尾段落。", tail.text)
    }

    @Test
    fun inlineTripleBacktickCodeSpanAtLineStartDoesNotOpenCodeFence() {
        val md = """
            ```code``` is an inline code span, not a fenced block.

            First line of paragraph
            ```inline``` continues the same paragraph.

            ```ts
            const realBlock = true;
            ```
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(3, blocks.size)
        assertEquals(
            MdBlock.Paragraph("```code``` is an inline code span, not a fenced block."),
            blocks[0],
        )
        assertEquals(
            MdBlock.Paragraph("First line of paragraph\n```inline``` continues the same paragraph."),
            blocks[1],
        )
        val code = assertIs<MdBlock.CodeFence>(blocks[2])
        assertEquals("ts", code.lang)
        assertEquals("const realBlock = true;", code.code)
    }

    @Test
    fun indentedBlockStructuresUnderListItemBreakOutWhilePlainContinuationStaysAttached() {
        val md = """
            - 普通列表项
              这是正常的缩进续行
            - 带引用和表格的列表项
              > [!NOTE]
              > 提示内容
            - 对照表：
              | 列 A | 列 B |
              | --- | --- |
              | 1 | 2 |
            - 公式：
              $$
              x = y + 1
              $$
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(6, blocks.size)

        val list1 = assertIs<MdBlock.ListGroup>(blocks[0])
        assertEquals(2, list1.items.size)
        assertEquals("普通列表项\n这是正常的缩进续行", list1.items[0].text)
        assertEquals("带引用和表格的列表项", list1.items[1].text)

        val quote = assertIs<MdBlock.Quote>(blocks[1])
        assertEquals("NOTE", quote.alertKind)
        assertEquals(listOf("提示内容"), quote.lines)

        assertIs<MdBlock.ListGroup>(blocks[2])
        val table = assertIs<MdBlock.Table>(blocks[3])
        assertEquals(listOf("列 A", "列 B"), table.headers)
        assertEquals(listOf(listOf("1", "2")), table.rows)

        assertIs<MdBlock.ListGroup>(blocks[4])
        val math = assertIs<MdBlock.MathBlock>(blocks[5])
        assertEquals("x = y + 1", math.latex)
    }
}
