/** Analyzes iris highlights and pupil geometry to paint or fit upscaled iris vectors. */
package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.project.DrawingKit
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import java.awt.geom.Area
import java.awt.geom.Path2D
import kotlin.math.*
import io.github.psd2live.application.atlas.WorkspaceAtlasFootprints

object HdIris {
    data class Spot(val x: Double,val y: Double,val rx: Double,val ry: Double)
    private fun luminance(src: LayerRaster, p: Int) =
        .2126*src.channel(p,0)+.7152*src.channel(p,1)+.0722*src.channel(p,2)

    /** Analyze specular sites only inside this iris. No generated part or mask is split from a colour. */
    fun spots(src: LayerRaster): List<Spot> {
        val w = src.width
        val h = src.height
        val grid = HdMask(w,h)
        val sigma = max(1.4,.11*min(w,h))
        val radius = ceil(3*sigma).toInt()
        val weights = DoubleArray(radius+1) { exp(-.5*(it/sigma).pow(2)) }
        val lum = DoubleArray(grid.size) { luminance(src,it) }
        val horizontal = DoubleArray(grid.size)
        val mass = DoubleArray(grid.size)
        for (p in lum.indices) {
            val x=p%w
            for (xx in max(0,x-radius)..min(w-1,x+radius)) {
                val q=p-x+xx
                val weight=weights[abs(xx-x)]*src.channel(q,3)
                horizontal[p]+=weight*lum[q]
                mass[p]+=weight
            }
        }
        val residual = DoubleArray(grid.size)
        val seed = BooleanArray(grid.size)
        val support = BooleanArray(grid.size)
        for (p in lum.indices) {
            val y=p/w
            var total=0.0
            var weight=0.0
            for (yy in max(0,y-radius)..min(h-1,y+radius)) {
                val q=p+(yy-y)*w
                total+=horizontal[q]*weights[abs(yy-y)]
                weight+=mass[q]*weights[abs(yy-y)]
            }
            val diff=lum[p]-total/max(1.0,weight)
            residual[p]=diff
            val chroma=(0..2).maxOf { src.channel(p,it) }-(0..2).minOf { src.channel(p,it) }
            seed[p]=src.channel(p,3)>158 && lum[p]>143 && chroma<62 && diff>53
            support[p]=src.channel(p,3)>140 && (lum[p]>211 && chroma<47 || lum[p]>126 && chroma<75 && diff>39)
        }
        val labeled=grid.islands(support)
        val candidates=mutableListOf<Pair<Double,Spot>>()
        for (label in 1 until labeled.areas.size) {
            if (labeled.areas[label]>.125*w*h) continue
            val pixels=lum.indices.filter { labeled.labels[it]==label }
            if (pixels.none { seed[it] }) continue
            val length=pixels.maxOf { it%w }-pixels.minOf { it%w }+1
            val height=pixels.maxOf { it/w }-pixels.minOf { it/w }+1
            if (length>.5*w || height>.42*h) continue
            val total=pixels.sumOf { max(1.0,residual[it]-18) }
            val x=pixels.sumOf { (it%w+.5)*max(1.0,residual[it]-18) }/total
            val y=pixels.sumOf { (it/w+.5)*max(1.0,residual[it]-18) }/total
            val peak=pixels.maxOf { residual[it] }
            if (y>.56*h && (pixels.size>.033*w*h || peak<68)) continue
            val aspect=sqrt((length.toDouble()/height).coerceIn(.68,1.55))
            val r=max(.48,sqrt(pixels.size/Math.PI)*.83)
            candidates+=peak to Spot(x,y,r*aspect,r/aspect)
        }
        return candidates.sortedByDescending { it.first }.take(4).map { it.second }
    }

