package dev.lework

import dev.lework.platform.*
import dev.lework.protocol.*
import dev.lework.store.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class LastEngineModelTest {
    private val native = EngineModelSpec("shared", "Native", "sub_native")
    private val external = native.copy(providerId = "custom", efforts = listOf(ReasoningEffort.LOW))
    private val other = EngineModelSpec("other", "Other")
    private fun engine(id: String) = EngineInfo(
        id, id, EngineKind.CLI, EngineStatus(true, true), EngineCapabilities(true, true, true, true, true, true),
        models = listOf(native, external, other), defaultModel = native.id, defaultEffort = ReasoningEffort.HIGH,
    )

    @BeforeTest fun setup() = JvmPlatformTestHooks.reset()
    @AfterTest fun cleanup() = JvmPlatformTestHooks.reset()

    @Test fun explicitPicksSurviveEngineChangesHistoryAndRestart() = runTest {
        val transport = FakeHubTransport().apply {
            customEngines = listOf(engine("claude"), engine("codex"))
            sessions.add(SessionMeta(id = "old", engineId = "claude", model = native.id, providerId = native.providerId,
                cwd = "/workspace/lework", title = "Old", state = SessionState.IDLE, createdAt = 1, updatedAt = 1, lastSeq = 0))
        }
        fun connect() = ConsoleStore(backgroundScope, transport).also { it.bootstrapOrConnect(); runCurrent() }
        val store = connect()
        store.selectEngineAndModel("claude", external)
        store.selectEngineAndModel("codex", other)
        store.selectEngineAndModel("claude")
        assertEquals(external, store.state.value.selectedModelSpec)
        store.selectSession("old")
        runCurrent()
        assertEquals(native, store.state.value.selectedModelSpec)
        store.startNewDraftSession()
        assertEquals(external, store.state.value.selectedModelSpec)
        assertEquals(ReasoningEffort.LOW, store.state.value.selectedEffort)
        val restarted = connect()
        assertEquals(external, restarted.state.value.selectedModelSpec)
        restarted.selectEngineAndModel("codex")
        assertEquals(other, restarted.state.value.selectedModelSpec)
        restarted.selectEngineAndModel("codex", native)
        restarted.startNewDraftSession()
        assertEquals(native, restarted.state.value.selectedModelSpec)
        restarted.selectEngineAndModel("claude")
        restarted.sendPrompt("Use the remembered provider")
        runCurrent()
        val sent = transport.sentPromptParams.last()
        assertEquals(external.id, sent.modelId)
        assertEquals(external.providerId, sent.providerId)
    }

    @Test fun missingProviderFallsBackWithoutLosingTheExplicitChoice() {
        val choices = mapOf("claude" to SavedModelChoice(external.id, external.providerId))
        val state = ConsoleUiState(lastModelByEngine = decodeModelChoices(encodeModelChoices(choices)))
        val engine = engine("claude")
        assertEquals(native, state.modelForNewTask(engine.copy(models = listOf(native))))
        assertEquals(external, state.modelForNewTask(engine))
        assertTrue(decodeModelChoices(null).isEmpty())
        assertTrue(decodeModelChoices("bad json").isEmpty())
    }
}
