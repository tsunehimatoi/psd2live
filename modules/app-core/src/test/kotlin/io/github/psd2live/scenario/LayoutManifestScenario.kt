/**
 * Integration scenario verifying layout manifest import (density, order, groups, tags, variants,
 * reference layers, zip archives, validation refusals, and vector SVG materials).
 */
package io.github.psd2live.scenario

import io.github.psd2live.document.*
import io.github.psd2live.application.LayoutManifest
import io.github.psd2live.application.WorkspaceLayoutEdits
import io.github.psd2live.application.WorkspaceMaterialFiles
import io.github.psd2live.application.WorkspaceSourceImporter
import io.github.psd2live.core.*
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.document.art.*
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.art.RasterImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A layout manifest opens as a Layout project laid out as it says: pixel density, stack ordering, groups, tags,
 * variants, reference layers, zip archives, validation errors, and vector SVG layers.
 */
@org.junit.jupiter.api.Tag("integration")
class LayoutManifestScenario {
	@TempDir lateinit var temp: Path

	private val figure = Characters.figure().source
	private val names = mapOf("back_hair" to "back hair", "leg_r" to "legwear-r", "leg_l" to "legwear-l", "skirt" to "skirt",
		"top" to "top", "sleeve_r" to "handwear-r", "sleeve_l" to "handwear-l", "face" to "face", "front_hair" to "front hair")
	private val groups = mapOf("back_hair" to "head", "face" to "head", "front_hair" to "head", "sleeve_r" to "body/arms", "sleeve_l" to "body/arms")
	private val config = PipelineConfig(atlasSize = 512, generatePhysics = false, exportMoc3 = false)

	private fun box(id: String): LayerBounds = opaqueBox(figure.layers.single { it.name == id }.raster)
	private fun figureStack(): List<String> = WorkspaceLayoutEdits.stack(figure).map { names.getValue(it.name) }
	private fun stack(source: SourceArt): List<String> = WorkspaceLayoutEdits.stack(source).map { it.name }

