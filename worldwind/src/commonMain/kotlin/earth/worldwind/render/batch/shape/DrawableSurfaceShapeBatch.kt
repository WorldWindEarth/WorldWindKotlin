package earth.worldwind.render.batch.shape

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.DrawShapeState
import earth.worldwind.draw.DrawableSurfaceShape
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Sector
import earth.worldwind.render.Color
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.render.program.TriangleShaderProgram
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.GL_FLOAT
import earth.worldwind.util.kgl.GL_TRIANGLES
import earth.worldwind.util.kgl.GL_UNSIGNED_INT

/**
 * The surface paths and polygons of one spatial cell, drawn into terrain tile textures from two shared buffers, one of
 * fill triangles and one of line vertices, instead of one drawable with its own buffers per shape. Each run is a range
 * of one buffer with its own color, opacity and line width, drawn in the order the runs were added, so the shapes keep
 * their order; a run whose sector misses the tile is skipped, as a shape of its own would be.
 *
 * Fills use the polygon vertex format (stride [FILL_STRIDE] bytes, texture coordinates at 12) and lines the surface
 * line format [DrawableSurfaceShape] draws with; both are relative to [DrawShapeState.vertexOrigin].
 */
internal class DrawableSurfaceShapeBatch private constructor() : DrawableSurfaceShape() {
    var fillVertexBuffer: BufferObject? = null
    var fillElementBuffer: BufferObject? = null
    var lineVertexBuffer: BufferObject? = null
    var lineElementBuffer: BufferObject? = null
    /** Identifies the geometry in the buffers: the batch and its build, for the tile texture cache. */
    var geometryVersion = 0
    var runCount = 0
        private set
    /** Per run: kind ([FILL] or [LINE]), element offset in bytes, element count. */
    private var runInts = IntArray(INITIAL_RUNS * RUN_INTS)
    /** Per run: red, green, blue, alpha, opacity, line width. */
    private var runFloats = FloatArray(INITIAL_RUNS * RUN_FLOATS)
    /** Per run: minimum and maximum latitude, minimum and maximum longitude, in degrees. */
    private var runSectors = DoubleArray(INITIAL_RUNS * 4)
    private var batchHash = 0
    private var batchPool: Pool<DrawableSurfaceShapeBatch>? = null
    private val batchMvpMatrix = Matrix4()

    companion object {
        val KEY = DrawableSurfaceShapeBatch::class
        const val FILL = 0
        const val LINE = 1
        /** Bytes per fill vertex: x, y, z, s, t. */
        const val FILL_STRIDE = 20
        private const val RUN_INTS = 3
        private const val RUN_FLOATS = 6
        private const val INITIAL_RUNS = 16
        /** Capacity beyond this multiple of a use's needs is given back on recycle (see trimRuns). */
        private const val TRIM_RUNS_FACTOR = 4
        private val scratchColor = Color()

        fun obtain(pool: Pool<DrawableSurfaceShapeBatch>): DrawableSurfaceShapeBatch {
            val instance = pool.acquire() ?: DrawableSurfaceShapeBatch()
            instance.batchPool = pool
            return instance
        }
    }

    /**
     * Adds [count] elements of [kind] from byte [offset], or extends the last run when this range continues it with the
     * same style. The sector bounds the range's shapes.
     */
    fun addRun(
        kind: Int, offset: Int, count: Int, color: Color, opacity: Float, lineWidth: Float,
        minLatitude: Double, maxLatitude: Double, minLongitude: Double, maxLongitude: Double
    ) {
        if (count <= 0) return
        if (runCount > 0) {
            val last = runCount - 1
            val i = last * RUN_INTS
            val f = last * RUN_FLOATS
            if (runInts[i] == kind && runInts[i + 1] + runInts[i + 2] * Int.SIZE_BYTES == offset &&
                runFloats[f] == color.red && runFloats[f + 1] == color.green && runFloats[f + 2] == color.blue &&
                runFloats[f + 3] == color.alpha && runFloats[f + 4] == opacity && runFloats[f + 5] == lineWidth
            ) {
                runInts[i + 2] += count
                val s = last * 4
                if (minLatitude < runSectors[s]) runSectors[s] = minLatitude
                if (maxLatitude > runSectors[s + 1]) runSectors[s + 1] = maxLatitude
                if (minLongitude < runSectors[s + 2]) runSectors[s + 2] = minLongitude
                if (maxLongitude > runSectors[s + 3]) runSectors[s + 3] = maxLongitude
                return
            }
        }
        if ((runCount + 1) * RUN_INTS > runInts.size) {
            runInts = runInts.copyOf(runInts.size * 2)
            runFloats = runFloats.copyOf(runFloats.size * 2)
            runSectors = runSectors.copyOf(runSectors.size * 2)
        }
        val i = runCount * RUN_INTS
        runInts[i] = kind; runInts[i + 1] = offset; runInts[i + 2] = count
        val f = runCount * RUN_FLOATS
        runFloats[f] = color.red; runFloats[f + 1] = color.green; runFloats[f + 2] = color.blue
        runFloats[f + 3] = color.alpha; runFloats[f + 4] = opacity; runFloats[f + 5] = lineWidth
        val s = runCount * 4
        runSectors[s] = minLatitude; runSectors[s + 1] = maxLatitude
        runSectors[s + 2] = minLongitude; runSectors[s + 3] = maxLongitude
        runCount++
    }

