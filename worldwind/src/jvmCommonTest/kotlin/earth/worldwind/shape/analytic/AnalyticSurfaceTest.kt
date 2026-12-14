package earth.worldwind.shape.analytic

import earth.worldwind.geom.Sector
import earth.worldwind.render.Color
import kotlin.test.*

class AnalyticSurfaceTest {
    private fun surface(width: Int, height: Int, values: List<GridPointAttributes> = emptyList()) =
        AnalyticSurface(Sector.fromDegrees(10.0, 20.0, 4.0, 6.0), 100.0, width, height, values)

    private fun point(value: Double, argb: Int) = GridPointAttributes(value, Color(argb))

    @Test
    fun gridRowsRunFromTheNorthEdgeAndColumnsFromTheWestEdge() {
        val s = surface(4, 3).apply { updateGrid() }

        assertEquals(14.0, s.latitudeOf(0), 1e-12)
        assertEquals(12.0, s.latitudeOf(1), 1e-12)
        assertEquals(10.0, s.latitudeOf(2), 1e-12)
        assertEquals(20.0, s.longitudeOf(0), 1e-12)
        assertEquals(22.0, s.longitudeOf(1), 1e-12)
        assertEquals(26.0, s.longitudeOf(3), 1e-12)
    }

    @Test
    fun altitudesAddTheScaledValueAndIgnoreMissingOnes() {
        val values = listOf(point(10.0, 0), point(Double.NaN, 0), point(-5.0, 0))
        val s = surface(2, 2, values).apply { verticalScale = 3.0 }

        s.updateGrid()

        assertContentEquals(doubleArrayOf(130.0, 100.0, 85.0, 100.0), s.altitudes)
    }

    @Test
    fun newValuesAndMovesAreSeenOnTheNextUpdate() {
        val s = surface(2, 2, List(4) { point(1.0, 0) }).apply { updateGrid() }

        s.values = List(4) { point(2.0, 0) }
        s.updateGrid()
        assertEquals(102.0, s.altitudes[0])

        s.altitude = 0.0
        s.updateGrid()
        assertEquals(2.0, s.altitudes[0])
    }

    @Test
    fun colorTextureIsTopRowFirstAndTheShadowKeepsOnlyAlpha() {
        val values = listOf(
            point(0.0, 0x80112233.toInt()), point(0.0, 0xFF445566.toInt()),
            point(0.0, 0x40778899), point(0.0, 0x00AABBCC),
        )
        val s = surface(2, 2, values).apply { updateGrid() }

        val color = s.gridRgba(isShadow = false)
        val shadow = s.gridRgba(isShadow = true)

        assertContentEquals(byteArrayOf(0x11, 0x22, 0x33, 0x80.toByte()), color.copyOfRange(0, 4))
        assertContentEquals(byteArrayOf(0x77, 0x88.toByte(), 0x99.toByte(), 0x40), color.copyOfRange(8, 12))
        assertContentEquals(byteArrayOf(0, 0, 0, 0x80.toByte()), shadow.copyOfRange(0, 4))
        assertContentEquals(byteArrayOf(0, 0, 0, 0xFF.toByte()), shadow.copyOfRange(4, 8))
    }

    @Test
    fun missingGridPointsAreOpaqueBlackAtTheBaseAltitude() {
        val s = surface(2, 2, listOf(point(5.0, 0xFFFF0000.toInt()))).apply { updateGrid() }

        assertContentEquals(byteArrayOf(0, 0, 0, 0xFF.toByte()), s.gridRgba(isShadow = false).copyOfRange(12, 16))
        assertEquals(100.0, s.altitudes[3])
    }

    @Test
    fun everyGridPointSamplesTheCentreOfItsTexel() {
        val width = 5
        val height = 3
        val s = surface(width, height).apply { updateGrid() }
        val texCoords = s.meshes.single().computeTexCoords()
        val m = s.texCoordMatrix.m

        for (r in 0 until height) for (c in 0 until width) {
            val k = (r * width + c) * 2
            val u = texCoords[k].toDouble()
            val v = texCoords[k + 1].toDouble()
            assertEquals((c + 0.5) / width, m[0] * u + m[1] * v + m[2], 1e-6, "s of row $r column $c")
            assertEquals((r + 0.5) / height, m[3] * u + m[4] * v + m[5], 1e-6, "t of row $r column $c")
        }
    }

