package com.whinechat.app

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.whinechat.network.NativeCryptoBridge
import kotlinx.coroutines.delay

/**
 * Renders a crisp high-contrast QR bitmap strictly on-device via ZXing Core
 * for offline contact cards, device linking, TOTP setup, and local APK sharing.
 */
@Composable
fun QrCodeImage(
    content: String,
    contentDescription: String,
    modifier: Modifier = Modifier,
    sizeDp: Dp = 180.dp,
) {
    val bitmap = remember(content) { generateQrBitmap(content, 384) }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = contentDescription,
            modifier = modifier.size(sizeDp),
        )
    }
}

/**
 * Cycles multi-frame `WCQR:i:N:hex` QR chunks every 450 ms so larger offline
 * contact or message bundles can cross air-gapped phones by camera alone.
 */
@Composable
fun AnimatedQrCode(
    payloadText: String,
    contentDescription: String,
    modifier: Modifier = Modifier,
    sizeDp: Dp = 196.dp,
    chunkBytes: Int = 96,
) {
    val frames = remember(payloadText, chunkBytes) {
        NativeCryptoBridge.splitQrFrames(payloadText.toByteArray(Charsets.UTF_8), chunkBytes)
    }
    var index by remember(frames) { mutableIntStateOf(0) }
    LaunchedEffect(frames) {
        if (frames.size > 1) {
            while (true) {
                delay(450L)
                index = (index + 1) % frames.size
            }
        }
    }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val frame = frames.getOrElse(index) { payloadText }
        QrCodeImage(content = frame, contentDescription = contentDescription, sizeDp = sizeDp)
        if (frames.size > 1) {
            Text(
                text = "Frame ${index + 1} / ${frames.size}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun generateQrBitmap(text: String, sizePx: Int): Bitmap? {
    if (text.isBlank()) return null
    return runCatching {
        val matrix = MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        bmp
    }.getOrNull()
}
