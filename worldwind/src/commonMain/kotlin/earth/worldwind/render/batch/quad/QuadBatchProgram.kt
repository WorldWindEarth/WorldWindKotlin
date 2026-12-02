package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawContext
import earth.worldwind.geom.Matrix3
import earth.worldwind.render.program.AbstractShaderProgram
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.util.kgl.KglUniformLocation

/**
 * Draws batched placemark icons, leaders and label glyphs ([DrawableQuadBatch]). The vertex shader does per icon what
 * [earth.worldwind.shape.Placemark] does on the CPU for each icon: eye-distance scaling, billboard lift along the
 * surface normal, projection with a depth offset ([earth.worldwind.render.RenderContext.projectWithDepth]) and the
 * screen-space image transform (pivot offset, rotation, tilt). A leader is a quad of a screen-space width between its
 * ground point and its place point, selected by a flag in the corner byte. Label glyphs are quads of the icon's kind,
 * colored from their [earth.worldwind.render.GlyphAtlas] coverage ([loadGlyphPass]): each glyph's fill composed over
 * its outline in the fragment stage, plus, in the opaque pass, its fill again one depth step nearer. The fragment stage matches [BasicShaderProgram] without
 * pick mode (picking frames bypass the batch), plus an alpha range that splits a batch into an opaque pass and a soft
 * one.
 */
