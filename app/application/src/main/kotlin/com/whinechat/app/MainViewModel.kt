package com.whinechat.app

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.whinechat.data.BlocklistEntity
import com.whinechat.data.InstanceEntity
import com.whinechat.data.LinkedDeviceEntity
import com.whinechat.data.LocalIdentityRepository
import com.whinechat.data.MessageEntity
import com.whinechat.data.PassiveSignalEntity
import com.whinechat.data.PassiveSignalReader
import com.whinechat.data.TagEngine
import com.whinechat.data.TagEntity
import com.whinechat.data.ThreadEntity
import com.whinechat.data.WhineChatDatabase
import com.whinechat.model.ChatMessage
import com.whinechat.model.ChatThread
import com.whinechat.model.CoarseLocation
import com.whinechat.model.CommunityBlocklistEntry
import com.whinechat.model.DeliveryState
import com.whinechat.model.IdentityProfile
import com.whinechat.model.InstanceEntry
import com.whinechat.model.LinkedDevice
import com.whinechat.model.LiveStatus
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.PassiveSignalItem
import com.whinechat.model.PeerSummary
import com.whinechat.model.TagCategory
import com.whinechat.model.TagItem
import com.whinechat.model.VisibilityLevel
import com.whinechat.network.BundledInstancesLoader
import com.whinechat.network.InviteCodec
import com.whinechat.network.NativeCryptoBridge
import com.whinechat.network.ParsedInvite
import com.whinechat.network.WhineChatEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

