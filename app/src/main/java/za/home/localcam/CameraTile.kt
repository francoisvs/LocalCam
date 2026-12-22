package za.home.localcam

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.widget.ImageView
import android.view.View
import android.widget.TextView
import androidx.media3.ui.PlayerView

/**
 * One grid tile. Plays through the camera's own protocol (fast, like iCSee);
 * if that never works for this camera, switches to RTSP (ExoPlayer) by itself.
 */
class CameraTile(private val context: Context, root: View) {
    private val snapshot: ImageView = root.findViewById(R.id.snapshot)
    private val handler = Handler(Looper.getMainLooper())
    /** Saves a fresh picture every 30 s while live, for the next time the grid opens. */
    private val saveSnapshot = object : Runnable {
        override fun run() {
            camera?.let { Snapshots.capture(context, it.id, nativeView) }
            handler.postDelayed(this, 30_000L)
        }
    }
    private val nativeView: TextureView = root.findViewById(R.id.video_native)
    private val rtspView: PlayerView = root.findViewById(R.id.video)
    private val status: TextView = root.findViewById(R.id.status)
    private val native = DvripPlayer(nativeView, status)
    private val rtsp = TilePlayer(context, rtspView, status)
    private var useRtsp = false
    private var camera: Camera? = null

    var onFailed: (() -> Unit)? = null
        set(value) {
            field = value
            native.onFailed = value
            rtsp.onFailed = value
        }

    init {
        native.onFirstFrame = {
            snapshot.visibility = View.GONE
            handler.removeCallbacks(saveSnapshot)
            handler.postDelayed(saveSnapshot, 1_000L)
        }
        rtsp.onFirstFrame = { snapshot.visibility = View.GONE }
        native.onGiveUp = {
            useRtsp = true
            camera?.let { startRtsp(it) }
        }
    }

    fun start(camera: Camera) {
        this.camera = camera
        // show the last picture straight away, live video replaces it when it arrives
        val last = Snapshots.load(context, camera.id)
        if (last != null) {
            snapshot.setImageBitmap(last)
            snapshot.visibility = View.VISIBLE
        }
        // the camera's own protocol has worked before (e.g. in full screen): use it again
        if (useRtsp && DvripPlayer.works(context, camera.id)) useRtsp = false
        if (useRtsp) {
            startRtsp(camera)
        } else {
            rtsp.stop()
            rtspView.visibility = View.GONE
            nativeView.visibility = View.VISIBLE
            native.start(camera, hd = false)
        }
    }

    private fun startRtsp(camera: Camera) {
        native.stop()
        nativeView.visibility = View.GONE
        rtspView.visibility = View.VISIBLE
        rtsp.start(camera.rtspUrl(stream = 1), camera.rtspUrl(stream = 0))
    }

    fun stop() {
        handler.removeCallbacks(saveSnapshot)
        if (nativeView.visibility == View.VISIBLE && snapshot.visibility != View.VISIBLE) {
            camera?.let { Snapshots.capture(context, it.id, nativeView) }
        }
        native.stop()
        rtsp.stop()
    }
}
