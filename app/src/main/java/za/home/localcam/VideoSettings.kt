package za.home.localcam

import android.app.Activity
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Video settings" for one camera: the key-frame interval (GOP) of the HD and grid streams,
 * and the camera's "smart" H.265+ mode, which stretches key frames far apart when switched on.
 * Lower GOP = the picture appears sooner when a stream starts.
 */
object VideoSettings {
    private const val ENCODE = "Simplify.Encode"
    private const val SMART = "AVEnc.SmartH264V2.[0]"

    fun show(activity: Activity, camera: Camera, onDone: () -> Unit = {}) {
        Toast.makeText(activity, "Reading ${camera.name}'s settings…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val (encode, smart) = DvripClient(camera).connect().use { c ->
                    c.getConfig(ENCODE) to (try { c.getConfig(SMART) } catch (e: Exception) { null })
                }
                val array = encode as? JSONArray ?: throw Exception("camera did not send its video settings")
                activity.runOnUiThread { showDialog(activity, camera, array, smart as? JSONObject, onDone) }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    AlertDialog.Builder(activity)
                        .setTitle("Video settings")
                        .setMessage("Could not read ${camera.name}'s settings: ${e.message}")
                        .setPositiveButton("OK", null)
                        .setOnDismissListener { onDone() }
                        .show()
                }
            }
        }.start()
    }

    private fun video(array: JSONArray, format: String): JSONObject? =
        array.optJSONObject(0)?.optJSONObject(format)?.optJSONObject("Video")

    private fun showDialog(activity: Activity, camera: Camera, array: JSONArray, smart: JSONObject?, onDone: () -> Unit) {
        val main = video(array, "MainFormat")
        val extra = video(array, "ExtraFormat")
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun label(text: String) = layout.addView(TextView(activity).apply { this.text = text; setPadding(0, pad / 2, 0, 0) })
        fun number(value: Int) = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(value.toString())
        }.also { layout.addView(it) }

        label("Key-frame interval, HD stream (now ${main?.optInt("GOP") ?: "?"}, ${main?.optInt("FPS") ?: "?"} fps, ${main?.optString("Resolution") ?: ""})")
        val mainGop = number(main?.optInt("GOP", 2) ?: 2)
        label("Key-frame interval, grid stream (now ${extra?.optInt("GOP") ?: "?"}, ${extra?.optInt("FPS") ?: "?"} fps)")
        val extraGop = number(extra?.optInt("GOP", 2) ?: 2)
        label("Lower = picture appears sooner. Try 1. Slightly more Wi-Fi data.")

        var smartBox: CheckBox? = null
        if (smart != null && smart.has("SmartH264")) {
            smartBox = CheckBox(activity).apply {
                text = "Smart H.265+ (saves storage, but makes the picture start much slower)"
                isChecked = smart.optBoolean("SmartH264")
            }
            layout.addView(smartBox)
        }

        AlertDialog.Builder(activity)
            .setTitle("${camera.name}: video settings")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val newMain = mainGop.text.toString().toIntOrNull()?.coerceIn(1, 12)
                val newExtra = extraGop.text.toString().toIntOrNull()?.coerceIn(1, 12)
                val newSmart = smartBox?.isChecked
                save(activity, camera, array, smart, newMain, newExtra, newSmart, onDone)
            }
            .setNegativeButton("Cancel") { _, _ -> onDone() }
            .setOnCancelListener { onDone() }
            .show()
    }

    private fun save(
        activity: Activity, camera: Camera, array: JSONArray, smart: JSONObject?,
        mainGop: Int?, extraGop: Int?, smartOn: Boolean?, onDone: () -> Unit,
    ) {
        Thread {
            val results = mutableListOf<String>()
            try {
                DvripClient(camera).connect().use { c ->
                    mainGop?.let { video(array, "MainFormat")?.put("GOP", it) }
                    extraGop?.let { video(array, "ExtraFormat")?.put("GOP", it) }
                    results += "key frames: " + answer(c.setConfig(ENCODE, array))
                    if (smart != null && smartOn != null && smart.optBoolean("SmartH264") != smartOn) {
                        smart.put("SmartH264", smartOn)
                        results += "smart H.265+: " + answer(c.setConfig(SMART, smart))
                    }
                }
            } catch (e: Exception) {
                results += "error: ${e.message}"
            }
            activity.runOnUiThread {
                AlertDialog.Builder(activity)
                    .setTitle("${camera.name}: saved")
                    .setMessage(results.joinToString("\n") +
                        "\n\nGo back to the grid and reopen it to see if the picture starts faster.")
                    .setPositiveButton("OK", null)
                    .setOnDismissListener { onDone() }
                    .show()
            }
        }.start()
    }

    private fun answer(ret: Int) = when (ret) {
        100 -> "OK"
        603 -> "OK (camera restarts to apply it)"
        else -> "camera refused (code $ret)"
    }
}
