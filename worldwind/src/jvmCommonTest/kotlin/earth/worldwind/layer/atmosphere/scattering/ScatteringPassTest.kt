package earth.worldwind.layer.atmosphere.scattering

import kotlin.test.*

class ScatteringPassTest {
    private val plan = ScatteringPass.plan(4)

    @Test
    fun singleScatteringComesFirstAndFillsTheTable() {
        assertEquals(
            listOf(
                ScatteringKernel.TRANSMITTANCE, ScatteringKernel.DIRECT_IRRADIANCE, ScatteringKernel.SINGLE_RAYLEIGH,
                ScatteringKernel.SINGLE_MIE, ScatteringKernel.COPY_SINGLE
            ), plan.take(5).map { it.kernel }
        )
        assertTrue(plan.take(5).none { it.isAdditive })
    }

    @Test
    fun eachFurtherOrderAddsItsIrradianceAndItsScattering() {
        val orders = plan.drop(5).chunked(5)

        assertEquals(3, orders.size)
        orders.forEachIndexed { index, passes ->
            val order = index + 2
            assertEquals(
                listOf(
                    ScatteringKernel.SCATTERING_DENSITY, ScatteringKernel.INDIRECT_IRRADIANCE, ScatteringKernel.COPY_2D,
                    ScatteringKernel.MULTIPLE_SCATTERING, ScatteringKernel.COPY_MULTIPLE
                ), passes.map { it.kernel }
            )
            assertEquals(order, passes[0].order)
            assertEquals(order - 1, passes[1].order)
            assertEquals(listOf(false, false, true, false, true), passes.map { it.isAdditive })
            assertEquals(ScatteringTable.IRRADIANCE, passes[2].target)
            assertEquals(ScatteringTable.SCATTERING, passes[4].target)
        }
    }

    @Test
    fun aPassReadsOnlyTablesDrawnBeforeItAndNeverItsTarget() {
        val drawn = mutableSetOf(ScatteringTable.IRRADIANCE) // cleared before the first pass
        for (pass in plan) {
            assertTrue(drawn.containsAll(pass.kernel.inputs - ScatteringTable.DELTA_MULTIPLE), "${pass.kernel} of order ${pass.order}")
            assertFalse(pass.target in pass.kernel.inputs, "${pass.kernel} reads its target")
            drawn += pass.target
        }
    }

    @Test
    fun onlyScratchTablesAreDroppedWhenTheTablesAreReady() {
        assertEquals(
            setOf(ScatteringTable.TRANSMITTANCE, ScatteringTable.IRRADIANCE, ScatteringTable.SCATTERING),
            ScatteringTable.entries.filterNot { it.isScratch }.toSet()
        )
    }
}
