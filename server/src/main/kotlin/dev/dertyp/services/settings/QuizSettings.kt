package dev.dertyp.services.settings

object QuizSettings {
    val GROUP = ServerSettingGroup("quiz", "serverSettings.group.quiz")

    val ENABLED = ServerSetting.Bool(
        key = "quiz.enabled",
        group = GROUP,
        titleKey = "serverSettings.quiz.enabled",
        helperKey = "serverSettings.quiz.enabled.helper",
        default = true,
    )

    val MAX_ACTIVE_PER_USER = ServerSetting.IntRange(
        key = "quiz.maxActivePerUser",
        group = GROUP,
        titleKey = "serverSettings.quiz.maxActivePerUser",
        helperKey = "serverSettings.quiz.maxActivePerUser.helper",
        default = 10,
        min = 1,
        max = 50,
    )

    val VARIANTS_PER_QUESTION = ServerSetting.IntRange(
        key = "quiz.variantsPerQuestion",
        group = GROUP,
        titleKey = "serverSettings.quiz.variantsPerQuestion",
        helperKey = "serverSettings.quiz.variantsPerQuestion.helper",
        default = 3,
        min = 1,
        max = 5,
    )

    val all: List<ServerSetting<*>> = listOf(ENABLED, MAX_ACTIVE_PER_USER, VARIANTS_PER_QUESTION)
}