internal class QuadBatchProgram : AbstractShaderProgram() {
    override var programSources = arrayOf(
        """
            uniform mat4 modelview;  /* with the batch origin folded in */
            uniform mat4 projection;
            uniform vec4 viewport;   /* x, y, width, height */
            uniform vec3 eyePoint;   /* relative to the batch origin */
            uniform vec4 camera;     /* heading, tilt (radians), pixel size per meter of distance, 2D viewing distance (0 in 3D) */
            uniform vec3 depth;      /* horizon distance, depth offset, one step of the depth buffer */
            uniform bool enableTexture;
            uniform mat3 texCoordMatrix;
            uniform float glyphPass; /* 0 icons and leaders, 1 glyphs (fill over outline), 2 glyph fills */

            /* Compact vertex format, see DrawableQuadBatch. */
            attribute vec3 vertexPoint;      /* point relative to the batch origin */
            attribute vec4 vertexFlags;      /* corner (0-3, plus 4 for a leader), rotation and tilt relative to globe, visible */
            attribute vec4 vertexNormal;     /* billboard normal, zero when billboarding is off; leader direction; glyph outline color */
            attribute vec4 vertexSize;       /* width, height, offset x, offset y in quarter pixels (before scaling) */
            attribute vec4 vertexAngles;     /* rotation / pi, tilt / pi, minimum image scale / 32, depth bias in steps */
            attribute vec4 vertexColor;      /* premultiplied */
            attribute float vertexThreshold; /* eye-distance scaling threshold in meters, negative when off; leader length */
            attribute vec2 vertexTexCoord;   /* the corner's texture coordinate: 0 or 1 (icons), an atlas place (glyphs) */

            varying vec2 texCoord;
            varying vec4 color;
            varying vec4 outlineColor; /* a glyph's, premultiplied */

            const float PI = 3.141592653589793;

            void hide() {
                /* Move the vertex outside the clip volume. */
                gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                texCoord = vec2(0.0);
                color = vec4(0.0);
                outlineColor = vec4(0.0);
            }

            /* A leader: a quad of screen-space width from its ground point (corners 0, 1) to its place point
               (corners 2, 3), each vertex at its own end, the other end along the direction by the length. */
            void leader(float corner) {
                vec4 clip = projection * (modelview * vec4(vertexPoint, 1.0));
                /* Corner 0 on the right of the ground-to-place direction, so the quad's triangles face the viewer
                   (back faces are culled). */
                float side = 1.0 - mod(corner, 2.0) * 2.0;
                vec3 other = vertexPoint + vertexNormal.xyz * (corner < 1.5 ? vertexThreshold : -vertexThreshold);
                vec4 otherClip = projection * (modelview * vec4(other, 1.0));
                /* Near plane distance of the perspective projection; an end behind it slides along the leader. */
                float near = projection[3][2] / (projection[2][2] - 1.0) * 1.001;
                if (vertexFlags.w < 0.5 || clip.w < near && otherClip.w < near) {
                    hide();
                    return;
                }
                if (clip.w < near) clip = mix(clip, otherClip, (near - clip.w) / (otherClip.w - clip.w));
                if (otherClip.w < near) otherClip = mix(otherClip, clip, (near - otherClip.w) / (clip.w - otherClip.w));
                vec2 ndc = clip.xy / clip.w;
                vec2 halfViewport = viewport.zw * 0.5;
                /* Ground to place at both ends: a direction towards the other end would flip the perpendicular at
                   the top and twist the quad. */
                vec2 along = (otherClip.xy / otherClip.w - ndc) * halfViewport * (corner < 1.5 ? 1.0 : -1.0);
                float len = length(along);
                vec2 dir = len > 1.0e-4 ? along / len : vec2(1.0, 0.0);
                vec2 shift = vec2(-dir.y, dir.x) * (side * 0.5 * vertexSize.x * 0.25);
                gl_Position = vec4((ndc + shift / halfViewport) * clip.w, clip.z, clip.w);
                texCoord = vec2(0.0);
                color = vertexColor;
                outlineColor = vec4(0.0);
            }

            void main() {
                if (vertexFlags.x > 3.5) {
                    leader(vertexFlags.x - 4.0);
                    return;
                }
                vec3 point = vertexPoint;
                float dist = camera.w > 0.0 ? camera.w : length(point - eyePoint);

                /* Scale distant icons down, between the minimum image scale and 1. */
                float minScale = vertexAngles.z * 32.0;
                float scale = vertexThreshold < 0.0 ? 1.0 : clamp(vertexThreshold / dist, minScale, 1.0);
                vec4 size = vertexSize * (0.25 * scale);

                /* Lift billboarded icons along the surface normal by their offset so they do not cut into the terrain.
                   Glyph quads hold their outline color in the normal and are never billboarded. */
                if (glyphPass < 0.5) point += vertexNormal.xyz * (size.w * camera.z * dist * sin(camera.y));

                vec4 eye = modelview * vec4(point, 1.0);
                vec4 clip = projection * eye;
                float ndcZ = clip.z / clip.w;
                if (vertexFlags.w < 0.5 || clip.w <= 0.0 || ndcZ < -1.0 || ndcZ > 1.0) {
                    /* Clipped by the near or far plane, or hidden. */
                    hide();
                    return;
                }

                /* Pull the point toward the eye with the depth offset applied to the eye Z, inside the horizon. */
                float offset = dist < depth.x ? depth.y : 0.0;
                vec4 clipOffset = projection * vec4(eye.xy, eye.z * (1.0 + offset), eye.w);
                float z = clamp(clipOffset.z / clip.w, -1.0, 1.0);
                vec2 screen = (clip.xy / clip.w * 0.5 + 0.5) * viewport.zw + viewport.xy;
                float screenZ = z * 0.5 + 0.5;

                /* Scale the unit square corner, move the pivot to the origin, rotate it, then tilt it back. */
                vec2 corner = vec2(mod(vertexFlags.x, 2.0), floor(vertexFlags.x * 0.5));
                vec2 p = corner * size.xy - size.zw;
                float imageRotation = vertexAngles.x * PI;
                float imageTilt = vertexAngles.y * PI;
                float rotation = vertexFlags.y > 0.5 ? camera.x - imageRotation : -imageRotation;
                float tilt = vertexFlags.z > 0.5 ? camera.y + imageTilt : imageTilt;
                float c = cos(rotation);
                float s = sin(rotation);
                p = vec2(p.x * c - p.y * s, p.x * s + p.y * c);
                /* The tilt spreads the icon's depth by its height over 2^24, as Placemark's image transform does, so a
                   tilted icon is not clipped by what it stands on, whatever the depth buffer's bits. The bias is in
                   steps of the depth buffer: vertexAngles.w holds it as a raw short. Of icons at one position each
                   later one (insertion order) sits nearer, so it wins as on the individual path; a label sits nearer
                   than its icon, so the icon's soft edges, drawn after it, do not blend over its text. The opaque
                   pass's glyph fills sit one more step nearer than the glyphs, so a neighbouring glyph's outline never
                   covers a fill. */
                float bias = floor(vertexAngles.w * 32767.0 + 0.5) + (glyphPass > 1.5 ? 1.0 : 0.0);
                float windowZ = screenZ - p.y * sin(tilt) / 16777216.0 - bias * depth.z;
                vec3 window = vec3(screen.x + p.x, screen.y + p.y * cos(tilt), windowZ);

                /* Window to clip coordinates, as Matrix4.setToScreenProjection does (viewport origin at 0, 0). */
                gl_Position = vec4(window.x * 2.0 / viewport.z - 1.0, window.y * 2.0 / viewport.w - 1.0,
                    window.z * 2.0 - 1.0, 1.0);

                if (enableTexture) texCoord = (texCoordMatrix * vec3(vertexTexCoord, 1.0)).st;
                color = vertexColor;
                /* A glyph's outline color: premultiplied bytes 0 to 127 in the normal, decoded so that 0 is 0 under
                   both the GLES 2 ((2c + 1) / 255) and GLES 3 (c / 127) signed normalized rules. */
                outlineColor = glyphPass > 0.5 ? clamp((vertexNormal - 1.0 / 255.0) * (255.0 / 254.0), 0.0, 1.0)
                    : vec4(0.0);
            }
        """.trimIndent(),
        """
            #ifdef GL_ES
            precision mediump float;
            #endif

            uniform bool enableTexture;
            uniform float opacity;
            uniform vec2 alphaRange;  /* fragments drawn by this pass: alphaRange.x <= alpha < alphaRange.y */
            uniform float glyphPass;  /* 0 the texture's RGBA (icons), 1 red over green (glyphs), 2 its red (fills) */
            uniform sampler2D texSampler;

            varying vec2 texCoord;
            varying vec4 color;
            varying vec4 outlineColor;

            void main() {
                vec4 texel = enableTexture ? texture2D(texSampler, texCoord) : vec4(1.0);
                if (glyphPass > 0.5) {
                    /* A glyph page holds coverage, not color: fill in red, glyph with outline in green. A glyph is its
                       fill over its outline, composed here as its text image is, so a soft glyph edge is one fragment:
                       blending (or OIT) never separates the fill from the outline. */
                    vec4 fill = color * texel.r;
                    gl_FragColor = (glyphPass > 1.5 ? fill : fill + outlineColor * (texel.g * (1.0 - fill.a))) * opacity;
                } else {
                    /* Modulate the RGBA color with the texel. */
                    gl_FragColor = color * texel * opacity;
                }
                /* Skip near-transparent fragments (filtered icon halos) so they don't write depth, and fragments that
                   belong to the other pass (see DrawableQuadBatch.alphaPass). */
                if (gl_FragColor.a < alphaRange.x || gl_FragColor.a >= alphaRange.y) discard;
            }
        """.trimIndent()
    )
    override val attribBindings = arrayOf(
        "vertexPoint", "vertexFlags", "vertexNormal", "vertexSize", "vertexAngles", "vertexColor", "vertexThreshold",
        "vertexTexCoord"
    )

