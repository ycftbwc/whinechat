package com.whinechat.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Single rounded-stroke icon family matching Material Symbols Rounded geometry.
 * Kept lightweight in-module to avoid deprecated material-icons-extended APK bloat.
 */
object ConstellationIcons {
    private fun roundedIcon(
        name: String,
        build: PathBuilder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).path(
        fill = null,
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathBuilder = build,
    ).build()

    val Discover: ImageVector by lazy {
        roundedIcon("Discover") {
            moveTo(6f, 7f)
            lineTo(12f, 5f)
            lineTo(18f, 10f)
            lineTo(11f, 18f)
            lineTo(6f, 7f)
            moveTo(12f, 5f)
            lineTo(11f, 18f)
        }
    }

    val Chats: ImageVector by lazy {
        roundedIcon("Chats") {
            moveTo(5f, 6f)
            lineTo(19f, 6f)
            curveTo(20f, 6f, 20f, 6f, 20f, 7f)
            lineTo(20f, 15f)
            curveTo(20f, 16f, 20f, 16f, 19f, 16f)
            lineTo(9f, 16f)
            lineTo(5f, 19f)
            close()
        }
    }

    val Me: ImageVector by lazy {
        roundedIcon("Me") {
            moveTo(12f, 11f)
            curveTo(14.2f, 11f, 16f, 9.2f, 16f, 7f)
            curveTo(16f, 4.8f, 14.2f, 3f, 12f, 3f)
            curveTo(9.8f, 3f, 8f, 4.8f, 8f, 7f)
            curveTo(8f, 9.2f, 9.8f, 11f, 12f, 11f)
            moveTo(4f, 20f)
            curveTo(4f, 15.8f, 7.6f, 14f, 12f, 14f)
            curveTo(16.4f, 14f, 20f, 15.8f, 20f, 20f)
        }
    }

    val Network: ImageVector by lazy {
        roundedIcon("Network") {
            moveTo(12f, 13f)
            lineTo(12f, 19f)
            moveTo(8.5f, 10.5f)
            curveTo(10.5f, 8.5f, 13.5f, 8.5f, 15.5f, 10.5f)
            moveTo(5f, 7.5f)
            curveTo(9f, 3.8f, 15f, 3.8f, 19f, 7.5f)
            moveTo(10f, 19f)
            lineTo(14f, 19f)
        }
    }

    val Settings: ImageVector by lazy {
        roundedIcon("Settings") {
            moveTo(12f, 8f)
            curveTo(14.2f, 8f, 16f, 9.8f, 16f, 12f)
            curveTo(16f, 14.2f, 14.2f, 16f, 12f, 16f)
            curveTo(9.8f, 16f, 8f, 14.2f, 8f, 12f)
            curveTo(8f, 9.8f, 9.8f, 8f, 12f, 8f)
            moveTo(12f, 3f)
            lineTo(12f, 5f)
            moveTo(12f, 19f)
            lineTo(12f, 21f)
            moveTo(3f, 12f)
            lineTo(5f, 12f)
            moveTo(19f, 12f)
            lineTo(21f, 12f)
            moveTo(5.6f, 5.6f)
            lineTo(7f, 7f)
            moveTo(17f, 17f)
            lineTo(18.4f, 18.4f)
            moveTo(18.4f, 5.6f)
            lineTo(17f, 7f)
            moveTo(7f, 17f)
            lineTo(5.6f, 18.4f)
        }
    }

    val Search: ImageVector by lazy {
        roundedIcon("Search") {
            moveTo(11f, 5f)
            curveTo(14.3f, 5f, 17f, 7.7f, 17f, 11f)
            curveTo(17f, 14.3f, 14.3f, 17f, 11f, 17f)
            curveTo(7.7f, 17f, 5f, 14.3f, 5f, 11f)
            curveTo(5f, 7.7f, 7.7f, 5f, 11f, 5f)
            moveTo(15.5f, 15.5f)
            lineTo(20f, 20f)
        }
    }

    val Add: ImageVector by lazy {
        roundedIcon("Add") {
            moveTo(12f, 5f)
            lineTo(12f, 19f)
            moveTo(5f, 12f)
            lineTo(19f, 12f)
        }
    }

