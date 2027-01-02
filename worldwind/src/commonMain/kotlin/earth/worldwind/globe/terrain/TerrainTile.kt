package earth.worldwind.globe.terrain

import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.render.RenderContext
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.util.Level
import earth.worldwind.util.NumericArray
import earth.worldwind.util.Tile
import earth.worldwind.util.kgl.GL_ARRAY_BUFFER
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Represents a portion of a globe's terrain. Applications typically do not interact directly with this class.
 */
open class TerrainTile(sector: Sector, level: Level, row: Int, column: Int): Tile(sector, level, row, column) {
    val origin = Vec3()
    val points by lazy { FloatArray((level.tileWidth + 2) * (level.tileHeight + 2) * 3) }
    /**
     * Tile-local bounds of [points] incl. skirt border (minX, maxX, minY, maxY, minZ, maxZ),
     * refreshed with the point grid. Lets [BasicTerrain.intersect] reject tiles without walking
     * their triangle strip. Unbounded until the first [prepare] so the tile is never wrongly rejected.
     */
    val localBounds = floatArrayOf(
        -Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, Float.MAX_VALUE
    )
    protected val normals by lazy { FloatArray((level.tileWidth + 2) * (level.tileHeight + 2) * 3) }
    protected val heights by lazy { FloatArray( (level.tileWidth + 2) * (level.tileHeight + 2)) }
    protected val heightGrid by lazy { FloatArray( level.tileWidth * level.tileHeight) }
    /**
     * Ground one grid cell outside the tile and under its interior, in the layout of [points]: the ring is what the
     * neighbours stand on, and relief shading reads the whole grid.
     */
    protected val outerHeights by lazy { FloatArray((level.tileWidth + 2) * (level.tileHeight + 2)) }
    /**
     * Elevation the skirt vertices are first placed at; [hangSkirt] keeps only their direction from the edge.
     */
    protected val minTerrainElevation = -Short.MAX_VALUE.toFloat()
    /**
     * Depth of the skirt, which hides the cracks between this tile and its neighbours, in grid cells of this tile.
     * Set by the tessellator from [BasicTessellator.skirtDepth].
     */
    var skirtDepth = DEFAULT_SKIRT_DEPTH
    protected var preparedSkirtDepth = Double.NaN
    protected var heightTimestamp = 0L
    protected var globeVE = 0.0
    protected var globeState: Globe.State? = null
    protected var globeOffset: Globe.Offset? = null
    var sortOrder = 0.0
        protected set
    // Stable per-tile keys so the cached BufferObject is reused; re-uploads go via version bump.
    private val pointBufferKey = "TerrainTile.points.$tileKey"
    private val heightBufferKey = "TerrainTile.heights.$tileKey"
    private val normalBufferKey = "TerrainTile.normals.$tileKey"
    private var pointBufferVersion = 0
    private var heightBufferVersion = 0
    private var normalBufferVersion = 0
    // Recomputed lazily on the next getNormalBuffer after the point grid changes.
    private var normalsDirty = true

    public override val heightLimits get() = super.heightLimits

    open fun prepare(rc: RenderContext) {
        val globe = rc.globe
        val tileWidth = level.tileWidth
        val tileHeight = level.tileHeight
        val timestamp = rc.elevationModelTimestamp
        if (timestamp != heightTimestamp) {
            heightGrid.fill(0f)
            globe.getElevationGrid(sector, tileWidth, tileHeight, heightGrid)
            // Calculate height vertex buffer from height grid
            for (r in 0 until level.tileHeight) for (c in 0 until level.tileWidth) {
                heights[(r + 1) * (level.tileWidth + 2) + c + 1] = heightGrid[r * level.tileWidth + c]
            }
            if (rc.globe.is2D) {
                heightGrid.fill(0f) // Do not show terrain in 2D, but keep height values in vertex for heatmap
                outerHeights.fill(0f)
                calcHeightLimits(globe) // Force calculate height limits for heatmap
            } else getOuterElevationGrid(globe)
            updateHeightBufferKey()
        }
        val ve = rc.globe.verticalExaggeration
        val state = rc.globeState
        val offset = rc.globe.offset
        if (timestamp != heightTimestamp || ve != globeVE || state != globeState || offset != globeOffset
            || skirtDepth != preparedSkirtDepth) {
            val rowStride = (tileWidth + 2) * 3
            globe.geographicToCartesian(sector.centroidLatitude, sector.centroidLongitude, 0.0, origin)
            globe.geographicToCartesianGrid(
                sector, tileWidth, tileHeight, heightGrid, origin, points, rowStride + 3, rowStride
            )
            globe.geographicToCartesianBorder(
                sector, tileWidth + 2, tileHeight + 2, minTerrainElevation, origin, points
            )
            hangSkirt(globe)
            computeLocalBounds()
            updatePointBufferKey()
            normalsDirty = true
        }
        heightTimestamp = timestamp
        globeVE = ve
        globeState = state
        globeOffset = offset
        preparedSkirtDepth = skirtDepth
        sortOrder = drawSortOrder(rc)
    }

