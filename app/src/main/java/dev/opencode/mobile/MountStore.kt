package dev.opencode.mobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * A host directory bind-mounted into the guest.
 *
 * The guest path is always under /root/disks so the user can find every mapping
 * in one place; the name is restricted to a shell-safe alphabet because it
 * becomes part of the proot command line.
 */
data class DiskMount(val name: String, val hostPath: String) {
    val guestPath: String get() = "/root/disks/$name"

    companion object {
        private val NAME = Regex("[A-Za-z0-9._-]{1,32}")

        fun isValidName(name: String): Boolean =
            NAME.matches(name) && name != "." && name != ".."
    }
}

/** Persists the user's bind mounts as a small JSON array. */
class MountStore(context: Context) {

    private val sp = context.getSharedPreferences("mounts", Context.MODE_PRIVATE)

    fun all(): List<DiskMount> {
        val raw = sp.getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val name = item.optString("name")
                val host = item.optString("path")
                // Re-validate on read: the name becomes part of the proot
                // command line, and a corrupted entry must not pass through.
                if (!DiskMount.isValidName(name) || !host.startsWith("/")) {
                    null
                } else {
                    DiskMount(name, host)
                }
            }
        }.getOrDefault(emptyList())
    }

    /** Adds or replaces a mapping with the same name. */
    fun put(mount: DiskMount) {
        save(all().filterNot { it.name == mount.name } + mount)
    }

    fun remove(name: String) {
        save(all().filterNot { it.name == name })
    }

    private fun save(list: List<DiskMount>) {
        val array = JSONArray()
        list.forEach { mount ->
            array.put(JSONObject().put("name", mount.name).put("path", mount.hostPath))
        }
        sp.edit().putString(KEY, array.toString()).apply()
    }

    companion object {
        private const val KEY = "list"
    }
}
