/** Registry and orchestration service for exporting rigs through the neutral IR. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.ExportRegistry
import io.github.psd2live.format.compile.ExportReport
import io.github.psd2live.format.compile.ExportTarget
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.targets.raster.RasterTargets
import java.nio.file.Files
import java.nio.file.Path
import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.eval.NativeGeometryEvaluator
import io.github.psd2live.format.eval.P2lRuntime

/** Every export target this build offers, compiled from one rig through the neutral IR. */
object ExportService {
	/**
	 * Geometry for targets that bake deformation: the Rust runtime when its library is present (faster, and
	 * pose for pose the editor's evaluation), else the editor's evaluator.
	 */
	val geometry: GeometryEvaluator by lazy {
		runCatching { P2lRuntime.load()?.let(::NativeGeometryEvaluator) }.getOrNull() ?: IrGeometryEvaluator
	}

	/**
	 * Skeletal-animation targets that bake parameters into additive animations. Their combined poses still differ
	 * visibly from the editor, so the editor's menu leaves them out; the command line marks them experimental.
	 * Unity stays in the menu: its importer installs itself once, so more than one character can be exported.
	 */
	val experimental: Set<String> = setOf("spine", "dragonbones", "gltf")

	fun registry(
		config: PipelineConfig,
		divisionsByWarpId: Map<String, Pair<Int, Int>> = emptyMap(),
	): ExportRegistry = ExportRegistry(listOf(
		Moc3Target,
		Cmo3Target { BezierWarp.configureEditor(it, config.rigEdits, divisionsByWarpId) },
		io.github.psd2live.targets.cubism.VTubeStudioTarget,
		io.github.psd2live.targets.psd.PosedPsdTarget(IrFrameRenderer),
		io.github.psd2live.targets.spine.SpineTarget(geometry),
		io.github.psd2live.targets.dragonbones.DragonBonesTarget(geometry),
		io.github.psd2live.targets.runtime.P2lrtTarget,
		io.github.psd2live.targets.web.WebTarget,
		io.github.psd2live.targets.gltf.GltfTarget(geometry),
		io.github.psd2live.targets.unity.UnityTarget(geometry),
	) + RasterTargets(IrFrameRenderer) { FfmpegInstaller.resolveExecutablePath()?.toString() }.all)

	/** Built-in options for [target] from the document's export settings; explicit [settings] win. */
	fun options(target: ExportTarget, baseName: String, config: PipelineConfig, settings: Map<String, String> = emptyMap()): ExportOptions {
		val defaults = when (target.id) {
			Moc3Target.id, io.github.psd2live.targets.cubism.VTubeStudioTarget.id -> PSD2LivePipeline().moc3ExportOptions(baseName, config).settings
			io.github.psd2live.targets.runtime.P2lrtTarget.id, io.github.psd2live.targets.web.WebTarget.id -> mapOf(
				"hidden_parts" to config.exportHiddenParts.toString(),
				"hidden_meshes" to config.exportHiddenDrawables.toString(),
				"guide_parts" to config.exportGuideImageParts.toString(),
			)
			else -> emptyMap()
		}
		return ExportOptions(baseName, settings = defaults + settings)
	}

	/**
	 * Exports [preview] with [target] into [directory] and writes the loss report beside the files as
	 * `<baseName>.<target>.report.json`. Files are staged and moved in only after the export succeeds.
	 */
	fun export(
		preview: RigPreviewModel,
		target: ExportTarget,
		options: ExportOptions,
		directory: Path,
		allowMissingPlugins: Boolean = false,
	): ExportReport {
		val root = directory.toAbsolutePath().normalize()
		Files.createDirectories(root)
		val stage = Files.createTempDirectory(root, ".export-")
		try {
			val report = writeStaged(preview, target, options, stage, allowMissingPlugins = allowMissingPlugins)
			ExportPublication.commit(root, stage, report.files, reportName(options, target), report.toJson())
			return report
		} finally {
			stage.toFile().deleteRecursively()
		}
	}

