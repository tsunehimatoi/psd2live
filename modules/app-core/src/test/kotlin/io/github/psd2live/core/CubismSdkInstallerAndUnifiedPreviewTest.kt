/**
 * Verifies Cubism SDK installer platform handling, WASM Cubism host integration, and grouped/isolated native preview.
 */
package io.github.psd2live.core

import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.AlphaBlendMode
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartComposite
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.RenderDrawable
import io.github.psd2live.rig.model.RenderGroup
import io.github.psd2live.scenario.Characters
import org.junit.jupiter.api.Assumptions
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CubismSdkInstallerAndUnifiedPreviewTest {

	@Test
	fun platformTagsResolveExpectedTargets() {
		assertEquals("windows-x64", CubismSdkInstaller.platformTag("Windows 11", "amd64"))
		assertEquals("windows-x86", CubismSdkInstaller.platformTag("Windows 10", "x86"))
		assertEquals("macos-arm64", CubismSdkInstaller.platformTag("Mac OS X", "aarch64"))
		assertEquals("macos-x64", CubismSdkInstaller.platformTag("Mac OS X", "x86_64"))
		assertEquals("linux-x64", CubismSdkInstaller.platformTag("Linux", "amd64"))
		assertEquals("linux-arm64", CubismSdkInstaller.platformTag("Linux", "aarch64"))
		assertEquals("5.1.0", CubismSdkInstaller.formatVersion(0x05010000))
	}

	@Test
	fun productionPreviewSessionsDefaultToP2lrtAndFallBackCleanlyWithoutSdk() {
		val home = Files.createTempDirectory("psd2live-cubism-home-")
		try {
			PreviewSessions({}, {}).use { sessions ->
				assertEquals(PreviewBackend.P2LRT, sessions.requested)
				assertEquals(PreviewBackend.P2LRT, sessions.active)
			}
			val status = CubismSdkInstaller.remove(CubismSdkInstaller.userInstallRoot(home))
			assertFalse(status.installed && status.sourceKind == "user")
		} finally {
			deleteTree(home)
		}
	}

	@org.junit.jupiter.api.Tag("integration")
	@Test
	fun installerExtractsMatchingPlatformCoreFromZipValidatesAndSamplesCubismMotionViaP2lrtHost() {
		val isLinux = System.getProperty("os.name").orEmpty().lowercase().contains("linux")
		Assumptions.assumeTrue(isLinux, "Mock Cubism Core shared library test runs on Linux")
		val ccCheck = runCatching { ProcessBuilder("cc", "--version").start().waitFor() == 0 }.getOrDefault(false)
		Assumptions.assumeTrue(ccCheck, "C compiler (cc) is required to build mock Cubism Core")

		val temp = Files.createTempDirectory("psd2live-cubism-installer-test-")
		val home = temp.resolve("home")
		try {
			val mockCoreSo = compileMockCubismCore(temp)

			// Rejects arbitrary non-Cubism files
			val bogus = temp.resolve("bogus.so")
			Files.write(bogus, "not-a-shared-lib".encodeToByteArray())
			assertFailsWith<Exception> {
				CubismSdkInstaller.install(bogus, installRoot = CubismSdkInstaller.userInstallRoot(home))
			}

			// Package mock Core inside an official-layout CubismSdkForNative-5-r.5.zip with multi-platform binaries + license
			val sdkZip = temp.resolve("CubismSdkForNative-5-r.5.zip")
			val coreBytes = Files.readAllBytes(mockCoreSo)
			ZipOutputStream(Files.newOutputStream(sdkZip)).use { zos ->
				fun entry(path: String, data: ByteArray) {
					zos.putNextEntry(ZipEntry(path))
					zos.write(data)
					zos.closeEntry()
				}
				entry("CubismSdkForNative-5-r.5/LICENSE.txt", "Mock SDK License Notice".encodeToByteArray())
				entry("CubismSdkForNative-5-r.5/Core/dll/windows/x86_64/Live2DCubismCore.dll", "win-stub".encodeToByteArray())
				entry("CubismSdkForNative-5-r.5/Core/dll/macos/libLive2DCubismCore.dylib", "mac-stub".encodeToByteArray())
				entry("CubismSdkForNative-5-r.5/Core/dll/linux/x86_64/libLive2DCubismCore.so", coreBytes)
				entry("CubismSdkForNative-5-r.5/Core/dll/experimental/linux/arm64/libLive2DCubismCore.so", coreBytes)
			}

			val installed = CubismSdkInstaller.install(sdkZip, installRoot = CubismSdkInstaller.userInstallRoot(home))
			assertTrue(installed.installed)
			assertEquals("5.1.0", installed.versionText)
			assertEquals(5, installed.latestMocVersion)
			val installedPath = assertNotNull(installed.libraryPath)
			assertTrue(Files.isRegularFile(installedPath))
			assertTrue(Files.isRegularFile(CubismSdkInstaller.userInstallRoot(home).resolve("licenses").resolve("LICENSE.txt")))

			// If p2l_runtime is built and loaded, verify in-memory Cubism motion sampling through p2lrt's Cubism Host Layer
			val rt = P2lRuntime.load()
			if (rt != null && rt.cubismHostEnabled) {
				rt.setCubismCore(installedPath.toString())
				val document = Characters.head(physics = true)
				val preview = PSD2LivePipeline().buildPreview(document.source, PipelineConfig())
				val parameters = preview.rig.puppet.parameters.map { it.id }
				val manifestText = preview.runtimeBundle.assets
					.single { it.path == preview.runtimeBundle.manifestPath }
					.bytes.decodeToString()
				val group = if (manifestText.contains("\"Idle\"")) "Idle" else cubismMotionSlots(manifestText).values.firstOrNull()?.first
				if (group != null) {
					val samples = P2lrtPreviewSession.sampleCubismMotion(
						bundle = preview.runtimeBundle,
						parameters = parameters,
						group = group,
						frames = 4,
						fps = 30,
					)
					assertEquals(4, samples.size)
					assertEquals(parameters.toSet(), samples.first().keys)
				}
			}

			val afterUninstall = CubismSdkInstaller.remove(CubismSdkInstaller.userInstallRoot(home))
			assertFalse(Files.exists(installedPath))
			assertFalse(afterUninstall.installed && afterUninstall.sourceKind == "user")
		} finally {
			deleteTree(temp)
		}
	}

	@org.junit.jupiter.api.Tag("integration")
	@Test
	fun precompiledWebAssemblyRuntimeIncludesZeroImportCubismHostAndLoadsZippedMoc3ViaJsCoreBridge() {
		val wasmStream = io.github.psd2live.targets.web.WebTarget::class.java.getResourceAsStream("p2l_runtime.wasm")
		Assumptions.assumeTrue(wasmStream != null, "Precompiled p2l_runtime.wasm resource not present")
		val wasmBytes = wasmStream!!.use { it.readBytes() }
		val nodeOk = runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false)
		Assumptions.assumeTrue(nodeOk, "Node.js is required to run WebAssembly Cubism host verification")

		val temp = Files.createTempDirectory("psd2live-wasm-host-test-")
		try {
			val wasmFile = Files.write(temp.resolve("p2l_runtime.wasm"), wasmBytes)
			val zipFile = temp.resolve("bundle.zip")
			val fakeMoc = ByteArray(128)
			"MOC3".encodeToByteArray().copyInto(fakeMoc, 0)
			fakeMoc[4] = 5
			val model3Json = """
				{
				  "Version": 3,
				  "FileReferences": {
				    "Moc": "test.moc3",
				    "Motions": {
				      "Idle": [{ "File": "idle.motion3.json" }]
				    }
				  },
				  "HitAreas": [{ "Id": "HitHead", "Name": "Head" }]
				}
			""".trimIndent().encodeToByteArray()
			val motion3Json = """
				{
				  "Version": 3,
				  "Meta": { "Duration": 1.0, "Fps": 30.0, "Loop": true, "CurveCount": 1 },
				  "Curves": [{ "Target": "Parameter", "Id": "ParamAngleX", "Segments": [0.0, 0.0, 0, 1.0, 15.0] }]
				}
			""".trimIndent().encodeToByteArray()
			ZipOutputStream(Files.newOutputStream(zipFile)).use { zos ->
				for ((name, data) in listOf("test.model3.json" to model3Json, "test.moc3" to fakeMoc, "idle.motion3.json" to motion3Json)) {
					zos.putNextEntry(ZipEntry(name))
					zos.write(data)
					zos.closeEntry()
				}
			}
			val script = Files.writeString(
				temp.resolve("verify-wasm-host.cjs"),
				"""
				const fs = require("node:fs");
				const [wasmPath, zipPath] = process.argv.slice(2);
				const mod = new WebAssembly.Module(fs.readFileSync(wasmPath));
				if (WebAssembly.Module.imports(mod).length !== 0) throw new Error("Expected 0 WASM imports");
				const rt = new WebAssembly.Instance(mod).exports;
				if (!rt.p2l_cubism_host_enabled()) throw new Error("Expected p2l_cubism_host_enabled() === 1");

				const zipBytes = fs.readFileSync(zipPath);
				const at = rt.p2l_alloc(zipBytes.length);
				new Uint8Array(rt.memory.buffer, at, zipBytes.length).set(zipBytes);
				const lenPtr = rt.p2l_alloc(4);
				const mocPtr = rt.p2l_wasm_extract_moc3(at, zipBytes.length, lenPtr);
				const mocLen = new Uint32Array(rt.memory.buffer, lenPtr, 1)[0];
				if (!mocPtr || mocLen !== 128) throw new Error("Unexpected extracted moc3 len: " + mocLen);
				rt.p2l_dealloc(mocPtr, mocLen);
				rt.p2l_dealloc(lenPtr, 4);

				// Build minimal binary template descriptor (1 param ParamAngleX, 1 part PartHead, 1 triangle mesh HitHead)
				const enc = new TextEncoder();
				const chunks = []; let total = 0;
				const push = (u8) => { chunks.push(u8); total += u8.byteLength; };
				const u8 = (v) => push(Uint8Array.of(v & 0xff));
				const u16 = (v) => { const b = new Uint8Array(2); new DataView(b.buffer).setUint16(0, v, true); push(b); };
				const i32 = (v) => { const b = new Uint8Array(4); new DataView(b.buffer).setInt32(0, v | 0, true); push(b); };
				const u32 = (v) => { const b = new Uint8Array(4); new DataView(b.buffer).setUint32(0, v >>> 0, true); push(b); };
				const f32 = (v) => { const b = new Uint8Array(4); new DataView(b.buffer).setFloat32(0, v, true); push(b); };
				const str = (s) => { const b = enc.encode(s); u32(b.byteLength); push(b); };

				f32(1000); f32(1000); f32(500); f32(500); f32(500); // canvas
				u32(1); str("ParamAngleX"); i32(0); f32(-30); f32(30); f32(0); i32(0); // 1 param
				u32(1); str("PartHead"); f32(1); i32(-1); i32(-1); // 1 part
				u32(1); str("HitHead"); u8(0); u8(1); i32(0); i32(500); f32(1); i32(0); i32(-1); // 1 drawable
				f32(1); f32(1); f32(1); f32(1); f32(0); f32(0); f32(0); f32(0);
				u32(0); // 0 masks
				u32(3); f32(0); f32(0); f32(1); f32(0); f32(0); f32(1); // 3 uvs
				u32(3); u16(0); u16(1); u16(2); // 3 indices
				f32(-0.2); f32(0.2); f32(0.2); f32(0.2); f32(0.0); f32(-0.2); // 3 positions
				u32(0); // 0 offscreens
				i32(0); // render order

				const descPtr = rt.p2l_alloc(total);
				let off = 0;
				for (const c of chunks) { new Uint8Array(rt.memory.buffer, descPtr, total).set(c, off); off += c.byteLength; }
				const tid = rt.p2l_wasm_register_moc3(descPtr, total, 0x05010000);
				rt.p2l_dealloc(descPtr, total);
				if (!tid) throw new Error("p2l_wasm_register_moc3 failed");

				const errPtr = rt.p2l_alloc(512);
				const rig = rt.p2l_rig_load(at, zipBytes.length, errPtr, 512);
				rt.p2l_dealloc(at, zipBytes.length);
				if (!rig) throw new Error("p2l_rig_load failed: " + new TextDecoder().decode(new Uint8Array(rt.memory.buffer, errPtr, 512)));
				rt.p2l_dealloc(errPtr, 512);
				const iid = rt.p2l_wasm_last_instance();
				if (!iid) throw new Error("Missing wasm instance id");
				if (rt.p2l_clip_count(rig) !== 1) throw new Error("Expected 1 clip");
				rt.p2l_play(rig, 0);
				rt.p2l_update_stages(rig, 0.5, 0x3f);
				const val = new Float32Array(rt.memory.buffer, rt.p2l_parameter_current(rig), 1)[0];
				if (Math.abs(val - 7.5) > 0.5) throw new Error("Expected Idle motion ParamAngleX ~7.5 at t=0.5s, got " + val);
				const ptrsBuf = rt.p2l_alloc(48);
				rt.p2l_wasm_instance_buffers(iid, ptrsBuf);
				const ptrs = Array.from(new Uint32Array(rt.memory.buffer, ptrsBuf, 12));
				rt.p2l_dealloc(ptrsBuf, 48);
				// Simulate JS Live2DCubismCore shifting vertex 0 x by +0.1 in Core units -> +50px in canvas units (origin 500 + 500 * (-0.2 + 0.1) = 450)
				new Float32Array(rt.memory.buffer, ptrs[11], 6).set([-0.1, 0.2, 0.2, 0.2, 0.0, -0.2]);
				rt.p2l_evaluate(rig);
				const v0x = new Float32Array(rt.memory.buffer, rt.p2l_mesh_vertices(rig, 0), 6)[0];
				if (Math.abs(v0x - 450.0) > 1e-3) throw new Error("Expected deformed vertex x=450, got " + v0x);
				rt.p2l_rig_free(rig);
				rt.p2l_wasm_free_instance(iid);
				""".trimIndent(),
			)
			val proc = ProcessBuilder("node", script.toString(), wasmFile.toString(), zipFile.toString())
				.redirectErrorStream(true)
				.start()
			val out = proc.inputStream.bufferedReader().use { it.readText() }
			assertEquals(0, proc.waitFor(), out)
		} finally {
			deleteTree(temp)
		}
	}

	@org.junit.jupiter.api.Tag("integration")
	@Test
	fun nativePreviewEvaluatesGroupedAndIsolatedPartsMatchingCpuEvaluator() {
		Assumptions.assumeTrue(P2lRuntime.load() != null, "Native p2l_runtime library not built")
		val document = Characters.head(physics = false)
		val basePreview = PSD2LivePipeline().buildPreview(document.source, PipelineConfig(meshOnly = false, generatePhysics = false, exportMoc3 = false, atlasSize = 256))
		val basePuppet = basePreview.rig.puppet
		Assumptions.assumeTrue(basePuppet.drawables.size >= 2 && basePuppet.parts.isNotEmpty(), "Expected grouped puppet drawables")

		val partId: PartId = basePuppet.parts.first().id
		val firstDrawable = basePuppet.drawables[0].id
		val restChildren = basePuppet.drawables.drop(1).map { RenderDrawable(it.id) }
		val isolatedGroup = RenderGroup(
			partId = partId,
			drawOrder = 520,
			children = listOf(RenderDrawable(firstDrawable)),
			composite = PartComposite(
				blendMode = BlendMode.Normal,
				alphaBlendMode = AlphaBlendMode.Over,
				opacity = 0.85f,
				multiplyColor = ColorRgb(0.9f, 0.95f, 1.0f),
				screenColor = ColorRgb(0.05f, 0.0f, 0.02f),
			),
		)
		val updatedParts = basePuppet.parts.map { p ->
			if (p.id == partId) p.copy(groupMode = io.github.psd2live.rig.model.PartGroupMode.Isolated, drawOrder = 520, composite = checkNotNull(isolatedGroup.composite))
			else p
		}
		val groupedPuppet = basePuppet.copy(
			parts = updatedParts,
			renderRoot = RenderGroup(partId = null, drawOrder = 500, children = listOf(isolatedGroup) + restChildren),
		)
		assertTrue(RigCanvasSupport.hasRenderGroups(groupedPuppet))
		val groupedModel = basePreview.copy(rig = basePreview.rig.copy(puppet = groupedPuppet))
		val pose = mapOf(ParameterId("ParamAngleX") to 12f)

		// Trigger background native compile and await completion
		NativePreview.evaluate(groupedModel, pose, allowSchedule = true)
		NativePreview.awaitIdle()

		val nativeGeom = NativePreview.evaluate(groupedModel, pose, allowSchedule = false)
		assertNotNull(nativeGeom, "NativePreview should compile and evaluate grouped/isolated models")
		val exactGeom = RigCanvasSupport.evaluateExact(groupedModel, pose)

		assertTrue(partId in nativeGeom.partCompositeStates, "Isolated part composite state must be populated")
		val nativeComp = assertNotNull(nativeGeom.partCompositeStates[partId])
		val exactComp = assertNotNull(exactGeom.partCompositeStates[partId])
		assertTrue(abs(nativeComp.opacity - exactComp.opacity) < 1e-4f)
		assertTrue(abs(nativeComp.multiplyColor.red - exactComp.multiplyColor.red) < 1e-4f)
		assertTrue(abs(nativeComp.screenColor.red - exactComp.screenColor.red) < 1e-4f)

		val nativeFirst = assertNotNull(nativeGeom.worldPositions[firstDrawable])
		val exactFirst = assertNotNull(exactGeom.worldPositions[firstDrawable])
		assertEquals(exactFirst.size, nativeFirst.size)
		for (i in exactFirst.indices) {
			assertTrue(abs(nativeFirst[i] - exactFirst[i]) < 1e-3f, "Vertex mismatch at $i: ${nativeFirst[i]} vs ${exactFirst[i]}")
		}
	}

	private fun compileMockCubismCore(dir: Path): Path {
		val cSrc = dir.resolve("mock_cubism_core.c")
		val soOut = dir.resolve("libLive2DCubismCore.so")
		// Reads minimal MOC3 header + count table (at 0x40) + section offsets (at 0x180) so real exported moc3 bundles load and evaluate!
		Files.writeString(
			cSrc,
			"""
			#include <stdint.h>
			#include <stdlib.h>
			#include <string.h>

			typedef struct MockMoc {
				const uint8_t* raw;
				uint32_t size;
				int32_t parts;
				int32_t params;
				int32_t drawables;
			} MockMoc;

			typedef struct MockModel {
				const MockMoc* moc;
				const char** part_ids;
				float* part_opacities;
				const char** param_ids;
				int32_t* param_types;
				float* param_min;
				float* param_max;
				float* param_def;
				float* param_val;
				int32_t* param_repeats;
				const char** draw_ids;
				uint8_t* draw_cflags;
				uint8_t* draw_dflags;
				int32_t* draw_tex;
				int32_t* draw_order;
				int32_t* render_order;
				float* draw_opacity;
				int32_t* mask_counts;
				const int32_t** masks;
				int32_t* vcounts;
				const float** vpos;
				const float** vuvs;
				int32_t* icounts;
				const uint16_t** indices;
				float* mul_colors;
				float* scr_colors;
				int32_t* parent_parts;
			} MockModel;

			static int32_t rd_i32(const uint8_t* p, uint32_t len, uint32_t off) {
				if (off + 4 > len) return 0;
				int32_t v = 0;
				memcpy(&v, p + off, 4);
				return v;
			}

			uint32_t csmGetVersion(void) { return 0x05010000u; }
			uint32_t csmGetLatestMocVersion(void) { return 5u; }
			uint32_t csmGetMocVersion(const void* address, uint32_t size) {
				if (!address || size < 8) return 0;
				const uint8_t* p = (const uint8_t*)address;
				if (memcmp(p, "MOC3", 4) != 0) return 0;
				return p[4];
			}
			int32_t csmHasMocConsistency(void* address, uint32_t size) {
				return csmGetMocVersion(address, size) > 0 ? 1 : 0;
			}
			void* csmGetLogFunction(void) { return NULL; }
			void csmSetLogFunction(void* h) { (void)h; }

			void* csmReviveMocInPlace(void* address, uint32_t size) {
				if (!csmHasMocConsistency(address, size) || size < 0x200) return NULL;
				const uint8_t* p = (const uint8_t*)address;
				uint32_t count_off = (uint32_t)rd_i32(p, size, 0x40);
				MockMoc* m = (MockMoc*)calloc(1, sizeof(MockMoc));
				m->raw = p;
				m->size = size;
				m->parts = rd_i32(p, size, count_off + 0);
				m->params = rd_i32(p, size, count_off + 16);
				m->drawables = rd_i32(p, size, count_off + 24);
				if (m->parts < 0 || m->parts > 4096) m->parts = 0;
				if (m->params < 0 || m->params > 4096) m->params = 0;
				if (m->drawables < 0 || m->drawables > 4096) m->drawables = 0;
				return m;
			}

			uint32_t csmGetSizeofModel(const void* moc) {
				return moc ? (uint32_t)sizeof(MockModel) + 64u : 0u;
			}

			void* csmInitializeModelInPlace(const void* moc_ptr, void* address, uint32_t size) {
				if (!moc_ptr || !address || size < sizeof(MockModel)) return NULL;
				const MockMoc* moc = (const MockMoc*)moc_ptr;
				const uint8_t* p = moc->raw;
				uint32_t len = moc->size;
				MockModel* md = (MockModel*)address;
				memset(md, 0, sizeof(MockModel));
				md->moc = moc;

				int32_t np = moc->parts;
				uint32_t part_id_off = (uint32_t)rd_i32(p, len, 0x188);
				md->part_ids = (const char**)calloc((size_t)(np + 1), sizeof(char*));
				md->part_opacities = (float*)calloc((size_t)(np + 1), sizeof(float));
				for (int32_t i = 0; i < np; ++i) {
					md->part_ids[i] = (part_id_off + (uint32_t)(i + 1) * 64u <= len) ? (const char*)(p + part_id_off + (uint32_t)i * 64u) : "Part";
					md->part_opacities[i] = 1.0f;
				}

				int32_t nparam = moc->params;
				uint32_t param_id_off = (uint32_t)rd_i32(p, len, 0x204);
				uint32_t param_max_off = (uint32_t)rd_i32(p, len, 0x210);
				uint32_t param_min_off = (uint32_t)rd_i32(p, len, 0x214);
				uint32_t param_def_off = (uint32_t)rd_i32(p, len, 0x218);
				md->param_ids = (const char**)calloc((size_t)(nparam + 1), sizeof(char*));
				md->param_types = (int32_t*)calloc((size_t)(nparam + 1), sizeof(int32_t));
				md->param_min = (float*)calloc((size_t)(nparam + 1), sizeof(float));
				md->param_max = (float*)calloc((size_t)(nparam + 1), sizeof(float));
				md->param_def = (float*)calloc((size_t)(nparam + 1), sizeof(float));
				md->param_val = (float*)calloc((size_t)(nparam + 1), sizeof(float));
				md->param_repeats = (int32_t*)calloc((size_t)(nparam + 1), sizeof(int32_t));
				for (int32_t i = 0; i < nparam; ++i) {
					md->param_ids[i] = (param_id_off + (uint32_t)(i + 1) * 64u <= len) ? (const char*)(p + param_id_off + (uint32_t)i * 64u) : "Param";
					float mn = -30.0f, mx = 30.0f, df = 0.0f;
					if (param_min_off + (uint32_t)(i + 1) * 4u <= len) memcpy(&mn, p + param_min_off + (uint32_t)i * 4u, 4);
					if (param_max_off + (uint32_t)(i + 1) * 4u <= len) memcpy(&mx, p + param_max_off + (uint32_t)i * 4u, 4);
					if (param_def_off + (uint32_t)(i + 1) * 4u <= len) memcpy(&df, p + param_def_off + (uint32_t)i * 4u, 4);
					md->param_min[i] = mn;
					md->param_max[i] = mx;
					md->param_def[i] = df;
					md->param_val[i] = df;
				}

				int32_t nd = moc->drawables;
				md->draw_ids = (const char**)calloc((size_t)(nd + 1), sizeof(char*));
				md->draw_cflags = (uint8_t*)calloc((size_t)(nd + 1), 1);
				md->draw_dflags = (uint8_t*)calloc((size_t)(nd + 1), 1);
				md->draw_tex = (int32_t*)calloc((size_t)(nd + 1), sizeof(int32_t));
				md->draw_order = (int32_t*)calloc((size_t)(nd + 1), sizeof(int32_t));
				md->render_order = (int32_t*)calloc((size_t)(nd + 1), sizeof(int32_t));
				md->draw_opacity = (float*)calloc((size_t)(nd + 1), sizeof(float));
				md->mask_counts = (int32_t*)calloc((size_t)(nd + 1), sizeof(int32_t));
				md->masks = (const int32_t**)calloc((size_t)(nd + 1), sizeof(int32_t*));
				md->vcounts = (int32_t*)calloc((size_t)(nd + 1), sizeof(int32_t));
				md->vpos = (const float**)calloc((size_t)(nd + 1), sizeof(float*));
				md->vuvs = (const float**)calloc((size_t)(nd + 1), sizeof(float*));
				md->icounts = (int32_t*)calloc((size_t)(nd + 1), sizeof(int32_t));
				md->indices = (const uint16_t**)calloc((size_t)(nd + 1), sizeof(uint16_t*));
				md->mul_colors = (float*)calloc((size_t)(nd + 1) * 4u, sizeof(float));
				md->scr_colors = (float*)calloc((size_t)(nd + 1) * 4u, sizeof(float));
				md->parent_parts = (int32_t*)calloc((size_t)(nd + 1), sizeof(int32_t));
				for (int32_t i = 0; i < nd; ++i) {
					md->draw_ids[i] = "ArtMesh";
					md->draw_dflags[i] = 0x01;
					md->draw_order[i] = 500;
					md->render_order[i] = i;
					md->draw_opacity[i] = 1.0f;
					md->mul_colors[i * 4 + 0] = 1.0f;
					md->mul_colors[i * 4 + 1] = 1.0f;
					md->mul_colors[i * 4 + 2] = 1.0f;
					md->mul_colors[i * 4 + 3] = 1.0f;
					md->parent_parts[i] = -1;
				}
				return md;
			}

			void csmUpdateModel(void* model) { (void)model; }
			void csmReadCanvasInfo(const void* model, float* size, float* origin, float* ppu) {
				(void)model;
				if (size) { size[0] = 2048.0f; size[1] = 2048.0f; }
				if (origin) { origin[0] = 1024.0f; origin[1] = 1024.0f; }
				if (ppu) { *ppu = 2048.0f; }
			}
			int32_t csmGetParameterCount(const void* m) { return ((const MockModel*)m)->moc->params; }
			const char** csmGetParameterIds(const void* m) { return ((const MockModel*)m)->param_ids; }
			const int32_t* csmGetParameterTypes(const void* m) { return ((const MockModel*)m)->param_types; }
			const float* csmGetParameterMinimumValues(const void* m) { return ((const MockModel*)m)->param_min; }
			const float* csmGetParameterMaximumValues(const void* m) { return ((const MockModel*)m)->param_max; }
			const float* csmGetParameterDefaultValues(const void* m) { return ((const MockModel*)m)->param_def; }
			float* csmGetParameterValues(void* m) { return ((MockModel*)m)->param_val; }
			const int32_t* csmGetParameterRepeats(const void* m) { return ((const MockModel*)m)->param_repeats; }
			int32_t csmGetParameterKeyCount(const void* m, int32_t idx) { (void)m; (void)idx; return 0; }
			const float* csmGetParameterKeyValues(const void* m, int32_t idx) { (void)m; (void)idx; return NULL; }

			int32_t csmGetPartCount(const void* m) { return ((const MockModel*)m)->moc->parts; }
			const char** csmGetPartIds(const void* m) { return ((const MockModel*)m)->part_ids; }
			float* csmGetPartOpacities(void* m) { return ((MockModel*)m)->part_opacities; }
			const int32_t* csmGetPartParentPartIndices(const void* m) { (void)m; return NULL; }

			int32_t csmGetDrawableCount(const void* m) { return ((const MockModel*)m)->moc->drawables; }
			const char** csmGetDrawableIds(const void* m) { return ((const MockModel*)m)->draw_ids; }
			const uint8_t* csmGetDrawableConstantFlags(const void* m) { return ((const MockModel*)m)->draw_cflags; }
			const uint8_t* csmGetDrawableDynamicFlags(const void* m) { return ((const MockModel*)m)->draw_dflags; }
			const int32_t* csmGetDrawableTextureIndices(const void* m) { return ((const MockModel*)m)->draw_tex; }
			const int32_t* csmGetDrawableDrawOrders(const void* m) { return ((const MockModel*)m)->draw_order; }
			const int32_t* csmGetDrawableRenderOrders(const void* m) { return ((const MockModel*)m)->render_order; }
			const float* csmGetDrawableOpacities(const void* m) { return ((const MockModel*)m)->draw_opacity; }
			const int32_t* csmGetDrawableMaskCounts(const void* m) { return ((const MockModel*)m)->mask_counts; }
			const int32_t** csmGetDrawableMasks(const void* m) { return ((const MockModel*)m)->masks; }
			const int32_t* csmGetDrawableVertexCounts(const void* m) { return ((const MockModel*)m)->vcounts; }
			const float** csmGetDrawableVertexPositions(const void* m) { return ((const MockModel*)m)->vpos; }
			const float** csmGetDrawableVertexUvs(const void* m) { return ((const MockModel*)m)->vuvs; }
			const int32_t* csmGetDrawableIndexCounts(const void* m) { return ((const MockModel*)m)->icounts; }
			const uint16_t** csmGetDrawableIndices(const void* m) { return ((const MockModel*)m)->indices; }
			const float* csmGetDrawableMultiplyColors(const void* m) { return ((const MockModel*)m)->mul_colors; }
			const float* csmGetDrawableScreenColors(const void* m) { return ((const MockModel*)m)->scr_colors; }
			const int32_t* csmGetDrawableParentPartIndices(const void* m) { return ((const MockModel*)m)->parent_parts; }
			void csmResetDrawableDynamicFlags(void* m) { (void)m; }
			""".trimIndent(),
		)
		val rc = ProcessBuilder("cc", "-shared", "-fPIC", "-Wl,-z,noexecstack", "-O2", cSrc.toString(), "-o", soOut.toString())
			.inheritIO()
			.start()
			.waitFor()
		assertEquals(0, rc, "Failed to compile mock Live2DCubismCore shared library")
		return soOut
	}

	private fun deleteTree(root: Path) {
		if (!Files.exists(root)) return
		Files.walk(root).use { stream ->
			stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
		}
	}
}
