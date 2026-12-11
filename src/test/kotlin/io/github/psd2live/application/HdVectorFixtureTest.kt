package io.github.psd2live.application

import io.github.psd2live.document.*
import com.sun.net.httpserver.HttpServer
import io.github.psd2live.core.PreviewRenderer
import io.github.psd2live.project.*
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.document.art.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.*
import kotlin.test.*

class HdVectorFixtureTest {
    @TempDir lateinit var temp: Path
    private val bench = Path.of(System.getenv("PSD2LIVE_HD_FIXTURES") ?: "../../svg-live2d-lab/01_svg_benchmarks").toAbsolutePath().normalize()
    private fun fixture(part: String): Triple<LayerRaster,LayerCanvasRect,JsonObject> {
        assumeTrue(Files.isDirectory(bench), "Set PSD2LIVE_HD_FIXTURES to the read-only benchmark directory")
        val dir=bench.resolve("samples").resolve(part)
        val geo=Json.parseToJsonElement(Files.readString(dir.resolve("geometry.json"))).jsonObject
        val (l,t,r,b)=geo.getValue("rect").jsonArray.map { it.jsonPrimitive.int }
        return Triple(WorkspaceTextureEdits.decodePng(Files.readAllBytes(dir.resolve("source.png"))),
            LayerCanvasRect(l.toFloat(),t.toFloat(),(r-l).toFloat(),(b-t).toFloat()),geo)
    }
    private fun svg(part: String,mode: String)=Files.readString(bench.resolve("runs").resolve(part).resolve(mode).resolve("raw.svg"))
    private fun color(mode: JsonObject)=mode.getValue("rgb").jsonArray.fold(0) { rgb,v -> (rgb shl 8)+v.jsonPrimitive.int }

    @Test fun threeCraftRoundsRetainTheOriginalOrderAndFullLayerRegistration() {
        val output = System.getenv("PSD2LIVE_PAINT_ORDER_EVIDENCE")?.let(Path::of)
        for (part in listOf("eliza_ear_r", "tml_neck_shirt", "ds_sclera_iris")) {
            val (src, place, metadata) = fixture(part)
            val mode = metadata.getValue("modes").jsonObject.getValue("crop_auto").jsonObject
            val frame = requireNotNull(HdLayerFrame.frame(src))
            val aligned = frame.align(svg(part, "crop_auto"), color(mode), place).svg
            val sequence = WorkspaceSvgPaintOrder(aligned, null)
            assertEquals(place, WorkspaceVectorDrawing.viewBox(aligned))
            assertTrue(sequence.count >= 2, part)
            val cut = sequence.count / 2
            val half = sequence.render(cut, src.width, src.height)
            val full = sequence.render(sequence.count, src.width, src.height)
            val ordinary = WorkspaceVectorDrawing.render(aligned, null, src.width, src.height)
            assertContentEquals(ordinary.rgba, full.rgba, part)
            assertTrue(half.rgba.indices.any { it % 4 == 3 && half.rgba[it] != 0.toByte() }, part)
            assertFalse(half.rgba.contentEquals(full.rgba), part)
            assertTrue(sequence.render(0, src.width, src.height).rgba.all { it == 0.toByte() }, part)
            output?.resolve(part)?.let { dir ->
                Files.createDirectories(dir)
                Files.writeString(dir.resolve("aligned.svg"), aligned)
                for ((name, raster) in listOf("source" to src, "prefix-$cut" to half, "full-${sequence.count}" to full)) {
                    ImageIO.write(PreviewRenderer.rasterImage(raster.width, raster.height, raster.rgba),
                        "png", dir.resolve("$name.png").toFile())
                }
            }
        }
    }