    /** Fraction of painted interior with nearly constant source luminance, independent of iris hue. */
    fun flatPigment(src: LayerRaster): Boolean {
        var samples = 0
        var flat = 0
        for (y in 2 until src.height - 2) for (x in 2 until src.width - 2) {
            val p = y * src.width + x
            if (src.channel(p, 3) < 217 || src.channel(p - 2, 3) < 217 || src.channel(p + 2, 3) < 217 ||
                src.channel(p - 2 * src.width, 3) < 217 || src.channel(p + 2 * src.width, 3) < 217) continue
            var low = 255.0
            var high = 0.0
            for (dy in -1..1) for (dx in -1..1) {
                val value = luminance(src, p + dy * src.width + dx)
                low = min(low, value)
                high = max(high, value)
            }
            samples++
            if (high - low < 8) flat++
        }
        return samples >= 9 && flat >= .40 * samples
    }

    fun paint(src: LayerRaster, guide: LayerRaster): LayerRaster {
        val w=src.width
        val h=src.height
        val valid=(0 until w*h).filter { src.channel(it,3)>150 }
        if (valid.isEmpty()) return guide
        fun colour(select: List<Int>, quantile: Double): DoubleArray {
            val area=select.ifEmpty { valid }.sortedBy { luminance(src,it) }
            val center=(area.lastIndex*quantile).roundToInt()
            val span=max(1,area.size/24)
            val band=area.subList(max(0,center-span),min(area.size,center+span+1))
            return DoubleArray(3) { k-> band.map { src.channel(it,k) }.average() }
        }
        val top=colour(valid.filter { it/w+.5<h*.48 },.40)
        val mid=colour(valid.filter { (it/w+.5)/h in .37.. .73 },.62)
        val low=colour(valid.filter { (it/w+.5)/h in .60.. .94 },.80)
        val rim=colour(valid.filter { it/w+.5<h*.60 },.13)
        val row=DoubleArray(h) { y->
            val values=valid.filter { it/w==y }.map { luminance(src,it) }.sorted()
            if(values.isEmpty()) 0.0 else values[(values.lastIndex*.68).roundToInt()]
        }
        val weights=DoubleArray(w*h) { p->
            val u=(p%w+.5)/w
            val v=(p/w+.5)/h
            if (src.channel(p,3)<166 || abs(u-.5)>=.26 || v !in .24.. .69) 0.0
            else max(0.0,row[p/w]-luminance(src,p)-6)*exp(-((u-.5)/.22).pow(2)-((v-.48)/.22).pow(2))
        }
        val total=weights.sum()
        val px=if(total>4) weights.indices.sumOf { (it%w+.5)*weights[it] }/total else .5*w
        val py=if(total>4) weights.indices.sumOf { (it/w+.5)*weights[it] }/total else .49*h
        val rx=(2*sqrt(weights.indices.sumOf { (it%w+.5-px).pow(2)*weights[it] }/max(1.0,total))).coerceIn(.10*w,.21*w)
        val ry=(2*sqrt(weights.indices.sumOf { (it/w+.5-py).pow(2)*weights[it] }/max(1.0,total))).coerceIn(.115*h,.23*h)
        val pupil=colour(valid.filter { ((it%w+.5-px)/rx).pow(2)+((it/w+.5-py)/ry).pow(2)<1 },.18)
        // Flat-painted irises keep their original colour boundaries and reflections.
        // The fitted contour, pupil and highlights are rendered at output size.
        val originalPaint = if (flatPigment(src)) HdFusion.render(HdFusion.SOFT, src, guide) else null
        val lights=spots(src)
        val out=guide.rgba.copyOf()
        val pixel=max(w.toDouble()/guide.width,h.toDouble()/guide.height)
        // Measure inward distance against the actually fitted SVG rim. The pupil and specular
        // sites stay at their observed source coordinates when the silhouette is inset for a rig.
        val grid=HdMask(guide.width,guide.height)
        val opaque=BooleanArray(grid.size) { guide.channel(it,3)>=96 }
        val nearest=grid.nearest(grid.edge(opaque))
        for (i in 0 until grid.size) {
            if (guide.channel(i,3)==0) continue
            val x=(i%guide.width+.5)*w/guide.width
            val y=(i/guide.width+.5)*h/guide.height
            val v=y/h
            val band=(grid.distance(i,nearest[i])*pixel/(min(w,h)*.055)).coerceIn(0.0,1.0)
            val depth=sqrt(((x-px)/rx).pow(2)+((y-py)/ry).pow(2))
            val core=if (total>4) ((1.0-depth)*min(rx,ry)/pixel+.5).coerceIn(0.0,1.0) else 0.0
            val gleam=lights.maxOfOrNull { spot ->
                val d=sqrt(((x-spot.x)/spot.rx).pow(2)+((y-spot.y)/spot.ry).pow(2))
                ((1.0-d)*min(spot.rx,spot.ry)/pixel+.5).coerceIn(0.0,1.0)
            } ?: 0.0
            val glow=exp(-3*((x/w-.50)/.35).pow(2)-3*((v-.755)/.20).pow(2))*.32
            for (k in 0..2) {
                fun mix(left: Double,right: Double,f: Double)=left+(right-left)*f.coerceIn(0.0,1.0)
                val wash=if(v<.50) mix(top[k]*.87,mid[k],(v-.18)/.32) else mix(mid[k],low[k],(v-.5)/.39)
                val pigment = originalPaint?.channel(i, k)?.toDouble() ?: mix(wash, min(255.0,low[k]+22),glow)
                var c=mix(rim[k]*(.79+.12*v),pigment,band)
                c=mix(c,mix(pupil[k]*.88,mid[k],.15*v),core)
                out[4*i+k]=mix(c,255.0,gleam).roundToInt().coerceIn(0,255).toByte()
            }
        }
        return LayerRaster(guide.width,guide.height,out)
    }

