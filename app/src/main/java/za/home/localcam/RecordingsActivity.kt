package za.home.localcam

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Lists one day's recordings on a camera's SD card. Tap one to play it. */
class RecordingsActivity : AppCompatActivity() {

    private lateinit var camera: Camera
    private val day: Calendar = Calendar.getInstance()
    private lateinit var dateText: TextView
    private lateinit var info: TextView
    private lateinit var list: ListView
    private var recordings: List<DvripPlayer.Recording> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        camera = intent.getStringExtra(FullscreenActivity.EXTRA_CAMERA_ID)
            ?.let { CameraStore.find(this, it) } ?: run { finish(); return }
        title = "${camera.name}: recordings"

        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val prev = Button(this).apply { text = "◀" }
        val next = Button(this).apply { text = "▶" }
        dateText = TextView(this).apply {
            textSize = 18f; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(prev); bar.addView(dateText); bar.addView(next)
        info = TextView(this).apply { setPadding(0, pad, 0, pad) }
        list = ListView(this)
        root.addView(bar); root.addView(info); root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        prev.setOnClickListener { day.add(Calendar.DAY_OF_MONTH, -1); load() }
        next.setOnClickListener {
            val today = Calendar.getInstance()
            if (day.before(today) && !sameDay(day, today)) { day.add(Calendar.DAY_OF_MONTH, 1); load() }
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val r = recordings[pos]
            startActivity(Intent(this, PlaybackActivity::class.java)
                .putExtra(FullscreenActivity.EXTRA_CAMERA_ID, camera.id)
                .putExtra("file", r.fileName).putExtra("begin", r.begin).putExtra("end", r.end))
        }
        load()
    }

    private fun sameDay(a: Calendar, b: Calendar) =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    private fun load() {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(day.time)
        dateText.text = if (sameDay(day, Calendar.getInstance())) "Today" else date
        info.text = "Loading…"
        list.adapter = null
        Thread {
            val result = try {
                DvripClient(camera).connect().use { it.listRecordings("$date 00:00:00", "$date 23:59:59") }
            } catch (e: Exception) {
                runOnUiThread { info.text = "Could not read recordings: ${e.message}" }
                return@Thread
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                // newest first
                recordings = result.sortedByDescending { it.begin }
                info.text = if (recordings.isEmpty()) "No recordings on this day." else "${recordings.size} recordings – tap one to play"
                list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, recordings.map { label(it) })
            }
        }.start()
    }

    private fun label(r: DvripPlayer.Recording): String {
        val start = r.begin.substringAfter(' ')
        val end = r.end.substringAfter(' ')
        val alarm = if (r.fileName.contains("[M]") || r.fileName.contains("[A]")) "  🚶 alarm" else ""
        return "$start – $end$alarm"
    }
}
