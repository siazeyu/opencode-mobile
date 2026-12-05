package dev.opencode.mobile

import android.content.Context
import android.content.pm.PackageManager
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Checks that a downloaded APK really is this app's next release before handing
 * it to the system installer.
 *
 * DownloadManager only guarantees that the bytes arrived; an interrupted or
 * tampered transfer could still be a valid ZIP. The version code prevents a
 * downgrade, the signer comparison prevents installing a package signed with a
 * different key, and the SHA-256 matches the checksum published next to the
 * release asset.
 */
object UpdateInstaller {

    /** @return a user-facing error, or null when the APK is safe to install. */
    fun verify(
        context: Context,
        file: File,
        expectedVersionName: String?,
        expectedSha256: String?
    ): String? {
        if (!file.isFile || file.length() <= 0L) {
            return context.getString(R.string.update_verify_missing_file)
        }
        if (!expectedSha256.isNullOrBlank()) {
            val actual = runCatching { sha256(file) }.getOrNull()
                ?: return context.getString(R.string.update_verify_unreadable)
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                return context.getString(R.string.update_verify_hash)
            }
        }

        val packageManager = context.packageManager
        @Suppress("DEPRECATION")
        val archive = runCatching {
            packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.GET_SIGNATURES
            )
        }.getOrNull() ?: return context.getString(R.string.update_verify_unreadable)

        if (archive.packageName != context.packageName) {
            return context.getString(R.string.update_verify_package)
        }
        if (!expectedVersionName.isNullOrBlank() &&
            !archive.versionName.equals(expectedVersionName, ignoreCase = true)
        ) {
            return context.getString(R.string.update_verify_version)
        }

        @Suppress("DEPRECATION")
        val current = runCatching {
            packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }.getOrNull() ?: return context.getString(R.string.update_verify_unreadable)

        if (archive.versionCode <= current.versionCode) {
            return context.getString(R.string.update_verify_version_old)
        }
        if (!sameSigners(archive.signatures, current.signatures)) {
            return context.getString(R.string.update_verify_signature)
        }
        return null
    }

    private fun sameSigners(
        archive: Array<android.content.pm.Signature>?,
        current: Array<android.content.pm.Signature>?
    ): Boolean {
        if (archive.isNullOrEmpty() || current.isNullOrEmpty()) return false
        return archive.size == current.size &&
            archive.all { candidate ->
                current.any { installed ->
                    candidate.toByteArray().contentEquals(installed.toByteArray())
                }
            }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(1 shl 20).use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") {
            String.format(Locale.US, "%02x", it.toInt() and 0xff)
        }
    }
}
