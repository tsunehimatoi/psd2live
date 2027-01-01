package io.github.psd2live.application

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * DoD Gate 1 architectural anti-regression guard for the Immediate-Mode Single Source of Truth refactor.
 *
 * Enforces that ALL retired parallel implementations, legacy replay/journal/checkpoint classes,
 * hidden black-box state pools, dual-source fields, and explicit legacy conversion internals
 * (`migration.legacy.*`) never leak back into active product packages, and that refactored modules
 * remain wired via primary production APIs within strict line, hygiene, and wildcard budgets.
 */
class SingleStateArchitectureContractTest {
	companion object {
		private val sourceRoot = Path.of("src/main/kotlin/io/github/psd2live")
		private val allKotlinRoots = listOf(Path.of("src/main/kotlin"), Path.of("src/test/kotlin"))
		private val blockComment = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
		private val lineComment = Regex("//[^\\r\\n]*")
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
			Files.walk(sourceRoot).use { stream ->
				stream.filter { Files.isRegularFile(it) && it.extension == "kt" }
					.filter { file ->
						val rel = rel(file)
						val pkg = rel.substringBefore('/')
						pkg in activePackages || !rel.contains('/')
					}
					.sorted()
					.toList()
			}
		}

		private val strippedByFile: Map<Path, String> by lazy {
			activeKotlinFiles.associateWith { path ->
				path.readText().replace(blockComment, "").replace(lineComment, "")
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

		/** All 19 Gate 1 forbidden symbols + retired dual-source symbols banned from active mainline (`src/main` excluding `migration/`). */
		private val bannedActivePatterns: List<Pair<String, Regex>> = listOf(
			// 19 mandatory Gate 1 forbidden symbols
			"soft-delete ghost field deletedLayerIds" to Regex("""\bdeletedLayerIds\b"""),
			"dual-source field generationSource" to Regex("""\bgenerationSource\b"""),
			"dual-source field meshSource" to Regex("""\bmeshSource\b"""),
			"legacy copy-id map copiedDrawableIds" to Regex("""\bcopiedDrawableIds\b"""),
			"hidden split-texture prefix" to Regex("""split-texture:"""),
			"black-box checkpoint modifier_rasters" to Regex("""\bmodifier_rasters\b"""),
			"retired TexturePin type" to Regex("""\bTexturePin\b"""),
			"black-box WorkspacePngAssetStore" to Regex("""\bWorkspacePngAssetStore\b"""),
			"retired WorkspaceAssetCatalog" to Regex("""\bWorkspaceAssetCatalog\b"""),
			"retired LayerDeletionJournal" to Regex("""\bLayerDeletionJournal\b"""),
			"hidden mesh_baseline fingerprint" to Regex("""\bmesh_baseline\b"""),
			"legacy authoringJournal replay field" to Regex("""\bauthoringJournal\b"""),
			"legacy RigCheckpoint class" to Regex("""\bRigCheckpoint\b"""),
			"secondary WorkspaceMaterialStaging buffer" to Regex("""\bWorkspaceMaterialStaging\b"""),
			"black-box Base64 importedCmo3 field" to Regex("""\bimportedCmo3\b"""),
			"retired external layerMaterials map" to Regex("""\blayerMaterials\b"""),
			"retired adoptLayerMaterials sync helper" to Regex("""\badoptLayerMaterials\b"""),
			"retired io.github.psd2live.core.legacy package" to Regex("""\bio\.github\.psd2live\.core\.legacy\b"""),
			"isolated io.github.psd2live.migration.legacy internals" to Regex("""\bio\.github\.psd2live\.migration\.legacy\b"""),
			// Additional retired dual-state/parallel types
			"parallel codec.atlas packer" to Regex("""\bio\.github\.psd2live\.codec\.atlas\b"""),
			"retired legacy RectPack duplicate packer" to Regex("""\bRectPack\b"""),
			"retired post-hoc WorkspaceMaterialLinks reconciler" to Regex("""\bWorkspaceMaterialLinks\b"""),
			"retired silent WorkspacePaintOverflow splitter" to Regex("""\bWorkspacePaintOverflow\b"""),
			"retired duplicate MaterialLibrary store" to Regex("""\bMaterialLibrary\b"""),
			"retired MaterialItem type" to Regex("""\bMaterialItem\b"""),
			"retired MaterialFolder type" to Regex("""\bMaterialFolder\b"""),
			"retired MaterialKind enum" to Regex("""\bMaterialKind\b"""),
			"legacy applyMigrationPath leaked into active packages" to Regex("""\bapplyMigrationPath\b"""),
			"retired migrationOperationSpec dual-track hook" to Regex("""\bmigrationOperationSpec\b"""),
			"retired dual-source LayoutReference type" to Regex("""\bLayoutReference\b"""),
			"retired dual-source layout.references accessor" to Regex("""\blayout\.references\b"""),
		)

		private val nonProjectActivePackages = setOf("core", "render", "application", "agent", "ui")
		private val bannedNonProjectPatterns: List<Pair<String, Regex>> = listOf(
			"COMPATIBILITY_ONLY backdoor outside project/" to Regex("""\bCOMPATIBILITY_ONLY\b"""),
			"MIGRATE_TO_V3 unused policy outside project/" to Regex("""\bMIGRATE_TO_V3\b"""),
		)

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

		private fun rel(path: Path): String =
			sourceRoot.relativize(path).toString().replace('\\', '/')
	}

	@Test
	fun retiredFilesAndDirectoriesDoNotReturn() {
		val present = retiredPaths.filter { Files.exists(sourceRoot.resolve(it)) }
		assertEquals(
			emptyList(),
			present,
			"Retired dual-state / parallel legacy paths must stay deleted; keep legacy format conversion strictly inside migration/legacy/",
		)
	}

	@Test
	fun activePackagesNeverReferenceRetiredOrLegacyConverterSymbols() {
		val offenders = ArrayList<String>()
		for (file in activeKotlinFiles) {
			val text = strippedByFile.getValue(file)
			val relative = rel(file)
			val pkg = relative.substringBefore('/')
			for ((label, pattern) in bannedActivePatterns) {
				val subject = if (relative == "project/ProjectVersionGovernance.kt" && label == "black-box Base64 importedCmo3 field") {
					// Manifest schema governance must recognize the retired v3 schema key literal to route old
					// archives to explicit conversion rather than reporting a false "Please upgrade PSD2Live" error.
					text.replace("\"rig.importedCmo3\"", "")
				} else {
					text
				}
				if (pattern.containsMatchIn(subject)) {
					offenders += "$relative -> $label"
				}
			}
			if (pkg in nonProjectActivePackages) {
				for ((label, pattern) in bannedNonProjectPatterns) {
					if (pattern.containsMatchIn(text)) {
						offenders += "$relative -> $label"
					}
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
		val textureViewDir = sourceRoot.resolve("ui/views/texture")
		val textureFiles = Files.walk(textureViewDir).use { stream ->
			stream.filter { Files.isRegularFile(it) && it.extension == "kt" }.sorted().toList()
		}
		val offenders = ArrayList<String>()
		val bannedTexturePatterns = listOf(
			"blocking SessionTopBar in texture view" to Regex("""\bSessionTopBar\b"""),
			"secondary sessionUndo stack" to Regex("""\bsessionUndo\b"""),
			"secondary sessionRedo stack" to Regex("""\bsessionRedo\b"""),
			"deferred applyTextureSession commit wall" to Regex("""\bapplyTextureSession\b"""),
		)
		val targets = textureFiles + listOf(
			sourceRoot.resolve("ui/state/TextureWorkspaceState.kt"),
			sourceRoot.resolve("ui/state/AtlasWorkspaceController.kt"),
		)
		for (file in targets) {
			val text = file.readText().replace(blockComment, "").replace(lineComment, "")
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

		val vmPath = sourceRoot.resolve("ui/state/PSD2LiveViewModel.kt")
		val vmLines = Files.readAllLines(vmPath).size
		if (vmLines > 8068) exceeded += "ui/state/PSD2LiveViewModel.kt has $vmLines lines (limit <= 8068)"

		val hostPath = sourceRoot.resolve("application/WorkspaceHost.kt")
		val hostLines = Files.readAllLines(hostPath).size
		if (hostLines >= 1500) exceeded += "application/WorkspaceHost.kt has $hostLines lines (limit < 1500)"

		for (dirRel in listOf("ui/views/texture", "core/atlas")) {
			val dir = sourceRoot.resolve(dirRel)
			val files = Files.walk(dir).use { stream ->
				stream.filter { Files.isRegularFile(it) && it.extension == "kt" }.sorted().toList()
			}
			assertTrue(files.isNotEmpty(), "$dirRel must contain split Kotlin modules")
			for (file in files) {
				val lines = Files.readAllLines(file).size
				if (lines >= 900) exceeded += "${rel(file)} has $lines lines (limit < 900)"
			}
		}
		assertEquals(emptyList(), exceeded, "Refactored modules must remain split within their strict DoD Gate 1/6 line budgets")
	}

	@Test
	fun primaryProductionApisAreWiredIntoLiveCallSitesAndWorkspaceDocumentDeclaresSsotFields() {
		val allProductionFiles = Files.walk(sourceRoot).use { stream ->
			stream.filter { Files.isRegularFile(it) && it.extension == "kt" }.sorted().toList()
		}
		val textByRel = allProductionFiles.associate { file ->
			rel(file) to file.readText().replace(blockComment, "").replace(lineComment, "")
		}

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
		val requiredPrimaryCalls: List<Triple<String, String, Regex>> = listOf(
			Triple("AtlasEngine.solveAndBake(", "core/atlas/AtlasEngine.kt", Regex("""\bAtlasEngine\.solveAndBake\s*\(""")),
			Triple("AtlasEngine.solve(", "core/atlas/AtlasEngine.kt", Regex("""\bAtlasEngine\.solve\s*\(""")),
			Triple("AssetPaintEngine.paintAsset(", "core/paint/AssetPaintEngine.kt", Regex("""\bAssetPaintEngine\.paintAsset\s*\(""")),
			Triple("AssetPaintEngine.replaceAssetPixels(", "core/paint/AssetPaintEngine.kt", Regex("""\bAssetPaintEngine\.replaceAssetPixels\s*\(""")),
			Triple("SceneDeleteMutation.delete(", "application/scene/SceneDeleteMutation.kt", Regex("""\bSceneDeleteMutation\.delete\s*\(""")),
			Triple("SceneMutations.edit*", "core/scene/SceneMutations.kt", Regex("""\bSceneMutations\.edit\w*\s*\(""")),
			Triple("SceneMutations.rebuildMeshFromAsset(", "core/scene/SceneMutations.kt", Regex("""\bSceneMutations\.rebuildMeshFromAsset\s*\(""")),
			Triple("LegacyProjectConverter.convertArchive(", "migration/legacy/LegacyProjectConverter.kt", Regex("""\bLegacyProjectConverter\.convertArchive\s*\(""")),
			Triple("LegacyProjectConverter.inspect(", "migration/legacy/LegacyProjectConverter.kt", Regex("""\bLegacyProjectConverter\.inspect\s*\(""")),
		)
		val missingCalls = requiredPrimaryCalls.mapNotNull { (label, selfRel, pattern) ->
			val callers = textByRel.entries.count { (otherRel, body) -> otherRel != selfRel && pattern.containsMatchIn(body) }
			if (callers == 0) label else null
		}
		assertEquals(
			emptyList(),
			missingCalls,
			"Primary SSOT/IM production APIs must be actively invoked in live production code",
		)

		// 3. UnifiedClipboardEngine must have live production callers invoking .copy(, .cut(, AND .paste(.
		val clipboardCallers = textByRel.entries.filter { (otherRel, body) ->
			otherRel != "application/clipboard/UnifiedClipboardEngine.kt" &&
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
		for (root in allKotlinRoots) {
			if (!Files.exists(root)) continue
			Files.walk(root).use { stream ->
				stream.filter { Files.isRegularFile(it) && it.extension == "kt" }
					.sorted()
					.forEach { file ->
						if (file.readText().contains("\r\n")) {
							crlfFiles += file.toString().replace('\\', '/')
						}
					}
			}
		}
		assertEquals(emptyList(), crlfFiles, "All Kotlin files must use LF line endings (0 CRLF)")
	}

	@Test
	fun refactoredPackagesHaveZeroWildcardImports() {
		val offenders = ArrayList<String>()
		for (subpkg in refactoredSubpackages) {
			val dir = sourceRoot.resolve(subpkg)
			if (!Files.isDirectory(dir)) continue
			Files.walk(dir).use { stream ->
				stream.filter { Files.isRegularFile(it) && it.extension == "kt" }
					.sorted()
					.forEach { file ->
						val stripped = file.readText().replace(blockComment, "").replace(lineComment, "")
						for (match in wildcardImport.findAll(stripped)) {
							offenders += "${rel(file)}: ${match.value.trim()}"
						}
					}
			}
		}
		assertEquals(emptyList(), offenders, "Refactored SSOT/IM packages must not contain wildcard imports")
	}
}
