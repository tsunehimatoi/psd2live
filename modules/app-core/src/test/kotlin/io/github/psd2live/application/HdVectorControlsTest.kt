/**
 * Verifies HD vector controls: lock configuration, matte alignment, source routing,
 * banding rejection, geometry gating, and bounded retries.
 */
package io.github.psd2live.application

import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import kotlin.math.*
import kotlin.test.*

class HdVectorControlsTest {
    @Test fun desktopLockIsPerUserAndSharedInstallationsCanSelectTheirQueue() {
        val home = java.nio.file.Path.of("test-user")
        val shared = home.resolve("shared/gpu.lock")
        val override = home.resolve("override/gpu.lock")
        assertEquals(home.resolve(".psd2live/locks/unlimited-svg.lock"), UnlimitedSvgClient.configuredLock(null, null, home))
        assertEquals(shared, UnlimitedSvgClient.configuredLock("", shared.toString(), home))
        assertEquals(override, UnlimitedSvgClient.configuredLock(override.toString(), shared.toString(), home))
    }

    private fun image(w: Int,h: Int,rgba: (Int,Int)->Int): LayerRaster {
        val data=ByteArray(w*h*4)
        for (p in 0 until w*h) {
            val argb=rgba(p%w,p/w)
            for (c in 0..3) data[p*4+c]=(argb ushr ((2-c+4)%4*8)).toByte()
        }
        return LayerRaster(w,h,data)
    }

    @Test fun conditionalMatteAndTransparentInsetsSurviveTheCanvasTransform() {
        fun solid(color: Int)=image(80,60) { x,y -> if (x in 12..65 && y in 7..53) color else 0 }
        val light=HdLayerFrame.frame(solid(-1))!!
        val dark=HdLayerFrame.frame(solid(0xff241934.toInt()))!!
        assertEquals(0x162036,light.matte); assertEquals(HdLayerFrame.WHITE,dark.matte)
        val coords=listOf(light.vx,light.vy,light.vw,light.vh)
        val path="""<rect x="${coords[0]}" y="${coords[1]}" width="${coords[2]}" height="${coords[3]}" fill="#fff"/>"""
        val raw="""<svg viewBox="0 0 1024 1024"><g><rect width="1024" height="1024" fill="#162036"/>$path<circle cx="512" cy="512" r="80" fill="#162036"/></g></svg>"""
        val rect=LayerCanvasRect(-32.25f,18.5f,120f,75f)
        val cleaned=light.align(raw,light.matte,rect).svg
        val native=WorkspaceVectorDrawing.render(cleaned,null,80,60)
        assertEquals(rect,WorkspaceVectorDrawing.viewBox(cleaned))
        assertEquals(0,native.channel(0,3)); assertEquals(255,native.channel(15+10*80,0))
        assertEquals(22,native.channel(40+30*80,0))
        for (y in 0 until 60) for (x in 0 until 80)
            assertEquals(if (x in 12..65 && y in 7..53) 255 else 0,native.channel(y*80+x,3))
    }

    @Test fun sourceRoutingSkipsOnlyEmptyAndBroadFeatherEffects() {
        val empty=image(64,64) { _,_->0 }
        val soft=image(64,64) { x,y -> ((255*(1-hypot(x-32.0,y-32.0)/32)).toInt().coerceIn(0,255) shl 24) or 0xff5678 }
        val texture=image(80,80) { x,y -> if ((x+y)%2==0) -1 else 0xff000000.toInt() }
        assertEquals("vector_candidate", HdCraftGate.inspect(texture).route)
        for ((src,route) in listOf(empty to "empty",soft to "raster_soft_alpha")) {
            val retained=WorkspaceHdVector.candidate(src,LayerCanvasRect(0f,0f,80f,80f),4f,null,HdInference { _,_,_-> error("Unexpected inference") })
            assertNull(retained.raster); assertEquals(route,retained.report["route"].toString().trim('"'))
        }
    }

    @Test fun broadRepeatedBandsAreRejectedAndSingleCelEdgesRemainEligible() {
        fun ramp(steps: Boolean)=image(100,60) { x,_ ->
            val level=if (steps) ((x*2)/32)*32 else x*2
            0xff000000.toInt() or (level*0x010101)
        }
        val core=BooleanArray(6000) { true }
        val banded=HdGradient.measure(ramp(false),ramp(true),core,false)
        assertTrue(banded.repeated>=3)
        fun cel(hard: Boolean)=image(100,60) { x,_ ->
            val level=if (hard) (if (x<50) 120 else 138) else 120+(x-48).coerceIn(0,3)*6
            0xff000000.toInt() or (level*0x010101)
        }
        assertFalse(HdGradient.measure(cel(false),cel(true),core,false).banded)
    }

    @Test fun geometryGateDetectsAddedIslandsAndInconsistentHighResolution() {
        fun disk(x: Double, y: Double) = (x-32)*(x-32)+(y-32)*(y-32)<=225
        val source=image(64,64) { x,y -> if (disk(x.toDouble(),y.toDouble())) -1 else 0 }
        val noisy=image(64,64) { x,y -> if (disk(x.toDouble(),y.toDouble()) || x in 2..50 && x%5==0 && y==2) -1 else 0 }
        val wrong=image(256,256) { x,y -> if (disk(x/4.0-6,y/4.0)) -1 else 0 }
        val gate=HdCraftGate.compareVectorUpscale(source,noisy,wrong,0x162036)
        assertTrue("new_fragments" in gate.reasons)
        assertTrue("inconsistent_high_resolution" in gate.reasons)
    }

    @Test fun retryTruncatedOrDamagedPaintAtMostOnceAndKeepOriginal() {
        val source=image(32,32) { _,_-> -1 }
        val place=LayerCanvasRect(0f,0f,32f,32f)
        var calls=0
        val result=WorkspaceHdVector.candidate(source,place,2f,null,HdInference { _,_,_ -> calls++; throw HdHttpError(422) })
        assertNull(result.raster); assertEquals(2,calls)
        val malformed=WorkspaceHdVector.candidate(source,place,2f,null,HdInference { _,_,_ -> "<svg><path" })
        assertNull(malformed.raster)
        assertTrue(malformed.report.toString().contains("invalid_candidate"))
    }
}
