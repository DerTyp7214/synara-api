package dev.dertyp.services.schedule

import dev.dertyp.data.TaskKeys
import dev.dertyp.services.quiz.QuizService
import org.koin.core.component.inject

@WorkerTask(TaskKeys.QUIZ_EXPIRY, "Quiz Expiry", cron = "15 * * * *")
class QuizExpiryWorker : Worker("QuizExpiryWorker") {
    private val quizService by inject<QuizService>()

    override suspend fun execute(onProgress: suspend (Double, String) -> Unit): Map<String, Any?> {
        onProgress(0.0, "Removing expired quiz bundles")
        val expired = quizService.removeExpiredBundles()
        onProgress(0.5, "Removing orphaned quiz bundles")
        val orphaned = quizService.removeOrphanBundles()
        onProgress(1.0, "Done")
        return mapOf("expiredBundlesRemoved" to expired, "orphanedBundlesRemoved" to orphaned)
    }
}
