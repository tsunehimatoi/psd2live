/** Object-level edits: unified clipboard paste, mesh duplication, find/replace rename, and ID conversion. */
package io.github.psd2live.application

import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.ModelExpressions
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.core.RigMeshDuplication
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigRefusal
import io.github.psd2live.core.SkeletonAutoBuilder
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.project.PinPoint
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.partByDrawable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Object-level edits Cubism keeps in its Edit menu: unified clipboard paste ([io.github.psd2live.core.clipboard.UnifiedClipboardEngine]), duplicate one mesh's
 * topology onto others ([RigMeshDuplication]), find and replace object names or IDs, and convert IDs
 * ([RigIdConversion]). Each is a pure candidate on the document: journal entries, plus for an ID conversion the
 * document's own references outside the rig (motions, user physics, swing targets).
 */
object WorkspaceObjectEdits {
	const val PASTE = "object_paste"
	const val MESH_DUPLICATE = "mesh_duplicate"
	const val RENAME = "object_rename"
	const val CONVERT_ID = "object_convert_id"
	const val FIND = "object_find"
	val supported = setOf(PASTE, MESH_DUPLICATE, RENAME, CONVERT_ID)

	/** Object kinds find and replace covers, as targets name them. */
	val FIND_KINDS = listOf("mesh", "warp", "rotation", "part", "parameter", "param_group")

	fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
		val request = JsonObject(operation.request - setOf("state", "dry_run"))
		return when (operation.operation) {
			PASTE -> {
				WorkspaceDocumentEdits.refuseCopies(model, request)
				pasteUnified(document, model, request)
			}
			MESH_DUPLICATE -> WorkspaceDocumentEdits.journal(document, model, JsonArray(listOf(JsonObject(request + ("op" to JsonPrimitive(RigMeshDuplication.OP))))))
			RENAME -> rename(document, model, request)
			CONVERT_ID -> convert(document, model, request.reqArray("renames").map { element ->
				val o = element.jsonObject
				val target = o.reqString("target")
				RigIdConversion.Rename(target.substringBefore(':', ""), target.substringAfter(':', ""), o.reqString("id"))
			})
			else -> throw IllegalArgumentException("Not an object edit: ${operation.operation}")
		}
	}

	/**
	 * What [operation] would record on [model]: the request that records exactly that - a paste with every new ID
	 * fixed, a rename with its matches named - and the result fields naming what it records. Committed on the same
	 * state, the pinned request records what the fields say or fails.
	 */
	fun planned(operation: String, model: RigPreviewModel, request: JsonObject): Pair<JsonObject, JsonObject> {
		// As the commit refuses it ([WorkspaceDocumentEdits]): a copy over the bangs is made anew on every build.
		WorkspaceDocumentEdits.refuseCopies(model, request)
		return plan(operation, model, request)
	}

	private fun plan(operation: String, model: RigPreviewModel, request: JsonObject): Pair<JsonObject, JsonObject> = when (operation) {
		PASTE -> {
			val (ids, paths) = planUnifiedPaste(model, request)
			JsonObject(request + ("ids" to JsonObject(ids.mapValues { JsonPrimitive(it.value) }))) to buildJsonObject {
				put("ids", JsonObject(ids.mapValues { JsonPrimitive(it.value) }))
				put("paths", JsonObject(paths.mapValues { JsonPrimitive(it.value) }))
			}
		}
		RENAME -> {
			val matches = find(model, JsonObject(request - setOf("offset", "limit")))
			require(matches.isNotEmpty()) { "Nothing matches" }
			JsonObject(request + ("targets" to JsonArray(matches.map { JsonPrimitive(it.target) }))) to buildJsonObject {
				put("field", request.optString("field") ?: "name")
				putJsonArray("renamed") { for (m in matches) add(buildJsonObject { put("target", m.target); put("before", m.before); put("after", m.after) }) }
			}
		}
		CONVERT_ID -> request to buildJsonObject {
			putJsonObject("ids") { for (r in request.reqArray("renames")) put(r.jsonObject.reqString("target"), r.jsonObject.getValue("id")) }
		}
		// The plan the commit compiles on the same state: each target's vertex count and copied vertices outside its artwork.
		MESH_DUPLICATE -> request to buildJsonObject {
			putJsonArray("targets") { for (t in RigMeshDuplication.plan(model.rig.puppet, request)) add(buildJsonObject {
				put("target", "mesh:${t.id.raw}"); put("vertices", t.mesh.vertexCount); put("outside", t.outside)
			}) }
		}
		else -> request to JsonObject(emptyMap())
	}

	private fun parsePasteSelections(
		sources: List<String>,
		scene: io.github.psd2live.document.scene.SceneState,
		document: WorkspaceDocument,
	): List<io.github.psd2live.application.clipboard.ClipboardSelection> = sources.mapNotNull { raw ->
		val kind = raw.substringBefore(':', "")
		val id = raw.substringAfter(':', raw)
		when (kind) {
			"mesh" -> scene.mesh(id)?.let { io.github.psd2live.application.clipboard.ClipboardSelection.Mesh(id) }
			"warp", "rotation", "deformer" -> scene.deformer(id)?.let { io.github.psd2live.application.clipboard.ClipboardSelection.Deformer(id) }
			"part" -> scene.part(id)?.let { io.github.psd2live.application.clipboard.ClipboardSelection.Part(id) }
			"layer" -> if (document.source.layers.any { it.id.raw == id }) io.github.psd2live.application.clipboard.ClipboardSelection.CanvasLayer(id) else null
			"reference" -> if (scene.reference(id) != null) io.github.psd2live.application.clipboard.ClipboardSelection.Reference(id) else null
			"asset", "material" -> document.assets.asset(id)?.let { io.github.psd2live.application.clipboard.ClipboardSelection.Asset(it.id) }
			"folder" -> document.assets.folder(id)?.let { io.github.psd2live.application.clipboard.ClipboardSelection.AssetFolder(id) }
			"parameter" -> scene.parameter(id)?.let { io.github.psd2live.application.clipboard.ClipboardSelection.Parameter(id) }
			else -> null
		}
	}

	private fun pasteUnified(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject): WorkspaceDocument {
		val sources = request.reqStringList("sources")
		require(sources.isNotEmpty()) { "object_paste requires at least one source" }
		val baseDoc = if (document.source is io.github.psd2live.document.asset.AssetBackedSourceArt || document.source.layers.isEmpty()) {
			document
		} else {
			document.withIngestedAssets()
		}
		val scene = if (baseDoc.scene.meshes.isNotEmpty()) baseDoc.scene
		else io.github.psd2live.core.scene.SceneStateMapper.fromRig(model.authored.rig, baseDoc.source, baseDoc.assets, model.atlas)
			.copy(references = baseDoc.scene.references)
		val selections = parsePasteSelections(sources, scene, baseDoc)
		require(selections.isNotEmpty()) { "None of the requested paste sources exist in the model" }
		val targetDeformer = request.optString("parent")?.takeUnless { it == "root" }?.substringAfter(':')
		val targetPart = request.optString("part")?.takeUnless { it == "root" }?.substringAfter(':')
		val pinnedIds = request.optObject("ids")?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
		val engine = io.github.psd2live.application.clipboard.UnifiedClipboardEngine()
		val snap = engine.copy("same-doc", baseDoc, scene, selections)
		val pasted = engine.paste(
			targetProjectId = "same-doc",
			targetDocument = baseDoc,
			targetScene = scene,
			snapshot = snap,
			targetParentDeformerId = targetDeformer,
			targetPartId = targetPart,
			pinnedIds = pinnedIds,
		)
		return pasted.document.withScene(pasted.scene)
	}

	private fun planUnifiedPaste(model: RigPreviewModel, request: JsonObject): Pair<Map<String, String>, Map<String, String>> {
		val sources = request.reqStringList("sources")
		val puppet = model.authored.rig.puppet
		val explicit = request.optObject("ids")?.mapValues { it.value.jsonPrimitive.content }.orEmpty()

		val partById = puppet.parts.associateBy { it.id.raw }
		val deformersByParent = puppet.deformers.groupBy { it.parent?.raw }
		fun partSubtree(rootId: String): Set<String> {
			if (rootId !in partById) return emptySet()
			val out = LinkedHashSet<String>()
			fun visit(id: String) {
				if (!out.add(id)) return
				val p = partById[id] ?: return
				for (child in p.children) {
					if (child is OrgChild.Part) visit(child.id.raw)
				}
			}
			visit(rootId)
			return out
		}
		fun deformerSubtree(rootId: String): Set<String> {
			if (puppet.deformers.none { it.id.raw == rootId }) return emptySet()
			val out = LinkedHashSet<String>()
			fun visit(id: String) {
				if (!out.add(id)) return
				deformersByParent[id]?.forEach { visit(it.id.raw) }
			}
			visit(rootId)
			return out
		}

		val partIds = LinkedHashSet<String>()
		val deformerIds = LinkedHashSet<String>()
		val meshIds = LinkedHashSet<String>()
		val paramIds = LinkedHashSet<String>()
		val otherSources = ArrayList<String>()

		for (src in sources) {
			val kind = src.substringBefore(':', "")
			val id = src.substringAfter(':', src)
			when (kind) {
				"part" -> partIds += partSubtree(id)
				"warp", "rotation", "deformer" -> deformerIds += deformerSubtree(id)
				"mesh" -> if (puppet.drawables.any { it.id.raw == id }) meshIds += id
				"parameter" -> if (puppet.parameters.any { it.id.raw == id }) paramIds += id
				else -> otherSources += src
			}
		}

		// Transitive closure matching UnifiedClipboardEngine.extract:
		// Parts pull in their deformers & meshes; Deformers pull in descendant deformers & child meshes.
		for (d in puppet.deformers) {
			if (d.partId?.raw in partIds) deformerIds += deformerSubtree(d.id.raw)
		}
		val partOwnerByDrawable = puppet.partByDrawable()
		for (m in puppet.drawables) {
			if (partOwnerByDrawable[m.id]?.raw in partIds || m.parentDeformerId?.raw in deformerIds) {
				meshIds += m.id.raw
			}
		}

		val takenPartIds = puppet.parts.mapTo(HashSet()) { it.id.raw }
		val takenDeformerIds = puppet.deformers.mapTo(HashSet()) { it.id.raw }
		val takenMeshIds = puppet.drawables.mapTo(HashSet()) { it.id.raw }
		val takenParamIds = puppet.parameters.mapTo(HashSet()) { it.id.raw }
		val takenPathIds = puppet.deformPaths.mapTo(HashSet()) { it.id }

		fun alloc(keys: List<String>, oldId: String, taken: MutableSet<String>): String {
			val pinned = keys.firstNotNullOfOrNull { explicit[it] } ?: explicit[oldId]
			val chosen = if (pinned != null && pinned.isNotBlank() && pinned !in taken) {
				pinned
			} else {
				io.github.psd2live.core.StableIds.fresh("${oldId}_copy") { it in taken }
			}
			taken += chosen
			return chosen
		}

		val ids = LinkedHashMap<String, String>()
		for (p in puppet.parts) {
			if (p.id.raw in partIds) {
				val handle = "part:${p.id.raw}"
				ids[handle] = alloc(listOf(handle), p.id.raw, takenPartIds)
			}
		}
		for (d in puppet.deformers) {
			if (d.id.raw in deformerIds) {
				val kind = if (d is Deformer.Warp) "warp" else "rotation"
				val handle = "$kind:${d.id.raw}"
				ids[handle] = alloc(listOf(handle, "deformer:${d.id.raw}"), d.id.raw, takenDeformerIds)
			}
		}
		for (m in puppet.drawables) {
			if (m.id.raw in meshIds) {
				val handle = "mesh:${m.id.raw}"
				ids[handle] = alloc(listOf(handle), m.id.raw, takenMeshIds)
			}
		}
		for (p in puppet.parameters) {
			if (p.id.raw in paramIds) {
				val handle = "parameter:${p.id.raw}"
				ids[handle] = alloc(listOf(handle), p.id.raw, takenParamIds)
			}
		}
		val takenOther = HashSet<String>().apply {
			addAll(takenPartIds); addAll(takenDeformerIds); addAll(takenMeshIds); addAll(takenParamIds)
		}
		for (src in otherSources) {
			val id = src.substringAfter(':', src)
			ids[src] = alloc(listOf(src), id, takenOther)
		}

		val paths = LinkedHashMap<String, String>()
		for (path in puppet.deformPaths) {
			if (path.drawableId.raw in meshIds) {
				val handle = "path:${path.id}"
				paths[handle] = alloc(listOf(handle), path.id, takenPathIds)
			}
		}
		return ids to paths
	}

	// --- Find and replace ---------------------------------------------------------------------------------------------

	/** One object a find matches: its `kind:id`, the [field] searched and what replace makes of it. */
	data class Match(val kind: String, val id: String, val name: String, val field: String, val before: String, val after: String) {
		val target: String get() = "$kind:$id"
	}

	/** Left and right in the spellings model IDs and names use, longest first so `Left` is not read as `L` + `eft`. */
	private val SIDES = listOf("Left" to "Right", "left" to "right", "LEFT" to "RIGHT", "左" to "右", "L" to "R", "l" to "r")

	/** [text] with each left spelled as the matching right and back, each only where it is a word of its own ([token]). */
	fun swapSides(text: String): String {
		val words = SIDES.flatMap { (l, r) -> listOf(l to r, r to l) }
		val out = StringBuilder()
		var i = 0
		while (i < text.length) {
			val hit = words.firstOrNull { (from, _) -> text.startsWith(from, i) && token(text, i, from.length) }
			if (hit == null) { out.append(text[i]); i++ } else { out.append(hit.second); i += hit.first.length }
		}
		return out.toString()
	}

	/**
	 * Whether the [length] letters at [at] are a word of their own: bounded by the ends, a non-letter or a change to an
	 * upper-case letter (`ArmL`, `Hair_L_01`, `EyeLOpen`, `LeftArm`, not `Lip` or `Cleft`). A CJK side is a word anywhere.
	 */
	private fun token(text: String, at: Int, length: Int): Boolean {
		val first = text[at]; val last = text[at + length - 1]
		if (first.code > 0x7F) return true
		val before = text.getOrNull(at - 1); val after = text.getOrNull(at + length)
		val starts = before == null || !before.isLetter() || (first.isUpperCase() && before.isLowerCase())
		val ends = after == null || !after.isLetter() || (after.isUpperCase() && (last.isLowerCase() || length == 1))
		return starts && ends
	}

	/**
	 * The objects of [model] the find [request] matches and what the replace makes of each: `field` (`name`, default,
	 * or `id`), `kinds` (default all of [FIND_KINDS]), `targets` to search only those `kind:id`s, `find` (text, or a
	 * regular expression with `regex`), `match_case` (default true), `replace`, `prefix`, `suffix` and `swap_sides`
	 * (left and right exchanged: L/R, Left/Right, 左/右). With nothing to replace, it lists what `find` matches.
	 */
	/** [find] among the objects of [model]'s authored rig: what the generators add after the journal is theirs to name. */
	fun find(model: RigPreviewModel, request: JsonObject): List<Match> = find(model.authored.rig.puppet, request)

	fun find(model: PuppetModel, request: JsonObject): List<Match> {
		val allowed = setOf("field", "kinds", "targets", "find", "regex", "match_case", "replace", "prefix", "suffix", "swap_sides", "standard_ids", "offset", "limit")
		require(request.keys.all { it in allowed }) { "Unknown find field: ${(request.keys - allowed).sorted().joinToString()}" }
		val field = request.optString("field") ?: "name"
		require(field == "name" || field == "id") { "field must be name or id" }
		val kinds = request.optStringList("kinds") ?: FIND_KINDS
		require(kinds.all { it in FIND_KINDS }) { "kinds must be among ${FIND_KINDS.joinToString()}" }
		val targets = request.optStringList("targets")?.toHashSet()
		val find = request.optString("find").orEmpty()
		val regex = request.optBool("regex")
		val matchCase = request.optBool("match_case", default = true)
		val replacement = request.optString("replace")
		val prefix = request.optString("prefix").orEmpty()
		val suffix = request.optString("suffix").orEmpty()
		val swap = request.optBool("swap_sides")
		val standard = request.optBool("standard_ids")
		require(!standard || field == "id") { "standard_ids converts IDs: use field id" }
		val options = if (matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE)
		val pattern = if (find.isEmpty()) null else if (regex) runCatching { Regex(find, options) }.getOrElse {
			throw IllegalArgumentException("Invalid regular expression: ${it.message}")
		} else Regex(Regex.escape(find), options)
		val replacing = replacement != null || prefix.isNotEmpty() || suffix.isNotEmpty() || swap || standard
		val out = ArrayList<Match>()
		for ((kind, id, name) in objects(model)) {
			if (kind !in kinds || (targets != null && "$kind:$id" !in targets)) continue
			val text = if (field == "id") id else name
			if (pattern != null && !pattern.containsMatchIn(text)) continue
			var next = text
			if (standard) next = standardId(kind, next) ?: continue
			if (swap) next = swapSides(next)
			if (pattern != null && replacement != null) next = pattern.replace(next, if (regex) replacement else Regex.escapeReplacement(replacement))
			next = prefix + next + suffix
			if (replacing && next == text) continue
			out += Match(kind, id, name, field, text, next)
		}
		return out
	}

	/**
	 * [id] in Cubism 3's style when it is in Cubism 2's: `PARAM_EYE_L_OPEN` becomes `ParamEyeLOpen` and `PARTS_01_FACE`
	 * `PartFace`, the standard IDs Cubism 3 introduced; null for any other ID.
	 */
	fun standardId(kind: String, id: String): String? {
		fun camel(words: List<String>) = words.filter { it.isNotEmpty() }.joinToString("") { word -> word.lowercase().replaceFirstChar(Char::uppercaseChar) }
		return when (kind) {
			"parameter" -> Regex("PARAM_([A-Z0-9_]+)").matchEntire(id)?.let { "Param" + camel(it.groupValues[1].split('_')) }
			"part" -> Regex("PARTS_[0-9]+_([A-Z0-9_]+)").matchEntire(id)?.let { "Part" + camel(it.groupValues[1].split('_')) }
			else -> null
		}
	}

	/** Every object find and replace covers, as `(kind, id, name)`, in panel order. */
	fun objects(model: PuppetModel): List<Triple<String, String, String>> = buildList {
		for (d in model.drawables) add(Triple("mesh", d.id.raw, d.name))
		for (d in model.deformers) add(Triple(if (d is Deformer.Warp) "warp" else "rotation", d.id.raw, d.name))
		for (p in model.parts) add(Triple("part", p.id.raw, p.name))
		for (p in model.parameters) add(Triple("parameter", p.id.raw, p.name))
		fun walk(nodes: List<ParameterNode>) { for (n in nodes) if (n is ParameterNode.Group) { add(Triple("param_group", n.id.raw, n.name)); walk(n.children) } }
		walk(model.parameterTree)
	}

	/** The find [request] applied: names as one structure entry, IDs as one ID conversion. */
	fun rename(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject): WorkspaceDocument {
		val matches = find(model, JsonObject(request - setOf("offset", "limit")))
		require(matches.isNotEmpty()) { "Nothing matches" }
		require(matches.size <= 4096) { "Replace at most 4096 objects at once" }
		if (matches.first().field == "id") return convert(document, model, matches.map { RigIdConversion.Rename(it.kind, it.id, it.after) })
		matches.firstOrNull { it.after.isBlank() || it.after.any(Char::isISOControl) }?.let { throw IllegalArgumentException("${it.target} would have no name") }
		val edits = matches.map { m -> buildJsonObject {
			put("action", "rename"); put("kind", m.kind); put("id", m.id); put("name", m.after.trim())
		} }
		return WorkspaceDocumentEdits.journal(document, model, buildJsonArray { add(buildJsonObject { put("op", "structure"); put("edits", JsonArray(edits)) }) })
	}

	// --- ID conversion ----------------------------------------------------------------------------------------------

	/** Why [rename] cannot convert in [document]: what outside the rig holds the ID in a way only its owner can change. */
	private fun refusal(document: WorkspaceDocument, model: RigPreviewModel, rename: RigIdConversion.Rename): RigRefusal? {
		fun owned(message: String) = RigRefusal(RigRefusal.Code.OWNED_BY_GENERATOR, message, "${rename.kind}:${rename.from}")
		fun leftover(message: String) = RigRefusal(RigRefusal.Code.ID_CONFLICT, message, "${rename.kind}:${rename.from}")
		val shown = model.rig.puppet
		val authored = model.authored.rig.puppet
		val id = rename.from
		if (RigIdConversion.ids(shown, rename.namespace).contains(id) && !RigIdConversion.ids(authored, rename.namespace).contains(id))
			return owned("${rename.kind} $id belongs to a swing, simulation or interior effect; its ID follows that generator")
		val overlay = document.rigEdits
		// On legacy non-stack documents, the skeleton bakes before the journal replays; on modifierStack documents,
		// SkeletonSkinModifier runs post-journal and RigIdConversion.forwardOverlay forwards drawableIds/manualWeights/savedPoses.
		overlay.skeleton?.let { skeleton ->
			val bones = skeleton.bones
			when (rename.kind) {
				"mesh" -> if (overlay.modifierStack == null && (bones.any { id in it.drawableIds } || id in skeleton.manualWeights))
					return owned("Mesh $id is bound to the skeleton; unbind it before converting its ID")
				"parameter" -> if (bones.any { it.parameterId == id } || (overlay.modifierStack == null && skeleton.savedPoses.values.any { id in it }))
					return owned("Parameter $id belongs to the skeleton; its ID follows the bone")
				"warp", "rotation" -> bones.firstOrNull { it.deformerId == id }?.let { return owned("Deformer $id belongs to the bone ${it.id}; its ID follows the bone") }
			}
		}
		if (rename.kind == "parameter") {
			// What a deleted parameter left under the new ID would be overwritten by the converted one's.
			overlay.motionClips.firstOrNull { clip -> clip.curves.any { it.parameterId == rename.to } }
				?.let { return leftover("Motion ${it.id} still has a curve on the deleted parameter ${rename.to}; remove it before converting $id to that ID") }
			overlay.expressions.orEmpty().firstOrNull { expression -> expression.entries.any { it.parameterId == rename.to } }
				?.let { return leftover("Expression ${it.id} still has an entry on the deleted parameter ${rename.to}; remove it before converting $id to that ID") }
		}
		return null
	}

	/**
	 * [document] with [renames] converted: one `convert_id` entry for the rig, and every side table in [WorkspaceDocument]
	 * and [RigEditOverlay] forwarded atomically in the same edit.
	 */
	fun convert(document: WorkspaceDocument, model: RigPreviewModel, renames: List<RigIdConversion.Rename>): WorkspaceDocument {
		for (rename in renames) refusal(document, model, rename)?.let { throw it }
		RigIdConversion.refusal(model.rig.puppet, renames)?.let { throw it }
		RigIdConversion.refusal(model.authored.rig.puppet, renames)?.let { throw it }
		val journaled = WorkspaceDocumentEdits.journal(document, model, JsonArray(listOf(RigIdConversion.encode(renames))))
		val parameters = renames.filter { it.kind == "parameter" }.associate { it.from to it.to }
		val deformers = renames.filter { it.namespace == "deformer" }.associate { it.from to it.to }
		val meshes = renames.filter { it.kind == "mesh" }.associate { it.from to it.to }

		val orders = journaled.settings["drawOrderOverrides"]?.jsonObject
		val layerIds = model.analysis.layers.mapTo(HashSet()) { it.source.id.raw }
		val movedOrders = orders?.mapKeys { (id, _) -> if (id in layerIds) id else meshes[id] ?: id }
		val settings = if (orders == movedOrders) journaled.settings else
			JsonObject(journaled.settings + ("drawOrderOverrides" to JsonObject(requireNotNull(movedOrders))))

		val parentOverrides = if (deformers.isEmpty() || journaled.parentOverrides.isEmpty()) journaled.parentOverrides
		else journaled.parentOverrides.entries.associate { (target, parent) ->
			val nextKey = if (target in layerIds) target else deformers[target] ?: target
			val nextParent = parent?.let { deformers[it] ?: it }
			nextKey to nextParent
		}

		fun pins(points: List<PinPoint>) = points.map { point -> point.mapKeys { parameters[it.key] ?: it.key } }
		val layout = if (parameters.isEmpty()) journaled.layout else journaled.layout.copy(
			referencePins = journaled.layout.referencePins.mapValues { (_, points) -> pins(points) },
		)
		val nextScene = if (parameters.isEmpty() || journaled.scene.references.isEmpty()) journaled.scene else {
			journaled.scene.copy(references = journaled.scene.references.map { it.copy(pins = pins(it.pins)) })
		}

		val materializedEdits = if (journaled.rigEdits.expressions == null && parameters.isNotEmpty()) {
			val beforeParamIds = model.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }
			val standard = ModelExpressions.standardFor(beforeParamIds)
			if (parameters.keys.any { p -> standard.any { e -> e.entries.any { it.parameterId == p } } }) {
				journaled.rigEdits.copy(expressions = standard)
			} else journaled.rigEdits
		} else journaled.rigEdits

		return journaled.copy(
			parentOverrides = parentOverrides,
			settings = settings,
			layout = layout,
			scene = nextScene,
			rigEdits = RigIdConversion.forwardOverlay(materializedEdits, renames),
		)
	}

	/**
	 * Refuses [spec] binding or weighting one of the meshes the bake cannot bind ([SkeletonAutoBuilder.unbaked]) that [previous] did not already: the bake would
	 * drop the binding without a word. One an older document already holds stays, so its other edits still apply.
	 */
	fun refuseUnbakedBindings(
		spec: SkeletonSpec,
		previous: SkeletonSpec?,
		overlay: RigEditOverlay,
		rig: BuiltRig,
		analysis: PipelineAnalysis? = null,
	) {
		fun bound(s: SkeletonSpec?) = s?.let { it.bones.flatMap { b -> b.drawableIds } + it.manualWeights.keys }.orEmpty().toSet()
		val added = bound(spec) - bound(previous)
		if (added.isEmpty()) return
		val unbaked = SkeletonAutoBuilder.unbaked(overlay, rig, analysis)
		added.firstOrNull { it in unbaked }?.let {
			throw IllegalArgumentException("Mesh $it was converted or made after the generated rig; the skeleton bakes before the journal and cannot bind it")
		}
	}

	// --- Results ----------------------------------------------------------------------------------------------------

	fun findResult(matches: List<Match>, offset: Int, limit: Int): JsonObject = buildJsonObject {
		put("total", matches.size)
		putJsonArray("matches") {
			for (m in matches.drop(offset).take(limit)) add(buildJsonObject {
				put("target", m.target); put("kind", m.kind); put("id", m.id); put("name", m.name)
				put("field", m.field); put("before", m.before); put("after", m.after)
			})
		}
	}
}
