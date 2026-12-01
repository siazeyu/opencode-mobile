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
            sp.edit().putInt(KEY_PORT, generated).commit()
            generated
        }
        set(value) = synchronized(LOCK) {
            sp.edit().putInt(KEY_PORT, value).commit()
        }

    var password: String
        get() = synchronized(LOCK) {
            val existing = sp.getString(KEY_PASSWORD, null)
            if (!existing.isNullOrBlank()) return@synchronized existing
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val generated = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            sp.edit().putString(KEY_PASSWORD, generated).commit()
            generated
        }
        set(value) = synchronized(LOCK) {
            sp.edit().putString(KEY_PASSWORD, value).commit()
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

    companion object {
        private val LOCK = Any()
        private const val KEY_PORT = "port"
        private const val KEY_PASSWORD = "password"
        private const val KEY_STORAGE_ASKED = "storage_asked"
        private const val KEY_STORAGE_MOUNTED = "storage_mounted"
        private const val KEY_ASSET_VERSION = "asset_version"
    }
}
