package io.github.psd2live.targets.cubism.moc3

import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportReport
import io.github.psd2live.targets.cubism.FileKind
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.moc3.export.CanvasToParentSpace
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.export.Moc3WrittenIds
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.json.Cdi3Json
import io.github.psd2live.targets.cubism.moc3.format.json.DisplayDrawable
import io.github.psd2live.targets.cubism.moc3.format.json.DisplayParameter
import io.github.psd2live.targets.cubism.moc3.format.json.DisplayParameterGroup
import io.github.psd2live.targets.cubism.moc3.format.json.DisplayPart
import io.github.psd2live.targets.cubism.moc3.format.json.FileReferences
import io.github.psd2live.targets.cubism.moc3.format.json.Model3Json
import io.github.psd2live.targets.cubism.moc3.format.json.UserData3Json
import io.github.psd2live.targets.cubism.moc3.format.json.UserDataEntry
import io.github.psd2live.targets.cubism.moc3.format.json.UserDataMeta
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.mocVersion
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/**
 * Builds the whole `.moc3` FILE FAMILY - the moc, its `model3.json` manifest, `cdi3.json`, `userdata3.json`,
 * the atlas pages, and retained sidecars.
 */
public object Moc3Sidecars {
	private val MOC3_EXTENSION: String = ".${FileKind.Moc3.extension}"

	/** The family base name for a moc file called [fileName] - every sibling is named off this. */
	public fun basenameFor(fileName: String): String =
		if (fileName.endsWith(MOC3_EXTENSION, ignoreCase = true)) {
			fileName.dropLast(MOC3_EXTENSION.length)
		} else {
			fileName
		}

	private const val CDI3_VERSION: Int = 3
	private const val USERDATA3_VERSION: Int = 3
	private const val MODEL3_VERSION: Int = 3

	/** One file of the exported family. */
	public class BundleFile(public val name: String, public val bytes: ByteArray)

	/** A sidecar retained from the source. */
	public class PassThroughSidecar(public val kind: SidecarKind, public val fileName: String, public val text: String)

	/** The sidecar families a MOC3 export carries through from the imported document. */
	public enum class SidecarKind {
		Physics,
		Pose,
		UserData,
		Expression,
		Motion,
	}

	/** One atlas page's bytes and the name to write them under. */
	public class AtlasPage(public val fileName: String, public val bytes: ByteArray)

	/** The complete export: every file to write, plus the lowering's advisory report. */
	public class Bundle(public val files: List<BundleFile>, public val mocFileName: String, public val report: ExportReport)

	/** Builds the family for [ir]. */
	public fun bundle(
		ir: RigIR,
		basename: String,
		version: MocVersion = RuntimeTarget.parseOrDefault(ir.authoring.runtime).mocVersion(),
		pages: List<AtlasPage>,
		sidecars: List<PassThroughSidecar> = emptyList(),
		source: Model3Json? = null,
		canvasToParentSpace: CanvasToParentSpace? = null,
		options: Moc3ExportOptions = Moc3ExportOptions.Default,
	): Bundle = bundleInternal(ir, basename, version, pages, sidecars, source, canvasToParentSpace, options, preLoweredSeams = null)

