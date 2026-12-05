package dev.dertyp.services.schedule

import dev.dertyp.data.TaskKeys
import dev.dertyp.services.BackupService
import org.koin.core.component.inject

@WorkerTask(TaskKeys.DATABASE_BACKUP, "Database Backup", cron = "0 2 * * *")
class DatabaseBackupWorker : Worker("DatabaseBackupWorker") {
    private val backupService by inject<BackupService>()

    companion object {
        const val FILE_NAME = "fileName"
        const val SIZE = "size"
        const val IMAGE_COUNT = "imageCount"
    }

    override suspend fun execute(onProgress: suspend (Double, String) -> Unit): Map<String, Any?> {
        val res = backupService.createBackup { p, l -> onProgress(p, l) }
        return mapOf(FILE_NAME to res.fileName, SIZE to res.size, IMAGE_COUNT to res.imageCount)
    }
}
