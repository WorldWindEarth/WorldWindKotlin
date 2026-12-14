package earth.worldwind.render

import kotlin.jvm.JvmOverloads

abstract class AbstractRenderable @JvmOverloads constructor(override var displayName: String? = null): Renderable {
    override var isEnabled = true
    override var isPickEnabled = true
    override var pickDelegate: Any? = null
    override var zOrder = 0.0
    private var userProperties: MutableMap<Any, Any>? = null
    /**
     * This renderable's slots in the batch indexes ([earth.worldwind.render.batch.BatchCells]) of the layer it is drawn
     * through, one per index (see [earth.worldwind.render.batch.BatchSlotStore]); null while it is drawn individually.
     */
    internal var batchSlots: Any? = null

    @Suppress("UNCHECKED_CAST")
    override fun <T> getUserProperty(key: Any) = userProperties?.get(key) as? T

    override fun putUserProperty(key: Any, value: Any): Any? {
        val userProperties = userProperties ?: mutableMapOf<Any, Any>().also { userProperties = it }
        return userProperties.put(key, value)
    }

    override fun removeUserProperty(key: Any) = userProperties?.remove(key)

    override fun hasUserProperty(key: Any) = userProperties?.containsKey(key) == true

    override fun render(rc: RenderContext) { if (isEnabled && (isPickEnabled || !rc.isPickMode)) doRender(rc) }

    protected abstract fun doRender(rc: RenderContext)
}