package za.home.localcam

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Saves the camera list on the phone only (no cloud, no account). */
object CameraStore {
    private const val PREFS = "cameras"
    private const val KEY = "list"

    fun load(context: Context): MutableList<Camera> {
        val list = loadRaw(context)
        // One-time clean-up: IDs learned automatically by an earlier version may be wrong
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("macs_reset_v1", false)) {
            prefs.edit().putBoolean("macs_reset_v1", true).apply()
            val cleared = list.map { it.copy(mac = "") }.toMutableList()
            save(context, cleared)
            return cleared
        }
        // one-time: encrypt passwords saved by earlier versions
        if (!prefs.getBoolean("pw_encrypted_v1", false)) {
            prefs.edit().putBoolean("pw_encrypted_v1", true).apply()
            save(context, list)
        }
        return list
    }

    private fun loadRaw(context: Context): MutableList<Camera> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return mutableListOf()
        val array = JSONArray(raw)
        val result = mutableListOf<Camera>()
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            result.add(
                Camera(
                    id = o.getString("id"),
                    name = o.optString("name"),
                    ip = o.getString("ip"),
                    port = o.optInt("port", 554),
                    user = o.optString("user", "admin"),
                    password = Secret.decrypt(o.optString("password", "")),
                    mac = o.optString("mac", ""),
                    alarm = o.optBoolean("alarm", true),
                    swapPan = o.optBoolean("swapPan", false),
                    swapTilt = o.optBoolean("swapTilt", false),
                )
            )
        }
        return result
    }

    fun save(context: Context, cameras: List<Camera>) {
        val array = JSONArray()
        cameras.forEach { c ->
            array.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("ip", c.ip)
                    .put("port", c.port)
                    .put("user", c.user)
                    .put("password", Secret.encrypt(c.password))
                    .put("mac", c.mac)
                    .put("alarm", c.alarm)
                    .put("swapPan", c.swapPan)
                    .put("swapTilt", c.swapTilt)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, array.toString()).commit()
    }

    fun find(context: Context, id: String): Camera? = load(context).firstOrNull { it.id == id }

    fun upsert(context: Context, camera: Camera) {
        val list = load(context)
        val index = list.indexOfFirst { it.id == camera.id }
        if (index >= 0) list[index] = camera else list.add(camera)
        save(context, list)
    }

    fun delete(context: Context, id: String) {
        save(context, load(context).filterNot { it.id == id })
    }
}
