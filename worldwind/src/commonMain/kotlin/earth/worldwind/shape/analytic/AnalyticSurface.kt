package earth.worldwind.shape.analytic

import earth.worldwind.PickedObject
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.DrawableSurfaceTexture
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Matrix3
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.AbstractSurfaceRenderable
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Texture
import earth.worldwind.render.program.SurfaceTextureProgram
import earth.worldwind.shape.Path
import earth.worldwind.shape.PathType
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.logMessage
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_TEXTURE_2D
import earth.worldwind.util.kgl.GL_UNPACK_ALIGNMENT
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import kotlin.concurrent.Volatile
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * A grid of [values] drawn as a coloured surface over [sector]. Grid rows run from the sector's
 * north edge to its south edge and columns from its west edge to its east edge, so the value of
 * row `r`, column `c` is `values[r * width + c]`. Colours blend linearly between grid points.
 *
 * With [AltitudeMode.ABSOLUTE] a point lies at `altitude + verticalScale * value` above the
 * ellipsoid, with [AltitudeMode.RELATIVE_TO_GROUND] that far above the terrain; the surface
 * then casts a shadow on the terrain. With [AltitudeMode.CLAMP_TO_GROUND] the colours are draped
 * on the terrain and [altitude], [verticalScale] and the values are not used. A 2D globe always
 * drapes the colours.
 *
 * Assign a new [values] list to change the grid: changes made inside the list are not seen.
 * Grid points past the end of [values] are opaque black at the surface's [altitude]. The colours
 * become one texture, so [width] and [height] must not exceed the GPU's maximum texture size.
 */
