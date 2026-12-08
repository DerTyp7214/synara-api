package dev.dertyp.services.schedule

import dev.dertyp.data.TaskKeys
import dev.dertyp.services.SynaraIdService
import dev.dertyp.services.SynaraIdTarget
import kotlinx.coroutines.CancellationException
import org.koin.core.component.inject

@WorkerTask(TaskKeys.SYNARA_ID_BACKFILL, "Synara ID Tag Backfill")
class SynaraIdBackfillWorker : ItemWorker<SynaraIdTarget>("SynaraIdBackfillWorker") {
    private val synaraIdService by inject<SynaraIdService>()

    override val baseThreads = (Runtime.getRuntime().availableProcessors() / 4).coerceAtLeast(1)
    override val resultKey = "processedCount"
    override val emptyMessage = "No songs to tag"
    override val progressEvery = 50
    override val logEvery = 500

    override suspend fun loadItems(): List<SynaraIdTarget> = synaraIdService.targets()

    override suspend fun process(item: SynaraIdTarget): ItemOutcome = try {
        if (synaraIdService.tag(item)) ItemOutcome.SUCCEEDED else ItemOutcome.SKIPPED
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.error("Tagging ${item.path} with the Synara id of ${item.songId} failed: ${e.message}")
        ItemOutcome.FAILED
    }

    override fun startMessage(total: Int) = "Checking the Synara id tag of $total files"

    override fun progressMessage(current: Int, total: Int) = "Checked $current/$total files"

    override fun results(counts: ItemCounts): Map<String, Any?> = mapOf(
        resultKey to counts.processed,
        "taggedCount" to counts.succeeded,
        "skippedCount" to counts.skipped,
        "failedCount" to counts.failed,
    )
}
