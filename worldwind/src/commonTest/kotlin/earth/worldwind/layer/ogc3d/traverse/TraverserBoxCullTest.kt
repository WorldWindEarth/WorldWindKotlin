package earth.worldwind.layer.ogc3d.traverse

import earth.worldwind.geom.Camera
import earth.worldwind.geom.Matrix4
import earth.worldwind.globe.Globe
import earth.worldwind.layer.ogc3d.tileset.BoundingVolume
import earth.worldwind.layer.ogc3d.tileset.Refinement
import earth.worldwind.layer.ogc3d.tileset.Tile3d
import earth.worldwind.layer.ogc3d.tileset.Tileset
import earth.worldwind.render.RenderContext
import kotlin.test.Test
import kotlin.test.assertTrue

/** The oriented box decides what is drawn; the bounding sphere still decides what is traversed. */
class TraverserBoxCullTest {
    @Test fun aChildInViewIsTraversedWhenItsParentsBoxIsNot() {
        // The parent's flat box lies beside the unit frustum while its sphere reaches in; its child, which
        // reaches outside the parent's box as in many real tilesets, is in view.
        val child = tile("child.glb", FINE_ERROR, BoundingVolume.Box(0.5, 0.0, 0.0, 0.4, 0.0, 0.0, 0.0, 0.4, 0.0, 0.0, 0.0, 0.4))
        val parent = tile("parent.glb", COARSE_ERROR, OUTSIDE_FLAT_BOX, child)

        val requested = Traverser().traverse(renderContext(), tileset(parent)).requestedTiles

        assertTrue(child in requested, "a parent's box must not hide a child in view")
    }

    private fun tile(contentUri: String?, geometricError: Double, volume: BoundingVolume, vararg children: Tile3d) =
        Tile3d(
            boundingVolume = volume,
            geometricError = geometricError,
            refinement = Refinement.REPLACE,
            tileToWorld = Matrix4(),
            contentUri = contentUri,
            children = children.toList(),
        )

    private fun tileset(root: Tile3d) = Tileset(
        root = root,
        geometricError = root.geometricError,
        gltfUpAxis = null,
        assetVersion = "1.1",
        extensionsUsed = emptyList(),
    )

    /** A unit-cube frustum around the tiles, seen from 10 m away. */
    private fun renderContext() = RenderContext().apply {
        globe = Globe()
        camera = Camera()
        viewport.set(0, 0, 1000, 1000)
        frustum.setToUnitFrustum()
        cameraPoint.set(0.0, 0.0, 10.0)
    }

    companion object {
        /** x in [2, 3], long along y: its sphere reaches into the unit cube, the box does not. */
        private val OUTSIDE_FLAT_BOX = BoundingVolume.Box(2.5, 0.0, 0.0, 0.5, 0.0, 0.0, 0.0, 3.0, 0.0, 0.0, 0.0, 0.1)
        /** Far above the default 16 px budget at 10 m. */
        private const val COARSE_ERROR = 1000.0
        /** Far below the default 16 px budget at 10 m. */
        private const val FINE_ERROR = 0.001
    }
}
