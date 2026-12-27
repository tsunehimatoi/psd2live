package io.github.psd2live.scenario

import io.github.psd2live.application.WorkspaceFailure
import io.github.psd2live.core.IrGeometryEvaluator
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.format.eval.NativeGeometryEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.document.WorkspaceSettingsCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Eyebrow copies and eye windows through the bangs: both follow authored edits, refuse direct edits on generated copies,
 * replay settings without regeneration, survive reopen, and round-trip through moc3, cmo3, and p2lrt exports.
 */
@org.junit.jupiter.api.Tag("integration")
class SeeThroughScenario {
	@TempDir lateinit var temp: Path

	@Test fun browCopiesSitOverTheBangsFollowOriginalsAndExport() = Studio.run(temp, Characters.browed(), setOf(Studio.Check.REPLAY)) {
		val hair = mesh("front_hair"); val brow = mesh("brow_l"); val other = mesh("brow_r")
		val copy = SeeThroughLayers.copyId(DrawableId(brow)).raw
		fun drawable(id: String) = puppet.drawables.single { it.id.raw == id }
		fun copies() = now.model.rig.seeThroughCopies
		fun shown(pose: Map<String, Float>) = RigDeformationEvaluator().evaluate(puppet, pose.mapKeys { ParameterId(it.key) })
		fun nextAbove(order: Float) = puppet.drawables.filter { it.drawOrder > order && it.id.raw !in copies() }.minOfOrNull { it.drawOrder }

		expect("copies", copies() == mapOf(copy to brow, SeeThroughLayers.copyId(DrawableId(other)).raw to other)) { "copies: ${copies()}" }
		val made = drawable(copy)
		val next = nextAbove(drawable(hair).drawOrder)
		expect("structure", made.maskedBy == listOf(DrawableId(hair)) && made.opacity == drawable(brow).opacity * SeeThroughLayers.DEFAULT_OPACITY &&
			!made.isSelectable && made.parentDeformerId == drawable(brow).parentDeformerId && made.drawOrder > drawable(hair).drawOrder &&
			(next == null || made.drawOrder < next)) { "copy structure off" }
		val children = puppet.parts.single { part -> part.children.any { it is OrgChild.Drawable && it.id.raw == brow } }.children
		expect("part", children.indexOf(OrgChild.Drawable(DrawableId(copy))) == children.indexOf(OrgChild.Drawable(DrawableId(brow))) - 1) { "copy part position off" }
		val browY = puppet.parameters.first { it.id.raw.startsWith("ParamBrowL") }.id.raw
		expect("generated keyforms", motion(brow, browY, 1f) > 0.5 && abs(motion(copy, browY, 1f) - motion(brow, browY, 1f)) < 1e-3) { "copy did not follow brow" }

		for ((name, operation, request) in listOf(
			Triple("key the copy", "keyform_apply", req("changes" to listOf(mapOf("target" to "mesh:$copy", "key" to mapOf("ParamAngleX" to 0), "op" to "seed")))),
			Triple("fade the copy", "rig_edit_structure", req("edits" to listOf(mapOf("action" to "static", "kind" to "mesh", "id" to copy, "opacity" to 0.2)))),
			Triple("order the copy", "layer_draw_order", req("target" to "mesh:$copy", "order" to 900)),
		)) {
			val failure = WorkspaceFailure.from(refused(name, operation, request))
			expect(name, failure.code == "generated_copy" && failure.details["original"]?.jsonPrimitive?.content == brow) { "refused as ${failure.toJson()}" }
		}

		fun key() = (drawable(brow).geometryGrid?.axes.orEmpty().map { it.parameterId.raw } - "ParamFrown")
			.associateWith { id -> puppet.parameters.single { it.id.raw == id }.default } + ("ParamFrown" to 1f)
		edits("frown the brow on a new axis",
			"parameter_create" to req("parameter_id" to "ParamFrown", "name" to "Frown", "min" to 0, "max" to 1),
			"rig_deform" to req("changes" to listOf(mapOf("target" to "mesh:$brow", "key" to key(),
				"operations" to listOf(mapOf("type" to "translate", "delta" to listOf(0, 0.5)))))))
		edit("fade the brow on the axis", "keyform_apply", req("changes" to listOf(
			mapOf("target" to "mesh:$brow", "key" to key(), "op" to "set", "channels" to mapOf("opacity" to 0.4)))))
		fun follows(label: String, alpha: Float) {
			val pose = mapOf("ParamFrown" to 1f)
			expect(label, motion(brow, "ParamFrown", 1f) > 1.0 && bounds(copy, pose).contentEquals(bounds(brow, pose))) { "copy bounds diverged" }
			val faded = shown(pose).opacity[DrawableId(copy)]
			expect(label, faded != null && abs(faded - 0.4f * alpha) < 0.01f) { "copy opacity $faded" }
		}
		follows("hand edits", SeeThroughLayers.DEFAULT_OPACITY)

		val journal = now.document.rigEdits.authoringJournal
		edit("raise see-through opacity", "settings_update", req("changes" to mapOf("seeThroughOpacity" to 0.8)))
		expect("replayed", now.document.rigEdits.authoringJournal == journal) { "opacity change regenerated rig" }
		follows("opacity", 0.8f)
		reopen()
		follows("reopened", 0.8f)

		edit("export moc3 too", "settings_update", req("changes" to mapOf("exportMoc3" to true)))
		val moc3 = moc3()
		exportMatchesEditor(this, moc3)
		expect("moc3", moc3.drawables.single { it.id.raw == copy }.maskedBy == listOf(DrawableId(hair))) { "moc3 copy mask missing" }
		val cmo3 = export("cmo3").single { it.toString().endsWith(".cmo3") }
		val readBack = step("read the cmo3 back") { RigIrMapper.fromIr(Cmo3Import.fromModelSource(Cmo3.read(Files.readAllBytes(cmo3)).root as CModelSource)) }
		fun pairs(model: PuppetModel) = listOf(emptyMap(), mapOf(ParameterId("ParamFrown") to 1f))
			.map { pose -> RigDeformationEvaluator().evaluate(model, pose).opacity.let { it[DrawableId(copy)] to it[DrawableId(brow)] } }
		expect("cmo3", readBack.drawables.single { it.id.raw == copy }.maskedBy == listOf(DrawableId(hair)) &&
			pairs(readBack).all { (c, b) -> c != null && b != null && abs(c - 0.8f * b) < 1e-3 }) { "cmo3 copy mismatch" }

		val ir = RigIrCompiler.compile(now.model)
		expect("p2lrt", ir.meshes.single { it.id == copy }.maskedBy == listOf(hair)) { "compiled copy mask missing" }
		val p2lrt = export("p2lrt").single { it.toString().endsWith(".p2lrt") }
		P2lRuntime.load()?.let { runtime ->
			runtime.load(Files.readAllBytes(p2lrt)).close()
			NativeGeometryEvaluator(runtime).open(ir).use { native -> IrGeometryEvaluator.open(ir).use { editor ->
				for (pose in listOf(emptyMap(), mapOf("ParamFrown" to 1f), mapOf("ParamAngleX" to 30f))) {
					val a = editor.evaluate(pose).positions.getValue(copy); val b = native.evaluate(pose).positions.getValue(copy)
					expect("p2lrt", a.indices.maxOf { abs(a[it] - b[it]) } < 0.5f) { "native runtime diverged at $pose" }
				}
			} }
		}

		// Draw-order movement & settings toggle.
		edit("put bangs behind brows", "layer_draw_order", req("target" to "layer:front_hair", "order" to 5))
		expect("behind", copies().isEmpty()) { "copies with bangs behind brows" }
		edit("raise bangs", "layer_draw_order", req("target" to "layer:front_hair", "order" to 990))
		expect("raised", copy in copies() && drawable(copy).drawOrder > drawable(hair).drawOrder) { "copy did not follow raised bangs" }
		edit("turn copies off", "settings_update", req("changes" to mapOf("seeThroughBrows" to false)))
		expect("off", copies().isEmpty() && puppet.drawables.none { it.id.raw == copy }) { "copies remain" }

		// Legacy settings compatibility.
		val legacy = WorkspaceSettingsCodec.decode(JsonObject(WorkspaceSettingsCodec.encode(PipelineConfig()) - "seeThroughBrows" - "seeThroughEyes" - "seeThroughOpacity"))
		assertEquals(false, legacy.seeThroughBrows)
		assertEquals(false, legacy.seeThroughEyes)
		assertEquals(SeeThroughLayers.Settings.OFF, SeeThroughLayers.Settings.of(PipelineConfig(meshOnly = true)))
	}