    val Check: ImageVector by lazy {
        roundedIcon("Check") {
            moveTo(5f, 12.5f)
            lineTo(9.5f, 17f)
            lineTo(19f, 7.5f)
        }
    }

    val DoubleCheck: ImageVector by lazy {
        roundedIcon("DoubleCheck") {
            moveTo(3f, 12.5f)
            lineTo(7f, 16.5f)
            lineTo(15f, 8.5f)
            moveTo(9f, 14.5f)
            lineTo(11.5f, 16.5f)
            lineTo(20f, 8f)
        }
    }

    val Close: ImageVector by lazy {
        roundedIcon("Close") {
            moveTo(6f, 6f)
            lineTo(18f, 18f)
            moveTo(18f, 6f)
            lineTo(6f, 18f)
        }
    }

    val Back: ImageVector by lazy {
        roundedIcon("Back") {
            moveTo(19f, 12f)
            lineTo(5f, 12f)
            moveTo(11f, 6f)
            lineTo(5f, 12f)
            lineTo(11f, 18f)
        }
    }

    val Send: ImageVector by lazy {
        roundedIcon("Send") {
            moveTo(4f, 12f)
            lineTo(20f, 5f)
            lineTo(14f, 19f)
            lineTo(11f, 13f)
            close()
        }
    }

    val Clock: ImageVector by lazy {
        roundedIcon("Clock") {
            moveTo(12f, 4f)
            curveTo(16.4f, 4f, 20f, 7.6f, 20f, 12f)
            curveTo(20f, 16.4f, 16.4f, 20f, 12f, 20f)
            curveTo(7.6f, 20f, 4f, 16.4f, 4f, 12f)
            curveTo(4f, 7.6f, 7.6f, 4f, 12f, 4f)
            moveTo(12f, 7f)
            lineTo(12f, 12f)
            lineTo(15.5f, 14f)
        }
    }

    val Mailbox: ImageVector by lazy {
        roundedIcon("Mailbox") {
            moveTo(4f, 9f)
            lineTo(20f, 9f)
            lineTo(20f, 18f)
            lineTo(4f, 18f)
            close()
            moveTo(4f, 9f)
            lineTo(12f, 13.5f)
            lineTo(20f, 9f)
        }
    }

    val Shield: ImageVector by lazy {
        roundedIcon("Shield") {
            moveTo(12f, 3f)
            lineTo(19f, 6f)
            lineTo(19f, 11.5f)
            curveTo(19f, 16f, 15.8f, 19.2f, 12f, 21f)
            curveTo(8.2f, 19.2f, 5f, 16f, 5f, 11.5f)
            lineTo(5f, 6f)
            close()
        }
    }

    val Lock: ImageVector by lazy {
        roundedIcon("Lock") {
            moveTo(6f, 11f)
            lineTo(18f, 11f)
            lineTo(18f, 19f)
            lineTo(6f, 19f)
            close()
            moveTo(8.5f, 11f)
            lineTo(8.5f, 8f)
            curveTo(8.5f, 5.8f, 10.1f, 4.5f, 12f, 4.5f)
            curveTo(13.9f, 4.5f, 15.5f, 5.8f, 15.5f, 8f)
            lineTo(15.5f, 11f)
        }
    }

    val ListView: ImageVector by lazy {
        roundedIcon("ListView") {
            moveTo(5f, 7f)
            lineTo(19f, 7f)
            moveTo(5f, 12f)
            lineTo(19f, 12f)
            moveTo(5f, 17f)
            lineTo(19f, 17f)
        }
    }

    val GraphView: ImageVector by lazy {
        roundedIcon("GraphView") {
            moveTo(5f, 6f)
            lineTo(12f, 12f)
            lineTo(19f, 7f)
            moveTo(12f, 12f)
            lineTo(12f, 19f)
            moveTo(5f, 6f)
            lineTo(6.5f, 6f)
            moveTo(19f, 7f)
            lineTo(19.5f, 7f)
            moveTo(12f, 19f)
            lineTo(12.5f, 19f)
        }
    }

