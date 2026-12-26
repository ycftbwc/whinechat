package com.whinechat.designsystem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.whinechat.model.DeliveryState
import com.whinechat.model.MeshMode
import com.whinechat.model.VisibilityLevel
import kotlin.math.roundToInt

@Composable
fun ConstellationLogo(
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
) {
    val shape = RoundedCornerShape(percent = 28)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF101826), Color(0xFF1E328A)),
                ),
            ),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val s = this.size.minDimension / 108f
            val bubble = Path().apply {
                moveTo(30f * s, 26f * s)
                lineTo(78f * s, 26f * s)
                cubicTo(84f * s, 26f * s, 88f * s, 30f * s, 88f * s, 36f * s)
                lineTo(88f * s, 64f * s)
                cubicTo(88f * s, 70f * s, 84f * s, 74f * s, 78f * s, 74f * s)
                lineTo(50f * s, 74f * s)
                lineTo(35f * s, 85f * s)
                lineTo(37f * s, 74f * s)
                lineTo(30f * s, 74f * s)
                cubicTo(24f * s, 74f * s, 20f * s, 70f * s, 20f * s, 64f * s)
                lineTo(20f * s, 36f * s)
                cubicTo(20f * s, 30f * s, 24f * s, 26f * s, 30f * s, 26f * s)
                close()
            }
            drawPath(
                path = bubble,
                color = Color(0x332F4BD8),
            )
            drawPath(
                path = bubble,
                color = Color.White,
                style = Stroke(width = 5.4f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            val p1 = Offset(39f * s, 56f * s)
            val p2 = Offset(54f * s, 42f * s)
            val p3 = Offset(70f * s, 57f * s)
            drawLine(color = Color(0xFFE8EDF5), start = p1, end = p2, strokeWidth = 3.6f * s, cap = StrokeCap.Round)
            drawLine(color = Color(0xFFE8EDF5), start = p2, end = p3, strokeWidth = 3.6f * s, cap = StrokeCap.Round)
            drawLine(color = Color(0xFFE8EDF5), start = p1, end = p3, strokeWidth = 3.6f * s, cap = StrokeCap.Round)
            drawCircle(color = Color.White, radius = 5.5f * s, center = p1)
            drawCircle(color = Color.White, radius = 5.5f * s, center = p3)
            drawCircle(color = Color(0xFFFFC247), radius = 6.8f * s, center = p2)
        }
    }
}

@Composable
fun ConstellationCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    border: BorderStroke? = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = ConstellationShapes.Card,
        color = containerColor,
        contentColor = contentColor,
        border = border,
    ) {
        Column(
            modifier = Modifier.padding(ConstellationSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            content = content,
        )
    }
}

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun TagPill(
    label: String,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    leadingIcon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
) {
    val extended = ConstellationTheme.extendedColors
    val bg = if (highlighted) extended.highlight else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (highlighted) extended.onHighlight else MaterialTheme.colorScheme.onSurface
    val border = if (highlighted) {
        BorderStroke(1.dp, extended.onHighlight.copy(alpha = 0.25f))
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    }
    Surface(
        modifier = modifier
            .heightIn(min = if (onClick != null) ConstellationSpacing.MinTouchTarget else 32.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = ConstellationShapes.Pill,
        color = bg,
        contentColor = fg,
        border = border,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = ConstellationSpacing.Md, vertical = ConstellationSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = fg,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun VisibilityBadge(
    level: VisibilityLevel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val icon = when (level) {
        VisibilityLevel.PUBLIC -> ConstellationIcons.Network
        VisibilityLevel.NEARBY_ONLY -> ConstellationIcons.Location
        VisibilityLevel.FRIENDS_ONLY -> ConstellationIcons.Group
        VisibilityLevel.PRIVATE -> ConstellationIcons.Lock
    }
    Surface(
        modifier = modifier
            .heightIn(min = ConstellationSpacing.MinTouchTarget)
            .clickable(onClick = onClick)
            .semantics { contentDescription = "Visibility: ${level.label}. Tap to change." },
        shape = ConstellationShapes.Pill,
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = ConstellationSpacing.Md, vertical = ConstellationSpacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(
                text = level.label,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun DeliveryStatusRow(
    state: DeliveryState,
    modifier: Modifier = Modifier,
    showExpandedByDefault: Boolean = false,
) {
    var expanded by remember { mutableStateOf(showExpandedByDefault) }
    val icon = when (state) {
        DeliveryState.QUEUED -> ConstellationIcons.Clock
        DeliveryState.HANDED_TO_NETWORK -> ConstellationIcons.Network
        DeliveryState.STORED_IN_MAILBOX -> ConstellationIcons.Mailbox
        DeliveryState.DELIVERED -> ConstellationIcons.Check
        DeliveryState.READ -> ConstellationIcons.DoubleCheck
        DeliveryState.FAILED -> ConstellationIcons.Warning
    }
    val tint = if (state == DeliveryState.FAILED) {
        MaterialTheme.colorScheme.error
    } else if (state == DeliveryState.DELIVERED || state == DeliveryState.READ) {
        ConstellationTheme.extendedColors.success
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = modifier
            .heightIn(min = ConstellationSpacing.MinTouchTarget)
            .clickable { expanded = !expanded }
            .padding(vertical = ConstellationSpacing.Xs),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
        ) {
            Icon(icon, contentDescription = state.label, modifier = Modifier.size(16.dp), tint = tint)
            Text(
                text = state.label,
                style = MaterialTheme.typography.labelSmall,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Text(
                text = state.detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = ConstellationSpacing.Xs),
            )
        }
    }
}

@Composable
fun StatePlaceholder(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    isLoading: Boolean = false,
    isError: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val accent = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    ConstellationCard(
        modifier = modifier,
        containerColor = if (isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        contentColor = if (isError) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = ConstellationSpacing.Md),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    color = accent,
                    strokeWidth = 3.dp,
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = accent,
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (actionLabel != null && onAction != null) {
                Spacer(modifier = Modifier.height(ConstellationSpacing.Xs))
                Button(
                    onClick = onAction,
                    modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
fun MeshModeSlider(
    selected: MeshMode,
    onSelected: (MeshMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val modes = MeshMode.entries
    val currentIndex = modes.indexOf(selected).toFloat()
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = selected.label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = selected.batteryEstimate,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = currentIndex,
            onValueChange = { raw ->
                val idx = raw.roundToInt().coerceIn(0, modes.lastIndex)
                onSelected(modes[idx])
            },
            valueRange = 0f..modes.lastIndex.toFloat(),
            steps = modes.size - 2,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Mesh presence level: ${selected.label}" },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ConstellationSpacing.Xs),
        ) {
            modes.forEachIndexed { idx, mode ->
                val align = when (idx) {
                    0 -> androidx.compose.ui.text.style.TextAlign.Start
                    modes.lastIndex -> androidx.compose.ui.text.style.TextAlign.End
                    else -> androidx.compose.ui.text.style.TextAlign.Center
                }
                Text(
                    text = mode.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (mode == selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = align,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
fun MetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Xs),
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SettingsNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ConstellationSpacing.MinTouchTarget)
            .clickable(onClick = onClick),
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(vertical = ConstellationSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(ConstellationSpacing.Md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = ConstellationIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
