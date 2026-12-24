package dev.dertyp.services.import

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class YtdlpMetadataArgsTest {
    /** POSIX shlex.split (as yt-dlp applies to --postprocessor-args): quotes, backslash escapes, whitespace. */
    private fun shlexSplit(input: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inToken = false
        var i = 0
        while (i < input.length) {
            val c = input[i]
            when {
                c == '\'' -> {
                    inToken = true
                    val end = input.indexOf('\'', i + 1)
                    require(end >= 0) { "No closing quotation" }
                    current.append(input, i + 1, end)
                    i = end
                }

                c == '"' -> {
                    inToken = true
                    i++
                    while (true) {
                        require(i < input.length) { "No closing quotation" }
                        val d = input[i]
                        if (d == '"') break
                        if (d == '\\' && i + 1 < input.length && input[i + 1] in "\"\\") {
                            current.append(input[i + 1])
                            i += 2
                            continue
                        }
                        current.append(d)
                        i++
                    }
                }

                c == '\\' -> {
                    inToken = true
                    require(i + 1 < input.length) { "No escaped character" }
                    current.append(input[i + 1])
                    i++
                }

                c.isWhitespace() -> if (inToken) {
                    tokens.add(current.toString())
                    current.clear()
                    inToken = false
                }

                else -> {
                    inToken = true
                    current.append(c)
                }
            }
            i++
        }
        if (inToken) tokens.add(current.toString())
        return tokens
    }

    private val trickyValues = listOf(
        "Don't Stop Me Now",
        "It's 'quoted' twice''",
        "Say \"hello\"",
        "Back\\slash \\' mix",
        "  leading and trailing spaces  ",
        "Björk – Jóga ♪ 日本語 🎵",
        "\$HOME `cmd` ; & | * ?",
        "Kate Bush - Wuthering Heights (New Vocal) (Audio)",
        "'",
        "",
    )

    @Test
    fun `every value survives the shlex split as one argument`() {
        for (value in trickyValues) {
            val arg = BaseYtdlpImporter.ffmpegMetadataArgs(
                listOf("title" to value, "artist" to "O'Connor", "album" to null, "date" to "2024")
            )
            assertEquals(true, arg.startsWith("ffmpeg:"), arg)
            assertEquals(
                listOf("-metadata", "title=$value", "-metadata", "artist=O'Connor", "-metadata", "date=2024"),
                shlexSplit(arg.removePrefix("ffmpeg:")),
                "value: $value"
            )
        }
    }

    @Test
    fun `shellQuote round-trips single values`() {
        for (value in trickyValues) {
            assertEquals(listOf(value), shlexSplit(BaseYtdlpImporter.shellQuote(value)), "value: $value")
        }
    }

    @Test
    fun `joinArtists keeps each artist once in first-seen order`() {
        assertEquals("Silas Hawke", BaseYtdlpImporter.joinArtists(listOf("Silas Hawke", "Silas Hawke"), ";"))
        assertEquals(
            "Wolf Ketcher;Chad Larose",
            BaseYtdlpImporter.joinArtists(" Wolf Ketcher, Chad Larose ,Wolf Ketcher".split(","), ";")
        )
        assertEquals("A;B", BaseYtdlpImporter.joinArtists(listOf("A", null, " ", "B", "A "), ";"))
        assertEquals("", BaseYtdlpImporter.joinArtists(emptyList(), ";"))
    }

    @Test
    fun `the test splitter rejects the old unescaped quoting like yt-dlp does`() {
        val old = "-metadata title='Don't Stop'"
        val error = runCatching { shlexSplit(old) }.exceptionOrNull()
        assertEquals("No closing quotation", error?.message)
    }
}
