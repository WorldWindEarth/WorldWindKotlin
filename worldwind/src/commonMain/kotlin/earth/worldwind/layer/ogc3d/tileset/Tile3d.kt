package earth.worldwind.layer.ogc3d.tileset

import earth.worldwind.geom.BoundingSphere
import earth.worldwind.geom.Matrix4
import earth.worldwind.globe.Globe
import earth.worldwind.layer.ogc3d.content.TileContent
import kotlin.concurrent.Volatile

/** Runtime tree node decoded from `tileset.json`. Mutated only by traversal + streaming. */
class Tile3d internal constructor(
    val boundingVolume: BoundingVolume,
    /** Spec-defined geometric error in meters. */
    val geometricError: Double,
    val refinement: Refinement,
    /** This tile's tile-to-world composed with all ancestors'. */
    val tileToWorld: Matrix4,
    /** Null when this tile is structural (no renderable payload). Cleared when the URI
     *  pointed at an external tileset.json and its root has been grafted into [children]. */
    @Volatile
    var contentUri: String?,
    /** Mutated by external-tileset grafts on the fetch coroutine; read by the render thread. */
    @Volatile
    var children: List<Tile3d>,
    /** When non-null, traversal materialises children via [SubtreeReader]. */
    val implicitTiling: ImplicitTilingDescription? = null,
) {
    private val cachedWorldSphere = BoundingSphere()
    private var cachedWorldSphereValid = false

    fun worldBoundingSphere(globe: Globe): BoundingSphere {
        if (!cachedWorldSphereValid) {
            boundingVolume.worldBoundingSphere(globe, tileToWorld, cachedWorldSphere)
            cachedWorldSphereValid = true
        }
        return cachedWorldSphere
    }

    /** Force [worldBoundingSphere] (and the world OBB) to recompute on next access. Called by
     *  the layer when it rebakes [tileToWorld] (e.g. altitude offset change). */
    internal fun invalidateWorldBoundingSphere() {
        cachedWorldSphereValid = false
        cachedWorldObbValid = false
    }

    /** World-space OBB for `box` volumes: centre (0..2) then half-axes X (3..5), Y (6..8), Z (9..11),
     *  all through [tileToWorld]. Null for region / sphere volumes or non-finite boxes. */
    private var cachedWorldObb: DoubleArray? = null
    private var cachedWorldObbValid = false

    internal fun worldBoundingObb(): DoubleArray? {
        if (!cachedWorldObbValid) {
            cachedWorldObb = (boundingVolume as? BoundingVolume.Box)?.let { box ->
                val v = doubleArrayOf(
                    box.centerX, box.centerY, box.centerZ,
                    box.halfXx, box.halfXy, box.halfXz,
                    box.halfYx, box.halfYy, box.halfYz,
                    box.halfZx, box.halfZy, box.halfZz,
                )
                if (v.any { !it.isFinite() }) return@let null
                val m = tileToWorld.m
                val out = DoubleArray(12)
                // Centre: full affine transform (row-major m).
                out[0] = m[0] * v[0] + m[1] * v[1] + m[2] * v[2] + m[3]
                out[1] = m[4] * v[0] + m[5] * v[1] + m[6] * v[2] + m[7]
                out[2] = m[8] * v[0] + m[9] * v[1] + m[10] * v[2] + m[11]
                // Half-axes: linear part only.
                for (k in 1..3) {
                    val i = k * 3
                    out[i] = m[0] * v[i] + m[1] * v[i + 1] + m[2] * v[i + 2]
                    out[i + 1] = m[4] * v[i] + m[5] * v[i + 1] + m[6] * v[i + 2]
                    out[i + 2] = m[8] * v[i] + m[9] * v[i + 1] + m[10] * v[i + 2]
                }
                out
            }
            cachedWorldObbValid = true
        }
        return cachedWorldObb
    }

    @Volatile var content: TileContent? = null

    @Volatile var loadState: LoadState = LoadState.UNLOADED

    /** Bottom-up "children take over rendering" flag computed by the traverser. */
    var refines: Boolean = false

    /** Set by the traverser when finer descendants are also in selection (skip-LoD).
     *  Drives stencil masking in the draw path so fallback tiles fill only gaps. */
    var isFallback: Boolean = false

    /** Outermost-fallback subtree id (0 = no fallback ancestor → stencil bypassed;
     *  1..255 = inside a fallback subtree). Non-fallback tiles write; fallback tiles
     *  draw where stencil != this id. */
    var stencilId: Int = 0

    /** Set by the traverser when the tile was accepted only as a shadow caster (outside the
     *  view frustum). The layer enqueues it occluder-only: cascade depth pass, no color pass. */
    var isShadowOnly: Boolean = false

    /** Scratch sort key set by [Traverser] each frame for distance-first ordering.
     *  Direct primitive field — avoids the boxed `HashMap<Tile3d, Double>` lookup that
     *  showed up as `Double.valueOf` 271 samples on the main thread at globe scale. */
    var traversalDistance: Double = 0.0

    /** Last frame this tile participated in traversal — read by the layer's cold-subtree sweep. */
    @Volatile var lastSelectedFrame: Long = 0L

    /** Original `.json` URI when [children] were grafted from an external tileset; null otherwise.
     *  Preserved so the sweep can restore the wrapper for re-fetch when the subtree is evicted. */
    @Volatile var graftedFromUri: String? = null

    enum class LoadState {
        UNLOADED,
        FETCHING,
        PARSING,
        LOADED,
        FAILED,
    }
}