    @Test fun historicalPairsUseTheMatteActuallySent() {
        val rows=mutableListOf<String>()
        for (part in listOf("ds_sclera","tml_sclera","ds_tail","ds_face","ds_lash","eliza_blush")) {
            val (src,place,geo)=fixture(part)
            val inspect=HdCraftGate.inspect(src)
            val frame=assertNotNull(HdLayerFrame.frame(src))
            for (mode in listOf("crop_auto","crop_white")) {
                val meta=geo.getValue("modes").jsonObject.getValue(mode).jsonObject
                val rgb=color(meta)
                val drawing=frame.align(svg(part,mode),rgb,place)
                val aligned=drawing.svg
                assertEquals(place,WorkspaceVectorDrawing.viewBox(aligned))
                val renders=listOf(1,2,4).map { k -> WorkspaceVectorDrawing.render(aligned,null,src.width*k,src.height*k) }
                val compare=drawing.compare(src,renders[0],renders[2],rgb)
                val row=buildJsonObject {
                    put("part",part); put("mode",mode); put("matte",rgb); put("selected",frame.matte); put("route",inspect.route)
                    put("pass",compare.pass); put("reasons",JsonArray(compare.reasons.map(::JsonPrimitive)))
                    put("metrics",JsonObject(compare.metrics.mapValues { JsonPrimitive(it.value) }))
                }
                rows += row.toString()
                System.getenv("PSD2LIVE_HD_EVIDENCE")?.let { out ->
                    val directory=File(out,part+"/"+mode).apply { mkdirs() }
                    File(directory,"decision.json").writeText(row.toString())
                    for ((i,raster) in renders.withIndex()) ImageIO.write(PreviewRenderer.rasterImage(raster.width,raster.height,raster.rgba),"png",File(directory,"render-"+listOf(1,2,4)[i]+"x.png"))
                }
            }
        }
        println(rows.joinToString("\n"))
        for (text in rows) {
            val row=Json.parseToJsonElement(text).jsonObject
            val part=row["part"]!!.jsonPrimitive.content
            val expected=part in setOf("ds_sclera","tml_sclera","ds_tail","ds_face") && row["mode"]!!.jsonPrimitive.content=="crop_auto"
            assertEquals(expected,row["pass"]!!.jsonPrimitive.boolean,text)
            if (part=="eliza_blush") assertEquals("raster_soft_alpha",row["route"]!!.jsonPrimitive.content)
            if (part=="ds_lash" && row["mode"]!!.jsonPrimitive.content=="crop_auto")
                assertTrue(row["reasons"]!!.jsonArray.contains(JsonPrimitive("posterized_gradient")),text)
        }
    }

    @Test fun modelSubboxAndCanvasMatrixAgreeOnTheRealEye() {
        val (src,rect,_)=fixture("ds_sclera")
        val frame=HdLayerFrame.frame(src)!!
        val raw=svg("ds_sclera","crop_auto")
        val aligned=frame.align(raw,frame.matte,rect).svg
        val doc=WorkspaceVectorDrawing.parse(raw)
        val groups=doc.getElementsByTagName("g")
        val background=(0 until groups.length).map { groups.item(it) as org.w3c.dom.Element }.single { it.getAttribute("id")=="background" }
        background.parentNode.removeChild(background)
        doc.documentElement.removeAttribute("width"); doc.documentElement.removeAttribute("height")
        doc.documentElement.setAttribute("viewBox",listOf(frame.vx,frame.vy,frame.vw,frame.vh).joinToString(" "))
        doc.documentElement.setAttribute("preserveAspectRatio","none")
        val stops = doc.getElementsByTagName("stop")
        for (i in 0 until stops.length) {
            val stop = stops.item(i) as org.w3c.dom.Element
            if (!stop.hasAttribute("offset")) stop.setAttribute("offset", "0")
        }
        for (k in listOf(1,2,4)) {
            // Bypass production normalization and matrix wrapping for the independently specified Skia reference.
            val expected=WorkspaceMaterialFiles.rasterize(WorkspaceVectorDrawing.write(doc),k*src.width,k*src.height)
            val actual=WorkspaceVectorDrawing.render(aligned,null,k*src.width,k*src.height)
            val count=actual.rgba.indices.count { actual.rgba[it]!=expected.rgba[it] }
            println("native_vs_canvas scale="+k+" different_channels="+count)
            assertEquals(0,count,"scale "+k)
            assertTrue(actual.channel((actual.height/2)*actual.width+actual.width/2,0)>200)
        }
    }

