package dev.opencode.mobile

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom
import java.util.Base64

/**
 * Small persistent settings holder. The UI password is generated once and kept
 * in the app's private storage; it is never derived from user input.
 *
 * The getters generate a value on first use, so they are guarded by a
 * process-wide lock: the service and the activity both read them, and racing
 * two generators would produce two different passwords for one install.
 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("runtime", Context.MODE_PRIVATE)

    var port: Int
        get() = synchronized(LOCK) {
            val existing = sp.getInt(KEY_PORT, 0)
            if (existing in 1024..65535) return@synchronized existing
            // A random high port keeps us away from other apps that may also be
            // listening on 127.0.0.1 (loopback is shared on Android).
            val generated = 30000 + SecureRandom().nextInt(15000)
            sp.edit().putInt(KEY_PORT, generated).apply()
            generated
        }
        set(value) = synchronized(LOCK) {
            sp.edit().putInt(KEY_PORT, value).apply()
        }

    var password: String
        get() = synchronized(LOCK) {
            val existing = sp.getString(KEY_PASSWORD, null)
            if (!existing.isNullOrBlank()) return@synchronized existing
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val generated = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            sp.edit().putString(KEY_PASSWORD, generated).apply()
            generated
        }
        set(value) = synchronized(LOCK) {
            sp.edit().putString(KEY_PASSWORD, value).apply()
        }

    /** Set once the storage permission dialog has been shown. */
    var storageAsked: Boolean
        get() = sp.getBoolean(KEY_STORAGE_ASKED, false)
        set(value) = sp.edit().putBoolean(KEY_STORAGE_ASKED, value).apply()

    /**
     * Whether the running guest was started with the shared-storage bind mount.
     * Used to restart the runtime when the permission is granted/revoked later.
     */
    var storageMounted: Boolean
        get() = sp.getBoolean(KEY_STORAGE_MOUNTED, false)
        set(value) = sp.edit().putBoolean(KEY_STORAGE_MOUNTED, value).apply()

    /**
     * Runtime asset version the WebView cache was last built for. When the APK
     * ships a new rootfs, the old cached UI bundle must be dropped or the app
     * keeps showing the previous OpenChamber build.
     */
    var assetVersion: String
        get() = sp.getString(KEY_ASSET_VERSION, "") ?: ""
        set(value) = sp.edit().putString(KEY_ASSET_VERSION, value).apply()

    /** Last successful GitHub release lookup, used to throttle the daily check. */
    var updateCheckedAt: Long
        get() = sp.getLong(KEY_UPDATE_CHECKED_AT, 0L)
        set(value) = sp.edit().putLong(KEY_UPDATE_CHECKED_AT, value).apply()

    /** Version the user chose to skip in an automatic prompt. Manual checks ignore it. */
    var ignoredUpdateVersion: String
        get() = sp.getString(KEY_IGNORED_UPDATE, "") ?: ""
        set(value) = sp.edit().putString(KEY_IGNORED_UPDATE, value).apply()

    /**
     * Current DownloadManager id. A negative value means no update download is
     * pending; the remaining fields describe the asset so the panel can be
     * rebuilt after the process was killed.
     */
    var updateDownloadId: Long
        get() = sp.getLong(KEY_UPDATE_DOWNLOAD_ID, -1L)
        set(value) = sp.edit().putLong(KEY_UPDATE_DOWNLOAD_ID, value).apply()

    var updateVersionName: String
        get() = sp.getString(KEY_UPDATE_VERSION, "") ?: ""
        set(value) = sp.edit().putString(KEY_UPDATE_VERSION, value).apply()

    var updateApkUrl: String
        get() = sp.getString(KEY_UPDATE_APK_URL, "") ?: ""
        set(value) = sp.edit().putString(KEY_UPDATE_APK_URL, value).apply()

    var updateApkPath: String
        get() = sp.getString(KEY_UPDATE_APK_PATH, "") ?: ""
        set(value) = sp.edit().putString(KEY_UPDATE_APK_PATH, value).apply()

    var updateSha256: String
        get() = sp.getString(KEY_UPDATE_SHA256, "") ?: ""
        set(value) = sp.edit().putString(KEY_UPDATE_SHA256, value).apply()

    var updateApkSize: Long
        get() = sp.getLong(KEY_UPDATE_APK_SIZE, 0L)
        set(value) = sp.edit().putLong(KEY_UPDATE_APK_SIZE, value).apply()

    var updateReleaseUrl: String
        get() = sp.getString(KEY_UPDATE_RELEASE_URL, "") ?: ""
        set(value) = sp.edit().putString(KEY_UPDATE_RELEASE_URL, value).apply()

    /** Set while the system "install unknown apps" settings page is open. */
    var updateAwaitingInstall: Boolean
        get() = sp.getBoolean(KEY_UPDATE_AWAITING_INSTALL, false)
        set(value) = sp.edit().putBoolean(KEY_UPDATE_AWAITING_INSTALL, value).apply()

    fun clearUpdateDownload() {
        sp.edit()
            .remove(KEY_UPDATE_DOWNLOAD_ID)
            .remove(KEY_UPDATE_VERSION)
            .remove(KEY_UPDATE_APK_URL)
            .remove(KEY_UPDATE_APK_PATH)
            .remove(KEY_UPDATE_SHA256)
            .remove(KEY_UPDATE_APK_SIZE)
            .remove(KEY_UPDATE_RELEASE_URL)
            .remove(KEY_UPDATE_AWAITING_INSTALL)
            .apply()
    }

    companion object {
        private val LOCK = Any()
        private const val KEY_PORT = "port"
        private const val KEY_PASSWORD = "password"
        private const val KEY_STORAGE_ASKED = "storage_asked"
        private const val KEY_STORAGE_MOUNTED = "storage_mounted"
        private const val KEY_ASSET_VERSION = "asset_version"
        private const val KEY_UPDATE_CHECKED_AT = "update_checked_at"
        private const val KEY_IGNORED_UPDATE = "ignored_update_version"
        private const val KEY_UPDATE_DOWNLOAD_ID = "update_download_id"
        private const val KEY_UPDATE_VERSION = "update_version"
        private const val KEY_UPDATE_APK_URL = "update_apk_url"
        private const val KEY_UPDATE_APK_PATH = "update_apk_path"
        private const val KEY_UPDATE_SHA256 = "update_sha256"
        private const val KEY_UPDATE_APK_SIZE = "update_apk_size"
        private const val KEY_UPDATE_RELEASE_URL = "update_release_url"
        private const val KEY_UPDATE_AWAITING_INSTALL = "update_awaiting_install"
    }
}
