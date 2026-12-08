package earth.worldwind.render.batch.quad

import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.DrawableScreenTexture
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Offset
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.batch.BatchSlotStore
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Checks that a batched placemark draws its label individually while its icon stays batched: every frame, also on
 * frames that reuse the placemark's state, in front of its batched icon, also when billboarding lifts the icon in a
 * tilted view, and at once when the label is changed in place.
 */
class QuadBatchIndividualLabelTest {
    private val image = ImageSource.fromUrlString("https://example.invalid/icon.png")

    /** Counts full evaluations: the level-of-detail selection a reused state skips. */
    private class Evaluations : Placemark.LevelOfDetailSelector {
        var count = 0

        override fun selectLevelOfDetail(rc: RenderContext, placemark: Placemark, cameraDistance: Double): Boolean {
            count++
            return true
        }
    }

    private fun window() = RenderContext().also {
        val globe = Globe()
        it.isOitAvailable = true
        it.globe = globe
        it.globeState = globe.state
        it.camera = Camera()
        it.viewport.set(0, 0, 1000, 1000)
        it.terrain = BasicTerrain(emptyList(), Sector(), null)
        it.renderResourceCache = RenderResourceCache()
    }

    /** Points [rc] straight down at [latitude], [longitude] from 1000 km: about 3.7 degrees of ground either way. */
    private fun lookDown(rc: RenderContext, latitude: Double, longitude: Double) {
        rc.globe.geographicToCartesian(fromDegrees(latitude), fromDegrees(longitude), 1.0e6, rc.cameraPoint)
        rc.globe.geographicToCartesianTransform(fromDegrees(latitude), fromDegrees(longitude), 1.0e6, rc.modelview)
        rc.modelview.invertOrthonormal()
        rc.projection.setToPerspectiveProjection(1000, 1000, 45.0.degrees, 1.0e4, 2.0e6)
        rc.modelviewProjection.setToMultiply(rc.projection, rc.modelview)
        rc.frustum.setToModelviewProjection(rc.projection, rc.modelview, rc.viewport)
    }