    @Test
    fun largeGridsSplitIntoMeshesSharingARow() {
        val s = surface(300, 500).apply { updateGrid() }

        val rows = s.meshes.map { it.firstRow to it.lastRow }

        val rowsPerMesh = AnalyticSurfaceMesh.MAX_POSITIONS / 300
        assertEquals(listOf(0 to rowsPerMesh - 1, rowsPerMesh - 1 to 2 * rowsPerMesh - 2, 2 * rowsPerMesh - 2 to 499), rows)
        for (mesh in s.meshes) assertTrue((mesh.lastRow - mesh.firstRow + 1) * 300 <= AnalyticSurfaceMesh.MAX_POSITIONS)
    }

    @Test
    fun meshesTogetherOutlineTheGridBorderOnce() {
        val width = 300
        val height = 500
        val s = surface(width, height).apply { updateGrid() }

        val segments = s.meshes.flatMap { mesh ->
            val indices = mesh.computeOutlineIndices().map { it.toInt() and 0xFFFF }
            indices.chunked(2).map { (a, b) ->
                setOf(mesh.firstRow + a / width to a % width, mesh.firstRow + b / width to b % width)
            }
        }

        assertEquals(2 * (width - 1) + 2 * (height - 1), segments.size)
        assertEquals(segments.size, segments.toSet().size)
        for (segment in segments) {
            val (p, q) = segment.toList()
            assertTrue(p.first == q.first && p.first in setOf(0, height - 1) || p.second == q.second && p.second in setOf(0, width - 1))
            assertEquals(1, kotlin.math.abs(p.first - q.first) + kotlin.math.abs(p.second - q.second))
        }
    }

    @Test
    fun meshIndicesStayWithinTheMesh() {
        val s = surface(300, 500).apply { updateGrid() }

        for (mesh in s.meshes) {
            val positions = (mesh.lastRow - mesh.firstRow + 1) * 300
            val indices = mesh.computeMeshIndices().map { it.toInt() and 0xFFFF }
            assertEquals((mesh.lastRow - mesh.firstRow) * 299 * 6, indices.size)
            assertTrue(indices.all { it < positions })
        }
    }

    @Test
    fun dimensionsBelowTwoAreRejected() {
        assertFailsWith<IllegalArgumentException> { surface(1, 5) }
        assertFailsWith<IllegalArgumentException> { surface(5, 5).setDimensions(5, 1) }
    }

    @Test
    fun extremeValuesSkipMissingData() {
        assertEquals(-2.0 to 7.0, AnalyticSurface.computeExtremeValues(doubleArrayOf(3.0, Double.NaN, -2.0, 7.0)))
        assertEquals(1.0 to 3.0, AnalyticSurface.computeExtremeValues(doubleArrayOf(1.0, -999.0, 3.0), -999.0))
        assertNull(AnalyticSurface.computeExtremeValues(doubleArrayOf(Double.NaN, -999.0), -999.0))
    }

    @Test
    fun colorGradientRunsFromMinHueToMaxHueAndFadesInOverTheLowestTenth() {
        val min = AnalyticSurface.createColorGradientAttributes(0.0, 0.0, 100.0, 240.0, 0.0)
        val tenth = AnalyticSurface.createColorGradientAttributes(10.0, 0.0, 100.0, 240.0, 0.0)
        val half = AnalyticSurface.createColorGradientAttributes(5.0, 0.0, 100.0, 240.0, 0.0)
        val max = AnalyticSurface.createColorGradientAttributes(100.0, 0.0, 100.0, 240.0, 0.0)

        assertEquals(0x000000FF, min.color.toColorInt())
        assertEquals(1f, tenth.color.alpha)
        assertEquals(0.5f, half.color.alpha, 0.01f)
        assertEquals(0xFFFF0000.toInt(), max.color.toColorInt())
        assertEquals(5.0, half.value)
    }

