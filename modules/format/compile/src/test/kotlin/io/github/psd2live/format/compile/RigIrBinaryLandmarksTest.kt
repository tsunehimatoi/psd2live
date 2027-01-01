/** Verifies binary and split-object round-tripping for meta-rig landmarks and head alignment coordinate inverses. */
package io.github.psd2live.format.compile

import io.github.psd2live.format.model.*
import java.io.DataInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RigIrBinaryLandmarksTest {
	@Test
	fun metaRigLandmarksRoundTripThroughBinaryV11AndSplitObjects() {
		val rad = 12.5f * PI.toFloat() / 180f
		val alignment = HeadAlignmentLandmark(
			originX = 512f,
			originY = 380f,
			cosAngle = cos(rad),
			sinAngle = sin(rad),
			initialAngleZ = 12.5f,
		)
		val landmarks = MetaRigLandmarks(
			faceCenterX = 512f,
			faceCenterY = 400f,
			headBounds = LandmarkRect(320f, 180f, 704f, 620f),
			headAlignment = alignment,
			torsoBounds = LandmarkRect(360f, 600f, 664f, 1180f),
			legsBounds = LandmarkRect(400f, 1160f, 624f, 1800f),
			standingY = 1800f,
			eyes = listOf(
				EyeLandmark(
					side = "LEFT",
					whiteBounds = LandmarkRect(390f, 360f, 470f, 410f),
					lashBounds = LandmarkRect(385f, 352f, 475f, 395f),
					irisBounds = LandmarkRect(412f, 365f, 448f, 405f),
					centroidX = 430f,
					centroidY = 385f,
					centerline = Floats.of(floatArrayOf(390f, 380f, 430f, 372f, 470f, 382f)),
				),
				EyeLandmark(
					side = "RIGHT",
					whiteBounds = LandmarkRect(554f, 360f, 634f, 410f),
					lashBounds = null,
					irisBounds = LandmarkRect(576f, 365f, 612f, 405f),
					centroidX = 594f,
					centroidY = 385f,
					centerline = null,
				),
			),
			mouth = MouthLandmark(
				apertureBounds = LandmarkRect(472f, 495f, 552f, 535f),
				upperLipY = 498f,
				lowerLipY = 532f,
			),
			meshes = listOf(
				MeshLandmark(
					mesh = "eye_l_iris",
					layer = "layer-eye-l-iris",
					semanticTag = "IRIDES",
					side = "LEFT",
					role = null,
					group = "HEAD",
					restBounds = LandmarkRect(412f, 365f, 448f, 405f),
					centroidX = 430f,
					centroidY = 385f,
				),
				MeshLandmark(
					mesh = "eye_l_hi",
					layer = "layer-eye-l-hi",
					semanticTag = "IRIDES",
					side = "LEFT",
					role = "HIGHLIGHT",
					group = "HEAD",
					restBounds = LandmarkRect(418f, 370f, 428f, 380f),
					centroidX = 423f,
					centroidY = 375f,
				),
			),
		)

		val rig = RigIR(
			canvas = Canvas(1024f, 2048f),
			parameters = listOf(Parameter("ParamAngleX", "Angle X", -30f, 0f, 30f)),
			authoring = Authoring(landmarks = landmarks),
		)

		val encoded = RigIrBinary.encode(rig)
		val header = DataInputStream(encoded.inputStream())
		header.readInt()
		assertEquals(RigIrBinary.META_RIG_LANDMARKS, header.readInt())

		val decoded = RigIrBinary.decode(encoded)
		assertEquals(rig, decoded)
		assertEquals(landmarks, decoded.landmarks)
		assertEquals(rig, RigIrObjects.join(RigIrObjects.split(rig)))
	}

	@Test
	fun rigsWithoutLandmarksKeepLegacyEncodingVersionUnchanged() {
		val plain = RigIR(Canvas(512f, 512f), emptyList())
		assertNull(plain.landmarks)
		assertEquals(6, RigIrBinary.encodingVersion(plain))

		val encoded = RigIrBinary.encode(plain)
		val header = DataInputStream(encoded.inputStream())
		header.readInt()
		assertEquals(6, header.readInt())
		assertEquals(plain, RigIrBinary.decode(encoded))

		val frameHeader = DataInputStream(RigIrObjects.split(plain).frame.inputStream())
		frameHeader.readInt()
		assertEquals(6, frameHeader.readInt())
	}

	@Test
	fun headAlignmentToAlignedAndToCanvasAreExactInverses() {
		val rad = -18.25f * PI.toFloat() / 180f
		val alignment = HeadAlignmentLandmark(
			originX = 480f,
			originY = 360f,
			cosAngle = cos(rad),
			sinAngle = sin(rad),
			initialAngleZ = -18.25f,
		)
		val (ax, ay) = alignment.toAligned(615.5f, 290.25f)
		val (cx, cy) = alignment.toCanvas(ax, ay)
		assertTrue(abs(cx - 615.5f) < 1e-4f, "Expected 615.5f, got $cx")
		assertTrue(abs(cy - 290.25f) < 1e-4f, "Expected 290.25f, got $cy")
	}
}
