package dev.dertyp.core

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

class PathDeleteTest {
    @TempDir
    lateinit var root: Path

    private fun file(vararg parts: String): Path {
        val path = parts.fold(root) { dir, part -> dir.resolve(part) }
        path.parent.createDirectories()
        path.writeText("x")
        return path
    }

    @Test
    fun `deleting the only file removes its now empty folders up to the root`() {
        val target = file("ab", "cd", "ef", "01", "rest.jpeg")

        target.deleteWithEmptyParents(root)

        assertFalse(target.exists())
        assertFalse(root.resolve("ab").exists())
        assertTrue(root.exists())
    }

    @Test
    fun `folders that still hold other entries are kept`() {
        val target = file("ab", "cd", "ef", "01", "rest.jpeg")
        val sibling = file("ab", "cd", "ff", "02", "other.jpeg")

        target.deleteWithEmptyParents(root)

        assertFalse(root.resolve("ab/cd/ef").exists())
        assertTrue(root.resolve("ab/cd").exists())
        assertTrue(sibling.exists())
    }

    @Test
    fun `a missing file still cleans up its empty folders`() {
        val dir = root.resolve("ab/cd/ef/01").createDirectories()

        dir.resolve("gone.jpeg").deleteWithEmptyParents(root)

        assertFalse(root.resolve("ab").exists())
        assertTrue(root.exists())
    }

    @Test
    fun `nothing outside the root is touched`() {
        val outside = root.resolve("outside").createDirectories()
        val inner = root.resolve("store")

        outside.resolve("file.jpeg").deleteWithEmptyParents(inner)

        assertTrue(outside.exists())
    }
}
