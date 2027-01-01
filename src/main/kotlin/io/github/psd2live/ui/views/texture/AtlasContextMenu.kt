/** Context menu popup for tile and page actions in the texture atlas workspace. */
package io.github.psd2live.ui.views.texture

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.IconLock
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconSearch
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TextureDensity
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.shownAs
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.views.tooloptions.ContextMenuPopup

/**
 * Immediate-Mode right-click menu for the Texture Workspace built on the unified [ContextMenuPopup]:
 * top quick-action strip for frequent tile operations, contextual filtering of inapplicable density/page
 * actions, and clean cascading submenus.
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
	if (menu == null) return
	val frameKey = state.keymap.labelFor(ShortcutAction.FRAME_VIEW)
	val resetKey = state.keymap.labelFor(ShortcutAction.RESET_CAMERA)
	val texture = state.textureWorkspace
	fun run(action: () -> Unit) {
		onDismiss()
		action()
	}

	val isTileSelection = menu.layerId != null && selection.isNotEmpty()
	if (isTileSelection) {
		val layers = selection.mapNotNull(snapshot::layer)
		if (layers.isEmpty()) return
		val single = layers.singleOrNull()
		val shownTile = single?.tile?.shownAs(texture.shown)
		val densities = layers.map { vm.shownTextureDensity(snapshot, it.layerId) }
		val turns = layers.mapNotNull { it.tile?.shownAs(texture.shown)?.rotation }
		val locked = layers.count { it.override.locked }
		val allLocked = locked == layers.size

		val canScaleUp = densities.any { it < TextureDensity.MAX }
		val canScaleDown = densities.any { it > TextureDensity.MIN }
		val canResetDensity = densities.any { it != 1f }
		val hasRotation = turns.any { it != 0f }
		val onPages = layers.mapNotNull { it.tile?.shownAs(texture.shown)?.page }
		val targetPages = if (snapshot.atlas.pages.size > 1 && onPages.isNotEmpty()) {
			snapshot.atlas.pages.filter { info -> !onPages.all { it == info.index } }
		} else emptyList()

		ContextMenuPopup(
			expanded = true,
			press = menu.at,
			onDismissRequest = onDismiss,
			width = 232.dp,
		) {
			section(
				when {
					single == null -> tr("texture.inspector.multiple", layers.size)
					shownTile != null -> "${single.name} · ${shownTile.width} × ${shownTile.height}"
					else -> single.name
				},
			)
			if (canScaleUp || canScaleDown || canResetDensity) {
				submenu(id = "density", label = tr("texture.inspector.density"), enabled = !busy, submenuWidth = 184.dp) {
					if (canScaleUp) {
						action(tr("texture.menu.density2x"), enabled = !busy, onClick = {
							run { vm.scaleTextureDensity(snapshot, selection, 2f) }
						})
					}
					if (canScaleDown) {
						action(tr("texture.menu.densityHalf"), enabled = !busy, onClick = {
							run { vm.scaleTextureDensity(snapshot, selection, 0.5f) }
						})
					}
					if (canResetDensity) {
						divider()
						action(tr("texture.inspector.resetDensity"), enabled = !busy, icon = { IconReset(Modifier.size(12.dp), it) }, onClick = {
							run { vm.setTextureDensity(snapshot, selection, null) }
						})
					}
				}
			}
			if (turns.isNotEmpty()) {
				action(tr("texture.menu.rotate90"), enabled = !busy, icon = { IconRotationDeformer(Modifier.size(12.dp), it) }, onClick = {
					run { vm.turnTextureTiles(snapshot, selection) { it + 90f } }
				})
			}
			if (hasRotation) {
				action(tr("texture.menu.resetRotation"), enabled = !busy, icon = { IconReset(Modifier.size(12.dp), it) }, onClick = {
					run { vm.turnTextureTiles(snapshot, selection) { 0f } }
				})
			}
			if (targetPages.size == 1) {
				val info = targetPages.single()
				action(tr("texture.menu.moveToPage", info.index + 1), enabled = !busy, onClick = {
					run { if (vm.moveTextureTilesToPage(snapshot, selection, info.index)) vm.setTexturePage(info.index) }
				})
			} else if (targetPages.size > 1) {
				submenu(id = "movePage", label = tr("texture.menu.page"), enabled = !busy, submenuWidth = 176.dp) {
					for (info in targetPages) {
						action(tr("texture.menu.moveToPage", info.index + 1), enabled = !busy, onClick = {
							run { if (vm.moveTextureTilesToPage(snapshot, selection, info.index)) vm.setTexturePage(info.index) }
						})
					}
				}
			}
			action(
				label = lockLabel(locked, layers.size),
				enabled = !busy,
				selected = allLocked,
				icon = { IconLock(locked = locked > 0, modifier = Modifier.size(12.dp), tint = it) },
				onClick = { run { vm.setTextureLock(snapshot, selection, !allLocked) } },
			)
			divider()
			action(tr("texture.menu.arrangeSelection"), enabled = !busy, onClick = {
				run { vm.arrangeAtlas(snapshot, selection, onlySelection = true) }
			})
			if (single != null) {
				action(tr("texture.inspector.replace"), enabled = !busy, onClick = {
					run {
						NativeFilePicker.chooseTransparentImages().firstOrNull()?.let { vm.replaceLayerImage(snapshot, single.layerId, it) }
					}
				})
			}
			action(tr("enhance.menu.selectedLayers", selection.size), enabled = !busy, onClick = {
				run { vm.openTextureEnhance(io.github.psd2live.application.assetbridge.EnhanceScope.Layers(selection.toSet())) }
			})
			divider()
			action(tr("texture.menu.frame"), trailing = frameKey, icon = { IconSearch(Modifier.size(12.dp), it) }, onClick = { run(onFrame) })
		}
	} else {
		val page = texture.selectedPage.coerceIn(0, snapshot.atlas.pages.lastIndex)
		ContextMenuPopup(
			expanded = true,
			press = menu.at,
			onDismissRequest = onDismiss,
			width = 220.dp,
		) {
			section(tr("texture.menu.page"))
			action(tr("texture.menu.arrangeAll"), enabled = !busy, onClick = {
				run { vm.arrangeAtlas(snapshot, onlySelection = false) }
			})
			action(tr("texture.menu.savePage"), onClick = {
				run {
					NativeFilePicker.chooseSavePngFile(title = tr("texture.menu.savePage"), defaultName = "atlas_page${page + 1}.png")
						?.let { vm.saveAtlasPage(snapshot, page, java.io.File(it)) }
				}
			})
			divider()
			action(tr("texture.menu.selectAll"), trailing = state.keymap.labelFor(ShortcutAction.SELECT_ALL), onClick = {
				run { vm.selectLayers(snapshot.tiles(page).map { it.layerId }) }
			})
			action(tr("texture.menu.fitPage"), trailing = resetKey, onClick = { run(onReset) })
		}
	}
}
