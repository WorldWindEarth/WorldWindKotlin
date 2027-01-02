package earth.worldwind

import earth.worldwind.draw.BasicDrawableTerrain
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.GpuUploadLimits
import earth.worldwind.draw.GlCapabilities
import earth.worldwind.frame.BasicFrameController
import earth.worldwind.frame.Frame
import earth.worldwind.frame.FrameController
import earth.worldwind.frame.FrameMetrics
import earth.worldwind.geom.*
import earth.worldwind.geom.Angle.Companion.POS90
import earth.worldwind.geom.Angle.Companion.ZERO
import earth.worldwind.geom.Angle.Companion.radians
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTessellator
import earth.worldwind.globe.terrain.Tessellator
import earth.worldwind.layer.LayerList
import earth.worldwind.layer.shadow.ShadowLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.program.DepthToColorProgram
import earth.worldwind.render.program.OitCompositeProgram
import earth.worldwind.render.program.SurfaceOverlayProgram
import earth.worldwind.util.Logger
import earth.worldwind.util.SunPosition
import earth.worldwind.util.SynchronizedList
import earth.worldwind.util.kgl.*
import kotlinx.datetime.TimeZone
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.math.*
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * Main WorldWind model, containing globe, terrain, renderable layers, camera, viewport and frame rendering logic.
 */
