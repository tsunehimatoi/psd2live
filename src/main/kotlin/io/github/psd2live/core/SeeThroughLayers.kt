package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.document.RuntimeFeature
import io.github.psd2live.rig.model.withDerivedRenderRoot

/**
 * Anime-style features showing through the bangs, the two usual Live2D setups for it.
 *
 * - A feature copy: a copy of each eyebrow (and each closed-eye line, or any eye part that fades) drawn just above the
 *   front hair at partial opacity and clipped to it, so the feature reads through the hair while the original keeps its
 *   place under it - duplicate the art mesh, raise its draw order above the bangs, clip it with the bang meshes' ids and
 *   lower its opacity.
 * - A window in the bangs, for the eyes: each bang over an eye is clipped inverted by the eye's whites and lashes (and
 *   an iris no white clips), and a copy of the bang clipped by them draws in its place at the remaining opacity. The eye
 *   underneath stays whole - irides and highlights clipped by their whites show as they are, which a copy over the bangs
 *   cannot do with one mask list: clipping masks only add up. On runtimes with offscreen drawing, a bang
 *   that already has a mask retains it inside an isolated part carrying the additional eye mask.
 *
 * Two stages. The base rig records the [Candidate]s - each brow or eye part whose bangs cover it at rest, with those
 * bangs - in [BuiltRig.seeThrough], whatever the settings say. The finished rig ([apply]), after the journal, the
 * generators, the generated overrides, layer visibility and draw-order overrides, makes what the [Settings] ask for out
 * of the meshes as they are then: so a copy follows every deformer, keyform, edit and override of its original, takes
 * its masks from the bangs still drawn above the feature and its draw order from where those bangs are now, and the
 * settings change it without regenerating. Neither the copies nor a bang's window are in the authored rig: nothing
 * edits them ([WorkspaceGeneratedCopyEdit]); [BuiltRig.seeThroughCopies] names the copies and
 * [BuiltRig.seeThroughWindows] the windowed bangs, never their ids alone.
 */
object SeeThroughLayers {
	/** Appended to the original's id: the copy's id, fixed for every build. */
	const val SUFFIX = "_SeeThrough"
	const val DEFAULT_OPACITY = io.github.psd2live.document.SeeThroughDefaults.DEFAULT_OPACITY
	val OPACITY_RANGE = io.github.psd2live.document.SeeThroughDefaults.OPACITY_RANGE

	fun copyId(original: DrawableId) = DrawableId(original.raw + SUFFIX)

	/**
	 * What the base records as candidates. Version 3 respects authored brow covers. A stored rig recording other rules
	 * is regenerated ([MaterializedRigCodec]).
	 */
	const val CANDIDATE_RULES = 3

	/** A feature the bangs cover at rest, as the base rig found it: [eyes] for a part of an eye, else a brow. */
	data class Candidate(val original: String, val eyes: Boolean, val bangs: List<String>)

	/** Why a recorded candidate made no copy although the settings ask for it. */
	enum class DropReason(val wire: String) {
		/** The original is gone: deleted, split or replaced since the base found it. */
		ORIGINAL_MISSING("original_missing"),
		/** Every bang mesh the base found over it is gone. */
		MASKS_MISSING("masks_missing"),
		/** Another mesh already has the copy's id. */
		ID_TAKEN("id_taken"),
		/** Every bang over the eye has its own clipping, and the runtime cannot intersect it with the window. */
		BANGS_CLIPPED("bangs_clipped"),
		/** The document's runtime target has no inverted masks, which a window in the bangs needs. */
		TARGET_UNSUPPORTED("target_unsupported"),
	}

	data class Note(val original: String, val reason: DropReason)

	/**
	 * What the document asks for: brows and eyes, their opacity, the gap between generated draw orders, and whether the
	 * runtime target has [invertedMasks] and [compositeMasks] for windows over already clipped bangs.
	 */
	data class Settings(val brows: Boolean, val eyes: Boolean, val opacity: Float, val drawOrderStep: Int, val invertedMasks: Boolean = true, val compositeMasks: Boolean = false) {
		val enabled get() = brows || eyes

		companion object {
			val OFF = Settings(brows = false, eyes = false, opacity = DEFAULT_OPACITY, drawOrderStep = DRAW_ORDER_STEP)

			/** [config]'s settings; an imported or mesh-only model has no copies. */
			fun of(config: PipelineConfig): Settings =
				if (config.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL || config.meshOnly) OFF
				else Settings(config.seeThroughBrows, config.seeThroughEyes, config.seeThroughOpacity.coerceIn(OPACITY_RANGE), config.drawOrderStep,
					config.runtimeTarget.supports(RuntimeFeature.ReversedMask), compositeMasks = true)
		}
	}

