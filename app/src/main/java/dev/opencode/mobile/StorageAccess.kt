package dev.opencode.mobile

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment
import java.io.File

/**
 * Access to the phone's shared storage ("/sdcard").
 *
 * The app targets API 28, so on Android 10+ it still runs under the legacy
 * storage model: once READ/WRITE_EXTERNAL_STORAGE is granted, ordinary file
 * paths below /storage/emulated/0 work and the directory can be bind-mounted
 * into the guest as /root/storage (and /sdcard).
 */
object StorageAccess {

    val permissions = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    )

    fun hasPermission(context: Context): Boolean = permissions.all { permission ->
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    /** The primary shared volume, or null when it is not mounted or readable. */
    @Suppress("DEPRECATION")
    fun sharedStorage(): File? {
        val dir = Environment.getExternalStorageDirectory() ?: return null
        if (Environment.getExternalStorageState(dir) != Environment.MEDIA_MOUNTED) return null
        return dir.takeIf { it.canRead() }
    }
}
