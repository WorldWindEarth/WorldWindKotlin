package earth.worldwind.tutorials

class AnalyticSurfaceFragment: BasicGlobeFragment() {
    /**
     * Creates a new WorldWindow (GLSurfaceView) object with animated analytic surfaces
     *
     * @return The WorldWindow object containing the globe.
     */
    override fun createWorldWindow() = super.createWorldWindow().also { AnalyticSurfaceTutorial(it.engine).start() }
}
