/** Recalibrates low-resolution SVG ink colors, position, and opacity against source art. */
package io.github.psd2live.application

import io.github.psd2live.document.SemanticTag
import io.github.psd2live.project.DrawingKit
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import org.w3c.dom.Element
import kotlin.math.*

/** Keep the new curves of a low-resolution detail while restoring its characteristic ink range. */
object HdInk {
    private val colors=Regex("""#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{3})(?![\w-])""")
    private val roles=setOf(SemanticTag.EYEBROW,SemanticTag.EYELASH,SemanticTag.NOSE,SemanticTag.MOUTH,
        SemanticTag.MOUTH_CLOSE,SemanticTag.MOUTH_OPEN,SemanticTag.EARWEAR)
    private fun histogram(src: LayerRaster, channel: Int): IntArray {
        val h=IntArray(256)
        for (i in 0 until src.width*src.height) {
            val a=src.channel(i,3)
            if(a>=20) h[src.channel(i,channel)]+=a
        }
        return h
    }
    private fun quantile(h: IntArray, fraction: Double): Int {
        val total=h.sum()
        var count=0
        for(i in h.indices) { count+=h[i]; if(count>=max(1.0,total*fraction)) return i }
        return 255
    }
    fun calibrate(svg: String, src: LayerRaster, place: LayerCanvasRect, kit: DrawingKit?, tag: SemanticTag?): String {
        if(tag !in roles || max(src.width,src.height)>=96) return svg
        val raw=WorkspaceVectorDrawing.render(svg,kit,src.width,src.height)
        val quantiles=listOf(.02,.12,.35,.65,.88,.98)
        val map=Array(3) { k->
            val before=histogram(raw,k)
            val after=histogram(src,k)
            val guide=quantiles.map { quantile(before,it) }
            val paint=quantiles.map { quantile(after,it) }
            IntArray(256) { value->
                val n=guide.indexOfFirst { it>=value }
                when {
                    n < 0 -> paint.last()
                    n == 0 -> paint.first()
                    else -> (paint[n-1]+(paint[n]-paint[n-1])*(value-guide[n-1]).toDouble()/max(1,guide[n]-guide[n-1])).roundToInt()
                }
            }
        }
        val doc=WorkspaceVectorDrawing.parse(svg)
        val elements=doc.documentElement.getElementsByTagName("*")
        fun remap(value: String): String {
            if(!colors.matches(value)) return value
            val digits=value.drop(1)
            val rgb=(if(digits.length==3) digits.map { "$it$it" }.joinToString("") else digits).toInt(16)
            val c=(map[0][rgb ushr 16] shl 16) or (map[1][rgb ushr 8 and 255] shl 8) or map[2][rgb and 255]
            return "#"+c.toString(16).padStart(6,'0')
        }
        val properties=setOf("fill","stroke","stop-color","color")
        for(i in 0 until elements.length) {
            val el=elements.item(i) as Element
            for(prop in properties) if(el.hasAttribute(prop)) el.setAttribute(prop,remap(el.getAttribute(prop).trim()))
            if(el.hasAttribute("style")) el.setAttribute("style",WorkspaceVectorDrawing.declarations(el.getAttribute("style")).joinToString(";") {
                (key,value)-> key+":"+(if(key in properties) remap(value) else value)
            })
        }
        fun moments(r: LayerRaster): DoubleArray {
            var sum=0.0
            var x=0.0
            var y=0.0
            for(p in 0 until r.width*r.height) { val a=r.channel(p,3); sum+=a; x+=a*(p%r.width+.5); y+=a*(p/r.width+.5) }
            return doubleArrayOf(sum,x/max(1.0,sum),y/max(1.0,sum))
        }
        val target=moments(src)
        val m=moments(raw)
        val dx=(target[1]-m[1]).coerceIn(-1.5,1.5)*place.width/src.width
        val dy=(target[2]-m[2]).coerceIn(-1.5,1.5)*place.height/src.height
        val group=doc.documentElement.lastChild as Element
        group.setAttribute("transform","translate($dx $dy) "+group.getAttribute("transform"))
        if(m[0]>1.18*target[0]) group.setAttribute("opacity",(target[0]/m[0]).coerceIn(.60,1.0).toString())
        return WorkspaceVectorDrawing.write(doc)
    }
}
