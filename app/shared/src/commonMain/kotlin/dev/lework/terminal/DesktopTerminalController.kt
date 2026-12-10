package dev.lework.terminal

import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.readTextFromClipboard
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.TerminalExitedNotification
import dev.lework.protocol.TerminalLaunchMode
import dev.lework.protocol.TerminalOpenParams
import dev.lework.protocol.TerminalOutputNotification
import dev.lework.protocol.TerminalSessionInfo
import dev.lework.protocol.TerminalTargetKind
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal const val DESKTOP_TERMINAL_MIN_HEIGHT_DP = 170f
internal const val DESKTOP_TERMINAL_DEFAULT_HEIGHT_DP = 290f
internal const val DESKTOP_TERMINAL_MAX_HEIGHT_FRACTION = 0.82f

internal data class TerminalTabItem(
    val localTabId: String,
    val hostId: String,
    val hostDisplayName: String,
    val terminalId: String,
    val sessionId: String?,
    val engineId: String?,
    val targetKind: TerminalTargetKind,
    val title: String,
    val dynamicTitle: String? = null,
    val cwd: String,
    val commandPreview: String? = null,
    val running: Boolean = true,
    val exitCode: Int? = null,
    val engineBusyFallback: Boolean = false,
) {
    val displayTitle: String
        get() = dynamicTitle?.takeIf { it.isNotBlank() } ?: title
}

internal data class DesktopTerminalUiState(
    val isOpen: Boolean = false,
    val isMaximized: Boolean = false,
    val dockHeightDp: Float = DESKTOP_TERMINAL_DEFAULT_HEIGHT_DP,
    val fontSizeSp: Float = 13f,
    val tabs: List<TerminalTabItem> = emptyList(),
    val activeTabId: String? = null,
    val opening: Boolean = false,
    val errorText: String? = null,
    val findOpen: Boolean = false,
    val findQuery: String = "",
    val findMatches: List<TerminalSearchMatch> = emptyList(),
    val activeFindIndex: Int = 0,
    val renderTick: Long = 0L,
) {
    val activeTab: TerminalTabItem?
        get() = activeTabId?.let { id -> tabs.firstOrNull { it.localTabId == id } } ?: tabs.lastOrNull()
}

internal class TerminalTabRuntime(
    val emulator: TerminalEmulator,
    var lastSeq: Int = 0,
    var scrollOffsetLines: Int = 0,
    var selectionStart: TerminalGridCoord? = null,
    var selectionEnd: TerminalGridCoord? = null,
) {
    val hasSelection: Boolean
        get() {
            val s = selectionStart
            val e = selectionEnd
            return s != null && e != null && s != e
        }

    fun clearSelection() {
        selectionStart = null
        selectionEnd = null
    }
}

