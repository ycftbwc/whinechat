package com.whinechat.network

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom

sealed class ParsedInvite {
    data class ContactCard(
        val ed25519Hex: String,
        val x25519Hex: String,
        val displayName: String,
        val lanHost: String? = null,
        val lanPort: Int? = null,
    ) : ParsedInvite()

    data class GroupInvite(
        val groupId: String,
        val groupKeyHex: String,
        val title: String,
    ) : ParsedInvite()

    data class LanPeer(
        val host: String,
        val port: Int,
    ) : ParsedInvite()

    data class NodePairing(
        val code: String,
        val host: String? = null,
        val port: Int = 4001,
    ) : ParsedInvite()

    data class DeviceLink(
        val seedHex: String,
        val pin: String,
        val displayName: String,
    ) : ParsedInvite()
}

/**
 * Pure-Kotlin encoder/decoder for WhineChat offline contact cards, group
 * invites, direct LAN addresses, and headless Linux node pairing codes.
 */
object InviteCodec {
    fun encodeContactCard(
        ed25519Hex: String,
        x25519Hex: String,
        displayName: String,
        lanHost: String? = null,
        lanPort: Int? = null,
    ): String {
        val nameEnc = URLEncoder.encode(displayName.trim().ifBlank { "Traveler" }, "UTF-8")
        val base = "whinechat://card/${ed25519Hex.trim()}/${x25519Hex.trim()}/$nameEnc"
        return if (!lanHost.isNullOrBlank() && lanPort != null && lanPort in 1..65535) {
            "$base?lan=$lanHost:$lanPort"
        } else {
            base
        }
    }

    fun encodeGroupInvite(
        groupId: String,
        groupKeyHex: String,
        title: String,
    ): String {
        val titleEnc = URLEncoder.encode(title.trim().ifBlank { "Interest group" }, "UTF-8")
        return "whinechat://group/${groupId.trim()}/${groupKeyHex.trim()}/$titleEnc"
    }

    fun encodeDeviceLink(seedHex: String, pin: String, displayName: String): String {
        val nameEnc = URLEncoder.encode(displayName.trim().ifBlank { "Traveler" }, "UTF-8")
        return "whinechat://link/${seedHex.trim()}/${pin.trim()}/$nameEnc"
    }

    fun randomGroupKeyHex(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun parse(raw: String): ParsedInvite? {
        val input = raw.trim()
        if (input.isEmpty()) return null

        if (input.startsWith("whinechat://card/", ignoreCase = true)) {
            val rest = input.substring("whinechat://card/".length)
            val pathPart = rest.substringBefore('?')
            val queryPart = rest.substringAfter('?', "")
            val parts = pathPart.split('/')
            if (parts.size < 2) return null
            val ed = parts[0].trim()
            if (ed.length < 16) return null
            // Support both legacy 2-segment card (ed/name) and v0.2 3-segment card (ed/x25519/name)
            val x = if (parts.size >= 3 && isHex(parts[1])) parts[1].trim() else ed
            val rawName = if (parts.size >= 3) parts[2] else parts[1]
            val name = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            var lanHost: String? = null
            var lanPort: Int? = null
            queryPart.split('&').forEach { kv ->
                if (kv.startsWith("lan=")) {
                    val hp = parseHostPort(kv.removePrefix("lan="))
                    if (hp != null) {
                        lanHost = hp.first
                        lanPort = hp.second
                    }
                }
            }
            return ParsedInvite.ContactCard(ed, x, name.ifBlank { "Peer" }, lanHost, lanPort)
        }

        if (input.startsWith("whinechat://group/", ignoreCase = true)) {
            val parts = input.substring("whinechat://group/".length).substringBefore('?').split('/')
            if (parts.size < 3) return null
            val gid = parts[0].trim()
            val gkey = parts[1].trim()
            val title = runCatching { URLDecoder.decode(parts[2], "UTF-8") }.getOrDefault(parts[2])
            if (gid.isBlank() || gkey.length < 16) return null
            return ParsedInvite.GroupInvite(gid, gkey, title.ifBlank { "Group" })
        }

        if (input.startsWith("whinechat://link/", ignoreCase = true)) {
            val parts = input.substring("whinechat://link/".length).substringBefore('?').split('/')
            if (parts.size < 3) return null
            val seed = parts[0].trim()
            val pin = parts[1].trim()
            val name = runCatching { URLDecoder.decode(parts[2], "UTF-8") }.getOrDefault(parts[2])
            if (!isHex(seed) || seed.length != 64 || pin.length < 4) return null
            return ParsedInvite.DeviceLink(seed, pin, name.ifBlank { "Traveler" })
        }

        if (input.startsWith("WC-", ignoreCase = true)) {
            val codePart = input.substringBefore('@').trim()
            val hostPart = input.substringAfter('@', "").trim().ifBlank { null }
            val segments = codePart.split('-')
            val port = segments.lastOrNull()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 4001
            return ParsedInvite.NodePairing(code = codePart.uppercase(), host = hostPart, port = port)
        }

        parseHostPort(input)?.let { (h, p) ->
            return ParsedInvite.LanPeer(host = h, port = p)
        }

        return null
    }

    /** Formats `grp:<groupId>:<groupKeyHex>` inside Room's existing `peerOrGroupKeyHex` column. */
    fun encodeStoredGroupRef(groupId: String, groupKeyHex: String): String = "grp:$groupId:$groupKeyHex"

    fun parseStoredGroupRef(stored: String): Pair<String, String>? {
        if (!stored.startsWith("grp:")) return null
        val parts = stored.split(':', limit = 3)
        if (parts.size != 3 || parts[1].isBlank() || parts[2].length != 64) return null
        return parts[1] to parts[2]
    }

    private fun parseHostPort(s: String): Pair<String, Int>? {
        val clean = s.trim()
        val idx = clean.lastIndexOf(':')
        if (idx <= 0 || idx >= clean.lastIndex) return null
        val host = clean.substring(0, idx).trim()
        val port = clean.substring(idx + 1).toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65535 || ' ' in host) return null
        return host to port
    }

    private fun isHex(s: String): Boolean = s.length >= 16 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}
