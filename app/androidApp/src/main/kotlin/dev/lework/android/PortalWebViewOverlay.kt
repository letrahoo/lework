package dev.lework.android

import android.annotation.SuppressLint
import android.net.Uri
import android.net.http.SslError
import android.os.Message
import android.webkit.CookieManager
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import dev.lework.store.EmbeddedPortalNavigation
import android.webkit.HttpAuthHandler
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import dev.lework.platform.AndroidPlatformRuntime
import dev.lework.platform.AndroidPortalProxyInfo
import dev.lework.platform.InAppPortalRequest
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume

private val PortalBgDim = Color(0xFF1E2326)
private val PortalBg1 = Color(0xFF272E33)
private val PortalBg2 = Color(0xFF2E383C)
private val PortalBorder = Color(0xFF414B50)
private val PortalFg = Color(0xFFD3C6AA)
private val PortalMuted = Color(0xFF9DA9A0)
private val PortalAqua = Color(0xFF83C092)
private val PortalGreen = Color(0xFFA7C080)
private val PortalRed = Color(0xFFE67E80)

private sealed interface PortalProxySetupState {
    data object Preparing : PortalProxySetupState
    data class Ready(
        val proxyInfo: AndroidPortalProxyInfo?,
        val proxyApplied: Boolean,
    ) : PortalProxySetupState
    data class Failed(val message: String) : PortalProxySetupState
}

private suspend fun applyAndroidWebViewProxy(
    proxyConfig: ProxyConfig,
    executor: Executor,
): Unit = suspendCancellableCoroutine { cont ->
    ProxyController.getInstance().setProxyOverride(
        proxyConfig,
        executor,
        Runnable {
            if (cont.isActive) cont.resume(Unit)
        },
    )
}

private const val PORTAL_PROXY_REALM = "Lework Portal Proxy"

