package earth.worldwind.render.oit

/**
 * Turns a program's fragment shader into its weighted-blended order-independent transparency variant
 * (McGuire and Bavoil 2013, the scheme Cesium uses).
 *
 * The source keeps its GLSL ES 1.00 body: every `gl_FragColor` becomes a local, the original `main` becomes
 * `wwOitMain`, and a new `main` writes the colour into two targets:
 *
 * - target 0: `(C.rgb * w, a)`, blended `ONE, ONE` for colour and `ZERO, ONE_MINUS_SRC_ALPHA` for alpha, so
 *   `rgb` sums the weighted premultiplied colour and `a` multiplies up the revealage `Π(1 - a)`;
 * - target 1: `a * w`, the sum of weights (only `r` is read).
 *
 * One blend state covers both targets (`blendFuncSeparate(ONE, ONE, ZERO, ONE_MINUS_SRC_ALPHA)`), so no
 * per-attachment blending is needed. Variants need GLSL ES 3.00 / GLSL 3.30 for the two outputs; the
 * platform translators pass the `layout` outputs through untouched.
 *
 * The weight falls with the fragment's eye distance relative to the frame's view distance
 * ([earth.worldwind.draw.DrawContext.oitDepthParams]). The view distance on a globe spans metres to thousands of
 * kilometres, so a fixed scale (as in the paper) would saturate the weight at one end of the range.
 */
internal object OitShader {
    const val DEPTH_UNIFORM = "wwOitDepth"
    /** The largest half-float value: the accumulation targets are RGBA16F and R16F. */
    const val HALF_MAX = 65504.0
    /**
     * The upper clamp of a fragment's weight. The weight sums grow by up to `a * w` per fragment, so a pixel takes
     * `HALF_MAX / MAX_WEIGHT` (655) overlapping opaque-alpha fragments at the nearest weight before they overflow to
     * infinity, which composites as white or NaN. At 3e2 it was 218, which a dense stack of translucent labels or
     * icons near the camera can reach.
     */
    const val MAX_WEIGHT = 100.0
    /** The lower clamp of a fragment's weight, so far fragments still count. */
    const val MIN_WEIGHT = 0.01

    private val MAIN = Regex("""void\s+main\s*\(\s*(?:void\s*)?\)""")

    private val DECLARATIONS = """
        layout(location = 0) out vec4 wwOitAccum;
        layout(location = 1) out vec4 wwOitReveal;
        /* Projection m[2][2], m[2][3], 1 for orthographic, 1 / reference distance. */
        uniform highp vec4 $DEPTH_UNIFORM;
        vec4 wwOitColor;

        float wwOitWeight() {
            highp float ndcZ = gl_FragCoord.z * 2.0 - 1.0;
            highp float eyeDistance = $DEPTH_UNIFORM.z > 0.5
                ? abs((ndcZ - $DEPTH_UNIFORM.y) / $DEPTH_UNIFORM.x)
                : $DEPTH_UNIFORM.y / (ndcZ + $DEPTH_UNIFORM.x);
            highp float d = max(eyeDistance, 0.0) * $DEPTH_UNIFORM.w;
            /* Nearer fragments dominate the average; the clamp keeps the sums inside half-float range. */
            return clamp(10.0 / (1e-5 + d * d * d), $MIN_WEIGHT, $MAX_WEIGHT);
        }

    """.trimIndent() + "\n"

    private val NEW_MAIN = """

        void main() {
            wwOitColor = vec4(0.0);
            wwOitMain();
            float a = wwOitColor.a;
            if (a < 0.001) discard;
            float w = wwOitWeight();
            wwOitAccum = vec4(wwOitColor.rgb * w, a);
            wwOitReveal = vec4(a * w);
        }
    """.trimIndent()

    /**
     * The OIT variant of a fragment shader that writes premultiplied colour to `gl_FragColor`. Its floats are high
     * precision, as in the vertex stage: GLSL ES 3.00 drivers refuse to link a program whose stages declare a shared
     * uniform at different precisions (a fragment shader's default is medium), and high precision is guaranteed in ES
     * 3.00 fragment shaders.
     */
    fun fragmentSource(source: String): String {
        val highp = "precision highp float;\n" + source.replace("precision mediump float;", "precision highp float;")
        val main = MAIN.find(highp) ?: error("Fragment shader has no main()")
        val head = highp.substring(0, main.range.first).replace("gl_FragColor", "wwOitColor")
        val body = highp.substring(main.range.last + 1).replace("gl_FragColor", "wwOitColor")
        return head + DECLARATIONS + "void wwOitMain()" + body + "\n" + NEW_MAIN + "\n"
    }
}
