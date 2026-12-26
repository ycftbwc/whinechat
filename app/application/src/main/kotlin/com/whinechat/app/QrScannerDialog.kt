package com.whinechat.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.network.NativeCryptoBridge
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app CameraX + ZXing QR code scanner dialog used for contact cards,
 * group invites, and headless Linux node pairing codes.
 */
@Composable
fun QrScannerDialog(
    title: String = "Scan QR code",
    onDecoded: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasCamera by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val handled = remember { AtomicBoolean(false) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val collectedFrames = remember { LinkedHashMap<Int, String>() }
    var frameProgress by remember { mutableStateOf("") }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted -> hasCamera = granted }

    LaunchedEffect(Unit) {
        if (!hasCamera) launcher.launch(Manifest.permission.CAMERA)
    }

    DisposableEffect(Unit) {
        onDispose { executor.shutdown() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler { onDismiss() }
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ConstellationSpacing.Sm, vertical = ConstellationSpacing.Md),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(start = ConstellationSpacing.Sm),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(ConstellationIcons.Close, contentDescription = "Close scanner")
                    }
                }

                if (!hasCamera) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(ConstellationSpacing.Lg),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "Camera permission is needed to scan QR codes.",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Button(
                            onClick = { launcher.launch(Manifest.permission.CAMERA) },
                            modifier = Modifier
                                .padding(top = ConstellationSpacing.Md)
                                .heightIn(min = ConstellationSpacing.MinTouchTarget),
                        ) {
                            Text("Allow camera")
                        }
                    }
                } else {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                val previewView = PreviewView(ctx)
                                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                                cameraProviderFuture.addListener(
                                    {
                                        runCatching {
                                            val provider = cameraProviderFuture.get()
                                            val preview = Preview.Builder().build().also {
                                                it.surfaceProvider = previewView.surfaceProvider
                                            }
                                            val analysis = ImageAnalysis.Builder()
                                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                                .build()
                                            val reader = MultiFormatReader().apply {
                                                setHints(
                                                    mapOf(
                                                        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                                                    ),
                                                )
                                            }
                                            analysis.setAnalyzer(executor) { imageProxy ->
                                                val text = decodeQrFrame(imageProxy, reader)
                                                imageProxy.close()
                                                if (!text.isNullOrBlank() && !handled.get()) {
                                                    if (text.startsWith("WCQR:")) {
                                                        val parts = text.split(':', limit = 4)
                                                        val idx = parts.getOrNull(1)?.toIntOrNull()
                                                        val total = parts.getOrNull(2)?.toIntOrNull()
                                                        if (idx != null && total != null && total > 0) {
                                                            synchronized(collectedFrames) {
                                                                collectedFrames[idx] = text
                                                                val count = collectedFrames.size
                                                                previewView.post {
                                                                    frameProgress = "Animated QR: $count / $total frames"
                                                                }
                                                                if (count >= total) {
                                                                    val bytes = NativeCryptoBridge.reassembleQrFrames(
                                                                        collectedFrames.values.toList(),
                                                                    )
                                                                    if (bytes != null && handled.compareAndSet(false, true)) {
                                                                        val decoded = String(bytes, Charsets.UTF_8)
                                                                        previewView.post {
                                                                            onDecoded(decoded)
                                                                            onDismiss()
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    } else if (handled.compareAndSet(false, true)) {
                                                        previewView.post {
                                                            onDecoded(text)
                                                            onDismiss()
                                                        }
                                                    }
                                                }
                                            }
                                            provider.unbindAll()
                                            provider.bindToLifecycle(
                                                lifecycleOwner,
                                                CameraSelector.DEFAULT_BACK_CAMERA,
                                                preview,
                                                analysis,
                                            )
                                        }
                                    },
                                    ContextCompat.getMainExecutor(ctx),
                                )
                                previewView
                            },
                        )
                    }
                    Text(
                        text = if (frameProgress.isNotBlank()) frameProgress else "Point your camera at a WhineChat invite, group, animated bundle, or node pairing QR code.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (frameProgress.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(ConstellationSpacing.Lg),
                    )
                }
            }
        }
    }
}

private fun decodeQrFrame(image: ImageProxy, reader: MultiFormatReader): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val buffer = plane.buffer
    val data = ByteArray(buffer.remaining())
    buffer.get(data)
    return runCatching {
        val source = PlanarYUVLuminanceSource(
            data,
            plane.rowStride,
            image.height,
            0,
            0,
            image.width.coerceAtMost(plane.rowStride),
            image.height,
            false,
        )
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        reader.decodeWithState(bitmap).text
    }.also {
        reader.reset()
    }.getOrNull()
}
