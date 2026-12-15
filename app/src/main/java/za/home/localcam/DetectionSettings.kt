package za.home.localcam

import android.app.Activity
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Detection settings" for one camera, so they can be changed without iCSee or the internet:
 * the camera's motion alarm and its human detection (only report movement made by people).
 * On these cameras human detection works on top of the motion alarm, so both must be on.
 */
object DetectionSettings {
    private val MOTION_NAMES = listOf("Detect.MotionDetect.[0]", "Detect.MotionDetect")
    private val HUMAN_NAMES = listOf("Detect.HumanDetection.[0]", "Detect.HumanDetection")

    /** A setting as read from the camera: its name, the value to send back, and the object holding "Enable". */
    private class Setting(val name: String, val value: Any, val target: JSONObject)

    private fun read(c: DvripClient, names: List<String>): Setting? {
        for (name in names) {
            val v = try { c.getConfig(name) } catch (e: Exception) { null } ?: continue
            val target = when (v) {
                is JSONObject -> v
                is JSONArray -> v.optJSONObject(0)
                else -> null
            } ?: continue
            if (target.has("Enable")) return Setting(name, v, target)
        }
        return null
    }

    fun show(activity: Activity, camera: Camera, onDone: () -> Unit = {}) {
        Toast.makeText(activity, "Reading ${camera.name}'s detection settings…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val (motion, human) = DvripClient(camera).connect().use { c ->
                    read(c, MOTION_NAMES) to read(c, HUMAN_NAMES)
                }
                if (motion == null && human == null) throw Exception("the camera did not send its detection settings")
                activity.runOnUiThread { showDialog(activity, camera, motion, human, onDone) }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    AlertDialog.Builder(activity)
                        .setTitle("Detection settings")
                        .setMessage("Could not read ${camera.name}'s settings: ${e.message}")
                        .setPositiveButton("OK", null)
                        .setOnDismissListener { onDone() }
                        .show()
                }
            }
        }.start()
    }

    private fun showDialog(activity: Activity, camera: Camera, motion: Setting?, human: Setting?, onDone: () -> Unit) {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val motionBox = motion?.let {
            CheckBox(activity).apply {
                text = "Motion alarm\nThe camera reports movement"
                isChecked = it.target.optBoolean("Enable")
            }.also { layout.addView(it) }
        }
        val humanBox = human?.let {
            CheckBox(activity).apply {
                text = "Human detection\nOnly report movement made by a person (fewer false alarms)"
                isChecked = it.target.optBoolean("Enable")
            }.also { layout.addView(it) }
        }
        layout.addView(TextView(activity).apply {
            setPadding(0, pad / 2, 0, 0)
            text = when {
                human == null -> "This camera did not report a human detection setting."
                motion == null -> ""
                else -> "For person alarms, tick both."
            }
        })

        AlertDialog.Builder(activity)
            .setTitle("${camera.name}: detection")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                save(activity, camera, motion, motionBox?.isChecked, human, humanBox?.isChecked, onDone)
            }
            .setNegativeButton("Cancel") { _, _ -> onDone() }
            .setOnCancelListener { onDone() }
            .show()
    }

    private fun save(
        activity: Activity, camera: Camera,
        motion: Setting?, motionOn: Boolean?, human: Setting?, humanOn: Boolean?, onDone: () -> Unit,
    ) {
        Thread {
            val results = mutableListOf<String>()
            try {
                DvripClient(camera).connect().use { c ->
                    fun setOne(label: String, s: Setting?, on: Boolean?) {
                        if (s == null || on == null || s.target.optBoolean("Enable") == on) return
                        s.target.put("Enable", on)
                        results += "$label ${if (on) "ON" else "OFF"}: " + answer(c.setConfig(s.name, s.value))
                    }
                    setOne("Motion alarm", motion, motionOn)
                    setOne("Human detection", human, humanOn)
                }
            } catch (e: Exception) {
                results += "error: ${e.message}"
            }
            activity.runOnUiThread {
                AlertDialog.Builder(activity)
                    .setTitle("${camera.name}: detection")
                    .setMessage(if (results.isEmpty()) "Nothing changed." else results.joinToString("\n"))
                    .setPositiveButton("OK", null)
                    .setOnDismissListener { onDone() }
                    .show()
            }
        }.start()
    }

    private fun answer(ret: Int) = when (ret) {
        100 -> "saved"
        603 -> "saved (camera restarts to apply it)"
        else -> "camera refused (code $ret)"
    }
}
