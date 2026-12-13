package io.github.psd2live.format.eval

import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.RigIR
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap

/**
 * The PSD2Live runtime (runtime/, a native library) loaded through the JDK Foreign Function & Memory API.
 * [locate] finds it from the `psd2live.runtime.library` system property, the `PSD2LIVE_RUNTIME` environment
 * variable (a file or a directory), the `psd2live.runtime.dir` system property, a packaged app's resources
 * directory, or the library path.
 */
public class P2lRuntime private constructor(private val native: Bindings) {
	private interface Bindings {
		fun rigLoad(bytes: MemorySegment, len: Long, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun rigFree(rig: MemorySegment)
		fun modelLoad(bytes: MemorySegment, len: Long, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun modelFree(model: MemorySegment)
		fun rigCreate(model: MemorySegment, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun rigFailure(rig: MemorySegment): String?
		fun version(): String
		fun abiVersion(): Int
		fun parameterCount(rig: MemorySegment): Int
		fun parameterId(rig: MemorySegment, index: Int): String?
		fun parameterValues(rig: MemorySegment): MemorySegment
		fun evaluate(rig: MemorySegment)
		fun update(rig: MemorySegment, dt: Float)
		fun updateStages(rig: MemorySegment, dt: Float, stages: Int)
		fun physicsReset(rig: MemorySegment)
		fun clipCount(rig: MemorySegment): Int
		fun clipId(rig: MemorySegment, index: Int): String?
		fun play(rig: MemorySegment, index: Int)
		fun meshCount(rig: MemorySegment): Int
		fun meshId(rig: MemorySegment, index: Int): String?
		fun meshVertexCount(rig: MemorySegment, index: Int): Int
		fun meshVertices(rig: MemorySegment, index: Int): MemorySegment
		fun meshOpacity(rig: MemorySegment, index: Int): Float
		fun meshDrawOrder(rig: MemorySegment, index: Int): Float
		fun renderOrder(rig: MemorySegment, out: MemorySegment, capacity: Int): Int
		fun canvas(rig: MemorySegment, width: MemorySegment, height: MemorySegment)
		fun parameterRange(rig: MemorySegment, index: Int, min: MemorySegment, max: MemorySegment, defaultValue: MemorySegment): Byte
		fun parameterCurrent(rig: MemorySegment): MemorySegment
		fun behaviors(rig: MemorySegment, flags: Int)
		fun meshUvs(rig: MemorySegment, index: Int): MemorySegment
		fun meshIndices(rig: MemorySegment, index: Int, count: MemorySegment): MemorySegment
		fun meshTexture(rig: MemorySegment, index: Int): Int
		fun meshBlend(rig: MemorySegment, index: Int, culling: MemorySegment): Int
		fun meshMasks(rig: MemorySegment, index: Int, out: MemorySegment, capacity: Int, inverted: MemorySegment): Int
		fun meshColors(rig: MemorySegment, index: Int, multiply: MemorySegment, screen: MemorySegment)
		fun meshAlphaBlend(rig: MemorySegment, index: Int): Int
		fun renderCommands(rig: MemorySegment, out: MemorySegment, capacity: Int): Int
		fun partCount(rig: MemorySegment): Int
		fun partId(rig: MemorySegment, index: Int): String?
		fun partGroup(rig: MemorySegment, index: Int, blend: MemorySegment, alphaBlend: MemorySegment, invertMask: MemorySegment): Int
		fun partMasks(rig: MemorySegment, index: Int, out: MemorySegment, capacity: Int): Int
		fun partComposite(rig: MemorySegment, index: Int, opacity: MemorySegment, multiply: MemorySegment, screen: MemorySegment): Byte
		fun advancedAvailable(rig: MemorySegment): Int
		fun setAdvanced(rig: MemorySegment, features: Int): Int
		fun simReset(rig: MemorySegment)
	}

	/**
	 * Static-final MethodHandle holder for the primary loaded `p2l_runtime` library.
	 * HotSpot C2 constant-folds `static final` MethodHandles into direct native calls, matching or beating JNI/JNA Direct.
	 */
	private object PrimaryBindings : Bindings {
		private val lookup: SymbolLookup = checkNotNull(pendingPrimaryLookup) { "Primary P2lRuntime lookup not initialized" }
		private val linker = Linker.nativeLinker()

		private fun downcall(name: String, descriptor: FunctionDescriptor, critical: Boolean = false): MethodHandle {
			val symbol = lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing native symbol: $name") }
			return if (critical) linker.downcallHandle(symbol, descriptor, Linker.Option.critical(false))
			else linker.downcallHandle(symbol, descriptor)
		}

		private val p2lRigLoad = downcall("p2l_rig_load", FunctionDescriptor.of(ADDRESS, ADDRESS, LONG, ADDRESS, LONG))
		private val p2lRigFree = downcall("p2l_rig_free", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lModelLoad = downcall("p2l_model_load", FunctionDescriptor.of(ADDRESS, ADDRESS, LONG, INT, ADDRESS, LONG))
		private val p2lModelFree = downcall("p2l_model_free", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lRigCreate = downcall("p2l_rig_create", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, LONG))
		private val p2lRigFailure = downcall("p2l_rig_failure", FunctionDescriptor.of(ADDRESS, ADDRESS), critical = true)
		private val p2lVersion = downcall("p2l_version", FunctionDescriptor.of(ADDRESS), critical = true)
		private val p2lAbiVersion = downcall("p2l_abi_version", FunctionDescriptor.of(INT), critical = true)
		private val p2lParameterCount = downcall("p2l_parameter_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lParameterId = downcall("p2l_parameter_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lParameterValues = downcall("p2l_parameter_values", FunctionDescriptor.of(ADDRESS, ADDRESS), critical = true)
		private val p2lEvaluate = downcall("p2l_evaluate", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lUpdate = downcall("p2l_update", FunctionDescriptor.ofVoid(ADDRESS, FLOAT))
		private val p2lUpdateStages = downcall("p2l_update_stages", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, INT))
		private val p2lPhysicsReset = downcall("p2l_physics_reset", FunctionDescriptor.ofVoid(ADDRESS), critical = true)
		private val p2lClipCount = downcall("p2l_clip_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lClipId = downcall("p2l_clip_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lPlay = downcall("p2l_play", FunctionDescriptor.ofVoid(ADDRESS, INT), critical = true)
		private val p2lMeshCount = downcall("p2l_mesh_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lMeshId = downcall("p2l_mesh_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lMeshVertexCount = downcall("p2l_mesh_vertex_count", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lMeshVertices = downcall("p2l_mesh_vertices", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lMeshOpacity = downcall("p2l_mesh_opacity", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lMeshDrawOrder = downcall("p2l_mesh_draw_order", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lRenderOrder = downcall("p2l_render_order", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT), critical = true)
		private val p2lCanvas = downcall("p2l_canvas", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lParameterRange = downcall("p2l_parameter_range", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lParameterCurrent = downcall("p2l_parameter_current", FunctionDescriptor.of(ADDRESS, ADDRESS), critical = true)
		private val p2lBehaviors = downcall("p2l_behaviors", FunctionDescriptor.ofVoid(ADDRESS, INT), critical = true)
		private val p2lMeshUvs = downcall("p2l_mesh_uvs", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lMeshIndices = downcall("p2l_mesh_indices", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS), critical = true)
		private val p2lMeshTexture = downcall("p2l_mesh_texture", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lMeshBlend = downcall("p2l_mesh_blend", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS), critical = true)
		private val p2lMeshMasks = downcall("p2l_mesh_masks", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS, INT, ADDRESS), critical = true)
		private val p2lMeshColors = downcall("p2l_mesh_colors", FunctionDescriptor.ofVoid(ADDRESS, INT, ADDRESS, ADDRESS), critical = true)
		private val p2lMeshAlphaBlend = downcall("p2l_mesh_alpha_blend", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lRenderCommands = downcall("p2l_render_commands", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT), critical = true)
		private val p2lPartCount = downcall("p2l_part_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lPartId = downcall("p2l_part_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lPartGroup = downcall("p2l_part_group", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lPartMasks = downcall("p2l_part_masks", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS, INT), critical = true)
		private val p2lPartComposite = downcall("p2l_part_composite", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lAdvancedAvailable = downcall("p2l_advanced_available", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lSetAdvanced = downcall("p2l_set_advanced", FunctionDescriptor.of(INT, ADDRESS, INT))
		private val p2lSimReset = downcall("p2l_sim_reset", FunctionDescriptor.ofVoid(ADDRESS), critical = true)

		override fun rigLoad(bytes: MemorySegment, len: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lRigLoad.invokeExact(bytes, len, error, errorCapacity) as MemorySegment
		override fun rigFree(rig: MemorySegment) { p2lRigFree.invokeExact(rig) }
		override fun modelLoad(bytes: MemorySegment, len: Long, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lModelLoad.invokeExact(bytes, len, flags, error, errorCapacity) as MemorySegment
		override fun modelFree(model: MemorySegment) { p2lModelFree.invokeExact(model) }
		override fun rigCreate(model: MemorySegment, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lRigCreate.invokeExact(model, error, errorCapacity) as MemorySegment
		override fun rigFailure(rig: MemorySegment): String? = (p2lRigFailure.invokeExact(rig) as MemorySegment).readCStringOrNull()
		override fun version(): String = (p2lVersion.invokeExact() as MemorySegment).readCStringOrNull().orEmpty()
		override fun abiVersion(): Int = p2lAbiVersion.invokeExact() as Int
		override fun parameterCount(rig: MemorySegment): Int = p2lParameterCount.invokeExact(rig) as Int
		override fun parameterId(rig: MemorySegment, index: Int): String? = (p2lParameterId.invokeExact(rig, index) as MemorySegment).readCStringOrNull()
		override fun parameterValues(rig: MemorySegment): MemorySegment = p2lParameterValues.invokeExact(rig) as MemorySegment
		override fun evaluate(rig: MemorySegment) { p2lEvaluate.invokeExact(rig) }
		override fun update(rig: MemorySegment, dt: Float) { p2lUpdate.invokeExact(rig, dt) }
		override fun updateStages(rig: MemorySegment, dt: Float, stages: Int) { p2lUpdateStages.invokeExact(rig, dt, stages) }
		override fun physicsReset(rig: MemorySegment) { p2lPhysicsReset.invokeExact(rig) }
		override fun clipCount(rig: MemorySegment): Int = p2lClipCount.invokeExact(rig) as Int
		override fun clipId(rig: MemorySegment, index: Int): String? = (p2lClipId.invokeExact(rig, index) as MemorySegment).readCStringOrNull()
		override fun play(rig: MemorySegment, index: Int) { p2lPlay.invokeExact(rig, index) }
		override fun meshCount(rig: MemorySegment): Int = p2lMeshCount.invokeExact(rig) as Int
		override fun meshId(rig: MemorySegment, index: Int): String? = (p2lMeshId.invokeExact(rig, index) as MemorySegment).readCStringOrNull()
		override fun meshVertexCount(rig: MemorySegment, index: Int): Int = p2lMeshVertexCount.invokeExact(rig, index) as Int
		override fun meshVertices(rig: MemorySegment, index: Int): MemorySegment = p2lMeshVertices.invokeExact(rig, index) as MemorySegment
		override fun meshOpacity(rig: MemorySegment, index: Int): Float = p2lMeshOpacity.invokeExact(rig, index) as Float
		override fun meshDrawOrder(rig: MemorySegment, index: Int): Float = p2lMeshDrawOrder.invokeExact(rig, index) as Float
		override fun renderOrder(rig: MemorySegment, out: MemorySegment, capacity: Int): Int = p2lRenderOrder.invokeExact(rig, out, capacity) as Int
		override fun canvas(rig: MemorySegment, width: MemorySegment, height: MemorySegment) { p2lCanvas.invokeExact(rig, width, height) }
		override fun parameterRange(rig: MemorySegment, index: Int, min: MemorySegment, max: MemorySegment, defaultValue: MemorySegment): Byte =
			p2lParameterRange.invokeExact(rig, index, min, max, defaultValue) as Byte
		override fun parameterCurrent(rig: MemorySegment): MemorySegment = p2lParameterCurrent.invokeExact(rig) as MemorySegment
		override fun behaviors(rig: MemorySegment, flags: Int) { p2lBehaviors.invokeExact(rig, flags) }
		override fun meshUvs(rig: MemorySegment, index: Int): MemorySegment = p2lMeshUvs.invokeExact(rig, index) as MemorySegment
		override fun meshIndices(rig: MemorySegment, index: Int, count: MemorySegment): MemorySegment =
			p2lMeshIndices.invokeExact(rig, index, count) as MemorySegment
		override fun meshTexture(rig: MemorySegment, index: Int): Int = p2lMeshTexture.invokeExact(rig, index) as Int
		override fun meshBlend(rig: MemorySegment, index: Int, culling: MemorySegment): Int = p2lMeshBlend.invokeExact(rig, index, culling) as Int
		override fun meshMasks(rig: MemorySegment, index: Int, out: MemorySegment, capacity: Int, inverted: MemorySegment): Int =
			p2lMeshMasks.invokeExact(rig, index, out, capacity, inverted) as Int
		override fun meshColors(rig: MemorySegment, index: Int, multiply: MemorySegment, screen: MemorySegment) {
			p2lMeshColors.invokeExact(rig, index, multiply, screen)
		}
		override fun meshAlphaBlend(rig: MemorySegment, index: Int): Int = p2lMeshAlphaBlend.invokeExact(rig, index) as Int
		override fun renderCommands(rig: MemorySegment, out: MemorySegment, capacity: Int): Int = p2lRenderCommands.invokeExact(rig, out, capacity) as Int
		override fun partCount(rig: MemorySegment): Int = p2lPartCount.invokeExact(rig) as Int
		override fun partId(rig: MemorySegment, index: Int): String? = (p2lPartId.invokeExact(rig, index) as MemorySegment).readCStringOrNull()
		override fun partGroup(rig: MemorySegment, index: Int, blend: MemorySegment, alphaBlend: MemorySegment, invertMask: MemorySegment): Int =
			p2lPartGroup.invokeExact(rig, index, blend, alphaBlend, invertMask) as Int
		override fun partMasks(rig: MemorySegment, index: Int, out: MemorySegment, capacity: Int): Int =
			p2lPartMasks.invokeExact(rig, index, out, capacity) as Int
		override fun partComposite(rig: MemorySegment, index: Int, opacity: MemorySegment, multiply: MemorySegment, screen: MemorySegment): Byte =
			p2lPartComposite.invokeExact(rig, index, opacity, multiply, screen) as Byte
		override fun advancedAvailable(rig: MemorySegment): Int = p2lAdvancedAvailable.invokeExact(rig) as Int
		override fun setAdvanced(rig: MemorySegment, features: Int): Int = p2lSetAdvanced.invokeExact(rig, features) as Int
		override fun simReset(rig: MemorySegment) { p2lSimReset.invokeExact(rig) }
	}

	private class InstanceBindings(private val lookup: SymbolLookup) : Bindings {
		private val linker = Linker.nativeLinker()

		private fun downcall(name: String, descriptor: FunctionDescriptor, critical: Boolean = false): MethodHandle {
			val symbol = lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing native symbol: $name") }
			return if (critical) linker.downcallHandle(symbol, descriptor, Linker.Option.critical(false))
			else linker.downcallHandle(symbol, descriptor)
		}

		private val p2lRigLoad = downcall("p2l_rig_load", FunctionDescriptor.of(ADDRESS, ADDRESS, LONG, ADDRESS, LONG))
		private val p2lRigFree = downcall("p2l_rig_free", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lModelLoad = downcall("p2l_model_load", FunctionDescriptor.of(ADDRESS, ADDRESS, LONG, INT, ADDRESS, LONG))
		private val p2lModelFree = downcall("p2l_model_free", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lRigCreate = downcall("p2l_rig_create", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, LONG))
		private val p2lRigFailure = downcall("p2l_rig_failure", FunctionDescriptor.of(ADDRESS, ADDRESS), critical = true)
		private val p2lVersion = downcall("p2l_version", FunctionDescriptor.of(ADDRESS), critical = true)
		private val p2lAbiVersion = downcall("p2l_abi_version", FunctionDescriptor.of(INT), critical = true)
		private val p2lParameterCount = downcall("p2l_parameter_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lParameterId = downcall("p2l_parameter_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lParameterValues = downcall("p2l_parameter_values", FunctionDescriptor.of(ADDRESS, ADDRESS), critical = true)
		private val p2lEvaluate = downcall("p2l_evaluate", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lUpdate = downcall("p2l_update", FunctionDescriptor.ofVoid(ADDRESS, FLOAT))
		private val p2lUpdateStages = downcall("p2l_update_stages", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, INT))
		private val p2lPhysicsReset = downcall("p2l_physics_reset", FunctionDescriptor.ofVoid(ADDRESS), critical = true)
		private val p2lClipCount = downcall("p2l_clip_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lClipId = downcall("p2l_clip_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lPlay = downcall("p2l_play", FunctionDescriptor.ofVoid(ADDRESS, INT), critical = true)
		private val p2lMeshCount = downcall("p2l_mesh_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lMeshId = downcall("p2l_mesh_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lMeshVertexCount = downcall("p2l_mesh_vertex_count", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lMeshVertices = downcall("p2l_mesh_vertices", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lMeshOpacity = downcall("p2l_mesh_opacity", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lMeshDrawOrder = downcall("p2l_mesh_draw_order", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lRenderOrder = downcall("p2l_render_order", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT), critical = true)
		private val p2lCanvas = downcall("p2l_canvas", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lParameterRange = downcall("p2l_parameter_range", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lParameterCurrent = downcall("p2l_parameter_current", FunctionDescriptor.of(ADDRESS, ADDRESS), critical = true)
		private val p2lBehaviors = downcall("p2l_behaviors", FunctionDescriptor.ofVoid(ADDRESS, INT), critical = true)
		private val p2lMeshUvs = downcall("p2l_mesh_uvs", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lMeshIndices = downcall("p2l_mesh_indices", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS), critical = true)
		private val p2lMeshTexture = downcall("p2l_mesh_texture", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lMeshBlend = downcall("p2l_mesh_blend", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS), critical = true)
		private val p2lMeshMasks = downcall("p2l_mesh_masks", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS, INT, ADDRESS), critical = true)
		private val p2lMeshColors = downcall("p2l_mesh_colors", FunctionDescriptor.ofVoid(ADDRESS, INT, ADDRESS, ADDRESS), critical = true)
		private val p2lMeshAlphaBlend = downcall("p2l_mesh_alpha_blend", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lRenderCommands = downcall("p2l_render_commands", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT), critical = true)
		private val p2lPartCount = downcall("p2l_part_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lPartId = downcall("p2l_part_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lPartGroup = downcall("p2l_part_group", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lPartMasks = downcall("p2l_part_masks", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS, INT), critical = true)
		private val p2lPartComposite = downcall("p2l_part_composite", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lAdvancedAvailable = downcall("p2l_advanced_available", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lSetAdvanced = downcall("p2l_set_advanced", FunctionDescriptor.of(INT, ADDRESS, INT))
		private val p2lSimReset = downcall("p2l_sim_reset", FunctionDescriptor.ofVoid(ADDRESS), critical = true)

		override fun rigLoad(bytes: MemorySegment, len: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lRigLoad.invokeExact(bytes, len, error, errorCapacity) as MemorySegment
		override fun rigFree(rig: MemorySegment) { p2lRigFree.invokeExact(rig) }
		override fun modelLoad(bytes: MemorySegment, len: Long, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lModelLoad.invokeExact(bytes, len, flags, error, errorCapacity) as MemorySegment
		override fun modelFree(model: MemorySegment) { p2lModelFree.invokeExact(model) }
		override fun rigCreate(model: MemorySegment, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lRigCreate.invokeExact(model, error, errorCapacity) as MemorySegment
		override fun rigFailure(rig: MemorySegment): String? = (p2lRigFailure.invokeExact(rig) as MemorySegment).readCStringOrNull()
		override fun version(): String = (p2lVersion.invokeExact() as MemorySegment).readCStringOrNull().orEmpty()
		override fun abiVersion(): Int = p2lAbiVersion.invokeExact() as Int
		override fun parameterCount(rig: MemorySegment): Int = p2lParameterCount.invokeExact(rig) as Int
		override fun parameterId(rig: MemorySegment, index: Int): String? = (p2lParameterId.invokeExact(rig, index) as MemorySegment).readCStringOrNull()
		override fun parameterValues(rig: MemorySegment): MemorySegment = p2lParameterValues.invokeExact(rig) as MemorySegment
		override fun evaluate(rig: MemorySegment) { p2lEvaluate.invokeExact(rig) }
		override fun update(rig: MemorySegment, dt: Float) { p2lUpdate.invokeExact(rig, dt) }
		override fun updateStages(rig: MemorySegment, dt: Float, stages: Int) { p2lUpdateStages.invokeExact(rig, dt, stages) }
		override fun physicsReset(rig: MemorySegment) { p2lPhysicsReset.invokeExact(rig) }
		override fun clipCount(rig: MemorySegment): Int = p2lClipCount.invokeExact(rig) as Int
		override fun clipId(rig: MemorySegment, index: Int): String? = (p2lClipId.invokeExact(rig, index) as MemorySegment).readCStringOrNull()
		override fun play(rig: MemorySegment, index: Int) { p2lPlay.invokeExact(rig, index) }
		override fun meshCount(rig: MemorySegment): Int = p2lMeshCount.invokeExact(rig) as Int
		override fun meshId(rig: MemorySegment, index: Int): String? = (p2lMeshId.invokeExact(rig, index) as MemorySegment).readCStringOrNull()
		override fun meshVertexCount(rig: MemorySegment, index: Int): Int = p2lMeshVertexCount.invokeExact(rig, index) as Int
		override fun meshVertices(rig: MemorySegment, index: Int): MemorySegment = p2lMeshVertices.invokeExact(rig, index) as MemorySegment
		override fun meshOpacity(rig: MemorySegment, index: Int): Float = p2lMeshOpacity.invokeExact(rig, index) as Float
		override fun meshDrawOrder(rig: MemorySegment, index: Int): Float = p2lMeshDrawOrder.invokeExact(rig, index) as Float
		override fun renderOrder(rig: MemorySegment, out: MemorySegment, capacity: Int): Int = p2lRenderOrder.invokeExact(rig, out, capacity) as Int
		override fun canvas(rig: MemorySegment, width: MemorySegment, height: MemorySegment) { p2lCanvas.invokeExact(rig, width, height) }
		override fun parameterRange(rig: MemorySegment, index: Int, min: MemorySegment, max: MemorySegment, defaultValue: MemorySegment): Byte =
			p2lParameterRange.invokeExact(rig, index, min, max, defaultValue) as Byte
		override fun parameterCurrent(rig: MemorySegment): MemorySegment = p2lParameterCurrent.invokeExact(rig) as MemorySegment
		override fun behaviors(rig: MemorySegment, flags: Int) { p2lBehaviors.invokeExact(rig, flags) }
		override fun meshUvs(rig: MemorySegment, index: Int): MemorySegment = p2lMeshUvs.invokeExact(rig, index) as MemorySegment
		override fun meshIndices(rig: MemorySegment, index: Int, count: MemorySegment): MemorySegment =
			p2lMeshIndices.invokeExact(rig, index, count) as MemorySegment
		override fun meshTexture(rig: MemorySegment, index: Int): Int = p2lMeshTexture.invokeExact(rig, index) as Int
		override fun meshBlend(rig: MemorySegment, index: Int, culling: MemorySegment): Int = p2lMeshBlend.invokeExact(rig, index, culling) as Int
		override fun meshMasks(rig: MemorySegment, index: Int, out: MemorySegment, capacity: Int, inverted: MemorySegment): Int =
			p2lMeshMasks.invokeExact(rig, index, out, capacity, inverted) as Int
		override fun meshColors(rig: MemorySegment, index: Int, multiply: MemorySegment, screen: MemorySegment) {
			p2lMeshColors.invokeExact(rig, index, multiply, screen)
		}
		override fun meshAlphaBlend(rig: MemorySegment, index: Int): Int = p2lMeshAlphaBlend.invokeExact(rig, index) as Int
		override fun renderCommands(rig: MemorySegment, out: MemorySegment, capacity: Int): Int = p2lRenderCommands.invokeExact(rig, out, capacity) as Int
		override fun partCount(rig: MemorySegment): Int = p2lPartCount.invokeExact(rig) as Int
		override fun partId(rig: MemorySegment, index: Int): String? = (p2lPartId.invokeExact(rig, index) as MemorySegment).readCStringOrNull()
		override fun partGroup(rig: MemorySegment, index: Int, blend: MemorySegment, alphaBlend: MemorySegment, invertMask: MemorySegment): Int =
			p2lPartGroup.invokeExact(rig, index, blend, alphaBlend, invertMask) as Int
		override fun partMasks(rig: MemorySegment, index: Int, out: MemorySegment, capacity: Int): Int =
			p2lPartMasks.invokeExact(rig, index, out, capacity) as Int
		override fun partComposite(rig: MemorySegment, index: Int, opacity: MemorySegment, multiply: MemorySegment, screen: MemorySegment): Byte =
			p2lPartComposite.invokeExact(rig, index, opacity, multiply, screen) as Byte
		override fun advancedAvailable(rig: MemorySegment): Int = p2lAdvancedAvailable.invokeExact(rig) as Int
		override fun setAdvanced(rig: MemorySegment, features: Int): Int = p2lSetAdvanced.invokeExact(rig, features) as Int
		override fun simReset(rig: MemorySegment) { p2lSimReset.invokeExact(rig) }
	}

	/** The library's build version, `major.minor.patch`. */
	public val version: String get() = native.version()

	/** The ABI the library implements, `major shl 16 or minor`. */
	public val abiVersion: Int get() = native.abiVersion()

	/** Loads a compiled rig; throws [IllegalArgumentException] with the runtime's message when it is invalid. */
	public fun load(bytes: ByteArray): Rig = Arena.ofConfined().use { arena ->
		val data = arena.allocateFrom(BYTE, *bytes)
		val error = arena.allocate(512L)
		val handle = native.rigLoad(data, bytes.size.toLong(), error, 512L)
		if (handle == MemorySegment.NULL) {
			throw IllegalArgumentException(error.getString(0, Charsets.UTF_8))
		}
		Rig(handle)
	}

	public fun load(ir: RigIR): Rig = load(encodeIr(ir))

	/** Reads a model once; instances share its immutable data and fitted skinning, with independent poses and simulation. */
	public fun loadModel(bytes: ByteArray): Model = Arena.ofConfined().use { arena ->
		val data = arena.allocateFrom(BYTE, *bytes)
		val error = arena.allocate(512L)
		val handle = native.modelLoad(data, bytes.size.toLong(), 0, error, 512L)
		if (handle == MemorySegment.NULL) {
			throw IllegalArgumentException(error.getString(0, Charsets.UTF_8))
		}
		Model(handle)
	}

	public inner class Model internal constructor(private var handle: MemorySegment?) : AutoCloseable {
		@Synchronized public fun createRig(): Rig = Arena.ofConfined().use { arena ->
			val error = arena.allocate(512L)
			val rig = native.rigCreate(checkNotNull(handle) { "The model is closed" }, error, 512L)
			if (rig == MemorySegment.NULL) {
				throw IllegalArgumentException(error.getString(0, Charsets.UTF_8))
			}
			Rig(rig)
		}

		@Synchronized override fun close() {
			handle?.let(native::modelFree)
			handle = null
		}
	}

	private class ThreadScratch {
		private val fixedArena: Arena = Arena.ofAuto()
		val multiply: MemorySegment = fixedArena.allocate(FLOAT, 3L)
		val screen: MemorySegment = fixedArena.allocate(FLOAT, 3L)
		val opacity: MemorySegment = fixedArena.allocate(FLOAT)
		var ints: MemorySegment = MemorySegment.NULL
		var intsCapacity: Int = 0

		fun ensureInts(minSize: Int): MemorySegment {
			if (intsCapacity < minSize) {
				val next = maxOf(minSize, 256)
				ints = Arena.ofAuto().allocate(INT, next.toLong())
				intsCapacity = next
			}
			return ints
		}
	}

	/** One loaded rig. Not thread-safe; [close] frees it. */
	public inner class Rig internal constructor(private var handle: MemorySegment?) : AutoCloseable {
		private fun h(): MemorySegment = checkNotNull(handle) { "The rig is closed" }

		public val parameterIds: List<String> = List(native.parameterCount(h())) { native.parameterId(h(), it)!! }
		public val meshIds: List<String> = List(native.meshCount(h())) { native.meshId(h(), it)!! }
		public val clipIds: List<String> = List(native.clipCount(h())) { native.clipId(h(), it)!! }
		public val partIds: List<String> = List(native.partCount(h())) { native.partId(h(), it)!! }
		private val parameterIndex = parameterIds.withIndex().associate { it.value to it.index }
		private val parameterValuesSegment: MemorySegment = native.parameterValues(h()).reinterpret(parameterIds.size.toLong() * 4L)
		private val meshVertexCounts: IntArray = IntArray(meshIds.size) { native.meshVertexCount(h(), it) }
		private val vertexBufferAddresses: LongArray = LongArray(meshIds.size)
		private val vertexBuffers: Array<ByteBuffer?> = arrayOfNulls(meshIds.size)
		private val cachedAdvancedAvailable: Int = native.advancedAvailable(h())

		/** The values the next update reads and writes, one per parameter. */
		public var values: FloatArray
			get() {
				h()
				return parameterValuesSegment.toArray(FLOAT)
			}
			set(value) {
				h()
				require(value.size == parameterIds.size) { "One value per parameter" }
				if (value.isNotEmpty()) MemorySegment.copy(value, 0, parameterValuesSegment, FLOAT, 0, value.size)
			}

		/** Sets the named parameters, leaving the others as they are. */
		public fun set(parameters: Map<String, Float>) {
			val v = values
			for ((id, value) in parameters) parameterIndex[id]?.let { v[it] = value }
			values = v
		}

		/** Why a call panicked inside the runtime, after which the rig answers nothing; null while it works. */
		public val failure: String? get() = native.rigFailure(h())

		/** Deforms the rig at [values]; throws [IllegalStateException] when the runtime fails on it. */
		public fun evaluate() {
			native.evaluate(h())
			checkWorking()
		}

		/** Advances clips and physics by [dt] seconds, then evaluates; throws as [evaluate] does. */
		public fun update(dt: Float) {
			native.update(h(), dt)
			checkWorking()
		}

		/** Advances only live simulation over the host's complete pose; motion and physics are already composed by the host. */
		public fun updateSimulation(dt: Float) {
			native.updateStages(h(), dt, 32) // P2L_STAGE_SIM
			checkWorking()
		}

		private fun checkWorking() {
			failure?.let { throw IllegalStateException("The PSD2Live runtime failed: $it") }
		}

		public fun resetPhysics(): Unit = native.physicsReset(h())

		/** Starts a clip by id, or stops with null. */
		public fun play(clip: String?) {
			native.play(h(), clip?.let { id -> clipIds.indexOf(id).also { require(it >= 0) { "Unknown clip: $id" } } } ?: -1)
		}

		/** Mesh [index]'s vertices from the last evaluation, canvas pixels with y down. */
		public fun vertices(index: Int): FloatArray {
			val count = meshVertexCounts[index]
			if (count == 0) return FloatArray(0)
			val ptr = native.meshVertices(h(), index)
			if (ptr == MemorySegment.NULL) return FloatArray(0)
			return ptr.reinterpret(count.toLong() * 8L).toArray(FLOAT)
		}

		/**
		 * Native address of mesh [index]'s vertex buffer (`count * 8` bytes, native float pairs), or `0L` when empty.
		 * Avoids `ByteBuffer` wrapping on hot GPU upload paths.
		 */
		public fun verticesAddress(index: Int): Long {
			if (meshVertexCounts[index] == 0) return 0L
			return native.meshVertices(h(), index).address()
		}

		/**
		 * Mesh [index]'s vertices from the last evaluation as a view of the runtime's own memory (canvas pixels,
		 * y down, native byte order), valid until the next evaluation; null for a mesh without vertices.
		 */
		public fun verticesBuffer(index: Int): ByteBuffer? {
			val count = meshVertexCounts[index]
			if (count == 0) return null
			val ptr = native.meshVertices(h(), index)
			val address = ptr.address()
			if (address == 0L) return null
			val cached = vertexBuffers[index]
			if (cached != null && vertexBufferAddresses[index] == address) {
				cached.clear()
				return cached
			}
			val buf = ptr.reinterpret(count.toLong() * 8L).asByteBuffer().order(ByteOrder.nativeOrder())
			vertexBufferAddresses[index] = address
			vertexBuffers[index] = buf
			return buf
		}

		public fun opacity(index: Int): Float = native.meshOpacity(h(), index)
		public fun drawOrder(index: Int): Float = native.meshDrawOrder(h(), index)

		/** Mesh indices back to front. */
		public fun renderOrder(): IntArray {
			val rig = h()
			val n = native.renderOrder(rig, MemorySegment.NULL, 0)
			if (n <= 0) return IntArray(0)
			val scratch = threadScratch.get().ensureInts(n)
			native.renderOrder(rig, scratch, n)
			return IntArray(n).also { MemorySegment.copy(scratch, INT, 0, it, 0, n) }
		}

		/**
		 * [renderOrder] with isolated groups kept: a mesh index, [beginGroup] of a part opening its isolated group,
		 * [END_GROUP] closing it (`p2l_render_commands`).
		 */
		public fun renderCommands(): IntArray {
			val rig = h()
			val n = native.renderCommands(rig, MemorySegment.NULL, 0)
			if (n <= 0) return IntArray(0)
			val scratch = threadScratch.get().ensureInts(n)
			native.renderCommands(rig, scratch, n)
			return IntArray(n).also { MemorySegment.copy(scratch, INT, 0, it, 0, n) }
		}

		/** Writes [renderCommands] into [out] when it fits and returns the total command count needed. */
		public fun renderCommandsInto(out: IntArray): Int {
			val rig = h()
			if (out.isEmpty()) return native.renderCommands(rig, MemorySegment.NULL, 0)
			val scratch = threadScratch.get().ensureInts(out.size)
			val count = native.renderCommands(rig, scratch, out.size)
			val toCopy = minOf(count, out.size)
			if (toCopy > 0) MemorySegment.copy(scratch, INT, 0, out, 0, toCopy)
			return count
		}

		/** The canvas size in pixels. */
		public val canvas: Pair<Float, Float> = Arena.ofConfined().use { arena ->
			val w = arena.allocate(FLOAT)
			val hh = arena.allocate(FLOAT)
			native.canvas(h(), w, hh)
			w.get(FLOAT, 0) to hh.get(FLOAT, 0)
		}

		/** Each parameter's default, in [parameterIds] order. */
		public val defaults: FloatArray = Arena.ofConfined().use { arena ->
			val d = arena.allocate(FLOAT)
			FloatArray(parameterIds.size) { i ->
				native.parameterRange(h(), i, MemorySegment.NULL, MemorySegment.NULL, d)
				d.get(FLOAT, 0)
			}
		}

		/** The values the last evaluation used, after clips, behaviors, physics and simulation. */
		public val current: FloatArray
			get() {
				val ptr = native.parameterCurrent(h())
				if (ptr == MemorySegment.NULL) return values
				return ptr.reinterpret(parameterIds.size.toLong() * 4L).toArray(FLOAT)
			}

		/** Copies [current] into [out] without allocating; returns the number of values copied. */
		public fun copyCurrentInto(out: FloatArray): Int {
			val count = minOf(out.size, parameterIds.size)
			if (count == 0) return 0
			val ptr = native.parameterCurrent(h())
			val seg = if (ptr == MemorySegment.NULL) parameterValuesSegment else ptr.reinterpret(count.toLong() * 4L)
			MemorySegment.copy(seg, FLOAT, 0L, out, 0, count)
			return count
		}

		/** Switches the runtime's own behaviors (1 blink, 2 breathing, 4 gaze, 8 lip sync); blinking and breathing start on. */
		public fun behaviors(flags: Int): Unit = native.behaviors(h(), flags)

		/** The advanced features the file offers (1 skin, 2 exact links, 4 simulation, 8 collision). */
		public val advancedAvailable: Int get() = cachedAdvancedAvailable

		/** Turns advanced [features] on, the rest off; returns those now on. */
		public fun setAdvanced(features: Int): Int {
			val enabled = native.setAdvanced(h(), features)
			checkWorking()
			return enabled
		}

		public fun resetSimulation(): Unit = native.simReset(h())

		/** Mesh [index]'s static drawing data: texture coordinates (v down), triangles and how it draws. */
		public fun mesh(index: Int): Mesh = Arena.ofConfined().use { arena ->
			val vertices = native.meshVertexCount(h(), index)
			val countSeg = arena.allocate(INT)
			val indicesPtr = native.meshIndices(h(), index, countSeg)
			val indexCount = countSeg.get(INT, 0)
			val indices = if (indicesPtr == MemorySegment.NULL || indexCount <= 0) IntArray(0)
				else indicesPtr.reinterpret(indexCount.toLong() * 4L).toArray(INT)
			val cullingSeg = arena.allocate(BYTE)
			val blend = native.meshBlend(h(), index, cullingSeg)
			val invertedSeg = arena.allocate(BYTE)
			val maskCount = native.meshMasks(h(), index, MemorySegment.NULL, 0, MemorySegment.NULL)
			val masks = if (maskCount > 0) {
				val out = arena.allocate(INT, maskCount.toLong())
				native.meshMasks(h(), index, out, maskCount, invertedSeg)
				out.toArray(INT)
			} else {
				native.meshMasks(h(), index, MemorySegment.NULL, 0, invertedSeg)
				IntArray(0)
			}
			val uvs = if (vertices == 0) FloatArray(0) else {
				val uvsPtr = native.meshUvs(h(), index)
				if (uvsPtr == MemorySegment.NULL) FloatArray(0)
				else uvsPtr.reinterpret(vertices.toLong() * 8L).toArray(FLOAT)
			}
			Mesh(
				uvs = uvs,
				indices = indices,
				texture = native.meshTexture(h(), index),
				blend = blend,
				culling = cullingSeg.get(BYTE, 0).toInt() != 0,
				masks = masks,
				invertMask = invertedSeg.get(BYTE, 0).toInt() != 0,
				alphaBlend = native.meshAlphaBlend(h(), index),
			)
		}

		/** Mesh [index]'s multiply and screen colors from the last evaluation, RGB each, into [multiply] and [screen]. */
		public fun colors(index: Int, multiply: FloatArray, screen: FloatArray) {
			val scratch = threadScratch.get()
			native.meshColors(h(), index, scratch.multiply, scratch.screen)
			multiply[0] = scratch.multiply.get(FLOAT, 0L)
			multiply[1] = scratch.multiply.get(FLOAT, 4L)
			multiply[2] = scratch.multiply.get(FLOAT, 8L)
			screen[0] = scratch.screen.get(FLOAT, 0L)
			screen[1] = scratch.screen.get(FLOAT, 4L)
			screen[2] = scratch.screen.get(FLOAT, 8L)
		}

		/** Part [index]'s static grouping: how it groups its meshes and how its isolated group composites. */
		public fun part(index: Int): Part = Arena.ofConfined().use { arena ->
			val blendSeg = arena.allocate(INT)
			val alphaBlendSeg = arena.allocate(INT)
			val invertSeg = arena.allocate(BYTE)
			val group = native.partGroup(h(), index, blendSeg, alphaBlendSeg, invertSeg)
			val maskCount = native.partMasks(h(), index, MemorySegment.NULL, 0)
			val masks = if (maskCount > 0) {
				val out = arena.allocate(INT, maskCount.toLong())
				native.partMasks(h(), index, out, maskCount)
				out.toArray(INT)
			} else IntArray(0)
			Part(
				group = group,
				blend = blendSeg.get(INT, 0),
				alphaBlend = alphaBlendSeg.get(INT, 0),
				invertMask = invertSeg.get(BYTE, 0).toInt() != 0,
				masks = masks,
			)
		}

		/**
		 * Part [index]'s isolated group at the last evaluation: its multiply and screen colors, RGB each, into
		 * [multiply] and [screen]; returns its opacity, NaN when there is no such part.
		 */
		public fun partComposite(index: Int, multiply: FloatArray, screen: FloatArray): Float {
			val scratch = threadScratch.get()
			val ok = native.partComposite(h(), index, scratch.opacity, scratch.multiply, scratch.screen).toInt() != 0
			if (!ok) return Float.NaN
			multiply[0] = scratch.multiply.get(FLOAT, 0L)
			multiply[1] = scratch.multiply.get(FLOAT, 4L)
			multiply[2] = scratch.multiply.get(FLOAT, 8L)
			screen[0] = scratch.screen.get(FLOAT, 0L)
			screen[1] = scratch.screen.get(FLOAT, 4L)
			screen[2] = scratch.screen.get(FLOAT, 8L)
			return scratch.opacity.get(FLOAT, 0L)
		}

		override fun close() {
			handle?.let(native::rigFree)
			handle = null
		}
	}

	/**
	 * How a mesh draws: [blend] is 0 normal, 1 add, 2 multiply as Cubism draws them, 3 to 17 the extended modes
	 * (`p2l_mesh_blend`), [alphaBlend] 0 over, 1 atop, 2 out, 3 conjoint over, 4 disjoint over
	 * (`p2l_mesh_alpha_blend`); [masks] are the meshes that clip it, outside them when [invertMask].
	 */
	public class Mesh(
		public val uvs: FloatArray, public val indices: IntArray, public val texture: Int, public val blend: Int,
		public val culling: Boolean, public val masks: IntArray, public val invertMask: Boolean,
		public val alphaBlend: Int = 0,
	)

	/**
	 * How a part groups its meshes ([group]: [GROUP_PASS_THROUGH], [GROUP_SORTED] or [GROUP_ISOLATED]) and how its
	 * isolated group composites: blend modes as a mesh's, and the meshes masking it (the masking parts' included),
	 * outside them when [invertMask] (`p2l_part_group`, `p2l_part_masks`).
	 */
	public class Part(
		public val group: Int, public val blend: Int, public val alphaBlend: Int, public val invertMask: Boolean,
		public val masks: IntArray,
	)

	public companion object {
		private val threadScratch = ThreadLocal.withInitial(::ThreadScratch)
		private val ADDRESS = ValueLayout.ADDRESS
		private val BYTE = ValueLayout.JAVA_BYTE
		private val INT = ValueLayout.JAVA_INT
		private val LONG = ValueLayout.JAVA_LONG
		private val FLOAT = ValueLayout.JAVA_FLOAT

		private fun MemorySegment.readCStringOrNull(): String? =
			if (this == MemorySegment.NULL) null else reinterpret(Long.MAX_VALUE).getString(0, Charsets.UTF_8)

		public const val GROUP_PASS_THROUGH: Int = 0
		public const val GROUP_SORTED: Int = 1
		public const val GROUP_ISOLATED: Int = 2

		/** The render command closing an isolated group ([Rig.renderCommands]). */
		public const val END_GROUP: Int = -1

		/** The render command opening the isolated group of [part]. */
		public fun beginGroup(part: Int): Int = -2 - part

		/** The part whose group [command] opens, or -1 for a mesh or a group's end. */
		public fun groupPart(command: Int): Int = if (command <= -2) -2 - command else -1

		private val name = System.mapLibraryName("p2l_runtime")

		/** The native library file, or null when none is configured or found. */
		public fun locate(): File? {
			System.getProperty("psd2live.runtime.library")?.let { return File(it).takeIf(File::isFile) }
			System.getenv("PSD2LIVE_RUNTIME")?.takeIf { it.isNotBlank() }?.let { File(it) }?.let { f ->
				return if (f.isDirectory) File(f, name).takeIf(File::isFile) else f.takeIf(File::isFile)
			}
			System.getProperty("psd2live.runtime.dir")?.let { File(it, name) }?.takeIf(File::isFile)?.let { return it }
			// A packaged app keeps it among its resources.
			System.getProperty("compose.application.resources.dir")?.let { File(it, name) }?.takeIf(File::isFile)?.let { return it }
			return System.getProperty("java.library.path").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
				.map { File(it, name) }.firstOrNull(File::isFile)
		}

		/** The ABI these bindings need: the same major version and at least this minor one. */
		public const val ABI_MAJOR: Int = 1
		public const val ABI_MINOR: Int = 1

		internal val REQUIRED_SYMBOLS: List<String> = listOf(
			"p2l_rig_load",
			"p2l_rig_free",
			"p2l_model_load",
			"p2l_model_free",
			"p2l_rig_create",
			"p2l_rig_failure",
			"p2l_version",
			"p2l_abi_version",
			"p2l_parameter_count",
			"p2l_parameter_id",
			"p2l_parameter_values",
			"p2l_evaluate",
			"p2l_update",
			"p2l_update_stages",
			"p2l_physics_reset",
			"p2l_clip_count",
			"p2l_clip_id",
			"p2l_play",
			"p2l_mesh_count",
			"p2l_mesh_id",
			"p2l_mesh_vertex_count",
			"p2l_mesh_vertices",
			"p2l_mesh_opacity",
			"p2l_mesh_draw_order",
			"p2l_render_order",
			"p2l_canvas",
			"p2l_parameter_range",
			"p2l_parameter_current",
			"p2l_behaviors",
			"p2l_mesh_uvs",
			"p2l_mesh_indices",
			"p2l_mesh_texture",
			"p2l_mesh_blend",
			"p2l_mesh_masks",
			"p2l_mesh_colors",
			"p2l_mesh_alpha_blend",
			"p2l_render_commands",
			"p2l_part_count",
			"p2l_part_id",
			"p2l_part_group",
			"p2l_part_masks",
			"p2l_part_composite",
			"p2l_advanced_available",
			"p2l_set_advanced",
			"p2l_sim_reset",
		)

		internal fun isCompatibleAbi(abi: Int): Boolean =
			(abi ushr 16) == ABI_MAJOR && (abi and 0xffff) >= ABI_MINOR

		internal fun validateLookup(lookup: SymbolLookup, readAbi: (MemorySegment) -> Int = ::readAbiVersion): Boolean {
			val abiSymbol = lookup.find("p2l_abi_version").orElse(null) ?: return false
			val abi = readAbi(abiSymbol)
			if (!isCompatibleAbi(abi)) return false
			for (symbol in REQUIRED_SYMBOLS) {
				if (lookup.find(symbol).isEmpty) return false
			}
			return true
		}

		private fun readAbiVersion(symbol: MemorySegment): Int =
			Linker.nativeLinker().downcallHandle(symbol, FunctionDescriptor.of(INT), Linker.Option.critical(false)).invokeExact() as Int

		private val loadLock = Any()
		@Volatile private var pendingPrimaryLookup: SymbolLookup? = null
		private var primaryPath: String? = null
		private val extraLibraries = ConcurrentHashMap<String, Bindings>()

		/**
		 * The runtime from [library] (or [locate]d), or null when there is none or its ABI does not match the
		 * bindings' (a library without `p2l_abi_version` predates ABI 1.0).
		 */
		public fun load(library: File? = locate()): P2lRuntime? {
			library ?: return null
			val canonical = library.canonicalPath
			val bindings: Bindings = try {
				synchronized(loadLock) {
					if (primaryPath == null) {
						val lookup = SymbolLookup.libraryLookup(library.toPath(), Arena.global())
						if (!validateLookup(lookup)) return null
						pendingPrimaryLookup = lookup
						try {
							val primary = PrimaryBindings
							primaryPath = canonical
							primary
						} finally {
							pendingPrimaryLookup = null
						}
					} else if (primaryPath == canonical) {
						PrimaryBindings
					} else {
						extraLibraries[canonical] ?: run {
							val lookup = SymbolLookup.libraryLookup(library.toPath(), Arena.global())
							if (!validateLookup(lookup)) return null
							InstanceBindings(lookup).also { extraLibraries[canonical] = it }
						}
					}
				}
			} catch (_: UnsatisfiedLinkError) {
				return null
			} catch (_: LinkageError) {
				return null
			} catch (_: IllegalArgumentException) {
				return null
			}
			val runtime = P2lRuntime(bindings)
			val abi = try {
				runtime.abiVersion
			} catch (_: UnsatisfiedLinkError) {
				return null
			} catch (_: LinkageError) {
				return null
			}
			return runtime.takeIf { isCompatibleAbi(abi) }
		}

		private val encoder: RuntimeRigEncoder? by lazy {
			ServiceLoader.load(RuntimeRigEncoder::class.java).firstOrNull()
		}

		private fun encodeIr(ir: RigIR): ByteArray =
			(encoder ?: error("No RuntimeRigEncoder provider found on classpath (missing :targets:runtime)")).encode(ir)
	}
}

/** Encodes a [RigIR] to `.p2lrt` bytes for [P2lRuntime.load]; provided by `:targets:runtime` via [ServiceLoader]. */
public fun interface RuntimeRigEncoder {
	public fun encode(ir: RigIR): ByteArray
}

/** Deforms rigs with the native runtime, as a target bakes them; poses match the editor's evaluator. */
public class NativeGeometryEvaluator(private val runtime: P2lRuntime) : GeometryEvaluator {
	override fun open(ir: RigIR): GeometrySession {
		val rig = runtime.load(ir)
		val defaults = FloatArray(ir.parameters.size) { ir.parameters[it].default }
		val index = rig.parameterIds.withIndex().associate { it.value to it.index }
		return object : GeometrySession {
			override fun evaluate(parameters: Map<String, Float>): PoseGeometry {
				val values = defaults.copyOf()
				for ((id, v) in parameters) index[id]?.let { values[it] = v }
				rig.values = values
				rig.evaluate()
				val ids = rig.meshIds
				val multiply = HashMap<String, FloatArray>()
				val screen = HashMap<String, FloatArray>()
				for (index in ids.indices) {
					val m = FloatArray(3); val s = FloatArray(3)
					rig.colors(index, m, s)
					if (m[0] != 1f || m[1] != 1f || m[2] != 1f) multiply[ids[index]] = m
					if (s[0] != 0f || s[1] != 0f || s[2] != 0f) screen[ids[index]] = s
				}
				return PoseGeometry(
					ids.indices.associate { ids[it] to rig.vertices(it) },
					ids.indices.associate { ids[it] to rig.opacity(it) },
					ids.indices.associate { ids[it] to rig.drawOrder(it) },
					multiply, screen)
			}

			override fun close() = rig.close()
		}
	}
}
