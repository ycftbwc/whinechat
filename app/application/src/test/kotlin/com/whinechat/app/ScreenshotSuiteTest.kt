package com.whinechat.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import com.whinechat.designsystem.ConstellationTheme
import com.whinechat.model.ChatMessage
import com.whinechat.model.ChatThread
import com.whinechat.model.CoarseLocation
import com.whinechat.model.CommunityBlocklistEntry
import com.whinechat.model.DeliveryState
import com.whinechat.model.DiscoveryMode
import com.whinechat.model.IdentityProfile
import com.whinechat.model.InstanceEntry
import com.whinechat.model.LinkedDevice
import com.whinechat.model.LiveStatus
import com.whinechat.model.MatchExplanation
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.NodeTier
import com.whinechat.model.PassiveSignalItem
import com.whinechat.model.PeerSummary
import com.whinechat.model.ReachabilityClass
import com.whinechat.model.TagCategory
import com.whinechat.model.TagItem
import com.whinechat.model.TransportStatusItem
import com.whinechat.model.VisibilityLevel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class ScreenshotSuiteTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val sampleProfile = IdentityProfile(
        publicKeyHex = "a1".repeat(32),
        x25519PublicKeyHex = "b2".repeat(32),
        displayName = "Deniz",
        shortFingerprint = "7F2A",
        liveStatus = LiveStatus("status", "Listening to jazz vinyl", VisibilityLevel.FRIENDS_ONLY),
        location = CoarseLocation("Sample City", "sx00", VisibilityLevel.NEARBY_ONLY),
    )

    private val sampleTags = listOf(
        TagItem("1", "Coffee", "coffee", TagCategory.HOBBIES, VisibilityLevel.PUBLIC),
        TagItem("2", "Cycling", "cycling", TagCategory.HOBBIES, VisibilityLevel.NEARBY_ONLY),
        TagItem("3", "日本語", "日本語", TagCategory.LANGUAGES, VisibilityLevel.PUBLIC, "Japanese"),
    )

    private val sampleThreads = listOf(
        ChatThread("r1", "pk1", "Sam#K4P2 (sample)", isPendingRequest = true, requestReason = "You both like Cycling"),
        ChatThread(
            id = "t1",
            peerOrGroupKeyHex = "pk2",
            title = "Maya#Q9L1 (sample)",
            lastMessagePreview = "See you Saturday at the cafe",
            lastMessageState = DeliveryState.STORED_IN_MAILBOX,
        ),
    )

    private val sampleNetwork = NetworkSnapshot(
        plainStatusSentence = "Online via 3 public relays and active on local mesh.",
        isOnline = true,
        meshMode = MeshMode.DEFAULT,
        nodeTier = NodeTier.HELPER,
        reachability = ReachabilityClass.PUBLIC_IPV4,
        nearbyPeers = 2,
        maxHopsSeen = 2,
        internetBridgesKnown = 3,
        messagesCarriedForOthers = 7,
        recordsGossiped = 18,
        peersHelped = 4,
        helperBytesToday = 340_000L,
        meshBatteryEstimatePct = 0.6f,
        coreInfo = "Rust core 0.3.0 · HW AES-256-GCM",
        unifiedPushStatus = "Registered",
        outboxPendingCount = 0,
        bundlePoolCount = 3,
        transports = listOf(
            TransportStatusItem("direct_ip", "Direct TCP / LAN", 1, true, statusNote = "Listening on 192.168.1.42:4001"),
            TransportStatusItem("mdns", "Local Wi-Fi (mDNS)", 1, true, statusNote = "Active on LAN · 1 local peer"),
            TransportStatusItem("ble_mesh", "Bluetooth mesh", 1, true, statusNote = "Scanning, advertising & GATT"),
            TransportStatusItem("wifi_aware", "Wi-Fi Aware / Direct", 1, true, statusNote = "Wi-Fi Aware attached"),
            TransportStatusItem("nostr", "Public relays (Nostr)", 2, true, latencyMs = 140, statusNote = "Connected (3/3 relays)"),
            TransportStatusItem("ntfy", "HTTPS mailbox (ntfy)", 3, true, statusNote = "Synced mailbox"),
            TransportStatusItem("mqtt", "Public broker (MQTT)", 3, false, statusNote = "Standby"),
            TransportStatusItem("dht", "Internet overlay (DHT)", 2, true, latencyMs = 88, statusNote = "DHT 88ms"),
            TransportStatusItem("stun", "STUN reachability", 1, true, latencyMs = 42, statusNote = "203.0.113.5:4001"),
        ),
    )

    private fun render(
        name: String,
        dark: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                ConstellationTheme(darkTheme = dark, forceReducedMotion = true) {
                    androidx.compose.material3.Surface(
                        color = androidx.compose.material3.MaterialTheme.colorScheme.background,
                        contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onBackground,
                    ) {
                        content()
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/screenshots/$name.png")
    }

    @Test fun onboardingLight() = render("onboarding_light") {
        OnboardingScreen(onFinish = { _, _, _ -> }, onDedicatedNode = {})
    }

    @Test fun onboardingDark() = render("onboarding_dark", dark = true) {
        OnboardingScreen(onFinish = { _, _, _ -> }, onDedicatedNode = {})
    }

    @Test fun meLight() = render("me_light") {
        MeScreen(
            profile = sampleProfile,
            tags = sampleTags,
            passiveSignals = listOf(PassiveSignalItem("lang", "System language", "English", "No prompt needed")),
            myInviteLink = "whinechat://card/${"a1".repeat(32)}/${"b2".repeat(32)}/Deniz",
            onAddTag = {},
            onCycleTagVisibility = {},
            onRemoveTag = {},
            onUpdateLiveStatus = { _, _ -> },
            onUpdateLocation = { _, _ -> },
            onToggleSignal = { _, _ -> },
            onOpenSettings = {},
        )
    }

    @Test fun meDarkFont200() = render("me_dark_font200", dark = true, fontScale = 2f) {
        MeScreen(
            profile = sampleProfile,
            tags = sampleTags,
            passiveSignals = emptyList(),
            myInviteLink = "whinechat://card/${"a1".repeat(32)}/${"b2".repeat(32)}/Deniz",
            onAddTag = {},
            onCycleTagVisibility = {},
            onRemoveTag = {},
            onUpdateLiveStatus = { _, _ -> },
            onUpdateLocation = { _, _ -> },
            onToggleSignal = { _, _ -> },
            onOpenSettings = {},
        )
    }

    @Test fun chatsLight() = render("chats_light") {
        ChatsListScreen(
            threads = sampleThreads,
            onOpenThread = {},
            onAcceptRequest = {},
            onDeclineRequest = {},
            onOpenDiscover = {},
        )
    }

    @Test fun chatsRtl() = render("chats_rtl", rtl = true) {
        ChatsListScreen(
            threads = sampleThreads,
            onOpenThread = {},
            onAcceptRequest = {},
            onDeclineRequest = {},
            onOpenDiscover = {},
        )
    }

    @Test fun networkLight() = render("network_light") {
        NetworkScreen(
            snapshot = sampleNetwork,
            neverFullNode = false,
            onMeshModeChange = {},
            onRefreshReachability = {},
            onUpgradeFullNode = {},
            onDowngradeHelper = {},
        )
    }

    @Test fun networkDark() = render("network_dark", dark = true) {
        NetworkScreen(
            snapshot = sampleNetwork,
            neverFullNode = false,
            onMeshModeChange = {},
            onRefreshReachability = {},
            onUpgradeFullNode = {},
            onDowngradeHelper = {},
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
    fun networkSmallPhone() = render("network_small_360") {
        NetworkScreen(
            snapshot = sampleNetwork,
            neverFullNode = false,
            onMeshModeChange = {},
            onRefreshReachability = {},
            onUpgradeFullNode = {},
            onDowngradeHelper = {},
        )
    }

    private val samplePeers = listOf(
        PeerSummary(
            publicKeyHex = "a1".repeat(32),
            displayName = "Maya (sample)",
            shortFingerprint = "Q9L1",
            tags = listOf("Coffee", "Cycling", "Jazz"),
            coarseLocationLabel = "North Quarter",
            hopCount = 1,
            isNearbyRadio = true,
            matchExplanation = MatchExplanation(listOf("Coffee", "Cycling"), "Nearby (1 hop)", 3.5f),
            isSimulatedDebug = true,
        ),
        PeerSummary(
            publicKeyHex = "b2".repeat(32),
            displayName = "Sam (sample)",
            shortFingerprint = "K4P2",
            tags = listOf("Cycling", "Open source"),
            coarseLocationLabel = "Harbor",
            hopCount = 2,
            isNearbyRadio = true,
            matchExplanation = MatchExplanation(listOf("Cycling"), "Nearby (2 hop)", 2.5f),
            isSimulatedDebug = true,
        ),
    )

    @Test fun discoverGraphLight() = render("discover_graph_light") {
        DiscoverScreen(
            myHandle = "Deniz#7F2A",
            myTags = sampleTags,
            peers = samplePeers,
            mode = DiscoveryMode.SHARED_INTERESTS,
            onModeChange = {},
            onRequestChat = {},
            onCreateGroup = { _, _ -> },
            onBlockOrMute = { _, _ -> },
            onGoToMe = {},
        )
    }

    @Test fun discoverListDark() = render("discover_list_dark", dark = true) {
        DiscoverScreen(
            myHandle = "Deniz#7F2A",
            myTags = sampleTags,
            peers = samplePeers,
            mode = DiscoveryMode.SHARED_INTERESTS,
            onModeChange = {},
            onRequestChat = {},
            onCreateGroup = { _, _ -> },
            onBlockOrMute = { _, _ -> },
            onGoToMe = {},
            initialListView = true,
        )
    }

    @Test fun discoverEmpty() = render("discover_empty") {
        DiscoverScreen(
            myHandle = "Deniz#7F2A",
            myTags = emptyList(),
            peers = emptyList(),
            mode = DiscoveryMode.SHARED_INTERESTS,
            onModeChange = {},
            onRequestChat = {},
            onCreateGroup = { _, _ -> },
            onBlockOrMute = { _, _ -> },
            onGoToMe = {},
            allowDebugSamplePeers = false,
        )
    }

    @Test fun chatsEmpty() = render("chats_empty") {
        ChatsListScreen(
            threads = emptyList(),
            onOpenThread = {},
            onAcceptRequest = {},
            onDeclineRequest = {},
            onOpenDiscover = {},
        )
    }

    @Test fun conversationLight() = render("conversation_light") {
        ConversationScreen(
            thread = sampleThreads[1],
            messages = listOf(
                ChatMessage("m1", "t1", "pk2", "Maya", "Are you bringing your bike?", 1, false, DeliveryState.DELIVERED),
                ChatMessage("m2", "t1", "pk1", "Deniz", "Yes! Leaving around 10.", 2, true, DeliveryState.STORED_IN_MAILBOX),
            ),
            onSend = {},
            onBack = {},
        )
    }

    @Test fun settingsLight() = render("settings_light") {
        SettingsScreen(
            profile = sampleProfile,
            devices = listOf(LinkedDevice("d1", "This phone", "Android", isCurrent = true, isOnline = true)),
            instances = listOf(InstanceEntry("i1", "nostr", "wss://relay.example", "Sample operator")),
            blocklist = listOf(CommunityBlocklistEntry("b1", "Spam#0000 (sample)", "00", "Muted locally", true)),
            dailyCapMb = 5,
            onBack = {},
            onGhostModeChange = { _, _ -> },
            onNeverFullNodeChange = {},
            onMaxResistanceChange = {},
            onDataCapChange = {},
            onPairNode = {},
            onRevokeDevice = {},
            onAddInstance = { _, _ -> },
            onToggleInstance = { _, _ -> },
            onRemoveInstance = {},
            onRemoveBlock = {},
            onImportTagsText = {},
        )
    }

    @Test fun settingsDark() = render("settings_dark", dark = true) {
        SettingsScreen(
            profile = sampleProfile,
            devices = listOf(LinkedDevice("d1", "This phone", "Android", isCurrent = true, isOnline = true)),
            instances = listOf(InstanceEntry("i1", "nostr", "wss://relay.example", "Sample operator")),
            blocklist = emptyList(),
            dailyCapMb = 5,
            onBack = {},
            onGhostModeChange = { _, _ -> },
            onNeverFullNodeChange = {},
            onMaxResistanceChange = {},
            onDataCapChange = {},
            onPairNode = {},
            onRevokeDevice = {},
            onAddInstance = { _, _ -> },
            onToggleInstance = { _, _ -> },
            onRemoveInstance = {},
            onRemoveBlock = {},
            onImportTagsText = {},
        )
    }

    @Test fun appLockLight() = render("app_lock_light") {
        AppLockScreen(
            handle = sampleProfile.handle,
            totpEnabled = false,
            onVerifyPassword = { _, cb -> cb(true) },
            onVerifyTotp = { true },
            onUnlocked = {},
        )
    }

    @Test fun dedicatedNodeLight() = render("dedicated_node_light") {
        DedicatedNodeScreen(
            profile = sampleProfile.copy(displayName = "Node", shortFingerprint = "9C4R"),
            snapshot = sampleNetwork.copy(
                nodeTier = NodeTier.ALWAYS_ON_FULL_NODE,
                localListenAddress = "192.168.1.50:4001",
                externalAddress = "203.0.113.5",
            ),
            onRefresh = {},
            onSwitchToPersonal = {},
        )
    }
}
