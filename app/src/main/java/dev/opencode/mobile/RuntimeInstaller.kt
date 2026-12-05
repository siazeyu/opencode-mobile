package dev.opencode.mobile

import android.content.Context
import android.net.ConnectivityManager
import android.os.StatFs
import java.io.File
import java.io.FilterInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException

/**
 * Installs the runtime that ships inside the APK. No network access is needed:
 * Ubuntu, Node, the OpenCode CLI and the OpenChamber web UI are all packed into
 * assets/runtime-arm64.tar.xz (built by scripts/build-runtime.sh).
 */
class RuntimeInstaller(private val context: Context) {

    private val runtimeDir = File(context.filesDir, "runtime")
    private val rootfsDir = File(runtimeDir, "rootfs")
    private val workspaceDir = File(context.filesDir, "workspace")

    /**
     * The guest's /root, kept outside the rootfs and bind-mounted at start.
     * Re-extracting the runtime (every asset version bump) replaces the rootfs
     * but never touches this directory, so sessions, credentials, shell history
     * and anything else the agent writes under ~ survive app/runtime updates.
     */
    private val homeDir = File(context.filesDir, "home")

    private val readyMarker = File(runtimeDir, ".ready")

    fun isReady(): Boolean {
        if (!readyMarker.isFile) return false
        val version = assetVersion()
        // A missing/empty marker means the APK is incomplete; never treat that
        // as a usable runtime.
        if (version.isBlank()) return false
        if (readyMarker.readText().trim() != version) return false
        return File(rootfsDir, "usr/local/bin/oc-runtime").isFile &&
            File(rootfsDir, "opt/opencode/lib/node_modules/@openchamber/web").isDirectory
    }

    /** Value of assets/runtime-version.txt; the UI uses it to drop a stale WebView cache. */
    fun assetVersion(): String = runCatching {
        context.assets.open(ASSET_VERSION).bufferedReader().use { it.readText().trim() }
    }.getOrDefault("")

    /**
     * @param isCancelled polled between entries so the Stop button can abort a
     *   first install instead of letting proot start after the service stopped.
     */
    fun ensure(onProgress: (String) -> Unit, isCancelled: () -> Boolean = { false }) {
        val version = assetVersion()
        if (version.isBlank()) {
            throw IllegalStateException(
                "内置运行时版本标记缺失（APK 不完整），请重新安装应用。"
            )
        }
        workspaceDir.mkdirs()
        ensureHomeDirs()

        if (isReady()) {
            // An install created before the home split still keeps everything
            // inside the rootfs; move it out exactly once.
            migrateLegacyHome(onProgress)
            repairGuestModes()
            onProgress("运行时已就绪")
            return
        }

        runtimeDir.mkdirs()

        val assetSize = runCatching { context.assets.openFd(ASSET_RUNTIME).use { it.length } }
            .getOrDefault(0L)
        // Check space before deleting the old rootfs: a failed upgrade must not
        // leave the user with neither the old runtime nor the new one.
        // The xz payload expands to roughly 4x its size; the extra margin covers
        // the APK itself, logs and the persistent home next to the rootfs.
        val needed = if (assetSize > 0) assetSize * SPACE_MULTIPLIER else DEFAULT_NEEDED_BYTES
        val free = StatFs(context.filesDir.absolutePath).availableBytes
        if (free < needed) {
            throw IllegalStateException(
                "存储空间不足：需要约 ${needed / 1024 / 1024} MB，可用 ${free / 1024 / 1024} MB"
            )
        }

        // The old rootfs is about to be deleted: rescue anything the user
        // created inside it into the persistent home first. If that fails, keep
        // the old runtime instead of deleting data that could not be copied.
        val migrated = migrateLegacyHome(onProgress)
        if (migrated > 0) {
            throw IllegalStateException(
                "有 $migrated 个旧文件未能迁移到持久目录，已保留旧运行时；请检查 files/home 后重试"
            )
        }
        if (isCancelled()) throw CancellationException("runtime install cancelled")
        // A partial extraction from a previous failed launch must not be reused.
        if (rootfsDir.exists()) {
            // Some FUSE-backed filesystems report "directory not empty" on the
            // first pass; a second recursive delete usually wins. Never follow
            // symlinks: a rootfs link to /sdcard must not delete the phone.
            var deleted = FileTree.deleteNoFollow(rootfsDir)
            if (!deleted) deleted = FileTree.deleteNoFollow(rootfsDir)
            if (!deleted || rootfsDir.exists()) {
                throw IllegalStateException("无法清理旧的运行时目录：${rootfsDir.absolutePath}")
            }
        }
        rootfsDir.mkdirs()

        onProgress("正在解压内置运行时（首次启动，约需 1–3 分钟）…")
        var consumed = 0L
        var entries = 0
        var lastPercent = -1
        context.assets.open(ASSET_RUNTIME).use { raw ->
            val counting = object : FilterInputStream(raw) {
                override fun read(): Int = super.read().also { if (it >= 0) consumed++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) consumed += it }
            }
            TarExtractor.extractXz(counting, rootfsDir) {
                entries++
                if (isCancelled()) throw CancellationException("runtime install cancelled")
                if (assetSize > 0) {
                    val percent = (consumed * 100 / assetSize).toInt()
                    if (percent != lastPercent) {
                        lastPercent = percent
                        onProgress("正在解压运行时… $percent%")
                    }
                } else if (entries % 500 == 0) {
                    onProgress("正在解压运行时… 已写入 $entries 个文件")
                }
            }
        }

