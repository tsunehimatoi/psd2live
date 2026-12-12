package io.github.psd2live.ui.views

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Divider
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.state.AppPrompt
import io.github.psd2live.ui.state.HelpTab
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.SettingsTopic
import io.github.psd2live.ui.state.StartSection
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideItem

/**
 * Inclusive upstream preparation flow shown on the Start page before a PSD is imported:
 * QUESTION routes into OVERVIEW_AND_ART (01) -> SPLIT (02) -> DONE (regular PSD viewport).
 * Selecting "I have an illustration but not split yet" enters at SPLIT directly while allowing back-navigation.
 */
internal enum class StartPrepStage {
	QUESTION,
	OVERVIEW_AND_ART,
	SPLIT,
	DONE,
}

@Composable
internal fun StartPrepGuideView(
	stage: StartPrepStage,
	muted: Boolean,
	enabled: Boolean,
	onSelectStage: (StartPrepStage) -> Unit,
	onSetMuted: (Boolean) -> Unit,
	onSkipToImport: () -> Unit,
	onOpenPsd: (() -> Unit)?,
	onOpenLayout: () -> Unit,
	onOpenExamples: () -> Unit,
	onOpenAssetBridge: () -> Unit,
	onOpenMcpSettings: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val scroll = rememberScrollState()

	Column(modifier.background(colors.panelBackground)) {
		PrepHeaderStrip(
			stage = stage,
			enabled = enabled,
			onSelectStage = onSelectStage,
			onSkip = onSkipToImport,
		)

		Box(Modifier.weight(1f).fillMaxWidth()) {
			Column(
				modifier = Modifier
					.fillMaxSize()
					.verticalScroll(scroll)
					.padding(horizontal = 16.dp, vertical = 14.dp),
				verticalArrangement = Arrangement.spacedBy(12.dp),
			) {
				when (stage) {
					StartPrepStage.QUESTION -> PrepQuestionContent(
						enabled = enabled,
						onPickUnknown = { onSelectStage(StartPrepStage.OVERVIEW_AND_ART) },
						onPickUnsplit = { onSelectStage(StartPrepStage.SPLIT) },
						onPickReady = onSkipToImport,
					)
					StartPrepStage.OVERVIEW_AND_ART -> PrepOverviewAndArtContent(
						enabled = enabled,
						onNextSplit = { onSelectStage(StartPrepStage.SPLIT) },
						onOpenExamples = onOpenExamples,
					)
					StartPrepStage.SPLIT -> PrepSplitGuideContent(
						enabled = enabled,
						onOpenPsd = {
							onSkipToImport()
							onOpenPsd?.invoke()
						},
						onOpenLayout = onOpenLayout,
						onOpenExamples = onOpenExamples,
						onOpenAssetBridge = onOpenAssetBridge,
						onOpenMcpSettings = onOpenMcpSettings,
					)
					StartPrepStage.DONE -> {}
				}
			}
			if (scroll.canScrollForward || scroll.canScrollBackward) {
				VerticalScrollbar(
					adapter = rememberScrollbarAdapter(scroll),
					modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
				)
			}
		}

		// Footer bar: per-stage "Don't show again" checkbox + navigation controls.
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.height(36.dp)
				.background(colors.panelElevated)
				.drawBehind { drawLine(colors.divider, Offset(0f, 0f), Offset(size.width, 0f), 0.5.dp.toPx()) }
				.padding(horizontal = 12.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
		) {
			CompactCheckbox(
				checked = muted,
				onCheckedChange = onSetMuted,
				enabled = enabled,
				label = tr("start.prep.dontShowAgain"),
			)
			Spacer(Modifier.weight(1f))
			when (stage) {
				StartPrepStage.QUESTION -> {
					CompactButton(
						text = tr("start.prep.skipToImport"),
						onClick = onSkipToImport,
						enabled = enabled,
					)
				}
				StartPrepStage.OVERVIEW_AND_ART -> {
					CompactButton(
						text = tr("psdGuide.back"),
						onClick = { onSelectStage(StartPrepStage.QUESTION) },
						enabled = enabled,
					)
					CompactButton(
						text = tr("start.prep.next.split"),
						onClick = { onSelectStage(StartPrepStage.SPLIT) },
						enabled = enabled,
						isPrimary = true,
					)
				}
				StartPrepStage.SPLIT -> {
					CompactButton(
						text = tr("start.prep.back.overview"),
						onClick = { onSelectStage(StartPrepStage.OVERVIEW_AND_ART) },
						enabled = enabled,
					)
					CompactButton(
						text = tr("start.prep.readyToImport"),
						onClick = {
							onSkipToImport()
							onOpenPsd?.invoke()
						},
						enabled = enabled && onOpenPsd != null,
						isPrimary = true,
					)
				}
				StartPrepStage.DONE -> {}
			}
		}
	}
}

