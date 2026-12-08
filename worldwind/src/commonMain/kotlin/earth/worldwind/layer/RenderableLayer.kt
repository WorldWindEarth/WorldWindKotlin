package earth.worldwind.layer

import earth.worldwind.render.RenderContext
import earth.worldwind.render.Renderable
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.batch.BatchIndexes
import earth.worldwind.render.batch.quad.QuadCells
import earth.worldwind.render.batch.shape.ShapeCells
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.Path
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.Polygon
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.logMessage
import kotlin.jvm.JvmOverloads

open class RenderableLayer @JvmOverloads constructor(displayName: String? = null): AbstractLayer(displayName), Iterable<Renderable> {
    protected val renderables = mutableListOf<Renderable>()
    val count get() = renderables.size
    /**
     * Changes with every change of [renderables] through this class's methods: a picking frame picks cell by cell only
     * from the renderables of the drawn frame it follows (see [doRender]). Subclasses that change [renderables]
     * directly should call [onRenderablesChanged].
     */
    private var renderablesVersion = 0L
    /**
     * Draws this layer's placemarks (icons and leaders) in batches, one per spatial cell: per-placemark work is cached
     * across frames and done on the GPU, quads sharing a texture are drawn with one draw call per cell, and cells out of
     * view are skipped without touching their placemarks, nor running their level-of-detail selectors. Batching runs
     * only in windows that draw the order-independent transparency pass ([earth.worldwind.WorldWind.isOitEnabled], off
     * by default, and [earth.worldwind.draw.GlCapabilities.isOitSupported]), which blends translucent icons and leaders
     * and ones without the depth test; elsewhere every placemark is drawn individually. Placemarks drawn on top of
     * everything or without an image are always drawn individually. Labels are not batched: a batched placemark draws
     * its label individually, in front of its batched icon, and standalone labels are drawn individually.
     * Picking frames pick placemarks only in cells that intersect the pick frustum: from the batch that drew them in
     * the last drawn frame, in pick colors, without the textures and buffers of the individual path; those drawn
     * individually, or whose label was drawn, are picked individually. A picking frame that directly follows a drawn
     * frame of its window, with no renderable added or removed since, goes cell by cell over what that frame drew,
     * without visiting the placemarks of other cells; it picks what that frame showed, so a renderable added since is
     * not picked. Each window, and each copy of a continuous 2D
     * map, is batched on its own. Off by default.
     *
     * A batched placemark keeps the outcome of its [earth.worldwind.shape.Placemark.LevelOfDetailSelector] and
     * attributes while their inputs hold (its position, camera distance within 25 %, highlight state, attribute
     * objects, and the content of the placemark and its attributes), and evaluates them again at least every 4th frame
     * its cell is in view. Changes made in place that these inputs do not show, such as a selector reading state of its
     * own, may thus show up to 4 frames late, and on a map that draws on demand only once a frame is drawn.
     */
    var isPlacemarkBatching = false
        set(value) {
            field = value
            if (!value) {
                placemarkIndexes?.clear()
                placemarkIndexes = null
            }
        }
    private var placemarkIndexes: BatchIndexes<AbstractRenderable, QuadCells>? = null
    /**
     * Draws batched placemarks' icons from an atlas of icon images shared by the window's layers, once each image is
     * copied there, so icons of different images share a draw call per cell and atlas page. An icon is drawn from its
     * own texture while its image is not in the atlas yet, and when its image is larger than 256 pixels on either side
     * or finds no room. Applies only with [isPlacemarkBatching]. On by default.
     */
    var isIconAtlas = true
    /**
     * Groups this layer's static paths and polygons in spatial cells and skips every shape of a cell out of view
     * without touching it. Shapes in view keep the layer's order: the static, untextured ones of each cell are drawn
     * from shared buffers, one surface drawable per cell for surface shapes and a few drawables per cell for 3D ones,
     * instead of one or two drawables per shape. Like placemark batching, it runs only in windows that draw the
     * order-independent transparency pass, which blends translucent parts. 3D shapes without the depth test, or while
     * a shadow layer or a sightline is active, render on their own, as do textured shapes, surface shapes crossing the
     * antimeridian and a shape whose geometry keeps changing. A shape changed in place while its cell is out of view is
     * seen within a few frames. Dynamic shapes, and every shape of a dynamic layer, are not grouped. Picking frames
     * pick shapes only in cells that intersect the pick frustum: from the buffers that drew them in the last drawn
     * frame, in pick colors, without the drawables and buffers of the individual path; those drawn on their own, or
     * changed since, are picked on their own. Each window, and each copy of a continuous 2D map, is grouped on its own.
     * Off by default.
     */
    var isShapeBatching = false
        set(value) {
            field = value
            if (!value) {
                shapeIndexes?.clear()
                shapeIndexes = null
            }
        }
    private var shapeIndexes: BatchIndexes<AbstractShape, ShapeCells>? = null