    @Test
    fun infiniteValuesCountAsMissing() {
        val values = doubleArrayOf(Double.POSITIVE_INFINITY, 10.0, Double.NEGATIVE_INFINITY, 50.0)

        assertEquals(10.0 to 50.0, AnalyticSurface.computeExtremeValues(values))
        val points = AnalyticSurface.createColorGradientValues(values, 0.0, Double.POSITIVE_INFINITY, 240.0, 0.0)
        assertEquals(listOf(0.0, 10.0, 0.0, 50.0), points.map { it.value })

        val s = surface(2, 2, listOf(point(Double.POSITIVE_INFINITY, 0))).apply { updateGrid() }
        assertEquals(100.0, s.altitudes[0])
    }

    @Test
    fun anyTranslucentGridColourIsNoticed() {
        val opaque = surface(2, 2, List(4) { point(0.0, 0xFF00FF00.toInt()) }).apply { updateGrid() }
        val faded = surface(2, 2, List(3) { point(0.0, 0xFF00FF00.toInt()) } + point(0.0, 0x8000FF00.toInt()))
            .apply { updateGrid() }

        assertFalse(opaque.hasTranslucentColors)
        assertTrue(faded.hasTranslucentColors)
    }

    @Test
    fun colorGradientValuesTreatMissingDataAsTheMinimum() {
        val points = AnalyticSurface.createColorGradientValues(
            doubleArrayOf(Double.NaN, -999.0, 50.0), 0.0, 100.0, 240.0, 0.0, missingDataSignal = -999.0
        )

        assertEquals(listOf(0.0, 0.0, 50.0), points.map { it.value })
        assertEquals(0f, points[0].color.alpha)
        assertEquals(0f, points[1].color.alpha)
    }

    @Test
    fun huesMatchTheColorWheel() {
        assertEquals(0xFFFF0000.toInt(), hueToArgb(0.0, 1.0))
        assertEquals(0xFF00FF00.toInt(), hueToArgb(120.0, 1.0))
        assertEquals(0xFF0000FF.toInt(), hueToArgb(240.0, 1.0))
        assertEquals(0xFFFFFF00.toInt(), hueToArgb(60.0, 1.0))
        assertEquals(0xFFFF0000.toInt(), hueToArgb(360.0, 1.0))
        assertEquals(0x80FF00FF.toInt(), hueToArgb(300.0, 0.5))
    }

    @Test
    fun legendBarShowsTheSurfaceHuesInsideItsBorder() {
        val legend = AnalyticSurfaceLegend(0.0, 100.0, 240.0, 0.0, barWidth = 4, barHeight = 11)
        val rgba = legend.barRgba()
        fun argb(row: Int, column: Int): Int {
            val k = (row * 4 + column) * 4
            return (rgba[k + 3].toInt() and 0xFF shl 24) or (rgba[k].toInt() and 0xFF shl 16) or
                (rgba[k + 1].toInt() and 0xFF shl 8) or (rgba[k + 2].toInt() and 0xFF)
        }

        assertEquals(0xFFFFFFFF.toInt(), argb(0, 1))
        assertEquals(0xFFFFFFFF.toInt(), argb(5, 0))
        for (row in 1..9) {
            val value = 100.0 - row * 10.0
            val hue = gradientHue(value / 100.0, 240.0, 0.0)
            assertEquals(hueToArgb(hue, 1.0), argb(row, 1), "row $row")
        }
    }

    @Test
    fun defaultLegendLabelsSpanTheRange() {
        val labels = AnalyticSurfaceLegend.createDefaultLabels(-200.0, 200.0) { "${it.toInt()} km" }

        assertEquals(listOf(-200.0, -100.0, 0.0, 100.0, 200.0), labels.map { it.value })
        assertEquals("-200 km", labels.first().text)
    }
}
