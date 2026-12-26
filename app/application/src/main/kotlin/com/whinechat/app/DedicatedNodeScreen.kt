package com.whinechat.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationLogo
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.MetricCell
import com.whinechat.designsystem.SectionHeader
import com.whinechat.model.IdentityProfile
import com.whinechat.model.NetworkSnapshot
import com.whinechat.network.NetworkGatewayHelper

/**
 * Spare-phone Dedicated Always-On Node dashboard (node-only keypair, never
 * holds personal chats or interests). Displays pairing QR, live stats,
 * reachability/UPnP status, and battery-exemption shortcut.
 */
@Composable
fun DedicatedNodeScreen(
    profile: IdentityProfile?,
    snapshot: NetworkSnapshot,
    onRefresh: () -> Unit,
    onSwitchToPersonal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val fp = profile?.shortFingerprint ?: "NODE"
    val port = snapshot.localListenAddress.substringAfter(':', "").toIntOrNull() ?: 4001
    val host = snapshot.localListenAddress.substringBefore(':').takeIf { it.isNotBlank() && it != "0.0.0.0" }
    val pairingCode = buildString {
        append("WC-$fp-$port")
        if (host != null) append("@$host")
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Lg),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                ConstellationLogo(size = 44.dp)
                Column {
                    Text("Node#$fp", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Dedicated spare-phone node · encrypted mailbox only",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            ConstellationCard {
                SectionHeader(title = "Pair with your main phone")
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    QrCodeImage(content = pairingCode, contentDescription = "Dedicated node pairing QR code", sizeDp = 188.dp)
                }
                Text(
                    text = pairingCode,
                    style = MaterialTheme.typography.titleMedium,
                )
                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Node pairing code", pairingCode))
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(ConstellationIcons.Copy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Copy pairing code")
                }
            }

            ConstellationCard {
                SectionHeader(title = "Live status")
                Text(snapshot.plainStatusSentence, style = MaterialTheme.typography.bodyLarge)
                val plainReach = when (snapshot.reachability) {
                    com.whinechat.model.ReachabilityClass.PUBLIC_IPV4,
                    com.whinechat.model.ReachabilityClass.PUBLIC_IPV6,
                    com.whinechat.model.ReachabilityClass.UPNP_MAPPED,
                    -> "Accepts incoming links directly"
                    com.whinechat.model.ReachabilityClass.MANUAL_PORT_FORWARD -> "Needs router port forwarding"
                    else -> "Behind carrier or strict firewall"
                }
                Text(
                    text = "$plainReach · Listen: ${snapshot.localListenAddress.ifBlank { "Starting…" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (snapshot.externalAddress.isNotBlank()) {
                    Text(
                        text = "External / UPnP: ${snapshot.externalAddress}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md)) {
                    MetricCell("Blobs held", snapshot.bundlePoolCount.toString(), Modifier.weight(1f))
                    MetricCell("Carried", snapshot.messagesCarriedForOthers.toString(), Modifier.weight(1f))
                    MetricCell("Relays", snapshot.internetBridgesKnown.toString(), Modifier.weight(1f))
                }
                Button(
                    onClick = onRefresh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Icon(ConstellationIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Re-check reachability")
                }
            }

            ConstellationCard {
                SectionHeader(title = "Keep running in background")
                Text(
                    text = NetworkGatewayHelper.oemBatteryTip(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { requestBatteryExemption(context) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Allow unrestricted background battery")
                }
            }

            OutlinedButton(
                onClick = onSwitchToPersonal,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Text("Switch back to personal phone mode")
            }
        }
    }
}

fun requestBatteryExemption(context: Context) {
    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
