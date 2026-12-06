package dev.dertyp.services.quiz

import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val quizModule = module {
    singleOf(::QuizService)
}
