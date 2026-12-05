package dev.opencode.mobile

import android.content.Context
import java.io.File

/**
 * Builds proot invocations for the guest runtime and the debug terminal.
 *
 * proot itself is executed from the APK's native library directory (the only
 * place Android lets an app exec binaries from when targetSdk >= 29). The guest
 * rootfs lives in the app's private files directory and is bind-mounted as "/".
 */
class ProotLauncher(private val context: Context) {

    private val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    private val proot = File(nativeDir, "libproot.so")
    private val loader = File(nativeDir, "libproot-loader.so")
    private val rootfs = File(context.filesDir, "runtime/rootfs")
    private val workspace = File(context.filesDir, "workspace")
    private val home = File(context.filesDir, "home")
    private val prootTmp = File(context.cacheDir, "proot-tmp")

    fun isReady(): Boolean = proot.isFile && loader.isFile && rootfs.isDirectory

    fun command(port: Int, password: String): List<String> {
        check(port in 1024..65535) { "端口不合法：$port" }
        check(password.isNotBlank()) { "UI 密码为空" }
        return baseCommand() + listOf("-w", RUNTIME_WORKDIR, RUNTIME_ENTRYPOINT)
    }

    /**
     * Runs one command in the same bind-mounted guest, without waiting for the
     * OpenChamber server. Used by the floating debug terminal; the wrapper
     * reports the working directory and exit status so the panel can keep `cd`
     * state between commands.
     */
    fun shellCommand(command: String, cwd: String): List<String> {
        check(command.isNotBlank()) { "命令不能为空" }
        val workdir = cwd.takeIf { it.startsWith("/") } ?: RUNTIME_WORKDIR
        val script = buildString {
            append("cd ").append(shellQuote(workdir))
                .append(" 2>/dev/null || cd ").append(RUNTIME_WORKDIR).append('\n')
            append("{\n")
            append(command)
            append("\n}\n")
            append("__ocm_status=\$?\n")
            append("printf '\\n").append(SHELL_PWD_MARKER).append("%s\\n' \"\$PWD\"\n")
            append("printf '").append(SHELL_STATUS_MARKER).append("%s\\n' \"\$__ocm_status\"\n")
        }
        return baseCommand() + listOf("-w", RUNTIME_WORKDIR, "/bin/bash", "-lc", script)
    }

    private fun baseCommand(): List<String> {
        check(proot.isFile) { "缺少 proot 原生库：${proot.absolutePath}" }
        check(loader.isFile) { "缺少 proot loader：${loader.absolutePath}" }
        check(rootfs.isDirectory) { "运行时尚未解压：${rootfs.absolutePath}" }
        prootTmp.mkdirs()
        workspace.mkdirs()
        home.mkdirs()

        val args = mutableListOf(
            proot.absolutePath,
            "--link2symlink",
            "--kill-on-exit",
            "-0",
            "-r", rootfs.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            // The guest's home lives outside the rootfs, so re-extracting the
            // runtime on an update cannot wipe sessions, credentials or the
            // agent's config. Binds listed later win, so workspace/storage/disks
            // below still land inside this home.
            "-b", "${home.absolutePath}:/root",
            // Keep the agent workspace reachable from the app side.
            "-b", "${workspace.absolutePath}:/root/workspace"
        )

        // The phone's shared storage only exists after the user grants the
        // permission; without it the guest simply runs without /sdcard.
        val shared = StorageAccess.sharedStorage(context)
        val storageDir = File(home, "storage")
        if (shared != null) {
            storageDir.mkdirs()
            File(rootfs, "root/storage").mkdirs()
            args += listOf("-b", "${shared.absolutePath}:/root/storage")
        } else {
            // Leftover mount point from an install that had the permission.
            // oc-runtime links /sdcard whenever /root/storage exists, so remove
            // it instead of exposing an empty (or stale private) directory to
            // the guest. Files written there after a revoke are not the real SD
            // card; keeping them would make the guest believe storage works.
            if (storageDir.exists()) FileTree.deleteNoFollow(storageDir)
        }

        // User-defined folders, always under /root/disks/<name>. The mount
        // points are created in both the persistent home and the image /root
        // so proot can resolve the destination whichever view it looks at.
        MountStore(context).all().forEach { mount ->
            val host = File(mount.hostPath)
            // A persisted mapping can outlive the permission or the SD card.
            // Binding a missing/read-only path makes the guest see a directory
            // whose writes fail deep inside a tool; skip it instead.
            if (!host.isDirectory || !host.canRead() || !host.canWrite()) return@forEach
            File(home, "disks/${mount.name}").mkdirs()
            File(rootfs, "root/disks/${mount.name}").mkdirs()
            args += listOf("-b", "${host.absolutePath}:${mount.guestPath}")
        }

        return args
    }

    fun environment(port: Int, password: String): Map<String, String> {
        val nativePath = nativeDir.absolutePath
        return mapOf(
            // proot needs a writable temp dir for --link2symlink and its loader.
            "PROOT_TMP_DIR" to prootTmp.absolutePath,
            "PROOT_LOADER" to loader.absolutePath,
            "LD_LIBRARY_PATH" to nativePath,
            "HOME" to "/root",
            "PATH" to "/opt/opencode/bin:/opt/node/bin:/opt/opencode/lib/node_modules/.bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "NPM_CONFIG_PREFIX" to "/opt/opencode",
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            "LC_ALL" to "C.UTF-8",
            "TMPDIR" to "/tmp",
            "OPENCODE_MOBILE_PORT" to port.toString(),
            "OPENCODE_MOBILE_PASSWORD" to password,
            // Android's supplementary groups (inet, everybody, <uid>_cache,
            // all_<uid>, u999_everybody) reach the guest through proot; the
            // entrypoint names them in /etc/group so bash's `groups` stays quiet.
            "OPENCODE_MOBILE_APP_UID" to android.os.Process.myUid().toString()
        )
    }

    fun rootfsDir(): File = rootfs
    fun workspaceDir(): File = workspace

    companion object {
        const val RUNTIME_ENTRYPOINT = "/usr/local/bin/oc-runtime"
        const val RUNTIME_WORKDIR = "/root/workspace"

        /** Markers the debug shell wrapper appends after every command. */
        const val SHELL_PWD_MARKER = "__OCM_PWD__"
        const val SHELL_STATUS_MARKER = "__OCM_STATUS__"

        /** Quotes one argument for a POSIX shell script. */
        fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}
