package com.whinechat.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationShapes
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.SectionHeader
import com.whinechat.model.CommunityBlocklistEntry
import com.whinechat.model.IdentityProfile
import com.whinechat.model.InstanceEntry
import com.whinechat.model.LinkedDevice
import com.whinechat.network.UnifiedPushHelper
import java.io.File
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    profile: IdentityProfile?,
    devices: List<LinkedDevice>,
    instances: List<InstanceEntry>,
    blocklist: List<CommunityBlocklistEntry>,
    dailyCapMb: Int,
    onBack: () -> Unit,
    onGhostModeChange: (Boolean, Boolean) -> Unit,
    onNeverFullNodeChange: (Boolean) -> Unit,
    onMaxResistanceChange: (Boolean) -> Unit,
    onDataCapChange: (Int) -> Unit,
    onPairNode: (String) -> Unit,
    onRevokeDevice: (String) -> Unit,
    onAddInstance: (String, String) -> Unit,
    onToggleInstance: (String, Boolean) -> Unit,
    onRemoveInstance: (String) -> Unit,
    onRemoveBlock: (String) -> Unit,
    onImportTagsText: (String) -> Unit,
    modifier: Modifier = Modifier,
    totpSecret: String = "",
    myInviteLink: String = "",
    deviceLinkQr: String = "",
    unifiedPushStatus: String = "Not registered",
    onAppLockChange: (Boolean) -> Unit = {},
    onGenerateDeviceLink: (String) -> Unit = {},
    onClearDeviceLink: () -> Unit = {},
    onExportBlocklist: () -> String = { "" },
    onImportBlocklist: (String) -> Unit = {},
    onSuggestAppCategories: () -> Unit = {},
    onVerifySignedBundle: (String, String) -> Unit = { _, _ -> },
    onEnableTotp: (String, String) -> Unit = { _, _ -> },
    onRevealRecovery: (String, (String?) -> Unit) -> Unit = { _, cb -> cb(null) },
    onExportBackup: (String, (String?) -> Unit) -> Unit = { _, cb -> cb(null) },
    onImportBackup: (String, String) -> Unit = { _, _ -> },
    onStartApkServer: () -> String? = { null },
    onStopApkServer: () -> Unit = {},
    nodeHealth: Map<String, Triple<Boolean, Int, Int>> = emptyMap(),
    onRefreshNodeHealth: () -> Unit = {},
    onSyncDevices: () -> Unit = {},
) {
    val context = LocalContext.current
    var pairCode by remember { mutableStateOf("") }
    var showPairScanner by remember { mutableStateOf(false) }
    var newInstanceKind by remember { mutableStateOf("nostr") }
    var newInstanceAddr by remember { mutableStateOf("") }
    var instanceFilter by remember { mutableStateOf("all") }
    var showInstancesList by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var capSlider by remember(dailyCapMb) { mutableFloatStateOf(dailyCapMb.toFloat()) }
    var customCapText by remember(dailyCapMb) { mutableStateOf(if (dailyCapMb <= 0) "" else dailyCapMb.toString()) }
    var showContactQr by remember { mutableStateOf(false) }
    var showTotpSetup by remember { mutableStateOf(false) }
    var totpCode by remember { mutableStateOf("") }
    var recoveryPass by remember { mutableStateOf("") }
    var showRecoveryPass by remember { mutableStateOf(false) }
    var revealedPhrase by remember { mutableStateOf<String?>(null) }
    var backupBlob by remember { mutableStateOf("") }
    var shareQrUrl by remember { mutableStateOf<String?>(null) }
    var linkPin by remember { mutableStateOf("") }
    var blocklistImport by remember { mutableStateOf("") }
    var bundleVerifyJson by remember { mutableStateOf("") }
    var bundlePinnedKey by remember { mutableStateOf("") }
    var upNotice by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        onDispose {
            onStopApkServer()
        }
    }

    val inviteContent = myInviteLink.ifBlank {
        if (profile != null) "whinechat://card/${profile.publicKeyHex}/${profile.x25519PublicKeyHex}/${profile.displayName}" else ""
    }

    val enabledCount = instances.count { it.enabled }
    val filteredInstances = remember(instances, instanceFilter) {
        val base = if (instanceFilter == "all") instances else instances.filter { it.kind == instanceFilter }
        base.take(40)
    }
    val instanceKinds = remember(instances) { listOf("all") + instances.map { it.kind }.distinct().sorted() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Lg),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(ConstellationIcons.Back, contentDescription = stringResource(R.string.action_back))
            }
            Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineSmall)
        }

        // Safety & Ghost Mode
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_safety))
            SwitchRow(
                title = "Ghost mode",
                subtitle = "Stops nearby advertising and public presence right away.",
                checked = profile?.ghostMode ?: false,
                onCheckedChange = { onGhostModeChange(it, profile?.ghostPassiveForward ?: false) },
            )
            SwitchRow(
                title = "Never be a full node",
                subtitle = "Recommended for high-risk situations or metered connections.",
                checked = profile?.neverFullNode ?: false,
                onCheckedChange = onNeverFullNodeChange,
            )
            SwitchRow(
                title = "Maximum protection mode",
                subtitle = "Prefer safer obfuscated paths even when slower.",
                checked = profile?.maxCensorshipResistance ?: false,
                onCheckedChange = onMaxResistanceChange,
            )
            SwitchRow(
                title = "Require app lock on open",
                subtitle = "Ask for your password, biometrics, or TOTP before showing chats.",
                checked = profile?.appLockEnabled ?: false,
                onCheckedChange = onAppLockChange,
            )
        }

        // Blocklist / Muted + Community export/import
        ConstellationCard {
            SectionHeader(title = "Muted and blocked")
            if (blocklist.isNotEmpty()) {
                blocklist.forEach { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(entry.name, style = MaterialTheme.typography.bodyLarge)
                            Text(entry.reason, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedButton(onClick = { onRemoveBlock(entry.id) }) { Text("Remove") }
                    }
                }
            }
            OutlinedTextField(
                value = blocklistImport,
                onValueChange = { blocklistImport = it },
                placeholder = { Text("pubkey|name|reason|muteOnly") },
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                OutlinedButton(
                    onClick = {
                        val exported = onExportBlocklist()
                        copyText(context, "WhineChat blocklist", exported)
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Copy list")
                }
                OutlinedButton(
                    onClick = {
                        onImportBlocklist(blocklistImport)
                        blocklistImport = ""
                    },
                    enabled = blocklistImport.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Import list")
                }
            }
        }

        // Linked Devices & Linux / Spare-Phone Nodes
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_devices))
            devices.forEach { d ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(d.name, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "${d.platform}${if (d.isNodeOnly) " · Node" else ""}${if (d.isRevoked) " · Revoked" else ""}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!d.isCurrent && !d.isRevoked) {
                        OutlinedButton(onClick = { onRevokeDevice(d.deviceId) }) { Text("Revoke") }
                    }
                }
            }
            if (nodeHealth.isNotEmpty()) {
                nodeHealth.forEach { (code, stats) ->
                    val (online, rtt, blobs) = stats
                    Text(
                        text = "$code · ${if (online) "Online" else "Offline"} · ${rtt}ms · $blobs blobs held",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                OutlinedButton(
                    onClick = onRefreshNodeHealth,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Check node health")
                }
                OutlinedButton(
                    onClick = onSyncDevices,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Sync linked devices")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = pairCode,
                    onValueChange = { pairCode = it },
                    placeholder = { Text("WC-XXXX-4001 or @ip:port") },
                    singleLine = true,
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { showPairScanner = true }) {
                    Icon(ConstellationIcons.QrScan, contentDescription = "Scan node pairing QR")
                }
            }
            Button(
                onClick = {
                    onPairNode(pairCode)
                    pairCode = ""
                },
                enabled = pairCode.isNotBlank(),
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Text("Pair personal node")
            }
            OutlinedButton(onClick = { showContactQr = !showContactQr }) {
                Text(if (showContactQr) "Hide contact QR" else "Show contact & link QR")
            }
            if (showContactQr && inviteContent.isNotBlank()) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    QrCodeImage(
                        content = inviteContent,
                        contentDescription = "Offline contact and device linking QR code",
                    )
                }
            }
            OutlinedTextField(
                value = linkPin,
                onValueChange = { linkPin = it.filter { c -> c.isDigit() }.take(6) },
                placeholder = { Text("4–6 digit PIN to link another phone") },
                singleLine = true,
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    if (deviceLinkQr.isBlank()) onGenerateDeviceLink(linkPin) else onClearDeviceLink()
                },
                enabled = deviceLinkQr.isNotBlank() || linkPin.length >= 4,
            ) {
                Text(if (deviceLinkQr.isBlank()) "Generate device-link QR" else "Hide device-link QR")
            }
            if (deviceLinkQr.isNotBlank()) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    QrCodeImage(content = deviceLinkQr, contentDescription = "Device linking QR code")
                }
                OutlinedButton(onClick = { copyText(context, "WhineChat device link", deviceLinkQr) }) {
                    Icon(ConstellationIcons.Copy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Copy link code")
                }
            }
        }

        // Two-step lock (real per-device TOTP) & Backup / Recovery
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_security))
            Text(
                text = "Optional 6-digit authenticator lock. Status: ${if (profile?.totpEnabled == true) "On" else "Off"}.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (totpSecret.isNotBlank()) {
                OutlinedButton(onClick = { showTotpSetup = !showTotpSetup }) {
                    Text(if (showTotpSetup) "Hide authenticator setup" else "Show authenticator QR & key")
                }
                if (showTotpSetup) {
                    val label = profile?.handle ?: "WhineChat"
                    val otpAuth = "otpauth://totp/WhineChat:$label?secret=$totpSecret&issuer=WhineChat"
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        QrCodeImage(content = otpAuth, contentDescription = "TOTP authenticator setup QR code")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Key: $totpSecret", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                        IconButton(onClick = { copyText(context, "WhineChat TOTP key", totpSecret) }) {
                            Icon(ConstellationIcons.Copy, contentDescription = "Copy TOTP key")
                        }
                    }
                }
            }
            OutlinedTextField(
                value = totpCode,
                onValueChange = { totpCode = it.filter { ch -> ch.isDigit() }.take(6) },
                placeholder = { Text("Enter 6-digit code") },
                singleLine = true,
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    onEnableTotp(totpSecret, totpCode)
                    totpCode = ""
                },
                enabled = totpCode.length == 6 && totpSecret.isNotBlank(),
            ) {
                Text("Verify and turn on two-step lock")
            }
            Text(
                text = "Because no company holds your keys, a recovery phrase or encrypted backup is the only way to restore your identity.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = recoveryPass,
                onValueChange = { recoveryPass = it },
                placeholder = { Text("Your password") },
                singleLine = true,
                visualTransformation = if (showRecoveryPass) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showRecoveryPass = !showRecoveryPass }) {
                        Icon(
                            imageVector = if (showRecoveryPass) ConstellationIcons.VisibilityOff else ConstellationIcons.Visibility,
                            contentDescription = if (showRecoveryPass) "Hide password" else "Show password",
                        )
                    }
                },
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                OutlinedButton(
                    onClick = { onRevealRecovery(recoveryPass) { revealedPhrase = it } },
                    enabled = recoveryPass.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Show phrase")
                }
                OutlinedButton(
                    onClick = { onExportBackup(recoveryPass) { backupBlob = it.orEmpty() } },
                    enabled = recoveryPass.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Export backup")
                }
            }
            revealedPhrase?.let { phrase ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Recovery phrase: $phrase", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    IconButton(onClick = { copyText(context, "Recovery phrase", phrase) }) {
                        Icon(ConstellationIcons.Copy, contentDescription = "Copy recovery phrase")
                    }
                }
            }
            if (backupBlob.isNotBlank()) {
                OutlinedTextField(
                    value = backupBlob,
                    onValueChange = { backupBlob = it },
                    label = { Text("Encrypted backup text") },
                    trailingIcon = {
                        IconButton(onClick = { copyText(context, "Encrypted backup", backupBlob) }) {
                            Icon(ConstellationIcons.Copy, contentDescription = "Copy backup text")
                        }
                    },
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                )
                OutlinedButton(
                    onClick = { onImportBackup(backupBlob, recoveryPass) },
                    enabled = recoveryPass.isNotBlank(),
                ) {
                    Text("Restore from backup")
                }
            }
        }

        // Tag import from local export text
        ConstellationCard {
            SectionHeader(title = "Import interests locally")
            OutlinedTextField(
                value = importText,
                onValueChange = { importText = it },
                placeholder = { Text("Paste a list of interests (one per line or JSON array)") },
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
            )
            OutlinedButton(
                onClick = {
                    onImportTagsText(importText)
                    importText = ""
                },
                enabled = importText.isNotBlank(),
            ) {
                Text("Import on device")
            }
            OutlinedButton(onClick = onSuggestAppCategories) {
                Text("Suggest from installed app categories (local)")
            }
        }

        // UnifiedPush distributor setup (no Play Services / FCM)
        ConstellationCard {
            SectionHeader(
                title = "Background push (UnifiedPush)",
                subtitle = "Status: $unifiedPushStatus",
            )
            Text(
                "Optional wake-up pings through ntfy or Sunup. Zero Google Play Services or FCM.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                OutlinedButton(
                    onClick = { upNotice = UnifiedPushHelper.registerFirstAvailable(context) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Register")
                }
                OutlinedButton(
                    onClick = {
                        UnifiedPushHelper.unregister(context)
                        upNotice = "Unregistered UnifiedPush."
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Unregister")
                }
            }
            if (upNotice.isNotBlank()) {
                Text(upNotice, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        // Verify signed update / instance bundle
        ConstellationCard {
            SectionHeader(title = "Verify signed update or instance list")
            OutlinedTextField(
                value = bundlePinnedKey,
                onValueChange = { bundlePinnedKey = it },
                placeholder = { Text("Pinned Ed25519 release pubkey (64 hex)") },
                singleLine = true,
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = bundleVerifyJson,
                onValueChange = { bundleVerifyJson = it },
                placeholder = { Text("Paste UpdateManifest or SignedInstanceBundle JSON") },
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
            )
            OutlinedButton(
                onClick = { onVerifySignedBundle(bundleVerifyJson, bundlePinnedKey) },
                enabled = bundleVerifyJson.isNotBlank() && bundlePinnedKey.trim().length == 64,
            ) {
                Text("Verify signature")
            }
        }

        // Instance Lists (collapsible + kind filter for 145 bundled verified instances)
        ConstellationCard {
            SectionHeader(
                title = stringResource(R.string.settings_instances),
                subtitle = "${instances.size} bundled/added · $enabledCount enabled",
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                OutlinedTextField(
                    value = newInstanceKind,
                    onValueChange = { newInstanceKind = it },
                    label = { Text("Type") },
                    singleLine = true,
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.weight(0.35f),
                )
                OutlinedTextField(
                    value = newInstanceAddr,
                    onValueChange = { newInstanceAddr = it },
                    label = { Text("Address") },
                    singleLine = true,
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.weight(0.65f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                OutlinedButton(
                    onClick = {
                        onAddInstance(newInstanceKind, newInstanceAddr)
                        newInstanceAddr = ""
                    },
                    enabled = newInstanceAddr.isNotBlank(),
                ) {
                    Text("Add instance")
                }
                OutlinedButton(onClick = { showInstancesList = !showInstancesList }) {
                    Text(if (showInstancesList) "Hide list" else "Browse list")
                }
            }
            if (showInstancesList) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
                ) {
                    instanceKinds.forEach { k ->
                        FilterChip(
                            selected = instanceFilter == k,
                            onClick = { instanceFilter = k },
                            label = { Text(k) },
                        )
                    }
                }
                filteredInstances.forEach { inst ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = ConstellationSpacing.Sm),
                        ) {
                            Text(inst.address, style = MaterialTheme.typography.bodyMedium)
                            Text("${inst.kind} · ${inst.operator}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = inst.enabled, onCheckedChange = { onToggleInstance(inst.id, it) })
                        if (inst.userAdded) {
                            IconButton(onClick = { onRemoveInstance(inst.id) }) {
                                Icon(ConstellationIcons.Close, contentDescription = "Remove instance")
                            }
                        }
                    }
                }
            }
        }

        // Data caps (0 = Unlimited, no 50 MB ceiling!)
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_data_caps))
            val capLabel = when {
                capSlider.roundToInt() <= 0 -> "Unlimited"
                capSlider.roundToInt() >= 1024 -> "${"%.1f".format(capSlider / 1024f)} GB"
                else -> "${capSlider.roundToInt()} MB"
            }
            Text("Daily helper limit: $capLabel", style = MaterialTheme.typography.bodyLarge)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
            ) {
                listOf(5 to "5 MB", 50 to "50 MB", 250 to "250 MB", 1024 to "1 GB", 5120 to "5 GB", 0 to "Unlimited").forEach { (mb, label) ->
                    FilterChip(
                        selected = capSlider.roundToInt() == mb,
                        onClick = {
                            capSlider = mb.toFloat()
                            customCapText = if (mb == 0) "" else mb.toString()
                            onDataCapChange(mb)
                        },
                        label = { Text(label) },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = customCapText,
                    onValueChange = { txt -> customCapText = txt.filter { it.isDigit() }.take(7) },
                    label = { Text("Custom MB (0 = unlimited)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = {
                        val mb = customCapText.toIntOrNull()?.coerceAtLeast(0) ?: 0
                        capSlider = mb.toFloat()
                        onDataCapChange(mb)
                    },
                    modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text("Apply")
                }
            }
        }

        // Direct APK self-sharing (real ephemeral LAN HTTP server!)
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_share_apk))
            Text(
                "Share this installed app directly over Bluetooth, Wi-Fi Direct, or local Wi-Fi QR with zero app store needed.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = { shareOwnApk(context) },
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Icon(ConstellationIcons.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Share APK file", style = MaterialTheme.typography.labelLarge)
            }
            OutlinedButton(
                onClick = {
                    if (shareQrUrl == null) {
                        shareQrUrl = onStartApkServer() ?: "Connect to Wi-Fi or turn on hotspot first"
                    } else {
                        onStopApkServer()
                        shareQrUrl = null
                    }
                },
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Icon(ConstellationIcons.QrCode, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (shareQrUrl == null) "Share over local Wi-Fi QR" else "Stop sharing & hide QR", style = MaterialTheme.typography.labelLarge)
            }
            shareQrUrl?.let { url ->
                if (url.startsWith("http://")) {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        QrCodeImage(content = url, contentDescription = "QR code for local APK download")
                    }
                }
                Text(url, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        // Honest privacy limits & delivery note
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_about))
            Text(
                "WhineChat has no central server, no accounts service, and no analytics. Messages are best-effort and can be lost if your phone is wiped before sending or if all mailboxes expire.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (showPairScanner) {
        QrScannerDialog(
            title = "Scan node pairing QR",
            onDecoded = { scanned -> pairCode = scanned },
            onDismiss = { showPairScanner = false },
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = ConstellationSpacing.Md),
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun copyText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun shareOwnApk(context: Context) {
    runCatching {
        val src = File(context.applicationInfo.sourceDir)
        val shareDir = File(context.cacheDir, "share").apply { mkdirs() }
        val dst = File(shareDir, "whinechat.apk")
        src.copyTo(dst, overwrite = true)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", dst)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share WhineChat APK"))
    }
}
