package earth.worldwind.shape

import earth.worldwind.PickedObject
import earth.worldwind.draw.DrawShapeState
import earth.worldwind.draw.Drawable
import earth.worldwind.geom.*
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.globe.Globe
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Texture
import earth.worldwind.render.batch.shape.Batch3DGeometry
import earth.worldwind.render.batch.shape.ShapeBatch3D
import earth.worldwind.render.batch.shape.ShapeCell
import earth.worldwind.render.batch.shape.SurfaceBatchGeometry
import earth.worldwind.render.batch.shape.SurfaceShapeBatch
import earth.worldwind.render.image.ImageOptions
import earth.worldwind.render.image.ResamplingMode
import earth.worldwind.render.image.WrapMode
import kotlin.jvm.JvmStatic
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.time.TimeSource

/**
 * Base class for all geometric shapes.
 *
 * **Threading contract.** Geometry assembly (`makeDrawable` / `assembleGeometry` and everything
 * they call) is **single-threaded**. The companion-scoped scratch state — `point`, `vertPoint`,
 * `currentBoundindData`, `activeAttributes`, the per-shape `currentData`, and the index/cursor
 * statics in subclasses (`vertexIndex`, `lineVertexIndex`, etc.) — is shared across instances
 * and is only safe under that single-threaded assumption. Calling assembly from multiple threads
 * concurrently corrupts these scratches; calling assembly recursively (subclass code that
 * triggers another shape's assembly mid-flight) corrupts them too.
 *
 * In practice the render thread drives one shape's assembly to completion before starting the
 * next, so this is fine. If parallel assembly ever becomes desirable, the scratches need to
 * move from companion fields to a thread-local or a passed-through `RenderState` parameter.
 */