    fun fit(svg: String, src: LayerRaster, place: LayerCanvasRect, kit: DrawingKit?, model: RigPreviewModel, id: String): String? {
        val triangles=WorkspaceAtlasFootprints.trianglesForLayer(model,id)
        if (triangles.isEmpty()) return svg
        val area=Area()
        for (tri in triangles) {
            val shape=Path2D.Float()
            shape.moveTo(tri[0],tri[1]); shape.lineTo(tri[2],tri[3]); shape.lineTo(tri[4],tri[5]); shape.closePath()
            area.add(Area(shape))
        }
        val render=WorkspaceVectorDrawing.render(svg,kit,src.width*4,src.height*4)
        val grid=HdMask(render.width,render.height)
        val edge=grid.edge(BooleanArray(grid.size) { render.channel(it,3)>=32 })
        val points=edge.indices.filter { edge[it] }
        val cx=src.width*.5
        val cy=src.height*.5
        val scale=(100 downTo 65).firstOrNull { percent->
            points.all { q->
                val x=cx+((q%grid.w+.5)/4-cx)*percent/100
                val y=cy+((q/grid.w+.5)/4-cy)*percent/100
                area.contains(x-.12,y-.12,.24,.24)
            }
        } ?: return null
        if(scale==100) return svg
        val doc=WorkspaceVectorDrawing.parse(svg)
        val group=doc.documentElement.lastChild as org.w3c.dom.Element
        val x=place.left+place.width*.5
        val y=place.top+place.height*.5
        val existing=group.getAttribute("transform")
        group.setAttribute("transform","translate($x $y) scale("+scale/100.0+") translate("+(-x)+" "+(-y)+") "+existing)
        val nodes=doc.documentElement.getElementsByTagName("*")
        for(i in 0 until nodes.length) {
            val e=nodes.item(i) as org.w3c.dom.Element
            if(e.getAttribute("data-hd-anchor")=="source") e.setAttribute("transform",
                "translate($cx $cy) scale("+100.0/scale+") translate("+(-cx)+" "+(-cy)+") "+e.getAttribute("transform"))
        }
        return WorkspaceVectorDrawing.write(doc)
    }
}