	@Test fun aManifestOpensReordersGeneratesAndHandlesReferenceLayers() = Studio.run(temp, checks = setOf(Studio.Check.REPLAY)) {
		val path = manifest(Files.createDirectories(temp.resolve("out")), references = setOf("back_hair"))
		step("open the manifest") { WorkspaceSourceImporter(runtime).importLayout(path, null, runtime.state.value.state, initialConfig = config) }
		val document = now.document
		val source = document.source
		expect("open", stack(source) == figureStack()) { "the stack is ${stack(source)}" }
		val face = source.layers.single { it.name == "face" }
		expect("face density", face.id.raw == "face" && face.bounds == box("face") && face.raster.width == box("face").width * 2 && face.groupPath == "head") {
			"the face is ${face.id.raw} over ${face.bounds} with ${face.raster.width} px" }
		val t = box("top")
		expect("subpixel rect", source.layers.single { it.name == "top" }.canvasRect() == LayerCanvasRect(t.left + 0.25f, t.top + 0.25f, t.width.toFloat(), t.height.toFloat())) { "top rect off" }
		expect("groups & opacity", source.groups.map { it.path }.toSet() == setOf("head", "body", "body/arms") &&
			source.groups.single { it.path == "head" }.opacity == 0.9f && source.layers.single { it.name == "skirt" }.opacity == 0.8f) { "groups or opacity off" }
		expect("not generated", !document.layout.generation.generated && puppet.deformers.isEmpty()) { "a manifest opens to arrange before generating" }

		val id = { name: String -> document.source.layers.single { it.name == name }.id.raw }
		val overrides = document.layerOverrides
		expect("tags & variant", overrides[id("legwear-l")]?.let { it.tag to it.side } == (SemanticTag.LEGWEAR to Side.LEFT) &&
			document.layout.layerTags[id("top")] == setOf("coat") &&
			overrides[id("skirt")]?.let { Triple(it.type, it.tag, it.parameter) } == Triple(LayerType.TOGGLE, SemanticTag.BOTTOMWEAR, "ParamSkirt") &&
			id("handwear-r") !in overrides) { "overrides or tags mismatch" }

		// Reference layer shows as a quad before generation and stays out of generation.
		val hair = id("back hair")
		expect("reference marked", document.layout.referenceLayerIds == setOf(hair) &&
			document.assets.assets.single { it.name == "back hair" }.defaultReference) { "reference not marked" }
		fun quad() = puppet.drawables.single { now.model.rig.layerIdByDrawableId[it.id.raw] == hair }
		expect("reference quad", quad().mesh!!.vertexCount == 4 && hair in now.model.atlas.placementByLayerId) { "reference quad unexpected" }

		// Stack reorder before generation, refused on generated layers afterwards.
		edit("face to the back", WorkspaceLayoutEdits.REORDER, req("layer_ids" to listOf("face"), "to" to "back"))
		expect("back", stack(now.document.source).last() == "face") { "${stack(now.document.source)}" }
		edit("face above the top", WorkspaceLayoutEdits.REORDER, req("layer_ids" to listOf("face"), "to" to "above", "target" to id("top")))
		val above = stack(now.document.source)
		expect("above", above.indexOf("face") == above.indexOf("top") - 1) { "$above" }

		edit("generate", "rig_generate", req())
		expect("generated", puppet.deformers.isNotEmpty()) { "the manifest's layers did not generate a rig" }
		refused("a generated layer keeps its order", WorkspaceLayoutEdits.REORDER, req("layer_ids" to listOf("face"), "to" to "back"))
		refused("a generated layer stays a model layer", WorkspaceLayoutEdits.MARK_REFERENCE, req("layer_ids" to listOf("face"), "reference" to true))

		// Reference layer lands in guide-image part, remains movable & toggleable, and survives reopen.
		val guidePart = puppet.parts.singleOrNull { it.id.raw == io.github.psd2live.application.WorkspaceReferenceMeshes.PART_ID }
		expect("guide part", guidePart != null && guidePart.isSketch) { "guide part missing" }
		edit("the reference moves to the front", WorkspaceLayoutEdits.REORDER, req("layer_ids" to listOf(hair), "to" to "front"))
		expect("front", stack(now.document.source).first() == "back hair") { "${stack(now.document.source)}" }
		reopen()
		expect("kept", now.document.layout.referenceLayerIds == setOf(hair)) { "reference lost on reopen" }
		edit("give it back", WorkspaceLayoutEdits.MARK_REFERENCE, req("layer_ids" to listOf(hair), "reference" to false))
		expect("model layer", puppet.parts.none { it.id.raw == io.github.psd2live.application.WorkspaceReferenceMeshes.PART_ID }) { "guide part remained" }
	}

