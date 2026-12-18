package io.github.psd2live.core.modifier

import io.github.psd2live.core.*
import io.github.psd2live.document.*
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.RigIrObjects
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * Non-authoritative binary cache codec and fast-path restorer for modifier-stack HEAD previews.
 *
 * Stores deduplicated [RigIrObjects] (frame / deformers / meshes with `textures.pages` stripped),
 * [ModifierEvaluation] metadata, capabilities, and optional non-PNG [CubismRuntimeBundle] assets
 * (`.moc3`, `.model3.json`, sidecars) compressed with fast DEFLATE.
 *
 * Rebuilding from source + modifier replay remains the sole source of truth: any missing entry,
 * fingerprint mismatch, binding-key mismatch, or corrupt payload returns `null` so the caller
 * falls back cleanly to a full cold build.
 */
internal object ModifierHeadCacheCodec {
	private const val MAGIC = 0x504D4843 // "PMHC"
	private const val VERSION = 1
	private const val FORMAT = "psd2live-modifier-head"
	private val json = Json { ignoreUnknownKeys = true }

	/**
	 * Deterministic cross-process fingerprint covering every non-document input that can affect
	 * modifier-stack evaluation or runtime bundle compilation.
	 */
	fun fingerprint(
		revision: String,
		config: PipelineConfig,
		rawSourceRotations: Boolean,
		language: String = io.github.psd2live.i18n.I18n.currentLanguage.tag,
		store: ModifierPluginStore = ModifierPluginStore.shared,
	): String {
		val digest = MessageDigest.getInstance("SHA-256")
		fun put(value: String) {
			val bytes = value.encodeToByteArray()
			digest.update(
				byteArrayOf(
					(bytes.size ushr 24).toByte(),
					(bytes.size ushr 16).toByte(),
					(bytes.size ushr 8).toByte(),
					bytes.size.toByte(),
				)
			)
			digest.update(bytes)
		}
		put(FORMAT)
		put(VERSION.toString())
		put(Compiler.version)
		put(revision)
		put(language)
		put(rawSourceRotations.toString())
		put(config.runtimeTarget.name)
		// Scope plugin hashing strictly to the resolved plugin references (and their dependencies)
		// actually used by this project's modifierStack so installing/upgrading/toggling unrelated
		// plugins never invalidates saved projects' modifier-head.bin.
		val stack = config.rigEdits.modifierStack?.let { runCatching { RigModifierStack.fromJson(it) }.getOrNull() }
		val usedReferences = LinkedHashSet<ModifierPluginReference>()
		val unresolved = ArrayList<String>()
		if (stack != null) {
			val installedPackages = store.packages()
			for (instance in stack.instances) {
				if (!instance.enabled || instance.id in stack.appliedNodes) continue
				if (instance.plugin == null && instance.type == SkeletonSkinModifier.TYPE && instance.version == 1) continue
				val resolved = resolveUsedPluginReference(instance, store, installedPackages)
				if (resolved != null) {
					usedReferences += resolved
				} else {
					unresolved += "${instance.type}@${instance.version}:${instance.plugin?.id.orEmpty()}:${instance.plugin?.version.orEmpty()}:${instance.plugin?.digest.orEmpty()}"
				}
			}
		}
		for (ref in usedReferences.sortedWith(compareBy({ it.id }, { it.version }, { it.digest }))) {
			val resolution = store.resolution(ref)
			put("ref")
			put(ref.id)
			put(ref.version)
			put(ref.digest)
			put(resolution.available.toString())
			ref.dependencyDigests.toSortedMap().forEach { (depId, depDigest) ->
				put("lock:$depId=$depDigest")
			}
			for (dep in resolution.dependencies.sortedWith(compareBy({ it.id }, { it.version }, { it.digest }))) {
				put("dep:${dep.id}@${dep.version}:${dep.digest}")
			}
		}
		for (token in unresolved.sorted()) {
			put("unresolved:$token")
		}
		return java.util.HexFormat.of().formatHex(digest.digest())
	}

