package com.whinechat.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationLogo
import com.whinechat.designsystem.ConstellationShapes
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.ConstellationTheme
import com.whinechat.designsystem.StatePlaceholder
import com.whinechat.designsystem.TagPill
import com.whinechat.model.ChatThread
import com.whinechat.model.DiscoveryMode
import com.whinechat.model.LiveActivityEvent
import com.whinechat.model.PeerSummary
import com.whinechat.model.TagItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.hypot

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
    existingGroups: List<ChatThread> = emptyList(),
    onInvitePeerToGroup: (PeerSummary, ChatThread) -> Unit = { _, _ -> },
    networkSummary: String = "",
    liveEvents: List<LiveActivityEvent> = emptyList(),
    initialListView: Boolean = false,
    allowDebugSamplePeers: Boolean = BuildConfig.DEBUG,
) {
    var showList by remember { mutableStateOf(initialListView) }
    var search by remember { mutableStateOf("") }
    var selectedPeer by remember { mutableStateOf<PeerSummary?>(null) }
    var showGroupSheet by remember { mutableStateOf(false) }
    var groupTitle by remember { mutableStateOf("") }
    var groupSelection by remember { mutableStateOf(setOf<String>()) }

    val activePeers = remember(peers, myTags, allowDebugSamplePeers) {
        if (peers.isNotEmpty()) {
            peers
        } else if (allowDebugSamplePeers) {
            DebugSimulationPeers.samplePeers(myTags.map { it.displayName })
        } else {
            emptyList()
        }
    }
    val hasSimulated = activePeers.any { it.isSimulatedDebug }

    val filteredPeers = remember(activePeers, search, mode) {
        val q = search.trim().lowercase()
        val matched = activePeers.filter { p ->
            q.isEmpty() ||
                p.displayName.lowercase().contains(q) ||
                p.tags.any { it.lowercase().contains(q) } ||
                (p.coarseLocationLabel?.lowercase()?.contains(q) == true)
        }
        when (mode) {
            DiscoveryMode.SHARED_INTERESTS -> matched.sortedByDescending { it.matchExplanation.score }
            DiscoveryMode.NEAREST_WITH_TAG -> matched.sortedBy { it.hopCount }
            DiscoveryMode.NEARBY_SHARED -> matched.filter { it.isNearbyRadio || it.hopCount <= 2 }
                .sortedByDescending { it.matchExplanation.score }
            DiscoveryMode.TRENDING_TAGS -> matched.sortedByDescending { it.tags.size }
        }
    }

    val trendingTags = remember(activePeers) {
        activePeers.flatMap { it.tags }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(8)
    }

    val reducedMotion = ConstellationTheme.reducedMotion
    var laidOutGraph by remember { mutableStateOf(ConstellationGraphModel(emptyList(), emptyList())) }

    LaunchedEffect(myHandle, myTags, filteredPeers, reducedMotion) {
        val raw = buildGraphModel(myHandle, myTags, filteredPeers)
        laidOutGraph = withContext(Dispatchers.Default) {
            ConstellationLayoutEngine.layout(raw, reducedMotion = reducedMotion)
        }
    }

    var liveNowSec by remember { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    LaunchedEffect(liveEvents.isNotEmpty()) {
        while (liveEvents.isNotEmpty()) {
            liveNowSec = System.currentTimeMillis() / 1000L
            delay(5_000L)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = ConstellationSpacing.ScreenMargin),
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
    ) {
        Spacer(modifier = Modifier.height(ConstellationSpacing.Sm))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                modifier = Modifier.weight(1f),
            ) {
                ConstellationLogo(size = 32.dp)
                Column {
                    Text(
                        text = stringResource(R.string.nav_discover),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = if (networkSummary.isNotBlank()) {
                        "${activePeers.size} peers · $networkSummary"
                    } else {
                        "${activePeers.size} peers found"
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (filteredPeers.isNotEmpty()) {
                IconButton(onClick = { showGroupSheet = true }) {
                    Icon(ConstellationIcons.Group, contentDescription = stringResource(R.string.discover_make_group))
                }
            }
            // Clear labeled Graph / List toggle pill
            Surface(
                shape = ConstellationShapes.Pill,
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(
                    modifier = Modifier.padding(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val graphBg = if (!showList) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
                    val graphFg = if (!showList) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                    Surface(
                        shape = ConstellationShapes.Pill,
                        color = graphBg,
                        contentColor = graphFg,
                        modifier = Modifier.clickable { showList = false },
                    ) {
                        Text(
                            text = "Graph",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                    val listBg = if (showList) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
                    val listFg = if (showList) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                    Surface(
                        shape = ConstellationShapes.Pill,
                        color = listBg,
                        contentColor = listFg,
                        modifier = Modifier.clickable { showList = true },
                    ) {
                        Text(
                            text = "List",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        if (liveEvents.isNotEmpty() || peers.isNotEmpty()) {
            val latest = liveEvents.firstOrNull()
            Surface(
                shape = ConstellationShapes.Pill,
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(ConstellationTheme.extendedColors.success),
                    )
                    Text(
                        text = if (latest != null) {
                            "Live · ${peers.size} peers · ${latest.summary}"
                        } else {
                            "Live · ${peers.size} peers"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (latest != null) {
                        Text(
                            text = formatRelativeAge(liveNowSec - latest.timestampEpochSec),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        if (hasSimulated) {
            Surface(
                shape = ConstellationShapes.Field,
                color = ConstellationTheme.extendedColors.highlight,
                contentColor = ConstellationTheme.extendedColors.onHighlight,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.discover_debug_banner),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = ConstellationSpacing.Md, vertical = ConstellationSpacing.Sm),
                )
            }
        }

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            placeholder = { Text(stringResource(R.string.discover_search_hint)) },
            leadingIcon = { Icon(ConstellationIcons.Search, contentDescription = null) },
            singleLine = true,
            shape = ConstellationShapes.Field,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
        ) {
            DiscoveryMode.entries.forEach { m ->
                FilterChip(
                    selected = mode == m,
                    onClick = { onModeChange(m) },
                    label = { Text(m.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }

        if (activePeers.isEmpty() && myTags.isEmpty()) {
            StatePlaceholder(
                icon = ConstellationIcons.Discover,
                title = stringResource(R.string.discover_empty_title),
                body = stringResource(R.string.discover_empty_body),
                actionLabel = stringResource(R.string.discover_empty_action),
                onAction = onGoToMe,
                modifier = Modifier.padding(top = ConstellationSpacing.Md),
            )
        } else if (showList || mode == DiscoveryMode.TRENDING_TAGS) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                if (mode == DiscoveryMode.TRENDING_TAGS && trendingTags.isNotEmpty()) {
                    item {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                            verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                        ) {
                            trendingTags.forEach { (tag, count) ->
                                TagPill(
                                    label = "$tag ($count)",
                                    highlighted = true,
                                    onClick = { search = tag },
                                )
                            }
                        }
                    }
                }
                if (filteredPeers.isEmpty()) {
                    item {
                        StatePlaceholder(
                            icon = ConstellationIcons.Search,
                            title = "No matching people",
                            body = "Try another keyword or clear your search filter.",
                            actionLabel = "Clear search",
                            onAction = { search = "" },
                        )
                    }
                } else {
                    items(filteredPeers, key = { it.publicKeyHex }) { peer ->
                        ConstellationCard(
                            modifier = Modifier.clickable { selectedPeer = peer },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = peer.handle,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (peer.isNearbyRadio) "${peer.hopCount} hop" else peer.coarseLocationLabel.orEmpty(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = peer.matchExplanation.summary(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
                                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
                            ) {
                                peer.tags.take(4).forEach { tag ->
                                    TagPill(
                                        label = tag,
                                        highlighted = tag in peer.matchExplanation.sharedTags,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // Strictly bounded & clipped graph card so zoom/pan never bleeds over headers or nav bar.
            Surface(
                shape = ConstellationShapes.Card,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(bottom = ConstellationSpacing.Sm)
                    .clip(ConstellationShapes.Card),
            ) {
                ConstellationGraphCanvas(
                    graph = laidOutGraph,
                    onTapPeer = { peerId ->
                        selectedPeer = filteredPeers.firstOrNull { it.publicKeyHex == peerId }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds(),
                )
            }
            if (filteredPeers.isEmpty()) {
                Text(
                    text = "Only your own interests are shown right now. Peers appear here automatically when nearby or online.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = ConstellationSpacing.Sm),
                )
            }
        }
    }

    selectedPeer?.let { peer ->
        ModalBottomSheet(
            onDismissRequest = { selectedPeer = null },
            shape = ConstellationShapes.Sheet,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                Text(peer.handle, style = MaterialTheme.typography.headlineSmall)
                Text(
                    text = peer.matchExplanation.summary(),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                    verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    peer.tags.forEach { t ->
                        TagPill(label = t, highlighted = t in peer.matchExplanation.sharedTags)
                    }
                }
                Button(
                    onClick = {
                        onRequestChat(peer)
                        selectedPeer = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text(if (peer.isContact) "Open chat" else "Request chat")
                }
                if (existingGroups.isNotEmpty()) {
                    Text("Invite to group", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                    ) {
                        existingGroups.take(4).forEach { grp ->
                            TagPill(
                                label = grp.title,
                                leadingIcon = ConstellationIcons.Group,
                                onClick = {
                                    onInvitePeerToGroup(peer, grp)
                                    selectedPeer = null
                                },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    OutlinedButton(
                        onClick = {
                            onBlockOrMute(peer, true)
                            selectedPeer = null
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Mute")
                    }
                    OutlinedButton(
                        onClick = {
                            onBlockOrMute(peer, false)
                            selectedPeer = null
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Block")
                    }
                }
                Spacer(modifier = Modifier.height(ConstellationSpacing.Lg))
            }
        }
    }

    if (showGroupSheet) {
        ModalBottomSheet(
            onDismissRequest = { showGroupSheet = false },
            shape = ConstellationShapes.Sheet,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                Text(stringResource(R.string.discover_make_group), style = MaterialTheme.typography.headlineSmall)
                OutlinedTextField(
                    value = groupTitle,
                    onValueChange = { groupTitle = it },
                    placeholder = { Text("Group name (e.g. Weekend cyclists)") },
                    singleLine = true,
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                    verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    filteredPeers.forEach { p ->
                        val picked = p.publicKeyHex in groupSelection
                        TagPill(
                            label = p.displayName,
                            highlighted = picked,
                            leadingIcon = if (picked) ConstellationIcons.Check else ConstellationIcons.Add,
                            onClick = {
                                groupSelection = if (picked) groupSelection - p.publicKeyHex else groupSelection + p.publicKeyHex
                            },
                        )
                    }
                }
                Button(
                    onClick = {
                        val members = filteredPeers.filter { it.publicKeyHex in groupSelection }
                        onCreateGroup(groupTitle, members)
                        showGroupSheet = false
                        groupTitle = ""
                        groupSelection = emptySet()
                    },
                    enabled = groupTitle.isNotBlank() || groupSelection.isNotEmpty(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text("Create group (${groupSelection.size + 1})")
                }
                Spacer(modifier = Modifier.height(ConstellationSpacing.Lg))
            }
        }
    }
}

@Composable
private fun ConstellationGraphCanvas(
    graph: ConstellationGraphModel,
    onTapPeer: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val extended = ConstellationTheme.extendedColors
    val labelBg = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurface)
    val measurer: TextMeasurer = rememberTextMeasurer()
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var zoom by remember { mutableFloatStateOf(1f) }
    val dashed = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 10f), 0f) }
    val isTransformed = zoom != 1f || panX != 0f || panY != 0f

    Box(
        modifier = modifier
            .clipToBounds()
            .semantics {
                contentDescription = "Interest graph with ${graph.nodes.size} nodes. Use the List button for full accessible view."
            },
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, gestureZoom, _ ->
                        val nextZoom = (zoom * gestureZoom).coerceIn(0.55f, 2.4f)
                        val maxPanX = size.width * 0.75f * nextZoom
                        val maxPanY = size.height * 0.75f * nextZoom
                        zoom = nextZoom
                        panX = (panX + pan.x).coerceIn(-maxPanX, maxPanX)
                        panY = (panY + pan.y).coerceIn(-maxPanY, maxPanY)
                    }
                }
                .pointerInput(graph) {
                    detectTapGestures { tap ->
                        val scale = density * 0.85f * zoom
                        val cx = size.width * 0.5f + panX
                        val cy = size.height * 0.5f + panY
                        val hit = graph.nodes.firstOrNull { node ->
                            node.kind == GraphNodeKind.PEER &&
                                hypot((cx + node.x * scale) - tap.x, (cy + node.y * scale) - tap.y) <= (node.radius + 16f) * density * 0.8f
                        }
                        hit?.let { onTapPeer(it.id) }
                    }
                },
        ) {
            val scale = density * 0.85f * zoom
            val cx = size.width * 0.5f + panX
            val cy = size.height * 0.5f + panY
            val byId = graph.nodes.associateBy { it.id }

            for (edge in graph.edges) {
                val a = byId[edge.fromId] ?: continue
                val b = byId[edge.toId] ?: continue
                val start = Offset(cx + a.x * scale, cy + a.y * scale)
                val end = Offset(cx + b.x * scale, cy + b.y * scale)
                drawLine(
                    color = if (edge.sharedHighlight) extended.graphEdgeShared else extended.graphEdgeMuted,
                    start = start,
                    end = end,
                    strokeWidth = if (edge.sharedHighlight) 2.5.dp.toPx() else 1.2.dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = if (edge.sharedHighlight) null else dashed,
                )
            }

            for (node in graph.nodes) {
                val center = Offset(cx + node.x * scale, cy + node.y * scale)
                val color = when (node.kind) {
                    GraphNodeKind.ME -> extended.graphNodeMe
                    GraphNodeKind.TAG -> extended.graphNodeTag
                    GraphNodeKind.PEER -> extended.graphNodePeer
                }
                val r = (node.radius * 0.6f).dp.toPx() * zoom.coerceIn(0.8f, 1.35f)
                drawCircle(color = color, radius = r, center = center)
                val shortLabel = node.label.replace(" (sample)", "").take(16)
                val measured = measurer.measure(shortLabel, style = labelStyle)
                val lx = center.x - measured.size.width * 0.5f
                val ly = center.y + r + 3.dp.toPx()
                drawRect(
                    color = labelBg,
                    topLeft = Offset(lx - 3.dp.toPx(), ly - 1.dp.toPx()),
                    size = Size(
                        measured.size.width + 6.dp.toPx(),
                        measured.size.height + 2.dp.toPx(),
                    ),
                )
                drawText(
                    textLayoutResult = measured,
                    topLeft = Offset(lx, ly),
                )
            }
        }

        if (isTransformed) {
            Surface(
                shape = ConstellationShapes.Pill,
                color = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(ConstellationSpacing.Sm)
                    .clickable {
                        zoom = 1f
                        panX = 0f
                        panY = 0f
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(ConstellationIcons.ResetCenter, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Reset", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

private fun buildGraphModel(
    myHandle: String,
    myTags: List<TagItem>,
    peers: List<PeerSummary>,
): ConstellationGraphModel {
    val nodes = mutableListOf(
        GraphNode(id = "me", label = myHandle.substringBefore('#'), kind = GraphNodeKind.ME, radius = 26f),
    )
    val edges = mutableListOf<GraphEdge>()
    val tagIds = mutableMapOf<String, String>()

    myTags.forEach { t ->
        val tid = "tag:${t.canonicalKey}"
        tagIds[t.canonicalKey] = tid
        nodes += GraphNode(id = tid, label = t.displayName, kind = GraphNodeKind.TAG, radius = 16f, sharedHighlight = true)
        edges += GraphEdge(fromId = "me", toId = tid, weight = 1.2f, sharedHighlight = true)
    }

    peers.forEach { peer ->
        nodes += GraphNode(id = peer.publicKeyHex, label = peer.displayName, kind = GraphNodeKind.PEER, radius = 20f)
        val sharedSet = peer.matchExplanation.sharedTags.map { it.lowercase() }.toSet()
        peer.tags.take(4).forEach { rawTag ->
            val key = rawTag.lowercase()
            val tid = tagIds.getOrPut(key) {
                val created = "tag:$key"
                nodes += GraphNode(id = created, label = rawTag, kind = GraphNodeKind.TAG, radius = 14f, sharedHighlight = key in sharedSet)
                created
            }
            edges += GraphEdge(fromId = peer.publicKeyHex, toId = tid, weight = 1.0f, sharedHighlight = key in sharedSet)
        }
    }
    return ConstellationGraphModel(nodes = nodes, edges = edges)
}
