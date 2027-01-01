/**
 * Collapsible multi-page thumbnail strip for the atlas viewport with async thumbnails and cross-page drag-and-drop.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.frostedGlass
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.utils.rgbaImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Bounded LRU cache for async downsampled page strip thumbnails (zero PNG encode/decode). */
internal object AtlasPageThumbnails {
	private data class Key(val projectId: String, val contentKey: String, val page: Int)
	private val cache = object : LinkedHashMap<Key, ImageBitmap>(16, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ImageBitmap>?) = size > 32
	}

	fun clear() = synchronized(cache) { cache.clear() }

	fun getOrMake(snapshot: TextureSnapshot, page: Int, targetPx: Int = 64): ImageBitmap? {
		val contentKey = snapshot.pageContentKey(page)
		val key = Key(snapshot.projectId, contentKey, page)
		synchronized(cache) { cache[key] }?.let { return it }
		val raster = runCatching { snapshot.pageThumbnail(page, targetPx) }.getOrNull() ?: return null
		val bitmap = rgbaImageBitmap(raster.width, raster.height, raster.rgba)
		return bitmap.also { synchronized(cache) { cache[key] = it } }
	}
}

/**
 * Collapsible multi-page thumbnail strip docked cleanly at the bottom-center of [AtlasPageView].
 * Renders async page thumbnails, accepts cross-page tile drag-and-drop onto any page card,
 * and provides per-page repack plus `+` / `-` page budget controls.
 */
