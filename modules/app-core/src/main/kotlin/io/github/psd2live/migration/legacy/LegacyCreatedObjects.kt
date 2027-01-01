/** Replays legacy journal records that create whole meshes (`canvas_mesh_create`) or deformers (`object_import_deformer`). */
package io.github.psd2live.migration.legacy

import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.PuppetSourceAtlas
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.core.scene.TextureCoordinates
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.rig.model.AlphaBlendMode
import io.github.psd2live.rig.model.ArtSource
import io.github.psd2live.rig.model.ArtSourceId
import io.github.psd2live.rig.model.ArtSourceLayer
import io.github.psd2live.rig.model.AtlasPage
import io.github.psd2live.rig.model.AtlasPlacement
import io.github.psd2live.rig.model.AtlasTile
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ChannelValueKind
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.SourceLayerRef
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Objects an old journal holds whole: the mesh of artwork added after the import (`canvas_mesh_create`) and the
 * deformers pasted from another project (`object_import_deformer`).
 */
object LegacyCreatedObjects {
	const val MESH = "canvas_mesh_create"
	const val DEFORMER = "object_import_deformer"

	/** Whether the record puts its mesh in the place of the one with the same ID. */
	private fun replaces(entry: JsonObject) = entry["replace"]?.jsonPrimitive?.booleanOrNull == true

	/** Stops at a mesh record [entry] without the fields that tell where its artwork is. */
	fun requireComplete(entry: JsonObject) {
		for (field in listOf("id", "layer_id", "source_id", "source", "name", "source_bounds")) require(field in entry) { "The record has no $field" }
		require(entry.floats("source_bounds").size == 4) { "The record has no artwork bounds" }
	}

	/** The layers whose meshes records of [journal] make, with the canvas those meshes cover. */
	fun addedLayers(journal: List<JsonObject>): Map<String, LayerBounds> = journal.filter { it["op"]?.jsonPrimitive?.contentOrNull == MESH && !replaces(it) }
		.associate { entry ->
			val (left, top, right, bottom) = entry.floats("source_bounds").toList()
			entry.text("layer_id") to LayerBounds(floor(left).toInt(), floor(top).toInt(), (ceil(right) - floor(left)).toInt(), (ceil(bottom) - floor(top)).toInt())
		}

	/**
	 * [rig] as it is before [created], the mesh records to replay on it. The generator reads the added artwork too and
	 * makes meshes of it, which the records make instead; a stored rig does not know the artwork yet.
	 */
	fun prepared(rig: BuiltRig, created: List<JsonObject>): BuiltRig {
		if (created.isEmpty()) return rig
		val layers = created.filterNot(::replaces).mapTo(HashSet()) { it.text("layer_id") }
		val generated = rig.layerIdByDrawableId.filterValues { it in layers }.keys
		val puppet = LegacyJournalReplay.deleteMeshes(rig.puppet, generated.mapTo(HashSet(), ::DrawableId))
		return rig.copy(
			puppet = created.fold(puppet, ::withArtwork),
			layerIdByDrawableId = rig.layerIdByDrawableId - generated + created.associate { it.text("id") to it.text("layer_id") },
			pageByDrawableId = rig.pageByDrawableId - generated + created.associate { it.text("id") to 0 },
			sourceBoundsByDrawableId = rig.sourceBoundsByDrawableId - generated + created.associate { entry ->
				val (left, top, right, bottom) = entry.floats("source_bounds").toList()
				entry.text("id") to Bounds(left, top, right, bottom)
			},
		)
	}

	/** [model] with a tile for the artwork [entry] shows, on a page of its own, unless it has one. */
	private fun withArtwork(model: PuppetModel, entry: JsonObject): PuppetModel {
		if (tile(model, entry) != null) return model
		val sourceId = ArtSourceId(entry.text("source_id"))
		val (left, top, right, bottom) = entry.floats("source_bounds").map { it.toInt() }
		val key = entry.text("source")
		val layer = ArtSourceLayer(key, entry.text("name"), "", left, top, right - left, bottom - top, visible = true)
		val sources = if (model.sources.any { it.id == sourceId }) model.sources.map { if (it.id == sourceId) it.copy(layers = it.layers + layer) else it }
		else model.sources + ArtSource(sourceId, sourceId.raw, null, "", listOf(layer))
		val tile = AtlasTile(PuppetSourceAtlas.tileIdFor(key, sourceId.raw), layer.name, layer.width, layer.height,
			AtlasPlacement(model.atlas.pages.size, 0f, 0f, 1f, 1f, 0f), SourceLayerRef(sourceId, key, stableKey = true))
		return model.copy(sources = sources, atlas = model.atlas.copy(pages = model.atlas.pages + AtlasPage(layer.width, layer.height), tiles = model.atlas.tiles + tile))
	}

