package dev.dertyp.services.recommendation

import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.util.UUID

@EnabledIfEnvironmentVariable(named = "SYNARA_EVAL_DB_URL", matches = ".+")
class TasteEvaluationLiveTest {
    @Test
    fun `evaluate the ranking configurations on a real library`() {
        val url = System.getenv("SYNARA_EVAL_DB_URL")
        val userId = UUID.fromString(System.getenv("SYNARA_EVAL_USER_ID"))
        val readOnly = DatabaseConfig { defaultReadOnly = true }
        val database = Database.connect(
            if (url.startsWith("jdbc:sqlite:")) url + (if ('?' in url) "&" else "?") + "open_mode=1" else url,
            user = System.getenv("SYNARA_EVAL_DB_USER").orEmpty(),
            password = System.getenv("SYNARA_EVAL_DB_PASSWORD").orEmpty(),
            databaseConfig = readOnly,
        )

        val library = TasteLibrary.load(database, userId, System.getenv("SYNARA_EVAL_MODEL_VERSION"))
        val evaluation = TasteEvaluator(library.songs).evaluate(library.superLiked)

        val file = evaluation.write("live", "Taste ranking evaluation, model ${library.model ?: "trained song vectors"}")
        println("Written to ${file.absolutePath}")
    }
}
