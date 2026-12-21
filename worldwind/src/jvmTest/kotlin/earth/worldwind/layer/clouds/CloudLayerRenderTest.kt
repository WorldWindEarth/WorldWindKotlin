package earth.worldwind.layer.clouds

import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.CloudStencil
import earth.worldwind.draw.DrawableGroup
import earth.worldwind.draw.DrawableLines
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.DrawableScreenTexture
import earth.worldwind.draw.OVER_CLOUDS_BIT
import earth.worldwind.draw.applyCloudStencil
import earth.worldwind.draw.DrawableTerrain
import earth.worldwind.frame.Frame
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Angle.Companion.radians
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Position
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.atmosphere.AtmosphereLayer
import earth.worldwind.layer.atmosphere.scattering.ComputingWindow
import earth.worldwind.layer.atmosphere.scattering.DrawableScatteringPrecompute
import earth.worldwind.layer.atmosphere.scattering.ScatteringTables
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.shape.Label
import earth.worldwind.shape.Placemark
import earth.worldwind.util.kgl.*
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

/** Renders the cloud layer through the engine with a stub GL that builds every program and framebuffer. */
class CloudLayerRenderTest {
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createShader(any()) } returns KglShader(1)
        every { createProgram() } returns KglProgram(1)
        every { createBuffer() } returns KglBuffer(1)
        every { createFramebuffer() } returns KglFramebuffer(1)
        every { createTexture() } returns KglTexture(1)
        every { getShaderParameteri(any(), any()) } returns GL_TRUE
        every { getProgramParameteri(any(), any()) } returns GL_TRUE
        every { checkFramebufferStatus(any()) } returns GL_FRAMEBUFFER_COMPLETE
        every { supportsTexture3D } returns true
    }
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupViewport(800, 600, 2f)
        camera.position.set(30.0.degrees, (-85.0).degrees, 3e5)
    }
    private val layer = CloudLayer()
    private val dc = DrawContext(gl)

    init {
        engine.layers.addLayer(layer)
    }

    private fun render(): List<Drawable> {
        val frame = Frame().also { engine.renderFrame(it) }
        return (0 until frame.drawableQueue.count).mapNotNull { frame.drawableQueue.getDrawable(it) }
    }

    private fun tables() = engine.renderResourceCache[ScatteringTables.KEY] as ScatteringTables

    private fun noise() = engine.renderResourceCache[CloudNoise.KEY] as CloudNoise

    private fun computeTables() {
        render()
        while (tables().state == ScatteringTables.State.PENDING) tables().precompute(dc)
        // The tables take some hundred thousand calls, which the stub would keep for every test.
        clearMocks(gl, answers = false)
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    /** Draws the clouds' shadows, as the end of the surface group does, then marches and composites them, as after the shapes. */
    private fun drawClouds() {
        val drawables = render()
        drawables.filterIsInstance<DrawableClouds>().single().draw(dc)
        drawables.filterIsInstance<DrawableCloudsComposite>().single().draw(dc)
    }

    @Test
    fun untilTheAtmosphereTablesAreReadyOnlyTheirComputationIsQueued() {
        val drawables = render()

        assertTrue(drawables.any { it is DrawableScatteringPrecompute })
        assertTrue(drawables.none { it is DrawableClouds })
    }

    @Test
    fun theNoiseIsDrawnOverFramesBeforeTheFirstClouds() {
        computeTables()
        val drawn = mutableListOf<Int>()
        every { gl.drawArrays(GL_TRIANGLE_STRIP, 0, capture(drawn)) } returns Unit

        var frames = 0
        do {
            drawClouds()
            frames++
        } while (!noise().isReady)

        assertEquals(CloudNoise.SIZE / CloudNoise.LAYERS_PER_FRAME, frames)
        assertEquals(CloudNoise.SIZE, drawn.size)
        verify(exactly = 1) { gl.generateMipmap(GL_TEXTURE_3D) }
    }

    @Test
    fun readyCloudsAreMarchedIntoASmallerTargetAndDrawnOverTheFrameWithoutWritingDepth() {
        computeTables()
        render()
        while (!noise().isReady) noise().generate(dc)
        dc.viewport.set(0, 0, 800, 600)
        val masks = mutableListOf<Boolean>()
        val drawn = mutableListOf<Int>()
        val viewports = mutableListOf<Pair<Int, Int>>()
        every { gl.depthMask(capture(masks)) } returns Unit
        every { gl.drawArrays(GL_TRIANGLE_STRIP, 0, capture(drawn)) } returns Unit
        every { gl.viewport(0, 0, any(), any()) } answers { viewports += thirdArg<Int>() to arg<Int>(3) }

        drawClouds()

        assertEquals(listOf(4, 4), drawn)
        assertEquals(listOf(267 to 200, 800 to 600, 267 to 200, 800 to 600), viewports)
        assertEquals(listOf(false, true), masks)
    }

    private fun drawCloudsOverTerrain(): List<Pair<Int, Int>> {
        computeTables()
        render()
        while (!noise().isReady) noise().generate(dc)
        dc.viewport.set(0, 0, 800, 600)
        dc.drawableTerrain = mockk<DrawableQueue>(relaxed = true) {
            every { count } returns 1
            every { getDrawable(0) } returns mockk<DrawableTerrain>(relaxed = true) {
                every { useVertexPointAttrib(any(), any()) } returns true
            }
        }
        val viewports = mutableListOf<Pair<Int, Int>>()
        every { gl.viewport(0, 0, any(), any()) } answers { viewports += thirdArg<Int>() to arg<Int>(3) }
        drawClouds()
        return viewports
    }

    @Test
    fun shadowsAreFoundInTheSmallerTargetBeforeTheCloudsAreMarched() {
        assertEquals(List(3) { listOf(267 to 200, 800 to 600) }.flatten(), drawCloudsOverTerrain())
        assertEquals(KglFramebuffer.NONE, dc.currentFramebuffer)
    }

    @Test
    fun cloudsThatCastNoShadowsCostNoPassForThem() {
        layer.isCastingShadows = false

        assertEquals(List(2) { listOf(267 to 200, 800 to 600) }.flatten(), drawCloudsOverTerrain())
    }

    @Test
    fun theStateTheMarchChangesIsRestored() {
        computeTables()
        render()
        while (!noise().isReady) noise().generate(dc)
        dc.viewport.set(0, 0, 800, 600)

        drawClouds()

        verifyOrder {
            gl.disable(GL_BLEND)
            gl.depthFunc(GL_ALWAYS)
            gl.enable(GL_BLEND)
            gl.depthFunc(GL_LEQUAL)
        }
        assertEquals(KglFramebuffer.NONE, dc.currentFramebuffer)
    }

    @Test
    fun aTargetIsKeptWhileTheViewportKeepsItsSize() {
        val target = CloudTarget.obtain(dc, 267, 200)

        assertSame(target, CloudTarget.obtain(dc, 267, 200))
        assertNotSame(target, CloudTarget.obtain(dc, 300, 200))
    }

    @Test
    fun everyWindowHasItsOwnTargetAndALostContextDropsIt() {
        val target = CloudTarget.obtain(dc, 267, 200)

        assertNotSame(target, CloudTarget.obtain(DrawContext(gl), 267, 200))
        dc.contextLost()
        assertNull(dc.cloudTarget)
    }

    @Test
    fun aShellWithoutThicknessDrawsNoClouds() {
        computeTables()
        layer.topAltitude = layer.bottomAltitude

        assertTrue(render().none { it is DrawableClouds })
    }

    @Test
    fun aClearSkyDrawsNoClouds() {
        computeTables()
        layer.coverage = 0f
        assertTrue(render().none { it is DrawableClouds })

        layer.coverage = 0.5f
        layer.density = 0f
        assertTrue(render().none { it is DrawableClouds })
    }

    /** The sine of the height at the camera of the light on the clouds, for a light [height] degrees high there. */
    private fun lightOnClouds(height: Double): Double {
        val camera = engine.camera.position
        val up = engine.globe.geographicToCartesianNormal(camera.latitude, camera.longitude, Vec3())
        val north = engine.globe.geographicToCartesianNormal(camera.latitude.plusDegrees(90.0), camera.longitude, Vec3())
        val light = Vec3(north).multiply(cos(height / 180 * PI)).add(Vec3(up).multiply(sin(height / 180 * PI)))
        engine.lightDirectionProvider = { it.lightDirection.copy(light) }
        val onClouds = render().filterIsInstance<DrawableClouds>().single().view.lightDirection
        assertEquals(1.0, onClouds.magnitude, 1e-9)
        return onClouds.dot(up)
    }

    @Test
    fun withoutATimeOfDayTheLightReachesAllCloudsInSight() {
        computeTables()

        engine.camera.position.altitude = 1e3
        assertEquals(sin(PI / 4), lightOnClouds(45.0), 1e-9)
        assertTrue(lightOnClouds(-30.0) > 0.3)

        engine.camera.position.altitude = 1.2e7
        assertTrue(lightOnClouds(45.0) > 0.99)
    }

    @Test
    fun theSunOfATimeOfDayIsNotMoved() {
        computeTables()
        engine.time = Instant.parse("2026-06-21T06:00:00Z")
        val frame = Frame().also { engine.renderFrame(it) }
        val clouds = (0 until frame.drawableQueue.count).firstNotNullOf { frame.drawableQueue.getDrawable(it) as? DrawableClouds }

        assertEquals(frame.lightDirection, clouds.view.lightDirection)
    }

    private fun clouds() = render().filterIsInstance<DrawableClouds>().single()

    @Test
    fun cloudsTakeTheHazeOfTheAtmosphereDrawnWithThem() {
        computeTables()
        assertTrue(clouds().isHazy, "no atmosphere layer")

        val atmosphere = AtmosphereLayer()
        engine.layers.addLayer(0, atmosphere)
        assertFalse(clouds().isHazy, "analytic atmosphere")

        atmosphere.isPrecomputedScattering = true
        assertTrue(clouds().isHazy, "precomputed atmosphere")
    }

    @Test
    fun onlyOverTheGroundOfTheAnalyticAtmosphereCloudsGrowBrighterWithAltitude() {
        computeTables()
        val atmosphere = AtmosphereLayer()
        engine.layers.addLayer(0, atmosphere)

        engine.camera.position.altitude = 1e4
        assertEquals(layer.exposure, clouds().view.exposure)
        engine.camera.position.altitude = 2e5
        val between = clouds().view.exposure
        engine.camera.position.altitude = 5e5
        assertTrue(layer.exposure < between && between < clouds().view.exposure)

        atmosphere.isPrecomputedScattering = true
        assertEquals(layer.exposure, clouds().view.exposure)
    }

    @Test
    fun twoLayersThatNeedTheTablesQueueTheirComputationOnceAFrame() {
        engine.layers.addLayer(CloudLayer())

        assertEquals(1, render().count { it is DrawableScatteringPrecompute })
    }

    @Test
    fun aDeviceThatCannotMakeTheNoiseIsNotAskedForFramesForever() {
        computeTables()
        every { gl.supportsTexture3D } returns false
        drawClouds()

        assertTrue(noise().isFailed)
        assertTrue(render().none { it is DrawableClouds })
    }

    @Test
    fun aDeviceThatCannotComputeTheTablesDrawsNoClouds() {
        every { gl.supportsTexture3D } returns false
        render()
        tables().precompute(dc)

        assertEquals(ScatteringTables.State.UNSUPPORTED, tables().state)
        assertTrue(render().none { it is DrawableClouds || it is DrawableScatteringPrecompute })
    }

    @Test
    fun aSecondWindowLeavesTheNoiseToTheFirst() {
        val noise = CloudNoise()
        var first = 0
        every { gl.drawArrays(any(), any(), any()) } answers { first++ }
        noise.generate(dc)
        assertEquals(CloudNoise.LAYERS_PER_FRAME, first)
        var drawn = 0
        every { gl.drawArrays(any(), any(), any()) } answers { drawn++ }

        noise.generate(DrawContext(gl))

        assertEquals(0, drawn)
    }

    @Test
    fun aWindowThatStopsDrawingHandsTheNoiseOver() {
        val noise = CloudNoise()
        noise.generate(dc)
        val other = DrawContext(gl)
        var drawn = 0
        every { gl.drawArrays(any(), any(), any()) } answers { drawn++ }

        repeat(ComputingWindow.MAX_IDLE_DRAWS - 1) { noise.generate(other) }
        assertEquals(0, drawn)
        repeat(CloudNoise.SIZE / CloudNoise.LAYERS_PER_FRAME - 1) { noise.generate(other) }

        assertEquals(CloudNoise.SIZE - CloudNoise.LAYERS_PER_FRAME, drawn)
        assertTrue(noise.isReady)
        verify(exactly = 2) { gl.createFramebuffer() }
    }

    @Test
    fun everyFrameQueuesTheTablesComputationWhileTheOneBeforeIsStillHeld() {
        repeat(3) { assertEquals(1, render().count { it is DrawableScatteringPrecompute }) }
    }

    @Test
    fun everyWindowOnACacheQueuesTheTablesComputation() {
        val other = WorldWind(gl, engine.renderResourceCache).apply {
            setupViewport(800, 600, 1f)
            camera.position.set(30.0.degrees, (-85.0).degrees, 3e5)
            layers.addLayer(CloudLayer())
        }
        render()

        val frame = Frame().also { other.renderFrame(it) }

        assertTrue((0 until frame.drawableQueue.count).any { frame.drawableQueue.getDrawable(it) is DrawableScatteringPrecompute })
    }

    @Test
    fun theComputationLeavesTheShadowMapsToBeBoundAgain() {
        render()
        dc.lastShadowTextureBindStamp = 5L

        tables().precompute(dc)

        assertEquals(-1L, dc.lastShadowTextureBindStamp)
    }

    @Test
    fun theShellRisesWithTheGlobesVerticalExaggeration() {
        computeTables()
        engine.globe.verticalExaggeration = 3.0

        val clouds = render().filterIsInstance<DrawableClouds>().single()

        assertEquals(4.5f, clouds.bottom)
        assertEquals(16.5f, clouds.top)
    }

    private val clock = TestTimeSource()

    private fun renderInWind(speed: Double, heading: Double = 90.0): Boolean {
        layer.clock = clock
        layer.windSpeed = speed
        layer.windHeading = heading.degrees
        return engine.renderFrame(Frame())
    }

    /** Where the clouds that were at the camera when nothing had moved are now. */
    private fun cloudsFromTheCamera(): Position {
        val rotation = render().filterIsInstance<DrawableClouds>().single().drift
        val camera = engine.camera.position
        val point = engine.globe.geographicToCartesianNormal(camera.latitude, camera.longitude, Vec3())
        point.multiplyByMatrix(Matrix4().transposeMatrix(rotation))
        return Position(asin(point.y).radians, atan2(point.x, point.z).radians, 0.0)
    }

    @Test
    fun theWindCarriesTheCloudsToItsHeadingAtItsSpeed() {
        computeTables()
        val camera = engine.camera.position
        for ((heading, north, east) in listOf(Triple(0.0, 1.0, 0.0), Triple(90.0, 0.0, 1.0), Triple(225.0, -sqrt(0.5), -sqrt(0.5)))) {
            val before = cloudsFromTheCamera()
            renderInWind(20.0, heading)
            clock += 100.seconds
            renderInWind(0.0)
            val after = cloudsFromTheCamera()

            val radius = engine.globe.equatorialRadius
            assertEquals(2000.0 * north, (after.latitude.inRadians - before.latitude.inRadians) * radius, 5.0)
            val movedEast = (after.longitude.inRadians - before.longitude.inRadians) * radius * cos(camera.latitude.inRadians)
            assertEquals(2000.0 * east, movedEast, 5.0)
        }
    }

    @Test
    fun windSetAfterATimeWithoutFramesDoesNotThrowTheCloudsForward() {
        computeTables()
        renderInWind(0.0)
        clock += 1000.seconds
        renderInWind(20.0)

        assertEquals(Matrix4(), render().filterIsInstance<DrawableClouds>().single().drift)
    }

    @Test
    fun windThatIsNoNumberIsNoWind() {
        computeTables()
        renderInWind(Double.NaN)
        while (!noise().isReady) noise().generate(dc)
        clock += 10.seconds

        assertFalse(renderInWind(Double.NaN))
        assertEquals(Matrix4(), render().filterIsInstance<DrawableClouds>().single().drift)
    }

    @Test
    fun everyWindowHasTheWindsHeadingAtItsOwnCamera() {
        computeTables()
        val other = WorldWind(gl, engine.renderResourceCache).apply {
            setupViewport(800, 600, 2f)
            camera.position.set(0.0.degrees, 5.0.degrees, 3e5)
            layers.addLayer(layer)
        }
        val before = cloudsFromTheCamera()
        renderInWind(20.0)
        repeat(10) {
            clock += 10.seconds
            other.renderFrame(Frame())
            engine.renderFrame(Frame())
        }

        val radius = engine.globe.equatorialRadius
        val after = cloudsFromTheCamera()
        assertEquals(0.0, (after.latitude.inRadians - before.latitude.inRadians) * radius, 5.0)
        val east = (after.longitude.inRadians - before.longitude.inRadians) * radius * cos(engine.camera.position.latitude.inRadians)
        assertEquals(2000.0, east, 5.0)
    }

    @Test
    fun onlyWindNearTheCameraKeepsTheGlobeDrawing() {
        computeTables()
        render()
        while (!noise().isReady) noise().generate(dc)
        engine.camera.position.altitude = 2000.0

        // The imagery and the terrain of this globe ask for no frames.
        assertFalse(renderInWind(0.0))
        assertTrue(renderInWind(20.0))
        engine.camera.position.altitude = 1.2e7
        assertFalse(renderInWind(20.0))
    }

    private fun readyClouds(): List<Drawable> {
        computeTables()
        render()
        while (!noise().isReady) noise().generate(dc)
        dc.viewport.set(0, 0, 800, 600)
        return render()
    }

    @Test
    fun theCompositeDrawsAfterTheShapesAtADistanceAndTheirTranslucencyAndBeforeTheShapesOnTop() {
        val queue = DrawableQueue()
        val far = mockk<Drawable>(relaxed = true)
        val near = mockk<Drawable>(relaxed = true)
        val translucency = mockk<Drawable>(relaxed = true)
        val onTop = mockk<Drawable>(relaxed = true)
        val composite = readyClouds().filterIsInstance<DrawableCloudsComposite>().single()
        // The clouds' layer may be drawn before the layers whose shapes it covers.
        queue.offerDrawableAfterTranslucency(composite)
        queue.offerDrawable(onTop, DrawableGroup.SHAPE, -0.0)
        queue.offerDrawable(near, DrawableGroup.SHAPE, -1e-6) // a millimeter away
        queue.offerDrawableAfterShapes(translucency)
        queue.offerDrawable(far, DrawableGroup.SHAPE, -1e12)

        queue.sortDrawables()

        assertEquals(listOf(far, near, translucency, composite, onTop), List(5) { queue.pollDrawable() })
    }

    @Test
    fun theSurfaceGroupClearsTheOverCloudsBitAndTheCompositeLeavesTheMarkedPixels() {
        val drawables = readyClouds()
        val clouds = drawables.filterIsInstance<DrawableClouds>().single()
        val composite = drawables.filterIsInstance<DrawableCloudsComposite>().single()

        clouds.draw(dc)

        assertTrue(dc.isCloudStencilActive)
        verifyOrder {
            gl.stencilMask(0xFF)
            gl.clear(GL_STENCIL_BUFFER_BIT)
        }
        clearMocks(gl, answers = false)
        dc.applyCloudStencil(CloudStencil.MARK)

        composite.draw(dc)

        assertFalse(dc.isCloudStencilActive)
        verifyOrder {
            gl.stencilFunc(GL_EQUAL, 0, OVER_CLOUDS_BIT)
            gl.stencilMask(0x00)
            gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
            gl.disable(GL_STENCIL_TEST)
            gl.stencilFunc(GL_ALWAYS, 0, 0xFF)
            gl.stencilMask(0xFF)
        }
    }

    @Test
    fun cloudsAreMarchedOnlyAfterTheShapes() {
        val drawables = readyClouds()
        var strips = 0
        every { gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4) } answers { strips++ }

        drawables.filterIsInstance<DrawableClouds>().single().draw(dc)
        assertEquals(0, strips)
        verify(exactly = 0) { gl.depthFunc(GL_ALWAYS) }

        drawables.filterIsInstance<DrawableCloudsComposite>().single().draw(dc)
        assertEquals(2, strips) // the march and the composite
    }

    @Test
    fun twoLayersEachMarchIntoTheSharedTargetAndBlendItBeforeTheNextMarches() {
        engine.layers.addLayer(CloudLayer().apply { bottomAltitude = 20e3; topAltitude = 25e3 })
        val drawables = readyClouds()
        val clouds = drawables.filterIsInstance<DrawableClouds>()
        val composites = drawables.filterIsInstance<DrawableCloudsComposite>()
        assertEquals(2, clouds.size)
        clouds.forEach { it.draw(dc) }
        clearMocks(gl, answers = false)

        composites.forEach { it.draw(dc) }

        verifyOrder {
            gl.depthFunc(GL_ALWAYS) // the first layer's march
            gl.depthMask(false) // its composite
            gl.depthFunc(GL_ALWAYS) // the second layer's march
            gl.depthMask(false) // its composite
        }
    }

    @Test
    fun aMarchDrawsTheTerrainDepthAgainOnlyWhenAnotherLayerDrewOverTheShadowsDepth() {
        fun marchViewports(layers: Int): Int {
            val drawables = readyClouds()
            val viewports = mutableListOf<Pair<Int, Int>>()
            drawables.filterIsInstance<DrawableClouds>().forEach { it.draw(dc) }
            every { gl.viewport(0, 0, any(), any()) } answers { viewports += thirdArg<Int>() to arg<Int>(3) }
            drawables.filterIsInstance<DrawableCloudsComposite>().forEach { it.draw(dc) }
            assertEquals(layers, drawables.count { it is DrawableCloudsComposite })
            return viewports.count { it == 267 to 200 }
        }
        assertEquals(1, marchViewports(1)) // the march reuses the depth of the shadows

        engine.layers.addLayer(CloudLayer())
        assertEquals(4, marchViewports(2)) // each layer draws the depth again and marches
    }

    @Test
    fun aFrameDrawnAgainWithoutTheSurfacePartBlendsNoOldClouds() {
        val drawables = readyClouds()
        val clouds = drawables.filterIsInstance<DrawableClouds>().single()
        val composite = drawables.filterIsInstance<DrawableCloudsComposite>().single()
        clouds.draw(dc)
        composite.draw(dc)
        clearMocks(gl, answers = false)
        dc.viewport.set(0, 0, 0, 0)

        clouds.draw(dc)
        composite.draw(dc)

        verify(exactly = 0) { gl.drawArrays(any(), any(), any()) }
        verify(exactly = 0) { gl.enable(GL_STENCIL_TEST) }
    }

    @Test
    fun cloudsThatWereNotMarchedLeaveTheStencilAlone() {
        computeTables()
        val drawables = render() // the noise is not ready yet
        drawables.filterIsInstance<DrawableClouds>().single().draw(dc)
        drawables.filterIsInstance<DrawableCloudsComposite>().single().draw(dc)

        assertFalse(dc.isCloudStencilActive)
        verify(exactly = 0) { gl.enable(GL_STENCIL_TEST) }
        verify(exactly = 0) { gl.clear(GL_STENCIL_BUFFER_BIT) }
    }

    @Test
    fun placemarksAndLabelsStayOverTheCloudsUnlessToldNotTo() {
        val placemark = Placemark(Position.fromDegrees(30.0, -85.0, 0.0)).apply {
            label = "label"
            attributes.isDrawLeader = true
        }
        val label = Label(Position.fromDegrees(30.01, -85.0, 0.0), "text")
        engine.layers.addLayer(RenderableLayer().apply { addRenderable(placemark); addRenderable(label) })
        fun drawables() = render().filter { it is DrawableScreenTexture || it is DrawableLines }

        assertTrue(drawables().isNotEmpty())
        assertTrue(drawables().all { it.cloudStencil == CloudStencil.MARK })
        placemark.isAboveClouds = false
        label.isAboveClouds = false
        assertTrue(drawables().all { it.cloudStencil == CloudStencil.CLEAR })
    }
}