	private fun resolveUsedPluginReference(
		instance: RigModifierInstance,
		store: ModifierPluginStore,
		installedPackages: List<InstalledModifierPlugin>,
	): ModifierPluginReference? {
		val exact = instance.plugin
		if (exact != null) {
			val matched = installedPackages.firstOrNull { it.reference == exact } ?: store.findRunnable(exact)
			if (matched != null && matched.manifest.algorithms.any { algorithm ->
				algorithm.version == instance.version && (algorithm.type == instance.type || instance.type in algorithm.aliases)
			}) {
				return exact
			}
			val resolvedVersion = BuiltinModifierPlugins.resolveVersion(instance.type, instance.version, exact)
			return BuiltinModifierPlugins.reference(instance.type, resolvedVersion) ?: exact
		}
		val resolvedVersion = BuiltinModifierPlugins.resolveVersion(instance.type, instance.version, null)
		return BuiltinModifierPlugins.reference(instance.type, resolvedVersion)
			?: ModifierPluginCatalog.algorithm(instance.type, instance.version, store)?.first?.reference
	}

	/**
	 * Encodes [model] (a completed modifier-stack build) into a self-contained, deduplicated binary blob.
	 * Returns `null` when [model] does not have the required evaluation snapshot or ordinary base binding key.
	 */
	fun encode(model: RigPreviewModel, fingerprint: String): ByteArray? {
		val snapshot = model.modifierEvaluation ?: return null
		val finalOutput = model.rig.modifierOutput ?: return null
		val bindingKey = model.sources.bindingKey ?: return null
		val ordinary = RigModifierPipeline.ordinaryConfig(model.config)
		if (ordinary.rigEdits.importedCmo3 != null || RigLayerDeletion.deferred(ordinary)) return null
		val baseAuthored = model.sources.authored(ordinary.rigEdits)
		val encodedBase = MaterializedRigCodec.encode(baseAuthored, bindingKey)

		// Content-addressed pool of RigIrObjects byte arrays (frames, deformers, meshes) deduplicated across all stages.
		val pool = ArrayList<ByteArray>()
		val poolIndex = HashMap<ByteKey, Int>()
		fun intern(bytes: ByteArray): Int = poolIndex.getOrPut(ByteKey(bytes)) {
			val idx = pool.size
			pool += bytes
			idx
		}
		fun internObjects(objects: RigIrObjects.Objects): JsonObject = buildJsonObject {
			put("frame", intern(objects.frame))
			put("deformers", JsonArray(objects.deformers.map { JsonPrimitive(intern(it)) }))
			put("meshes", JsonArray(objects.meshes.map { JsonPrimitive(intern(it)) }))
		}
		fun internIr(ir: RigIR): JsonObject {
			val stripped = if (ir.textures.pages.isEmpty()) ir else ir.copy(textures = ir.textures.copy(pages = emptyList()))
			return internObjects(RigIrObjects.split(stripped))
		}

		val baseRigRef = internObjects(encodedBase.objects)
		val authoredIrRef = internIr(snapshot.authored)
		val finalOutputRef = internIr(finalOutput)
		val stageOutputRefs = snapshot.outputs.map(::internIr)

		// Optional compiled non-PNG CubismRuntimeBundle assets (only if already materialized, never forcing compile on save).
		val bundleBlobs = ArrayList<ByteArray>()
		var bundleManifest: String? = null
		var bundleTexturePaths: List<String>? = null
		val bundleNonPngMeta = ArrayList<JsonObject>()
		if (model.runtimeBundle.isMaterialized) {
			val manifestPath = model.runtimeBundle.manifestPath
			val assets = model.runtimeBundle.assets
			val manifestAsset = assets.firstOrNull { it.path == manifestPath }
			if (manifestAsset != null) {
				val parsedManifest = runCatching { Moc3.readModel3(manifestAsset.bytes.decodeToString()) }.getOrNull()
				val textures = parsedManifest?.fileReferences?.textures
				if (textures != null) {
					val textureSet = textures.toSet()
					bundleManifest = manifestPath
					bundleTexturePaths = textures
					for (asset in assets) {
						if (asset.path in textureSet) continue
						val idx = bundleBlobs.size
						bundleBlobs += asset.bytes
						bundleNonPngMeta += buildJsonObject {
							put("path", asset.path)
							put("blob", idx)
						}
					}
				}
			}
		}

		val header = buildJsonObject {
			put("format", FORMAT)
			put("version", VERSION)
			put("build", Compiler.version)
			put("fingerprint", fingerprint)
			put("binding_key", bindingKey)
			put("base_rig_header", encodedBase.header)
			put("base_rig_ref", baseRigRef)
			put("authored_ir_ref", authoredIrRef)
			put("final_output_ref", finalOutputRef)
			put("stage_output_refs", JsonArray(stageOutputRefs))
			put("entries", JsonArray(snapshot.entries.map(::encodeEvaluation)))
			putJsonObject("capabilities") {
				snapshot.capabilities.toSortedMap().forEach { (id, cap) ->
					put(id, json.encodeToJsonElement(ModifierCapability.serializer(), cap))
				}
			}
			if (bundleManifest != null && bundleTexturePaths != null) {
				put("bundle_manifest", bundleManifest)
				put("bundle_textures", JsonArray(bundleTexturePaths.map(::JsonPrimitive)))
				put("bundle_assets", JsonArray(bundleNonPngMeta))
			}
		}.toString().encodeToByteArray()

		val rawOut = ByteArrayOutputStream(header.size + 65536)
		DeflaterOutputStream(rawOut, Deflater(Deflater.BEST_SPEED)).use { deflate ->
			DataOutputStream(deflate).use { out ->
				out.writeInt(MAGIC)
				out.writeInt(VERSION)
				out.writeInt(header.size)
				out.write(header)
				out.writeInt(pool.size)
				for (item in pool) {
					out.writeInt(item.size)
					out.write(item)
				}
				out.writeInt(bundleBlobs.size)
				for (blob in bundleBlobs) {
					out.writeInt(blob.size)
					out.write(blob)
				}
			}
		}
		return rawOut.toByteArray()
	}

