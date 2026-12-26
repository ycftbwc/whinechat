package com.whinechat.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.Switch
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
import com.whinechat.designsystem.ConstellationShapes
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.SectionHeader
import com.whinechat.designsystem.StatePlaceholder
import com.whinechat.designsystem.TagPill
import com.whinechat.designsystem.VisibilityBadge
import com.whinechat.model.IdentityProfile
import com.whinechat.model.PassiveSignalItem
import com.whinechat.model.TagItem
import com.whinechat.model.TagSuggestion
import com.whinechat.model.VisibilityLevel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MeScreen(
    profile: IdentityProfile?,
    tags: List<TagItem>,
    freeTextQuery: String,
    freeTextSuggestions: List<TagSuggestion>,
    relatedSuggestions: List<TagSuggestion>,
    swipeDeck: List<TagSuggestion>,
    passiveSignals: List<PassiveSignalItem>,
    onFreeTextChange: (String) -> Unit,
    onAddTag: (String) -> Unit,
    onRejectSuggestion: (String) -> Unit,
    onCycleTagVisibility: (TagItem) -> Unit,
    onRemoveTag: (String) -> Unit,
    onUpdateLiveStatus: (String, VisibilityLevel) -> Unit,
    onUpdateLocation: (String, VisibilityLevel) -> Unit,
    onToggleSignal: (String, Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var statusDraft by remember(profile?.liveStatus?.text) { mutableStateOf(profile?.liveStatus?.text.orEmpty()) }
    var locationDraft by remember(profile?.location?.label) { mutableStateOf(profile?.location?.label.orEmpty()) }
    var customTag by remember { mutableStateOf("") }
    var showDataWeRead by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Lg),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = profile?.handle ?: stringResource(R.string.nav_me),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = "Local identity stored encrypted on this device",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Icon(ConstellationIcons.Settings, contentDescription = stringResource(R.string.me_settings))
            }
        }

        ConstellationCard {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                Text(
                    text = stringResource(R.string.me_live_status),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
                val currentVis = profile?.liveStatus?.visibility ?: VisibilityLevel.FRIENDS_ONLY
                VisibilityBadge(
                    level = currentVis,
                    onClick = {
                        val next = VisibilityLevel.entries[(currentVis.ordinal + 1) % VisibilityLevel.entries.size]
                        onUpdateLiveStatus(statusDraft, next)
                    },
                )
            }
            OutlinedTextField(
                value = statusDraft,
                onValueChange = { statusDraft = it },
                placeholder = { Text("Listening to vinyl, reading sci-fi…") },
                singleLine = true,
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = { onUpdateLiveStatus(statusDraft, profile?.liveStatus?.visibility ?: VisibilityLevel.FRIENDS_ONLY) },
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Text("Save status")
            }
        }

        ConstellationCard {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                Text(
                    text = stringResource(R.string.me_coarse_location),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
                val locVis = profile?.location?.visibility ?: VisibilityLevel.PRIVATE
                VisibilityBadge(
                    level = locVis,
                    onClick = {
                        val next = VisibilityLevel.entries[(locVis.ordinal + 1) % VisibilityLevel.entries.size]
                        onUpdateLocation(locationDraft, next)
                    },
                )
            }
            OutlinedTextField(
                value = locationDraft,
                onValueChange = { locationDraft = it },
                placeholder = { Text("City or region (no GPS needed)") },
                singleLine = true,
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = { onUpdateLocation(locationDraft, profile?.location?.visibility ?: VisibilityLevel.PRIVATE) },
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Text("Save area")
            }
        }

        SectionHeader(title = "Your interests (${tags.size})", subtitle = "Tap visibility to change who can see each tag.")
        if (tags.isEmpty()) {
            StatePlaceholder(
                icon = ConstellationIcons.Discover,
                title = "No interests yet",
                body = "Add a few words below to build your constellation offline.",
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                tags.forEach { tag ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TagPill(
                            label = "${tag.displayName} · ${tag.visibility.label}",
                            highlighted = tag.visibility == VisibilityLevel.PUBLIC,
                            onClick = { onCycleTagVisibility(tag) },
                        )
                        IconButton(onClick = { onRemoveTag(tag.id) }) {
                            Icon(ConstellationIcons.Close, contentDescription = "Remove ${tag.displayName}")
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = customTag,
                onValueChange = { customTag = it },
                placeholder = { Text("Add any tag in any language") },
                singleLine = true,
                shape = ConstellationShapes.Field,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    if (customTag.isNotBlank()) {
                        onAddTag(customTag)
                        customTag = ""
                    }
                },
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Text("Add")
            }
        }

        ConstellationCard {
            Text(stringResource(R.string.me_write_about), style = MaterialTheme.typography.titleMedium)
            Text(
                "Matched on this phone against a local dictionary. Nothing leaves your device.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = freeTextQuery,
                onValueChange = onFreeTextChange,
                placeholder = { Text(stringResource(R.string.me_write_about_hint)) },
                shape = ConstellationShapes.Field,
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
            )
            if (freeTextSuggestions.isNotEmpty()) {
                Text(stringResource(R.string.me_suggested_tags), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                    verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    freeTextSuggestions.forEach { s ->
                        TagPill(
                            label = s.displayName,
                            highlighted = true,
                            leadingIcon = ConstellationIcons.Add,
                            onClick = { onAddTag(s.displayName) },
                        )
                    }
                }
            }
        }

        swipeDeck.firstOrNull()?.let { card ->
            ConstellationCard {
                Text(stringResource(R.string.me_quick_picks), style = MaterialTheme.typography.titleMedium)
                Text("Do you like ${card.displayName}?", style = MaterialTheme.typography.headlineSmall)
                Text(
                    card.category.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    OutlinedButton(
                        onClick = { onRejectSuggestion(card.canonicalKey) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text("Not for me")
                    }
                    Button(
                        onClick = { onAddTag(card.displayName) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text("Add")
                    }
                }
            }
        }

        if (relatedSuggestions.isNotEmpty()) {
            SectionHeader(title = stringResource(R.string.me_related_tags))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                relatedSuggestions.forEach { s ->
                    TagPill(
                        label = s.displayName,
                        leadingIcon = ConstellationIcons.Add,
                        onClick = { onAddTag(s.displayName) },
                    )
                }
            }
        }

        ConstellationCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.me_data_we_read), style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Inspect every phone signal read without a prompt.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = { showDataWeRead = !showDataWeRead }) {
                    Text(if (showDataWeRead) "Hide" else "Review")
                }
            }
            if (showDataWeRead) {
                passiveSignals.forEach { sig ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${sig.title}: ${sig.detectedValue}", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                sig.explanation,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = sig.enabled, onCheckedChange = { onToggleSignal(sig.key, it) })
                    }
                }
            }
        }
    }
}