	@Test fun aZipHoldingTheManifestReadsTheSameAndInvalidManifestsAreRefused() {
		val directory = Files.createDirectories(temp.resolve("out"))
		val path = manifest(directory)
		val atRoot = zip(directory, temp.resolve("root.zip"), "")
		val inFolder = zip(directory, temp.resolve("folder.zip"), "figure/")
		val read = LayoutManifest.read(path)
		for (archive in listOf(atRoot, inFolder)) {
			assertTrue(LayoutManifest.matches(archive))
			val zipped = LayoutManifest.read(archive)
			assertEquals(read.layers.map { it.name to it.rect }, zipped.layers.map { it.name to it.rect })
			assertTrue(read.layers.zip(zipped.layers).all { (a, b) -> a.raster.rgba.contentEquals(b.raster.rgba) })
		}
		val entries = WorkspaceMaterialFiles.read(listOf(atRoot))
		assertEquals(figureStack().reversed(), entries.map { it.name })
		val face = entries.single { it.name == "face" }
		assertEquals(listOf("figure", "head"), face.folder)
		assertEquals(LayerCanvasRect.of(box("face")), face.placement)
		assertEquals(setOf("top", "coat"), entries.single { it.name == "top" }.tags)

		// Validation refusals.
		val badDir = Files.createDirectories(temp.resolve("bad"))
		Characters.disc(badDir, "disc.png", size = 16)
		Characters.disc(temp, "outside.png", size = 16)
		fun badManifest(vararg layers: JsonObject, version: Int = 1, format: String = LayoutManifest.FORMAT): Path =
			badDir.resolve("m.json").also { Files.writeString(it, buildJsonObject {
				put("format", format); put("version", version)
				put("canvas", buildJsonObject { put("width", 64); put("height", 64) }); put("layers", JsonArray(layers.toList()))
			}.toString()) }
		fun badLayer(image: String, width: Int = 16, height: Int = 16) = buildJsonObject {
			put("name", "disc"); put("image", buildJsonObject { put("path", image); put("width", width); put("height", height) })
			put("rect", buildJsonObject { put("left", 0); put("top", 0); put("width", 16); put("height", 16) })
		}
		assertEquals(1, LayoutManifest.read(badManifest(badLayer("disc.png"))).layers.size)
		assertFailsWith<IllegalArgumentException> { LayoutManifest.read(badManifest(badLayer("../outside.png"))) }
		assertFailsWith<IllegalArgumentException> { LayoutManifest.read(badManifest(badLayer("disc.png", width = 17))) }
		assertFailsWith<IllegalArgumentException> { LayoutManifest.read(badManifest(badLayer("disc.png"), version = 2)) }
		assertFalse(LayoutManifest.matches(badManifest(badLayer("disc.png"), format = "something-else")))
		val good = badManifest(badLayer("disc.png"))
		val twice = temp.resolve("twice.zip")
		ZipOutputStream(Files.newOutputStream(twice)).use { out ->
			for (name in listOf("a.json", "b.json")) { out.putNextEntry(ZipEntry(name)); out.write(Files.readAllBytes(good)); out.closeEntry() }
			out.putNextEntry(ZipEntry("disc.png")); out.write(Files.readAllBytes(badDir.resolve("disc.png"))); out.closeEntry()
		}
		assertFailsWith<IllegalArgumentException> { LayoutManifest.read(twice) }
	}

	@Test fun aManifestWithSvgLayersImportsVectorMaterials() = Studio.run(temp, checks = emptySet()) {
		val dir = Files.createDirectories(temp.resolve("svg_manifest"))
		val parts = Files.createDirectories(dir.resolve("parts"))
		Files.writeString(parts.resolve("badge.svg"), """<svg xmlns="http://www.w3.org/2000/svg" width="40" height="20" viewBox="0 0 40 20"><rect width="40" height="20" fill="#e05252"/></svg>""")
		Files.writeString(parts.resolve("crest.svg"), """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24"><circle cx="12" cy="12" r="10" fill="#4b7ee8"/></svg>""")
		val manifestPath = dir.resolve("layout.json").also {
			Files.writeString(it, buildJsonObject {
				put("format", LayoutManifest.FORMAT)
				put("version", LayoutManifest.VERSION)
				put("name", "svg_demo")
				put("canvas", buildJsonObject { put("width", 256); put("height", 256) })
				put("layers", buildJsonArray {
					add(buildJsonObject {
						put("id", "badge"); put("name", "badge")
						put("image", buildJsonObject { put("path", "parts/badge.svg"); put("density", 3.0) })
						put("rect", buildJsonObject { put("left", 10); put("top", 20); put("width", 40); put("height", 20) })
					})
					add(buildJsonObject {
						put("id", "crest"); put("name", "crest")
						put("image", buildJsonObject { put("path", "parts/crest.svg"); put("width", 96); put("height", 96) })
						put("rect", buildJsonObject { put("left", 80); put("top", 40); put("width", 24); put("height", 24) })
					})
				})
			}.toString())
		}
		step("open svg manifest") { WorkspaceSourceImporter(runtime).importLayout(manifestPath, null, runtime.state.value.state, initialConfig = config) }
		val badge = now.document.source.layers.single { it.id.raw == "badge" }
		val crest = now.document.source.layers.single { it.id.raw == "crest" }
		expect("svg density", badge.raster.width == 120 && badge.raster.height == 60) { "badge raster=${badge.raster.width}x${badge.raster.height}" }
		expect("svg explicit size", crest.raster.width == 96 && crest.raster.height == 96) { "crest raster=${crest.raster.width}x${crest.raster.height}" }
		val badgeMat = now.document.assetOfLayer("badge")
		val crestMat = now.document.assetOfLayer("crest")
		expect("vector materials", badgeMat?.kind == io.github.psd2live.document.asset.AssetKind.VECTOR && crestMat?.kind == io.github.psd2live.document.asset.AssetKind.VECTOR) {
			"manifest SVG layers lost VECTOR material kind: $badgeMat, $crestMat" }
	}

