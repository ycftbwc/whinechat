package com.whinechat.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.ConstellationTheme
import com.whinechat.designsystem.MeshModeSlider
import com.whinechat.designsystem.MetricCell
import com.whinechat.model.ForcedTransportMode
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.NodeTier
import com.whinechat.network.NetworkGatewayHelper

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NetworkScreen(
    snapshot: NetworkSnapshot,
    neverFullNode: Boolean,
    onMeshModeChange: (MeshMode) -> Unit,
    onRefreshReachability: () -> Unit,
    onUpgradeFullNode: () -> Unit,
    onDowngradeHelper: () -> Unit,
    modifier: Modifier = Modifier,
    onForcedTransportChange: (ForcedTransportMode) -> Unit = {},
    onPermissionsChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    var showTechDetails by remember { mutableStateOf(false) }
    var showFullNodeConfirm by remember { mutableStateOf(false) }
    var showPortForwardWizard by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        onPermissionsChanged()
    }

    val extended = ConstellationTheme.extendedColors
    val anyLocalWorking = snapshot.transports.any { (it.id == "direct_ip" || it.id == "ble_mesh" || it.id == "mdns") && it.working }
    val statusDotColor = when {
        snapshot.isOnline && snapshot.transports.any { it.id == "nostr" && it.working } -> extended.success
        anyLocalWorking || snapshot.isOnline -> extended.highlight
        else -> MaterialTheme.colorScheme.outline
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Lg),
    ) {
        Text(
            text = stringResource(R.string.network_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
        )

        // Upfront permission recovery card if any runtime permission is missing.
        if (snapshot.missingPermissions.isNotEmpty()) {
            ConstellationCard(
                containerColor = extended.highlight.copy(alpha = 0.22f),
                contentColor = MaterialTheme.colorScheme.onBackground,
            ) {
                Text("Permissions needed for nearby mesh", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "Missing: ${snapshot.missingPermissions.joinToString(", ")}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { permLauncher.launch(PermissionHelper.requiredRuntimePermissions()) },
                    modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text("Grant permissions")
                }
            }
        }

        // Plain-language summary card with live status dot.
        ConstellationCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusDotColor),
                )
                Text(
                    text = snapshot.plainStatusSentence,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = "Mode: ${snapshot.nodeTier.label} · ${snapshot.meshMode.label} presence",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onRefreshReachability,
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Icon(ConstellationIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Text("  ${stringResource(R.string.network_check_again)}")
            }
        }

        // Visible live transports card (no longer hidden inside collapsed accordion).
        ConstellationCard {
            Text(stringResource(R.string.network_active_connections), style = MaterialTheme.typography.titleMedium)
            snapshot.transports.forEach { t ->
                val dot = if (t.working) extended.success else MaterialTheme.colorScheme.outline
                val baseNote = when {
                    t.working -> t.statusNote.ifBlank { "Active" }
                    else -> t.blockedReason.ifBlank { t.statusNote }
                }
                val rightText = if (t.working && t.latencyMs > 0 && !baseNote.contains("ms", ignoreCase = true)) {
                    "$baseNote · ${t.latencyMs}ms"
                } else {
                    baseNote
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                        modifier = Modifier.weight(0.56f),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dot),
                        )
                        Text(
                            text = t.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = rightText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (t.working) extended.success else MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(0.44f),
                    )
                }
            }
        }

        // Live activity feed showing peer discoveries, transport transitions, and ACKs in real time.
        if (snapshot.recentEvents.isNotEmpty()) {
            var liveNowSec by remember { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
            LaunchedEffect(snapshot.recentEvents.firstOrNull()?.id) {
                while (snapshot.recentEvents.isNotEmpty()) {
                    liveNowSec = System.currentTimeMillis() / 1000L
                    delay(5_000L)
                }
            }
            ConstellationCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(extended.success),
                    )
                    Text("Live activity", style = MaterialTheme.typography.titleMedium)
                }
                snapshot.recentEvents.take(10).forEach { ev ->
                    val dotColor = when (ev.category) {
                        "peer" -> extended.success
                        "transport" -> MaterialTheme.colorScheme.primary
                        "instance" -> extended.highlight
                        else -> MaterialTheme.colorScheme.secondary
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Text(
                            text = ev.summary,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = formatRelativeAge(liveNowSec - ev.timestampEpochSec),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Mesh Presence control and visible telemetry.
        ConstellationCard {
            Text(stringResource(R.string.network_mesh_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Off pauses nearby sharing. Mesh Plus keeps a low-power alert visible for faster discovery.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MeshModeSlider(selected = snapshot.meshMode, onSelected = onMeshModeChange)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md)) {
                MetricCell("Nearby peers", snapshot.nearbyPeers.toString(), Modifier.weight(1f))
                MetricCell("Hops reached", snapshot.maxHopsSeen.toString(), Modifier.weight(1f))
                MetricCell("Relays live", snapshot.internetBridgesKnown.toString(), Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md)) {
                MetricCell("Carried", snapshot.messagesCarriedForOthers.toString(), Modifier.weight(1f))
                MetricCell("Pool blobs", snapshot.bundlePoolCount.toString(), Modifier.weight(1f))
                MetricCell("Outbox", snapshot.outboxPendingCount.toString(), Modifier.weight(1f))
            }
            Text(
                text = "Helped today: ${formatBytes(snapshot.helperBytesToday)} · Est. battery: ${"%.1f".format(snapshot.meshBatteryEstimatePct)}% / day",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = { requestBatteryExemption(context) }) {
                Text("Allow unrestricted background battery")
            }
        }

        // Full node opt-in / downgrade card (never nags).
        ConstellationCard {
            Text(stringResource(R.string.network_full_node_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = snapshot.reachability.plainSummary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (snapshot.nodeTier != NodeTier.HELPER) {
                Text(
                    text = "Data relayed today: ${formatBytes(snapshot.relayedBytesToday)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(
                    onClick = onDowngradeHelper,
                    modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text(stringResource(R.string.network_full_node_downgrade))
                }
            } else if (!neverFullNode && snapshot.reachability.canBeFullNode) {
                if (!showFullNodeConfirm) {
                    Button(
                        onClick = { showFullNodeConfirm = true },
                        modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text(stringResource(R.string.network_full_node_upgrade))
                    }
                } else {
                    Text(
                        text = "Your home address will be visible to peers you help, battery and Wi-Fi use will rise slightly, and encrypted notes you pass stay unreadable to you.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                        OutlinedButton(onClick = { showFullNodeConfirm = false }, modifier = Modifier.weight(1f)) {
                            Text("Not now")
                        }
                        Button(
                            onClick = {
                                showFullNodeConfirm = false
                                onUpgradeFullNode()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Turn on")
                        }
                    }
                }
            } else if (!neverFullNode && snapshot.gatewayIp.isNotBlank()) {
                OutlinedButton(onClick = { showPortForwardWizard = !showPortForwardWizard }) {
                    Text("Router setup guide")
                }
                AnimatedVisibility(visible = showPortForwardWizard) {
                    Column(verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs)) {
                        Text("1. Open your router page at http://${snapshot.gatewayIp}", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "2. Forward TCP and UDP port ${snapshot.suggestedPort} to this phone.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedButton(onClick = onRefreshReachability) {
                            Text("Test now")
                        }
                    }
                }
            }
        }

        // Collapsible low-level technical details.
        ConstellationCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = ConstellationSpacing.MinTouchTarget)
                    .clickable { showTechDetails = !showTechDetails },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.network_technical_details), style = MaterialTheme.typography.titleMedium)
                Icon(
                    imageVector = if (showTechDetails) ConstellationIcons.ChevronDown else ConstellationIcons.ChevronRight,
                    contentDescription = null,
                )
            }
            AnimatedVisibility(visible = showTechDetails) {
                Column(verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs)) {
                    if (snapshot.coreInfo.isNotBlank()) {
                        Text(snapshot.coreInfo, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        text = "Escalation stage: ${snapshot.escalationStage} / 5 · Blocking: ${snapshot.blockingSummary} · NAT: ${snapshot.reachability.name}",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Text(
                        text = "UnifiedPush: ${snapshot.unifiedPushStatus}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("Preferred transport", style = MaterialTheme.typography.labelSmall)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
                        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
                    ) {
                        ForcedTransportMode.entries.forEach { fm ->
                            FilterChip(
                                selected = snapshot.forcedTransport == fm,
                                onClick = { onForcedTransportChange(fm) },
                                label = { Text(fm.label) },
                            )
                        }
                    }
                    if (snapshot.externalAddress.isNotBlank()) {
                        Text("External address: ${snapshot.externalAddress}", style = MaterialTheme.typography.labelSmall)
                    }
                    if (snapshot.localListenAddress.isNotBlank()) {
                        Text("Local LAN listener: ${snapshot.localListenAddress}", style = MaterialTheme.typography.labelSmall)
                    }
                    if (snapshot.gatewayIp.isNotBlank()) {
                        Text("Router gateway: ${snapshot.gatewayIp}", style = MaterialTheme.typography.labelSmall)
                    }
                    Text(
                        text = "BLE Coded PHY: ${snapshot.codedPhySupported} · Wi-Fi Aware: ${snapshot.wifiAwareSupported}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Battery tip: ${NetworkGatewayHelper.oemBatteryTip()}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.network_protocols_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "${"%.1f".format(kb)} KB"
    val mb = kb / 1024.0
    return "${"%.1f".format(mb)} MB"
}

internal fun formatRelativeAge(ageSec: Long): String = when {
    ageSec < 5L -> "just now"
    ageSec < 60L -> "${ageSec}s ago"
    ageSec < 3600L -> "${ageSec / 60L}m ago"
    else -> "${ageSec / 3600L}h ago"
}
