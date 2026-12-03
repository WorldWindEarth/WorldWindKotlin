package earth.worldwind.render.oit

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.render.RenderContext
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks [RenderContext.offerTranslucentDrawable]: fallback when OIT is off, one pass per frame when it is on, and
 * children that keep their camera distance for a frame whose OIT targets fail.
 */
class OitRoutingTest {
    private class NoopDrawable : Drawable {
        override fun draw(dc: DrawContext) {}
        override fun recycle() {}
    }

    private lateinit var rc: RenderContext
    private lateinit var queue: DrawableQueue

    @BeforeTest
    fun setUp() {
        rc = RenderContext()
        queue = DrawableQueue()
        rc.drawableQueue = queue
    }

    @Test
    fun inactiveOitLeavesTheDrawableToTheCaller() {
        assertFalse(rc.offerTranslucentDrawable(NoopDrawable(), 1.0))
        assertEquals(0, queue.count)
    }

    @Test
    fun activeOitOffersOnePassHoldingEveryTranslucentDrawable() {
        rc.isOitAvailable = true
        assertTrue(rc.offerTranslucentDrawable(NoopDrawable(), 1.0))
        assertTrue(rc.offerTranslucentDrawable(NoopDrawable(), 1.0))
        assertEquals(1, queue.count, "one pass in the frame queue")
        val pass = queue.getDrawable(0) as DrawableOitPass
        assertSame(pass, rc.oitPass)
        assertEquals(2, pass.children.count)
    }

    @Test
    fun passSortsAfterShapesAndBeforeAlwaysOnTop() {
        rc.isOitAvailable = true
        val near = NoopDrawable()
        val far = NoopDrawable()
        val alwaysOnTop = NoopDrawable()
        rc.offerShapeDrawable(alwaysOnTop, 0.0)
        rc.offerTranslucentDrawable(NoopDrawable(), 1.0)
        rc.offerShapeDrawable(near, 0.25)
        rc.offerShapeDrawable(far, 1.0e6)
        queue.sortDrawables()
        val order = (0 until queue.count).map { queue.getDrawable(it) }
        assertSame(far, order[0])
        assertSame(near, order[1])
        assertTrue(order[2] is DrawableOitPass)
        assertSame(alwaysOnTop, order[3])
    }

    /** Shadow, sightline and probe passes rely on this: translucent drawables are the pass's children. */
    @Test
    fun translucentDrawablesAreChildrenOfThePass() {
        rc.isOitAvailable = true
        val opaque = NoopDrawable()
        val translucent = NoopDrawable()
        rc.offerShapeDrawable(opaque, 1.0)
        rc.offerTranslucentDrawable(translucent, 1.0)
        assertEquals(2, queue.count)
        assertSame(opaque, queue.getDrawable(0))
        val pass = queue.getDrawable(1) as DrawableOitPass
        assertEquals(1, pass.children.count)
        assertSame(translucent, pass.children.getDrawable(0))
    }

    /** A pass that cannot draw OIT sorts its children back to front, as they would have been offered outside it. */
    @Test
    fun childrenSortBackToFrontByTheirOfferedDistance() {
        rc.isOitAvailable = true
        val near = NoopDrawable()
        val far = NoopDrawable()
        val middle = NoopDrawable()
        rc.offerTranslucentDrawable(near, 1.0)
        rc.offerTranslucentDrawable(far, 100.0)
        rc.offerTranslucentDrawable(middle, 10.0)
        val children = rc.oitPass!!.children
        assertSame(near, children.getDrawable(0), "offer order until sorted")
        children.sortDrawables()
        assertSame(far, children.getDrawable(0))
        assertSame(middle, children.getDrawable(1))
        assertSame(near, children.getDrawable(2))
    }
}