	private fun manifest(directory: Path, references: Set<String> = emptySet()): Path {
		val layers = WorkspaceLayoutEdits.stack(figure).reversed().map { layer ->
			val name = names.getValue(layer.name)
			val b = opaqueBox(layer.raster)
			val scale = if (layer.name == "face") 2 else 1
			val file = "parts/${layer.name}.png"
			Files.createDirectories(directory.resolve("parts"))
			Files.write(directory.resolve(file), PngCodec.write(RasterImage(b.width * scale, b.height * scale, crop(layer.raster, b, scale))))
			val shift = if (layer.name == "top") 0.25 else 0.0
			buildJsonObject {
				if (layer.name in setOf("face", "top")) put("id", layer.name)
				put("name", name)
				put("image", buildJsonObject { put("path", file); put("width", b.width * scale); put("height", b.height * scale) })
				put("rect", buildJsonObject { put("left", b.left + shift); put("top", b.top + shift); put("width", b.width); put("height", b.height) })
				groups[layer.name]?.let { put("group", it) }
				if (layer.name in references) put("reference", true)
				when (layer.name) {
					"top" -> put("tags", JsonArray(listOf("top", "coat").map(::JsonPrimitive)))
					"leg_l" -> put("tags", JsonArray(listOf("leg", "left").map(::JsonPrimitive)))
					"skirt" -> { put("tags", JsonArray(listOf(JsonPrimitive("bottom")))); put("opacity", 0.8)
						put("variant", buildJsonObject { put("type", "toggle"); put("parameter", "ParamSkirt") }) }
				}
			}
		}
		return directory.resolve("figure.json").also {
			Files.writeString(it, buildJsonObject {
				put("format", LayoutManifest.FORMAT); put("version", LayoutManifest.VERSION); put("name", "figure")
				put("canvas", buildJsonObject { put("width", figure.widthPx); put("height", figure.heightPx) })
				put("groups", JsonArray(listOf(buildJsonObject { put("path", "head"); put("opacity", 0.9) })))
				put("layers", JsonArray(layers))
			}.toString())
		}
	}

	private fun zip(directory: Path, target: Path, prefix: String): Path {
		ZipOutputStream(Files.newOutputStream(target)).use { out ->
			Files.walk(directory).use { files -> files.filter(Files::isRegularFile).sorted().toList() }.forEach { file ->
				out.putNextEntry(ZipEntry(prefix + directory.relativize(file).joinToString("/")))
				out.write(Files.readAllBytes(file)); out.closeEntry()
			}
		}
		return target
	}

	private fun opaqueBox(raster: LayerRaster): LayerBounds {
		var left = raster.width; var top = raster.height; var right = 0; var bottom = 0
		for (y in 0 until raster.height) for (x in 0 until raster.width) if (raster.rgba[(y * raster.width + x) * 4 + 3].toInt() != 0) {
			left = minOf(left, x); top = minOf(top, y); right = maxOf(right, x + 1); bottom = maxOf(bottom, y + 1)
		}
		return LayerBounds(left, top, right - left, bottom - top)
	}

	private fun crop(raster: LayerRaster, box: LayerBounds, scale: Int): ByteArray {
		val w = box.width * scale; val h = box.height * scale
		val out = ByteArray(w * h * 4)
		for (y in 0 until h) for (x in 0 until w)
			System.arraycopy(raster.rgba, ((box.top + y / scale) * raster.width + box.left + x / scale) * 4, out, (y * w + x) * 4, 4)
		return out
	}
}