    /** Renders one frame of [layer] and returns its drawables. */
    private fun frame(rc: RenderContext, layer: RenderableLayer): List<Drawable> {
        val queue = DrawableQueue()
        rc.drawableQueue = queue
        rc.uploadQueue = UploadQueue()
        rc.currentLayer = layer
        layer.render(rc)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) }
    }

    private fun placemark(text: String?, evaluations: Evaluations = Evaluations()) =
        Placemark(Position.fromDegrees(50.45, 30.52, 0.0)).apply {
            attributes = PlacemarkAttributes.createWithImage(image)
            label = text
            levelOfDetailSelector = evaluations
        }

    private fun layerOf(vararg placemarks: Placemark) = RenderableLayer().apply {
        isPlacemarkBatching = true
        placemarks.forEach { addRenderable(it) }
    }

    private fun slot(placemark: Placemark) = assertNotNull(BatchSlotStore.first(placemark.batchSlots) as QuadBatch.Slot?)

    @Test
    fun theLabelIsDrawnIndividuallyEveryFrameWithItsIconBatched() {
        val rc = window()
        lookDown(rc, 50.45, 30.52)
        val evaluations = Evaluations()
        val placemark = placemark("label", evaluations)
        val layer = layerOf(placemark)
        frame(rc, layer)
        evaluations.count = 0

        val frames = 2 * QuadBatch.LOD_REFRESH_PERIOD
        repeat(frames) {
            val drawables = frame(rc, layer)
            assertEquals(1, drawables.count { it is DrawableScreenTexture }, "the label alone, individually, every frame")
            assertTrue(slot(placemark).isVisible, "the icon from the batch")
            assertTrue(slot(placemark).isLabelDrawn)
        }
        assertTrue(evaluations.count < frames, "the state is reused: ${evaluations.count} evaluations in $frames frames")
    }

    @Test
    fun aPlacemarkWithoutALabelToShowDrawsNoneAndIsNotMarked() {
        val rc = window()
        lookDown(rc, 50.45, 30.52)
        val unlabelled = placemark(null)
        val hidden = placemark("hidden").apply { attributes.isDrawLabel = false }
        val layer = layerOf(unlabelled, hidden)
        repeat(QuadBatch.LOD_REFRESH_PERIOD) {
            assertEquals(0, frame(rc, layer).count { it is DrawableScreenTexture })
            assertFalse(slot(unlabelled).isLabelDrawn)
            assertFalse(slot(hidden).isLabelDrawn, "picked from the batch")
        }
    }

    @Test
    fun aLabelChangedInPlaceShowsInTheNextFrame() {
        val rc = window()
        lookDown(rc, 50.45, 30.52)
        val evaluations = Evaluations()
        val placemark = placemark(null, evaluations)
        val layer = layerOf(placemark)
        repeat(2 * QuadBatch.LOD_REFRESH_PERIOD) { frame(rc, layer) }
        // Wait for the periodic full evaluation: the frames after it reuse its state.
        do {
            val before = evaluations.count
            frame(rc, layer)
        } while (evaluations.count == before)
        placemark.label = "added"
        val before = evaluations.count
        assertEquals(1, frame(rc, layer).count { it is DrawableScreenTexture }, "drawn at once")
        assertEquals(before, evaluations.count, "on a frame that reused the state")
        placemark.label = null
        assertEquals(0, frame(rc, layer).count { it is DrawableScreenTexture }, "and gone at once")
        assertFalse(slot(placemark).isLabelDrawn)
    }

    /** The window depth of [placemark]'s label, drawn individually by a [frame] of [layer]. */
    private fun labelDepth(rc: RenderContext, layer: RenderableLayer, placemark: Placemark): Double {
        val drawables = frame(rc, layer).filterIsInstance<DrawableScreenTexture>()
        val texture = rc.getText(placemark.label, placemark.attributes.labelAttributes, false)
        return drawables.single { it.texture === texture }.unitSquareTransform.m[11]
    }

    @Test
    fun aLabelDrawnIndividuallyStaysInFrontOfItsBatchedIcon() {
        val rc = window()
        lookDown(rc, 50.45, 30.52)
        // Two icons at one position: the batch pulls the later one nearer, by its stacking rank.
        val first = placemark("first")
        val second = placemark("second")
        val batched = layerOf(first, second)
        repeat(2) { frame(rc, batched) }
        assertEquals(1, slot(second).stackRank)
        val alone = placemark("second")
        val individual = RenderableLayer().apply { addRenderable(alone) }
        val unbiased = labelDepth(rc, individual, alone)
        // Nearer than the icon's depth (rank 1: two steps), with a margin for the shader's single precision.
        val step = 1.0 / (1 shl 24)
        assertTrue(unbiased - labelDepth(rc, batched, second) > 6 * step, "in front of its icon")
    }

    /**
     * A window looking north at the ground [range] meters away under [tilt] degrees, with the clip planes the engine
     * gives that camera (see WorldWind.computeViewingTransform): the near plane as far as the terrain allows, so a
     * depth step at that range spans about a centimeter. Returns the window and the ground point looked at.
     */
    private fun tiltedWindow(range: Double, tilt: Double): Pair<RenderContext, Position> {
        val rc = window()
        rc.viewport.set(0, 0, 1080, 2400)
        val altitude = range * cos(Math.toRadians(tilt))
        rc.camera = Camera().apply {
            position.set(fromDegrees(47.0), fromDegrees(11.0), altitude)
            altitudeMode = AltitudeMode.ABSOLUTE
            this.tilt = tilt.degrees
        }
        val camera = rc.camera
        rc.globe.geographicToCartesian(camera.position.latitude, camera.position.longitude, altitude, rc.cameraPoint)
        val far = rc.globe.horizonDistance(altitude) + rc.globe.horizonDistance(160e3)
        val maxDepth = (1 shl 24) - 1
        val tanHalfFov = tan(0.5 * camera.fieldOfView.inRadians)
        val near = minOf(far / (maxDepth / (1 - 10.0 / far) - maxDepth + 1),
            altitude / (2 * sqrt(2 * tanHalfFov * tanHalfFov + 1))).coerceAtLeast(1.0)
        rc.projection.setToPerspectiveProjection(1080, 2400, camera.fieldOfView, near, far)
        rc.modelview.copy(Matrix4().also {
            rc.globe.geographicToCartesianTransform(camera.position.latitude, camera.position.longitude, altitude, it)
            it.multiplyByRotation(1.0, 0.0, 0.0, camera.tilt)
            it.invertOrthonormal()
        })
        rc.modelviewProjection.setToMultiply(rc.projection, rc.modelview)
        rc.frustum.setToModelviewProjection(rc.projection, rc.modelview, rc.viewport)
        rc.horizonDistance = rc.globe.horizonDistance(altitude)
        val ahead = range * sin(Math.toRadians(tilt))
        return rc to Position.fromDegrees(47.0 + ahead / 111_200.0, 11.0, 0.0)
    }

    /**
     * The window depth of [slot]'s icon, as QuadBatchProgram computes it from the record (in double precision): its
     * point lifted along the packed normal by the packed offset, scaled for eye distance, projected with the depth
     * offset and pulled nearer by its stacking rank.
     */
    private fun shaderIconDepth(rc: RenderContext, slot: QuadBatch.Slot): Double {
        val r = slot.record
        val point = slot.point
        val dist = point.distanceTo(rc.cameraPoint)
        val threshold = Float.fromBits(r[7]).toDouble()
        val minScale = (r[5] and 0xFFFF).toShort() / 32767.0 * 32.0
        val scale = if (threshold < 0) 1.0 else (threshold / dist).coerceIn(minScale, 1.0)
        val lift = (r[3] shr 16) * 0.25 * scale * rc.pixelSizeAtDistance(dist) * sin(rc.camera.tilt.inRadians)
        val px = point.x + r[1].toByte() / 127.0 * lift
        val py = point.y + (r[1] shr 8).toByte() / 127.0 * lift
        val pz = point.z + (r[1] shr 16).toByte() / 127.0 * lift
        val m = rc.modelview.m
        val p = rc.projection.m
        val ex = m[0] * px + m[1] * py + m[2] * pz + m[3]
        val ey = m[4] * px + m[5] * py + m[6] * pz + m[7]
        val ez = m[8] * px + m[9] * py + m[10] * pz + m[11]
        val w = p[12] * ex + p[13] * ey + p[14] * ez + p[15]
        val offset = if (dist < rc.horizonDistance) (1 - abs(rc.camera.tilt.inDegrees) / 90) * -0.03 else 0.0
        val z = ((p[8] * ex + p[9] * ey + p[10] * ez * (1 + offset) + p[11]) / w).coerceIn(-1.0, 1.0)
        return z * 0.5 + 0.5 - (r[5] shr 16) / (1 shl 24).toDouble()
    }

    @Test
    fun aBillboardedLabelStaysInFrontOfItsLiftedIconInTiltedViews() {
        val step = 1.0 / (1 shl 24)
        val views = listOf(30e3 to 70.0, 30e3 to 45.0, 9e3 to 60.0, 150e3 to 45.0, 30e3 to 0.0)
        for ((range, tilt) in views) for (offset in listOf(Offset.center(), Offset.bottomCenter())) for (scaling in listOf(false, true)) {
            val (rc, ground) = tiltedWindow(range, tilt)
            val placemark = Placemark(Position(ground.latitude, ground.longitude, 2500.0)).apply {
                altitudeMode = AltitudeMode.ABSOLUTE
                isBillboardingEnabled = true
                isEyeDistanceScaling = scaling
                eyeDistanceScalingThreshold = 20_000.0
                attributes = PlacemarkAttributes.createWithImage(image).apply {
                    imageOffset = offset
                    minimumImageScale = 0.5
                }
                label = "B27"
            }
            val layer = layerOf(placemark)
            frame(rc, layer)
            val labelDepth = labelDepth(rc, layer, placemark)
            val iconDepth = shaderIconDepth(rc, slot(placemark))
            val view = "range $range, tilt $tilt, offset ${offset.y}, scaling $scaling"
            // The label's 8 steps in front, less the shader's single precision (under one step).
            assertTrue(iconDepth - labelDepth > 6 * step, "$view: ${(iconDepth - labelDepth) / step} steps in front")
        }
    }
}
