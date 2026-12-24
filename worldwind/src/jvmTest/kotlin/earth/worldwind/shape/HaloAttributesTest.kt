package earth.worldwind.shape

import earth.worldwind.geom.Offset
import earth.worldwind.layer.shadow.ShadowMode
import earth.worldwind.render.Color
import earth.worldwind.render.image.ImageSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame

class HaloAttributesTest {
    private val red = Color(1f, 0f, 0f, 1f)

    @Test
    fun shapeAttributesTakeTheHaloInTheirConstructor() {
        val attributes = ShapeAttributes(
            true, true, false, true, false, Color(), Color(), 1f, null, null, true, true, ShadowMode.ENABLED,
            haloWidth = 3f, haloColor = red,
        )

        assertEquals(3f, attributes.haloWidth)
        assertEquals(red, attributes.haloColor)
        assertEquals(ShadowMode.ENABLED, attributes.shadowMode)
    }

    @Test
    fun aShapeAttributesCopyKeepsItsOwnHaloColor() {
        val source = ShapeAttributes().apply { haloWidth = 2f; haloColor = red }

        val copy = ShapeAttributes(source)

        assertEquals(source, copy)
        assertNotSame(source.haloColor, copy.haloColor)
    }

    @Test
    fun placemarkAttributesTakeTheHaloInTheirConstructor() {
        val attributes = PlacemarkAttributes(
            null, Color(), Offset.center(), 1.0, 1.0, 0.0, true, false, true, TextAttributes(), ShapeAttributes(),
            haloWidth = 4f, haloColor = red,
        )

        assertEquals(4f, attributes.haloWidth)
        assertEquals(red, attributes.haloColor)
    }

    @Test
    fun aPlacemarkAttributesCopyKeepsItsOwnHaloColor() {
        val source = PlacemarkAttributes().apply { haloWidth = 2f; haloColor = red }

        val copy = PlacemarkAttributes(source)

        assertEquals(source, copy)
        assertNotSame(source.haloColor, copy.haloColor)
    }

    @Test
    fun theConstructorsCompiledBeforeTheHaloStillExist() {
        val shape = ShapeAttributes::class.java.getConstructor(
            Boolean::class.java, Boolean::class.java, Boolean::class.java, Boolean::class.java, Boolean::class.java,
            Color::class.java, Color::class.java, Float::class.java, ImageSource::class.java, ImageSource::class.java,
            Boolean::class.java, Boolean::class.java, ShadowMode::class.java,
        ).newInstance(true, true, false, true, false, Color(), Color(), 1f, null, null, true, true, ShadowMode.ENABLED)
        val placemark = PlacemarkAttributes::class.java.getConstructor(
            ImageSource::class.java, Color::class.java, Offset::class.java, Double::class.java, Double::class.java,
            Double::class.java, Boolean::class.java, Boolean::class.java, Boolean::class.java, TextAttributes::class.java,
            ShapeAttributes::class.java,
        ).newInstance(null, Color(), Offset.center(), 1.0, 1.0, 0.0, true, false, true, TextAttributes(), ShapeAttributes())

        assertEquals(0f, shape.haloWidth)
        assertEquals(0f, placemark.haloWidth)
    }
}
