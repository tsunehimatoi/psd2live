package io.github.psd2live.ui.views.texture

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactMenuDivider
import io.github.psd2live.ui.components.CompactMenuItem
import io.github.psd2live.ui.components.CompactMenuSection
import io.github.psd2live.ui.components.IconLock
import io.github.psd2live.ui.components.TreeContextMenu
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TextureDensity
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.shownAs
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.utils.NativeFilePicker

/**
 * Immediate-Mode right-click menu for the Texture Workspace: every action commits directly to the
 * single authoritative history without any secondary blocking session wall.
 */
@Composable
internal fun AtlasContextMenu(
	menu: AtlasMenu?,
	onDismiss: () -> Unit,
	state: PSD2LiveState,
	vm: PSD2LiveViewModel,
	snapshot: TextureSnapshot,
	selection: List<String>,
	busy: Boolean,
	onFrame: () -> Unit,
	onReset: () -> Unit,
) {
	val colors = LocalToolColors.current
	val frameKey = state.keymap.labelFor(ShortcutAction.FRAME_VIEW)
	val resetKey = state.keymap.labelFor(ShortcutAction.RESET_CAMERA)
	val texture = state.textureWorkspace
	TreeContextMenu(menu != null, onDismiss, clickOffset = menu?.at ?: Offset.Zero) {
		fun run(action: () -> Unit) {
			onDismiss()
			action()
		}
		if (menu?.layerId != null && selection.isNotEmpty()) {
			val layers = selection.mapNotNull(snapshot::layer)
			val single = layers.singleOrNull()
			val shownTile = single?.tile?.shownAs(texture.shown)
			CompactMenuSection(
				when {
					single == null -> tr("texture.inspector.multiple", layers.size)
					shownTile != null -> "${single.name} · ${shownTile.width} × ${shownTile.height}"
					else -> single.name
				},
			)
			val densities = layers.map { vm.shownTextureDensity(snapshot, it.layerId) }
			CompactMenuItem(tr("texture.menu.density2x"), onClick = { run { vm.scaleTextureDensity(snapshot, selection, 2f) } },
				enabled = !busy && densities.any { it < TextureDensity.MAX })
			CompactMenuItem(tr("texture.menu.densityHalf"), onClick = { run { vm.scaleTextureDensity(snapshot, selection, 0.5f) } },
				enabled = !busy && densities.any { it > TextureDensity.MIN })
			CompactMenuItem(tr("texture.inspector.resetDensity"), onClick = { run { vm.setTextureDensity(snapshot, selection, null) } },
				enabled = !busy && densities.any { it != 1f })
			val turns = layers.mapNotNull { it.tile?.shownAs(texture.shown)?.rotation }
			CompactMenuItem(tr("texture.menu.rotate90"), onClick = { run { vm.turnTextureTiles(snapshot, selection) { it + 90f } } },
				enabled = !busy && turns.isNotEmpty())
			if (turns.any { it != 0f }) {
				CompactMenuItem(tr("texture.menu.resetRotation"), onClick = { run { vm.turnTextureTiles(snapshot, selection) { 0f } } }, enabled = !busy)
			}
			if (snapshot.atlas.pages.size > 1) {
				val onPages = layers.mapNotNull { it.tile?.shownAs(texture.shown)?.page }
				for (info in snapshot.atlas.pages) {
					if (onPages.isEmpty() || onPages.all { it == info.index }) continue
					CompactMenuItem(tr("texture.menu.moveToPage", info.index + 1), onClick = {
						run {
							if (vm.moveTextureTilesToPage(snapshot, selection, info.index)) vm.setTexturePage(info.index)
						}
					}, enabled = !busy)
				}
			}
			val locked = layers.count { it.override.locked }
			val allLocked = locked == layers.size
			CompactMenuItem(
				lockLabel(locked, layers.size),
				onClick = { run { vm.setTextureLock(snapshot, selection, !allLocked) } },
				enabled = !busy,
				active = allLocked,
				icon = { IconLock(locked = locked > 0, tint = if (locked > 0) colors.accent else colors.textMuted) },
			)
			CompactMenuDivider()
			CompactMenuItem(tr("texture.menu.arrangeSelection"), onClick = { run { vm.arrangeAtlas(snapshot, selection, onlySelection = true) } },
				enabled = !busy)
			if (single != null) {
				CompactMenuItem(tr("texture.inspector.replace"), onClick = {
					run {
						NativeFilePicker.chooseTransparentImages().firstOrNull()?.let { vm.replaceLayerImage(snapshot, single.layerId, it) }
					}
				}, enabled = !busy)
			}
			CompactMenuItem(
				text = tr("enhance.menu.selectedLayers", selection.size),
				onClick = { run { vm.openTextureEnhance(io.github.psd2live.application.assetbridge.EnhanceScope.Layers(selection.toSet())) } },
				enabled = !busy,
			)
			CompactMenuItem(tr("texture.menu.frame"), onClick = { run(onFrame) }, trailingText = frameKey)
		} else {
			val page = texture.selectedPage.coerceIn(0, snapshot.atlas.pages.lastIndex)
			CompactMenuSection(tr("texture.menu.page"))
			CompactMenuItem(tr("texture.menu.arrangeAll"), onClick = { run { vm.arrangeAtlas(snapshot, onlySelection = false) } },
				enabled = !busy)
			CompactMenuItem(tr("texture.menu.savePage"), onClick = {
				run {
					NativeFilePicker.chooseSavePngFile(title = tr("texture.menu.savePage"), defaultName = "atlas_page${page + 1}.png")
						?.let { vm.saveAtlasPage(snapshot, page, java.io.File(it)) }
				}
			})
			CompactMenuDivider()
			CompactMenuItem(tr("texture.menu.selectAll"), onClick = { run { vm.selectLayers(snapshot.tiles(page).map { it.layerId }) } },
				trailingText = state.keymap.labelFor(ShortcutAction.SELECT_ALL))
			CompactMenuItem(tr("texture.menu.fitPage"), onClick = { run(onReset) }, trailingText = resetKey)
		}
	}
}