class MainViewModel(
    private val appContext: Context,
    private val identityRepo: LocalIdentityRepository,
    private val db: WhineChatDatabase,
    private val tagEngine: TagEngine,
    private val signalReader: PassiveSignalReader,
    private val engine: WhineChatEngine,
) : ViewModel() {

    val isOnboarded: StateFlow<Boolean?> = identityRepo.isOnboarded
        .map<Boolean, Boolean?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val isDedicatedNode: StateFlow<Boolean> = identityRepo.isDedicatedNode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val profile: StateFlow<IdentityProfile?> = identityRepo.profile
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val tags: StateFlow<List<TagItem>> = db.tagDao().observeAll()
        .map { rows ->
            rows.map { r ->
                TagItem(
                    id = r.id,
                    displayName = r.displayName,
                    canonicalKey = r.canonicalKey,
                    category = runCatching { TagCategory.valueOf(r.category) }.getOrDefault(TagCategory.GENERAL),
                    visibility = runCatching { VisibilityLevel.valueOf(r.visibility) }.getOrDefault(VisibilityLevel.PUBLIC),
                    scriptHint = r.scriptHint,
                    source = r.source,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val passiveSignals: StateFlow<List<PassiveSignalItem>> = db.passiveSignalDao().observeAll()
        .map { rows ->
            rows.map { PassiveSignalItem(it.key, it.title, it.detectedValue, it.explanation, it.enabled, it.suggestedTag) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val threads: StateFlow<List<ChatThread>> = db.chatDao().observeThreads()
        .map { rows ->
            rows.map { r ->
                ChatThread(
                    id = r.id,
                    peerOrGroupKeyHex = r.peerOrGroupKeyHex,
                    title = r.title,
                    isGroup = r.isGroup,
                    isPendingRequest = r.isPendingRequest,
                    requestReason = r.requestReason,
                    memberCount = r.memberCount,
                    lastMessagePreview = r.lastMessagePreview,
                    lastMessageState = r.lastMessageState?.let { runCatching { DeliveryState.valueOf(it) }.getOrNull() },
                    lastActivityEpochSec = r.lastActivityEpochSec,
                    unreadCount = r.unreadCount,
                    personalMailboxNodeId = r.personalMailboxNodeId,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val devices: StateFlow<List<LinkedDevice>> = db.deviceDao().observeDevices()
        .map { rows ->
            rows.map {
                LinkedDevice(it.deviceId, it.name, it.platform, it.isCurrent, it.isNodeOnly, it.isOnline, it.isRevoked, it.lastSeenEpochSec)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val instances: StateFlow<List<InstanceEntry>> = db.instanceDao().observeAll()
        .map { rows ->
            rows.map { InstanceEntry(it.id, it.kind, it.address, it.operator, it.enabled, it.healthScore, it.latencyMs, it.userAdded) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val blocklist: StateFlow<List<CommunityBlocklistEntry>> = db.blocklistDao().observeAll()
        .map { rows ->
            rows.map { CommunityBlocklistEntry(it.id, it.name, it.peerKeyHex, it.reason, it.isMutedOnly, it.source) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val networkSnapshot: StateFlow<NetworkSnapshot> = engine.networkSnapshot
    val discoveredPeers: StateFlow<List<PeerSummary>> = engine.discoveredPeers

    private val _totpSecret = MutableStateFlow("")
    val totpSecret: StateFlow<String> = _totpSecret.asStateFlow()

    private val _myInviteLink = MutableStateFlow("")
    val myInviteLink: StateFlow<String> = _myInviteLink.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    init {
        viewModelScope.launch {
            seedBundledInstancesIfEmpty()
            engine.start()
            refreshPassiveSignals()
            _totpSecret.value = identityRepo.getOrCreateTotpSecret { NativeCryptoBridge.generateTotpSecretBase32() }

            // Re-subscribe any saved groups on startup.
            db.chatDao().observeThreads().first().forEach { t ->
                InviteCodec.parseStoredGroupRef(t.peerOrGroupKeyHex)?.let { (gid, gkey) ->
                    engine.subscribeGroupTopic(gid, gkey)
                }
            }

            // Sync identity + public tags into live transports whenever updated.
            launch {
                combine(profile, tags, networkSnapshot.map { it.localListenAddress }) { p, tList, lanAddr ->
                    Triple(p, tList, lanAddr)
                }.collect { (p, tList, lanAddr) ->
                    if (p != null) {
                        val seed = identityRepo.getOrCreateSeedHex()
                        val pubTags = tList.filter { it.visibility == VisibilityLevel.PUBLIC }.map { it.displayName }
                        engine.configureIdentity(seed, p, pubTags)
                        val host = lanAddr.substringBefore(':').takeIf { it.isNotBlank() && it != "0.0.0.0" }
                        val port = lanAddr.substringAfter(':', "").toIntOrNull()
                        _myInviteLink.value = InviteCodec.encodeContactCard(
                            ed25519Hex = p.publicKeyHex,
                            x25519Hex = p.x25519PublicKeyHex,
                            displayName = p.displayName,
                            lanHost = host,
                            lanPort = port,
                        )
                    }
                }
            }

            // Persist incoming decrypted messages from LAN / Nostr relays.
            launch {
                engine.incomingMessages.collect { inc ->
                    val existing = db.chatDao().observeThreads().first().firstOrNull { it.id == inc.threadId }
                    val incGroupKey = inc.groupKeyHex
                    val storedRef = if (inc.isGroup && !incGroupKey.isNullOrBlank()) {
                        InviteCodec.encodeStoredGroupRef(inc.threadId.removePrefix("grp-"), incGroupKey)
                    } else {
                        existing?.peerOrGroupKeyHex ?: inc.senderKeyHex
                    }
                    db.chatDao().upsertThread(
                        ThreadEntity(
                            id = inc.threadId,
                            peerOrGroupKeyHex = storedRef,
                            title = existing?.title ?: inc.threadTitle,
                            isGroup = inc.isGroup,
                            isPendingRequest = false,
                            requestReason = existing?.requestReason.orEmpty(),
                            memberCount = existing?.memberCount ?: 2,
                            lastMessagePreview = inc.body,
                            lastMessageState = DeliveryState.DELIVERED.name,
                            lastActivityEpochSec = inc.createdAtEpochSec,
                            unreadCount = (existing?.unreadCount ?: 0) + 1,
                            personalMailboxNodeId = existing?.personalMailboxNodeId,
                        ),
                    )
                    db.chatDao().upsertMessage(
                        MessageEntity(
                            id = inc.messageId,
                            threadId = inc.threadId,
                            senderKeyHex = inc.senderKeyHex,
                            senderName = inc.senderName,
                            body = inc.body,
                            sequenceNumber = inc.sequenceNumber,
                            isOutgoing = false,
                            deliveryState = DeliveryState.DELIVERED.name,
                            transportLabel = inc.transportLabel,
                            mailboxCopies = 0,
                            createdAtEpochSec = inc.createdAtEpochSec,
                        ),
                    )
                }
            }

            // Persist live delivery state transitions (relay OK / direct TCP ACK).
            launch {
                engine.deliveryUpdates.collect { upd ->
                    db.chatDao().updateMessageDelivery(upd.messageId, upd.state.name, upd.mailboxCopies, upd.transportLabel)
                }
            }

            // Keep live engine instance pool aligned with DB changes.
            launch {
                instances.collect { list ->
                    if (list.isNotEmpty()) engine.syncInstances(list)
                }
            }
        }
    }

    fun observeMessages(threadId: String): StateFlow<List<ChatMessage>> = db.chatDao().observeMessages(threadId)
        .map { rows ->
            rows.map { r ->
                ChatMessage(
                    id = r.id,
                    threadId = r.threadId,
                    senderKeyHex = r.senderKeyHex,
                    senderName = r.senderName,
                    body = r.body,
                    sequenceNumber = r.sequenceNumber,
                    isOutgoing = r.isOutgoing,
                    deliveryState = runCatching { DeliveryState.valueOf(r.deliveryState) }.getOrDefault(DeliveryState.QUEUED),
                    transportLabel = r.transportLabel,
                    mailboxCopies = r.mailboxCopies,
                    createdAtEpochSec = r.createdAtEpochSec,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun completeOnboarding(name: String, password: String, initialTags: List<String>) {
        viewModelScope.launch {
            val nativeId = NativeCryptoBridge.deriveIdentityFromSeed("")
            val phrase = NativeCryptoBridge.generateRecoveryPhrase().ifBlank { null }
            val totp = NativeCryptoBridge.generateTotpSecretBase32()
            val profile = identityRepo.registerIdentity(
                displayName = name,
                password = password,
                seedHexOverride = nativeId?.seedHex,
                ed25519HexOverride = nativeId?.ed25519PubHex,
                x25519HexOverride = nativeId?.x25519PubHex,
                fingerprintOverride = nativeId?.shortFingerprint,
                recoveryPhraseOverride = phrase,
                totpSecretOverride = totp,
            )
            _totpSecret.value = totp
            db.deviceDao().upsert(
                LinkedDeviceEntity(
                    deviceId = profile.shortFingerprint,
                    name = "This phone",
                    platform = "Android",
                    isCurrent = true,
                    isNodeOnly = false,
                    isOnline = true,
                    isRevoked = false,
                    lastSeenEpochSec = System.currentTimeMillis() / 1000L,
                ),
            )
            initialTags.forEach { addTagInternal(it, "onboarding") }
            engine.refreshPermissionsAndTransports()
        }
    }

    fun activateDedicatedNodeMode() {
        viewModelScope.launch {
            identityRepo.enableDedicatedNodeMode()
            engine.refreshPermissionsAndTransports()
            engine.requestFullNodeUpgrade()
        }
    }

    fun addTag(raw: String, source: String = "manual") {
        viewModelScope.launch { addTagInternal(raw, source) }
    }

    fun cycleTagVisibility(tag: TagItem) {
        val all = VisibilityLevel.entries
        val next = all[(all.indexOf(tag.visibility) + 1) % all.size]
        viewModelScope.launch { db.tagDao().updateVisibility(tag.id, next.name) }
    }

    fun removeTag(tagId: String) {
        viewModelScope.launch { db.tagDao().deleteById(tagId) }
    }

    fun updateLiveStatus(text: String, visibility: VisibilityLevel) {
        viewModelScope.launch {
            identityRepo.updateProfile {
                it.copy(
                    liveStatus = LiveStatus(
                        kind = "status",
                        text = text.trim(),
                        visibility = visibility,
                        updatedAtEpochSec = System.currentTimeMillis() / 1000L,
                    ),
                )
            }
            _statusBanner.value = "Status saved."
        }
    }

    fun updateCoarseLocation(label: String, visibility: VisibilityLevel) {
        viewModelScope.launch {
            val clean = label.trim()
            val coarseCell = if (clean.isEmpty()) "" else clean.lowercase().take(4)
            identityRepo.updateProfile {
                it.copy(location = CoarseLocation(label = clean, geohashCell = coarseCell, visibility = visibility, isManual = true))
            }
            _statusBanner.value = "Area saved."
        }
    }

    fun togglePassiveSignal(key: String, enabled: Boolean) {
        viewModelScope.launch { db.passiveSignalDao().setEnabled(key, enabled) }
    }

    fun importTagsFromText(raw: String) {
        viewModelScope.launch {
            signalReader.parseDataExportTags(raw).forEach { addTagInternal(it, "import") }
            _statusBanner.value = "Imported interests locally."
        }
    }

    fun setMeshMode(mode: MeshMode) {
        viewModelScope.launch { engine.setMeshMode(mode) }
    }

    fun refreshReachability() {
        viewModelScope.launch { engine.refreshReachability() }
    }

    fun refreshPermissions() {
        viewModelScope.launch { engine.refreshPermissionsAndTransports() }
    }

    fun upgradeToFullNode() {
        viewModelScope.launch {
            val ok = engine.requestFullNodeUpgrade()
            _statusBanner.value = if (ok) "Full node mode turned on." else "This network cannot accept incoming links yet."
        }
    }

    fun downgradeToHelper() {
        viewModelScope.launch {
            engine.downgradeToHelper()
            _statusBanner.value = "Returned to low-power Helper mode."
        }
    }

    fun setGhostMode(enabled: Boolean, passiveForward: Boolean = false) {
        viewModelScope.launch {
            identityRepo.updateProfile { it.copy(ghostMode = enabled, ghostPassiveForward = passiveForward) }
            engine.setGhostMode(enabled, passiveForward)
        }
    }

    fun setNeverFullNode(never: Boolean) {
        viewModelScope.launch {
            identityRepo.updateProfile { it.copy(neverFullNode = never) }
            if (never) engine.downgradeToHelper()
        }
    }

    fun setMaxCensorshipResistance(enabled: Boolean) {
        viewModelScope.launch {
            identityRepo.updateProfile { it.copy(maxCensorshipResistance = enabled) }
            engine.setMaxCensorshipResistance(enabled)
        }
    }

    fun setDailyDataCapMb(mb: Int) {
        viewModelScope.launch { engine.setDailyDataCapMb(mb) }
    }

    fun createChatRequest(peer: PeerSummary): String {
        val threadId = "dm-${peer.publicKeyHex.take(16)}"
        viewModelScope.launch {
            db.chatDao().upsertThread(
                ThreadEntity(
                    id = threadId,
                    peerOrGroupKeyHex = peer.publicKeyHex,
                    title = peer.handle,
                    isGroup = false,
                    isPendingRequest = false,
                    requestReason = peer.matchExplanation.summary(),
                    memberCount = 2,
                    lastMessagePreview = "Conversation ready",
                    lastMessageState = DeliveryState.QUEUED.name,
                    lastActivityEpochSec = System.currentTimeMillis() / 1000L,
                    unreadCount = 0,
                    personalMailboxNodeId = null,
                ),
            )
        }
        return threadId
    }

    fun startChatFromInput(raw: String, onCreated: (String) -> Unit) {
        val parsed = InviteCodec.parse(raw)
        viewModelScope.launch {
            when (parsed) {
                is ParsedInvite.ContactCard -> {
                    val threadId = "dm-${parsed.ed25519Hex.take(16)}"
                    engine.registerPeerContact(
                        peerKeyHex = parsed.ed25519Hex,
                        x25519PubHex = parsed.x25519Hex,
                        displayName = parsed.displayName,
                        lanHost = parsed.lanHost,
                        lanPort = parsed.lanPort,
                    )
                    db.chatDao().upsertThread(
                        ThreadEntity(
                            id = threadId,
                            peerOrGroupKeyHex = parsed.ed25519Hex,
                            title = "${parsed.displayName}#${parsed.ed25519Hex.take(4).uppercase()}",
                            isGroup = false,
                            isPendingRequest = false,
                            requestReason = "Added via invite card",
                            memberCount = 2,
                            lastMessagePreview = "Invite added · ready to message",
                            lastMessageState = DeliveryState.QUEUED.name,
                            lastActivityEpochSec = System.currentTimeMillis() / 1000L,
                            unreadCount = 0,
                            personalMailboxNodeId = null,
                        ),
                    )
                    _statusBanner.value = "Added ${parsed.displayName}."
                    onCreated(threadId)
                }

                is ParsedInvite.LanPeer -> {
                    val me = profile.value
                    val syntheticKey = "${parsed.host}:${parsed.port}".padEnd(16, '0')
                    val threadId = "lan-${parsed.host.replace('.', '_')}-${parsed.port}"
                    if (me != null) {
                        engine.registerPeerContact(
                            peerKeyHex = syntheticKey,
                            x25519PubHex = syntheticKey,
                            displayName = parsed.host,
                            lanHost = parsed.host,
                            lanPort = parsed.port,
                        )
                    }
                    _statusBanner.value = "Sent handshake to ${parsed.host}:${parsed.port}. Peer will appear once it answers."
                    db.chatDao().upsertThread(
                        ThreadEntity(
                            id = threadId,
                            peerOrGroupKeyHex = syntheticKey,
                            title = "${parsed.host}:${parsed.port}",
                            isGroup = false,
                            isPendingRequest = false,
                            requestReason = "Direct LAN address",
                            memberCount = 2,
                            lastMessagePreview = "Waiting for peer handshake…",
                            lastMessageState = DeliveryState.QUEUED.name,
                            lastActivityEpochSec = System.currentTimeMillis() / 1000L,
                            unreadCount = 0,
                            personalMailboxNodeId = null,
                        ),
                    )
                    onCreated(threadId)
                }

                is ParsedInvite.GroupInvite -> joinGroupFromInput(raw, onCreated)
                else -> _statusBanner.value = "Paste a whinechat://card/ link, scan a QR code, or enter IP:port."
            }
        }
    }

    fun createGroup(title: String, members: List<PeerSummary>, onCreated: (String) -> Unit = {}) {
        viewModelScope.launch {
            val clean = title.trim().ifBlank { "Interest group" }
            val gid = UUID.randomUUID().toString().take(8)
            val gKey = InviteCodec.randomGroupKeyHex()
            val threadId = "grp-$gid"
            engine.subscribeGroupTopic(gid, gKey)
            db.chatDao().upsertThread(
                ThreadEntity(
                    id = threadId,
                    peerOrGroupKeyHex = InviteCodec.encodeStoredGroupRef(gid, gKey),
                    title = clean,
                    isGroup = true,
                    isPendingRequest = false,
                    requestReason = "",
                    memberCount = members.size + 1,
                    lastMessagePreview = "Group created · share invite link or QR",
                    lastMessageState = DeliveryState.QUEUED.name,
                    lastActivityEpochSec = System.currentTimeMillis() / 1000L,
                    unreadCount = 0,
                    personalMailboxNodeId = null,
                ),
            )
            _statusBanner.value = "Created group \"$clean\"."
            onCreated(threadId)
        }
    }

    fun joinGroupFromInput(raw: String, onJoined: (String) -> Unit = {}) {
        val parsed = InviteCodec.parse(raw)
        if (parsed !is ParsedInvite.GroupInvite) {
            _statusBanner.value = "Paste a valid whinechat://group/ invite link or scan a group QR code."
            return
        }
        viewModelScope.launch {
            val threadId = "grp-${parsed.groupId}"
            engine.subscribeGroupTopic(parsed.groupId, parsed.groupKeyHex)
            db.chatDao().upsertThread(
                ThreadEntity(
                    id = threadId,
                    peerOrGroupKeyHex = InviteCodec.encodeStoredGroupRef(parsed.groupId, parsed.groupKeyHex),
                    title = parsed.title,
                    isGroup = true,
                    isPendingRequest = false,
                    requestReason = "Joined via invite",
                    memberCount = 2,
                    lastMessagePreview = "Joined group",
                    lastMessageState = DeliveryState.QUEUED.name,
                    lastActivityEpochSec = System.currentTimeMillis() / 1000L,
                    unreadCount = 0,
                    personalMailboxNodeId = null,
                ),
            )
            _statusBanner.value = "Joined group \"${parsed.title}\"."
            onJoined(threadId)
        }
    }

    fun buildInviteForThread(thread: ChatThread): String? {
        if (!thread.isGroup) return null
        val (gid, gkey) = InviteCodec.parseStoredGroupRef(thread.peerOrGroupKeyHex) ?: return null
        return InviteCodec.encodeGroupInvite(gid, gkey, thread.title)
    }

    fun acceptRequest(threadId: String) {
        viewModelScope.launch { db.chatDao().acceptRequest(threadId) }
    }

    fun declineRequest(threadId: String) {
        viewModelScope.launch { db.chatDao().deleteThread(threadId) }
    }

    fun sendMessage(threadId: String, body: String) {
        val clean = body.trim()
        if (clean.isEmpty()) return
        val me = profile.value ?: return
        val currentThread = threads.value.firstOrNull { it.id == threadId } ?: return
        viewModelScope.launch {
            val seq = System.currentTimeMillis()
            val groupRef = InviteCodec.parseStoredGroupRef(currentThread.peerOrGroupKeyHex)
            val msg = engine.sendEncryptedMessage(
                threadId = threadId,
                targetKeyOrGroupId = groupRef?.first ?: currentThread.peerOrGroupKeyHex,
                isGroup = currentThread.isGroup,
                groupKeyHex = groupRef?.second,
                senderKeyHex = me.publicKeyHex,
                senderName = me.displayName,
                body = clean,
                sequenceNumber = seq,
            )
            db.chatDao().upsertMessage(
                MessageEntity(
                    id = msg.id,
                    threadId = msg.threadId,
                    senderKeyHex = msg.senderKeyHex,
                    senderName = msg.senderName,
                    body = msg.body,
                    sequenceNumber = msg.sequenceNumber,
                    isOutgoing = msg.isOutgoing,
                    deliveryState = msg.deliveryState.name,
                    transportLabel = msg.transportLabel,
                    mailboxCopies = msg.mailboxCopies,
                    createdAtEpochSec = msg.createdAtEpochSec,
                ),
            )
            db.chatDao().upsertThread(
                ThreadEntity(
                    id = currentThread.id,
                    peerOrGroupKeyHex = currentThread.peerOrGroupKeyHex,
                    title = currentThread.title,
                    isGroup = currentThread.isGroup,
                    isPendingRequest = false,
                    requestReason = currentThread.requestReason,
                    memberCount = currentThread.memberCount,
                    lastMessagePreview = clean,
                    lastMessageState = msg.deliveryState.name,
                    lastActivityEpochSec = msg.createdAtEpochSec,
                    unreadCount = 0,
                    personalMailboxNodeId = currentThread.personalMailboxNodeId,
                ),
            )
        }
    }

    fun addBlockOrMute(peer: PeerSummary, muteOnly: Boolean) {
        viewModelScope.launch {
            db.blocklistDao().upsert(
                BlocklistEntity(
                    id = peer.publicKeyHex.take(16),
                    name = peer.handle,
                    peerKeyHex = peer.publicKeyHex,
                    reason = if (muteOnly) "Muted locally" else "Blocked locally",
                    isMutedOnly = muteOnly,
                    source = "Local",
                ),
            )
            _statusBanner.value = if (muteOnly) "Muted ${peer.displayName}." else "Blocked ${peer.displayName}."
        }
    }

    fun revokeDevice(deviceId: String) {
        viewModelScope.launch { db.deviceDao().revoke(deviceId) }
    }

    fun pairNode(code: String) {
        viewModelScope.launch {
            val res = engine.pairNodeByCode(code)
            _statusBanner.value = res.fold(onSuccess = { it }, onFailure = { it.message ?: "Pairing failed" })
            if (res.isSuccess) {
                db.deviceDao().upsert(
                    LinkedDeviceEntity(
                        deviceId = "node-${code.take(6)}",
                        name = "Personal node",
                        platform = "Linux",
                        isCurrent = false,
                        isNodeOnly = true,
                        isOnline = false,
                        isRevoked = false,
                        lastSeenEpochSec = System.currentTimeMillis() / 1000L,
                    ),
                )
            }
        }
    }

    fun addUserInstance(kind: String, address: String) {
        val clean = address.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            db.instanceDao().upsert(
                InstanceEntity(
                    id = UUID.randomUUID().toString(),
                    kind = kind.trim().ifBlank { "nostr" },
                    address = clean,
                    operator = "User added",
                    enabled = true,
                    healthScore = 0.5f,
                    latencyMs = 0,
                    userAdded = true,
                ),
            )
        }
    }

    fun toggleInstance(id: String, enabled: Boolean) {
        viewModelScope.launch { db.instanceDao().setEnabled(id, enabled) }
    }

    fun removeInstance(id: String) {
        viewModelScope.launch { db.instanceDao().deleteById(id) }
    }

    fun removeBlockEntry(id: String) {
        viewModelScope.launch { db.blocklistDao().deleteById(id) }
    }

    fun enableTotp(secretBase32: String, code: String) {
        viewModelScope.launch {
            if (NativeCryptoBridge.verifyTotp(secretBase32, code)) {
                identityRepo.updateProfile { it.copy(totpEnabled = true) }
                _statusBanner.value = "Two-step lock enabled."
            } else {
                _statusBanner.value = "Code didn't match. Check your authenticator app and try again."
            }
        }
    }

    fun revealRecoveryPhrase(password: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            onResult(identityRepo.revealRecoveryPhrase(password))
        }
    }

    fun exportBackup(password: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            onResult(runCatching { identityRepo.exportEncryptedBackup(password) }.getOrNull())
        }
    }

    fun importBackup(encoded: String, password: String) {
        viewModelScope.launch {
            runCatching { identityRepo.importEncryptedBackup(encoded, password) }
                .onSuccess { _statusBanner.value = "Identity restored locally." }
                .onFailure { _statusBanner.value = "Could not open backup. Check the text and password." }
        }
    }

    fun startLocalApkServer(): String? = engine.startLocalApkServer()
    fun stopLocalApkServer() = engine.stopLocalApkServer()

    fun clearBanner() {
        _statusBanner.value = null
    }

    private suspend fun seedBundledInstancesIfEmpty() {
        val current = db.instanceDao().observeAll().first()
        if (current.isEmpty()) {
            val bundled = BundledInstancesLoader.loadFromAssets(appContext)
            bundled.forEach { item ->
                db.instanceDao().upsert(
                    InstanceEntity(
                        id = item.id,
                        kind = item.kind,
                        address = item.address,
                        operator = item.operator,
                        enabled = item.enabled,
                        healthScore = item.healthScore,
                        latencyMs = item.latencyMs,
                        userAdded = false,
                    ),
                )
            }
        }
    }

    private suspend fun addTagInternal(raw: String, source: String) {
        val item = tagEngine.createTag(raw, source = source) ?: return
        val existing = db.tagDao().getAll()
        if (existing.any { it.canonicalKey == item.canonicalKey }) return
        db.tagDao().upsert(
            TagEntity(
                id = item.id,
                displayName = item.displayName,
                canonicalKey = item.canonicalKey,
                category = item.category.name,
                visibility = item.visibility.name,
                scriptHint = item.scriptHint,
                source = item.source,
            ),
        )
    }

    private suspend fun refreshPassiveSignals() {
        val detected = signalReader.readPermissionFreeSignals()
        db.passiveSignalDao().upsertAll(
            detected.map {
                PassiveSignalEntity(it.key, it.title, it.detectedValue, it.explanation, it.enabled, it.suggestedTag)
            },
        )
    }
}