    val Group: ImageVector by lazy {
        roundedIcon("Group") {
            moveTo(9f, 11f)
            curveTo(10.8f, 11f, 12f, 9.6f, 12f, 7.8f)
            curveTo(12f, 6f, 10.8f, 4.8f, 9f, 4.8f)
            curveTo(7.2f, 4.8f, 6f, 6f, 6f, 7.8f)
            curveTo(6f, 9.6f, 7.2f, 11f, 9f, 11f)
            moveTo(3.5f, 19f)
            curveTo(3.5f, 15.8f, 6f, 14f, 9f, 14f)
            curveTo(12f, 14f, 14.5f, 15.8f, 14.5f, 19f)
            moveTo(16f, 6f)
            curveTo(17.5f, 6f, 18.5f, 7f, 18.5f, 8.5f)
            curveTo(18.5f, 10f, 17.5f, 11f, 16f, 11f)
            moveTo(17f, 14.5f)
            curveTo(19f, 15f, 20.5f, 16.5f, 20.5f, 19f)
        }
    }

    val QrCode: ImageVector by lazy {
        roundedIcon("QrCode") {
            moveTo(4f, 4f)
            lineTo(10f, 4f)
            lineTo(10f, 10f)
            lineTo(4f, 10f)
            close()
            moveTo(14f, 4f)
            lineTo(20f, 4f)
            lineTo(20f, 10f)
            lineTo(14f, 10f)
            close()
            moveTo(4f, 14f)
            lineTo(10f, 14f)
            lineTo(10f, 20f)
            lineTo(4f, 20f)
            close()
            moveTo(14f, 14f)
            lineTo(17f, 14f)
            lineTo(17f, 17f)
            moveTo(20f, 17f)
            lineTo(20f, 20f)
            lineTo(14f, 20f)
        }
    }

    val Share: ImageVector by lazy {
        roundedIcon("Share") {
            moveTo(16f, 6f)
            lineTo(8f, 12f)
            lineTo(16f, 18f)
            moveTo(17f, 5f)
            lineTo(18f, 6f)
            moveTo(17f, 17f)
            lineTo(18f, 18f)
            moveTo(6f, 12f)
            lineTo(7f, 12f)
        }
    }

    val Warning: ImageVector by lazy {
        roundedIcon("Warning") {
            moveTo(12f, 4f)
            lineTo(20f, 19f)
            lineTo(4f, 19f)
            close()
            moveTo(12f, 10f)
            lineTo(12f, 14f)
            moveTo(12f, 16.5f)
            lineTo(12f, 16.8f)
        }
    }

    val ChevronDown: ImageVector by lazy {
        roundedIcon("ChevronDown") {
            moveTo(6f, 9f)
            lineTo(12f, 15f)
            lineTo(18f, 9f)
        }
    }

    val ChevronRight: ImageVector by lazy {
        roundedIcon("ChevronRight") {
            moveTo(9f, 6f)
            lineTo(15f, 12f)
            lineTo(9f, 18f)
        }
    }

    val Location: ImageVector by lazy {
        roundedIcon("Location") {
            moveTo(12f, 20f)
            curveTo(12f, 20f, 18f, 14.5f, 18f, 10f)
            curveTo(18f, 6.7f, 15.3f, 4f, 12f, 4f)
            curveTo(8.7f, 4f, 6f, 6.7f, 6f, 10f)
            curveTo(6f, 14.5f, 12f, 20f, 12f, 20f)
            moveTo(12f, 10f)
            lineTo(12.1f, 10f)
        }
    }

    val Refresh: ImageVector by lazy {
        roundedIcon("Refresh") {
            moveTo(19f, 12f)
            curveTo(19f, 15.9f, 15.9f, 19f, 12f, 19f)
            curveTo(8.1f, 19f, 5f, 15.9f, 5f, 12f)
            curveTo(5f, 8.1f, 8.1f, 5f, 12f, 5f)
            curveTo(14.6f, 5f, 16.8f, 6.3f, 18f, 8.4f)
            moveTo(18f, 4.5f)
            lineTo(18f, 8.5f)
            lineTo(14f, 8.5f)
        }
    }
}
