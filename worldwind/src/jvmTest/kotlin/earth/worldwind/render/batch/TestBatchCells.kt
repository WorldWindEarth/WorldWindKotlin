package earth.worldwind.render.batch

import earth.worldwind.geom.Camera
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.render.RenderContext

/** A member of [TestBatchCells]: its extent (none while null), and the cell it was placed in. */
internal class TestMember(val extent: CellExtent?) {
    var cell: TestCell? = null
    var isPlaced = true
}

/** A cell of [TestBatchCells] holding its members in a list, with bounds at [boundsPoint] after each frame. */
internal class TestCell(override val owner: TestBatchCells, node: BatchCells.Node<*>?) : BatchCell(node) {
    val members = ArrayList<TestMember>()
    /** A point the cell's bounds are set to at the end of its frame, or null to leave it without bounds. */
    var boundsPoint: Vec3? = null
    override val memberCount get() = members.size

    override fun beginFrame(rc: RenderContext) = resetBounds()

    override fun endFrame(rc: RenderContext) {
        // Members not rendered this frame leave the cell, as a slot cell's eviction does.
        members.removeAll { member -> (member !in owner.rendered).also { if (it && member.cell === this) member.cell = null } }
        val point = boundsPoint ?: return
        includeInBounds(point)
        commitBounds(0.0)
    }

    override fun clear() {
        for (member in members) if (member.cell === this) member.cell = null
        members.clear()
    }

    override fun detachMember(member: Any) {
        if ((member as TestMember).cell === this) member.cell = null
    }
}

/** A [BatchCells] index that records how each member was rendered. */
internal class TestBatchCells(maxCellMembers: Int = 100, offset: Globe.Offset = Globe.Offset.Center) :
    BatchCells<TestMember, TestCell>(offset, maxCellMembers) {
    val rendered = ArrayList<TestMember>()
    val unplaced = ArrayList<TestMember>()
    val culled = ArrayList<TestMember>()

    override fun createCell(node: Node<TestCell>) = TestCell(this, node)
    override fun cachedCellOf(member: TestMember) = member.cell
    override fun isAtCachedLocation(member: TestMember) = member.isPlaced
    override fun extentOf(rc: RenderContext, member: TestMember, result: CellExtent) =
        member.extent?.let { result.copy(it); true } ?: false

    override fun renderInCell(rc: RenderContext, member: TestMember, cell: TestCell) {
        if (member.cell !== cell) {
            member.cell?.members?.remove(member)
            member.cell = cell
            cell.members.add(member)
        }
        member.isPlaced = true
        rendered.add(member)
    }

    override fun renderForPick(rc: RenderContext, member: TestMember) {}
    override fun renderUnplaced(rc: RenderContext, member: TestMember) { unplaced.add(member) }
    override fun onCulled(rc: RenderContext, member: TestMember, cell: TestCell) { culled.add(member) }

    override fun moveMembers(from: TestCell) {
        val iterator = from.members.iterator()
        while (iterator.hasNext()) {
            val member = iterator.next()
            val target = cellFor(member.extent!!)
            if (target !== from) {
                iterator.remove()
                member.cell = target
                target.members.add(member)
            }
        }
    }

    fun frame(rc: RenderContext, members: List<TestMember>) {
        rendered.clear(); unplaced.clear(); culled.clear()
        beginFrame(rc)
        for (member in members) render(rc, member)
        endFrame(rc)
    }
}

/** A render context of a window with its own globe, enough for culling. */
internal fun testWindow(globe: Globe = Globe()) = RenderContext().also {
    it.globe = globe
    it.globeState = globe.state
    it.camera = Camera()
    it.viewport.set(0, 0, 1000, 1000)
}