abstract class AbstractShape(
    override var attributes: ShapeAttributes
): AbstractRenderable(), Attributable, Highlightable, Movable {
    override var altitudeMode = AltitudeMode.ABSOLUTE
        set(value) {
            if (field == value) return
            field = value
            reset()
        }
    var pathType = PathType.GREAT_CIRCLE
        set(value) {
            if (field == value) return
            field = value
            reset()
        }
    /**
     * Draw sides of the shape which extend from the defined position and altitude to [baseAltitude] level.
     */
    var isExtrude = false
        set(value) {
            if (field == value) return
            field = value
            reset()
        }
    /**
     * Determines whether this shape's geometry follows the terrain surface or is fixed at a constant altitude.
     */
    var isFollowTerrain = false
        set(value) {
            if (field == value) return
            field = value
            reset()
        }
    /**
     * Base altitude level of shape sides. Is dependent on [altitudeMode]. Ground level by default.
     */
    var baseAltitude = 0.0
        set(value) {
            if (field == value) return
            field = value
            reset()
        }
    /**
     * Determines whether surface shape should be batched to terrain textures cache or single color attachment.
     * Set this flag to true when shape editing is intended and to false when editing is finished.
     */
    var isDynamic = false
    /**
     * Optional lambda to control current shape visibility based on its attributes and frame render context
     */
    var isVisible: ((AbstractShape, RenderContext) -> Boolean)? = null
    override var highlightAttributes: ShapeAttributes? = null
    override var isHighlighted = false
    /**
     * Maximum number of intermediate edge intervals across a half-equator (PI radians) of arc.
     * Per-edge subdivision count is scaled by edge length: `steps = round(maximumNumEdgeIntervals * distanceRadians / PI)`,
     * then further adjusted by [polarThrottle] near the poles for surface shapes. 3D shapes use
     * the unthrottled count. A value of 0 disables intermediate vertex generation.
     *
     * Default 64 gives ~10 intermediates on a 30° edge, fewer on shorter edges, more on longer
     * ones. Increase for smoother long-edge great-circles, decrease for less assembly work in
     * dense scenes.
     */
    var maximumNumEdgeIntervals = 64
        set(value) {
            if (field == value) return
            field = value
            reset()
        }
    /**
     * Pole-throttle factor: higher values shrink the subdivision step near ±90° latitude so the
     * straight 2D lon/lat segments between samples more closely follow the true great-circle path.
     * A value of 0 disables throttling (uniform step).
     */
    var polarThrottle = 10.0
        set(value) {
            if (field == value) return
            field = value
            reset()
        }
    protected var isSurfaceShape = false
    // True when the shape is off-camera but inside a sightline volume; subclasses propagate
    // this onto every DrawShapeState in makeDrawable so draw() skips while drawSightlineDepth runs.
    protected var isOccluderOnly = false
    /**
     * Whether a [PathProbe] treats this shape as solid. Turn it off for shapes that only mark
     * things up, such as a drawn trajectory or a range fan, so they don't block probes.
     */
    var isProbeObstacle = true
    // Monotonic counter advanced by [assembleGeometry] each time it emits fresh vertex data;
    // gates the [offerGLBufferUpload] writes. Advancing here (not in [reset]) lets [prepareGeometry]
    // fall through with the prior GL buffer when the per-frame assembly budget is exhausted —
    // the version doesn't move, no re-upload happens, last frame's geometry stays on screen.
    protected var bufferDataVersion = 0
    // Fingerprint of the mutable geometry inputs at the last [checkContentState] run. 0 marks
    // "never computed"; the first render pass always sees a difference and resets, which is a
    // no-op on freshly created per-state data (refresh flags start true).
    private var lastContentHash = 0L
    protected val boundingData = mutableMapOf<Globe.State?, BoundingData>()
    /** Changes whenever the shape's geometry is assembled again, so its bounds may have changed. */
    internal val geometryVersion get() = bufferDataVersion
    // Single-entry cache for the most-recently-used (Globe.State, BoundingData) pair. Most
    // applications render against a single Globe.State, so the map lookup in [doRender] resolves
    // to the same entry every frame; checking the cache first turns it into a field read +
    // identity compare. Invalidated implicitly when [doRender] resolves a different state.
    private var lastBoundingDataState: Globe.State? = null
    private var lastBoundingData: BoundingData? = null

    open class BoundingData {
        val boundingSector = Sector()
        val boundingBox = BoundingBox()
        var lastVE = 0.0
        var lastTimestamp = 0L
        var crossesAntimeridian = false
        val additionalSector = Sector()

        /**
         * Splits the vertex array's absolute longitudes at 0° into an east sector (stored in
         * [boundingSector]) and a west sector (stored in [additionalSector]), and sets
         * [crossesAntimeridian] = true. Pass [normalizeLon] = true for shapes that store
         * normalized offsets whose sum with the origin may fall outside [-180°, 180°].
         */
        fun computeAntimeridianSectors(
            vertexArray: FloatArray, count: Int, stride: Int, origin: Vec3, normalizeLon: Boolean = false
        ) {
            var eastMinLat = Double.MAX_VALUE; var eastMaxLat = -Double.MAX_VALUE
            var eastMinLon = Double.MAX_VALUE; var eastMaxLon = -Double.MAX_VALUE
            var westMinLat = Double.MAX_VALUE; var westMaxLat = -Double.MAX_VALUE
            var westMinLon = Double.MAX_VALUE; var westMaxLon = -Double.MAX_VALUE
            var i = 0
            while (i < count) {
                var lon = vertexArray[i].toDouble() + origin.x
                if (normalizeLon) {
                    if (lon > 180.0) lon -= 360.0 else if (lon < -180.0) lon += 360.0
                }
                val lat = vertexArray[i + 1].toDouble() + origin.y
                if (lon >= 0) {
                    if (lat < eastMinLat) eastMinLat = lat; if (lat > eastMaxLat) eastMaxLat = lat
                    if (lon < eastMinLon) eastMinLon = lon; if (lon > eastMaxLon) eastMaxLon = lon
                } else {
                    if (lat < westMinLat) westMinLat = lat; if (lat > westMaxLat) westMaxLat = lat
                    if (lon < westMinLon) westMinLon = lon; if (lon > westMaxLon) westMaxLon = lon
                }
                i += stride
            }
            crossesAntimeridian = true
            if (eastMinLat <= eastMaxLat) {
                boundingSector.minLatitude = eastMinLat.degrees; boundingSector.maxLatitude = eastMaxLat.degrees
                boundingSector.minLongitude = eastMinLon.degrees; boundingSector.maxLongitude = eastMaxLon.degrees
            } else boundingSector.setEmpty()
            if (westMinLat <= westMaxLat) {
                additionalSector.minLatitude = westMinLat.degrees; additionalSector.maxLatitude = westMaxLat.degrees
                additionalSector.minLongitude = westMinLon.degrees; additionalSector.maxLongitude = westMaxLon.degrees
            } else additionalSector.setEmpty()
        }
    }

    companion object {
        const val NEAR_ZERO_THRESHOLD = 1.0e-10
        // Latitude threshold (degrees) above which densification needs the full polar-throttled
        // bound. Below it the throttle factor is moderate (≤ ~6) and the unthrottled length-scaled
        // bound is tight enough — avoids the ~11× over-allocation the absolute-pole bound would
        // imply. Used by Polygon / Path / Ellipse densifiers for ArrayList pre-sizing and
        // surface-splitter short-circuit checks.
        const val POLE_PROXIMITY_DEG = 75.0
        /**
         * Depth offset pulling non-surface CLAMP_TO_GROUND vector geometry slightly toward the
         * camera, so it wins the depth test against the terrain it's draped on (tessellated
         * independently, so it disagrees by a few vertices along the line) without punching
         * through nearer terrain.
         */
        const val CLAMP_TO_GROUND_DEPTH_OFFSET = -0.001
        private const val ZERO_LEVEL_PX = 1024
        @JvmStatic
        protected val defaultInteriorImageOptions = ImageOptions().apply { wrapMode = WrapMode.REPEAT }
        @JvmStatic
        protected val defaultOutlineImageOptions = ImageOptions().apply {
            wrapMode = WrapMode.REPEAT
            resamplingMode = ResamplingMode.NEAREST_NEIGHBOR
        }
        @JvmStatic
        protected lateinit var currentBoundindData: BoundingData
        @JvmStatic
        protected lateinit var activeAttributes: ShapeAttributes
        @JvmStatic
        protected val pickColor = Color()
        @JvmStatic
        protected val point = Vec3()
        @JvmStatic
        protected val vertPoint = Vec3()
        // Pre-encoded triangle-strip line miter corners — values of
        // [encodeOrientationVector](±1, ±1) hoisted out so Polygon/Path/Ellipse don't recompute
        // them four times per [addLineVertex] invocation.
        const val OUTLINE_CORNER_UL: Float = -0.5f  // encodeOrientationVector(-1, +1)
        const val OUTLINE_CORNER_LL: Float = -1.5f  // encodeOrientationVector(-1, -1)
        const val OUTLINE_CORNER_UR: Float = 1.5f   // encodeOrientationVector(+1, +1)
        const val OUTLINE_CORNER_LR: Float = 0.5f   // encodeOrientationVector(+1, -1)
    }

    open fun reset() {
        // Don't discard boundingData / lastBoundingData here. Each per-state BoundingData
        // (boundingSector, boundingBox) describes last frame's geometry — same lifetime as the
        // GL vertex buffer that [prepareGeometry]'s budget-exhausted fall-through preserves —
        // and is overwritten by [assembleGeometry] on the next successful reassemble. Clearing
        // it would leave currentBoundindData.boundingSector empty during fall-through, causing
        // surface drawables to be filtered out by DrawableSurfaceShape.drawShapesToTexture
        // (intersectsOrNextTo against an empty Sector matches only tiles touching 0°, 0°) —
        // i.e. a one-frame blink, the opposite of what the fall-through was added to prevent.
        // Subclasses are responsible for marking their per-state caches stale (e.g. via
        // refreshVertexArray / refreshTopology flags).
    }

    /**
     * Mixes every mutable geometry input of this shape (position lists, boundaries, centers —
     * anything holding mutable [Position]/[Location] objects a caller can change in place) into
     * a 64-bit fingerprint using the [mix] helpers. [checkContentState] compares it at the start
     * of every render pass and resets the cached geometry when it moves, so callers neither need
     * to notify the shape about mutations (in-place edits are picked up automatically) nor pay
     * for a rebuild when they re-assign identical content. Value-typed configuration properties
     * ([altitudeMode], radii, headings, …) are NOT part of the fingerprint — their setters
     * compare-and-reset directly. Return 0 (the default) to opt out and keep explicit
     * [reset]-on-mutation semantics.
     *
     * This is the WorldWind-family "state key" change-detection pattern (WebWorldWind's
     * `SurfaceShape.computeStateKey` compared against per-tile as-rendered keys), expressed as a
     * lossy 64-bit hash instead of a concatenated string so the per-render check allocates
     * nothing, and extended to cover bulk geometry content, which the string keys omit.
     */
    protected open fun computeContentHash() = 0L

    /** Resets the cached geometry when [computeContentHash] differs from the previous render pass. */
    protected fun checkContentState() {
        val hash = computeContentHash()
        if (hash != lastContentHash) {
            lastContentHash = hash
            if (hash != 0L) reset()
        }
    }

    /**
     * Whether the shape was changed in place since its last render saw it (see [checkContentState]), without taking
     * the change in: a batch that drew it in that render no longer holds its geometry, so a picking frame must render
     * it on its own.
     */
    internal fun isChangedSinceRender(): Boolean {
        val hash = computeContentHash()
        return hash != 0L && hash != lastContentHash
    }

    /** SplitMix64-style avalanche step for [computeContentHash] fingerprints. */
    protected fun Long.mix(value: Long): Long {
        val h = (this xor value) * -0x61c8864680b583ebL // 2^64 / golden ratio
        return h xor (h ushr 31)
    }

    protected fun Long.mix(value: Int) = mix(value.toLong())

    protected fun Long.mix(value: Double) = mix(value.toRawBits())

    protected fun Long.mix(value: Angle) = mix(value.inDegrees.toRawBits())

    protected fun Long.mix(location: Location) = mix(location.latitude).mix(location.longitude)

    protected fun Long.mix(position: Position) =
        mix(position.latitude).mix(position.longitude).mix(position.altitude)

    protected fun Long.mix(positions: List<Position>): Long {
        var h = mix(positions.size)
        for (i in positions.indices) h = h.mix(positions[i])
        return h
    }

    /** True when [assembleGeometry] has previously emitted vertex data into the current GL buffer. */
    protected abstract val hasGeometry: Boolean

    /** Returns true if the shape's per-globe-state vertex data is stale and needs reassembly. */
    protected abstract fun mustAssembleGeometry(rc: RenderContext): Boolean

    /** (Re)builds the shape's vertex data. Implementations must `++bufferDataVersion` to trigger upload. */
    protected abstract fun assembleGeometry(rc: RenderContext)

    /**
     * Reassembles geometry when needed and reports whether [makeDrawable] may continue. When the
     * per-frame assembly budget is exhausted the call falls through with the existing GL buffer
     * if one exists — last frame's geometry stays on screen, avoiding visible blink on bulk
     * dynamic updates. Returns false only on the first frame, before any successful assemble.
     */
    protected fun prepareGeometry(rc: RenderContext): Boolean {
        if (!mustAssembleGeometry(rc)) return true
        if (rc.canAssembleGeometry()) {
            val mark = TimeSource.Monotonic.markNow()
            assembleGeometry(rc)
            rc.recordAssemblyTime(mark.elapsedNow().inWholeNanoseconds)
            return true
        }
        return hasGeometry
    }

    /**
     * Returns an adaptive step size that shrinks as [latitude] approaches the poles. Used by
     * edge-subdivision loops to densify sampling where straight 2D lon/lat segments most
     * visibly diverge from the true great-circle path:
     * `dt * ((1 - w) + w * cos²(lat))` where `w = polarThrottle / (1 + polarThrottle)`.
     */
    protected fun throttledStep(dt: Double, latitude: Angle): Double {
        val cosLat = cos(latitude.inRadians)
        val cosLatSq = cosLat * cosLat
        val weight = polarThrottle / (1.0 + polarThrottle)
        return dt * ((1.0 - weight) + weight * cosLatSq)
    }

    /**
     * Worst-case upper bound on intermediate vertices emitted per edge, used for buffer pre-sizing.
     * Returns 0 when subdivision is disabled. The throttle can multiply iterations by up to
     * `(1 + polarThrottle)` at the poles, so the bound is
     * `ceil(maximumNumEdgeIntervals * (1 + polarThrottle))`.
     */
    protected fun maxIntermediatesPerEdge(): Int {
        if (maximumNumEdgeIntervals <= 0 || pathType == PathType.LINEAR) return 0
        return ((maximumNumEdgeIntervals * (1.0 + polarThrottle)) + 0.5).toInt()
    }

    /**
     * Per-shape upper bound on intermediates per edge for ArrayList pre-sizing on the surface
     * densification path. Walks [locations] once for max |latitude|; returns the polar-throttled
     * cap [maxIntermediatesPerEdge] only if any vertex exceeds [POLE_PROXIMITY_DEG], otherwise
     * the much tighter unthrottled `maximumNumEdgeIntervals - 1` bound. Avoids the ~11×
     * over-allocation the absolute-pole bound would imply for mid-latitude shapes.
     */
    protected fun perEdgeBoundForLocations(locations: List<Location>): Int {
        if (maximumNumEdgeIntervals <= 0 || pathType == PathType.LINEAR) return 0
        var maxAbsLat = 0.0
        for (p in locations) {
            val lat = abs(p.latitude.inDegrees)
            if (lat > maxAbsLat) {
                maxAbsLat = lat
                if (maxAbsLat > POLE_PROXIMITY_DEG) break
            }
        }
        return if (maxAbsLat > POLE_PROXIMITY_DEG) maxIntermediatesPerEdge()
        else maximumNumEdgeIntervals - 1
    }

    /**
     * Appends throttled intermediate locations along the edge from [begin] to [end] to [out],
     * without emitting either endpoint. Uses [pathType] and [maximumNumEdgeIntervals] to choose
     * the base step count and [throttledStep] to densify near the poles. Each emitted location
     * is a freshly allocated [Location] suitable for keeping (unlike the scratch-based loops
     * in Path / Polygon).
     */
    /**
     * Emits four triangle-strip line miter corners (UL, LL, UR, LR) of a single line vertex into
     * [array] starting at [idx]. Each corner shares the same `(x, y, z)` and `texCoord`, differing
     * only by the orientation tag baked into the four `OUTLINE_CORNER_*` constants. Returns the
     * new index after writing 4 × 5 = 20 floats. Replaces the verbatim 20-line corner-emit blocks
     * that used to appear in Polygon/Path/Ellipse for every line vertex (and four times each for
     * extruded vertical strokes). The JIT inlines tight per-call helpers like this.
     */
    protected fun emitLineCorners(
        array: FloatArray, idx: Int, x: Float, y: Float, z: Float, texCoord: Float
    ): Int {
        var i = idx
        array[i++] = x; array[i++] = y; array[i++] = z; array[i++] = OUTLINE_CORNER_UL; array[i++] = texCoord
        array[i++] = x; array[i++] = y; array[i++] = z; array[i++] = OUTLINE_CORNER_LL; array[i++] = texCoord
        array[i++] = x; array[i++] = y; array[i++] = z; array[i++] = OUTLINE_CORNER_UR; array[i++] = texCoord
        array[i++] = x; array[i++] = y; array[i++] = z; array[i++] = OUTLINE_CORNER_LR; array[i++] = texCoord
        return i
    }

    protected fun densifyEdge(begin: Location, end: Location, out: MutableList<Location>) {
        if (maximumNumEdgeIntervals <= 0) return
        val length = when (pathType) {
            PathType.GREAT_CIRCLE -> begin.greatCircleDistance(end)
            PathType.RHUMB_LINE -> begin.rhumbDistance(end)
            else -> return
        }
        if (length < NEAR_ZERO_THRESHOLD) return
        val steps = (maximumNumEdgeIntervals * length / PI).roundToInt()
        if (steps <= 0) return
        val dt = 1.0 / steps
        var currentLat = begin.latitude
        var t = throttledStep(dt, currentLat)
        while (t < 1.0) {
            val loc = Location()
            begin.interpolateAlongPath(end, pathType, t, loc)
            out.add(loc)
            currentLat = loc.latitude
            t += throttledStep(dt, currentLat)
        }
    }


    /**
     * Resolves the per-Globe.State BoundingData. Fast path: identity-compare against the single-entry cache
     * (lastBoundingDataState/lastBoundingData) before hitting the map. Most applications render against one
     * Globe.State, so this is a HashMap.get → field read for every shape per frame.
     */
    private fun resolveBoundingData(rc: RenderContext) {
        val state = rc.globeState
        currentBoundindData = if (lastBoundingData != null && lastBoundingDataState === state) {
            lastBoundingData!!
        } else {
            (boundingData[state] ?: BoundingData().also { boundingData[state] = it }).also {
                lastBoundingDataState = state
                lastBoundingData = it
            }
        }
    }

    override fun doRender(rc: RenderContext) {
        resolveBoundingData(rc)
        if (!isWithinProjectionLimits(rc) || isVisible?.invoke(this, rc) == false) return

        // Pick up in-place mutations of positions/boundaries/centers. Must run before the
        // frustum test below: content changes leave the cached bounding volume stale, and the
        // reset issued here is what lets the mustAssembleGeometry fallback keep a moved shape
        // from being culled by its old bounds.
        checkContentState()

        // Off-camera shapes that fall inside an active sightline or a shadow cascade's
        // footprint are kept alive as occluder-only drawables so the depth passes still
        // pick them up - otherwise their shadows/occlusion pop as the camera turns.
        val cameraVisible = intersectsFrustum(rc)
        val sightlineCaster = !cameraVisible && intersectsAnySightlineBound(rc)
        val shadowCaster = !cameraVisible && !sightlineCaster && intersectsAnyShadowCascade(rc)
        if (!cameraVisible && !sightlineCaster && !shadowCaster && !mustAssembleGeometry(rc)) return
        isOccluderOnly = sightlineCaster || shadowCaster

        // Adjust to terrain changes
        checkTerrainState(rc)

        // Select the currently active attributes.
        determineActiveAttributes(rc)

        // Keep track of the drawable count to determine whether this shape has enqueued drawables.
        val drawableCount = rc.drawableCount
        var pickedObjectId = 0
        if (rc.isPickMode) {
            pickedObjectId = rc.nextPickedObjectId()
            PickedObject.identifierToUniqueColor(pickedObjectId, pickColor)
        }

        // Determine whether the shape geometry must be assembled as Cartesian geometry or as geographic geometry.
        isSurfaceShape = rc.globe.is2D || altitudeMode == AltitudeMode.CLAMP_TO_GROUND && isFollowTerrain

        // Enqueue drawables for processing on the OpenGL thread.
        if (shouldMakeDrawable(rc) && prepareGeometry(rc)) makeDrawable(rc)

        // Enqueue a picked object that associates the shape's drawables with its picked object ID.
        if (rc.isPickMode && rc.drawableCount != drawableCount) {
            rc.offerPickedObject(
                PickedObject.fromRenderable(pickedObjectId, this, rc.currentLayer, useTerrainPosition = isSurfaceShape)
            )
        }
    }

    /** How a [ShapeCell]'s batches draw this shape in a frame: see [prepareBatched]. */
    internal enum class BatchMode {
        /**
         * Draws nothing this frame: hidden by [isVisible], outside the projection limits, out of view (and needing no
         * assembly), or with nothing to draw.
         */
        HIDDEN,
        /** Renders on its own this frame: a shape the batches cannot draw, or its geometry must be assembled first. */
        INDIVIDUAL,
        /** Drawn from a [SurfaceShapeBatch] with [batchAttributes], from the geometry [surfaceBatchGeometry] gives. */
        BATCHED,
        /** A 3D shape drawn from a [ShapeBatch3D] with [batchAttributes], from the geometry [batch3DGeometry] gives. */
        BATCHED_3D
    }

    /**
     * Runs the per-frame checks of [doRender] up to the point where the shape would make its drawables, and tells how
     * a batch draws it: a shape that a batch can draw makes no drawable, so it skips the drawable setup, the buffer
     * lookups and the per-shape draw. Its geometry is assembled here when it must be, within the frame's assembly
     * budget as [doRender] assembles it, and nothing is uploaded: a batch copies it. A shape the budget leaves without
     * geometry draws nothing this frame, as it would on its own. Batched are only static, untextured shapes: surface
     * shapes that stay on one side of the antimeridian, and 3D shapes of the types that hand their geometry over
     * ([supportsBatch3D]; see also [prepareBatched3D]). Anything else renders on its own, exactly as [render] does.
     * Lighting does not apply to the texture a surface shape is drawn into, so it does not keep a shape out of the
     * surface batch, and a translucent surface shape draws into it in the layer's order like any other.
     */
    internal fun prepareBatched(rc: RenderContext): BatchMode {
        resolveBoundingData(rc)
        if (!isWithinProjectionLimits(rc) || isVisible?.invoke(this, rc) == false) return BatchMode.HIDDEN
        checkContentState()
        isSurfaceShape = rc.globe.is2D || altitudeMode == AltitudeMode.CLAMP_TO_GROUND && isFollowTerrain
        if (!isSurfaceShape && !supportsBatch3D || isDynamic || rc.currentLayer.isDynamic) return BatchMode.INDIVIDUAL
        // Out of view, as render does: a shape that needs no assembly waits for terrain changes until it is seen again,
        // so loading elevations does not assemble every shape of a cell in view, nor take it out of its batch.
        if (!intersectsFrustum(rc) && !intersectsAnySightlineBound(rc) && !intersectsAnyShadowCascade(rc) &&
            !mustAssembleGeometry(rc)) return BatchMode.HIDDEN
        checkTerrainState(rc)
        if (!shouldMakeDrawable(rc)) return BatchMode.HIDDEN
        if (!prepareGeometry(rc)) return BatchMode.HIDDEN
        if (!hasGeometry) return BatchMode.INDIVIDUAL
        val bounds = currentBoundindData
        if (isSurfaceShape && (bounds.crossesAntimeridian || bounds.boundingSector.isEmpty)) return BatchMode.INDIVIDUAL
        determineActiveAttributes(rc)
        val active = activeAttributes
        if (active.interiorImageSource != null || active.outlineImageSource != null) return BatchMode.INDIVIDUAL
        return if (isSurfaceShape) BatchMode.BATCHED else prepareBatched3D(rc, active)
    }

    /**
     * The 3D part of [prepareBatched]: a batch draws a 3D shape only when its drawables would need nothing of their
     * own. Depth-test-off shapes draw in camera-distance order, occluder-only shapes and shapes seen by shadows or
     * sightlines feed those passes per shape. Translucent parts blend in the order-independent transparency pass,
     * which batching frames always have (see [earth.worldwind.layer.RenderableLayer.isShapeBatching]).
     */
    private fun prepareBatched3D(rc: RenderContext, active: ShapeAttributes): BatchMode {
        if (!active.isDepthTest || isOccluderOnly || rc.hasShadowLayer || rc.sightlineBounds.isNotEmpty()) {
            return BatchMode.INDIVIDUAL
        }
        batchDepthOffset = clampToGroundDepthOffset(rc)
        return BatchMode.BATCHED_3D
    }

    /**
     * Assembles this shape's geometry when it must be, as [prepareBatched] does, for a batch index to place it by its
     * bounds before its first render: true when it has geometry then. False for a shape no batch draws (dynamic, or of
     * a dynamic layer), and when the frame's assembly budget is spent. Uploads nothing.
     */
    internal fun assembleForBatch(rc: RenderContext): Boolean {
        if (isDynamic || rc.currentLayer.isDynamic) return false
        resolveBoundingData(rc)
        checkContentState()
        isSurfaceShape = rc.globe.is2D || altitudeMode == AltitudeMode.CLAMP_TO_GROUND && isFollowTerrain
        if (!isSurfaceShape && !supportsBatch3D) return false
        checkTerrainState(rc)
        return prepareGeometry(rc) && hasGeometry
    }

    /**
     * Lets go of this shape's own GPU buffers in [rc]'s window, for every globe state: a batch draws it from the batch's
     * buffers. The buffers are made again, from the geometry the shape keeps, if it ever renders on its own. Does
     * nothing by default.
     */
    internal open fun releaseOwnBuffers(rc: RenderContext) {}

    /** Whether this shape type hands its 3D geometry to a [ShapeBatch3D] ([batch3DGeometry]). */
    internal open val supportsBatch3D get() = false

    /** The depth offset the last [prepareBatched] that returned [BatchMode.BATCHED_3D] chose. */
    internal var batchDepthOffset = 0.0
        private set

    /**
     * Writes the 3D geometry this shape assembled for [globeState] into [result], for a [ShapeBatch3D] to copy: false
     * when it has none. Only valid for a shape [prepareBatched] lets the batch draw.
     */
    internal open fun batch3DGeometry(globeState: Globe.State?, result: Batch3DGeometry) = false

    /** The attributes the last [prepareBatched] that returned [BatchMode.BATCHED] chose, until the next shape's. */
    internal val batchAttributes: ShapeAttributes get() = activeAttributes

    /**
     * Writes the surface geometry this shape assembled for [globeState] into [result], for a batch to copy: false when
     * it has none. Only valid for a shape [prepareBatched] lets the batch draw.
     */
    internal open fun surfaceBatchGeometry(globeState: Globe.State?, result: SurfaceBatchGeometry) = false

    /** The pixels a surface outline of this shape adds to its outline width (see the subclasses' drawOutline). */
    internal open val batchOutlineWidthPad get() = 0f

    /**
     * Whether the first surface drawable this shape offers with [attributes] asks for lit terrain compositing: the
     * composite lights a group of surface drawables by its first one, and only a lit fill does (never a line).
     */
    internal open fun batchLeadsLit(attributes: ShapeAttributes) = false

    /** The bounds the last render with [globeState] left, or null before any. */
    internal fun boundsFor(globeState: Globe.State?): BoundingData? {
        val last = lastBoundingData
        return if (last != null && lastBoundingDataState === globeState) last else boundingData[globeState]
    }

    /**
     * Indicates whether this shape is within the current globe's projection limits. Subclasses may implement
     * this method to perform the test. The default implementation returns true.
     * @param rc The current render context.
     * @returns true if this shape is within or intersects the current globe's projection limits, otherwise false.
     */
    protected open fun isWithinProjectionLimits(rc: RenderContext) = true

    /**
     * Offers a 3D drawable of this shape: a translucent one (drawn without depth writes) to the frame's
     * order-independent transparency pass when it is active, otherwise at its camera distance.
     */
    protected fun offerShapeDrawable(rc: RenderContext, drawable: Drawable, drawState: DrawShapeState, cameraDistanceSq: Double) {
        if (drawState.enableDepthWrite || drawState.isOccluderOnly || !rc.offerTranslucentDrawable(drawable, cameraDistanceSq)) {
            rc.offerShapeDrawable(drawable, cameraDistanceSq)
        }
    }

    protected open fun intersectsFrustum(rc: RenderContext) = with(currentBoundindData) {
        // 3D shapes have a real Cartesian bounding box; check it against the view frustum.
        // Surface shapes leave the box as a unit box and use the lat/lon sector instead —
        // possibly two sectors when the shape crosses the antimeridian.
        if (boundingBox.isUnitBox) {
            boundingSector.isEmpty || boundingSector.intersects(rc.terrain.sector) ||
                crossesAntimeridian && additionalSector.intersects(rc.terrain.sector)
        } else {
            boundingBox.intersectsFrustum(rc.frustum)
        }
    }

    // Surface shapes (unit-box) are skipped: they don't represent occluding volumes.
    // The OBB is approximated by its outer sphere (box.center, box.radius) for a cheap
    // sphere-sphere reject; false positives only cost an occluder-only drawable.
    protected fun intersectsAnySightlineBound(rc: RenderContext): Boolean {
        if (rc.sightlineBounds.isEmpty()) return false
        val box = currentBoundindData.boundingBox
        if (box.isUnitBox) return false
        for (sphere in rc.sightlineBounds) {
            val dx = sphere.center.x - box.center.x
            val dy = sphere.center.y - box.center.y
            val dz = sphere.center.z - box.center.z
            val maxDist = sphere.radius + box.radius
            if (dx * dx + dy * dy + dz * dz <= maxDist * maxDist) return true
        }
        return false
    }

    /** Off-camera shadow casters whose bounding sphere intersects a cascade's light-space
     *  box still darken visible ground; [RenderContext.shadowState] carries this frame's
     *  cascade layout when the shadow layer rendered earlier in the layer list. */
    protected fun intersectsAnyShadowCascade(rc: RenderContext): Boolean {
        if (rc.shadowState == null) return false
        val active = if (isHighlighted) highlightAttributes ?: attributes else attributes
        if (!active.shadowMode.castsShadows) return false
        val box = currentBoundindData.boundingBox
        if (box.isUnitBox) return false // surface shapes don't cast
        return rc.intersectsShadowCasterRegion(box.center, box.radius)
    }

    protected open fun determineActiveAttributes(rc: RenderContext) {
        val highlightAttributes = highlightAttributes
        activeAttributes = if (isHighlighted && highlightAttributes != null) highlightAttributes else attributes
    }

    protected open fun cameraDistanceGeographic(rc: RenderContext, boundingSector: Sector): Double {
        val camPos = rc.camera.position
        val camLatDeg = camPos.latitude.inDegrees
        val lat = when {
            camLatDeg < boundingSector.minLatitude.inDegrees -> boundingSector.minLatitude
            camLatDeg > boundingSector.maxLatitude.inDegrees -> boundingSector.maxLatitude
            else -> camPos.latitude
        }
        val camLonDeg = camPos.longitude.inDegrees
        val lon = when {
            camLonDeg < boundingSector.minLongitude.inDegrees -> boundingSector.minLongitude
            camLonDeg > boundingSector.maxLongitude.inDegrees -> boundingSector.maxLongitude
            else -> camPos.longitude
        }
        val point = rc.geographicToCartesian(lat, lon, 0.0, AltitudeMode.CLAMP_TO_GROUND, point)
        return point.distanceTo(rc.cameraPoint)
    }

    protected fun cameraDistanceForTexture(rc: RenderContext, boundingSector: Sector) =
        if (activeAttributes.interiorImageSource != null || activeAttributes.outlineImageSource != null)
            cameraDistanceGeographic(rc, boundingSector) else 0.0

    protected fun sqrtCameraDistanceForTexture(cameraDistanceSq: Double) =
        if (activeAttributes.interiorImageSource != null || activeAttributes.outlineImageSource != null)
            sqrt(cameraDistanceSq) else 0.0

    protected open fun cameraDistanceSquared(rc: RenderContext, array: FloatArray, count: Int, stride: Int, offset: Vec3): Double {
        val cx = rc.cameraPoint.x - offset.x
        val cy = rc.cameraPoint.y - offset.y
        val cz = rc.cameraPoint.z - offset.z
        var minDistance2 = Double.POSITIVE_INFINITY
        for (idx in 0 until count step stride) {
            val px = array[idx]
            val py = array[idx + 1]
            val pz = array[idx + 2]
            val dx = px - cx
            val dy = py - cy
            val dz = pz - cz
            val distance2 = dx * dx + dy * dy + dz * dz
            if (minDistance2 > distance2) minDistance2 = distance2
        }
        return minDistance2
    }

    /**
     * Single-slot cache for [computeRepeatingTexCoordTransform]. Hits when a non-dynamic surface
     * shape's LoD bucket and texture identity match the previous call — typical for a static
     * surface shape rendered frame after frame without large camera moves. Misses on first call,
     * after a texture/LoD change, and on every call for 3D or dynamic shapes (the underlying
     * metersPerPixel varies continuously with camera distance and isn't rounded).
     */
    protected class TexCoordCache {
        var lastTexture: Texture? = null
        var lastLod: Int = Int.MIN_VALUE
        val cachedMatrix = Matrix3()
    }

    protected open fun computeRepeatingTexCoordTransform(
        rc: RenderContext, texture: Texture, cameraDistance: Double, result: Matrix3,
        cache: TexCoordCache? = null
    ): Int {
        var lod = 0
        val equatorialRadius = rc.globe.equatorialRadius
        var metersPerPixel = rc.pixelSizeAtDistance(cameraDistance)
        val useSurfaceLod = isSurfaceShape && !isDynamic && !rc.currentLayer.isDynamic
        if (useSurfaceLod) {
            // Round scale to nearest terrain LoD
            lod = computeNearestLoD(equatorialRadius, metersPerPixel)
            if (cache != null && cache.lastTexture === texture && cache.lastLod == lod) {
                result.copy(cache.cachedMatrix)
                return lod
            }
            metersPerPixel = computeLoDScale(equatorialRadius, lod)
        }
        val texCoordMatrix = result.setToIdentity()
        texCoordMatrix.setScale(1.0 / (texture.width * metersPerPixel), 1.0 / (texture.height * metersPerPixel))
        texCoordMatrix.multiplyByMatrix(texture.coordTransform)
        if (useSurfaceLod && cache != null) {
            cache.lastTexture = texture
            cache.lastLod = lod
            cache.cachedMatrix.copy(result)
        }
        return lod
    }

    protected open fun computeNearestLoD(equatorialRadius: Double, scale: Double) =
        log2(2.0 * PI * equatorialRadius / ZERO_LEVEL_PX / scale).roundToInt()

    protected open fun computeLoDScale(equatorialRadius: Double, lod: Int) =
        2.0 * PI * equatorialRadius / ZERO_LEVEL_PX / (1 shl lod)

    protected open fun computeVersion() = 31 * hashCode() + bufferDataVersion.hashCode()

    protected open fun checkTerrainState(rc: RenderContext) = with(currentBoundindData) {
        // Surface shapes store geographic (lat/lon) geometry rendered into terrain textures, so
        // neither vertical exaggeration nor the elevation timestamp affects their cached vertices.
        if (isSurfaceShape) return@with
        val ve = rc.globe.verticalExaggeration
        val timestamp = rc.elevationModelTimestamp
        // VE applies in Globe.geographicToCartesian to *every* altitude — including ABSOLUTE — so
        // any 3D shape must retessellate on VE change, not just terrain-dependent ones. The
        // elevation timestamp only moves the terrain surface, which absolute-altitude shapes
        // ignore.
        val isTerrainDependent = altitudeMode == AltitudeMode.CLAMP_TO_GROUND || altitudeMode == AltitudeMode.RELATIVE_TO_GROUND
        val veChanged = ve != lastVE
        val timestampChanged = isTerrainDependent && timestamp != lastTimestamp
        if (veChanged || timestampChanged) {
            resetGlobeState(rc.globeState)
            lastVE = ve
            lastTimestamp = timestamp
        }
    }

    protected open fun resetGlobeState(globeState: Globe.State?) {
        boundingData[globeState]?.let {
            it.boundingSector.setEmpty()
            it.boundingBox.setToUnitBox()
        }
    }

    protected open fun calcPoint(
        rc: RenderContext, latitude: Angle, longitude: Angle, altitude: Double,
        isAbsolute: Boolean = false, isExtrudedSkirt: Boolean = isExtrude
    ) {
        val baseAltitudeMode = if (isSurfaceShape) AltitudeMode.ABSOLUTE else altitudeMode
        val topAltitudeMode = if (isAbsolute) AltitudeMode.ABSOLUTE else baseAltitudeMode
        rc.geographicToCartesian(latitude, longitude, altitude, topAltitudeMode, point, useEM = true)
        if (isExtrudedSkirt && !isSurfaceShape) {
            if (altitude == baseAltitude) vertPoint.copy(point)
            else rc.geographicToCartesian(latitude, longitude, baseAltitude, baseAltitudeMode, vertPoint, useEM = true)
        }
    }

    /**
     * Whether [makeDrawable] should run at all, independent of geometry assembly — i.e. the shape
     * has something to draw (e.g. a [Path] needs at least two positions). Evaluated in [doRender]
     * before [prepareGeometry], so a degenerate shape skips assembly entirely. Default true;
     * subclasses override with their guard.
     */
    protected open fun shouldMakeDrawable(rc: RenderContext) = true

    protected abstract fun makeDrawable(rc: RenderContext)

    /**
     * [CLAMP_TO_GROUND_DEPTH_OFFSET] for non-surface clamp-to-ground vector geometry, else 0.0.
     * Disabled in pick mode so depth-readback position reconstruction ([PickedObject.cartesianPoint])
     * isn't skewed toward the camera.
     */
    protected fun clampToGroundDepthOffset(rc: RenderContext) =
        if (!isSurfaceShape && altitudeMode == AltitudeMode.CLAMP_TO_GROUND && !rc.isPickMode)
            CLAMP_TO_GROUND_DEPTH_OFFSET else 0.0
}
