package earth.worldwind.layer

import earth.worldwind.render.RenderContext
import earth.worldwind.render.Renderable
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.batch.BatchIndexes
import earth.worldwind.render.batch.quad.QuadCells
import earth.worldwind.render.batch.shape.ShapeCells
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.Label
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
     * Draws this layer's placemarks (icons, labels and leaders) and labels in batches, one per spatial cell:
     * per-placemark work is cached across frames and done on the GPU, quads sharing a texture are drawn with one draw call per cell, and
     * cells out of view are skipped without touching their placemarks, nor running their level-of-detail selectors.
     * Labels are drawn as icons, from their text images packed in an atlas shared by the window's layers. Batching
     * runs only in windows that draw the order-independent transparency pass ([earth.worldwind.WorldWind.isOitEnabled],
     * off by default, and [earth.worldwind.draw.GlCapabilities.isOitSupported]), which blends translucent icons, labels and leaders and
     * ones without the depth test; elsewhere every placemark and label is drawn individually. Placemarks drawn on top
     * of everything or without an image are always drawn individually, as are labels whose text image finds no room in
     * the atlas. A label is batched as a placemark's label is, and drawn individually in the same cases, or when drawn
     * on top of everything or with a depth offset of its own. Picking frames draw placemarks individually, only those
     * in cells that intersect the pick frustum. Each window, and each copy of a continuous 2D map, is batched on its
     * own. Off by default.
     *
     * A batched placemark keeps the outcome of its [earth.worldwind.shape.Placemark.LevelOfDetailSelector] and
     * attributes while their inputs hold (its position, camera distance within 2 %, highlight state, attribute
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
     * Groups this layer's static paths and polygons in spatial cells and skips every shape of a cell out of view
     * without touching it. Shapes in view keep the layer's order: the static, untextured ones of each cell are drawn
     * from shared buffers, one surface drawable per cell for surface shapes and a few drawables per cell for 3D ones,
     * instead of one or two drawables per shape. Like placemark batching, it runs only in windows that draw the
     * order-independent transparency pass, which blends translucent parts. 3D shapes without the depth test, or while
     * a shadow layer or a sightline is active, render on their own, as do textured shapes, surface shapes crossing the
     * antimeridian and a shape whose geometry keeps changing. A shape changed in place while its cell is out of view is
     * seen within a few frames. Dynamic shapes, and every shape of a dynamic layer, are not grouped. Picking renders
     * every shape on its own. Each window, and each copy of a continuous 2D map, is grouped on its own. Off by default.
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
        return renderables.set(index, renderable).also { onRemoved(it) }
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

    fun addRenderable(renderable: Renderable) { renderables.add(renderable) }

    fun addRenderable(index: Int, renderable: Renderable) {
        require(index in renderables.indices) {
            logMessage(ERROR, "RenderableLayer", "addRenderable", "invalidIndex")
        }
        renderables.add(index, renderable)
    }

    fun addAllRenderables(layer: RenderableLayer) {
        //renderables.ensureCapacity(layer.renderables.size)
        for (renderable in layer.renderables) renderables.add(renderable) // we know the contents of layer.renderables is valid
    }

    fun addAllRenderables(iterable: Iterable<Renderable>) { for (renderable in iterable) renderables.add(renderable) }

    fun removeRenderable(renderable: Renderable) = renderables.remove(renderable).also { if (it) onRemoved(renderable) }

    fun removeRenderable(index: Int): Renderable {
        require(index in renderables.indices) {
            logMessage(ERROR, "RenderableLayer", "removeRenderable", "invalidIndex")
        }
        return renderables.removeAt(index).also { onRemoved(it) }
    }

    fun removeAllRenderables(renderables: Iterable<Renderable>): Boolean {
        var removed = false
        for (renderable in renderables) removed = removed or removeRenderable(renderable)
        return removed
    }

    fun clearRenderables() {
        renderables.clear()
        placemarkIndexes?.clear()
        shapeIndexes?.clear()
    }

    /** Lets the batches let go of [renderable] now, rather than when its cell is next in view. */
    private fun onRemoved(renderable: Renderable) {
        if (renderable is Placemark || renderable is Label) placemarkIndexes?.remove(renderable as AbstractRenderable)
        else if (renderable is AbstractShape) shapeIndexes?.remove(renderable)
    }

    override fun iterator() = renderables.iterator()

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
        val isPick = rc.isPickMode
        if (isPick) {
            cells?.beginPick(rc)
            shapes?.beginPick(rc)
        } else {
            cells?.beginFrame(rc)
            shapes?.beginFrame(rc)
        }
        for (i in renderables.indices) {
            val renderable = renderables[i]
            try {
                if (cells != null && (renderable is Placemark || renderable is Label)) {
                    if (!renderable.isEnabled) {
                        // Kept hidden for a while, so toggling it does not lay its cell out again each time.
                        if (!isPick) cells.skip(rc, renderable)
                        continue
                    }
                    if (isPick) cells.pick(rc, renderable) else cells.render(rc, renderable)
                } else if (shapes != null && (renderable is Path || renderable is Polygon) && !renderable.isDynamic) {
                    if (!renderable.isEnabled) {
                        if (!isPick) shapes.skip(rc, renderable)
                        continue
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
        if (!isPick) {
            cells?.endFrame(rc)
            shapes?.endFrame(rc)
        }
    }
}