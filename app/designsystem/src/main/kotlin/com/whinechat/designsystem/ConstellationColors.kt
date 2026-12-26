package com.whinechat.designsystem

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

@Immutable
data class ConstellationExtendedColors(
    val highlight: Color,
    val onHighlight: Color,
    val graphNodeMe: Color,
    val graphNodeTag: Color,
    val graphNodePeer: Color,
    val graphEdgeMuted: Color,
    val graphEdgeShared: Color,
    val success: Color,
    val onSuccess: Color,
)

object ConstellationPalette {
    val LightBackground = Color(0xFFF4F6FA)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceVariant = Color(0xFFE8ECF4)
    val LightText = Color(0xFF16202E)
    val LightSecondaryText = Color(0xFF526075)
    val LightPrimary = Color(0xFF2F4BD8)
    val LightOnPrimary = Color(0xFFFFFFFF)
    val LightPrimaryContainer = Color(0xFFDCE2FF)
    val LightOnPrimaryContainer = Color(0xFF13205C)
    val LightHighlight = Color(0xFFF2A900)
    val LightOnHighlight = Color(0xFF16202E)
    val LightError = Color(0xFFB3261E)
    val LightOnError = Color(0xFFFFFFFF)
    val LightErrorContainer = Color(0xFFF9DEDC)
    val LightOnErrorContainer = Color(0xFF410E0B)
    val LightOutline = Color(0xFFCBD3E1)
    val LightSuccess = Color(0xFF1F6F43)
    val LightOnSuccess = Color(0xFFFFFFFF)

    val DarkBackground = Color(0xFF101826)
    val DarkSurface = Color(0xFF1A2435)
    val DarkSurfaceVariant = Color(0xFF243146)
    val DarkText = Color(0xFFE8EDF5)
    val DarkSecondaryText = Color(0xFFA6B2C6)
    val DarkPrimary = Color(0xFF9AACFF)
    val DarkOnPrimary = Color(0xFF101826)
    val DarkPrimaryContainer = Color(0xFF23326D)
    val DarkOnPrimaryContainer = Color(0xFFE3E8FF)
    val DarkHighlight = Color(0xFFFFC247)
    val DarkOnHighlight = Color(0xFF101826)
    val DarkError = Color(0xFFFFB4AB)
    val DarkOnError = Color(0xFF3B0A07)
    val DarkErrorContainer = Color(0xFF691815)
    val DarkOnErrorContainer = Color(0xFFFFDAD6)
    val DarkOutline = Color(0xFF34435C)
    val DarkSuccess = Color(0xFF6DD59B)
    val DarkOnSuccess = Color(0xFF0A2C19)
}

val LightExtendedColors = ConstellationExtendedColors(
    highlight = ConstellationPalette.LightHighlight,
    onHighlight = ConstellationPalette.LightOnHighlight,
    graphNodeMe = ConstellationPalette.LightPrimary,
    graphNodeTag = ConstellationPalette.LightHighlight,
    graphNodePeer = Color(0xFF3B516E),
    graphEdgeMuted = Color(0xFFC2CCDC),
    graphEdgeShared = ConstellationPalette.LightHighlight,
    success = ConstellationPalette.LightSuccess,
    onSuccess = ConstellationPalette.LightOnSuccess,
)

val DarkExtendedColors = ConstellationExtendedColors(
    highlight = ConstellationPalette.DarkHighlight,
    onHighlight = ConstellationPalette.DarkOnHighlight,
    graphNodeMe = ConstellationPalette.DarkPrimary,
    graphNodeTag = ConstellationPalette.DarkHighlight,
    graphNodePeer = Color(0xFFB9C6DA),
    graphEdgeMuted = Color(0xFF3A4961),
    graphEdgeShared = ConstellationPalette.DarkHighlight,
    success = ConstellationPalette.DarkSuccess,
    onSuccess = ConstellationPalette.DarkOnSuccess,
)