	/**
	 * Attempts to reconstruct a complete [RigPreviewModel] from cached [bytes] without running
	 * mesh triangulation, modifier evaluation, external modifier workers, or `.moc3` compilation.
	 *
	 * Returns `null` on any mismatch or corruption so the caller falls back to a full cold build.
	 */
	fun tryRestore(
		pipeline: PSD2LivePipeline,
		artwork: SourceArt,
		config: PipelineConfig,
		expectedFingerprint: String?,
		bytes: ByteArray,
		progress: ProgressListener,
		previousAtlas: PackedAtlas?,
		buildInputs: Any?,
		requireActiveForMissingPlugins: Boolean = false,
	): RigPreviewModel? {
		val stackJson = config.rigEdits.modifierStack ?: return null
		val stack = RigModifierStack.fromJson(stackJson)
		val ordinary = RigModifierPipeline.ordinaryConfig(config)
		if (!pipeline.materializable(ordinary) || RigLayerDeletion.deferred(ordinary)) return null
		val missingIds = if (requireActiveForMissingPlugins) {
			ModifierPluginCatalog.missingInstances(stack).mapTo(HashSet()) { it.id }
		} else {
			emptySet()
		}

		// Overlap CPU-heavy modifier cache payload + base rig decoding with analyze + atlas packing.
		val decodeFuture = java.util.concurrent.CompletableFuture.supplyAsync {
			val payload = try {
				decodePayload(bytes, expectedFingerprint, stack)
			} catch (_: Exception) {
				null
			} ?: return@supplyAsync null
			if (missingIds.isNotEmpty()) {
				val entryById = payload.entries.associateBy { it.instance.id }
				if (missingIds.none { entryById[it]?.status == ModifierStatus.ACTIVE }) return@supplyAsync null
			}
			val base = try {
				MaterializedRigCodec.decode(payload.baseRigHeader, payload.baseRigObjects)
			} catch (_: Exception) {
				null
			} ?: return@supplyAsync null
			val puppet = try {
				RigIrMapper.fromIr(payload.finalOutput)
			} catch (_: Exception) {
				null
			} ?: return@supplyAsync null
			Triple(payload, base, puppet)
		}

		// Lightweight analyze + atlas pack ONLY (no mesh triangulation, no PNG encoding, no modifiers).
		val ordinaryMeshConfig = ordinary.copy(meshOnly = true)
		val inputs = try {
			pipeline.ordinaryGenerationInputs(
				artwork,
				ordinaryMeshConfig,
				ProgressListener { message, fraction -> progress.update(message, fraction * 0.65) },
				previousAtlas,
			)
		} catch (failure: Throwable) {
			decodeFuture.cancel(true)
			throw failure
		}
		val (decoded, baseDecoded, puppet) = try {
			decodeFuture.get()
		} catch (_: Exception) {
			null
		} ?: return null
		if (inputs.bindingKey != decoded.bindingKey) return null

		progress.update("Restoring cached modifier rig", 0.75)

		// Reconstruct ordinary base AuthoredRig and rebind to the freshly packed atlas.
		val reboundBase = PuppetSourceAtlas.build(inputs.analyses.textures, inputs.atlas)
			.let { (atlas, sources) -> baseDecoded.authored.reboundTo(atlas, sources) }
		val (baseAtlas, baseRigFinished) = RigLayerDeletion.compact(
			inputs.atlas,
			inputs.visible,
			inputs.visible,
			reboundBase.finished(ordinary.rigEdits, ordinary.layerVisibility, ordinary.drawOrderOverrides, SeeThroughLayers.Settings.of(ordinary)),
			ordinaryMeshConfig,
			previousAtlas,
		)

		val finalOutput = decoded.finalOutput

		val skin = stack.instances.singleOrNull { it.enabled && it.type == SkeletonSkinModifier.TYPE }
		val binding = config.rigEdits.skeleton?.takeIf {
			it.enabled && skin != null &&
				decoded.entries.any { entry -> entry.instance.id == skin.id && entry.status == ModifierStatus.ACTIVE }
		}?.let { skeleton ->
			val source = RigModifierSource(
				RigModifierPipeline.bindingAnalysis(inputs.visible, ordinaryMeshConfig),
				baseAtlas,
				config,
				baseRigFinished.layerIdByDrawableId,
				baseRigFinished.copiedDrawableIds,
				baseRigFinished.puppet,
				pipeline.meshCache,
				artwork,
			)
			SkeletonSkinModifier.bindingInput(puppet, source, skeleton)
		}

		val evaluated = baseRigFinished.withModifierMeshes(puppet, finalOutput.textures.tileArt)
			.copy(
				modifierOutput = finalOutput,
				modifierReport = RigModifierResult(finalOutput, decoded.entries).report(),
				skeletonInput = binding,
			)
		val extra = RigModifierRasterAssets.layers(evaluated, config)
			.filterNot { it.source.id.raw in baseAtlas.placementByLayerId }
		val appended = RigModifierRasterAssets.append(baseAtlas, extra, config)
		val arranged = RigModifierRasterAssets.arranged(extra, config)
		val composed = when {
			extra.isEmpty() -> inputs.visible
			arranged -> inputs.visible.copy(layers = RigModifierRasterAssets.sourceOrder(inputs.visible.layers, extra))
			else -> inputs.visible.copy(layers = inputs.visible.layers + extra)
		}
		val atlas = if (arranged) AtlasLayout.pack(composed.layers, config, previous = previousAtlas) else appended
		val rig = if (arranged) {
			RigLayerDeletion.rebind(evaluated, composed, appended, composed, atlas) ?: return null
		} else evaluated

		progress.update("Restoring runtime preview bundle", 0.92)
		val bundle = restoreRuntimeBundle(pipeline, composed, atlas, rig, config, decoded)

		val skeleton = config.rigEdits.skeleton
		val layout = skeleton?.copy(manualWeights = emptyMap(), bones = skeleton.bones.map { it.copy(blendWidth = null) })
		val skinActive = stack.instances.any { it.enabled && it.type == SkeletonSkinModifier.TYPE } ||
			stack.appliedCapabilities.any { it.type == SkeletonSkinModifier.TYPE }
		val evalContext = listOf(
			artwork,
			config.copy(atlasArrangement = null, rigEdits = config.rigEdits.copy(modifierStack = null, skeleton = layout)),
			skinActive,
			baseAtlas.placementByLayerId,
			baseAtlas.fit,
			baseAtlas.footprints,
			io.github.psd2live.i18n.I18n.currentLanguage,
			pipeline.rawSourceRotations,
		) to true

		val snapshot = RigModifierEvaluationCache.Snapshot(
			context = evalContext,
			authored = decoded.authoredIr,
			stack = stack,
			entries = decoded.entries,
			outputs = decoded.stageOutputs,
			plugins = ModifierPluginStore.shared.revision.value,
			buildInputs = buildInputs,
			capabilities = decoded.capabilities,
			generatedOutputs = decoded.stageOutputs.mapIndexed { idx, out ->
				val instId = stack.instances.getOrNull(idx)?.id
				out.takeIf {
					instId != null &&
						decoded.entries.getOrNull(idx)?.status == ModifierStatus.ACTIVE &&
						stack.overrides[instId].isNullOrEmpty()
				}
			},
		)

		val sources = PreviewRigSources.materialized(ordinary.rigEdits, reboundBase, inputs.bindingKey) {
			pipeline.generatedBaseOf(artwork, ordinaryMeshConfig, ordinaryMaterials = true).first
		}
		progress.update("Restored cached modifier preview", 1.0)
		return RigPreviewModel(
			analysis = composed,
			atlas = atlas,
			rig = rig,
			config = config,
			runtimeBundle = bundle,
			sources = sources,
			generationAtlas = inputs.atlas.takeIf { it !== baseAtlas },
			modifierAuthorAtlas = baseAtlas,
			modifierAuthorAnalysis = inputs.visible,
		).also {
			it.modifierEvaluation = snapshot
			// Leave modifierBaseSnapshot null so any follow-up edit that runs RigModifierPipeline.build
			// computes full canonical texture pages for modifier algorithms cleanly.
			it.modifierBaseSnapshot = null
			it.modifierBuildOwner = pipeline.modifierBuildOwner
			RigBuildProfile.count("modifier head cache hits")
		}
	}

