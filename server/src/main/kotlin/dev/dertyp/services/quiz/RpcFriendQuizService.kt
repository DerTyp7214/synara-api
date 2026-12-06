package dev.dertyp.services.quiz

import dev.dertyp.data.CreateQuizRequest
import dev.dertyp.data.QuizAvailability
import dev.dertyp.data.QuizBuildProgress
import dev.dertyp.data.QuizDetails
import dev.dertyp.data.QuizEstimate
import dev.dertyp.data.QuizLink
import dev.dertyp.data.QuizQuestionType
import dev.dertyp.data.QuizSummary
import dev.dertyp.data.User
import dev.dertyp.services.IFriendQuizService
import kotlinx.coroutines.flow.Flow

class RpcFriendQuizService(
    private val user: User,
    private val service: QuizService,
) : IFriendQuizService {
    override suspend fun quizAvailability(): QuizAvailability = service.availability(user.id)

    override suspend fun estimateQuiz(questionTypes: List<QuizQuestionType>, clipSeconds: Int): QuizEstimate =
        service.estimateQuiz(questionTypes, clipSeconds)

    override fun createQuiz(request: CreateQuizRequest): Flow<QuizBuildProgress> = service.createQuiz(user.id, request)

    override suspend fun listQuizzes(): List<QuizSummary> = service.listQuizzes(user.id)

    override suspend fun getQuizLink(quizId: String): QuizLink? = service.getQuizLink(user.id, quizId)

    override suspend fun getQuiz(quizId: String): QuizDetails? = service.getQuiz(user.id, quizId)

    override suspend fun markResultsSeen(quizId: String): Boolean = service.markResultsSeen(user.id, quizId)

    override suspend fun endQuiz(quizId: String): Boolean = service.endQuiz(user.id, quizId)

    override suspend fun deleteQuiz(quizId: String): Boolean = service.deleteQuiz(user.id, quizId)
}