    fun getHeightBuffer(rc: RenderContext) : BufferObject {
        val buffer = rc.getBufferObject(heightBufferKey) { BufferObject(GL_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(heightBufferKey, heightBufferVersion) { NumericArray.Floats(heights) }
        return buffer
    }

    fun getPointBuffer(rc: RenderContext) : BufferObject {
        val buffer = rc.getBufferObject(pointBufferKey) { BufferObject(GL_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(pointBufferKey, pointBufferVersion) { NumericArray.Floats(points) }
        return buffer
    }

    /**
     * Smooth per-vertex terrain normals for relief shading, derived from the Cartesian point
     * grid by clamped central differences. The skirt ring copies its interior edge normal so
     * skirt walls shade like the rim. Computed lazily on first request after a point update.
     */
    fun getNormalBuffer(rc: RenderContext) : BufferObject {
        if (normalsDirty) {
            computeNormals(rc.globe)
            normalsDirty = false
            updateNormalBufferKey()
        }
        val buffer = rc.getBufferObject(normalBufferKey) { BufferObject(GL_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(normalBufferKey, normalBufferVersion) { NumericArray.Floats(normals) }
        return buffer
    }

    protected open fun computeLocalBounds() {
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var minZ = Float.MAX_VALUE
        var maxZ = -Float.MAX_VALUE
        var i = 0
        while (i < points.size) {
            val x = points[i]
            val y = points[i + 1]
            val z = points[i + 2]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            if (z < minZ) minZ = z
            if (z > maxZ) maxZ = z
            i += 3
        }
        localBounds[0] = minX
        localBounds[1] = maxX
        localBounds[2] = minY
        localBounds[3] = maxY
        localBounds[4] = minZ
        localBounds[5] = maxZ
    }

    protected open fun computeNormals(globe: Globe) {
        val w = level.tileWidth
        val h = level.tileHeight
        val cols = w + 2
        val rows = h + 2
        // One-cell-expanded grid: central differences everywhere, and same-level neighbours sample identical edge points (no seams).
        // Transient scratch - normals recompute only on elevation / globe-state changes.
        val expPoints = FloatArray(rows * cols * 3)
        // 2D globes render a flat mesh (prepare zeroes the outer heights) - normals stay flat too.
        globe.geographicToCartesianGrid(outerSector(), rows, cols, outerHeights, origin, expPoints)
        // Interior vertices occupy rows 1..h, cols 1..w; the surrounding ring is the skirt.
        for (r in 1..h) for (c in 1..w) {
            val vi = r * cols + c
            val e = (r * cols + c + 1) * 3
            val ww = (r * cols + c - 1) * 3
            val n = ((r + 1) * cols + c) * 3
            val s = ((r - 1) * cols + c) * 3
            val ax = expPoints[e] - expPoints[ww]
            val ay = expPoints[e + 1] - expPoints[ww + 1]
            val az = expPoints[e + 2] - expPoints[ww + 2]
            val bx = expPoints[n] - expPoints[s]
            val by = expPoints[n + 1] - expPoints[s + 1]
            val bz = expPoints[n + 2] - expPoints[s + 2]
            var nx = (ay * bz - az * by).toDouble()
            var ny = (az * bx - ax * bz).toDouble()
            var nz = (ax * by - ay * bx).toDouble()
            // Orient outward: the absolute vertex position (origin + point) is the up reference.
            val px = origin.x + expPoints[vi * 3]
            val py = origin.y + expPoints[vi * 3 + 1]
            val pz = origin.z + expPoints[vi * 3 + 2]
            if (nx * px + ny * py + nz * pz < 0.0) { nx = -nx; ny = -ny; nz = -nz }
            var len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len > 0.0) {
                normals[vi * 3] = (nx / len).toFloat()
                normals[vi * 3 + 1] = (ny / len).toFloat()
                normals[vi * 3 + 2] = (nz / len).toFloat()
            } else {
                // Degenerate cell (pole pinch) - fall back to the radial up.
                len = sqrt(px * px + py * py + pz * pz)
                normals[vi * 3] = if (len > 0.0) (px / len).toFloat() else 0f
                normals[vi * 3 + 1] = if (len > 0.0) (py / len).toFloat() else 0f
                normals[vi * 3 + 2] = if (len > 0.0) (pz / len).toFloat() else 1f
            }
        }
        // Skirt ring copies the nearest interior normal.
        for (c in 0 until cols) {
            val ci = c.coerceIn(1, w)
            copyNormal(c, cols + ci)
            copyNormal((h + 1) * cols + c, h * cols + ci)
        }
        for (r in 0 until h + 2) {
            val ri = r.coerceIn(1, h)
            copyNormal(r * cols, ri * cols + 1)
            copyNormal(r * cols + w + 1, ri * cols + w)
        }
    }

    /**
     * Hangs each skirt vertex under its edge vertex, [skirtDepth] grid cells below the lower of the edge and the
     * ground one cell outside, vertically exaggerated as the terrain is. A neighbour with no elevation there is then
     * covered, and a coarser neighbour up to two levels apart is on slopes up to 45 degrees.
     */
    protected open fun hangSkirt(globe: Globe) {
        val w = level.tileWidth
        val h = level.tileHeight
        val cols = w + 2
        val cell = sector.deltaLatitude.inRadians * globe.equatorialRadius / (h - 1)
        val depth = skirtDepth * cell
        val ve = globe.verticalExaggeration
        for (r in 0..h + 1) {
            val step = if (r == 0 || r == h + 1) 1 else w + 1
            for (c in 0..w + 1 step step) {
                val edgeRow = r.coerceIn(1, h)
                val edgeCol = c.coerceIn(1, w)
                val ground = heightGrid[(edgeRow - 1) * w + edgeCol - 1]
                val length = ve * (ground - min(ground, outerHeights[r * cols + c]) + depth)
                hangSkirtVertex(r * cols + c, edgeRow * cols + edgeCol, length)
            }
        }
    }

    private fun hangSkirtVertex(skirt: Int, edge: Int, length: Double) {
        val s = skirt * 3
        val e = edge * 3
        val dx = (points[s] - points[e]).toDouble()
        val dy = (points[s + 1] - points[e + 1]).toDouble()
        val dz = (points[s + 2] - points[e + 2]).toDouble()
        val len = sqrt(dx * dx + dy * dy + dz * dz)
        if (len == 0.0) return
        val scale = length / len
        points[s] = (points[e] + dx * scale).toFloat()
        points[s + 1] = (points[e + 1] + dy * scale).toFloat()
        points[s + 2] = (points[e + 2] + dz * scale).toFloat()
    }

    /** The tile's sector grown by one grid cell on each side, as [outerHeights] samples it. */
    protected fun outerSector(): Sector {
        val dLat = sector.deltaLatitude.inDegrees / (level.tileHeight - 1)
        val dLon = sector.deltaLongitude.inDegrees / (level.tileWidth - 1)
        // Raw constructor - Sector.set clamps max lat/lon, which would skew the whole grid's spacing.
        return Sector(
            fromDegrees(sector.minLatitude.inDegrees - dLat), fromDegrees(sector.maxLatitude.inDegrees + dLat),
            fromDegrees(sector.minLongitude.inDegrees - dLon), fromDegrees(sector.maxLongitude.inDegrees + dLon),
        )
    }

    protected open fun getOuterElevationGrid(globe: Globe) {
        val cols = level.tileWidth + 2
        val rows = level.tileHeight + 2
        val expandedSector = outerSector()
        val minLon = expandedSector.minLongitude.inDegrees
        val maxLon = expandedSector.maxLongitude.inDegrees
        globe.getElevationGrid(expandedSector, cols, rows, outerHeights)
        // Ring columns past the antimeridian read no coverage - re-fetch them wrapped.
        if (minLon < -180.0) patchWrappedColumn(globe, expandedSector, outerHeights, minLon + 360.0, 0)
        if (maxLon > 180.0) patchWrappedColumn(globe, expandedSector, outerHeights, maxLon - 360.0, cols - 1)
        // A ring row past a pole keeps height 0 - only the degenerate pole-edge vertices see it.
    }

    private fun copyNormal(dst: Int, src: Int) {
        normals[dst * 3] = normals[src * 3]
        normals[dst * 3 + 1] = normals[src * 3 + 1]
        normals[dst * 3 + 2] = normals[src * 3 + 2]
    }

    /** Re-fetches one expanded-grid ring column at its antimeridian-wrapped longitude. */
    private fun patchWrappedColumn(
        globe: Globe, expandedSector: Sector, expHeights: FloatArray, lonDegrees: Double, col: Int
    ) {
        val cols = level.tileWidth + 2
        val rows = level.tileHeight + 2
        val dLon = sector.deltaLongitude.inDegrees / (level.tileWidth - 1)
        // Two-column strip inside [-180, 180] whose west or east column lands on the wrapped longitude.
        val stripMin = if (lonDegrees + dLon <= 180.0) lonDegrees else lonDegrees - dLon
        val stripCol = if (stripMin == lonDegrees) 0 else 1
        val strip = Sector(
            expandedSector.minLatitude, expandedSector.maxLatitude,
            fromDegrees(stripMin), fromDegrees(stripMin + dLon),
        )
        val stripHeights = FloatArray(rows * 2)
        globe.getElevationGrid(strip, 2, rows, stripHeights)
        for (r in 0 until rows) expHeights[r * cols + col] = stripHeights[r * 2 + stripCol]
    }

    protected open fun updateHeightBufferKey() {
        heightBufferVersion = (++bufferSequence).toInt()
    }

    protected open fun updatePointBufferKey() {
        pointBufferVersion = (++bufferSequence).toInt()
    }

    protected open fun updateNormalBufferKey() {
        normalBufferVersion = (++bufferSequence).toInt()
    }

    companion object {
        /** Skirt depth in grid cells that hid every crack in tests on steep slopes and in cities. */
        const val DEFAULT_SKIRT_DEPTH = 4.0
        // Global monotonic counter — a re-created tile's first upload still beats its predecessor's cached version.
        private var bufferSequence = 0L
    }
}