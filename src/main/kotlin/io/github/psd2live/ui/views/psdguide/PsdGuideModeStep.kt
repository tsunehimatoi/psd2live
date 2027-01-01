/**
 * Mode selection step for the PSD import guide, offering automatic generation,
 * clean manual modeling, and a disabled placeholder for future vision-only generation.
 */
package io.github.psd2live.ui.views

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.state.KeymapPreset
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.state.PsdImportMode
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.utils.toImageBitmapFast
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideItem

@Composable
internal fun ModeGuidePreview(source: WorkspacePsdGuide.Candidate) {
	val colors = LocalToolColors.current
	val bitmap = remember(source.model.analysis.preview) { source.model.analysis.preview.toImageBitmapFast() }
	GuideCanvasFrame(Modifier.fillMaxSize()) {
		Canvas(Modifier.fillMaxSize()) {
			drawGuideChecker(light = colors.checkerLight, dark = colors.checkerDark)
		}
		Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit, filterQuality = FilterQuality.High)
	}
}

/**
 * Q2 step inside PsdGuidePage: flat divided option table matching Help and inspector lists,
 * offering algorithmic auto-generation, clean manual modeling (EMPTY preset), and the upcoming
 * Transformer vision model (disabled placeholder).
 */
@Composable
internal fun ModeGuideControls(
	state: PsdGuideState,
	currentKeymap: KeymapPreset,
	onApplyCubismKeymap: (Boolean) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val enabled = !state.busy

	GuideNote(tr("psdGuide.step.mode.desc"))

	Column(
		modifier = Modifier
			.fillMaxWidth()
			.background(colors.panelElevated)
			.border(BorderStroke(1.dp, colors.divider)),
	) {
		MenuGlide(Modifier.fillMaxWidth()) {
			Column(Modifier.fillMaxWidth()) {
				ModeOptionRow(
					title = tr("psdGuide.mode.auto.title"),
					description = tr("psdGuide.mode.auto.desc"),
					badges = listOf(tr("psdGuide.mode.auto.badge")),
					selected = state.importMode == PsdImportMode.AUTO,
					enabled = enabled,
					onClick = { state.selectImportMode(PsdImportMode.AUTO) },
				)

				Divider(color = colors.divider, thickness = 1.dp)

				ModeOptionRow(
					title = tr("psdGuide.mode.manual.title"),
					description = tr("psdGuide.mode.manual.desc"),
					badges = listOf(tr("psdGuide.mode.manual.badgeCubism"), tr("psdGuide.mode.manual.badgeEmpty")),
					selected = state.importMode == PsdImportMode.MANUAL,
					enabled = enabled,
					onClick = { state.selectImportMode(PsdImportMode.MANUAL) },
				) {
					AnimatedVisibility(
						visible = state.importMode == PsdImportMode.MANUAL,
						enter = expandVertically(tween(Motion.Fold, easing = FastOutSlowInEasing)) +
							fadeIn(tween(Motion.Fade, easing = LinearOutSlowInEasing)),
						exit = shrinkVertically(tween(Motion.Instant, easing = FastOutLinearInEasing)) +
							fadeOut(tween(Motion.Instant, easing = FastOutLinearInEasing)),
					) {
						Column(
							modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
							verticalArrangement = Arrangement.spacedBy(5.dp),
						) {
							Divider(color = colors.divider, thickness = 0.5.dp)
							if (currentKeymap != KeymapPreset.CUBISM) {
								CompactCheckbox(
									checked = false,
									onCheckedChange = onApplyCubismKeymap,
									enabled = enabled,
									label = tr("psdGuide.mode.manual.switchCubismKeymap"),
								)
							} else {
								Text(
									text = tr("psdGuide.mode.manual.cubismKeymapActive"),
									style = typography.captionSmall,
									color = colors.accent,
								)
							}
							Text(
								text = tr("psdGuide.mode.manual.toolsHint"),
								style = typography.caption.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
								color = colors.textMuted,
							)
						}
					}
				}

				Divider(color = colors.divider, thickness = 1.dp)

				// Upcoming Transformer vision-only generation placeholder (disabled).
				ModeOptionRow(
					title = tr("psdGuide.mode.vision.title"),
					description = tr("psdGuide.mode.vision.desc"),
					badges = listOf(tr("psdGuide.mode.vision.badgeArch"), tr("psdGuide.mode.vision.badgeStatus")),
					selected = false,
					enabled = false,
					onClick = {},
				)
			}
		}
	}
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModeOptionRow(
	title: String,
	description: String,
	badges: List<String>,
	selected: Boolean,
	enabled: Boolean,
	onClick: () -> Unit,
	extraContent: (@Composable () -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val backgroundColor by animateColorAsState(
		targetValue = when {
			!enabled -> colors.panelBackground
			selected -> colors.selection
			else -> Color.Transparent
		},
		animationSpec = tween(Motion.Instant),
	)

	Column(
		modifier = Modifier
			.fillMaxWidth()
			.glideItem(enabled && !selected)
			.background(backgroundColor)
			.clickable(
				interactionSource = remember { MutableInteractionSource() },
				indication = null,
				enabled = enabled,
				onClick = onClick,
			)
			.handCursor(enabled)
			.padding(horizontal = 10.dp, vertical = 8.dp),
		verticalArrangement = Arrangement.spacedBy(4.dp),
	) {
		FlowRow(
			horizontalArrangement = Arrangement.spacedBy(6.dp),
			verticalArrangement = Arrangement.spacedBy(4.dp),
		) {
			Text(
				text = title,
				style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
				color = when {
					!enabled -> colors.textDisabled
					selected -> colors.selectionText
					else -> colors.textPrimary
				},
			)
			badges.forEach { badge ->
				GuideBadge(
					text = badge,
					color = when {
						!enabled -> colors.textDisabled
						selected -> colors.selectionText
						else -> colors.textMuted
					},
					background = when {
						!enabled -> colors.controlBackground.copy(alpha = 0.6f)
						selected -> colors.selectionText.copy(alpha = 0.16f)
						else -> colors.controlBackground
					},
				)
			}
		}
		Text(
			text = description,
			style = typography.caption.copy(fontSize = 10.5.sp, lineHeight = 15.sp),
			color = when {
				!enabled -> colors.textDisabled
				selected -> colors.selectionText.copy(alpha = 0.85f)
				else -> colors.textMuted
			},
		)
		extraContent?.invoke()
	}
}