open class WorldWind @JvmOverloads constructor(
    /**
     * Platform-dependent OpenGL implementation
     */
    gl: Kgl,
    /**
     * Platform-dependent GPU resource cache manager.
     */
    val renderResourceCache: RenderResourceCache,
    /**
     * Planet or celestial object approximated by a reference ellipsoid and elevation models.
     */
    var globe: Globe = Globe(),
    /**
     * Terrain model tessellator.
     */
    var tessellator: Tessellator = BasicTessellator(),
    /**
     * Frame rendering and drawing logic implementation.
     */
    var frameController: FrameController = BasicFrameController(),
    /**
     * Helper class implementing [FrameMetrics] to measure performance.
     */
    var frameMetrics: FrameMetrics? = null
) {
    /**
     * List of renderable object layers to be displayed by this WorldWind.
     */
    var layers = LayerList()
    /**
     * Current user view point parameters: location, altitude, orientation and field of view.
     */
    var camera = Camera()
    /**
     * The [GoToAnimator] used by this WorldWindow to respond to its goTo method.
     */
    val goToAnimator = GoToAnimator(this)
    /**
     * Screen area occupied by this WorldWind.
     */
    val viewport = Viewport()
    /**
     * Screen point the camera looks at, relative to the bottom-left corner of the [viewport]. The viewport center by
     * default. Move it to center the globe in the part of the viewport that is not covered by user interface: the scene
     * still fills the whole viewport. Points outside the viewport are moved to its edge.
     *
     * Request a redraw after changing it.
     */
    var viewCenter = Offset.center()
    /**
     * Keep pixel scale when changing the height of viewport by adapting field of view
     */
    var isKeepScale = true
    /**
     * Draw translucent placemarks and shapes with weighted-blended order-independent transparency: in any order,
     * without a per-drawable distance sort. Colours where translucent surfaces overlap are a depth-weighted average
     * rather than an exact back-to-front blend. Used only where the GL context supports it
     * ([GlCapabilities.isOitSupported]: GLES 3 / WebGL 2 / GL 3.3 with a renderable half-float colour target); elsewhere,
     * and on pick frames, translucent drawables keep the sorted path. Off by default.
     *
     * Limitations while the pass is drawn:
     * - Translucent content that does not go through the pass keeps its distance sort, and the pass composites after
     *   all of it: Gaussian splats, and shapes that write depth although translucent. A translucent icon, label or
     *   shape behind such content then shows over it. Translucent glTF and COLLADA entities and translucent OSM
     *   buildings go through the pass; 3D Tiles meshes and point clouds are drawn opaque.
     * - The scene is drawn into a single-sample offscreen framebuffer and copied to the window: a multisampled window
     *   (JVM GLCapabilities, a custom Android EGL config) loses its antialiasing, and the window's depth buffer holds
     *   only its cleared value after the frame, for anything that reads it.
     * - The offscreen targets take about 22 bytes a pixel, and the copy costs a full-screen pass each frame, which
     *   tile-based mobile GPUs feel in bandwidth.
     */
    var isOitEnabled = false
    /**
     * Receives, on the GL thread, each new [GlCapabilities] of the context: when [setupDrawContext] reads them, and
     * when a feature then fails on the context. The window delivers each value to [applyCapabilities] on its render
     * thread, and asks for a redraw. Until a value arrives the render phase assumes [GlCapabilities.NONE].
     */
    var capabilitiesListener: ((GlCapabilities) -> Unit)? = null
    /** The capabilities last handed to [capabilitiesListener]; GL thread only. */
    private var publishedCapabilities = GlCapabilities.NONE
    /**
     * Scale of logical pixel size to hardware display pixel size. Used to adopt general level of details to screen density.
     */
    var densityFactor = 1f
        set(value) {
            require(value > 0) {
                Logger.logMessage(
                    Logger.ERROR, "WorldWind", "setDensityFactor", "invalidDensityFactor"
                )
            }
            field = value
        }
    /**
     * Atmosphere altitude above ellipsoid. Used to control when objects are clipped by the far plain behind the globe.
     */
    var atmosphereAltitude = 160000.0
    /**
     * Scene time, mirrored into [RenderContext.time] each frame. When set, the world light
     * direction ([RenderContext.lightDirection]) follows the real sun at this moment, driving
     * lambert shading, shadows, the atmosphere day/night terminator and star field positions.
     */
    var time: Instant? = null
    /**
     * Per-frame light callback invoked when [time] is null. Should write a world-space unit
     * vector pointing toward the light into [RenderContext.lightDirection] — e.g. a fixed
     * camera-relative sun angle for shadows without a day/night terminator. When both [time]
     * and this provider are null, the light defaults to the surface normal at the camera's
     * foot point (scene lit from the zenith).
     */
    var lightDirectionProvider: ((RenderContext) -> Unit)? = null
    /**
     * Fog-based far-field tile detail degradation settings, snapshotted into the render context
     * each frame. Per-engine, so multiple WorldWindows can differ.
     */
    val fogSse = FogSse()
    /**
     * Artificial restriction of far distance. Applied only if automatically calculated distance is grater.
     */
    var farDistanceLimit = 0.0
    /**
     * Limits on the time each frame may spend on GPU uploads (textures, imagery tiles) ahead of
     * drawing. Set on the render thread; each frame carries the value to the GL thread.
     */
    var uploadLimits = GpuUploadLimits()
    /**
     * The most terrain tiles a frame composites static surface shapes for again because the shapes on them changed; the
     * others keep their last texture for a few frames. It spreads the work of a vector tile layer that changes on many
     * tiles at once, as in a zoom, and makes other static surface shapes that change over more tiles update tile by
     * tile. [Int.MAX_VALUE], the default, sets no limit. See [DrawContext.maxSurfaceShapeUpdates].
     */
    var maxSurfaceShapeUpdates
        get() = dc.maxSurfaceShapeUpdates
        set(value) { dc.maxSurfaceShapeUpdates = value }
    /**
     * Context related to frame rendering phase
     */
    protected val rc = RenderContext()
    /**
     * Context related to frame drawing phase
     */
    protected val dc = DrawContext(gl)
    /**
     * The number of bits in the depth buffer associated with this WorldWind.
     */
    protected var depthBits = 0
    private val scratchModelview = Matrix4()
    private val scratchProjection = Matrix4()
    private val scratchPoint = Vec3()
    private val scratchRay = Line()
    private val scratchCenter = Vec2()
    // Cached collision-relevant globe state. A change in any of these can leave the camera under terrain,
    // so we re-run [clampCameraToTerrain] on the frame the change is observed.
    private var lastGlobeState = globe.state
    private var lastElevationTimestamp = globe.elevationModel.timestamp
    private var lastVerticalExaggeration = globe.verticalExaggeration

    init {
        // Initialize default camera location based on user time zone
        val initLocation = Location.fromTimeZone(TimeZone.currentSystemDefault())
        // Fit globe to screen vertically with 10% margin.
        val initAltitude = distanceToViewGlobeExtents * 1.1
        camera.position.set(initLocation.latitude, initLocation.longitude, initAltitude)
    }

    /**
     * Reset internal WorldWind state to initial values.
     */
    open fun reset() {
        // Clear the viewport dimensions.
        viewport.setEmpty()

        // Reset screen density factor.
        densityFactor = 1f
    }

    /**
     * Specify the default WorldWind OpenGL state.
     */
    open fun setupDrawContext() {
        dc.gl.enable(GL_BLEND)
        dc.gl.enable(GL_CULL_FACE)
        dc.gl.enable(GL_DEPTH_TEST)
        dc.gl.enableVertexAttribArray(0)
        dc.gl.disable(GL_DITHER)
        dc.gl.blendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        dc.gl.depthFunc(GL_LEQUAL)

        // Clear any cached OpenGL resources and state, which are now invalid.
        dc.contextLost()
        rc.releaseShaderPrograms(dc)

        // Set the WorldWindow's depth bits.
        depthBits = dc.gl.getParameteri(GL_DEPTH_BITS)

        // Read what the context can do, once per context, and hand it to the render thread.
        dc.capabilities = GlCapabilities(
            isOitSupported = dc.gl.supportsSizedTextureFormats && dc.gl.supportsHalfFloatColorBuffer
        )
        publishCapabilities(force = true)
    }

    /**
     * Applies capabilities of the GL context to the render phase. Call it on the thread that calls [renderFrame], with
     * each value [capabilitiesListener] receives; frames rendered afterward use it.
     */
    open fun applyCapabilities(capabilities: GlCapabilities) {
        rc.capabilities = capabilities
    }

    /** Hands [DrawContext.capabilities] to [capabilitiesListener] when they changed, or always when [force]d. */
    private fun publishCapabilities(force: Boolean = false) {
        val capabilities = dc.capabilities
        if (!force && capabilities == publishedCapabilities) return
        publishedCapabilities = capabilities
        capabilitiesListener?.invoke(capabilities)
    }

    /**
     * Apply new viewport dimensions.
     */
    open fun setupViewport(width: Int, height: Int, density: Float) {
        // Keep pixel scale by adapting field of view on view port resize
        if (isKeepScale && viewport.height != 0) {
            try {
                camera.fieldOfView = (2.0 * atan(tan(camera.fieldOfView.inRadians / 2.0) * height / viewport.height)).radians
            } catch (_: IllegalArgumentException) {
                // Keep the original field of view in case new one does not fit requirements
            }
        }

        // Apply new viewport size for next frames
        viewport.set(0, 0, width, height)

        // Store current screen density factor
        densityFactor = density
    }

    /**
     * Get look at orientation and range based on current camera position and specified geographic position
     *
     * @param result Pre-allocated look at object
     * @param lookAtPosition Custom "look at" position. Terrain position on [viewCenter] will be used by default.
     * @return Look at orientation and range based on current camera position and specified geographic position
     */
    open fun cameraAsLookAt(result: LookAt, lookAtPosition: Position? = null): LookAt {
        if (lookAtPosition != null) {
            cameraToViewingTransform(scratchModelview)
            globe.geographicToCartesian(lookAtPosition.latitude, lookAtPosition.longitude, lookAtPosition.altitude, scratchPoint)
            result.position.copy(lookAtPosition)
        } else {
            // Follow the camera's forward axis instead of a screen point: whichever projection a subclass builds, the
            // look-at position must lie on this axis, or the camera set back from the look-at would move.
            cameraToViewingTransform(scratchModelview)
            scratchModelview.extractEyePoint(scratchRay.origin)
            scratchModelview.extractForwardVector(scratchRay.direction)
            val isOnTerrain = !viewport.isEmpty && frameController.lastTerrains.values.any {
                it.intersect(scratchRay, scratchPoint)
            }
            if (!isOnTerrain) {
                // Use point on horizon as a backup
                val cameraPosition = globe.getAbsolutePosition(camera.position, camera.altitudeMode)
                scratchRay.pointAt(globe.horizonDistance(cameraPosition.altitude), scratchPoint)
            }
            globe.cartesianToGeographic(scratchPoint.x, scratchPoint.y, scratchPoint.z, result.position)
        }
        globe.cartesianToLocalTransform(scratchPoint.x, scratchPoint.y, scratchPoint.z, scratchProjection)
        scratchModelview.multiplyByMatrix(scratchProjection)
        result.range = -scratchModelview.m[11]
        result.heading = scratchModelview.extractHeading(camera.roll) // disambiguate heading and roll
        result.tilt = scratchModelview.extractTilt()
        result.roll = camera.roll // roll passes straight through
        return result
    }

    /**
     * Set camera position and orientation, based on look at position, orientation and range
     *
     * @param lookAt Look at position, orientation and range
     */
    open fun cameraFromLookAt(lookAt: LookAt) {
        applyLookAtLimits(lookAt)
        lookAtToViewingTransform(lookAt, scratchModelview)
        scratchModelview.extractEyePoint(scratchPoint)
        globe.cartesianToGeographic(scratchPoint.x, scratchPoint.y, scratchPoint.z, camera.position)
        globe.cartesianToLocalTransform(scratchPoint.x, scratchPoint.y, scratchPoint.z, scratchProjection)
        scratchModelview.multiplyByMatrix(scratchProjection)
        camera.altitudeMode = AltitudeMode.ABSOLUTE // Calculated position is absolute
        camera.heading = scratchModelview.extractHeading(lookAt.roll) // disambiguate heading and roll
        camera.tilt = scratchModelview.extractTilt()
        camera.roll = lookAt.roll // roll passes straight through

        if (clampCameraToTerrain(COLLISION_THRESHOLD)) {
            // Re-derive tilt so the look-at anchor stays in view after the camera was lifted.
            globe.geographicToCartesian(
                camera.position.latitude, camera.position.longitude, camera.position.altitude, scratchPoint
            )
            globe.geographicToCartesian(
                lookAt.position.latitude, lookAt.position.longitude, lookAt.position.altitude, scratchRay.origin
            )
            globe.geographicToCartesianNormal(lookAt.position.latitude, lookAt.position.longitude, scratchRay.direction)
            scratchPoint.subtract(scratchRay.origin).normalize()
            val dot = scratchRay.direction.dot(scratchPoint)
            if (dot >= -1 && dot <= 1) camera.tilt = acos(dot).radians
        }
    }

    /**
     * Lift the camera above the terrain surface (plus [threshold]) if it sits below.
     * In 2D the surface is treated as elevation 0, so only the threshold itself acts as a floor.
     *
     * @return true if the camera position was modified, false otherwise.
     */
    private fun clampCameraToTerrain(threshold: Double = 0.0): Boolean {
        val position = globe.getAbsolutePosition(camera.position, camera.altitudeMode)
        val elevation = if (globe.is2D) threshold
        else globe.getElevation(position.latitude, position.longitude) + threshold
        if (elevation <= position.altitude) return false
        position.altitude = elevation
        camera.position.copy(position)
        camera.altitudeMode = AltitudeMode.ABSOLUTE
        return true
    }

    private fun clampCameraOnGlobeChange(state: Globe.State, elevationTimestamp: Long, verticalExaggeration: Double) {
        if (state == lastGlobeState
            && elevationTimestamp == lastElevationTimestamp
            && verticalExaggeration == lastVerticalExaggeration
        ) return
        clampCameraToTerrain()
        lastGlobeState = state
        lastElevationTimestamp = elevationTimestamp
        lastVerticalExaggeration = verticalExaggeration
    }

    /**
     * More efficient way to determine terrain position at screen point using terrain from last rendered frame.
     *
     * @param x the screen point's X coordinate
     * @param y the screen point's Y coordinate
     * @param result a pre-allocated [Position] in which to store the computed geographic position
     *
     * @return true if the screen point could be converted; false if the screen point is not on the terrain
     */
    open fun pickTerrainPosition(x: Double, y: Double, result: Position) =
        if (rayThroughScreenPoint(x, y, scratchRay) && frameController.lastTerrains.values.any {
            it.intersect(scratchRay, scratchPoint)
        }) {
            globe.cartesianToGeographic(scratchPoint.x, scratchPoint.y, scratchPoint.z, result)
            true
        } else false

    /**
     * Transforms a Cartesian coordinate point to viewport coordinates.
     * <br>
     * This stores the converted point in the result argument, and returns a boolean value indicating whether the
     * converted is successful. This returns false if the Cartesian point is clipped by either the WorldWindow's near
     * clipping plane or far clipping plane.
     *
     * @param point  the Cartesian point in meters
     * @param result a pre-allocated [Vec2] in which to return the screen point
     *
     * @return true if the transformation is successful, otherwise false
     */
    fun cartesianToScreenPoint(point: Vec3, result: Vec2) = cartesianToScreenPoint(point.x, point.y, point.z, result)

    /**
     * Transforms a Cartesian coordinate point to viewport coordinates.
     * <br>
     * This stores the converted point in the result argument, and returns a boolean value indicating whether the
     * converted is successful. This returns false if the Cartesian point is clipped by either the WorldWindow's near
     * clipping plane or far clipping plane.
     *
     * @param x      the Cartesian point's x component in meters
     * @param y      the Cartesian point's y component in meters
     * @param z      the Cartesian point's z component in meters
     * @param result a pre-allocated [Vec2] in which to return the screen point
     *
     * @return true if the transformation is successful, otherwise false
     */
    open fun cartesianToScreenPoint(x: Double, y: Double, z: Double, result: Vec2): Boolean {
        if (viewport.isEmpty) return false

        // Compute the WorldWindow's modelview-projection matrix.
        computeViewingTransform(scratchProjection, scratchModelview)
        scratchProjection.multiplyByMatrix(scratchModelview)

        // Transform the Cartesian point to OpenGL screen coordinates. Complete the transformation by converting to
        // viewport coordinates and discarding the screen Z component.
        if (scratchProjection.project(x, y, z, viewport, scratchPoint)) {
            result.x = scratchPoint.x
            result.y = viewport.height - scratchPoint.y
            return true
        }
        return false
    }

    /**
     * Transforms a geographic position to viewport coordinates.
     * <br>
     * This stores the converted point in the result argument, and returns a boolean value indicating whether the
     * converted is successful. This returns false if the Cartesian point is clipped by either of the WorldWindow's
     * near clipping plane or far clipping plane.
     *
     * @param position  the geographic position
     * @param result    a pre-allocated [Vec2] in which to return the screen point
     *
     * @return true if the transformation is successful, otherwise false
     */
    fun geographicToScreenPoint(position: Position, result: Vec2) =
        geographicToScreenPoint(position.latitude, position.longitude, position.altitude, result)

    /**
     * Transforms a geographic position to viewport coordinates.
     * <br>
     * This stores the converted point in the result argument, and returns a boolean value indicating whether the
     * converted is successful. This returns false if the Cartesian point is clipped by either of the WorldWindow's
     * near clipping plane or far clipping plane.
     *
     * @param latitude  the position's latitude
     * @param longitude the position's longitude
     * @param altitude  the position's altitude in meters
     * @param result    a pre-allocated [Vec2] in which to return the screen point
     *
     * @return true if the transformation is successful, otherwise false
     */
    open fun geographicToScreenPoint(
        latitude: Angle, longitude: Angle, altitude: Double, result: Vec2
    ): Boolean {
        // Convert the position from geographic coordinates to Cartesian coordinates.
        globe.geographicToCartesian(latitude, longitude, altitude, scratchPoint)

        // Convert the position from Cartesian coordinates to screen coordinates.
        return cartesianToScreenPoint(scratchPoint, result)
    }

    /**
     * Converts a screen point to the geographic coordinates on the globe ellipsoid, ignoring terrain altitude.
     *
     * @param x      the screen point's X coordinate
     * @param y      the screen point's Y coordinate
     * @param result Pre-allocated Position receives the geographic coordinates
     *
     * @return true if the screen point could be converted; false if the screen point is not on the globe
     */
    open fun screenPointToGroundPosition(x: Double, y: Double, result: Position) =
        if (rayThroughScreenPoint(x, y, scratchRay) && globe.intersect(scratchRay, scratchPoint)) {
            globe.cartesianToGeographic(scratchPoint.x, scratchPoint.y, scratchPoint.z, result)
            true
        } else false

    /**
     * Converts a screen point to geographic coordinates on a surface offset upward by [altitude]
     * meters from the reference ellipsoid (terrain ignored). Symmetric with [geographicToScreenPoint]
     * at the same altitude, so screen deltas and geographic deltas stay consistent under perspective
     * — used by SelectDragDetector to drag ABSOLUTE-altitude shapes without the cursor racing ahead.
     * [altitude] == 0 collapses to [screenPointToGroundPosition].
     *
     * @param x        the screen point's X coordinate
     * @param y        the screen point's Y coordinate
     * @param altitude meters above the reference ellipsoid for the surface to intersect
     * @param result   pre-allocated Position that receives the geographic coordinates
     *
     * @return true if the screen point could be converted; false if the ray misses the offset surface
     */
    open fun screenPointToPositionAtAltitude(x: Double, y: Double, altitude: Double, result: Position): Boolean {
        if (altitude == 0.0) return screenPointToGroundPosition(x, y, result)
        if (!rayThroughScreenPoint(x, y, scratchRay)) return false
        // Inflate the reference ellipsoid uniformly so the offset surface stays the locus of
        // points at constant altitude above WGS84.
        val a = globe.ellipsoid.semiMajorAxis + altitude
        val b = globe.ellipsoid.semiMinorAxis + altitude
        val invF = if (a > b) a / (a - b) else globe.ellipsoid.inverseFlattening
        if (!globe.projection.intersect(Ellipsoid(a, invF), scratchRay, scratchPoint)) return false
        globe.cartesianToGeographic(scratchPoint.x, scratchPoint.y, scratchPoint.z, result)
        return true
    }

    /**
     * Computes a Cartesian coordinate ray that passes through a screen point.
     *
     * @param x      the screen point's X coordinate
     * @param y      the screen point's Y coordinate
     * @param result a pre-allocated Line in which to return the computed ray
     *
     * @return the result set to the computed ray in Cartesian coordinates
     */
    open fun rayThroughScreenPoint(x: Double, y: Double, result: Line): Boolean {
        if (viewport.isEmpty) return false

        // Compute the inverse modelview-projection matrix corresponding to the WorldWindow's current Camera state.
        computeViewingTransform(scratchProjection, scratchModelview)
        scratchProjection.multiplyByMatrix(scratchModelview).invert()

        // Convert from viewport coordinates to OpenGL screen coordinates by inverting the Y axis.
        // Transform the screen point to Cartesian coordinates at the near and far clip planes, store the result in the
        // ray's origin and direction, respectively. Complete the ray direction by subtracting the near point from the
        // far point and normalizing.
        if (scratchProjection.unProject(x, viewport.height - y, viewport, result.origin, result.direction)) {
            result.direction.subtract(result.origin).normalize()
            return true
        }
        return false
    }

    /**
     * Returns the height of a pixel at a given distance from the eye point. This method assumes the model of a screen
     * composed of rectangular pixels, where pixel coordinates denote infinitely thin space between pixels. The units of
     * the returned size are in meters per pixel.
     * <br>
     * The result of this method is undefined if the distance is negative.
     *
     * @param distance the distance from the eye point in meters
     *
     * @return the pixel height in meters per pixel
     */
    open fun pixelSizeAtDistance(distance: Double): Double {
        val tanFovY2 = tan(camera.fieldOfView.inRadians * 0.5)
        val frustumHeight = 2 * distance * tanFovY2
        return frustumHeight / viewport.height
    }

    /**
     * Returns the minimum distance from the globe's surface necessary to make the globe's extents visible in this World
     * Window.
     */
    val distanceToViewGlobeExtents get(): Double {
        val sinFovY2 = sin(camera.fieldOfView.inRadians * 0.5)
        val radius = globe.equatorialRadius
        return radius / sinFovY2 - radius
    }

    open fun renderFrame(frame: Frame): Boolean {
        // Mark the beginning of a frame render.
        val pickMode = frame.isPickMode
        if (!pickMode) frameMetrics?.beginRendering(rc)

        // Snapshot collision-relevant globe state once; reused by the rc assignments below to avoid
        // re-allocating Globe.State and re-walking elevation coverages later in this frame.
        val globeState = globe.state
        val elevationTimestamp = globe.elevationModel.timestamp

        // Re-clamp the camera against terrain when any of these signals changes between frames:
        // projection swap (incl. 2D <-> 3D), ellipsoid/geoid swap, elevation tile load, VE change.
        clampCameraOnGlobeChange(globeState, elevationTimestamp, globe.verticalExaggeration)

        // Restrict camera tilt and roll in 2D
        if (globe.is2D) {
            camera.tilt = ZERO
            camera.roll = ZERO
        }

        // Set up the render context according to the WorldWindow's current state.
        rc.globe = globe
        rc.terrainTessellator = tessellator
        rc.layers = layers
        rc.camera = camera
        val cameraPosition = globe.getAbsolutePosition(camera.position, camera.altitudeMode)
        rc.horizonDistance = globe.horizonDistance(cameraPosition.altitude)
        globe.geographicToCartesian(
            cameraPosition.latitude, cameraPosition.longitude, cameraPosition.altitude, rc.cameraPoint
        )
        // Resolve the world-space light before any layer renders: time-of-day sun when [time]
        // is set, custom [lightDirectionProvider] otherwise, else the surface normal at the
        // camera's foot point (zenith light).
        globe.geographicToCartesianNormal(cameraPosition.latitude, cameraPosition.longitude, rc.lightDirection)
        val time = time
        if (time != null) {
            val lightLocation = SunPosition.getAsGeographicLocation(time)
            globe.geographicToCartesianNormal(lightLocation.latitude, lightLocation.longitude, rc.lightDirection)
            rc.time = time
        } else lightDirectionProvider?.invoke(rc)
        rc.renderResourceCache = renderResourceCache
        rc.densityFactor = densityFactor
        rc.atmosphereAltitude = atmosphereAltitude
        // Snapshot the fog-SSE state: density is camera-constant for the frame, so tiles pay
        // only exp() per LOD decision, and mid-frame knob changes can't tear the frame.
        rc.fogDensity = if (globe.is2D) 0.0 else fogSse.frameDensity(cameraPosition.altitude, camera.tilt)
        rc.fogScreenSpaceErrorFactor = fogSse.screenSpaceErrorFactor
        rc.fullFogDistance =
            if (rc.fogDensity > 0.0) FogSse.FULL_FOG_DENSITY_DISTANCE / rc.fogDensity else Double.MAX_VALUE
        rc.globeState = globeState
        rc.elevationModelTimestamp = elevationTimestamp
        rc.contextVersion = dc.contextVersion
        rc.supportsSharedElementArrayBuffer = dc.gl.supportsSharedElementArrayBuffer

        // Configure the frame's Cartesian modelview matrix and eye coordinate projection matrix.
        computeViewingTransform(frame.projection, frame.modelview)
        frame.viewport.copy(viewport)
//        frame.infiniteProjection.setToInfiniteProjection(viewport.width, viewport.height, camera.fieldOfView, 1.0)
//        frame.infiniteProjection.multiplyByMatrix(frame.modelview)
        rc.viewport.copy(frame.viewport)
        viewCenterOffset(rc.viewCenter)
        rc.projection.copy(frame.projection)
        rc.modelview.copy(frame.modelview)
        rc.modelviewProjection.setToMultiply(frame.projection, frame.modelview)
        if (pickMode) setPickFrustum(frame)
        else rc.frustum.setToModelviewProjection(frame.projection, frame.modelview, frame.viewport)

        // Compute viewing distance and pixel size (for 3D view it will be done after terrain tessellation)
        if (globe.is2D) {
            scratchRay.origin.copy(rc.cameraPoint)
            rc.modelview.extractForwardVector(scratchRay.direction)
            rc.viewingDistance = if (globe.intersect(scratchRay, scratchPoint)) {
                rc.lookAtPosition = globe.cartesianToGeographic(scratchPoint.x, scratchPoint.y, scratchPoint.z, Position())
                scratchPoint.distanceTo(rc.cameraPoint)
            } else rc.horizonDistance
            rc.pixelSize = rc.pixelSizeAtDistance(rc.viewingDistance)
        }

        // Accumulate the Drawables in the frame's drawable queue and drawable terrain data structures.
        rc.uploadQueue = frame.uploadQueue
        rc.gpuUploads = frame.gpuUploads
        rc.drawableQueue = frame.drawableQueue
        rc.drawableTerrain = frame.drawableTerrain
        rc.pickedObjects = frame.pickedObjects
        rc.pickDeferred = frame.pickDeferred
        rc.pickViewport = frame.pickViewport
        rc.pickPoint = frame.pickPoint
        rc.pickRay = frame.pickRay
        rc.isPickMode = frame.isPickMode

        // Snapshot once per frame: receivers pick their shader variant before
        // [ShadowLayer.doRender] runs, so they can't read [rc.shadowState] yet.
        val shadowLayer = layers.firstOrNull { it is ShadowLayer } as? ShadowLayer
        rc.hasShadowLayer = shadowLayer?.isEnabled == true
        // Raw knob, not the terminator-faded value: normals must stay ready as the fade rises.
        rc.isTerrainReliefEnabled = rc.hasShadowLayer && shadowLayer!!.terrainLambert > 0f
        rc.isOitAvailable = isOitEnabled && rc.capabilities.isOitSupported

        // The depth-as-color shader program is only needed for the pick pass to reconstruct
        // Cartesian points from the depth buffer, so allocate it lazily and only on pick frames.
        if (pickMode) frame.depthToColorProgram = rc.getShaderProgram { DepthToColorProgram() }

        // Let the frame controller render the WorldWindow's current state.
        frameController.renderFrame(rc)

        // Snapshot the per-frame light direction (possibly overridden by AtmosphereLayer.doRender)
        // so the draw phase has it via [DrawContext.lightDirection].
        frame.lightDirection.copy(rc.lightDirection)
        // Snapshot the layer's scratch shadow state into the frame-owned instance. On Android
        // render and draw run on different threads, so passing the layer's mutating reference
        // would let the GL thread read partially-updated cascade matrices.
        val activeShadowState = rc.shadowState
        if (activeShadowState != null) {
            frame.shadowState.copyFrom(activeShadowState)
            frame.hasShadowState = true
        } else {
            frame.hasShadowState = false
        }
        frame.hasGroundCoverageMask = rc.hasGroundCoverageMask
        frame.uploadLimits = uploadLimits
        // Copy sectors so the GL thread reads stable values across the render / draw split.
        frame.groundCoverageRegions.clear()
        for (region in rc.groundCoverageRegions) frame.groundCoverageRegions.add(Sector(region))
        // Surface-shape draping onto 3D-Tile meshes: capture the registered mesh drawables and
        // compute each terrain tile's world→UV matrix while the globe is available.
        frame.groundOverlaySurfaces.clear()
        if (rc.groundOverlaySurfaces.isNotEmpty()) {
            for (i in rc.groundOverlaySurfaces.indices) frame.groundOverlaySurfaces.add(rc.groundOverlaySurfaces[i])
            frame.surfaceOverlayProgram = rc.getShaderProgram { SurfaceOverlayProgram() }
            computeTerrainOverlayUvMatrices(frame)
        }
        // Order-independent transparency: the frame draws into the scene framebuffer when it has an OIT pass.
        if (rc.oitPass != null) {
            frame.oitProgram = rc.getShaderProgram { OitCompositeProgram() }
            frame.oitReferenceDistance = rc.viewingDistance
        }

        // Keep frames coming while budgeted GPU uploads remain.
        if (!pickMode && dc.uploadScheduler.hasPendingUploads) rc.requestRedraw()

        // Propagate redraw requests submitted during rendering.
        val isRedrawRequested = !pickMode && rc.isRedrawRequested

        // Mark the end of a frame render.
        if (!pickMode) frameMetrics?.endRendering(rc)

        // Reset the render context's state in preparation for the next frame.
        rc.reset()

        return isRedrawRequested
    }

    private val scratchOverlayEnu = Matrix4()
    private val scratchOverlayInverse = Matrix4()
    private val scratchOverlayCorner = Vec3()

    /**
     * Computes each terrain tile's world→UV matrix for draping surface-shape textures onto
     * 3D-Tile meshes: a linear local basis at the sector centroid with the UV scale/offset
     * folded in, calibrated so the SW/NE corners land exactly on UV (0,0)/(1,1) — accurate
     * for terrain-tile-sized sectors, which is the scale mesh tilesets render at.
     */
    protected open fun computeTerrainOverlayUvMatrices(frame: Frame) {
        // 2D projections shift offset globe copies horizontally, which this frame math does not model.
        if (globe.is2D) return
        val overlays = rc.groundOverlaySurfaces
        for (i in 0 until frame.drawableTerrain.count) {
            // Engine-built terrain only; custom tessellators opt in by exposing their own overlayUvMatrix.
            val terrain = frame.drawableTerrain.getDrawable(i) as? BasicDrawableTerrain ?: continue
            if (terrain.offset != Globe.Offset.Center) continue
            // Skip tiles no draped mesh can touch.
            val terrainRadius = terrain.boundingSphereRadius
            if (terrainRadius > 0.0 && !intersectsAnyOverlay(overlays, terrain.vertexOrigin, terrainRadius)) continue
            val sector = terrain.sector
            globe.geographicToCartesianTransform(
                sector.centroidLatitude, sector.centroidLongitude, 0.0, scratchOverlayEnu
            )
            scratchOverlayInverse.invertOrthonormalMatrix(scratchOverlayEnu)
            globe.geographicToCartesian(sector.minLatitude, sector.minLongitude, 0.0, scratchOverlayCorner)
                .multiplyByMatrix(scratchOverlayInverse)
            val swX = scratchOverlayCorner.x
            val swY = scratchOverlayCorner.y
            globe.geographicToCartesian(sector.maxLatitude, sector.maxLongitude, 0.0, scratchOverlayCorner)
                .multiplyByMatrix(scratchOverlayInverse)
            val deltaX = scratchOverlayCorner.x - swX
            val deltaY = scratchOverlayCorner.y - swY
            if (deltaX <= 0.0 || deltaY <= 0.0) continue
            terrain.overlayUvMatrix = terrain.overlayUvMatrixStorage
                .setToTranslation(-swX / deltaX, -swY / deltaY, 0.0)
                .multiplyByScale(1.0 / deltaX, 1.0 / deltaY, 1.0)
                .multiplyByMatrix(scratchOverlayInverse)
        }
    }

    private fun intersectsAnyOverlay(
        overlays: List<earth.worldwind.draw.GroundOverlaySurface>, center: Vec3, radius: Double
    ): Boolean {
        for (i in overlays.indices) {
            val overlayCenter = overlays[i].overlayCenter ?: continue
            val reach = radius + overlays[i].overlayRadius
            if (overlayCenter.distanceToSquared(center) <= reach * reach) return true
        }
        return false
    }

    open fun drawFrame(frame: Frame) {
        // Mark the beginning of a frame draw.
        val pickMode = frame.isPickMode
        if (!pickMode) frameMetrics?.beginDrawing(dc)

        // Wall-time the whole GL frame into rc.lastGLFrameWorkNanos for GL-bound producers
        // to throttle against. Pick frames skip — different work profile would skew the EWMA.
        val drawStart = if (pickMode) null else TimeSource.Monotonic.markNow()

        // Set up the draw context according to the frame's current state.
        dc.eyePoint.copy(frame.modelview.extractEyePoint(dc.eyePoint))
        dc.upDirection.copy(dc.eyePoint).normalize()
        dc.viewport.copy(frame.viewport)
        dc.projection.copy(frame.projection)
        dc.modelview.copy(frame.modelview)
        dc.modelviewProjection.setToMultiply(frame.projection, frame.modelview)
//        dc.infiniteProjection.copy(frame.infiniteProjection)
        dc.screenProjection.setToScreenProjection(
            frame.viewport.width.toDouble(), frame.viewport.height.toDouble()
        )

        // The matrix that transforms normal vectors in model coordinates to normal vectors in eye coordinates.
        // Typically used to transform a shape's normal vectors during lighting calculations.
        dc.modelviewNormalTransform.copy(Matrix4().invertOrthonormalMatrix(frame.modelview).upper3By3().transpose())

        // Light direction (world space) was snapshot at the end of render; expose to drawables.
        dc.lightDirection.copy(frame.lightDirection)
        // Shadow cascade state (or null when shadows are disabled this frame).
        dc.shadowState = if (frame.hasShadowState) frame.shadowState else null

        // Process the drawables in the frame's drawable queue and drawable terrain data structures.
        dc.uploadQueue = frame.uploadQueue
        dc.gpuUploads = frame.gpuUploads
        dc.uploadLimits = frame.uploadLimits
        dc.drawableQueue = frame.drawableQueue
        dc.drawableTerrain = frame.drawableTerrain
        dc.pickedObjects = frame.pickedObjects
        dc.pickViewport = frame.pickViewport
        dc.pickPoint = frame.pickPoint
        dc.depthToColorProgram = frame.depthToColorProgram
        dc.isPickMode = frame.isPickMode
        dc.hasGroundCoverageMask = frame.hasGroundCoverageMask
        dc.groundCoverageRegions.clear()
        for (region in frame.groundCoverageRegions) dc.groundCoverageRegions.add(region)
        dc.surfaceOverlayProgram = frame.surfaceOverlayProgram
        dc.oitProgram = frame.oitProgram
        dc.oitReferenceDistance = frame.oitReferenceDistance
        dc.groundOverlaySurfaces.clear()
        for (i in frame.groundOverlaySurfaces.indices) dc.groundOverlaySurfaces.add(frame.groundOverlaySurfaces[i])

        // Let the frame controller draw the frame.
        frameController.drawFrame(dc)

        // Increment render resource cache age on each frame
        renderResourceCache.incAge()

        // Release resources evicted during the previous frame.
        renderResourceCache.releaseEvictedResources(dc)

        // A feature that failed on the context this frame (such as the OIT targets) stops being used from the next one.
        publishCapabilities()

        // Snapshot upload stall for next frame's render-thread throttle feedback.
        if (drawStart != null) {
            val frameWork = drawStart.elapsedNow().inWholeNanoseconds
            rc.lastGLFrameWorkNanos = frameWork
            // Size the next frame's upload budget from this frame's GL work.
            dc.uploadScheduler.endFrame(frameWork)
        }

        // Mark the end of a frame draw.
        if (!pickMode) frameMetrics?.endDrawing(dc)

        // Reset the draw context's state in preparation for the next frame.
        dc.reset()
    }

    /**
     * Computes the offset of the [viewCenter] from the viewport center in normalized device coordinates, as
     * [Matrix4.offsetProjectionCenter] takes it. Subclasses which build their own projection in
     * [computeViewingTransform] must apply this offset to it.
     */
    protected fun viewCenterOffset(result: Vec2): Vec2 {
        if (viewport.isEmpty) return result.set(0.0, 0.0)
        val width = viewport.width.toDouble()
        val height = viewport.height.toDouble()
        viewCenter.offsetForSize(width, height, result)
        return result.set(
            (2.0 * result.x / width - 1.0).coerceIn(-1.0, 1.0),
            (2.0 * result.y / height - 1.0).coerceIn(-1.0, 1.0)
        )
    }

    /**
     * Prepares [frame] to pick [area] into [pickedObjects], reading the pixel in its middle first when [pickCenter] is
     * true.
     */
    internal fun setupPick(frame: Frame, pickedObjects: PickedObjectList, area: PickArea, pickCenter: Boolean) {
        frame.pickedObjects = pickedObjects
        frame.pickViewport = area.viewport
        if (pickCenter) {
            val pickRay = Line()
            if (rayThroughScreenPoint(area.center.x, viewport.height - area.center.y, pickRay)) {
                frame.pickPoint = area.center
                frame.pickRay = pickRay
            }
        }
        frame.isPickMode = true
    }

    /**
     * Sets the frustum for a pick. The bounds of a shape leave out the width of its lines, so the planes stand around a
     * region wider than the pixels the pick reads. It ends at the edges of the window, as the shapes on the screen do.
     * The screen bounds of icons and labels are exact and are tested against the frustum's viewport, which stays the
     * pick viewport.
     */
    private fun setPickFrustum(frame: Frame) {
        val pickViewport = frame.pickViewport!!
        val margin = ceil(PICK_LINE_MARGIN * max(1f, densityFactor)).toInt()
        val lineViewport = Viewport(
            pickViewport.x - margin, pickViewport.y - margin,
            pickViewport.width + margin * 2, pickViewport.height + margin * 2
        ).apply { intersect(frame.viewport) }

        rc.frustum.setToModelviewProjection(frame.projection, frame.modelview, frame.viewport, lineViewport)
        rc.frustum.viewport.copy(pickViewport)
    }

    protected open fun computeViewingTransform(projection: Matrix4, modelview: Matrix4) {
        viewCenterOffset(scratchCenter)

        // Compute the clip plane distances. The near distance is set to a large value that does not clip the globe's
        // surface. The far distance is set to the smallest value that does not clip the atmosphere.
        val eyeAltitude = globe.getAbsolutePosition(camera.position, camera.altitudeMode).altitude * globe.verticalExaggeration
        val eyeHorizon = globe.horizonDistance(eyeAltitude)
        val atmosphereHorizon = globe.horizonDistance(atmosphereAltitude)

        // The far distance is set to the smallest value that does not clip the atmosphere.
        var far = eyeHorizon + atmosphereHorizon
        if (far > farDistanceLimit && farDistanceLimit > 1.0) far = farDistanceLimit
        if (far < 1e3) far = 1e3

        //The near distance is set to a large value that does not clip the globe's surface.
        val maxDepthValue = (1 shl depthBits) - 1
        val farResolution = 10.0
        var near = far / (maxDepthValue / (1 - farResolution / far) - maxDepthValue + 1)

        // Prevent the near clip plane from intersecting the terrain.
        val distanceToSurface = if (globe.is2D) eyeAltitude else eyeAltitude - globe.getElevation(
            camera.position.latitude, camera.position.longitude
        ) * globe.verticalExaggeration
        if (distanceToSurface > 0) {
            val tanHalfFov = tan(0.5 * camera.fieldOfView.inRadians)
            // The frustum is wider on the side opposite to the shifted view center.
            val sideX = 1 + abs(scratchCenter.x)
            val sideY = 1 + abs(scratchCenter.y)
            val cornerFactor = sideX * sideX + sideY * sideY
            val maxNearDistance = distanceToSurface / (2 * sqrt(cornerFactor * tanHalfFov * tanHalfFov + 1))
            if (near > maxNearDistance) near = maxNearDistance
        }
        if (near < 1) near = 1.0

        // Compute a perspective projection matrix given the WorldWindow's viewport, field of view, and clip distances.
        projection.setToPerspectiveProjection(viewport.width, viewport.height, camera.fieldOfView, near, far)
        projection.offsetProjectionCenter(scratchCenter.x, scratchCenter.y)

        // Compute a Cartesian transform matrix from the Camera.
        cameraToViewingTransform(modelview)
    }

    protected open fun cameraToViewingTransform(result: Matrix4): Matrix4 {
        // Transform by the local cartesian transform at the camera's position.
        geographicToCartesianTransform(camera.position, camera.altitudeMode, result)

        // Transform by the heading, tilt and roll.
        result.multiplyByRotation(0.0, 0.0, 1.0, -camera.heading) // rotate clockwise about the Z axis
        result.multiplyByRotation(1.0, 0.0, 0.0, camera.tilt) // rotate counter-clockwise about the X axis
        result.multiplyByRotation(0.0, 0.0, 1.0, camera.roll) // rotate counter-clockwise about the Z axis (again)

        // Make the transform a viewing matrix.
        result.invertOrthonormal()
        return result
    }

    protected open fun lookAtToViewingTransform(lookAt: LookAt, result: Matrix4): Matrix4 {
        // Transform by the local cartesian transform at the look-at's position.
        geographicToCartesianTransform(lookAt.position, lookAt.altitudeMode, result)

        // Transform by the heading and tilt.
        result.multiplyByRotation(0.0, 0.0, 1.0, -lookAt.heading) // rotate clockwise about the Z axis
        result.multiplyByRotation(1.0, 0.0, 0.0, lookAt.tilt) // rotate counter-clockwise about the X axis
        result.multiplyByRotation(0.0, 0.0, 1.0, lookAt.roll) // rotate counter-clockwise about the Z axis (again)

        // Transform by the range.
        result.multiplyByTranslation(0.0, 0.0, lookAt.range)

        // Make the transform a viewing matrix.
        result.invertOrthonormal()
        return result
    }

    protected open fun geographicToCartesianTransform(position: Position, altitudeMode: AltitudeMode, result: Matrix4): Matrix4 {
        when (altitudeMode) {
            AltitudeMode.ABSOLUTE -> globe.geographicToCartesianTransform(
                position.latitude, position.longitude, position.altitude, result
            )
            AltitudeMode.ABOVE_SEA_LEVEL -> globe.geographicToCartesianTransform(
                position.latitude, position.longitude,
                position.altitude + globe.geoid.getOffset(position.latitude, position.longitude), result
            )
            AltitudeMode.CLAMP_TO_GROUND -> globe.geographicToCartesianTransform(
                position.latitude, position.longitude, globe.getElevation(position.latitude, position.longitude), result
            )
            AltitudeMode.RELATIVE_TO_GROUND -> globe.geographicToCartesianTransform(
                position.latitude, position.longitude,
                position.altitude + globe.getElevation(position.latitude, position.longitude), result
            )
        }
        return result
    }

    protected open fun applyLookAtLimits(lookAt: LookAt) {
        // Clamp latitude to between -90 and +90, and normalize longitude to between -180 and +180.
        lookAt.position.latitude = lookAt.position.latitude.clampLatitude()
        lookAt.position.longitude = lookAt.position.longitude.normalizeLongitude()

        // Clamp range to values greater than 1 in order to prevent degenerating to a first-person lookAt when
        // range is zero.
        lookAt.range = lookAt.range.coerceIn(10.0, distanceToViewGlobeExtents * 2)

        // Normalize heading to between -180 and +180.
        lookAt.heading = lookAt.heading.normalize180()

        // Clamp tilt to between 0 and +90 to prevent the viewer from going upside down.
        lookAt.tilt = lookAt.tilt.coerceIn(ZERO, POS90)

        // Normalize heading to between -180 and +180.
        lookAt.roll = lookAt.roll.normalize180()

        // Apply 2D limits when the globe is 2D.
        if (globe.is2D) {
            // Clamp range to prevent more than 360 degrees of visible longitude. Assumes a 45 degree horizontal
            // field of view.
            lookAt.range = lookAt.range.coerceIn(1.0, 2.0 * PI * globe.equatorialRadius)

            // Force tilt to 0 when in 2D mode to keep the viewer looking straight down.
            lookAt.tilt = ZERO
            lookAt.roll = ZERO
        }
    }

    companion object {
        protected const val COLLISION_THRESHOLD = 10.0 // 10m above surface
        private const val PICK_LINE_MARGIN = 8f // half the widest line that a pick finds by its edge, in dp

        private val listeners = SynchronizedList<EventListener>()

        fun addListener(listener: EventListener) {
            listeners += listener
        }

        fun removeListener(listener: EventListener) {
            listeners -= listener
        }

        /**
         * Requests that all WorldWindow instances update their display. Internally, this dispatches a REQUEST_REDRAW
         * message to the WorldWind message center.
         */
        @JvmStatic
        fun requestRedraw() {
            for (listener in listeners) listener.requestRedraw()
        }

        /**
         * Requests render resource cache to remove specified resource ID from absent list
         *
         * @param resourceId resource ID to be removed from absent list
         */
        @JvmStatic
        fun unmarkResourceAbsent(resourceId: Int) {
            for (listener in listeners) listener.unmarkResourceAbsent(resourceId)
        }
    }

    interface EventListener {
        /**
         * Event requesting WorldWindow instances to update their display.
         */
        fun requestRedraw()

        /**
         * Event requesting RenderResourceCache to un-mark resource from absent list
         *
         * @param resourceId resource ID to be removed from absent list
         */
        fun unmarkResourceAbsent(resourceId: Int)
    }
}