	private fun restoreRuntimeBundle(
		pipeline: PSD2LivePipeline,
		analysis: PipelineAnalysis,
		atlas: PackedAtlas,
		rig: BuiltRig,
		config: PipelineConfig,
		decoded: DecodedPayload,
	): CubismRuntimeBundle {
		val manifestPath = decoded.bundleManifest
		val texturePaths = decoded.bundleTexturePaths
		val nonPngAssets = decoded.bundleNonPngAssets
		if (manifestPath != null && texturePaths != null && nonPngAssets != null && texturePaths.size == atlas.pages.size) {
			return CubismRuntimeBundle.deferred {
				val textureAssets = atlas.pages.parallelStream().map { page ->
					if (page.hasCanonicalPng) page.png else page.previewPng
				}.toList().mapIndexed { index, png ->
					CubismRuntimeAsset(texturePaths[index], png)
				}
				CubismRuntimeBundle(manifestPath, nonPngAssets + textureAssets)
			}
		}
		return CubismRuntimeBundle.deferred {
			pipeline.buildRuntimeBundle("psd2live-preview", analysis, atlas, rig, config).first
		}
	}

	private class StageRef(
		val frame: Int,
		val deformers: IntArray,
		val meshes: IntArray,
	)

	/**
	 * Lazily joins intermediate stage [RigIR] outputs on first indexed access so project open
	 * avoids deserializing all intermediate modifier stages into JVM heap until a follow-up edit
	 * actually inspects them.
	 */
	private class LazyStageOutputs(
		private val pool: List<ByteArray>,
		private val refs: List<StageRef>,
	) : AbstractList<RigIR>() {
		private val decoded = arrayOfNulls<RigIR>(refs.size)

		override val size: Int get() = refs.size

		override fun get(index: Int): RigIR {
			if (index !in refs.indices) throw IndexOutOfBoundsException("Index $index out of bounds for length ${refs.size}")
			decoded[index]?.let { return it }
			return synchronized(decoded) {
				decoded[index]?.let { return@synchronized it }
				val ref = refs[index]
				val objects = RigIrObjects.Objects(
					frame = pool[ref.frame],
					deformers = ref.deformers.map { pool[it] },
					meshes = ref.meshes.map { pool[it] },
				)
				RigIrObjects.join(objects).also { decoded[index] = it }
			}
		}
	}

