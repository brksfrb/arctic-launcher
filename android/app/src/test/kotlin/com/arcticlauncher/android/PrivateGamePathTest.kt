package com.arcticlauncher.android

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivateGamePathTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun acceptsPrivatePathsAndRejectsEscapes() {
        val root = folder.newFolder("private")
        val sibling = folder.newFolder("private-other")
        val output = File(root, "logs/game.log")
        assertEquals(output.canonicalFile, privateGamePath(output.path, listOf(root)))
        assertNull(privateGamePath(null, listOf(root)))
        assertNull(privateGamePath("logs/game.log", listOf(root)))
        assertNull(privateGamePath(root.path, listOf(root)))
        assertNull(privateGamePath(File(sibling, "game.log").path, listOf(root)))
        assertNull(privateGamePath(File(root, "../private-other/game.log").path, listOf(root)))

        val alias = File(folder.root, "private-alias")
        Files.createSymbolicLink(alias.toPath(), root.toPath())
        assertEquals(output.canonicalFile, privateGamePath(File(alias, "logs/game.log").path, listOf(root)))

        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), sibling.toPath())
        assertNull(privateGamePath(link.path, listOf(root)))

        val dangling = File(root, "dangling.log")
        Files.createSymbolicLink(dangling.toPath(), File(sibling, "missing.log").toPath())
        assertNull(privateGamePath(dangling.path, listOf(root)))
    }
}
