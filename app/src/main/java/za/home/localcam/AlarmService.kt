package za.home.localcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Runs in the background while the alarm is armed (with a small permanent notification).
 * Listens to every camera's own alarm events and sounds a loud alarm when a person is detected.
 */
class AlarmService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val watchers = mutableListOf<CameraWatcher>()
    private val lastAlarm = HashMap<String, Long>()
    /** For the "ignore very short detections" filter, per camera id. */
    private val activeSince = HashMap<String, Long>()
    private val lastBlip = HashMap<String, Long>()
    private val pendingConfirm = HashMap<String, Runnable>()
    private val states = LinkedHashMap<String, String>()

    private var player: MediaPlayer? = null
    private var savedAlarmVolume = -1
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val stopSoundLater = Runnable { stopSound() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
        ServiceCompat.startForeground(
            this, ONGOING_ID, ongoingNotification("Starting…"),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        // Keep the phone's processor and Wi-Fi awake enough to hear the cameras with the screen off
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocalCam:alarm").apply {
            setReferenceCounted(false); acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LocalCam:alarm").apply {
            setReferenceCounted(false); acquire()
        }
        running = true
        log(this, "Alarm started")
        startWatchers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SOUND -> stopSound()
            ACTION_RELOAD -> startWatchers()
            ACTION_TEST -> alarm(CameraStore.load(this).firstOrNull { it.alarm }, "Test")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        log(this, if (isArmed(this)) "Alarm stopped by the phone" else "Alarm switched off")
        stopWatchers()
        stopSound()
        handler.removeCallbacksAndMessages(null)
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun startWatchers() {
        stopWatchers()
        states.clear()
        statusText.clear()
        // Only cameras with their alarm switched on are watched
        val cameras = CameraStore.load(this).filter { it.alarm }
        for (camera in cameras) {
            states[camera.id] = "connecting"
            val watcher = CameraWatcher(
                camera,
                onEvent = { cam, event, status -> handler.post { onCameraEvent(cam, event, status) } },
                onState = { cam, state -> handler.post {
                    if (states[cam.id] != state) log(this, "${cam.name}: $state")
                    states[cam.id] = state; statusText[cam.name] = state; updateOngoing()
                } },
            )
            watchers.add(watcher)
            watcher.start()
        }
        updateOngoing()
    }

    private fun stopWatchers() {
        watchers.forEach { it.stop() }
        watchers.clear()
    }

    /**
     * The camera reports an event. With "Human detection" switched on in the camera (in iCSee),
     * its motion alarm only fires for people, so motion and human events both count.
     */
    private fun onCameraEvent(camera: Camera, event: String, status: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        events.add(0, "$t ${camera.name}: $event ${status}".trim())
        log(this, "${camera.name}: camera reported $event $status".trim())
        while (events.size > 20) events.removeAt(events.size - 1)
        val e = event.lowercase()
        val isPerson = e.contains("human") || e.contains("person") || e.contains("pedestrian") ||
            e.contains("motion")
        val isStart = status.isEmpty() || status.equals("Start", ignoreCase = true)
        val isStop = status.equals("Stop", ignoreCase = true)
        if (!isPerson) return
        if (ignoreShort(this) && status.isNotEmpty()) {
            // Filter: a detection that starts and stops within a second is usually an insect
            // or bat close to the infrared lights. Sound only if it lasts, or comes back soon.
            val id = camera.id
            if (isStart) {
                val now = System.currentTimeMillis()
                val previousBlip = lastBlip[id] ?: 0L
                activeSince[id] = now
                pendingConfirm.remove(id)?.let { handler.removeCallbacks(it) }
                if (now - previousBlip < REPEAT_MS) {
                    log(this, "${camera.name}: second detection within ${REPEAT_MS / 1000} s, alarm")
                    trigger(camera, event)
                } else {
                    val check = Runnable {
                        pendingConfirm.remove(id)
                        if (activeSince[id] != null) trigger(camera, event)
                    }
                    pendingConfirm[id] = check
                    handler.postDelayed(check, CONFIRM_MS)
                }
            } else if (isStop) {
                val since = activeSince.remove(id) ?: return
                val pending = pendingConfirm.remove(id)
                if (pending != null) {
                    handler.removeCallbacks(pending)
                    val now = System.currentTimeMillis()
                    lastBlip[id] = now
                    val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
                    addHistory(this, "$stamp  ${camera.name}  (very short, ignored)")
                    log(this, "${camera.name}: very short detection (${now - since} ms), ignored")
                }
            }
            return
        }
        if (!isStart) return
        trigger(camera, event)
    }

    /** Detection confirmed: sound the alarm (with cooldown and alarm hours). */
    private fun trigger(camera: Camera, event: String) {
        val now = System.currentTimeMillis()
        val last = lastAlarm[camera.id] ?: 0L
        if (now - last < COOLDOWN_MS) return
        lastAlarm[camera.id] = now
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        if (!inSchedule(this)) {
            addHistory(this, "$stamp  ${camera.name}  (outside alarm hours, silent)")
            return
        }
        addHistory(this, "$stamp  ${camera.name}")
        alarm(camera, event)
    }

    private fun alarm(camera: Camera?, event: String) {
        val name = camera?.name ?: "Test"
        Log.i("LocalCam", "ALARM: $name ($event)")
        startSound()

        val openIntent = if (camera != null) {
            Intent(this, FullscreenActivity::class.java)
                .putExtra(FullscreenActivity.EXTRA_CAMERA_ID, camera.id)
                .putExtra(FullscreenActivity.EXTRA_FROM_ALARM, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } else {
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val open = PendingIntent.getActivity(
            this, (camera?.id ?: "test").hashCode(), openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AlarmService::class.java).setAction(ACTION_STOP_SOUND),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        val notification = NotificationCompat.Builder(this, CHANNEL_ALARM)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(if (event == "Test") "Test alarm: $name" else "Person detected: $name")
            .setContentText("At $time – tap to view the camera")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_lock_silent_mode, "Stop alarm", stop)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(ALARM_ID_BASE + Math.floorMod((camera?.id ?: "test").hashCode(), 1000), notification)
    }

    /** Loud alarm sound on the alarm channel, which also plays when the phone is on silent. */
    private fun startSound() {
        handler.removeCallbacks(stopSoundLater)
        handler.postDelayed(stopSoundLater, SOUND_MS)
        if (player != null) return
        try {
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            savedAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)

            val uri = alarmSound(this)
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@AlarmService, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.w("LocalCam", "could not play alarm sound, using the phone's default", e)
            try {
                player?.release()
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    setDataSource(this@AlarmService, defaultAlarmSound())
                    isLooping = true; prepare(); start()
                }
            } catch (x: Exception) { player = null }
        }
    }

    private fun stopSound() {
        handler.removeCallbacks(stopSoundLater)
        player?.let {
            try { it.stop() } catch (e: Exception) { }
            it.release()
        }
        player = null
        if (savedAlarmVolume >= 0) {
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0)
            savedAlarmVolume = -1
        }
    }

    private fun updateOngoing() {
        val cameras = CameraStore.load(this).associateBy { it.id }
        val listening = states.values.count { it == "listening" }
        val text = if (states.isEmpty()) "No cameras with the alarm switched on"
        else "Watching $listening of ${states.size} cameras"
        val details = states.entries.joinToString("\n") { (id, state) ->
            "${cameras[id]?.name ?: "?"}: $state"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(ONGOING_ID, ongoingNotification(text, details))
    }

    private fun ongoingNotification(text: String, details: String = text): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("LocalCam alarm armed")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(details))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        /** Latest state per camera name, shown in the app's "Alarm status". */
        val statusText = java.util.concurrent.ConcurrentHashMap<String, String>()
        /** Last alarm events received (newest first), shown in "Alarm status". */
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())

        private const val CHANNEL_ONGOING = "armed"
        private const val CHANNEL_ALARM = "alarm"
        private const val ONGOING_ID = 1
        private const val ALARM_ID_BASE = 1000
        private const val COOLDOWN_MS = 60_000L
        /** A detection must last this long (or come back within REPEAT_MS) to sound. */
        private const val CONFIRM_MS = 1_500L
        private const val REPEAT_MS = 30_000L

        fun ignoreShort(c: Context) = prefs(c).getBoolean("ignore_short", true)
        fun setIgnoreShort(c: Context, on: Boolean) = prefs(c).edit().putBoolean("ignore_short", on).apply()
        private const val SOUND_MS = 60_000L

        const val ACTION_STOP_SOUND = "za.home.localcam.STOP_SOUND"
        const val ACTION_RELOAD = "za.home.localcam.RELOAD"
        const val ACTION_TEST = "za.home.localcam.TEST"

        private const val PREFS = "settings"
        private const val KEY_ARMED = "armed"

        // ---- alarm hours: sound the alarm only between these times (e.g. 18:00 – 06:00)
        fun scheduleEnabled(c: Context) = prefs(c).getBoolean("sched_on", false)
        fun scheduleFrom(c: Context) = prefs(c).getInt("sched_from", 18 * 60)
        fun scheduleTo(c: Context) = prefs(c).getInt("sched_to", 6 * 60)
        fun setSchedule(c: Context, on: Boolean, from: Int, to: Int) =
            prefs(c).edit().putBoolean("sched_on", on).putInt("sched_from", from).putInt("sched_to", to).apply()

        fun inSchedule(c: Context): Boolean {
            if (!scheduleEnabled(c)) return true
            val cal = java.util.Calendar.getInstance()
            val now = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
            val from = scheduleFrom(c); val to = scheduleTo(c)
            return if (from <= to) now in from until to else now >= from || now < to
        }

        /** True while the alarm service is really running (the "armed" setting alone does not prove it). */
        @Volatile var running = false

        // ---- alarm log: when the alarm started/stopped and when camera links dropped or came back
        fun log(c: Context, text: String) {
            val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
            val p = prefs(c)
            val old = p.getString("log", "")!!.split("\n").filter { it.isNotBlank() }
            p.edit().putString("log", (listOf("$stamp  $text") + old).take(300).joinToString("\n")).apply()
        }

        fun logLines(c: Context): List<String> =
            prefs(c).getString("log", "")!!.split("\n").filter { it.isNotBlank() }

        // ---- alarm history (kept on the phone, newest first, last 200)
        fun history(c: Context): List<String> =
            prefs(c).getString("history", "")!!.split("\n").filter { it.isNotBlank() }

        fun addHistory(c: Context, line: String) {
            val list = (listOf(line) + history(c)).take(200)
            prefs(c).edit().putString("history", list.joinToString("\n")).apply()
        }

        fun clearHistory(c: Context) = prefs(c).edit().remove("history").apply()

        private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // ---- alarm sound (empty = the phone's default alarm sound)
        fun defaultAlarmSound(): android.net.Uri =
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)

        fun alarmSound(c: Context): android.net.Uri =
            prefs(c).getString("sound_uri", null)?.let { android.net.Uri.parse(it) } ?: defaultAlarmSound()

        fun setAlarmSound(c: Context, uri: android.net.Uri?) =
            prefs(c).edit().apply { if (uri == null) remove("sound_uri") else putString("sound_uri", uri.toString()) }.apply()

        fun alarmSoundName(c: Context): String {
            if (prefs(c).getString("sound_uri", null) == null) return "phone's default"
            return try { RingtoneManager.getRingtone(c, alarmSound(c))?.getTitle(c) ?: "chosen sound" } catch (e: Exception) { "chosen sound" }
        }

        fun isArmed(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ARMED, false)

        fun setArmed(context: Context, armed: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ARMED, armed).apply()
            val intent = Intent(context, AlarmService::class.java)
            if (armed) ContextCompat.startForegroundService(context, intent)
            else context.stopService(intent)
        }

        /** Call after cameras are added, edited or moved, so the service watches the right addresses. */
        fun reloadIfArmed(context: Context) {
            if (!isArmed(context)) return
            ContextCompat.startForegroundService(
                context, Intent(context, AlarmService::class.java).setAction(ACTION_RELOAD)
            )
        }

        fun send(context: Context, action: String) {
            ContextCompat.startForegroundService(context, Intent(context, AlarmService::class.java).setAction(action))
        }

        fun createChannels(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ONGOING, "Alarm armed", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ALARM, "Person detected", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null) // the service plays its own loud alarm sound
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
    }
}