	@Test fun eyesShowThroughAWindowInTheBangsByDefaultAndExport() = Studio.run(temp, Characters.eyed(legacyEyes = true), setOf(Studio.Check.REPLAY)) {
		val hair = mesh("front_hair")
		val whites = listOf(mesh("white_r"), mesh("white_l")); val lashes = listOf(mesh("lash_r"), mesh("lash_l"))
		val irides = listOf(mesh("iris_r"), mesh("iris_l")); val closes = listOf(mesh("close_r"), mesh("close_l"))
		val window = SeeThroughLayers.copyId(DrawableId(hair)).raw
		fun drawable(id: String) = puppet.drawables.single { it.id.raw == id }
		fun rig() = now.model.rig

		expect("default", now.model.config.seeThroughEyes) { "eyes not on by default" }
		fun opened(label: String) {
			expect(label, rig().seeThroughWindows.keys == setOf(hair) && rig().seeThroughWindows.getValue(hair).toSet() == (whites + lashes).toSet()) {
				"windows: ${rig().seeThroughWindows}" }
			val bang = drawable(hair); val copy = drawable(window)
			expect(label, bang.invertMask && bang.maskedBy.map { it.raw }.toSet() == (whites + lashes).toSet() &&
				!copy.invertMask && copy.maskedBy == bang.maskedBy && !copy.isSelectable &&
				copy.opacity == bang.opacity * (1f - now.model.config.seeThroughOpacity)) { "window structure off" }
			for (iris in irides) expect(label, drawable(iris).maskedBy.all { it.raw in whites } &&
				SeeThroughLayers.copyId(DrawableId(iris)).raw !in rig().seeThroughCopies) { "iris mask off" }
			for (close in closes) {
				val made = drawable(SeeThroughLayers.copyId(DrawableId(close)).raw)
				expect(label, made.maskedBy == listOf(DrawableId(hair)) && made.channelGrids[FormChannel.OPACITY] != null && made.drawOrder > copy.drawOrder) { "close copy off" }
			}
		}
		opened("default")
		expect("authored clean", rig().authoredMasksOf(drawable(hair)).let { it.maskedBy.isEmpty() && !it.invertMask }) { "window leaked to document" }
		val failure = WorkspaceFailure.from(refused("fade window copy", "rig_edit_structure",
			req("edits" to listOf(mapOf("action" to "static", "kind" to "mesh", "id" to window, "opacity" to 0.2)))))
		expect("refused", failure.code == "generated_copy" && failure.details["original"]?.jsonPrimitive?.content == hair) { "wrong refusal" }

		// Edge constraints on window creation (clipped bangs, older target, materialized header rules).
		val authored = now.model.authored.rig.puppet
		val candidates = rig().seeThrough.orEmpty()
		val settings = SeeThroughLayers.Settings.of(now.model.config)
		val clipped = authored.copy(drawables = authored.drawables.map { if (it.id.raw == hair) it.copy(maskedBy = listOf(DrawableId(mesh("face")))) else it })
		assertTrue(SeeThroughLayers.apply(clipped, candidates, settings.copy(compositeMasks = false)).windows.isEmpty())
		assertTrue(SeeThroughLayers.apply(authored, candidates, SeeThroughLayers.Settings.of(now.model.config.copy(runtimeTarget = RuntimeTarget.Cubism33))).windows.isEmpty())
		val stored = MaterializedRigCodec.encode(now.model.authored, "key")
		assertEquals(candidates, MaterializedRigCodec.decode(stored.header, stored.objects).authored.rig.seeThrough)
		assertEquals(null, MaterializedRigCodec.decode(JsonObject(stored.header - "see_through_rules"), stored.objects).authored.rig.seeThrough)

		// Opacity replay + moc3/cmo3/p2lrt export + toggle off/reopen/on.
		val journal = now.document.rigEdits.authoringJournal
		edit("raise see-through opacity", "settings_update", req("changes" to mapOf("seeThroughOpacity" to 0.8)))
		expect("replayed", now.document.rigEdits.authoringJournal == journal) { "opacity regenerated rig" }
		opened("opacity")
		edit("export moc3 too", "settings_update", req("changes" to mapOf("exportMoc3" to true)))
		val moc3 = moc3()
		exportMatchesEditor(this, moc3)
		expect("moc3", moc3.drawables.single { it.id.raw == hair }.invertMask && moc3.drawables.any { it.id.raw == window }) { "moc3 window missing" }
		val cmo3 = export("cmo3").single { it.toString().endsWith(".cmo3") }
		val readBack = step("read cmo3") { RigIrMapper.fromIr(Cmo3Import.fromModelSource(Cmo3.read(Files.readAllBytes(cmo3)).root as CModelSource)) }
		expect("cmo3", readBack.drawables.single { it.id.raw == hair }.invertMask && readBack.drawables.any { it.id.raw == window }) { "cmo3 window missing" }
		expect("p2lrt", RigIrCompiler.compile(now.model).meshes.single { it.id == hair }.invertMask) { "ir window missing" }

		edit("turn eyes off", "settings_update", req("changes" to mapOf("seeThroughEyes" to false)))
		expect("off", rig().seeThroughWindows.isEmpty() && drawable(hair).maskedBy.isEmpty() && puppet.drawables.none { it.id.raw == window }) { "eyes remained on" }
		reopen("reopen with eyes off")
		expect("off reopened", !now.model.config.seeThroughEyes && rig().seeThroughWindows.isEmpty()) { "eyes off did not survive reopen" }
		edit("turn eyes on", "settings_update", req("changes" to mapOf("seeThroughEyes" to true)))
		opened("on again")
	}

