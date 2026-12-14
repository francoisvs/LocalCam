package za.home.localcam

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView

/**
 * Plays one camera in a grid tile with ExoPlayer (not VLC: VLC's RTSP part could only keep
 * one stream running at a time on this phone). Reconnects automatically.
 */
@OptIn(UnstableApi::class)
class TilePlayer(
    private val context: Context,
    private val playerView: PlayerView,
    private val status: TextView,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var urls: List<String> = emptyList()
    private var index = 0
    private var playing = false
    private var worked = false

    /** Called when the first picture is shown. */
    var onFirstFrame: (() -> Unit)? = null

    /** Called every time the stream fails (used to look for the camera at a new address). */
    var onFailed: (() -> Unit)? = null

    /** Called once per start(), when the stream first shows video or first fails. */
    var onSettled: (() -> Unit)? = null

    private val url: String? get() = urls.getOrNull(index)

    private val retry = Runnable {
        if (worked) url?.let { open(it) } else next()
    }
    private val watchdog = Runnable {
        if (!playing && url != null) {
            showStatus("No response – retrying…")
            onFailed?.invoke()
            settle()
            next()
        }
    }

    /** Plays the first address; falls back to the others if it does not work. */
    fun start(vararg addresses: String) {
        stop()
        urls = addresses.toList()
        index = 0
        worked = false
        url?.let { open(it) }
    }

    fun stop() {
        onSettled = null
        urls = emptyList()
        index = 0
        handler.removeCallbacks(retry)
        handler.removeCallbacks(watchdog)
        releasePlayer()
    }

    private fun next() {
        if (urls.isEmpty()) return
        index = (index + 1) % urls.size
        open(urls[index])
    }

    private fun settle() {
        val callback = onSettled
        onSettled = null
        callback?.invoke()
    }

    private fun failed(reason: String) {
        if (url == null) return
        playing = false
        showStatus("$reason – retrying…")
        onFailed?.invoke()
        settle()
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, RETRY_MS)
    }

    private fun open(target: String) {
        handler.removeCallbacks(retry)
        handler.removeCallbacks(watchdog)
        releasePlayer()
        playing = false
        showStatus("Connecting…")

        // Small buffer = picture close to real time
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1000, 2000, 250, 500)
            .build()

        val p = ExoPlayer.Builder(context).setLoadControl(loadControl).build()
        p.volume = 0f
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()

        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                playing = true
                worked = true
                showStatus(null)
                onFirstFrame?.invoke()
                settle()
            }

            override fun onPlayerError(error: PlaybackException) {
                failed("Error")
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) failed("Stream ended")
            }
        })

        playerView.player = p
        val source = RtspMediaSource.Factory()
            .setForceUseRtpTcp(true) // video inside the RTSP connection, like the VLC fix
            .setTimeoutMs(8000)
            .createMediaSource(MediaItem.fromUri(Uri.parse(target)))
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
        player = p

        handler.postDelayed(watchdog, WATCHDOG_MS)
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    private fun showStatus(text: String?) {
        if (text == null) {
            status.visibility = View.GONE
        } else {
            status.text = text
            status.visibility = View.VISIBLE
        }
    }

    companion object {
        private const val RETRY_MS = 5_000L
        private const val WATCHDOG_MS = 20_000L
    }
}