	private class DecodedPayload(
		val bindingKey: String,
		val baseRigHeader: JsonObject,
		val baseRigObjects: RigIrObjects.Objects,
		val authoredIr: RigIR,
		val finalOutput: RigIR,
		val stageOutputs: List<RigIR>,
		val entries: List<ModifierEvaluation>,
		val capabilities: Map<String, ModifierCapability>,
		val bundleManifest: String?,
		val bundleTexturePaths: List<String>?,
		val bundleNonPngAssets: List<CubismRuntimeAsset>?,
	)

	private fun decodePayload(bytes: ByteArray, expectedFingerprint: String?, stack: RigModifierStack): DecodedPayload? {
		InflaterInputStream(ByteArrayInputStream(bytes)).use { inflate ->
			DataInputStream(inflate).use { input ->
				if (input.readInt() != MAGIC) throw IOException("Invalid modifier head cache magic")
				if (input.readInt() != VERSION) throw IOException("Unsupported modifier head cache version")
				val headerSize = input.readInt()
				if (headerSize <= 0 || headerSize > 64 * 1024 * 1024) throw IOException("Invalid header size")
				val headerBytes = ByteArray(headerSize).also(input::readFully)
				val header = json.parseToJsonElement(headerBytes.decodeToString()).jsonObject
				if (header["format"]?.jsonPrimitive?.contentOrNull != FORMAT) return null
				if (header["version"]?.jsonPrimitive?.intOrNull != VERSION) return null
				if (header["build"]?.jsonPrimitive?.contentOrNull != Compiler.version) return null
				if (expectedFingerprint != null && header["fingerprint"]?.jsonPrimitive?.contentOrNull != expectedFingerprint) return null

				val poolSize = input.readInt()
				if (poolSize < 0 || poolSize > 500_000) throw IOException("Invalid pool size")
				val pool = ArrayList<ByteArray>(poolSize)
				repeat(poolSize) {
					val len = input.readInt()
					if (len < 0 || len > 64 * 1024 * 1024) throw IOException("Invalid pool item size")
					pool += ByteArray(len).also(input::readFully)
				}

				val blobCount = input.readInt()
				if (blobCount < 0 || blobCount > 10_000) throw IOException("Invalid bundle blob count")
				val blobs = ArrayList<ByteArray>(blobCount)
				repeat(blobCount) {
					val len = input.readInt()
					if (len < 0 || len > 64 * 1024 * 1024) throw IOException("Invalid bundle blob size")
					blobs += ByteArray(len).also(input::readFully)
				}

				fun readStageRef(ref: JsonObject): StageRef {
					val frame = ref.getValue("frame").jsonPrimitive.int
					val deformersArr = ref.getValue("deformers").jsonArray
					val deformers = IntArray(deformersArr.size) { deformersArr[it].jsonPrimitive.int }
					val meshesArr = ref.getValue("meshes").jsonArray
					val meshes = IntArray(meshesArr.size) { meshesArr[it].jsonPrimitive.int }
					if (frame !in pool.indices || deformers.any { it !in pool.indices } || meshes.any { it !in pool.indices }) {
						throw IOException("Modifier head cache pool index out of range")
					}
					return StageRef(frame, deformers, meshes)
				}

				fun readObjects(ref: JsonObject): RigIrObjects.Objects {
					val parsed = readStageRef(ref)
					return RigIrObjects.Objects(
						frame = pool[parsed.frame],
						deformers = parsed.deformers.map { pool[it] },
						meshes = parsed.meshes.map { pool[it] },
					)
				}

				val entryArray = header.getValue("entries").jsonArray
				val stageRefsJson = header.getValue("stage_output_refs").jsonArray
				if (entryArray.size != stack.instances.size || stageRefsJson.size != stack.instances.size) return null

				val entries = entryArray.mapIndexed { index, element ->
					decodeEvaluation(stack.instances[index], element.jsonObject)
				}
				val capabilities = header.getValue("capabilities").jsonObject.mapValues { (_, value) ->
					json.decodeFromJsonElement(ModifierCapability.serializer(), value)
				}

				val baseRigObjects = readObjects(header.getValue("base_rig_ref").jsonObject)
				val authoredIr = RigIrObjects.join(readObjects(header.getValue("authored_ir_ref").jsonObject))
				val finalOutput = RigIrObjects.join(readObjects(header.getValue("final_output_ref").jsonObject))
				val stageRefs = stageRefsJson.map { readStageRef(it.jsonObject) }
				val stageOutputs: List<RigIR> = LazyStageOutputs(pool, stageRefs)

				val bundleManifest = header["bundle_manifest"]?.jsonPrimitive?.contentOrNull
				val bundleTexturePaths = header["bundle_textures"]?.jsonArray?.map { it.jsonPrimitive.content }
				val bundleNonPngAssets = header["bundle_assets"]?.jsonArray?.map { element ->
					val obj = element.jsonObject
					CubismRuntimeAsset(obj.getValue("path").jsonPrimitive.content, blobs[obj.getValue("blob").jsonPrimitive.int])
				}

				return DecodedPayload(
					bindingKey = header.getValue("binding_key").jsonPrimitive.content,
					baseRigHeader = header.getValue("base_rig_header").jsonObject,
					baseRigObjects = baseRigObjects,
					authoredIr = authoredIr,
					finalOutput = finalOutput,
					stageOutputs = stageOutputs,
					entries = entries,
					capabilities = capabilities,
					bundleManifest = bundleManifest,
					bundleTexturePaths = bundleTexturePaths,
					bundleNonPngAssets = bundleNonPngAssets,
				)
			}
		}
	}

