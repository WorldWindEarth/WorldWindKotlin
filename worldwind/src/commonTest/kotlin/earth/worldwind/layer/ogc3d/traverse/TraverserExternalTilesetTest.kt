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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TraverserExternalTilesetTest {
    @Test fun externalTilesetWithinBudgetLoadsWithoutMeshAncestor() {
        val reference = tile(EXTERNAL_URI, FINE_ERROR)
        val root = tile(null, COARSE_ERROR, reference)

        val requested = Traverser().traverse(renderContext(), tileset(root)).requestedTiles

        assertTrue(reference in requested, "an external tileset with nothing above it to draw must load")
    }

    @Test fun externalTilesetWithinBudgetWaitsUnderMeshAncestor() {
        val reference = tile(EXTERNAL_URI, FINE_ERROR)
        val root = tile("root.glb", COARSE_ERROR, reference)

        val requested = Traverser().traverse(renderContext(), tileset(root)).requestedTiles

        assertFalse(reference in requested, "a mesh ancestor stands in for an external tileset within budget")
    }

    private fun tile(contentUri: String?, geometricError: Double, vararg children: Tile3d) = Tile3d(
        boundingVolume = BoundingVolume.Sphere(0.0, 0.0, 0.0, 0.5),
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
        private const val EXTERNAL_URI = "sub/tileset.json"
        /** Far above the default 16 px budget at 10 m. */
        private const val COARSE_ERROR = 1000.0
        /** Far below the default 16 px budget at 10 m. */
        private const val FINE_ERROR = 0.001
    }
}