	/**
	 * [config] making no copies: for the builds a generation step reads as rig data (the meshes, ids and bindings it
	 * migrates or records), never shows - the copies are made again when the result is.
	 */
	fun withoutCopies(config: PipelineConfig) = if (!config.seeThroughBrows && !config.seeThroughEyes) config
		else config.copy(seeThroughBrows = false, seeThroughEyes = false)

	/**
	 * The finished model, the copies it holds (copy id to original id), the bangs it windows (bang id to the eye parts
	 * clipping it inverted) and the candidates that made nothing.
	 */
	class Result(val model: PuppetModel, val copies: Map<String, String>, val notes: List<Note>, val windows: Map<String, List<String>> = emptyMap())

	private val BROWS = setOf(SemanticTag.EYEBROW)
	/** Every part of an eye: whites, irides with their highlights, lashes and closed-eye lines. */
	private val EYES = setOf(SemanticTag.EYEWHITE, SemanticTag.IRIDES, SemanticTag.EYELASH, SemanticTag.EYE_CLOSE)

	/**
	 * Every brow and eye part of [model] that front hair art reaches over at rest, with those bangs: [layerOf] gives
	 * each head drawable's layer (null for any other). The source order identifies existing painted brow covers. Live
	 * draw orders for the generated copies are read when they are made, after the user's edits.
	 */
	fun candidates(model: PuppetModel, alphaThreshold: Int, sourceGroups: List<SourceGroup> = emptyList(),
	               layerOf: (DrawableId) -> ClassifiedLayer?): List<Candidate> {
		val layers = model.drawables.mapNotNull { drawable -> layerOf(drawable.id)?.let { drawable.id to it } }
		val bangs = layers.filter { (_, layer) -> layer.semantic.tag == SemanticTag.FRONT_HAIR && layer.semantic.role != PartRole.SHADOW }
		if (bangs.isEmpty()) return emptyList()
		val hiddenGroups = sourceGroups.filter { !it.visible || it.opacity <= 0f }.mapTo(hashSetOf()) { it.path }
		fun hiddenByGroup(path: String) = generateSequence(path) { current ->
			current.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
		}.any { it in hiddenGroups }
		val authoredCovers = layers.map { it.second }.filter { layer ->
			layer.semantic.tag in BROWS && layer.source.visible && layer.source.opacity > 0f &&
				layer.semantic.type == LayerType.PRESET && PartRoles.isAuthoredBrowCover(layer.source.name) &&
				!hiddenByGroup(layer.source.groupPath)
		}.groupBy { it.semantic.side }
		return layers.mapNotNull { (id, layer) ->
			val tag = layer.semantic.tag
			if ((tag !in BROWS && tag !in EYES) || layer.opaquePixels <= 0) return@mapNotNull null
			if (layer.semantic.role == PartRole.EYE_DETAIL) return@mapNotNull null
			if (tag in BROWS && (layer.semantic.role != null || PartRoles.isAuthoredBrowCover(layer.source.name))) return@mapNotNull null
			val reach = layer.bounds.let { it.copy(top = it.top - it.height * 0.5f, bottom = it.bottom + it.height * 0.5f) }
			val coversOnSide = if (tag in BROWS) authoredCovers[layer.semantic.side].orEmpty() else emptyList()
			val covering = bangs.filter { (_, hair) ->
				covers(hair, reach, alphaThreshold) && coversOnSide.none { cover ->
					cover.source.order < hair.source.order && cover.source.order < layer.source.order &&
						covers(cover, layer.bounds, alphaThreshold)
				}
			}.map { it.first.raw }
			if (covering.isEmpty()) null else Candidate(id.raw, tag in EYES, covering)
		}
	}

    private fun kernel() = io.github.psd2live.algorithms.binding.SeeThroughBinding(copyName = { name -> tr("model.drawable.seeThrough", name) })
    private fun Candidate.captured() = io.github.psd2live.algorithms.binding.SeeThroughBinding.Candidate(original, eyes, bangs)
    private fun Settings.captured() = io.github.psd2live.algorithms.binding.SeeThroughBinding.Settings(brows, eyes, opacity, drawOrderStep, invertedMasks, compositeMasks)