	private fun encodeEvaluation(entry: ModifierEvaluation): JsonObject = buildJsonObject {
		put("status", entry.status.name)
		if (entry.missingDependencies.isNotEmpty()) {
			put("missing", JsonArray(entry.missingDependencies.map(::JsonPrimitive)))
		}
		if (entry.contributions.isNotEmpty()) {
			put("contributions", JsonArray(entry.contributions.map { c ->
				buildJsonObject {
					put("kind", c.kind)
					put("id", c.id)
					put("change", c.change.name)
					c.mask?.let { m ->
						putJsonObject("mask") {
							put("target", m.target)
							put("before", JsonArray(m.before.map(::JsonPrimitive)))
							put("after", JsonArray(m.after.map(::JsonPrimitive)))
							put("beforeInverted", m.beforeInverted)
							put("afterInverted", m.afterInverted)
						}
					}
					c.physicsSlot?.let { put("physicsSlot", it) }
				}
			}))
		}
		if (entry.ownedKeyforms.isNotEmpty()) {
			put("ownedKeyforms", JsonArray(entry.ownedKeyforms.map { k ->
				buildJsonObject {
					put("kind", k.kind)
					put("id", k.id)
					put("parameter", k.parameter)
					k.channel?.let { put("channel", it) }
					k.key?.let { keyMap ->
						putJsonObject("key") {
							keyMap.forEach { (p, v) -> put(p, java.lang.Float.floatToRawIntBits(v)) }
						}
					}
				}
			}))
		}
		if (entry.overrideIssues.isNotEmpty()) {
			put("overrideIssues", JsonArray(entry.overrideIssues.map { issue ->
				buildJsonObject {
					put("kind", issue.kind.name)
					put("generator", issue.generator)
					put("target", issue.target)
					putJsonObject("key") {
						issue.key.forEach { (p, v) -> put(p, java.lang.Float.floatToRawIntBits(v)) }
					}
					put("points", issue.points)
					put("total", issue.total)
					issue.reason?.let { put("reason", it.name) }
					issue.channel?.let { put("channel", it) }
				}
			}))
		}
		entry.error?.let { put("error", it) }
		entry.errorDetails?.let { put("errorDetails", it) }
		entry.algorithmWrites?.let { writes ->
			put("algorithmWrites", JsonArray(writes.map { w ->
				buildJsonObject { put("kind", w.kind); put("id", w.id) }
			}))
		}
	}

