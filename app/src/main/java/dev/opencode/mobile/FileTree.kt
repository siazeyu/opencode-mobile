package dev.opencode.mobile

import java.io.File
import java.nio.file.Files

/**
 * Filesystem helpers that do not follow symbolic links.
 *
 * Kotlin's `File.deleteRecursively()` uses `File.isDirectory()` / `listFiles()`,
 * which follow directory symlinks. A rootfs entry like `evil -> /sdcard` would
 * therefore make a "clean the old runtime" pass delete the phone's storage.
 * This walker deletes a symlink itself instead of descending into its target.
 */
object FileTree {

    fun deleteNoFollow(file: File): Boolean {
        val path = file.toPath()
        // Check the link itself first: File.isDirectory() would follow it.
        if (Files.isSymbolicLink(path)) return file.delete()
        if (!file.exists()) return true
        if (!file.isDirectory) return file.delete()

        val children = file.listFiles() ?: return file.delete()
        var ok = true
        for (child in children) {
            if (!deleteNoFollow(child)) ok = false
        }
        return file.delete() && ok
    }
}