        if (isCancelled()) throw CancellationException("runtime install cancelled")
        onProgress("正在写入基础配置…")
        prepareGuest()
        if (isCancelled()) throw CancellationException("runtime install cancelled")
        readyMarker.writeText(version)
        onProgress("运行时解压完成（${consumed / 1024 / 1024} MB 压缩数据）")
    }

    private fun prepareGuest() {
        File(rootfsDir, "tmp").mkdirs()
        File(rootfsDir, "root/workspace").mkdirs()
        File(rootfsDir, "root/.config/opencode").mkdirs()
        File(rootfsDir, "root/.local/share/opencode").mkdirs()
        File(rootfsDir, "root/.cache").mkdirs()
        File(rootfsDir, "etc").mkdirs()
        // Copy the image's dotfiles into the persistent home, without ever
        // overwriting something the user already has there.
        ensureHomeDirs()
        preserveHome()
        repairGuestModes()
        refreshNetwork()
    }

    /**
     * PosixFilePermission cannot express the sticky bit, so a rootfs extracted
     * before the extractor kept directory modes has a 0755 /tmp. Repair it once
     * (the marker makes later starts free); fresh installs are already correct.
     */
    private fun repairGuestModes() {
        val marker = File(runtimeDir, MODE_MARKER)
        if (marker.isFile) return
        val tmp = File(rootfsDir, "tmp")
        if (!tmp.isDirectory) return
        val repaired = runCatching {
            ProcessBuilder("/system/bin/chmod", "1777", tmp.absolutePath)
                .redirectErrorStream(true)
                .start()
                .waitFor() == 0
        }.getOrDefault(false)
        if (repaired) runCatching { marker.writeText("1") }
    }

    /**
     * One-time move of an install that kept its data inside the rootfs. The
     * marker makes later starts cheap: without it every start would walk the
     * whole (possibly large) session tree. It is only written when every file
     * was copied, so a failed merge is retried on the next start instead of
     * looking complete while files are missing.
     */
    private fun migrateLegacyHome(onProgress: (String) -> Unit): Int {
        val marker = File(homeDir, HOME_MARKER)
        if (marker.isFile) return 0
        if (File(rootfsDir, "root").isDirectory && homeDir.list()?.isNotEmpty() == true) {
            onProgress("正在把旧版数据迁移到持久目录…")
        }
        val failures = preserveHome()
        if (failures == 0) {
            runCatching { marker.writeText(assetVersion()) }
        } else {
            onProgress("有 $failures 个文件未能迁移，下次启动会重试")
        }
        return failures
    }

    /**
     * Mount points and the two directories the CLI insists on. They live in the
     * persistent home because that is what gets bind-mounted at /root; the
     * same paths inside the rootfs are hidden once the runtime starts.
     */
    private fun ensureHomeDirs() {
        homeDir.mkdirs()
        listOf(
            "",
            "workspace",
            "disks",
            ".config/opencode",
            ".local/share/opencode",
            ".cache"
        ).forEach { File(homeDir, it).mkdirs() }
        // "storage" is deliberately absent: ProotLauncher creates it only when
        // the shared-storage permission is granted, and oc-runtime links
        // /sdcard whenever it exists.
    }

    /**
     * Merges the current rootfs /root into [homeDir], never overwriting a file
     * that already exists. Used to migrate a pre-home-split install and to seed
     * a fresh home with the image dotfiles after extraction.
     *
     * workspace/storage/disks are bind mount points handled by ProotLauncher;
     * .cache is rebuilt on demand and would only slow the upgrade down.
     *
     * @return the number of entries that could not be copied.
     */
    private fun preserveHome(): Int {
        val imageRoot = File(rootfsDir, "root")
        if (!imageRoot.isDirectory) return 0
        // A symlinked /root would make the migration read files outside the
        // rootfs; only a real directory is safe to merge.
        if (Files.isSymbolicLink(imageRoot.toPath())) return 0
        homeDir.mkdirs()
        var failures = 0
        imageRoot.listFiles()?.forEach { source ->
            if (source.name in HOME_EXCLUDED) return@forEach
            failures += mergeInto(source, File(homeDir, source.name))
        }
        return failures
    }

    private fun mergeInto(source: File, target: File): Int {
        // Never follow a symlink out of the rootfs: a link in the image's
        // /root could otherwise make the migration read host files.
        if (Files.isSymbolicLink(source.toPath())) return 0
        // The persistent home is writable by the guest, so it can contain
        // links too; writing through one would escape the migration target.
        if (Files.isSymbolicLink(target.toPath())) return 0
        if (source.isDirectory) {
            if (target.exists() && !target.isDirectory) return 1
            if (!target.exists() && !target.mkdirs()) return 1
            var failures = 0
            source.listFiles()?.forEach { child ->
                failures += mergeInto(child, File(target, child.name))
            }
            return failures
        }
        if (target.exists()) return 0
        return runCatching {
            target.parentFile?.mkdirs()
            source.copyTo(target, overwrite = false)
        }.fold({ 0 }, { 1 })
    }

    /**
     * Rewrites the guest resolver files. Android switches DNS servers when the
     * phone moves between Wi-Fi/cellular, so this is refreshed on every start
     * instead of only at install time.
     */
    fun refreshNetwork() {
        if (!rootfsDir.isDirectory) return
        File(rootfsDir, "etc").mkdirs()
        writeAtomically(File(rootfsDir, "etc/resolv.conf"), buildResolvConf())
        writeAtomically(
            File(rootfsDir, "etc/hosts"),
            "127.0.0.1 localhost\n::1 localhost\n"
        )
    }

    /** glibc reads resolv.conf on every lookup, so never expose a half-written file. */
    private fun writeAtomically(target: File, content: String) {
        val dir = target.parentFile ?: return
        dir.mkdirs()
        // A fixed "<name>.tmp" would let the supervisor thread and a network
        // callback truncate each other's file; a unique temp name keeps every
        // write independent, and the move stays atomic on the same filesystem.
        val temp = File.createTempFile(target.name, ".tmp", dir)
        try {
            temp.writeText(content)
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (e: Exception) {
                // Some FUSE-backed volumes refuse ATOMIC_MOVE; a plain rename
                // is still atomic there, only the fsync guarantee is weaker.
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
    }

    private fun buildResolvConf(): String {
        val servers: List<String> = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
                ?: return@runCatching emptyList<String>()
            val network = cm.activeNetwork ?: return@runCatching emptyList<String>()
            cm.getLinkProperties(network)?.dnsServers
                ?.mapNotNull { it.hostAddress }
                // Scoped link-local addresses ("fe80::1%wlan0") are not valid
                // resolv.conf entries; the zone index is meaningless inside proot.
                ?.filterNot { it.contains('%') || it.startsWith("fe80", ignoreCase = true) }
                ?: emptyList()
        }.getOrDefault(emptyList())

        val effective = if (servers.isEmpty()) listOf("8.8.8.8", "1.1.1.1") else servers
        return effective.distinct().joinToString("\n", postfix = "\n") { "nameserver $it" }
    }

    companion object {
        private const val ASSET_RUNTIME = "runtime-arm64.tar.xz"
        private const val ASSET_VERSION = "runtime-version.txt"
        private val HOME_EXCLUDED = setOf("workspace", "storage", "disks", ".cache")
        private const val HOME_MARKER = ".oc-home-migrated"
        private const val MODE_MARKER = ".modes-v1"

        /** ~900 MiB of extracted files for a ~233 MiB archive, plus headroom. */
        private const val SPACE_MULTIPLIER = 6L
        private const val DEFAULT_NEEDED_BYTES = 1_500L * 1024 * 1024
    }
}