	/** Writes [target]'s files into [stage] and returns the report. The caller publishes them. */
	fun writeStaged(
		preview: RigPreviewModel,
		target: ExportTarget,
		options: ExportOptions,
		stage: Path,
		allowMissingPlugins: Boolean = false,
		sceneAssets: io.github.psd2live.document.asset.AssetPool? = null,
		sceneState: io.github.psd2live.document.scene.SceneState? = null,
		atlasState: io.github.psd2live.document.atlas.AtlasState? = null,
	): ExportReport {
		// Objects sharing an ID cannot be told apart in any target; the alphabet only matters to Cubism's own formats.
		val exported = RigIdCheck.exported(preview)
		RigIdCheck.checked(target.id, exported)
		val advanced = target.id == "p2lrt" || target.id == "web"
		val hasGeneratedOverlays = preview.rig.seeThroughCopies.isNotEmpty() ||
			preview.rig.seeThroughWindows.isNotEmpty() ||
			preview.rig.puppet.surfaceSlices.isNotEmpty() ||
			(preview.config.rigEdits.modifierStack == null && (
				preview.config.rigEdits.swingEdits.isNotEmpty() ||
					preview.config.rigEdits.simEdits.isNotEmpty() ||
					preview.config.rigEdits.interiorEffects.isNotEmpty() ||
					preview.config.rigEdits.skeleton?.enabled == true ||
					preview.config.rigEdits.generatorOverrides.isNotEmpty()
				))
		val ir = if (sceneAssets != null && sceneState != null && sceneState.meshes.isNotEmpty() &&
			preview.rig.modifierOutput == null && !hasGeneratedOverlays
		) {
			val effAtlas = atlasState ?: preview.config.atlas
			val effConfig = preview.config.copy(atlas = effAtlas)
			val atlasOutput = PSD2LivePipeline().apply { deferRuntimeBundles = true }.atlasOutputFromPreview(
				preview = preview,
				assets = sceneAssets,
				scene = sceneState,
				atlas = effAtlas,
			)
			RigIrCompiler.compileScene(
				assets = sceneAssets,
				scene = sceneState,
				atlasOutput = atlasOutput,
				rigEdits = preview.config.rigEdits,
				config = effConfig,
				tileArt = target.id == "cmo3",
				simulations = advanced,
				analysis = preview.analysis,
			)
		} else {
			RigIrCompiler.compile(
				preview,
				tileArt = target.id == "cmo3",
				simulations = advanced,
				allowMissingPlugins = allowMissingPlugins,
			)
		}
		// The runtime's advanced mode adds virtual bones, simulations and colliders: only its targets carry them.
		if (advanced) RigIdCheck.checked(target.id, exported, ir.advanced)
		val root = stage.toAbsolutePath().normalize()
		val report = Compiler.export(target, ir, options) { path, bytes ->
			val file = root.resolve(path).normalize()
			require(file.startsWith(root)) { "Export path escapes the output: $path" }
			Files.createDirectories(file.parent)
			Files.write(file, bytes)
		}
		val pluginLosses = if (allowMissingPlugins) missingPluginLosses(preview) else emptyList()
		val modifierLosses = modifierDiagnosticAndBakeLosses(preview, advanced)
		val runtimeLosses = runtimeBoundaryLosses(ir, advanced)
		val driftLosses = uncheckpointedDriftLosses(preview)
		return report.copy(
			losses = report.losses +
				io.github.psd2live.core.interior.InteriorLifecycle.losses(preview.rig.puppet, preview.config.rigEdits) +
				pluginLosses +
				modifierLosses +
				runtimeLosses +
				driftLosses,
		)
	}

