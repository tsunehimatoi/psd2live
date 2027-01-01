/**
 * Architectural anti-regression guard for the Immediate-Mode SSOT refactor:
 * enforces retired path/symbol bans, line budgets, LF line endings, and wildcard-free packages.
 */
package io.github.psd2live.application

import io.github.psd2live.testing.SourceScanCache
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SingleStateArchitectureContractTest {
	companion object {
		private val wildcardImport = Regex("""(?m)^\s*import\s+.+\.\*\s*$""")

		private val activePackages = setOf(
			"document",
			"rig",
			"codec",
			"core",
			"project",
			"render",
			"history",
			"util",
			"help",
			"application",
			"agent",
			"ui",
		)

		private val activeKotlinFiles: List<Path> by lazy {
			SourceScanCache.productKotlinFiles.filter { file ->
				val rel = rel(file)
				val pkg = rel.substringBefore('/')
				pkg in activePackages || !rel.contains('/')
			}
		}

		private val strippedByFile: Map<Path, String>
			get() = SourceScanCache.strippedByProductFile

		private val strippedByRel: Map<String, String> by lazy {
			SourceScanCache.productKotlinFiles.associate { file ->
				rel(file) to SourceScanCache.strippedByProductFile.getValue(file)
			}
		}

		/** Paths under `src/main/kotlin/io/github/psd2live/` permanently retired by the SSOT/IM refactor. */
		private val retiredPaths = listOf(
			// Retired parallel & legacy atlas packers
			"codec/atlas",
			"core/RectPack.kt",
			"core/AtlasLayout.kt",
			"core/AtlasArrange.kt",
			"core/atlas/LegacyAlphaFootprints.kt",
			"core/atlas/LegacyLayoutPacker.kt",
			// Retired legacy replay directory & all 18+ journal/checkpoint/baseline/seed/primitive files
			"core/legacy",
			"core/ArtPrimitiveJournal.kt",
			"core/ArtPrimitiveV2.kt",
			"core/CanvasGeometryJournal.kt",
			"core/DeformInfluenceJournal.kt",
			"core/DeformPathJournal.kt",
			"core/GeneratedGeometryCache.kt",
			"core/GeneratedRigJournalCodec.kt",
			"core/JournalRecording.kt",
			"core/LayerDeletionJournal.kt",
			"core/MaterializedMeshRebuild.kt",
			"core/MeshGenerationBaseline.kt",
			"core/MeshRebuildEdits.kt",
			"core/RasterMeshCreation.kt",
			"core/RasterMeshJournal.kt",
			"core/RasterPaintCommit.kt",
			"core/RigAuthoringJournal.kt",
			"core/RigBezierJournal.kt",
			"core/RigCheckpoint.kt",
			"core/RigCommandDelta.kt",
			"core/RigCrossProjectTransfer.kt",
			"core/RigGenerationBaseline.kt",
			"core/RigGenerationChange.kt",
			"core/RigGenerationSource.kt",
			"core/RigLayerDeletion.kt",
			"core/RigMeshSeed.kt",
			"core/RigObjectPaste.kt",
			"core/RigRegenerationCheckpoint.kt",
			"core/SourcePartitionJournal.kt",
			"core/VertexGroupJournal.kt",
			// Retired dual-source document/project atlas & legacy archive files
			"document/AtlasArrangement.kt",
			"document/AtlasBudget.kt",
			"document/TextureOverride.kt",
			"project/AtlasArrangement.kt",
			"project/TextureOverride.kt",
			"project/WorkspaceAssetCatalog.kt",
			"project/LegacyAssetSnapshotConverter.kt",
			"project/ProjectFormatV2.kt",
			"project/LegacyProjectMigrator.kt",
			"project/ArchiveMirror.kt",
			// Retired black-box reconcilers, overflow splitters, draft queues, and paint/skeleton session walls
			"application/WorkspaceMaterialLinks.kt",
			"application/WorkspacePaintOverflow.kt",
			"application/WorkspacePaintSessions.kt",
			"application/WorkspacePaintSessionOperations.kt",
			"application/WorkspaceDraftQueue.kt",
			"application/WorkspaceDraftRebase.kt",
			"application/WorkspaceCanvasInputDraft.kt",
			"application/WorkspaceSettingsDraft.kt",
			"application/WorkspaceSkeletonDraftSessions.kt",
			"application/WorkspaceSkeletonDraftOperations.kt",
			"application/WorkspaceAssets.kt",
			"application/WorkspaceArtPrimitives.kt",
		)

		/** Single-identifier banned symbols (matched in one O(N) token pass via HashSet lookup). */
		private val bannedActiveIdentifiers: Map<String, String> = mapOf(
			"deletedLayerIds" to "soft-delete ghost field deletedLayerIds",
			"generationSource" to "dual-source field generationSource",
			"meshSource" to "dual-source field meshSource",
			"copiedDrawableIds" to "legacy copy-id map copiedDrawableIds",
			"modifier_rasters" to "black-box checkpoint modifier_rasters",
			"TexturePin" to "retired TexturePin type",
			"WorkspacePngAssetStore" to "black-box WorkspacePngAssetStore",
			"WorkspaceAssetCatalog" to "retired WorkspaceAssetCatalog",
			"LayerDeletionJournal" to "retired LayerDeletionJournal",
			"mesh_baseline" to "hidden mesh_baseline fingerprint",
			"authoringJournal" to "legacy authoringJournal replay field",
			"RigCheckpoint" to "legacy RigCheckpoint class",
			"WorkspaceMaterialStaging" to "secondary WorkspaceMaterialStaging buffer",
			"importedCmo3" to "black-box Base64 importedCmo3 field",
			"layerMaterials" to "retired external layerMaterials map",
			"adoptLayerMaterials" to "retired adoptLayerMaterials sync helper",
			"RectPack" to "retired legacy RectPack duplicate packer",
			"WorkspaceMaterialLinks" to "retired post-hoc WorkspaceMaterialLinks reconciler",
			"WorkspacePaintOverflow" to "retired silent WorkspacePaintOverflow splitter",
			"MaterialLibrary" to "retired duplicate MaterialLibrary store",
			"MaterialItem" to "retired MaterialItem type",
			"MaterialFolder" to "retired MaterialFolder type",
			"MaterialKind" to "retired MaterialKind enum",
			"applyMigrationPath" to "legacy applyMigrationPath leaked into active packages",
			"migrationOperationSpec" to "retired migrationOperationSpec dual-track hook",
			"LayoutReference" to "retired dual-source LayoutReference type",
		)

		/** Dotted/prefixed banned symbols (literal substring pre-checked before regex). */
		private val bannedActiveLiteralPatterns: List<Triple<String, String, Regex>> = listOf(
			Triple("split-texture:", "hidden split-texture prefix", Regex("""split-texture:""")),
			Triple("io.github.psd2live.core.legacy", "retired io.github.psd2live.core.legacy package", Regex("""\bio\.github\.psd2live\.core\.legacy\b""")),
			Triple("io.github.psd2live.migration.legacy", "isolated io.github.psd2live.migration.legacy internals", Regex("""\bio\.github\.psd2live\.migration\.legacy\b""")),
			Triple("io.github.psd2live.codec.atlas", "parallel codec.atlas packer", Regex("""\bio\.github\.psd2live\.codec\.atlas\b""")),
			Triple("layout.references", "retired dual-source layout.references accessor", Regex("""\blayout\.references\b""")),
		)

		private val nonProjectActivePackages = setOf("core", "render", "application", "agent", "ui")
		private val bannedNonProjectIdentifiers: Map<String, String> = mapOf(
			"COMPATIBILITY_ONLY" to "COMPATIBILITY_ONLY backdoor outside project/",
			"MIGRATE_TO_V3" to "MIGRATE_TO_V3 unused policy outside project/",
		)

		private val minBannedIdentLen = (bannedActiveIdentifiers.keys + bannedNonProjectIdentifiers.keys).minOf { it.length }
		private val maxBannedIdentLen = (bannedActiveIdentifiers.keys + bannedNonProjectIdentifiers.keys).maxOf { it.length }

		private fun isWordChar(c: Char): Boolean =
			(c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'

		private val refactoredSubpackages = listOf(
			"document/asset",
			"document/scene",
			"document/atlas",
			"core/atlas",
			"core/paint",
			"core/scene",
			"application/asset",
			"application/clipboard",
			"application/scene",
			"application/atlas",
			"migration",
		)

		private fun rel(path: Path): String = SourceScanCache.productRelativePath(path)
	}

	@Test
	fun retiredFilesAndDirectoriesDoNotReturn() {
		val present = retiredPaths.filter { SourceScanCache.resolveProductPath(it) != null }
		assertEquals(
			emptyList(),
			present,
			"Retired dual-state / parallel legacy paths must stay deleted; keep legacy format conversion strictly inside migration/legacy/",
		)
	}

	@Test
	fun activePackagesNeverReferenceRetiredOrLegacyConverterSymbols() {
		val offenders = ArrayList<String>()
		val seenInFile = HashSet<String>(8)
		for (file in activeKotlinFiles) {
			val rawText = strippedByFile.getValue(file)
			val relative = rel(file)
			val pkg = relative.substringBefore('/')
			val checkNonProject = pkg in nonProjectActivePackages
			val text = if (relative == "project/ProjectVersionGovernance.kt") {
				// Manifest schema governance must recognize the retired v3 schema key literal to route old
				// archives to explicit conversion rather than reporting a false "Please upgrade PSD2Live" error.
				rawText.replace("\"rig.importedCmo3\"", "")
			} else {
				rawText
			}

			seenInFile.clear()
			val len = text.length
			var i = 0
			while (i < len) {
				if (!isWordChar(text[i])) {
					i++
					continue
				}
				val start = i
				i++
				while (i < len && isWordChar(text[i])) i++
				val tokLen = i - start
				if (tokLen in minBannedIdentLen..maxBannedIdentLen) {
					val token = text.substring(start, i)
					bannedActiveIdentifiers[token]?.let { label ->
						if (seenInFile.add(label)) offenders += "$relative -> $label"
					}
					if (checkNonProject) {
						bannedNonProjectIdentifiers[token]?.let { label ->
							if (seenInFile.add(label)) offenders += "$relative -> $label"
						}
					}
				}
			}

			for ((literal, label, pattern) in bannedActiveLiteralPatterns) {
				if (text.contains(literal) && pattern.containsMatchIn(text)) {
					offenders += "$relative -> $label"
				}
			}
		}
		assertEquals(
			emptyList(),
			offenders,
			"Active packages must preserve Immediate-Mode Single Source of Truth without referencing retired or migration.legacy symbols",
		)
	}

	@Test
	fun textureWorkspaceIsLockFreeImmediateMode() {
		val offenders = ArrayList<String>()
		val bannedTexturePatterns = listOf(
			"blocking SessionTopBar in texture view" to Regex("""\bSessionTopBar\b"""),
			"secondary sessionUndo stack" to Regex("""\bsessionUndo\b"""),
			"secondary sessionRedo stack" to Regex("""\bsessionRedo\b"""),
			"deferred applyTextureSession commit wall" to Regex("""\bapplyTextureSession\b"""),
		)
		val textureTargets = SourceScanCache.productKotlinFiles.filter { file ->
			val r = rel(file)
			r.startsWith("ui/views/texture/") ||
				r == "ui/state/workspace/TextureWorkspaceState.kt" ||
				r == "ui/state/controllers/AtlasWorkspaceController.kt"
		}
		for (file in textureTargets) {
			val text = strippedByFile.getValue(file)
			val relative = rel(file)
			for ((label, pattern) in bannedTexturePatterns) {
				if (pattern.containsMatchIn(text)) offenders += "$relative -> $label"
			}
		}
		assertEquals(
			emptyList(),
			offenders,
			"Texture workspace must stay lock-free Immediate-Mode with no secondary session commit barrier",
		)
	}

	@Test
	fun refactoredGodFilesAndEnginePackagesStayWithinStrictLineBudgets() {
		val exceeded = ArrayList<String>()

		fun checkLimit(relativePath: String, limitExclusive: Int) {
			val path = requireNotNull(SourceScanCache.resolveProductPath(relativePath)) { "Missing $relativePath" }
			val lines = Files.readAllLines(path).size
			if (lines >= limitExclusive) exceeded += "$relativePath has $lines lines (limit < $limitExclusive)"
		}

		checkLimit("ui/state/viewmodel/PSD2LiveViewModel.kt", 1800)
		checkLimit("application/host/WorkspaceHost.kt", 1500)
		checkLimit("ui/CanvasEditor.kt", 1800)
		checkLimit("ui/views/canvas/CanvasViewportComposable.kt", 1800)

		val splitViewModelFiles = SourceScanCache.productKotlinFiles.filter { file ->
			val r = rel(file)
			r.startsWith("ui/state/viewmodel/ViewModel") || r == "ui/state/viewmodel/PreviewPoseMath.kt"
		}
		assertTrue(splitViewModelFiles.size >= 13, "ui/state/viewmodel/ViewModel*.kt must stay split into cohesive domain modules")
		for (file in splitViewModelFiles) {
			val lines = Files.readAllLines(file).size
			if (lines >= 900) exceeded += "${rel(file)} has $lines lines (limit < 900)"
		}

		val splitCanvasAndParameterFiles = SourceScanCache.productKotlinFiles.filter { file ->
			val r = rel(file)
			(r.startsWith("ui/Canvas") && r != "ui/CanvasEditor.kt" && !r.substringAfter("ui/").contains('/')) ||
				r == "ui/views/canvas/CanvasEditorOverlay.kt" ||
				r.startsWith("ui/views/canvas/CanvasOverlay") ||
				r == "ui/views/canvas/CanvasHierarchyModeBar.kt" ||
				r == "ui/views/canvas/PlacementSettingsPanel.kt" ||
				(r.startsWith("ui/views/canvas/CanvasViewport") && r != "ui/views/canvas/CanvasViewportComposable.kt") ||
				r.startsWith("ui/views/parameters/Parameter")
		}
		assertTrue(splitCanvasAndParameterFiles.size >= 38, "Refactored canvas and parameter views must stay split into cohesive modules")
		for (file in splitCanvasAndParameterFiles) {
			val lines = Files.readAllLines(file).size
			if (lines >= 900) exceeded += "${rel(file)} has $lines lines (limit < 900)"
		}

		val splitRigBuilderFiles = listOf(
			"core/rig/RigBuilder.kt",
			"core/rig/RigBuiltModels.kt",
			"core/rig/RigContext.kt",
			"core/rig/RigDeformerBuilder.kt",
			"core/rig/RigMeshAndKeyformBuilder.kt",
			"core/rig/RigMouthAndMaskBuilder.kt",
			"core/rig/RigBlendShapeBuilder.kt",
			"core/rig/RigChannelAndGridUtils.kt",
		)
		for (relPath in splitRigBuilderFiles) checkLimit(relPath, 900)

		val splitDesktopUiFiles = SourceScanCache.productKotlinFiles.filter { file ->
			val r = rel(file)
			r.startsWith("ui/views/hierarchy/HierarchyTreeSkia") ||
				r.startsWith("ui/components/Compact") ||
				r.startsWith("ui/components/TextureEnhance") ||
				r.startsWith("ui/components/AppTitleBar") ||
				r == "ui/views/animation/AnimationEditorView.kt" ||
				r == "ui/views/animation/AnimationTrackListPane.kt" ||
				r.startsWith("ui/views/animation/AnimationTimeline") ||
				r == "ui/views/workspace/WorkspaceView.kt" ||
				r.startsWith("ui/views/workspace/WorkspaceHierarchy") ||
				r.startsWith("ui/views/workspace/Start") ||
				r.startsWith("ui/views/workspace/PSD2LiveApp") ||
				r.startsWith("ui/views/parameters/SkiaParameter") ||
				r == "ui/views/modifier/ModifierStackPanel.kt" ||
				r == "ui/views/modifier/ModifierDetailInspector.kt" ||
				r == "ui/views/modifier/ModifierApplyDialogs.kt" ||
				r.startsWith("ui/views/inspector/Inspector")
		}
		assertTrue(splitDesktopUiFiles.size >= 53, "Decomposed Desktop UI views and widgets must stay split into cohesive modules")
		for (file in splitDesktopUiFiles) {
			val lines = Files.readAllLines(file).size
			if (lines >= 900) exceeded += "${rel(file)} has $lines lines (limit < 900)"
		}

		val splitCoreEngineFiles = SourceScanCache.productKotlinFiles.filter { file ->
			val r = rel(file)
			r.startsWith("core/mesh/Streamline") ||
				r.startsWith("core/mesh/PslgStructure") ||
				r == "core/mesh/PslgMask.kt" ||
				r == "core/mesh/PslgContour.kt" ||
				r.startsWith("core/modifier/RigSourceModifier") ||
				r == "core/skeleton/SkeletonRig.kt" ||
				r == "core/skeleton/SkeletonBakeCache.kt" ||
				r == "core/skeleton/SkeletonBodyAndLegIk.kt" ||
				r == "core/skeleton/SkeletonNativeExport.kt" ||
				r.startsWith("project/ProjectFormatV3") ||
				r == "migration/legacy/LegacyProjectConverter.kt" ||
				r == "migration/legacy/LegacySnapshotConverter.kt" ||
				r == "migration/legacy/LegacyCmo3Converter.kt" ||
				r == "migration/legacy/LegacySnapshotDecoder.kt" ||
				r == "migration/legacy/LegacyRigOverlayReplay.kt" ||
				r.startsWith("core/scene/SceneStateMapper")
		}
		assertTrue(splitCoreEngineFiles.size >= 35, "Decomposed Phase C core, project, and migration engines must stay split into cohesive modules")
		for (file in splitCoreEngineFiles) {
			val lines = Files.readAllLines(file).size
			if (lines >= 900) exceeded += "${rel(file)} has $lines lines (limit < 900)"
		}

		val splitSubmoduleEngineFiles = listOf(
			"modules/format/eval/src/main/kotlin/io/github/psd2live/format/eval" to { name: String ->
				name.startsWith("P2l") || name.startsWith("IrDeform")
			},
			"modules/targets/cubism/src/main/kotlin/io/github/psd2live/targets/cubism/compat" to { name: String ->
				name.startsWith("Cubism")
			},
			"modules/algorithms/binding/src/main/kotlin/io/github/psd2live/algorithms/binding/mouth" to { name: String ->
				name.startsWith("MouthRig")
			},
		).flatMap { (dirRel, matcher) ->
			val dir = SourceScanCache.repoRoot.resolve(dirRel)
			Files.list(dir).use { stream ->
				stream.filter { Files.isRegularFile(it) && it.extension == "kt" && matcher(it.fileName.toString()) }
					.sorted()
					.toList()
			}
		}
		assertTrue(splitSubmoduleEngineFiles.size >= 20, "Decomposed Phase C format-eval, cubism, and binding engines must stay split into cohesive modules")
		for (file in splitSubmoduleEngineFiles) {
			val lines = Files.readAllLines(file).size
			if (lines >= 900) {
				val repoRel = SourceScanCache.repoRoot.relativize(file).toString().replace('\\', '/')
				exceeded += "$repoRel has $lines lines (limit < 900)"
			}
		}

		val splitPhaseEFiles = SourceScanCache.productKotlinFiles.filter { file ->
			val r = rel(file)
			r.startsWith("ui/views/psdguide/PsdGuideBinding") ||
				r.startsWith("ui/views/psdguide/PsdGuideMesh") ||
				r.startsWith("ui/views/workspace/DockWorkspace") ||
				r.startsWith("ui/views/hierarchy/HistoryTree") ||
				r.startsWith("ui/components/DrawOrderRuler") ||
				r.startsWith("project/WorkspaceStore") ||
				r.startsWith("application/atlas/WorkspaceTextureEdits") ||
				r.startsWith("core/modifier/source/RigStaticSource")
		}
		assertTrue(splitPhaseEFiles.size >= 26, "Decomposed Phase E UI, store, atlas, and static source modules must stay split into cohesive modules")
		for (file in splitPhaseEFiles) {
			val lines = Files.readAllLines(file).size
			if (lines >= 900) exceeded += "${rel(file)} has $lines lines (limit < 900)"
		}

		for (dirRel in listOf("ui/views/texture", "core/atlas")) {
			val prefix = "$dirRel/"
			val files = SourceScanCache.productKotlinFiles.filter { rel(it).startsWith(prefix) }
			assertTrue(files.isNotEmpty(), "$dirRel must contain split Kotlin modules")
			for (file in files) {
				val lines = Files.readAllLines(file).size
				if (lines >= 900) exceeded += "${rel(file)} has $lines lines (limit < 900)"
			}
		}
		assertEquals(emptyList(), exceeded, "Refactored modules must remain split within their strict DoD Gate 1/6 line budgets")
	}

	@Test
	fun allMainKotlinFilesStayBelowGlobalLineCeiling() {
		val globalCeilingExclusive = 1800
		val exceeded = ArrayList<String>()
		val roots = listOf(
			SourceScanCache.repoRoot.resolve("src/main"),
			SourceScanCache.repoRoot.resolve("modules"),
		).filter { Files.isDirectory(it) }
		var scannedCount = 0
		for (root in roots) {
			val isModulesRoot = root.fileName.toString() == "modules"
			Files.walk(root).use { stream ->
				stream.filter { Files.isRegularFile(it) && it.extension == "kt" }
					.sorted()
					.forEach { file ->
						val repoRel = SourceScanCache.repoRoot.relativize(file).toString().replace('\\', '/')
						if (repoRel.contains("/build/") || repoRel.contains("/.gradle/") || repoRel.contains("/target/")) {
							return@forEach
						}
						if (isModulesRoot && !repoRel.contains("/src/main/")) return@forEach
						scannedCount++
						val lines = Files.readAllLines(file).size
						if (lines >= globalCeilingExclusive) {
							exceeded += "$repoRel has $lines lines (global ceiling < $globalCeilingExclusive)"
						}
					}
			}
		}
		assertTrue(scannedCount >= 1000, "Expected to scan all main Kotlin files across root and modules (found $scannedCount)")
		assertEquals(
			emptyList(),
			exceeded,
			"No main Kotlin source file in src/main or modules/**/src/main may reach or exceed $globalCeilingExclusive lines",
		)
	}

	@Test
	fun primaryProductionApisAreWiredIntoLiveCallSitesAndWorkspaceDocumentDeclaresSsotFields() {
		val textByRel = strippedByRel

		// 1. WorkspaceDocument must explicitly declare authoritative `val scene: SceneState` and `val atlas: AtlasState`.
		val docText = requireNotNull(textByRel["project/WorkspaceDocument.kt"]) { "WorkspaceDocument.kt missing" }
		assertTrue(
			Regex("""\bval\s+scene\s*:\s*SceneState\b""").containsMatchIn(docText),
			"WorkspaceDocument must declare `val scene: SceneState`",
		)
		assertTrue(
			Regex("""\bval\s+atlas\s*:\s*AtlasState\b""").containsMatchIn(docText),
			"WorkspaceDocument must declare `val atlas: AtlasState`",
		)

		// 2. Every refactored primary engine API must have real live production call sites outside its own definition file.
		val requiredPrimaryCalls: List<Triple<String, String, Pair<String, Regex>>> = listOf(
			Triple("AtlasEngine.solveAndBake(", "core/atlas/AtlasEngine.kt", "AtlasEngine.solveAndBake" to Regex("""\bAtlasEngine\.solveAndBake\s*\(""")),
			Triple("AtlasEngine.solve(", "core/atlas/AtlasEngine.kt", "AtlasEngine.solve" to Regex("""\bAtlasEngine\.solve\s*\(""")),
			Triple("AssetPaintEngine.paintAsset(", "core/paint/AssetPaintEngine.kt", "AssetPaintEngine.paintAsset" to Regex("""\bAssetPaintEngine\.paintAsset\s*\(""")),
			Triple("AssetPaintEngine.replaceAssetPixels(", "core/paint/AssetPaintEngine.kt", "AssetPaintEngine.replaceAssetPixels" to Regex("""\bAssetPaintEngine\.replaceAssetPixels\s*\(""")),
			Triple("SceneDeleteMutation.delete(", "application/scene/SceneDeleteMutation.kt", "SceneDeleteMutation.delete" to Regex("""\bSceneDeleteMutation\.delete\s*\(""")),
			Triple("SceneMutations.edit*", "core/scene/SceneMutations.kt", "SceneMutations.edit" to Regex("""\bSceneMutations\.edit\w*\s*\(""")),
			Triple("SceneMutations.rebuildMeshFromAsset(", "core/scene/SceneMutations.kt", "SceneMutations.rebuildMeshFromAsset" to Regex("""\bSceneMutations\.rebuildMeshFromAsset\s*\(""")),
			Triple("LegacyProjectConverter.convertArchive(", "migration/legacy/LegacyProjectConverter.kt", "LegacyProjectConverter.convertArchive" to Regex("""\bLegacyProjectConverter\.convertArchive\s*\(""")),
			Triple("LegacyProjectConverter.inspect(", "migration/legacy/LegacyProjectConverter.kt", "LegacyProjectConverter.inspect" to Regex("""\bLegacyProjectConverter\.inspect\s*\(""")),
		)
		val missingCalls = requiredPrimaryCalls.mapNotNull { (label, selfRel, matcher) ->
			val (hint, pattern) = matcher
			val hasCaller = textByRel.entries.any { (otherRel, body) ->
				otherRel != selfRel && body.contains(hint) && pattern.containsMatchIn(body)
			}
			if (!hasCaller) label else null
		}
		assertEquals(
			emptyList(),
			missingCalls,
			"Primary SSOT/IM production APIs must be actively invoked in live production code",
		)

		// 3. UnifiedClipboardEngine must have live production callers invoking .copy(, .cut(, AND .paste(.
		val clipboardCallers = textByRel.entries.filter { (otherRel, body) ->
			otherRel != "application/clipboard/UnifiedClipboardEngine.kt" &&
				body.contains("UnifiedClipboardEngine") &&
				Regex("""\bUnifiedClipboardEngine\b""").containsMatchIn(body)
		}
		assertTrue(clipboardCallers.isNotEmpty(), "UnifiedClipboardEngine must have live production callers")
		val combinedClipboardCallers = clipboardCallers.joinToString("\n") { it.value }
		val missingClipboardOps = listOf(
			".copy(" to Regex("""\.copy\s*\("""),
			".cut(" to Regex("""\.cut\s*\("""),
			".paste(" to Regex("""\.paste\s*\("""),
		).filterNot { (_, regex) -> regex.containsMatchIn(combinedClipboardCallers) }.map { "UnifiedClipboardEngine${it.first}" }
		assertEquals(
			emptyList(),
			missingClipboardOps,
			"Live production clipboard callers must wire UnifiedClipboardEngine copy, cut, and paste",
		)
	}

	@Test
	fun allKotlinSourceAndTestFilesUseLfLineEndings() {
		val crlfFiles = ArrayList<String>()
		for (root in SourceScanCache.mainRoots + SourceScanCache.testRoots) {
			if (!Files.exists(root)) continue
			Files.walk(root).use { stream ->
				stream.filter { Files.isRegularFile(it) && it.extension == "kt" }
					.sorted()
					.forEach { file ->
						if (SourceScanCache.hasCarriageReturn(file)) {
							crlfFiles += SourceScanCache.repoRoot.relativize(file).toString().replace('\\', '/')
						}
					}
			}
		}
		assertEquals(emptyList(), crlfFiles, "All Kotlin files must use LF line endings (0 CRLF)")
	}

	@Test
	fun refactoredPackagesHaveZeroWildcardImports() {
		val offenders = ArrayList<String>()
		val prefixes = refactoredSubpackages.map { "$it/" }
		for (file in SourceScanCache.productKotlinFiles) {
			val r = rel(file)
			if (prefixes.none { r.startsWith(it) }) continue
			val stripped = strippedByFile.getValue(file)
			if (!stripped.contains(".*")) continue
			for (match in wildcardImport.findAll(stripped)) {
				offenders += "$r: ${match.value.trim()}"
			}
		}
		assertEquals(emptyList(), offenders, "Refactored SSOT/IM packages must not contain wildcard imports")
	}
}