    fun apply(model: PuppetModel, candidates: List<Candidate>, settings: Settings,
              idFor: (DrawableId) -> DrawableId = ::copyId, earlierCopies: Set<String> = emptySet()): Result {
        val baseIr = RigIrMapper.toIr(model)
        val result = kernel().apply(baseIr, candidates.map { it.captured() }, settings.captured(), { idFor(DrawableId(it)).raw }, earlierCopies)
        if (result.model === baseIr) {
            return Result(model, result.copies, result.notes.map { Note(it.original, DropReason.valueOf(it.reason.name)) }, result.windows)
        }
        val baseMeshes = baseIr.meshes.associateBy { it.id }
        val resultMeshes = result.model.meshes.associateBy { it.id }
        val origDrawables = model.drawables.associateBy { it.id.raw }
        val converted = RigIrMapper.fromIr(result.model)
        val preservedDrawables = converted.drawables.map { d ->
            val id = d.id.raw
            if (resultMeshes[id] === baseMeshes[id]) origDrawables[id] ?: d else d
        }
        val sameAdv = result.model.advanced === baseIr.advanced
        val preservedModel = converted.copy(
            parameters = if (result.model.parameters === baseIr.parameters) model.parameters else converted.parameters,
            deformers = if (result.model.deformers === baseIr.deformers) model.deformers else converted.deformers,
            drawables = preservedDrawables,
            glues = if (result.model.glues === baseIr.glues) model.glues else converted.glues,
            bones = if (sameAdv) model.bones else converted.bones,
            deformPaths = if (sameAdv) model.deformPaths else converted.deformPaths,
            vertexGroups = if (sameAdv) model.vertexGroups else converted.vertexGroups,
            surfaceSlices = if (sameAdv) model.surfaceSlices else converted.surfaceSlices,
        )
        return Result(preservedModel, result.copies, result.notes.map { Note(it.original, DropReason.valueOf(it.reason.name)) }, result.windows)
    }

    fun refresh(model: PuppetModel, shown: RigPreviewModel?): PuppetModel {
        if (shown == null || model === shown.rig.puppet) return model
        val copies = shown.rig.seeThroughCopies
        if (copies.isEmpty()) return model
        val previousPuppet = shown.rig.puppet
        val beforeById = previousPuppet.drawables.associateBy { it.id.raw }
        val currentById = model.drawables.associateBy { it.id.raw }
        val windows = shown.rig.seeThroughWindows
        val candidateBangs = shown.rig.seeThrough.orEmpty().associate { it.original to it.bangs }
        var needsRefresh = false
        for ((copyId, originalId) in copies) {
            val copyDrawable = currentById[copyId] ?: continue
            if (copyDrawable !== beforeById[copyId]) continue
            val original = currentById[originalId]
            if (original == null) {
                needsRefresh = true
                break
            }
            if (originalId in windows) {
                if (original !== beforeById[originalId]) {
                    needsRefresh = true
                    break
                }
            } else {
                val near = candidateBangs[originalId] ?: copyDrawable.maskedBy.map { it.raw }
                if (original !== beforeById[originalId] || near.any { currentById[it] !== beforeById[it] }) {
                    needsRefresh = true
                    break
                }
            }
        }
        if (!needsRefresh) return model
        val current = RigIrMapper.toIr(model)
        val previous = RigIrMapper.toIr(previousPuppet)
        val previousMeshes = previous.meshes.associateBy { it.id }
        val alignedCurrent = current.copy(meshes = current.meshes.map { mesh ->
            if (currentById[mesh.id] === beforeById[mesh.id]) previousMeshes[mesh.id] ?: mesh else mesh
        })
        val refreshed = kernel().refresh(alignedCurrent, previous, copies,
            windows, shown.rig.seeThrough.orEmpty().map { it.captured() }, Settings.of(shown.config).captured())
        if (refreshed === alignedCurrent) return model
        val refreshedMeshes = refreshed.meshes.associateBy { it.id }
        val alignedMeshes = alignedCurrent.meshes.associateBy { it.id }
        val converted = RigIrMapper.fromIr(refreshed)
        return converted.copy(drawables = converted.drawables.map { d ->
            val id = d.id.raw
            if (refreshedMeshes[id] === alignedMeshes[id]) currentById[id] ?: d else d
        })
    }

