package earth.worldwind.shape

/**
 * Which parts of a shape one render call draws. A group whose shapes cross draws every halo before any outline, so no
 * halo covers an outline of the same group.
 */
internal enum class DrawPass {
    /** The halo, the interior and the outline. */
    ALL,
    /** Only the halo. */
    HALO,
    /** The interior and the outline, without the halo. */
    BODY,
}
