package earth.worldwind.tutorials

class VolumetricCloudsFragment: BasicGlobeFragment() {
    /**
     * Creates a new WorldWindow (GLSurfaceView) object with a layer of volumetric clouds
     *
     * @return The WorldWindow object containing the globe.
     */
    override fun createWorldWindow() = super.createWorldWindow().also { VolumetricCloudsTutorial(it.engine).start() }
}
