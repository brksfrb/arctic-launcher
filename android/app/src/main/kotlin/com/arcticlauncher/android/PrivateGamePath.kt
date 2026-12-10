package com.arcticlauncher.android

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Return the canonical path only for absolute descendants of the app's private directories. */
internal fun privateGamePath(path: String?, roots: List<File>): File? {
    if (path.isNullOrEmpty()) return null
    val file = File(path)
    if (!file.isAbsolute) return null
    return try {
        val canonical = file.canonicalFile
        if (roots.none { canonical.path.startsWith(it.canonicalPath + File.separator) }) return null
        // A dangling symlink may survive canonicalization, even when its target is writable.
        canonical.takeUnless { candidate ->
            generateSequence(candidate) { it.parentFile }.any { Files.isSymbolicLink(it.toPath()) }
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
