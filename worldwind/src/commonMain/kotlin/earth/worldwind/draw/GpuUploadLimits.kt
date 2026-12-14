package earth.worldwind.draw

/**
 * Limits on the per-frame time budget of [GpuUploadScheduler]. Read-only, so a value can pass
 * from the render thread to the GL thread with the [earth.worldwind.frame.Frame].
 *
 * @param isBudgeted when false, every requested upload runs to completion in the frame it is
 * requested, with no budget (for comparison runs).
 * @param targetFrameNanos the frame time the budget aims for: 60 fps by default.
 * @param minBudgetNanos the least upload time a frame gets, even when its other GL work already
 * fills the target frame time.
 * @param maxBudgetNanos the most upload time a frame gets, however little other GL work it has.
 */
data class GpuUploadLimits(
    val isBudgeted: Boolean = true,
    val targetFrameNanos: Long = 16_666_667L,
    val minBudgetNanos: Long = 1_000_000L,
    val maxBudgetNanos: Long = 8_000_000L,
) {
    init {
        require(targetFrameNanos > 0) { "targetFrameNanos must be positive" }
        require(minBudgetNanos in 0..maxBudgetNanos) { "need 0 <= minBudgetNanos <= maxBudgetNanos" }
    }
}
