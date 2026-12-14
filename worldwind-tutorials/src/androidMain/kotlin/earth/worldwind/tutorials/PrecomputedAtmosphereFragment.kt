package earth.worldwind.tutorials

class PrecomputedAtmosphereFragment: BasicGlobeFragment() {
    /**
     * Creates a new WorldWindow (GLSurfaceView) object with the atmosphere drawn from precomputed scattering tables
     *
     * @return The WorldWindow object containing the globe.
     */
    override fun createWorldWindow() = super.createWorldWindow().also { PrecomputedAtmosphereTutorial(it.engine).start() }
}
