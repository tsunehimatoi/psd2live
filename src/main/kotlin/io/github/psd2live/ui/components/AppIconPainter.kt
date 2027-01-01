/**
 * Lazily decodes the bundled application PNG icon once and exposes it as a Compose [Painter].
 */
package io.github.psd2live.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image

private object AppIconPainterHolder {
    val painter: Painter by lazy {
        val stream = AppIconPainterHolder::class.java.classLoader.getResourceAsStream("icons/psd2live.png")
            ?: error("Missing bundled icon resource: icons/psd2live.png")
        val bytes = stream.use { it.readBytes() }
        BitmapPainter(Image.makeFromEncoded(bytes).toComposeImageBitmap())
    }
}

@Composable
fun rememberAppIconPainter(): Painter = remember { AppIconPainterHolder.painter }
