package com.whinechat.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationTheme
import com.whinechat.model.DiscoveryMode
import org.koin.androidx.compose.koinViewModel

enum class MainTab { DISCOVER, CHATS, ME, NETWORK }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ConstellationTheme {
                WhineChatRoot()
            }
        }
    }
}

@Composable
fun WhineChatRoot(viewModel: MainViewModel = koinViewModel()) {
    val onboarded by viewModel.isOnboarded.collectAsState()
    val profile by viewModel.profile.collectAsState()
    val tags by viewModel.tags.collectAsState()
    val freeText by viewModel.freeTextQuery.collectAsState()
    val freeTextSuggestions by viewModel.freeTextSuggestions.collectAsState()
    val relatedSuggestions by viewModel.relatedSuggestions.collectAsState()
    val swipeDeck by viewModel.swipeDeck.collectAsState()
    val signals by viewModel.passiveSignals.collectAsState()
    val threads by viewModel.threads.collectAsState()
    val devices by viewModel.devices.collectAsState()
    val instances by viewModel.instances.collectAsState()
    val blocklist by viewModel.blocklist.collectAsState()
    val snapshot by viewModel.networkSnapshot.collectAsState()
    val peers by viewModel.discoveredPeers.collectAsState()
    val banner by viewModel.statusBanner.collectAsState()

    var currentTab by remember { mutableStateOf(MainTab.DISCOVER) }
    var openSettings by remember { mutableStateOf(false) }
    var openThreadId by remember { mutableStateOf<String?>(null) }
    var discoveryMode by remember { mutableStateOf(DiscoveryMode.SHARED_INTERESTS) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(banner) {
        banner?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearBanner()
        }
    }

    when (onboarded) {
        null -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }

        false -> OnboardingScreen(
            onFinish = viewModel::completeOnboarding,
            onDedicatedNode = viewModel::activateDedicatedNodeMode,
        )

        true -> Scaffold(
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
                            onClick = { currentTab = MainTab.DISCOVER },
                            icon = { Icon(ConstellationIcons.Discover, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_discover)) },
                        )
                        NavigationBarItem(
                            selected = currentTab == MainTab.CHATS,
                            onClick = { currentTab = MainTab.CHATS },
                            icon = { Icon(ConstellationIcons.Chats, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_chats)) },
                        )
                        NavigationBarItem(
                            selected = currentTab == MainTab.ME,
                            onClick = { currentTab = MainTab.ME },
                            icon = { Icon(ConstellationIcons.Me, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_me)) },
                        )
                        NavigationBarItem(
                            selected = currentTab == MainTab.NETWORK,
                            onClick = { currentTab = MainTab.NETWORK },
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
                    dailyCapMb = (snapshot.dailyDataCapBytes / (1024L * 1024L)).toInt().coerceAtLeast(1),
                    onBack = { openSettings = false },
                    onGhostModeChange = viewModel::setGhostMode,
                    onNeverFullNodeChange = viewModel::setNeverFullNode,
                    onMaxResistanceChange = viewModel::setMaxCensorshipResistance,
                    onDataCapChange = viewModel::setDailyDataCapMb,
                    onPairNode = viewModel::pairNode,
                    onRevokeDevice = viewModel::revokeDevice,
                    onAddInstance = viewModel::addUserInstance,
                    onToggleInstance = viewModel::toggleInstance,
                    onRemoveInstance = viewModel::removeInstance,
                    onRemoveBlock = viewModel::removeBlockEntry,
                    onImportTagsText = viewModel::importTagsFromText,
                    onEnableTotp = viewModel::enableTotp,
                    onRevealRecovery = viewModel::revealRecoveryPhrase,
                    onExportBackup = viewModel::exportBackup,
                    onImportBackup = viewModel::importBackup,
                    modifier = mod,
                )

                openThreadId != null -> {
                    val thread = threads.firstOrNull { it.id == openThreadId }
                    if (thread != null) {
                        val messages by viewModel.observeMessages(thread.id).collectAsState()
                        ConversationScreen(
                            thread = thread,
                            messages = messages,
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
                    mode = discoveryMode,
                    onModeChange = { discoveryMode = it },
                    onRequestChat = { peer ->
                        viewModel.createChatRequest(peer)
                        currentTab = MainTab.CHATS
                    },
                    onCreateGroup = viewModel::createGroup,
                    onBlockOrMute = viewModel::addBlockOrMute,
                    onGoToMe = { currentTab = MainTab.ME },
                    modifier = mod,
                )

                currentTab == MainTab.CHATS -> ChatsListScreen(
                    threads = threads,
                    onOpenThread = { t -> openThreadId = t.id },
                    onAcceptRequest = viewModel::acceptRequest,
                    onDeclineRequest = viewModel::declineRequest,
                    onOpenDiscover = { currentTab = MainTab.DISCOVER },
                    modifier = mod,
                )

                currentTab == MainTab.ME -> MeScreen(
                    profile = profile,
                    tags = tags,
                    freeTextQuery = freeText,
                    freeTextSuggestions = freeTextSuggestions,
                    relatedSuggestions = relatedSuggestions,
                    swipeDeck = swipeDeck,
                    passiveSignals = signals,
                    onFreeTextChange = viewModel::updateFreeText,
                    onAddTag = viewModel::addTag,
                    onRejectSuggestion = viewModel::rejectSuggestion,
                    onCycleTagVisibility = viewModel::cycleTagVisibility,
                    onRemoveTag = viewModel::removeTag,
                    onUpdateLiveStatus = viewModel::updateLiveStatus,
                    onUpdateLocation = viewModel::updateCoarseLocation,
                    onToggleSignal = viewModel::togglePassiveSignal,
                    onOpenSettings = { openSettings = true },
                    modifier = mod,
                )

                else -> NetworkScreen(
                    snapshot = snapshot,
                    neverFullNode = profile?.neverFullNode ?: false,
                    onMeshModeChange = viewModel::setMeshMode,
                    onRefreshReachability = viewModel::refreshReachability,
                    onUpgradeFullNode = viewModel::upgradeToFullNode,
                    onDowngradeHelper = viewModel::downgradeToHelper,
                    modifier = mod,
                )
            }
        }
    }
}