	private fun tile(model: PuppetModel, entry: JsonObject): AtlasTile? = model.atlas.tiles.firstOrNull {
		it.source?.sourceId?.raw == entry.text("source_id") && it.source.layerKey == entry.text("source")
	}

	fun createMesh(model: PuppetModel, entry: JsonObject): PuppetModel {
		val id = DrawableId(entry.text("id"))
		val existing = model.drawables.indexOfFirst { it.id == id }
		require(existing < 0 || replaces(entry)) { "Mesh ID already exists: ${id.raw}" }
		val tile = requireNotNull(tile(model, entry)) {
			"Artwork added to an imported model (mesh ${id.raw}) cannot be converted. Open the project in PSD2Live 4.1.4 or earlier"
		}
		val parent = entry.optional("parent")?.let(::DeformerId)
		require(parent == null || model.deformers.any { it.id == parent }) { "Deformer not found: ${parent?.raw}" }

		val withParameters = entry.getValue("parameters").jsonArray.map { it.jsonObject }.filter { added -> model.parameters.none { it.id.raw == added.text("id") } }
			.fold(model) { current, added ->
				current.copy(parameters = current.parameters + Parameter(ParameterId(added.text("id")), added.text("name"), added.number("min"), added.number("max"),
					added.number("default"), ParameterKind.valueOf(added.text("kind")), added.flag("repeat")))
			}
		val shell = Drawable(
			id = id,
			name = entry.text("name"),
			parentDeformerId = parent,
			blendMode = BlendMode.valueOf(entry.text("blend")),
			maskedBy = entry.getValue("masks").jsonArray.map { DrawableId(it.jsonPrimitive.content) },
			mesh = null,
			geometryGrid = entry.grid("geometry") { MeshDeltaForm(floats(it)) },
			channelGrids = channels(entry),
			drawOrder = entry.number("order"),
			opacity = entry.number("opacity"),
			multiplyColor = color(entry.getValue("multiply")),
			screenColor = color(entry.getValue("screen")),
			invertMask = entry.flag("invert_mask"),
			alphaBlendMode = AlphaBlendMode.valueOf(entry.text("alpha_blend")),
			culling = entry.flag("culling"),
			isVisible = entry.flag("visible"),
			isSelectable = entry.flag("selectable"),
			texturePage = tile.placement?.pageIndex ?: -1,
			atlasTileId = tile.id,
			userData = entry.text("user_data"),
		)
		val triangles = entry.getValue("triangles").jsonArray.map { it.jsonPrimitive.int }.toIntArray()
		val drawable = shell.copy(mesh = DrawableMesh(entry.floats("positions"), TextureCoordinates(withParameters, shell).toUvs(entry.floats("canvas_uvs")), triangles))
		val placed = if (existing >= 0) withParameters.copy(
			drawables = withParameters.drawables.map { if (it.id == id) drawable else it },
			deformPaths = withParameters.deformPaths.filterNot { it.drawableId == id },
		) else inPart(withParameters.copy(drawables = withParameters.drawables + drawable), id, entry.getValue("parts").jsonArray.map { it.jsonObject })
		return entry.getValue("paths").jsonArray.fold(placed.withDerivedRenderRoot()) { current, path -> SceneCommandApplier.applyDeformPath(current, path.jsonObject) }
	}

	/** [model] with [mesh] in the innermost of [parts], a chain from the outside in; the parts it lacks are made. */
	private fun inPart(model: PuppetModel, mesh: DrawableId, parts: List<JsonObject>): PuppetModel {
		fun PuppetModel.adding(child: OrgChild, owner: PartId?) =
			if (owner == null) copy(rootChildren = rootChildren + child)
			else copy(parts = this.parts.map { if (it.id == owner) it.copy(children = it.children + child) else it })
		var owner: PartId? = null
		var next = model
		for (part in parts) {
			val id = PartId(part.text("id"))
			if (next.parts.none { it.id == id }) next = next.copy(parts = next.parts + Part(id, part.text("name"), emptyList())).adding(OrgChild.Part(id), owner)
			owner = id
		}
		return next.adding(OrgChild.Drawable(mesh), owner)
	}