	/**
	 * Whether [hair]'s art covers any of [reach] at rest: some of its pixels there are above [threshold]. Its box alone
	 * would say yes for bangs swept aside, whose copies would only cost a mask.
	 */
	private fun covers(hair: ClassifiedLayer, reach: Bounds, threshold: Int): Boolean {
		val box = hair.bounds
		if (box.left >= reach.right || reach.left >= box.right || box.top >= reach.bottom || reach.top >= box.bottom) return false
		val layer = hair.source
		val raster = layer.raster
		if (raster.width <= 0 || raster.height <= 0 || layer.bounds.width <= 0 || layer.bounds.height <= 0) return false
		// The raster spans the layer's rectangle at its own resolution.
		val sx = raster.width / layer.bounds.width.toFloat(); val sy = raster.height / layer.bounds.height.toFloat()
		val x0 = ((reach.left - layer.bounds.left) * sx).toInt().coerceIn(0, raster.width)
		val x1 = kotlin.math.ceil((reach.right - layer.bounds.left) * sx).toInt().coerceIn(0, raster.width)
		val y0 = ((reach.top - layer.bounds.top) * sy).toInt().coerceIn(0, raster.height)
		val y1 = kotlin.math.ceil((reach.bottom - layer.bounds.top) * sy).toInt().coerceIn(0, raster.height)
		for (y in y0 until y1) for (x in x0 until x1)
			if ((raster.rgba[(y * raster.width + x) * 4 + 3].toInt() and 0xff) > threshold) return true
		return false
	}
}

/**
 * [this] with the copies over the bangs and the windows in them [settings] asks for made from its finished puppet
 * ([SeeThroughLayers.apply]), the copies on their originals' pages. A rig whose base recorded no candidates (an imported
 * one) is returned as it is.
 */
internal fun BuiltRig.withSeeThrough(settings: SeeThroughLayers.Settings): BuiltRig {
	val candidates = seeThrough.orEmpty()
	if (candidates.isEmpty() || !settings.enabled) return if (seeThroughCopies.isEmpty() && seeThroughNotes.isEmpty() && seeThroughWindows.isEmpty()) this
		else copy(seeThroughCopies = emptyMap(), seeThroughNotes = emptyList(), seeThroughWindows = emptyMap())
	val result = SeeThroughLayers.apply(puppet, candidates, settings)
	val pages = if (result.copies.isEmpty()) pageByDrawableId
		else pageByDrawableId + result.copies.mapNotNull { (copy, original) -> pageByDrawableId[original]?.let { copy to it } }
	return copy(puppet = result.model, pageByDrawableId = pages, seeThroughCopies = result.copies, seeThroughNotes = result.notes,
		seeThroughWindows = result.windows)
}

/**
 * [this] after meshes left its puppet (a soft layer deletion), whose mask lists no longer name them: a windowed bang
 * none of whose eye parts remain is unclipped again and its copy goes, as with no masks it would draw all over it.
 */
internal fun BuiltRig.withSeeThroughWindowsPruned(): BuiltRig {
	if (seeThroughWindows.isEmpty()) return this
	val present = puppet.drawables.mapTo(HashSet()) { it.id.raw }
	val kept = seeThroughWindows.filterKeys { it in present }.mapValues { (_, parts) -> parts.filter { it in present } }.filterValues { it.isNotEmpty() }
	if (kept == seeThroughWindows) return this
	val closed = seeThroughWindows.keys - kept.keys
	val copies = seeThroughCopies.filterValues { it in closed }.keys
	val drawables = puppet.drawables.filter { it.id.raw !in copies }
		.map { if (it.id.raw in closed) it.copy(maskedBy = emptyList(), invertMask = false) else it }
	fun live(children: List<OrgChild>) = children.filter { it !is OrgChild.Drawable || it.id.raw !in copies }
	return copy(puppet = puppet.copy(drawables = drawables, parts = puppet.parts.map { it.copy(children = live(it.children)) },
		rootChildren = live(puppet.rootChildren)).withDerivedRenderRoot(), pageByDrawableId = pageByDrawableId - copies,
		seeThroughCopies = seeThroughCopies - copies, seeThroughWindows = kept)
}

/**
 * [drawable] with the masks its document gives it: a bang the finished rig windows ([BuiltRig.seeThroughWindows])
 * without the window's inverted masks, which the authored bang never had - what an editor shows and edits from.
 */
fun BuiltRig.authoredMasksOf(drawable: Drawable): Drawable =
	if (drawable.id.raw in seeThroughWindows) drawable.copy(maskedBy = emptyList(), invertMask = false) else drawable
