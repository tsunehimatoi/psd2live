/** Multi-dimensional keyform grid representation and legacy form data containers. */
package io.github.psd2live.rig.model

class KeyformAxis(
	val parameterId: ParameterId,
	val keys: FloatArray,
)

class KeyformCell<TForm>(
	val coordinate: IntArray,
	val form: TForm,
)

class KeyformGrid<TForm>(
	val axes: List<KeyformAxis>,
	val cells: List<KeyformCell<TForm>>,
) {
	fun strides(): IntArray {
		val strides = IntArray(axes.size)
		var stride = 1
		for (axisIndex in axes.indices) {
			strides[axisIndex] = stride
			stride *= axes[axisIndex].keys.size
		}
		return strides
	}

	fun linearIndexOf(coordinate: IntArray): Int {
		val strides = strides()
		var linearIndex = 0
		val axisCount = minOf(coordinate.size, strides.size)
		for (axisIndex in 0 until axisCount) {
			linearIndex += coordinate[axisIndex] * strides[axisIndex]
		}
		return linearIndex
	}

	val cellsByLinearIndex: Map<Int, KeyformCell<TForm>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
		val byIndex = HashMap<Int, KeyformCell<TForm>>(cells.size)
		for (cell in cells) {
			val index = linearIndexOf(cell.coordinate)
			val previous = byIndex.put(index, cell)
			if (previous != null) {
				throw IllegalArgumentException("keyform grid has two cells at linear index $index")
			}
		}
		byIndex
	}
}

class MeshForm(
	val positionDeltas: FloatArray,
	val drawOrder: Float = DEFAULT_DRAW_ORDER.toFloat(),
	val opacity: Float = 1f,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
)

class PartForm(
	val drawOrder: Float,
	val opacity: Float = 1f,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
)

class WarpForm(
	val controlPoints: FloatArray,
	val opacity: Float = 1f,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
)

class RotationForm(
	val originX: Float,
	val originY: Float,
	val angle: Float,
	val scale: Float,
	val flipX: Boolean,
	val flipY: Boolean,
	val opacity: Float = 1f,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
)
