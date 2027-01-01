/**
 * Docked texture upscaling and asset bridge workspace page coordinating configure, execution,
 * and review stages, plus shared compact chrome primitives reused across those stages.
 */
package io.github.psd2live.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.application.assetbridge.EnhancePlanFlag
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.SettingsTopic
import io.github.psd2live.ui.state.TextureEnhanceStage
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlin.math.min

/**
 * Docked workspace page for Texture Upscaling & Asset Bridge supporting:
 * 1) Clean Provider -> Model -> Alpha / Matting setup, hardware-guided 1-click install, and dry-run queue
 * 2) Cancelable background execution with live progress (all process logs emit to the app's log dock)
 * 3) Before/After comparator review (split slider / side-by-side, checkerboard/black/white backdrop,
 *    alignment drift warning badges, per-item apply & rebuild_mesh toggles) -> 1-step atomic history commit.
 */
@Composable
internal fun TextureEnhancePage(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
) {
	val controller = viewModel.textureEnhance
	val ui by controller.uiState.collectAsState()
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	val activeProfile = ui.activeProfile
	val activeProvider = controller.providerFor(activeProfile)
	val effectivePlan = ui.effectivePlan
	val validationErrors = remember(activeProfile, ui.runtimeInstalled, ui.profilesState) {
		controller.validateActiveProfile()
	}
	val canStart = ui.stage == TextureEnhanceStage.CONFIGURE &&
		effectivePlan.actionableItems.isNotEmpty() &&
		validationErrors.isEmpty() &&
		!ui.runtimeInstalling

	val approvedCount = ui.approvedResults.size
	val canApply = ui.stage == TextureEnhanceStage.REVIEW && approvedCount > 0 && !ui.committing

	Column(
		modifier = Modifier
			.fillMaxSize()
			.background(colors.panelBackground),
	) {
		// Top page header bar
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelElevated)
				.padding(horizontal = 16.dp, vertical = 10.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(10.dp),
		) {
			Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
				Text(
					text = tr("enhance.dialog.title"),
					style = typography.title.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
				Text(
					text = tr("enhance.dialog.subtitle"),
					style = typography.caption.copy(fontSize = 11.sp),
					color = colors.textMuted,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
			}
			CompactButton(
				text = tr("enhance.page.backToEditor"),
				onClick = { viewModel.showWorkspace() },
				height = 24.dp,
			)
		}
		Divider(color = colors.divider, thickness = 1.dp)

		// Main page body
		Column(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.padding(horizontal = 16.dp, vertical = 12.dp),
			verticalArrangement = Arrangement.spacedBy(10.dp),
		) {
			when (ui.stage) {
				TextureEnhanceStage.CONFIGURE -> ConfigureStageView(
					state = state,
					ui = ui,
					controller = controller,
					provider = activeProvider,
					validationErrors = validationErrors,
					onOpenSettings = { viewModel.openSettings(SettingsTopic.ASSET_BRIDGE) },
				)
				TextureEnhanceStage.RUNNING -> RunningStageView(ui = ui)
				TextureEnhanceStage.REVIEW -> ReviewStageView(ui = ui, controller = controller)
			}
		}

		// Bottom action bar
		Divider(color = colors.divider, thickness = 1.dp)
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelElevated)
				.padding(horizontal = 16.dp, vertical = 10.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(8.dp),
		) {
			Box(modifier = Modifier.weight(1f)) {
				when (ui.stage) {
					TextureEnhanceStage.CONFIGURE -> {
						val summary = tr(
							"enhance.plan.summary",
							effectivePlan.actionableItems.size,
							effectivePlan.items.count { EnhancePlanFlag.CACHE_HIT in it.flags && it.enabled },
							effectivePlan.skippedItems.size,
						)
						Text(summary, style = typography.caption.copy(fontSize = 11.sp), color = colors.textMuted)
					}
					TextureEnhanceStage.RUNNING -> {
						Text(tr("enhance.running.cacheNote"), style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textMuted)
					}
					TextureEnhanceStage.REVIEW -> {
						val driftCount = ui.results.count { r ->
							r.output?.warnings?.contains(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT) == true
						}
						if (driftCount > 0) {
							Text(
								tr("enhance.review.driftSummary", driftCount),
								style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
								color = colors.warning,
							)
						} else {
							Text(
								tr("enhance.review.selectedCount", approvedCount, ui.results.count { it.succeeded }),
								style = typography.caption.copy(fontSize = 11.sp),
								color = colors.textMuted,
							)
						}
					}
				}
			}

			when (ui.stage) {
				TextureEnhanceStage.CONFIGURE -> {
					CompactButton(tr("common.close"), onClick = { viewModel.dismissTextureEnhance() })
					CompactButton(
						text = tr("enhance.action.start", effectivePlan.actionableItems.size),
						onClick = { controller.startEnhance() },
						enabled = canStart,
						isPrimary = true,
					)
				}
				TextureEnhanceStage.RUNNING -> {
					CompactButton(tr("enhance.action.cancelRun"), onClick = { controller.cancelRun() })
				}
				TextureEnhanceStage.REVIEW -> {
					CompactButton(tr("enhance.action.back"), onClick = { controller.backToConfigure() }, enabled = !ui.committing)
					CompactButton(tr("enhance.action.discard"), onClick = { viewModel.dismissTextureEnhance() }, enabled = !ui.committing)
					CompactButton(
						text = if (ui.committing) tr("enhance.action.applying") else tr("enhance.action.applyAtomic", approvedCount),
						onClick = { viewModel.applyTextureEnhance() },
						enabled = canApply,
						isPrimary = true,
					)
				}
			}
		}
	}
}