    @Test fun mockHttpPreservesLayerAndRestoresOriginalAfterDensityChange()=runBlocking {
        val (eye,place,_)=fixture("ds_sclera")
        val (blush,_,_)=fixture("eliza_blush")
        val template=Characters.head(false)
        val layers=template.source.layers.map {
            val original=WorkspaceSourceLayer.copyOf(it,it.order) as WorkspaceSourceLayer
            when (it.id.raw) {
                "face" -> original.copy(raster=eye,rect=place,bounds=LayerBounds(place.left.toInt(),place.top.toInt(),eye.width,eye.height),opacity=.62f,blend=LayerBlend.Multiply,clipped=true)
                "hair" -> original.copy(raster=blush)
                else -> original
            }
        }
        val doc=WorkspaceMaterialEdits.addLinked(template.copy(source=WorkspaceSourceArt(template.source.widthPx,template.source.heightPx,layers,template.source.groups),
            layout=template.layout.copy(layerTags=mapOf("face" to setOf("test-eye"))), parentOverrides=mapOf("face" to "hair")),"source")
        val model=WorkspacePreviewBuilder().build(template)
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val calls=mutableListOf<Pair<String,Int>>()
        val headers=mutableListOf<Map<String,List<String>>>()
        server.createContext("/v1/vectorize") { exchange ->
            exchange.use {
                val bytes=it.requestBody.readBytes()
                val square=ImageIO.read(bytes.inputStream())
                assertEquals(2048,square.width); assertEquals(2048,square.height)
                headers+=it.requestHeaders.toMap()
                if (System.getProperty("os.name").equals("Linux", true)) {
                    // A real util-linux flock must conflict while the JNA client owns this inode.
                    assertEquals(1, ProcessBuilder("flock", "-xn", temp.resolve("shared/locks/gpu.lock").toString(), "true").start().waitFor())
                }
                calls+=it.requestURI.query to (square.getRGB(0,0) and 0xffffff)
                val code=listOf(503,422,200).getOrElse(calls.lastIndex) { 500 }
                val body=if (code==200) svg("ds_sclera","crop_auto").encodeToByteArray() else byteArrayOf()
                it.sendResponseHeaders(code,body.size.toLong())
                it.responseBody.use { stream -> stream.write(body) }
            }
        }
        server.start()
        val uri=URI("http://127.0.0.1:"+server.address.port)
        val captures = temp.resolve("capture")
        val settings = mapOf("psd2live.svg.endpoint" to uri.toString(),
            "psd2live.svg.lock" to temp.resolve("shared/locks/gpu.lock").toString(),
            "psd2live.svg.captureDirectory" to captures.toString())
        val previous = settings.mapValues { (key, value) -> System.setProperty(key, value) }
        try {
            fun op(name: String)=WorkspaceDocumentOperation(name,buildJsonObject { putJsonArray("layer_ids") { add("face"); add("hair") } })
            val measured=WorkspaceDocumentEdits.apply(op(WorkspaceHdVector.UPGRADE),doc,model)
            assertSame(doc.source, measured.source)
            assertEquals(doc.layout.layerMaterials, measured.layout.layerMaterials)
            assertEquals("candidate", measured.layout.hdReports.getValue("face").getValue("status").jsonPrimitive.content)
            val selected = buildJsonObject { putJsonArray("layer_ids") { add("face") } }
            val recommended = WorkspaceHdVector.apply(WorkspaceDocumentOperation(WorkspaceHdVector.RECOMMEND, selected),
                measured, model, WorkspaceRasterWork.Direct, HdInference { _, _, _ -> error("A measured candidate must reuse its stored source and artwork") })
            assertEquals("adopted", recommended.layout.hdReports.getValue("face").getValue("status").jsonPrimitive.content)
            val recommendedRestored = WorkspaceDocumentEdits.apply(WorkspaceDocumentOperation(WorkspaceHdVector.REVERT, selected), recommended, model)
            assertContentEquals(eye.rgba, recommendedRestored.source.layers.single { it.id.raw == "face" }.raster.rgba)
            val preview=WorkspaceDocumentEdits.apply(WorkspaceDocumentOperation(WorkspaceHdVector.PREVIEW, selected),measured,model)
            assertEquals("preview", preview.layout.hdReports.getValue("face").getValue("status").jsonPrimitive.content)
            val upgraded=WorkspaceDocumentEdits.apply(WorkspaceDocumentOperation(WorkspaceHdVector.ADOPT, selected),preview,model)
            assertEquals("adopted", upgraded.layout.hdReports.getValue("face").getValue("status").jsonPrimitive.content)
            assertEquals(3,calls.size)
            val exchanges = captures.toFile().listFiles()!!.toList()
            assertEquals(3, exchanges.size)
            assertEquals(setOf(503, 422, 200), exchanges.map {
                assertTrue(it.resolve("input.png").length() > 0)
                assertEquals(2048, ImageIO.read(it.resolve("input.png")).width)
                Json.parseToJsonElement(it.resolve("response.json").readText()).jsonObject.getValue("http").jsonPrimitive.int
            }.toSet())
            assertEquals(svg("ds_sclera", "crop_auto"), exchanges.single { it.resolve("raw.svg").exists() }.resolve("raw.svg").readText())
            assertTrue(calls.last().first.contains("repetition_penalty=1.05"))
            assertTrue(calls.all { it.second==0x162036 })
            for (header in headers) {
                fun field(name: String)=header.entries.firstOrNull { it.key.equals(name,true) }?.value?.firstOrNull()
                assertEquals(uri.toString(),field("Origin")); assertEquals(uri.authority,field("Host"))
                assertEquals("image/png",field("Content-Type")); assertTrue(field("Content-Length")!!.toInt()>0)
            }
            val item=upgraded.layout.materials.item(upgraded.layout.layerMaterials.getValue("face"))!!
            assertEquals(MaterialKind.BITMAP,item.kind,upgraded.layout.hdReports.toString())
            assertEquals(HdFusion.SOFT, upgraded.layout.hdCandidates.getValue("face").track)
            assertEquals(place,item.placement)
            assertEquals("raster_soft_alpha",upgraded.layout.hdReports.getValue("hair")["route"]!!.jsonPrimitive.content)
            assertSame(blush,upgraded.source.layers.single { it.id.raw=="hair" }.raster)
            val original=doc.source.layers.single { it.id.raw=="face" }
            val updated=upgraded.source.layers.single { it.id.raw=="face" }
            assertEquals(original.name,updated.name); assertEquals(original.groupPath,updated.groupPath); assertEquals(original.opacity,updated.opacity)
            assertEquals(original.blend,updated.blend); assertEquals(original.clipped,updated.clipped); assertEquals(original.bounds,updated.bounds)
            assertEquals(doc.parentOverrides,upgraded.parentOverrides); assertEquals(doc.layout.layerTags,upgraded.layout.layerTags)
            val four=WorkspaceMaterialEdits.resolution(upgraded,model,item.id,null,null,4f)
            assertEquals(eye.width*4,four.source.layers.single { it.id.raw=="face" }.raster.width)
            val project = SyntheticProject(temp, layers = 1, size = 8, revisions = 1)
            val revision = WorkspaceRevisions.of(four)
            project.tree.commit(project.tree.head().node.id, four, revision, revision, "HD material", "user")
            project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())
            val archive = temp.resolve("hd.psd2live")
            ProjectRepository(writeHeadCache = false).save(project.capture(), archive)
            val loaded = ProjectRepository().open(archive).use { it.history.head().snapshot }
            assertEquals(four.layout.hdReports, loaded.layout.hdReports)
            assertEquals(four.layout.hdCandidates, loaded.layout.hdCandidates)
            val restored=WorkspaceDocumentEdits.apply(op(WorkspaceHdVector.REVERT),loaded,model)
            assertContentEquals(eye.rgba,restored.source.layers.single { it.id.raw=="face" }.raster.rgba)
            assertEquals(doc.layout.layerMaterials,restored.layout.layerMaterials)
            assertEquals(doc.layout.materials.items.map { it.id },restored.layout.materials.items.map { it.id })
            // An independent edit to the old material must not change the immutable backup.
            val oldId = doc.layout.layerMaterials.getValue("face")
            val painted = LayerRaster(eye.width, eye.height, ByteArray(eye.rgba.size) { 127 })
            val edited = loaded.copy(layout = loaded.layout.copy(materials = loaded.layout.materials.copy(
                items = loaded.layout.materials.items.map { if (it.id == oldId) it.copy(raster = painted) else it })))
            val recovered = WorkspaceDocumentEdits.apply(op(WorkspaceHdVector.REVERT), edited, model)
            assertSame(painted, recovered.layout.materials.item(oldId)!!.raster)
            assertContentEquals(eye.rgba, recovered.source.layers.single { it.id.raw == "face" }.raster.rgba)
            assertNotEquals(oldId, recovered.layout.layerMaterials.getValue("face"))
            assertEquals(3,calls.size)
        } finally {
            for ((key, value) in previous) {
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
            server.stop(0)
        }
    }

