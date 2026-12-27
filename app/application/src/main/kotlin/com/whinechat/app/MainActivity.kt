package com.whinechat.app

import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.whinechat.network.NativeCoreSelfTest
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationTheme
import com.whinechat.model.DiscoveryMode
import com.whinechat.network.MediaNowPlayingBus
import org.koin.androidx.compose.koinViewModel

enum class MainTab { DISCOVER, CHATS, ME, NETWORK }

private val selfTestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

class MainActivity : FragmentActivity() {
    private var incomingLink = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        incomingLink.value = extractWhineChatLink(intent)
        if (intent?.getBooleanExtra("run_self_test", false) == true) {
            selfTestScope.launch {
                NativeCoreSelfTest.runAll(applicationContext)
            }
        }
        enableEdgeToEdge()
        setContent {
            ConstellationTheme {
                WhineChatRoot(
                    deepLinkUrl = incomingLink.value,
                    onDeepLinkConsumed = { incomingLink.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractWhineChatLink(intent)?.let { incomingLink.value = it }
    }

    private fun extractWhineChatLink(intent: Intent?): String? {
        if (intent == null) return null
        intent.dataString?.takeIf { it.startsWith("whinechat://", ignoreCase = true) }?.let { return it }
        if (intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED) {
            val rawMsgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
            }
            val msg = rawMsgs?.firstOrNull() as? NdefMessage ?: return null
            val record = msg.records.firstOrNull() ?: return null
            val uri = record.toUri()?.toString()
            if (!uri.isNullOrBlank() && uri.startsWith("whinechat://", ignoreCase = true)) return uri
        }
        return null
    }
}

@Composable
fun WhineChatRoot(
    viewModel: MainViewModel = koinViewModel(),
    deepLinkUrl: String? = null,
    onDeepLinkConsumed: () -> Unit = {},
) {
    val onboarded by viewModel.isOnboarded.collectAsState()
    val isDedicatedNode by viewModel.isDedicatedNode.collectAsState()
    val profile by viewModel.profile.collectAsState()
    val tags by viewModel.tags.collectAsState()
    val signals by viewModel.passiveSignals.collectAsState()
    val threads by viewModel.threads.collectAsState()
    val devices by viewModel.devices.collectAsState()
    val instances by viewModel.instances.collectAsState()
    val blocklist by viewModel.blocklist.collectAsState()
    val snapshot by viewModel.networkSnapshot.collectAsState()
    val peers by viewModel.discoveredPeers.collectAsState()
    val banner by viewModel.statusBanner.collectAsState()
    val totpSecret by viewModel.totpSecret.collectAsState()
    val myInviteLink by viewModel.myInviteLink.collectAsState()
    val deviceLinkQr by viewModel.deviceLinkQr.collectAsState()
    val relatedTags by viewModel.relatedTags.collectAsState()
    val nowPlayingTrack by viewModel.nowPlayingTrack.collectAsState()
    val nodeHealth by viewModel.nodeHealth.collectAsState()

    var currentTab by remember { mutableStateOf(MainTab.DISCOVER) }
    val tabBackStack = remember { mutableStateListOf<MainTab>() }
    var openSettings by remember { mutableStateOf(false) }
    var openThreadId by remember { mutableStateOf<String?>(null) }
    var discoveryMode by remember { mutableStateOf(DiscoveryMode.SHARED_INTERESTS) }
    var sessionUnlocked by remember { mutableStateOf(false) }
    var nowPlayingEnabled by remember { mutableStateOf(MediaNowPlayingBus.enabledByUser) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(deepLinkUrl) {
        if (!deepLinkUrl.isNullOrBlank()) {
            viewModel.handleIncomingDeepLink(deepLinkUrl)
            onDeepLinkConsumed()
        }
    }

    LaunchedEffect(onboarded) {
        if (onboarded == true) viewModel.consumePendingDeepLinkIfAny()
    }

    fun navigateTab(next: MainTab) {
        if (next != currentTab) {
            tabBackStack.removeAll { it == currentTab }
            tabBackStack.add(currentTab)
            currentTab = next
        }
    }

    LaunchedEffect(banner) {
        banner?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearBanner()
        }
    }

    BackHandler(enabled = onboarded == true && (openSettings || openThreadId != null || currentTab != MainTab.DISCOVER)) {
        when {
            openSettings -> openSettings = false
            openThreadId != null -> openThreadId = null
            tabBackStack.isNotEmpty() -> currentTab = tabBackStack.removeAt(tabBackStack.lastIndex)
            else -> currentTab = MainTab.DISCOVER
        }
    }

    when (onboarded) {
        null -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }

        false -> OnboardingScreen(
            onFinish = { name, password, initialTags ->
                viewModel.completeOnboarding(name, password, initialTags)
            },
            onDedicatedNode = viewModel::activateDedicatedNodeMode,
            onLinkExistingDevice = { rawLink, pin, password ->
                viewModel.linkExistingDevice(rawLink, pin, password)
            },
        )

        true -> if (isDedicatedNode) {
            DedicatedNodeScreen(
                profile = profile,
                snapshot = snapshot,
                onRefresh = viewModel::refreshReachability,
                onSwitchToPersonal = viewModel::exitDedicatedNodeMode,
            )
        } else if (profile?.appLockEnabled == true && !sessionUnlocked) {
            AppLockScreen(
                handle = profile?.handle ?: "WhineChat",
                totpEnabled = profile?.totpEnabled == true,
                onVerifyPassword = viewModel::verifyUnlockPassword,
                onVerifyTotp = viewModel::verifyUnlockTotp,
                onUnlocked = { sessionUnlocked = true },
            )
        } else Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!openSettings && openThreadId == null) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        NavigationBarItem(
                            selected = currentTab == MainTab.DISCOVER,
                            onClick = { navigateTab(MainTab.DISCOVER) },
                            icon = { Icon(ConstellationIcons.Discover, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_discover)) },
                        )
                        NavigationBarItem(
                            selected = currentTab == MainTab.CHATS,
                            onClick = { navigateTab(MainTab.CHATS) },
                            icon = { Icon(ConstellationIcons.Chats, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_chats)) },
                        )
                        NavigationBarItem(
                            selected = currentTab == MainTab.ME,
                            onClick = { navigateTab(MainTab.ME) },
                            icon = { Icon(ConstellationIcons.Me, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_me)) },
                        )
                        NavigationBarItem(
                            selected = currentTab == MainTab.NETWORK,
                            onClick = { navigateTab(MainTab.NETWORK) },
                            icon = { Icon(ConstellationIcons.Network, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_network)) },
                        )
                    }
                }
            },
        ) { padding ->
            val mod = Modifier.padding(padding)
            when {
                openSettings -> SettingsScreen(
                    profile = profile,
                    devices = devices,
                    instances = instances,
                    blocklist = blocklist,
                    dailyCapMb = if (snapshot.dailyDataCapBytes <= 0L) 0 else (snapshot.dailyDataCapBytes / (1024L * 1024L)).toInt(),
                    totpSecret = totpSecret,
                    myInviteLink = myInviteLink,
                    deviceLinkQr = deviceLinkQr,
                    unifiedPushStatus = snapshot.unifiedPushStatus,
                    onBack = { openSettings = false },
                    onGhostModeChange = viewModel::setGhostMode,
                    onNeverFullNodeChange = viewModel::setNeverFullNode,
                    onMaxResistanceChange = viewModel::setMaxCensorshipResistance,
                    onAppLockChange = viewModel::setAppLockEnabled,
                    onDataCapChange = viewModel::setDailyDataCapMb,
                    onPairNode = viewModel::pairNode,
                    onRevokeDevice = viewModel::revokeDevice,
                    onGenerateDeviceLink = viewModel::generateDeviceLinkQr,
                    onClearDeviceLink = viewModel::clearDeviceLinkQr,
                    onAddInstance = viewModel::addUserInstance,
                    onToggleInstance = viewModel::toggleInstance,
                    onRemoveInstance = viewModel::removeInstance,
                    onRemoveBlock = viewModel::removeBlockEntry,
                    onExportBlocklist = viewModel::exportBlocklistJson,
                    onImportBlocklist = viewModel::importBlocklistText,
                    onImportTagsText = viewModel::importTagsFromText,
                    onSuggestAppCategories = viewModel::suggestTagsFromInstalledApps,
                    onVerifySignedBundle = viewModel::verifySignedBundle,
                    onEnableTotp = viewModel::enableTotp,
                    onRevealRecovery = viewModel::revealRecoveryPhrase,
                    onExportBackup = viewModel::exportBackup,
                    onImportBackup = viewModel::importBackup,
                    onStartApkServer = viewModel::startLocalApkServer,
                    onStopApkServer = viewModel::stopLocalApkServer,
                    nodeHealth = nodeHealth,
                    onRefreshNodeHealth = viewModel::refreshPairedNodeHealth,
                    onSyncDevices = viewModel::syncLinkedDevicesNow,
                    modifier = mod,
                )

                openThreadId != null -> {
                    val thread = threads.firstOrNull { it.id == openThreadId }
                    if (thread != null) {
                        val messagesFlow = remember(thread.id) { viewModel.observeMessages(thread.id) }
                        val messages by messagesFlow.collectAsState()
                        ConversationScreen(
                            thread = thread,
                            messages = messages,
                            inviteLinkForThread = viewModel.buildInviteForThread(thread),
                            onRotateGroupKey = { viewModel.rotateGroupKey(thread) },
                            recentEvents = snapshot.recentEvents,
                            onSend = { body -> viewModel.sendMessage(thread.id, body) },
                            onBack = { openThreadId = null },
                            modifier = mod,
                        )
                    } else {
                        LaunchedEffect(Unit) { openThreadId = null }
                    }
                }

                currentTab == MainTab.DISCOVER -> DiscoverScreen(
                    myHandle = profile?.handle ?: "You",
                    myTags = tags,
                    peers = peers,
                    existingGroups = threads.filter { it.isGroup },
                    networkSummary = snapshot.plainStatusSentence,
                    liveEvents = snapshot.recentEvents,
                    mode = discoveryMode,
                    onModeChange = { discoveryMode = it },
                    onRequestChat = { peer ->
                        val id = viewModel.createChatRequest(peer)
                        navigateTab(MainTab.CHATS)
                        openThreadId = id
                    },
                    onInvitePeerToGroup = viewModel::invitePeerToExistingGroup,
                    onCreateGroup = { title, members ->
                        viewModel.createGroup(title, members) { newId ->
                            navigateTab(MainTab.CHATS)
                            openThreadId = newId
                        }
                    },
                    onBlockOrMute = viewModel::addBlockOrMute,
                    onGoToMe = { navigateTab(MainTab.ME) },
                    modifier = mod,
                )

                currentTab == MainTab.CHATS -> ChatsListScreen(
                    threads = threads,
                    peers = peers,
                    myInviteLink = myInviteLink,
                    onOpenThread = { t -> openThreadId = t.id },
                    onAcceptRequest = viewModel::acceptRequest,
                    onDeclineRequest = viewModel::declineRequest,
                    onStartChatWithPeer = { peer ->
                        val id = viewModel.createChatRequest(peer)
                        openThreadId = id
                    },
                    onStartChatFromInvite = { raw ->
                        viewModel.startChatFromInput(raw) { id -> openThreadId = id }
                    },
                    onCreateGroup = { title, members ->
                        viewModel.createGroup(title, members) { id -> openThreadId = id }
                    },
                    onJoinGroup = { raw ->
                        viewModel.joinGroupFromInput(raw) { id -> openThreadId = id }
                    },
                    onExportOfflineBundle = viewModel::exportOfflineBundleText,
                    onImportOfflineBundle = viewModel::importOfflineBundleText,
                    onPlayAcousticCard = viewModel::playAcousticCard,
                    onListenAcousticCard = viewModel::listenAcousticCard,
                    onOpenDiscover = { navigateTab(MainTab.DISCOVER) },
                    modifier = mod,
                )

                currentTab == MainTab.ME -> MeScreen(
                    profile = profile,
                    tags = tags,
                    myInviteLink = myInviteLink,
                    relatedTags = relatedTags,
                    nowPlayingEnabled = nowPlayingEnabled,
                    onToggleNowPlaying = { enabled ->
                        nowPlayingEnabled = enabled
                        viewModel.setNowPlayingEnabled(enabled)
                    },
                    nowPlayingTrack = nowPlayingTrack,
                    passiveSignals = signals,
                    onAddTag = viewModel::addTag,
                    onCycleTagVisibility = viewModel::cycleTagVisibility,
                    onRemoveTag = viewModel::removeTag,
                    onUpdateLiveStatus = viewModel::updateLiveStatus,
                    onUpdateLocation = viewModel::updateCoarseLocation,
                    onToggleSignal = viewModel::togglePassiveSignal,
                    onCycleAvatarSeed = viewModel::cycleAvatarSeed,
                    onOpenSettings = { openSettings = true },
                    modifier = mod,
                )

                else -> NetworkScreen(
                    snapshot = snapshot,
                    neverFullNode = profile?.neverFullNode ?: false,
                    onMeshModeChange = viewModel::setMeshMode,
                    onForcedTransportChange = viewModel::setForcedTransport,
                    onRefreshReachability = viewModel::refreshReachability,
                    onPermissionsChanged = viewModel::refreshPermissions,
                    onUpgradeFullNode = viewModel::upgradeToFullNode,
                    onDowngradeHelper = viewModel::downgradeToHelper,
                    modifier = mod,
                )
            }
        }
    }
}
