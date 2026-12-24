package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.transport.RpcCallException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ModeSwitchFeedbackTest {

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    private fun agyEngine(withModels: Boolean = true): EngineInfo = EngineInfo(
        id = "agy",
        displayName = "Google Antigravity (AGY)",
        kind = EngineKind.CLI,
        status = EngineStatus(installed = true, ready = true, authStatus = "authenticated"),
        capabilities = EngineCapabilities(
            permissions = true,
            images = true,
            modelSwitch = true,
            modes = true,
            history = true,
            cancel = true,
        ),
        models = if (withModels) {
            listOf(
                EngineModelSpec(
                    id = "gemini-4-carbon",
                    name = "Gemini Carbon",
                    efforts = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
                    defaultEffort = ReasoningEffort.HIGH,
                ),
            )
        } else {
            emptyList()
        },
        defaultModel = if (withModels) "gemini-4-carbon" else null,
        defaultMode = SessionMode.AUTO,
        supportedModes = listOf(SessionMode.AUTO, SessionMode.DEFAULT, SessionMode.BYPASS_PERMISSIONS),
    )

    @Test
    fun rejectedModeSwitchRollsBackSelectionAndShowsHumanReadableNotice() = runTest {
        val sess = SessionMeta(
            id = "sess_mode_reject",
            engineId = "agy",
            cwd = "/project",
            title = "AGY Session",
            state = SessionState.IDLE,
            createdAt = 1L,
            updatedAt = 2L,
            lastSeq = 0,
            model = "gemini-4-carbon",
            reasoningEffort = ReasoningEffort.HIGH,
            mode = SessionMode.DEFAULT,
        )
        val transport = FakeHubTransport().apply {
            enginesOverride = listOf(agyEngine())
            sessions.add(sess)
            setSessionModelHandler = { params ->
                if (params.mode == SessionMode.AUTO) {
                    throw RpcCallException(
                        ErrorCode.INTERNAL,
                        "Auto mode is not available: it needs the OS terminal sandbox and may not be rolled out to you yet",
                    )
                }
                null
            }
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sess.id)
            runCurrent()
            assertEquals(SessionMode.DEFAULT, store.state.value.selectedMode)

            store.selectMode(SessionMode.AUTO)
            runCurrent()

            assertEquals(SessionMode.DEFAULT, store.state.value.selectedMode)
            assertEquals(SessionMode.DEFAULT, store.state.value.activeSession?.mode)
            val notice = store.state.value.promptNoticeText
            assertNotNull(notice)
            assertTrue(notice.contains("暂不支持自动模式"), "Unexpected notice: $notice")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun selectModeWithoutModelFallsBackToSetSessionModeAndHandlesFailure() = runTest {
        val sess = SessionMeta(
            id = "sess_mode_only",
            engineId = "agy",
            cwd = "/project",
            title = "No Model Session",
            state = SessionState.IDLE,
            createdAt = 1L,
            updatedAt = 2L,
            lastSeq = 0,
            model = null,
            mode = SessionMode.DEFAULT,
        )
        var shouldFail = true
        val transport = FakeHubTransport().apply {
            enginesOverride = listOf(agyEngine(withModels = false))
            sessions.add(sess)
            setSessionModeHandler = { _, mode ->
                if (shouldFail && mode == SessionMode.AUTO) {
                    throw RpcCallException(ErrorCode.INVALID_PARAMS, "模式暂不可用")
                }
                null
            }
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sess.id)
            runCurrent()

            store.selectMode(SessionMode.AUTO)
            runCurrent()
            assertEquals(listOf(sess.id to SessionMode.AUTO), transport.setModeCalls)
            assertEquals(SessionMode.DEFAULT, store.state.value.selectedMode)
            assertEquals("切换执行模式失败：模式暂不可用", store.state.value.promptNoticeText)

            shouldFail = false
            store.selectMode(SessionMode.BYPASS_PERMISSIONS)
            runCurrent()
            assertEquals(SessionMode.BYPASS_PERMISSIONS, store.state.value.selectedMode)
            assertEquals(SessionMode.BYPASS_PERMISSIONS, store.state.value.activeSession?.mode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun supersededModeFailureDoesNotOverwriteNewerSelectionAndTransientErrorKeepsOptimisticState() = runTest {
        val sess = SessionMeta(
            id = "sess_mode_race",
            engineId = "agy",
            cwd = "/project",
            title = "Race Session",
            state = SessionState.IDLE,
            createdAt = 1L,
            updatedAt = 2L,
            lastSeq = 0,
            model = "gemini-4-carbon",
            reasoningEffort = ReasoningEffort.HIGH,
            mode = SessionMode.DEFAULT,
        )
        val firstGate = CompletableDeferred<Unit>()
        var callCount = 0
        val transport = FakeHubTransport().apply {
            enginesOverride = listOf(agyEngine())
            sessions.add(sess)
            setSessionModelHandler = { params ->
                callCount += 1
                when (callCount) {
                    1 -> {
                        firstGate.await()
                        throw RpcCallException(ErrorCode.INVALID_PARAMS, "stale failure")
                    }
                    2 -> null
                    else -> throw IllegalStateException("offline socket")
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sess.id)
            runCurrent()

            // Start switch #1 (suspended) then immediately supersede with switch #2 (Turbo)
            store.selectMode(SessionMode.AUTO)
            store.selectMode(SessionMode.BYPASS_PERMISSIONS)
            runCurrent()
            firstGate.complete(Unit)
            runCurrent()

            assertEquals(SessionMode.BYPASS_PERMISSIONS, store.state.value.selectedMode)
            assertNull(store.state.value.promptNoticeText)

            // Switch #3 fails with a non-RPC transient network error -> keep optimistic selection silently.
            store.selectMode(SessionMode.DEFAULT)
            runCurrent()
            assertEquals(SessionMode.DEFAULT, store.state.value.selectedMode)
            assertNull(store.state.value.promptNoticeText)
        } finally {
            scope.cancel()
        }
    }
}