	@Test fun copiesAreMadeOnlyOfWhatIsThere() = Studio.run(temp, Characters.browed(), checks = emptySet()) {
		val hair = mesh("front_hair"); val brow = mesh("brow_l")
		val candidates = now.model.rig.seeThrough.orEmpty()
		assertEquals(setOf(brow, mesh("brow_r")), candidates.map { it.original }.toSet())
		val copies = now.model.rig.seeThroughCopies.keys
		val plain = puppet.copy(drawables = puppet.drawables.filter { it.id.raw !in copies })
		val settings = SeeThroughLayers.Settings.of(now.model.config)
		fun with(model: PuppetModel, id: String, change: (Drawable) -> Drawable) = model.copy(drawables = model.drawables.map { if (it.id.raw == id) change(it) else it })

		assertEquals(copies, SeeThroughLayers.apply(plain, candidates, settings).copies.keys)
		assertTrue(SeeThroughLayers.apply(with(plain, hair) { it.copy(isVisible = false) }, candidates, settings).copies.isEmpty())
		val noBrow = SeeThroughLayers.apply(plain.copy(drawables = plain.drawables.filter { it.id.raw != brow }), candidates, settings)
		assertEquals(listOf(SeeThroughLayers.Note(brow, SeeThroughLayers.DropReason.ORIGINAL_MISSING)), noBrow.notes)
		val taken = SeeThroughLayers.copyId(DrawableId(brow))
		val own = plain.drawables.single { it.id.raw == hair }.copy(id = taken, name = "own")
		val result = SeeThroughLayers.apply(plain.copy(drawables = plain.drawables + own), candidates, settings)
		assertEquals(own, result.model.drawables.single { it.id == taken })
		assertTrue(SeeThroughLayers.Note(brow, SeeThroughLayers.DropReason.ID_TAKEN) in result.notes)

		// Soft deletion compacts atlas and removes copy; refresh tracks uncommitted preview changes.
		val deleting = now.model.config.copy(deletedLayerIds = setOf("brow_l"), rigEdits = now.model.config.rigEdits.copy(
			authoringJournal = now.model.config.rigEdits.authoringJournal + kotlinx.serialization.json.buildJsonObject { put("op", io.github.psd2live.core.RigLayerDeletion.OP) }))
		val deleted = io.github.psd2live.core.RigLayerDeletion.preview(now.model, deleting)
		assertTrue(deleted.rig.puppet.drawables.none { it.id == taken } && "brow_l" !in deleted.atlas.placementByLayerId)
		val faded = with(puppet, brow) { it.copy(geometryGrid = null, opacity = 0.25f) }
		val previewed = SeeThroughLayers.refresh(faded, now.model).drawables.single { it.id == taken }
		assertEquals(0.25f * settings.opacity, previewed.opacity)
		assertTrue(SeeThroughLayers.refresh(puppet, now.model) === puppet)
		val report = io.github.psd2live.core.quality.GeneratedOverrideQuality.report(emptyList(), emptyList(), noBrow.notes.map { it.original to it.reason.wire })
		io.github.psd2live.application.validateOperationSchema(report, io.github.psd2live.application.WorkspaceQualitySchemas.generatedOverrides)
		assertEquals(3, inspect().getValue("quality").jsonObject.getValue("overrides").jsonObject.getValue("checks").jsonArray.size)
	}
}
