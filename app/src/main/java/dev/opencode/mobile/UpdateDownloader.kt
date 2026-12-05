package dev.opencode.mobile

import android.app.DownloadManager
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import java.io.File

enum class UpdateStatus {
    NONE,
    PENDING,
    RUNNING,
    PAUSED,
    SUCCESSFUL,
    FAILED;

    val active: Boolean
        get() = this == PENDING || this == RUNNING || this == PAUSED
}

/**
 * One snapshot of the DownloadManager entry that belongs to an app update.
 *
 * DownloadManager keeps running after the activity or even the app process is
 * gone, so this is reconstructed from [Prefs] and a fresh query every time the
 * panel is opened. That makes the progress card survive rotation and a restart.
 */
data class UpdateDownloadState(
    val status: UpdateStatus,
    val downloadId: Long,
    val downloaded: Long,
    val total: Long,
    val versionName: String,
    val apkSize: Long,
    val reason: Int,
    val file: File?,
    val error: String?
) {
    val active: Boolean get() = status.active
    val percent: Int
        get() = if (total <= 0L) 0 else ((downloaded * 100L) / total).toInt().coerceIn(0, 100)

    companion object {
        fun none(): UpdateDownloadState = UpdateDownloadState(
            status = UpdateStatus.NONE,
            downloadId = -1L,
            downloaded = 0L,
            total = 0L,
            versionName = "",
            apkSize = 0L,
            reason = 0,
            file = null,
            error = null
        )
    }
}

/**
 * Thin DownloadManager wrapper for the update APK.
 *
 * DownloadManager is used instead of a hand-written downloader because it
 * already survives process death, retries after connectivity returns and
 * resumes HTTP Range transfers. The app only has to remember the download id
 * and display its state.
 */
class UpdateDownloader(private val context: Context) {

    private val prefs = Prefs(context)
    private val manager: DownloadManager? =
        context.getSystemService(DownloadManager::class.java)

