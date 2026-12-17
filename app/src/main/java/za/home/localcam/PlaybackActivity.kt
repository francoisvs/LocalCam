package za.home.localcam

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Plays one recording from the camera's SD card. */
class PlaybackActivity : AppCompatActivity() {

    private lateinit var player: DvripPlayer
    private lateinit var camera: Camera
    private lateinit var rec: DvripPlayer.Recording

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        camera = intent.getStringExtra(FullscreenActivity.EXTRA_CAMERA_ID)
            ?.let { CameraStore.find(this, it) } ?: run { finish(); return }
        rec = DvripPlayer.Recording(
            intent.getStringExtra("file") ?: "", intent.getStringExtra("begin") ?: "", intent.getStringExtra("end") ?: "")
        title = "${camera.name}  ${rec.begin.substringAfter(' ')}"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val frame = AspectFrameLayout(this)
        val video = TextureView(this)
        frame.addView(video, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        val status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        // controls: pause/play and sound
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val controls = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setBackgroundColor(0x66000000)
            gravity = Gravity.CENTER
        }
        val pause = android.widget.Button(this).apply { text = "⏸ Pause" }
        val sound = android.widget.Button(this)
        fun showSound() { sound.text = if (prefs.getBoolean("sound_${camera.id}", false)) "🔊 Sound on" else "🔇 Sound off" }
        showSound()
        controls.addView(pause); controls.addView(sound)
        root.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)

        player = DvripPlayer(video, status)
        player.soundOn = prefs.getBoolean("sound_${camera.id}", false)
        pause.setOnClickListener {
            player.paused = !player.paused
            pause.text = if (player.paused) "▶ Play" else "⏸ Pause"
        }
        sound.setOnClickListener {
            val on = !prefs.getBoolean("sound_${camera.id}", false)
            prefs.edit().putBoolean("sound_${camera.id}", on).apply()
            player.soundOn = on
            showSound()
        }
        player.onEnded = { pause.text = "↻ Play again"; pause.setOnClickListener { recreate() } }
    }

    override fun onStart() {
        super.onStart()
        if (::player.isInitialized) player.startRecording(camera, rec)
    }

    override fun onStop() {
        super.onStop()
        if (::player.isInitialized) player.stop()
    }
}