@Composable
internal fun AtlasPageStrip(
	snapshot: TextureSnapshot,
	selectedPage: Int,
	selection: List<String>,
	busy: Boolean,
	externalReadOnly: Boolean,
	live: AtlasLiveState,
	vm: PSD2LiveViewModel,
	modifier: Modifier = Modifier,
) {
	val pages = snapshot.atlas.pages
	if (pages.isEmpty()) return
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val dragDropPage = live.dragDropPage.value
	val editable = !busy && !externalReadOnly

	DisposableEffect(live, pages.size) {
		onDispose { live.pageStripTargets.clear() }
	}

	Row(
		modifier = modifier
			.canvasChrome()
			.frostedGlass(RoundedCornerShape(6.dp), elevation = 2.dp, alpha = 0.88f)
			.horizontalScroll(rememberScrollState())
			.padding(horizontal = 6.dp, vertical = 4.dp),
		horizontalArrangement = Arrangement.spacedBy(5.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		for (info in pages) {
			val active = info.index == selectedPage
			val dropTarget = info.index == dragDropPage
			val occPct = Math.round(info.occupancy * 100f).coerceIn(0, 100)
			val shape = RoundedCornerShape(4.dp)
			val pageContentKey = snapshot.pageContentKey(info.index)
			val thumb by produceState<ImageBitmap?>(null, snapshot.projectId, pageContentKey, info.index) {
				value = withContext(Dispatchers.Default) { AtlasPageThumbnails.getOrMake(snapshot, info.index) }
			}
			Column(
				modifier = Modifier
					.width(74.dp)
					.clip(shape)
					.background(
						when {
							dropTarget -> colors.accent.copy(alpha = 0.28f)
							active -> colors.accent.copy(alpha = 0.16f)
							else -> colors.inputBackground.copy(alpha = 0.65f)
						},
					)
					.border(
						width = if (dropTarget || active) 1.dp else hairlineDp(),
						color = if (dropTarget || active) colors.accent else colors.border.copy(alpha = 0.6f),
						shape = shape,
					)
					.onGloballyPositioned { coords ->
						if (coords.isAttached) {
							live.pageStripTargets[info.index] = Rect(
								coords.positionInWindow(),
								Size(coords.size.width.toFloat(), coords.size.height.toFloat()),
							)
						}
					}
					.handCursor()
					.clickable { vm.setTexturePage(info.index) }
					.padding(horizontal = 4.dp, vertical = 3.dp),
				verticalArrangement = Arrangement.spacedBy(2.dp),
			) {
				Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
					Text(
						text = "P${info.index + 1}",
						style = typography.caption.copy(fontSize = 10.sp),
						color = if (active || dropTarget) colors.accent else colors.textPrimary,
						maxLines = 1,
					)
					Text(
						text = "$occPct%",
						style = typography.mono.copy(fontSize = 9.sp),
						color = colors.textMuted,
						maxLines = 1,
					)
				}
				Box(
					Modifier
						.fillMaxWidth()
						.height(32.dp)
						.clip(RoundedCornerShape(2.dp))
						.background(colors.windowBackground),
					contentAlignment = Alignment.Center,
				) {
					thumb?.let {
						Image(it, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
					}
				}
				Box(
					Modifier
						.fillMaxWidth()
						.height(2.5.dp)
						.clip(RoundedCornerShape(1.25.dp))
						.background(colors.border.copy(alpha = 0.45f)),
				) {
					Box(
						Modifier
							.fillMaxWidth(info.occupancy.coerceIn(0.02f, 1f))
							.height(2.5.dp)
							.background(if (active) colors.accent else colors.textMuted),
					)
				}
				Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
					Text(
						text = "${info.tileCount}",
						style = typography.mono.copy(fontSize = 9.sp),
						color = colors.textMuted,
						maxLines = 1,
					)
					Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
						if (info.tileCount > 0 && editable) {
							BarTooltip(tr("texture.pageStrip.repackPage", info.index + 1)) {
								Box(
									Modifier
										.size(14.dp)
										.clip(RoundedCornerShape(2.dp))
										.handCursor()
										.clickable { vm.repackAtlasPage(snapshot, info.index) },
									contentAlignment = Alignment.Center,
								) {
									IconRepackPage(colors.textMuted)
								}
							}
						}
						if (!active && selection.isNotEmpty() && editable) {
							BarTooltip(tr("texture.menu.moveToPage", info.index + 1)) {
								Text(
									text = "→",
									style = typography.caption.copy(fontSize = 10.sp),
									color = colors.accent,
									modifier = Modifier
										.handCursor()
										.clickable {
											if (vm.moveTextureTilesToPage(snapshot, selection, info.index)) {
												vm.setTexturePage(info.index)
											}
										},
								)
							}
						}
					}
				}
			}
		}

		if (!externalReadOnly) {
			Column(verticalArrangement = Arrangement.spacedBy(3.dp), horizontalAlignment = Alignment.CenterHorizontally) {
				BarTooltip(tr("texture.pageStrip.addPage")) {
					Box(
						Modifier
							.size(20.dp)
							.clip(RoundedCornerShape(3.dp))
							.background(colors.inputBackground.copy(alpha = 0.7f))
							.border(hairlineDp(), colors.border.copy(alpha = 0.6f), RoundedCornerShape(3.dp))
							.handCursor()
							.clickable(enabled = editable && snapshot.atlas.budget.maxPages < 64) { vm.addAtlasPage(snapshot) },
						contentAlignment = Alignment.Center,
					) {
						IconAdd(Modifier.size(10.dp), if (editable) colors.textPrimary else colors.textDisabled)
					}
				}
				BarTooltip(tr("texture.pageStrip.removePage")) {
					Box(
						Modifier
							.size(20.dp)
							.clip(RoundedCornerShape(3.dp))
							.background(colors.inputBackground.copy(alpha = 0.7f))
							.border(hairlineDp(), colors.border.copy(alpha = 0.6f), RoundedCornerShape(3.dp))
							.handCursor()
							.clickable(enabled = editable && pages.size > 1) { vm.removeAtlasPage(snapshot) },
						contentAlignment = Alignment.Center,
					) {
						Text(
							text = "−",
							style = typography.caption.copy(fontSize = 11.sp),
							color = if (editable && pages.size > 1) colors.textPrimary else colors.textDisabled,
						)
					}
				}
			}
		}
	}
}