	internal fun bundleInternal(
		ir: RigIR,
		basename: String,
		version: MocVersion,
		pages: List<AtlasPage>,
		sidecars: List<PassThroughSidecar>,
		source: Model3Json?,
		canvasToParentSpace: CanvasToParentSpace?,
		options: Moc3ExportOptions,
		preLoweredSeams: List<io.github.psd2live.targets.cubism.lowering.CubismSeamRecord>?,
		preLoweredNotices: List<ExportNotice> = emptyList(),
	): Bundle {
		val lowered = Moc3Export.toMocDocumentInternal(ir, version, canvasToParentSpace, options, preLoweredSeams, preLoweredNotices)
		val resolvedSidecars = if (writesModelIds(ir, lowered.writtenIds)) sidecars
			else sidecars.mapNotNull { sidecar -> withWrittenIds(sidecar, ir, lowered.writtenIds) }
		val mocBytes = Moc3.write(lowered.document)
		val report = lowered.report
		val mocFileName = "$basename$MOC3_EXTENSION"
		val displayInfoName = "$basename.cdi3.json".takeIf { options.includeDisplayInfo }
		val files = ArrayList<BundleFile>(pages.size + resolvedSidecars.size + 3)
		files.add(BundleFile(mocFileName, mocBytes))
		if (displayInfoName != null) {
			files.add(
				BundleFile(displayInfoName, Moc3.writeCdi3(displayInfo(ir, lowered.writtenIds)).encodeToByteArray()),
			)
		}
		for (page in pages) {
			files.add(BundleFile(page.fileName, page.bytes))
		}
		for (sidecar in resolvedSidecars) {
			if (sidecar.kind == SidecarKind.UserData && !options.includeUserData) continue
			files.add(BundleFile(sidecar.fileName, sidecar.text.encodeToByteArray()))
		}
		val userDataName =
			if (!options.includeUserData) {
				null
			} else {
				resolvedSidecars.firstOrNull { it.kind == SidecarKind.UserData }?.fileName
					?: userData(ir, lowered.writtenIds)?.let { userData ->
						"$basename.userdata3.json".also { name ->
							files.add(BundleFile(name, Moc3.writeUserData3(userData).encodeToByteArray()))
						}
					}
			}
		val (written, dropped) = source?.hitAreas.orEmpty().partition { lowered.writtenIds.wroteDrawable(it.id) }
		val hitAreas = source?.hitAreas?.let { all ->
			written.map { it.copy(id = lowered.writtenIds.drawableId(it.id)) }.takeIf { it.isNotEmpty() || all.isEmpty() }
		}
		val reported = if (dropped.isEmpty()) report else report.copy(notices = report.notices + dropped.map { ExportNotice.HitAreaDropped(it.name, it.id) })
		val manifest =
			Model3Json(
				version = MODEL3_VERSION,
				fileReferences =
					FileReferences(
						moc = mocFileName,
						textures = pages.map { page -> page.fileName },
						pose = resolvedSidecars.firstOrNull { it.kind == SidecarKind.Pose }?.fileName,
						physics = resolvedSidecars.firstOrNull { it.kind == SidecarKind.Physics }?.fileName,
						userData = userDataName,
						displayInfo = displayInfoName,
						expressions = source?.fileReferences?.expressions,
						motions = source?.fileReferences?.motions,
					),
				groups = source?.groups?.map { group ->
					when (group.target) {
						"Parameter" -> group.copy(ids = group.ids.map { lowered.writtenIds.parameterId(it) })
						"Part" -> group.copy(ids = group.ids.mapNotNull { id ->
							if (lowered.writtenIds.wrotePart(id)) lowered.writtenIds.partId(id)
							else id.takeUnless { ir.parts.any { part -> part.id == id } }
						})
						"ArtMesh" -> group.copy(ids = group.ids.mapNotNull { id ->
							if (lowered.writtenIds.wroteDrawable(id)) lowered.writtenIds.drawableId(id)
							else id.takeUnless { ir.meshes.any { mesh -> mesh.id == id } }
						})
						else -> group
					}
				},
				hitAreas = hitAreas,
			)
		files.add(BundleFile("$basename.model3.json", Moc3.writeModel3(manifest).encodeToByteArray()))
		return Bundle(files, mocFileName, reported)
	}

