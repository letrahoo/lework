package dev.lework.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.isMobileTsnetAvailable
import dev.lework.platform.openExternalUrl
import dev.lework.protocol.OAuthStartResult
import dev.lework.security.isTrustedOAuthUrl
import dev.lework.store.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

@Composable
internal fun MobileAccountSettings(state: ConsoleUiState, accounts: MobileAccounts, onLogoutTsnet: () -> Unit) {
    val target = state.accountHost
    val showTailscale = remember { isMobileTsnetAvailable() }
    if (target == null && !showTailscale) return
    SettingsHeading("账号")
    SettingsGroup {
        if (showTailscale) TailscaleAccountRow(state, accounts, onLogoutTsnet)
        if (target != null) {
            if (showTailscale) HorizontalDivider(color = Everforest.Bg2)
            key(target) { OAuthAccountRow(target, state.activeHostDisplayName, accounts) }
        }
    }
}

@Composable
private fun OAuthAccountRow(target: AccountHost, hostName: String, accounts: MobileAccounts) {
    var account by remember { mutableStateOf<OAuthAccount?>(null) }
    var challenge by remember { mutableStateOf<OAuthStartResult?>(null) }
    var signingIn by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmExit by remember { mutableStateOf(false) }
    LaunchedEffect(checking, signingIn) {
        if (!checking && !signingIn) return@LaunchedEffect
        error = null
        try {
            account = if (checking) {
                accounts.inspect(target)
            } else {
                accounts.signIn(target, checkNotNull(account)) { challenge = it }
            }
        } catch (_: TimeoutCancellationException) {
            error = "请求超时，请重试"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = if (checking) "暂时无法核实主机登录状态" else "登录失败，请重试"
        }
        challenge = null
        signingIn = false
        checking = false
    }
    val current = account
    val label = current?.label ?: "主机账号"
    val code = challenge
    val signedIn = current?.name != null
    val detail = when {
        checking -> "正在检查登录状态…"
        code != null -> "请在${label}中确认 · ${code.userCode}"
        signingIn -> "正在获取授权码…"
        error != null -> error.orEmpty()
        current == null -> "当前主机未开启单点登录"
        signedIn -> "已登录 · ${current.name}"
        else -> current.message ?: "未登录 · $hostName"
    }
    AccountRow(Icons.Rounded.AccountCircle, label, detail, signedIn) {
        when {
            checking -> CircularProgressIndicator(Modifier.size(17.dp), color = Everforest.Green, strokeWidth = 2.dp)
            signingIn -> AccountButton("取消", "settings_cancel_oauth") {
                challenge = null
                signingIn = false
            }
            current == null && error != null -> AccountButton("重新检查", "settings_check_oauth") { checking = true }
            current == null -> Unit
            current.usedForConnection -> Text("当前连接", color = Everforest.Grey1, fontSize = 12.sp)
            signedIn -> AccountButton("退出", "settings_logout_oauth") { confirmExit = true }
            else -> AccountButton("登录$label", "settings_login_oauth") { signingIn = true }
        }
    }
    if (code != null && current != null && isTrustedOAuthUrl(code.verifyUrl, current.provider)) {
        AccountButton("在浏览器中打开授权页", "settings_oauth_browser") { openExternalUrl(code.verifyUrl) }
    }
    if (confirmExit) {
        ConfirmAccountExit(label, "仅在本机退出「$hostName」的${label}账号，当前主机连接和其他账号不受影响。", { confirmExit = false }) {
            confirmExit = false
            accounts.signOut(target)
            account = current?.copy(name = null)
        }
    }
}

@Composable
private fun TailscaleAccountRow(state: ConsoleUiState, accounts: MobileAccounts, onLogout: () -> Unit) {
    var signingIn by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmExit by remember { mutableStateOf(false) }
    LaunchedEffect(signingIn) {
        try {
            if (signingIn) accounts.signInTailscale() else accounts.refreshTailscale()
        } catch (_: TimeoutCancellationException) {
            error = "登录超时，请重试"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "暂时无法连接 Tailscale"
        }
        signingIn = false
    }
    val ts = state.tsnetStatus
    val signedIn = ts.backendState == "Running"
    val detail = when {
        signedIn -> listOfNotNull("已登录", ts.loginName ?: ts.displayName).joinToString(" · ")
        signingIn -> "请在浏览器中完成登录"
        else -> error ?: "未登录"
    }
    AccountRow(Icons.Rounded.Hub, "Tailscale", detail, signedIn) {
        when {
            signedIn -> AccountButton("退出", "settings_logout_tsnet") { confirmExit = true }
            signingIn -> AccountButton("取消", "settings_cancel_tsnet") { signingIn = false }
            else -> AccountButton("登录", "settings_login_tsnet") {
                error = null
                signingIn = true
            }
        }
    }
    if (confirmExit) {
        ConfirmAccountExit("Tailscale", "退出将停止本机组网，通过 Tailscale 连接的主机可能离线。其他账号的登录信息会保留。", { confirmExit = false }) {
            confirmExit = false
            onLogout()
        }
    }
}

@Composable
private fun AccountRow(icon: ImageVector, title: String, detail: String, signedIn: Boolean, action: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, tint = Everforest.Green, modifier = Modifier.size(19.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Everforest.Fg)
            Text(
                detail, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (signedIn) Everforest.Green else Everforest.Grey1,
            )
        }
        action()
    }
}

@Composable
private fun AccountButton(text: String, tag: String, onClick: () -> Unit) {
    TextButton(onClick, modifier = Modifier.testTag(tag), contentPadding = PaddingValues(horizontal = 8.dp)) {
        Text(text, fontSize = 13.sp, color = Everforest.BoldGold)
    }
}

@Composable
private fun ConfirmAccountExit(label: String, message: String, dismiss: () -> Unit, confirm: () -> Unit) {
    ModalEscapeEffect(onDismiss = dismiss)
    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = Everforest.Bg1,
        title = { Text("退出 $label 账号？", color = Everforest.Fg, fontSize = 16.sp) },
        text = { Text(message, color = Everforest.Grey2, fontSize = 13.sp, lineHeight = 19.sp) },
        confirmButton = {
            TextButton(confirm, modifier = Modifier.testTag("settings_confirm_logout")) { Text("确认退出", color = Everforest.Red) }
        },
        dismissButton = { TextButton(dismiss) { Text("取消", color = Everforest.Fg) } },
    )
}