@Composable
private fun PrepHeaderStrip(
	stage: StartPrepStage,
	enabled: Boolean,
	onSelectStage: (StartPrepStage) -> Unit,
	onSkip: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val tabs = listOf(
		StartPrepStage.QUESTION to tr("start.prep.step.start"),
		StartPrepStage.OVERVIEW_AND_ART to tr("start.prep.step.overview"),
		StartPrepStage.SPLIT to tr("start.prep.step.split"),
	)
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.height(30.dp)
			.background(colors.panelElevated)
			.drawBehind { drawLine(colors.divider, Offset(0f, size.height), Offset(size.width, size.height), 0.5.dp.toPx()) }
			.padding(horizontal = 10.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(6.dp),
	) {
		MenuGlide(Modifier.weight(1f)) {
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(4.dp),
			) {
				tabs.forEachIndexed { idx, (target, label) ->
					val active = stage == target
					val shape = RoundedCornerShape(Corners.Control)
					val bg by animateColorAsState(
						if (active) colors.selection else Color.Transparent,
						tween(Motion.Instant),
					)
					Row(
						modifier = Modifier
							.height(22.dp)
							.glideItem(enabled && !active)
							.clip(shape)
							.background(bg, shape)
							.clickable(
								interactionSource = remember { MutableInteractionSource() },
								indication = null,
								enabled = enabled && !active,
								onClick = { onSelectStage(target) },
							)
							.handCursor(enabled && !active)
							.padding(horizontal = 8.dp),
						verticalAlignment = Alignment.CenterVertically,
						horizontalArrangement = Arrangement.spacedBy(5.dp),
					) {
						Text(
							text = label,
							style = typography.caption.copy(
								fontSize = 11.sp,
								fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
							),
							color = if (active) colors.selectionText else colors.textMuted,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis,
						)
					}
					if (idx < tabs.lastIndex) {
						Text("→", style = typography.monoSmall.copy(fontSize = 10.sp), color = colors.textDisabled)
					}
				}
			}
		}
		CompactButton(
			text = tr("start.prep.skipShort"),
			onClick = onSkip,
			enabled = enabled,
			height = 22.dp,
		)
	}
}

@Composable
private fun PrepQuestionContent(
	enabled: Boolean,
	onPickUnknown: () -> Unit,
	onPickUnsplit: () -> Unit,
	onPickReady: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
		Text(
			text = tr("start.prep.q1.title"),
			style = typography.title.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		Text(
			text = tr("start.prep.q1.subtitle"),
			style = typography.caption.copy(fontSize = 11.sp, lineHeight = 16.sp),
			color = colors.textMuted,
		)
	}

	MenuGlide(Modifier.fillMaxWidth()) {
		Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
			PrepChoiceCard(
				index = "01",
				title = tr("start.prep.q1.unknown.title"),
				description = tr("start.prep.q1.unknown.desc"),
				enabled = enabled,
				onClick = onPickUnknown,
			)
			PrepChoiceCard(
				index = "02",
				title = tr("start.prep.q1.unsplit.title"),
				description = tr("start.prep.q1.unsplit.desc"),
				enabled = enabled,
				onClick = onPickUnsplit,
			)
			PrepChoiceCard(
				index = "03",
				title = tr("start.prep.q1.ready.title"),
				description = tr("start.prep.q1.ready.desc"),
				enabled = enabled,
				onClick = onPickReady,
			)
		}
	}

	GuideInfoBanner(
		text = tr("start.prep.q1.dropHint"),
		tone = GuideBannerTone.INFO,
	)
}

