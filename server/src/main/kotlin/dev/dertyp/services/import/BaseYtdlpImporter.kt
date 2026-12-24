package dev.dertyp.services.import

import dev.dertyp.config.ServerConfig
import dev.dertyp.core.process.ExternalTool
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import org.koin.core.component.inject
import java.io.File
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

abstract class BaseYtdlpImporter(
    indexer: IPluginIndexer,
    storageService: IServerStorageService
) : BaseImporter(indexer, storageService) {
    private val serverConfig by inject<ServerConfig>()

    override val tool = ExternalTool("yt-dlp", invalidCommandMessage = "Invalid command")

    private val ytdlpConfigPath: String?
        get() = serverConfig.importers.ytdlp.configPath

    protected fun ytdlp(vararg args: String): MutableList<String> {
        val cmd = mutableListOf("yt-dlp")
        ytdlpConfigPath?.let {
            if (Path(it).exists()) {
                cmd.add("--config-location")
                cmd.add(it)
            }
        }
        cmd.addAll(args)
        return cmd
    }

    /**
     * The audio files a fixed `-o <dir>/<name>.%(ext)s` output template resolves to. Only these are collected
     * for such a command: a modified-since scan would also pick up files of earlier imports whose mtime changed
     * during this run (late tagging, indexing), and it misses a file yt-dlp skipped because it already existed.
     * Templates with any other field than the trailing extension are not resolvable and yield null, so the
     * modified-since scan applies to them (and to commands without `-o`).
     */
    override fun expectedOutputPaths(command: Collection<String>): List<Path>? {
        val args = command.toList()
        val index = args.lastIndexOf("-o")
        val template = args.getOrNull(index + 1)?.takeIf { index >= 0 } ?: return null
        if (!template.endsWith(EXT_SUFFIX)) return null
        val base = template.removeSuffix(EXT_SUFFIX)
        if (base.isBlank() || base.contains("%(")) return null

        val baseFile = File(base).let { if (it.isAbsolute) it else File(workingDirectory ?: return null, base) }
        val dir = baseFile.parentFile?.toPath() ?: return null
        if (!dir.isDirectory()) return emptyList()
        val prefix = baseFile.name + "."
        return dir.listDirectoryEntries()
            .filter { it.name.startsWith(prefix) && it.isRegularFile() && indexer.isAudio(it) }
    }

    companion object {
        private const val EXT_SUFFIX = ".%(ext)s"

        /**
         * The artist tag value: [names] trimmed, blanks dropped, each artist once in first-seen order, joined
         * with [delimiter]. yt-dlp and MusicBrainz credits can repeat an artist (`A, A`), which would end up
         * as a repeated artist in the tag.
         */
        fun joinArtists(names: List<String?>, delimiter: String): String =
            names.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }.distinct().joinToString(delimiter)

        /** POSIX shell single-quoting: the result is read back as exactly [value] by shlex.split. */
        fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        /**
         * The value for `--postprocessor-args`: `ffmpeg:-metadata key='value' ...`. yt-dlp splits it with
         * shlex, so every value is shell-quoted to survive quotes, backslashes and spaces. Null values are
         * skipped.
         */
        fun ffmpegMetadataArgs(fields: List<Pair<String, String?>>): String =
            "ffmpeg:" + fields
                .mapNotNull { (key, value) -> value?.let { "-metadata $key=${shellQuote(it)}" } }
                .joinToString(" ")
    }
}
