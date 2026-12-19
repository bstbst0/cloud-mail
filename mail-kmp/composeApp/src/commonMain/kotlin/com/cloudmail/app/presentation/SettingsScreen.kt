package com.cloudmail.app.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudmail.app.*
import kotlin.math.roundToInt

@Composable
internal fun SettingsScreen(state: AppState, vm: MailViewModel) {
    var logout by remember { mutableStateOf(false) }
    var licenses by remember { mutableStateOf(false) }
    BoxWithConstraints(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter
    ) {
        val gutter = if (maxWidth < 600.dp) 12.dp else 24.dp
        val spacing = Arrangement.spacedBy(gutter)
        val account: @Composable () -> Unit = {
            AccountSettings(state, vm, onLogout = { logout = true }, onLicenses = { licenses = true })
        }
        if (maxWidth >= 1280.dp) {
            Row(Modifier.widthIn(max = 1480.dp).fillMaxWidth().padding(gutter), horizontalArrangement = spacing) {
                Column(Modifier.weight(1f), verticalArrangement = spacing) { MailSettings(state, vm) }
                Column(Modifier.weight(1f), verticalArrangement = spacing) { account() }
            }
        } else {
            Column(Modifier.widthIn(max = 808.dp).fillMaxWidth().padding(gutter), verticalArrangement = spacing) {
                MailSettings(state, vm)
                account()
            }
        }
    }
    if (logout) AlertDialog(
        onDismissRequest = { logout = false },
        title = { Text("Sign out of Cloud Mail?") },
        text = { Text("Saved messages, attachments and local drafts will be cleared. Unsynced changes need a connection to reach your server.") },
        confirmButton = { TextButton(onClick = { logout = false; vm.logout() }) { Text("Sign out", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { logout = false }) { Text("Cancel") } }
    )
    if (licenses) AlertDialog(
        onDismissRequest = { licenses = false },
        title = { Text("Open source licenses") },
        text = { androidx.compose.foundation.text.selection.SelectionContainer {
            Text(OPEN_SOURCE_NOTICES, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall)
        } },
        confirmButton = { TextButton(onClick = { licenses = false }) { Text("Close") } }
    )
}

@Composable
private fun MailSettings(state: AppState, vm: MailViewModel) {
    SettingsSection("Appearance") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("system", "light", "dark").forEach { theme -> FilterChip(selected = state.theme == theme, onClick = { vm.updateSettings(theme, state.textScale, state.remoteImages) }, label = { Text(theme.replaceFirstChar { it.uppercase() }) }) } }
        if (supportsDynamicColor()) {
            SettingSwitch("Dynamic color", "Use colors from your wallpaper.", state.dynamicColor) {
                vm.updateSettings(state.theme, state.textScale, state.remoteImages, it)
            }
        }
        // Reflow the sidebar and controls only after the pointer releases the slider.
        var scale by remember(state.textScale) { mutableFloatStateOf(state.textScale) }
        Text("Text size · ${(scale * 100).roundToInt()}%", style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = scale,
            onValueChange = { scale = it },
            onValueChangeFinished = { vm.updateSettings(state.theme, scale, state.remoteImages) },
            modifier = Modifier.semantics { contentDescription = "Text size" },
            valueRange = .85f..1.5f,
            steps = 12
        )
        Text("Text size also follows your system accessibility settings.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SettingsSection("Reading & privacy") {
        val html = supportsHtmlRenderer()
        SettingSwitch(
            "Prefer HTML mail",
            if (html) "Show formatted mail when available." else "Show text extracted from the HTML version when available.",
            state.preferHtml
        ) { vm.updateReadingSettings(it) }
        if (html) {
            SettingSwitch("External images", "Allow external images by default. This can reveal when you read a message.", state.remoteImages) {
                vm.updateSettings(state.theme, state.textScale, it)
            }
        } else {
            Text("This device blocks external images and scripts.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    SettingsSection("Sending") {
        Text("Default sending address", style = MaterialTheme.typography.bodyMedium)
        val defaultId = state.defaultAccountId ?: state.accounts.firstOrNull()?.id
        if (state.accounts.size <= 3) {
            state.accounts.forEach { account ->
                val selected = defaultId == account.id
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                    selected = selected, role = Role.RadioButton, onClick = { vm.setDefaultAccount(account.id) }
                ), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected, onClick = null)
                    Text(account.email, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                }
            }
        } else {
            var senderExpanded by remember(state.session?.userId) { mutableStateOf(false) }
            val currentDefault = state.accounts.firstOrNull { it.id == defaultId }?.email ?: "Choose an address"
            OutlinedButton(onClick = { senderExpanded = !senderExpanded }, modifier = Modifier.fillMaxWidth()) {
                Text(currentDefault, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Icon(if (senderExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    if (senderExpanded) "Collapse sending addresses" else "Expand sending addresses")
            }
            if (senderExpanded) {
                Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                    state.accounts.forEach { account ->
                        val selected = defaultId == account.id
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = selected, role = Role.RadioButton,
                            onClick = { vm.setDefaultAccount(account.id); senderExpanded = false }
                        ), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected, onClick = null)
                            Text(account.email, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        }
                    }
                }
            }
        }
    }
    SettingsSection("Gestures") {
        Text("Swipe right", style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("read" to "Read / unread", "star" to "Star", "none" to "Disabled").forEach { (action, label) -> FilterChip(selected = state.gestureRead == action, onClick = { vm.updateGestureSettings(action, state.gestureDelete) }, label = { Text(label) }) } }
        Text("Swipe left", style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("delete" to "Delete", "star" to "Star", "none" to "Disabled").forEach { (action, label) -> FilterChip(selected = state.gestureDelete == action, onClick = { vm.updateGestureSettings(state.gestureRead, action) }, label = { Text(label) }) } }
        Text("Delete asks for confirmation and offers Undo.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AccountSettings(state: AppState, vm: MailViewModel, onLogout: () -> Unit, onLicenses: () -> Unit) {
    SettingsSection("Sync") {
        SettingSwitch(
            "Sync drafts across devices",
            "Save existing and new drafts, including recipients, as readable text on your mail server. Forwards and drafts with files stay on this device.",
            state.syncDrafts, vm::setDraftSync
        )
        if (!state.syncDrafts && state.linkedDrafts.isNotEmpty()) {
            Text("Sync is paused. Resume before sending a shared draft.", style = MaterialTheme.typography.bodySmall)
        }
        state.draftSyncError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text("Background interval", style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(15, 30, 60).forEach { minutes -> FilterChip(selected = state.syncMinutes == minutes, onClick = { vm.updateSyncSettings(minutes) }, label = { Text("$minutes min") }) } }
        Text(
            if (state.pushRegistered) "Push registered · fallback sync every ${state.syncMinutes} min."
            else if (state.pushEnabled) "Push registration pending · fallback sync every ${state.syncMinutes} min."
            else "Background timing follows system battery and network limits. Pull updates immediately with Sync now.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        state.notificationStatus?.let { status ->
            Text(status, style = MaterialTheme.typography.bodySmall)
            FlowRow {
                TextButton(onClick = vm::openSyncSettings) { Text("Account sync") }
                TextButton(onClick = vm::openNotificationSettings) { Text("Notification settings") }
                if (state.pushEnabled) TextButton(onClick = { vm.refreshPushRegistration(force = true) }) {
                    Text("Register again")
                }
            }
        }
        OutlinedButton(onClick = vm::refresh, enabled = !state.loading) { Icon(Icons.Default.Sync, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Sync now") }
    }
    SettingsSection("Server & account") {
        Text(state.serverUrl, style = MaterialTheme.typography.bodyMedium)
        Text(state.session?.email.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!state.secureStorage) Text(
            "Secure storage is unavailable. Mail and drafts stay in memory only. Sign in again after restarting.",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium
        )
        OutlinedButton(onClick = onLogout) {
            Icon(Icons.AutoMirrored.Filled.Logout, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Sign out")
        }
        Text("Signing out revokes this session and clears saved mail, attachments and drafts from this app.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SettingsSection("About") {
        Text("Cloud Mail · Native multiplatform client", style = MaterialTheme.typography.bodyMedium)
        Text("Built with Kotlin, Compose Multiplatform, Ktor and SQLDelight.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = onLicenses) { Text("Open source licenses") }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun SettingSwitch(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = checked, role = Role.Switch, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f).padding(end = 16.dp)) { Text(title, style = MaterialTheme.typography.bodyMedium); Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }; Switch(checked, onCheckedChange = null) }
}
