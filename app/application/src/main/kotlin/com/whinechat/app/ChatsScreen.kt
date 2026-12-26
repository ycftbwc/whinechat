package com.whinechat.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationShapes
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.DeliveryStatusRow
import com.whinechat.designsystem.SectionHeader
import com.whinechat.designsystem.StatePlaceholder
import com.whinechat.model.ChatMessage
import com.whinechat.model.ChatThread

@Composable
fun ChatsListScreen(
    threads: List<ChatThread>,
    onOpenThread: (ChatThread) -> Unit,
    onAcceptRequest: (String) -> Unit,
    onDeclineRequest: (String) -> Unit,
    onOpenDiscover: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val requests = threads.filter { it.isPendingRequest }
    val active = threads.filterNot { it.isPendingRequest }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = ConstellationSpacing.ScreenMargin),
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
    ) {
        item {
            Text(
                text = stringResource(R.string.nav_chats),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(top = ConstellationSpacing.Lg),
            )
        }

        if (requests.isNotEmpty()) {
            item { SectionHeader(title = "${stringResource(R.string.chats_requests)} (${requests.size})") }
            items(requests, key = { it.id }) { req ->
                ConstellationCard {
                    Text(req.title, style = MaterialTheme.typography.titleMedium)
                    if (req.requestReason.isNotBlank()) {
                        Text(
                            req.requestReason,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                        OutlinedButton(
                            onClick = { onDeclineRequest(req.id) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = ConstellationSpacing.MinTouchTarget),
                        ) {
                            Text(stringResource(R.string.chats_decline))
                        }
                        Button(
                            onClick = { onAcceptRequest(req.id) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = ConstellationSpacing.MinTouchTarget),
                        ) {
                            Text(stringResource(R.string.chats_accept))
                        }
                    }
                }
            }
        }

        if (active.isEmpty() && requests.isEmpty()) {
            item {
                StatePlaceholder(
                    icon = ConstellationIcons.Chats,
                    title = stringResource(R.string.chats_empty_title),
                    body = stringResource(R.string.chats_empty_body),
                    actionLabel = stringResource(R.string.chats_empty_action),
                    onAction = onOpenDiscover,
                )
            }
        } else if (active.isNotEmpty()) {
            item { SectionHeader(title = stringResource(R.string.chats_messages)) }
            items(active, key = { it.id }) { thread ->
                ConstellationCard(
                    modifier = Modifier.clickable { onOpenThread(thread) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = thread.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (thread.isGroup) {
                            Text(
                                text = "${thread.memberCount} people",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (thread.lastMessagePreview.isNotBlank()) {
                        Text(
                            text = thread.lastMessagePreview,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    thread.lastMessageState?.let { st -> DeliveryStatusRow(state = st) }
                }
            }
        }
    }
}

@Composable
fun ConversationScreen(
    thread: ChatThread,
    messages: List<ChatMessage>,
    onSend: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var draft by remember { mutableStateOf("") }

    Column(modifier = modifier.fillMaxSize()) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConstellationSpacing.Sm, vertical = ConstellationSpacing.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(ConstellationIcons.Back, contentDescription = stringResource(R.string.action_back))
                }
                Spacer(modifier = Modifier.width(ConstellationSpacing.Sm))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = thread.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "End-to-end encrypted · best-effort delivery",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!thread.personalMailboxNodeId.isNullOrBlank()) {
                        Text(
                            text = "Personal mailbox: ${thread.personalMailboxNodeId}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = ConstellationSpacing.ScreenMargin),
            contentPadding = PaddingValues(vertical = ConstellationSpacing.Md),
            verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
        ) {
            if (messages.isEmpty()) {
                item {
                    StatePlaceholder(
                        icon = ConstellationIcons.Lock,
                        title = "Start a private chat",
                        body = "Messages are saved in your outbox first and sent whenever a path is available.",
                        modifier = Modifier.padding(top = ConstellationSpacing.Lg),
                    )
                }
            }
            items(messages, key = { it.id }) { msg ->
                val bg = if (msg.isOutgoing) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surface
                }
                val fg = if (msg.isOutgoing) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = if (msg.isOutgoing) Alignment.End else Alignment.Start,
                ) {
                    Surface(
                        shape = ConstellationShapes.Card,
                        color = bg,
                        contentColor = fg,
                        modifier = Modifier.padding(vertical = 2.dp),
                    ) {
                        Column(modifier = Modifier.padding(ConstellationSpacing.Md)) {
                            if (thread.isGroup && !msg.isOutgoing) {
                                Text(msg.senderName, style = MaterialTheme.typography.labelSmall, color = fg)
                            }
                            Text(msg.body, style = MaterialTheme.typography.bodyLarge, color = fg)
                            if (msg.isOutgoing) {
                                DeliveryStatusRow(state = msg.deliveryState)
                            }
                        }
                    }
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(ConstellationSpacing.Md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text(stringResource(R.string.chats_composer_hint)) },
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.weight(1f),
                    maxLines = 4,
                )
                Button(
                    onClick = {
                        onSend(draft)
                        draft = ""
                    },
                    enabled = draft.isNotBlank(),
                    modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Icon(ConstellationIcons.Send, contentDescription = stringResource(R.string.chats_send))
                }
            }
        }
    }
}
