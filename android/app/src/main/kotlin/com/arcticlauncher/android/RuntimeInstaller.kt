package com.arcticlauncher.android

import android.content.Context
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Unpacks assets/runtime.zip (the JDK, LWJGL natives, our GLFW and Mesa) into app storage once
 * per app version. The files are made read-only: Android requires that of code an app loads
 * from its own storage.
 */
object RuntimeInstaller {
    fun dir(context: Context) = File(context.filesDir, "runtime")

    fun ensure(context: Context, onProgress: (String) -> Unit): File {
        val root = dir(context)
        val stamp = File(root, ".installed")
        val version = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toString() +
            "-" + context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        if (stamp.isFile && stamp.readText() == version) return root
        onProgress("Unpacking the Java runtime…")
        root.deleteRecursively()
        root.mkdirs()
        var count = 0
        context.assets.open("runtime.zip").use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val out = File(root, entry.name).canonicalFile
                    require(out.path.startsWith(root.canonicalPath + File.separator)) { "bad entry ${entry.name}" }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zip.copyTo(it) }
                        out.setReadOnly()
                        if (++count % 200 == 0) onProgress("Unpacking the Java runtime… $count files")
                    }
                }
            }
        }
        stamp.writeText(version)
        return root
    }
}