internal class DesktopTerminalController(
    private val scope: CoroutineScope,
    private val store: ConsoleStore,
) {
    private val _state = MutableStateFlow(DesktopTerminalUiState())
    val state: StateFlow<DesktopTerminalUiState> = _state.asStateFlow()

    private val runtimes = LinkedHashMap<String, TerminalTabRuntime>()
    private val transportWatchers = LinkedHashMap<HubTransport, Job>()
    private var nextLocalTabCounter = 1
    private var preferredCols = 104
    private var preferredRows = 24
    private var openInFlightJob: Job? = null

    fun runtimeFor(localTabId: String?): TerminalTabRuntime? =
        localTabId?.let { runtimes[it] }

    fun toggleDock(consoleState: ConsoleUiState) {
        if (_state.value.isOpen) {
            _state.update { it.copy(isOpen = false, findOpen = false) }
        } else {
            openOrFocusForContext(consoleState)
        }
    }

    fun collapseDock() {
        _state.update { it.copy(isOpen = false, findOpen = false) }
    }

    fun toggleMaximized() {
        _state.update { it.copy(isMaximized = !it.isMaximized) }
    }

    fun updateDockHeightDp(nextHeightDp: Float, maxAllowedDp: Float) {
        val clamped = nextHeightDp.coerceIn(
            DESKTOP_TERMINAL_MIN_HEIGHT_DP,
            maxAllowedDp.coerceAtLeast(DESKTOP_TERMINAL_MIN_HEIGHT_DP),
        )
        _state.update { it.copy(dockHeightDp = clamped, isMaximized = false) }
    }

    fun adjustFontSize(deltaSp: Float) {
        _state.update { cur ->
            val next = if (deltaSp == 0f) 13f else (cur.fontSizeSp + deltaSp).coerceIn(10f, 22f)
            cur.copy(fontSizeSp = next, renderTick = cur.renderTick + 1L)
        }
    }

    fun dismissError() {
        _state.update { it.copy(errorText = null) }
    }

    /**
     * Opens the terminal dock and focuses an existing tab matching the active session (or workspace),
     * or automatically spawns the default terminal (`mode = AUTO`, which resumes the active session's
     * interactive engine CLI when idle, attaches live tmux if running, or falls back to workspace shell).
     */
    fun openOrFocusForContext(consoleState: ConsoleUiState) {
        val hostId = resolveContextHostId(consoleState)
        val activeSess = consoleState.activeSession?.takeIf { it.id == consoleState.activeSessionId }
        val targetCwd = resolveContextCwd(consoleState, activeSess)

        val existing = findMatchingTab(hostId = hostId, sessionId = activeSess?.id, cwd = targetCwd)
        if (existing != null) {
            _state.update {
                it.copy(
                    isOpen = true,
                    activeTabId = existing.localTabId,
                    errorText = null,
                )
            }
            recomputeFindMatches()
            return
        }

        _state.update { it.copy(isOpen = true, errorText = null) }
        launchNewTab(
            consoleState = consoleState,
            mode = TerminalLaunchMode.AUTO,
            reuseExisting = true,
        )
    }

    /**
     * Keeps the active terminal tab aligned when the user clicks a different conversation in the sidebar
     * while the terminal dock is already visible.
     */
    fun onActiveSessionChanged(consoleState: ConsoleUiState) {
        if (!_state.value.isOpen) return
        val hostId = resolveContextHostId(consoleState)
        val activeSess = consoleState.activeSession?.takeIf { it.id == consoleState.activeSessionId }
        val targetCwd = resolveContextCwd(consoleState, activeSess)
        val existing = findMatchingTab(hostId = hostId, sessionId = activeSess?.id, cwd = targetCwd)
        if (existing != null) {
            if (_state.value.activeTabId != existing.localTabId) {
                _state.update { it.copy(activeTabId = existing.localTabId, errorText = null) }
                recomputeFindMatches()
            }
        } else if (activeSess != null) {
            launchNewTab(
                consoleState = consoleState,
                mode = TerminalLaunchMode.AUTO,
                reuseExisting = true,
            )
        }
    }

    fun openFreshShellTab(consoleState: ConsoleUiState) {
        _state.update { it.copy(isOpen = true, errorText = null) }
        launchNewTab(
            consoleState = consoleState,
            mode = TerminalLaunchMode.SHELL,
            reuseExisting = false,
        )
    }

    fun openEngineTaskTab(consoleState: ConsoleUiState) {
        _state.update { it.copy(isOpen = true, errorText = null) }
        launchNewTab(
            consoleState = consoleState,
            mode = TerminalLaunchMode.ENGINE,
            reuseExisting = true,
        )
    }

    fun selectTab(localTabId: String) {
        if (_state.value.tabs.none { it.localTabId == localTabId }) return
        _state.update {
            it.copy(
                activeTabId = localTabId,
                errorText = null,
                renderTick = it.renderTick + 1L,
            )
        }
        recomputeFindMatches()
    }

    fun closeTab(localTabId: String) {
        val target = _state.value.tabs.firstOrNull { it.localTabId == localTabId } ?: return
        runtimes.remove(localTabId)
        _state.update { cur ->
            val remaining = cur.tabs.filterNot { it.localTabId == localTabId }
            val nextActive = when {
                remaining.isEmpty() -> null
                cur.activeTabId == localTabId -> remaining.last().localTabId
                else -> cur.activeTabId
            }
            cur.copy(
                tabs = remaining,
                activeTabId = nextActive,
                isOpen = if (remaining.isEmpty()) false else cur.isOpen,
                findOpen = if (remaining.isEmpty()) false else cur.findOpen,
                renderTick = cur.renderTick + 1L,
            )
        }
        recomputeFindMatches()

        val transport = store.transportForHost(target.hostId.ifBlank { null })
        scope.launch {
            try {
                transport.closeTerminal(target.terminalId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // ignore already closed remote terminal
            }
        }
    }

    fun sendInput(localTabId: String, data: String) {
        if (data.isEmpty()) return
        val tab = _state.value.tabs.firstOrNull { it.localTabId == localTabId } ?: return
        if (!tab.running) return
        val rt = runtimes[localTabId]
        if (rt != null && rt.scrollOffsetLines != 0) {
            rt.scrollOffsetLines = 0
            bumpRenderTick()
        }
        val transport = store.transportForHost(tab.hostId.ifBlank { null })
        scope.launch {
            try {
                transport.writeTerminal(tab.terminalId, data, isBase64 = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { it.copy(errorText = t.message ?: "终端写入失败") }
            }
        }
    }

    fun pasteFromClipboard(localTabId: String): Boolean {
        val raw = readTextFromClipboard() ?: return false
        if (raw.isEmpty()) return false
        val rt = runtimes[localTabId] ?: return false
        val payload = TerminalKeyEncoder.formatPastePayload(raw, rt.emulator.bracketedPasteMode)
        sendInput(localTabId, payload)
        return true
    }

    fun copySelectionToClipboard(localTabId: String): Boolean {
        val rt = runtimes[localTabId] ?: return false
        val start = rt.selectionStart ?: return false
        val end = rt.selectionEnd ?: return false
        if (start == end) return false
        val text = rt.emulator.extractText(start, end)
        if (text.isEmpty()) return false
        return copyTextToClipboard(text)
    }

    fun clearActiveScreen(localTabId: String) {
        val rt = runtimes[localTabId] ?: return
        rt.emulator.clearScrollbackAndScreen()
        rt.scrollOffsetLines = 0
        rt.clearSelection()
        recomputeFindMatches()
        bumpRenderTick()
        // Send Ctrl+L so interactive shells/TUIs redraw their prompt cleanly
        sendInput(localTabId, "\u000c")
    }

    fun updateGridSize(localTabId: String?, cols: Int, rows: Int) {
        val safeCols = cols.coerceIn(20, 400)
        val safeRows = rows.coerceIn(5, 200)
        preferredCols = safeCols
        preferredRows = safeRows
        if (localTabId == null) return
        val tab = _state.value.tabs.firstOrNull { it.localTabId == localTabId } ?: return
        val rt = runtimes[localTabId] ?: return
        if (rt.emulator.cols == safeCols && rt.emulator.rows == safeRows) return

        rt.emulator.resize(safeCols, safeRows)
        rt.scrollOffsetLines = rt.scrollOffsetLines.coerceIn(0, rt.emulator.scrollbackSize)
        recomputeFindMatches()
        bumpRenderTick()

        if (tab.running) {
            val transport = store.transportForHost(tab.hostId.ifBlank { null })
            scope.launch {
                try {
                    transport.resizeTerminal(tab.terminalId, safeCols, safeRows)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // ignore transient resize failure
                }
            }
        }
    }

    fun scrollByLines(localTabId: String, deltaUpLines: Int) {
        val rt = runtimes[localTabId] ?: return
        val maxScroll = rt.emulator.scrollbackSize
        val next = (rt.scrollOffsetLines + deltaUpLines).coerceIn(0, maxScroll)
        if (next != rt.scrollOffsetLines) {
            rt.scrollOffsetLines = next
            bumpRenderTick()
        }
    }

    fun scrollToOffset(localTabId: String, offsetFromBottom: Int) {
        val rt = runtimes[localTabId] ?: return
        val next = offsetFromBottom.coerceIn(0, rt.emulator.scrollbackSize)
        if (next != rt.scrollOffsetLines) {
            rt.scrollOffsetLines = next
            bumpRenderTick()
        }
    }

    fun updateSelection(localTabId: String, start: TerminalGridCoord?, end: TerminalGridCoord?) {
        val rt = runtimes[localTabId] ?: return
        if (rt.selectionStart != start || rt.selectionEnd != end) {
            rt.selectionStart = start
            rt.selectionEnd = end
            bumpRenderTick()
        }
    }

    // -----------------------------------------------------------------------
    // In-Terminal Full Scrollback Search (`⌘F`)
    // -----------------------------------------------------------------------

    fun openFind() {
        _state.update { it.copy(findOpen = true) }
        recomputeFindMatches(jumpToLatestMatch = true)
    }

    fun closeFind() {
        _state.update {
            it.copy(
                findOpen = false,
                findMatches = emptyList(),
                activeFindIndex = 0,
            )
        }
    }

    fun updateFindQuery(query: String) {
        _state.update { it.copy(findQuery = query) }
        recomputeFindMatches(jumpToLatestMatch = true)
    }

    fun navigateFindMatch(delta: Int) {
        val cur = _state.value
        if (cur.findMatches.isEmpty()) return
        val size = cur.findMatches.size
        val nextIdx = ((cur.activeFindIndex + delta) % size + size) % size
        _state.update { it.copy(activeFindIndex = nextIdx, renderTick = it.renderTick + 1L) }
        revealMatchInViewport(cur.activeTab?.localTabId, cur.findMatches[nextIdx])
    }

    private fun recomputeFindMatches(jumpToLatestMatch: Boolean = false) {
        val cur = _state.value
        val activeId = cur.activeTab?.localTabId
        val rt = activeId?.let { runtimes[it] }
        if (!cur.findOpen || cur.findQuery.isBlank() || rt == null) {
            if (cur.findMatches.isNotEmpty() || cur.activeFindIndex != 0) {
                _state.update { it.copy(findMatches = emptyList(), activeFindIndex = 0) }
            }
            return
        }
        val matches = rt.emulator.search(cur.findQuery, ignoreCase = true)
        val nextIdx = when {
            matches.isEmpty() -> 0
            jumpToLatestMatch -> matches.lastIndex
            else -> cur.activeFindIndex.coerceIn(0, matches.lastIndex)
        }
        _state.update {
            it.copy(
                findMatches = matches,
                activeFindIndex = nextIdx,
                renderTick = it.renderTick + 1L,
            )
        }
        if (jumpToLatestMatch && matches.isNotEmpty()) {
            revealMatchInViewport(activeId, matches[nextIdx])
        }
    }

    private fun revealMatchInViewport(localTabId: String?, match: TerminalSearchMatch) {
        val rt = localTabId?.let { runtimes[it] } ?: return
        val emu = rt.emulator
        val sbSize = emu.scrollbackSize
        val currentTopAbs = (sbSize - rt.scrollOffsetLines).coerceAtLeast(0)
        val currentBottomAbs = currentTopAbs + emu.rows - 1
        if (match.absoluteLine in currentTopAbs..currentBottomAbs) {
            return
        }
        val desiredTopAbs = (match.absoluteLine - emu.rows / 2).coerceIn(0, sbSize)
        rt.scrollOffsetLines = (sbSize - desiredTopAbs).coerceIn(0, sbSize)
        bumpRenderTick()
    }

    // -----------------------------------------------------------------------
    // Internal Lifecycle & Hub Stream Binding
    // -----------------------------------------------------------------------

    private fun launchNewTab(
        consoleState: ConsoleUiState,
        mode: TerminalLaunchMode,
        reuseExisting: Boolean,
    ) {
        val hostId = resolveContextHostId(consoleState)
        val hostDisplayName = consoleState.activeHostDisplayName
        val activeSess = consoleState.activeSession?.takeIf { it.id == consoleState.activeSessionId }
        val targetCwd = resolveContextCwd(consoleState, activeSess)
        val transport = store.transportForHost(hostId.ifBlank { null })
        ensureTransportWatched(transport)

        openInFlightJob?.cancel()
        _state.update { it.copy(opening = true, errorText = null) }

        openInFlightJob = scope.launch {
            try {
                val res = transport.openTerminal(
                    TerminalOpenParams(
                        sessionId = activeSess?.id,
                        cwd = targetCwd.ifBlank { null },
                        mode = mode,
                        cols = preferredCols,
                        rows = preferredRows,
                        reuseExisting = reuseExisting,
                    ),
                )
                installOpenedTerminal(
                    hostId = hostId,
                    hostDisplayName = hostDisplayName,
                    info = res.terminal,
                    replayDataBase64 = res.replayDataBase64,
                    replaySeq = res.replaySeq,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        opening = false,
                        errorText = t.message ?: "无法启动主机终端",
                    )
                }
            }
        }
    }

    private fun installOpenedTerminal(
        hostId: String,
        hostDisplayName: String,
        info: TerminalSessionInfo,
        replayDataBase64: String?,
        replaySeq: Int,
    ) {
        val existing = _state.value.tabs.firstOrNull {
            it.hostId == hostId && it.terminalId == info.terminalId
        }
        if (existing != null) {
            _state.update {
                it.copy(
                    opening = false,
                    activeTabId = existing.localTabId,
                    errorText = null,
                    renderTick = it.renderTick + 1L,
                )
            }
            recomputeFindMatches()
            return
        }

        val localTabId = "tab_${nextLocalTabCounter++}"
        lateinit var emulatorRef: TerminalEmulator
        val emulator = TerminalEmulator(
            initialCols = info.cols,
            initialRows = info.rows,
            onReplyToPty = { replySeq ->
                sendInput(localTabId, replySeq)
            },
            onTitleChanged = { oscTitle ->
                val clean = oscTitle.trim().take(80)
                _state.update { cur ->
                    cur.copy(
                        tabs = cur.tabs.map { tab ->
                            if (tab.localTabId == localTabId) tab.copy(dynamicTitle = clean.ifEmpty { null }) else tab
                        },
                    )
                }
            },
            onOsc52Copy = { text ->
                copyTextToClipboard(text)
            },
        )
        emulatorRef = emulator
        if (!replayDataBase64.isNullOrEmpty()) {
            emulatorRef.feedBase64(replayDataBase64)
        }
        runtimes[localTabId] = TerminalTabRuntime(
            emulator = emulatorRef,
            lastSeq = replaySeq,
        )

        val item = TerminalTabItem(
            localTabId = localTabId,
            hostId = hostId,
            hostDisplayName = hostDisplayName,
            terminalId = info.terminalId,
            sessionId = info.sessionId,
            engineId = info.engineId,
            targetKind = info.targetKind,
            title = info.title,
            cwd = info.cwd,
            commandPreview = info.commandPreview,
            running = info.running,
            exitCode = info.exitCode,
            engineBusyFallback = info.engineBusyFallback == true,
        )
        _state.update { cur ->
            cur.copy(
                opening = false,
                tabs = cur.tabs + item,
                activeTabId = localTabId,
                errorText = null,
                renderTick = cur.renderTick + 1L,
            )
        }
        recomputeFindMatches()
    }

    private fun ensureTransportWatched(transport: HubTransport) {
        val activeJob = transportWatchers[transport]
        if (activeJob?.isActive == true) return
        transportWatchers[transport] = scope.launch {
            launch {
                transport.terminalOutputs.collect { note ->
                    onTerminalOutput(note)
                }
            }
            launch {
                transport.terminalExits.collect { note ->
                    onTerminalExited(note)
                }
            }
        }
    }

    private fun onTerminalOutput(note: TerminalOutputNotification) {
        val matchingTabs = _state.value.tabs.filter { it.terminalId == note.terminalId }
        if (matchingTabs.isEmpty()) return
        var activeMutated = false
        val currentActiveId = _state.value.activeTab?.localTabId
        for (tab in matchingTabs) {
            val rt = runtimes[tab.localTabId] ?: continue
            if (note.seq > 0 && note.seq <= rt.lastSeq) continue
            val prevScrollback = rt.emulator.scrollbackSize
            rt.emulator.feedBase64(note.dataBase64)
            rt.lastSeq = note.seq
            // Preserve user's reading viewport if they scrolled up into scrollback
            if (rt.scrollOffsetLines > 0) {
                val added = (rt.emulator.scrollbackSize - prevScrollback).coerceAtLeast(0)
                rt.scrollOffsetLines = (rt.scrollOffsetLines + added).coerceAtMost(rt.emulator.scrollbackSize)
            }
            if (tab.localTabId == currentActiveId) {
                activeMutated = true
            }
        }
        if (activeMutated) {
            if (_state.value.findOpen && _state.value.findQuery.isNotBlank()) {
                recomputeFindMatches(jumpToLatestMatch = false)
            } else {
                bumpRenderTick()
            }
        }
    }

    private fun onTerminalExited(note: TerminalExitedNotification) {
        val matchingIds = _state.value.tabs
            .filter { it.terminalId == note.terminalId }
            .map { it.localTabId }
            .toSet()
        if (matchingIds.isEmpty()) return
        val exitSuffix = "\r\n\u001b[2m[进程已退出" +
            (note.exitCode?.let { " · 退出码 $it" } ?: "") +
            "]\u001b[0m\r\n"
        for (id in matchingIds) {
            runtimes[id]?.emulator?.feedText(exitSuffix)
        }
        _state.update { cur ->
            cur.copy(
                tabs = cur.tabs.map { tab ->
                    if (tab.localTabId in matchingIds) {
                        tab.copy(running = false, exitCode = note.exitCode)
                    } else {
                        tab
                    }
                },
                renderTick = cur.renderTick + 1L,
            )
        }
    }

    private fun findMatchingTab(hostId: String, sessionId: String?, cwd: String): TerminalTabItem? {
        val candidates = _state.value.tabs.filter { it.hostId == hostId && it.running }
        if (sessionId != null) {
            return candidates.firstOrNull {
                it.sessionId == sessionId &&
                    (it.targetKind == TerminalTargetKind.ENGINE_CLI || it.targetKind == TerminalTargetKind.TMUX_ATTACH)
            } ?: candidates.firstOrNull { it.sessionId == sessionId }
        }
        return candidates.firstOrNull { it.sessionId == null && (cwd.isBlank() || it.cwd == cwd) }
    }

    private fun resolveContextHostId(consoleState: ConsoleUiState): String =
        consoleState.effectiveActiveHostId ?: consoleState.hub?.id.orEmpty()

    private fun resolveContextCwd(consoleState: ConsoleUiState, activeSess: SessionMeta?): String =
        activeSess?.worktree?.worktreePath?.takeIf { it.isNotBlank() }
            ?: activeSess?.cwd?.takeIf { it.isNotBlank() }
            ?: consoleState.selectedWorkspacePath

    private fun bumpRenderTick() {
        _state.update { it.copy(renderTick = it.renderTick + 1L) }
    }
}
