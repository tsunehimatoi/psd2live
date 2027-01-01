/** Verifies [ModelIdRemap] preserves structural sharing for folder and unrelated parameter renames. */
package example

import io.github.psd2live.algorithms.binding.ModelIdRemap
import io.github.psd2live.format.model.*
import kotlin.test.*

class ModelIdRemapTest {
    @Test fun folderAndUnrelatedParameterRenamesKeepMeshInputsShared() {
        val parameter = "p"
        val channels: Channels = mapOf(Channel.OPACITY to KeyGrid(
            listOf(KeyAxis(parameter, Floats.values(0f, 1f))),
            listOf(KeyCell(Ints.values(0), ChannelValue.Scalar(0f)), KeyCell(Ints.values(1), ChannelValue.Scalar(1f)))))
        val mesh = Mesh("mesh", "Mesh", null, geometry = null, offsets = null, channels = channels)
        val group = "group"
        val source = RigIR(Canvas(0f, 0f), listOf(Parameter(parameter, "p", 0f, 1f, 0f)), meshes = listOf(mesh),
            rootChildren = listOf(ChildRef.MeshRef(mesh.id)),
            parameterTree = listOf(ParameterNode.Group(group, "Group", true, listOf(ParameterNode.Param(parameter)))))
        val folder = ModelIdRemap(groups = mapOf(group to "renamed")).model(source)
        assertEquals("renamed", (folder.parameterTree.single() as ParameterNode.Group).id)
        assertSame(source.meshes, folder.meshes)
        assertSame(source.deformers, folder.deformers)
        assertSame(source.renderRoot, folder.renderRoot)
        val unrelated = ModelIdRemap(parameters = mapOf("unused" to "other")).model(source)
        assertSame(mesh, unrelated.meshes.single())
        val changed = ModelIdRemap(parameters = mapOf(parameter to "q")).model(source)
        assertEquals("q", changed.meshes.single().channels[Channel.OPACITY]!!.axes.single().parameter)
        assertEquals("p", source.meshes.single().channels[Channel.OPACITY]!!.axes.single().parameter)
    }
}
