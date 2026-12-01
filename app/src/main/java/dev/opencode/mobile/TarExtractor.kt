package dev.opencode.mobile

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission

/**
 * Streaming tar.xz extractor with symlink/hardlink support and path-traversal
 * protection. Used for the bundled Ubuntu rootfs.
 */
object TarExtractor {

    /** 128 KiB keeps the 270 MB opencode binary from crawling through 8 KiB copies. */
    private const val COPY_BUFFER_BYTES = 128 * 1024

    /** 0644 is what the filesystem already produces; skip the extra chmod syscall. */
    private const val MODE_DEFAULT_FILE = 0x1A4

    fun extractXz(
        input: InputStream,
        destination: File,
        stripComponents: Int = 0,
        onEntry: ((String) -> Unit)? = null
    ) {
        destination.mkdirs()
        val root = destination.toPath().toAbsolutePath().normalize()
        // Every entry belongs to an already-created directory; remembering them
        // avoids tens of thousands of redundant stat/mkdir calls.
        val createdDirs = HashSet<Path>()

        fun ensureDir(path: Path) {
            if (createdDirs.contains(path)) return
            Files.createDirectories(path)
            createdDirs.add(path)
        }

        BufferedInputStream(input, 1 shl 20).use { buffered ->
            XZCompressorInputStream(buffered, true).use { xz ->
                TarArchiveInputStream(xz).use { tar ->
                    var entry: TarArchiveEntry? = tar.nextEntry
                    while (entry != null) {
                        val name = strip(entry.name, stripComponents)
                        if (name.isNotEmpty()) {
                            // Android always uses a UTF-8 filesystem encoding; on a
                            // host JVM with a C locale a non-ASCII entry name would
                            // throw here, so skip instead of aborting the install.
                            val target = try {
                                root.resolve(name).normalize()
                            } catch (e: java.nio.file.InvalidPathException) {
                                entry = tar.nextEntry
                                continue
                            }
                            if (!target.startsWith(root)) {
                                throw SecurityException("Blocked path traversal: ${entry.name}")
                            }

                            when {
                                entry.isDirectory -> {
                                    ensureDir(target)
                                }

                                entry.isSymbolicLink -> {
                                    target.parent?.let { ensureDir(it) }
                                    runCatching { Files.deleteIfExists(target) }
                                    // NIO symlinks are supported on Android 8+, but
                                    // fall back to toybox if the filesystem refuses.
                                    runCatching {
                                        Files.createSymbolicLink(target, Paths.get(entry.linkName))
                                    }.onFailure {
                                        runCatching {
                                            ProcessBuilder("/system/bin/ln", "-s", entry.linkName, target.toString())
                                                .redirectErrorStream(true)
                                                .start()
                                                .waitFor()
                                        }
                                    }
                                }

                                entry.isLink -> {
                                    target.parent?.let { ensureDir(it) }
                                    val linkTarget = root
                                        .resolve(strip(entry.linkName, stripComponents))
                                        .normalize()
                                    if (!linkTarget.startsWith(root)) {
                                        throw SecurityException("Blocked hard link: ${entry.linkName}")
                                    }
                                    runCatching { Files.deleteIfExists(target) }
                                    runCatching { Files.createLink(target, linkTarget) }
                                        .onFailure {
                                            // Some Android filesystems refuse link(2);
                                            // a copy is an acceptable fallback.
                                            runCatching {
                                                Files.copy(linkTarget, target, StandardCopyOption.REPLACE_EXISTING)
                                            }
                                        }
                                }

                                else -> {
                                    target.parent?.let { ensureDir(it) }
                                    copyEntry(tar, target)
                                    applyMode(target, entry.mode)
                                    if (entry.modTime.time > 0) {
                                        runCatching {
                                            Files.setLastModifiedTime(
                                                target,
                                                FileTime.fromMillis(entry.modTime.time)
                                            )
                                        }
                                    }
                                }
                            }
                            onEntry?.invoke(name)
                        }
                        entry = tar.nextEntry
                    }
                }
            }
        }
    }

    private fun copyEntry(input: InputStream, target: Path) {
        Files.newOutputStream(
            target,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE
        ).use { output ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
        }
    }

    private fun strip(name: String, count: Int): String {
        var value = name.replace('\\', '/').trimStart('/')
        repeat(count) {
            val slash = value.indexOf('/')
            if (slash < 0) return ""
            value = value.substring(slash + 1)
        }
        return value.trimEnd('/')
    }

    private fun applyMode(path: Path, mode: Int) {
        if (mode <= 0) return
        if ((mode and 0x1FF) == MODE_DEFAULT_FILE) return
        val permissions = mutableSetOf<PosixFilePermission>()
        if (mode and 0b100_000_000 != 0) permissions += PosixFilePermission.OWNER_READ
        if (mode and 0b010_000_000 != 0) permissions += PosixFilePermission.OWNER_WRITE
        if (mode and 0b001_000_000 != 0) permissions += PosixFilePermission.OWNER_EXECUTE
        if (mode and 0b000_100_000 != 0) permissions += PosixFilePermission.GROUP_READ
        if (mode and 0b000_010_000 != 0) permissions += PosixFilePermission.GROUP_WRITE
        if (mode and 0b000_001_000 != 0) permissions += PosixFilePermission.GROUP_EXECUTE
        if (mode and 0b000_000_100 != 0) permissions += PosixFilePermission.OTHERS_READ
        if (mode and 0b000_000_010 != 0) permissions += PosixFilePermission.OTHERS_WRITE
        if (mode and 0b000_000_001 != 0) permissions += PosixFilePermission.OTHERS_EXECUTE
        runCatching { Files.setPosixFilePermissions(path, permissions) }
    }
}
