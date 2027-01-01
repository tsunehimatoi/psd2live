/** Integration tests for rig modules, recipes, feature handles, blend-shape legality, and layer part roles. */
package io.github.psd2live.scenario

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import io.github.psd2live.rig.model.scalarAt
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import io.github.psd2live.document.settings.RigRecipe

/**
 * The rig's modules, recipes, feature handles, blend-shape legality, and layer part roles are project data:
 * switching modules/bases/legacy recipes replays cleanly, survives reopen, and preserves authored roles.
 */
@org.junit.jupiter.api.Tag("integration")
class RigModulesScenario {
	@TempDir lateinit var temp: Path

	@Test fun eyeModulesHandlesRecipesAndRolesSwitchAndReopen() = Studio.run(temp, Characters.eyed(), setOf(Studio.Check.REPLAY)) {
		allow("REGENERATION_CONFLICT")
		val copies = { puppet.drawables.count { it.id.raw.endsWith(SeeThroughLayers.SUFFIX) } }
		val before = copies()
		expect("default", before > 0 && WorkspaceSettingsCodec.RIG in now.document.settings) { "a new project is modern and shows its eyes through the bangs: $before" }

		// Fitted eye lids, wide range, and legacy eye switching.
		fun drawable(layer: String) = puppet.drawables.single { it.id.raw == mesh(layer) }
		fun keys(layer: String) = drawable(layer).geometryGrid!!.axes.single { it.parameterId == StandardParameters.EYE_L_OPEN }.keys.toList()
		fun swap(layer: String) = drawable(layer).channelGrids[io.github.psd2live.rig.model.FormChannel.OPACITY]?.axes?.single()?.keys?.toList()
		val fitted = listOf(0f, io.github.psd2live.algorithms.binding.EyeRig.SWAP)
		fun isFitted(label: String) = expect(label, keys("lash_l").take(2) == fitted && keys("lash_l").takeLast(3) == listOf(1f, 1.5f, 2f) && keys("white_l") == keys("lash_l") &&
			puppet.parameters.single { it.id == StandardParameters.EYE_L_OPEN }.max == 2f &&
			rides(puppet, mesh("lash_l"), "ParamEyeBallY") && puppet.parameters.any { it.id.raw == "ParamEyeLSmile" } &&
			swap("lash_l") == listOf(0f, io.github.psd2live.algorithms.binding.EyeRig.SWAP, 1f, 2f) && swap("close_l") == listOf(0f, io.github.psd2live.algorithms.binding.EyeRig.SWAP, 1f, 2f)) {
			"the fitted eye keys its lids at closed, the swap to the drawn closed line, the crease and on: ${keys("lash_l")} / ${keys("white_l")}" }
		isFitted("new project")
		expect("wide visibility", listOf(1f, 1.01f, 1.5f, 2f).all { open -> drawable("close_l").channelGrids.scalarAt(
			io.github.psd2live.rig.model.FormChannel.OPACITY, 1f, { open }) == 0f }) { "the closed drawing reappeared while widening" }

		// Feature handle move refits poses and clears back.
		fun closed() = drawable("lash_l").geometryGrid!!.cells.first().form.positionDeltas.toList()
		val drawn = closed()
		val handles = RigBuilder.featureHandles(now.model.analysis, now.model.config)
		expect("handles", handles.count { it.feature == "eye.L" } == 4) { "the fitted eye shows its four handles: $handles" }
		settings("lift the lid", buildJsonObject {
			putJsonObject(WorkspaceSettingsCodec.RIG) { putJsonObject("moves") { putJsonObject("eye.L") {
				put("upper", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(0)); add(kotlinx.serialization.json.JsonPrimitive(-3)) })
			} } }
		})
		expect("moved", closed() != drawn && WorkspaceSettingsCodec.decode(now.document.settings).recipe.moves("eye.L").getValue("upper").dy == -3f) {
			"moving the lid's handle refits the closing lid" }
		settings("back to the fit", buildJsonObject {
			putJsonObject(WorkspaceSettingsCodec.RIG) { putJsonObject("moves") { put("eye.L", JsonNull) } }
		})
		expect("back", closed() == drawn) { "clearing the move returns the drawn fit" }

		// Module & base switches + undo.
		settings("eyes behind the bangs and ordinary range", buildJsonObject {
			putJsonObject(WorkspaceSettingsCodec.RIG) { putJsonObject("modules") {
				putJsonObject("eye.see-through") { put("on", false) }
				putJsonObject("eye.wide") { put("on", false) }
			} }
		})
		expect("switched off", !now.document.settings.getValue("seeThroughEyes").jsonPrimitive.boolean && copies() < before &&
			keys("lash_l").last() == 1f && puppet.parameters.single { it.id == StandardParameters.EYE_L_OPEN }.max == 1f) {
			"the modules did not switch off cleanly" }
		undo("undo the switch")
		expect("undone", copies() == before) { "undo did not bring the copies back" }
		isFitted("wide restored")

		settings("legacy eyes", buildJsonObject {
			putJsonObject(WorkspaceSettingsCodec.RIG) { putJsonObject("bases") { putJsonObject("eye") { put("base", "eye/legacy") } } }
		})
		expect("legacy eyes", keys("lash_l") == listOf(0f, 1f) && swap("lash_l") == null) { "the legacy base keys ${keys("lash_l")}" }
		undo("back to the fitted eyes")
		isFitted("eyes undone")

		// Legacy recipe roundtrip through reopen, then upgrade back to modern.
		settings("legacy rig", buildJsonObject { put(WorkspaceSettingsCodec.RIG, JsonNull) })
		expect("legacy", WorkspaceSettingsCodec.RIG !in now.document.settings) { "a legacy project stores no recipe" }
		reopen()
		expect("reopened legacy", WorkspaceSettingsCodec.decode(now.document.settings).recipe == RigRecipe.Legacy) {
			"the legacy recipe did not survive a reopen" }
		settings("upgrade", buildJsonObject { putJsonObject(WorkspaceSettingsCodec.RIG) {} })
		expect("upgraded", now.document.settings[WorkspaceSettingsCodec.RIG] == JsonObject(emptyMap())) { "the upgrade stores an empty modern recipe" }

		// Layer part roles via tags and layer_classify.
		fun role(layer: String) = now.model.analysis.layers.single { it.source.id.raw == layer }.semantic.role
		edits("tag the right iris a highlight", "layer_tag" to req("layer_ids" to listOf("iris_r"), "add" to listOf("highlight")), "rig_generate" to req())
		expect("tagged", role("iris_r") == PartRole.HIGHLIGHT && now.document.layerOverrides["iris_r"]?.role == PartRole.HIGHLIGHT) {
			"the role word did not become the layer's role: ${role("iris_r")}" }
		val row = inspect("layers").getValue("items").jsonArray.map { it.jsonObject }.single { it.getValue("id").jsonPrimitive.content == "iris_r" }
		expect("inspected", "highlight" in row.getValue("tags").jsonArray.map { it.jsonPrimitive.content }) { "inspect does not show the role: $row" }
		reopen()
		expect("reopened", role("iris_r") == PartRole.HIGHLIGHT) { "the saved project lost the role" }
		edits("no role", "layer_classify" to req("layer_id" to "iris_r", "part" to "none"), "rig_generate" to req())
		expect("cleared", role("iris_r") == null && now.document.layerOverrides["iris_r"]?.role == PartRole.PLAIN) { "part none did not clear the role" }
		edits("guess again", "layer_classify" to req("layer_id" to "iris_r", "part" to "auto"), "rig_generate" to req())
		expect("auto", now.document.layerOverrides["iris_r"]?.role == null) { "part auto did not hand the role back to the analysis" }
	}

	@Test fun mouthDepthTurnBlendShapesAndSwitchedVariants() = Studio.run(temp, Characters.mouthed(), setOf(Studio.Check.REPLAY)) {
		allow("REGENERATION_CONFLICT")
		fun drawable(layer: String) = puppet.drawables.single { it.id.raw == mesh(layer) }
		fun axes(layer: String) = drawable(layer).geometryGrid!!.axes.map { it.parameterId.raw to it.keys.toList() }
		fun isFittedMouth(label: String) = expect(label, axes("mouth") == listOf("ParamMouthForm" to io.github.psd2live.algorithms.binding.MouthRig.FORM_KEYS.toList(),
			"ParamMouthOpenY" to io.github.psd2live.algorithms.binding.MouthRig.OPEN_KEYS.toList(), "ParamMouthPressLipOpen" to io.github.psd2live.algorithms.binding.MouthRig.PRESS_KEYS.toList()) &&
			drawable("mouth").blendShapes.map { it.parameterId.raw }.containsAll(listOf("ParamA", "ParamO", "ParamMouthX")) &&
			rides(puppet, mesh("face"), "ParamMouthOpenY") && puppet.parameters.any { it.id.raw == "ParamCheekPuff" }) {
			"the fitted mouth keys: ${axes("mouth")}" }
		isFittedMouth("new project")

		// Head depth turn enabled by default and toggled off cleanly.
		fun turns(layer: String) = rides(puppet, mesh(layer), "ParamAngleX")
		fun mouthWarpGrid(): io.github.psd2live.rig.model.KeyformGrid<io.github.psd2live.rig.model.WarpLatticeForm> {
			val parent = drawable("mouth").parentDeformerId
			val warp = puppet.deformers.single { it.id == parent } as io.github.psd2live.rig.model.Deformer.Warp
			return warp.geometryGrid!!
		}
		fun mouthTurns(): Boolean =
			mouthWarpGrid().axes.any { it.parameterId.raw == "ParamAngleX" && it.keys.toList() == io.github.psd2live.core.fit.HeadTurn.YAW_KEYS.toList() }
		val depthMouth = mouthWarpGrid()
		expect("depth turn on", turns("face") && mouthTurns() && !turns("mouth") && turns("back_hair")) { "head depth turn expected" }

		// Cubism blend-shape legality & folding/carrying within error bounds.
		val kinds = puppet.parameters.associate { it.id to it.kind }
		val shapes = puppet.drawables.flatMap { it.blendShapes } + puppet.deformers.flatMap { (it as? io.github.psd2live.rig.model.Deformer.Warp)?.blendShapes.orEmpty() }
		expect("blend shape parameters", shapes.isNotEmpty() && shapes.all { kinds[it.parameterId] == ParameterKind.BLEND_SHAPE }) {
			"a blend shape on an ordinary parameter" }
		val face = drawable("face")
		val size = face.mesh!!.positions.size
		val random = java.util.Random(7)
		fun shape(parameter: String, keys: FloatArray, neutral: Int, limit: String? = null) = io.github.psd2live.rig.model.BlendShapeBinding(
			io.github.psd2live.rig.model.ParameterId(parameter), keys, neutral,
			keys.indices.map { k -> if (k == neutral) null else io.github.psd2live.rig.model.MeshForm(random.nextFloat().let { phase -> FloatArray(size) { i ->
				val p = face.mesh.positions
				val xs = p.filterIndexed { idx, _ -> idx % 2 == 0 }; val ys = p.filterIndexed { idx, _ -> idx % 2 == 1 }
				val x = (p[i - i % 2] - xs.min()) / (xs.max() - xs.min()); val y = (p[i - i % 2 + 1] - ys.min()) / (ys.max() - ys.min())
				(if (i % 2 == 0) xs.max() - xs.min() else ys.max() - ys.min()) / 50f * kotlin.math.sin(3f * x + 2f * y + 6f * phase + i % 2) } }, face.drawOrder, face.opacity) },
			limit?.let { listOf(io.github.psd2live.rig.model.BlendWeightLimit(io.github.psd2live.rig.model.ParameterId(it), listOf(
				io.github.psd2live.rig.model.BlendWeightLimitPoint(0f, 0f), io.github.psd2live.rig.model.BlendWeightLimitPoint(1f, 1f)))) }.orEmpty())
		fun checkLawful(label: String, list: List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>>, tolerance: Float) {
			val raw = puppet.copy(drawables = puppet.drawables.map { if (it.id == face.id) it.copy(blendShapes = list) else it })
			val lawful = CubismBlendShapes.lawful(raw)
			val evaluator = io.github.psd2live.rig.model.RigDeformationEvaluator()
			val poses = listOf(emptyMap(), mapOf("ParamAngleY" to 15f, "ParamMouthOpenY" to 0.6f), mapOf("ParamAngleY" to -20f, "ParamEyeBallX" to 0.4f,
				"ParamBrowLY" to -0.7f, "ParamMouthForm" to 0.3f, "ParamMouthOpenY" to 1f))
			val error = poses.maxOf { pose ->
				val p = pose.mapKeys { io.github.psd2live.rig.model.ParameterId(it.key) }
				val a = evaluator.evaluate(raw, p).worldPositions.getValue(face.id); val b = evaluator.evaluate(lawful, p).worldPositions.getValue(face.id)
				a.indices.maxOf { kotlin.math.abs(a[it] - b[it]) }
			}
			val moved = lawful.drawables.single { it.id == face.id }
			expect(label, moved.blendShapes.none { it.parameterId.raw in setOf("ParamAngleX", "ParamAngleY", "ParamMouthForm") } && error <= tolerance) {
				"shapes error $error, ${moved.blendShapes.map { it.parameterId.raw }}" }
		}
		checkLawful("folded", listOf(shape("ParamAngleY", floatArrayOf(-20f, 0f, 20f), 1, "ParamMouthOpenY")), 1e-3f)
		val overflowShapes = listOf(shape("ParamAngleY", floatArrayOf(-20f, -10f, 0f, 10f, 20f), 2), shape("ParamAngleX", floatArrayOf(-30f, -15f, 0f, 15f, 30f), 2),
			shape("ParamMouthForm", floatArrayOf(-1f, -0.5f, 0f, 0.5f, 1f), 2, "ParamMouthOpenY"))
		checkLawful("carried", overflowShapes, 0.75f)
		fun carriers(model: io.github.psd2live.rig.model.PuppetModel) = model.deformers.count { it.id.raw.startsWith(face.id.raw + "_") }
		expect("a warp of its own", carriers(puppet) < carriers(CubismBlendShapes.lawful(puppet.copy(drawables = puppet.drawables.map { if (it.id == face.id) it.copy(blendShapes = overflowShapes) else it })))) {
			"past the mesh's budget the shapes did not go to a warp of the mesh's own" }

		// Toggle depth turn off and legacy mouth on, then undo.
		settings("legacy mouth and no depth turn", buildJsonObject {
			putJsonObject(WorkspaceSettingsCodec.RIG) {
				putJsonObject("bases") { putJsonObject("mouth") { put("base", "mouth/legacy") } }
				putJsonObject("modules") { putJsonObject("face.depth-turn") { put("on", false) } }
			}
		})
		expect("legacy off", !turns("face") && mouthWarpGrid() != depthMouth && axes("mouth").last().second == listOf(0f, 0.5f, 1f) && puppet.parameters.none { it.id.raw == "ParamA" }) {
			"legacy mouth or depth-turn toggle failed" }
		undo("back to modern mouth and depth turn")
		isFittedMouth("undone")

		// Switched variants crossfade without a hole.
		edits("two variants", "layer_classify" to req("layer_id" to "back_hair", "type" to "switch", "parameter" to "ParamOutfit", "switch_id" to 0),
			"layer_classify" to req("layer_id" to "mouth", "type" to "switch", "parameter" to "ParamOutfit", "switch_id" to 1), "rig_generate" to req())
		fun opacity(layer: String) = drawable(layer).channelGrids.gridsByChannel.getValue(io.github.psd2live.rig.model.FormChannel.OPACITY)
		fun at(layer: String, key: Float) = opacity(layer).let { grid ->
			(grid.cells.single { cell -> grid.axes.single().keys[cell.coordinate[0]] == key }.form as io.github.psd2live.rig.model.ChannelValue.Scalar).value }
		expect("staggered", opacity("back_hair").axes.single().keys.toList() == listOf(0f, 0.5f, 1f) && at("back_hair", 0.5f) == 1f && at("mouth", 0.5f) == 1f &&
			at("back_hair", 1f) == 0f && at("mouth", 0f) == 0f) { "halfway between two variants both show" }
	}

	@Test fun hairHangsInChainsOnPendulumsOfItsOwn() = Studio.run(temp, Characters.head(hairChains = true), setOf(Studio.Check.REPLAY)) {
		allow("REGENERATION_CONFLICT")
		fun chain() = puppet.deformers.singleOrNull { it.id.raw == "DeformHairChain1" } as? io.github.psd2live.rig.model.Deformer.Warp
		val groups = PhysicsCatalog.active(now.model.analysis, now.model.config, puppet.parameters.mapTo(HashSet()) { it.id.raw }, puppet)
		expect("chains", chain()?.blendShapes?.any { it.parameterId.raw == "ParamHairBack1Y" } == true &&
			puppet.parameters.none { it.id.raw == "ParamHairBack" } && groups.any { it.id.startsWith("PhysicsHairBack1") } &&
			puppet.deformers.none { it.id.raw == "DeformHairBackPhysics" }) {
			"the back hair hangs in a chain with its own pendulums: ${chain()?.blendShapes?.map { it.parameterId.raw }}, ${groups.map { it.id }}" }
		settings("legacy hair", buildJsonObject {
			putJsonObject(WorkspaceSettingsCodec.RIG) { putJsonObject("bases") { putJsonObject("hair") { put("base", "hair/legacy") } } }
		})
		expect("legacy", chain() == null && puppet.parameters.any { it.id.raw == "ParamHairBack" }) { "the legacy base sways the hair as one" }
	}

	/** Whether [drawable] moves with [parameter] of its own: a shape, its keyforms or a warp made for it. */
	private fun rides(puppet: io.github.psd2live.rig.model.PuppetModel, drawable: String, parameter: String): Boolean {
		val d = puppet.drawables.single { it.id.raw == drawable }
		val carriers = puppet.deformers.filterIsInstance<io.github.psd2live.rig.model.Deformer.Warp>().filter { it.id.raw.startsWith(drawable + "_") }
		return d.blendShapes.any { it.parameterId.raw == parameter } || d.geometryGrid?.axes.orEmpty().any { it.parameterId.raw == parameter } ||
			carriers.any { w -> w.geometryGrid?.axes.orEmpty().any { it.parameterId.raw == parameter } }
	}
}