    fun state(): UpdateDownloadState {
        val id = prefs.updateDownloadId
        if (id < 0L) return UpdateDownloadState.none()
        val downloadManager = manager ?: return failed(id, "下载服务不可用")
        val cursor = runCatching {
            downloadManager.query(DownloadManager.Query().setFilterById(id))
        }.getOrNull() ?: return failed(id, "无法读取下载状态")

        return try {
            if (!cursor.moveToFirst()) {
                clearStoredDownload(removeFromManager = false)
                return UpdateDownloadState.none()
            }
            val status = when (cursor.int(DownloadManager.COLUMN_STATUS)) {
                DownloadManager.STATUS_PENDING -> UpdateStatus.PENDING
                DownloadManager.STATUS_RUNNING -> UpdateStatus.RUNNING
                DownloadManager.STATUS_PAUSED -> UpdateStatus.PAUSED
                DownloadManager.STATUS_SUCCESSFUL -> UpdateStatus.SUCCESSFUL
                DownloadManager.STATUS_FAILED -> UpdateStatus.FAILED
                else -> UpdateStatus.FAILED
            }
            val downloaded = cursor.long(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                .coerceAtLeast(0L)
            val total = cursor.long(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                .let { if (it > 0L) it else prefs.updateApkSize }
            val reason = cursor.int(DownloadManager.COLUMN_REASON)
            val version = prefs.updateVersionName
            val storedFile = prefs.updateApkPath
                .takeIf { it.isNotBlank() }
                ?.let(::File)

            when (status) {
                UpdateStatus.SUCCESSFUL -> {
                    if (storedFile == null || !storedFile.isFile) {
                        UpdateDownloadState(
                            status = UpdateStatus.FAILED,
                            downloadId = id,
                            downloaded = downloaded,
                            total = total,
                            versionName = version,
                            apkSize = prefs.updateApkSize,
                            reason = reason,
                            file = storedFile,
                            error = "安装包文件不存在"
                        )
                    } else {
                        UpdateDownloadState(
                            status = status,
                            downloadId = id,
                            downloaded = maxOf(downloaded, total),
                            total = total,
                            versionName = version,
                            apkSize = prefs.updateApkSize,
                            reason = reason,
                            file = storedFile,
                            error = null
                        )
                    }
                }

                else -> UpdateDownloadState(
                    status = status,
                    downloadId = id,
                    downloaded = downloaded,
                    total = total,
                    versionName = version,
                    apkSize = prefs.updateApkSize,
                    reason = reason,
                    file = storedFile,
                    // Let the panel translate the DownloadManager reason;
                    // `start()` failures carry a concrete message instead.
                    error = null
                )
            }
        } finally {
            cursor.close()
        }
    }

    /**
     * Starts a fresh download for [info]. If the same version is already
     * downloading or finished, that entry is reused instead of wasting data.
     */
    fun start(info: UpdateInfo): UpdateDownloadState {
        if (!info.apkUrl.startsWith("https://", ignoreCase = true)) {
            return failed(-1L, context.getString(R.string.update_error_insecure))
        }
        val existing = state()
        if (existing.versionName == info.versionName &&
            (existing.active || existing.status == UpdateStatus.SUCCESSFUL)
        ) {
            return existing
        }
        val downloadManager = manager ?: return failed(-1L, "下载服务不可用")

        clearStoredDownload(removeFromManager = true)
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: context.filesDir
        val file = File(dir, apkFileName(info.versionName))
        file.parentFile?.mkdirs()
        runCatching { if (file.exists()) file.delete() }

        val id = runCatching {
            val request = DownloadManager.Request(Uri.parse(info.apkUrl)).apply {
                setTitle(context.getString(R.string.update_download_title, info.versionName))
                setDescription(context.getString(R.string.update_download_description))
                setMimeType("application/vnd.android.package-archive")
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
                addRequestHeader(
                    "User-Agent",
                    "OpenCodeMobile/${BuildConfig.VERSION_NAME} (Android)"
                )
                setDestinationInExternalFilesDir(
                    context,
                    Environment.DIRECTORY_DOWNLOADS,
                    file.name
                )
            }
            downloadManager.enqueue(request)
        }.getOrElse {
            return failed(-1L, it.message ?: "无法开始下载")
        }
        prefs.updateDownloadId = id
        prefs.updateVersionName = info.versionName
        prefs.updateApkUrl = info.apkUrl
        prefs.updateApkPath = file.absolutePath
        prefs.updateSha256 = info.sha256 ?: ""
        prefs.updateApkSize = info.apkSize
        prefs.updateReleaseUrl = info.releaseUrl
        return state()
    }

    fun cancel() {
        clearStoredDownload(removeFromManager = true)
    }

    /** True when the destination volume has room for the APK plus a margin. */
    fun hasSpace(requiredBytes: Long): Boolean {
        if (requiredBytes <= 0L) return true
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: context.filesDir
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes >= requiredBytes + SPACE_MARGIN_BYTES
        }.getOrDefault(true)
    }

    /**
     * Content URI handed to the system package installer. A private provider is
     * used because DownloadManager can expose an app-specific destination as a
     * `file://` URI, which Android 7+ forbids in incoming Intents.
     */
    fun installUri(): Uri? {
        if (prefs.updateDownloadId < 0L) return null
        val file = prefs.updateApkPath
            .takeIf { it.isNotBlank() }
            ?.let(::File)
            ?.takeIf { it.isFile }
            ?: return null
        return UpdateFileProvider.uriFor(context, file)
    }

    /**
     * Metadata kept for a download restored after process death. Notes are not
     * persisted; the panel only needs the version and file while downloading.
     */
    fun cachedInfo(): UpdateInfo? {
        if (prefs.updateDownloadId < 0L) return null
        val url = prefs.updateApkUrl
        val version = prefs.updateVersionName
        if (url.isBlank() || version.isBlank()) {
            clearStoredDownload(removeFromManager = true)
            return null
        }
        // The app may have been updated through another path; an APK that is
        // no longer newer than this build must not be offered again.
        if (!AppVersion.isNewer(version, BuildConfig.VERSION_NAME)) {
            clearStoredDownload(removeFromManager = true)
            return null
        }
        return UpdateInfo(
            versionName = version,
            notes = "",
            apkUrl = url,
            apkSize = prefs.updateApkSize,
            sha256 = prefs.updateSha256.takeIf { it.isNotBlank() },
            releaseUrl = prefs.updateReleaseUrl
        )
    }

    private fun failed(id: Long, message: String): UpdateDownloadState =
        UpdateDownloadState(
            status = UpdateStatus.FAILED,
            downloadId = id,
            downloaded = 0L,
            total = prefs.updateApkSize,
            versionName = prefs.updateVersionName,
            apkSize = prefs.updateApkSize,
            reason = 0,
            file = prefs.updateApkPath.takeIf { it.isNotBlank() }?.let(::File),
            error = message
        )

    private fun clearStoredDownload(removeFromManager: Boolean) {
        val id = prefs.updateDownloadId
        if (removeFromManager && id >= 0L) {
            runCatching { manager?.remove(id) }
        }
        prefs.updateApkPath.takeIf { it.isNotBlank() }?.let { path ->
            runCatching { File(path).delete() }
        }
        prefs.clearUpdateDownload()
    }

    private fun apkFileName(version: String): String {
        val safe = version.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(32)
            .ifBlank { "latest" }
        return "opencode-mobile-$safe.apk"
    }

    private fun Cursor.int(column: String): Int {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) 0 else getInt(index)
    }

    private fun Cursor.long(column: String): Long {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) 0L else getLong(index)
    }

    companion object {
        private const val SPACE_MARGIN_BYTES = 32L * 1024L * 1024L
    }
}
