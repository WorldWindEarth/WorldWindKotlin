package earth.worldwind.tutorials

class TerrainProfileFragment: BasicGlobeFragment() {
    /**
     * Creates a new WorldWindow (GLSurfaceView) object with a terrain profile across the view
     *
     * @return The WorldWindow object containing the globe.
     */
    override fun createWorldWindow() = super.createWorldWindow().also { TerrainProfileTutorial(it.engine).start() }
}