	/** Rewrites [sidecar] naming parameters, parts, and drawables by the ids the moc was written with. */
	public fun withWrittenIds(sidecar: PassThroughSidecar, ir: RigIR, writtenIds: Moc3WrittenIds): PassThroughSidecar? {
		val parameters = ir.parameters.associate { it.id to writtenIds.parameterId(it.id) }
		val parts = ir.parts.associate { it.id to (if (writtenIds.wrotePart(it.id)) writtenIds.partId(it.id) else null) }
		val drawables = ir.meshes.associate { it.id to (if (writtenIds.wroteDrawable(it.id)) writtenIds.drawableId(it.id) else null) }
		fun parameter(id: String) = parameters[id] ?: id
		fun part(id: String): String? = if (id in parts) parts[id] else id
		fun drawable(id: String): String? = if (id in drawables) drawables[id] else id
		val root = when (sidecar.kind) {
			SidecarKind.Physics, SidecarKind.Expression, SidecarKind.Pose, SidecarKind.Motion, SidecarKind.UserData ->
				runCatching { Json.parseToJsonElement(sidecar.text) as? JsonObject }.getOrNull()
		} ?: return sidecar
		fun JsonObject.withId(id: String): JsonObject = JsonObject(this + ("Id" to JsonPrimitive(id)))
		fun JsonElement.id(): String? = ((this as? JsonObject)?.get("Id") as? JsonPrimitive)?.takeIf { it.isString }?.content
		val rewritten: JsonObject? = when (sidecar.kind) {
			SidecarKind.Physics -> root.mapArray("PhysicsSettings") { setting ->
				val fields = setting as? JsonObject ?: return@mapArray setting
				fun rewrite(entry: JsonElement, field: String): JsonElement {
					val link = entry as? JsonObject ?: return entry
					val reference = link[field] as? JsonObject ?: return entry
					if ((reference["Target"] as? JsonPrimitive)?.content != "Parameter") return entry
					val id = reference.id() ?: return entry
					val written = parameter(id)
					return if (written == id) entry else JsonObject(link + (field to reference.withId(written)))
				}
				fields.mapArray("Input") { rewrite(it, "Source") }
					.mapArray("Output") { rewrite(it, "Destination") }
			}
			SidecarKind.Expression -> if ("Parameters" !in root) root else JsonObject(root + ("Parameters" to JsonArray((root["Parameters"] as? JsonArray).orEmpty().map { entry ->
				entry.id()?.let { (entry as JsonObject).withId(parameter(it)) } ?: entry
			})))
			SidecarKind.Motion -> if ("Curves" !in root) root else {
				val curves = (root["Curves"] as? JsonArray).orEmpty().mapNotNull { curve ->
					val id = curve.id() ?: return@mapNotNull curve
					when (((curve as JsonObject)["Target"] as? JsonPrimitive)?.content) {
						"Parameter" -> curve.withId(parameter(id))
						"PartOpacity" -> part(id)?.let(curve::withId)
						else -> curve
					}
				}
				val dropped = curves.size != (root["Curves"] as? JsonArray).orEmpty().size
				JsonObject(root + ("Curves" to JsonArray(curves)) + (if (!dropped) emptyMap() else mapOf("Meta" to motionMeta(root["Meta"], curves))))
			}
			SidecarKind.UserData -> if ("UserData" !in root) root else {
				val originalEntries = (root["UserData"] as? JsonArray).orEmpty()
				val entries = originalEntries.mapNotNull { entry ->
					val id = entry.id() ?: return@mapNotNull entry
					when (((entry as JsonObject)["Target"] as? JsonPrimitive)?.content) {
						"ArtMesh" -> drawable(id)?.let(entry::withId)
						"Part" -> part(id)?.let(entry::withId)
						"Parameter" -> entry.withId(parameter(id))
						else -> entry
					}
				}
				if (entries.isEmpty() && originalEntries.isNotEmpty()) {
					null
				} else {
					val dropped = entries.size != originalEntries.size
					JsonObject(
						root + ("UserData" to JsonArray(entries)) +
							(if (!dropped) emptyMap() else mapOf("Meta" to userDataMeta(root["Meta"], entries))),
					)
				}
			}
			SidecarKind.Pose -> {
				val groups = (root["Groups"] as? JsonArray).orEmpty().mapNotNull { group ->
					(group as? JsonArray)?.mapNotNull { entry ->
						val id = entry.id() ?: return@mapNotNull entry
						val written = part(id) ?: return@mapNotNull null
						val links = ((entry as JsonObject)["Link"] as? JsonArray)?.mapNotNull { link ->
							val linkId = (link as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull link
							part(linkId)?.let(::JsonPrimitive)
						}
						JsonObject(entry.withId(written) + (links?.let { mapOf("Link" to JsonArray(it)) } ?: emptyMap()))
					}?.takeIf { it.isNotEmpty() }?.let(::JsonArray)
				}
				if (groups.isEmpty()) null else JsonObject(root + ("Groups" to JsonArray(groups)))
			}
		}
		if (rewritten == null) return null
		if (rewritten == root) return sidecar
		return PassThroughSidecar(sidecar.kind, sidecar.fileName, writeSidecarJson(rewritten))
	}

	private inline fun JsonObject.mapArray(key: String, transform: (JsonElement) -> JsonElement): JsonObject {
		val original = this[key] as? JsonArray ?: return this
		val mapped = original.map(transform)
		return if (mapped == original) this else JsonObject(this + (key to JsonArray(mapped)))
	}

	private fun writesModelIds(ir: RigIR, writtenIds: Moc3WrittenIds): Boolean =
		ir.parameters.all { writtenIds.parameterId(it.id) == it.id } &&
			ir.parts.all { writtenIds.wrotePart(it.id) && writtenIds.partId(it.id) == it.id } &&
			ir.meshes.all { writtenIds.wroteDrawable(it.id) && writtenIds.drawableId(it.id) == it.id }

	private fun userDataMeta(meta: JsonElement?, entries: List<JsonElement>): JsonObject {
		val totalSize = entries.sumOf { entry ->
			((entry as? JsonObject)?.get("Value") as? JsonPrimitive)?.takeIf { it.isString }?.content?.encodeToByteArray()?.size ?: 0
		}
		return JsonObject(
			(meta as? JsonObject).orEmpty() + mapOf(
				"UserDataCount" to JsonPrimitive(entries.size),
				"TotalUserDataSize" to JsonPrimitive(totalSize),
			),
		)
	}

	private fun motionMeta(meta: JsonElement?, curves: List<JsonElement>): JsonObject {
		var segments = 0
		var points = 0
		for (curve in curves) {
			val values = ((curve as? JsonObject)?.get("Segments") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.toDoubleOrNull() }
			if (values.size < 2) continue
			points++
			var at = 2
			while (at < values.size) {
				val bezier = values[at].toInt() == 1
				segments++
				points += if (bezier) 3 else 1
				at += if (bezier) 7 else 3
			}
		}
		return JsonObject((meta as? JsonObject).orEmpty() + mapOf("CurveCount" to JsonPrimitive(curves.size),
			"TotalSegmentCount" to JsonPrimitive(segments), "TotalPointCount" to JsonPrimitive(points)))
	}

	private val sidecarWriter = Json { prettyPrint = true }
	private val jsonNumber = Regex("""-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?""")

	/** Pretty-print sidecar data without coercing numeric literals to floating-point values. */
	public fun writeSidecarJson(value: JsonElement, plainDecimals: Boolean = false): String =
		sidecarWriter.encodeToString(JsonElement.serializer(), withNumericLiterals(value, plainDecimals))

	@OptIn(ExperimentalSerializationApi::class)
	private fun withNumericLiterals(value: JsonElement, plainDecimals: Boolean): JsonElement = when (value) {
		is JsonObject -> JsonObject(value.mapValues { (_, child) -> withNumericLiterals(child, plainDecimals) })
		is JsonArray -> JsonArray(value.map { withNumericLiterals(it, plainDecimals) })
		is JsonPrimitive -> {
			val literal = value.content
			if (value.isString || !jsonNumber.matches(literal)) value
			else JsonUnquotedLiteral(if (plainDecimals && literal.contains('e', ignoreCase = true))
				java.math.BigDecimal(literal).toPlainString() else literal)
		}
	}

	/** The `userdata3.json` for [ir]: one `ArtMesh` entry per written drawable with user data. */
	public fun userData(
		ir: RigIR,
		writtenIds: Moc3WrittenIds,
	): UserData3Json? {
		val entries =
			ir.meshes
				.filter { mesh -> mesh.userData.isNotEmpty() && writtenIds.wroteDrawable(mesh.id) }
				.map { mesh -> UserDataEntry(target = "ArtMesh", id = writtenIds.drawableId(mesh.id), value = mesh.userData) }
		if (entries.isEmpty()) return null
		return UserData3Json(
			version = USERDATA3_VERSION,
			meta = UserDataMeta(userDataCount = entries.size, totalUserDataSize = entries.sumOf { it.value.encodeToByteArray().size }),
			userData = entries,
		)
	}

	/** The `cdi3.json` for [ir]: parameter, group, part, and art-mesh display names. */
	public fun displayInfo(
		ir: RigIR,
		writtenIds: Moc3WrittenIds,
	): Cdi3Json {
		val groupIdByParameter = HashMap<String, String>()
		val groups = ArrayList<DisplayParameterGroup>()

		fun walk(nodes: List<ParameterNode>, parentGroupId: String) {
			for (node in nodes) {
				when (node) {
					is ParameterNode.Param -> groupIdByParameter[node.id] = parentGroupId
					is ParameterNode.Group -> {
						groups.add(DisplayParameterGroup(id = node.id, groupId = parentGroupId, name = node.name))
						walk(node.children, node.id)
					}
				}
			}
		}
		walk(ir.parameterTree, "")

		return Cdi3Json(
			version = CDI3_VERSION,
			parameters =
				ir.parameters.map { parameter ->
					DisplayParameter(
						id = writtenIds.parameterId(parameter.id),
						groupId = groupIdByParameter[parameter.id] ?: "",
						name = parameter.name,
					)
				},
			parameterGroups = groups,
			parts =
				ir.parts
					.filter { part -> writtenIds.wrotePart(part.id) }
					.map { part -> DisplayPart(id = writtenIds.partId(part.id), name = part.name) },
			combinedParameters =
				ir.parameterLinks
					.map { link ->
						listOf(writtenIds.parameterId(link.horizontal), writtenIds.parameterId(link.vertical))
					}
					.takeIf { links -> links.isNotEmpty() },
			drawables =
				ir.meshes
					.filter { mesh -> writtenIds.wroteDrawable(mesh.id) }
					.map { mesh ->
						DisplayDrawable(id = writtenIds.drawableId(mesh.id), name = mesh.name)
					}
					.takeIf { meshes -> meshes.isNotEmpty() },
		)
	}
}
