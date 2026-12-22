package io.github.psd2live.project

import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.history.WorkspaceHistoryTree
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class WorkspaceRevisionsStripTest {
	@Test
	fun stripAllTokensMatchesSequentialLastIndexRemoval() {
		val tokens = listOf(
			", motionSources={}",
			", hitAreas=[]",
			", interiorEffects=[]",
			", pose=null",
			", modifierStack=null",
			", expressions=null",
			", touchPolicies={}",
			", meshColliders=[]",
			", colliders=[]",
			", dynamicSurfaces=[]",
			", logicGraph=null",
		)
		val payload = "A".repeat(4096)
		val input = "RigEditOverlay(importedCmo3=$payload, pose=null, motionSources={}, hitAreas=[], " +
			"interiorEffects=[], modifierStack=null, expressions=null, touchPolicies={}, " +
			"meshColliders=[], colliders=[], dynamicSurfaces=[], logicGraph=null)"

		var expected = input
		for (token in tokens) {
			val idx = expected.lastIndexOf(token)
			if (idx >= 0) expected = expected.removeRange(idx, idx + token.length)
		}
		assertEquals(expected, WorkspaceRevisions.stripAllTokens(input, tokens))
	}

	@Test
	fun stripAllTokensHandlesOverlappingFallbackIdentically() {
		val input = "prefix_abab_suffix"
		val tokens = listOf("aba", "bab")
		var expected = input
		for (token in tokens) {
			val idx = expected.lastIndexOf(token)
			if (idx >= 0) expected = expected.removeRange(idx, idx + token.length)
		}
		assertEquals(expected, WorkspaceRevisions.stripAllTokens(input, tokens))
	}

	@Test
	fun revisionOfMatchesReferenceAndStoreRoundTripsStraightAlphaLosslessly() {
		val rgba = byteArrayOf(
			17, 34, 51, 0,       // non-zero RGB with zero alpha must round-trip losslessly
			255.toByte(), 0, 128.toByte(), 1,
			12, 34, 56, 127,
			200.toByte(), 150.toByte(), 100, 255.toByte(),
		)
		val layer = object : SourceLayer {
			override val id = LayerId("layer-1")
			override val name = "Layer 1"
			override val groupPath = ""
			override val order = 0
			override val visible = true
			override val bounds = LayerBounds(0, 0, 2, 2)
			override val opacity = 1f
			override val clipped = false
			override val blend = LayerBlend.Normal
			override val raster = LayerRaster(2, 2, rgba)
		}
		val source = object : SourceArt {
			override val widthPx = 2
			override val heightPx = 2
			override val layers = listOf(layer)
			override val groups = emptyList<SourceGroup>()
		}
		val doc = WorkspaceDocument(
			source = source,
			layerVisibility = emptyMap(),
			deletedLayerIds = emptySet(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay(importedCmo3 = "BASE64PAYLOAD"),
			settings = JsonObject(emptyMap()),
			meshOverrides = emptyMap(),
			layout = WorkspaceLayout.Empty,
		)
		assertEquals(WorkspaceRevisions.reference(doc), WorkspaceRevisions.of(doc))

		val tempDir = Files.createTempDirectory("p2l-store-roundtrip-")
		try {
			val archive = tempDir.resolve("test.psd2live")
			val store = WorkspaceStore(tempDir.resolve("store"))
			val rev = WorkspaceRevisions.of(doc)
			val history = WorkspaceHistoryTree(doc, rev, rev).state()
			runBlocking {
				ProjectRepository(writeHeadCache = false).save(
					ProjectSaveCapture(
						projectId = "test-proj",
						history = history,
						presentation = JsonObject(emptyMap()),
						originalSource = null,
						store = store,
						auxiliary = JsonObject(emptyMap()),
					),
					archive,
				)
				val opened = ProjectRepository().open(archive)
				try {
					val loaded = opened.history.head().snapshot
					assertEquals(rev, WorkspaceRevisions.of(loaded))
					assertContentEquals(rgba, loaded.source.layers.single().raster.rgba)
				} finally {
					opened.store.closeV3Session()
					opened.transferDirectory().toFile().deleteRecursively()
				}
			}
		} finally {
			tempDir.toFile().deleteRecursively()
		}
	}
}