	private fun decodeEvaluation(instance: RigModifierInstance, obj: JsonObject): ModifierEvaluation {
		val status = ModifierStatus.valueOf(obj.getValue("status").jsonPrimitive.content)
		val missing = obj["missing"]?.jsonArray?.mapTo(LinkedHashSet()) { it.jsonPrimitive.content }.orEmpty()
		val contributions = obj["contributions"]?.jsonArray?.map { el ->
			val c = el.jsonObject
			val mask = c["mask"]?.jsonObject?.let { m ->
				ModifierMaskRelation(
					target = m.getValue("target").jsonPrimitive.content,
					before = m.getValue("before").jsonArray.map { it.jsonPrimitive.content },
					after = m.getValue("after").jsonArray.map { it.jsonPrimitive.content },
					beforeInverted = m.getValue("beforeInverted").jsonPrimitive.boolean,
					afterInverted = m.getValue("afterInverted").jsonPrimitive.boolean,
				)
			}
			ModifierContribution(
				kind = c.getValue("kind").jsonPrimitive.content,
				id = c.getValue("id").jsonPrimitive.content,
				change = ModifierChange.valueOf(c.getValue("change").jsonPrimitive.content),
				mask = mask,
				physicsSlot = c["physicsSlot"]?.jsonPrimitive?.contentOrNull,
			)
		}.orEmpty()
		val ownedKeyforms = obj["ownedKeyforms"]?.jsonArray?.map { el ->
			val k = el.jsonObject
			val keyMap = k["key"]?.jsonObject?.mapValues { (_, v) ->
				java.lang.Float.intBitsToFloat(v.jsonPrimitive.int)
			}
			ModifierKeyform(
				kind = k.getValue("kind").jsonPrimitive.content,
				id = k.getValue("id").jsonPrimitive.content,
				parameter = k.getValue("parameter").jsonPrimitive.content,
				channel = k["channel"]?.jsonPrimitive?.contentOrNull,
				key = keyMap,
			)
		}.orEmpty()
		val overrideIssues = obj["overrideIssues"]?.jsonArray?.map { el ->
			val i = el.jsonObject
			GeneratedOverrideIssue(
				kind = GeneratedOverrideIssueKind.valueOf(i.getValue("kind").jsonPrimitive.content),
				generator = i.getValue("generator").jsonPrimitive.content,
				target = i.getValue("target").jsonPrimitive.content,
				key = i.getValue("key").jsonObject.mapValues { (_, v) ->
					java.lang.Float.intBitsToFloat(v.jsonPrimitive.int)
				},
				points = i.getValue("points").jsonPrimitive.int,
				total = i.getValue("total").jsonPrimitive.int,
				reason = i["reason"]?.jsonPrimitive?.contentOrNull?.let(GeneratedOverrideOrphanReason::valueOf),
				channel = i["channel"]?.jsonPrimitive?.contentOrNull,
			)
		}.orEmpty()
		val algorithmWrites = obj["algorithmWrites"]?.jsonArray?.map { el ->
			val w = el.jsonObject
			ModifierWrite(w.getValue("kind").jsonPrimitive.content, w.getValue("id").jsonPrimitive.content)
		}
		return ModifierEvaluation(
			instance = instance,
			status = status,
			missingDependencies = missing,
			contributions = contributions,
			ownedKeyforms = ownedKeyforms,
			overrideIssues = overrideIssues,
			error = obj["error"]?.jsonPrimitive?.contentOrNull,
			errorDetails = obj["errorDetails"]?.jsonPrimitive?.contentOrNull,
			algorithmWrites = algorithmWrites,
		)
	}

	private class ByteKey(val bytes: ByteArray) {
		private val hash = bytes.contentHashCode()
		override fun equals(other: Any?) = other is ByteKey && bytes.contentEquals(other.bytes)
		override fun hashCode() = hash
	}
}
