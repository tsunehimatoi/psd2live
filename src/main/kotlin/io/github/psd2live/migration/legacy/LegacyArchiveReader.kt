package io.github.psd2live.migration.legacy

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.project.ByteShuffleFloatCodec
import io.github.psd2live.project.EmbeddedPluginDescriptor
import io.github.psd2live.project.MerkleTreeV3
import io.github.psd2live.project.PackObjectType
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectThumbnail
import io.github.psd2live.project.V3ArchiveSession
import io.github.psd2live.project.V3ObjectStore
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

/**
 * Self-contained read-only offline reader for legacy v1, v2, and pre-refactor v3 `.psd2live` archives.
 *
 * Strictly isolated inside `io.github.psd2live.migration.legacy` so active mainline packages
 * never contain v1/v2 or legacy-v3 snapshot reading logic.
 */
internal class LegacyArchiveReader private constructor(
	val containerVersion: Int,
	val projectId: String,
	val headRevisionId: String?,
	val headSnapshotHash: String?,
	val headSnapshot: JsonObject,
	val presentation: JsonObject,
	val manifestSchemas: Map<String, Int>,
	val legacySubtreeNames: Set<String>,
	private val zip: ZipFile,
	private val v3Session: V3ArchiveSession?,
	private val tempPrefixFile: Path? = null,
) : AutoCloseable {
	private val wsPrefix = "workspace/$projectId/"

	fun readOriginalSource(): Pair<String, ByteArray>? {
		val name = when {
			zip.getEntry("source/original.cmo3") != null -> "source/original.cmo3"
			zip.getEntry("source/original.psd") != null -> "source/original.psd"
			else -> return null
		}
		val entry = zip.getEntry(name) ?: return null
		return name to zip.getInputStream(entry).use { it.readBytes() }
	}

	fun readEntryBytes(entryName: String): ByteArray? {
		if (v3Session != null) return v3Session.readStoredOrEntryBytes(entryName)
		val entry = zip.getEntry(entryName) ?: return null
		return zip.getInputStream(entry).use { it.readBytes() }
	}

	fun listEntriesWithPrefix(prefix: String): List<String> {
		if (v3Session != null) return v3Session.listEntriesWithPrefix(prefix)
		val out = ArrayList<String>()
		for (entry in zip.entries()) {
			if (!entry.isDirectory && entry.name.startsWith(prefix)) out.add(entry.name)
		}
		return out
	}

	fun readThumbnail(): ByteArray? = readEntryBytes(ProjectThumbnail.ENTRY)

	fun readHeadMaterializedRigIndex(): JsonObject? {
		val revisionKeys = listOfNotNull(
			headRevisionId?.takeIf { it.isNotBlank() },
			headSnapshotHash?.takeIf { it.isNotBlank() && it != headRevisionId },
		)
		if (revisionKeys.isEmpty()) return null
		val candidates = revisionKeys.flatMap { rev ->
			listOf(
				"${io.github.psd2live.project.MaterializedRigStore.FOLDER}/revisions/$rev.json",
				"${wsPrefix}${io.github.psd2live.project.MaterializedRigStore.FOLDER}/revisions/$rev.json",
			)
		}
		val bytes = candidates.firstNotNullOfOrNull(::readEntryBytes) ?: return null
		return runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
	}

	fun listEmbeddedPlugins(): List<EmbeddedPluginDescriptor> =
		v3Session?.listEmbeddedPlugins().orEmpty()

	fun openEmbeddedPluginBytes(sha256: String): ByteArray? =
		v3Session?.openEmbeddedPluginBytes(sha256)

	fun loadRaster(hash: String, width: Int, height: Int): ByteArray {
		val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
		val fileName = if (width <= 0 || height <= 0) "$key.rgba.gz" else "$key-${width}x${height}.png"
		val candidatePaths = listOf("assets/$fileName", "${wsPrefix}blobs/$fileName")
		val bytes = candidatePaths.firstNotNullOfOrNull { p ->
			zip.getEntry(p)?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
		} ?: error("Missing legacy raster blob: $fileName")
		return if (fileName.endsWith(".rgba.gz")) {
			GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
		} else {
			PngCodec.read(bytes).rgba
		}
	}

	fun loadPng(hash: String): ByteArray {
		val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
		val fileName = "$key.raw.png"
		val candidatePaths = listOf("assets/$fileName", "${wsPrefix}blobs/$fileName")
		return candidatePaths.firstNotNullOfOrNull { p ->
			zip.getEntry(p)?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
		} ?: error("Missing legacy raw PNG blob: $fileName")
	}

	fun loadRigObject(hash: String): ByteArray? {
		val candidates = listOf("${ProjectArchive.RIG_OBJECTS}/$hash.bin", "${wsPrefix}${ProjectArchive.WORKING_RIG_OBJECTS}/$hash.bin")
		return candidates.firstNotNullOfOrNull(::readEntryBytes)
	}

	override fun close() {
		runCatching { v3Session?.close() }
		runCatching { zip.close() }
		tempPrefixFile?.let { runCatching { Files.deleteIfExists(it) } }
	}

	companion object {
		private val json = Json { ignoreUnknownKeys = true }
		private val HASH = Regex("[0-9a-f]{64}")

		fun open(archivePath: Path): LegacyArchiveReader {
			val normalized = archivePath.toAbsolutePath().normalize()
			val committedEnd = ProjectFormatV3.findCommittedArchiveEndReadOnly(normalized)
			val tempPrefix = committedEnd?.let { ProjectFormatV3.copyCommittedPrefixToTempFile(normalized, it) }
			val readPath = tempPrefix ?: normalized
			val zip = try {
				ZipFile(readPath.toFile())
			} catch (failure: Throwable) {
				tempPrefix?.let { runCatching { Files.deleteIfExists(it) } }
				throw failure
			}
			try {
				val manifestEntry = requireNotNull(zip.getEntry(ProjectArchive.MANIFEST)) { "Missing manifest.json" }
				val manifest = json.parseToJsonElement(zip.getInputStream(manifestEntry).use { it.readBytes().decodeToString() }).jsonObject
				val projectId = manifest.getValue("projectId").jsonPrimitive.content
				val version = manifest["containerVersion"]?.jsonPrimitive?.intOrNull
					?: manifest["version"]?.jsonPrimitive?.intOrNull
					?: error("Missing container version in manifest.json")
				val presentation = zip.getEntry("workspace.json")?.let { e ->
					runCatching { json.parseToJsonElement(zip.getInputStream(e).use { it.readBytes().decodeToString() }).jsonObject }.getOrNull()
				} ?: JsonObject(emptyMap())

				return when {
					version >= ProjectFormatV3.VERSION -> {
						val session = V3ArchiveSession.open(
							path = readPath,
							preopenedZip = null,
							preopenedManifestJson = manifest,
							recover = false,
							allowRetiredLegacySchemas = true,
						)
						val headCommit = session.commits.firstOrNull { it.id == session.refs.headNodeId }
						val headTree = requireNotNull(headCommit?.treeHash ?: session.treeHashForNodeId(session.refs.headNodeId)) { "Missing v3 HEAD tree" }
						val (rawHead, legacySubtrees) = readRawV3SnapshotWithSubtrees(headTree, session.objectStore)
						LegacyArchiveReader(
							containerVersion = version,
							projectId = projectId,
							headRevisionId = headCommit?.revisionId,
							headSnapshotHash = headCommit?.snapshotHash,
							headSnapshot = rawHead,
							presentation = presentation,
							manifestSchemas = session.manifest.schemaRegistry,
							legacySubtreeNames = legacySubtrees,
							zip = zip,
							v3Session = session,
							tempPrefixFile = tempPrefix,
						)
					}
					version == 2 -> {
						val (headRevId, headSnapHash, rawHead) = readV2HeadSnapshot(zip)
						LegacyArchiveReader(version, projectId, headRevId, headSnapHash, rawHead, presentation, emptyMap(), emptySet(), zip, null, tempPrefix)
					}
					version == 1 -> {
						val (headRevId, headSnapHash, rawHead) = readV1HeadSnapshot(zip, projectId)
						LegacyArchiveReader(version, projectId, headRevId, headSnapHash, rawHead, presentation, emptyMap(), emptySet(), zip, null, tempPrefix)
					}
					else -> error("Unsupported legacy archive version: $version")
				}
			} catch (failure: Throwable) {
				runCatching { zip.close() }
				tempPrefix?.let { runCatching { Files.deleteIfExists(it) } }
				throw failure
			}
		}

		private fun readV1HeadSnapshot(zip: ZipFile, projectId: String): Triple<String?, String, JsonObject> {
			val prefix = "workspace/$projectId/"
			val headEntry = requireNotNull(zip.getEntry("${prefix}HEAD.json")) { "v1 archive missing HEAD.json" }
			val headJson = json.parseToJsonElement(zip.getInputStream(headEntry).use { it.readBytes().decodeToString() }).jsonObject
			val headId = headJson.getValue("headNodeId").jsonPrimitive.content
			val headNodeKey = WorkspaceRevisions.sha256(headId.encodeToByteArray())
			val nodeEntry = zip.getEntry("${prefix}history/nodes/$headNodeKey.json")
				?: zip.entries().asSequence().firstOrNull { e ->
					!e.isDirectory && e.name.startsWith("${prefix}history/nodes/") && e.name.endsWith(".json") &&
						runCatching {
							json.parseToJsonElement(zip.getInputStream(e).use { it.readBytes().decodeToString() }).jsonObject["id"]?.jsonPrimitive?.contentOrNull == headId
						}.getOrDefault(false)
				}
				?: error("v1 archive missing HEAD node: $headId")
			val nodeJson = json.parseToJsonElement(zip.getInputStream(nodeEntry).use { it.readBytes().decodeToString() }).jsonObject
			val headRevisionId = nodeJson["revisionId"]?.jsonPrimitive?.contentOrNull
			val snapHash = nodeJson.getValue("snapshotHash").jsonPrimitive.content
			val snapKey = WorkspaceStore.snapshotKey(snapHash)
			val snapEntry = requireNotNull(zip.getEntry("${prefix}history/snapshots/$snapKey.json")) { "v1 archive missing snapshot: $snapKey" }
			val raw = json.parseToJsonElement(zip.getInputStream(snapEntry).use { it.readBytes().decodeToString() }).jsonObject
			val rig = raw["rigEdits"] as? JsonObject ?: return Triple(headRevisionId, snapHash, raw)
			val changes = LinkedHashMap<String, JsonElement>()
			(rig["authoringJournal"] as? JsonObject)?.let { ref ->
				val keys = ref.getValue("chunks").jsonArray.map { it.jsonPrimitive.content }
				val entries = keys.flatMap { chunkKey ->
					val ce = requireNotNull(zip.getEntry("${prefix}history/journal/$chunkKey.json")) { "v1 missing journal chunk: $chunkKey" }
					json.parseToJsonElement(zip.getInputStream(ce).use { it.readBytes().decodeToString() }).jsonArray.map { it.jsonObject }
				}
				changes["authoringJournal"] = JsonArray(entries)
			}
			(rig["importedCmo3"] as? JsonObject)?.let { ref ->
				val hash = ref.getValue("payload").jsonPrimitive.content
				val pe = requireNotNull(zip.getEntry("${prefix}history/payloads/$hash.txt")) { "v1 missing payload: $hash" }
				changes["importedCmo3"] = JsonPrimitive(zip.getInputStream(pe).use { it.readBytes().decodeToString() })
			}
			(rig["simulations"] as? JsonArray)?.let { sims ->
				val resolved = WorkspaceStore.resolveBakes(sims) { hash ->
					val be = requireNotNull(zip.getEntry("${prefix}history/bakes/$hash.bin")) { "v1 missing bake: $hash" }
					WorkspaceStore.unpackBake(hash, zip.getInputStream(be).use { it.readBytes() })
				}
				if (resolved !== sims) changes["simulations"] = resolved
			}
			return Triple(headRevisionId, snapHash, if (changes.isEmpty()) raw else JsonObject(raw + ("rigEdits" to JsonObject(rig + changes))))
		}

		private fun readV2HeadSnapshot(zip: ZipFile): Triple<String?, String, JsonObject> {
			val headEntry = requireNotNull(zip.getEntry("history/HEAD.json")) { "v2 archive missing history/HEAD.json" }
			val headJson = json.parseToJsonElement(zip.getInputStream(headEntry).use { it.readBytes().decodeToString() }).jsonObject
			val headId = headJson.getValue("headNodeId").jsonPrimitive.content
			val headNodeKey = WorkspaceRevisions.sha256(headId.encodeToByteArray())
			val nodeEntry = zip.getEntry("history/nodes/$headNodeKey.json")
				?: zip.entries().asSequence().firstOrNull { e ->
					!e.isDirectory && e.name.startsWith("history/nodes/") && e.name.endsWith(".json") &&
						runCatching {
							json.parseToJsonElement(zip.getInputStream(e).use { it.readBytes().decodeToString() }).jsonObject["id"]?.jsonPrimitive?.contentOrNull == headId
						}.getOrDefault(false)
				}
				?: error("v2 archive missing HEAD node: $headId")
			val nodeJson = json.parseToJsonElement(zip.getInputStream(nodeEntry).use { it.readBytes().decodeToString() }).jsonObject
			val headRevisionId = nodeJson["revisionId"]?.jsonPrimitive?.contentOrNull
			val snapHash = nodeJson.getValue("snapshotHash").jsonPrimitive.content
			val snapKey = WorkspaceStore.snapshotKey(snapHash)
			val revEntry = requireNotNull(zip.getEntry("history/revisions/$snapKey.json")) { "v2 archive missing revision index: $snapKey" }
			val index = json.parseToJsonElement(zip.getInputStream(revEntry).use { it.readBytes().decodeToString() }).jsonObject
			return Triple(headRevisionId, snapHash, joinV2Revision(zip, index))
		}

		private fun joinV2Revision(zip: ZipFile, index: JsonObject): JsonObject {
			val nodes = index.getValue("nodes").jsonObject.mapValues { it.value.jsonPrimitive.content }
			val payloads = index["payloads"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
			val bakes = index["bakes"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
			fun readNode(folder: String, hash: String): JsonObject {
				val entry = requireNotNull(zip.getEntry("$folder/$hash.json")) { "Missing v2 node: $folder/$hash.json" }
				return json.parseToJsonElement(zip.getInputStream(entry).use { it.readBytes().decodeToString() }).jsonObject
			}
			fun value(kind: String): JsonObject? = nodes[kind]?.let { readNode("document/nodes/$kind", it).getValue("value").jsonObject }
			fun resolvePayload(cmd: JsonElement): JsonElement {
				val ref = (cmd as? JsonObject)?.takeIf { it.size == 1 }?.get("\$payload") ?: return cmd
				val hash = ref.jsonPrimitive.content
				require(hash in payloads) { "Missing v2 payload reference: $hash" }
				return readNode("document/nodes/payload", hash).getValue("value")
			}

			val snapshot = LinkedHashMap<String, JsonElement>()
			val directKinds = listOf("document", "settings", "source", "generation-source", "mesh-source", "placement-source", "layout", "assets", "materials", "layers")
			for (kind in directKinds) value(kind)?.let(snapshot::putAll)

			val rig = value("rig")?.getValue("rigEdits")?.jsonObject
			if (rig != null) {
				val edits = LinkedHashMap<String, JsonElement>(rig)
				(rig["simulations"] as? JsonArray)?.let { sims ->
					edits["simulations"] = WorkspaceStore.resolveBakes(sims) { hash ->
						require(hash in bakes) { "Missing v2 bake reference: $hash" }
						val be = requireNotNull(zip.getEntry("${ProjectArchive.BAKES}/$hash.bin")) { "Missing v2 bake: $hash" }
						WorkspaceStore.unpackBake(hash, zip.getInputStream(be).use { it.readBytes() })
					}
				}
				val authored = value("journal")?.getValue("entries")?.jsonArray?.let { entries ->
					if (payloads.isEmpty()) entries else JsonArray(entries.map(::resolvePayload))
				}
				val generated = index["overrides"]?.jsonPrimitive?.content?.let {
					readNode("document/overrides", it).getValue("entries").jsonArray
				}
				if (authored != null || generated != null) {
					val placed = generated.orEmpty().associate {
						it.jsonObject.getValue("index").jsonPrimitive.int to it.jsonObject.getValue("command")
					}
					val size = authored.orEmpty().size + generated.orEmpty().size
					val remaining = authored.orEmpty().iterator()
					edits["authoringJournal"] = JsonArray(List(size) { i -> placed[i] ?: remaining.next() })
				}
				value("mesh-seeds")?.get("meshSeeds")?.let { edits["meshSeeds"] = it }
				index["clips"]?.jsonPrimitive?.content?.let {
					edits.putAll(readNode("document/clips", it).getValue("value").jsonObject)
				}
				snapshot["rigEdits"] = JsonObject(edits)
			}
			return JsonObject(snapshot)
		}

		private val cleanRootTreeKeys = setOf("document", "settings", "source", "layout", "assets", "scene", "atlas", "layers", "rig")
		private val cleanRigTreeKeys = setOf("core", "modifierStack", "landmarks", "physics", "swings", "interiorEffects", "hitAreas", "clips", "simulations", "extensions")

		/** Reads ANY v3 root tree including pre-refactor legacy subtrees (`materials`, `generation-source`, `rig/journal`, `rig/importedCmo3`, etc.). */
		fun readRawV3Snapshot(rootTreeHash: String, store: V3ObjectStore): JsonObject =
			readRawV3SnapshotWithSubtrees(rootTreeHash, store).first

		fun readRawV3SnapshotWithSubtrees(rootTreeHash: String, store: V3ObjectStore): Pair<JsonObject, Set<String>> {
			fun readElem(hash: String): JsonElement {
				val obj = requireNotNull(store.get(hash)) { "Missing v3 object: $hash" }
				return ByteShuffleFloatCodec.decodeJson(obj.encoding, obj.bytes)
			}
			fun readObj(hash: String): JsonObject = readElem(hash).jsonObject
			val rootTree = readObj(rootTreeHash)
			val rootEntries = rootTree.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
			val legacySubtrees = LinkedHashSet<String>()
			for (k in rootEntries.keys - cleanRootTreeKeys) legacySubtrees += k
			val snapshot = LinkedHashMap<String, JsonElement>()
			val flatSubtrees = listOf(
				"document", "settings", "source", "generation-source", "mesh-source", "placement-source",
				"layout", "assets", "materials", "atlas", "layers",
			)
			for (k in flatSubtrees) rootEntries[k]?.let { snapshot.putAll(readObj(it)) }
			rootEntries["scene"]?.let { sceneHash ->
				val obj = requireNotNull(store.get(sceneHash)) { "Missing scene object" }
				val elem = ByteShuffleFloatCodec.decodeJson(obj.encoding, obj.bytes).jsonObject
				if (obj.type == PackObjectType.TREE && elem["kind"]?.jsonPrimitive?.contentOrNull == "scene-tree") {
					val entries = elem.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
					val scene = LinkedHashMap<String, JsonElement>()
					entries["__meta"]?.let { scene.putAll(readObj(it)) }
					entries["deformers"]?.let { scene["deformers"] = readElem(it) }
					entries["meshes"]?.let { mh ->
						val mt = readObj(mh)
						val order = mt.getValue("order").jsonArray.map { it.jsonPrimitive.content }
						val me = mt.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
						scene["meshes"] = JsonArray(order.map { key -> readElem(me.getValue(key)) })
					}
					entries["keyforms"]?.let { scene["keyforms"] = readElem(it) }
					snapshot["scene"] = JsonObject(scene)
				} else {
					snapshot["scene"] = elem
				}
			}
			rootEntries["rig"]?.let { rigHash ->
				val rigTree = readObj(rigHash)
				val rigEntries = rigTree.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
				for (k in rigEntries.keys - cleanRigTreeKeys) legacySubtrees += "rig/$k"
				val rig = LinkedHashMap<String, JsonElement>()
				rigEntries["core"]?.let { rig.putAll(readObj(it)) }
				rigEntries["importedCmo3"]?.let { rig["importedCmo3"] = readElem(it) }
				rigEntries["modifierStack"]?.let { sh ->
					val obj = requireNotNull(store.get(sh)) { "Missing modifierStack" }
					val elem = ByteShuffleFloatCodec.decodeJson(obj.encoding, obj.bytes).jsonObject
					if (obj.type == PackObjectType.TREE && elem["kind"]?.jsonPrimitive?.contentOrNull == "modifier-stack-tree") {
						val instancesKey = elem.getValue("instancesKey").jsonPrimitive.content
						val entries = elem.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
						val order = elem.getValue("order").jsonArray.map { it.jsonPrimitive.content }
						val meta = entries["__meta"]?.let(::readObj) ?: JsonObject(emptyMap())
						val result = LinkedHashMap<String, JsonElement>(meta)
						result[instancesKey] = JsonArray(order.map { k -> readElem(entries.getValue(k)) })
						rig["modifierStack"] = JsonObject(result)
					} else rig["modifierStack"] = elem
				}
				rigEntries["meshSeeds"]?.let { seedsHash ->
					val seedsTree = readObj(seedsHash)
					val entries = seedsTree.getValue("entries").jsonObject
					rig["meshSeeds"] = JsonObject(entries.mapValues { readObj(it.value.jsonPrimitive.content) })
				}
				rigEntries["landmarks"]?.let { rig["landmarks"] = readElem(it) }
				rigEntries["physics"]?.let { rig["physics"] = readElem(it) }
				rigEntries["warps"]?.let { rig["warps"] = readElem(it) }
				rigEntries["swings"]?.let { rig["swings"] = readElem(it) }
				rigEntries["interiorEffects"]?.let { rig["interiorEffects"] = readElem(it) }
				rigEntries["keyformSetEdits"]?.let { rig["keyformSets"] = readElem(it) }
				rigEntries["hitAreas"]?.let { rig["hitAreas"] = readElem(it) }
				rigEntries["clips"]?.let { rig.putAll(readObj(it)) }
				rigEntries["simulations"]?.let { simsHash ->
					val sims = readElem(simsHash).jsonArray
					rig["simulations"] = buildJsonArray {
						for (e in sims) {
							val o = e as? JsonObject
							val ref = (o?.get("bake") as? JsonObject)?.takeIf { it.size == 1 && WorkspaceStore.BAKE_REF in it }
							if (ref == null) add(e) else {
								add(JsonObject(o + ("bake" to readObj(ref.getValue(WorkspaceStore.BAKE_REF).jsonPrimitive.content))))
							}
						}
					}
				}
				val authored = rigEntries["journal"]?.let { jh ->
					when (val je = readElem(jh)) {
						is JsonArray -> je.toList()
						is JsonObject -> {
							val chunks = je.getValue("chunks").jsonArray.map { it.jsonPrimitive.content }
							chunks.flatMap { ch -> readElem(ch).jsonArray }
						}
						else -> emptyList()
					}
				}
				val generated = rigEntries["overrides"]?.let { oh ->
					readObj(oh).getValue("entries").jsonArray.map { it.jsonObject }
				}
				if (authored != null || generated != null) {
					val placed = generated.orEmpty().associate {
						it.getValue("index").jsonPrimitive.int to it.getValue("command")
					}
					val size = authored.orEmpty().size + generated.orEmpty().size
					val iter = authored.orEmpty().iterator()
					rig["authoringJournal"] = JsonArray(List(size) { idx -> placed[idx] ?: iter.next() })
				}
				rigEntries["extensions"]?.let { rig.putAll(readObj(it)) }
				snapshot["rigEdits"] = JsonObject(rig)
			}
			return JsonObject(snapshot) to legacySubtrees
		}
	}
}
