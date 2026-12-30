package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL14
import org.lwjgl.opengl.GL15
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30
import io.github.psd2live.render.glsl.desktopCompositeShaderSources
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import org.lwjgl.system.MemoryUtil

/**
 * Draws a `.p2lrt` rig the PSD2Live runtime evaluated, by the compositing rules of `p2l_runtime.h` ("Drawing"):
 * the runtime's render commands back to front, the mesh's texture times its multiply color under its screen
 * color, masks by their combined texture alpha, and back-face culling where the mesh asks for it.
 * Normal over, and Cubism's add and multiply under any alpha mode, blend in fixed function; every other
 * pair of color and alpha blend modes draws the mesh alone into a layer and composites it with the editor's
 * composite shader (`CompositeShaders`, whose reference is `BlendMath.compositeReference`). An isolated
 * group draws its commands into a cleared layer and composites it with the group's modes, opacity, multiply
 * and screen colors and mask coverage. A plain source-over group of plain source-over meshes draws in place.
 * Output is premultiplied, as Skia expects it.
 *
 * Every call runs in a turn of the window whose Skia context created it ([WindowGpu.turn]), into a bound
 * framebuffer with the viewport at its origin.
 */
internal class P2lrtGlRenderer(
	private val sharedTextures: SharedPageTextureRegistry? = null,
) : AutoCloseable {
	private class MeshBuffers(
		val array: Int,
		val positionByteOffset: Long,
		val positionByteSize: Long,
		val uvs: Int,
		val indices: Int,
		val indexCount: Int,
		val vertexCount: Int,
		val mesh: P2lRuntime.Mesh,
	)

	private class Offscreen(val framebuffer: Int, val texture: Int, val renderbuffer: Int)

	private val program: Int
	private val view: Int
	private val multiply: Int
	private val screen: Int
	private val opacity: Int
	private val maskMode: Int
	private val composite: Int
	private val compositeScreenSize: Int
	private val compositeColorMode: Int
	private val compositeAlphaMode: Int
	private val compositeOpacity: Int
	private val compositeMultiply: Int
	private val compositeScreen: Int
	private val compositeUseMask: Int
	private val compositeInvertMask: Int
	/** The composite pass draws a triangle from `gl_VertexID` alone, but a core profile wants a vertex array bound. */
	private val emptyArray: Int
	private var sharedPositionsVbo: Int = 0
	private var totalPositionBytes: Long = 0L
	private var stagingPositions: ByteBuffer? = null
	private var lastUploadedEvalStamp: Long = Long.MIN_VALUE
	private var lastUploadedRig: P2lRuntime.Rig? = null
	private var vboInitialized: Boolean = false
	private var dirtySpanStarts = LongArray(16)
	private var dirtySpanSizes = LongArray(16)
	private var meshes: List<MeshBuffers> = emptyList()
	private var parts: List<P2lRuntime.Part> = emptyList()
	/** Page textures by the atlas page image they were made from, so a reload with unchanged pages uploads nothing. */
	private val textures = IdentityHashMap<BufferedImage, Int>()
	private var pageTextures: List<Int> = emptyList()
	/** How the page textures sample, following the settings. */
	private val filtering = FilteringFollower(mipmaps = true)
	private val multiplyColor = FloatArray(3)
	private val screenColor = FloatArray(3)
	/** One layer per nesting depth, the destination snapshot a composite reads and the mask coverage; grow-only. */
	private val layers = ArrayList<Offscreen>()
	private var snapshot: Offscreen? = null
	private var coverage: Offscreen? = null
	private var multisampleCoverage: Offscreen? = null
	private var coveredMasks: IntArray? = null
	private var capacityWidth = 0
	private var capacityHeight = 0
	private var frameWidth = 0
	private var frameHeight = 0
	private var frameSamples = 0
	/** Reused per frame: render commands, group ends and the stack that finds them, plus one color scratch per nesting depth. */
	private var renderCommandsScratch = IntArray(0)
	private var groupEndsBuffer = IntArray(0)
	private var groupStack = IntArray(0)
	private val groupMultiplyScratch = ArrayList<FloatArray>()
	private val groupScreenScratch = ArrayList<FloatArray>()

	init {
		program = link(VERTEX, FRAGMENT, bindAttributes = true)
		view = GL20.glGetUniformLocation(program, "view")
		multiply = GL20.glGetUniformLocation(program, "multiplyColor")
		screen = GL20.glGetUniformLocation(program, "screenColor")
		opacity = GL20.glGetUniformLocation(program, "opacity")
		maskMode = GL20.glGetUniformLocation(program, "maskMode")
		GL20.glUseProgram(program)
		GL20.glUniform1i(GL20.glGetUniformLocation(program, "tex"), 0)
		GL20.glUniform1i(GL20.glGetUniformLocation(program, "maskTexture"), COVERAGE_UNIT)
		val (compositeVertex, compositeFragment) = desktopCompositeShaderSources()
		composite = link(compositeVertex, compositeFragment, bindAttributes = false)
		compositeScreenSize = GL20.glGetUniformLocation(composite, "screenTexSize")
		compositeColorMode = GL20.glGetUniformLocation(composite, "colorMode")
		compositeAlphaMode = GL20.glGetUniformLocation(composite, "alphaMode")
		compositeOpacity = GL20.glGetUniformLocation(composite, "opacity")
		compositeMultiply = GL20.glGetUniformLocation(composite, "multiplyColor")
		compositeScreen = GL20.glGetUniformLocation(composite, "screenColor")
		compositeUseMask = GL20.glGetUniformLocation(composite, "useMask")
		compositeInvertMask = GL20.glGetUniformLocation(composite, "invertMask")
		GL20.glUseProgram(composite)
		GL20.glUniform1i(GL20.glGetUniformLocation(composite, "layerTexture"), LAYER_UNIT)
		GL20.glUniform1i(GL20.glGetUniformLocation(composite, "destTexture"), SNAPSHOT_UNIT)
		GL20.glUniform1i(GL20.glGetUniformLocation(composite, "maskTexture"), COVERAGE_UNIT)
		GL20.glUseProgram(0)
		emptyArray = GL30.glGenVertexArrays()
	}

	/** Per-frame GL state tracker to skip redundant driver calls across consecutive meshes. */
	private var boundTexture: Int = -1
	private var cullEnabled: Int = -1
	private var activeBlendMode: Int = -1
	private var activeMaskMode: Int = -1
	private var lastMultiplyR: Float = Float.NaN
	private var lastMultiplyG: Float = Float.NaN
	private var lastMultiplyB: Float = Float.NaN
	private var lastScreenR: Float = Float.NaN
	private var lastScreenG: Float = Float.NaN
	private var lastScreenB: Float = Float.NaN
	private var lastOpacity: Float = Float.NaN

	/** Takes [rig]'s meshes and parts and [pages], the atlas pages its meshes sample, by index. */
	fun setRig(rig: P2lRuntime.Rig, pages: List<BufferedImage>) {
		releaseMeshes()
		var offsetBytes = 0L
		val planned = ArrayList<Triple<Int, Long, Long>>(rig.meshIds.size)
		for (index in rig.meshIds.indices) {
			val mesh = rig.mesh(index)
			val vertexCount = mesh.uvs.size / 2
			val byteSize = vertexCount * 8L
			val alignedOffset = (offsetBytes + 7L) and -8L
			planned += Triple(vertexCount, alignedOffset, byteSize)
			offsetBytes = alignedOffset + byteSize
		}
		totalPositionBytes = offsetBytes
		lastUploadedEvalStamp = Long.MIN_VALUE
		lastUploadedRig = null
		vboInitialized = false
		stagingPositions = if (totalPositionBytes in 1L..Int.MAX_VALUE.toLong()) {
			MemoryUtil.memAlloc(totalPositionBytes.toInt())
		} else null
		val sharedVbo = if (totalPositionBytes > 0L) GL15.glGenBuffers().also { vbo ->
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo)
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, totalPositionBytes, GL15.GL_STREAM_DRAW)
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0)
		} else 0
		sharedPositionsVbo = sharedVbo
		meshes = rig.meshIds.indices.map { index ->
			val mesh = rig.mesh(index)
			val (vertexCount, posOffset, posSize) = planned[index]
			val array = GL30.glGenVertexArrays()
			GL30.glBindVertexArray(array)
			if (sharedVbo != 0) {
				GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, sharedVbo)
				GL20.glEnableVertexAttribArray(0)
				GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, posOffset)
			}
			val uvs = GL15.glGenBuffers()
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, uvs)
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, mesh.uvs, GL15.GL_STATIC_DRAW)
			GL20.glEnableVertexAttribArray(1)
			GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 0, 0L)
			val indices = GL15.glGenBuffers()
			GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, indices)
			GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, mesh.indices, GL15.GL_STATIC_DRAW)
			GL30.glBindVertexArray(0)
			MeshBuffers(array, posOffset, posSize, uvs, indices, mesh.indices.size, vertexCount, mesh)
		}
		parts = rig.partIds.indices.map(rig::part)
		val kept = java.util.Collections.newSetFromMap(IdentityHashMap<BufferedImage, Boolean>()).apply { addAll(pages) }
		val iterator = textures.entries.iterator()
		while (iterator.hasNext()) {
			val (image, texture) = iterator.next()
			if (image !in kept) {
				if (sharedTextures != null) sharedTextures.release(image) else GL11.glDeleteTextures(texture)
				iterator.remove()
			}
		}
		pageTextures = pages.map { page ->
			textures.getOrPut(page) {
				sharedTextures?.acquire(page, mipmaps = true, filtering = filtering.current)
					?: PageTextures.upload(page, mipmaps = true, filtering.current)
			}
		}
	}

	/**
	 * Draws [rig] as its last evaluation left it into [framebuffer] (bound) of [width] × [height] pixels.
	 * Canvas pixel (x, y) lands at view pixel `x * scale + offsetX`, `y * scale + offsetY`, y down.
	 * When [evalStamp] is non-negative and matches [lastUploadedEvalStamp], skips re-uploading dynamic vertices.
	 */
	fun draw(
		rig: P2lRuntime.Rig,
		framebuffer: Int,
		width: Int,
		height: Int,
		scale: Float,
		offsetX: Float,
		offsetY: Float,
		samples: Int = 0,
		evalStamp: Long = -1L,
	) {
		if (meshes.isEmpty()) return
		filtering.follow { textures.values.asSequence() }
		frameWidth = width
		frameHeight = height
		if (frameSamples != samples) releaseMultisampleCoverage()
		frameSamples = samples
		coveredMasks = null
		resetDrawStateCache()
		GL20.glUseProgram(program)
		// The frame's top row goes to clip y = -1, the texture's first row, which Skia samples as the top.
		val sx = 2f * scale / width
		val sy = 2f * scale / height
		GL20.glUniform4f(view, sx, sy, 2f * offsetX / width - 1f, 2f * offsetY / height - 1f)
		GL11.glEnable(GL11.GL_BLEND)
		GL14.glBlendEquation(GL14.GL_FUNC_ADD)
		GL11.glDisable(GL11.GL_STENCIL_TEST)
		// Drawn upside down in clip space, so what Cubism keeps as counter-clockwise faces is clockwise here.
		GL11.glFrontFace(GL11.GL_CW)
		GL13.glActiveTexture(GL13.GL_TEXTURE0)
		uploadVerticesIfNeeded(rig, evalStamp)
		var count = rig.renderCommandsInto(renderCommandsScratch)
		if (count > renderCommandsScratch.size) {
			renderCommandsScratch = IntArray(count)
			count = rig.renderCommandsInto(renderCommandsScratch)
		}
		val commands = renderCommandsScratch
		drawSpan(rig, commands, groupEndsInto(commands, count), 0, count, framebuffer, 0)
		GL11.glDisable(GL11.GL_CULL_FACE)
		GL30.glBindVertexArray(0)
		GL20.glUseProgram(0)
	}

	private fun resetDrawStateCache() {
		boundTexture = -1
		cullEnabled = -1
		activeBlendMode = -1
		activeMaskMode = -1
		lastMultiplyR = Float.NaN
		lastMultiplyG = Float.NaN
		lastMultiplyB = Float.NaN
		lastScreenR = Float.NaN
		lastScreenG = Float.NaN
		lastScreenB = Float.NaN
		lastOpacity = Float.NaN
	}

	private fun uploadVerticesIfNeeded(rig: P2lRuntime.Rig, evalStamp: Long) {
		val vbo = sharedPositionsVbo
		if (vbo == 0 || totalPositionBytes <= 0L) return
		if (vboInitialized && rig === lastUploadedRig && evalStamp >= 0L && evalStamp == lastUploadedEvalStamp) return
		val staging = stagingPositions
		val incremental = staging != null &&
			vboInitialized &&
			rig === lastUploadedRig &&
			evalStamp >= 0L &&
			evalStamp == lastUploadedEvalStamp + 1L

		if (incremental) {
			val baseAddr = MemoryUtil.memAddress(staging)
			var dirtyBytes = 0L
			var spanCount = 0
			var curStart = -1L
			var curEnd = -1L
			for (index in meshes.indices) {
				val buffers = meshes[index]
				val bytes = buffers.positionByteSize
				if (bytes <= 0L) continue
				if ((rig.meshChanges(index) and P2lRuntime.MESH_VERTICES_CHANGED) == 0) continue
				val srcAddr = rig.verticesAddress(index)
				if (srcAddr == 0L) continue
				val off = buffers.positionByteOffset
				MemoryUtil.memCopy(srcAddr, baseAddr + off, bytes)
				dirtyBytes += bytes
				if (curStart < 0L) {
					curStart = off
					curEnd = off + bytes
				} else if (off - curEnd <= 256L) {
					curEnd = off + bytes
				} else {
					if (spanCount < dirtySpanStarts.size) {
						dirtySpanStarts[spanCount] = curStart
						dirtySpanSizes[spanCount] = curEnd - curStart
					}
					spanCount++
					curStart = off
					curEnd = off + bytes
				}
			}
			if (curStart >= 0L) {
				if (spanCount < dirtySpanStarts.size) {
					dirtySpanStarts[spanCount] = curStart
					dirtySpanSizes[spanCount] = curEnd - curStart
				}
				spanCount++
			}
			if (dirtyBytes == 0L) {
				lastUploadedEvalStamp = evalStamp
				return
			}
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo)
			if (dirtyBytes * 2L < totalPositionBytes && spanCount <= dirtySpanStarts.size) {
				for (s in 0 until spanCount) {
					val start = dirtySpanStarts[s].toInt()
					val size = dirtySpanSizes[s].toInt()
					staging.limit(start + size)
					staging.position(start)
					GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, start.toLong(), staging)
				}
				staging.position(0)
				staging.limit(totalPositionBytes.toInt())
			} else {
				staging.position(0)
				staging.limit(totalPositionBytes.toInt())
				GL15.glBufferData(GL15.GL_ARRAY_BUFFER, staging, GL15.GL_STREAM_DRAW)
			}
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0)
			lastUploadedEvalStamp = evalStamp
			return
		}

		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo)
		if (staging != null) {
			val baseAddr = MemoryUtil.memAddress(staging)
			for (index in meshes.indices) {
				val buffers = meshes[index]
				if (buffers.vertexCount == 0) continue
				val srcAddr = rig.verticesAddress(index)
				if (srcAddr == 0L) continue
				val bytes = buffers.positionByteSize
				if (bytes > 0L) {
					MemoryUtil.memCopy(srcAddr, baseAddr + buffers.positionByteOffset, bytes)
				}
			}
			staging.position(0)
			staging.limit(totalPositionBytes.toInt())
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, staging, GL15.GL_STREAM_DRAW)
		} else {
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, totalPositionBytes, GL15.GL_STREAM_DRAW)
			for (index in meshes.indices) {
				val buffers = meshes[index]
				if (buffers.vertexCount == 0) continue
				val vertices = rig.verticesBuffer(index) ?: continue
				GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, buffers.positionByteOffset, vertices)
			}
		}
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0)
		vboInitialized = true
		lastUploadedRig = rig
		lastUploadedEvalStamp = evalStamp
	}

	/**
	 * [groupEnds]' result in a buffer reused between frames: the commands' group structure changes with visibility,
	 * but its length is bounded by the command count, so allocating each frame is avoidable.
	 */
	private fun groupEndsInto(commands: IntArray, count: Int): IntArray {
		if (groupEndsBuffer.size < count) groupEndsBuffer = IntArray(count)
		else java.util.Arrays.fill(groupEndsBuffer, 0, count, 0)
		if (groupStack.size < count) groupStack = IntArray(count)
		var depth = 0
		for (i in 0 until count) {
			val command = commands[i]
			if (command <= -2) groupStack[depth++] = i
			else if (command == P2lRuntime.END_GROUP && depth > 0) groupEndsBuffer[groupStack[--depth]] = i
		}
		while (depth > 0) groupEndsBuffer[groupStack[--depth]] = count
		return groupEndsBuffer
	}

	/** Draws commands [from] until [to] into [surface]; layers it needs come from [depth] on. */
	private fun drawSpan(rig: P2lRuntime.Rig, commands: IntArray, ends: IntArray, from: Int, to: Int, surface: Int, depth: Int) {
		var i = from
		while (i < to) {
			val command = commands[i]
			if (command >= 0) {
				drawMeshCommand(rig, command, surface, depth)
				i++
			} else if (command <= -2) {
				drawGroup(rig, P2lRuntime.groupPart(command), commands, ends, i + 1, ends[i], surface, depth)
				i = ends[i] + 1
			} else {
				i++
			}
		}
	}

	private fun drawMeshCommand(rig: P2lRuntime.Rig, index: Int, surface: Int, depth: Int) {
		val buffers = meshes.getOrNull(index) ?: return
		val meshOpacity = rig.opacity(index)
		// Nothing drawn composites to the destination unchanged, whatever the modes.
		if (!(meshOpacity > 0f) || buffers.indexCount == 0) return
		val blend = colorMode(buffers.mesh.blend)
		val alphaBlend = alphaMode(buffers.mesh.alphaBlend)
		if (fixedFunction(blend, alphaBlend)) {
			drawColored(rig, index, buffers, meshOpacity, surface, blend)
			return
		}
		// The mesh alone, over nothing, then composited by its modes.
		val layer = beginLayer(depth)
		drawColored(rig, index, buffers, meshOpacity, layer.framebuffer, P2L_BLEND_NORMAL)
		compositeLayer(surface, layer, blend, alphaBlend, 1f, IDENTITY_MULTIPLY, IDENTITY_SCREEN, masked = false, invertMask = false)
	}

	private fun drawGroup(rig: P2lRuntime.Rig, part: Int, commands: IntArray, ends: IntArray, from: Int, to: Int, surface: Int, depth: Int) {
		val info = parts.getOrNull(part) ?: return drawSpan(rig, commands, ends, from, to, surface, depth)
		// One pair per nesting depth: a child group composites with its own arrays after drawing.
		val groupMultiply = groupScratch(groupMultiplyScratch, depth)
		val groupScreen = groupScratch(groupScreenScratch, depth)
		val groupOpacity = rig.partComposite(part, groupMultiply, groupScreen)
		if (!(groupOpacity > 0f)) return
		val blend = colorMode(info.blend)
		val alphaBlend = alphaMode(info.alphaBlend)
		if (drawsInPlace(blend, alphaBlend, info.masks.isNotEmpty(), groupOpacity, groupMultiply, groupScreen, commands, ends, from, to)) {
			drawSpan(rig, commands, ends, from, to, surface, depth)
			return
		}
		val layer = beginLayer(depth)
		drawSpan(rig, commands, ends, from, to, layer.framebuffer, depth + 1)
		val masked = info.masks.isNotEmpty()
		if (masked) drawCoverage(info.masks)
		compositeLayer(surface, layer, blend, alphaBlend, groupOpacity.coerceAtMost(1f), groupMultiply, groupScreen, masked, info.invertMask)
	}

	private fun groupScratch(scratch: ArrayList<FloatArray>, depth: Int): FloatArray {
		while (scratch.size <= depth) scratch.add(FloatArray(3))
		return scratch[depth]
	}

	/**
	 * Whether a group composites exactly as its commands drawn in place: source-over at full opacity with neutral
	 * colors and no mask, of meshes and groups that are themselves plain source-over (source-over is associative).
	 */
	private fun drawsInPlace(blend: Int, alphaBlend: Int, masked: Boolean, groupOpacity: Float, groupMultiply: FloatArray,
		groupScreen: FloatArray, commands: IntArray, ends: IntArray, from: Int, to: Int): Boolean {
		if (blend != P2L_BLEND_NORMAL || alphaBlend != P2L_ALPHA_OVER || masked || groupOpacity < 1f) return false
		if (!groupMultiply.contentEquals(IDENTITY_MULTIPLY) || !groupScreen.contentEquals(IDENTITY_SCREEN)) return false
		var i = from
		while (i < to) {
			val command = commands[i]
			if (command >= 0) {
				val mesh = meshes.getOrNull(command)?.mesh
				if (mesh != null && (colorMode(mesh.blend) != P2L_BLEND_NORMAL || alphaMode(mesh.alphaBlend) != P2L_ALPHA_OVER)) return false
				i++
			} else if (command <= -2) {
				val child = parts.getOrNull(P2lRuntime.groupPart(command))
				if (child != null && (colorMode(child.blend) != P2L_BLEND_NORMAL || alphaMode(child.alphaBlend) != P2L_ALPHA_OVER)) return false
				i = ends[i] + 1
			} else {
				i++
			}
		}
		return true
	}

	/** Draws mesh [index] with its colors and opacity into [surface], clipped by its masks, blending by [blend]. */
	private fun drawColored(rig: P2lRuntime.Rig, index: Int, buffers: MeshBuffers, meshOpacity: Float, surface: Int, blend: Int) {
		val mesh = buffers.mesh
		val masked = mesh.masks.isNotEmpty()
		if (masked) {
			drawCoverage(mesh.masks)
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, surface)
			bindUnit(COVERAGE_UNIT, checkNotNull(coverage).texture)
		}
		fixedFunctionBlend(blend)
		setCulling(mesh.culling)
		rig.colors(index, multiplyColor, screenColor)
		val mr = multiplyColor[0]; val mg = multiplyColor[1]; val mb = multiplyColor[2]
		if (mr != lastMultiplyR || mg != lastMultiplyG || mb != lastMultiplyB) {
			lastMultiplyR = mr; lastMultiplyG = mg; lastMultiplyB = mb
			GL20.glUniform3f(multiply, mr, mg, mb)
		}
		val sr = screenColor[0]; val sg = screenColor[1]; val sb = screenColor[2]
		if (sr != lastScreenR || sg != lastScreenG || sb != lastScreenB) {
			lastScreenR = sr; lastScreenG = sg; lastScreenB = sb
			GL20.glUniform3f(screen, sr, sg, sb)
		}
		setMaskMode(when {
			!masked -> MASK_NONE
			mesh.invertMask -> MASK_INVERTED
			else -> MASK_NORMAL
		})
		val clampedOpacity = meshOpacity.coerceIn(0f, 1f)
		if (clampedOpacity != lastOpacity) {
			lastOpacity = clampedOpacity
			GL20.glUniform1f(opacity, clampedOpacity)
		}
		drawMesh(buffers)
		if (masked) bindUnit(COVERAGE_UNIT, 0)
	}

	private fun setCulling(enabled: Boolean) {
		val flag = if (enabled) 1 else 0
		if (cullEnabled == flag) return
		cullEnabled = flag
		if (enabled) GL11.glEnable(GL11.GL_CULL_FACE) else GL11.glDisable(GL11.GL_CULL_FACE)
	}

	private fun setMaskMode(mode: Int) {
		if (activeMaskMode == mode) return
		activeMaskMode = mode
		GL20.glUniform1i(maskMode, mode)
	}

	private fun drawMesh(buffers: MeshBuffers) {
		val texture = pageTextures.getOrNull(buffers.mesh.texture) ?: return
		if (boundTexture != texture) {
			boundTexture = texture
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture)
		}
		GL30.glBindVertexArray(buffers.array)
		GL11.glDrawElements(GL11.GL_TRIANGLES, buffers.indexCount, GL11.GL_UNSIGNED_INT, 0L)
	}

	/** Normal source-over, or Cubism's add and multiply, on premultiplied colour. */
	private fun fixedFunctionBlend(mode: Int) {
		if (activeBlendMode == mode) return
		activeBlendMode = mode
		when (mode) {
			P2L_BLEND_CUBISM_ADD -> GL14.glBlendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE)
			P2L_BLEND_CUBISM_MULTIPLY -> GL14.glBlendFuncSeparate(GL11.GL_DST_COLOR, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE)
			else -> GL14.glBlendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA)
		}
	}

	/** Binds depth [depth]'s layer, cleared to transparent, for meshes to draw into. */
	private fun beginLayer(depth: Int): Offscreen {
		ensureCapacity()
		while (layers.size <= depth) layers += offscreen()
		val layer = layers[depth]
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, layer.framebuffer)
		GL11.glClearColor(0f, 0f, 0f, 0f)
		GL11.glClear(GL11.GL_COLOR_BUFFER_BIT)
		return layer
	}

	/** Draws a source-over union of the mask textures' alpha, as in Cubism. */
	private fun drawCoverage(masks: IntArray) {
		if (coveredMasks?.contentEquals(masks) == true) return
		ensureCapacity()
		val target = coverage ?: offscreen().also { coverage = it }
		val multisample = if (frameSamples > 1) {
			multisampleCoverage ?: offscreen(frameSamples).also { multisampleCoverage = it }
		} else null
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, (multisample ?: target).framebuffer)
		GL11.glClearColor(0f, 0f, 0f, 0f)
		GL11.glClear(GL11.GL_COLOR_BUFFER_BIT)
		fixedFunctionBlend(P2L_BLEND_NORMAL)
		setMaskMode(MASK_COVERAGE)
		for (mask in masks) {
			val buffers = meshes.getOrNull(mask) ?: continue
			setCulling(buffers.mesh.culling)
			drawMesh(buffers)
		}
		if (multisample != null) {
			GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, multisample.framebuffer)
			GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target.framebuffer)
			GL30.glBlitFramebuffer(0, 0, frameWidth, frameHeight, 0, 0, frameWidth, frameHeight, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST)
		}
		coveredMasks = masks
	}

	/**
	 * Composites [layer] into [surface] by [blend] and [alphaBlend] with the group's channels, through the composite
	 * shader: it reads a snapshot of [surface] and writes the whole result with blending off.
	 */
	private fun compositeLayer(surface: Int, layer: Offscreen, blend: Int, alphaBlend: Int, layerOpacity: Float,
		layerMultiply: FloatArray, layerScreen: FloatArray, masked: Boolean, invertMask: Boolean) {
		val destination = snapshot ?: offscreen().also { snapshot = it }
		GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, surface)
		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, destination.framebuffer)
		GL30.glBlitFramebuffer(0, 0, frameWidth, frameHeight, 0, 0, frameWidth, frameHeight, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST)
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, surface)
		GL11.glDisable(GL11.GL_BLEND)
		GL11.glDisable(GL11.GL_CULL_FACE)
		cullEnabled = 0
		GL20.glUseProgram(composite)
		GL20.glUniform2f(compositeScreenSize, capacityWidth.toFloat(), capacityHeight.toFloat())
		GL20.glUniform1i(compositeColorMode, blend)
		GL20.glUniform1i(compositeAlphaMode, alphaBlend)
		GL20.glUniform1f(compositeOpacity, layerOpacity)
		GL20.glUniform3f(compositeMultiply, layerMultiply[0], layerMultiply[1], layerMultiply[2])
		GL20.glUniform3f(compositeScreen, layerScreen[0], layerScreen[1], layerScreen[2])
		GL20.glUniform1i(compositeUseMask, if (masked) 1 else 0)
		GL20.glUniform1i(compositeInvertMask, if (masked && invertMask) 1 else 0)
		bindUnit(LAYER_UNIT, layer.texture)
		bindUnit(SNAPSHOT_UNIT, destination.texture)
		bindUnit(COVERAGE_UNIT, if (masked) coverage?.texture ?: 0 else 0)
		boundTexture = -1
		GL30.glBindVertexArray(emptyArray)
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3)
		// Nothing a later pass renders into stays bound for sampling.
		bindUnit(COVERAGE_UNIT, 0)
		bindUnit(SNAPSHOT_UNIT, 0)
		bindUnit(LAYER_UNIT, 0)
		GL20.glUseProgram(program)
		GL11.glEnable(GL11.GL_BLEND)
		activeBlendMode = -1
	}

	private fun bindUnit(unit: Int, texture: Int) {
		GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit)
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture)
		GL13.glActiveTexture(GL13.GL_TEXTURE0)
	}

	/** Grows the offscreen targets to hold the frame; they keep the larger size, so a resize drag allocates once. */
	private fun ensureCapacity() {
		if (frameWidth <= capacityWidth && frameHeight <= capacityHeight) return
		releaseOffscreen()
		capacityWidth = roundUp(maxOf(frameWidth, capacityWidth))
		capacityHeight = roundUp(maxOf(frameHeight, capacityHeight))
	}

	private fun offscreen(samples: Int = 0): Offscreen {
		clearGlErrors()
		val framebuffer = GL30.glGenFramebuffers()
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer)
		val target = if (samples > 1) {
			val buffer = GL30.glGenRenderbuffers()
			GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, buffer)
			GL30.glRenderbufferStorageMultisample(GL30.GL_RENDERBUFFER, samples, GL11.GL_RGBA8, capacityWidth, capacityHeight)
			GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, 0)
			GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL30.GL_RENDERBUFFER, buffer)
			Offscreen(framebuffer, 0, buffer)
		} else {
			val texture = GL11.glGenTextures()
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture)
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, capacityWidth, capacityHeight, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
			GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texture, 0)
			Offscreen(framebuffer, texture, 0)
		}
		val status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER)
		val error = GL11.glGetError()
		if (status != GL30.GL_FRAMEBUFFER_COMPLETE || error != GL11.GL_NO_ERROR) {
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
			release(target)
			error("Preview target $capacityWidth x $capacityHeight failed: status=0x${Integer.toHexString(status)} gl=0x${Integer.toHexString(error)}")
		}
		return target
	}

	private fun release(target: Offscreen) {
		GL30.glDeleteFramebuffers(target.framebuffer)
		GL11.glDeleteTextures(target.texture)
		GL30.glDeleteRenderbuffers(target.renderbuffer)
	}

	private fun releaseMultisampleCoverage() {
		multisampleCoverage?.let(::release)
		multisampleCoverage = null
	}

	private fun releaseOffscreen() {
		layers.forEach(::release)
		layers.clear()
		snapshot?.let(::release)
		snapshot = null
		coverage?.let(::release)
		coverage = null
		releaseMultisampleCoverage()
		coveredMasks = null
		capacityWidth = 0
		capacityHeight = 0
	}

	private fun releaseMeshes() {
		for (buffers in meshes) {
			GL30.glDeleteVertexArrays(buffers.array)
			GL15.glDeleteBuffers(buffers.uvs)
			GL15.glDeleteBuffers(buffers.indices)
		}
		if (sharedPositionsVbo != 0) {
			GL15.glDeleteBuffers(sharedPositionsVbo)
			sharedPositionsVbo = 0
		}
		stagingPositions?.let { MemoryUtil.memFree(it) }
		stagingPositions = null
		totalPositionBytes = 0L
		lastUploadedEvalStamp = Long.MIN_VALUE
		meshes = emptyList()
		parts = emptyList()
	}

	override fun close() {
		releaseMeshes()
		releaseOffscreen()
		if (sharedTextures != null) sharedTextures.releaseAll(textures.keys)
		else textures.values.forEach(GL11::glDeleteTextures)
		textures.clear()
		pageTextures = emptyList()
		GL30.glDeleteVertexArrays(emptyArray)
		GL20.glDeleteProgram(program)
		GL20.glDeleteProgram(composite)
	}

	private fun link(vertex: String, fragment: String, bindAttributes: Boolean): Int {
		fun compile(type: Int, source: String): Int {
			val shader = GL20.glCreateShader(type)
			GL20.glShaderSource(shader, source)
			GL20.glCompileShader(shader)
			if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) != GL11.GL_TRUE) {
				val log = GL20.glGetShaderInfoLog(shader)
				GL20.glDeleteShader(shader)
				error("Shader compile failed: $log")
			}
			return shader
		}
		val vs = compile(GL20.GL_VERTEX_SHADER, vertex)
		val fs = try {
			compile(GL20.GL_FRAGMENT_SHADER, fragment)
		} catch (failure: Throwable) {
			GL20.glDeleteShader(vs)
			throw failure
		}
		val id = GL20.glCreateProgram()
		GL20.glAttachShader(id, vs)
		GL20.glAttachShader(id, fs)
		if (bindAttributes) {
			GL20.glBindAttribLocation(id, 0, "position")
			GL20.glBindAttribLocation(id, 1, "uv")
		}
		GL20.glLinkProgram(id)
		GL20.glDetachShader(id, vs)
		GL20.glDetachShader(id, fs)
		GL20.glDeleteShader(vs)
		GL20.glDeleteShader(fs)
		if (GL20.glGetProgrami(id, GL20.GL_LINK_STATUS) != GL11.GL_TRUE) {
			val log = GL20.glGetProgramInfoLog(id)
			GL20.glDeleteProgram(id)
			error("Program link failed: $log")
		}
		return id
	}

	companion object {
		private const val P2L_BLEND_NORMAL = 0
		private const val P2L_BLEND_CUBISM_ADD = 1
		private const val P2L_BLEND_CUBISM_MULTIPLY = 2
		private const val P2L_BLEND_LAST = 17
		private const val P2L_ALPHA_OVER = 0
		private const val P2L_ALPHA_LAST = 4
		private const val MASK_NONE = 0
		private const val MASK_COVERAGE = 1
		private const val MASK_NORMAL = 2
		private const val MASK_INVERTED = 3
		private const val LAYER_UNIT = 0
		private const val SNAPSHOT_UNIT = 1
		private const val COVERAGE_UNIT = 2
		private val IDENTITY_MULTIPLY = floatArrayOf(1f, 1f, 1f)
		private val IDENTITY_SCREEN = floatArrayOf(0f, 0f, 0f)

		/** A color blend mode the runtime does not name draws as normal. */
		private fun colorMode(mode: Int): Int = if (mode in 0..P2L_BLEND_LAST) mode else P2L_BLEND_NORMAL

		/** An alpha blend mode the runtime does not name draws as over. */
		private fun alphaMode(mode: Int): Int = if (mode in 0..P2L_ALPHA_LAST) mode else P2L_ALPHA_OVER

		/** Whether fixed-function blending draws the pair: normal over, and Cubism's add and multiply under any alpha mode. */
		internal fun fixedFunction(blend: Int, alphaBlend: Int): Boolean =
			blend == P2L_BLEND_CUBISM_ADD || blend == P2L_BLEND_CUBISM_MULTIPLY || (blend == P2L_BLEND_NORMAL && alphaBlend == P2L_ALPHA_OVER)

		/**
		 * For each command opening a group, the index of the command closing it ([commands]' size when it is never
		 * closed); 0 elsewhere.
		 */
		internal fun groupEnds(commands: IntArray): IntArray {
			val ends = IntArray(commands.size)
			val open = ArrayDeque<Int>()
			for ((i, command) in commands.withIndex()) {
				if (command <= -2) open.addLast(i)
				else if (command == P2lRuntime.END_GROUP) open.removeLastOrNull()?.let { ends[it] = i }
			}
			while (open.isNotEmpty()) ends[open.removeLast()] = commands.size
			return ends
		}

		private fun roundUp(value: Int): Int = (value + 255) / 256 * 256

		const val VERTEX = """#version 150
in vec2 position;
in vec2 uv;
uniform vec4 view; // scale x, scale y, offset x, offset y
out vec2 vUv;
void main() {
	vUv = uv;
	gl_Position = vec4(position * view.xy + view.zw, 0.0, 1.0);
}"""

		const val FRAGMENT = """#version 150
uniform sampler2D tex;
uniform sampler2D maskTexture;
uniform vec3 multiplyColor;
uniform vec3 screenColor;
uniform float opacity;
uniform int maskMode; // 0: unmasked, 1: write coverage, 2: normal mask, 3: inverted mask
in vec2 vUv;
out vec4 color;
void main() {
	vec4 c = texture(tex, vUv);
	if (maskMode == 1) {
		color = vec4(c.a);
		return;
	}
	vec3 rgb = c.rgb * multiplyColor;
	rgb += screenColor * (c.a - rgb);
	float scale = opacity;
	if (maskMode >= 2) {
		float coverage = texelFetch(maskTexture, ivec2(gl_FragCoord.xy), 0).a;
		scale *= (maskMode == 3) ? (1.0 - coverage) : coverage;
	}
	color = vec4(rgb, c.a) * scale;
}"""
	}
}