    override fun recycle() {
        super.recycle()
        trimRuns()
        fillVertexBuffer = null
        fillElementBuffer = null
        lineVertexBuffer = null
        lineElementBuffer = null
        geometryVersion = 0
        runCount = 0
        batchHash = 0
        batchPool?.release(this)
        batchPool = null
    }

    /**
     * Gives back run capacity far beyond what this use needed: the arrays only grow, and the pool hands instances out
     * in any order, so without this every pooled instance would end up sized for the largest cell any frame drew. The
     * arrays are cut to the next power of two above this use's runs, twice over, only when they hold more than
     * [TRIM_RUNS_FACTOR] times that, so instances that alternate between large and small cells do not reallocate on
     * every use.
     */
    private fun trimRuns() {
        val capacity = runInts.size / RUN_INTS
        var needed = INITIAL_RUNS
        while (needed < runCount) needed *= 2
        if (capacity <= needed * TRIM_RUNS_FACTOR) return
        runInts = IntArray(needed * 2 * RUN_INTS)
        runFloats = FloatArray(needed * 2 * RUN_FLOATS)
        runSectors = DoubleArray(needed * 2 * 4)
    }

    /** Runs this instance can hold without growing: for tests. */
    internal val runCapacity get() = runInts.size / RUN_INTS

    public override fun textureHash(): Int {
        if (batchHash == 0) {
            var hash = 31 * geometryVersion + runCount
            for (i in 0 until runCount * RUN_INTS) hash = 31 * hash + runInts[i]
            for (i in 0 until runCount * RUN_FLOATS) hash = 31 * hash + runFloats[i].toRawBits()
            batchHash = if (hash == 0) 1 else hash
        }
        return batchHash
    }

    override fun isGeometryLoaded() =
        fillVertexBuffer?.isLoaded() != false && fillElementBuffer?.isLoaded() != false &&
                lineVertexBuffer?.isLoaded() != false && lineElementBuffer?.isLoaded() != false

    override fun drawToTexture(
        dc: DrawContext, program: TriangleShaderProgram, textureMvpMatrix: Matrix4, terrainSector: Sector
    ) {
        val tileMinLatitude = terrainSector.minLatitude.inDegrees
        val tileMaxLatitude = terrainSector.maxLatitude.inDegrees
        val tileMinLongitude = terrainSector.minLongitude.inDegrees
        val tileMaxLongitude = terrainSector.maxLongitude.inDegrees
        batchMvpMatrix.copy(textureMvpMatrix)
        batchMvpMatrix.multiplyByTranslation(drawState.vertexOrigin.x, drawState.vertexOrigin.y, drawState.vertexOrigin.z)
        program.loadModelviewProjection(batchMvpMatrix)
        program.enableTexture(false)
        // prevent "RENDER WARNING: there is no texture bound to unit 0"
        dc.defaultTexture.bindTexture(dc)
        var boundKind = -1
        for (run in 0 until runCount) {
            // Skip a run that misses the tile, as the tile would skip the shapes of their own (intersectsOrNextTo).
            val s = run * 4
            if (runSectors[s] > tileMaxLatitude || runSectors[s + 1] < tileMinLatitude ||
                runSectors[s + 2] > tileMaxLongitude || runSectors[s + 3] < tileMinLongitude) continue
            val i = run * RUN_INTS
            val kind = runInts[i]
            if (kind != boundKind) {
                if (!bindKind(dc, program, kind)) {
                    boundKind = -1
                    continue
                }
                boundKind = kind
            }
            val f = run * RUN_FLOATS
            program.loadColor(scratchColor.set(runFloats[f], runFloats[f + 1], runFloats[f + 2], runFloats[f + 3]))
            program.loadOpacity(runFloats[f + 4])
            if (kind == LINE) program.loadLineWidth(runFloats[f + 5])
            dc.gl.drawElements(GL_TRIANGLES, runInts[i + 2], GL_UNSIGNED_INT, runInts[i + 1])
        }
    }

    /** Binds the buffers and attributes of [kind]; false when a buffer is missing or fails to bind. */
    private fun bindKind(dc: DrawContext, program: TriangleShaderProgram, kind: Int): Boolean {
        if (kind == LINE) {
            if (lineVertexBuffer?.bindBuffer(dc) != true || lineElementBuffer?.bindBuffer(dc) != true) return false
            program.enableOneVertexMode(false)
            dc.gl.vertexAttribPointer(0 /*pointA*/, 4, GL_FLOAT, false, 20, 0)
            dc.gl.vertexAttribPointer(1 /*pointB*/, 4, GL_FLOAT, false, 20, 80)
            dc.gl.vertexAttribPointer(2 /*pointC*/, 4, GL_FLOAT, false, 20, 160)
            dc.gl.vertexAttribPointer(3 /*vertexTexCoord*/, 1, GL_FLOAT, false, 20, 96)
        } else {
            if (fillVertexBuffer?.bindBuffer(dc) != true || fillElementBuffer?.bindBuffer(dc) != true) return false
            program.enableOneVertexMode(true)
            dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 3, GL_FLOAT, false, FILL_STRIDE, 0)
            dc.gl.vertexAttribPointer(1 /*vertexPoint*/, 3, GL_FLOAT, false, FILL_STRIDE, 0)
            dc.gl.vertexAttribPointer(2 /*vertexPoint*/, 3, GL_FLOAT, false, FILL_STRIDE, 0)
            dc.gl.vertexAttribPointer(3 /*vertexTexCoord*/, 2, GL_FLOAT, false, FILL_STRIDE, 12)
        }
        return true
    }
}
