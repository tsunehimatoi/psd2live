package io.github.psd2live.application

import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.canvasRect
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.project.ProjectRepository
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import io.github.psd2live.document.art.LayerRaster
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.*
import kotlin.test.*

class HdFusionTest {
    private val lab=Path.of(System.getenv("PSD2LIVE_SVG_LAB") ?: "../../svg-live2d-lab").toAbsolutePath().normalize()
    private fun raster(w: Int,h: Int,f: (Int,Int)->Int): LayerRaster {
        val bits=ByteArray(w*h*4)
        for(i in 0 until w*h) {
            val color=f(i%w,i/w)
            bits[i*4]=(color ushr 16).toByte()
            bits[i*4+1]=(color ushr 8).toByte()
            bits[i*4+2]=color.toByte()
            bits[i*4+3]=(color ushr 24).toByte()
        }
        return LayerRaster(w,h,bits)
    }

    @Test fun scopeAndReferenceTypeSurviveDuplicateIdsAndRemovedFilters() {
        val input="""<svg viewBox="0 0 20 10"><defs><filter id="blur"><feGaussianBlur stdDeviation="4"/></filter></defs>
          <style>#shape { stroke: none; filter: url(#blur) }</style>
          <g id="part"><defs><linearGradient id="ink"><stop stop-color="#ff0000"/></linearGradient><rect id="shape" width="10" height="10" fill="url(#ink)"/></defs><use href="#shape"/></g>
          <g id="part" transform="translate(10 0)"><defs><linearGradient id="ink"><stop stop-color="#0033ff"/></linearGradient><rect id="shape" width="10" height="10" style="filter:url(#blur);fill:url(#ink)"/></defs><use href="#shape"/></g>
          </svg>"""
        val fixed=WorkspaceVectorDrawing.prepareExternal(input,modelDrawing=true).svg
        val dom=WorkspaceVectorDrawing.parse(fixed)
        val nodes=dom.getElementsByTagName("*")
        val ids=(0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }.map { it.getAttribute("id") }.filter { it.isNotEmpty() }
        assertEquals(ids.distinct(),ids)
        assertFalse("GaussianBlur" in fixed || "url(#blur)" in fixed)
        val actual=WorkspaceVectorDrawing.render(fixed,null,20,10)
        assertEquals(255,actual.channel(5*20+3,0))
        assertEquals(255,actual.channel(5*20+13,2))
        assertEquals(0,actual.channel(5*20+13,0))
    }

    @Test fun cleanExtrapolatesOnlyEdgeColourAndClearsUnsupportedDust() {
        val src=raster(16,8) { x,y-> when {
            x in 5..9 && y in 2..5 -> 0xff9b5522.toInt()
            x==10 && y==4 -> 0x58888888
            x==15 && y==7 -> 0x03030303
            else -> 0
        }}
        val cleaned=HdFusion.clean(src)
        val edge=4*16+10
        assertEquals(listOf(155,85,34,88),(0..3).map { cleaned.channel(edge,it) })
        assertEquals(0,cleaned.channel(127,3))
        assertEquals(3,src.channel(127,3))
        val frame=assertNotNull(HdLayerFrame.frame(src))
        val image=ImageIO.read(frame.upload(0xffffff).inputStream())
        val reference=ImageIO.read(frame.upload(0xffffff,src).inputStream())
        assertFalse(image.getRGB(0,0,2048,2048,null,0,2048).contentEquals(reference.getRGB(0,0,2048,2048,null,0,2048)))
    }

