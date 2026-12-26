package com.whinechat.designsystem

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val BricolageGrotesqueFamily = FontFamily(
    Font(resId = R.font.bricolage_grotesque_semibold, weight = FontWeight.Normal),
    Font(resId = R.font.bricolage_grotesque_semibold, weight = FontWeight.Medium),
    Font(resId = R.font.bricolage_grotesque_semibold, weight = FontWeight.SemiBold),
    Font(resId = R.font.bricolage_grotesque_bold, weight = FontWeight.Bold),
)

val SourceSans3Family = FontFamily(
    Font(resId = R.font.source_sans_3_regular, weight = FontWeight.Normal),
    Font(resId = R.font.source_sans_3_regular, weight = FontWeight.Medium),
    Font(resId = R.font.source_sans_3_semibold, weight = FontWeight.SemiBold),
    Font(resId = R.font.source_sans_3_semibold, weight = FontWeight.Bold),
    Font(resId = R.font.source_sans_3_italic, weight = FontWeight.Normal, style = FontStyle.Italic),
)

val ConstellationTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = BricolageGrotesqueFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = BricolageGrotesqueFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = BricolageGrotesqueFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 18.sp,
        lineHeight = 24.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = SourceSans3Family,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = SourceSans3Family,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = SourceSans3Family,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = SourceSans3Family,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = SourceSans3Family,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
)