    private var enableTexture = false
    private val texCoordMatrix = Matrix3()
    private var modelviewId = KglUniformLocation.NONE
    private var projectionId = KglUniformLocation.NONE
    private var viewportId = KglUniformLocation.NONE
    private var eyePointId = KglUniformLocation.NONE
    private var cameraId = KglUniformLocation.NONE
    private var depthId = KglUniformLocation.NONE
    private var opacityId = KglUniformLocation.NONE
    private var alphaRangeId = KglUniformLocation.NONE
    private var enableTextureId = KglUniformLocation.NONE
    private var texCoordMatrixId = KglUniformLocation.NONE
    private var glyphPassId = KglUniformLocation.NONE
    private var glyphPass = GLYPH_PASS_NONE
    private val array = FloatArray(16)

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        modelviewId = gl.getUniformLocation(program, "modelview")
        projectionId = gl.getUniformLocation(program, "projection")
        viewportId = gl.getUniformLocation(program, "viewport")
        eyePointId = gl.getUniformLocation(program, "eyePoint")
        cameraId = gl.getUniformLocation(program, "camera")
        depthId = gl.getUniformLocation(program, "depth")
        opacityId = gl.getUniformLocation(program, "opacity")
        alphaRangeId = gl.getUniformLocation(program, "alphaRange")
        enableTextureId = gl.getUniformLocation(program, "enableTexture")
        gl.uniform1i(enableTextureId, if (enableTexture) 1 else 0)
        texCoordMatrixId = gl.getUniformLocation(program, "texCoordMatrix")
        texCoordMatrix.transposeToArray(array, 0) // 3 x 3 identity matrix
        gl.uniformMatrix3fv(texCoordMatrixId, 1, false, array, 0)
        gl.uniform1i(gl.getUniformLocation(program, "texSampler"), 0) // GL_TEXTURE0
        glyphPassId = gl.getUniformLocation(program, "glyphPass")
        glyphPass = GLYPH_PASS_NONE
        gl.uniform1f(glyphPassId, GLYPH_PASS_NONE.toFloat())
    }

    /**
     * Selects what the next draws are: icons and leaders ([GLYPH_PASS_NONE]), glyphs, each its fill over its outline
     * ([GLYPH_PASS_GLYPH]), or glyph fills alone, one depth step nearer ([GLYPH_PASS_FILL]).
     */
    fun loadGlyphPass(pass: Int) {
        if (glyphPass != pass) {
            glyphPass = pass
            gl.uniform1f(glyphPassId, pass.toFloat())
        }
    }

    /** Loads the camera state of [drawable]'s frame and the fragments its pass draws. Called once per batch. */
    fun loadFrame(drawable: DrawableQuadBatch, depthStep: Float) {
        drawable.modelview.transposeToArray(array, 0)
        gl.uniformMatrix4fv(modelviewId, 1, false, array, 0)
        drawable.projection.transposeToArray(array, 0)
        gl.uniformMatrix4fv(projectionId, 1, false, array, 0)
        gl.uniform4f(viewportId, drawable.viewportX, drawable.viewportY, drawable.viewportWidth, drawable.viewportHeight)
        val eye = drawable.eyePoint
        gl.uniform3f(eyePointId, eye.x.toFloat(), eye.y.toFloat(), eye.z.toFloat())
        gl.uniform4f(cameraId, drawable.heading, drawable.tilt, drawable.pixelSizeFactor, drawable.viewingDistance2D)
        gl.uniform3f(depthId, drawable.horizonDistance, drawable.depthOffset, depthStep)
        gl.uniform1f(opacityId, drawable.opacity)
        when (drawable.alphaPass) {
            DrawableQuadBatch.ALPHA_PASS_OPAQUE -> gl.uniform2f(alphaRangeId, OPAQUE_ALPHA, 2f)
            DrawableQuadBatch.ALPHA_PASS_SOFT -> gl.uniform2f(alphaRangeId, MIN_ALPHA, OPAQUE_ALPHA)
            else -> gl.uniform2f(alphaRangeId, MIN_ALPHA, 2f)
        }
    }

    fun enableTexture(enable: Boolean) {
        if (enableTexture != enable) {
            enableTexture = enable
            gl.uniform1i(enableTextureId, if (enable) 1 else 0)
        }
    }

    fun loadTexCoordMatrix(matrix: Matrix3) {
        if (texCoordMatrix != matrix) {
            texCoordMatrix.copy(matrix)
            matrix.transposeToArray(array, 0)
            gl.uniformMatrix3fv(texCoordMatrixId, 1, false, array, 0)
        }
    }

    override fun createOitVariant() = QuadBatchProgram()

    companion object {
        val KEY = QuadBatchProgram::class
        /** Fragments below this alpha are discarded by every pass. */
        const val MIN_ALPHA = 0.001f
        /** Fragments at or above this alpha (254.5 / 255) are opaque: drawn by the opaque pass, with depth writes. */
        const val OPAQUE_ALPHA = 0.998f
        /** Glyph passes, see [loadGlyphPass]. */
        const val GLYPH_PASS_NONE = 0
        const val GLYPH_PASS_GLYPH = 1
        const val GLYPH_PASS_FILL = 2
    }
}