open class AnalyticSurface @JvmOverloads constructor(
    sector: Sector = Sector(),
    var altitude: Double = 0.0,
    width: Int = DEFAULT_DIMENSION,
    height: Int = DEFAULT_DIMENSION,
    var values: List<GridPointAttributes> = emptyList(),
) : AbstractRenderable("Analytic Surface") {
    /** The grid's extent; its corners are grid points. Changes made in place are seen. */
    var sector = Sector(sector)
    var altitudeMode = AltitudeMode.ABSOLUTE
    /** Multiplies each grid point's value to give its height above [altitude]. */
    var verticalScale = 1.0
    /** Read every frame; changes made in place are seen. */
    var attributes = AnalyticSurfaceAttributes()
    /** Number of grid columns. */
    var width = width
        private set
    /** Number of grid rows. */
    var height = height
        private set

    /** The grid's sector as last built; meshes read it so that they match [altitudes]. */
    internal val gridSector = Sector()
    /** Per-point altitudes as last built, for raised modes. */
    internal var altitudes = DoubleArray(0)
        private set
    /** Maps sector texture coordinates (`t` from the south edge) onto the centres of the grid texels. */
    internal val texCoordMatrix = Matrix3()

    private var builtWidth = 0
    private var builtHeight = 0
    private var builtValues: List<GridPointAttributes>? = null
    private var builtAltitude = Double.NaN
    private var builtAltitudeMode: AltitudeMode? = null
    private var builtVerticalScale = Double.NaN
    private var colors = IntArray(0)
    private var colorVersion = 0
    /** Whether any grid colour lets the view through, so the raised surface must not write depth. */
    internal var hasTranslucentColors = false
        private set
    internal var meshes = emptyList<AnalyticSurfaceMesh>()
        private set
    private val colorKey = Any()
    private val shadowKey = Any()
    /** The last colour texture handed out, kept to put back in the cache if the cache let it go. */
    private var colorTexture: GridTexture? = null
    /** The last shadow texture handed out, as [colorTexture]. */
    private var shadowTexture: GridTexture? = null
    private val drapedSurface = GridSurface(isShadow = false)
    private val shadowSurface = GridSurface(isShadow = true).apply { isPickEnabled = false }
    private var drapedOutline: Path? = null

    init {
        setDimensions(width, height)
    }

    /** Sets the number of grid columns and rows, each at least two. */
    fun setDimensions(width: Int, height: Int) {
        require(width >= 2 && height >= 2) { "Grid dimensions must be at least 2 x 2" }
        require(width <= AnalyticSurfaceMesh.MAX_POSITIONS / 2) {
            "Grid width must not exceed ${AnalyticSurfaceMesh.MAX_POSITIONS / 2}"
        }
        this.width = width
        this.height = height
    }

    override fun doRender(rc: RenderContext) {
        if (sector.isEmpty) return
        updateGrid()

        val delegate = pickDelegate ?: this
        if (rc.globe.is2D || altitudeMode == AltitudeMode.CLAMP_TO_GROUND) {
            renderDraped(rc, delegate)
        } else {
            renderRaised(rc, delegate)
        }
    }

    /**
     * Colour texture of the grid, or of its shadow. One texture serves every version of the colours: new colours are
     * uploaded into it in place, so a frame still waiting to be drawn never holds a texture that a newer frame has
     * replaced. Each grid size has its own cache entry, so new dimensions leave the old texture to age out of the cache
     * instead of releasing it under a frame that still holds it. A texture the cache let go is put back: a frame that
     * still holds it makes it again from its pixels, and the cache then owns that GL texture again.
     */
    internal fun gridTexture(rc: RenderContext, isShadow: Boolean): Texture {
        val key = GridKey(if (isShadow) shadowKey else colorKey, width, height)
        val last = if (isShadow) shadowTexture else colorTexture
        val texture = rc.renderResourceCache[key] as? GridTexture
            ?: (last?.takeIf { it.width == width && it.height == height } ?: GridTexture(width, height))
                .also { rc.renderResourceCache.put(key, it, it.byteCount) }
        if (isShadow) shadowTexture = texture else colorTexture = texture
        if (texture.version != colorVersion) texture.update(gridRgba(isShadow), colorVersion)
        return texture
    }

    internal fun latitudeOf(row: Int) =
        gridSector.maxLatitude.inDegrees - row * gridSector.deltaLatitude.inDegrees / (builtHeight - 1)

    internal fun longitudeOf(column: Int) =
        gridSector.minLongitude.inDegrees + column * gridSector.deltaLongitude.inDegrees / (builtWidth - 1)

    private fun renderDraped(rc: RenderContext, delegate: Any) {
        if (attributes.isDrawInterior) {
            drapedSurface.pickDelegate = delegate
            drapedSurface.zOrder = zOrder
            drapedSurface.render(rc)
        }

        if (attributes.isDrawOutline) {
            val outline = drapedOutline ?: createDrapedOutline().also { drapedOutline = it }
            outline.pickDelegate = delegate
            outline.attributes.outlineColor.copy(attributes.outlineColor)
            outline.attributes.outlineWidth = attributes.outlineWidth
            outline.render(rc)
        }
    }

    private fun renderRaised(rc: RenderContext, delegate: Any) {
        if (attributes.isDrawShadow && !rc.isPickMode) {
            shadowSurface.zOrder = zOrder
            shadowSurface.render(rc)
        }

        if (!attributes.isDrawInterior && !attributes.isDrawOutline) return
        for (mesh in meshes) {
            mesh.pickDelegate = delegate
            mesh.altitudeMode = altitudeMode
            mesh.applyAttributes(attributes)
            mesh.render(rc)
        }
    }

    /** Rebuilds what the grid's state changes since the last frame invalidate. */
    internal fun updateGrid() {
        val isResized = width != builtWidth || height != builtHeight
        val isRecolored = isResized || values !== builtValues
        val isMoved = isRecolored || sector != gridSector || altitude != builtAltitude ||
            altitudeMode != builtAltitudeMode || verticalScale != builtVerticalScale
        if (!isMoved) return

        if (isResized) resizeGrid()
        if (isRecolored) recolorGrid()
        if (sector != gridSector) drapedOutline = null

        gridSector.copy(sector)
        builtAltitude = altitude
        builtAltitudeMode = altitudeMode
        builtVerticalScale = verticalScale
        altitudes = computeAltitudes()
        for (mesh in meshes) mesh.invalidate()
    }

    private fun resizeGrid() {
        builtWidth = width
        builtHeight = height
        meshes = createMeshes()
        drapedOutline = null

        // Sample texel centres at the sector's edges, so the colours match the grid points exactly.
        val w = width.toDouble()
        val h = height.toDouble()
        texCoordMatrix.set(
            (w - 1) / w, 0.0, 0.5 / w,
            0.0, -(h - 1) / h, (h - 0.5) / h,
            0.0, 0.0, 1.0
        )
    }

    private fun recolorGrid() {
        builtValues = values
        colors = IntArray(width * height) { values.getOrNull(it)?.color?.toColorInt() ?: DEFAULT_COLOR }
        hasTranslucentColors = colors.any { it ushr 24 != 0xFF }
        ++colorVersion
    }

    private fun computeAltitudes() = DoubleArray(width * height) {
        val value = values.getOrNull(it)?.value ?: 0.0
        altitude + if (value.isFinite()) verticalScale * value else 0.0
    }

    private fun createMeshes(): List<AnalyticSurfaceMesh> {
        val rowsPerMesh = AnalyticSurfaceMesh.MAX_POSITIONS / width
        val result = mutableListOf<AnalyticSurfaceMesh>()
        var firstRow = 0
        while (firstRow < height - 1) {
            val lastRow = minOf(firstRow + rowsPerMesh - 1, height - 1)
            result += AnalyticSurfaceMesh(this, firstRow, lastRow)
            firstRow = lastRow
        }
        return result
    }

    private fun createDrapedOutline(): Path {
        val border = mutableListOf<Position>()
        for (c in 0 until width) border += Position.fromDegrees(latitudeOf(0), longitudeOf(c), 0.0)
        for (r in 1 until height) border += Position.fromDegrees(latitudeOf(r), longitudeOf(width - 1), 0.0)
        for (c in width - 2 downTo 0) border += Position.fromDegrees(latitudeOf(height - 1), longitudeOf(c), 0.0)
        for (r in height - 2 downTo 0) border += Position.fromDegrees(latitudeOf(r), longitudeOf(0), 0.0)

        return Path(border, ShapeAttributes().apply { isDrawInterior = false }).apply {
            altitudeMode = AltitudeMode.CLAMP_TO_GROUND
            isFollowTerrain = true
            pathType = PathType.LINEAR
        }
    }

    /** Top-row-first RGBA bytes of the grid colours; the shadow keeps only their alpha. */
    internal fun gridRgba(isShadow: Boolean): ByteArray {
        val rgba = ByteArray(colors.size * 4)
        for (i in colors.indices) {
            val argb = colors[i]
            val k = i * 4
            if (!isShadow) {
                rgba[k] = (argb shr 16).toByte()
                rgba[k + 1] = (argb shr 8).toByte()
                rgba[k + 2] = argb.toByte()
            }
            rgba[k + 3] = (argb ushr 24).toByte()
        }
        return rgba
    }

    /** The cache key of one grid texture: its surface's colour or shadow key and the grid size. */
    private data class GridKey(val owner: Any, val width: Int, val height: Int)

    /**
     * One grid's colours, premultiplied, top row first. The render thread hands it new colours with [update]; the GL
     * thread uploads them in place the next time it binds the texture. It keeps its pixels, so the GL thread can always
     * make the texture again with them.
     */
    private class GridTexture(width: Int, height: Int) : Texture(width, height, GL_RGBA, GL_UNSIGNED_BYTE) {
        /** The colours to show, written on the render thread before [version]. */
        @Volatile
        private var pixels: ByteArray? = null
        /** The version of [pixels]: [AnalyticSurface]'s colour version, -1 before the first [update]. */
        @Volatile
        var version = -1
            private set
        /** The version in the GL texture; GL thread only. */
        private var uploadedVersion = -1

        init {
            generateMipmaps = false
            coordTransform.setToVerticalFlip()
        }

        /** Takes the colours of [version]. Render thread. */
        fun update(rgba: ByteArray, version: Int) {
            pixels = premultiply(rgba)
            this.version = version
        }

        override fun bindTexture(dc: DrawContext): Boolean {
            if (!super.bindTexture(dc) || isUploadFailed) return false
            // Read the version before the pixels: the render thread writes them the other way round, so the pixels are
            // at least that new, and a newer version than the one recorded only uploads them again.
            val version = version
            if (version != uploadedVersion) {
                val pixels = pixels ?: return true
                if (!upload(dc) { dc.gl.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, format, type, pixels) }) {
                    return false
                }
                uploadedVersion = version
            }
            return true
        }

        override fun allocTexImage(dc: DrawContext) {
            val version = version
            val pixels = pixels
            if (upload(dc) { dc.gl.texImage2D(GL_TEXTURE_2D, 0, format, width, height, 0, format, type, pixels) }) {
                uploadedVersion = if (pixels != null) version else -1
            }
        }

        /** Keeps the pixels, so a frame queued before the release makes the texture again with them. */
        override fun release(dc: DrawContext) {
            super.release(dc)
            uploadedVersion = -1
        }

        /** Runs an upload; a failed one is logged and fails the texture, so the frame draws on without it. */
        private inline fun upload(dc: DrawContext, block: () -> Unit): Boolean {
            dc.gl.pixelStorei(GL_UNPACK_ALIGNMENT, 1)
            return try {
                block()
                true
            } catch (e: Exception) {
                logMessage(ERROR, "AnalyticSurface", "upload", "Exception uploading the grid colours", e)
                onUploadFailed()
                false
            } finally {
                dc.gl.pixelStorei(GL_UNPACK_ALIGNMENT, 4)
            }
        }

        private companion object {
            /** The engine blends premultiplied colours. */
            fun premultiply(rgba: ByteArray): ByteArray {
                for (i in 0 until rgba.size / 4) {
                    val k = i * 4
                    val a = rgba[k + 3].toInt() and 0xFF
                    if (a == 0xFF) continue
                    rgba[k] = ((rgba[k].toInt() and 0xFF) * a / 255).toByte()
                    rgba[k + 1] = ((rgba[k + 1].toInt() and 0xFF) * a / 255).toByte()
                    rgba[k + 2] = ((rgba[k + 2].toInt() and 0xFF) * a / 255).toByte()
                }
                return rgba
            }
        }
    }

    /** The grid's colours, or its shadow, draped on the terrain over the grid's sector. */
    private inner class GridSurface(private val isShadow: Boolean) : AbstractSurfaceRenderable(Sector()) {
        private val terrainSector = Sector()

        override fun doRender(rc: RenderContext) {
            sector.copy(gridSector)
            terrainSector.copy(sector)
            if (!terrainSector.intersect(rc.terrain.sector) || !getExtent(rc).intersectsFrustum(rc.frustum)) return

            val texture = gridTexture(rc, isShadow)
            val opacity = if (rc.isPickMode) 1f else rc.currentLayer.opacity *
                if (isShadow) attributes.shadowOpacity else attributes.interiorOpacity
            val drawable = DrawableSurfaceTexture.obtain(rc.getDrawablePool(DrawableSurfaceTexture.KEY)).set(
                SurfaceTextureProgram.get(rc), sector, opacity, texture, texCoordMatrix, rc.globe.offset, terrainSector
            )
            rc.offerSurfaceDrawable(drawable, zOrder)

            if (rc.isPickMode) {
                val pickedObjectId = rc.nextPickedObjectId()
                PickedObject.identifierToUniqueColor(pickedObjectId, drawable.color)
                rc.offerPickedObject(PickedObject.fromRenderable(pickedObjectId, this, rc.currentLayer))
            }
        }
    }

    companion object {
        const val DEFAULT_DIMENSION = 10
        private val DEFAULT_COLOR = Color(0f, 0f, 0f, 1f).toColorInt()

        /** The smallest and largest of [values], skipping NaN, infinities and [missingDataSignal]; null if none is left. */
        @JvmStatic
        @JvmOverloads
        fun computeExtremeValues(values: DoubleArray, missingDataSignal: Double = Double.NaN): Pair<Double, Double>? {
            var min = Double.POSITIVE_INFINITY
            var max = Double.NEGATIVE_INFINITY
            for (value in values) {
                if (!value.isFinite() || value == missingDataSignal) continue
                if (value < min) min = value
                if (value > max) max = value
            }
            return if (min <= max) min to max else null
        }

        /**
         * A grid point coloured by where [value] lies between [minValue] and [maxValue]: its hue
         * eases from [minHue] to [maxHue], in degrees (240 is blue, 0 is red), and its colour
         * fades to transparent over the lowest tenth of the range.
         */
        @JvmStatic
        fun createColorGradientAttributes(
            value: Double, minValue: Double, maxValue: Double, minHue: Double, maxHue: Double
        ): GridPointAttributes {
            val hue = gradientHue(interpolationFactor(value, minValue, maxValue), minHue, maxHue)
            val alpha = interpolationFactor(value, minValue, minValue + (maxValue - minValue) * 0.1)
            return GridPointAttributes(value, Color(hueToArgb(hue, alpha)))
        }

        /**
         * Grid points coloured as [createColorGradientAttributes] does. NaN, infinite and [missingDataSignal]
         * values become [minValue], so they are transparent and lie at the bottom of the range.
         */
        @JvmStatic
        @JvmOverloads
        fun createColorGradientValues(
            values: DoubleArray, minValue: Double, maxValue: Double, minHue: Double, maxHue: Double,
            missingDataSignal: Double = Double.NaN
        ) = values.map {
            val value = if (!it.isFinite() || it == missingDataSignal) minValue else it
            createColorGradientAttributes(value, minValue, maxValue, minHue, maxHue)
        }
    }
}