@Composable
internal fun EnhanceFieldRow(
	label: String,
	labelWidth: Dp,
	modifier: Modifier = Modifier,
	fontSizeSp: Float = 10.5f,
	content: @Composable RowScope.() -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		modifier = modifier.fillMaxWidth(),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(6.dp),
	) {
		Text(
			text = label,
			style = typography.caption.copy(fontSize = fontSizeSp.sp),
			color = colors.textMuted,
			modifier = Modifier.width(labelWidth),
		)
		content()
	}
}

@Composable
internal fun EnhanceSecretFieldRow(
	label: String,
	labelWidth: Dp,
	value: String,
	revealed: Boolean,
	onToggleReveal: () -> Unit,
	onValueChange: (String) -> Unit,
	maxMaskDots: Int = 20,
	toggleHeight: Dp = 22.dp,
	labelFontSizeSp: Float = 10.5f,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	EnhanceFieldRow(label = label, labelWidth = labelWidth, fontSizeSp = labelFontSizeSp) {
		if (revealed || value.isEmpty()) {
			CompactTextField(
				value = value,
				onValueChange = { onValueChange(it.trim()) },
				placeholder = tr("settings.bridge.field.apiKeyPlaceholder"),
				isMono = true,
				modifier = Modifier.weight(1f),
			)
		} else {
			Text(
				text = "•".repeat(min(value.length, maxMaskDots).coerceAtLeast(8)),
				style = typography.monoSmall.copy(fontSize = 11.sp),
				color = colors.textPrimary,
				modifier = Modifier.weight(1f)
					.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
					.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
					.padding(horizontal = 6.dp, vertical = 4.dp),
				maxLines = 1,
			)
		}
		CompactButton(
			text = tr(if (revealed) "dialog.agent.token.hide" else "dialog.agent.token.show"),
			onClick = onToggleReveal,
			height = toggleHeight,
		)
	}
}

@Composable
internal fun EnhanceSubCard(
	modifier: Modifier = Modifier,
	padding: Dp = 7.dp,
	spacing: Dp = 5.dp,
	backgroundAlpha: Float = 0.45f,
	content: @Composable ColumnScope.() -> Unit,
) {
	val colors = LocalToolColors.current
	Column(
		modifier = modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(Corners.Control))
			.background(colors.inputBackground.copy(alpha = backgroundAlpha))
			.border(1.dp, colors.divider, RoundedCornerShape(Corners.Control))
			.padding(padding),
		verticalArrangement = Arrangement.spacedBy(spacing),
		content = content,
	)
}

@Composable
internal fun EnhanceProgressBar(
	progress: Float,
	height: Dp = 7.dp,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	Box(
		modifier = modifier
			.fillMaxWidth()
			.height(height)
			.clip(RoundedCornerShape(4.dp))
			.background(colors.controlBackground),
	) {
		Box(
			modifier = Modifier
				.fillMaxHeight()
				.fillMaxWidth(progress.coerceIn(0f, 1f))
				.background(colors.accent),
		)
	}
}

@Composable
internal fun StatusPill(text: String, tint: Color, container: Color) {
	val typography = LocalToolTypography.current
	Box(
		modifier = Modifier
			.clip(RoundedCornerShape(3.dp))
			.background(container)
			.padding(horizontal = 5.dp, vertical = 1.dp),
	) {
		Text(
			text = text,
			style = typography.monoSmall.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Medium),
			color = tint,
			maxLines = 1,
		)
	}
}

@Composable
internal fun InlineBanner(text: String, color: Color, container: Color) {
	val typography = LocalToolTypography.current
	Box(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(Corners.Control))
			.background(container)
			.border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(Corners.Control))
			.padding(horizontal = 8.dp, vertical = 6.dp),
	) {
		Text(text = text, style = typography.caption.copy(fontSize = 10.5.sp), color = color)
	}
}