	fun createDeformer(model: PuppetModel, entry: JsonObject): PuppetModel {
		val id = DeformerId(entry.text("id"))
		require(model.deformers.none { it.id == id }) { "Deformer ID already exists: ${id.raw}" }
		val parent = entry.optional("parent")?.let(::DeformerId)
		require(parent == null || model.deformers.any { it.id == parent }) { "Deformer not found: ${parent?.raw}" }
		val part = entry.optional("part")?.let(::PartId)
		require(part == null || model.parts.any { it.id == part }) { "Part not found: ${part?.raw}" }
		val deformer = when (val kind = entry.text("kind")) {
			"warp" -> Deformer.Warp(
				id, entry.text("name"), parent, part, entry.getValue("rows").jsonPrimitive.int, entry.getValue("columns").jsonPrimitive.int, entry.flag("quad"),
				entry.grid("geometry") { WarpLatticeForm(floats(it)) }, channels(entry), entry.number("opacity"), color(entry.getValue("multiply")), color(entry.getValue("screen")),
				isSelectable = entry.flag("selectable"), isVisible = entry.flag("visible"), isEnabled = entry.flag("enabled"),
			)
			"rotation" -> Deformer.Rotation(
				id, entry.text("name"), parent, part, entry.number("base_angle"),
				entry.grid("geometry") { it.jsonObject.let { form -> RotationPivotForm(form.number("originX"), form.number("originY"), form.number("angle"), form.number("scale")) } },
				channels(entry), entry.number("opacity"), color(entry.getValue("multiply")), color(entry.getValue("screen")), entry.flag("flip_x"), entry.flag("flip_y"),
				isSelectable = entry.flag("selectable"), isVisible = entry.flag("visible"), isEnabled = entry.flag("enabled"),
				handleLength = entry["handle_length"]?.jsonPrimitive?.float,
			)
			else -> throw IllegalArgumentException("Unknown deformer kind: $kind")
		}
		return model.copy(deformers = model.deformers + deformer).withDerivedRenderRoot()
	}

	private fun channels(entry: JsonObject): ChannelGrids = ChannelGrids(entry.getValue("channels").jsonObject.entries.associate { (name, grid) ->
		val channel = FormChannel.valueOf(name)
		channel to grid(grid.jsonObject) { value ->
			when (channel.valueKind) {
				ChannelValueKind.SCALAR -> ChannelValue.Scalar(value.jsonPrimitive.float)
				ChannelValueKind.COLOR -> ChannelValue.Color(color(value))
				ChannelValueKind.FLAG -> ChannelValue.Flag(value.jsonPrimitive.boolean)
			}
		}
	})

	private fun <T> JsonObject.grid(key: String, form: (JsonElement) -> T): KeyformGrid<T>? = (this[key] as? JsonObject)?.let { grid(it, form) }

	/** The two records name an axis and lay out a cell differently. */
	private fun <T> grid(grid: JsonObject, form: (JsonElement) -> T): KeyformGrid<T> = KeyformGrid(
		grid.getValue("axes").jsonArray.map { it.jsonObject }.map { KeyformAxis(ParameterId(it.text(if ("parameter" in it) "parameter" else "id")), it.floats("keys")) },
		grid.getValue("cells").jsonArray.map { cell ->
			val (coordinate, value) = if (cell is JsonArray) cell[0] to cell[1] else cell.jsonObject.let { it.getValue("coordinate") to it.getValue("value") }
			KeyformCell(coordinate.jsonArray.map { it.jsonPrimitive.int }.toIntArray(), form(value))
		},
	)

	private fun color(value: JsonElement): ColorRgb = floats(value).let { ColorRgb(it[0], it[1], it[2]) }
	private fun floats(value: JsonElement): FloatArray = value.jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
	private fun JsonObject.floats(key: String): FloatArray = floats(getValue(key))
	private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
	private fun JsonObject.optional(key: String): String? = this[key]?.takeUnless { it == JsonNull }?.jsonPrimitive?.contentOrNull
	private fun JsonObject.number(key: String): Float = getValue(key).jsonPrimitive.float
	private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean
}
