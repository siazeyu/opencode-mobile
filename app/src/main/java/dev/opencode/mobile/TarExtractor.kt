package dev.opencode.mobile

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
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

    /** 0755 is what createDirectories() produces; only special modes need a chmod. */
    private const val MODE_DEFAULT_DIR = 0x1ED

    fun extractXz(
        input: InputStream,
        destination: File,
        stripComponents: Int = 0,
        onEntry: ((String) -> Unit)? = null
    ) {
        destination.mkdirs()
        val root = destination.toPath().toAbsolutePath().normalize()
        val rootReal = root.toRealPath()
        // Every entry belongs to an already-created directory; remembering them
        // avoids tens of thousands of redundant stat/mkdir calls.
        val createdDirs = HashSet<Path>()

        /**
         * A tar entry could point at a directory that is really a symlink to
         * outside the extraction root (e.g. `dir` -> `/sdcard`), and the next
         * entry would then write through it. Resolve the nearest existing
         * ancestor and reject anything outside the root. Legitimate merged-/usr
         * links (`/lib` -> `usr/lib`) resolve back inside and still pass.
         */
        fun verifyParent(target: Path) {
            var parent: Path? = target.parent
            // Directories created by this extractor are known to be real
            // directories under the root, so the expensive check can be skipped.
            if (parent != null && createdDirs.contains(parent)) return
            while (parent != null && !Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                parent = parent.parent
            }
            if (parent == null) return
            val real = parent.toRealPath()
            if (!real.startsWith(rootReal)) {
                throw SecurityException("Blocked symlink escape: $target")
            }
        }

        /**
         * Resolves a symlink target the way the guest will see it. Absolute
         * targets (`/opt/...`) are guest paths, so they are mapped under the
         * extraction root; anything that leaves the root is rejected.
         */
        fun resolveLink(target: Path, linkName: String): Path {
            val resolved = if (linkName.startsWith("/")) {
                root.resolve(linkName.trimStart('/')).normalize()
            } else {
                (target.parent ?: root).resolve(linkName).normalize()
            }
            if (!resolved.startsWith(root)) {
                throw SecurityException("Blocked symlink target: $linkName")
            }
            return resolved
        }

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
                            // The archive starts with a "./" entry for the
                            // extraction root itself. Its parent is outside the
                            // root by definition, so verifyParent() would
                            // reject the whole install as a symlink escape.
                            if (target == root) {
                                entry = tar.nextEntry
                                continue
                            }

                            when {
                                entry.isDirectory -> {
                                    verifyParent(target)
                                    // A directory entry must not silently follow a
                                    // symlink that leaves the root. Links that
                                    // resolve inside (merged /usr) are kept.
                                    if (Files.isSymbolicLink(target)) {
                                        val real = runCatching { target.toRealPath() }.getOrNull()
                                        if (real == null || !real.startsWith(rootReal)) {
                                            Files.delete(target)
                                        }
                                    }
                                    ensureDir(target)
                                    // Directory modes matter: private dirs and
                                    // the world-writable /tmp would otherwise
                                    // all end up 0755.
                                    if ((entry.mode and 0x1FF) != MODE_DEFAULT_DIR) {
                                        applyMode(target, entry.mode)
                                    }
                                    applySpecialMode(target, entry.mode)
                                }

                                entry.isSymbolicLink -> {
                                    val resolved = resolveLink(target, entry.linkName)
                                    verifyParent(target)
                                    target.parent?.let { ensureDir(it) }
                                    createdDirs.remove(target)
                                    runCatching { Files.deleteIfExists(target) }
                                    // Store absolute guest links as relative links from
                                    // the link's own directory. The guest resolves them
                                    // identically, but a host-side tool (delete, copy,
                                    // find) can no longer follow them out of the rootfs.
                                    val storedTarget = if (entry.linkName.startsWith("/")) {
                                        val parent = runCatching {
                                            (target.parent ?: root).toRealPath()
                                        }.getOrElse { target.parent ?: root }
                                        // Compare against the real root: the
                                        // app's files dir itself may contain a
                                        // symlink on some devices.
                                        val resolvedReal = rootReal
                                            .resolve(entry.linkName.trimStart('/'))
                                            .normalize()
                                        val relative = parent.relativize(resolvedReal)
                                        if (relative.toString().isEmpty()) Paths.get(".") else relative
                                    } else {
                                        Paths.get(entry.linkName)
                                    }
                                    // NIO symlinks are supported on Android 8+, but
                                    // fall back to toybox if the filesystem refuses.
                                    // Both failing would leave the entry missing, so
                                    // abort instead of reporting a successful install.
                                    val created = runCatching {
                                        Files.createSymbolicLink(target, storedTarget)
                                    }.isSuccess || runCatching {
                                        ProcessBuilder(
                                            "/system/bin/ln",
                                            "-s",
                                            storedTarget.toString(),
                                            target.toString()
                                        ).redirectErrorStream(true).start().waitFor() == 0
                                    }.getOrDefault(false)
                                    if (!created) {
                                        throw IOException("无法创建符号链接：${entry.name}")
                                    }
                                }

                                entry.isLink -> {
                                    verifyParent(target)
                                    target.parent?.let { ensureDir(it) }
                                    val linkTarget = root
                                        .resolve(strip(entry.linkName, stripComponents))
                                        .normalize()
                                    if (!linkTarget.startsWith(root)) {
                                        throw SecurityException("Blocked hard link: ${entry.linkName}")
                                    }
                                    // A hard link must resolve to a real file inside
                                    // the root; going through a symlink would let the
                                    // entry read/write outside it.
                                    val realLink = runCatching { linkTarget.toRealPath() }.getOrElse {
                                        throw SecurityException("Blocked hard link: ${entry.linkName}")
                                    }
                                    if (!realLink.startsWith(rootReal)) {
                                        throw SecurityException("Blocked hard link: ${entry.linkName}")
                                    }
                                    runCatching { Files.deleteIfExists(target) }
                                    // Some Android filesystems refuse link(2); a
                                    // copy is an acceptable fallback. If both fail
                                    // the file would be missing, so abort.
                                    val linked = runCatching {
                                        Files.createLink(target, realLink)
                                    }.isSuccess || runCatching {
                                        Files.copy(realLink, target, StandardCopyOption.REPLACE_EXISTING)
                                        true
                                    }.getOrDefault(false)
                                    if (!linked) {
                                        throw IOException("无法创建硬链接：${entry.name}")
                                    }
                                }

                                else -> {
                                    verifyParent(target)
                                    target.parent?.let { ensureDir(it) }
                                    // CREATE/TRUNCATE would follow an existing
                                    // symlink at the destination; replace it, and
                                    // abort if it cannot be removed.
                                    if (Files.isSymbolicLink(target)) {
                                        Files.delete(target)
                                    }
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

    /**
     * PosixFilePermission cannot express the sticky or setgid bits, so the
     * archive's 1777 /tmp and /var/tmp would lose their protection. Let toybox
     * apply the full mode (the same fallback the symlink branch uses).
     */
    private fun applySpecialMode(path: Path, mode: Int) {
        if ((mode and 0x600) == 0) return
        val applied = runCatching {
            ProcessBuilder(
                "/system/bin/chmod",
                Integer.toOctalString(mode and 0xFFF),
                path.toString()
            ).redirectErrorStream(true).start().waitFor() == 0
        }.getOrDefault(false)
        // Losing setgid/sticky does not break the runtime (applyMode already
        // applied the rwx bits), but a silent failure should still be visible.
        // The extractor stays Android-free (it is unit-tested on the JVM), so
        // this goes to stderr instead of android.util.Log.
        if (!applied) {
            System.err.println(
                "TarExtractor: could not apply mode " +
                    "${Integer.toOctalString(mode and 0xFFF)} to $path"
            )
        }
    }
}
