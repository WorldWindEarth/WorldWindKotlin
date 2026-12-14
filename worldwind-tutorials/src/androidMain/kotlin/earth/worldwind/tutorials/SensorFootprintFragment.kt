package earth.worldwind.tutorials

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import earth.worldwind.layer.ViewControlsLayer
import earth.worldwind.layer.WorldMapLayer
import earth.worldwind.render.Color

/**
 * Sensor frames: 100 drones, with a bottom sheet to switch what is drawn while the drones fly,
 * and the measurements over the globe, refreshed twice a second.
 */
class SensorFootprintFragment: BasicGlobeFragment() {
    private lateinit var tutorial: SensorFootprintTutorial
    private val handler = Handler(Looper.getMainLooper())
    private var statusView: TextView? = null
    private var controls: TutorialControlSheet? = null
    private val refresh = object : Runnable {
        override fun run() {
            statusView?.text = tutorial.status
            handler.postDelayed(this, 500)
        }
    }

    /**
     * Creates a new WorldWindow (GLSurfaceView) object with drones drawing their sensor frames.
     *
     * @return The WorldWindow object containing the globe.
     */
    override fun createWorldWindow() = super.createWorldWindow().also {
        // The measurements cover the world map's corner and the sheet the view controls'
        it.engine.layers.run { removeAllLayers(filter { layer -> layer is WorldMapLayer || layer is ViewControlsLayer }) }
        tutorial = SensorFootprintTutorial(it.engine)
        tutorial.isStatusOnGlobe = false
        tutorial.start()
        installDepthPickIndicator(tutorial.picker)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val rootView = super.onCreateView(inflater, container, savedInstanceState) ?: return null
        val sheet = TutorialControlSheet(this, rootView.findViewById<FrameLayout>(R.id.globe))
        val t = tutorial
        val colors = SensorFootprintTutorial.COLORS.map { it.first to it.second.toColorInt() }
        statusView = sheet.status()
        val counts = SensorFootprintTutorial.DRONE_COUNTS
        sheet.segmented("Drones", counts.map { "$it" }, counts.indexOf(t.droneCount).coerceAtLeast(0)) {
            t.setDroneCount(counts[it])
        }
        val hatchings = SensorFootprintTutorial.Hatching.entries
        sheet.segmented("Hatching", hatchings.map { it.label }, t.hatching.ordinal) { t.hatching = hatchings[it] }
        sheet.toggles(
            Triple("Frame", t.isFrameShown) { t.isFrameShown = it },
            Triple("Straight sides", t.isStraightSidesShown) { t.isStraightSidesShown = it },
            Triple("Elevation outline", t.isElevationOutlineShown) { t.isElevationOutlineShown = it },
            Triple("Occlusion", t.isOcclusionEnabled) { t.isOcclusionEnabled = it },
        )
        sheet.layerRow(
            "Seen", t.isSeenShown, { t.isSeenShown = it }, t.seenOpacity, { t.seenOpacity = it },
            colors, t.seenColor.toColorInt(), { t.seenColor = Color(it) }
        )
        sheet.layerRow(
            "Hidden", t.isHiddenShown, { t.isHiddenShown = it }, t.hiddenOpacity, { t.hiddenOpacity = it },
            colors, t.hiddenColor.toColorInt(), { t.hiddenColor = Color(it) }
        )
        sheet.layerRow("Picture", t.isPictureShown, { t.isPictureShown = it }, t.pictureOpacity, { t.pictureOpacity = it })
        sheet.attach()
        controls = sheet
        return rootView
    }

    override fun onDestroyView() {
        controls?.detach()
        controls = null
        statusView = null
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }
}