private fun isLoopbackProxyAuthHost(host: String?, expectedPort: Int): Boolean {
    val trimmed = host?.trim()?.lowercase().orEmpty()
    if (trimmed.isEmpty()) return false
    val hostOnly: String
    val portPart: Int?
    if (trimmed.startsWith("[")) {
        val close = trimmed.indexOf(']')
        if (close <= 1) return false
        hostOnly = trimmed.substring(1, close)
        val rest = trimmed.substring(close + 1)
        portPart = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() else null
    } else {
        val colon = trimmed.indexOf(':')
        if (colon > 0 && colon == trimmed.lastIndexOf(':')) {
            hostOnly = trimmed.substring(0, colon)
            portPart = trimmed.substring(colon + 1).toIntOrNull()
        } else {
            hostOnly = trimmed
            portPart = null
        }
    }
    val isLoopback = hostOnly == "127.0.0.1" || hostOnly == "localhost" || hostOnly == "::1"
    if (!isLoopback) return false
    return portPart == null || expectedPort <= 0 || portPart == expectedPort
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun PortalWebViewOverlay(
    request: InAppPortalRequest,
    onDismiss: () -> Unit,
    onOpenExternal: (String) -> Unit,
) {
    val context = LocalContext.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }

    val profileName = remember(request) { "portal-" + java.util.UUID.randomUUID() }
    var setupState by remember(request) { mutableStateOf<PortalProxySetupState>(PortalProxySetupState.Preparing) }
    var webViewRef by remember(request) { mutableStateOf<WebView?>(null) }
    var pageTitle by remember(request) { mutableStateOf(request.title) }
    var currentUrl by remember(request) { mutableStateOf(request.url) }
    var loadProgress by remember(request) { mutableStateOf(0) }
    var canGoBack by remember(request) { mutableStateOf(false) }
    var canGoForward by remember(request) { mutableStateOf(false) }
    var pageError by remember(request) { mutableStateOf<String?>(null) }
    var retryCounter by remember(request) { mutableStateOf(0) }

    BackHandler(enabled = true) {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onDismiss()
        }
    }

    LaunchedEffect(request, retryCounter) {
        pageError = null
        if (request.embeddedOnly && !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            setupState = PortalProxySetupState.Failed("请更新系统 WebView 以使用独立登录窗口")
            return@LaunchedEffect
        }
        if (!request.useTailnetProxy) {
            setupState = PortalProxySetupState.Ready(proxyInfo = null, proxyApplied = false)
            return@LaunchedEffect
        }
        setupState = PortalProxySetupState.Preparing
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            setupState = PortalProxySetupState.Failed("当前系统 WebView 版本过低，暂不支持应用内内网代理，请更新系统 WebView")
            return@LaunchedEffect
        }
        val supportsReverseBypass = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE_REVERSE_BYPASS)
        val info = AndroidPlatformRuntime.configurePortalProxy(
            rules = request.proxyRules,
            allowPublicPassthrough = !request.embeddedOnly && !supportsReverseBypass,
        )
        if (!info.running || info.port <= 0 || info.username.isNullOrBlank() || info.password.isNullOrBlank()) {
            val detail = info.error?.takeIf { it.isNotBlank() } ?: "本地内网通道未就绪，请先确认内嵌 Tailscale 已连接"
            setupState = PortalProxySetupState.Failed(detail)
            return@LaunchedEffect
        }
        val builder = ProxyConfig.Builder()
            .addProxyRule("127.0.0.1:${info.port}")
        if (supportsReverseBypass) {
            val hosts = request.proxyRules.map { it.host.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
            for (h in hosts) {
                builder.addBypassRule(h)
            }
            builder.setReverseBypassEnabled(true)
        }
        val applied = runCatching {
            applyAndroidWebViewProxy(builder.build(), mainExecutor)
            true
        }.getOrElse { err ->
            setupState = PortalProxySetupState.Failed(err.message ?: "配置应用内代理失败")
            false
        }
        if (applied) {
            setupState = PortalProxySetupState.Ready(proxyInfo = info, proxyApplied = true)
        }
    }

    DisposableEffect(request) {
        onDispose {
            runCatching {
                webViewRef?.apply {
                    stopLoading()
                    if (request.embeddedOnly && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                        runCatching { WebViewCompat.getProfile(this).cookieManager.removeAllCookies(null) }
                    }
                    destroy()
                }
            }
            webViewRef = null
            if (request.embeddedOnly && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                runCatching { ProfileStore.getInstance().deleteProfile(profileName) }
            }
            if (request.useTailnetProxy && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                runCatching {
                    ProxyController.getInstance().clearProxyOverride(mainExecutor) {}
                }
            }
        }
    }

    val currentHostLabel = remember(currentUrl) {
        runCatching { Uri.parse(currentUrl).host.orEmpty() }.getOrDefault("")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PortalBgDim)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top navigation chrome (high-contrast Everforest Dark)
        Surface(
            color = PortalBg1,
            border = BorderStroke(0.5.dp, PortalBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PortalChromeAction(
                        label = "✕",
                        contentDescription = "关闭",
                        enabled = true,
                        onClick = onDismiss,
                    )
                    PortalChromeAction(
                        label = "←",
                        contentDescription = "后退",
                        enabled = canGoBack,
                        onClick = { webViewRef?.goBack() },
                    )
                    PortalChromeAction(
                        label = "→",
                        contentDescription = "前进",
                        enabled = canGoForward,
                        onClick = { webViewRef?.goForward() },
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = pageTitle.ifBlank { request.title },
                                color = PortalFg,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (request.useTailnetProxy) {
                                Surface(
                                    color = PortalBg2,
                                    shape = RoundedCornerShape(4.dp),
                                    border = BorderStroke(0.75.dp, PortalAqua.copy(alpha = 0.5f)),
                                ) {
                                    Text(
                                        text = "内网直连",
                                        color = PortalAqua,
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                        if (currentHostLabel.isNotBlank()) {
                            Text(
                                text = currentHostLabel,
                                color = PortalMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    PortalChromeAction(
                        label = "↻",
                        contentDescription = "刷新",
                        enabled = webViewRef != null,
                        onClick = {
                            pageError = null
                            webViewRef?.reload()
                        },
                    )
                    if (!request.embeddedOnly) PortalChromeAction(
                        label = "↗",
                        contentDescription = "在浏览器中打开",
                        enabled = true,
                        onClick = { onOpenExternal(currentUrl.ifBlank { request.url }) },
                    )
                }
                if (loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        color = PortalGreen,
                        trackColor = PortalBg2,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                    )
                }
            }
        }

        // Main content
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when (val cur = setupState) {
                is PortalProxySetupState.Preparing -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(
                            color = PortalGreen,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(28.dp),
                        )
                        Text(
                            text = "正在建立内网加密通道…",
                            color = PortalFg,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                is PortalProxySetupState.Failed -> {
                    PortalErrorPane(
                        title = "无法打开「${request.title}」",
                        detail = cur.message,
                        onRetry = { retryCounter++ },
                        onOpenExternal = if (request.embeddedOnly) null else ({ onOpenExternal(request.url) }),
                    )
                }
                is PortalProxySetupState.Ready -> {
                    val proxyInfo = cur.proxyInfo
                    key(request.url, retryCounter) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    if (request.embeddedOnly) {
                                        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) ||
                                            runCatching { WebViewCompat.setProfile(this, profileName) }.isFailure
                                        ) {
                                            post { setupState = PortalProxySetupState.Failed("独立登录窗口创建失败，请重试") }
                                            return@apply
                                        }
                                        setOnLongClickListener { true }
                                    }
                                    setBackgroundColor(android.graphics.Color.parseColor("#1E2326"))
                                    settings.apply {
                                        javaScriptEnabled = true
                                        domStorageEnabled = true
                                        allowFileAccess = false
                                        allowContentAccess = false
                                        setSupportMultipleWindows(true)
                                        javaScriptCanOpenWindowsAutomatically = !request.embeddedOnly
                                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                        useWideViewPort = true
                                        loadWithOverviewMode = true
                                    }
                                    val currentWebView = this
                                    val cookies = if (request.embeddedOnly) {
                                        WebViewCompat.getProfile(this).cookieManager
                                    } else CookieManager.getInstance()
                                    cookies.apply {
                                        setAcceptCookie(true)
                                        setAcceptThirdPartyCookies(currentWebView, !request.embeddedOnly)
                                    }

                                    var proxyAuthRetries = 0
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(
                                            view: WebView,
                                            req: WebResourceRequest,
                                        ): Boolean {
                                            val uri = req.url ?: return true
                                            if (request.embeddedOnly) {
                                                if (!req.isForMainFrame || req.method != "GET") return true
                                                val target = uri.toString()
                                                if (target == request.url) return false
                                                if (EmbeddedPortalNavigation.isAuthentication(request.url, target)) {
                                                    onOpenExternal(target)
                                                }
                                                return true
                                            }
                                            val scheme = uri.scheme?.lowercase().orEmpty()
                                            if (scheme == "https") {
                                                return false
                                            }
                                            if (scheme == "http") {
                                                // Only allow loopback or explicit non-private navigation via external browser
                                                onOpenExternal(uri.toString())
                                                return true
                                            }
                                            if (scheme == "mailto" || scheme == "tel") {
                                                onOpenExternal(uri.toString())
                                            }
                                            return true
                                        }

                                        override fun onReceivedHttpAuthRequest(
                                            view: WebView,
                                            handler: HttpAuthHandler,
                                            host: String,
                                            realm: String,
                                        ) {
                                            val user = proxyInfo?.username
                                            val pass = proxyInfo?.password
                                            if (proxyInfo != null &&
                                                !user.isNullOrBlank() &&
                                                !pass.isNullOrBlank() &&
                                                isLoopbackProxyAuthHost(host, proxyInfo.port) &&
                                                realm == PORTAL_PROXY_REALM &&
                                                proxyAuthRetries < 3
                                            ) {
                                                proxyAuthRetries++
                                                handler.proceed(user, pass)
                                            } else {
                                                handler.cancel()
                                            }
                                        }

                                        override fun onReceivedSslError(
                                            view: WebView,
                                            handler: SslErrorHandler,
                                            error: SslError,
                                        ) {
                                            handler.cancel()
                                            pageError = "HTTPS 证书校验未通过（${error.url}），已中止连接以保护安全"
                                        }

                                        override fun onReceivedError(
                                            view: WebView,
                                            req: WebResourceRequest,
                                            error: WebResourceError,
                                        ) {
                                            if (req.isForMainFrame) {
                                                pageError = "页面加载失败：${error.description}"
                                            }
                                        }

                                        override fun onPageFinished(view: WebView, url: String?) {
                                            proxyAuthRetries = 0
                                            if (!url.isNullOrBlank()) currentUrl = url
                                            canGoBack = view.canGoBack()
                                            canGoForward = view.canGoForward()
                                            val t = view.title?.trim()
                                            if (!t.isNullOrBlank() && !t.startsWith("http", ignoreCase = true)) {
                                                pageTitle = t
                                            }
                                        }
                                    }

                                    webChromeClient = object : WebChromeClient() {
                                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                                            loadProgress = newProgress
                                            canGoBack = view.canGoBack()
                                            canGoForward = view.canGoForward()
                                        }

                                        override fun onReceivedTitle(view: WebView, title: String?) {
                                            val clean = title?.trim()
                                            if (!clean.isNullOrBlank() && !clean.startsWith("http", ignoreCase = true)) {
                                                pageTitle = clean
                                            }
                                        }

                                        override fun onCreateWindow(
                                            view: WebView,
                                            isDialog: Boolean,
                                            isUserGesture: Boolean,
                                            resultMsg: Message?,
                                        ): Boolean {
                                            if (request.embeddedOnly) return false
                                            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                            val probe = WebView(view.context)
                                            probe.webViewClient = object : WebViewClient() {
                                                override fun shouldOverrideUrlLoading(
                                                    v: WebView,
                                                    req: WebResourceRequest,
                                                ): Boolean {
                                                    val target = req.url?.toString()?.trim().orEmpty()
                                                    if (target.startsWith("https://", ignoreCase = true)) {
                                                        view.loadUrl(target)
                                                    } else if (target.startsWith("http://", ignoreCase = true) ||
                                                        target.startsWith("mailto:", ignoreCase = true) ||
                                                        target.startsWith("tel:", ignoreCase = true)
                                                    ) {
                                                        onOpenExternal(target)
                                                    }
                                                    v.destroy()
                                                    return true
                                                }
                                            }
                                            transport.webView = probe
                                            resultMsg.sendToTarget()
                                            return true
                                        }
                                    }

                                    webViewRef = this
                                    loadUrl(request.url)
                                }
                            },
                        )
                    }

                    val err = pageError
                    if (!err.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(PortalBgDim.copy(alpha = 0.96f)),
                        ) {
                            PortalErrorPane(
                                title = "页面加载遇到问题",
                                detail = err,
                                onRetry = {
                                    pageError = null
                                    webViewRef?.reload() ?: run { retryCounter++ }
                                },
                                onOpenExternal = if (request.embeddedOnly) null else ({ onOpenExternal(currentUrl.ifBlank { request.url }) }),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PortalChromeAction(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (enabled) PortalFg else PortalMuted.copy(alpha = 0.35f),
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun BoxScope.PortalErrorPane(
    title: String,
    detail: String,
    onRetry: () -> Unit,
    onOpenExternal: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .align(Alignment.Center)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = title,
            color = PortalRed,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = detail,
            color = PortalMuted,
            fontSize = 13.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(
                    containerColor = PortalGreen,
                    contentColor = PortalBgDim,
                ),
            ) {
                Text("重试", fontWeight = FontWeight.SemiBold)
            }
            if (onOpenExternal != null) OutlinedButton(
                onClick = onOpenExternal,
                border = BorderStroke(1.dp, PortalBorder),
            ) {
                Text("系统浏览器打开", color = PortalFg)
            }
        }
    }
}
