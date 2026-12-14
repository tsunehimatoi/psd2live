package io.github.psd2live.ui.components

import io.github.psd2live.ui.utils.toImageBitmapFast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

private sealed interface LightboxDecode {
	data object Loading : LightboxDecode
	data object Failed : LightboxDecode
	class Ready(
		val image: BufferedImage,
		val bitmap: androidx.compose.ui.graphics.ImageBitmap,
	) : LightboxDecode
}

@Composable
fun ImageLightboxDialog(
	imageBytes: ByteArray,
	title: String? = null,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	val decoded by androidx.compose.runtime.produceState<LightboxDecode>(LightboxDecode.Loading, imageBytes) {
		value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
			runCatching {
				val img = ImageIO.read(ByteArrayInputStream(imageBytes)) ?: return@runCatching LightboxDecode.Failed
				LightboxDecode.Ready(img, img.toImageBitmapFast())
			}.getOrDefault(LightboxDecode.Failed)
		}
	}
	val ready = decoded as? LightboxDecode.Ready
	val bufferedImage = ready?.image
	val bitmap = ready?.bitmap

	fun copyImageToClipboard() {
		if (bufferedImage == null) return
		val transferable = object : Transferable {
			override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)
			override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor
			override fun getTransferData(flavor: DataFlavor): Any {
				if (flavor != DataFlavor.imageFlavor) throw UnsupportedFlavorException(flavor)
				return bufferedImage
			}
		}
		Toolkit.getDefaultToolkit().systemClipboard.setContents(transferable, null)
	}

	ModalDialogFrame(
		title = title ?: tr("lightbox.title"),
		subtitle = bufferedImage?.let { "${it.width} × ${it.height} px · ${(imageBytes.size / 1024).coerceAtLeast(1)} KB" },
		onDismiss = onDismiss,
		fit = { maxWidth, maxHeight -> DpSize(minOf(800.dp, maxWidth), minOf(680.dp, maxHeight)) },
		scrollable = false,
		onConfirm = onDismiss,
		footerStart = {
			CompactButton(text = tr("lightbox.copy"), onClick = ::copyImageToClipboard, enabled = bufferedImage != null)
		},
		footer = {
			CompactButton(text = tr("dialog.ok"), onClick = onDismiss, isPrimary = true)
		},
	) {
		// Image Container with Checkerboard Background
		Box(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.background(colors.inputBackground, RoundedCornerShape(4.dp))
				.border(BorderStroke(1.dp, colors.divider), RoundedCornerShape(4.dp)),
			contentAlignment = Alignment.Center,
		) {
			CheckerboardBackground(modifier = Modifier.fillMaxSize())

			if (bitmap != null) {
				Image(
					bitmap = bitmap,
					contentDescription = title ?: tr("lightbox.title"),
					modifier = Modifier
						.fillMaxSize()
						.padding(8.dp),
					alignment = Alignment.Center,
				)
			} else if (decoded is LightboxDecode.Failed) {
				Text(
					text = tr("lightbox.decodeFailed"),
					style = typography.body.copy(fontSize = 12.sp),
					color = colors.error,
				)
			} else {
				Text(
					text = tr("lightbox.decoding"),
					style = typography.body.copy(fontSize = 12.sp),
					color = colors.textMuted,
				)
			}
		}
	}
}

@Composable
fun CheckerboardBackground(
	modifier: Modifier = Modifier,
	squareSizePx: Float = 16f,
	lightColor: Color = LocalToolColors.current.checkerLight,
	darkColor: Color = LocalToolColors.current.checkerDark,
) {
	Canvas(modifier = modifier) {
		val cols = (size.width / squareSizePx).toInt() + 1
		val rows = (size.height / squareSizePx).toInt() + 1
		for (r in 0 until rows) {
			for (c in 0 until cols) {
				val isLight = (r + c) % 2 == 0
				drawRect(
					color = if (isLight) lightColor else darkColor,
					topLeft = Offset(c * squareSizePx, r * squareSizePx),
					size = Size(squareSizePx, squareSizePx),
				)
			}
		}
	}
}
