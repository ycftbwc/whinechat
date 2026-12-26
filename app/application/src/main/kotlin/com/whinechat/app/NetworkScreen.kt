package com.whinechat.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.MeshModeSlider
import com.whinechat.designsystem.MetricCell
import com.whinechat.designsystem.SectionHeader
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.NodeTier

@Composable
fun NetworkScreen(
    snapshot: NetworkSnapshot,
    neverFullNode: Boolean,
    onMeshModeChange: (MeshMode) -> Unit,
    onRefreshReachability: () -> Unit,
    onUpgradeFullNode: () -> Unit,
    onDowngradeHelper: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showTechDetails by remember { mutableStateOf(false) }
    var showFullNodeConfirm by remember { mutableStateOf(false) }
    var showPortForwardWizard by remember { mutableStateOf(false) }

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

        // Plain-language sentence first — no jargon here.
        ConstellationCard {
            Text(
                text = snapshot.plainStatusSentence,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Mode: ${snapshot.nodeTier.label} · ${snapshot.meshMode.label} presence",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onRefreshReachability,
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Text(stringResource(R.string.network_check_again))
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
                MetricCell("Bridges known", snapshot.internetBridgesKnown.toString(), Modifier.weight(1f))
            }
        }

        // Transparent "What my phone is doing for the network" summary.
        ConstellationCard {
            Text(stringResource(R.string.network_helping_title), style = MaterialTheme.typography.titleMedium)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md)) {
                MetricCell("Notes carried", snapshot.messagesCarriedForOthers.toString(), Modifier.weight(1f))
                MetricCell("Data today", formatBytes(snapshot.helperBytesToday), Modifier.weight(1f))
                MetricCell("Battery today", "${"%.1f".format(snapshot.meshBatteryEstimatePct)}%", Modifier.weight(1f))
            }
            Text(
                text = "Records shared: ${snapshot.recordsGossiped} · People helped: ${snapshot.peersHelped}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
                        text = "Your home address will be visible to peers you help, battery and Wi-Fi use will rise slightly, and encrypted notes you pass stay unreadable to you. Some countries regulate public bridges.",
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
                            "2. Forward TCP and UDP port ${snapshot.suggestedPort} to this phone (for IPv6, allow incoming on that port).",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedButton(onClick = onRefreshReachability) {
                            Text("Test now")
                        }
                    }
                }
            }
        }

        // Technical terms appear ONLY inside this collapsible panel.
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
                Column(verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                    Text(
                        text = "Escalation stage: ${snapshot.escalationStage} / 5 · Blocking: ${snapshot.blockingSummary}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "NAT/Reachability class: ${snapshot.reachability.name} · BLE Coded PHY: ${snapshot.codedPhySupported} · Wi-Fi Aware: ${snapshot.wifiAwareSupported}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SectionHeader(title = "Transports")
                    snapshot.transports.forEach { t ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "${t.displayName} (S${t.stage})",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (t.working) "OK ${t.latencyMs}ms" else t.blockedReason.ifBlank { t.statusNote },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (t.working) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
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
