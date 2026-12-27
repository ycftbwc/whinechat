package com.whinechat.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationShapes
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.ConstellationTheme
import com.whinechat.designsystem.SectionHeader
import com.whinechat.designsystem.StatePlaceholder
import com.whinechat.designsystem.TagPill
import com.whinechat.designsystem.VisibilityBadge
import com.whinechat.model.IdentityProfile
import com.whinechat.model.PassiveSignalItem
import com.whinechat.model.TagItem
import com.whinechat.model.VisibilityLevel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MeScreen(
    profile: IdentityProfile?,
    tags: List<TagItem>,
    passiveSignals: List<PassiveSignalItem>,
    onAddTag: (String) -> Unit,
    onCycleTagVisibility: (TagItem) -> Unit,
    onRemoveTag: (String) -> Unit,
    onUpdateLiveStatus: (String, VisibilityLevel) -> Unit,
    onUpdateLocation: (String, VisibilityLevel) -> Unit,
    onToggleSignal: (String, Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onCycleAvatarSeed: () -> Unit = {},
    myInviteLink: String = "",
    relatedTags: List<String> = emptyList(),
    nowPlayingEnabled: Boolean = false,
    onToggleNowPlaying: (Boolean) -> Unit = {},
    nowPlayingTrack: String = "",
) {
    val context = LocalContext.current
    var statusDraft by remember(profile?.liveStatus?.text) { mutableStateOf(profile?.liveStatus?.text.orEmpty()) }
    var locationDraft by remember(profile?.location?.label) { mutableStateOf(profile?.location?.label.orEmpty()) }
    var customTag by remember { mutableStateOf("") }
    var showDataWeRead by remember { mutableStateOf(false) }
    var showInviteQr by remember { mutableStateOf(false) }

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
            Text(
                text = stringResource(R.string.nav_me),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
            ) {
                Icon(ConstellationIcons.Settings, contentDescription = stringResource(R.string.me_settings))
            }
        }

        // Profile identity & instant share card
        ConstellationCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                val ext = ConstellationTheme.extendedColors
                val avatarColors = listOf(
                    MaterialTheme.colorScheme.primaryContainer,
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.tertiaryContainer,
                    ext.highlight,
                    ext.success.copy(alpha = 0.25f),
                    MaterialTheme.colorScheme.surfaceVariant,
                )
                val avatarBg = avatarColors[(profile?.avatarSeed ?: 0) % avatarColors.size]
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(avatarBg)
                        .clickable { onCycleAvatarSeed() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = (profile?.displayName?.firstOrNull()?.uppercaseChar() ?: 'W').toString(),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile?.handle ?: "Traveler",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = "Tap badge to change color · no central account",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (myInviteLink.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("WhineChat invite", myInviteLink))
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(ConstellationIcons.Copy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy invite")
                    }
                    OutlinedButton(
                        onClick = { showInviteQr = !showInviteQr },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(ConstellationIcons.QrCode, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (showInviteQr) "Hide QR" else "Show QR")
                    }
                }
                if (showInviteQr) {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        QrCodeImage(content = myInviteLink, contentDescription = "My WhineChat invite QR code")
                    }
                }
            }
        }

        // Direct, uncluttered interests card (NO Write about yourself, NO Quick picks)
        ConstellationCard {
            SectionHeader(
                title = "Your interests (${tags.size})",
                subtitle = "Tap a pill to cycle who can see it.",
            )
            val addAction = {
                if (customTag.isNotBlank()) {
                    onAddTag(customTag)
                    customTag = ""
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
                    placeholder = { Text("Add an interest (any language)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { addAction() }),
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = addAction,
                    enabled = customTag.isNotBlank(),
                    modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text("Add")
                }
            }
            if (tags.isEmpty()) {
                StatePlaceholder(
                    icon = ConstellationIcons.Discover,
                    title = "No interests yet",
                    body = "Type a topic above to add it to your profile.",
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
                            IconButton(
                                onClick = { onRemoveTag(tag.id) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    ConstellationIcons.Close,
                                    contentDescription = "Remove ${tag.displayName}",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
            if (relatedTags.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.me_related_from_peers),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                    verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                ) {
                    relatedTags.forEach { suggested ->
                        TagPill(
                            label = suggested,
                            leadingIcon = ConstellationIcons.Add,
                            onClick = { onAddTag(suggested) },
                        )
                    }
                }
            }
        }

        // Combined status & coarse area card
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.me_now_playing_title), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.me_now_playing_subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = nowPlayingEnabled,
                    onCheckedChange = { enabled ->
                        onToggleNowPlaying(enabled)
                        if (enabled) {
                            val listeners = NotificationManagerCompat.getEnabledListenerPackages(context)
                            if (!listeners.contains(context.packageName)) {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        },
                                    )
                                }
                            }
                        }
                    },
                )
            }
            if (nowPlayingEnabled && nowPlayingTrack.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Detected: $nowPlayingTrack",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = { statusDraft = nowPlayingTrack }) {
                        Text("Use as status")
                    }
                }
            }

            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = ConstellationSpacing.Sm),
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
                val existingTagKeys = remember(tags) { tags.map { it.displayName.trim().lowercase() }.toSet() }
                Column(verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                    passiveSignals.forEach { sig ->
                        Column(verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (sig.enabled) "${sig.title}: ${sig.detectedValue}" else sig.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        text = if (sig.enabled) {
                                            sig.explanation
                                        } else {
                                            "Paused — turn on to read locally and suggest a tag"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(checked = sig.enabled, onCheckedChange = { onToggleSignal(sig.key, it) })
                            }
                            if (sig.enabled) {
                                sig.suggestedTag?.takeIf { it.isNotBlank() }?.let { suggested ->
                                    if (suggested.trim().lowercase() in existingTagKeys) {
                                        Text(
                                            text = "Already in your interests",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    } else {
                                        TagPill(
                                            label = "Add \"$suggested\"",
                                            leadingIcon = ConstellationIcons.Add,
                                            onClick = { onAddTag(suggested) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
