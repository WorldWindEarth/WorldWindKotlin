package earth.worldwind

import earth.worldwind.frame.Frame
import earth.worldwind.geom.*
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.globe.projection.MercatorProjection
import earth.worldwind.layer.AbstractLayer
import earth.worldwind.layer.graticule.latlon.LatLonGraticuleLayer
import earth.worldwind.layer.shadow.ShadowLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.util.kgl.GL_DEPTH_BITS
import earth.worldwind.util.kgl.Kgl
import io.mockk.every
import io.mockk.mockk
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ViewCenterTest {
    private val gl = mockk<Kgl>(relaxed = true) { every { getParameteri(GL_DEPTH_BITS) } returns 24 }
    private val engine = StereoEngine(gl).apply {
        setupDrawContext()
        setupViewport(WIDTH, HEIGHT, 1f)
    }
    private val center = Position(30.0.degrees, 20.0.degrees, 0.0)
    private val left = Offset(OffsetMode.FRACTION, 0.25, OffsetMode.FRACTION, 0.6)

    /** Applies the asymmetric projection of one stereo eye on top of the view center, as a VR host does. */
    private class StereoEngine(gl: Kgl) : WorldWind(gl, RenderResourceCache()) {
        var eyeShift = 0.0 // meters to the right of the camera
        var convergence = 1.0
        var isOwnProjection = false // builds a symmetric projection and ignores the view center

        override fun computeViewingTransform(projection: Matrix4, modelview: Matrix4) {
            super.computeViewingTransform(projection, modelview)
            if (isOwnProjection) {
                projection.setToPerspectiveProjection(viewport.width, viewport.height, camera.fieldOfView, 1.0, 1e6)
                return
            }
            projection.offsetProjectionCenter(eyeShift * projection.m[0] / convergence, 0.0)
            modelview.copy(Matrix4().setToTranslation(-eyeShift, 0.0, 0.0).multiplyByMatrix(modelview))
        }
    }

    private fun lookAt(tilt: Double = 50.0) =
        LookAt(center, AltitudeMode.ABSOLUTE, 5000.0, 40.0.degrees, tilt.degrees, 0.0.degrees)

    private fun render() = Frame().also { engine.renderFrame(it) }

    private fun screenPoint(position: Position = center) = Vec2().also {
        assertTrue(engine.geographicToScreenPoint(position.latitude, position.longitude, position.altitude, it))
    }

    @Test
    fun theDefaultCenterKeepsTheSymmetricProjection() {
        engine.cameraFromLookAt(lookAt())

        val projection = render().projection

        val near = projection.m[11] / (projection.m[10] - 1)
        val far = projection.m[11] / (projection.m[10] + 1)
        val expected = Matrix4().setToPerspectiveProjection(WIDTH, HEIGHT, engine.camera.fieldOfView, near, far)
        assertEquals(0.0, projection.m[2])
        assertEquals(0.0, projection.m[6])
        assertEquals(expected.m[0], projection.m[0], 1e-12)
        assertEquals(expected.m[5], projection.m[5], 1e-12)
    }

    @Test
    fun theLookAtPositionIsDrawnAtTheViewCenter() {
        engine.cameraFromLookAt(lookAt())

        engine.viewCenter = left

        val point = screenPoint()
        assertEquals(0.25 * WIDTH, point.x, 0.01)
        assertEquals(0.4 * HEIGHT, point.y, 0.01) // screen points go down from the top
    }

    @Test
    fun pixelUnitsAreCountedFromTheViewportEdges() {
        engine.cameraFromLookAt(lookAt())

        engine.viewCenter = Offset(OffsetMode.INSET_PIXELS, 300.0, OffsetMode.PIXELS, 200.0)

        val point = screenPoint()
        assertEquals(WIDTH - 300.0, point.x, 0.01)
        assertEquals(HEIGHT - 200.0, point.y, 0.01)
    }

    @Test
    fun aCenterOutsideTheViewportIsMovedToItsEdge() {
        engine.cameraFromLookAt(lookAt())

        engine.viewCenter = Offset(OffsetMode.PIXELS, 5000.0, OffsetMode.FRACTION, 0.5)

        assertEquals(WIDTH.toDouble(), screenPoint().x, 0.01)
    }

    @Test
    fun theCameraDoesNotDriftWhenItIsReadBackAsLookAt() {
        engine.viewCenter = left
        engine.cameraFromLookAt(lookAt())
        val altitude = engine.camera.position.altitude

        repeat(20) {
            render()
            engine.cameraFromLookAt(engine.cameraAsLookAt(LookAt()))
        }

        val result = engine.cameraAsLookAt(LookAt())
        assertEquals(altitude, engine.camera.position.altitude, 1.0)
        assertEquals(center.latitude.inDegrees, result.position.latitude.inDegrees, 1e-4)
        assertEquals(center.longitude.inDegrees, result.position.longitude.inDegrees, 1e-4)
        assertEquals(5000.0, result.range, 1.0)
        assertEquals(40.0, result.heading.inDegrees, 0.01)
        assertEquals(50.0, result.tilt.inDegrees, 0.01)
    }

    @Test
    fun theLookAtIsReadBackOn2DMap() {
        engine.globe.projection = MercatorProjection()
        engine.viewCenter = left
        engine.cameraFromLookAt(lookAt(tilt = 0.0))
        render()

        val result = engine.cameraAsLookAt(LookAt())

        assertEquals(center.latitude.inDegrees, result.position.latitude.inDegrees, 1e-4)
        assertEquals(center.longitude.inDegrees, result.position.longitude.inDegrees, 1e-4)
        assertEquals(5000.0, result.range, 1.0)
    }

    @Test
    fun aPickedPositionIsDrawnWhereItWasPicked() {
        engine.viewCenter = left
        engine.cameraFromLookAt(lookAt())
        render()
        val picked = Position()

        assertTrue(engine.pickTerrainPosition(700.0, 500.0, picked))

        val point = screenPoint(picked)
        assertEquals(700.0, point.x, 0.1)
        assertEquals(500.0, point.y, 0.1)
    }

    @Test
    fun theNearPlaneStaysAboveTheGroundInTheWidestCorner() {
        engine.viewCenter = Offset.bottomLeft()
        engine.camera.set(center.latitude, center.longitude, 100.0, AltitudeMode.ABSOLUTE, 0.0.degrees, 0.0.degrees, 0.0.degrees)

        val m = render().projection.m

        val near = m[11] / (m[10] - 1)
        val slope = 2 * tan(engine.camera.fieldOfView.inRadians / 2)
        assertTrue(near * sqrt(1 + 2 * slope * slope) < 100.0)
    }

    @Test
    fun bothStereoEyesSeeTheConvergencePointAtTheViewCenter() {
        engine.viewCenter = left
        engine.cameraFromLookAt(lookAt())
        engine.convergence = 5000.0

        for (shift in listOf(-100.0, 100.0)) {
            engine.eyeShift = shift
            assertEquals(0.25 * WIDTH, screenPoint().x, 0.01)
        }
    }

    @Test
    fun theLookAtStaysOnTheForwardAxisWhenASubclassIgnoresTheViewCenter() {
        engine.isOwnProjection = true
        engine.viewCenter = left
        assertLookAtIsReadBack()
    }

    @Test
    fun theLookAtStaysOnTheForwardAxisOfAStereoCameraConvergingElsewhere() {
        engine.eyeShift = 50.0
        engine.convergence = 500.0
        assertLookAtIsReadBack()
    }

    private fun assertLookAtIsReadBack() {
        engine.cameraFromLookAt(lookAt())
        render()

        val result = engine.cameraAsLookAt(LookAt())

        assertEquals(center.latitude.inDegrees, result.position.latitude.inDegrees, 1e-4)
        assertEquals(center.longitude.inDegrees, result.position.longitude.inDegrees, 1e-4)
        assertEquals(5000.0, result.range, 1.0)
    }

    @Test
    fun theGraticuleIsRebuiltForAMovedCenterButNotForEachStereoEye() {
        var rebuilds = 0
        engine.layers.addLayer(object : LatLonGraticuleLayer() {
            override fun clear(rc: RenderContext) {
                rebuilds++
                super.clear(rc)
            }
        })
        engine.convergence = 5000.0
        engine.cameraFromLookAt(lookAt())
        repeat(3) { render() }
        rebuilds = 0

        for (shift in listOf(-500.0, 500.0, -500.0, 500.0)) {
            engine.eyeShift = shift
            render()
        }
        assertEquals(0, rebuilds)

        engine.viewCenter = left
        render()
        assertEquals(1, rebuilds)
    }

    @Test
    fun theGraticuleLabelsStayInTheViewport() {
        val graticule = LatLonGraticuleLayer()
        var label = Location()
        engine.layers.addLayer(object : AbstractLayer("Probe") {
            override fun doRender(rc: RenderContext) { label = graticule.computeLabelOffset(rc) }
        })
        engine.cameraFromLookAt(LookAt(center, AltitudeMode.ABSOLUTE, 5000.0, 0.0.degrees, 0.0.degrees, 0.0.degrees))

        for (x in listOf(0.1, 0.25, 0.5, 0.75, 0.9)) for (y in listOf(0.1, 0.25, 0.5, 0.9)) {
            engine.viewCenter = Offset(OffsetMode.FRACTION, x, OffsetMode.FRACTION, y)
            render()
            val point = screenPoint(Position(label.latitude, label.longitude, 0.0))
            assertTrue(point.x > 0.02 * WIDTH && point.x < WIDTH && point.y > 0.0 && point.y < 0.98 * HEIGHT, "$x $y: $point")
        }
    }

    @Test
    fun theShadowCascadesCoverTheWholeViewport() = assertCascadesCoverViewport()

    @Test
    fun theShadowCascadesCoverTheWholeViewportWithAShiftedCenter() {
        engine.viewCenter = Offset(OffsetMode.FRACTION, 0.1, OffsetMode.FRACTION, 0.9)
        assertCascadesCoverViewport()
    }

    @Test
    fun theShadowCascadesCoverTheWholeViewportOfAStereoEye() {
        engine.eyeShift = 2000.0
        engine.convergence = 5000.0
        assertCascadesCoverViewport()
    }

    private fun assertCascadesCoverViewport() {
        var checked = 0
        engine.layers.addLayer(ShadowLayer())
        engine.layers.addLayer(object : AbstractLayer("Probe") {
            override fun doRender(rc: RenderContext) {
                val state = rc.shadowState ?: return
                val m = rc.projection.m
                val viewToWorld = Matrix4().invertOrthonormalMatrix(rc.modelview)
                var sliceNear = 0.0
                for (cascade in state.cascades) {
                    val sliceFar = cascade.farViewDepth.toDouble()
                    // The first slice starts at the fitted near distance, which is not published: check its far end only.
                    val depths = if (sliceNear > 0.0) listOf(sliceNear, sliceFar) else listOf(sliceFar)
                    for (depth in depths) for (x in listOf(-1.0, 1.0)) for (y in listOf(-1.0, 1.0)) {
                        val corner = Vec3(depth * (x + m[2]) / m[0], depth * (y + m[6]) / m[5], -depth)
                            .multiplyByMatrix(viewToWorld)
                            .multiplyByMatrix(cascade.lightView)
                            .multiplyByMatrix(cascade.lightProjection)
                        // The footprint is snapped to its texel grid, so it may miss the corner by a texel.
                        assertTrue(abs(corner.x) < 1.01 && abs(corner.y) < 1.01, "depth $depth, corner $x $y: $corner")
                        checked++
                    }
                    sliceNear = sliceFar
                }
            }
        })
        engine.cameraFromLookAt(lookAt())

        repeat(2) { render() }

        assertTrue(checked > 0)
    }

    private companion object {
        const val WIDTH = 1000
        const val HEIGHT = 800
    }
}