    @Test fun recordedMatteHttpReplayHonoursSourceRoutingAndFallback() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var expectedMatte = 0
        var raw = ""
        var calls = 0
        server.createContext("/v1/vectorize") { exchange ->
            exchange.use {
                val upload = ImageIO.read(it.requestBody)
                val matches = (upload.getRGB(0, 0) and 0xffffff) == expectedMatte
                val bytes = raw.encodeToByteArray()
                it.sendResponseHeaders(if (matches) 200 else 400, bytes.size.toLong())
                it.responseBody.use { body -> body.write(bytes) }
                calls++
            }
        }
        server.start()
        try {
            val client = UnlimitedSvgClient(URI("http://127.0.0.1:"+server.address.port), temp.resolve("replay.lock"), 15_000, 1)
            for (part in listOf("ds_sclera","tml_sclera","ds_tail","ds_face","ds_lash","eliza_blush")) {
                val (src,place,geo) = fixture(part)
                val frame = HdLayerFrame.frame(src)!!
                val route = HdCraftGate.inspect(src).route
                for (mode in listOf("crop_auto","crop_white")) {
                    expectedMatte = color(geo.getValue("modes").jsonObject.getValue(mode).jsonObject)
                    raw = svg(part,mode)
                    val before = calls
                    // Explicitly re-use the recorded matte. There is no recorded second model run
                    // with a different penalty here, so the mock repeats the identical response.
                    val result = if (route=="vector_candidate")
                        WorkspaceHdVector.redraw(frame.copy(matte=expectedMatte,contrastMatte=expectedMatte),place,2f,null,client)
                    else WorkspaceHdVector.candidate(src,place,2f,null,client)
                    if (mode == "crop_auto" && part in setOf("ds_sclera","tml_sclera","ds_tail","ds_face")) assertNotNull(result.raster,part)
                    if (part == "ds_sclera" && mode == "crop_white") {
                        assertNotNull(result.raster); assertEquals(HdFusion.HYBRID,result.track)
                    }
                    if (part == "eliza_blush") assertNull(result.raster)
                    if (result.raster != null) assertEquals(place, WorkspaceVectorDrawing.viewBox(requireNotNull(result.svg)))
                    if (route!="vector_candidate") assertEquals(before,calls)
                }
            }
        } finally { server.stop(0) }
    }

    @Test fun matchedUploadPixelsEqualTheRecordedPillowRgbSquare() {
        for ((part,mode) in listOf("ds_sclera" to "crop_auto", "tml_sclera" to "crop_white", "ds_tail" to "crop_auto")) {
            val (src,_,geo) = fixture(part)
            val rgb = color(geo.getValue("modes").jsonObject.getValue(mode).jsonObject)
            val frame = HdLayerFrame.frame(src)!!
            val actual = ImageIO.read(frame.upload(rgb, cleaned = src).inputStream())
            val expected = ImageIO.read(bench.resolve("samples").resolve(part).resolve(mode+".png").toFile())
            assertFalse(actual.colorModel.hasAlpha())
            val w = actual.width
            for (y in 0 until actual.height) assertContentEquals(expected.getRGB(0,y,w,1,null,0,w),
                actual.getRGB(0,y,w,1,null,0,w),part+" row "+y)
        }
    }

    @Test fun conditionalMatteSelectsWhiteForDarkBackHairAndRecordsHistoricalDifferences() {
        val (back,_,_) = fixture("tml_backhair")
        assertEquals(HdLayerFrame.WHITE,HdLayerFrame.frame(back)!!.matte)
        val (eye,_,_) = fixture("tml_sclera")
        assertEquals(0x9e4184,HdLayerFrame.frame(eye)!!.matte)
    }

    @Test fun stopDefaultsAndMonotonicOffsetsAreCanonical() {
        val svg="""<svg viewBox="0 0 20 20"><defs><radialGradient id="paint"><stop stop-color="#fff"/><stop offset="45%"/><stop offset=".2"/><stop offset="150%"/></radialGradient></defs></svg>"""
        for (result in listOf(WorkspaceVectorDrawing.prepareExternal(svg).svg,WorkspaceVectorDrawing.resolve(svg,null))) {
            val stops=WorkspaceVectorDrawing.parse(result).getElementsByTagName("stop")
            assertEquals(listOf(0.0,.45,.45,1.0),(0 until stops.length).map { (stops.item(it) as org.w3c.dom.Element).getAttribute("offset").toDouble() })
        }
    }

    @Test fun measuredEyeKeepsItsFittedRigWhenPreviewedAndReopened() {
        val (_, _, geo) = fixture("ds_sclera")
        val psd = Path.of(geo.getValue("source").jsonPrimitive.content)
        assumeTrue(Files.isRegularFile(psd))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/vectorize") { ex -> ex.use {
            it.requestBody.readBytes()
            val response = svg("ds_sclera","crop_auto").encodeToByteArray()
            it.sendResponseHeaders(200,response.size.toLong())
            it.responseBody.use { body -> body.write(response) }
        } }
        server.start()
        val settings = mapOf("psd2live.svg.endpoint" to "http://127.0.0.1:" + server.address.port,
            "psd2live.svg.lock" to temp.resolve("test.lock").toString())
        val previous = settings.mapValues { (key, value) -> System.setProperty(key, value) }
        try {
            io.github.psd2live.scenario.Studio.run(temp, checks = emptySet()) {
                step("Import with fitted eyes and skeleton") {
                    WorkspaceSourceImporter(runtime).importPsd(psd, null, runtime.state.value.state,
                        modifiers = WorkspaceInitialModifiers.CUSTOM,
                        preset = WorkspaceInitialPreset.forMode(WorkspaceInitialModifiers.DEFAULT).copy(skeleton = true))
                }
                val before = now.model
                val artwork = now.document.source
                val id = artwork.layers.single { it.name == "eyewhite-r" }.id.raw
                val request = buildJsonObject { putJsonArray("layer_ids") { add(id) } }
                edit("Measure", WorkspaceHdVector.UPGRADE, request)
                assertSame(artwork, now.document.source)
                val candidate = now.document.layout.hdCandidates.getValue(id)
                save(); reopen()
                assertEquals(candidate, now.document.layout.hdCandidates.getValue(id))
                edit("Preview the candidate", WorkspaceHdVector.PREVIEW, request)
                save(); reopen()
                val after = now.model
                assertEquals(before.rig.puppet.parameters, after.rig.puppet.parameters)
                val old = before.rig.puppet.drawables.associateBy { it.id }
                val fresh = after.rig.puppet.drawables.associateBy { it.id }
                assertEquals(old.keys, fresh.keys)
                for ((key, mesh) in old) {
                    assertContentEquals(mesh.mesh?.indices, fresh.getValue(key).mesh?.indices, key.raw)
                    assertEquals(mesh.parentDeformerId, fresh.getValue(key).parentDeformerId)
                }
                for ((axis,value) in listOf("ParamEyeROpen" to 0f, "ParamEyeROpen" to .5f, "ParamEyeROpen" to 2f, "ParamAngleX" to 30f)) {
                    val pose = mapOf(io.github.psd2live.rig.model.ParameterId(axis) to value)
                    val a = io.github.psd2live.core.RigCanvasSupport.evaluateExact(before, pose).worldPositions
                    val b = io.github.psd2live.core.RigCanvasSupport.evaluateExact(after, pose).worldPositions
                    for ((mesh, points) in a) {
                        val updated = b.getValue(mesh)
                        assertEquals(points.size, updated.size)
                        assertTrue(points.indices.all { abs(points[it] - updated[it]) < .01f }, mesh.raw + " " + axis)
                    }
                }
            }
        } finally {
            for ((key, value) in previous) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            server.stop(0)
        }
    }
}
