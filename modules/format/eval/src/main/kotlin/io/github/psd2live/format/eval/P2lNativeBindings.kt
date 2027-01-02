/** Unified JDK FFM bindings, layout constants, and primary static-final holder for `p2l_runtime`. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.RigIR
import java.io.File
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap

internal val P2L_ADDRESS = ValueLayout.ADDRESS
internal val P2L_BYTE = ValueLayout.JAVA_BYTE
internal val P2L_INT = ValueLayout.JAVA_INT
internal val P2L_LONG = ValueLayout.JAVA_LONG
internal val P2L_FLOAT = ValueLayout.JAVA_FLOAT

internal const val P2L_MESH_ALL_CHANGED: Int = 127

internal fun MemorySegment.readP2lCStringOrNull(): String? =
	if (this == MemorySegment.NULL) null else reinterpret(Long.MAX_VALUE).getString(0, Charsets.UTF_8)

@Volatile
private var pendingPrimaryLookup: SymbolLookup? = null

internal val P2L_REQUIRED_SYMBOLS: List<String> = listOf(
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

internal fun isP2lCompatibleAbi(abi: Int): Boolean =
	(abi ushr 16) == P2lRuntime.ABI_MAJOR && (abi and 0xffff) >= P2lRuntime.ABI_MINOR

internal fun validateP2lLookup(lookup: SymbolLookup, readAbi: (MemorySegment) -> Int = ::readP2lAbiVersion): Boolean {
	val abiSymbol = lookup.find("p2l_abi_version").orElse(null) ?: return false
	val abi = readAbi(abiSymbol)
	if (!isP2lCompatibleAbi(abi)) return false
	for (symbol in P2L_REQUIRED_SYMBOLS) {
		if (lookup.find(symbol).isEmpty) return false
	}
	return true
}

internal fun readP2lAbiVersion(symbol: MemorySegment): Int =
	Linker.nativeLinker().downcallHandle(symbol, FunctionDescriptor.of(P2L_INT), Linker.Option.critical(false)).invokeExact() as Int

private val p2lLibraryName: String = System.mapLibraryName("p2l_runtime")
private val p2lLoadLock = Any()
private var p2lPrimaryPath: String? = null
private var p2lPrimaryInitFailed: Boolean = false
private val p2lExtraLibraries = ConcurrentHashMap<String, P2lNativeBindings>()

internal fun p2lLocateLibrary(): File? {
	System.getProperty("psd2live.runtime.library")?.takeIf { it.isNotBlank() }?.let { return File(it).takeIf(File::isFile) }
	System.getenv("PSD2LIVE_RUNTIME")?.takeIf { it.isNotBlank() }?.let { File(it) }?.let { f ->
		return if (f.isDirectory) File(f, p2lLibraryName).takeIf(File::isFile) else f.takeIf(File::isFile)
	}
	System.getProperty("psd2live.runtime.dir")?.takeIf { it.isNotBlank() }?.let { File(it, p2lLibraryName) }?.takeIf(File::isFile)?.let { return it }
	System.getProperty("compose.application.resources.dir")?.let { File(it, p2lLibraryName) }?.takeIf(File::isFile)?.let { return it }
	// Windows ends the default library path with ".", the working directory; never load a library from CWD.
	return System.getProperty("java.library.path").orEmpty().split(File.pathSeparator).map(::File).filter(File::isAbsolute)
		.map { File(it, p2lLibraryName) }.firstOrNull(File::isFile)
}

internal fun p2lLoadBindings(library: File?): P2lNativeBindings? {
	library ?: return null
	val canonical = try {
		library.canonicalPath
	} catch (_: IOException) {
		return null
	}
	val bindings: P2lNativeBindings = try {
		synchronized(p2lLoadLock) {
			if (p2lPrimaryPath == null && !p2lPrimaryInitFailed) {
				val lookup = SymbolLookup.libraryLookup(library.toPath(), Arena.global())
				if (!validateP2lLookup(lookup)) return null
				pendingPrimaryLookup = lookup
				try {
					val primary = P2lPrimaryBindings.instance
					p2lPrimaryPath = canonical
					primary
				} catch (e: Throwable) {
					p2lPrimaryInitFailed = true
					throw e
				} finally {
					pendingPrimaryLookup = null
				}
			} else if (p2lPrimaryPath == canonical) {
				P2lPrimaryBindings.instance
			} else {
				p2lExtraLibraries[canonical] ?: run {
					val lookup = SymbolLookup.libraryLookup(library.toPath(), Arena.global())
					if (!validateP2lLookup(lookup)) return null
					P2lNativeBindings(lookup).also { p2lExtraLibraries[canonical] = it }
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
	val abi = try {
		bindings.abiVersion()
	} catch (_: UnsatisfiedLinkError) {
		return null
	} catch (_: LinkageError) {
		return null
	}
	return bindings.takeIf { isP2lCompatibleAbi(abi) }
}

private val p2lEncoder: RuntimeRigEncoder? by lazy {
	ServiceLoader.load(RuntimeRigEncoder::class.java).firstOrNull()
}

internal fun p2lEncodeIr(ir: RigIR): ByteArray =
	(p2lEncoder ?: error("No RuntimeRigEncoder provider found on classpath (missing :targets:runtime)")).encode(ir)

internal fun p2lSetCubismCore(native: P2lNativeBindings, libraryPath: String?): Int = Arena.ofConfined().use { arena ->
	val pathSeg = if (libraryPath.isNullOrBlank()) MemorySegment.NULL else arena.allocateFrom(libraryPath)
	val error = arena.allocate(512L)
	if (!native.setCubismCore(pathSeg, error, 512L)) {
		val msg = error.getString(0, Charsets.UTF_8).ifBlank { "Cubism host layer is unavailable in this p2l_runtime library" }
		throw IllegalArgumentException(msg)
	}
	native.cubismCoreVersion()
}

internal fun p2lLoadRigBytes(native: P2lNativeBindings, bytes: ByteArray): MemorySegment = Arena.ofConfined().use { arena ->
	val data = arena.allocateFrom(P2L_BYTE, *bytes)
	val error = arena.allocate(512L)
	val handle = native.rigLoad(data, bytes.size.toLong(), error, 512L)
	if (handle == MemorySegment.NULL) throw IllegalArgumentException(error.getString(0, Charsets.UTF_8))
	handle
}

internal fun p2lLoadRigFile(native: P2lNativeBindings, path: Path): MemorySegment = Arena.ofConfined().use { arena ->
	val pathSeg = arena.allocateFrom(path.toAbsolutePath().normalize().toString())
	val error = arena.allocate(512L)
	val handle = native.rigLoadFile(pathSeg, 0, error, 512L)
	if (handle == MemorySegment.NULL) {
		throw IllegalArgumentException(error.getString(0, Charsets.UTF_8).ifBlank { "p2l_rig_load_file unavailable" })
	}
	handle
}

internal fun p2lLoadModelBytes(native: P2lNativeBindings, bytes: ByteArray): MemorySegment = Arena.ofConfined().use { arena ->
	val data = arena.allocateFrom(P2L_BYTE, *bytes)
	val error = arena.allocate(512L)
	val handle = native.modelLoad(data, bytes.size.toLong(), 0, error, 512L)
	if (handle == MemorySegment.NULL) throw IllegalArgumentException(error.getString(0, Charsets.UTF_8))
	handle
}

internal fun p2lLoadModelFile(native: P2lNativeBindings, path: Path): MemorySegment = Arena.ofConfined().use { arena ->
	val pathSeg = arena.allocateFrom(path.toAbsolutePath().normalize().toString())
	val error = arena.allocate(512L)
	val handle = native.modelLoadFile(pathSeg, 0, error, 512L)
	if (handle == MemorySegment.NULL) {
		throw IllegalArgumentException(error.getString(0, Charsets.UTF_8).ifBlank { "p2l_model_load_file unavailable" })
	}
	handle
}

/**
 * Static-final holder for the primary loaded `p2l_runtime` library bindings.
 * HotSpot C2 constant-folds the `static final` instance and CHA-devirtualizes [P2lNativeBindings] into direct native calls.
 */