    @Test fun densitiesAndShadingRespectAlphaHolesAndCanvasUnits() {
        assertEquals(8f,HdFusion.density(LayerCanvasRect(2f,3f,19f,19f)))
        assertEquals(4f,HdFusion.density(LayerCanvasRect(2f,3f,124f,138f)))
        val src=raster(32,32) { x,y-> if(x in 2..28 && y in 2..28 && !(x in 5..10 && y in 5..10)) 0xffaa7655.toInt() else 0 }
        val wrong=raster(128,128) { x,y-> if(x in 8..115 && y in 8..115 && x !in 64..72) -1 else 0 }
        val fixed=HdFusion.render(HdFusion.HYBRID,src,wrong)
        assertEquals(255,fixed.channel(64*128+68,3))
        assertEquals(0,fixed.channel(30*128+30,3))
        assertEquals(0,fixed.channel(0,3))
        val evidence=HdCraftGate.Comparison(listOf("core_color_changed"),mapOf("soft_iou" to .97,"core_mean" to 48.0))
        assertEquals(HdFusion.PURE,HdFusion.select(src,evidence,SemanticTag.EYEWHITE,false).track)
        assertNull(HdFusion.select(src,evidence.copy(metrics=mapOf("soft_iou" to .5)),SemanticTag.FACE,true).track)
    }

    @Test fun actualFirstStageExceptionsRenderBeforeRouting() = kotlinx.coroutines.runBlocking {
        val folder=lab.resolve("02_hd_layer_pipeline/2b/star_lan")
        val project=folder.resolve("rigged-original.psd2live")
        assumeTrue(Files.isRegularFile(project))
        val rows=Json.parseToJsonElement(Files.readString(folder.resolve("layers.json"))).jsonArray.map { it.jsonObject }
        val ids=setOf("back hair#0","legwear#1","handwear-l#3","neck#5","face#14")
        ProjectRepository().open(project).use { open->
            val doc=open.history.head().snapshot
            for(id in ids) {
                val layer=doc.source.layers.single { it.id.raw==id }
                val exchange=rows.single { it["id"]?.jsonPrimitive?.content==id }.getValue("exchanges").jsonArray.first { e->
                    e.jsonObject.getValue("response").jsonObject["http"]?.jsonPrimitive?.int==200
                }.jsonObject
                val raw=Files.readString(folder.resolve(exchange.getValue("path").jsonPrimitive.content).resolve("raw.svg"))
                val frame=requireNotNull(HdLayerFrame.frame(layer.raster))
                val drawing=frame.align(raw,exchange.getValue("matte").jsonPrimitive.content.drop(1).toInt(16),layer.canvasRect())
                val pixels=WorkspaceVectorDrawing.render(drawing.svg,null,layer.raster.width*4,layer.raster.height*4)
                assertTrue((0 until pixels.width*pixels.height).any { pixels.channel(it,3)>128 && pixels.channel(it,0)>36 },id)
                assertEquals(layer.canvasRect(),WorkspaceVectorDrawing.viewBox(drawing.svg))
            }
        }
    }

    @Test fun actualFlatPaintedAndWashedIrisesKeepTheirDifferentStyles() {
        for ((relative, flat) in listOf("tml/14" to true, "tml/15" to true,
            "star_lan/20" to false, "star_lan/22" to false, "ds/17" to false)) {
            val path = lab.resolve("05_v2_aesthetic_fusion/svg_bank").resolve(relative).resolve("source.png")
            assumeTrue(Files.isRegularFile(path))
            val source = WorkspaceTextureEdits.decodePng(Files.readAllBytes(path))
            assertEquals(flat, HdIris.flatPigment(source), relative)
        }
    }

    @Test fun irisLightsFollowSourcePeaksAndLeaveBlueFloorColoured() {
        val bank=lab.resolve("05_v2_aesthetic_fusion/svg_bank/star_lan")
        for((idx,expectedX) in listOf("20" to 10.70,"22" to 8.81)) {
            val path=bank.resolve(idx).resolve("source.png")
            assumeTrue(Files.isRegularFile(path))
            val src=WorkspaceTextureEdits.decodePng(Files.readAllBytes(path))
            val spot=HdIris.spots(src).single()
            assertEquals(expectedX,spot.x,.2)
            assertTrue(spot.y < src.height*.52)
            val guide=raster(152,152) { x,y-> if(hypot(x-76.0,y-76.0)<67) -1 else 0 }
            val iris=HdIris.paint(src,guide)
            val light=(spot.y*8).toInt()*152+(spot.x*8).toInt()
            assertTrue((0..2).all { iris.channel(light,it)>245 })
            assertTrue(iris.channel(110*152+76,2)>iris.channel(110*152+76,0))
            assertEquals(0,iris.channel(0,3))
        }
    }
}
