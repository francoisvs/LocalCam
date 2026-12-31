package za.home.localcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.textfield.TextInputEditText
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var grid: LinearLayout
    private lateinit var empty: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val tiles = mutableListOf<Pair<CameraTile, Camera>>()

    companion object {
        /** Kept for as long as the app is running, so returning to the grid does not search again. */
        private var searchedThisLaunch = false
        private var lastSearch = 0L
        private const val REQ_NOTIFICATIONS = 10
        private const val REQ_SOUND = 11

        private var current: java.lang.ref.WeakReference<MainActivity>? = null

        /** Called when the full-screen view goes to the background (Home button): stop the grid too. */
        fun stopGridInBackground() {
            current?.get()?.let { it.fullscreenCamera = null; it.stopAll() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        grid = findViewById(R.id.grid)
        empty = findViewById(R.id.empty)
    }

    /** Set while a camera is open full screen; the other tiles keep playing meanwhile. */
    private var fullscreenCamera: Camera? = null

    override fun onStart() {
        super.onStart()
        current = java.lang.ref.WeakReference(this)
        // Safety net: the alarm is set to ON but its service is not running
        // (for example after an update, or the phone stopped it) -> start it again
        if (AlarmService.isArmed(this) && !AlarmService.running) {
            AlarmService.log(this, "Alarm was ON but not running, restarting it")
            AlarmService.reloadIfArmed(this)
        }
        val back = fullscreenCamera
        if (back != null && tiles.isNotEmpty()) {
            // Back from full screen: only the camera that was open needs to reconnect
            fullscreenCamera = null
            // back from full screen: restart the grid (last pictures show instantly)
            tiles.forEach { (player, camera) -> player.start(camera) }
            updateLabels()
            return
        }
        fullscreenCamera = null
        refresh()
        // Search the network only once when the app opens; after that only when a camera
        // stops answering (see maybeFollowCameras). The saved addresses are used directly.
        if (!searchedThisLaunch) {
            searchedThisLaunch = true
            lastSearch = System.currentTimeMillis()
            // wait until the cameras are streaming, so the search does not slow down their start
            handler.postDelayed({ followCameras() }, 15_000L)
        }
    }

    /** A camera failed: maybe its address changed. Search, but at most once a minute. */
    private fun maybeFollowCameras() {
        val now = System.currentTimeMillis()
        if (now - lastSearch < 5 * 60_000L) return
        lastSearch = now
        followCameras()
    }

    /**
     * Searches the network in the background. Cameras the app already knows (by MAC) get their
     * IP updated if it changed; cameras without a MAC yet learn it from their current IP.
     */
    private fun followCameras() {
        Thread {
            val found = Discovery.search(this)
            if (found.isEmpty()) return@Thread
            val cameras = CameraStore.load(this)
            val moved = mutableListOf<String>()
            var changed = false
            // Only cameras the user has linked to a network ID are followed (see Search for cameras)
            val updated = cameras.map { camera ->
                if (camera.mac.isEmpty()) return@map camera
                val hit = found.firstOrNull { it.mac == camera.mac }
                if (hit != null && hit.ip != camera.ip) {
                    changed = true
                    moved.add(camera.name)
                    camera.copy(ip = hit.ip)
                } else camera
            }
            if (!changed) return@Thread
            CameraStore.save(this, updated)
            AlarmService.reloadIfArmed(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (moved.isNotEmpty()) {
                    Toast.makeText(this, "New address found for: ${moved.joinToString()}", Toast.LENGTH_LONG).show()
                    refresh()
                }
            }
        }.start()
    }

    /** "Search for cameras" menu: lists cameras on the network so new ones can be added with one tap. */
    private fun searchForCameras() {
        Toast.makeText(this, "Searching for cameras…", Toast.LENGTH_SHORT).show()
        Thread {
            val found = Discovery.search(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (found.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("Search for cameras")
                        .setMessage("No cameras answered (${Discovery.lastInfo}). Make sure the phone is on the same Wi-Fi as the cameras.")
                        .setPositiveButton("OK", null)
                        .show()
                    return@runOnUiThread
                }
                val known = CameraStore.load(this)
                val labels = found.map { f ->
                    val linked = known.firstOrNull { it.mac == f.mac }
                    if (linked != null) "${f.ip}  –  ${linked.name}  ✓"
                    else "${f.ip}  –  ${f.name}  (tap to link or add)"
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Cameras found")
                    .setItems(labels) { _, which -> linkOrAdd(found[which]) }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }.start()
    }

    override fun onStop() {
        super.onStop()
        // Keep the other tiles playing while a camera is open full screen;
        // otherwise free the camera connections while the grid is not visible
        if (fullscreenCamera == null) stopAll()
    }

    /** Name labels of the tiles, so they can be updated without restarting the video. */
    private val labels = mutableListOf<Pair<TextView, Camera>>()

    /** 🔔 = this camera can set off the alarm right now; 🔕 = its alarm is switched off. */
    private fun labelFor(camera: Camera) =
        // 🔔 only when this camera will really set off the alarm right now
        if (camera.alarm && AlarmService.isArmed(this)) "${camera.name}  🔔" else "${camera.name}  🔕"

    private fun updateLabels() {
        val current = CameraStore.load(this).associateBy { it.id }
        labels.forEach { (view, cam) -> view.text = labelFor(current[cam.id] ?: cam) }
    }

    fun stopAll() {
        startGeneration++
        handler.removeCallbacksAndMessages(null)
        tiles.forEach { it.first.stop() }
        tiles.clear()
    }

    /** Builds one tile per camera, then starts them one after another. */
    private fun refresh() {
        stopAll()
        labels.clear()
        grid.removeAllViews()

        val cameras = CameraStore.load(this)
        empty.visibility = if (cameras.isEmpty()) View.VISIBLE else View.GONE

        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val columns = if (landscape) 2 else 1

        cameras.chunked(columns).forEach { rowCameras ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowCameras.forEach { camera ->
                val tile = LayoutInflater.from(this).inflate(R.layout.item_camera_tile, row, false)
                (tile.layoutParams as LinearLayout.LayoutParams).apply {
                    width = 0
                    weight = 1f
                }
                val nameView = tile.findViewById<TextView>(R.id.name)
                labels.add(nameView to camera)
                nameView.text = labelFor(camera)
                tile.setOnClickListener { openFullscreen(camera) }
                tile.setOnLongClickListener { showCameraOptions(camera); true }
                row.addView(tile)

                val player = CameraTile(this, tile)
                player.onFailed = { maybeFollowCameras() }
                tiles.add(player to camera)
            }
            // keep tiles the same width when the last row is not full
            repeat(columns - rowCameras.size) {
                row.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
            }
            grid.addView(row)
        }

        // Start all cameras, a moment apart
        val generation = ++startGeneration
        tiles.forEachIndexed { i, _ ->
            handler.postDelayed({ startTile(i, generation) }, 100L + i * 150L)
        }
    }

    private var startGeneration = 0

    private fun startTile(i: Int, generation: Int) {
        if (generation != startGeneration || i >= tiles.size) return
        val (player, camera) = tiles[i]
        player.start(camera)
    }

    private fun openFullscreen(camera: Camera) {
        fullscreenCamera = camera
        // pause the whole grid while a camera is full screen: the other streams were
        // clogging the Wi-Fi and slowing down the full-screen picture and pan/tilt
        tiles.forEach { it.first.stop() }
        startActivity(
            Intent(this, FullscreenActivity::class.java)
                .putExtra(FullscreenActivity.EXTRA_CAMERA_ID, camera.id)
        )
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.action_armed)?.title = if (AlarmService.isArmed(this)) "🔔" else "🔕"
        return super.onPrepareOptionsMenu(menu)
    }

    /** "+" button: search the network (easiest) or type the address. */
    private fun addCameraChoice() {
        AlertDialog.Builder(this)
            .setTitle("Add camera")
            .setItems(arrayOf(
                "🔍  Search the network (recommended)",
                "✏️  Enter the address myself",
            )) { _, which ->
                if (which == 0) searchForCameras() else showCameraDialog(null, isNew = true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Cogwheel: settings grouped in sections, each item with an icon and a short explanation. */
    private fun showSettings() {
        val armed = AlarmService.isArmed(this)
        val hours = if (AlarmService.scheduleEnabled(this))
            "${fmt(AlarmService.scheduleFrom(this))} – ${fmt(AlarmService.scheduleTo(this))}" else "all day"
        val d = resources.displayMetrics.density
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
        }
        var dialog: AlertDialog? = null

        fun section(title: String) {
            list.addView(TextView(this).apply {
                text = title.uppercase()
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(0xFF6750A4.toInt())
                setPadding((24 * d).toInt(), (18 * d).toInt(), (24 * d).toInt(), (6 * d).toInt())
            })
        }

        fun row(icon: String, title: String, subtitle: String, action: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((24 * d).toInt(), (10 * d).toInt(), (24 * d).toInt(), (10 * d).toInt())
                val tv = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
                isClickable = true
                setOnClickListener { dialog?.dismiss(); action() }
            }
            r.addView(TextView(this).apply {
                text = icon; textSize = 22f
                layoutParams = LinearLayout.LayoutParams((44 * d).toInt(), -2)
            })
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(this).apply { text = title; textSize = 17f })
            texts.addView(TextView(this).apply { text = subtitle; textSize = 13f; alpha = 0.7f })
            r.addView(texts)
            list.addView(r)
        }

        section("Alarm")
        val sched = AlarmService.scheduleEnabled(this)
        val alarmTitle = when {
            armed && sched -> "Alarm: ON – sounds only $hours"
            armed -> "Alarm: ON – sounds all day"
            else -> "Alarm: OFF"
        }
        val alarmHint = when {
            armed -> "Tap to switch off"
            sched -> "Tap to switch on. Leave it on: it will sound only $hours"
            else -> "Tap to switch on"
        }
        row("🔔", alarmTitle, alarmHint) {
            toggleAlarm(); invalidateOptionsMenu()
        }
        row("📷", "Cameras with alarm", "Choose which cameras may set off the alarm") { chooseAlarmCameras() }
        row("🕘", "Alarm hours: $hours", "When the alarm may sound") { showAlarmHours() }
        row("📜", "Alarm history", "Every person detected") { showAlarmHistory() }
        row("✅", "Alarm status", "Is each camera being watched?") { showAlarmStatus() }
        val ignore = AlarmService.ignoreShort(this)
        row("🦋", "Ignore very short detections: ${if (ignore) "ON" else "OFF"}",
            "Skips blips of under 1½ s (insects, bats) unless they come back within 30 s") {
            AlarmService.setIgnoreShort(this, !ignore)
            Toast.makeText(this, "Ignore very short detections: ${if (!ignore) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
            showSettings()
        }
        row("🎵", "Alarm sound: ${AlarmService.alarmSoundName(this)}", "Choose the sound LocalCam plays") { chooseAlarmSound() }
        row("📢", "Test alarm", "Hear what an alarm sounds like") {
            if (AlarmService.isArmed(this)) AlarmService.send(this, AlarmService.ACTION_TEST)
            else Toast.makeText(this, "Switch the alarm on first (🔔 at the top)", Toast.LENGTH_LONG).show()
        }

        section("Cameras")
        row("🔍", "Search for cameras", "Find and add cameras on your Wi-Fi") { searchForCameras() }
        row("✏️", "Add a camera by address", "Type the camera's IP address yourself") { showCameraDialog(null, isNew = true) }

        section("Phone")
        row("🔋", "Keep the alarm running", "Stop the phone from putting LocalCam to sleep") { askBatteryExemption(always = true) }
        row("🔕", "Notification settings", "Allow LocalCam to show alarms") {
            try {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            } catch (e: Exception) { }
        }

        section("Help & info")
        row("❓", "Help", "How to use LocalCam") { showHelp() }
        row("ℹ️", "About LocalCam", "Version and information") { showAbout() }

        dialog = AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setNegativeButton("Close", null)
            .show()
    }

    /** Opens the phone's own sound picker (alarms, ringtones and notification sounds). */
    private fun chooseAlarmSound() {
        val intent = Intent(android.media.RingtoneManager.ACTION_RINGTONE_PICKER)
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_TYPE, android.media.RingtoneManager.TYPE_ALL)
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_TITLE, "LocalCam alarm sound")
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, AlarmService.defaultAlarmSound())
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, AlarmService.alarmSound(this))
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_SOUND)
        } catch (e: Exception) {
            Toast.makeText(this, "This phone has no sound picker", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SOUND || resultCode != RESULT_OK) return
        @Suppress("DEPRECATION")
        val uri = data?.getParcelableExtra<Uri>(android.media.RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        // the "Default" entry means: follow the phone's default alarm sound
        val isDefault = uri == null || android.provider.Settings.System.DEFAULT_ALARM_ALERT_URI == uri ||
            uri == AlarmService.defaultAlarmSound()
        AlarmService.setAlarmSound(this, if (isDefault) null else uri)
        Toast.makeText(this, "Alarm sound: ${AlarmService.alarmSoundName(this)}", Toast.LENGTH_SHORT).show()
    }

    /** Tick the cameras that may set off the alarm. */
    private fun chooseAlarmCameras(arming: Boolean = false) {
        val cams = CameraStore.load(this)
        if (cams.isEmpty()) {
            Toast.makeText(this, "Add a camera first (+ at the top)", Toast.LENGTH_LONG).show()
            return
        }
        val checked = cams.map { it.alarm }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Which cameras may set off the alarm?")
            .setMultiChoiceItems(cams.map { it.name }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton(if (arming) "Switch alarm ON" else "Save") { _, _ ->
                cams.forEachIndexed { i, c -> if (c.alarm != checked[i]) CameraStore.upsert(this, c.copy(alarm = checked[i])) }
                syncMainSwitch(armIfAny = arming)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Keeps the main switch in step with the cameras:
     * no camera ticked -> alarm off; a camera ticked while arming -> alarm on.
     */
    private fun syncMainSwitch(armIfAny: Boolean) {
        val anyOn = CameraStore.load(this).any { it.alarm }
        val armed = AlarmService.isArmed(this)
        when {
            !anyOn && armed -> disarm()
            !anyOn && armIfAny -> Toast.makeText(this, "No camera ticked, the alarm stays off", Toast.LENGTH_LONG).show()
            anyOn && !armed && armIfAny -> arm()
            else -> { AlarmService.reloadIfArmed(this); updateLabels() }
        }
    }

    private fun showHelp() {
        AlertDialog.Builder(this)
            .setTitle("How to use LocalCam")
            .setMessage(
                "• Tap a camera to watch it full screen.\n" +
                "• Long-press a camera to edit it, rename it, switch its alarm on or off, change its video settings, or switch its motion alarm and human detection on or off.\n" +
                "• Full screen: tap the picture to show or hide the buttons. 📼 recordings, 🔇/🔊 sound and HD/SD quality (both remembered per camera).\n" +
                "• Arrows move the camera (hold to keep moving). Hold 1, 2 or 3 to save a position, tap to go back to it.\n" +
                "• Zoom: pinch with two fingers, double-tap, or − / +. Drag with one finger to look around.\n" +
                "• Hold 🎤 to talk through the camera.\n" +
                "\nTHE ALARM – two kinds of switch\n" +
                "1. The main switch: 🔔 at the top (or ⚙️ › Alarm). It is the on/off switch for the whole alarm.\n" +
                "2. A switch per camera: chooses WHICH cameras may set off the alarm " +
                "(long-press a camera, or ⚙️ › Cameras with alarm).\n" +
                "A camera only sets off the alarm when BOTH its own switch and the main switch are on.\n\n" +
                "Example: you have Front gate, Street and Back gate. At night you want only the two gates.\n" +
                "• Tap 🔔 at the top, tick Front gate and Back gate, and confirm.\n" +
                "• The names now show: Front gate 🔔, Street 🔕, Back gate 🔔.\n" +
                "• Leave it like that. With alarm hours set (e.g. 18:00 – 05:00) it stays quiet during the day, " +
                "so you do not need to switch it off every morning.\n" +
                "• Going away for the evening and want Street too? Long-press Street › Switch alarm ON.\n" +
                "• Want no alarm at all? Tap 🔔 at the top: every camera shows 🔕. Your choice of cameras is kept " +
                "for the next time you switch it on.\n\n" +
                "Good to know:\n" +
                "• 🔔 next to a name = this camera will set off the alarm right now; 🔕 = it won't.\n" +
                "• Switching on one camera while the alarm is off also switches the main alarm on.\n" +
                "• Switching off the last camera also switches the main alarm off.\n" +
                "• ⚙️ › Alarm status shows whether each camera is really being watched.\n" +
                "• Ignore very short detections (on by default): a moth or bat near the camera's night " +
                "lights can look like a person for a split second. Such blips are listed in Alarm history " +
                "as \"very short, ignored\". A detection that lasts, or comes back within 30 s, still sounds.\n\n" +
                "LocalCam only uses your own Wi-Fi. It keeps working when the internet is down, as long as the router has power."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showAbout() {
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        AlertDialog.Builder(this)
            .setTitle("About LocalCam")
            .setMessage(
                "LocalCam $version\n\n" +
                "Watch iCSee / XMeye cameras on your own network, without the cloud.\n\n" +
                "Designed and tested by Coisvs.\n" +
                "Code written with help from Claude, an AI assistant by Anthropic.\n\n" +
                "Free and open source under the GNU GPL v3 licence.\n\n" +
                "LocalCam is not made by or connected with the makers of iCSee or XMeye."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun askBatteryExemption(always: Boolean) {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName) && !always) return
        AlertDialog.Builder(this)
            .setTitle("Keep the alarm running")
            .setMessage(
                "To hear the cameras with the screen off, the phone must not put LocalCam to sleep.\n\n" +
                "On the next screen choose Allow. On Huawei phones also go to Settings › Battery › App launch › LocalCam " +
                "and switch on Auto-launch, Secondary launch and Run in background."
            )
            .setPositiveButton("Continue") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun fmt(m: Int) = String.format("%02d:%02d", m / 60, m % 60)

    private fun showAlarmHours() {
        val on = AlarmService.scheduleEnabled(this)
        var from = AlarmService.scheduleFrom(this)
        var to = AlarmService.scheduleTo(this)
        val options = arrayOf(
            if (on) "Alarm hours: ON (tap to switch off)" else "Alarm hours: OFF – alarm all day (tap to switch on)",
            "From: ${fmt(from)}",
            "To: ${fmt(to)}",
        )
        AlertDialog.Builder(this)
            .setTitle("Alarm hours")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> { AlarmService.setSchedule(this, !on, from, to); showAlarmHours() }
                    1 -> android.app.TimePickerDialog(this, { _, h, m ->
                        from = h * 60 + m; AlarmService.setSchedule(this, true, from, to); showAlarmHours()
                    }, from / 60, from % 60, true).show()
                    2 -> android.app.TimePickerDialog(this, { _, h, m ->
                        to = h * 60 + m; AlarmService.setSchedule(this, true, from, to); showAlarmHours()
                    }, to / 60, to % 60, true).show()
                }
            }
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showAlarmHistory() {
        val h = AlarmService.history(this)
        AlertDialog.Builder(this)
            .setTitle("Alarm history")
            .setMessage(if (h.isEmpty()) "No alarms yet." else h.take(100).joinToString("\n"))
            .setPositiveButton("OK", null)
            .setNeutralButton("Clear") { _, _ -> AlarmService.clearHistory(this) }
            .show()
    }

    private fun showAlarmStatus() {
        val armed = AlarmService.isArmed(this)
        val notify = androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()
        val sb = StringBuilder()
        sb.append("Alarm armed: ${if (armed) "yes" else "NO"}\n")
        sb.append("Notifications allowed: ${if (notify) "yes" else "NO – switch on in Settings › Apps › LocalCam"}\n\n")
        val cams = CameraStore.load(this)
        cams.forEach { c ->
            val st = if (!c.alarm) "alarm off for this camera" else AlarmService.statusText[c.name] ?: "not started"
            sb.append("${c.name}: $st\n")
        }
        sb.append("\nLast events from cameras:\n")
        val ev = synchronized(AlarmService.events) { AlarmService.events.toList() }
        if (ev.isEmpty()) sb.append("(none yet)") else ev.take(10).forEach { sb.append(it).append("\n") }
        sb.append("\nAlarm log (newest first):\n")
        val log = AlarmService.logLines(this)
        if (log.isEmpty()) sb.append("(empty)") else log.take(60).forEach { sb.append(it).append("\n") }
        AlertDialog.Builder(this)
            .setTitle("Alarm status")
            .setMessage(sb.toString())
            .setPositiveButton("OK", null)
            .setNeutralButton("Notification settings") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                } catch (e: Exception) { }
            }
            .show()
    }

    /**
     * Main alarm switch. Switching ON always asks which cameras should watch, so the main switch
     * and the cameras stay in step: the alarm is on only while at least one camera is ticked.
     */
    private fun toggleAlarm() {
        if (AlarmService.isArmed(this)) disarm() else chooseAlarmCameras(arming = true)
    }

    private fun arm() {
        // Android 13+: ask permission to show notifications
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
        AlarmService.setArmed(this, true)
        val names = CameraStore.load(this).filter { it.alarm }.joinToString { it.name }
        Toast.makeText(this, "Alarm ON for: $names", Toast.LENGTH_SHORT).show()
        invalidateOptionsMenu()
        updateLabels()
        // Ask to be left running in the background (otherwise the phone may stop the alarm)
        askBatteryExemption(always = false)
    }

    private fun disarm() {
        AlarmService.setArmed(this, false)
        Toast.makeText(this, "Alarm switched off", Toast.LENGTH_SHORT).show()
        invalidateOptionsMenu()
        updateLabels()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_add) {
            addCameraChoice()
            return true
        }
        if (item.itemId == R.id.action_settings) {
            showSettings()
            return true
        }
        if (item.itemId == R.id.action_armed) {
            toggleAlarm()
            invalidateOptionsMenu()
            return true
        }
        if (item.itemId == R.id.action_alarm_hours) {
            showAlarmHours()
            return true
        }
        if (item.itemId == R.id.action_alarm_history) {
            showAlarmHistory()
            return true
        }
        if (item.itemId == R.id.action_alarm_status) {
            showAlarmStatus()
            return true
        }
        if (item.itemId == R.id.action_test_alarm) {
            if (AlarmService.isArmed(this)) {
                AlarmService.send(this, AlarmService.ACTION_TEST)
            } else {
                Toast.makeText(this, "Switch on 'Alarm armed' first", Toast.LENGTH_LONG).show()
            }
            return true
        }
        if (item.itemId == R.id.action_search) {
            searchForCameras()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    /** A found camera: say which of your cameras it is (so the app can follow it), or add it. */
    private fun linkOrAdd(f: FoundCamera) {
        val known = CameraStore.load(this)
        val options = known.map { "This is ${it.name}" } + "Add as a new camera"
        AlertDialog.Builder(this)
            .setTitle("${f.ip} (${f.name})")
            .setItems(options.toTypedArray()) { _, which ->
                if (which < known.size) {
                    val target = known[which]
                    // the same camera cannot be linked to two entries
                    val list = known.map { if (it.mac == f.mac) it.copy(mac = "") else it }
                        .map { if (it.id == target.id) it.copy(ip = f.ip, mac = f.mac) else it }
                    CameraStore.save(this, list)
                    AlarmService.reloadIfArmed(this)
                    Toast.makeText(this, "${target.name} linked to ${f.ip}", Toast.LENGTH_SHORT).show()
                    refresh()
                } else {
                    showCameraDialog(
                        Camera(
                            id = UUID.randomUUID().toString(),
                            name = f.name,
                            ip = f.ip,
                            user = known.firstOrNull()?.user ?: "admin",
                            mac = f.mac,
                        ),
                        isNew = true,
                    )
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCameraOptions(tapped: Camera) {
        // The tile remembers the camera as it was when the grid was built; read the current
        // settings instead, otherwise the menu shows (and toggles) an out-of-date alarm state.
        val camera = CameraStore.find(this, tapped.id) ?: tapped
        AlertDialog.Builder(this)
            .setTitle(camera.name)
            .setItems(
                arrayOf(
                    "Edit",
                    if (camera.alarm) "Switch alarm OFF for this camera" else "Switch alarm ON for this camera",
                    "Delete",
                    "Video settings",
                    "Detection settings (motion / human)",
                    if (camera.swapPan) "Pan direction: swapped (tap to reset)" else "Swap pan left/right",
                    if (camera.swapTilt) "Tilt direction: swapped (tap to reset)" else "Swap tilt up/down",
                )
            ) { _, which ->
                when (which) {
                    5 -> { CameraStore.upsert(this, camera.copy(swapPan = !camera.swapPan)); refresh() }
                    6 -> { CameraStore.upsert(this, camera.copy(swapTilt = !camera.swapTilt)); refresh() }
                    4 -> DetectionSettings.show(this, camera)
                    3 -> {
                        // free this camera's connection while its settings are read and changed
                        val tile = tiles.firstOrNull { it.second.id == camera.id }?.first
                        tile?.stop()
                        handler.postDelayed({
                            VideoSettings.show(this, camera) { tile?.start(camera) }
                        }, 1500L)
                    }
                    0 -> showCameraDialog(camera, isNew = false)
                    1 -> {
                        val updated = camera.copy(alarm = !camera.alarm)
                        CameraStore.upsert(this, updated)
                        // switching a camera ON also switches the main alarm on;
                        // switching the last camera OFF switches the main alarm off
                        syncMainSwitch(armIfAny = updated.alarm)
                        if (AlarmService.isArmed(this)) {
                            Toast.makeText(this, "Alarm ${if (updated.alarm) "ON" else "OFF"} for ${camera.name}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    2 -> AlertDialog.Builder(this)
                        .setMessage("Delete ${camera.name}?")
                        .setPositiveButton("Delete") { _, _ ->
                            CameraStore.delete(this, camera.id)
                            AlarmService.reloadIfArmed(this)
                            refresh()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .show()
    }

    private fun showCameraDialog(existing: Camera?, isNew: Boolean) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_camera, null)
        val inName = view.findViewById<TextInputEditText>(R.id.inName)
        val inIp = view.findViewById<TextInputEditText>(R.id.inIp)
        val inPort = view.findViewById<TextInputEditText>(R.id.inPort)
        val inUser = view.findViewById<TextInputEditText>(R.id.inUser)
        val inPass = view.findViewById<TextInputEditText>(R.id.inPass)

        inName.setText(existing?.name ?: "")
        inIp.setText(existing?.ip ?: "")
        inPort.setText((existing?.port ?: 554).toString())
        inUser.setText(existing?.user ?: "admin")
        inPass.setText(existing?.password ?: "")

        AlertDialog.Builder(this)
            .setTitle(if (isNew) "Add camera" else "Edit camera")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val ip = inIp.text.toString().trim()
                if (ip.isEmpty()) {
                    Toast.makeText(this, "Please enter the camera's IP address", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val camera = Camera(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = inName.text.toString().trim().ifEmpty { ip },
                    ip = ip,
                    port = inPort.text.toString().toIntOrNull() ?: 554,
                    user = inUser.text.toString().trim().ifEmpty { "admin" },
                    password = inPass.text.toString(),
                    mac = existing?.mac ?: "",
                    alarm = existing?.alarm ?: true,
                    swapPan = existing?.swapPan ?: false,
                    swapTilt = existing?.swapTilt ?: false,
                )
                CameraStore.upsert(this, camera)
                AlarmService.reloadIfArmed(this)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
