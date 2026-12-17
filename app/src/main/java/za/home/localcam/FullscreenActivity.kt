package za.home.localcam

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton

/** One camera, full screen (camera's own protocol, VLC as backup). Tap the picture to show/hide the top bar. */
class FullscreenActivity : AppCompatActivity() {

    private lateinit var camera: Camera
    /** Backup player (RTSP), used only if the camera's own protocol does not work. */
    private lateinit var player: TilePlayer
    private lateinit var native: DvripPlayer
    private lateinit var preview: DvripPlayer
    private var ptz: PtzController? = null
    /** True if the camera's own protocol did not work and VLC (RTSP) is used instead. */
    private var useRtsp = false
    private lateinit var quality: MaterialButton
    private var hd = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_CAMERA_ID)
        val found = id?.let { CameraStore.find(this, it) }
        if (found == null) {
            finish()
            return
        }
        camera = found
        // HD or SD: each camera remembers the last choice
        hd = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("hd_${camera.id}", true)
        // Opened from an alarm notification: silence the alarm
        if (intent.getBooleanExtra(EXTRA_FROM_ALARM, false) && AlarmService.isArmed(this)) {
            AlarmService.send(this, AlarmService.ACTION_STOP_SOUND)
        }

        setContentView(R.layout.activity_fullscreen)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        findViewById<TextView>(R.id.name).text = camera.name
        val overlay = findViewById<LinearLayout>(R.id.overlay)
        val ptzPanel = findViewById<View>(R.id.ptz)
        // tap = show/hide buttons; pinch, drag, double-tap and − / + = digital zoom
        val zoom = ZoomHelper(
            context = this,
            touchArea = findViewById(R.id.root),
            targets = listOf(findViewById(R.id.native_frame), findViewById(R.id.video)),
            levelButton = findViewById(R.id.zoom_level),
        ) {
            val show = overlay.visibility != View.VISIBLE
            overlay.visibility = if (show) View.VISIBLE else View.GONE
            ptzPanel.visibility = if (show) View.VISIBLE else View.GONE
        }
        zoom.attach()
        findViewById<View>(R.id.zoom_in).setOnClickListener { zoom.zoomIn() }
        findViewById<View>(R.id.zoom_out).setOnClickListener { zoom.zoomOut() }
        setupPtz()
        setupTalk()

        val sound = findViewById<MaterialButton>(R.id.sound)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        fun showSound() { sound.text = if (prefs.getBoolean("sound_${camera.id}", false)) "🔊" else "🔇" }
        showSound()
        sound.setOnClickListener {
            val on = !prefs.getBoolean("sound_${camera.id}", false)
            prefs.edit().putBoolean("sound_${camera.id}", on).apply()
            native.soundOn = on
            showSound()
        }
        findViewById<MaterialButton>(R.id.recordings).setOnClickListener {
            startActivity(android.content.Intent(this, RecordingsActivity::class.java)
                .putExtra(EXTRA_CAMERA_ID, camera.id))
        }
        quality = findViewById(R.id.quality)
        quality.setOnClickListener {
            hd = !hd
            getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("hd_${camera.id}", hd).apply()
            play()
        }

        player = TilePlayer(this, findViewById(R.id.video), findViewById(R.id.status))
        // HD player (shows no status text: the preview covers the wait)
        native = DvripPlayer(findViewById(R.id.video_native), null)
        native.soundOn = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("sound_${camera.id}", false)
        native.onGiveUp = {
            useRtsp = true
            play()
        }
        // HD picture too big for this phone: stay on the SD picture (already playing)
        native.onTooLarge = {
            hd = false
            quality.text = "SD"
            android.widget.Toast.makeText(this, "This camera's HD is too large for this phone; showing SD", android.widget.Toast.LENGTH_LONG).show()
            controller().warmUp()
        }
        native.onFirstFrame = {
            // HD ready: show it and stop the preview stream
            findViewById<View>(R.id.video_native).alpha = 1f
            findViewById<View>(R.id.snapshot).visibility = View.GONE
            preview.stop()
            controller().warmUp()
        }
        // quick preview from the lighter stream, shown until HD is ready
        preview = DvripPlayer(findViewById(R.id.video_native_sd), findViewById(R.id.status))
        preview.onFirstFrame = {
            findViewById<View>(R.id.snapshot).visibility = View.GONE
            // watching in SD: get pan/tilt ready now (in HD this happens when HD appears)
            if (!hd) controller().warmUp()
        }
    }

    override fun onStart() {
        super.onStart()
        if (::player.isInitialized) play()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupPtz() {
        val ui = android.os.Handler(android.os.Looper.getMainLooper())
        fun hold(id: Int, command: String) {
            var down = 0L
            findViewById<View>(id).setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true; down = System.currentTimeMillis()
                        controller().startMove(command)
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        // a quick tap = a small nudge: move for at least 0.4 s
                        val wait = (400L - (System.currentTimeMillis() - down)).coerceAtLeast(0L)
                        ui.postDelayed({ controller().stopMove(command) }, wait)
                    }
                }
                true
            }
        }
        val up = if (camera.swapTilt) "DirectionDown" else "DirectionUp"
        val down = if (camera.swapTilt) "DirectionUp" else "DirectionDown"
        val left = if (camera.swapPan) "DirectionRight" else "DirectionLeft"
        val right = if (camera.swapPan) "DirectionLeft" else "DirectionRight"
        hold(R.id.ptz_up, up)
        hold(R.id.ptz_down, down)
        hold(R.id.ptz_left, left)
        hold(R.id.ptz_right, right)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        // each camera remembers its own method (older versions kept one for all cameras)
        PtzController.method = prefs.getInt("ptz_method_${camera.id}", prefs.getInt("ptz_method", 2))
        findViewById<View>(R.id.ptz_stop).setOnClickListener { controller().stopAll() }
        // hold ■ to try the next start/stop method (cameras differ)
        findViewById<View>(R.id.ptz_stop).setOnLongClickListener {
            controller().stopAll()
            PtzController.method = PtzController.method % PtzController.METHODS + 1
            prefs.edit().putInt("ptz_method_${camera.id}", PtzController.method).apply()
            android.widget.Toast.makeText(this, "Pan/tilt method ${PtzController.method} of ${PtzController.METHODS}", android.widget.Toast.LENGTH_SHORT).show()
            true
        }
        listOf(R.id.preset1 to 1, R.id.preset2 to 2, R.id.preset3 to 3).forEach { (id, n) ->
            findViewById<View>(id).setOnClickListener {
                controller().gotoPreset(n)
                android.widget.Toast.makeText(this, "Going to position $n", android.widget.Toast.LENGTH_SHORT).show()
            }
            findViewById<View>(id).setOnLongClickListener {
                controller().savePreset(n)
                android.widget.Toast.makeText(this, "Position $n saved", android.widget.Toast.LENGTH_SHORT).show()
                true
            }
        }
    }

    private var talk: TalkSession? = null

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupTalk() {
        val button = findViewById<android.widget.Button>(R.id.talk)
        button.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 20)
                        return@setOnTouchListener true
                    }
                    v.isPressed = true
                    button.text = "🎤 …"
                    // mute the camera's sound while talking, to avoid echo
                    native.soundOn = false
                    talk = TalkSession(camera).also { it.start() }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    button.text = "🎤 Talk"
                    talk?.stop()
                    talk = null
                    native.soundOn = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("sound_${camera.id}", false)
                }
            }
            true
        }
    }

    private fun controller(): PtzController = ptz ?: PtzController(camera).also { ptz = it }

    override fun onStop() {
        super.onStop()
        ptz?.close()
        ptz = null
        talk?.stop()
        talk = null
        if (::player.isInitialized) { player.stop(); native.stop(); preview.stop() }
        // Going to the background (not just back to the grid): stop the grid streams as well
        if (!isFinishing && !isChangingConfigurations) MainActivity.stopGridInBackground()
    }

    private fun play() {
        quality.text = if (hd) "HD" else "SD"
        val nativeFrame = findViewById<View>(R.id.native_frame)
        val vlcView = findViewById<View>(R.id.video)
        if (useRtsp) {
            native.stop()
            preview.stop()
            nativeFrame.visibility = View.GONE
            vlcView.visibility = View.VISIBLE
            player.start(camera.rtspUrl(stream = if (hd) 0 else 1), camera.rtspUrl(stream = if (hd) 1 else 0))
        } else {
            player.stop()
            vlcView.visibility = View.GONE
            nativeFrame.visibility = View.VISIBLE
            val snap = findViewById<android.widget.ImageView>(R.id.snapshot)
            Snapshots.load(this, camera.id)?.let {
                snap.setImageBitmap(it)
                snap.visibility = View.VISIBLE
            }
            preview.start(camera, hd = false)
            if (hd) {
                findViewById<View>(R.id.video_native).alpha = 0f
                native.start(camera, hd = true)
            } else {
                native.stop()
                findViewById<View>(R.id.video_native).alpha = 0f
            }
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    companion object {
        const val EXTRA_CAMERA_ID = "camera_id"
        const val EXTRA_FROM_ALARM = "from_alarm"
    }
}
