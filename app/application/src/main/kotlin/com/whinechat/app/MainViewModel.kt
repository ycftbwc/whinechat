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
import com.whinechat.model.ForcedTransportMode
import com.whinechat.model.IdentityProfile
import com.whinechat.model.InstanceEntry
import com.whinechat.model.LinkedDevice
import com.whinechat.model.LiveStatus
import com.whinechat.model.MatchExplanation
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.PassiveSignalItem
import com.whinechat.model.PeerSummary
import com.whinechat.model.TagCategory
import com.whinechat.model.TagItem
import com.whinechat.model.VisibilityLevel
import com.whinechat.network.BundledInstancesLoader
import com.whinechat.network.CooccurrenceTracker
import com.whinechat.network.InviteCodec
import com.whinechat.network.MediaNowPlayingBus
import com.whinechat.network.NativeCryptoBridge
import com.whinechat.network.ParsedInvite
import com.whinechat.network.RustBackedEngine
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
    val discoveredPeers: StateFlow<List<PeerSummary>> = combine(engine.discoveredPeers, tags, blocklist) { rawPeers, myTags, blocked ->
        val blockedKeys = blocked.filterNot { it.isMutedOnly }.map { it.peerKeyHex }.toSet()
        val myKeys = myTags.associateBy { it.canonicalKey }
        rawPeers
            .filterNot { it.publicKeyHex in blockedKeys }
            .map { peer ->
                val shared = peer.tags.filter { myKeys.containsKey(it.trim().lowercase()) }
                val score = (shared.size * 1.5f) + (if (peer.isNearbyRadio) 1.0f else 0.2f)
                peer.copy(
                    matchExplanation = MatchExplanation(
                        sharedTags = shared,
                        coarseDistanceLabel = peer.coarseLocationLabel,
                        score = score,
                    ),
                )
            }.sortedByDescending { it.matchExplanation.score }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _totpSecret = MutableStateFlow("")
    val totpSecret: StateFlow<String> = _totpSecret.asStateFlow()

    private val _myInviteLink = MutableStateFlow("")
    val myInviteLink: StateFlow<String> = _myInviteLink.asStateFlow()

    private val _deviceLinkQr = MutableStateFlow("")
    val deviceLinkQr: StateFlow<String> = _deviceLinkQr.asStateFlow()

    private val _pendingDeepLink = MutableStateFlow<String?>(null)

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    val relatedTags: StateFlow<List<String>> = combine(tags, discoveredPeers) { myTags, peers ->
        CooccurrenceTracker.suggestRelated(myTags.map { it.displayName }, peers)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val nowPlayingTrack: StateFlow<String> = MediaNowPlayingBus.currentTrack

    private val _nodeHealth = MutableStateFlow<Map<String, Triple<Boolean, Int, Int>>>(emptyMap())
    val nodeHealth: StateFlow<Map<String, Triple<Boolean, Int, Int>>> = _nodeHealth.asStateFlow()

    private val knownInstanceIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val messageFlows = java.util.concurrent.ConcurrentHashMap<String, StateFlow<List<ChatMessage>>>()

    init {
        identityRepo.argon2Hasher = { pw, salt -> NativeCryptoBridge.argon2idHashHex(pw, salt) }
        (engine as? RustBackedEngine)?.let { re ->
            re.bindOutboxDao(db.outboxDao())
            re.onRatchetSessionChanged = { peerKey, sessJson ->
                viewModelScope.launch { identityRepo.saveRatchetSession(peerKey, sessJson) }
            }
            re.onRevocationReceived = { revokedKey, reason ->
                viewModelScope.launch {
                    db.deviceDao().revoke(revokedKey)
                    _statusBanner.value = "Device revocation received ($reason)."
                }
            }
            re.onUnifiedPushEndpointChanged = { url ->
                viewModelScope.launch { identityRepo.saveUnifiedPushEndpoint(url) }
            }
            re.onDiscoveredInstance = { kind, address ->
                val id = "$kind:${address.substringAfter("://").substringBefore('/')}"
                if (knownInstanceIds.size < 300 && knownInstanceIds.add(id)) {
                    viewModelScope.launch {
                        db.instanceDao().upsert(
                            InstanceEntity(id, kind, address, "NIP-65/66 learned", true, 0.5f, 0, false),
                        )
                    }
                }
            }
            re.onDeviceSyncReceived = { syncJson ->
                viewModelScope.launch { applyIncomingDeviceSync(syncJson) }
            }
            re.onGroupRekeyReceived = { gid, newKey ->
                viewModelScope.launch {
                    val existing = db.chatDao().observeThreads().first().firstOrNull { it.id == "grp-$gid" }
                    if (existing != null) {
                        db.chatDao().upsertThread(
                            existing.copy(peerOrGroupKeyHex = InviteCodec.encodeStoredGroupRef(gid, newKey)),
                        )
                        _statusBanner.value = "Group \"${existing.title}\" rotated its encryption key."
                    }
                }
            }
            re.onNodeHealthUpdated = { code, online, rtt, blobs ->
                _nodeHealth.value = _nodeHealth.value + (code to Triple(online, rtt, blobs))
            }
            re.onPeerContactLearned = { ed, x, name, lanHost, lanPort ->
                viewModelScope.launch {
                    identityRepo.savePeerContact(ed, "$x|$name|${lanHost.orEmpty()}|${lanPort ?: 0}")
                    if (!lanHost.isNullOrBlank() && lanPort != null && lanPort > 0) {
                        val placeholderId = "lan-${lanHost.replace('.', '_')}-$lanPort"
                        val realThreadId = "dm-${ed.take(16)}"
                        val existingPlaceholder = db.chatDao().observeThreads().first().firstOrNull { it.id == placeholderId }
                        if (existingPlaceholder != null) {
                            db.chatDao().upsertThread(
                                existingPlaceholder.copy(
                                    id = realThreadId,
                                    peerOrGroupKeyHex = ed,
                                    title = "$name#${ed.take(4).uppercase()}",
                                    requestReason = "Local Wi-Fi ($lanHost)",
                                ),
                            )
                            db.chatDao().deleteThread(placeholderId)
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            seedBundledInstancesIfEmpty()
            db.instanceDao().observeAll().first().forEach { knownInstanceIds.add(it.id) }
            (engine as? RustBackedEngine)?.let { re ->
                re.loadPersistedRatchetSessions(identityRepo.loadRatchetSessions())
                re.loadPairedNodes(identityRepo.loadPairedNodes())
                re.loadPersistedPeerContacts(identityRepo.loadPeerContacts())
            }
            val savedMode = identityRepo.loadMeshMode()?.let { runCatching { MeshMode.valueOf(it) }.getOrNull() } ?: MeshMode.MESH_PLUS
            val savedCapMb = identityRepo.loadDailyCapMb() ?: 1024
            engine.setDailyDataCapMb(savedCapMb)
            engine.start()
            engine.setMeshMode(savedMode)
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
                        val friendTags = tList.filter { it.visibility == VisibilityLevel.FRIENDS_ONLY }.map { it.displayName }
                        engine.setRestrictedTags(friendTags)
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
                            isPendingRequest = existing?.isPendingRequest ?: (!inc.isGroup),
                            requestReason = existing?.requestReason?.ifBlank { "Message request via ${inc.transportLabel}" }
                                ?: "Message request via ${inc.transportLabel}",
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
                    if (upd.state == DeliveryState.DELIVERED) {
                        threads.value.forEach { t ->
                            val msgs = messageFlows[t.id]?.value.orEmpty()
                            if (msgs.any { it.id == upd.messageId }) {
                                db.chatDao().updateThreadLastState(t.id, DeliveryState.DELIVERED.name)
                            }
                        }
                    }
                }
            }

            // Keep live engine instance pool aligned with DB changes.
            launch {
                instances.collect { list ->
                    if (list.isNotEmpty()) engine.syncInstances(list)
                }
            }
            launch {
                blocklist.collect { entries ->
                    val blockedKeys = entries.filterNot { it.isMutedOnly }.map { it.peerKeyHex }.toSet()
                    engine.setBlockedPeerKeys(blockedKeys)
                }
            }
        }
    }

    fun observeMessages(threadId: String): StateFlow<List<ChatMessage>> =
        messageFlows.computeIfAbsent(threadId) { id ->
            db.chatDao().observeMessages(id)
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
        }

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

    fun exitDedicatedNodeMode() {
        viewModelScope.launch {
            identityRepo.disableDedicatedNodeMode()
            _statusBanner.value = "Switched back to personal phone mode."
        }
    }

    fun cycleAvatarSeed() {
        viewModelScope.launch {
            identityRepo.updateProfile { it.copy(avatarSeed = (it.avatarSeed + 1) % 6) }
        }
    }

    fun setAppLockEnabled(enabled: Boolean) {
        viewModelScope.launch {
            identityRepo.updateProfile { it.copy(appLockEnabled = enabled) }
            _statusBanner.value = if (enabled) "App lock enabled." else "App lock disabled."
        }
    }

    fun verifyUnlockPassword(password: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            onResult(identityRepo.verifyPassword(password))
        }
    }

    fun verifyUnlockTotp(code: String): Boolean {
        val secret = _totpSecret.value
        return secret.isNotBlank() && NativeCryptoBridge.verifyTotp(secret, code)
    }

    fun setForcedTransport(mode: ForcedTransportMode) {
        viewModelScope.launch {
            engine.setForcedTransport(mode)
            _statusBanner.value = "Transport preference: ${mode.label}."
        }
    }

    fun generateDeviceLinkQr(pin: String) {
        viewModelScope.launch {
            val cleanPin = pin.filter { it.isDigit() }.take(6)
            val me = profile.value ?: return@launch
            if (cleanPin.length < 4) {
                _statusBanner.value = "Enter a 4 to 6 digit linking PIN."
                return@launch
            }
            val seed = identityRepo.getOrCreateSeedHex()
            _deviceLinkQr.value = InviteCodec.encodeDeviceLink(seed, cleanPin, me.displayName)
        }
    }

    fun clearDeviceLinkQr() {
        _deviceLinkQr.value = ""
    }

    fun linkExistingDevice(rawLink: String, enteredPin: String, localPassword: String) {
        val parsed = InviteCodec.parse(rawLink)
        if (parsed !is ParsedInvite.DeviceLink) {
            _statusBanner.value = "Paste or scan a valid whinechat://link/ code."
            return
        }
        if (parsed.pin != enteredPin.trim()) {
            _statusBanner.value = "Linking PIN didn't match."
            return
        }
        viewModelScope.launch {
            val nativeId = NativeCryptoBridge.deriveIdentityFromSeed(parsed.seedHex)
            val created = identityRepo.registerIdentity(
                displayName = parsed.displayName,
                password = localPassword,
                seedHexOverride = parsed.seedHex,
                ed25519HexOverride = nativeId?.ed25519PubHex,
                x25519HexOverride = nativeId?.x25519PubHex,
                fingerprintOverride = nativeId?.shortFingerprint,
            )
            db.deviceDao().upsert(
                LinkedDeviceEntity(
                    deviceId = created.shortFingerprint,
                    name = "Linked phone",
                    platform = "Android",
                    isCurrent = true,
                    isNodeOnly = false,
                    isOnline = true,
                    isRevoked = false,
                    lastSeenEpochSec = System.currentTimeMillis() / 1000L,
                ),
            )
            _statusBanner.value = "Device linked to ${created.handle}."
        }
    }

    fun handleIncomingDeepLink(url: String) {
        if (url.isBlank()) return
        if (isOnboarded.value != true) {
            _pendingDeepLink.value = url
            return
        }
        when (InviteCodec.parse(url)) {
            is ParsedInvite.ContactCard, is ParsedInvite.LanPeer -> startChatFromInput(url) {}
            is ParsedInvite.GroupInvite -> joinGroupFromInput(url) {}
            is ParsedInvite.NodePairing -> pairNode(url)
            else -> _statusBanner.value = "Opened unrecognized WhineChat link."
        }
    }

    fun consumePendingDeepLinkIfAny() {
        val url = _pendingDeepLink.value ?: return
        _pendingDeepLink.value = null
        handleIncomingDeepLink(url)
    }

    fun invitePeerToExistingGroup(peer: PeerSummary, groupThread: ChatThread) {
        viewModelScope.launch {
            val invite = buildInviteForThread(groupThread) ?: return@launch
            val dmThreadId = createChatRequest(peer)
            sendMessage(dmThreadId, "Join my WhineChat group \"${groupThread.title}\": $invite")
            _statusBanner.value = "Sent invite to ${peer.displayName}."
        }
    }

    fun exportOfflineBundleText(onResult: (String) -> Unit) {
        viewModelScope.launch { onResult(engine.exportSignedPeerBundle()) }
    }

    fun importOfflineBundleText(text: String) {
        viewModelScope.launch {
            val n = engine.importOfflineBundle(text)
            _statusBanner.value = if (n > 0) "Imported $n offline item(s)." else "No valid offline items found."
        }
    }

    fun exportBlocklistJson(): String {
        return blocklist.value.joinToString("\n") { "${it.peerKeyHex}|${it.name}|${it.reason}|${it.isMutedOnly}" }
    }

    fun importBlocklistText(raw: String) {
        viewModelScope.launch {
            var count = 0
            raw.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                val parts = line.split('|', limit = 4)
                val pk = parts[0].trim()
                if (pk.length >= 16) {
                    db.blocklistDao().upsert(
                        BlocklistEntity(
                            id = pk.take(16),
                            name = parts.getOrNull(1)?.ifBlank { "Peer" } ?: "Peer",
                            peerKeyHex = pk,
                            reason = parts.getOrNull(2)?.ifBlank { "Imported list" } ?: "Imported list",
                            isMutedOnly = parts.getOrNull(3)?.toBooleanStrictOrNull() ?: false,
                            source = "Community import",
                        ),
                    )
                    count += 1
                }
            }
            _statusBanner.value = if (count > 0) "Imported $count blocklist entries." else "No valid blocklist lines found."
        }
    }

    fun suggestTagsFromInstalledApps() {
        viewModelScope.launch {
            val suggested = signalReader.suggestCategoriesFromInstalledApps()
            if (suggested.isEmpty()) {
                _statusBanner.value = "No category suggestions found on this device."
            } else {
                suggested.forEach { addTagInternal(it, "app-category") }
                _statusBanner.value = "Added local category suggestions: ${suggested.joinToString(", ")}"
            }
        }
    }

    fun verifySignedBundle(bundleJson: String, pinnedPubHex: String) {
        val okManifest = NativeCryptoBridge.verifyUpdateManifestJson(bundleJson, pinnedPubHex)
        val okInstances = NativeCryptoBridge.verifyInstanceBundleJson(bundleJson, pinnedPubHex)
        _statusBanner.value = when {
            okManifest -> "Verified signed update manifest."
            okInstances -> "Verified signed instance list bundle."
            else -> "Signature check failed (or requires native Rust core)."
        }
    }

    fun playAcousticCard() {
        viewModelScope.launch {
            val ok = engine.playAcousticCard()
            _statusBanner.value = if (ok) "Played acoustic contact tone." else "Could not play audio tone."
        }
    }

    fun listenAcousticCard() {
        viewModelScope.launch {
            _statusBanner.value = "Listening for 5 seconds…"
            val text = engine.listenAcousticCard()
            _statusBanner.value = if (!text.isNullOrBlank()) "Heard offline card: $text" else "No acoustic card detected."
        }
    }

    fun setNowPlayingEnabled(enabled: Boolean) {
        MediaNowPlayingBus.enabledByUser = enabled
        if (!enabled) MediaNowPlayingBus.clear()
    }

    fun rotateGroupKey(thread: ChatThread) {
        val (gid, _) = InviteCodec.parseStoredGroupRef(thread.peerOrGroupKeyHex) ?: return
        val newKey = InviteCodec.randomGroupKeyHex()
        viewModelScope.launch {
            db.chatDao().upsertThread(
                ThreadEntity(
                    id = thread.id,
                    peerOrGroupKeyHex = InviteCodec.encodeStoredGroupRef(gid, newKey),
                    title = thread.title,
                    isGroup = true,
                    isPendingRequest = false,
                    requestReason = "",
                    memberCount = thread.memberCount,
                    lastMessagePreview = "Group key rotated",
                    lastMessageState = DeliveryState.HANDED_TO_NETWORK.name,
                    lastActivityEpochSec = System.currentTimeMillis() / 1000L,
                    unreadCount = 0,
                    personalMailboxNodeId = thread.personalMailboxNodeId,
                ),
            )
            val peerKeys = discoveredPeers.value.map { it.publicKeyHex }
            engine.removeMlsMemberAndRotate(gid, 1)
            engine.sendGroupRekey(gid, newKey, peerKeys)
            _statusBanner.value = "Rotated encryption key for \"${thread.title}\". Share new QR to re-invite members."
        }
    }

    fun syncLinkedDevicesNow() {
        viewModelScope.launch {
            val payload = tags.value.joinToString("\n") { "tag:${it.displayName}:${it.visibility.name}" }
            val ok = engine.publishDeviceSync(payload)
            _statusBanner.value = if (ok) "Sent encrypted state sync to linked devices." else "Saved locally; will sync when online."
        }
    }

    fun refreshPairedNodeHealth() {
        viewModelScope.launch {
            val res = engine.pollPairedNodeHealth()
            if (res.isEmpty()) {
                _statusBanner.value = "No paired node endpoints saved yet."
            } else {
                val up = res.count { it.value.first }
                _statusBanner.value = "Node health checked: $up/${res.size} reachable."
            }
        }
    }

    private suspend fun applyIncomingDeviceSync(syncText: String) {
        var added = 0
        syncText.lines().forEach { line ->
            if (line.startsWith("tag:")) {
                val parts = line.split(':', limit = 3)
                val name = parts.getOrNull(1)?.trim().orEmpty()
                if (name.isNotBlank()) {
                    addTagInternal(name, "device-sync")
                    added += 1
                }
            }
        }
        if (added > 0) _statusBanner.value = "Synced $added interest(s) from another device."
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
        viewModelScope.launch {
            db.passiveSignalDao().setEnabled(key, enabled)
            val label = passiveSignals.value.firstOrNull { it.key == key }?.title ?: key
            _statusBanner.value = if (enabled) {
                "Enabled local reading for $label."
            } else {
                "Paused $label."
            }
        }
    }

    fun importTagsFromText(raw: String) {
        viewModelScope.launch {
            signalReader.parseDataExportTags(raw).forEach { addTagInternal(it, "import") }
            _statusBanner.value = "Imported interests locally."
        }
    }

    fun setMeshMode(mode: MeshMode) {
        viewModelScope.launch {
            identityRepo.saveMeshMode(mode.name)
            engine.setMeshMode(mode)
        }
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
        viewModelScope.launch {
            identityRepo.saveDailyCapMb(mb)
            engine.setDailyDataCapMb(mb)
        }
    }

    fun createChatRequest(peer: PeerSummary): String {
        val threadId = "dm-${peer.publicKeyHex.take(16)}"
        viewModelScope.launch {
            engine.startWebRtcSession(peer.publicKeyHex)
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
            engine.createMlsGroup(gid, members.map { it.publicKeyHex })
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
        viewModelScope.launch {
            val currentThread = threads.value.firstOrNull { it.id == threadId }
                ?: db.chatDao().observeThreads().first().firstOrNull { t -> t.id == threadId }?.let { t ->
                    ChatThread(
                        id = t.id,
                        peerOrGroupKeyHex = t.peerOrGroupKeyHex,
                        title = t.title,
                        isGroup = t.isGroup,
                        isPendingRequest = t.isPendingRequest,
                        requestReason = t.requestReason,
                        memberCount = t.memberCount,
                        lastMessagePreview = t.lastMessagePreview,
                        lastMessageState = t.lastMessageState?.let { runCatching { DeliveryState.valueOf(it) }.getOrNull() },
                        lastActivityEpochSec = t.lastActivityEpochSec,
                        unreadCount = t.unreadCount,
                        personalMailboxNodeId = t.personalMailboxNodeId,
                    )
                }
                ?: return@launch
            val msgId = UUID.randomUUID().toString()
            val seq = System.currentTimeMillis()
            val nowSec = seq / 1000L

            // Insert immediately so the message bubble never waits for network I/O or disappears.
            db.chatDao().upsertMessage(
                MessageEntity(
                    id = msgId,
                    threadId = threadId,
                    senderKeyHex = me.publicKeyHex,
                    senderName = me.displayName,
                    body = clean,
                    sequenceNumber = seq,
                    isOutgoing = true,
                    deliveryState = DeliveryState.QUEUED.name,
                    transportLabel = "Sending…",
                    mailboxCopies = 0,
                    createdAtEpochSec = nowSec,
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
                    lastMessageState = DeliveryState.QUEUED.name,
                    lastActivityEpochSec = nowSec,
                    unreadCount = 0,
                    personalMailboxNodeId = currentThread.personalMailboxNodeId,
                ),
            )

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
                messageIdOverride = msgId,
            )
            db.chatDao().updateMessageDeliveryIfNotDelivered(
                msg.id,
                msg.deliveryState.name,
                msg.mailboxCopies,
                msg.transportLabel,
            )
            db.chatDao().updateThreadLastStateIfNotDelivered(currentThread.id, msg.deliveryState.name)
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
        viewModelScope.launch {
            db.deviceDao().revoke(deviceId)
            engine.broadcastRevocation(deviceId, "revoked_by_owner")
            _statusBanner.value = "Revoked device and broadcast signed tombstone."
        }
    }

    fun pairNode(code: String) {
        viewModelScope.launch {
            val res = engine.pairNodeByCode(code)
            _statusBanner.value = res.fold(onSuccess = { it }, onFailure = { it.message ?: "Pairing failed" })
            if (res.isSuccess) {
                val parsed = InviteCodec.parse(code) as? ParsedInvite.NodePairing
                if (parsed != null && !parsed.host.isNullOrBlank()) {
                    identityRepo.savePairedNode(parsed.code, "${parsed.host}:${parsed.port}")
                }
                db.deviceDao().upsert(
                    LinkedDeviceEntity(
                        deviceId = "node-${code.take(6)}",
                        name = "Personal node",
                        platform = "Linux",
                        isCurrent = false,
                        isNodeOnly = true,
                        isOnline = true,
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
        val existing = db.passiveSignalDao().observeAll().first().associate { it.key to it.enabled }
        val detected = signalReader.readPermissionFreeSignals(existing)
        db.passiveSignalDao().upsertAll(
            detected.map {
                PassiveSignalEntity(it.key, it.title, it.detectedValue, it.explanation, it.enabled, it.suggestedTag)
            },
        )
    }
}