    constructor(layer: RenderableLayer): this(layer.displayName) { addAllRenderables(layer) }

    constructor(renderables: Iterable<Renderable>): this() { addAllRenderables(renderables) }

    fun isEmpty() = renderables.isEmpty()

    fun getRenderable(index: Int): Renderable {
        require(index in renderables.indices) {
            logMessage(ERROR, "RenderableLayer", "getRenderable", "invalidIndex")
        }
        return renderables[index]
    }

    fun getRenderablesByDisplayName(name: String): List<Renderable> {
        return renderables.filter { it.displayName?.contains(name, ignoreCase = true) == true }
    }

    fun setRenderable(index: Int, renderable: Renderable): Renderable {
        require(index in renderables.indices) {
            logMessage(ERROR, "RenderableLayer", "setRenderable", "invalidIndex")
        }
        return renderables.set(index, renderable).also { onRenderablesChanged(); onRemoved(it) }
    }

    fun indexOfRenderable(renderable: Renderable) = renderables.indexOf(renderable)

    fun indexOfRenderableNamed(name: String): Int {
        for (idx in renderables.indices) if (name == renderables[idx].displayName) return idx
        return -1
    }

    fun indexOfRenderableWithProperty(key: Any, value: Any): Int {
        for (idx in renderables.indices) {
            val renderable = renderables[idx]
            if (renderable.hasUserProperty(key) && value == renderable.getUserProperty(key)) return idx
        }
        return -1
    }

    fun addRenderable(renderable: Renderable) {
        renderables.add(renderable)
        onRenderablesChanged()
    }

    /** Notes a change of [renderables] made directly by a subclass (see [renderablesVersion]). */
    protected fun onRenderablesChanged() { renderablesVersion++ }

    fun addRenderable(index: Int, renderable: Renderable) {
        require(index in renderables.indices) {
            logMessage(ERROR, "RenderableLayer", "addRenderable", "invalidIndex")
        }
        renderables.add(index, renderable)
        onRenderablesChanged()
    }

    fun addAllRenderables(layer: RenderableLayer) {
        //renderables.ensureCapacity(layer.renderables.size)
        for (renderable in layer.renderables) renderables.add(renderable) // we know the contents of layer.renderables is valid
        onRenderablesChanged()
    }

    fun addAllRenderables(iterable: Iterable<Renderable>) {
        for (renderable in iterable) renderables.add(renderable)
        onRenderablesChanged()
    }

    fun removeRenderable(renderable: Renderable) = renderables.remove(renderable).also {
        if (it) {
            onRenderablesChanged()
            onRemoved(renderable)
        }
    }

    fun removeRenderable(index: Int): Renderable {
        require(index in renderables.indices) {
            logMessage(ERROR, "RenderableLayer", "removeRenderable", "invalidIndex")
        }
        return renderables.removeAt(index).also { onRenderablesChanged(); onRemoved(it) }
    }

    fun removeAllRenderables(renderables: Iterable<Renderable>): Boolean {
        var removed = false
        for (renderable in renderables) removed = removed or removeRenderable(renderable)
        return removed
    }

