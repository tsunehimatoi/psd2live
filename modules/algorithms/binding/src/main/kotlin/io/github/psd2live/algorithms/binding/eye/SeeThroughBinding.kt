/** Pure feature-copy and inverted-mask see-through evaluation from captured bang coverage candidates. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.visibleMeshIds
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*

/** Pure feature-copy and inverted-mask evaluation from captured coverage candidates. */
class SeeThroughBinding(
    private val copyName: (String) -> String,
    private val checkpoint: () -> Unit = {},
) {
    data class Candidate(val original: String, val eyes: Boolean, val bangs: List<String>)
    enum class DropReason { ORIGINAL_MISSING, MASKS_MISSING, ID_TAKEN, BANGS_CLIPPED, TARGET_UNSUPPORTED }
    data class Note(val original: String, val reason: DropReason)
    data class Settings(val brows: Boolean, val eyes: Boolean, val opacity: Float, val drawOrderStep: Int, val invertedMasks: Boolean = true, val compositeMasks: Boolean = false) {
        val enabled get() = brows || eyes
    }
    class Result(val model: RigIR, val copies: Map<String, String>, val notes: List<Note>, val windows: Map<String, List<String>> = emptyMap())

	/**
	 * Whether eye part [original] shows through a window in its bangs rather than as a copy over them: it does unless it
	 * fades on its own (a closed-eye line), since a mask clips whatever the opacity of its mesh. One clipped by masks of
	 * its own (an iris by its white) shows through their window and needs none.
	 */
	private fun windowed(original: Mesh) = original.channels[Channel.OPACITY] == null

	/**
	 * [model] with what [settings] asks for of [candidates].
	 *
	 * A feature copy's masks are its bangs still in the model, shown, and drawn above the original at every keyform;
	 * with none it is not made. It draws just above the highest of them and below the next mesh, at its original's
	 * opacity (static and keyed) times [Settings.opacity], and lists just in front of its original in the original's
	 * part, so hiding or fading that part hides it too. Its parent, mesh, keyforms, blend shapes, colors and visibility
	 * are the original's; it cannot be picked on the canvas.
	 *
	 * A window opens in each such bang over an unclipped eye part: the bang is clipped inverted by every eye part it
	 * covers, and a copy of it clipped by them, at its opacity times one minus [Settings.opacity], draws just above it
	 * (below any feature copy over it) and lists just in front of it in its part. A bang with masks of its own keeps
	 * them on its drawable and applies the eye window on an isolated parent when the runtime supports composite masks.
	 */
	fun apply(
		model: RigIR, candidates: List<Candidate>, settings: Settings,
		idFor: (String) -> String, earlierCopies: Set<String> = emptySet(),
	): Result {
		if (!settings.enabled || candidates.isEmpty()) return Result(model, emptyMap(), emptyList())
		val byId = model.meshes.associateBy { it.id }
		val shown by lazy { model.visibleMeshIds() }
		val notes = ArrayList<Note>()
		val made = ArrayList<Pair<Mesh, Mesh>>()
		val halfStep = (settings.drawOrderStep / 2f).coerceAtLeast(0.5f)
		// Each bang to the eye parts it opens over, in candidate order.
		val windows = LinkedHashMap<String, LinkedHashSet<String>>()
		for (candidate in candidates) {
			checkpoint()
			if (if (candidate.eyes) !settings.eyes else !settings.brows) continue
			val original = byId[candidate.original] ?: run { notes += Note(candidate.original, DropReason.ORIGINAL_MISSING); continue }
			if (candidate.eyes && windowed(original)) {
				if (original.maskedBy.isNotEmpty()) continue
				if (candidate.bangs.none { it in byId }) { notes += Note(candidate.original, DropReason.MASKS_MISSING); continue }
				if (!settings.invertedMasks) { notes += Note(candidate.original, DropReason.TARGET_UNSUPPORTED); continue }
				val above = highestOrder(original)
				for (bang in candidate.bangs.mapNotNull(byId::get)) if (bang.id in shown && lowestOrder(bang) > above)
					windows.getOrPut(bang.id) { LinkedHashSet() } += original.id
				continue
			}
			val id = idFor(original.id)
			if (id in byId) { notes += Note(candidate.original, DropReason.ID_TAKEN); continue }
			if (candidate.bangs.none { it in byId }) { notes += Note(candidate.original, DropReason.MASKS_MISSING); continue }
			val (masks, order) = place(model, byId, shown, original, candidate.bangs, halfStep, earlierCopies) ?: continue
			made += copyOf(original, id, masks, order, settings.opacity) to original
		}
		val windowed = LinkedHashMap<String, Mesh>()
		val refused = LinkedHashMap<String, DropReason>()
		val wrappers = LinkedHashMap<String, Part>()
		val openedWindows = LinkedHashMap<String, List<String>>()
		val partIds = model.parts.mapTo(HashSet()) { it.id }
		for ((bangId, parts) in windows) {
			checkpoint()
			val bang = byId.getValue(bangId)
			val id = idFor(bang.id)
			val reason = when {
				(bang.maskedBy.isNotEmpty() || bang.invertMask) && !settings.compositeMasks -> DropReason.BANGS_CLIPPED
				id in byId -> DropReason.ID_TAKEN
				else -> null
			}
			if (reason != null) { parts.forEach { refused.putIfAbsent(it, reason) }; continue }
			val masks = parts.toList()
			val order = windowOrder(model, bang, halfStep, earlierCopies)
			if (bang.maskedBy.isNotEmpty() || bang.invertMask) {
				// A mask list is a union. Nest the old clip inside the new window to form an intersection.
				val outsideId = idFor("$bangId:window-outside")
				val insideId = idFor("$bangId:window-inside")
				if (outsideId == insideId || outsideId in partIds || insideId in partIds) {
					parts.forEach { refused.putIfAbsent(it, DropReason.ID_TAKEN) }; continue
				}
				partIds += outsideId; partIds += insideId
				val copy = copyOf(bang, id, bang.maskedBy, order, 1f - settings.opacity).copy(invertMask = bang.invertMask)
				wrappers[bang.id] = windowPart(bang, outsideId, masks, true)
				wrappers[id] = windowPart(copy, insideId, masks, false)
				windowed[bangId] = bang.copy(blend = ColorBlend.NORMAL, alphaBlend = AlphaBlend.OVER)
				made += copy.copy(blend = ColorBlend.NORMAL, alphaBlend = AlphaBlend.OVER) to bang
			} else {
				windowed[bangId] = bang.copy(maskedBy = masks, invertMask = true)
				made += copyOf(bang, id, masks, order, 1f - settings.opacity) to bang
			}
			openedWindows[bangId] = masks
		}
		// An eye part is reported only when no bang over it opened.
		val opened = openedWindows.values.flatten().toHashSet()
		refused.forEach { (part, reason) -> if (part !in opened) notes += Note(part, reason) }
		if (made.isEmpty()) return Result(model, emptyMap(), notes)
		val before = made.groupBy({ it.second.id }, { it.first.id })
		fun node(id: String): ChildRef = wrappers[id]?.let { ChildRef.PartRef(it.id) } ?: ChildRef.MeshRef(id)
		val placedIds = HashSet<String>()
		fun placed(children: List<ChildRef>) = children.flatMap { child ->
			if (child is ChildRef.MeshRef) {
				placedIds += child.id
				before[child.id].orEmpty().map(::node) + node(child.id)
			} else listOf(child)
		}
		val placedParts = model.parts.map { it.copy(children = placed(it.children)) }
		val placedRoot = placed(model.rootChildren)
		val orphaned = before.keys.filter { it !in placedIds }.flatMap { before[it].orEmpty().map(::node) + node(it) }
		val finished = model.copy(meshes = model.meshes.map { windowed[it.id] ?: it } + made.map { it.first },
			parts = placedParts + wrappers.values,
			rootChildren = placedRoot + orphaned).withDerivedRenderRoot()
		return Result(finished, made.associate { (copy, original) -> copy.id to original.id }, notes,
			openedWindows)
	}

	/**
	 * The draw order of the copy of windowed [bang]: above its highest order, half as far as a feature copy over it would
	 * draw, so the brows copied over the bangs stay in front of the window.
	 */
	private fun windowOrder(model: RigIR, bang: Mesh, halfStep: Float, copies: Set<String> = emptySet()): Float {
		val top = highestOrder(bang)
		val next = model.meshes.asSequence().filter { it.id != bang.id && it.id !in copies }.map(::lowestOrder).filter { it > top }.minOrNull()
		return (top + (if (next == null) halfStep else minOf(halfStep, (next - top) / 2f)) / 2f).coerceIn(0f, 1000f)
	}

	/**
	 * The masks of a copy of [original] among [bangs] - those present, shown and drawn above it at every keyform - and
	 * its draw order: [halfStep] above the highest of them, below the next mesh other than [copies]. Null when no bang
	 * qualifies.
	 */
	private fun place(model: RigIR, byId: Map<String, Mesh>, shown: Set<String>, original: Mesh, bangs: List<String>,
	                  halfStep: Float, copies: Set<String> = emptySet()): Pair<List<String>, Float>? {
		val above = highestOrder(original)
		val masks = bangs.mapNotNull(byId::get).filter { it.id in shown && lowestOrder(it) > above }
		if (masks.isEmpty()) return null
		val top = masks.maxOf(::highestOrder)
		val skipped = masks.mapTo(HashSet()) { it.id } + original.id
		val next = model.meshes.asSequence().filter { it.id !in skipped && it.id !in copies }.map(::lowestOrder).filter { it > top }.minOrNull()
		return masks.map { it.id } to (top + if (next == null) halfStep else minOf(halfStep, (next - top) / 2f)).coerceIn(0f, 1000f)
	}

	fun refresh(model: RigIR, previous: RigIR, copies: Map<String, String>, windows: Map<String, List<String>>,
	            candidates: List<Candidate>, settings: Settings): RigIR {
		if (copies.isEmpty() || model === previous) return model
		val before = previous.meshes.associateBy { it.id }
		val byId = model.meshes.associateBy { it.id }
		val bangs = candidates.associate { it.original to it.bangs }
		val wrappers = model.parts.filter { part -> part.groupMode == GroupMode.ISOLATED && part.children.size == 1 }
			.mapNotNull { part -> (part.children.single() as? ChildRef.MeshRef)?.let { it.id to part } }.toMap()
		val visible by lazy { model.visibleMeshIds() }
		val halfStep = (settings.drawOrderStep / 2f).coerceAtLeast(0.5f)
		var changed = false
		val meshes = model.meshes.mapNotNull { drawable ->
			val originalId = copies[drawable.id] ?: return@mapNotNull drawable
			if (drawable !== before[drawable.id]) return@mapNotNull drawable
			val original = byId[originalId] ?: run { changed = true; return@mapNotNull null }
			if (originalId in windows) {
				// The copy in a bang's window: its masks are the window's eye parts, which it follows by id.
				if (original === before[originalId]) return@mapNotNull drawable
				changed = true
				val nested = wrappers[drawable.id]?.composite?.maskedBy == windows[originalId]
				val masks = (if (nested) original.maskedBy else drawable.maskedBy).filter { it in byId }
				if (!nested && masks.isEmpty()) return@mapNotNull null
				val copy = copyOf(original, drawable.id, masks, windowOrder(model, original, halfStep, copies.keys), 1f - settings.opacity)
				return@mapNotNull if (nested) copy.copy(invertMask = original.invertMask) else copy
			}
			val near = bangs[originalId] ?: drawable.maskedBy
			if (original === before[originalId] && near.all { byId[it] === before[it] }) return@mapNotNull drawable
			changed = true
			val (masks, order) = place(model, byId, visible, original, near, halfStep, copies.keys) ?: return@mapNotNull null
			copyOf(original, drawable.id, masks, order, settings.opacity)
		}
		if (!changed) return model
		val kept = meshes.mapTo(HashSet()) { it.id }
		fun live(children: List<ChildRef>) = children.filter { it !is ChildRef.MeshRef || it.id in kept }
		val refreshedById = meshes.associateBy { it.id }
		val previousParts = previous.parts.associateBy { it.id }
		val refreshedParts = model.parts.map { part ->
			val child = (part.children.singleOrNull() as? ChildRef.MeshRef)?.id
			val originalId = copies[child] ?: child
			val drawable = refreshedById[child]
			if (drawable != null && originalId in windows && wrappers[child] === part &&
				part === previousParts[part.id] && part.composite.maskedBy == windows[originalId]) {
				val fresh = windowPart(drawable, part.id, part.composite.maskedBy, part.composite.invertMask)
				part.copy(channels = fresh.channels, drawOrder = fresh.drawOrder, shapes = fresh.shapes)
			} else part.copy(children = live(part.children))
		}
		return model.copy(meshes = meshes, parts = refreshedParts,
			rootChildren = live(model.rootChildren)).withDerivedRenderRoot()
	}

	private fun windowPart(drawable: Mesh, id: String, masks: List<String>, inverted: Boolean): Part {
		val order = drawable.channels[Channel.DRAW_ORDER] ?: KeyGrid.single(ChannelValue.Scalar(drawable.drawOrder) as ChannelValue)
		return Part(id = id, name = copyName(drawable.name), children = listOf(ChildRef.MeshRef(drawable.id)),
			groupMode = GroupMode.ISOLATED, drawOrder = drawable.drawOrder.toInt(),
			channels = mapOf(Channel.DRAW_ORDER to order),
			composite = Composite(blend = drawable.blend, alphaBlend = drawable.alphaBlend,
				maskedBy = masks, invertMask = inverted),
			shapes = drawable.shapes.map { shape -> BlendBinding(shape.parameter, shape.keys,
				shape.neutralIndex, shape.shapes.map { it?.let { form -> partShape(form.drawOrder) } }, shape.limits) })
	}

	private fun copyOf(original: Mesh, id: String, masks: List<String>, order: Float, alpha: Float): Mesh {
		val tracks = LinkedHashMap(original.channels)
		tracks.remove(Channel.DRAW_ORDER)
		tracks[Channel.OPACITY]?.let { tracks[Channel.OPACITY] = scaled(it, alpha) }
		return original.copy(id = id, name = copyName(original.name), maskedBy = masks, invertMask = false,
			channels = tracks, drawOrder = order,
			opacity = original.opacity * alpha, selectable = false, textureSource = original.textureSource ?: original.id,
			shapes = shapes(original, order, alpha), userData = "")
	}

	private fun shapes(original: Mesh, order: Float, alpha: Float) = original.shapes.map { binding ->
		binding.copy(shapes = binding.shapes.map { form -> form?.let { MeshShape(it.deltas, order, it.opacity * alpha, it.multiply, it.screen) } })
	}

	private fun scaled(track: KeyGrid<ChannelValue>, alpha: Float): KeyGrid<ChannelValue> = KeyGrid(track.axes,
		track.cells.map { cell -> KeyCell(cell.coordinate, (cell.form as? ChannelValue.Scalar)?.let { ChannelValue.Scalar(it.value * alpha) } ?: cell.form) })

	private fun orders(drawable: Mesh): List<Float> =
		drawable.channels[Channel.DRAW_ORDER]?.cells?.mapNotNull { (it.form as? ChannelValue.Scalar)?.value }?.takeIf { it.isNotEmpty() }
			?: listOf(drawable.drawOrder)

	/** The highest draw order [drawable] takes at any keyform. */
	private fun highestOrder(drawable: Mesh) = orders(drawable).max()

	/** The lowest draw order [drawable] takes at any keyform. */
	private fun lowestOrder(drawable: Mesh) = orders(drawable).min()

}