private object P2lPrimaryBindings {
	val instance: P2lNativeBindings =
		P2lNativeBindings(checkNotNull(pendingPrimaryLookup) { "Primary P2lRuntime lookup not initialized" })
}

internal class P2lNativeBindings(private val lookup: SymbolLookup) {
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

	private val p2lRigLoad = downcall("p2l_rig_load", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_LONG, P2L_ADDRESS, P2L_LONG))
	private val p2lRigFree = downcall("p2l_rig_free", FunctionDescriptor.ofVoid(P2L_ADDRESS))
	private val p2lModelLoad = downcall("p2l_model_load", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_LONG, P2L_INT, P2L_ADDRESS, P2L_LONG))
	private val p2lModelFree = downcall("p2l_model_free", FunctionDescriptor.ofVoid(P2L_ADDRESS))
	private val p2lRigCreate = downcall("p2l_rig_create", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_LONG))
	private val p2lRigFailure = downcall("p2l_rig_failure", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lVersion = downcall("p2l_version", FunctionDescriptor.of(P2L_ADDRESS), critical = true)
	private val p2lAbiVersion = downcall("p2l_abi_version", FunctionDescriptor.of(P2L_INT), critical = true)
	private val p2lParameterCount = downcall("p2l_parameter_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lParameterId = downcall("p2l_parameter_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lParameterValues = downcall("p2l_parameter_values", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lEvaluate = downcall("p2l_evaluate", FunctionDescriptor.ofVoid(P2L_ADDRESS))
	private val p2lUpdate = downcall("p2l_update", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_FLOAT))
	private val p2lUpdateStages = downcall("p2l_update_stages", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_FLOAT, P2L_INT))
	private val p2lPhysicsReset = downcall("p2l_physics_reset", FunctionDescriptor.ofVoid(P2L_ADDRESS), critical = true)
	private val p2lClipCount = downcall("p2l_clip_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lClipId = downcall("p2l_clip_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lPlay = downcall("p2l_play", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshCount = downcall("p2l_mesh_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lMeshId = downcall("p2l_mesh_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshVertexCount = downcall("p2l_mesh_vertex_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshVertices = downcall("p2l_mesh_vertices", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshOpacity = downcall("p2l_mesh_opacity", FunctionDescriptor.of(P2L_FLOAT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshDrawOrder = downcall("p2l_mesh_draw_order", FunctionDescriptor.of(P2L_FLOAT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lRenderOrder = downcall("p2l_render_order", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lCanvas = downcall("p2l_canvas", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lParameterRange = downcall("p2l_parameter_range", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lParameterCurrent = downcall("p2l_parameter_current", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lBehaviors = downcall("p2l_behaviors", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshUvs = downcall("p2l_mesh_uvs", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshIndices = downcall("p2l_mesh_indices", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lMeshTexture = downcall("p2l_mesh_texture", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshBlend = downcall("p2l_mesh_blend", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lMeshMasks = downcall("p2l_mesh_masks", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lMeshColors = downcall("p2l_mesh_colors", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lMeshAlphaBlend = downcall("p2l_mesh_alpha_blend", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lRenderCommands = downcall("p2l_render_commands", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lPartCount = downcall("p2l_part_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lPartId = downcall("p2l_part_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lPartGroup = downcall("p2l_part_group", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lPartMasks = downcall("p2l_part_masks", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lPartComposite = downcall("p2l_part_composite", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lAdvancedAvailable = downcall("p2l_advanced_available", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lSetAdvanced = downcall("p2l_set_advanced", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT))
	private val p2lSimReset = downcall("p2l_sim_reset", FunctionDescriptor.ofVoid(P2L_ADDRESS), critical = true)

	private val p2lCubismHostEnabled = optional("p2l_cubism_host_enabled", FunctionDescriptor.of(P2L_BYTE), critical = true)
	private val p2lSetCubismCore = optional("p2l_set_cubism_core", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_ADDRESS, P2L_LONG))
	private val p2lCubismCoreVersion = optional("p2l_cubism_core_version", FunctionDescriptor.of(P2L_INT))
	private val p2lRigLoadFile = optional("p2l_rig_load_file", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_LONG))
	private val p2lModelLoadFile = optional("p2l_model_load_file", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_LONG))
	private val p2lModelKind = optional("p2l_model_kind", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lMocVersion = optional("p2l_moc_version", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lSettled = optional("p2l_settled", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS), critical = true)
	private val p2lMeshChanges = optional("p2l_mesh_changes", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshHostOpacity = optional("p2l_mesh_host_opacity", FunctionDescriptor.of(P2L_FLOAT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lSetMeshOpacity = optional("p2l_set_mesh_opacity", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_FLOAT), critical = true)
	private val p2lMeshHostDrawOrder = optional("p2l_mesh_host_draw_order", FunctionDescriptor.of(P2L_FLOAT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lSetMeshDrawOrder = optional("p2l_set_mesh_draw_order", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_FLOAT), critical = true)
	private val p2lMeshHostColors = optional("p2l_mesh_host_colors", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lPartHostColors = optional("p2l_part_host_colors", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lClearOverrides = optional("p2l_clear_overrides", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lResetParameters = optional("p2l_reset_parameters", FunctionDescriptor.ofVoid(P2L_ADDRESS), critical = true)
	private val p2lClipIndex = optional("p2l_clip_index", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lMeshIndex = optional("p2l_mesh_index", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lPartIndex = optional("p2l_part_index", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lBoneIndex = optional("p2l_bone_index", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lExpressionIndex = optional("p2l_expression_index", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lHitAreaIndex = optional("p2l_hit_area_index", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lSurfaceIndex = optional("p2l_surface_index", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lExpressionWeight = optional("p2l_expression_weight", FunctionDescriptor.of(P2L_FLOAT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lExpressionPriority = optional("p2l_expression_priority", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lPartDrawOrder = optional("p2l_part_draw_order", FunctionDescriptor.of(P2L_FLOAT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lSetParameterOverride = optional("p2l_set_parameter_override", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_FLOAT, P2L_FLOAT), critical = true)
	private val p2lClearParameterOverrides = optional("p2l_clear_parameter_overrides", FunctionDescriptor.ofVoid(P2L_ADDRESS), critical = true)
	private val p2lLookAt = optional("p2l_look_at", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_FLOAT, P2L_FLOAT), critical = true)
	private val p2lLipSync = optional("p2l_lip_sync", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_FLOAT), critical = true)
	private val p2lExpressionCount = optional("p2l_expression_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lExpressionId = optional("p2l_expression_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lExpression = optional("p2l_expression", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lClipGroup = optional("p2l_clip_group", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lGroupClipCount = optional("p2l_group_clip_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lGroupClip = optional("p2l_group_clip", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lPlayLayer = optional("p2l_play_layer", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_INT, P2L_INT), critical = true)
	private val p2lClipFinished = optional("p2l_clip_finished", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS), critical = true)
	private val p2lPhysicsStabilize = optional("p2l_physics_stabilize", FunctionDescriptor.ofVoid(P2L_ADDRESS))
	private val p2lRender = optional("p2l_render", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_INT, P2L_ADDRESS, P2L_INT))
	private val p2lRenderTexture = optional("p2l_render_texture", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_INT, P2L_INT))
	private val p2lTextureCount = optional("p2l_texture_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lTexturePng = optional("p2l_texture_png", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lPhysicsWind = optional("p2l_physics_wind", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_FLOAT, P2L_FLOAT), critical = true)
	private val p2lSimWind = optional("p2l_sim_wind", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_FLOAT, P2L_FLOAT), critical = true)
	private val p2lInjectExternalForce = optional("p2l_inject_external_force", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_FLOAT, P2L_FLOAT, P2L_FLOAT, P2L_FLOAT), critical = true)
	private val p2lSimGrabBegin = optional("p2l_sim_grab_begin", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_FLOAT, P2L_FLOAT, P2L_FLOAT, P2L_FLOAT, P2L_FLOAT))
	private val p2lSimGrabMove = optional("p2l_sim_grab_move", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_FLOAT, P2L_FLOAT), critical = true)
	private val p2lSimGrabEnd = optional("p2l_sim_grab_end", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lSimGrabTension = optional("p2l_sim_grab_tension", FunctionDescriptor.of(P2L_FLOAT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lSimColliders = optional("p2l_sim_colliders", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lHitAreaCount = optional("p2l_hit_area_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lHitAreaId = optional("p2l_hit_area_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lHitAreaName = optional("p2l_hit_area_name", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lHitTestEx = optional("p2l_hit_test_ex", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_FLOAT, P2L_FLOAT, P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lMeshTouchPolicy = optional("p2l_mesh_touch_policy", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lMeshBounds = optional("p2l_mesh_bounds", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lOccupiedRects = optional("p2l_occupied_rects", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_INT))
	private val p2lGraphInputCount = optional("p2l_graph_input_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lGraphInputName = optional("p2l_graph_input_name", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lGraphInputIndex = optional("p2l_graph_input_index", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lGraphSetInput = optional("p2l_graph_set_input", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_FLOAT), critical = true)
	private val p2lGraphInput = optional("p2l_graph_input", FunctionDescriptor.of(P2L_FLOAT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lStateMachineCount = optional("p2l_state_machine_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lStateMachineId = optional("p2l_state_machine_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lStateMachineState = optional("p2l_state_machine_state", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lStateMachineStateId = optional("p2l_state_machine_state_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_INT), critical = true)
	private val p2lSurfaceCount = optional("p2l_surface_count", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lSurfaceId = optional("p2l_surface_id", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lSurfaceMesh = optional("p2l_surface_mesh", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lSurfaceScreenToUv = optional("p2l_surface_screen_to_uv", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_FLOAT, P2L_FLOAT, P2L_INT, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lFrameTelemetry = optional("p2l_frame_telemetry", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lGpuCreateMetal = optional("p2l_gpu_create_metal", FunctionDescriptor.of(P2L_ADDRESS, P2L_LONG, P2L_LONG, P2L_ADDRESS, P2L_LONG))
	private val p2lGpuCreateD3d12 = optional("p2l_gpu_create_d3d12", FunctionDescriptor.of(P2L_ADDRESS, P2L_LONG, P2L_LONG, P2L_ADDRESS, P2L_LONG))
	private val p2lGpuCreateOpenGlCurrent = optional("p2l_gpu_create_opengl_current", FunctionDescriptor.of(P2L_ADDRESS, P2L_BYTE, P2L_ADDRESS, P2L_LONG))
	private val p2lGpuCreateSoftware = optional("p2l_gpu_create_software", FunctionDescriptor.of(P2L_ADDRESS))
	private val p2lGpuDestroy = optional("p2l_gpu_destroy", FunctionDescriptor.ofVoid(P2L_ADDRESS))
	private val p2lGpuBackend = optional("p2l_gpu_backend", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lGpuAdapterName = optional("p2l_gpu_adapter_name", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS), critical = true)
	private val p2lGpuUploadTexture = optional("p2l_gpu_upload_texture", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_INT, P2L_INT, P2L_BYTE, P2L_INT))
	private val p2lGpuUpdateTexture = optional("p2l_gpu_update_texture", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_INT, P2L_INT, P2L_INT, P2L_INT, P2L_ADDRESS, P2L_INT))
	private val p2lGpuSetTextureFiltering = optional("p2l_gpu_set_texture_filtering", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_INT), critical = true)
	private val p2lGpuFreeTexture = optional("p2l_gpu_free_texture", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_INT))
	private val p2lGpuSyncMesh = optional("p2l_gpu_sync_mesh", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_INT, P2L_ADDRESS, P2L_INT))
	private val p2lGpuFreeMesh = optional("p2l_gpu_free_mesh", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_INT))
	private val p2lGpuTargetCreate = optional("p2l_gpu_target_create", FunctionDescriptor.of(P2L_ADDRESS, P2L_ADDRESS))
	private val p2lGpuTargetEnsure = optional("p2l_gpu_target_ensure", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_INT, P2L_INT, P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS))
	private val p2lGpuTargetGlFramebuffer = optional("p2l_gpu_target_gl_framebuffer", FunctionDescriptor.of(P2L_INT, P2L_ADDRESS), critical = true)
	private val p2lGpuTargetNotifyState = optional("p2l_gpu_target_notify_state", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_ADDRESS, P2L_INT), critical = true)
	private val p2lGpuTargetReadPixels = optional("p2l_gpu_target_read_pixels", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_INT, P2L_ADDRESS))
	private val p2lGpuTargetDestroy = optional("p2l_gpu_target_destroy", FunctionDescriptor.ofVoid(P2L_ADDRESS, P2L_ADDRESS))
	private val p2lGpuDrawRig = optional("p2l_gpu_draw_rig", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_INT, P2L_INT, P2L_FLOAT, P2L_FLOAT, P2L_FLOAT))
	private val p2lGpuDrawCanvasScene = optional("p2l_gpu_draw_canvas_scene", FunctionDescriptor.of(P2L_BYTE, P2L_ADDRESS, P2L_ADDRESS, P2L_INT, P2L_INT, P2L_ADDRESS, P2L_ADDRESS, P2L_LONG))

	fun rigLoad(bytes: MemorySegment, len: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
		p2lRigLoad.invokeExact(bytes, len, error, errorCapacity) as MemorySegment
	fun rigFree(rig: MemorySegment) { p2lRigFree.invokeExact(rig) }
	fun modelLoad(bytes: MemorySegment, len: Long, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
		p2lModelLoad.invokeExact(bytes, len, flags, error, errorCapacity) as MemorySegment
	fun modelFree(model: MemorySegment) { p2lModelFree.invokeExact(model) }
	fun rigCreate(model: MemorySegment, error: MemorySegment, errorCapacity: Long): MemorySegment =
		p2lRigCreate.invokeExact(model, error, errorCapacity) as MemorySegment
	fun rigFailure(rig: MemorySegment): String? = (p2lRigFailure.invokeExact(rig) as MemorySegment).readP2lCStringOrNull()
	fun version(): String = (p2lVersion.invokeExact() as MemorySegment).readP2lCStringOrNull().orEmpty()
	fun abiVersion(): Int = p2lAbiVersion.invokeExact() as Int
	fun parameterCount(rig: MemorySegment): Int = p2lParameterCount.invokeExact(rig) as Int
	fun parameterId(rig: MemorySegment, index: Int): String? = (p2lParameterId.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull()
	fun parameterValues(rig: MemorySegment): MemorySegment = p2lParameterValues.invokeExact(rig) as MemorySegment
	fun evaluate(rig: MemorySegment) { p2lEvaluate.invokeExact(rig) }
	fun update(rig: MemorySegment, dt: Float) { p2lUpdate.invokeExact(rig, dt) }
	fun updateStages(rig: MemorySegment, dt: Float, stages: Int) { p2lUpdateStages.invokeExact(rig, dt, stages) }
	fun physicsReset(rig: MemorySegment) { p2lPhysicsReset.invokeExact(rig) }
	fun clipCount(rig: MemorySegment): Int = p2lClipCount.invokeExact(rig) as Int
	fun clipId(rig: MemorySegment, index: Int): String? = (p2lClipId.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull()
	fun play(rig: MemorySegment, index: Int) { p2lPlay.invokeExact(rig, index) }
	fun meshCount(rig: MemorySegment): Int = p2lMeshCount.invokeExact(rig) as Int
	fun meshId(rig: MemorySegment, index: Int): String? = (p2lMeshId.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull()
	fun meshVertexCount(rig: MemorySegment, index: Int): Int = p2lMeshVertexCount.invokeExact(rig, index) as Int
	fun meshVertices(rig: MemorySegment, index: Int): MemorySegment = p2lMeshVertices.invokeExact(rig, index) as MemorySegment
	fun meshOpacity(rig: MemorySegment, index: Int): Float = p2lMeshOpacity.invokeExact(rig, index) as Float
	fun meshDrawOrder(rig: MemorySegment, index: Int): Float = p2lMeshDrawOrder.invokeExact(rig, index) as Float
	fun renderOrder(rig: MemorySegment, out: MemorySegment, capacity: Int): Int = p2lRenderOrder.invokeExact(rig, out, capacity) as Int
	fun canvas(rig: MemorySegment, width: MemorySegment, height: MemorySegment) { p2lCanvas.invokeExact(rig, width, height) }
	fun parameterRange(rig: MemorySegment, index: Int, min: MemorySegment, max: MemorySegment, defaultValue: MemorySegment): Byte =
		p2lParameterRange.invokeExact(rig, index, min, max, defaultValue) as Byte
	fun parameterCurrent(rig: MemorySegment): MemorySegment = p2lParameterCurrent.invokeExact(rig) as MemorySegment
	fun behaviors(rig: MemorySegment, flags: Int) { p2lBehaviors.invokeExact(rig, flags) }
	fun meshUvs(rig: MemorySegment, index: Int): MemorySegment = p2lMeshUvs.invokeExact(rig, index) as MemorySegment
	fun meshIndices(rig: MemorySegment, index: Int, count: MemorySegment): MemorySegment =
		p2lMeshIndices.invokeExact(rig, index, count) as MemorySegment
	fun meshTexture(rig: MemorySegment, index: Int): Int = p2lMeshTexture.invokeExact(rig, index) as Int
	fun meshBlend(rig: MemorySegment, index: Int, culling: MemorySegment): Int = p2lMeshBlend.invokeExact(rig, index, culling) as Int
	fun meshMasks(rig: MemorySegment, index: Int, out: MemorySegment, capacity: Int, inverted: MemorySegment): Int =
		p2lMeshMasks.invokeExact(rig, index, out, capacity, inverted) as Int
	fun meshColors(rig: MemorySegment, index: Int, multiply: MemorySegment, screen: MemorySegment) {
		p2lMeshColors.invokeExact(rig, index, multiply, screen)
	}
	fun meshAlphaBlend(rig: MemorySegment, index: Int): Int = p2lMeshAlphaBlend.invokeExact(rig, index) as Int
	fun renderCommands(rig: MemorySegment, out: MemorySegment, capacity: Int): Int = p2lRenderCommands.invokeExact(rig, out, capacity) as Int
	fun partCount(rig: MemorySegment): Int = p2lPartCount.invokeExact(rig) as Int
	fun partId(rig: MemorySegment, index: Int): String? = (p2lPartId.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull()
	fun partGroup(rig: MemorySegment, index: Int, blend: MemorySegment, alphaBlend: MemorySegment, invertMask: MemorySegment): Int =
		p2lPartGroup.invokeExact(rig, index, blend, alphaBlend, invertMask) as Int
	fun partMasks(rig: MemorySegment, index: Int, out: MemorySegment, capacity: Int): Int =
		p2lPartMasks.invokeExact(rig, index, out, capacity) as Int
	fun partComposite(rig: MemorySegment, index: Int, opacity: MemorySegment, multiply: MemorySegment, screen: MemorySegment): Byte =
		p2lPartComposite.invokeExact(rig, index, opacity, multiply, screen) as Byte
	fun advancedAvailable(rig: MemorySegment): Int = p2lAdvancedAvailable.invokeExact(rig) as Int
	fun setAdvanced(rig: MemorySegment, features: Int): Int = p2lSetAdvanced.invokeExact(rig, features) as Int
	fun simReset(rig: MemorySegment) { p2lSimReset.invokeExact(rig) }

	fun cubismHostEnabled(): Boolean = p2lCubismHostEnabled?.let { (it.invokeExact() as Byte).toInt() != 0 } ?: false
	fun setCubismCore(libraryPath: MemorySegment, error: MemorySegment, errorCapacity: Long): Boolean =
		p2lSetCubismCore?.let { (it.invokeExact(libraryPath, error, errorCapacity) as Byte).toInt() != 0 } ?: false
	fun cubismCoreVersion(): Int = p2lCubismCoreVersion?.let { it.invokeExact() as Int } ?: 0
	fun rigLoadFile(filePath: MemorySegment, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
		p2lRigLoadFile?.let { it.invokeExact(filePath, flags, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
	fun modelLoadFile(filePath: MemorySegment, flags: Int, error: MemorySegment, errorCapacity: Long): MemorySegment =
		p2lModelLoadFile?.let { it.invokeExact(filePath, flags, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
	fun modelKind(rig: MemorySegment): Int = p2lModelKind?.let { it.invokeExact(rig) as Int } ?: P2lRuntime.MODEL_P2LRT
	fun mocVersion(rig: MemorySegment): Int = p2lMocVersion?.let { it.invokeExact(rig) as Int } ?: 0
	fun settled(rig: MemorySegment): Boolean = p2lSettled?.let { (it.invokeExact(rig) as Byte).toInt() != 0 } ?: false
	fun meshChanges(rig: MemorySegment, index: Int): Int = p2lMeshChanges?.let { it.invokeExact(rig, index) as Int } ?: P2L_MESH_ALL_CHANGED
	fun supportsMeshOpacity(): Boolean = p2lSetMeshOpacity != null && p2lMeshHostOpacity != null
	fun meshHostOpacity(rig: MemorySegment, index: Int): Float = p2lMeshHostOpacity?.let { it.invokeExact(rig, index) as Float } ?: 1f
	fun setMeshOpacity(rig: MemorySegment, index: Int, opacity: Float): Boolean =
		p2lSetMeshOpacity?.let { (it.invokeExact(rig, index, opacity) as Byte).toInt() != 0 } ?: false
	fun supportsMeshDrawOrder(): Boolean = p2lSetMeshDrawOrder != null && p2lMeshHostDrawOrder != null
	fun meshHostDrawOrder(rig: MemorySegment, index: Int): Float = p2lMeshHostDrawOrder?.let { it.invokeExact(rig, index) as Float } ?: Float.NaN
	fun setMeshDrawOrder(rig: MemorySegment, index: Int, drawOrder: Float): Boolean =
		p2lSetMeshDrawOrder?.let { (it.invokeExact(rig, index, drawOrder) as Byte).toInt() != 0 } ?: false
	fun meshHostColors(rig: MemorySegment, index: Int, multiply: MemorySegment, screen: MemorySegment): Boolean =
		p2lMeshHostColors?.let { (it.invokeExact(rig, index, multiply, screen) as Byte).toInt() != 0 } ?: false
	fun partHostColors(rig: MemorySegment, index: Int, multiply: MemorySegment, screen: MemorySegment): Boolean =
		p2lPartHostColors?.let { (it.invokeExact(rig, index, multiply, screen) as Byte).toInt() != 0 } ?: false
	fun clearOverrides(rig: MemorySegment, mask: Int) { p2lClearOverrides?.invokeExact(rig, mask) }
	fun resetParameters(rig: MemorySegment) { p2lResetParameters?.invokeExact(rig) }
	fun clipIndex(rig: MemorySegment, id: MemorySegment): Int = p2lClipIndex?.let { it.invokeExact(rig, id) as Int } ?: -1
	fun meshIndex(rig: MemorySegment, id: MemorySegment): Int = p2lMeshIndex?.let { it.invokeExact(rig, id) as Int } ?: -1
	fun partIndex(rig: MemorySegment, id: MemorySegment): Int = p2lPartIndex?.let { it.invokeExact(rig, id) as Int } ?: -1
	fun boneIndex(rig: MemorySegment, id: MemorySegment): Int = p2lBoneIndex?.let { it.invokeExact(rig, id) as Int } ?: -1
	fun expressionIndex(rig: MemorySegment, id: MemorySegment): Int = p2lExpressionIndex?.let { it.invokeExact(rig, id) as Int } ?: -1
	fun hitAreaIndex(rig: MemorySegment, id: MemorySegment): Int = p2lHitAreaIndex?.let { it.invokeExact(rig, id) as Int } ?: -1
	fun surfaceIndex(rig: MemorySegment, id: MemorySegment): Int = p2lSurfaceIndex?.let { it.invokeExact(rig, id) as Int } ?: -1
	fun expressionWeight(rig: MemorySegment, index: Int): Float = p2lExpressionWeight?.let { it.invokeExact(rig, index) as Float } ?: 0f
	fun expressionPriority(rig: MemorySegment, index: Int): Int = p2lExpressionPriority?.let { it.invokeExact(rig, index) as Int } ?: 0
	fun partDrawOrder(rig: MemorySegment, index: Int): Float = p2lPartDrawOrder?.let { it.invokeExact(rig, index) as Float } ?: Float.NaN
	fun setParameterOverride(rig: MemorySegment, index: Int, value: Float, weight: Float): Boolean =
		p2lSetParameterOverride?.let { (it.invokeExact(rig, index, value, weight) as Byte).toInt() != 0 } ?: false
	fun clearParameterOverrides(rig: MemorySegment) { p2lClearParameterOverrides?.invokeExact(rig) }
	fun lookAt(rig: MemorySegment, x: Float, y: Float) { p2lLookAt?.invokeExact(rig, x, y) }
	fun lipSync(rig: MemorySegment, level: Float) { p2lLipSync?.invokeExact(rig, level) }
	fun expressionCount(rig: MemorySegment): Int = p2lExpressionCount?.let { it.invokeExact(rig) as Int } ?: 0
	fun expressionId(rig: MemorySegment, index: Int): String? =
		p2lExpressionId?.let { (it.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull() }
	fun expression(rig: MemorySegment, index: Int) { p2lExpression?.invokeExact(rig, index) }
	fun clipGroup(rig: MemorySegment, index: Int): String? =
		p2lClipGroup?.let { (it.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull() }
	fun groupClipCount(rig: MemorySegment, group: MemorySegment): Int =
		p2lGroupClipCount?.let { it.invokeExact(rig, group) as Int } ?: 0
	fun groupClip(rig: MemorySegment, group: MemorySegment, entry: Int): Int =
		p2lGroupClip?.let { it.invokeExact(rig, group, entry) as Int } ?: -1
	fun playLayer(rig: MemorySegment, layer: Int, index: Int, priority: Int): Boolean =
		p2lPlayLayer?.let { (it.invokeExact(rig, layer, index, priority) as Byte).toInt() != 0 } ?: false
	fun clipFinished(rig: MemorySegment): Boolean =
		p2lClipFinished?.let { (it.invokeExact(rig) as Byte).toInt() != 0 } ?: true
	fun physicsStabilize(rig: MemorySegment) { p2lPhysicsStabilize?.invokeExact(rig) }
	fun render(rig: MemorySegment, rgba: MemorySegment, width: Int, height: Int, transform: MemorySegment, flags: Int): Boolean =
		p2lRender?.let { (it.invokeExact(rig, rgba, width, height, transform, flags) as Byte).toInt() != 0 } ?: false
	fun renderTexture(rig: MemorySegment, page: Int, rgba: MemorySegment, width: Int, height: Int): Boolean =
		p2lRenderTexture?.let { (it.invokeExact(rig, page, rgba, width, height) as Byte).toInt() != 0 } ?: false
	fun textureCount(rig: MemorySegment): Int = p2lTextureCount?.let { it.invokeExact(rig) as Int } ?: 0
	fun texturePng(rig: MemorySegment, index: Int, len: MemorySegment, width: MemorySegment, height: MemorySegment): MemorySegment =
		p2lTexturePng?.let { it.invokeExact(rig, index, len, width, height) as MemorySegment } ?: MemorySegment.NULL
	fun physicsWind(rig: MemorySegment, x: Float, y: Float) { p2lPhysicsWind?.invokeExact(rig, x, y) }
	fun simWind(rig: MemorySegment, x: Float, y: Float) { p2lSimWind?.invokeExact(rig, x, y) }
	fun injectExternalForce(rig: MemorySegment, ax: Float, ay: Float, ix: Float, iy: Float) { p2lInjectExternalForce?.invokeExact(rig, ax, ay, ix, iy) }
	fun simGrabBegin(rig: MemorySegment, x: Float, y: Float, radius: Float, compliance: Float, maxForce: Float): Int =
		p2lSimGrabBegin?.let { it.invokeExact(rig, x, y, radius, compliance, maxForce) as Int } ?: 0
	fun simGrabMove(rig: MemorySegment, grabId: Int, x: Float, y: Float): Boolean =
		p2lSimGrabMove?.let { (it.invokeExact(rig, grabId, x, y) as Byte).toInt() != 0 } ?: false
	fun simGrabEnd(rig: MemorySegment, grabId: Int): Boolean =
		p2lSimGrabEnd?.let { (it.invokeExact(rig, grabId) as Byte).toInt() != 0 } ?: false
	fun simGrabTension(rig: MemorySegment, grabId: Int): Float =
		p2lSimGrabTension?.let { it.invokeExact(rig, grabId) as Float } ?: 0f
	fun simColliders(rig: MemorySegment, out: MemorySegment, capacity: Int): Int =
		p2lSimColliders?.let { it.invokeExact(rig, out, capacity) as Int } ?: 0
	fun hitAreaCount(rig: MemorySegment): Int = p2lHitAreaCount?.let { it.invokeExact(rig) as Int } ?: 0
	fun hitAreaId(rig: MemorySegment, index: Int): String? =
		p2lHitAreaId?.let { (it.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull() }
	fun hitAreaName(rig: MemorySegment, index: Int): String? =
		p2lHitAreaName?.let { (it.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull() }
	fun hitTestEx(rig: MemorySegment, x: Float, y: Float, flags: Int, hitArea: MemorySegment, mesh: MemorySegment, u: MemorySegment, v: MemorySegment, occluded: MemorySegment): Boolean =
		p2lHitTestEx?.let { (it.invokeExact(rig, x, y, flags, hitArea, mesh, u, v, occluded) as Byte).toInt() != 0 } ?: false
	fun meshTouchPolicy(rig: MemorySegment, index: Int): Int =
		p2lMeshTouchPolicy?.let { it.invokeExact(rig, index) as Int } ?: 0
	fun meshBounds(rig: MemorySegment, index: Int, minX: MemorySegment, minY: MemorySegment, maxX: MemorySegment, maxY: MemorySegment): Boolean =
		p2lMeshBounds?.let { (it.invokeExact(rig, index, minX, minY, maxX, maxY) as Byte).toInt() != 0 } ?: false
	fun occupiedRects(rig: MemorySegment, out: MemorySegment, capacity: Int, maxRects: Int): Int =
		p2lOccupiedRects?.let { it.invokeExact(rig, out, capacity, maxRects) as Int } ?: 0
	fun graphInputCount(rig: MemorySegment): Int = p2lGraphInputCount?.let { it.invokeExact(rig) as Int } ?: 0
	fun graphInputName(rig: MemorySegment, index: Int): String? =
		p2lGraphInputName?.let { (it.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull() }
	fun graphInputIndex(rig: MemorySegment, name: MemorySegment): Int =
		p2lGraphInputIndex?.let { it.invokeExact(rig, name) as Int } ?: -1
	fun graphSetInput(rig: MemorySegment, index: Int, value: Float): Boolean =
		p2lGraphSetInput?.let { (it.invokeExact(rig, index, value) as Byte).toInt() != 0 } ?: false
	fun graphInput(rig: MemorySegment, index: Int): Float =
		p2lGraphInput?.let { it.invokeExact(rig, index) as Float } ?: 0f
	fun stateMachineCount(rig: MemorySegment): Int = p2lStateMachineCount?.let { it.invokeExact(rig) as Int } ?: 0
	fun stateMachineId(rig: MemorySegment, index: Int): String? =
		p2lStateMachineId?.let { (it.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull() }
	fun stateMachineState(rig: MemorySegment, index: Int): Int =
		p2lStateMachineState?.let { it.invokeExact(rig, index) as Int } ?: -1
	fun stateMachineStateId(rig: MemorySegment, sm: Int, state: Int): String? =
		p2lStateMachineStateId?.let { (it.invokeExact(rig, sm, state) as MemorySegment).readP2lCStringOrNull() }
	fun surfaceCount(rig: MemorySegment): Int = p2lSurfaceCount?.let { it.invokeExact(rig) as Int } ?: 0
	fun surfaceId(rig: MemorySegment, index: Int): String? =
		p2lSurfaceId?.let { (it.invokeExact(rig, index) as MemorySegment).readP2lCStringOrNull() }
	fun surfaceMesh(rig: MemorySegment, index: Int): Int =
		p2lSurfaceMesh?.let { it.invokeExact(rig, index) as Int } ?: -1
	fun surfaceScreenToUv(rig: MemorySegment, index: Int, x: Float, y: Float, hitFlags: Int, u: MemorySegment, v: MemorySegment): Boolean =
		p2lSurfaceScreenToUv?.let { (it.invokeExact(rig, index, x, y, hitFlags, u, v) as Byte).toInt() != 0 } ?: false
	fun frameTelemetry(rig: MemorySegment, settled: MemorySegment, nextWakeupMs: MemorySegment, minX: MemorySegment, minY: MemorySegment, maxX: MemorySegment, maxY: MemorySegment): Boolean =
		p2lFrameTelemetry?.let { (it.invokeExact(rig, settled, nextWakeupMs, minX, minY, maxX, maxY) as Byte).toInt() != 0 } ?: false
	fun gpuSupported(): Boolean = p2lGpuCreateSoftware != null && p2lGpuDrawRig != null && p2lGpuDrawCanvasScene != null
	fun gpuCreateMetal(mtlDevice: Long, mtlQueue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
		p2lGpuCreateMetal?.let { it.invokeExact(mtlDevice, mtlQueue, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
	fun gpuCreateD3d12(d3d12Device: Long, d3d12Queue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
		p2lGpuCreateD3d12?.let { it.invokeExact(d3d12Device, d3d12Queue, error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
	fun gpuCreateOpenGlCurrent(isGles: Boolean, error: MemorySegment, errorCapacity: Long): MemorySegment =
		p2lGpuCreateOpenGlCurrent?.let { it.invokeExact((if (isGles) 1 else 0).toByte(), error, errorCapacity) as MemorySegment } ?: MemorySegment.NULL
	fun gpuCreateSoftware(): MemorySegment =
		p2lGpuCreateSoftware?.let { it.invokeExact() as MemorySegment } ?: MemorySegment.NULL
	fun gpuDestroy(gpu: MemorySegment) { p2lGpuDestroy?.invokeExact(gpu) }
	fun gpuBackend(gpu: MemorySegment): Int = p2lGpuBackend?.let { it.invokeExact(gpu) as Int } ?: P2lRuntime.GPU_BACKEND_NONE
	fun gpuAdapterName(gpu: MemorySegment): String? =
		p2lGpuAdapterName?.let { (it.invokeExact(gpu) as MemorySegment).readP2lCStringOrNull() }
	fun gpuUploadTexture(gpu: MemorySegment, pixels: MemorySegment, width: Int, height: Int, format: Int, mipmaps: Boolean, filtering: Int): Int =
		p2lGpuUploadTexture?.let { it.invokeExact(gpu, pixels, width, height, format, (if (mipmaps) 1 else 0).toByte(), filtering) as Int } ?: 0
	fun gpuUpdateTexture(gpu: MemorySegment, textureId: Int, x: Int, y: Int, width: Int, height: Int, pixels: MemorySegment, format: Int): Boolean =
		p2lGpuUpdateTexture?.let { (it.invokeExact(gpu, textureId, x, y, width, height, pixels, format) as Byte).toInt() != 0 } ?: false
	fun gpuSetTextureFiltering(gpu: MemorySegment, textureId: Int, filtering: Int): Boolean =
		p2lGpuSetTextureFiltering?.let { (it.invokeExact(gpu, textureId, filtering) as Byte).toInt() != 0 } ?: false
	fun gpuFreeTexture(gpu: MemorySegment, textureId: Int) { p2lGpuFreeTexture?.invokeExact(gpu, textureId) }
	fun gpuSyncMesh(gpu: MemorySegment, meshId: Int, positions: MemorySegment, positionFloats: Int, uvs: MemorySegment, uvFloats: Int, indices: MemorySegment, indexCount: Int): Boolean =
		p2lGpuSyncMesh?.let { (it.invokeExact(gpu, meshId, positions, positionFloats, uvs, uvFloats, indices, indexCount) as Byte).toInt() != 0 } ?: false
	fun gpuFreeMesh(gpu: MemorySegment, meshId: Int) { p2lGpuFreeMesh?.invokeExact(gpu, meshId) }
	fun gpuTargetCreate(gpu: MemorySegment): MemorySegment =
		p2lGpuTargetCreate?.let { it.invokeExact(gpu) as MemorySegment } ?: MemorySegment.NULL
	fun gpuTargetEnsure(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, samples: Int, scale: Int, outNativeTex: MemorySegment, outCapW: MemorySegment, outCapH: MemorySegment, outFormat: MemorySegment): Boolean =
		p2lGpuTargetEnsure?.let { (it.invokeExact(gpu, target, width, height, samples, scale, outNativeTex, outCapW, outCapH, outFormat) as Byte).toInt() != 0 } ?: false
	fun gpuTargetGlFramebuffer(target: MemorySegment): Int =
		p2lGpuTargetGlFramebuffer?.let { it.invokeExact(target) as Int } ?: 0
	fun gpuTargetNotifyState(gpu: MemorySegment, target: MemorySegment, nativeState: Int) { p2lGpuTargetNotifyState?.invokeExact(gpu, target, nativeState) }
	fun gpuTargetReadPixels(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, outRgbaPremul: MemorySegment): Boolean =
		p2lGpuTargetReadPixels?.let { (it.invokeExact(gpu, target, width, height, outRgbaPremul) as Byte).toInt() != 0 } ?: false
	fun gpuTargetDestroy(gpu: MemorySegment, target: MemorySegment) { p2lGpuTargetDestroy?.invokeExact(gpu, target) }
	fun gpuDrawRig(gpu: MemorySegment, target: MemorySegment, rig: MemorySegment, pageTextures: MemorySegment, pageCount: Int, width: Int, height: Int, scale: Float, offsetX: Float, offsetY: Float): Boolean =
		p2lGpuDrawRig?.let { (it.invokeExact(gpu, target, rig, pageTextures, pageCount, width, height, scale, offsetX, offsetY) as Byte).toInt() != 0 } ?: false
	fun gpuDrawCanvasScene(gpu: MemorySegment, target: MemorySegment, width: Int, height: Int, pixelTransform: MemorySegment, commands: MemorySegment, commandWords: Long): Boolean =
		p2lGpuDrawCanvasScene?.let { (it.invokeExact(gpu, target, width, height, pixelTransform, commands, commandWords) as Byte).toInt() != 0 } ?: false
}
