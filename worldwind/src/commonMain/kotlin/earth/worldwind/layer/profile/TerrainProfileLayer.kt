package earth.worldwind.layer.profile

import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawableScreenTexture
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle
import earth.worldwind.geom.Location
import earth.worldwind.geom.Position
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.layer.AbstractLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Texture
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.shape.Path
import earth.worldwind.shape.PathType
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.shape.TextAttributes
import kotlin.jvm.JvmOverloads
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * A terrain profile graph in a corner of the screen: the terrain elevation along a line across the view, or along a
 * line or path the application gives, with the line drawn on the ground. Ports WorldWind Java's
 * `TerrainProfileLayer`.
 *
 * The window controllers pass clicks to [handleClick], for the graph's minimize and maximize buttons and to pick a
 * point of the graph, and pointer moves to [handleHover], which picks the point under the pointer and gives
 * [Follow.CURSOR] the terrain position under it. On a touch screen a drag on the graph moves, and a tap elsewhere
 * goes to [handleHover] too, so [Follow.CURSOR] follows the last tap.
 */
open class TerrainProfileLayer @JvmOverloads constructor(samples: Int = TerrainProfile.DEFAULT_SAMPLES) :
    AbstractLayer("Terrain Profile") {
    /** What the profile follows. */
    enum class Follow {
        /** A line across the view's heading through the terrain at the centre of the view. */
        VIEW,
        /** A line across the view's heading through the point under the eye. */
        EYE,
        /** A line across the view's heading through [cursorPosition]: the terrain under the mouse, or the last tap. */
        CURSOR,
        /** The great circle from [start] to [end]. */
        NONE,
        /** A line across [objectHeading] through [objectPosition]. */
        OBJECT,
        /** The path through [pathPositions]. */
        PATH,
    }

    enum class Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    enum class Unit { METRIC, IMPERIAL }

    override var isPickEnabled = false

    var follow = Follow.VIEW
    var corner = Corner.BOTTOM_LEFT
    /** Graph size in density-independent pixels; a graph wider than the view shrinks to fit. */
    var graphWidthDp = 250.0
    var graphHeightDp = 100.0
    /** Distance of the graph from the view's edges in density-independent pixels. */
    var marginDp = 20.0
    /** Colour of the graph and its lines; its brightness picks a dark or light background. */
    var color = Color(1f, 1f, 1f, 1f)
    var unit = Unit.METRIC
    /** Draws distance and elevation at the same scale. */
    var isKeepProportions = false
    /** Includes sea level in the graph's elevation range. */
    var isZeroBased = true
    /** With [Follow.EYE], [Follow.OBJECT] and [Follow.PATH], marks the eye or object on the graph. */
    var isShowEyePosition = false
    /** Multiplies the length of a profile across the view or an object. */
    var profileLengthFactor = 1.0
    /** Ends of the profile with [Follow.NONE]. */
    var start: Location? = null
    var end: Location? = null
    /** Object followed with [Follow.OBJECT], and marked with [Follow.PATH]. */
    var objectPosition: Position? = null
    var objectHeading: Angle? = null
    /** Path followed with [Follow.PATH], at least two locations. */
    var pathPositions: List<Location>? = null
    var pathType = PathType.GREAT_CIRCLE
    /** Terrain position followed with [Follow.CURSOR]; [handleHover] sets it. */
    var cursorPosition: Position? = null
    /** Draws the profile's line on the ground. */
    var isShowProfileLine = true
    /** Draws a vertical line on the ground at the picked point. */
    var isShowPickedLine = true
    /** Shrinks the graph to a small icon; a click on the icon restores it. */
    var isMinimized = false
    /** Widens the graph across the view. */
    var isMaximized = false

    /** The profile drawn on the last frame. */
    val profile = TerrainProfile(samples) { globe?.getElevation(it.latitude, it.longitude) ?: 0.0 }
    /** The picked sample of [profile], or -1. */
    var pickedSample = -1
        protected set

    private var globe: Globe? = null
    private val triangles = ScreenTriangles()
    private val xs = DoubleArray(samples)
    private val ys = DoubleArray(samples)
    private val profileLine = Path(profile.positions.asList(), lineAttributes(blueFactor = 0.5f)).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        isFollowTerrain = true
    }
    private val pickedBottom = Position()
    private val pickedTop = Position()
    private val pickedLine = Path(listOf(pickedBottom, pickedTop), lineAttributes(blueFactor = 0.8f)).apply {
        altitudeMode = AltitudeMode.ABSOLUTE
        pathType = PathType.LINEAR
    }
    private val textAttributes = TextAttributes().apply {
        outlineColor = Color(0f, 0f, 0f, 1f)
        isOutlineEnabled = true
    }
    private val scratchPoint = Vec3()
    private val scratchPoint2 = Vec3()

    // Last laid out graph and buttons, in viewport pixels from the bottom left; empty until drawn.
    private val graph = Box()
    private val minimizeButton = Box()
    private val maximizeButton = Box()
    private var graphSpan = 0.0
    private var hoveredButton: Box? = null

    override fun render(rc: RenderContext) {
        // Pick frames skip this layer; on a drawn frame that skips it too, the graph must stop taking clicks.
        if (!rc.isPickMode && !(isEnabled && isWithinActiveAltitudes(rc))) clearLayout()
        super.render(rc)
    }

    override fun doRender(rc: RenderContext) {
        globe = rc.globe
        computeProfile(rc)
        if (!profile.isValid) {
            clearLayout()
            return
        }
        if (pickedSample >= profile.samples) pickedSample = -1

        if (!isMinimized) renderGroundLines(rc)
        layout(rc)
        drawGraph(rc)
    }

    /**
     * A click at [x], [y], viewport pixels from the top left: the minimize and maximize buttons, the minimized icon,
     * and on the graph the point under it is picked. Returns whether the graph took the click.
     */
    fun handleClick(x: Double, y: Double, viewportHeight: Int): Boolean {
        val glY = viewportHeight - y
        if (!graph.contains(x, glY)) return false

        when {
            isMinimized -> isMinimized = false
            maximizeButton.contains(x, glY) -> isMaximized = true
            minimizeButton.contains(x, glY) -> if (isMaximized) isMaximized = false else isMinimized = true
            else -> pickAt(x)
        }
        return true
    }

    /**
     * The pointer moved to [x], [y], viewport pixels from the top left: picks the point of the graph under it, and
     * with [Follow.CURSOR] follows the terrain under it. Returns whether the graph needs to be drawn again.
     */
    fun handleHover(x: Double, y: Double, viewportHeight: Int, engine: WorldWind): Boolean {
        val glY = viewportHeight - y
        val button = when {
            isMinimized -> null
            minimizeButton.contains(x, glY) -> minimizeButton
            maximizeButton.contains(x, glY) -> maximizeButton
            else -> null
        }
        var changed = button != hoveredButton
        hoveredButton = button

        if (follow == Follow.CURSOR) {
            if (!graph.contains(x, glY)) {
                val position = cursorPosition ?: Position()
                cursorPosition = position.takeIf {
                    engine.pickTerrainPosition(x, y, it) || engine.screenPointToGroundPosition(x, y, it)
                }
                changed = true
            }
            return changed
        }

        val sample = if (!isMinimized && button == null && graph.contains(x, glY)) sampleAt(x) else -1
        changed = changed || sample != pickedSample
        pickedSample = sample
        return changed
    }

    protected open fun computeProfile(rc: RenderContext) {
        val radius = rc.globe.equatorialRadius
        val heading = rc.camera.heading
        val viewLength = min(rc.viewingDistance * VIEW_LENGTH_FACTOR * profileLengthFactor, radius * PI)
        val path = pathPositions
        when (follow) {
            Follow.VIEW -> rc.lookAtPosition?.let { profile.computeAcross(it, heading, viewLength, radius) }
                ?: profile.clear()
            Follow.EYE -> profile.computeAcross(rc.camera.position, heading, viewLength, radius)
            Follow.CURSOR -> cursorPosition?.let { profile.computeAcross(it, heading, viewLength, radius) }
                ?: profile.clear()
            Follow.NONE -> {
                val start = start
                val end = end
                if (start != null && end != null) profile.computeBetween(start, end, radius) else profile.clear()
            }
            Follow.OBJECT -> {
                val position = objectPosition
                val objectHeading = objectHeading
                if (position != null && objectHeading != null) {
                    // An object near the ground has no altitude to size its profile by: fall back to the view's.
                    val length = min(max(abs(position.altitude) * VIEW_LENGTH_FACTOR * profileLengthFactor, viewLength), radius * PI)
                    profile.computeAcross(position, objectHeading, length, radius)
                } else profile.clear()
            }
            Follow.PATH -> if (path != null && path.size >= 2) profile.computeAlong(path, pathType, radius) else profile.clear()
        }
        if (profile.isValid && !(profile.length > 0)) profile.clear()
    }

    private fun renderGroundLines(rc: RenderContext) {
        if (isShowProfileLine) {
            profileLine.attributes.outlineColor.set(color.red, color.green, color.blue * 0.5f, 0.8f)
            profileLine.render(rc)
        }
        val picked = pickedSample
        if (isShowPickedLine && picked >= 0) {
            val position = profile.positions[picked]
            pickedBottom.copy(position)
            pickedTop.set(position.latitude, position.longitude, position.altitude + profile.length / 10)
            pickedLine.attributes.outlineColor.set(color.red, color.green, color.blue * 0.8f, 0.8f)
            pickedLine.render(rc)
        }
    }

    private fun layout(rc: RenderContext) {
        val density = rc.densityFactor.toDouble()
        val margin = marginDp * density
        val viewWidth = rc.viewport.width.toDouble()
        val viewHeight = rc.viewport.height.toDouble()
        val (width, height) = when {
            isMinimized -> MINIMIZED_DP * density to MINIMIZED_DP * density
            isMaximized -> viewWidth - 2 * margin to viewHeight * 2 / 3 - 2 * margin
            else -> {
                val scale = min(1.0, (viewWidth - 2 * margin) / (graphWidthDp * density))
                graphWidthDp * density * scale to graphHeightDp * density * scale
            }
        }
        val x = when (corner) {
            Corner.TOP_LEFT, Corner.BOTTOM_LEFT -> margin
            Corner.TOP_RIGHT, Corner.BOTTOM_RIGHT -> viewWidth - width - margin
        }
        val y = when (corner) {
            Corner.BOTTOM_LEFT, Corner.BOTTOM_RIGHT -> margin
            Corner.TOP_LEFT, Corner.TOP_RIGHT -> viewHeight - height - margin
        }
        graph.set(x, y, width, height)

        val size = BUTTON_DP * density
        val gap = BUTTON_GAP_DP * density
        val top = y + height - size - gap
        var left = x + width
        if (isMinimized) {
            minimizeButton.clear()
            maximizeButton.clear()
            return
        }
        if (isMaximized) maximizeButton.clear() else {
            left -= size + gap
            maximizeButton.set(left, top, size, size)
        }
        left -= size + gap
        minimizeButton.set(left, top, size, size)
    }

    private fun clearLayout() {
        graph.clear()
        minimizeButton.clear()
        maximizeButton.clear()
    }

    private fun drawGraph(rc: RenderContext) {
        val density = rc.densityFactor.toDouble()
        val line = LINE_DP * density
        val x0 = graph.x
        val y0 = graph.y
        val width = graph.width
        val height = graph.height
        val background = backgroundColor()
        triangles.clear()

        // Background and frame
        triangles.color(background, 0.5f).rectangle(x0, y0, width, height)
        triangles.color(color)
            .line(x0, y0, x0, y0 + height, line)
            .line(x0 + width, y0, x0 + width, y0 + height, line)
            .line(x0, y0, x0 + width, y0, line)

        // Elevation range of the graph
        var min = profile.minElevation
        var max = profile.maxElevation
        val marked = markedPosition(rc)
        if (marked != null) max = max(max, marked.altitude)
        if (isZeroBased) {
            if (min > 0) min = 0.0
            if (max < 0) max = 0.0
        }
        var stepX = width / profile.length
        var stepY = if (max > min) height / (max - min) else 0.0
        if (isKeepProportions && stepY > 0) {
            stepX = min(stepX, stepY)
            stepY = stepX
        }
        val sampleSpacing = profile.length / (profile.samples - 1)
        for (i in 0 until profile.samples) {
            xs[i] = x0 + i * sampleSpacing * stepX
            ys[i] = y0 + (profile.positions[i].altitude - min) * stepY
        }
        graphSpan = xs[profile.samples - 1] - x0
        val middleX = x0 + graphSpan / 2

        // Profile, filled and outlined
        triangles.color(color, FILL_ALPHA).area(xs, ys, profile.samples, y0)
        triangles.color(color).polyline(xs, ys, profile.samples, line)
        if (follow != Follow.PATH) triangles.color(color, 0.3f).line(middleX, y0, middleX, y0 + height, line)

        // Eye or object
        var markX = -1.0
        var markY = -1.0
        if (marked != null) {
            markX = if (follow == Follow.PATH) {
                profile.sampleNear(marked, rc.globe.equatorialRadius).let { if (it < 0) -1.0 else xs[it] }
            } else middleX
            markY = y0 + (marked.altitude - min) * stepY
            if (markX >= 0 && markY >= y0) {
                val half = MARK_DP * density / 2
                triangles.color(color).rectangle(markX - half, markY - half, 2 * half, 2 * half)
            }
            if (follow == Follow.PATH && markX >= 0) triangles.line(markX, y0, markX, y0 + height, line)
        }

        // Picked point
        var distanceLabel: String? = null
        val picked = pickedSample
        if (picked >= 0 && !isMinimized) {
            val pickedX = xs[picked]
            val pickedY = ys[picked]
            triangles.color(PICKED_COLOR.set(color.red, color.green, color.blue * 0.5f, color.alpha), 0.8f)
                .line(pickedX, y0, pickedX, y0 + height, line)
                .line(x0, pickedY, x0 + width, pickedY, line)
            if (marked != null && markX >= 0 && markY >= y0) {
                triangles.line(pickedX, pickedY, markX, markY, line)
                distanceLabel = "Dist " + format(distanceToPicked(rc, marked, picked))
            }
        }

        // Elevation extremes padded away by the zero base or the mark
        if (profile.minElevation != min) {
            val y = y0 + (profile.minElevation - min) * stepY
            triangles.color(color, 0.5f).line(x0, y, x0 + width, y, line)
        }
        if (profile.maxElevation != max) {
            val y = y0 + (profile.maxElevation - min) * stepY
            triangles.color(color, 0.5f).line(x0, y, x0 + width, y, line)
        }

        // Sea level over the water only
        if (min < 0 && max >= 0) {
            val y = y0 - min * stepY
            triangles.color(SEA_COLOR.set(color.red * 0.7f, color.green * 0.7f, color.blue, color.alpha), 0.5f)
            var waterStart = -1.0
            for (i in 0 until profile.samples) {
                val isLast = i == profile.samples - 1
                if (profile.positions[i].altitude > 0 || isLast) {
                    if (waterStart >= 0) triangles.line(waterStart, y, xs[i], y, line)
                    waterStart = -1.0
                } else if (waterStart < 0) waterStart = xs[i]
            }
        }

        if (!isMinimized) drawButtons(density, background)
        offerTriangles(rc)

        if (!isMinimized) {
            val gap = LABEL_GAP_DP * density
            drawLabel(rc, "min ${format(profile.minElevation)}   max ${format(profile.maxElevation)}", x0, y0 - gap, 0.0, 1.0)
            if (picked >= 0) {
                drawLabel(rc, format(profile.positions[picked].altitude), x0 + width, y0 - gap, 1.0, 1.0)
                distanceLabel?.let { drawLabel(rc, it, xs[picked] + gap, ys[picked] - gap, 0.0, 1.0) }
            }
        }
    }

    private fun drawButtons(density: Double, background: Color) {
        val line = LINE_DP * density
        val inset = BUTTON_INSET_DP * density
        for (button in listOf(maximizeButton, minimizeButton)) {
            if (button.isEmpty) continue
            if (button === hoveredButton) triangles.color(color, 0.5f) else triangles.color(background, 0.5f)
            triangles.rectangle(button.x, button.y, button.width, button.height)
            val midY = button.y + button.height / 2
            triangles.color(color).line(button.x + inset, midY, button.x + button.width - inset, midY, line)
            if (button === maximizeButton) {
                val midX = button.x + button.width / 2
                triangles.line(midX, button.y + inset, midX, button.y + button.height - inset, line)
            }
        }
    }

    private fun offerTriangles(rc: RenderContext) {
        triangles.finish()
        val drawable = DrawableScreenTriangles.obtain(rc.getDrawablePool(DrawableScreenTriangles.KEY)).set(triangles)
        drawable.program = rc.getShaderProgram { BasicShaderProgram() }
        drawable.opacity = opacity
        rc.offerScreenDrawable(drawable, 0.0)
    }

    /** Draws [text] with its anchor, a fraction of its size from its bottom left, at [x], [y]. */
    private fun drawLabel(rc: RenderContext, text: String, x: Double, y: Double, anchorX: Double, anchorY: Double) {
        textAttributes.textColor.copy(color)
        val texture: Texture = rc.getText(text, textAttributes) ?: return
        val drawable = DrawableScreenTexture.obtain(rc.getDrawablePool(DrawableScreenTexture.KEY))
        drawable.program = rc.getShaderProgram { BasicShaderProgram() }
        drawable.unitSquareTransform.setToIdentity()
        drawable.unitSquareTransform.setTranslation(x - anchorX * texture.width, y - anchorY * texture.height, 0.0)
        drawable.unitSquareTransform.setScale(texture.width.toDouble(), texture.height.toDouble(), 1.0)
        drawable.color.set(1f, 1f, 1f, 1f)
        drawable.opacity = opacity
        drawable.texture = texture
        drawable.enableDepthTest = false
        drawable.enableDepthWrite = false
        rc.offerScreenDrawable(drawable, 0.0)
    }

    /** The eye or object marked on the graph, or null. */
    private fun markedPosition(rc: RenderContext): Position? = when {
        !isShowEyePosition -> null
        follow == Follow.EYE -> rc.camera.position
        follow == Follow.OBJECT || follow == Follow.PATH -> objectPosition
        else -> null
    }

    private fun distanceToPicked(rc: RenderContext, marked: Position, picked: Int): Double {
        val point = profile.positions[picked]
        rc.globe.geographicToCartesian(point.latitude, point.longitude, point.altitude, scratchPoint)
        rc.globe.geographicToCartesian(marked.latitude, marked.longitude, marked.altitude, scratchPoint2)
        return scratchPoint.distanceTo(scratchPoint2)
    }

    private fun sampleAt(x: Double) =
        if (graphSpan > 0) profile.sampleAt((x - graph.x) / graphSpan).takeIf { x - graph.x <= graphSpan } ?: -1 else -1

    private fun pickAt(x: Double) {
        pickedSample = sampleAt(x)
    }

    private fun format(meters: Double) =
        if (unit == Unit.IMPERIAL) "${(meters * METER_TO_FEET).roundToLong()}ft" else "${meters.roundToLong()}m"

    /** Black behind a bright colour, white behind a dark one. */
    private fun backgroundColor(): Color {
        val brightness = max(color.red, max(color.green, color.blue))
        val alpha = color.alpha * 0.7f
        return if (brightness > 0.5f) BACKGROUND.set(0f, 0f, 0f, alpha) else BACKGROUND.set(1f, 1f, 1f, alpha)
    }

    private fun lineAttributes(blueFactor: Float) = ShapeAttributes().apply {
        outlineWidth = 2f
        outlineColor = Color(color.red, color.green, color.blue * blueFactor, 0.8f)
    }

    /** A rectangle in viewport pixels from the bottom left. */
    private class Box {
        var x = 0.0
        var y = 0.0
        var width = 0.0
        var height = 0.0
        val isEmpty get() = width <= 0 || height <= 0

        fun set(x: Double, y: Double, width: Double, height: Double) {
            this.x = x
            this.y = y
            this.width = width
            this.height = height
        }

        fun clear() = set(0.0, 0.0, 0.0, 0.0)

        fun contains(px: Double, py: Double) = !isEmpty && px >= x && px < x + width && py >= y && py < y + height
    }

    companion object {
        const val METER_TO_FEET = 3.280839895
        private const val VIEW_LENGTH_FACTOR = 0.8
        private const val MINIMIZED_DP = 32.0
        private const val BUTTON_DP = 16.0
        private const val BUTTON_GAP_DP = 4.0
        private const val BUTTON_INSET_DP = 3.0
        private const val LINE_DP = 1.0
        private const val MARK_DP = 5.0
        private const val LABEL_GAP_DP = 2.0
        private const val FILL_ALPHA = 100f / 255f
        private val BACKGROUND = Color()
        private val PICKED_COLOR = Color()
        private val SEA_COLOR = Color()
    }
}
