package earth.worldwind.frame

import earth.worldwind.PickedObjectList
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.GpuUploadLimits
import earth.worldwind.draw.GroundOverlaySurface
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.Line
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Vec3
import earth.worldwind.geom.Viewport
import earth.worldwind.layer.shadow.ShadowState
import earth.worldwind.render.GpuUpload
import earth.worldwind.render.program.DepthToColorProgram
import earth.worldwind.render.program.SurfaceOverlayProgram
import earth.worldwind.util.Pool
import kotlinx.coroutines.CompletableDeferred
import kotlin.jvm.JvmStatic

open class Frame {
    val viewport = Viewport()
    val projection = Matrix4()
    val modelview = Matrix4()
    /**
     * World-space (Cartesian) unit vector pointing toward the light source. Captured from
     * [earth.worldwind.render.RenderContext.lightDirection] at the end of the frame's render
     * phase (after layers, including AtmosphereLayer, have had a chance to override it) and
     * propagated to [earth.worldwind.draw.DrawContext.lightDirection] for the draw phase.
     */
    val lightDirection = Vec3(0.0, 0.0, 1.0)
    /**
     * Per-frame snapshot of the cascaded shadow-map state. Pre-allocated and owned by this
     * Frame: on Android, render runs on the main thread and draw on the GL thread, so we
     * cannot share [earth.worldwind.layer.shadow.ShadowLayer]'s in-place-mutated scratch instance by reference -
     * [ShadowState.copyFrom] populates this snapshot at the end of render. Valid only when
     * [hasShadowState] is `true`.
     */
    val shadowState: ShadowState = ShadowState()
    /** `true` when [earth.worldwind.layer.shadow.ShadowLayer] populated [shadowState] this frame. */
    var hasShadowState: Boolean = false
    /** Mirrors [earth.worldwind.render.RenderContext.hasGroundCoverageMask] for the draw phase. */
    var hasGroundCoverageMask: Boolean = false
    /** Snapshot of [earth.worldwind.render.RenderContext.groundCoverageRegions]; each entry
     *  is a sector copy so the GL thread reads stable values across the render/draw split. */
    val groundCoverageRegions = mutableListOf<earth.worldwind.geom.Sector>()
    /** Mesh drawables registered for surface-shape draping; references into [drawableQueue],
     *  valid until [recycle]. */
    val groundOverlaySurfaces = mutableListOf<GroundOverlaySurface>()
    /** Draping program, allocated only on frames that have overlay surfaces. */
    var surfaceOverlayProgram: SurfaceOverlayProgram? = null
    /** Composite program of the order-independent transparency pass; non-null only when the frame has one. */
    internal var oitProgram: earth.worldwind.render.program.OitCompositeProgram? = null
    /** View distance that scales the OIT weight. */
    internal var oitReferenceDistance = 0.0
//    val infiniteProjection = Matrix4()
    val uploadQueue = UploadQueue()
    /** Uploads the render phase asked to run ahead of drawing; see [earth.worldwind.draw.GpuUploadScheduler]. */
    val gpuUploads = ArrayList<GpuUpload>()
    /** Limits on the GPU upload budget for this frame's drawing. */
    var uploadLimits = GpuUploadLimits()
    val drawableQueue = DrawableQueue()
    val drawableTerrain = DrawableQueue()
    var pickedObjects: PickedObjectList? = null
    var pickDeferred: CompletableDeferred<PickedObjectList>? = null
    var pickViewport: Viewport? = null
    var pickPoint: Vec2? = null
    var pickRay: Line? = null
    var depthToColorProgram: DepthToColorProgram? = null
    var isPickMode = false
    private var pool: Pool<Frame>? = null

    companion object {
        @JvmStatic
        fun obtain(pool: Pool<Frame>): Frame {
            val instance = pool.acquire() ?: Frame()  // get an instance from the pool
            instance.pool = pool
            return instance
        }
    }

    open fun recycle() {
        viewport.setEmpty()
        projection.setToIdentity()
        modelview.setToIdentity()
        lightDirection.set(0.0, 0.0, 1.0)
        hasShadowState = false
        hasGroundCoverageMask = false
        groundCoverageRegions.clear()
        groundOverlaySurfaces.clear()
        surfaceOverlayProgram = null
        oitProgram = null
        oitReferenceDistance = 0.0
//        infiniteProjection.setToIdentity()
        uploadQueue.clearUploads()
        gpuUploads.clear()
        drawableQueue.clearDrawables()
        drawableTerrain.clearDrawables()
        pickedObjects?.let { pickDeferred?.complete(it) } // Complete deferred pick if available
        pickedObjects = null
        pickDeferred = null
        pickViewport = null
        pickPoint = null
        pickRay = null
        depthToColorProgram = null
        isPickMode = false
        pool?.release(this) // return this instance to the pool
        pool = null
    }
}