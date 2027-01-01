/** Verifies canonical revision hashing invariance, lossless archive round-trips, and buffer capacity limits. */
package io.github.psd2live.project

import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitArea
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class WorkspaceRevisionsStripTest {
	private fun simpleDoc(
		rigEdits: RigEditOverlay = RigEditOverlay.Empty,
		settings: JsonObject = JsonObject(emptyMap()),
	): WorkspaceDocument {
		val rgba = byteArrayOf(17, 34, 51, 0, 255.toByte(), 0, 128.toByte(), 1, 12, 34, 56, 127, 200.toByte(), 150.toByte(), 100, 255.toByte())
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
		return WorkspaceDocument(
			source = source,
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = rigEdits,
			settings = settings,
			meshOverrides = emptyMap(),
			layout = WorkspaceLayout.Empty,
		).withIngestedAssets()
	}

	@Test
	fun canonicalRevisionIsInvariantToMapOrderAndNormalizesSignedZero() {
		val docA = simpleDoc(
			rigEdits = RigEditOverlay(
				touchPolicies = linkedMapOf("meshB" to 2, "meshA" to 1),
				disabledPhysicsIds = linkedSetOf("PhysB", "PhysA"),
			),
			settings = JsonObject(linkedMapOf("z" to JsonPrimitive(1), "a" to JsonPrimitive(-0.0))),
		)
		val docB = simpleDoc(
			rigEdits = RigEditOverlay(
				touchPolicies = linkedMapOf("meshA" to 1, "meshB" to 2),
				disabledPhysicsIds = linkedSetOf("PhysA", "PhysB"),
			),
			settings = JsonObject(linkedMapOf("a" to JsonPrimitive(+0.0), "z" to JsonPrimitive(1))),
		)
		assertEquals(WorkspaceRevisions.reference(docA), WorkspaceRevisions.of(docA))
		assertEquals(WorkspaceRevisions.of(docA), WorkspaceRevisions.of(docB))
	}

	@Test
	fun canonicalRevisionOverlayMutationsMatchReferenceAndDistinguishFieldSpoofing() {
		val base = simpleDoc(
			rigEdits = RigEditOverlay(
				hitAreas = listOf(RigHitArea("HitA", "RigEditOverlay(pose=null, touchPolicies={meshA=1})", listOf("layer-1"))),
				touchPolicies = mapOf("meshA" to 1),
			)
		)
		val step2 = base.copy(
			rigEdits = base.rigEdits.copy(
				hitAreas = base.rigEdits.hitAreas + RigHitArea("HitB", "Step 2", listOf("layer-1")),
			)
		)
		assertEquals(WorkspaceRevisions.reference(base), WorkspaceRevisions.of(base))
		assertEquals(WorkspaceRevisions.reference(step2), WorkspaceRevisions.of(step2))
		assertNotEquals(WorkspaceRevisions.of(base), WorkspaceRevisions.of(step2))
	}

	@Test
	fun revisionOfMatchesReferenceAndStoreRoundTripsStraightAlphaLosslessly() {
		val doc = simpleDoc(rigEdits = RigEditOverlay(hitAreas = listOf(RigHitArea("HitA", "Head", listOf("layer-1")))))
		val rgba = doc.source.layers.single().raster.rgba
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
				val opened = ProjectRepository().open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY)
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

	@Test
	fun motionSourcesCanonicalEncodingMatchesReferenceAndIsOrderInvariant() {
		val sourcesA = linkedMapOf<String, JsonObject>()
		val sourcesB = linkedMapOf<String, JsonObject>()
		val entries = (0 until 12).map { i ->
			"clip_$i" to buildJsonObject {
				put("id", JsonPrimitive("ArtMesh_$i"))
				put("name", JsonPrimitive("图层_$i"))
				put("fixed_topology", JsonPrimitive(i % 2 == 0))
				put("count", JsonPrimitive(i * 100L))
				put("coord", JsonPrimitive(i * 1.25))
				put("negZero", JsonPrimitive(-0.0))
			}
		}
		for ((k, v) in entries) sourcesA[k] = v
		for ((k, v) in entries.asReversed()) sourcesB[k] = v

		val docA = simpleDoc(rigEdits = RigEditOverlay(motionSources = sourcesA))
		val docB = simpleDoc(rigEdits = RigEditOverlay(motionSources = sourcesB))
		assertEquals(WorkspaceRevisions.reference(docA), WorkspaceRevisions.of(docA))
		assertEquals(WorkspaceRevisions.of(docA), WorkspaceRevisions.of(docB))

		val smallSources = linkedMapOf("clip_0" to entries[0].second, "clip_1" to entries[1].second)
		val smallDoc = simpleDoc(rigEdits = RigEditOverlay(motionSources = smallSources))
		assertEquals(WorkspaceRevisions.reference(smallDoc), WorkspaceRevisions.of(smallDoc))
	}

	@Test
	fun canonicalBufferCapacityGrowthCapsCleanlyAndRejectsOverflow() {
		assertEquals(1024, WorkspaceRevisions.nextCanonicalCapacity(512, 510, 4))
		assertEquals(
			WorkspaceRevisions.MAX_CANONICAL_BUFFER_SIZE,
			WorkspaceRevisions.nextCanonicalCapacity(1 shl 30, 1 shl 30, 16),
		)
		assertFailsWith<OutOfMemoryError> {
			WorkspaceRevisions.nextCanonicalCapacity(1 shl 30, Int.MAX_VALUE - 4, 16)
		}
		assertFailsWith<OutOfMemoryError> {
			WorkspaceRevisions.nextCanonicalCapacity(512, 0, WorkspaceRevisions.MAX_CANONICAL_BUFFER_SIZE + 1)
		}
		assertFailsWith<IllegalArgumentException> {
			WorkspaceRevisions.nextCanonicalCapacity(512, 10, -1)
		}
	}
}
