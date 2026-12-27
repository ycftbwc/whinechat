package com.whinechat.network

import com.whinechat.model.InstanceEntry
import com.whinechat.model.MatchExplanation
import com.whinechat.model.PeerSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

/**
 * Persistent TLS WebSocket transport speaking NIP-01 over real public Nostr
 * relays from `instances.json`. All published events are signed with real
 * BIP-340 Schnorr signatures via [NativeCryptoBridge.signNostrEventJson].
 */
class NostrRelayTransport(
    private val onPeerDiscovered: (peer: PeerSummary, x25519Hex: String) -> Unit,
    private val onIncomingCipherEnvelope: (envelopeJson: String) -> Unit,
    private val onRelayAcceptedEvent: (eventId: String, msgIdHint: String?) -> Unit,
    private val onStatusChanged: (connectedCount: Int, totalTarget: Int, latencyMs: Int, note: String) -> Unit,
    private val onFailureSignal: (isDns: Boolean, isTls: Boolean, isTcp: Boolean) -> Unit = { _, _, _ -> },
    private val onDiscoveredRelayUrl: (url: String) -> Unit = {},
    private val onPeerMlsKeyPackage: (peerPubHex: String, kpB64: String) -> Unit = { _, _ -> },
    private val onNegentropyMessage: (subId: String, msgHex: String) -> Unit = { _, _ -> },
) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun buildClient(doh: Boolean, tor: Boolean): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .apply {
            if (doh) dns(DohDnsResolver())
            if (tor) proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050)))
        }
        .build()

    @Volatile private var activeDoh: Boolean = false
    @Volatile private var activeTor: Boolean = false
    @Volatile private var client: OkHttpClient = buildClient(doh = false, tor = false)
    private val lastRoutingRebuildMs = AtomicLong(0L)

    fun configureRouting(doh: Boolean, tor: Boolean) {
        if (doh == activeDoh && tor == activeTor) return
        val now = System.currentTimeMillis()
        val prev = lastRoutingRebuildMs.get()
        if (prev != 0L && now - prev < 15_000L) return
        lastRoutingRebuildMs.set(now)
        activeDoh = doh
        activeTor = tor
        client = buildClient(doh, tor)
        if (poolUrls.isNotEmpty()) {
            val urls = poolUrls
            val target = targetCount.get().coerceAtMost(urls.size)
            closeAllSockets("routing")
            isStopped.set(false)
            urls.take(target).forEach { connectRelay(it) }
        }
    }

    private val openSockets = ConcurrentHashMap<String, WebSocket>()
    private val pendingSockets = ConcurrentHashMap<String, WebSocket>()
    private val latencies = ConcurrentHashMap<String, Int>()
    private val pendingEventMsgIds = ConcurrentHashMap<String, String>()
    private val inboxTopics = ConcurrentHashMap.newKeySet<String>()
    private val rendezvousTopics = ConcurrentHashMap.newKeySet<String>()
    private val seenDiscoveredRelays = ConcurrentHashMap.newKeySet<String>()
    private val failedUrlCooldowns = ConcurrentHashMap<String, Long>()
    private val rejectedPublishRelays = ConcurrentHashMap.newKeySet<String>()
    private val targetCount = AtomicInteger(5)
    private val isStopped = AtomicBoolean(false)
    private val lastFailureReplaceMs = AtomicLong(0L)
    private val lastEmittedStatus = java.util.concurrent.atomic.AtomicReference<Pair<Int, String>?>(null)
    private var localSeedHex: String = ""
    private var localEd25519Hex: String = ""
    @Volatile private var poolUrls: List<String> = emptyList()
    @Volatile internal var allowLoopbackWsForTest: Boolean = false
    private val idByUrl = ConcurrentHashMap<String, String>()

    fun configureIdentity(seedHex: String, ed25519Hex: String) {
        localSeedHex = seedHex
        localEd25519Hex = ed25519Hex
        if (ed25519Hex.isNotBlank()) {
            inboxTopics.add("dm-${ed25519Hex.take(16)}")
            refreshInboxSubscriptions()
        }
    }

    fun addInboxTopic(topic: String) {
        if (topic.isBlank()) return
        if (inboxTopics.add(topic)) {
            refreshInboxSubscriptions()
        }
    }

    fun setTagRendezvousTopics(topics: List<String>) {
        rendezvousTopics.clear()
        rendezvousTopics.add("whinechat")
        topics.take(10).forEach { if (it.isNotBlank()) rendezvousTopics.add(it) }
        openSockets.values.forEach { subscribeDiscovery(it) }
    }

    fun start(instances: List<InstanceEntry>, maxRelays: Int = 5) {
        isStopped.set(false)
        updatePool(instances, maxRelays)
    }

    /**
     * Picks deterministic anchor relays first so any two phones share at least
     * 2 live public relays, then fills remaining slots with health-weighted relays.
     */
    internal fun selectCandidateRelays(
        newUrls: List<String>,
        pickedUrls: List<String>,
        target: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<String> {
        val eligible = newUrls.filter { url ->
            !rejectedPublishRelays.contains(url) && (failedUrlCooldowns[url] ?: 0L) <= nowMs
        }
        val anchors = eligible.take(2)
        val newUrlSet = newUrls.toSet()
        val weighted = pickedUrls.filter { it in newUrlSet && it !in anchors && !rejectedPublishRelays.contains(it) && (failedUrlCooldowns[it] ?: 0L) <= nowMs }
        return (anchors + weighted + eligible).distinct().take(target)
    }

    /**
     * Updates the candidate relay pool without tearing down or rotating healthy
     * already-open connections. Only closes relays that were explicitly removed
     * or disabled by the user, and tops up only if under target.
     */
    fun updatePool(instances: List<InstanceEntry>, maxRelays: Int = targetCount.get().coerceAtLeast(5)) {
        val enabledRelays = instances.filter {
            it.enabled && it.kind == "nostr" &&
                (it.address.startsWith("wss://") || (allowLoopbackWsForTest && it.address.startsWith("ws://127.0.0.1:")))
        }
        enabledRelays.forEach { idByUrl[it.address.trim()] = it.id }
        val newUrls = enabledRelays.map { it.address.trim() }.distinct()
        poolUrls = newUrls
        val newUrlSet = newUrls.toSet()
        seenDiscoveredRelays.addAll(newUrls.take(200))

        if (newUrls.isEmpty()) {
            closeAllSockets("disabled")
            emitStatus()
            return
        }
        val target = maxRelays.coerceAtMost(newUrls.size)
        targetCount.set(target)

        // Close ONLY relays no longer in the enabled pool.
        openSockets.keys.filter { it !in newUrlSet }.forEach { url ->
            latencies.remove(url)
            openSockets.remove(url)?.close(1000, "removed")
        }
        pendingSockets.keys.filter { it !in newUrlSet }.forEach { url ->
            pendingSockets.remove(url)?.close(1000, "removed")
        }

        if (isStopped.get()) return

        val inUseCount = (openSockets.keys + pendingSockets.keys).size
        val needed = target - inUseCount
        if (needed > 0) {
            val now = System.currentTimeMillis()
            val pickedJson = NativeCryptoBridge.poolPickSubsetJson("nostr", target + 2)
            val pickedUrls = runCatching {
                json.parseToJsonElement(pickedJson).jsonArray
                    .mapNotNull { it.jsonObject["address"]?.jsonPrimitive?.content?.trim() }
                    .filter { it.startsWith("wss://") && it in newUrlSet }
            }.getOrDefault(emptyList())
            val candidates = selectCandidateRelays(newUrls, pickedUrls, newUrls.size, now)
                .filter { !openSockets.containsKey(it) && !pendingSockets.containsKey(it) }
            candidates.take(needed).forEach { connectRelay(it) }
        }
        emitStatus()
    }

    internal fun trackedRelayCount(): Int = (openSockets.keys + pendingSockets.keys).size

    internal fun seenRelayCount(): Int = seenDiscoveredRelays.size

    private fun connectRelay(url: String) {
        if (isStopped.get() || openSockets.containsKey(url) || pendingSockets.containsKey(url)) return
        val startedNs = System.nanoTime()
        val req = Request.Builder().url(url).build()
        val ws = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    pendingSockets.remove(url, webSocket)
                    if (isStopped.get() || url !in poolUrls) {
                        webSocket.close(1000, "stopped")
                        return
                    }
                    failedUrlCooldowns.remove(url)
                    val rtt = ((System.nanoTime() - startedNs) / 1_000_000L).toInt().coerceAtLeast(1)
                    latencies[url] = rtt
                    openSockets[url] = webSocket
                    idByUrl[url]?.let { id ->
                        NativeCryptoBridge.poolRecordOutcome(id, true, rtt, 256L, System.currentTimeMillis() / 1000L)
                    }
                    subscribeDiscovery(webSocket)
                    subscribeInbox(webSocket)
                    emitStatus()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleRelayMessage(url, text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val wasTracked = openSockets.remove(url, webSocket) || pendingSockets.remove(url, webSocket)
                    latencies.remove(url)
                    if (!wasTracked || isStopped.get()) return

                    val now = System.currentTimeMillis()
                    failedUrlCooldowns[url] = now + 60_000L
                    idByUrl[url]?.let { id ->
                        NativeCryptoBridge.poolRecordOutcome(id, false, 0, 0L, now / 1000L)
                    }
                    val isDns = t is UnknownHostException
                    val isTls = t is SSLException
                    val isTcp = !isDns && !isTls
                    if (openSockets.isEmpty()) {
                        onFailureSignal(isDns, isTls, isTcp)
                    }
                    emitStatus()

                    // Rate-limited single fallback replacement (max 1 per 5s, respects 60s URL cooldown).
                    val lastRep = lastFailureReplaceMs.get()
                    if ((openSockets.keys + pendingSockets.keys).size < targetCount.get() && now - lastRep >= 5_000L) {
                        if (lastFailureReplaceMs.compareAndSet(lastRep, now)) {
                            val replacement = poolUrls.firstOrNull {
                                it != url && !openSockets.containsKey(it) && !pendingSockets.containsKey(it) &&
                                    (failedUrlCooldowns[it] ?: 0L) <= now
                            }
                            if (replacement != null) connectRelay(replacement)
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    val wasTracked = openSockets.remove(url, webSocket) || pendingSockets.remove(url, webSocket)
                    latencies.remove(url)
                    if (wasTracked && !isStopped.get() && code != 1000) {
                        emitStatus()
                        val now = System.currentTimeMillis()
                        val lastRep = lastFailureReplaceMs.get()
                        if ((openSockets.keys + pendingSockets.keys).size < targetCount.get() && now - lastRep >= 5_000L) {
                            if (lastFailureReplaceMs.compareAndSet(lastRep, now)) {
                                val replacement = poolUrls.firstOrNull {
                                    !openSockets.containsKey(it) && !pendingSockets.containsKey(it) &&
                                        (failedUrlCooldowns[it] ?: 0L) <= now
                                }
                                if (replacement != null) connectRelay(replacement)
                            }
                        }
                    }
                }
            },
        )
        pendingSockets[url] = ws
    }

    private fun subscribeDiscovery(ws: WebSocket) {
        val topics = if (rendezvousTopics.isNotEmpty()) rendezvousTopics.toList() else listOf("whinechat")
        val req = buildJsonArray {
            add("REQ")
            add("wc-disc")
            add(
                buildJsonObject {
                    put("kinds", buildJsonArray { add(30078) })
                    put("#t", buildJsonArray { topics.forEach { add(it) } })
                    put("limit", 30)
                },
            )
        }.toString()
        ws.send(req)
        // Also listen for NIP-65 (kind 10002) and NIP-66 (kind 30166) relay discovery events.
        val nip65 = buildJsonArray {
            add("REQ")
            add("wc-nip65")
            add(
                buildJsonObject {
                    put("kinds", buildJsonArray { add(10002); add(30166) })
                    put("limit", 12)
                },
            )
        }.toString()
        ws.send(nip65)
    }

    private fun subscribeInbox(ws: WebSocket) {
        if (inboxTopics.isEmpty()) return
        ws.send("""["CLOSE","wc-inbox"]""")
        val req = buildJsonArray {
            add("REQ")
            add("wc-inbox")
            add(
                buildJsonObject {
                    put("kinds", buildJsonArray { add(30078); add(30079) })
                    put("#t", buildJsonArray { inboxTopics.forEach { add(it) } })
                    put("limit", 50)
                },
            )
        }.toString()
        ws.send(req)
    }

    /** Re-tops up relay sockets dropped by NAT/carrier idle timeouts. */
    fun ensureConnected() {
        if (isStopped.get() || poolUrls.isEmpty()) return
        val needed = targetCount.get() - trackedRelayCount()
        if (needed <= 0) return
        val now = System.currentTimeMillis()
        poolUrls
            .filter { !openSockets.containsKey(it) && !pendingSockets.containsKey(it) && !rejectedPublishRelays.contains(it) }
            .filter { (failedUrlCooldowns[it] ?: 0L) <= now }
            .take(needed)
            .forEach { connectRelay(it) }
    }

    private fun refreshInboxSubscriptions() {
        openSockets.values.forEach { subscribeInbox(it) }
    }

    fun publishPresence(
        displayName: String,
        fp: String,
        ed25519Hex: String,
        x25519Hex: String,
        publicTags: List<String>,
        mlsKeyPackageB64: String = "",
        friendTagsEncMap: Map<String, String> = emptyMap(),
    ) {
        if (localSeedHex.length != 64 || openSockets.isEmpty()) return
        val content = buildJsonObject {
            put("name", displayName)
            put("fp", fp)
            put("ed25519", ed25519Hex)
            put("x25519", x25519Hex)
            put("tags", buildJsonArray { publicTags.take(12).forEach { add(it) } })
            if (mlsKeyPackageB64.isNotBlank()) put("mlsKp", mlsKeyPackageB64)
            if (friendTagsEncMap.isNotEmpty()) {
                put(
                    "friend_tags",
                    buildJsonObject {
                        friendTagsEncMap.forEach { (k, v) -> put(k, v) }
                    },
                )
            }
        }.toString()
        val tagsJson = buildJsonArray {
            addJsonArray { add("d"); add("whinechat-presence") }
            addJsonArray { add("t"); add("whinechat") }
            rendezvousTopics.filter { it != "whinechat" }.take(6).forEach { rt ->
                addJsonArray { add("t"); add(rt) }
            }
        }.toString()
        val signed = NativeCryptoBridge.signNostrEventJson(
            seedHex = localSeedHex,
            createdAt = System.currentTimeMillis() / 1000L,
            kind = 30078,
            tagsJson = tagsJson,
            content = content,
        )
        if (signed.isNotBlank()) broadcastEvent(signed, null)
    }

    fun publishEncryptedEnvelope(
        targetTopic: String,
        msgId: String,
        envelopeJson: String,
        extraTopics: List<String> = emptyList(),
    ): Boolean {
        if (localSeedHex.length != 64 || openSockets.isEmpty()) return false
        val allTopics = (listOf(targetTopic) + extraTopics).map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val tagsJson = buildJsonArray {
            addJsonArray { add("d"); add("wc-msg-$msgId") }
            allTopics.forEach { t -> addJsonArray { add("t"); add(t) } }
        }.toString()
        val signed = NativeCryptoBridge.signNostrEventJson(
            seedHex = localSeedHex,
            createdAt = System.currentTimeMillis() / 1000L,
            kind = 30078,
            tagsJson = tagsJson,
            content = envelopeJson,
        )
        if (signed.isBlank()) return false
        return broadcastEvent(signed, msgId)
    }

    private fun broadcastEvent(signedEventJson: String, msgIdHint: String?): Boolean {
        val eventId = runCatching {
            json.parseToJsonElement(signedEventJson).jsonObject["id"]?.jsonPrimitive?.content
        }.getOrNull()
        if (!eventId.isNullOrBlank() && !msgIdHint.isNullOrBlank()) {
            pendingEventMsgIds[eventId] = msgIdHint
        }
        val frame = "[\"EVENT\",$signedEventJson]"
        var sent = 0
        openSockets.values.forEach { ws ->
            if (ws.send(frame)) sent += 1
        }
        return sent > 0
    }

    fun sendNegentropySync(subId: String, filterTopic: String, initHex: String): Boolean {
        if (openSockets.isEmpty() || initHex.isBlank()) return false
        val frame = buildJsonArray {
            add("NEG-OPEN")
            add(subId)
            add(
                buildJsonObject {
                    put("kinds", buildJsonArray { add(30078); add(30079) })
                    put("#t", buildJsonArray { add(filterTopic) })
                },
            )
            add(initHex)
        }.toString()
        var sent = 0
        openSockets.values.forEach { if (it.send(frame)) sent += 1 }
        return sent > 0
    }

    internal fun isRelayRejected(url: String): Boolean = rejectedPublishRelays.contains(url)

    internal fun handleRelayMessageForTest(relayUrl: String, text: String) {
        handleRelayMessage(relayUrl, text)
    }

    private fun handleRelayMessage(relayUrl: String, text: String) {
        val arr = runCatching { json.parseToJsonElement(text).jsonArray }.getOrNull() ?: return
        val type = arr.getOrNull(0)?.jsonPrimitive?.content ?: return
        when (type) {
            "EVENT" -> {
                val ev = arr.getOrNull(2)?.jsonObject ?: return
                val kind = ev["kind"]?.jsonPrimitive?.content?.toIntOrNull() ?: return
                val content = ev["content"]?.jsonPrimitive?.content ?: return
                val createdAt = ev["created_at"]?.jsonPrimitive?.longOrNull ?: (System.currentTimeMillis() / 1000L)
                if (kind == 30078) {
                    val body = runCatching { json.parseToJsonElement(content).jsonObject }.getOrNull() ?: return
                    if (body.containsKey("type") && !body.containsKey("ed25519")) {
                        onIncomingCipherEnvelope(content)
                        return
                    }
                    val ed = body["ed25519"]?.jsonPrimitive?.content ?: return
                    if (ed == localEd25519Hex) return
                    val x = body["x25519"]?.jsonPrimitive?.content ?: ed
                    val name = body["name"]?.jsonPrimitive?.content ?: "Peer"
                    val fp = body["fp"]?.jsonPrimitive?.content ?: ed.take(4).uppercase()
                    val tags = body["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content } ?: emptyList()
                    val mlsKp = body["mlsKp"]?.jsonPrimitive?.content.orEmpty()
                    if (mlsKp.isNotBlank()) onPeerMlsKeyPackage(ed, mlsKp)
                    val encFriendTags = body["friend_tags"]?.jsonObject?.get(localEd25519Hex)?.jsonPrimitive?.content.orEmpty()
                    val extraTags = if (encFriendTags.isNotBlank()) listOf("__enc__:$x:$encFriendTags") else emptyList()
                    onPeerDiscovered(
                        PeerSummary(
                            publicKeyHex = ed,
                            displayName = name,
                            shortFingerprint = fp,
                            tags = tags + extraTags,
                            coarseLocationLabel = "Public relay",
                            hopCount = 3,
                            isNearbyRadio = false,
                            matchExplanation = MatchExplanation(emptyList(), "Public relay", 1.0f),
                            lastSeenEpochSec = createdAt,
                        ),
                        x,
                    )
                } else if (kind == 30079) {
                    onIncomingCipherEnvelope(content)
                } else if (kind == 10002 || kind == 30166) {
                    val tagsArr = ev["tags"]?.jsonArray.orEmpty()
                    tagsArr.forEach { tagEl ->
                        val row = runCatching { tagEl.jsonArray }.getOrNull() ?: return@forEach
                        val tagName = row.getOrNull(0)?.jsonPrimitive?.content
                        if (tagName == "r" || (kind == 30166 && tagName == "d")) {
                            val url = row.getOrNull(1)?.jsonPrimitive?.content?.trim().orEmpty()
                            if (url.startsWith("wss://") && url.length in 10..128 &&
                                seenDiscoveredRelays.size < 200 &&
                                url !in poolUrls &&
                                seenDiscoveredRelays.add(url)
                            ) {
                                onDiscoveredRelayUrl(url)
                            }
                        }
                    }
                }
            }

            "OK" -> {
                val eventId = arr.getOrNull(1)?.jsonPrimitive?.content ?: return
                val ok = arr.getOrNull(2)?.jsonPrimitive?.booleanOrNull == true
                if (ok) {
                    val msgHint = pendingEventMsgIds.remove(eventId)
                    onRelayAcceptedEvent(eventId, msgHint)
                } else {
                    pendingEventMsgIds.remove(eventId)
                    rejectedPublishRelays.add(relayUrl)
                    val now = System.currentTimeMillis()
                    failedUrlCooldowns[relayUrl] = now + 300_000L
                    idByUrl[relayUrl]?.let { id ->
                        NativeCryptoBridge.poolRecordOutcome(id, false, 0, 0L, now / 1000L)
                    }
                }
            }

            "NEG-MSG" -> {
                val subId = arr.getOrNull(1)?.jsonPrimitive?.content ?: return
                val msgHex = arr.getOrNull(2)?.jsonPrimitive?.content ?: return
                onNegentropyMessage(subId, msgHex)
            }
        }
    }

    fun connectedCount(): Int = openSockets.size

    private fun medianLatency(): Int {
        val vals = latencies.values.sorted()
        return if (vals.isEmpty()) 0 else vals[vals.size / 2]
    }

    private fun emitStatus() {
        val connected = openSockets.size
        val target = targetCount.get().coerceAtLeast(1)
        val note = when {
            connected > 0 -> "Connected ($connected/$target relays)"
            poolUrls.isEmpty() -> "No relays enabled"
            pendingSockets.isNotEmpty() -> "Connecting…"
            else -> "Offline / retrying"
        }
        val key = connected to note
        if (lastEmittedStatus.getAndSet(key) != key) {
            onStatusChanged(connected, target, medianLatency(), note)
        }
    }

    private fun closeAllSockets(reason: String) {
        val open = openSockets.values.toList()
        val pending = pendingSockets.values.toList()
        openSockets.clear()
        pendingSockets.clear()
        latencies.clear()
        pendingEventMsgIds.clear()
        open.forEach { runCatching { it.close(1000, reason) } }
        pending.forEach { runCatching { it.close(1000, reason) } }
    }

    fun stop() {
        isStopped.set(true)
        closeAllSockets("stop")
        lastEmittedStatus.set(null)
    }
}
