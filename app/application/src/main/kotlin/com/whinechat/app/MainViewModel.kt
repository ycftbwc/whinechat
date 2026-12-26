package com.whinechat.app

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
import com.whinechat.model.TagSuggestion
import com.whinechat.model.VisibilityLevel
import com.whinechat.network.WhineChatEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

class MainViewModel(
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

    private val _freeTextQuery = MutableStateFlow("")
    val freeTextQuery: StateFlow<String> = _freeTextQuery.asStateFlow()

    private val _rejectedTags = MutableStateFlow<Set<String>>(emptySet())
    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    val freeTextSuggestions: StateFlow<List<TagSuggestion>> = combine(_freeTextQuery, tags) { text, existing ->
        tagEngine.suggestFromFreeText(text, existing.map { it.canonicalKey }.toSet())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val relatedSuggestions: StateFlow<List<TagSuggestion>> = tags.map { current ->
        tagEngine.relatedTags(current)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val swipeDeck: StateFlow<List<TagSuggestion>> = combine(tags, _rejectedTags) { existing, rejected ->
        tagEngine.swipeDeck(existing.map { it.canonicalKey }.toSet(), rejected)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            engine.start()
            refreshPassiveSignals()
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
            val profile = identityRepo.registerIdentity(name, password)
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
        }
    }

    fun activateDedicatedNodeMode() {
        viewModelScope.launch {
            identityRepo.enableDedicatedNodeMode()
            engine.refreshReachability()
            engine.requestFullNodeUpgrade()
        }
    }

    fun updateFreeText(text: String) {
        _freeTextQuery.value = text
    }

    fun addTag(raw: String, source: String = "manual") {
        viewModelScope.launch { addTagInternal(raw, source) }
    }

    fun rejectSuggestion(canonicalKey: String) {
        _rejectedTags.value = _rejectedTags.value + canonicalKey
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
        }
    }

    fun updateCoarseLocation(label: String, visibility: VisibilityLevel) {
        viewModelScope.launch {
            val clean = label.trim()
            val coarseCell = if (clean.isEmpty()) "" else clean.lowercase().take(4)
            identityRepo.updateProfile {
                it.copy(location = CoarseLocation(label = clean, geohashCell = coarseCell, visibility = visibility, isManual = true))
            }
        }
    }

    fun togglePassiveSignal(key: String, enabled: Boolean) {
        viewModelScope.launch { db.passiveSignalDao().setEnabled(key, enabled) }
    }

    fun importTagsFromText(raw: String) {
        viewModelScope.launch {
            signalReader.parseDataExportTags(raw).forEach { addTagInternal(it, "import") }
            _statusBanner.value = "Imported suggested tags locally."
        }
    }

    fun setMeshMode(mode: MeshMode) {
        viewModelScope.launch { engine.setMeshMode(mode) }
    }

    fun refreshReachability() {
        viewModelScope.launch { engine.refreshReachability() }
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

    fun createChatRequest(peer: PeerSummary) {
        viewModelScope.launch {
            val threadId = "dm-${peer.publicKeyHex.take(16)}"
            db.chatDao().upsertThread(
                ThreadEntity(
                    id = threadId,
                    peerOrGroupKeyHex = peer.publicKeyHex,
                    title = peer.handle,
                    isGroup = false,
                    isPendingRequest = false,
                    requestReason = peer.matchExplanation.summary(),
                    memberCount = 2,
                    lastMessagePreview = "Request queued locally",
                    lastMessageState = DeliveryState.QUEUED.name,
                    lastActivityEpochSec = System.currentTimeMillis() / 1000L,
                    unreadCount = 0,
                    personalMailboxNodeId = null,
                ),
            )
            _statusBanner.value = "Started conversation with ${peer.displayName}."
        }
    }

    fun createGroup(title: String, members: List<PeerSummary>) {
        viewModelScope.launch {
            val clean = title.trim().ifBlank { "Interest group" }
            val id = "grp-${UUID.randomUUID().toString().take(8)}"
            db.chatDao().upsertThread(
                ThreadEntity(
                    id = id,
                    peerOrGroupKeyHex = id,
                    title = clean,
                    isGroup = true,
                    isPendingRequest = false,
                    requestReason = "",
                    memberCount = members.size + 1,
                    lastMessagePreview = "Group created locally",
                    lastMessageState = DeliveryState.QUEUED.name,
                    lastActivityEpochSec = System.currentTimeMillis() / 1000L,
                    unreadCount = 0,
                    personalMailboxNodeId = null,
                ),
            )
            _statusBanner.value = "Created group \"$clean\"."
        }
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
        viewModelScope.launch {
            val seq = System.currentTimeMillis()
            val msg = engine.enqueueMessage(threadId, me.publicKeyHex, me.displayName, clean, seq)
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
            val currentThread = threads.value.firstOrNull { it.id == threadId }
            if (currentThread != null) {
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
                    kind = kind,
                    address = clean,
                    operator = "User added",
                    enabled = true,
                    healthScore = 0.5f,
                    latencyMs = 0,
                    userAdded = true,
                ),
            )
            engine.syncInstances(instances.value)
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
            val clean = code.trim()
            if (clean.length == 6 && clean.all { it.isDigit() }) {
                identityRepo.updateProfile { it.copy(totpEnabled = true) }
                _statusBanner.value = "Two-step lock enabled for app unlock and device linking."
            } else {
                _statusBanner.value = "Enter a 6-digit code from your authenticator app."
            }
            check(secretBase32.isNotBlank())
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

    fun clearBanner() {
        _statusBanner.value = null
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
