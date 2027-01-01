/**
 * Verifies Web export URL encoding for reserved characters in rig names
 * and forwarding of compression, name-stripping, compact-float, and advanced options.
 */
package io.github.psd2live.targets.web

import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.runtime.P2lrt
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebTargetTest {
	@Test fun playerUrlLoadsTheExportedRigWithReservedCharactersInItsName() {
		val name = "模型 A+B #1%"
		val rig = RigIR(Canvas(32f, 32f), emptyList())
		val files = mutableMapOf<String, ByteArray>()
		Compiler.export(WebTarget, rig, ExportOptions(name)) { path, bytes -> files[path] = bytes }

		val html = files.getValue("index.html").decodeToString()
		val rigUrl = assertNotNull(Regex(""""([^"]+\.p2lrt)"""").find(html)).groupValues[1]
		val uri = URI(rigUrl)
		assertNull(uri.rawFragment)
		assertEquals("$name.p2lrt", uri.path)
		assertContentEquals(P2lrt.write(rig), files.getValue(uri.path))
	}

	@Test fun exposesAndForwardsCompressionStripNamesCompactFloatsAndAdvancedOptions() {
		val settingNames = WebTarget.settings.map { it.key }.toSet()
		for (expected in listOf("compress", "zstd", "strip_names", "compact_floats", "advanced")) {
			assertTrue(expected in settingNames, "Expected WebTarget setting '$expected'")
		}

		val geom = MeshGeometry(
			positions = Floats.values(0f, 0f, 50f, 0f, 50f, 50f, 0f, 50f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
			indices = Ints.values(0, 1, 2, 0, 2, 3),
		)
		val rig = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = listOf(Parameter("ParamA", "Display Name A", -1f, 1f, 0f)),
			meshes = listOf(Mesh("m0", "Display Mesh", null, geometry = geom, offsets = null)),
			renderRoot = RenderGroup(null, 500, listOf(RenderMesh("m0"))),
			advanced = AdvancedIR(meshColliders = listOf(MeshColliderIR("m0"))),
		)

		val deflateFiles = mutableMapOf<String, ByteArray>()
		Compiler.export(
			WebTarget,
			rig,
			ExportOptions(
				"rig",
				settings = mapOf(
					"compress" to "true",
					"strip_names" to "true",
					"compact_floats" to "true",
					"advanced" to "false",
				),
			),
		) { path, bytes -> deflateFiles[path] = bytes }
		assertContentEquals(
			P2lrt.write(rig, P2lrt.Options(compression = P2lrt.Compression.DEFLATE, stripNames = true, advanced = false, compactFloats = true)),
			deflateFiles.getValue("rig.p2lrt"),
		)

		val zstdFiles = mutableMapOf<String, ByteArray>()
		Compiler.export(
			WebTarget,
			rig,
			ExportOptions("rig", settings = mapOf("compress" to "true", "zstd" to "true")),
		) { path, bytes -> zstdFiles[path] = bytes }
		assertContentEquals(
			P2lrt.write(rig, P2lrt.Options(compression = P2lrt.Compression.ZSTD)),
			zstdFiles.getValue("rig.p2lrt"),
		)
	}
}