    fun clearRenderables() {
        renderables.clear()
        onRenderablesChanged()
        placemarkIndexes?.clear()
        shapeIndexes?.clear()
    }

    /**
     * Lets the batches let go of [renderable] now, rather than when its cell is next in view: unless it is still in the
     * layer, set over itself or listed more than once, where letting go would only lay its cell out again.
     */
    private fun onRemoved(renderable: Renderable) {
        if (placemarkIndexes == null && shapeIndexes == null || renderable in renderables) return
        if (renderable is Placemark) placemarkIndexes?.remove(renderable)
        else if (renderable is AbstractShape) shapeIndexes?.remove(renderable)
    }

    override fun iterator() = renderables.iterator()

    /** Renders, picks or skips one renderable, through the batch indexes when they take it. */
    private fun renderOne(
        rc: RenderContext, renderable: Renderable, cells: QuadCells?, shapes: ShapeCells?, isPick: Boolean
    ) {
        try {
            if (cells != null && renderable is Placemark) {
                if (!renderable.isEnabled) {
                    // Kept hidden for a while, so toggling it does not lay its cell out again each time.
                    if (!isPick) cells.skip(rc, renderable)
                    return
                }
                if (isPick) cells.pick(rc, renderable) else cells.render(rc, renderable)
            } else if (shapes != null && (renderable is Path || renderable is Polygon) && !renderable.isDynamic) {
                if (!renderable.isEnabled) {
                    if (!isPick) shapes.skip(rc, renderable)
                    return
                }
                if (isPick) shapes.pick(rc, renderable) else shapes.render(rc, renderable)
            } else renderable.render(rc)
        } catch (e: Exception) {
            logMessage(
                ERROR, "RenderableLayer", "doRender",
                "Exception while rendering shape '${renderable.displayName}'", e
            )
            // Keep going. Draw the remaining renderables.
        }
    }

    override fun doRender(rc: RenderContext) {
        // Batches blend what is translucent in the OIT pass: without one, everything draws individually. A window that
        // stops batching drops its indexes after a while (see BatchIndexes).
        val canBatch = rc.isOitAvailable
        val cells = if (isPlacemarkBatching && canBatch) {
            (placemarkIndexes ?: BatchIndexes(::QuadCells).also { placemarkIndexes = it }).indexFor(rc)
        } else null
        val shapes = if (isShapeBatching && canBatch && !isDynamic) {
            (shapeIndexes ?: BatchIndexes(::ShapeCells).also { shapeIndexes = it }).indexFor(rc)
        } else null
        cells?.isIconAtlasEnabled = isIconAtlas
        val isPick = rc.isPickMode
        if (isPick) {
            cells?.beginPick(rc)
            shapes?.beginPick(rc)
        } else {
            cells?.beginFrame(rc)
            shapes?.beginFrame(rc)
            // What a picking frame that follows this frame must pick itself: see QuadCells.pickRest.
            cells?.let {
                it.pickRest.clear()
                it.pickRestFrame = rc.drawnFrameNumber
                it.pickRestVersion = renderablesVersion
            }
        }
        val isPickOfDrawn = isPick && cells != null && cells.pickRestVersion == renderablesVersion &&
                cells.isPickOf(rc, cells.pickRestFrame)
        if (isPickOfDrawn && cells != null) {
            // Cell by cell: the placemarks the cells drew, then everything else the drawn frame rendered.
            cells.pickDrawn(rc)
            val rest = cells.pickRest
            for (i in rest.indices) renderOne(rc, rest[i], cells, shapes, true)
        } else for (i in renderables.indices) {
            val renderable = renderables[i]
            if (!isPick && cells != null && renderable !is Placemark) cells.pickRest.add(renderable)
            renderOne(rc, renderable, cells, shapes, isPick)
        }
        if (isPick) {
            cells?.endPick(rc)
            shapes?.endPick(rc)
        } else {
            cells?.endFrame(rc)
            shapes?.endFrame(rc)
        }
    }
}