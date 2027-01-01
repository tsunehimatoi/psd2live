/** Core extension helpers bridging pipeline analysis, puppet cost measurement, and turn-style recipe settings. */
package io.github.psd2live.core.recipe

import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.document.*
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.document.settings.ModuleCost
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.document.settings.RigModule
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.settings.TURN_STYLE_PRESET_COUNT

fun RecipeSubject.Companion.of(analysis: PipelineAnalysis?): RecipeSubject = analysis?.let { result ->
	RecipeSubject(result.layers.filter { it.opaquePixels > 0 }.map { RecipeSubject.Piece(it.semantic.tag, it.semantic.side, it.semantic.role) }.distinct())
} ?: RecipeSubject.Empty

fun ModuleCost.Companion.measure(module: RigModule, subject: RecipeSubject, model: PuppetModel, physicsGroups: Collection<String>): ModuleCost {
			val own = module.parameters(subject).toSet()
			val present = model.parameters.map { it.id.raw }.filter { it in own }
			val ids = present.toSet()
			var keyforms = 0
			var blendForms = 0
			fun grid(grid: KeyformGrid<*>?) {
				if (grid == null) return
				val axes = grid.axes.filter { it.parameterId.raw in ids }
				if (axes.isEmpty()) return
				val cells = grid.cells.size
				keyforms += cells - cells / axes.fold(1) { product, axis -> product * axis.keys.size.coerceAtLeast(1) }
			}
			fun channels(grids: ChannelGrids) = grids.gridsByChannel.values.forEach(::grid)
			fun blends(bindings: List<io.github.psd2live.rig.model.BlendShapeBinding<*>>) {
				blendForms += bindings.filter { it.parameterId.raw in ids }.sumOf { binding -> binding.forms.count { it != null } }
			}
			for (drawable in model.drawables) { grid(drawable.geometryGrid); channels(drawable.channelGrids); blends(drawable.blendShapes) }
			for (deformer in model.deformers) {
				channels(deformer.channelGrids)
				when (deformer) {
					is io.github.psd2live.rig.model.Deformer.Warp -> { grid(deformer.geometryGrid); blends(deformer.blendShapes) }
					is io.github.psd2live.rig.model.Deformer.Rotation -> { grid(deformer.geometryGrid); blends(deformer.blendShapes) }
				}
			}
			for (part in model.parts) { channels(part.channelGrids); blends(part.blendShapes) }
			return ModuleCost(present, keyforms, blendForms, module.physicsGroups.count { it in physicsGroups }, estimated = false)
		}

fun RigModules.turnStyle(config: PipelineConfig): io.github.psd2live.core.fit.TurnStyle.Setting {
	require(io.github.psd2live.core.fit.TurnStyle.PRESETS.size == TURN_STYLE_PRESET_COUNT)
	val styleKnobs = listOf("perspective", "gazeHold", "cheekSwing", "cornerRoll", "nodDepth", "accessory")
	val hairKnobs = listOf("hairFollow", "hairLead", "backParallax")
	val id = FACE_DEPTH_TURN.id; val r = config.recipe
	val names = io.github.psd2live.core.fit.TurnStyle.SLIDERS
	return io.github.psd2live.core.fit.TurnStyle.Setting(
		preset = io.github.psd2live.core.fit.TurnStyle.PRESETS.getOrNull(kotlin.math.round(r.value(id, "style")).toInt() - 1),
		turn = config.headTurnStrength * r.value(id, "turn") / 45f,
		look = config.headTurnStrength * r.value(id, "look") / 100f,
		sliders = mapOf(names[0] to (r.value(id, "depth") - 100f) / 100f) + styleKnobs.withIndex().associate { (i, k) -> names[i + 1] to r.value(id, k) / 100f },
		hair = hairKnobs.withIndex().associate { (i, k) -> io.github.psd2live.core.fit.TurnStyle.HAIR_SLIDERS[i] to r.value(id, k) / 100f },
	)
}