@Composable
private fun PrepChoiceCard(
	index: String,
	title: String,
	description: String,
	enabled: Boolean,
	onClick: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val shape = RoundedCornerShape(Corners.Panel)
	val borderColor by animateColorAsState(
		if (hovered && enabled) colors.accent else colors.divider,
		tween(Motion.Instant),
	)
	val bgColor by animateColorAsState(
		if (hovered && enabled) colors.controlHover.copy(alpha = 0.35f) else colors.panelElevated,
		tween(Motion.Instant),
	)

	Row(
		modifier = Modifier
			.fillMaxWidth()
			.glideItem(enabled)
			.clip(shape)
			.background(bgColor, shape)
			.border(1.dp, borderColor, shape)
			.hoverable(interaction, enabled)
			.clickable(
				interactionSource = interaction,
				indication = null,
				enabled = enabled,
				onClick = onClick,
			)
			.handCursor(enabled)
			.padding(horizontal = 12.dp, vertical = 10.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(10.dp),
	) {
		GuideBadge(
			text = index,
			color = if (hovered && enabled) colors.accentText else colors.accent,
			background = if (hovered && enabled) colors.accent else colors.accent.copy(alpha = 0.14f),
		)
		Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
			Text(
				text = title,
				style = typography.body.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
			)
			Text(
				text = description,
				style = typography.caption.copy(fontSize = 11.sp, lineHeight = 15.sp),
				color = colors.textMuted,
			)
		}
		Text("→", style = typography.monoSmall.copy(fontSize = 11.sp), color = if (hovered && enabled) colors.accent else colors.textMuted)
	}
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrepOverviewAndArtContent(
	enabled: Boolean,
	onNextSplit: () -> Unit,
	onOpenExamples: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
		Text(
			text = tr("start.prep.overview.title"),
			style = typography.title.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		Text(
			text = tr("start.prep.overview.subtitle"),
			style = typography.caption.copy(fontSize = 11.sp, lineHeight = 16.sp),
			color = colors.textMuted,
		)
	}

	// 6-stage Live2D pipeline map clearly distinguishing external prep vs PSD2Live scope.
	GuideSectionCard {
		Text(
			text = tr("start.prep.pipeline.title"),
			style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		val stages = listOf(
			Triple("01", tr("start.prep.pipeline.idea"), false),
			Triple("02", tr("start.prep.pipeline.art"), false),
			Triple("03", tr("start.prep.pipeline.split"), false),
			Triple("04", tr("start.prep.pipeline.mesh"), true),
			Triple("05", tr("start.prep.pipeline.rig"), true),
			Triple("06", tr("start.prep.pipeline.export"), true),
		)
		FlowRow(
			horizontalArrangement = Arrangement.spacedBy(6.dp),
			verticalArrangement = Arrangement.spacedBy(6.dp),
		) {
			stages.forEachIndexed { idx, (num, label, inApp) ->
				Row(
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(5.dp),
					modifier = Modifier
						.clip(RoundedCornerShape(Corners.Control))
						.background(if (inApp) colors.accent.copy(alpha = 0.12f) else colors.controlBackground)
						.border(
							0.5.dp,
							if (inApp) colors.accent.copy(alpha = 0.45f) else colors.divider,
							RoundedCornerShape(Corners.Control),
						)
						.padding(horizontal = 8.dp, vertical = 4.dp),
				) {
					Text(
						text = num,
						style = typography.monoSmall.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold),
						color = if (inApp) colors.accent else colors.textMuted,
					)
					Text(
						text = label,
						style = typography.caption.copy(fontSize = 11.sp, fontWeight = if (inApp) FontWeight.Medium else FontWeight.Normal),
						color = colors.textPrimary,
					)
				}
				if (idx < stages.lastIndex) {
					Box(Modifier.height(24.dp), contentAlignment = Alignment.Center) {
						Text("→", style = typography.monoSmall.copy(fontSize = 10.sp), color = colors.textDisabled)
					}
				}
			}
		}
		Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
			GuideBadge(tr("start.prep.pipeline.legendExternal"), colors.textMuted, colors.controlBackground)
			GuideBadge(tr("start.prep.pipeline.legendInApp"), colors.accent, colors.accent.copy(alpha = 0.14f))
		}
	}

	// Step 1 focus: how to obtain a Live2D-ready character illustration.
	GuideSectionCard {
		Text(
			text = tr("start.prep.art.title"),
			style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		PrepSpecRow(tr("start.prep.art.hand.title"), tr("start.prep.art.hand.desc"))
		Divider(color = colors.divider, thickness = 0.5.dp)
		PrepSpecRow(tr("start.prep.art.ai.title"), tr("start.prep.art.ai.desc"))
		Divider(color = colors.divider, thickness = 0.5.dp)
		Text(
			text = tr("start.prep.art.tips"),
			style = typography.caption.copy(fontSize = 10.5.sp, lineHeight = 15.sp),
			color = colors.textMuted,
		)
	}

	Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
		CompactButton(
			text = tr("start.prep.action.examples"),
			onClick = onOpenExamples,
			enabled = enabled,
		)
		CompactButton(
			text = tr("start.prep.next.split"),
			onClick = onNextSplit,
			enabled = enabled,
			isPrimary = true,
		)
	}
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrepSplitGuideContent(
	enabled: Boolean,
	onOpenPsd: () -> Unit,
	onOpenLayout: () -> Unit,
	onOpenExamples: () -> Unit,
	onOpenAssetBridge: () -> Unit,
	onOpenMcpSettings: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
		Text(
			text = tr("start.prep.split.title"),
			style = typography.title.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		Text(
			text = tr("start.prep.split.subtitle"),
			style = typography.caption.copy(fontSize = 11.sp, lineHeight = 16.sp),
			color = colors.textMuted,
		)
	}

	// Objective comparison of layer splitting methods.
	Column(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(Corners.Panel))
			.background(colors.panelElevated)
			.border(BorderStroke(1.dp, colors.divider), RoundedCornerShape(Corners.Panel)),
	) {
		Box(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.controlBackground)
				.padding(horizontal = 10.dp, vertical = 6.dp),
		) {
			Text(
				text = tr("start.prep.split.methods.title"),
				style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
			)
		}
		val rows = listOf(
			Triple("start.prep.split.method.manual.name", "start.prep.split.method.manual.tag", "start.prep.split.method.manual.desc"),
			Triple("start.prep.split.method.seethrough.name", "start.prep.split.method.seethrough.tag", "start.prep.split.method.seethrough.desc"),
			Triple("start.prep.split.method.ming.name", "start.prep.split.method.ming.tag", "start.prep.split.method.ming.desc"),
			Triple("start.prep.split.method.qwen.name", "start.prep.split.method.qwen.tag", "start.prep.split.method.qwen.desc"),
			Triple("start.prep.split.method.nanobanana.name", "start.prep.split.method.nanobanana.tag", "start.prep.split.method.nanobanana.desc"),
		)
		rows.forEachIndexed { idx, (nameKey, tagKey, descKey) ->
			if (idx > 0) Divider(color = colors.divider, thickness = 0.5.dp)
			Column(
				modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
				verticalArrangement = Arrangement.spacedBy(3.dp),
			) {
				Row(
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(6.dp),
				) {
					Text(
						text = tr(nameKey),
						style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
						color = colors.textPrimary,
					)
					GuideBadge(
						text = tr(tagKey),
						color = colors.textMuted,
						background = colors.controlBackground,
					)
				}
				Text(
					text = tr(descKey),
					style = typography.caption.copy(fontSize = 10.5.sp, lineHeight = 15.sp),
					color = colors.textMuted,
				)
			}
		}
	}

	// Explicit warning about limitations shared by all AI splitting tools.
	GuideInfoBanner(
		text = tr("start.prep.split.limitations"),
		tone = GuideBannerTone.WARNING,
	)

	// In-app splitting, LLM collaboration, material/paint refinement, and upscaling.
	GuideSectionCard {
		Text(
			text = tr("start.prep.split.inApp.title"),
			style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		PrepSpecRow(tr("start.prep.split.inApp.llm.title"), tr("start.prep.split.inApp.llm.desc"))
		Divider(color = colors.divider, thickness = 0.5.dp)
		PrepSpecRow(tr("start.prep.split.inApp.refine.title"), tr("start.prep.split.inApp.refine.desc"))
	}

	FlowRow(
		horizontalArrangement = Arrangement.spacedBy(8.dp),
		verticalArrangement = Arrangement.spacedBy(6.dp),
	) {
		CompactButton(tr("start.prep.readyToImport"), onOpenPsd, enabled = enabled, isPrimary = true)
		CompactButton(tr("start.prep.action.layout"), onOpenLayout, enabled = enabled)
		CompactButton(tr("start.prep.action.examples"), onOpenExamples, enabled = enabled)
		CompactButton(tr("start.prep.action.assetBridge"), onOpenAssetBridge, enabled = enabled)
		CompactButton(tr("start.prep.action.mcp"), onOpenMcpSettings, enabled = enabled)
	}
}

