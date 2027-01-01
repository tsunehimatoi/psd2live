/**
 * Process-wide bake and per-mesh skin caches for [SkeletonRig].
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.document.BoneAttachment
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.SkeletonBakeMemo
import io.github.psd2live.document.SkeletonBone
import io.github.psd2live.document.SkeletonSampling
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.document.SkeletonStoredBake
import io.github.psd2live.document.SkeletonWeightMap
import io.github.psd2live.format.compile.document.ContentHash
import io.github.psd2live.format.compile.document.GenerationCache
import io.github.psd2live.format.model.Deformer as IrDeformer
import io.github.psd2live.format.model.Mesh as IrMesh
import io.github.psd2live.i18n.I18n
import io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetAtlas
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RenderGroup
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.rig.model.withDerivedRenderRoot
import java.lang.ref.WeakReference

internal object SkeletonBakeCache {
	/**
	 * Baked skeletons by the content hash of what the bake reads. Skinning takes seconds on a full figure while
	 * hashing its inputs takes milliseconds, so a rebuild with an unchanged skeleton and base rig - an undo, a
	 * history checkout, an export after the preview, a classification change elsewhere and back - reuses the bake.
	 *
	 * What the bake reads ([BakeInputs]): the meshes the bones bind; the deformers it hangs bones, warps and
	 * meshes from (the body, breath, lean and legs warps, the head rotation, the bones' own ids and the parents
	 * of the bound meshes) with all their ancestors; the parameters, parts, glues and parameter tree; and of
	 * every other deformer and drawable only its id, kind, order and parent - the torso warp adopts what hangs
	 * on its host. The atlas, the source files and the deform paths it neither reads nor writes, and of the
	 * hand-edited topology only the bound meshes matter. The key holds exactly that.
	 *
	 * A hit with a different base takes everything the key leaves out from the new base: the unread deformers
	 * and drawables (re-parented as the bake re-parented them), the atlas, the sources and the paths, and the
	 * draw order is derived again - what [SkeletonRig.apply] makes of the new base. A bake that changed an unread
	 * object any other way is kept only for a base whose whole IR matches. Rigs are large; only the last few are kept.
	 */
	private class BakeInputs(val drawables: Set<DrawableId>, val deformers: Set<DeformerId>)

	private class Bake(
		/** The base it was baked on; null for a bake read back from a project's head cache. */
		val base: PuppetModel?,
		val output: PuppetModel,
		val inputs: BakeInputs,
		/** The base's deformers the narrowed key leaves out: a hit takes them from the new base. */
		val unread: Set<DeformerId>,
		/** Unread drawables and deformers the bake moved under another deformer, and that deformer. */
		val reparentedDrawables: Map<DrawableId, DeformerId?>,
		val reparentedDeformers: Map<DeformerId, DeformerId?>,
		/** The full IR hash of [base] when the bake changed something the narrowed key leaves out; null otherwise. */
		val exact: String?,
		/** The skeleton definition baked, as JSON text, to find the bake of a document's skeleton. */
		val spec: String,
	)

	/** A computed [cacheKey]: [base] by identity, every other input by value. Models are immutable. */
	private class KeyMemo(val base: WeakReference<PuppetModel>, val inputs: List<Any?>, val key: String)

	private const val CACHE_CAPACITY = 4
	private const val KEY_MEMOS = 8

	/** Version of [skinKey]; raise it whenever [skinDrawable] or what the key covers changes. */
	private const val SKIN_VERSION = "skin-4"
	private const val SKIN_CAPACITY = 128

	private val bakes = object : LinkedHashMap<String, Bake>(16, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bake>?): Boolean = size > CACHE_CAPACITY
	}
	private var hits = 0
	private var misses = 0
	private val keys = ArrayList<KeyMemo>()

	val skins = GenerationCache<SkeletonRig.Skin>(SKIN_CAPACITY)

	/** How often the cache was cleared: a cache of rigs holding bakes keys by it, so clearing reaches them too. */
	@Volatile
	var clears = 0
		private set

	val cacheHits: Int get() = synchronized(bakes) { hits }
	val cacheMisses: Int get() = synchronized(bakes) { misses }
	val skinCacheHits: Int get() = synchronized(skins) { skins.hits }
	val skinCacheMisses: Int get() = synchronized(skins) { skins.misses }

	init {
		SkeletonBakeMemo.exporter = ::storedBakeForJson
		SkeletonBakeMemo.seeder = ::seed
		SkeletonBakeMemo.drainPending().forEach(::seed)
	}

	/** Ensures `init` has registered the memo hooks with [SkeletonBakeMemo]. */
	fun ensureInitialized() = Unit

	/**
	 * Marks the bake under [key] most recently used, as a hit would: a caller that reuses a rig with that bake
	 * without asking again (the rig builder's stage cache) keeps it the one [storedBake] hands a saved project.
	 */
	fun touch(key: String) { synchronized(bakes) { val _ = bakes[key] } }

	/** [SkeletonRig.apply] through the bake cache. The key covers every input the bake reads, including the names' language. */
	fun generate(
		base: PuppetModel,
		spec: SkeletonSpec,
		frame: Bounds,
		lockedTopology: Set<String> = emptySet(),
		stance: BodyStance? = null,
		canvasSkinned: Set<String> = emptySet(),
		onBakeKey: (String) -> Unit = {},
	): PuppetModel {
		if (!spec.enabled || !spec.attachment.available(base) || SkeletonRig.limbBones(spec).isEmpty()) return base
		val inputs = bakeInputs(base, spec)
		val key = RigBuildProfile.stage("skeleton: key") { keyOf(base, spec, frame, lockedTopology, stance, inputs, canvasSkinned) }
		onBakeKey(key)
		synchronized(bakes) {
			val cached = bakes[key]
			if (cached != null && (cached.exact == null || cached.exact == RigBuildProfile.stage("skeleton: exact hash") { fullHash(base) })) {
				hits++
				return if (cached.base === base) cached.output else rebased(cached, base)
			}
			misses++
		}
		val output = RigBuildProfile.stage("skeleton: bake") { SkeletonRig.apply(base, spec, frame, lockedTopology, stance, canvasSkinned) }
		val bake = RigBuildProfile.stage("skeleton: record") { recordBake(base, output, inputs, spec.toJson().toString()) }
		synchronized(bakes) { bakes[key] = bake }
		return output
	}

	private fun bakeInputs(base: PuppetModel, spec: SkeletonSpec): BakeInputs {
		val bones = SkeletonRig.limbBones(spec)
		val drawables = bones.flatMapTo(HashSet()) { bone -> bone.drawableIds.map(::DrawableId) }
		val roots = hashSetOf(
			SkeletonRig.bodyId, SkeletonRig.breathId, SkeletonRig.headRotationId, SkeletonRig.torsoWarpId,
			DeformerId(BodyStance.legsWarpId), DeformerId(BodyStance.leanWarpId),
		)
		(spec.attachment as? BoneAttachment.DeformerAnchor)?.let { roots += DeformerId(it.id) }
		for (bone in bones) {
			roots += DeformerId(bone.deformerId)
			roots += DeformerId(bone.deformerId + "Stance")
		}
		for (drawable in base.drawables) if (drawable.id in drawables) drawable.parentDeformerId?.let(roots::add)
		val byId = base.deformers.associateBy { it.id }
		val deformers = HashSet<DeformerId>()
		for (root in roots) {
			var next: DeformerId? = root
			while (next != null && deformers.add(next)) next = byId[next]?.parent
		}
		return BakeInputs(drawables, deformers)
	}

	/**
	 * [cacheKey], computed once per base instance and inputs: hashing the base's IR is most of a cache hit's cost,
	 * and a rebuild that reuses its base rig (the rig builder's stage cache) or a second build of one commit asks again.
	 */
	private fun keyOf(
		base: PuppetModel, spec: SkeletonSpec, frame: Bounds, lockedTopology: Set<String>, stance: BodyStance?,
		inputs: BakeInputs, canvasSkinned: Set<String>,
	): String {
		val values = listOf(spec, frame, lockedTopology, stance?.contentKey, canvasSkinned, I18n.currentLanguage.tag)
		synchronized(keys) {
			val index = keys.indexOfFirst { it.base.get() === base && it.inputs == values }
			if (index >= 0) return keys.removeAt(index).also { keys.add(0, it) }.key
		}
		val key = cacheKey(base, spec, frame, lockedTopology, stance, inputs, canvasSkinned)
		synchronized(keys) {
			keys.add(0, KeyMemo(WeakReference(base), values, key))
			keys.removeAll { it.base.get() == null }
			while (keys.size > KEY_MEMOS) keys.removeAt(keys.size - 1)
		}
		return key
	}

	private fun cacheKey(
		base: PuppetModel, spec: SkeletonSpec, frame: Bounds, lockedTopology: Set<String>, stance: BodyStance?,
		inputs: BakeInputs, canvasSkinned: Set<String>,
	): String {
		val read = base.copy(
			drawables = base.drawables.filter { it.id in inputs.drawables },
			deformers = base.deformers.filter { it.id in inputs.deformers },
			atlas = PuppetAtlas.Empty, sources = emptyList(), deformPaths = emptyList(),
			renderRoot = RenderGroup(null, DEFAULT_DRAW_ORDER, emptyList()),
		)
		return ContentHash.of(
			SkeletonRig.BAKE_VERSION, RigIrMapper.toIr(read),
			base.deformers.map { Triple(it.id.raw, it.parent?.raw, it.javaClass.simpleName) },
			base.drawables.map { it.id.raw to it.parentDeformerId?.raw }, spec.toJson(), frame,
			lockedTopology.filter { DrawableId(it) in inputs.drawables }.sorted(), stance?.contentKey, I18n.currentLanguage.tag,
			// Only when there are any, so the key of every other bake stays what it was.
			*listOfNotNull(canvasSkinned.filter { DrawableId(it) in inputs.drawables }.sorted().takeIf { it.isNotEmpty() }).toTypedArray(),
		)
	}

	private fun fullHash(model: PuppetModel) = ContentHash.of(RigIrMapper.toIr(model))

	/** [deformer] hung from [parent]; null for a kind that has no parent to change. */
	private fun withParent(deformer: Deformer, parent: DeformerId?): Deformer? = when (deformer) {
		is Deformer.Warp -> deformer.copy(parent = parent)
		is Deformer.Rotation -> deformer.copy(parent = parent)
	}

	/** What the bake did to the objects the narrowed key leaves out, so a later base can take their place. */
	private fun recordBake(base: PuppetModel, output: PuppetModel, inputs: BakeInputs, spec: String): Bake {
		val drawablesBefore = base.drawables.associateBy { it.id }
		val deformersBefore = base.deformers.associateBy { it.id }
		val reparentedDrawables = HashMap<DrawableId, DeformerId?>()
		val reparentedDeformers = HashMap<DeformerId, DeformerId?>()
		var narrow = output.atlas === base.atlas && output.sources === base.sources && output.deformPaths === base.deformPaths &&
			output.drawables.filter { it.id !in inputs.drawables }.map { it.id } == base.drawables.filter { it.id !in inputs.drawables }.map { it.id }
		if (narrow) for (drawable in output.drawables) {
			if (drawable.id in inputs.drawables) continue
			val old = drawablesBefore.getValue(drawable.id)
			if (drawable === old) continue
			if (drawable != old.copy(parentDeformerId = drawable.parentDeformerId)) { narrow = false; break }
			reparentedDrawables[drawable.id] = drawable.parentDeformerId
		}
		if (narrow) for (deformer in output.deformers) {
			// A deformer the base lacked is the bake's own, made from what the key holds.
			if (deformer.id in inputs.deformers) continue
			val old = deformersBefore[deformer.id] ?: continue
			if (deformer === old) continue
			if (deformer.javaClass != old.javaClass || deformer != withParent(old, deformer.parent)) { narrow = false; break }
			reparentedDeformers[deformer.id] = deformer.parent
		}
		// Every unread base deformer must survive the bake, or a rebase could not take it from the new base.
		if (narrow) {
			val kept = output.deformers.mapTo(HashSet()) { it.id }
			narrow = base.deformers.all { it.id in inputs.deformers || it.id in kept }
		}
		val unread = base.deformers.mapNotNullTo(HashSet()) { it.id.takeIf { id -> id !in inputs.deformers } }
		return Bake(base, output, inputs, unread, reparentedDrawables, reparentedDeformers, if (narrow) null else fullHash(base), spec)
	}

	/** [bake]'s output with what the narrowed key left out taken from [base] instead of the base it was baked on. */
	private fun rebased(bake: Bake, base: PuppetModel): PuppetModel {
		val drawables = base.drawables.associateBy { it.id }
		val deformers = base.deformers.associateBy { it.id }
		val unread = bake.unread
		return bake.output.copy(
			drawables = bake.output.drawables.map { drawable ->
				if (drawable.id in bake.inputs.drawables) drawable else {
					val next = drawables.getValue(drawable.id)
					if (drawable.id in bake.reparentedDrawables) next.copy(parentDeformerId = bake.reparentedDrawables[drawable.id]) else next
				}
			},
			deformers = bake.output.deformers.map { deformer ->
				if (deformer.id !in unread) deformer else {
					val next = deformers.getValue(deformer.id)
					if (deformer.id in bake.reparentedDeformers) withParent(next, bake.reparentedDeformers[deformer.id])!! else next
				}
			},
			atlas = base.atlas, sources = base.sources, deformPaths = base.deformPaths,
		).withDerivedRenderRoot()
	}

	fun clearCache() {
		synchronized(bakes) { bakes.clear(); clears++ }
		synchronized(skins) { skins.clear() }
		synchronized(keys) { keys.clear() }
		SkeletonMeshRefine.clearCache()
	}

	/** The most recently used bake of [spec], to store with a project whose head has that skeleton; null when none. */
	fun storedBake(spec: SkeletonSpec): SkeletonStoredBake? = storedBakeForJson(spec.toJson().toString())

	private fun storedBakeForJson(text: String): SkeletonStoredBake? {
		val (key, bake) = synchronized(bakes) { bakes.entries.lastOrNull { it.value.spec == text }?.toPair() } ?: return null
		val output = bake.output.copy(atlas = PuppetAtlas.Empty, sources = emptyList(), deformPaths = emptyList())
		// A hit takes every unread drawable and deformer from its new base ([rebased]): only their ids and order matter.
		val ir = RigIrMapper.toIr(output).let { ir ->
			val drawables = bake.inputs.drawables.mapTo(HashSet()) { it.raw }
			val unread = bake.unread.mapTo(HashSet()) { it.raw }
			ir.copy(
				meshes = ir.meshes.map { if (it.id in drawables) it else IrMesh(it.id, "", null, geometry = null, offsets = null) },
				deformers = ir.deformers.map { if (it.id !in unread) it else IrDeformer.Warp(it.id, "", null, null, 0, 0, false, null) },
			)
		}
		return SkeletonStoredBake(
			key, bake.spec, ir,
			bake.inputs.drawables.map { it.raw }.sorted(), bake.inputs.deformers.map { it.raw }.sorted(), bake.unread.map { it.raw }.sorted(),
			bake.reparentedDrawables.entries.sortedBy { it.key.raw }.associate { it.key.raw to it.value?.raw },
			bake.reparentedDeformers.entries.sortedBy { it.key.raw }.associate { it.key.raw to it.value?.raw }, bake.exact,
		)
	}

	/** Adds [stored] to the bake cache under its key; a bake this process already holds for that key is kept. */
	fun seed(stored: SkeletonStoredBake) {
		val bake = Bake(
			null, RigIrMapper.fromIr(stored.output),
			BakeInputs(stored.drawables.mapTo(HashSet(), ::DrawableId), stored.deformers.mapTo(HashSet(), ::DeformerId)),
			stored.unread.mapTo(HashSet(), ::DeformerId),
			stored.reparentedDrawables.entries.associate { DrawableId(it.key) to it.value?.let(::DeformerId) },
			stored.reparentedDeformers.entries.associate { DeformerId(it.key) to it.value?.let(::DeformerId) }, stored.exact, stored.spec,
		)
		synchronized(bakes) { bakes.putIfAbsent(stored.key, bake) }
	}

	/**
	 * [skinDrawable] through a cache of single-mesh skins, keyed by everything it reads ([skinKey]). A skeleton edit
	 * that leaves a limb tree, its meshes and their deformer chains alone - a new bone elsewhere, a moved joint
	 * on another limb, a renamed bone - rebakes only the trees it touched; every other mesh takes its skin back.
	 */
	fun skinCached(
		base: PuppetModel, drawableId: DrawableId, canvas: FloatArray, drawn: FloatArray, tree: List<SkeletonBone>, drawnTree: List<SkeletonBone>,
		parentOf: Map<String, SkeletonBone?>, drawnParentOf: Map<String, SkeletonBone?>,
		poses: List<SkeletonPose>, home: Int, blend: Set<ParameterId>, sampling: SkeletonSampling, manual: SkeletonWeightMap?, host: DeformerId?,
		cache: GenerationCache<SkeletonRig.Skin>,
	): PuppetModel {
		fun bake() = RigBuildProfile.stage("skeleton: skin mesh (baked)") {
			skinDrawable(base, drawableId, canvas, drawn, tree, drawnTree, parentOf, drawnParentOf, poses, home, blend, sampling, manual, host)
		}
		val drawable = base.drawables.firstOrNull { it.id == drawableId } ?: return base
		val mesh = drawable.mesh ?: return base
		if (canvas.size != mesh.positions.size) return base
		val key = RigBuildProfile.stage("skeleton: skin key") {
			skinKey(base, drawable, canvas, tree, parentOf, poses, home, blend, sampling, manual, host, drawn.takeUnless { it === canvas })
		}
		val cached = cache.getOrPut("$key/groups") {
			val baked = bake()
			val skinned = baked.drawables.single { it.id == drawableId }
			SkeletonRig.Skin(skinned.parentDeformerId, skinned.mesh, skinned.geometryGrid, skinned.blendShapes, baked.vertexGroups.drop(base.vertexGroups.size))
		}
		val names = cached.groups.mapTo(hashSetOf()) { it.name }
		require(base.vertexGroups.none { it.drawableId == drawableId && it.name in names && it.kind != VertexGroupKind.BONE }) {
			"A bone group conflicts with an authored vertex group on ${drawableId.raw}"
		}
		return base.copy(
			vertexGroups = base.vertexGroups.filterNot { it.drawableId == drawableId && it.name in names } + cached.groups,
			drawables = base.drawables.map {
				if (it.id == drawableId) it.copy(parentDeformerId = cached.parent, mesh = cached.mesh, geometryGrid = cached.grid, blendShapes = cached.blendShapes)
				else it
			},
		)
	}

	/**
	 * Everything [skinDrawable] reads, as one hash: the mesh itself and the deformers its transforms go through
	 * (its tree's bones, its parent, its host and all their ancestors - what [SkeletonRig.worlds] evaluates) in their lossless
	 * IR, the defaults of every parameter that IR names (the transforms and the pose shapes read them), the rest
	 * canvas positions, the tree's bones and their parents, the poses, the home, the blend-shape bones among
	 * the tree's, the sampling, the manual weights and the host. Nothing else of [base] reaches the skin, so a
	 * skeleton edit elsewhere keeps the key.
	 */
	private fun skinKey(
		base: PuppetModel, drawable: Drawable, canvas: FloatArray, tree: List<SkeletonBone>, parentOf: Map<String, SkeletonBone?>,
		poses: List<SkeletonPose>, home: Int, blend: Set<ParameterId>, sampling: SkeletonSampling, manual: SkeletonWeightMap?, host: DeformerId?,
		drawn: FloatArray? = null,
	): String {
		val homeId = host ?: DeformerId(tree[home].deformerId)
		val relevant = tree.map { DeformerId(it.deformerId) } + listOfNotNull(drawable.parentDeformerId, homeId)
		val byId = base.deformers.associateBy { it.id }
		val chain = HashSet<DeformerId>()
		for (id in relevant) {
			var next: DeformerId? = id
			while (next != null && chain.add(next)) next = byId[next]?.parent
		}
		val read = base.copy(
			parameters = emptyList(), parts = emptyList(), rootChildren = emptyList(), rootPartId = null, glues = emptyList(),
			drawables = listOf(drawable), deformers = base.deformers.filter { it.id in chain },
			parameterLinks = emptyList(), parameterTree = emptyList(),
			atlas = PuppetAtlas.Empty, sources = emptyList(), deformPaths = emptyList(), vertexGroups = emptyList(),
			renderRoot = RenderGroup(null, DEFAULT_DRAW_ORDER, emptyList()),
		)
		val ir = RigIrMapper.toIr(read).toString()
		val treeParameters = tree.mapTo(HashSet()) { ParameterId(it.parameterId) }
		val poseIds = poses.mapTo(HashSet()) { it.id }
		// A parameter the IR names anywhere, or one the skin turns: a name that merely contains another's only adds to the key.
		val defaults = base.parameters.filter { it.id in treeParameters || it.id in poseIds || ir.contains(it.id.raw) }
			.map { listOf(it.id.raw, it.min, it.max, it.default) }
		return ContentHash.of(
			SKIN_VERSION, ir, defaults, canvas.contentToString(),
			tree.map { it.toJson() }, tree.map { parentOf[it.id]?.toJson() }, home,
			poses.map { listOf(it.id.raw, it.nameKey, it.min, it.max, it.keys.contentToString(), it.legs, it.airborne, it.rig) },
			blend.filter { it in treeParameters }.map { it.raw }.sorted(), sampling, manual, host?.raw,
			// Only when it differs, so the key of every other skin stays what it was.
			*listOfNotNull(drawn?.contentToString()).toTypedArray(),
		)
	}
}
