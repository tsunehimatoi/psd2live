/** Rewrites RigIR object and parameter ID references through explicit remap tables. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.*

/**
 * Every reference a [RigIR] holds to its own objects, rewritten through ID maps: keyform axes, blend shapes and
 * their weight limits, parents, parts and the organizational tree, masks, glues, paths, vertex groups, the render tree,
 * parameter links and the parameter panel. An ID no map names stays. [model] rewrites a whole model;
 * the per-object functions rewrite copies that are not in it yet for later insertion.
 */
class ModelIdRemap(
	val parameters: Map<String, String> = emptyMap(),
	val groups: Map<String, String> = emptyMap(),
	val drawables: Map<String, String> = emptyMap(),
	val deformers: Map<String, String> = emptyMap(),
	val parts: Map<String, String> = emptyMap(),
) {
	val isEmpty: Boolean get() = parameters.isEmpty() && groups.isEmpty() && drawables.isEmpty() && deformers.isEmpty() && parts.isEmpty()

	fun parameter(id: String): String = parameters[id] ?: id
	fun drawable(id: String): String = drawables[id] ?: id
	fun deformer(id: String): String = deformers[id] ?: id
	fun part(id: String): String = parts[id] ?: id

	fun <T> grid(value: KeyGrid<T>?): KeyGrid<T>? {
		if (value == null || parameters.isEmpty() || value.axes.none { it.parameter in parameters }) return value
		return KeyGrid(value.axes.map { KeyAxis(parameter(it.parameter), it.keys) }, value.cells)
	}

	fun channels(value: Channels): Channels =
		if (value.isEmpty() || parameters.isEmpty() || value.values.none { channel -> channel.axes.any { it.parameter in parameters } }) value
		else value.mapValues { requireNotNull(grid(it.value)) }

	fun <T> blendShapes(value: List<BlendBinding<T>>): List<BlendBinding<T>> =
		if (parameters.isEmpty() || value.none { it.parameter in parameters || it.limits.any { limit -> limit.parameter in parameters } }) value else value.map { binding ->
			binding.copy(parameter = parameter(binding.parameter), limits = binding.limits.map { it.copy(parameter = parameter(it.parameter)) })
		}

	fun drawable(value: Mesh): Mesh {
		val geometry = grid(value.offsets)
		val tracks = channels(value.channels)
		val shapes = blendShapes(value.shapes)
		if (drawable(value.id) == value.id && value.parent?.let(::deformer) == value.parent &&
			value.maskedBy.none { drawable(it) != it } && value.textureSource?.let(::drawable) == value.textureSource &&
			geometry === value.offsets && tracks === value.channels && shapes === value.shapes) return value
		return value.copy(id = drawable(value.id), parent = value.parent?.let(::deformer),
			maskedBy = if (drawables.isEmpty()) value.maskedBy else value.maskedBy.map(::drawable), textureSource = value.textureSource?.let(::drawable),
			offsets = geometry, channels = tracks, shapes = shapes)
	}

	fun deformer(value: Deformer): Deformer = when (value) {
		is Deformer.Warp -> value.copy(id = deformer(value.id), parent = value.parent?.let(::deformer), part = value.part?.let(::part),
			lattice = grid(value.lattice), channels = channels(value.channels), shapes = blendShapes(value.shapes))
		is Deformer.Rotation -> value.copy(id = deformer(value.id), parent = value.parent?.let(::deformer), part = value.part?.let(::part),
			pivot = grid(value.pivot), channels = channels(value.channels), shapes = blendShapes(value.shapes))
	}

	fun child(value: ChildRef): ChildRef = when (value) {
		is ChildRef.PartRef -> ChildRef.PartRef(part(value.id))
		is ChildRef.MeshRef -> ChildRef.MeshRef(drawable(value.id))
	}

	private fun composite(value: Composite) = value.copy(maskedBy = value.maskedBy.map(::drawable), maskedByParts = value.maskedByParts.map(::part))

	fun part(value: Part): Part = value.copy(id = part(value.id), children = value.children.map(::child),
		channels = channels(value.channels), composite = composite(value.composite), shapes = blendShapes(value.shapes))

	fun glue(value: Glue): Glue = value.copy(meshA = drawable(value.meshA), meshB = drawable(value.meshB), channels = channels(value.channels))

	private fun render(value: RenderNode): RenderNode = when (value) {
		is RenderMesh -> RenderMesh(drawable(value.id))
		is RenderGroup -> render(value)
	}

	private fun render(value: RenderGroup): RenderGroup = value.copy(part = value.part?.let(::part), children = value.children.map(::render),
		channels = channels(value.channels), composite = value.composite?.let(::composite))

	fun node(value: ParameterNode): ParameterNode = when (value) {
		is ParameterNode.Param -> ParameterNode.Param(parameter(value.id))
		is ParameterNode.Group -> value.copy(id = groups[value.id] ?: value.id, children = value.children.map(::node))
	}

	fun model(value: RigIR): RigIR = if (isEmpty) value else value.copy(
		parameters = if (parameters.isEmpty()) value.parameters else value.parameters.map { if (parameter(it.id) == it.id) it else it.copy(id = parameter(it.id)) },
		parts = if (parts.isEmpty() && drawables.isEmpty() && parameters.isEmpty()) value.parts else value.parts.map(::part),
		deformers = if (deformers.isEmpty() && parts.isEmpty() && parameters.isEmpty()) value.deformers else value.deformers.map(::deformer),
		meshes = if (drawables.isEmpty() && deformers.isEmpty() && parameters.isEmpty()) value.meshes else value.meshes.map(::drawable),
		rootChildren = if (parts.isEmpty() && drawables.isEmpty()) value.rootChildren else value.rootChildren.map(::child),
		rootPart = value.rootPart?.let(::part),
		glues = if (drawables.isEmpty() && parameters.isEmpty()) value.glues else value.glues.map(::glue),
		renderRoot = if (parts.isEmpty() && drawables.isEmpty() && parameters.isEmpty()) value.renderRoot else render(value.renderRoot),
		parameterLinks = if (parameters.isEmpty()) value.parameterLinks else value.parameterLinks.map { it.copy(horizontal = parameter(it.horizontal), vertical = parameter(it.vertical)) },
		parameterTree = if (parameters.isEmpty() && groups.isEmpty()) value.parameterTree else value.parameterTree.map(::node),
		authoring = if (drawables.isEmpty()) value.authoring else value.authoring.copy(
			paths = value.authoring.paths.map { it.copy(mesh = drawable(it.mesh)) },
			vertexGroups = value.authoring.vertexGroups.map { it.copy(mesh = drawable(it.mesh)) },
		),
	)
}
