package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.supportsInAppPortalBrowser
import dev.lework.protocol.*

@Composable
internal fun ComposerTurnGrantBar(
    grantSpecs: List<GrantSpec>,
    enabledGrants: Set<String>,
    grantSelections: Map<String, List<String>>,
    onToggleGrant: (String) -> Unit,
    onUpdateGrantSelections: (grantId: String, selectedIds: List<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (grantSpecs.isEmpty()) return
    var activePickerSpecId by remember { mutableStateOf<String?>(null) }
    val pickerSpec = activePickerSpecId?.let { targetId -> grantSpecs.firstOrNull { it.id == targetId } }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("composer_turn_grant_bar"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.VerifiedUser,
            contentDescription = "本轮能力授权",
            tint = Everforest.CommentGrey,
            modifier = Modifier.size(16.dp),
        )
        Text("仅本轮", color = Everforest.Fg, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        for (spec in grantSpecs) {
            val hasOptions = spec.options.isNotEmpty()
            val selectedIds = grantSelections[spec.id].orEmpty()
            val enabled = spec.id in enabledGrants && (!hasOptions || selectedIds.isNotEmpty())
            val chipLabel = if (hasOptions && selectedIds.isNotEmpty()) {
                "${spec.label} · ${selectedIds.size}"
            } else {
                spec.label
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (enabled) Everforest.BgGreen else Everforest.Bg2,
                border = BorderStroke(
                    1.dp,
                    if (enabled) Everforest.Green.copy(alpha = 0.55f) else Everforest.Bg3,
                ),
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .semantics { stateDescription = if (enabled) "本轮已授权" else "未授权" }
                    .clip(RoundedCornerShape(999.dp))
                    .clickable {
                        if (hasOptions) {
                            activePickerSpecId = spec.id
                        } else {
                            onToggleGrant(spec.id)
                        }
                    }
                    .testTag("turn_grant_chip_${spec.id}"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = grantIconFor(spec.id, enabled),
                        contentDescription = null,
                        tint = if (enabled) Everforest.Green else Everforest.CommentGrey,
                        modifier = Modifier.size(12.5.dp),
                    )
                    Text(
                        text = chipLabel,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = if (enabled) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (enabled) Everforest.Green else Everforest.Grey2,
                        maxLines = 1,
                    )
                    if (hasOptions) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = null,
                            tint = if (enabled) Everforest.Green else Everforest.Grey1,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }
    }

    if (pickerSpec != null) {
        GrantOptionsPickerDialog(
            spec = pickerSpec,
            initialSelectedIds = grantSelections[pickerSpec.id].orEmpty(),
            onConfirm = { chosen ->
                onUpdateGrantSelections(pickerSpec.id, chosen)
                activePickerSpecId = null
            },
            onDismiss = { activePickerSpecId = null },
        )
    }
}

@Composable
internal fun GrantOptionsPickerDialog(
    spec: GrantSpec,
    initialSelectedIds: List<String>,
    onConfirm: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalEscapeEffect(onDismiss = onDismiss)
    val options = spec.options
    val maxSelections = (spec.maxSelections ?: Int.MAX_VALUE).coerceAtLeast(1)
    var selected by remember(spec.id, initialSelectedIds) {
        mutableStateOf(initialSelectedIds.distinct().take(maxSelections))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        textContentColor = Everforest.Grey2,
        modifier = Modifier
            .dialogEscapeDismiss(onDismiss = onDismiss)
            .testTag("grant_options_dialog_${spec.id}"),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = spec.label,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                )
                val desc = spec.description?.trim()?.takeIf { it.isNotEmpty() }
                if (desc != null) {
                    Text(
                        text = desc,
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                    )
                }
            }
        },
        text = {
            if (options.isEmpty()) {
                Text(
                    text = "当前暂无可选项",
                    fontSize = 13.sp,
                    color = Everforest.CommentGrey,
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (spec.maxSelections != null) {
                        Text(
                            text = "已选 ${selected.size} / $maxSelections 项（仅在本轮发送时显式注入）",
                            fontSize = 11.5.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                    for (opt in options) {
                        val isChecked = opt.id in selected
                        val canSelectMore = isChecked || selected.size < maxSelections
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isChecked) Everforest.BgGreen else Everforest.Bg2,
                            border = BorderStroke(
                                1.dp,
                                if (isChecked) Everforest.Green.copy(alpha = 0.5f) else Everforest.Bg3,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = canSelectMore) {
                                    selected = if (isChecked) {
                                        selected - opt.id
                                    } else {
                                        (selected + opt.id).take(maxSelections)
                                    }
                                }
                                .testTag("grant_option_${spec.id}_${opt.id}"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = if (isChecked) {
                                        Icons.Rounded.CheckBox
                                    } else {
                                        Icons.Rounded.CheckBoxOutlineBlank
                                    },
                                    contentDescription = null,
                                    tint = if (isChecked) Everforest.Green else Everforest.CommentGrey,
                                    modifier = Modifier.size(16.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = opt.label,
                                        fontSize = 13.sp,
                                        fontWeight = if (isChecked) FontWeight.SemiBold else FontWeight.Normal,
                                        color = Everforest.Fg,
                                    )
                                    val sub = opt.description?.trim()?.takeIf { it.isNotEmpty() }
                                    if (sub != null) {
                                        Text(
                                            text = sub,
                                            fontSize = 11.sp,
                                            color = Everforest.CommentGrey,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(selected) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Everforest.Green,
                    contentColor = Everforest.BgDim,
                ),
                modifier = Modifier.testTag("grant_options_confirm_btn"),
            ) {
                Text("确认", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (selected.isNotEmpty()) {
                    TextButton(
                        onClick = { selected = emptyList() },
                        modifier = Modifier.testTag("grant_options_clear_btn"),
                    ) {
                        Text("清空", color = Everforest.SoftRed)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("取消", color = Everforest.Grey1)
                }
            }
        },
    )
}

@Composable
internal fun SidebarPluginSection(
    quickActions: List<QuickActionSpec>,
    onOpenQuickAction: (QuickActionSpec) -> Unit,
    searchQuery: String = "",
    portals: List<PortalItem> = emptyList(),
    portalsRefreshing: Boolean = false,
    onOpenPortal: (PortalItem) -> Unit = {},
    onRefreshPortals: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val q = searchQuery.trim().lowercase()
    val visibleActions = remember(quickActions, q) {
        if (q.isEmpty()) {
            quickActions
        } else {
            quickActions.filter {
                it.title.lowercase().contains(q) || (it.description?.lowercase()?.contains(q) == true)
            }
        }
    }
    val visiblePortals = remember(portals, q) {
        if (q.isEmpty()) {
            portals
        } else {
            portals.filter {
                it.title.lowercase().contains(q) ||
                    (it.subtitle?.lowercase()?.contains(q) == true) ||
                    (it.category?.lowercase()?.contains(q) == true)
            }
        }
    }
    if (visibleActions.isEmpty() && visiblePortals.isEmpty()) return

    var portalsExpanded by remember { mutableStateOf(true) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 4.dp)
            .testTag("sidebar_plugin_portal_section"),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (visibleActions.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (action in visibleActions) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Everforest.BgGreen,
                        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .heightIn(min = 36.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onOpenQuickAction(action) }
                            .testTag("sidebar_quick_action_${action.id}"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = quickActionIcon(action.icon),
                                contentDescription = null,
                                tint = Everforest.Green,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = action.title,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.Green,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        if (visiblePortals.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { portalsExpanded = !portalsExpanded }
                    .padding(horizontal = 4.dp, vertical = 3.dp)
                    .testTag("sidebar_portal_header"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = if (portalsExpanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = Everforest.Grey1,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "应用与服务",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Grey1,
                )
                Text(
                    text = "${visiblePortals.size}",
                    fontSize = 10.sp,
                    color = Everforest.CommentGrey,
                )
                Spacer(Modifier.weight(1f))
                if (portalsRefreshing) {
                    CircularProgressIndicator(
                        color = Everforest.Green,
                        strokeWidth = 1.5.dp,
                        modifier = Modifier.size(12.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新应用在线状态",
                        tint = Everforest.CommentGrey,
                        modifier = Modifier
                            .size(13.5.dp)
                            .clip(CircleShape)
                            .clickable { onRefreshPortals() }
                            .testTag("sidebar_portal_refresh_btn"),
                    )
                }
            }

            if (portalsExpanded || q.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (item in visiblePortals) {
                        val healthColor = when (item.health) {
                            PortalHealthState.ONLINE -> Everforest.Green
                            PortalHealthState.OFFLINE -> Everforest.Red
                            PortalHealthState.UNKNOWN, null -> Everforest.Grey0
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Everforest.Bg1,
                            border = BorderStroke(1.dp, Everforest.Bg2),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onOpenPortal(item) }
                                .testTag("sidebar_portal_item_${item.id}"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.5.dp)
                                        .clip(CircleShape)
                                        .background(healthColor),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Text(
                                            text = item.title,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = Everforest.Fg,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val badge = item.category?.trim()?.takeIf { it.isNotEmpty() }
                                        if (badge != null) {
                                            Surface(
                                                shape = RoundedCornerShape(4.dp),
                                                color = Everforest.Bg2,
                                            ) {
                                                Text(
                                                    text = badge,
                                                    fontSize = 9.5.sp,
                                                    color = Everforest.Aqua,
                                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 0.5.dp),
                                                )
                                            }
                                        }
                                    }
                                    val sub = item.subtitle?.trim()?.takeIf { it.isNotEmpty() }
                                    if (sub != null) {
                                        Text(
                                            text = sub,
                                            fontSize = 10.5.sp,
                                            color = Everforest.CommentGrey,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (item.requireBiometric) {
                                    Icon(
                                        imageVector = Icons.Rounded.Lock,
                                        contentDescription = "需要身份验证",
                                        tint = Everforest.BoldGold,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                                val opensInApp = supportsInAppPortalBrowser() && item.channel != PortalChannel.CUSTOMTAB
                                Icon(
                                    imageVector = if (opensInApp) Icons.Rounded.Language else Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = if (opensInApp) "在应用内打开 ${item.title}" else "打开 ${item.title}",
                                    tint = if (opensInApp && item.channel == PortalChannel.TAILNET) Everforest.Aqua else Everforest.Grey1,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun QuickActionModalDialog(
    spec: QuickActionSpec,
    busy: Boolean,
    errorText: String?,
    onSubmit: (Map<String, String>) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalEscapeEffect(enabled = !busy, onDismiss = onDismiss)
    val initialValues = remember(spec.id) {
        spec.fields.associate { field ->
            val defaultVal = field.defaultValue
                ?: if (field.kind == QuickActionFieldKind.SELECT) field.options.firstOrNull()?.value.orEmpty() else ""
            field.id to defaultVal
        }
    }
    var values by remember(spec.id) { mutableStateOf(initialValues) }
    val firstTextFieldId = remember(spec.id) {
        spec.fields.firstOrNull {
            it.kind == QuickActionFieldKind.TEXT || it.kind == QuickActionFieldKind.TEXTAREA
        }?.id
    }
    val firstFieldFocusRequester = remember(spec.id) { FocusRequester() }

    LaunchedEffect(spec.id, firstTextFieldId) {
        if (firstTextFieldId != null) {
            runCatching { firstFieldFocusRequester.requestFocus() }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        textContentColor = Everforest.Grey2,
        modifier = Modifier
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown &&
                    (ev.key == Key.Enter || ev.key == Key.NumPadEnter) &&
                    (ev.isMetaPressed || ev.isCtrlPressed)
                ) {
                    if (!busy) onSubmit(values)
                    true
                } else {
                    false
                }
            }
            .testTag("quick_action_modal_${spec.id}"),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = spec.title,
                    fontSize = 16.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                )
                val sub = spec.description?.trim()?.takeIf { it.isNotEmpty() }
                if (sub != null) {
                    Text(
                        text = sub,
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (field in spec.fields) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = if (field.required) "${field.label} *" else field.label,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Grey2,
                        )
                        when (field.kind) {
                            QuickActionFieldKind.SELECT -> {
                                val opts = field.options
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (opt in opts) {
                                        val selected = values[field.id] == opt.value
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (selected) Everforest.BgGreen else Everforest.Bg2,
                                            border = BorderStroke(
                                                1.dp,
                                                if (selected) Everforest.Green.copy(alpha = 0.55f) else Everforest.Bg3,
                                            ),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable(enabled = !busy) {
                                                    values = values + (field.id to opt.value)
                                                }
                                                .testTag("quick_action_opt_${field.id}_${opt.value}"),
                                        ) {
                                            Text(
                                                text = opt.label,
                                                fontSize = 12.sp,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selected) Everforest.Green else Everforest.Fg,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                            )
                                        }
                                    }
                                }
                            }
                            QuickActionFieldKind.TEXT, QuickActionFieldKind.TEXTAREA -> {
                                val isMultiline = field.kind == QuickActionFieldKind.TEXTAREA
                                val fieldModifier = Modifier
                                    .fillMaxWidth()
                                    .let { mod ->
                                        if (field.id == firstTextFieldId) mod.focusRequester(firstFieldFocusRequester) else mod
                                    }
                                    .testTag("quick_action_input_${field.id}")
                                OutlinedTextField(
                                    value = values[field.id].orEmpty(),
                                    onValueChange = { next ->
                                        values = values + (field.id to next)
                                    },
                                    enabled = !busy,
                                    singleLine = !isMultiline,
                                    minLines = if (isMultiline) 3 else 1,
                                    maxLines = if (isMultiline) 6 else 1,
                                    placeholder = field.placeholder?.let { ph ->
                                        { Text(text = ph, fontSize = 13.sp, color = Everforest.Grey0) }
                                    },
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedTextColor = Everforest.Fg,
                                        unfocusedTextColor = Everforest.Fg,
                                        focusedBorderColor = Everforest.Green,
                                        unfocusedBorderColor = Everforest.Bg3,
                                        focusedContainerColor = Everforest.Bg0,
                                        unfocusedContainerColor = Everforest.Bg0,
                                        cursorColor = Everforest.Green,
                                    ),
                                    modifier = fieldModifier,
                                )
                            }
                        }
                    }
                }
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText,
                        fontSize = 12.sp,
                        color = Everforest.Red,
                        modifier = Modifier.testTag("quick_action_error_text"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(values) },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Everforest.Green,
                    contentColor = Everforest.BgDim,
                ),
                modifier = Modifier.testTag("quick_action_submit_btn"),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        color = Everforest.BgDim,
                        strokeWidth = 1.8.dp,
                        modifier = Modifier.size(14.dp),
                    )
                } else {
                    Text(
                        text = spec.submitLabel?.takeIf { it.isNotBlank() } ?: "提交",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !busy,
                modifier = Modifier.testTag("quick_action_cancel_btn"),
            ) {
                Text("取消", color = Everforest.Grey1)
            }
        },
    )
}

internal fun quickActionIcon(icon: String?): ImageVector = when (icon?.trim()?.lowercase()) {
    "sync", "refresh" -> Icons.Rounded.Refresh
    "bolt" -> Icons.Rounded.Bolt
    "heart" -> Icons.Rounded.Favorite
    "add" -> Icons.Rounded.Add
    "search" -> Icons.Rounded.Search
    "send" -> Icons.AutoMirrored.Rounded.Send
    "check" -> Icons.Rounded.CheckCircle
    "edit", "note", null, "" -> Icons.Rounded.EditNote
    else -> Icons.Rounded.EditNote
}

private fun grantIconFor(grantId: String, enabled: Boolean): ImageVector {
    val key = grantId.lowercase()
    return when {
        "sandbox" in key || "terminal" in key || "docker" in key -> Icons.Rounded.Terminal
        "gmail" in key || "mail" in key -> Icons.Rounded.Mail
        "thought" in key || "idea" in key || "edit" in key -> Icons.Rounded.Lightbulb
        "health" in key || "heart" in key || "body" in key -> Icons.Rounded.Favorite
        "note" in key || "doc" in key -> Icons.Rounded.Description
        enabled -> Icons.Rounded.CheckCircle
        else -> Icons.Rounded.Shield
    }
}
