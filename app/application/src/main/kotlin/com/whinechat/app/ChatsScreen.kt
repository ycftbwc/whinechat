package com.whinechat.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import com.whinechat.designsystem.TagPill
import com.whinechat.model.ChatMessage
import com.whinechat.model.ChatThread
import com.whinechat.model.LiveActivityEvent
import com.whinechat.model.PeerSummary

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatsListScreen(
    threads: List<ChatThread>,
    onOpenThread: (ChatThread) -> Unit,
    onAcceptRequest: (String) -> Unit,
    onDeclineRequest: (String) -> Unit,
    onOpenDiscover: () -> Unit,
    modifier: Modifier = Modifier,
    peers: List<PeerSummary> = emptyList(),
    myInviteLink: String = "",
    onStartChatWithPeer: (PeerSummary) -> Unit = {},
    onStartChatFromInvite: (String) -> Unit = {},
    onCreateGroup: (String, List<PeerSummary>) -> Unit = { _, _ -> },
    onJoinGroup: (String) -> Unit = {},
    onExportOfflineBundle: ((String) -> Unit) -> Unit = { cb -> cb("") },
    onImportOfflineBundle: (String) -> Unit = {},
    onPlayAcousticCard: () -> Unit = {},
    onListenAcousticCard: () -> Unit = {},
) {
    val context = LocalContext.current
    val requests = threads.filter { it.isPendingRequest }
    val active = threads.filterNot { it.isPendingRequest }

    var showNewChatSheet by remember { mutableStateOf(false) }
    var showGroupSheet by remember { mutableStateOf(false) }
    var showMyQrSheet by remember { mutableStateOf(false) }
    var showOfflineTools by remember { mutableStateOf(false) }
    var useAnimatedQr by remember { mutableStateOf(false) }
    var bundleText by remember { mutableStateOf("") }
    var scannerTarget by remember { mutableStateOf<String?>(null) } // "chat", "group", or "bundle"
    var inviteInput by remember { mutableStateOf("") }
    var groupTab by remember { mutableIntStateOf(0) } // 0=Create, 1=Join
    var groupTitle by remember { mutableStateOf("") }
    var groupJoinInput by remember { mutableStateOf("") }
    var groupSelection by remember { mutableStateOf(setOf<String>()) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = ConstellationSpacing.ScreenMargin),
        contentPadding = PaddingValues(bottom = ConstellationSpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = ConstellationSpacing.Lg),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.nav_chats),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                IconButton(onClick = { showMyQrSheet = true }) {
                    Icon(ConstellationIcons.QrCode, contentDescription = "Show my invite QR")
                }
            }
        }

        // Always-visible manual Start Chat and Create / Join Group actions.
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                Button(
                    onClick = { showNewChatSheet = true },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Icon(ConstellationIcons.NewChat, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("New chat", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { showGroupSheet = true },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Icon(ConstellationIcons.Group, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("New / Join group", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        item {
            OutlinedButton(
                onClick = { showOfflineTools = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(ConstellationIcons.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.chats_offline_tools))
            }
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
                    body = "Tap New chat to paste an invite link, scan a QR code, or connect over local Wi-Fi.",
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
                                text = "Group · ${thread.memberCount}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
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

    if (showNewChatSheet) {
        ModalBottomSheet(
            onDismissRequest = { showNewChatSheet = false },
            shape = ConstellationShapes.Sheet,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                Text("Start a new chat", style = MaterialTheme.typography.headlineSmall)
                OutlinedTextField(
                    value = inviteInput,
                    onValueChange = { inviteInput = it },
                    placeholder = { Text("whinechat://card/... or 192.168.x.x:4001") },
                    singleLine = true,
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                    OutlinedButton(
                        onClick = {
                            showNewChatSheet = false
                            scannerTarget = "chat"
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Icon(ConstellationIcons.QrScan, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Scan QR")
                    }
                    Button(
                        onClick = {
                            onStartChatFromInvite(inviteInput)
                            inviteInput = ""
                            showNewChatSheet = false
                        },
                        enabled = inviteInput.isNotBlank(),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text("Start chat")
                    }
                }
                if (myInviteLink.isNotBlank()) {
                    OutlinedButton(
                        onClick = {
                            showNewChatSheet = false
                            showMyQrSheet = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(ConstellationIcons.QrCode, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Share my invite card")
                    }
                }
                if (peers.isNotEmpty()) {
                    SectionHeader(title = "Discovered peers")
                    peers.take(6).forEach { p ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onStartChatWithPeer(p)
                                    showNewChatSheet = false
                                }
                                .padding(vertical = ConstellationSpacing.Sm),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(p.handle, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            Text(
                                p.coarseLocationLabel ?: "Online",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(ConstellationSpacing.Lg))
            }
        }
    }

    if (showGroupSheet) {
        ModalBottomSheet(
            onDismissRequest = { showGroupSheet = false },
            shape = ConstellationShapes.Sheet,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                Text("Groups", style = MaterialTheme.typography.headlineSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                    FilterChip(selected = groupTab == 0, onClick = { groupTab = 0 }, label = { Text("Create group") })
                    FilterChip(selected = groupTab == 1, onClick = { groupTab = 1 }, label = { Text("Join group") })
                }
                if (groupTab == 0) {
                    OutlinedTextField(
                        value = groupTitle,
                        onValueChange = { groupTitle = it },
                        placeholder = { Text("Group name (e.g. Weekend cyclists)") },
                        singleLine = true,
                        shape = ConstellationShapes.Field,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (peers.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                            verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                        ) {
                            peers.forEach { p ->
                                val picked = p.publicKeyHex in groupSelection
                                TagPill(
                                    label = p.displayName,
                                    highlighted = picked,
                                    leadingIcon = if (picked) ConstellationIcons.Check else ConstellationIcons.Add,
                                    onClick = {
                                        groupSelection = if (picked) groupSelection - p.publicKeyHex else groupSelection + p.publicKeyHex
                                    },
                                )
                            }
                        }
                    }
                    Button(
                        onClick = {
                            onCreateGroup(groupTitle, peers.filter { it.publicKeyHex in groupSelection })
                            groupTitle = ""
                            groupSelection = emptySet()
                            showGroupSheet = false
                        },
                        enabled = groupTitle.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text("Create encrypted group")
                    }
                } else {
                    OutlinedTextField(
                        value = groupJoinInput,
                        onValueChange = { groupJoinInput = it },
                        placeholder = { Text("whinechat://group/...") },
                        singleLine = true,
                        shape = ConstellationShapes.Field,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                        OutlinedButton(
                            onClick = {
                                showGroupSheet = false
                                scannerTarget = "group"
                            },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = ConstellationSpacing.MinTouchTarget),
                        ) {
                            Icon(ConstellationIcons.QrScan, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Scan QR")
                        }
                        Button(
                            onClick = {
                                onJoinGroup(groupJoinInput)
                                groupJoinInput = ""
                                showGroupSheet = false
                            },
                            enabled = groupJoinInput.isNotBlank(),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = ConstellationSpacing.MinTouchTarget),
                        ) {
                            Text("Join group")
                        }
                    }
                }
                Spacer(modifier = Modifier.height(ConstellationSpacing.Lg))
            }
        }
    }

    if (showMyQrSheet) {
        ModalBottomSheet(
            onDismissRequest = { showMyQrSheet = false },
            shape = ConstellationShapes.Sheet,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Md),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                Text("My invite card", style = MaterialTheme.typography.headlineSmall)
                if (myInviteLink.isNotBlank()) {
                    if (useAnimatedQr) {
                        AnimatedQrCode(
                            payloadText = myInviteLink,
                            contentDescription = "Animated WhineChat invite QR code",
                        )
                    } else {
                        QrCodeImage(content = myInviteLink, contentDescription = "My WhineChat invite QR code")
                    }
                    OutlinedButton(onClick = { useAnimatedQr = !useAnimatedQr }) {
                        Text(if (useAnimatedQr) "Switch to single QR" else "Switch to animated multi-frame QR")
                    }
                    Text(
                        text = myInviteLink,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Button(
                        onClick = { copyToClipboard(context, "WhineChat invite", myInviteLink) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(ConstellationIcons.Copy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy invite link")
                    }
                } else {
                    Text(
                        text = "Invite link will be ready once your profile initializes.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.height(ConstellationSpacing.Lg))
            }
        }
    }

    if (showOfflineTools) {
        ModalBottomSheet(
            onDismissRequest = { showOfflineTools = false },
            shape = ConstellationShapes.Sheet,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                Text("Offline transfer tools", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Move contacts or encrypted envelopes across phones with zero internet or radio.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                    OutlinedButton(
                        onClick = { onExportOfflineBundle { bundleText = it } },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Export .wcbundle")
                    }
                    OutlinedButton(
                        onClick = {
                            showOfflineTools = false
                            scannerTarget = "bundle"
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Scan anim. QR")
                    }
                }
                OutlinedTextField(
                    value = bundleText,
                    onValueChange = { bundleText = it },
                    placeholder = { Text("Paste .wcbundle lines here") },
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                    OutlinedButton(
                        onClick = { copyToClipboard(context, "WhineChat bundle", bundleText) },
                        enabled = bundleText.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Copy")
                    }
                    Button(
                        onClick = {
                            onImportOfflineBundle(bundleText)
                            bundleText = ""
                            showOfflineTools = false
                        },
                        enabled = bundleText.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Import")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                    OutlinedButton(onClick = onPlayAcousticCard, modifier = Modifier.weight(1f)) {
                        Text("Play audio card")
                    }
                    OutlinedButton(onClick = onListenAcousticCard, modifier = Modifier.weight(1f)) {
                        Text("Listen audio")
                    }
                }
                Spacer(modifier = Modifier.height(ConstellationSpacing.Lg))
            }
        }
    }

    scannerTarget?.let { target ->
        QrScannerDialog(
            title = when (target) {
                "group" -> "Scan group QR"
                "bundle" -> "Scan animated QR bundle"
                else -> "Scan friend invite QR"
            },
            onDecoded = { scanned ->
                when (target) {
                    "group" -> onJoinGroup(scanned)
                    "bundle" -> onImportOfflineBundle(scanned)
                    else -> onStartChatFromInvite(scanned)
                }
            },
            onDismiss = { scannerTarget = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationScreen(
    thread: ChatThread,
    messages: List<ChatMessage>,
    onSend: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    inviteLinkForThread: String? = null,
    onRotateGroupKey: () -> Unit = {},
    recentEvents: List<LiveActivityEvent> = emptyList(),
) {
    val context = LocalContext.current
    var draft by remember { mutableStateOf("") }
    var showInfoSheet by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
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
                        text = if (thread.isGroup) "Encrypted group · ${thread.memberCount} members" else "End-to-end encrypted · best-effort delivery",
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
                IconButton(onClick = { showInfoSheet = true }) {
                    Icon(
                        imageVector = if (inviteLinkForThread != null) ConstellationIcons.QrCode else ConstellationIcons.Lock,
                        contentDescription = if (inviteLinkForThread != null) "Group invite QR" else "Encryption details",
                    )
                }
            }
        }

        LazyColumn(
            state = listState,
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
                        title = if (thread.isGroup) "Group ready" else "Start a private chat",
                        body = if (thread.isGroup && inviteLinkForThread != null) {
                            "Tap the QR button above to share this group invite link with friends."
                        } else {
                            "Messages are saved in your outbox first and sent over LAN or public relays automatically."
                        },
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
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    DeliveryStatusRow(state = msg.deliveryState)
                                    if (msg.transportLabel.isNotBlank()) {
                                        Text(
                                            text = "· ${msg.transportLabel}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = fg.copy(alpha = 0.72f),
                                        )
                                    }
                                }
                            } else if (msg.transportLabel.isNotBlank()) {
                                Text(
                                    text = "Via ${msg.transportLabel}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = fg.copy(alpha = 0.65f),
                                )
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

    if (showInfoSheet) {
        ModalBottomSheet(
            onDismissRequest = { showInfoSheet = false },
            shape = ConstellationShapes.Sheet,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Md),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                Text(thread.title, style = MaterialTheme.typography.headlineSmall)
                if (inviteLinkForThread != null) {
                    Text(
                        "Share this QR or link to let others join this encrypted group.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    QrCodeImage(content = inviteLinkForThread, contentDescription = "Group invite QR code")
                    Button(
                        onClick = { copyToClipboard(context, "Group invite", inviteLinkForThread) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(ConstellationIcons.Copy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy group invite")
                    }
                    if (thread.isGroup) {
                        OutlinedButton(
                            onClick = {
                                onRotateGroupKey()
                                showInfoSheet = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(ConstellationIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.chats_rotate_group_key))
                        }
                    }
                } else {
                    Text(
                        "Key fingerprint: ${thread.peerOrGroupKeyHex.take(16).uppercase()}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Encrypted locally with your X25519 + AEAD key before leaving this phone.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val routeEvents = recentEvents.filter { it.category == "message" || it.category == "transport" }.take(8)
                if (routeEvents.isNotEmpty()) {
                    SectionHeader(title = "Recent delivery routes")
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        routeEvents.forEach { ev ->
                            Text(
                                text = "• ${ev.summary}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(ConstellationSpacing.Lg))
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}
