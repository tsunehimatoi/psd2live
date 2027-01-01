/**
 * Verifies [SeeThroughBinding] nested window masking, refresh behavior, ID collision handling, and runtime feature checks.
 */
package example

import io.github.psd2live.algorithms.binding.SeeThroughBinding
import io.github.psd2live.format.eval.RuntimeFeature
import io.github.psd2live.format.eval.RuntimeTarget
import io.github.psd2live.format.eval.unsupportedFeaturesInUse
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import kotlin.test.*

class SeeThroughBindingTest {
    private val binding = SeeThroughBinding({ "$it window" })
    private val candidates = listOf(SeeThroughBinding.Candidate("eye", true, listOf("hair")))
    private val settings = SeeThroughBinding.Settings(false, true, .6f, 10, compositeMasks = true)
    private fun id(id: String) = "generated:$id"
    private fun fixture(inverted: Boolean = false): RigIR {
        val eye = Mesh("eye", "eye", null, geometry = null, offsets = null, drawOrder = 100f)
        val order = KeyGrid<ChannelValue>(listOf(KeyAxis("turn", Floats.values(-1f, 1f))),
            listOf(KeyCell(Ints.values(0), ChannelValue.Scalar(200.25f)), KeyCell(Ints.values(1), ChannelValue.Scalar(220.75f))))
        val geometry = KeyGrid.single(MeshOffsets(Floats.values(2f, 3f)))
        val hair = eye.copy(id = "hair", name = "hair", parent = "parent",
            maskedBy = listOf("clip"), invertMask = inverted, blend = ColorBlend.MULTIPLY,
            drawOrder = 200.25f, offsets = geometry, channels = mapOf(Channel.DRAW_ORDER to order),
            shapes = listOf(BlendBinding("shape", Floats.values(0f, 1f), 0,
                listOf(MeshShape(Floats.values(0f, 0f), 200.25f, 1f, Rgb.White, Rgb.Black),
                    MeshShape(Floats.values(1f, 2f), 205.25f, 1f, Rgb.White, Rgb.Black)))))
        val clip = eye.copy(id = "clip")
        val parent = Part("organization", "organization", listOf(ChildRef.MeshRef(hair.id)))
        return RigIR(Canvas(0f, 0f), emptyList(), parts = listOf(parent), meshes = listOf(eye, hair, clip),
            rootChildren = listOf(ChildRef.MeshRef(eye.id), ChildRef.PartRef(parent.id), ChildRef.MeshRef(clip.id))).withDerivedRenderRoot()
    }

    @Test fun nestedWindowsPreserveExistingClippingMotionBlendAndOrganization() {
        for (inverted in listOf(false, true)) {
            val source = fixture(inverted)
            val original = source.meshes.single { it.id == "hair" }
            val result = binding.apply(source, candidates, settings, ::id)
            assertTrue(result.notes.isEmpty())
            assertEquals(mapOf("hair" to listOf("eye")), result.windows)
            val meshes = result.model.meshes.associateBy { it.id }
            val retained = meshes.getValue("hair")
            val copy = meshes.getValue("generated:hair")
            for (mesh in listOf(retained, copy)) {
                assertEquals(original.maskedBy, mesh.maskedBy)
                assertEquals(inverted, mesh.invertMask)
                assertSame(original.offsets, mesh.offsets)
                assertEquals(original.parent, mesh.parent)
                assertEquals(ColorBlend.NORMAL, mesh.blend)
                assertEquals(original.shapes.single().shapes.last()!!.deltas,
                    mesh.shapes.single().shapes.last()!!.deltas)
            }
            assertEquals(.4f, copy.opacity, .0001f)
            assertEquals(original.id, copy.textureSource)
            val groups = result.model.parts.filter { it.groupMode == GroupMode.ISOLATED }
            assertEquals(2, groups.size)
            assertEquals(setOf(true, false), groups.map { it.composite.invertMask }.toSet())
            for (group in groups) {
                assertEquals(listOf("eye"), group.composite.maskedBy)
                assertEquals(ColorBlend.MULTIPLY, group.composite.blend)
            }
            val outside = groups.single { it.composite.invertMask }
            assertSame(original.channels[Channel.DRAW_ORDER], outside.channels[Channel.DRAW_ORDER])
            assertEquals(205.25f, outside.shapes.single().shapes.last()!!.drawOrder)
            assertEquals(groups.map { ChildRef.PartRef(it.id) }.toSet(), result.model.parts.first().children.toSet())
            assertFalse(ChildRef.MeshRef(original.id) in result.model.rootChildren)
        }
    }

    @Test fun refreshRetainsNestedMasksAndFollowsSourceMotion() {
        val result = binding.apply(fixture(true), candidates, settings, ::id)
        val changed = result.model.copy(meshes = result.model.meshes.map {
            if (it.id == "hair") it.copy(opacity = .5f) else it
        })
        val refreshed = binding.refresh(changed, result.model, result.copies, result.windows, candidates, settings)
        val copy = refreshed.meshes.single { it.id == "generated:hair" }
        assertEquals(listOf("clip"), copy.maskedBy)
        assertTrue(copy.invertMask)
        assertEquals(.2f, copy.opacity, .0001f)
        assertEquals(2, refreshed.parts.count { it.groupMode == GroupMode.ISOLATED })
    }

    @Test fun simpleWindowsNeedNoCompositeAndUnsupportedTargetsAreExplicit() {
        val source = fixture()
        val simple = source.copy(meshes = source.meshes.map { it.copy(maskedBy = emptyList(), invertMask = false) })
        val result = binding.apply(simple, candidates, settings.copy(compositeMasks = false), ::id)
        assertTrue(result.notes.isEmpty())
        assertEquals(source.parts.size, result.model.parts.size)
        assertTrue(result.model.meshes.single { it.id == "hair" }.invertMask)
        val unsupported = binding.apply(source, candidates, settings.copy(compositeMasks = false), ::id)
        assertSame(source, unsupported.model)
        assertEquals(SeeThroughBinding.DropReason.BANGS_CLIPPED, unsupported.notes.single().reason)
    }

    @Test fun partIdCollisionDoesNotOverwriteAnExistingPart() {
        val source = fixture()
        val occupied = source.copy(parts = source.parts + Part(id("hair:window-outside"), "existing", emptyList()))
        val result = binding.apply(occupied, candidates, settings, ::id)
        assertSame(occupied, result.model)
        assertEquals(SeeThroughBinding.DropReason.ID_TAKEN, result.notes.single().reason)
    }

    @Test fun previewKeepsCompositeWhileOldExportReportsItsLoss() {
        val result = binding.apply(fixture(), candidates, settings, ::id)
        assertTrue(RuntimeFeature.PartComposite in result.model.unsupportedFeaturesInUse(RuntimeTarget.Cubism50))
        assertFalse(RuntimeFeature.PartComposite in result.model.unsupportedFeaturesInUse(RuntimeTarget.Cubism53))
        assertEquals(2, result.model.parts.count { it.groupMode == GroupMode.ISOLATED })
    }
}
