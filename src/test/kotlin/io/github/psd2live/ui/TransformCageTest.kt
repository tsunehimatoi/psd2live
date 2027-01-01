package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.core.BezierHandleDir
import io.github.psd2live.document.CanvasViewport
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TransformCageTest {
    private val viewport = CanvasViewport(scale = 2.0, offsetX = 400.0, offsetY = 400.0, canvasWidth = 800f, canvasHeight = 800f)

    private fun squareQuadWorld(): FloatArray = floatArrayOf(
        -50f, 50f,   // 0: top-left
        50f, 50f,    // 1: top-right
        -50f, -50f,  // 2: bottom-left
        50f, -50f,   // 3: bottom-right
        0f, 0f,      // 4: center
    )

    private fun fittedCage(divisions: Int = 1): Pair<TransformCage, FloatArray> {
        val world = squareQuadWorld()
        val cage = assertNotNull(
            TransformCage.fit(
                targetIds = setOf("m1"),
                worldsByTarget = mapOf("m1" to world),
                carriedByTarget = mapOf("m1" to setOf(0, 1, 2, 3, 4)),
                keys = emptyMap(),
                workspaceState = "s0",
                divisions = divisions,
            ),
        )
        return cage to world
    }

    @Test
    fun fitReconstructsEveryCarriedVertexExactly() {
        for (div in 1..4) {
            val (cage, world) = fittedCage(div)
            val uvMap = assertNotNull(cage.uvByTarget["m1"])
            for ((idx, uv) in uvMap) {
                val (ex, ey) = cage.evaluateWorld(uv.first, uv.second)
                assertTrue(abs(ex - world[idx * 2]) < 1e-3f, "div=$div idx=$idx x mismatch: $ex vs ${world[idx * 2]}")
                assertTrue(abs(ey - world[idx * 2 + 1]) < 1e-3f, "div=$div idx=$idx y mismatch: $ey vs ${world[idx * 2 + 1]}")
            }
        }
    }

    @Test
    fun hitPrioritySeparatesAnchorRotateTangentBezierAnchorEdgeTurnZoneAndBody() {
        val (cage1, _) = fittedCage(divisions = 1)
        val geom1 = cage1.screenGeometry(viewport)

        // 1. Pivot anchor wins inside body
        assertEquals(CageHandle.Anchor, cage1.hitTest(geom1.anchor, viewport, emptySet()))
        // 2. Top rotate grip
        assertEquals(CageHandle.Rotate, cage1.hitTest(geom1.rotateGrip, viewport, emptySet()))
        // 3. Corner Bezier anchor
        val tlScreen = assertNotNull(geom1.anchors[0 to 0])
        assertEquals(CageHandle.BezierAnchor(0, 0), cage1.hitTest(tlScreen, viewport, emptySet()))
        // 4. Tangent diamond is NOT hit when hidden, and IS hit when its anchor is revealed (WYSIWYG)
        val tlRightHandle = assertNotNull(geom1.handles[Triple(0, 0, BezierHandleDir.RIGHT)])
        assertIs<CageHandle.Edge>(cage1.hitTest(tlRightHandle, viewport, emptySet()), "Hidden tangent must not steal edge hit")
        assertEquals(
            CageHandle.BezierTangent(0, 0, BezierHandleDir.RIGHT),
            cage1.hitTest(tlRightHandle, viewport, setOf(0 to 0)),
            "Revealed tangent must win over outer edge",
        )
        assertTrue(cage1.isInTangentCorridor((tlScreen + tlRightHandle) * 0.5f, 0 to 0, viewport))
        // 5. Mid-edge hits Edge(TOP)
        assertEquals(CageHandle.Edge(CageEdge.TOP), cage1.hitTest(geom1.edgeMidpoint(CageEdge.TOP), viewport, emptySet()))
        // 6. Outside corner (15px diagonally outside TL) hits outer turn zone -> Rotate
        assertEquals(CageHandle.Rotate, cage1.hitTest(tlScreen + Offset(-12f, -12f), viewport, emptySet()))
        // 7. Interior away from pivot hits Body
        assertEquals(CageHandle.Body, cage1.hitTest(geom1.anchor + Offset(35f, 35f), viewport, emptySet()))
        // 8. Far outside hits None
        assertEquals(CageHandle.None, cage1.hitTest(tlScreen + Offset(-80f, -80f), viewport, emptySet()))

        // 2x2 grid: top-midpoint anchor (0, 1), center anchor (1, 1), and top edge segment away from anchors never collide!
        val (cage2, _) = fittedCage(divisions = 2)
        val geom2 = cage2.screenGeometry(viewport)
        val topMidAnchor = assertNotNull(geom2.anchors[0 to 1])
        assertEquals(CageHandle.BezierAnchor(0, 1), cage2.hitTest(topMidAnchor, viewport, emptySet()))
        val centerAnchor = assertNotNull(geom2.anchors[1 to 1])
        assertEquals(
            CageHandle.BezierAnchor(1, 1),
            cage2.hitTest(centerAnchor, viewport, emptySet()),
            "Even-grid center Bezier anchor must not be stolen by the default pivot anchor",
        )
        val quarterTop = (assertNotNull(geom2.anchors[0 to 0]) + topMidAnchor) * 0.5f
        assertEquals(CageHandle.Edge(CageEdge.TOP), cage2.hitTest(quarterTop, viewport, emptySet()))
    }

    @Test
    fun bodyTranslateAndRotateApplyExactRigidTransforms() {
        val (cage, world) = fittedCage(divisions = 1)
        val press = TransformCage.worldToScreen(0f, 0f, viewport)

        // Rigid translate (+40px right, -20px up on screen -> +20x, +10y in world at scale=2)
        val moveOut = cage.applyDrag(CageHandle.Body, press, press + Offset(40f, -20f), viewport, null, shift = false, alt = false, ctrl = false)
        assertFalse(moveOut.cage.warped)
        val movedWorld = cage.deformWorldPoints(cage, "m1", world, moveOut, viewport)
        for (i in 0 until 5) {
            assertTrue(abs(movedWorld[i * 2] - (world[i * 2] + 20f)) < 1e-3f)
            assertTrue(abs(movedWorld[i * 2 + 1] - (world[i * 2 + 1] + 10f)) < 1e-3f)
        }

        // Rigid rotate 90° clockwise on screen around (0, 0): top-left (-50, 50) -> top-right (50, 50)
        val gripPress = TransformCage.worldToScreen(0f, 80f, viewport)
        val gripDrag = TransformCage.worldToScreen(80f, 0f, viewport)
        val rotOut = cage.applyDrag(CageHandle.Rotate, gripPress, gripDrag, viewport, null, shift = true, alt = false, ctrl = false)
        assertFalse(rotOut.cage.warped)
        assertTrue(abs(rotOut.cage.frameAngleDeg - 90f) < 1e-2f)
        val rotWorld = cage.deformWorldPoints(cage, "m1", world, rotOut, viewport)
        assertTrue(abs(rotWorld[0] - 50f) < 1e-2f && abs(rotWorld[1] - 50f) < 1e-2f, "TL (-50,50) rotated 90° CW should land at (50,50)")
    }

    @Test
    fun edgeDragSupportsSingleEdgeTranslateSymmetricProportionalAndShear() {
        val (cage, world) = fittedCage(divisions = 1)
        val topMid = cage.screenGeometry(viewport).edgeMidpoint(CageEdge.TOP)

        // Plain drag TOP edge up 100px (+50 world Y -> height 100 -> 150, bottom stays at -50)
        val stretchOut = cage.applyDrag(CageHandle.Edge(CageEdge.TOP), topMid, topMid + Offset(0f, -100f), viewport, null, shift = false, alt = false, ctrl = false)
        assertFalse(stretchOut.cage.warped)
        val stretched = cage.deformWorldPoints(cage, "m1", world, stretchOut, viewport)
        assertTrue(abs(stretched[1] - 100f) < 1e-2f, "Top Y should move from 50 to 100")
        assertTrue(abs(stretched[5] - (-50f)) < 1e-2f, "Bottom Y must stay pinned at -50")
        assertTrue(abs(stretched[0] - (-50f)) < 1e-2f, "X must stay unchanged on single-edge translate")

        // Shift + TOP edge drag -> proportional uniform scale (1.5x both axes)
        val uniformOut = cage.applyDrag(CageHandle.Edge(CageEdge.TOP), topMid, topMid + Offset(0f, -100f), viewport, null, shift = true, alt = false, ctrl = false)
        val uniform = cage.deformWorldPoints(cage, "m1", world, uniformOut, viewport)
        assertTrue(abs((uniform[2] - uniform[0]) - 150f) < 1e-2f, "Shift+Edge should scale width uniformly to 150")

        // Ctrl + TOP edge drag horizontally -> shear (top shifts +40px = +20 world X, bottom pinned)
        val shearOut = cage.applyDrag(CageHandle.Edge(CageEdge.TOP), topMid, topMid + Offset(40f, 0f), viewport, null, shift = false, alt = false, ctrl = true)
        assertTrue(shearOut.cage.warped)
        val sheared = cage.deformWorldPoints(cage, "m1", world, shearOut, viewport)
        assertTrue(abs(sheared[0] - (-30f)) < 1e-2f, "Top-left X should shear from -50 to -30")
        assertTrue(abs(sheared[4] - (-50f)) < 1e-2f, "Bottom-left X must stay pinned at -50")
    }

    @Test
    fun bezierAnchorAndTangentDeformSmoothlyWhileShiftCornerScalesUniformly() {
        val (cage, world) = fittedCage(divisions = 1)
        val tl = assertNotNull(cage.screenGeometry(viewport).anchors[0 to 0])

        // Plain drag TL corner moves ONLY TL anchor freely -> warped=true, opposite corner BR stays pinned!
        val warpOut = cage.applyDrag(CageHandle.BezierAnchor(0, 0), tl, tl + Offset(-40f, -40f), viewport, null, shift = false, alt = false, ctrl = false)
        assertTrue(warpOut.cage.warped)
        val warped = cage.deformWorldPoints(cage, "m1", world, warpOut, viewport)
        assertTrue(abs(warped[0] - (-70f)) < 1e-2f && abs(warped[1] - 70f) < 1e-2f)
        assertTrue(abs(warped[6] - 50f) < 1e-2f && abs(warped[7] - (-50f)) < 1e-2f, "Opposite BR corner must stay pinned")

        // Shift + TL corner drag -> proportional uniform scale (not free-corner warp)
        val scaleOut = cage.applyDrag(CageHandle.BezierAnchor(0, 0), tl, tl + Offset(-100f, -100f), viewport, null, shift = true, alt = false, ctrl = false)
        assertFalse(scaleOut.cage.warped)
        val scaled = cage.deformWorldPoints(cage, "m1", world, scaleOut, viewport)
        assertTrue(abs(scaled[0] - (-100f)) < 1e-2f && abs(scaled[1] - 100f) < 1e-2f)

        // Bezier tangent drag bends the top edge without moving the corner anchors
        val hKey = Triple(0, 0, BezierHandleDir.RIGHT)
        val hPos = assertNotNull(cage.screenGeometry(viewport).handles[hKey])
        val bendOut = cage.applyDrag(CageHandle.BezierTangent(0, 0, BezierHandleDir.RIGHT), hPos, hPos + Offset(0f, -60f), viewport, null, shift = false, alt = false, ctrl = false)
        assertTrue(bendOut.cage.warped)
        val bent = cage.deformWorldPoints(cage, "m1", world, bendOut, viewport)
        assertTrue(bent[9] > world[9], "Pulling top tangent handle upward must lift center vertex smoothly")
        assertTrue(abs(bent[0] - world[0]) < 1e-3f && abs(bent[1] - world[1]) < 1e-3f, "Corner anchor must stay pinned during tangent bend")
    }
}