	fun modifierDiagnosticAndBakeLosses(
		preview: RigPreviewModel,
		advancedRuntimeTarget: Boolean,
	): List<io.github.psd2live.format.compile.LossEntry> {
		val stackJson = preview.config.rigEdits.modifierStack ?: return emptyList()
		val stack = io.github.psd2live.core.modifier.RigModifierStack.fromJson(stackJson)
		val entriesById = preview.rig.modifierReport?.get("entries")
			?.let { it as? kotlinx.serialization.json.JsonArray }
			?.mapNotNull { el ->
				val obj = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
				val id = (obj["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
				id to obj
			}
			?.toMap()
			.orEmpty()
		val losses = ArrayList<io.github.psd2live.format.compile.LossEntry>()
		for (instance in stack.instances) {
			if (!instance.enabled) continue
			val reportObj = entriesById[instance.id]
			val status = (reportObj?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content
			when (status) {
				"failed" -> {
					losses += io.github.psd2live.format.compile.LossEntry(
						objectId = instance.id,
						feature = io.github.psd2live.format.compile.Feature.STRUCTURE,
						handling = io.github.psd2live.format.compile.Handling.DROPPED,
						note = "Modifier ${instance.type}@${instance.version} failed evaluation and its output was omitted",
					)
					continue
				}
				"missing_dependency" -> {
					losses += io.github.psd2live.format.compile.LossEntry(
						objectId = instance.id,
						feature = io.github.psd2live.format.compile.Feature.PARAMETERS,
						handling = io.github.psd2live.format.compile.Handling.DROPPED,
						note = "Modifier ${instance.type}@${instance.version} has unsatisfied upstream dependencies and did not evaluate",
					)
					continue
				}
			}
			if (!advancedRuntimeTarget && instance.type == "simulation") {
				val simEdit = runCatching {
					io.github.psd2live.algorithms.simulation.RigSimEdit.fromJson(instance.config)
				}.getOrNull()
				val simEnabled = simEdit?.enabled
					?: (instance.config["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull()
					?: true
				val rawBake = instance.config["bake"]
				val hasBake = if (simEdit != null) {
					simEdit.bake != null
				} else {
					rawBake != null && rawBake !is kotlinx.serialization.json.JsonNull
				}
				if (simEnabled && !hasBake) {
					losses += io.github.psd2live.format.compile.LossEntry(
						objectId = instance.id,
						feature = io.github.psd2live.format.compile.Feature.PHYSICS,
						handling = io.github.psd2live.format.compile.Handling.DROPPED,
						note = "Simulation modifier ${instance.id} has no baked modal response; target cannot run live FEM simulation",
					)
				}
			}
		}
		return losses
	}

	const val RUNTIME_SIM_BITMASK_LIMIT: Int = 64

	fun runtimeBoundaryLosses(
		compiledIr: io.github.psd2live.format.model.RigIR,
		advancedRuntimeTarget: Boolean,
	): List<io.github.psd2live.format.compile.LossEntry> {
		val losses = ArrayList<io.github.psd2live.format.compile.LossEntry>()
		if (advancedRuntimeTarget) {
			val sims = compiledIr.advanced.simulations
			if (sims.size > RUNTIME_SIM_BITMASK_LIMIT) {
				for (overflow in sims.drop(RUNTIME_SIM_BITMASK_LIMIT)) {
					losses += io.github.psd2live.format.compile.LossEntry(
						objectId = overflow.id,
						feature = io.github.psd2live.format.compile.Feature.PHYSICS,
						handling = io.github.psd2live.format.compile.Handling.DROPPED,
						note = "Simulation group ${overflow.id} exceeds the $RUNTIME_SIM_BITMASK_LIMIT-group runtime simulation bitmask ceiling",
					)
				}
			}
		} else {
			for (vbone in compiledIr.advanced.virtualBones) {
				losses += io.github.psd2live.format.compile.LossEntry(
					objectId = vbone.id,
					feature = io.github.psd2live.format.compile.Feature.BONES,
					handling = io.github.psd2live.format.compile.Handling.DROPPED,
					note = "Runtime virtual bone ${vbone.id} is not carried by non-runtime export target",
				)
			}
		}
		return losses
	}

	private fun uncheckpointedDriftLosses(preview: RigPreviewModel): List<io.github.psd2live.format.compile.LossEntry> =
		preview.rig.supersededEntryNotes.filter { it.dataLost }.map { note ->
			io.github.psd2live.format.compile.LossEntry(
				objectId = note.targets.firstOrNull() ?: "journal:${note.index}",
				feature = io.github.psd2live.format.compile.Feature.STRUCTURE,
				handling = io.github.psd2live.format.compile.Handling.DROPPED,
				note = note.describe(),
			)
		}

	private fun missingPluginLosses(preview: RigPreviewModel): List<io.github.psd2live.format.compile.LossEntry> {
		val stackJson = preview.config.rigEdits.modifierStack ?: return emptyList()
		val stack = io.github.psd2live.core.modifier.RigModifierStack.fromJson(stackJson)
		val missing = io.github.psd2live.core.modifier.ModifierPluginCatalog.missingInstances(stack)
		if (missing.isEmpty()) return emptyList()
		val statusById = preview.rig.modifierReport?.get("entries")
			?.let { it as? kotlinx.serialization.json.JsonArray }
			?.mapNotNull { el ->
				val obj = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
				val id = (obj["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
				val status = (obj["status"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
				id to status
			}
			?.toMap()
			.orEmpty()
		return missing.map { instance ->
			val preservedBaked = statusById[instance.id] == "active"
			io.github.psd2live.format.compile.LossEntry(
				objectId = instance.id,
				feature = io.github.psd2live.format.compile.Feature.STRUCTURE,
				handling = if (preservedBaked) io.github.psd2live.format.compile.Handling.BAKED else io.github.psd2live.format.compile.Handling.DROPPED,
				note = if (preservedBaked) {
					"Missing algorithm plugin ${instance.type}@${instance.version}; exported using preserved baked modifier result (read-only re-export)"
				} else {
					"Missing algorithm plugin ${instance.type}@${instance.version}; exported without re-evaluating modifier"
				},
			)
		}
	}

	fun reportName(options: ExportOptions, target: ExportTarget) = "${options.baseName}.${target.id}.report.json"

}
