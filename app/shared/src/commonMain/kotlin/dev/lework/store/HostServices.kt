package dev.lework.store

import dev.lework.protocol.*
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HostServiceFeedback(
    val providersBusy: Boolean = false,
    val providerProbingId: String? = null,
    val providerDraftProbeResult: ProviderInfo? = null,
    val providerActionError: String? = null,
    val providerActionNotice: String? = null,
    val browserBusy: Boolean = false,
    val browserActionError: String? = null,
    val browserActionNotice: String? = null,
) {
    fun clearProvider() = copy(providerDraftProbeResult = null, providerActionError = null, providerActionNotice = null)
    fun clearBrowser() = copy(browserActionError = null, browserActionNotice = null)
}

// The settings selection can differ from the workspace for the whole lifetime of an RPC.
internal class HostServices(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ConsoleUiState>,
    private val pool: MultiHostConnectionPool,
) {
    private fun feedback(id: String, change: HostServiceFeedback.() -> HostServiceFeedback) {
        state.update { s ->
            if (id !in s.connectedHosts) return@update s
            val next = (s.serviceFeedback[id] ?: HostServiceFeedback()).change()
            s.copy(serviceFeedback = s.serviceFeedback + (id to next))
        }
    }

    fun clearProviderFeedback(id: String) = feedback(id) { clearProvider() }
    fun clearBrowserFeedback(id: String) = feedback(id) { clearBrowser() }

    fun clearFeedback() {
        state.update { s ->
            s.copy(serviceFeedback = s.serviceFeedback.mapValues { it.value.clearProvider().clearBrowser() })
        }
    }

    private fun transport(id: String): HubTransport? {
        val host = state.value.connectedHosts[id] ?: return null
        if (!host.isOnline || host.viewerRole != ViewerRole.OWNER) return null
        return pool.transportFor(id)
    }

    private fun providerAction(
        id: String,
        error: String,
        probing: String? = null,
        onSuccess: () -> Unit = {},
        request: suspend (HubTransport) -> ProviderChange,
    ) {
        val rpc = transport(id) ?: return
        feedback(id) { clearProvider().copy(providersBusy = probing == null, providerProbingId = probing) }
        scope.launch {
            val result = try {
                if (transport(id) !== rpc) return@launch
                request(rpc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (pool.transportFor(id) === rpc) feedback(id) {
                    copy(providersBusy = false, providerProbingId = null, providerActionError = e.message ?: error)
                }
                return@launch
            }
            if (pool.transportFor(id) !== rpc) return@launch
            state.update { s ->
                val host = s.connectedHosts[id] ?: return@update s
                val info = (s.serviceFeedback[id] ?: HostServiceFeedback()).copy(
                    providersBusy = false, providerProbingId = null,
                    providerDraftProbeResult = result.draft, providerActionNotice = result.notice,
                )
                val next = s.copy(serviceFeedback = s.serviceFeedback + (id to info))
                val providers = result.providers ?: return@update next // Testing a draft never replaces saved models.
                val engines = result.engines.ifEmpty { host.engines }
                val updated = next.copy(connectedHosts = s.connectedHosts + (id to host.copy(
                    providers = providers, engines = engines,
                )))
                if (s.workspaceOwnerId != id) return@update updated
                val engine = engines.firstOrNull { it.id == s.selectedEngineId }
                val stillValid = engine?.models?.any {
                    it.id == s.selectedModelId && it.providerId == s.selectedProviderId
                } == true
                val replaceDraftModel = !stillValid && s.activeSessionId == null
                val fallback = if (replaceDraftModel) s.modelForNewTask(engine) else null
                updated.copy(
                    providers = providers, engines = engines,
                    selectedProviderId = if (replaceDraftModel) fallback?.providerId else s.selectedProviderId,
                    selectedModelId = if (replaceDraftModel) fallback?.id else s.selectedModelId,
                    selectedEffort = fallback.compatibleEffort(s.selectedEffort),
                )
            }
            onSuccess()
        }
    }

    private data class ProviderChange(
        val providers: List<ProviderInfo>? = null,
        val engines: List<EngineInfo> = emptyList(),
        val notice: String? = null,
        val draft: ProviderInfo? = null,
    )

    fun refreshProviders(id: String, providerId: String?) = providerAction(id, "刷新模型服务失败", providerId) { rpc ->
        val res = rpc.probeProvider(providerId = providerId)
        val label = res.provider?.let { p ->
            if (p.healthy) "已刷新 ${p.name}，发现 ${p.models.size} 个可用模型"
            else "${p.name} 未就绪，${p.error ?: "请检查服务状态与密钥"}"
        } ?: "已刷新模型服务列表"
        ProviderChange(res.providers, res.engines, label)
    }

    fun probeProviderDraft(id: String, input: ProviderConfigInput) =
        providerAction(id, "连接测试失败", input.id ?: "draft") { rpc ->
            ProviderChange(draft = rpc.probeProvider(provider = input).provider)
        }

    fun upsertProvider(id: String, input: ProviderConfigInput, onSuccess: () -> Unit) =
        providerAction(id, "保存模型服务失败", onSuccess = onSuccess) { rpc ->
            val res = rpc.upsertProvider(input)
            val p = res.provider
            val summary = when {
                !p.enabled -> "已停用模型服务「${p.name}」"
                !p.healthy -> "已保存「${p.name}」（当前离线，${p.error ?: "暂不可连接"}）"
                p.selectedModels.isNotEmpty() -> "已保存「${p.name}」，已选 ${p.selectedModels.size} / ${p.models.size} 个模型"
                else -> "已保存「${p.name}」，可用 ${p.models.size} 个模型"
            }
            ProviderChange(res.providers, res.engines, summary)
        }

    fun removeProvider(id: String, providerId: String) = providerAction(id, "移除模型服务失败") { rpc ->
        val name = state.value.connectedHosts[id]?.providers?.firstOrNull { it.id == providerId }?.name ?: providerId
        val res = rpc.removeProvider(providerId)
        ProviderChange(res.providers, res.engines, "已移除模型服务「$name」")
    }

    private fun browserAction(
        id: String,
        error: String,
        onSuccess: () -> Unit = {},
        request: suspend (HubTransport) -> Pair<BrowserStateResult, String>,
    ) {
        val rpc = transport(id) ?: return
        feedback(id) { clearBrowser().copy(browserBusy = true) }
        scope.launch {
            val (next, notice) = try {
                if (transport(id) !== rpc) return@launch
                request(rpc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (pool.transportFor(id) === rpc) feedback(id) {
                    copy(browserBusy = false, browserActionError = e.message ?: error)
                }
                return@launch
            }
            if (pool.transportFor(id) !== rpc) return@launch
            browserUpdated(id, next)
            feedback(id) { copy(browserBusy = false, browserActionNotice = notice) }
            onSuccess()
        }
    }

    fun browserUpdated(id: String, browser: BrowserStateResult) {
        state.update { s ->
            val host = s.connectedHosts[id] ?: return@update s
            s.copy(
                connectedHosts = s.connectedHosts + (id to host.copy(browserState = browser)),
                browserState = if (s.workspaceOwnerId == id) browser else s.browserState,
            )
        }
    }

    fun refreshBrowser(id: String, forceRefresh: Boolean = true) = browserAction(id, "检测浏览器工具失败") { rpc ->
        val next = rpc.listBrowser(forceRefresh = forceRefresh)
        val count = next.providers.count { it.ready }
        next to if (count > 0) "已检测到 $count 个可用浏览器工具"
        else "主机暂未检测到已安装的浏览器工具，可安装 Ego Lite / Browser-Use 或添加自定义 MCP 工具"
    }

    fun selectBrowser(id: String, enabled: Boolean, providerId: String?) = browserAction(id, "切换浏览器工具失败") { rpc ->
        val next = rpc.selectBrowser(enabled = enabled, providerId = providerId)
        val name = next.providers.firstOrNull { it.id == next.activeProviderId }?.name
        next to when {
            !next.enabled -> "已关闭浏览器能力（新会话不再注入浏览器工具）"
            name != null -> "已启用浏览器工具「$name」（对已开启会话即时生效）"
            else -> "已更新浏览器能力设置"
        }
    }

    fun upsertCustomBrowser(id: String, input: BrowserCustomProviderInput, onSuccess: () -> Unit) =
        browserAction(id, "保存自定义浏览器工具失败", onSuccess) { rpc ->
            val res = rpc.upsertCustomBrowser(input)
            val p = res.provider
            res.state to if (p.ready) "已保存浏览器工具「${p.name}」并检测可用"
            else "已保存「${p.name}」，但当前不可用，${p.error ?: p.detail ?: "请检查配置"}"
        }

    fun removeCustomBrowser(id: String, providerId: String) = browserAction(id, "移除自定义浏览器工具失败") { rpc ->
        val providers = state.value.connectedHosts[id]?.browserState?.providers
        val name = providers?.firstOrNull { it.id == providerId }?.name ?: providerId
        rpc.removeCustomBrowser(providerId) to "已移除自定义浏览器工具「$name」"
    }
}

internal val ConsoleUiState.workspaceOwnerId get() = topLevelWorkspaceHostId ?: effectiveActiveHostId
