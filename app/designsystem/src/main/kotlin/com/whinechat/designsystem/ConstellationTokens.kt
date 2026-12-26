package com.whinechat.designsystem

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

object ConstellationSpacing {
    val Xs = 4.dp
    val Sm = 8.dp
    val Md = 12.dp
    val Lg = 16.dp
    val Xl = 24.dp
    val Xxl = 32.dp
    val ScreenMargin = 16.dp
    val MinTouchTarget = 48.dp
}

object ConstellationShapes {
    val Field = RoundedCornerShape(8.dp)
    val Card = RoundedCornerShape(16.dp)
    val Sheet = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    val Pill = RoundedCornerShape(percent = 50)
}

object ConstellationMotion {
    const val ShortDurationMs = 180
    const val MediumDurationMs = 260
}
