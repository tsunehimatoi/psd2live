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
import java.nio.file.Path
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

		// Optional ABI 1.2..1.5 extensions (graceful fallbacks when running against an older 1.1+ library)
		fun cubismHostEnabled(): Boolean
		fun setCubismCore(libraryPath: MemorySegment, error: MemorySegment, errorCapacity: Long): Boolean
		fun cubismCoreVersion(): Int
		fun rigLoadFile(filePath: MemorySegment, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun modelLoadFile(filePath: MemorySegment, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun modelKind(rig: MemorySegment): Int
		fun mocVersion(rig: MemorySegment): Int
		fun settled(rig: MemorySegment): Boolean
		fun meshChanges(rig: MemorySegment, index: Int): Int
		fun partDrawOrder(rig: MemorySegment, index: Int): Float
		fun setParameterOverride(rig: MemorySegment, index: Int, value: Float, weight: Float): Boolean
		fun clearParameterOverrides(rig: MemorySegment)
		fun lookAt(rig: MemorySegment, x: Float, y: Float)
		fun lipSync(rig: MemorySegment, level: Float)
		fun expressionCount(rig: MemorySegment): Int
		fun expressionId(rig: MemorySegment, index: Int): String?
		fun expression(rig: MemorySegment, index: Int)
		fun clipGroup(rig: MemorySegment, index: Int): String?
		fun groupClipCount(rig: MemorySegment, group: MemorySegment): Int
		fun groupClip(rig: MemorySegment, group: MemorySegment, entry: Int): Int
		fun playLayer(rig: MemorySegment, layer: Int, index: Int, priority: Int): Boolean
		fun clipFinished(rig: MemorySegment): Boolean
		fun physicsStabilize(rig: MemorySegment)
		fun render(rig: MemorySegment, rgba: MemorySegment, width: Int, height: Int, transform: MemorySegment, flags: Int): Boolean
		fun renderTexture(rig: MemorySegment, page: Int, rgba: MemorySegment, width: Int, height: Int): Boolean
		fun textureCount(rig: MemorySegment): Int
		fun texturePng(rig: MemorySegment, index: Int, len: MemorySegment, width: MemorySegment, height: MemorySegment): MemorySegment

		// Optional ABI 1.6 interactive extensions (depth-ordered touch, soft cloth grab, wind/force, logic graph, surfaces, telemetry)
		fun physicsWind(rig: MemorySegment, x: Float, y: Float)
		fun simWind(rig: MemorySegment, x: Float, y: Float)
		fun injectExternalForce(rig: MemorySegment, ax: Float, ay: Float, ix: Float, iy: Float)
		fun simGrabBegin(rig: MemorySegment, x: Float, y: Float, radius: Float, compliance: Float, maxForce: Float): Int
		fun simGrabMove(rig: MemorySegment, grabId: Int, x: Float, y: Float): Boolean
		fun simGrabEnd(rig: MemorySegment, grabId: Int): Boolean
		fun simGrabTension(rig: MemorySegment, grabId: Int): Float
		fun simColliders(rig: MemorySegment, out: MemorySegment, capacity: Int): Int
		fun hitAreaCount(rig: MemorySegment): Int
		fun hitAreaId(rig: MemorySegment, index: Int): String?
		fun hitAreaName(rig: MemorySegment, index: Int): String?
		fun hitTestEx(rig: MemorySegment, x: Float, y: Float, flags: Int, hitArea: MemorySegment, mesh: MemorySegment, u: MemorySegment, v: MemorySegment, occluded: MemorySegment): Boolean
		fun meshTouchPolicy(rig: MemorySegment, index: Int): Int
		fun meshBounds(rig: MemorySegment, index: Int, minX: MemorySegment, minY: MemorySegment, maxX: MemorySegment, maxY: MemorySegment): Boolean
		fun occupiedRects(rig: MemorySegment, out: MemorySegment, capacity: Int, maxRects: Int): Int
		fun graphInputCount(rig: MemorySegment): Int
		fun graphInputName(rig: MemorySegment, index: Int): String?
		fun graphInputIndex(rig: MemorySegment, name: MemorySegment): Int
		fun graphSetInput(rig: MemorySegment, index: Int, value: Float): Boolean
		fun graphInput(rig: MemorySegment, index: Int): Float
		fun stateMachineCount(rig: MemorySegment): Int
		fun stateMachineId(rig: MemorySegment, index: Int): String?
		fun stateMachineState(rig: MemorySegment, index: Int): Int
		fun stateMachineStateId(rig: MemorySegment, sm: Int, state: Int): String?
		fun surfaceCount(rig: MemorySegment): Int
		fun surfaceId(rig: MemorySegment, index: Int): String?
		fun surfaceMesh(rig: MemorySegment, index: Int): Int
		fun surfaceScreenToUv(rig: MemorySegment, index: Int, x: Float, y: Float, hitFlags: Int, u: MemorySegment, v: MemorySegment): Boolean
		fun frameTelemetry(rig: MemorySegment, settled: MemorySegment, nextWakeupMs: MemorySegment, minX: MemorySegment, minY: MemorySegment, maxX: MemorySegment, maxY: MemorySegment): Boolean

		// Optional ABI 1.7 native multi-platform GPU renderer (Metal, Direct3D 12, and reference software backend)
		fun gpuSupported(): Boolean
		fun gpuProbeSkikoMetal(metalDeviceObj: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean
		fun gpuProbeSkikoD3d12(directXDevicePtr: Long, expectedHwnd: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean
		fun gpuEnableSkikoD3d12Tearing(directXDevicePtr: Long, expectedHwnd: Long): Boolean
		fun gpuCreateMetal(mtlDevice: Long, mtlQueue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun gpuCreateD3d12(d3d12Device: Long, d3d12Queue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun gpuCreateOpenGlCurrent(isGles: Boolean, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun gpuCreateSoftware(): MemorySegment
		fun gpuDestroy(gpu: MemorySegment)
		fun gpuBackend(gpu: MemorySegment): Int
		fun gpuAdapterName(gpu: MemorySegment): String?
		fun gpuUploadTexture(gpu: MemorySegment, pixels: MemorySegment, width: Int, height: Int, format: Int, mipmaps: Boolean, filtering: Int): Int
		fun gpuUpdateTexture(gpu: MemorySegment, textureId: Int, x: Int, y: Int, width: Int, height: Int, pixels: MemorySegment, format: Int): Boolean
		fun gpuSetTextureFiltering(gpu: MemorySegment, textureId: Int, filtering: Int): Boolean
		fun gpuFreeTexture(gpu: MemorySegment, textureId: Int)
		fun gpuSyncMesh(gpu: MemorySegment, meshId: Int, positions: MemorySegment, positionFloats: Int, uvs: MemorySegment, uvFloats: Int, indices: MemorySegment, indexCount: Int): Boolean
		fun gpuFreeMesh(gpu: MemorySegment, meshId: Int)
		fun gpuTargetCreate(gpu: MemorySegment): MemorySegment
		fun gpuTargetEnsure(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, samples: Int, scale: Int, outNativeTex: MemorySegment, outCapW: MemorySegment, outCapH: MemorySegment, outFormat: MemorySegment): Boolean
		fun gpuTargetGlFramebuffer(target: MemorySegment): Int
		fun gpuTargetNotifyState(gpu: MemorySegment, target: MemorySegment, nativeState: Int)
		fun gpuTargetReadPixels(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, outRgbaPremul: MemorySegment): Boolean
		fun gpuTargetDestroy(gpu: MemorySegment, target: MemorySegment)
		fun gpuDrawRig(gpu: MemorySegment, target: MemorySegment, rig: MemorySegment, pageTextures: MemorySegment, pageCount: Int, width: Int, height: Int, scale: Float, offsetX: Float, offsetY: Float): Boolean
		fun gpuDrawCanvasScene(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, pixelTransform: MemorySegment, commands: MemorySegment, commandWords: Long): Boolean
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

		private fun optional(name: String, descriptor: FunctionDescriptor, critical: Boolean = false): MethodHandle? {
			val symbol = lookup.find(name).orElse(null) ?: return null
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

		private val p2lCubismHostEnabled = optional("p2l_cubism_host_enabled", FunctionDescriptor.of(BYTE), critical = true)
		private val p2lSetCubismCore = optional("p2l_set_cubism_core", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, LONG))
		private val p2lCubismCoreVersion = optional("p2l_cubism_core_version", FunctionDescriptor.of(INT))
		private val p2lRigLoadFile = optional("p2l_rig_load_file", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS, LONG))
		private val p2lModelLoadFile = optional("p2l_model_load_file", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS, LONG))
		private val p2lModelKind = optional("p2l_model_kind", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lMocVersion = optional("p2l_moc_version", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lSettled = optional("p2l_settled", FunctionDescriptor.of(BYTE, ADDRESS), critical = true)
		private val p2lMeshChanges = optional("p2l_mesh_changes", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lPartDrawOrder = optional("p2l_part_draw_order", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lSetParameterOverride = optional("p2l_set_parameter_override", FunctionDescriptor.of(BYTE, ADDRESS, INT, FLOAT, FLOAT), critical = true)
		private val p2lClearParameterOverrides = optional("p2l_clear_parameter_overrides", FunctionDescriptor.ofVoid(ADDRESS), critical = true)
		private val p2lLookAt = optional("p2l_look_at", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, FLOAT), critical = true)
		private val p2lLipSync = optional("p2l_lip_sync", FunctionDescriptor.ofVoid(ADDRESS, FLOAT), critical = true)
		private val p2lExpressionCount = optional("p2l_expression_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lExpressionId = optional("p2l_expression_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lExpression = optional("p2l_expression", FunctionDescriptor.ofVoid(ADDRESS, INT), critical = true)
		private val p2lClipGroup = optional("p2l_clip_group", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lGroupClipCount = optional("p2l_group_clip_count", FunctionDescriptor.of(INT, ADDRESS, ADDRESS), critical = true)
		private val p2lGroupClip = optional("p2l_group_clip", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT), critical = true)
		private val p2lPlayLayer = optional("p2l_play_layer", FunctionDescriptor.of(BYTE, ADDRESS, INT, INT, INT), critical = true)
		private val p2lClipFinished = optional("p2l_clip_finished", FunctionDescriptor.of(BYTE, ADDRESS), critical = true)
		private val p2lPhysicsStabilize = optional("p2l_physics_stabilize", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lRender = optional("p2l_render", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, INT, INT, ADDRESS, INT))
		private val p2lRenderTexture = optional("p2l_render_texture", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, INT, INT))
		private val p2lTextureCount = optional("p2l_texture_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lTexturePng = optional("p2l_texture_png", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lPhysicsWind = optional("p2l_physics_wind", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, FLOAT), critical = true)
		private val p2lSimWind = optional("p2l_sim_wind", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, FLOAT), critical = true)
		private val p2lInjectExternalForce = optional("p2l_inject_external_force", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, FLOAT, FLOAT, FLOAT), critical = true)
		private val p2lSimGrabBegin = optional("p2l_sim_grab_begin", FunctionDescriptor.of(INT, ADDRESS, FLOAT, FLOAT, FLOAT, FLOAT, FLOAT))
		private val p2lSimGrabMove = optional("p2l_sim_grab_move", FunctionDescriptor.of(BYTE, ADDRESS, INT, FLOAT, FLOAT), critical = true)
		private val p2lSimGrabEnd = optional("p2l_sim_grab_end", FunctionDescriptor.of(BYTE, ADDRESS, INT), critical = true)
		private val p2lSimGrabTension = optional("p2l_sim_grab_tension", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lSimColliders = optional("p2l_sim_colliders", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT), critical = true)
		private val p2lHitAreaCount = optional("p2l_hit_area_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lHitAreaId = optional("p2l_hit_area_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lHitAreaName = optional("p2l_hit_area_name", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lHitTestEx = optional("p2l_hit_test_ex", FunctionDescriptor.of(BYTE, ADDRESS, FLOAT, FLOAT, INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
		private val p2lMeshTouchPolicy = optional("p2l_mesh_touch_policy", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lMeshBounds = optional("p2l_mesh_bounds", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lOccupiedRects = optional("p2l_occupied_rects", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT, INT))
		private val p2lGraphInputCount = optional("p2l_graph_input_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lGraphInputName = optional("p2l_graph_input_name", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lGraphInputIndex = optional("p2l_graph_input_index", FunctionDescriptor.of(INT, ADDRESS, ADDRESS))
		private val p2lGraphSetInput = optional("p2l_graph_set_input", FunctionDescriptor.of(BYTE, ADDRESS, INT, FLOAT), critical = true)
		private val p2lGraphInput = optional("p2l_graph_input", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lStateMachineCount = optional("p2l_state_machine_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lStateMachineId = optional("p2l_state_machine_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lStateMachineState = optional("p2l_state_machine_state", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lStateMachineStateId = optional("p2l_state_machine_state_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, INT), critical = true)
		private val p2lSurfaceCount = optional("p2l_surface_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lSurfaceId = optional("p2l_surface_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lSurfaceMesh = optional("p2l_surface_mesh", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lSurfaceScreenToUv = optional("p2l_surface_screen_to_uv", FunctionDescriptor.of(BYTE, ADDRESS, INT, FLOAT, FLOAT, INT, ADDRESS, ADDRESS))
		private val p2lFrameTelemetry = optional("p2l_frame_telemetry", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lGpuProbeSkikoMetal = optional("p2l_gpu_probe_skiko_metal", FunctionDescriptor.of(BYTE, LONG, ADDRESS, ADDRESS))
		private val p2lGpuProbeSkikoD3d12 = optional("p2l_gpu_probe_skiko_d3d12", FunctionDescriptor.of(BYTE, LONG, LONG, ADDRESS, ADDRESS))
		private val p2lGpuEnableSkikoD3d12Tearing = optional("p2l_gpu_enable_skiko_d3d12_tearing", FunctionDescriptor.of(BYTE, LONG, LONG))
		private val p2lGpuCreateMetal = optional("p2l_gpu_create_metal", FunctionDescriptor.of(ADDRESS, LONG, LONG, ADDRESS, LONG))
		private val p2lGpuCreateD3d12 = optional("p2l_gpu_create_d3d12", FunctionDescriptor.of(ADDRESS, LONG, LONG, ADDRESS, LONG))
		private val p2lGpuCreateOpenGlCurrent = optional("p2l_gpu_create_opengl_current", FunctionDescriptor.of(ADDRESS, BYTE, ADDRESS, LONG))
		private val p2lGpuCreateSoftware = optional("p2l_gpu_create_software", FunctionDescriptor.of(ADDRESS))
		private val p2lGpuDestroy = optional("p2l_gpu_destroy", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lGpuBackend = optional("p2l_gpu_backend", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lGpuAdapterName = optional("p2l_gpu_adapter_name", FunctionDescriptor.of(ADDRESS, ADDRESS), critical = true)
		private val p2lGpuUploadTexture = optional("p2l_gpu_upload_texture", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT, INT, INT, BYTE, INT))
		private val p2lGpuUpdateTexture = optional("p2l_gpu_update_texture", FunctionDescriptor.of(BYTE, ADDRESS, INT, INT, INT, INT, INT, ADDRESS, INT))
		private val p2lGpuSetTextureFiltering = optional("p2l_gpu_set_texture_filtering", FunctionDescriptor.of(BYTE, ADDRESS, INT, INT), critical = true)
		private val p2lGpuFreeTexture = optional("p2l_gpu_free_texture", FunctionDescriptor.ofVoid(ADDRESS, INT))
		private val p2lGpuSyncMesh = optional("p2l_gpu_sync_mesh", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, INT, ADDRESS, INT, ADDRESS, INT))
		private val p2lGpuFreeMesh = optional("p2l_gpu_free_mesh", FunctionDescriptor.ofVoid(ADDRESS, INT))
		private val p2lGpuTargetCreate = optional("p2l_gpu_target_create", FunctionDescriptor.of(ADDRESS, ADDRESS))
		private val p2lGpuTargetEnsure = optional("p2l_gpu_target_ensure", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, INT, INT, INT, INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
		private val p2lGpuTargetGlFramebuffer = optional("p2l_gpu_target_gl_framebuffer", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lGpuTargetNotifyState = optional("p2l_gpu_target_notify_state", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lGpuTargetReadPixels = optional("p2l_gpu_target_read_pixels", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, INT, INT, ADDRESS))
		private val p2lGpuTargetDestroy = optional("p2l_gpu_target_destroy", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
		private val p2lGpuDrawRig = optional("p2l_gpu_draw_rig", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, ADDRESS, ADDRESS, INT, INT, INT, FLOAT, FLOAT, FLOAT))
		private val p2lGpuDrawCanvasScene = optional("p2l_gpu_draw_canvas_scene", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, INT, INT, ADDRESS, ADDRESS, LONG))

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

		override fun cubismHostEnabled(): Boolean = p2lCubismHostEnabled?.let { (it.invokeExact() as Byte).toInt() != 0 } ?: false
		override fun setCubismCore(libraryPath: MemorySegment, error: MemorySegment, errorCapacity: Long): Boolean =
			p2lSetCubismCore?.let { (it.invokeExact(libraryPath, error, errorCapacity) as Byte).toInt() != 0 } ?: false
		override fun cubismCoreVersion(): Int = p2lCubismCoreVersion?.let { it.invokeExact() as Int } ?: 0
		override fun rigLoadFile(filePath: MemorySegment, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lRigLoadFile?.let { it.invokeExact(filePath, flags, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun modelLoadFile(filePath: MemorySegment, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lModelLoadFile?.let { it.invokeExact(filePath, flags, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun modelKind(rig: MemorySegment): Int = p2lModelKind?.let { it.invokeExact(rig) as Int } ?: MODEL_P2LRT
		override fun mocVersion(rig: MemorySegment): Int = p2lMocVersion?.let { it.invokeExact(rig) as Int } ?: 0
		override fun settled(rig: MemorySegment): Boolean = p2lSettled?.let { (it.invokeExact(rig) as Byte).toInt() != 0 } ?: false
		override fun meshChanges(rig: MemorySegment, index: Int): Int = p2lMeshChanges?.let { it.invokeExact(rig, index) as Int } ?: MESH_ALL_CHANGED
		override fun partDrawOrder(rig: MemorySegment, index: Int): Float = p2lPartDrawOrder?.let { it.invokeExact(rig, index) as Float } ?: Float.NaN
		override fun setParameterOverride(rig: MemorySegment, index: Int, value: Float, weight: Float): Boolean =
			p2lSetParameterOverride?.let { (it.invokeExact(rig, index, value, weight) as Byte).toInt() != 0 } ?: false
		override fun clearParameterOverrides(rig: MemorySegment) { p2lClearParameterOverrides?.invokeExact(rig) }
		override fun lookAt(rig: MemorySegment, x: Float, y: Float) { p2lLookAt?.invokeExact(rig, x, y) }
		override fun lipSync(rig: MemorySegment, level: Float) { p2lLipSync?.invokeExact(rig, level) }
		override fun expressionCount(rig: MemorySegment): Int = p2lExpressionCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun expressionId(rig: MemorySegment, index: Int): String? =
			p2lExpressionId?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun expression(rig: MemorySegment, index: Int) { p2lExpression?.invokeExact(rig, index) }
		override fun clipGroup(rig: MemorySegment, index: Int): String? =
			p2lClipGroup?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun groupClipCount(rig: MemorySegment, group: MemorySegment): Int =
			p2lGroupClipCount?.let { it.invokeExact(rig, group) as Int } ?: 0
		override fun groupClip(rig: MemorySegment, group: MemorySegment, entry: Int): Int =
			p2lGroupClip?.let { it.invokeExact(rig, group, entry) as Int } ?: -1
		override fun playLayer(rig: MemorySegment, layer: Int, index: Int, priority: Int): Boolean =
			p2lPlayLayer?.let { (it.invokeExact(rig, layer, index, priority) as Byte).toInt() != 0 } ?: false
		override fun clipFinished(rig: MemorySegment): Boolean =
			p2lClipFinished?.let { (it.invokeExact(rig) as Byte).toInt() != 0 } ?: true
		override fun physicsStabilize(rig: MemorySegment) { p2lPhysicsStabilize?.invokeExact(rig) }
		override fun render(rig: MemorySegment, rgba: MemorySegment, width: Int, height: Int, transform: MemorySegment, flags: Int): Boolean =
			p2lRender?.let { (it.invokeExact(rig, rgba, width, height, transform, flags) as Byte).toInt() != 0 } ?: false
		override fun renderTexture(rig: MemorySegment, page: Int, rgba: MemorySegment, width: Int, height: Int): Boolean =
			p2lRenderTexture?.let { (it.invokeExact(rig, page, rgba, width, height) as Byte).toInt() != 0 } ?: false
		override fun textureCount(rig: MemorySegment): Int = p2lTextureCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun texturePng(rig: MemorySegment, index: Int, len: MemorySegment, width: MemorySegment, height: MemorySegment): MemorySegment =
			p2lTexturePng?.let { it.invokeExact(rig, index, len, width, height) as MemorySegment } ?: MemorySegment.NULL
		override fun physicsWind(rig: MemorySegment, x: Float, y: Float) { p2lPhysicsWind?.invokeExact(rig, x, y) }
		override fun simWind(rig: MemorySegment, x: Float, y: Float) { p2lSimWind?.invokeExact(rig, x, y) }
		override fun injectExternalForce(rig: MemorySegment, ax: Float, ay: Float, ix: Float, iy: Float) { p2lInjectExternalForce?.invokeExact(rig, ax, ay, ix, iy) }
		override fun simGrabBegin(rig: MemorySegment, x: Float, y: Float, radius: Float, compliance: Float, maxForce: Float): Int =
			p2lSimGrabBegin?.let { it.invokeExact(rig, x, y, radius, compliance, maxForce) as Int } ?: 0
		override fun simGrabMove(rig: MemorySegment, grabId: Int, x: Float, y: Float): Boolean =
			p2lSimGrabMove?.let { (it.invokeExact(rig, grabId, x, y) as Byte).toInt() != 0 } ?: false
		override fun simGrabEnd(rig: MemorySegment, grabId: Int): Boolean =
			p2lSimGrabEnd?.let { (it.invokeExact(rig, grabId) as Byte).toInt() != 0 } ?: false
		override fun simGrabTension(rig: MemorySegment, grabId: Int): Float =
			p2lSimGrabTension?.let { it.invokeExact(rig, grabId) as Float } ?: 0f
		override fun simColliders(rig: MemorySegment, out: MemorySegment, capacity: Int): Int =
			p2lSimColliders?.let { it.invokeExact(rig, out, capacity) as Int } ?: 0
		override fun hitAreaCount(rig: MemorySegment): Int = p2lHitAreaCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun hitAreaId(rig: MemorySegment, index: Int): String? =
			p2lHitAreaId?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun hitAreaName(rig: MemorySegment, index: Int): String? =
			p2lHitAreaName?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun hitTestEx(rig: MemorySegment, x: Float, y: Float, flags: Int, hitArea: MemorySegment, mesh: MemorySegment, u: MemorySegment, v: MemorySegment, occluded: MemorySegment): Boolean =
			p2lHitTestEx?.let { (it.invokeExact(rig, x, y, flags, hitArea, mesh, u, v, occluded) as Byte).toInt() != 0 } ?: false
		override fun meshTouchPolicy(rig: MemorySegment, index: Int): Int =
			p2lMeshTouchPolicy?.let { it.invokeExact(rig, index) as Int } ?: 0
		override fun meshBounds(rig: MemorySegment, index: Int, minX: MemorySegment, minY: MemorySegment, maxX: MemorySegment, maxY: MemorySegment): Boolean =
			p2lMeshBounds?.let { (it.invokeExact(rig, index, minX, minY, maxX, maxY) as Byte).toInt() != 0 } ?: false
		override fun occupiedRects(rig: MemorySegment, out: MemorySegment, capacity: Int, maxRects: Int): Int =
			p2lOccupiedRects?.let { it.invokeExact(rig, out, capacity, maxRects) as Int } ?: 0
		override fun graphInputCount(rig: MemorySegment): Int = p2lGraphInputCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun graphInputName(rig: MemorySegment, index: Int): String? =
			p2lGraphInputName?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun graphInputIndex(rig: MemorySegment, name: MemorySegment): Int =
			p2lGraphInputIndex?.let { it.invokeExact(rig, name) as Int } ?: -1
		override fun graphSetInput(rig: MemorySegment, index: Int, value: Float): Boolean =
			p2lGraphSetInput?.let { (it.invokeExact(rig, index, value) as Byte).toInt() != 0 } ?: false
		override fun graphInput(rig: MemorySegment, index: Int): Float =
			p2lGraphInput?.let { it.invokeExact(rig, index) as Float } ?: 0f
		override fun stateMachineCount(rig: MemorySegment): Int = p2lStateMachineCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun stateMachineId(rig: MemorySegment, index: Int): String? =
			p2lStateMachineId?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun stateMachineState(rig: MemorySegment, index: Int): Int =
			p2lStateMachineState?.let { it.invokeExact(rig, index) as Int } ?: -1
		override fun stateMachineStateId(rig: MemorySegment, sm: Int, state: Int): String? =
			p2lStateMachineStateId?.let { (it.invokeExact(rig, sm, state) as MemorySegment).readCStringOrNull() }
		override fun surfaceCount(rig: MemorySegment): Int = p2lSurfaceCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun surfaceId(rig: MemorySegment, index: Int): String? =
			p2lSurfaceId?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun surfaceMesh(rig: MemorySegment, index: Int): Int =
			p2lSurfaceMesh?.let { it.invokeExact(rig, index) as Int } ?: -1
		override fun surfaceScreenToUv(rig: MemorySegment, index: Int, x: Float, y: Float, hitFlags: Int, u: MemorySegment, v: MemorySegment): Boolean =
			p2lSurfaceScreenToUv?.let { (it.invokeExact(rig, index, x, y, hitFlags, u, v) as Byte).toInt() != 0 } ?: false
		override fun frameTelemetry(rig: MemorySegment, settled: MemorySegment, nextWakeupMs: MemorySegment, minX: MemorySegment, minY: MemorySegment, maxX: MemorySegment, maxY: MemorySegment): Boolean =
			p2lFrameTelemetry?.let { (it.invokeExact(rig, settled, nextWakeupMs, minX, minY, maxX, maxY) as Byte).toInt() != 0 } ?: false
		override fun gpuSupported(): Boolean = p2lGpuCreateSoftware != null && p2lGpuDrawRig != null && p2lGpuDrawCanvasScene != null
		override fun gpuProbeSkikoMetal(metalDeviceObj: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean =
			p2lGpuProbeSkikoMetal?.let { (it.invokeExact(metalDeviceObj, outDevice, outQueue) as Byte).toInt() != 0 } ?: false
		override fun gpuProbeSkikoD3d12(directXDevicePtr: Long, expectedHwnd: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean =
			p2lGpuProbeSkikoD3d12?.let { (it.invokeExact(directXDevicePtr, expectedHwnd, outDevice, outQueue) as Byte).toInt() != 0 } ?: false
		override fun gpuEnableSkikoD3d12Tearing(directXDevicePtr: Long, expectedHwnd: Long): Boolean =
			p2lGpuEnableSkikoD3d12Tearing?.let { (it.invokeExact(directXDevicePtr, expectedHwnd) as Byte).toInt() != 0 } ?: false
		override fun gpuCreateMetal(mtlDevice: Long, mtlQueue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lGpuCreateMetal?.let { it.invokeExact(mtlDevice, mtlQueue, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun gpuCreateD3d12(d3d12Device: Long, d3d12Queue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lGpuCreateD3d12?.let { it.invokeExact(d3d12Device, d3d12Queue, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun gpuCreateOpenGlCurrent(isGles: Boolean, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lGpuCreateOpenGlCurrent?.let { it.invokeExact((if (isGles) 1 else 0).toByte(), error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun gpuCreateSoftware(): MemorySegment =
			p2lGpuCreateSoftware?.let { it.invokeExact() as MemorySegment } ?: MemorySegment.NULL
		override fun gpuDestroy(gpu: MemorySegment) { p2lGpuDestroy?.invokeExact(gpu) }
		override fun gpuBackend(gpu: MemorySegment): Int = p2lGpuBackend?.let { it.invokeExact(gpu) as Int } ?: GPU_BACKEND_NONE
		override fun gpuAdapterName(gpu: MemorySegment): String? =
			p2lGpuAdapterName?.let { (it.invokeExact(gpu) as MemorySegment).readCStringOrNull() }
		override fun gpuUploadTexture(gpu: MemorySegment, pixels: MemorySegment, width: Int, height: Int, format: Int, mipmaps: Boolean, filtering: Int): Int =
			p2lGpuUploadTexture?.let { it.invokeExact(gpu, pixels, width, height, format, (if (mipmaps) 1 else 0).toByte(), filtering) as Int } ?: 0
		override fun gpuUpdateTexture(gpu: MemorySegment, textureId: Int, x: Int, y: Int, width: Int, height: Int, pixels: MemorySegment, format: Int): Boolean =
			p2lGpuUpdateTexture?.let { (it.invokeExact(gpu, textureId, x, y, width, height, pixels, format) as Byte).toInt() != 0 } ?: false
		override fun gpuSetTextureFiltering(gpu: MemorySegment, textureId: Int, filtering: Int): Boolean =
			p2lGpuSetTextureFiltering?.let { (it.invokeExact(gpu, textureId, filtering) as Byte).toInt() != 0 } ?: false
		override fun gpuFreeTexture(gpu: MemorySegment, textureId: Int) { p2lGpuFreeTexture?.invokeExact(gpu, textureId) }
		override fun gpuSyncMesh(gpu: MemorySegment, meshId: Int, positions: MemorySegment, positionFloats: Int, uvs: MemorySegment, uvFloats: Int, indices: MemorySegment, indexCount: Int): Boolean =
			p2lGpuSyncMesh?.let { (it.invokeExact(gpu, meshId, positions, positionFloats, uvs, uvFloats, indices, indexCount) as Byte).toInt() != 0 } ?: false
		override fun gpuFreeMesh(gpu: MemorySegment, meshId: Int) { p2lGpuFreeMesh?.invokeExact(gpu, meshId) }
		override fun gpuTargetCreate(gpu: MemorySegment): MemorySegment =
			p2lGpuTargetCreate?.let { it.invokeExact(gpu) as MemorySegment } ?: MemorySegment.NULL
		override fun gpuTargetEnsure(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, samples: Int, scale: Int, outNativeTex: MemorySegment, outCapW: MemorySegment, outCapH: MemorySegment, outFormat: MemorySegment): Boolean =
			p2lGpuTargetEnsure?.let { (it.invokeExact(gpu, target, width, height, samples, scale, outNativeTex, outCapW, outCapH, outFormat) as Byte).toInt() != 0 } ?: false
		override fun gpuTargetGlFramebuffer(target: MemorySegment): Int =
			p2lGpuTargetGlFramebuffer?.let { it.invokeExact(target) as Int } ?: 0
		override fun gpuTargetNotifyState(gpu: MemorySegment, target: MemorySegment, nativeState: Int) { p2lGpuTargetNotifyState?.invokeExact(gpu, target, nativeState) }
		override fun gpuTargetReadPixels(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, outRgbaPremul: MemorySegment): Boolean =
			p2lGpuTargetReadPixels?.let { (it.invokeExact(gpu, target, width, height, outRgbaPremul) as Byte).toInt() != 0 } ?: false
		override fun gpuTargetDestroy(gpu: MemorySegment, target: MemorySegment) { p2lGpuTargetDestroy?.invokeExact(gpu, target) }
		override fun gpuDrawRig(gpu: MemorySegment, target: MemorySegment, rig: MemorySegment, pageTextures: MemorySegment, pageCount: Int, width: Int, height: Int, scale: Float, offsetX: Float, offsetY: Float): Boolean =
			p2lGpuDrawRig?.let { (it.invokeExact(gpu, target, rig, pageTextures, pageCount, width, height, scale, offsetX, offsetY) as Byte).toInt() != 0 } ?: false
		override fun gpuDrawCanvasScene(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, pixelTransform: MemorySegment, commands: MemorySegment, commandWords: Long): Boolean =
			p2lGpuDrawCanvasScene?.let { (it.invokeExact(gpu, target, width, height, pixelTransform, commands, commandWords) as Byte).toInt() != 0 } ?: false
	}

	private class InstanceBindings(private val lookup: SymbolLookup) : Bindings {
		private val linker = Linker.nativeLinker()

		private fun downcall(name: String, descriptor: FunctionDescriptor, critical: Boolean = false): MethodHandle {
			val symbol = lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing native symbol: $name") }
			return if (critical) linker.downcallHandle(symbol, descriptor, Linker.Option.critical(false))
			else linker.downcallHandle(symbol, descriptor)
		}

		private fun optional(name: String, descriptor: FunctionDescriptor, critical: Boolean = false): MethodHandle? {
			val symbol = lookup.find(name).orElse(null) ?: return null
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

		private val p2lCubismHostEnabled = optional("p2l_cubism_host_enabled", FunctionDescriptor.of(BYTE), critical = true)
		private val p2lSetCubismCore = optional("p2l_set_cubism_core", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, LONG))
		private val p2lCubismCoreVersion = optional("p2l_cubism_core_version", FunctionDescriptor.of(INT))
		private val p2lRigLoadFile = optional("p2l_rig_load_file", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS, LONG))
		private val p2lModelLoadFile = optional("p2l_model_load_file", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS, LONG))
		private val p2lModelKind = optional("p2l_model_kind", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lMocVersion = optional("p2l_moc_version", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lSettled = optional("p2l_settled", FunctionDescriptor.of(BYTE, ADDRESS), critical = true)
		private val p2lMeshChanges = optional("p2l_mesh_changes", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lPartDrawOrder = optional("p2l_part_draw_order", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lSetParameterOverride = optional("p2l_set_parameter_override", FunctionDescriptor.of(BYTE, ADDRESS, INT, FLOAT, FLOAT), critical = true)
		private val p2lClearParameterOverrides = optional("p2l_clear_parameter_overrides", FunctionDescriptor.ofVoid(ADDRESS), critical = true)
		private val p2lLookAt = optional("p2l_look_at", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, FLOAT), critical = true)
		private val p2lLipSync = optional("p2l_lip_sync", FunctionDescriptor.ofVoid(ADDRESS, FLOAT), critical = true)
		private val p2lExpressionCount = optional("p2l_expression_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lExpressionId = optional("p2l_expression_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lExpression = optional("p2l_expression", FunctionDescriptor.ofVoid(ADDRESS, INT), critical = true)
		private val p2lClipGroup = optional("p2l_clip_group", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lGroupClipCount = optional("p2l_group_clip_count", FunctionDescriptor.of(INT, ADDRESS, ADDRESS), critical = true)
		private val p2lGroupClip = optional("p2l_group_clip", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT), critical = true)
		private val p2lPlayLayer = optional("p2l_play_layer", FunctionDescriptor.of(BYTE, ADDRESS, INT, INT, INT), critical = true)
		private val p2lClipFinished = optional("p2l_clip_finished", FunctionDescriptor.of(BYTE, ADDRESS), critical = true)
		private val p2lPhysicsStabilize = optional("p2l_physics_stabilize", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lRender = optional("p2l_render", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, INT, INT, ADDRESS, INT))
		private val p2lRenderTexture = optional("p2l_render_texture", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, INT, INT))
		private val p2lTextureCount = optional("p2l_texture_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lTexturePng = optional("p2l_texture_png", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lPhysicsWind = optional("p2l_physics_wind", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, FLOAT), critical = true)
		private val p2lSimWind = optional("p2l_sim_wind", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, FLOAT), critical = true)
		private val p2lInjectExternalForce = optional("p2l_inject_external_force", FunctionDescriptor.ofVoid(ADDRESS, FLOAT, FLOAT, FLOAT, FLOAT), critical = true)
		private val p2lSimGrabBegin = optional("p2l_sim_grab_begin", FunctionDescriptor.of(INT, ADDRESS, FLOAT, FLOAT, FLOAT, FLOAT, FLOAT))
		private val p2lSimGrabMove = optional("p2l_sim_grab_move", FunctionDescriptor.of(BYTE, ADDRESS, INT, FLOAT, FLOAT), critical = true)
		private val p2lSimGrabEnd = optional("p2l_sim_grab_end", FunctionDescriptor.of(BYTE, ADDRESS, INT), critical = true)
		private val p2lSimGrabTension = optional("p2l_sim_grab_tension", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lSimColliders = optional("p2l_sim_colliders", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT), critical = true)
		private val p2lHitAreaCount = optional("p2l_hit_area_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lHitAreaId = optional("p2l_hit_area_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lHitAreaName = optional("p2l_hit_area_name", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lHitTestEx = optional("p2l_hit_test_ex", FunctionDescriptor.of(BYTE, ADDRESS, FLOAT, FLOAT, INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
		private val p2lMeshTouchPolicy = optional("p2l_mesh_touch_policy", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lMeshBounds = optional("p2l_mesh_bounds", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lOccupiedRects = optional("p2l_occupied_rects", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT, INT))
		private val p2lGraphInputCount = optional("p2l_graph_input_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lGraphInputName = optional("p2l_graph_input_name", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lGraphInputIndex = optional("p2l_graph_input_index", FunctionDescriptor.of(INT, ADDRESS, ADDRESS))
		private val p2lGraphSetInput = optional("p2l_graph_set_input", FunctionDescriptor.of(BYTE, ADDRESS, INT, FLOAT), critical = true)
		private val p2lGraphInput = optional("p2l_graph_input", FunctionDescriptor.of(FLOAT, ADDRESS, INT), critical = true)
		private val p2lStateMachineCount = optional("p2l_state_machine_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lStateMachineId = optional("p2l_state_machine_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lStateMachineState = optional("p2l_state_machine_state", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lStateMachineStateId = optional("p2l_state_machine_state_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, INT), critical = true)
		private val p2lSurfaceCount = optional("p2l_surface_count", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lSurfaceId = optional("p2l_surface_id", FunctionDescriptor.of(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lSurfaceMesh = optional("p2l_surface_mesh", FunctionDescriptor.of(INT, ADDRESS, INT), critical = true)
		private val p2lSurfaceScreenToUv = optional("p2l_surface_screen_to_uv", FunctionDescriptor.of(BYTE, ADDRESS, INT, FLOAT, FLOAT, INT, ADDRESS, ADDRESS))
		private val p2lFrameTelemetry = optional("p2l_frame_telemetry", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS), critical = true)
		private val p2lGpuProbeSkikoMetal = optional("p2l_gpu_probe_skiko_metal", FunctionDescriptor.of(BYTE, LONG, ADDRESS, ADDRESS))
		private val p2lGpuProbeSkikoD3d12 = optional("p2l_gpu_probe_skiko_d3d12", FunctionDescriptor.of(BYTE, LONG, LONG, ADDRESS, ADDRESS))
		private val p2lGpuEnableSkikoD3d12Tearing = optional("p2l_gpu_enable_skiko_d3d12_tearing", FunctionDescriptor.of(BYTE, LONG, LONG))
		private val p2lGpuCreateMetal = optional("p2l_gpu_create_metal", FunctionDescriptor.of(ADDRESS, LONG, LONG, ADDRESS, LONG))
		private val p2lGpuCreateD3d12 = optional("p2l_gpu_create_d3d12", FunctionDescriptor.of(ADDRESS, LONG, LONG, ADDRESS, LONG))
		private val p2lGpuCreateOpenGlCurrent = optional("p2l_gpu_create_opengl_current", FunctionDescriptor.of(ADDRESS, BYTE, ADDRESS, LONG))
		private val p2lGpuCreateSoftware = optional("p2l_gpu_create_software", FunctionDescriptor.of(ADDRESS))
		private val p2lGpuDestroy = optional("p2l_gpu_destroy", FunctionDescriptor.ofVoid(ADDRESS))
		private val p2lGpuBackend = optional("p2l_gpu_backend", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lGpuAdapterName = optional("p2l_gpu_adapter_name", FunctionDescriptor.of(ADDRESS, ADDRESS), critical = true)
		private val p2lGpuUploadTexture = optional("p2l_gpu_upload_texture", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT, INT, INT, BYTE, INT))
		private val p2lGpuUpdateTexture = optional("p2l_gpu_update_texture", FunctionDescriptor.of(BYTE, ADDRESS, INT, INT, INT, INT, INT, ADDRESS, INT))
		private val p2lGpuSetTextureFiltering = optional("p2l_gpu_set_texture_filtering", FunctionDescriptor.of(BYTE, ADDRESS, INT, INT), critical = true)
		private val p2lGpuFreeTexture = optional("p2l_gpu_free_texture", FunctionDescriptor.ofVoid(ADDRESS, INT))
		private val p2lGpuSyncMesh = optional("p2l_gpu_sync_mesh", FunctionDescriptor.of(BYTE, ADDRESS, INT, ADDRESS, INT, ADDRESS, INT, ADDRESS, INT))
		private val p2lGpuFreeMesh = optional("p2l_gpu_free_mesh", FunctionDescriptor.ofVoid(ADDRESS, INT))
		private val p2lGpuTargetCreate = optional("p2l_gpu_target_create", FunctionDescriptor.of(ADDRESS, ADDRESS))
		private val p2lGpuTargetEnsure = optional("p2l_gpu_target_ensure", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, INT, INT, INT, INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
		private val p2lGpuTargetGlFramebuffer = optional("p2l_gpu_target_gl_framebuffer", FunctionDescriptor.of(INT, ADDRESS), critical = true)
		private val p2lGpuTargetNotifyState = optional("p2l_gpu_target_notify_state", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, INT), critical = true)
		private val p2lGpuTargetReadPixels = optional("p2l_gpu_target_read_pixels", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, INT, INT, ADDRESS))
		private val p2lGpuTargetDestroy = optional("p2l_gpu_target_destroy", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
		private val p2lGpuDrawRig = optional("p2l_gpu_draw_rig", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, ADDRESS, ADDRESS, INT, INT, INT, FLOAT, FLOAT, FLOAT))
		private val p2lGpuDrawCanvasScene = optional("p2l_gpu_draw_canvas_scene", FunctionDescriptor.of(BYTE, ADDRESS, ADDRESS, INT, INT, ADDRESS, ADDRESS, LONG))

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

		override fun cubismHostEnabled(): Boolean = p2lCubismHostEnabled?.let { (it.invokeExact() as Byte).toInt() != 0 } ?: false
		override fun setCubismCore(libraryPath: MemorySegment, error: MemorySegment, errorCapacity: Long): Boolean =
			p2lSetCubismCore?.let { (it.invokeExact(libraryPath, error, errorCapacity) as Byte).toInt() != 0 } ?: false
		override fun cubismCoreVersion(): Int = p2lCubismCoreVersion?.let { it.invokeExact() as Int } ?: 0
		override fun rigLoadFile(filePath: MemorySegment, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lRigLoadFile?.let { it.invokeExact(filePath, flags, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun modelLoadFile(filePath: MemorySegment, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lModelLoadFile?.let { it.invokeExact(filePath, flags, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun modelKind(rig: MemorySegment): Int = p2lModelKind?.let { it.invokeExact(rig) as Int } ?: MODEL_P2LRT
		override fun mocVersion(rig: MemorySegment): Int = p2lMocVersion?.let { it.invokeExact(rig) as Int } ?: 0
		override fun settled(rig: MemorySegment): Boolean = p2lSettled?.let { (it.invokeExact(rig) as Byte).toInt() != 0 } ?: false
		override fun meshChanges(rig: MemorySegment, index: Int): Int = p2lMeshChanges?.let { it.invokeExact(rig, index) as Int } ?: MESH_ALL_CHANGED
		override fun partDrawOrder(rig: MemorySegment, index: Int): Float = p2lPartDrawOrder?.let { it.invokeExact(rig, index) as Float } ?: Float.NaN
		override fun setParameterOverride(rig: MemorySegment, index: Int, value: Float, weight: Float): Boolean =
			p2lSetParameterOverride?.let { (it.invokeExact(rig, index, value, weight) as Byte).toInt() != 0 } ?: false
		override fun clearParameterOverrides(rig: MemorySegment) { p2lClearParameterOverrides?.invokeExact(rig) }
		override fun lookAt(rig: MemorySegment, x: Float, y: Float) { p2lLookAt?.invokeExact(rig, x, y) }
		override fun lipSync(rig: MemorySegment, level: Float) { p2lLipSync?.invokeExact(rig, level) }
		override fun expressionCount(rig: MemorySegment): Int = p2lExpressionCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun expressionId(rig: MemorySegment, index: Int): String? =
			p2lExpressionId?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun expression(rig: MemorySegment, index: Int) { p2lExpression?.invokeExact(rig, index) }
		override fun clipGroup(rig: MemorySegment, index: Int): String? =
			p2lClipGroup?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun groupClipCount(rig: MemorySegment, group: MemorySegment): Int =
			p2lGroupClipCount?.let { it.invokeExact(rig, group) as Int } ?: 0
		override fun groupClip(rig: MemorySegment, group: MemorySegment, entry: Int): Int =
			p2lGroupClip?.let { it.invokeExact(rig, group, entry) as Int } ?: -1
		override fun playLayer(rig: MemorySegment, layer: Int, index: Int, priority: Int): Boolean =
			p2lPlayLayer?.let { (it.invokeExact(rig, layer, index, priority) as Byte).toInt() != 0 } ?: false
		override fun clipFinished(rig: MemorySegment): Boolean =
			p2lClipFinished?.let { (it.invokeExact(rig) as Byte).toInt() != 0 } ?: true
		override fun physicsStabilize(rig: MemorySegment) { p2lPhysicsStabilize?.invokeExact(rig) }
		override fun render(rig: MemorySegment, rgba: MemorySegment, width: Int, height: Int, transform: MemorySegment, flags: Int): Boolean =
			p2lRender?.let { (it.invokeExact(rig, rgba, width, height, transform, flags) as Byte).toInt() != 0 } ?: false
		override fun renderTexture(rig: MemorySegment, page: Int, rgba: MemorySegment, width: Int, height: Int): Boolean =
			p2lRenderTexture?.let { (it.invokeExact(rig, page, rgba, width, height) as Byte).toInt() != 0 } ?: false
		override fun textureCount(rig: MemorySegment): Int = p2lTextureCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun texturePng(rig: MemorySegment, index: Int, len: MemorySegment, width: MemorySegment, height: MemorySegment): MemorySegment =
			p2lTexturePng?.let { it.invokeExact(rig, index, len, width, height) as MemorySegment } ?: MemorySegment.NULL
		override fun physicsWind(rig: MemorySegment, x: Float, y: Float) { p2lPhysicsWind?.invokeExact(rig, x, y) }
		override fun simWind(rig: MemorySegment, x: Float, y: Float) { p2lSimWind?.invokeExact(rig, x, y) }
		override fun injectExternalForce(rig: MemorySegment, ax: Float, ay: Float, ix: Float, iy: Float) { p2lInjectExternalForce?.invokeExact(rig, ax, ay, ix, iy) }
		override fun simGrabBegin(rig: MemorySegment, x: Float, y: Float, radius: Float, compliance: Float, maxForce: Float): Int =
			p2lSimGrabBegin?.let { it.invokeExact(rig, x, y, radius, compliance, maxForce) as Int } ?: 0
		override fun simGrabMove(rig: MemorySegment, grabId: Int, x: Float, y: Float): Boolean =
			p2lSimGrabMove?.let { (it.invokeExact(rig, grabId, x, y) as Byte).toInt() != 0 } ?: false
		override fun simGrabEnd(rig: MemorySegment, grabId: Int): Boolean =
			p2lSimGrabEnd?.let { (it.invokeExact(rig, grabId) as Byte).toInt() != 0 } ?: false
		override fun simGrabTension(rig: MemorySegment, grabId: Int): Float =
			p2lSimGrabTension?.let { it.invokeExact(rig, grabId) as Float } ?: 0f
		override fun simColliders(rig: MemorySegment, out: MemorySegment, capacity: Int): Int =
			p2lSimColliders?.let { it.invokeExact(rig, out, capacity) as Int } ?: 0
		override fun hitAreaCount(rig: MemorySegment): Int = p2lHitAreaCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun hitAreaId(rig: MemorySegment, index: Int): String? =
			p2lHitAreaId?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun hitAreaName(rig: MemorySegment, index: Int): String? =
			p2lHitAreaName?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun hitTestEx(rig: MemorySegment, x: Float, y: Float, flags: Int, hitArea: MemorySegment, mesh: MemorySegment, u: MemorySegment, v: MemorySegment, occluded: MemorySegment): Boolean =
			p2lHitTestEx?.let { (it.invokeExact(rig, x, y, flags, hitArea, mesh, u, v, occluded) as Byte).toInt() != 0 } ?: false
		override fun meshTouchPolicy(rig: MemorySegment, index: Int): Int =
			p2lMeshTouchPolicy?.let { it.invokeExact(rig, index) as Int } ?: 0
		override fun meshBounds(rig: MemorySegment, index: Int, minX: MemorySegment, minY: MemorySegment, maxX: MemorySegment, maxY: MemorySegment): Boolean =
			p2lMeshBounds?.let { (it.invokeExact(rig, index, minX, minY, maxX, maxY) as Byte).toInt() != 0 } ?: false
		override fun occupiedRects(rig: MemorySegment, out: MemorySegment, capacity: Int, maxRects: Int): Int =
			p2lOccupiedRects?.let { it.invokeExact(rig, out, capacity, maxRects) as Int } ?: 0
		override fun graphInputCount(rig: MemorySegment): Int = p2lGraphInputCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun graphInputName(rig: MemorySegment, index: Int): String? =
			p2lGraphInputName?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun graphInputIndex(rig: MemorySegment, name: MemorySegment): Int =
			p2lGraphInputIndex?.let { it.invokeExact(rig, name) as Int } ?: -1
		override fun graphSetInput(rig: MemorySegment, index: Int, value: Float): Boolean =
			p2lGraphSetInput?.let { (it.invokeExact(rig, index, value) as Byte).toInt() != 0 } ?: false
		override fun graphInput(rig: MemorySegment, index: Int): Float =
			p2lGraphInput?.let { it.invokeExact(rig, index) as Float } ?: 0f
		override fun stateMachineCount(rig: MemorySegment): Int = p2lStateMachineCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun stateMachineId(rig: MemorySegment, index: Int): String? =
			p2lStateMachineId?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun stateMachineState(rig: MemorySegment, index: Int): Int =
			p2lStateMachineState?.let { it.invokeExact(rig, index) as Int } ?: -1
		override fun stateMachineStateId(rig: MemorySegment, sm: Int, state: Int): String? =
			p2lStateMachineStateId?.let { (it.invokeExact(rig, sm, state) as MemorySegment).readCStringOrNull() }
		override fun surfaceCount(rig: MemorySegment): Int = p2lSurfaceCount?.let { it.invokeExact(rig) as Int } ?: 0
		override fun surfaceId(rig: MemorySegment, index: Int): String? =
			p2lSurfaceId?.let { (it.invokeExact(rig, index) as MemorySegment).readCStringOrNull() }
		override fun surfaceMesh(rig: MemorySegment, index: Int): Int =
			p2lSurfaceMesh?.let { it.invokeExact(rig, index) as Int } ?: -1
		override fun surfaceScreenToUv(rig: MemorySegment, index: Int, x: Float, y: Float, hitFlags: Int, u: MemorySegment, v: MemorySegment): Boolean =
			p2lSurfaceScreenToUv?.let { (it.invokeExact(rig, index, x, y, hitFlags, u, v) as Byte).toInt() != 0 } ?: false
		override fun frameTelemetry(rig: MemorySegment, settled: MemorySegment, nextWakeupMs: MemorySegment, minX: MemorySegment, minY: MemorySegment, maxX: MemorySegment, maxY: MemorySegment): Boolean =
			p2lFrameTelemetry?.let { (it.invokeExact(rig, settled, nextWakeupMs, minX, minY, maxX, maxY) as Byte).toInt() != 0 } ?: false
		override fun gpuSupported(): Boolean = p2lGpuCreateSoftware != null && p2lGpuDrawRig != null && p2lGpuDrawCanvasScene != null
		override fun gpuProbeSkikoMetal(metalDeviceObj: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean =
			p2lGpuProbeSkikoMetal?.let { (it.invokeExact(metalDeviceObj, outDevice, outQueue) as Byte).toInt() != 0 } ?: false
		override fun gpuProbeSkikoD3d12(directXDevicePtr: Long, expectedHwnd: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean =
			p2lGpuProbeSkikoD3d12?.let { (it.invokeExact(directXDevicePtr, expectedHwnd, outDevice, outQueue) as Byte).toInt() != 0 } ?: false
		override fun gpuEnableSkikoD3d12Tearing(directXDevicePtr: Long, expectedHwnd: Long): Boolean =
			p2lGpuEnableSkikoD3d12Tearing?.let { (it.invokeExact(directXDevicePtr, expectedHwnd) as Byte).toInt() != 0 } ?: false
		override fun gpuCreateMetal(mtlDevice: Long, mtlQueue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lGpuCreateMetal?.let { it.invokeExact(mtlDevice, mtlQueue, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun gpuCreateD3d12(d3d12Device: Long, d3d12Queue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lGpuCreateD3d12?.let { it.invokeExact(d3d12Device, d3d12Queue, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun gpuCreateOpenGlCurrent(isGles: Boolean, error: MemorySegment, errorCapacity: Long): MemorySegment =
			p2lGpuCreateOpenGlCurrent?.let { it.invokeExact((if (isGles) 1 else 0).toByte(), error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
		override fun gpuCreateSoftware(): MemorySegment =
			p2lGpuCreateSoftware?.let { it.invokeExact() as MemorySegment } ?: MemorySegment.NULL
		override fun gpuDestroy(gpu: MemorySegment) { p2lGpuDestroy?.invokeExact(gpu) }
		override fun gpuBackend(gpu: MemorySegment): Int = p2lGpuBackend?.let { it.invokeExact(gpu) as Int } ?: GPU_BACKEND_NONE
		override fun gpuAdapterName(gpu: MemorySegment): String? =
			p2lGpuAdapterName?.let { (it.invokeExact(gpu) as MemorySegment).readCStringOrNull() }
		override fun gpuUploadTexture(gpu: MemorySegment, pixels: MemorySegment, width: Int, height: Int, format: Int, mipmaps: Boolean, filtering: Int): Int =
			p2lGpuUploadTexture?.let { it.invokeExact(gpu, pixels, width, height, format, (if (mipmaps) 1 else 0).toByte(), filtering) as Int } ?: 0
		override fun gpuUpdateTexture(gpu: MemorySegment, textureId: Int, x: Int, y: Int, width: Int, height: Int, pixels: MemorySegment, format: Int): Boolean =
			p2lGpuUpdateTexture?.let { (it.invokeExact(gpu, textureId, x, y, width, height, pixels, format) as Byte).toInt() != 0 } ?: false
		override fun gpuSetTextureFiltering(gpu: MemorySegment, textureId: Int, filtering: Int): Boolean =
			p2lGpuSetTextureFiltering?.let { (it.invokeExact(gpu, textureId, filtering) as Byte).toInt() != 0 } ?: false
		override fun gpuFreeTexture(gpu: MemorySegment, textureId: Int) { p2lGpuFreeTexture?.invokeExact(gpu, textureId) }
		override fun gpuSyncMesh(gpu: MemorySegment, meshId: Int, positions: MemorySegment, positionFloats: Int, uvs: MemorySegment, uvFloats: Int, indices: MemorySegment, indexCount: Int): Boolean =
			p2lGpuSyncMesh?.let { (it.invokeExact(gpu, meshId, positions, positionFloats, uvs, uvFloats, indices, indexCount) as Byte).toInt() != 0 } ?: false
		override fun gpuFreeMesh(gpu: MemorySegment, meshId: Int) { p2lGpuFreeMesh?.invokeExact(gpu, meshId) }
		override fun gpuTargetCreate(gpu: MemorySegment): MemorySegment =
			p2lGpuTargetCreate?.let { it.invokeExact(gpu) as MemorySegment } ?: MemorySegment.NULL
		override fun gpuTargetEnsure(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, samples: Int, scale: Int, outNativeTex: MemorySegment, outCapW: MemorySegment, outCapH: MemorySegment, outFormat: MemorySegment): Boolean =
			p2lGpuTargetEnsure?.let { (it.invokeExact(gpu, target, width, height, samples, scale, outNativeTex, outCapW, outCapH, outFormat) as Byte).toInt() != 0 } ?: false
		override fun gpuTargetGlFramebuffer(target: MemorySegment): Int =
			p2lGpuTargetGlFramebuffer?.let { it.invokeExact(target) as Int } ?: 0
		override fun gpuTargetNotifyState(gpu: MemorySegment, target: MemorySegment, nativeState: Int) { p2lGpuTargetNotifyState?.invokeExact(gpu, target, nativeState) }
		override fun gpuTargetReadPixels(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, outRgbaPremul: MemorySegment): Boolean =
			p2lGpuTargetReadPixels?.let { (it.invokeExact(gpu, target, width, height, outRgbaPremul) as Byte).toInt() != 0 } ?: false
		override fun gpuTargetDestroy(gpu: MemorySegment, target: MemorySegment) { p2lGpuTargetDestroy?.invokeExact(gpu, target) }
		override fun gpuDrawRig(gpu: MemorySegment, target: MemorySegment, rig: MemorySegment, pageTextures: MemorySegment, pageCount: Int, width: Int, height: Int, scale: Float, offsetX: Float, offsetY: Float): Boolean =
			p2lGpuDrawRig?.let { (it.invokeExact(gpu, target, rig, pageTextures, pageCount, width, height, scale, offsetX, offsetY) as Byte).toInt() != 0 } ?: false
		override fun gpuDrawCanvasScene(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, pixelTransform: MemorySegment, commands: MemorySegment, commandWords: Long): Boolean =
			p2lGpuDrawCanvasScene?.let { (it.invokeExact(gpu, target, width, height, pixelTransform, commands, commandWords) as Byte).toInt() != 0 } ?: false
	}

	/** The library's build version, `major.minor.patch`. */
	public val version: String get() = native.version()

	/** The ABI the library implements, `major shl 16 or minor`. */
	public val abiVersion: Int get() = native.abiVersion()

	/** Whether this `p2l_runtime` binary was compiled with the optional Cubism `.moc3` host layer (`false` by default). */
	public val cubismHostEnabled: Boolean get() = native.cubismHostEnabled()

	/** Active `Live2DCubismCore` `csmGetVersion()` word (`major shl 24 or minor shl 16 or patch`), or `0` when none is loaded. */
	public val cubismCoreVersion: Int get() = native.cubismCoreVersion()

	/** Configures or reloads a user-installed `Live2DCubismCore` shared library or extracted SDK folder; `null` auto-discovers. */
	public fun setCubismCore(libraryPath: String? = null): Int = Arena.ofConfined().use { arena ->
		val pathSeg = if (libraryPath.isNullOrBlank()) MemorySegment.NULL else arena.allocateFrom(libraryPath)
		val error = arena.allocate(512L)
		if (!native.setCubismCore(pathSeg, error, 512L)) {
			val msg = error.getString(0, Charsets.UTF_8).ifBlank { "Cubism host layer is unavailable in this p2l_runtime library" }
			throw IllegalArgumentException(msg)
		}
		native.cubismCoreVersion()
	}

	/** Loads a compiled `.p2lrt`, `.moc3`, `QDPREVIEW` or `.zip` rig; throws [IllegalArgumentException] on failure. */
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

	/** Loads a `.p2lrt`, `.model3.json`, `.moc3`, `.zip`, `QDPREVIEW` file or model directory from disk. */
	public fun loadFile(path: Path): Rig = Arena.ofConfined().use { arena ->
		val pathSeg = arena.allocateFrom(path.toAbsolutePath().normalize().toString())
		val error = arena.allocate(512L)
		val handle = native.rigLoadFile(pathSeg, 0, error, 512L)
		if (handle == MemorySegment.NULL) {
			throw IllegalArgumentException(error.getString(0, Charsets.UTF_8).ifBlank { "p2l_rig_load_file unavailable" })
		}
		Rig(handle)
	}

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

	/** Reads a `.p2lrt`, `.model3.json`, `.moc3`, `.zip`, `QDPREVIEW` file or model directory into a shared [Model]. */
	public fun loadModelFile(path: Path): Model = Arena.ofConfined().use { arena ->
		val pathSeg = arena.allocateFrom(path.toAbsolutePath().normalize().toString())
		val error = arena.allocate(512L)
		val handle = native.modelLoadFile(pathSeg, 0, error, 512L)
		if (handle == MemorySegment.NULL) {
			throw IllegalArgumentException(error.getString(0, Charsets.UTF_8).ifBlank { "p2l_model_load_file unavailable" })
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

	/** One loaded rig (`.p2lrt` or Cubism `.moc3` / `.model3.json`). Not thread-safe; [close] frees it. */
	public inner class Rig internal constructor(private var handle: MemorySegment?) : AutoCloseable {
		private fun h(): MemorySegment = checkNotNull(handle) { "The rig is closed" }
		internal fun nativeHandle(): MemorySegment = h()

		public val parameterIds: List<String> = List(native.parameterCount(h())) { native.parameterId(h(), it)!! }
		public val meshIds: List<String> = List(native.meshCount(h())) { native.meshId(h(), it)!! }
		public val clipIds: List<String> = List(native.clipCount(h())) { native.clipId(h(), it)!! }
		public val clipGroups: List<String> = List(clipIds.size) { native.clipGroup(h(), it).orEmpty() }
		public val expressionIds: List<String> = List(native.expressionCount(h())) { native.expressionId(h(), it).orEmpty() }
		public val partIds: List<String> = List(native.partCount(h())) { native.partId(h(), it)!! }
		private val parameterIndex = parameterIds.withIndex().associate { it.value to it.index }
		private val parameterValuesSegment: MemorySegment =
			if (parameterIds.isEmpty()) MemorySegment.NULL
			else native.parameterValues(h()).reinterpret(parameterIds.size.toLong() * 4L)
		private val meshVertexCounts: IntArray = IntArray(meshIds.size) { native.meshVertexCount(h(), it) }
		private val vertexBufferAddresses: LongArray = LongArray(meshIds.size)
		private val vertexBuffers: Array<ByteBuffer?> = arrayOfNulls(meshIds.size)
		private val cachedAdvancedAvailable: Int = native.advancedAvailable(h())

		/** [MODEL_P2LRT] (1) or [MODEL_CUBISM] (2). */
		public val modelKind: Int get() = native.modelKind(h())

		/** Cubism `.moc3` format version (1..6) for a Cubism model, or `0` for `.p2lrt`. */
		public val mocVersion: Int get() = native.mocVersion(h())

		/** Whether clips, behaviors, poses, physics and simulations are currently at rest. */
		public val settled: Boolean get() = native.settled(h())

		/** The values the next update reads and writes, one per parameter. */
		public var values: FloatArray
			get() {
				h()
				return if (parameterIds.isEmpty()) FloatArray(0) else parameterValuesSegment.toArray(FLOAT)
			}
			set(value) {
				h()
				require(value.size == parameterIds.size) { "One value per parameter" }
				if (value.isNotEmpty()) MemorySegment.copy(value, 0, parameterValuesSegment, FLOAT, 0, value.size)
			}

		/** Sets the named parameters, leaving the others as they are. */
		public fun set(parameters: Map<String, Float>) {
			if (parameterIds.isEmpty() || parameters.isEmpty()) return
			val v = values
			for ((id, value) in parameters) parameterIndex[id]?.let { v[it] = value }
			values = v
		}

		public fun setParameterOverride(index: Int, value: Float, weight: Float = 1f): Boolean =
			native.setParameterOverride(h(), index, value, weight)

		public fun clearParameterOverrides(): Unit = native.clearParameterOverrides(h())

		/** Why a call panicked inside the runtime, after which the rig answers nothing; null while it works. */
		public val failure: String? get() = native.rigFailure(h())

		/** Deforms the rig at [values]; throws [IllegalStateException] when the runtime fails on it. */
		public fun evaluate() {
			native.evaluate(h())
			checkWorking()
		}

		/** Advances clips, behaviors and physics by [dt] seconds, then evaluates; throws as [evaluate] does. */
		public fun update(dt: Float) {
			native.update(h(), dt)
			checkWorking()
		}

		/** Runs only the specified [stages] (`STAGE_*` bitmask) by [dt] seconds, then evaluates. */
		public fun updateStages(dt: Float, stages: Int) {
			native.updateStages(h(), dt, stages)
			checkWorking()
		}

		/** Advances only live simulation over the host's complete pose; motion and physics are already composed by the host. */
		public fun updateSimulation(dt: Float) {
			updateStages(dt, STAGE_SIM)
		}

		private fun checkWorking() {
			failure?.let { throw IllegalStateException("The PSD2Live runtime failed: $it") }
		}

		public fun resetPhysics(): Unit = native.physicsReset(h())
		public fun stabilizePhysics(): Unit = native.physicsStabilize(h())
		public fun physicsWind(x: Float, y: Float): Unit = native.physicsWind(h(), x, y)
		public fun simWind(x: Float, y: Float): Unit = native.simWind(h(), x, y)
		public fun injectExternalForce(accelX: Float, accelY: Float, impulseX: Float = 0f, impulseY: Float = 0f): Unit =
			native.injectExternalForce(h(), accelX, accelY, impulseX, impulseY)

		public fun simGrabBegin(x: Float, y: Float, radius: Float, compliance: Float = 0.00018f, maxForce: Float = 12000f): Int =
			native.simGrabBegin(h(), x, y, radius, compliance, maxForce)
		public fun simGrabMove(grabId: Int, x: Float, y: Float): Boolean = native.simGrabMove(h(), grabId, x, y)
		public fun simGrabEnd(grabId: Int): Boolean = native.simGrabEnd(h(), grabId)
		public fun simGrabTension(grabId: Int): Float = native.simGrabTension(h(), grabId)

		public fun simColliders(maxCount: Int = 64): FloatArray = Arena.ofConfined().use { arena ->
			val buf = arena.allocate(FLOAT, maxCount.toLong() * 6L)
			val n = native.simColliders(h(), buf, maxCount).coerceIn(0, maxCount)
			if (n == 0) FloatArray(0) else buf.asSlice(0L, n.toLong() * 24L).toArray(FLOAT)
		}

		public fun renderTexture(page: Int, rgba: ByteArray, width: Int, height: Int): Boolean = Arena.ofConfined().use { arena ->
			val buf = arena.allocateFrom(BYTE, *rgba)
			native.renderTexture(h(), page, buf, width, height)
		}

		public fun hitTestEx(x: Float, y: Float, flags: Int = HIT_ALPHA_MASK or HIT_OCCLUDERS): HitResult = Arena.ofConfined().use { arena ->
			val area = arena.allocate(INT)
			val mesh = arena.allocate(INT)
			val u = arena.allocate(FLOAT)
			val v = arena.allocate(FLOAT)
			val occ = arena.allocate(BYTE)
			val ok = native.hitTestEx(h(), x, y, flags, area, mesh, u, v, occ)
			val areaIdx = area.get(INT, 0L)
			val meshIdx = mesh.get(INT, 0L)
			val occFlag = occ.get(BYTE, 0L).toInt() != 0
			HitResult(
				hit = ok,
				hitAreaIndex = areaIdx,
				hitAreaId = if (areaIdx >= 0) native.hitAreaId(h(), areaIdx) else null,
				hitAreaName = if (areaIdx >= 0) native.hitAreaName(h(), areaIdx) else null,
				meshIndex = meshIdx,
				meshId = if (meshIdx in meshIds.indices) meshIds[meshIdx] else null,
				u = u.get(FLOAT, 0L),
				v = v.get(FLOAT, 0L),
				occluded = occFlag,
				touchPolicy = if (meshIdx >= 0) native.meshTouchPolicy(h(), meshIdx) else TOUCH_PASSTHROUGH,
			)
		}

		public fun meshBounds(index: Int): FloatArray? = Arena.ofConfined().use { arena ->
			val x0 = arena.allocate(FLOAT)
			val y0 = arena.allocate(FLOAT)
			val x1 = arena.allocate(FLOAT)
			val y1 = arena.allocate(FLOAT)
			if (!native.meshBounds(h(), index, x0, y0, x1, y1)) return null
			floatArrayOf(x0.get(FLOAT, 0L), y0.get(FLOAT, 0L), x1.get(FLOAT, 0L), y1.get(FLOAT, 0L))
		}

		public fun occupiedRects(maxRects: Int = 12): FloatArray = Arena.ofConfined().use { arena ->
			val cap = maxRects.coerceIn(1, 64)
			val buf = arena.allocate(FLOAT, cap.toLong() * 4L)
			val n = native.occupiedRects(h(), buf, cap, cap).coerceIn(0, cap)
			if (n == 0) FloatArray(0) else buf.asSlice(0L, n.toLong() * 16L).toArray(FLOAT)
		}

		public val graphInputNames: List<String> get() {
			val count = native.graphInputCount(h())
			return List(count) { i -> native.graphInputName(h(), i) ?: "in$i" }
		}

		public fun graphInputIndex(name: String): Int = Arena.ofConfined().use { arena ->
			native.graphInputIndex(h(), arena.allocateFrom(name))
		}

		public fun graphSetInput(index: Int, value: Float): Boolean = native.graphSetInput(h(), index, value)
		public fun graphInput(index: Int): Float = native.graphInput(h(), index)

		public fun stateMachineStates(): Map<String, String> {
			val count = native.stateMachineCount(h())
			if (count <= 0) return emptyMap()
			val out = LinkedHashMap<String, String>(count)
			for (i in 0 until count) {
				val smId = native.stateMachineId(h(), i) ?: continue
				val stIdx = native.stateMachineState(h(), i)
				val stId = if (stIdx >= 0) native.stateMachineStateId(h(), i, stIdx) ?: "#$stIdx" else ""
				out[smId] = stId
			}
			return out
		}

		public val surfaceCount: Int get() = native.surfaceCount(h())
		public fun surfaceId(index: Int): String? = native.surfaceId(h(), index)
		public fun surfaceMesh(index: Int): Int = native.surfaceMesh(h(), index)

		public fun surfaceScreenToUv(index: Int, x: Float, y: Float, flags: Int = HIT_ALPHA_MASK or HIT_OCCLUDERS): Pair<Float, Float>? =
			Arena.ofConfined().use { arena ->
				val u = arena.allocate(FLOAT)
				val v = arena.allocate(FLOAT)
				if (!native.surfaceScreenToUv(h(), index, x, y, flags, u, v)) return null
				u.get(FLOAT, 0L) to v.get(FLOAT, 0L)
			}

		public fun frameTelemetry(): Telemetry = Arena.ofConfined().use { arena ->
			val settled = arena.allocate(BYTE)
			val wakeup = arena.allocate(INT)
			val x0 = arena.allocate(FLOAT)
			val y0 = arena.allocate(FLOAT)
			val x1 = arena.allocate(FLOAT)
			val y1 = arena.allocate(FLOAT)
			if (!native.frameTelemetry(h(), settled, wakeup, x0, y0, x1, y1)) return Telemetry(true, -1L)
			Telemetry(
				settled = settled.get(BYTE, 0L).toInt() != 0,
				nextWakeupMs = wakeup.get(INT, 0L).toLong() and 0xFFFFFFFFL,
			)
		}

		public fun lookAt(x: Float, y: Float): Unit = native.lookAt(h(), x, y)
		public fun lipSync(level: Float): Unit = native.lipSync(h(), level)
		public fun setExpression(index: Int): Unit = native.expression(h(), index)

		/** Starts a clip by index (`-1` stops). */
		public fun playIndex(index: Int): Unit = native.play(h(), index)

		/** Starts a clip by id (falling back to the first clip of group [clip]), or stops with null. */
		public fun play(clip: String?) {
			val index = clip?.let { id ->
				val exact = clipIds.indexOf(id)
				val resolved = if (exact >= 0) exact else groupClip(id, 0)
				require(resolved >= 0) { "Unknown clip: $id" }
				resolved
			} ?: -1
			native.play(h(), index)
		}

		public fun playLayer(layer: Int, index: Int, priority: Int): Boolean =
			native.playLayer(h(), layer, index, priority)

		public val clipFinished: Boolean get() = native.clipFinished(h())

		public fun groupClipCount(group: String): Int = Arena.ofConfined().use { arena ->
			native.groupClipCount(h(), arena.allocateFrom(group))
		}

		public fun groupClip(group: String, entry: Int): Int = Arena.ofConfined().use { arena ->
			native.groupClip(h(), arena.allocateFrom(group), entry)
		}

		/** Mesh [index]'s change flags (`MESH_VISIBLE`, `MESH_VERTICES_CHANGED`, ...) since the previous evaluation. */
		public fun meshChanges(index: Int): Int = native.meshChanges(h(), index)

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
		public fun partDrawOrder(index: Int): Float = native.partDrawOrder(h(), index)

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
				if (parameterIds.isEmpty()) return FloatArray(0)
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

		public val textureCount: Int get() = native.textureCount(h())

		/** Embedded PNG bytes for texture [index], or null when external / KTX2 / absent. */
		public fun texturePng(index: Int): ByteArray? = Arena.ofConfined().use { arena ->
			val lenSeg = arena.allocate(LONG)
			val ptr = native.texturePng(h(), index, lenSeg, MemorySegment.NULL, MemorySegment.NULL)
			val len = lenSeg.get(LONG, 0L)
			if (ptr == MemorySegment.NULL || len <= 0L || len > Int.MAX_VALUE.toLong()) null
			else ptr.reinterpret(len).toArray(BYTE)
		}

		/** Software-renders the last evaluation into [rgba] (`width * height * 4` bytes, rows top first). */
		public fun render(
			rgba: ByteArray,
			width: Int,
			height: Int,
			transform: FloatArray? = null,
			straight: Boolean = true,
			keep: Boolean = false,
		): Boolean {
			require(rgba.size >= width * height * 4) { "RGBA buffer too small" }
			return Arena.ofConfined().use { arena ->
				val buf = arena.allocate(rgba.size.toLong())
				if (keep) MemorySegment.copy(rgba, 0, buf, BYTE, 0L, rgba.size)
				val xf = if (transform != null && transform.size >= 6) arena.allocateFrom(FLOAT, *transform) else MemorySegment.NULL
				val flags = (if (straight) RENDER_STRAIGHT else 0) or (if (keep) RENDER_KEEP else 0)
				val ok = native.render(h(), buf, width, height, xf, flags)
				if (ok) MemorySegment.copy(buf, BYTE, 0L, rgba, 0, rgba.size)
				ok
			}
		}

		/** Supplies straight-alpha RGBA8 pixels (`width * height * 4`) to texture [page] for [render]; `null` clears them. */
		public fun setRenderTexture(page: Int, rgba: ByteArray?, width: Int, height: Int): Boolean =
			Arena.ofConfined().use { arena ->
				val seg = if (rgba == null) MemorySegment.NULL else arena.allocateFrom(BYTE, *rgba)
				native.renderTexture(h(), page, seg, width, height)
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

	public data class HitResult(
		val hit: Boolean,
		val hitAreaIndex: Int,
		val hitAreaId: String?,
		val hitAreaName: String?,
		val meshIndex: Int,
		val meshId: String?,
		val u: Float,
		val v: Float,
		val occluded: Boolean,
		val touchPolicy: Int,
	)

	public data class Telemetry(val settled: Boolean, val nextWakeupMs: Long)

	/** Whether this loaded `p2l_runtime` supports ABI 1.7 native GPU rendering (`p2l_gpu_*`). */
	public val gpuSupported: Boolean get() = (abiVersion and 0xffff) >= 7 && native.gpuSupported()

	/** Safely probes Skiko's macOS `MetalDevice` ObjC object for `(id<MTLDevice>, id<MTLCommandQueue>)`. */
	public fun probeSkikoMetal(metalDeviceObj: Long): Pair<Long, Long>? {
		if (metalDeviceObj == 0L || !gpuSupported) return null
		return Arena.ofConfined().use { arena ->
			val dev = arena.allocate(LONG)
			val queue = arena.allocate(LONG)
			if (native.gpuProbeSkikoMetal(metalDeviceObj, dev, queue)) {
				val d = dev.get(LONG, 0L)
				val q = queue.get(LONG, 0L)
				if (d != 0L && q != 0L) d to q else null
			} else null
		}
	}

	/** Safely probes Skiko's Windows `DirectXDevice` struct for `(ID3D12Device*, ID3D12CommandQueue*)`. */
	public fun probeSkikoD3d12(directXDevicePtr: Long, expectedHwnd: Long = 0L): Pair<Long, Long>? {
		if (directXDevicePtr == 0L || !gpuSupported) return null
		return Arena.ofConfined().use { arena ->
			val dev = arena.allocate(LONG)
			val queue = arena.allocate(LONG)
			if (native.gpuProbeSkikoD3d12(directXDevicePtr, expectedHwnd, dev, queue)) {
				val d = dev.get(LONG, 0L)
				val q = queue.get(LONG, 0L)
				if (d != 0L && q != 0L) d to q else null
			} else null
		}
	}

	/** Upgrades Skiko's Windows D3D12 HWND swapchain to `DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING` + `DXGI_SCALING_NONE`. */
	public fun enableSkikoD3d12Tearing(directXDevicePtr: Long, expectedHwnd: Long = 0L): Boolean =
		directXDevicePtr != 0L && gpuSupported && native.gpuEnableSkikoD3d12Tearing(directXDevicePtr, expectedHwnd)

	public fun createMetalGpu(mtlDevice: Long, mtlCommandQueue: Long): GpuDevice = Arena.ofConfined().use { arena ->
		val error = arena.allocate(512L)
		val handle = native.gpuCreateMetal(mtlDevice, mtlCommandQueue, error, 512L)
		if (handle == MemorySegment.NULL) {
			val msg = error.getString(0, Charsets.UTF_8).ifBlank { "Metal GPU backend unavailable" }
			throw IllegalStateException(msg)
		}
		GpuDevice(handle)
	}

	public fun createD3d12Gpu(d3d12Device: Long, d3d12CommandQueue: Long): GpuDevice = Arena.ofConfined().use { arena ->
		val error = arena.allocate(512L)
		val handle = native.gpuCreateD3d12(d3d12Device, d3d12CommandQueue, error, 512L)
		if (handle == MemorySegment.NULL) {
			val msg = error.getString(0, Charsets.UTF_8).ifBlank { "Direct3D 12 GPU backend unavailable" }
			throw IllegalStateException(msg)
		}
		GpuDevice(handle)
	}

	/** Creates an OpenGL 3.3 Core (or OpenGL ES 3.0 when [isGles]) GPU backend bound to the calling thread's active GL context. */
	public fun createOpenGlGpu(isGles: Boolean = false): GpuDevice = Arena.ofConfined().use { arena ->
		val error = arena.allocate(512L)
		val handle = native.gpuCreateOpenGlCurrent(isGles, error, 512L)
		if (handle == MemorySegment.NULL) {
			val msg = error.getString(0, Charsets.UTF_8).ifBlank { "OpenGL GPU backend unavailable" }
			throw IllegalStateException(msg)
		}
		GpuDevice(handle)
	}

	public fun createSoftwareGpu(): GpuDevice {
		val handle = native.gpuCreateSoftware()
		if (handle == MemorySegment.NULL) throw IllegalStateException("ABI 1.7 software GPU backend unavailable")
		return GpuDevice(handle)
	}

	public data class GpuTargetInfo(
		public val nativeTexture: Long,
		public val capacityWidth: Int,
		public val capacityHeight: Int,
		public val nativeFormat: Int,
	)

	/**
	 * Native GPU render context sharing the host window's Metal / Direct3D 12 device & command queue
	 * (or running the cross-platform reference software backend). Confined to the window's render thread.
	 */
	public inner class GpuDevice internal constructor(private var handle: MemorySegment?) : AutoCloseable {
		private val scratchArena: Arena = Arena.ofShared()
		private val fixedScratch: MemorySegment = scratchArena.allocate(64L) // outNativeTex(0), outCapW(8), outCapH(12), outFmt(16), pixelTransform(24..40)
		private var pageIdsSeg: MemorySegment = MemorySegment.NULL
		private var pageIdsCap: Int = 0
		private var uploadArena: Arena = Arena.ofShared()
		private var uploadSeg: MemorySegment = uploadArena.allocate(65_536L, 8L)
		private var uploadCapBytes: Long = 65_536L

		private fun h(): MemorySegment = checkNotNull(handle) { "GpuDevice is closed" }

		private fun ensureUploadBytes(neededBytes: Long): MemorySegment {
			if (neededBytes <= uploadCapBytes) return uploadSeg
			var nextCap = uploadCapBytes
			while (nextCap < neededBytes) nextCap = nextCap shl 1
			val nextArena = Arena.ofShared()
			val nextSeg = nextArena.allocate(nextCap, 8L)
			val prev = uploadArena
			uploadArena = nextArena
			uploadSeg = nextSeg
			uploadCapBytes = nextCap
			prev.close()
			return nextSeg
		}

		public val isClosed: Boolean get() = handle == null

		public val backend: Int get() = native.gpuBackend(h())

		public val adapterName: String get() = native.gpuAdapterName(h()).orEmpty()

		public fun uploadTexture(
			argbOrBgraInts: IntArray,
			width: Int,
			height: Int,
			format: Int = GPU_PIXEL_BGRA8_PREMUL,
			mipmaps: Boolean = true,
			filtering: Int = GPU_FILTER_TRILINEAR,
		): Int {
			val count = width.toLong() * height.toLong()
			require(width > 0 && height > 0 && count <= Int.MAX_VALUE / 4 && argbOrBgraInts.size >= count.toInt()) {
				"Invalid int texture dimensions"
			}
			val seg = ensureUploadBytes(count * 4L)
			MemorySegment.copy(argbOrBgraInts, 0, seg, INT, 0L, count.toInt())
			return native.gpuUploadTexture(h(), seg, width, height, format, mipmaps, filtering)
		}

		/**
		 * Uploads an int-packed pixel texture by letting [write] populate this device's reusable off-heap staging
		 * buffer directly, avoiding intermediate 64 MB JVM heap `IntArray` allocations on 4K atlas uploads.
		 */
		public fun uploadTextureFromIntWriter(
			width: Int,
			height: Int,
			format: Int = GPU_PIXEL_BGRA8_PREMUL,
			mipmaps: Boolean = true,
			filtering: Int = GPU_FILTER_TRILINEAR,
			write: (java.nio.IntBuffer) -> Unit,
		): Int {
			val count = width.toLong() * height.toLong()
			require(width > 0 && height > 0 && count <= Int.MAX_VALUE / 4) {
				"Invalid int texture dimensions"
			}
			val seg = ensureUploadBytes(count * 4L)
			val intBuf = seg.asSlice(0L, count * 4L).asByteBuffer().order(java.nio.ByteOrder.nativeOrder()).asIntBuffer()
			write(intBuf)
			return native.gpuUploadTexture(h(), seg, width, height, format, mipmaps, filtering)
		}

		public fun uploadTexture(
			pixels: ByteArray?,
			width: Int,
			height: Int,
			format: Int = GPU_PIXEL_RGBA8_PREMUL,
			mipmaps: Boolean = true,
			filtering: Int = GPU_FILTER_TRILINEAR,
		): Int {
			require(width > 0 && height > 0) { "Invalid texture dimensions" }
			if (pixels == null) {
				return native.gpuUploadTexture(h(), MemorySegment.NULL, width, height, format, mipmaps, filtering)
			}
			val byteLenLong = width.toLong() * height.toLong() * 4L
			require(byteLenLong <= Int.MAX_VALUE && pixels.size >= byteLenLong.toInt()) { "Pixel buffer too small" }
			val byteLen = byteLenLong.toInt()
			val seg = ensureUploadBytes(byteLenLong)
			MemorySegment.copy(pixels, 0, seg, BYTE, 0L, byteLen)
			return native.gpuUploadTexture(h(), seg, width, height, format, mipmaps, filtering)
		}

		public fun updateTexture(
			textureId: Int,
			x: Int,
			y: Int,
			width: Int,
			height: Int,
			pixels: ByteArray,
			format: Int = GPU_PIXEL_RGBA8_PREMUL,
		): Boolean {
			if (textureId == 0 || width <= 0 || height <= 0) return false
			val byteLenLong = width.toLong() * height.toLong() * 4L
			if (byteLenLong > Int.MAX_VALUE || pixels.size < byteLenLong.toInt()) return false
			val seg = ensureUploadBytes(byteLenLong)
			MemorySegment.copy(pixels, 0, seg, BYTE, 0L, byteLenLong.toInt())
			return native.gpuUpdateTexture(h(), textureId, x, y, width, height, seg, format)
		}

		public fun setTextureFiltering(textureId: Int, filtering: Int): Boolean =
			if (textureId == 0) false else native.gpuSetTextureFiltering(h(), textureId, filtering)

		public fun freeTexture(textureId: Int) {
			val ptr = handle ?: return
			if (textureId != 0) native.gpuFreeTexture(ptr, textureId)
		}

		public fun syncMesh(
			meshId: Int,
			positions: FloatArray?,
			uvs: FloatArray?,
			indices: IntArray?,
		): Boolean {
			if (meshId == 0) return false
			if (positions == null && uvs == null && indices == null) return true
			val posBytes = (positions?.size?.toLong() ?: 0L) * 4L
			val uvBytes = (uvs?.size?.toLong() ?: 0L) * 4L
			val idxBytes = (indices?.size?.toLong() ?: 0L) * 4L
			val totalBytes = (posBytes + uvBytes + idxBytes).coerceAtLeast(4L)
			val scratch = ensureUploadBytes(totalBytes)
			val posSeg = if (positions != null && posBytes > 0L) {
				scratch.asSlice(0L, posBytes).also {
					MemorySegment.copy(positions, 0, it, FLOAT, 0L, positions.size)
				}
			} else if (positions != null) scratch.asSlice(0L, 0L) else MemorySegment.NULL
			val uvSeg = if (uvs != null && uvBytes > 0L) {
				scratch.asSlice(posBytes, uvBytes).also {
					MemorySegment.copy(uvs, 0, it, FLOAT, 0L, uvs.size)
				}
			} else if (uvs != null) scratch.asSlice(0L, 0L) else MemorySegment.NULL
			val idxSeg = if (indices != null && idxBytes > 0L) {
				scratch.asSlice(posBytes + uvBytes, idxBytes).also {
					MemorySegment.copy(indices, 0, it, INT, 0L, indices.size)
				}
			} else if (indices != null) scratch.asSlice(0L, 0L) else MemorySegment.NULL
			return native.gpuSyncMesh(
				h(),
				meshId,
				posSeg,
				positions?.size ?: 0,
				uvSeg,
				uvs?.size ?: 0,
				idxSeg,
				indices?.size ?: 0,
			)
		}

		public fun freeMesh(meshId: Int) {
			val ptr = handle ?: return
			if (meshId != 0) native.gpuFreeMesh(ptr, meshId)
		}

		public fun createTarget(): GpuTarget {
			val target = native.gpuTargetCreate(h())
			if (target == MemorySegment.NULL) throw IllegalStateException("Failed to create P2lGpuTarget")
			return GpuTarget(target)
		}

		public fun drawRig(
			target: GpuTarget,
			rig: Rig,
			pageTextures: IntArray,
			width: Int,
			height: Int,
			scale: Float,
			offsetX: Float,
			offsetY: Float,
		): Boolean {
			val pageSeg = if (pageTextures.isEmpty()) {
				MemorySegment.NULL
			} else {
				if (pageIdsCap < pageTextures.size) {
					val nextCap = maxOf(pageTextures.size, 16)
					pageIdsSeg = scratchArena.allocate(INT, nextCap.toLong())
					pageIdsCap = nextCap
				}
				MemorySegment.copy(pageTextures, 0, pageIdsSeg, INT, 0L, pageTextures.size)
				pageIdsSeg
			}
			return native.gpuDrawRig(
				h(),
				target.targetHandle(),
				rig.nativeHandle(),
				pageSeg,
				pageTextures.size,
				width,
				height,
				scale,
				offsetX,
				offsetY,
			)
		}

		public fun drawCanvasScene(
			target: GpuTarget,
			width: Int,
			height: Int,
			sx: Float,
			tx: Float,
			sy: Float,
			ty: Float,
			encoder: GpuSceneEncoder,
		): Boolean {
			val trSeg = fixedScratch.asSlice(24L, 16L)
			trSeg.set(FLOAT, 0L, sx)
			trSeg.set(FLOAT, 4L, tx)
			trSeg.set(FLOAT, 8L, sy)
			trSeg.set(FLOAT, 12L, ty)
			val words = encoder.wordCount.toLong()
			val cmdSeg = if (words == 0L) MemorySegment.NULL else encoder.bufferSegment()
			return native.gpuDrawCanvasScene(h(), target.targetHandle(), width, height, trSeg, cmdSeg, words)
		}

		public inner class GpuTarget internal constructor(private var targetPtr: MemorySegment?) : AutoCloseable {
			internal fun targetHandle(): MemorySegment = checkNotNull(targetPtr) { "GpuTarget is closed" }

			public val isClosed: Boolean get() = targetPtr == null

			public fun ensure(width: Int, height: Int, samples: Int = 0, scale: Int = 1): GpuTargetInfo? {
				val devPtr = handle ?: return null
				val tgtPtr = targetPtr ?: return null
				val outTex = fixedScratch.asSlice(0L, 8L)
				val outW = fixedScratch.asSlice(8L, 4L)
				val outH = fixedScratch.asSlice(12L, 4L)
				val outFmt = fixedScratch.asSlice(16L, 4L)
				if (!native.gpuTargetEnsure(devPtr, tgtPtr, width, height, samples, scale, outTex, outW, outH, outFmt)) {
					return null
				}
				return GpuTargetInfo(
					nativeTexture = outTex.get(LONG, 0L),
					capacityWidth = outW.get(INT, 0L),
					capacityHeight = outH.get(INT, 0L),
					nativeFormat = outFmt.get(INT, 0L),
				)
			}

			/** Returns the OpenGL resolve FBO handle backing this target (0 on non-OpenGL backends or before [ensure]). */
			public fun glFramebuffer(): Int {
				val tgtPtr = targetPtr ?: return 0
				return native.gpuTargetGlFramebuffer(tgtPtr)
			}

			/** Updates the external resource state left on this target's resolve texture by the host graphics engine (e.g. Skia D3D12 `COPY_SOURCE`). */
			public fun notifyNativeState(nativeState: Int) {
				val devPtr = handle ?: return
				val tgtPtr = targetPtr ?: return
				native.gpuTargetNotifyState(devPtr, tgtPtr, nativeState)
			}

			/** Reads back top-left [width] × [height] premultiplied RGBA8 pixels directly into [destAddress] (`width * height * 4` bytes). */
			public fun readPixelsToAddress(width: Int, height: Int, destAddress: Long): Boolean {
				val devPtr = handle ?: return false
				val tgtPtr = targetPtr ?: return false
				if (destAddress == 0L || width <= 0 || height <= 0) return false
				val byteLen = width.toLong() * height.toLong() * 4L
				val destSeg = MemorySegment.ofAddress(destAddress).reinterpret(byteLen)
				return native.gpuTargetReadPixels(devPtr, tgtPtr, width, height, destSeg)
			}

			public fun readPixelsInto(width: Int, height: Int, out: ByteArray): Boolean {
				val devPtr = handle ?: return false
				val tgtPtr = targetPtr ?: return false
				if (width <= 0 || height <= 0) return false
				val byteLenLong = width.toLong() * height.toLong() * 4L
				if (byteLenLong > Int.MAX_VALUE || out.size < byteLenLong.toInt()) return false
				val byteLen = byteLenLong.toInt()
				val buf = ensureUploadBytes(byteLenLong)
				if (!native.gpuTargetReadPixels(devPtr, tgtPtr, width, height, buf)) return false
				MemorySegment.copy(buf, BYTE, 0L, out, 0, byteLen)
				return true
			}

			public fun readPixels(width: Int, height: Int): ByteArray? {
				if (width <= 0 || height <= 0) return null
				val byteLenLong = width.toLong() * height.toLong() * 4L
				if (byteLenLong > Int.MAX_VALUE) return null
				val out = ByteArray(byteLenLong.toInt())
				return if (readPixelsInto(width, height, out)) out else null
			}

			override fun close() {
				val tgt = targetPtr ?: return
				targetPtr = null
				val dev = handle
				if (dev != null) native.gpuTargetDestroy(dev, tgt)
			}
		}

		override fun close() {
			val ptr = handle ?: return
			handle = null
			runCatching { native.gpuDestroy(ptr) }
			runCatching { uploadArena.close() }
			runCatching { scratchArena.close() }
		}
	}

	/**
	 * Reusable zero-GC off-heap binary command encoder for `p2l_gpu_draw_canvas_scene` (ABI 1.7).
	 * Every encoded word is 4-byte aligned in native byte order; array payloads copy via bulk [MemorySegment.copy].
	 */
	public class GpuSceneEncoder(initialWords: Int = 4096) : AutoCloseable {
		private var arena: Arena = Arena.ofShared()
		private var capacityWords: Int = initialWords.coerceAtLeast(256)
		private var segment: MemorySegment = arena.allocate(INT, capacityWords.toLong())
		public var wordCount: Int = 0
			private set

		internal fun bufferSegment(): MemorySegment = segment

		public fun reset() {
			wordCount = 0
		}

		private fun ensureExtra(words: Int) {
			val needed = wordCount + words
			if (needed <= capacityWords) return
			var nextCap = capacityWords
			while (nextCap < needed) nextCap = nextCap shl 1
			val nextArena = Arena.ofShared()
			val nextSeg = nextArena.allocate(INT, nextCap.toLong())
			if (wordCount > 0) {
				MemorySegment.copy(segment, 0L, nextSeg, 0L, wordCount.toLong() * 4L)
			}
			val oldArena = arena
			arena = nextArena
			segment = nextSeg
			capacityWords = nextCap
			oldArena.close()
		}

		private fun putInt(v: Int) {
			segment.set(INT, wordCount.toLong() * 4L, v)
			wordCount++
		}

		private fun putFloat(v: Float) {
			segment.set(FLOAT, wordCount.toLong() * 4L, v)
			wordCount++
		}

		private fun putFloats(values: FloatArray, count: Int = values.size) {
			if (count <= 0) return
			MemorySegment.copy(values, 0, segment, FLOAT, wordCount.toLong() * 4L, count)
			wordCount += count
		}

		public fun drawLeaf(
			meshId: Int,
			textureId: Int,
			blendMode: Int,
			alphaMode: Int,
			flags: Int,
			opacity: Float,
			multR: Float,
			multG: Float,
			multB: Float,
			scrR: Float,
			scrG: Float,
			scrB: Float,
			tintR: Float = 0f,
			tintG: Float = 0f,
			tintB: Float = 0f,
			tintA: Float = 0f,
			maskMeshIds: IntArray? = null,
			maskTextureIds: IntArray? = null,
			maskCount: Int = 0,
		) {
			val hasTint = (flags and GPU_LEAF_HAS_TINT) != 0
			val mCount = if (maskMeshIds != null && maskTextureIds != null) maskCount.coerceAtLeast(0) else 0
			ensureExtra(14 + (if (hasTint) 4 else 0) + mCount * 2)
			putInt(GPU_CMD_DRAW_LEAF)
			putInt(meshId)
			putInt(textureId)
			putInt(blendMode)
			putInt(alphaMode)
			putInt(flags)
			putFloat(opacity)
			putFloat(multR); putFloat(multG); putFloat(multB)
			putFloat(scrR); putFloat(scrG); putFloat(scrB)
			if (hasTint) {
				putFloat(tintR); putFloat(tintG); putFloat(tintB); putFloat(tintA)
			}
			putInt(mCount)
			for (i in 0 until mCount) {
				putInt(maskMeshIds!![i])
				putInt(maskTextureIds!![i])
			}
		}

		public fun beginGroup(
			blendMode: Int,
			alphaMode: Int,
			flags: Int,
			opacity: Float,
			multR: Float,
			multG: Float,
			multB: Float,
			scrR: Float,
			scrG: Float,
			scrB: Float,
			maskMeshIds: IntArray? = null,
			maskTextureIds: IntArray? = null,
			maskCount: Int = 0,
		) {
			val mCount = if (maskMeshIds != null && maskTextureIds != null) maskCount.coerceAtLeast(0) else 0
			ensureExtra(12 + mCount * 2)
			putInt(GPU_CMD_BEGIN_GROUP)
			putInt(blendMode)
			putInt(alphaMode)
			putInt(flags)
			putFloat(opacity)
			putFloat(multR); putFloat(multG); putFloat(multB)
			putFloat(scrR); putFloat(scrG); putFloat(scrB)
			putInt(mCount)
			for (i in 0 until mCount) {
				putInt(maskMeshIds!![i])
				putInt(maskTextureIds!![i])
			}
		}

		public fun endGroup() {
			ensureExtra(1)
			putInt(GPU_CMD_END_GROUP)
		}

		public fun lineBatch(argb: Int, width: Float, segments: FloatArray) {
			val segCount = segments.size / 4
			if (segCount <= 0) return
			val floats = segCount * 4
			ensureExtra(4 + floats)
			putInt(GPU_CMD_LINE_BATCH)
			putInt(argb)
			putFloat(width)
			putInt(segCount)
			putFloats(segments, floats)
		}

		public fun pointBatch(fillArgb: Int, strokeArgb: Int, radius: Float, ring: Float, centers: FloatArray) {
			val ptCount = centers.size / 2
			if (ptCount <= 0) return
			val floats = ptCount * 2
			ensureExtra(6 + floats)
			putInt(GPU_CMD_POINT_BATCH)
			putInt(fillArgb)
			putInt(strokeArgb)
			putFloat(radius)
			putFloat(ring)
			putInt(ptCount)
			putFloats(centers, floats)
		}

		public fun polylineBatch(argb: Int, width: Float, closed: Boolean, points: FloatArray) {
			val ptCount = points.size / 2
			if (ptCount < 2) return
			val floats = ptCount * 2
			ensureExtra(5 + floats)
			putInt(GPU_CMD_POLYLINE_BATCH)
			putInt(argb)
			putFloat(width)
			putInt(if (closed) 1 else 0)
			putInt(ptCount)
			putFloats(points, floats)
		}

		public fun fillBatch(argb: Int, contours: List<FloatArray>) {
			var validContours = 0
			var totalWords = 3
			for (c in contours) {
				val v = c.size / 2
				if (v >= 3) {
					validContours++
					totalWords += 1 + v * 2
				}
			}
			if (validContours == 0) return
			ensureExtra(totalWords)
			putInt(GPU_CMD_FILL_BATCH)
			putInt(argb)
			putInt(validContours)
			for (c in contours) {
				val v = c.size / 2
				if (v >= 3) {
					putInt(v)
					putFloats(c, v * 2)
				}
			}
		}

		public fun textureQuad(
			textureId: Int,
			nearest: Boolean,
			alpha: Float,
			c0x: Float, c0y: Float,
			c1x: Float, c1y: Float,
			c2x: Float, c2y: Float,
			c3x: Float, c3y: Float,
			u0: Float, v0: Float,
			u1: Float, v1: Float,
			clipRects: FloatArray? = null,
		) {
			val clipCount = (clipRects?.size ?: 0) / 4
			val clipFloats = clipCount * 4
			ensureExtra(21 + clipFloats)
			putInt(GPU_CMD_TEXTURE_QUAD)
			putInt(textureId)
			putInt(if (nearest) GPU_QUAD_NEAREST_MAG else 0)
			putFloat(alpha)
			putFloat(c0x); putFloat(c0y)
			putFloat(c1x); putFloat(c1y)
			putFloat(c2x); putFloat(c2y)
			putFloat(c3x); putFloat(c3y)
			putFloat(u0); putFloat(v0)
			putFloat(u1); putFloat(v0)
			putFloat(u0); putFloat(v1)
			putFloat(u1); putFloat(v1)
			putInt(clipCount)
			if (clipCount > 0 && clipRects != null) {
				putFloats(clipRects, clipFloats)
			}
		}

		override fun close() {
			wordCount = 0
			runCatching { arena.close() }
		}
	}

	public companion object {
		private val threadScratch = ThreadLocal.withInitial(::ThreadScratch)
		private val ADDRESS = ValueLayout.ADDRESS
		private val BYTE = ValueLayout.JAVA_BYTE
		private val INT = ValueLayout.JAVA_INT
		private val LONG = ValueLayout.JAVA_LONG
		private val FLOAT = ValueLayout.JAVA_FLOAT

		private fun MemorySegment.readCStringOrNull(): String? =
			if (this == MemorySegment.NULL) null else reinterpret(Long.MAX_VALUE).getString(0, Charsets.UTF_8)

		public const val MODEL_NONE: Int = 0
		public const val MODEL_P2LRT: Int = 1
		public const val MODEL_CUBISM: Int = 2

		public const val STAGE_CLIPS: Int = 1
		public const val STAGE_EXPRESSIONS: Int = 2
		public const val STAGE_BEHAVIORS: Int = 4
		public const val STAGE_POSES: Int = 8
		public const val STAGE_PHYSICS: Int = 16
		public const val STAGE_SIM: Int = 32
		public const val STAGE_GRAPH: Int = 64
		public const val STAGE_ALL: Int = 127

		public const val HIT_ALPHA_MASK: Int = 1
		public const val HIT_OCCLUDERS: Int = 2

		public const val TOUCH_PASSTHROUGH: Int = 0
		public const val TOUCH_INTERACTIVE: Int = 1
		public const val TOUCH_OCCLUDER: Int = 2

		public const val BLINK: Int = 1
		public const val BREATH: Int = 2
		public const val LOOK: Int = 4
		public const val LIP_SYNC: Int = 8

		public const val MESH_VISIBLE: Int = 1
		public const val MESH_VISIBILITY_CHANGED: Int = 2
		public const val MESH_OPACITY_CHANGED: Int = 4
		public const val MESH_DRAW_ORDER_CHANGED: Int = 8
		public const val MESH_RENDER_ORDER_CHANGED: Int = 16
		public const val MESH_VERTICES_CHANGED: Int = 32
		public const val MESH_COLORS_CHANGED: Int = 64
		private const val MESH_ALL_CHANGED: Int = 127

		public const val RENDER_STRAIGHT: Int = 1
		public const val RENDER_KEEP: Int = 2

		public const val GROUP_PASS_THROUGH: Int = 0
		public const val GROUP_SORTED: Int = 1
		public const val GROUP_ISOLATED: Int = 2

		public const val GPU_BACKEND_NONE: Int = 0
		public const val GPU_BACKEND_SOFTWARE: Int = 1
		public const val GPU_BACKEND_METAL: Int = 2
		public const val GPU_BACKEND_D3D12: Int = 3
		public const val GPU_BACKEND_OPENGL: Int = 4

		public const val GPU_PIXEL_BGRA8_PREMUL: Int = 0
		public const val GPU_PIXEL_RGBA8_PREMUL: Int = 1
		public const val GPU_PIXEL_RGBA8_STRAIGHT: Int = 2
		public const val GPU_PIXEL_BGRA8_STRAIGHT: Int = 3

		public const val GPU_FILTER_NEAREST: Int = 0
		public const val GPU_FILTER_BILINEAR: Int = 1
		public const val GPU_FILTER_TRILINEAR: Int = 2
		public const val GPU_FILTER_ANISO_4X: Int = 4
		public const val GPU_FILTER_ANISO_8X: Int = 8
		public const val GPU_FILTER_ANISO_16X: Int = 16

		public const val GPU_CMD_DRAW_LEAF: Int = 1
		public const val GPU_CMD_BEGIN_GROUP: Int = 2
		public const val GPU_CMD_END_GROUP: Int = 3
		public const val GPU_CMD_LINE_BATCH: Int = 4
		public const val GPU_CMD_POINT_BATCH: Int = 5
		public const val GPU_CMD_POLYLINE_BATCH: Int = 6
		public const val GPU_CMD_FILL_BATCH: Int = 7
		public const val GPU_CMD_TEXTURE_QUAD: Int = 8

		public const val GPU_LEAF_INVERT_MASK: Int = 1
		public const val GPU_LEAF_CULL_BACKFACES: Int = 2
		public const val GPU_LEAF_NEAREST_MAG: Int = 4
		public const val GPU_LEAF_HAS_TINT: Int = 8

		public const val GPU_GROUP_INVERT_MASK: Int = 1
		public const val GPU_QUAD_NEAREST_MAG: Int = 1

		/** The render command closing an isolated group ([Rig.renderCommands]). */
		public const val END_GROUP: Int = -1

		/** The render command opening the isolated group of [part]. */
		public fun beginGroup(part: Int): Int = -2 - part

		/** The part whose group [command] opens, or -1 for a mesh or a group's end. */
		public fun groupPart(command: Int): Int = if (command <= -2) -2 - command else -1

		private val name = System.mapLibraryName("p2l_runtime")

		/** The native library file, or null when none is configured or found. */
		public fun locate(): File? {
			System.getProperty("psd2live.runtime.library")?.takeIf { it.isNotBlank() }?.let { return File(it).takeIf(File::isFile) }
			System.getenv("PSD2LIVE_RUNTIME")?.takeIf { it.isNotBlank() }?.let { File(it) }?.let { f ->
				return if (f.isDirectory) File(f, name).takeIf(File::isFile) else f.takeIf(File::isFile)
			}
			System.getProperty("psd2live.runtime.dir")?.takeIf { it.isNotBlank() }?.let { File(it, name) }?.takeIf(File::isFile)?.let { return it }
			// A packaged app keeps it among its resources.
			System.getProperty("compose.application.resources.dir")?.let { File(it, name) }?.takeIf(File::isFile)?.let { return it }
			// Windows ends the default library path with ".", the working directory. That is often the folder of the project
			// being opened, and a library lying there must not be loaded.
			return System.getProperty("java.library.path").orEmpty().split(File.pathSeparator).map(::File).filter(File::isAbsolute)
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
		private var primaryInitFailed: Boolean = false
		private val extraLibraries = ConcurrentHashMap<String, Bindings>()

		/**
		 * The runtime from [library] (or [locate]d), or null when there is none or its ABI does not match the
		 * bindings' (a library without `p2l_abi_version` predates ABI 1.0).
		 */
		public fun load(library: File? = locate()): P2lRuntime? {
			library ?: return null
			val canonical = try {
				library.canonicalPath
			} catch (_: java.io.IOException) {
				return null
			}
			val bindings: Bindings = try {
				synchronized(loadLock) {
					if (primaryPath == null && !primaryInitFailed) {
						val lookup = SymbolLookup.libraryLookup(library.toPath(), Arena.global())
						if (!validateLookup(lookup)) return null
						pendingPrimaryLookup = lookup
						try {
							val primary = PrimaryBindings
							primaryPath = canonical
							primary
						} catch (e: Throwable) {
							primaryInitFailed = true
							throw e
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
