package com.whinechat.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.StatePlaceholder
import com.whinechat.model.DiscoveryMode
import com.whinechat.model.PeerSummary
import com.whinechat.model.TagItem

/**
 * Temporary M1 placeholder screen; upgraded in M2 with the interactive
 * Barnes-Hut Constellation graph, accessible list toggle, and discovery modes.
 */
@Composable
fun DiscoverScreen(
    myHandle: String,
    myTags: List<TagItem>,
    peers: List<PeerSummary>,
    mode: DiscoveryMode,
    onModeChange: (DiscoveryMode) -> Unit,
    onRequestChat: (PeerSummary) -> Unit,
    onCreateGroup: (String, List<PeerSummary>) -> Unit,
    onBlockOrMute: (PeerSummary, Boolean) -> Unit,
    onGoToMe: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Lg),
    ) {
        Text(
            text = stringResource(R.string.nav_discover),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        StatePlaceholder(
            icon = ConstellationIcons.Discover,
            title = stringResource(R.string.discover_empty_title),
            body = stringResource(R.string.discover_empty_body),
            actionLabel = stringResource(R.string.discover_empty_action),
            onAction = onGoToMe,
        )
    }
}
