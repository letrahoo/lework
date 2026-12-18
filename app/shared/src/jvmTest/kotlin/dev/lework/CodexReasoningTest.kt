package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.*
import dev.lework.ui.desktop.DesktopModelPickerDialog
import kotlinx.serialization.json.*
import java.io.File
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image as SkiaImage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CodexReasoningTest {
    private val levels = listOf("low", "medium", "high", "xhigh", "max", "ultra", "persistent")
    private val astra = ProtocolJson.decodeFromString<EngineModelSpec>(
        """{"id":"gpt-6.3-astra","name":"GPT-6.3-Astra","providerId":"sub_codex",
            "efforts":["persistent","max","xhigh","ultra","low","medium","high","max"],"defaultEffort":"medium"}""",
    )
    private val older = astra.copy(
        id = "gpt-6.2-astra", name = "GPT-6.2-Astra",
        efforts = astra.efforts - ReasoningEffort.PERSISTENT, defaultEffort = ReasoningEffort.LOW,
    )
    private val engine = EngineInfo(
        id = "codex", displayName = "Codex", kind = EngineKind.CLI,
        status = EngineStatus(installed = true, ready = true, authStatus = "authenticated"),
        capabilities = EngineCapabilities(true, true, true, true, true, true),
        models = listOf(astra, older), defaultModel = astra.id, defaultEffort = ReasoningEffort.XHIGH,
    )
    private val state = ConsoleUiState(
        connectionStatus = ConnectionStatus.CONNECTED,
        engines = listOf(engine), selectedEngineId = engine.id, selectedProviderId = astra.providerId,
        selectedModelId = astra.id, selectedEffort = ReasoningEffort.MAX,
    )

    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()

    @Test
    fun clientAdvertisesAndPersistsTheSameLevelsItCanDecodeAndSelect() {
        val hello = encodeParams(ClientInfo("lework-mobile", "test", "android", supportsCodexAutoReview = true)).jsonObject
        assertTrue(hello.getValue("supportsCodexAutoReview").jsonPrimitive.boolean)
        assertEquals(
            listOf("off", "minimal") + levels,
            hello.getValue("supportedReasoningEfforts").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(levels, state.availableEfforts.map(::effortToWire))
        for (effort in state.availableEfforts) {
            assertEquals(effort, parseEffort(effortToWire(effort)))
            for (arg in listOf(effortToWire(effort), effortDisplayLabel(effort))) {
                assertEquals(LocalSlashAction.SwitchEffort(effort), parseLocalSlashAction("/effort $arg", state))
            }
        }
        val oldState = state.copy(selectedModelId = older.id)
        var selected: ReasoningEffort? = null
        var notice = ""
        executeLocalSlashAction(
            action = LocalSlashAction.SwitchEffort(ReasoningEffort.PERSISTENT), state = oldState,
            onNewSession = {}, onOpenModelPicker = {}, onOpenDiff = {}, onOpenFiles = {},
            onOpenArtifacts = {}, onOpenUsage = {}, onOpenSearch = {}, onRenameSession = {},
            onSelectMode = {}, onSelectEffort = { selected = it }, onShowNotice = { notice = it },
        )
        assertNull(selected)
        assertTrue("不支持" in notice)
    }

    @Test
    fun desktopShowsAndSelectsAllSevenLevels() = runDesktopComposeUiTest(width = 800, height = 540) {
        val selected = mutableStateOf(state.selectedEffort)
        setContent {
            MaterialTheme {
                DesktopModelPickerDialog(
                    state = state.copy(selectedEffort = selected.value), onSelectEngineAndModel = { _, _, _ -> },
                    onSelectEffort = { selected.value = it }, onToggleFavoriteModel = { _, _, _ -> }, onDismiss = {},
                )
            }
        }
        for (level in levels) {
            onNodeWithTag("picker_effort_$level").assertIsDisplayed().performClick()
            assertEquals(parseEffort(level), selected.value)
        }
        waitForIdle()
        System.getenv("LEWORK_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let { dir ->
            File(dir).mkdirs()
            val png = SkiaImage.makeFromBitmap(captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
            File(dir, "astra-picker.png").writeBytes(requireNotNull(png).bytes)
        }
    }

    @Test
    fun mobileCyclesThroughAstraAndFallsBackWhenSwitchingModels() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val transport = FakeHubTransport().apply { enginesOverride = listOf(engine) }
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            Box(Modifier.size(390.dp, 844.dp)) { ConsoleApp(externalStore = store, autoBootstrap = true) }
        }
        waitUntil(timeoutMillis = 5_000) { store.state.value.hasEnteredWorkspace }
        runOnIdle {
            assertEquals(ReasoningEffort.XHIGH, store.state.value.selectedEffort)
            store.selectEffort(ReasoningEffort.MAX)
        }
        for (effort in listOf(ReasoningEffort.ULTRA, ReasoningEffort.PERSISTENT)) {
            onNodeWithTag("composer_effort_chip").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(effort, store.state.value.selectedEffort)
            onNodeWithText(effortDisplayLabel(effort)).assertIsDisplayed()
        }
        runOnIdle { store.sendPrompt("测试") }
        waitUntil(timeoutMillis = 5_000) { transport.sentPromptParams.isNotEmpty() }
        assertEquals(ReasoningEffort.PERSISTENT, transport.sentPromptParams.last().reasoningEffort)
        runOnIdle {
            store.selectEngineAndModel("codex", older)
            store.selectEffort(ReasoningEffort.PERSISTENT)
            assertEquals(ReasoningEffort.LOW, store.state.value.selectedEffort)
            assertEquals(levels.dropLast(1), store.state.value.availableEfforts.map(::effortToWire))
        }
    }
}
