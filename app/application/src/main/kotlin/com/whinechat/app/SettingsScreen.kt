package com.whinechat.app

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import java.io.File
import kotlin.math.roundToInt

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
    onEnableTotp: (String, String) -> Unit = { _, _ -> },
    onRevealRecovery: (String, (String?) -> Unit) -> Unit = { _, cb -> cb(null) },
    onExportBackup: (String, (String?) -> Unit) -> Unit = { _, cb -> cb(null) },
    onImportBackup: (String, String) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var pairCode by remember { mutableStateOf("") }
    var newInstanceKind by remember { mutableStateOf("nostr") }
    var newInstanceAddr by remember { mutableStateOf("") }
    var importText by remember { mutableStateOf("") }
    var capSlider by remember(dailyCapMb) { mutableFloatStateOf(dailyCapMb.toFloat()) }
    var showContactQr by remember { mutableStateOf(false) }
    var totpCode by remember { mutableStateOf("") }
    val totpSecret = remember { "JBSWY3DPEHPK3PXP" }
    var recoveryPass by remember { mutableStateOf("") }
    var revealedPhrase by remember { mutableStateOf<String?>(null) }
    var backupBlob by remember { mutableStateOf("") }
    var shareQrUrl by remember { mutableStateOf<String?>(null) }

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
                    Text("Ghost mode", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Stops nearby advertising and public presence right away.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = profile?.ghostMode ?: false,
                    onCheckedChange = { onGhostModeChange(it, profile?.ghostPassiveForward ?: false) },
                )
            }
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
                    Text("Never be a full node", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Recommended for high-risk situations or metered connections.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = profile?.neverFullNode ?: false, onCheckedChange = onNeverFullNodeChange)
            }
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
                    Text("Maximum protection mode", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Prefer safer obfuscated paths even when slower.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = profile?.maxCensorshipResistance ?: false, onCheckedChange = onMaxResistanceChange)
            }
        }

        // Blocklist / Muted
        if (blocklist.isNotEmpty()) {
            ConstellationCard {
                SectionHeader(title = "Muted and blocked")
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
            OutlinedTextField(
                value = pairCode,
                onValueChange = { pairCode = it },
                placeholder = { Text("Enter node pairing code") },
                singleLine = true,
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
            )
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
            if (showContactQr && profile != null) {
                QrCodeImage(
                    content = "whinechat://card/${profile.publicKeyHex.take(32)}/${profile.displayName}",
                    contentDescription = "Offline contact and device linking QR code",
                )
            }
        }

        // Two-step lock (TOTP) & Backup / Recovery
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_security))
            Text(
                text = "Optional 6-digit code for app unlock and linking new devices. Status: ${if (profile?.totpEnabled == true) "On" else "Off"}.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = totpCode,
                onValueChange = { totpCode = it },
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
                enabled = totpCode.length == 6,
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
                Text("Recovery phrase: $phrase", style = MaterialTheme.typography.bodyMedium)
            }
            if (backupBlob.isNotBlank()) {
                OutlinedTextField(
                    value = backupBlob,
                    onValueChange = { backupBlob = it },
                    label = { Text("Encrypted backup text") },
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
        }

        // Instance Lists
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_instances))
            Text(
                "Signed public carrier lists update automatically over the network. You can add or turn off entries here.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
            OutlinedButton(
                onClick = {
                    onAddInstance(newInstanceKind, newInstanceAddr)
                    newInstanceAddr = ""
                },
                enabled = newInstanceAddr.isNotBlank(),
            ) {
                Text("Add instance")
            }
            instances.forEach { inst ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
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

        // Data caps
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_data_caps))
            Text("Daily helper limit: ${capSlider.roundToInt()} MB", style = MaterialTheme.typography.bodyLarge)
            Slider(
                value = capSlider,
                onValueChange = { capSlider = it },
                onValueChangeFinished = { onDataCapChange(capSlider.roundToInt()) },
                valueRange = 1f..50f,
            )
        }

        // Direct APK self-sharing
        ConstellationCard {
            SectionHeader(title = stringResource(R.string.settings_share_apk))
            Text(
                "Share this installed app directly over Bluetooth, Wi-Fi Direct, or nearby share with zero app store needed.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = { shareOwnApk(context) },
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Icon(ConstellationIcons.Share, contentDescription = null)
                Text(" Share APK file", style = MaterialTheme.typography.labelLarge)
            }
            OutlinedButton(
                onClick = {
                    shareQrUrl = if (shareQrUrl == null) "http://192.168.43.1:8787/whinechat.apk" else null
                },
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Icon(ConstellationIcons.QrCode, contentDescription = null)
                Text(if (shareQrUrl == null) " Show local hotspot QR" else " Hide QR", style = MaterialTheme.typography.labelLarge)
            }
            shareQrUrl?.let { url ->
                QrCodeImage(content = url, contentDescription = "QR code for local APK download")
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
