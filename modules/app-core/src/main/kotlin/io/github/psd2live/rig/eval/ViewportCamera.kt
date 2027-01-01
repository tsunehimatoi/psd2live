/** Defines world content bounds and the pure 2D orthographic viewport camera with fit calculation. */
package io.github.psd2live.rig.eval


/**
 * The visible content extent in world space (the renderer's post-deform, Y-up pixel space). It frames
 * the model for an initial fit; width and height are clamped by the producer to at least 1 so a
 * degenerate model never divides by zero downstream.
 *
 * 内容の存在範囲（ワールド空間、ピクセル単位）。モデルの初期フレーミングに使う。
 *
 * @property Float minX   Left edge in world units.
 * @property Float minY   Bottom edge in world units.
 * @property Float width  Extent along X in world units.
 * @property Float height Extent along Y in world units.
 */
data class ContentBounds(val minX: Float, val minY: Float, val width: Float, val height: Float)

/**
 * A 2D viewport camera over the puppet's world space: an orthographic pan/zoom, no rotation. The model
 * renders 1:1 (one world unit = one model pixel = one screen pixel) at [zoom] == 1. Deformation never
 * reframes the view - the camera is set once (fit on open) and thereafter moved only by the user.
 *
 * Every edit helper is PURE - it returns a new camera and touches no GL - so the navigation maths
 * unit-tests without a context, the same discipline as the workspace splitter's pure ratio function.
 * The render backend consumes only [worldToNdc].
 *
 * Coordinate conventions: screen pixels measure +x right, +y DOWN from the top-left; world space is
 * +y UP (the deform shader flips Cubism's native +y-down before projection). The screen-to-world maths
 * below therefore carries the Y sign explicitly.
 *
 * 2D ビューポートカメラ（平行投影のパン／ズーム、回転なし）。zoom==1 で 1 ワールド単位＝1 画面ピクセル。
 * 編集ヘルパは全て純粋関数（新しいカメラを返し GL に触れない）なので、操作の数学を文脈なしでテストできる。
 *
 * @property Float centerX World X shown at the viewport center.
 * @property Float centerY World Y shown at the viewport center.
 * @property Float zoom    Screen pixels per world unit (1 == true 1:1).
 */
data class ViewportCamera(val centerX: Float, val centerY: Float, val zoom: Float) {
	companion object {
		/** Hard zoom floor / ceiling, so a stray wheel spin can't lose or explode the model. */
		const val MIN_ZOOM: Float = 0.02f
		const val MAX_ZOOM: Float = 64f

		/** Fraction of the viewport a fit leaves the content occupying, so it isn't edge-to-edge. */
		const val FIT_MARGIN: Float = 0.9f

		/**
		 * Frames [content] centerd in the viewport with a small margin - the default view on open and the
		 * target of the Fit command.
		 *
		 * @param ContentBounds content        The extent to frame.
		 * @param Int           viewportWidth  Viewport width in pixels.
		 * @param Int           viewportHeight Viewport height in pixels.
		 * @return ViewportCamera The fitted camera.
		 */
		fun fit(content: ContentBounds, viewportWidth: Int, viewportHeight: Int): ViewportCamera {
			val zoom =
				(FIT_MARGIN * minOf(viewportWidth.toFloat() / content.width, viewportHeight.toFloat() / content.height))
					.coerceIn(MIN_ZOOM, MAX_ZOOM)
			return ViewportCamera(content.minX + content.width / 2f, content.minY + content.height / 2f, zoom)
		}
	}
}