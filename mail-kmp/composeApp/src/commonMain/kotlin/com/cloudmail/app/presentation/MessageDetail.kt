package com.cloudmail.app.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.ReplyAll
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudmail.app.*

@Composable
internal fun MessageDetail(message: Message, state: AppState, vm: MailViewModel, onDelete: (Message) -> Unit, embeddedToolbar: Boolean = true) {
    var html by remember(message.id, message.html.isNotBlank()) { mutableStateOf(state.preferHtml && message.html.isNotBlank()) }
    var loadImages by remember(message.id) { mutableStateOf(state.remoteImages) }
    var detailsExpanded by remember(message.id) { mutableStateOf(false) }
    var attachmentsExpanded by remember(message.id) { mutableStateOf(false) }
    val htmlRenderer = supportsHtmlRenderer()
    val useHtml = html && message.html.isNotBlank()
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val senderLabel = message.fromName.ifBlank { message.fromAddress }
    val (avatarBg, avatarFg) = senderAvatarColors(message.fromAddress.ifBlank { senderLabel }, isDark)
    val recipientSummary = remember(message.to, message.cc) {
        (message.to + message.cc).takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "me"
    }
    val textChunks = remember(message.id, message.text) {
        message.text.ifBlank { "This message has no plain text body. Switch to HTML to read its content." }.chunked(8192)
    }
    val readingPosition = key(message.id) { rememberLazyListState() }

    Column(Modifier.fillMaxSize()) {
        if (embeddedToolbar) MessageToolbar(message, vm, onDelete)
        Column(Modifier.fillMaxWidth().heightIn(max = 296.dp).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(Modifier.weight(1f)) {
                    Text(
                        message.subject.ifBlank { "(No subject)" },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Normal,
                        maxLines = if (detailsExpanded) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { vm.star(message, !message.starred) }) {
                    Icon(if (message.starred) Icons.Default.Star else Icons.Default.StarBorder,
                        if (message.starred) "Remove star" else "Star message",
                        tint = if (message.starred) androidx.compose.ui.graphics.Color(0xFFDB9200) else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(
                Modifier.fillMaxWidth().clickable { detailsExpanded = !detailsExpanded }.padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(42.dp).background(avatarBg, CircleShape), contentAlignment = Alignment.Center) {
                    Text(senderLabel.take(1).uppercase(), style = MaterialTheme.typography.titleLarge, color = avatarFg)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(senderLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(formatMailListDate(message.receivedAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("to $recipientSummary", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(
                    if (detailsExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (detailsExpanded) "Hide details" else "Show details",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (detailsExpanded) {
                Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.medium) {
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        RecipientLine("From", listOf(message.fromAddress).filter { it.isNotBlank() })
                        RecipientLine("To", message.to)
                        RecipientLine("Cc", message.cc)
                        RecipientLine("Bcc", message.bcc)
                        SelectionContainer {
                            Text("Date: ${message.receivedAt}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (message.html.isNotBlank() && (detailsExpanded || !htmlRenderer || !useHtml)) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = html, onClick = { html = true }, label = { Text(if (htmlRenderer) "HTML" else "HTML as text") })
                    FilterChip(selected = !html, onClick = { html = false }, label = { Text("Plain text") })
                    if (html && htmlRenderer) {
                        FilterChip(
                            selected = loadImages,
                            onClick = { loadImages = !loadImages },
                            label = { Text(if (loadImages) "External images enabled" else "Load external images") },
                            leadingIcon = { Icon(Icons.Default.Image, null, Modifier.size(16.dp)) }
                        )
                    }
                }
                if (!htmlRenderer) {
                    Text("This device uses a safe text rendering of HTML mail.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        if (useHtml) {
            HtmlMessage(message.html, loadImages, Modifier.weight(1f).fillMaxWidth())
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = readingPosition,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(textChunks) { chunk ->
                    SelectionContainer { Text(chunk, style = MaterialTheme.typography.bodyLarge) }
                }
            }
        }
        if (message.attachments.isNotEmpty()) {
            val showAttachments = attachmentsExpanded || state.attachmentId != null
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(
                Modifier.fillMaxWidth().clickable { attachmentsExpanded = !attachmentsExpanded }.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Default.AttachFile, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text("Attachments · ${message.attachments.size}", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Icon(
                    if (showAttachments) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (showAttachments) "Hide attachments" else "Show attachments",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (showAttachments) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    message.attachments.forEach { attachment ->
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.AttachFile, null, tint = MaterialTheme.colorScheme.primary)
                                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                        Text(attachment.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${formatSize(attachment.size)} · ${attachment.mimeType}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { vm.downloadAttachment(attachment) }, enabled = state.attachmentId == null) { Icon(Icons.Default.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Save") }
                                    TextButton(onClick = { vm.openAttachment(attachment) }, enabled = state.attachmentId == null) { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Open") }
                                    TextButton(onClick = { vm.shareAttachment(attachment) }, enabled = state.attachmentId == null) { Icon(Icons.Default.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Share") }
                                }
                                if (state.attachmentId == attachment.id) {
                                    state.attachmentProgress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text("Downloading…", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = { vm.compose("reply", message) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) { Icon(Icons.AutoMirrored.Filled.Reply, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Reply") }
            OutlinedButton(onClick = { vm.compose("replyAll", message) }, modifier = Modifier.weight(1.15f), contentPadding = PaddingValues(horizontal = 6.dp)) { Icon(Icons.AutoMirrored.Filled.ReplyAll, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Reply all") }
            OutlinedButton(onClick = { vm.compose("forward", message) }, modifier = Modifier.weight(1.15f), contentPadding = PaddingValues(horizontal = 6.dp)) { Icon(Icons.AutoMirrored.Filled.Forward, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Forward") }
        }
    }
}

@Composable
private fun RecipientLine(label: String, recipients: List<String>) {
    if (recipients.isNotEmpty()) SelectionContainer { Text("$label: ${recipients.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

internal fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${bytes / (1024 * 1024)}.${(bytes % (1024 * 1024)) * 10 / (1024 * 1024)} MB"
}

/** Values match the existing Worker's emailConst.status contract. */
internal fun deliveryLabel(status: Int): String = when (status) {
    1 -> "Sent · awaiting delivery confirmation"
    2 -> "Delivered"
    3 -> "Bounced"
    4 -> "Reported as spam"
    5 -> "Delivery delayed"
    6 -> "Saving message"
    8 -> "Sending failed"
    else -> "Sent message · delivery status unavailable"
}

@Composable
internal fun MessageToolbar(message: Message, vm: MailViewModel, onDelete: (Message) -> Unit, onBack: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (onBack != null) Modifier.statusBarsPadding() else Modifier)
        .heightIn(min = 56.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to messages") }
        if (message.folder == "sent") Text(deliveryLabel(message.status), Modifier.weight(1f), maxLines = 1,
            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium,
            color = if (message.status in listOf(3, 4, 8)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        else Spacer(Modifier.weight(1f))
        IconButton(onClick = { vm.compose("reply", message) }) {
            Icon(Icons.AutoMirrored.Filled.Reply, "Quick reply")
        }
        IconButton(onClick = { onDelete(message) }) { Icon(Icons.Default.DeleteOutline, "Delete message") }
        IconButton(onClick = { vm.markRead(message, !message.read) }) {
            Icon(if (message.read) Icons.Default.MarkEmailUnread else Icons.Default.MarkEmailRead,
                if (message.read) "Mark unread" else "Mark read")
        }
    }
}