@Composable
private fun PrepSpecRow(title: String, desc: String) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
		Text(
			text = title,
			style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
			color = colors.textPrimary,
		)
		Text(
			text = desc,
			style = typography.caption.copy(fontSize = 10.5.sp, lineHeight = 15.sp),
			color = colors.textMuted,
		)
	}
}

/** Companion details panel shown on the right while the Start page upstream preparation guide is active. */
@Composable
internal fun StartPrepDetails(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	enabled: Boolean,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Column(
		modifier = Modifier.fillMaxWidth().padding(10.dp),
		verticalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Text(
			text = tr("start.prep.details.title"),
			style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		Text(
			text = tr("start.prep.details.desc"),
			style = typography.caption.copy(fontSize = 10.5.sp, lineHeight = 15.sp),
			color = colors.textMuted,
		)
		Divider(color = colors.divider, thickness = 0.5.dp)
		Text(
			text = tr("start.prep.details.links"),
			style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
			color = colors.textMuted,
		)
		Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
			CompactButton(
				text = tr("start.prep.details.manualSplit"),
				onClick = { viewModel.showHelpPage("divide-the-material") },
				enabled = enabled,
				modifier = Modifier.fillMaxWidth(),
			)
			CompactButton(
				text = tr("start.prep.details.psdSpec"),
				onClick = { viewModel.showHelpPage("precautions-for-psd-data") },
				enabled = enabled,
				modifier = Modifier.fillMaxWidth(),
			)
			CompactButton(
				text = tr("start.prep.action.examples"),
				onClick = { viewModel.showHelp(HelpTab.EXAMPLES) },
				enabled = enabled,
				modifier = Modifier.fillMaxWidth(),
			)
			CompactButton(
				text = tr("start.prep.action.layout"),
				onClick = { viewModel.setStartSection(StartSection.LAYOUT) },
				enabled = enabled,
				modifier = Modifier.fillMaxWidth(),
			)
		}
		if (!state.showStartPrepGuide) {
			GuideNote(tr("start.prep.details.mutedHint"))
		}
	}
}
