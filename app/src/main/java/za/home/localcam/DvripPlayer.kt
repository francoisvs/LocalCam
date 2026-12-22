package za.home.localcam

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer

/**
 * Plays a camera through its own protocol (port 34567, "DVRIP"), the same way iCSee does:
 * log in, ask for the live stream, unpack the video frames and decode them on the phone.
 * If this never works for a camera, [onGiveUp] is called so the app can use RTSP instead.
 */
class DvripPlayer(
    private val textureView: TextureView,
    private val status: TextView?,
) {
    /** Called (on the main thread) when the stream drops. */
    var onFailed: (() -> Unit)? = null
    /** Called (on the main thread) when the first picture is shown. */
    var onFirstFrame: (() -> Unit)? = null
    /** Called (on the main thread) if this camera never works this way: switch to RTSP. */
    var onGiveUp: (() -> Unit)? = null
    /** Called (on the main thread) if the phone cannot decode this stream's picture size. */
    var onTooLarge: (() -> Unit)? = null

    class TooLargeException(msg: String) : Exception(msg)


    /** A recording on the camera's SD card (from OPFileQuery). */
    data class Recording(val fileName: String, val begin: String, val end: String)

    /** Set to play a recording instead of the live view. */
    private var recording: Recording? = null

    /** Pause a recording (the camera waits while we don't read). */
    @Volatile var paused = false

    /** Called (on the main thread) when a recording has finished playing. */
    var onEnded: (() -> Unit)? = null

    /** Plays a recording from the SD card (paced to real time). */
    fun startRecording(camera: Camera, rec: Recording) {
        stop()
        this.camera = camera
        recording = rec
        streamType = "Playback"
        wanted = true
        maybeStart()
    }

    private val main = Handler(Looper.getMainLooper())
    private var surface: Surface? = null
    private var camera: Camera? = null
    private var streamType = "Extra1"
    private var wanted = false

    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    private var thread: Thread? = null

    init {
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                surface = Surface(st)
                maybeStart()
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                stopThread()
                surface?.release()
                surface = null
                return true
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (textureView.isAvailable) textureView.surfaceTexture?.let { surface = Surface(it) }
    }

    /** hd = main stream, otherwise the lighter sub stream. */
    fun start(camera: Camera, hd: Boolean) {
        stop()
        this.camera = camera
        recording = null
        streamType = if (hd) "Main" else "Extra1"
        wanted = true
        maybeStart()
    }

    fun stop() {
        wanted = false
        stopThread()
    }

    private fun maybeStart() {
        val cam = camera ?: return
        if (!wanted || surface == null || thread != null) return
        running = true
        showStatus("Connecting…")
        val previous = oldThread
        oldThread = null
        thread = Thread({
            // let the previous connection finish releasing the decoder/surface (off the main thread)
            try { previous?.join(2000) } catch (e: InterruptedException) { }
            if (running) runLoop(cam)
        }, "dvrip-${cam.name}").apply { isDaemon = true; start() }
    }

    private var oldThread: Thread? = null

    /** Stops without waiting (waiting here froze the screen); the next start waits instead. */
    private fun stopThread() {
        running = false
        try { socket?.close() } catch (e: Exception) { }
        thread?.let { oldThread = it }
        thread = null
    }

    // ---------------------------------------------------------------- network + decoding thread

    private fun runLoop(cam: Camera) {
        var failures = 0
        var everWorked = false
        while (running) {
            val shown = try {
                session(cam)
            } catch (e: TooLargeException) {
                Log.w(TAG, "${cam.name}: ${e.message}")
                running = false
                main.post { onTooLarge?.invoke() }
                break
            } catch (e: Exception) {
                Log.w(TAG, "${cam.name}: ${e.message}")
                lastShown
            }
            if (!running) break
            if (recording != null) {
                running = false
                main.post { showStatus(if (shown) "End of recording" else "Could not play this recording"); onEnded?.invoke() }
                break
            }
            if (shown) { everWorked = true; failures = 0 } else failures++
            main.post {
                if (running) {
                    showStatus("Reconnecting…")
                    onFailed?.invoke()
                }
            }
            // Give up on the camera's own protocol only if it has NEVER worked for this camera
            // (a slow or busy camera must keep retrying, not drop to the much slower RTSP)
            if (!everWorked && failures >= 3 && !works(textureView.context, cam.id)) {
                Log.w(TAG, "${cam.name}: own protocol does not work, switching to RTSP")
                running = false
                main.post { onGiveUp?.invoke() }
                break
            }
            try { Thread.sleep(minOf(1500L * (failures + 1), 8000L)) } catch (e: InterruptedException) { }
        }
    }

    @Volatile private var lastShown = false

    /** One connection. Returns true if at least one picture was shown. */
    private fun session(cam: Camera): Boolean {
        lastShown = false
        val s = Socket()
        socket = s
        var codec: MediaCodec? = null
        var keepAlive: Thread? = null
        try {
            val t0 = System.currentTimeMillis()
            fun step(msg: String) = Log.i(TAG, "${cam.name} [$streamType] +${System.currentTimeMillis() - t0} ms: $msg")
            step("connecting to ${cam.ip}")
            s.connect(InetSocketAddress(cam.ip, PORT), 5000)
            step("connected")
            s.soTimeout = 15000 // slow cameras (Voor Straat) can take several seconds to log in
            s.tcpNoDelay = true
            s.receiveBufferSize = 512 * 1024
            val input = DataInputStream(s.getInputStream().buffered(64 * 1024))
            val output = s.getOutputStream()
            val conn = Conn(output)

            // log in
            conn.send(1000, JSONObject()
                .put("EncryptType", "MD5")
                .put("LoginType", "DVRIP-Web")
                .put("PassWord", CameraWatcher.sofiaHash(cam.password))
                .put("UserName", cam.user))
            val login = readJson(input) ?: throw Exception("no login reply")
            val ret = login.optInt("Ret", -1)
            if (ret != 100 && ret != 515) throw Exception("login refused ($ret)")
            conn.session = login.optString("SessionID").removePrefix("0x").removePrefix("0X")
                .toLongOrNull(16)?.toInt() ?: 0
            val alive = login.optInt("AliveInterval", 20).coerceIn(5, 60)
            step("logged in")

            val rec = recording
            if (rec != null) {
                // ask for a recording from the SD card
                val playback = JSONObject()
                    .put("Action", "Claim")
                    .put("Parameter", JSONObject()
                        .put("PlayMode", "ByName")
                        .put("FileName", rec.fileName)
                        .put("StreamType", 0)
                        .put("Value", 0)
                        .put("TransMode", "TCP"))
                    .put("StartTime", rec.begin)
                    .put("EndTime", rec.end)
                conn.send(1424, JSONObject().put("Name", "OPPlayBack").put("SessionID", conn.sessionHex()).put("OPPlayBack", playback))
                val claim = readJson(input) ?: throw Exception("no reply to playback request")
                val claimRet = claim.optInt("Ret", 100)
                if (claimRet != 100) throw Exception("playback refused ($claimRet)")
                step("playback accepted")
                // don't wait for an answer: the video data follows straight away
                playback.put("Action", "DownloadStart")
                conn.send(1420, JSONObject().put("Name", "OPPlayBack").put("SessionID", conn.sessionHex()).put("OPPlayBack", playback))
            } else {
            // ask for the live stream
            val params = JSONObject()
                .put("Channel", 0)
                .put("CombinMode", "NONE")
                .put("StreamType", streamType)
                .put("TransMode", "TCP")
            conn.send(1413, JSONObject()
                .put("Name", "OPMonitor")
                .put("SessionID", conn.sessionHex())
                .put("OPMonitor", JSONObject().put("Action", "Claim").put("Parameter", params)))
            val claim = readJson(input) ?: throw Exception("no reply to stream request")
            val claimRet = claim.optInt("Ret", 100)
            if (claimRet != 100) throw Exception("stream refused ($claimRet)")
            step("stream accepted")
            conn.send(1410, JSONObject()
                .put("Name", "OPMonitor")
                .put("SessionID", conn.sessionHex())
                .put("OPMonitor", JSONObject().put("Action", "Start").put("Parameter", params)))
            }

            keepAlive = Thread({
                try {
                    while (running && socket === s) {
                        Thread.sleep(alive * 1000L)
                        conn.send(1006, JSONObject().put("Name", "KeepAlive").put("SessionID", conn.sessionHex()))
                    }
                } catch (e: Exception) { }
            }, "dvrip-keepalive").apply { isDaemon = true; start() }

            // receive and decode. The camera only starts sending at its next key frame, which on
            // these cameras can take 7+ seconds, so be patient until video arrives (see below).
            s.soTimeout = 20000
            val parser = FrameParser()
            val info = MediaCodec.BufferInfo()
            var codecType = 0
            var width = 0
            var height = 0
            var fps = 25
            var frameNo = 0L
            var playStart = 0L
            val started = System.currentTimeMillis()
            var sawVideo = false
            var skipToKey = false

            while (running) {
                if (!lastShown && System.currentTimeMillis() - started > 20000) throw Exception("no picture after 20 s")
                val header = ByteArray(20)
                input.readFully(header)
                if ((header[0].toInt() and 0xFF) != 0xFF) throw Exception("out of step with camera")
                val len = le32(header, 16)
                if (len < 0 || len > 4_000_000) throw Exception("bad packet length")
                val payload = ByteArray(len)
                input.readFully(payload)
                if (len > 0 && payload[0] == '{'.code.toByte()) continue // a JSON reply (keep-alive etc.)

                // Falling behind? (lots of video already waiting in the connection) Then skip
                // ahead: drop frames until the next full picture, so the view stays live.
                if (recording == null && !skipToKey && input.available() > BEHIND_BYTES) {
                    skipToKey = true
                    Log.i(TAG, "${cam.name}: ${input.available()} bytes waiting, skipping ahead to live")
                }
                for (frame in parser.feed(payload)) {
                    if (frame.audio) {
                        if (soundOn) playAudio(frame)
                        continue
                    }
                    if (skipToKey) {
                        if (frame.codec != 0 && frame.key && input.available() < BEHIND_BYTES / 4) skipToKey = false
                        else continue
                    }
                    if (frame.codec != 0 && frame.key) {
                        // (re)create the decoder when the first key frame arrives or the format changes
                        if (codec == null || frame.codec != codecType || frame.width != width || frame.height != height) {
                            codec?.let { try { it.stop() } catch (e: Exception) { }; it.release() }
                            codecType = frame.codec; width = frame.width; height = frame.height
                            if (frame.fps in 1..60) fps = frame.fps
                            codec = createDecoder(codecType, width, height, frame.data)
                            Log.i(TAG, "${cam.name}: ${if (codecType == 3) "H.265" else "H.264"} ${width}x$height $streamType")
                        }
                    }
                    if (!sawVideo) { sawVideo = true; s.soTimeout = 8000 /* now a silence means a stall */; step("video arriving (${if (frame.key) "key frame, codec ${frame.codec}" else "waiting for key frame"})") }
                    val c = codec ?: continue // wait for the first key frame
                    // Feed the whole frame. Large HD frames (lots of movement) can be bigger than one
                    // decoder buffer; cutting them off caused the broken, blocky picture, so send them
                    // in parts instead.
                    // recordings arrive faster than real time: wait so they play at normal speed
                    if (recording != null) {
                        if (paused) {
                            val pausedAt = System.currentTimeMillis()
                            while (paused && running) Thread.sleep(100)
                            playStart += System.currentTimeMillis() - pausedAt
                        }
                        val due = playStart + frameNo * 1000L / fps
                        val wait = due - System.currentTimeMillis()
                        if (frameNo == 0L) playStart = System.currentTimeMillis()
                        else if (wait > 0) Thread.sleep(minOf(wait, 1000L))
                    }
                    val pts = frameNo++ * 1_000_000L / fps
                    var offset = 0
                    while (offset < frame.data.size && running) {
                        val index = c.dequeueInputBuffer(100_000)
                        if (index < 0) continue
                        val buf = c.getInputBuffer(index) ?: break
                        buf.clear()
                        val size = minOf(frame.data.size - offset, buf.capacity())
                        buf.put(frame.data, offset, size)
                        offset += size
                        var flags = if (frame.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        if (offset < frame.data.size && android.os.Build.VERSION.SDK_INT >= 26) {
                            flags = flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                        }
                        if (offset < frame.data.size) Log.i(TAG, "${cam.name}: large frame ${frame.data.size} bytes, sent in parts")
                        c.queueInputBuffer(index, 0, size, pts, flags)
                        // keep showing pictures while feeding
                        while (true) {
                            val out = c.dequeueOutputBuffer(info, 0)
                            if (out >= 0) c.releaseOutputBuffer(out, true) else break
                        }
                    }
                    // show every decoded picture straight away (live view, no buffering)
                    while (true) {
                        val out = c.dequeueOutputBuffer(info, 0)
                        if (out >= 0) {
                            c.releaseOutputBuffer(out, true)
                            if (!lastShown) {
                                step("first picture shown")
                                lastShown = true
                                markWorks(textureView.context, cam.id)
                                main.post { if (running) { showStatus(null); onFirstFrame?.invoke() } }
                            }
                        } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || out == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                            continue
                        } else break
                    }
                }
            }
            return lastShown
        } finally {
            releaseAudio()
            keepAlive?.interrupt()
            try { s.close() } catch (e: Exception) { }
            codec?.let { try { it.stop() } catch (e: Exception) { }; try { it.release() } catch (e: Exception) { } }
            if (socket === s) socket = null
        }
    }

    /** Sound on/off (only the full-screen HD player uses this). */
    @Volatile var soundOn = false
        set(value) { field = value; if (!value) releaseAudio() }

    private var track: android.media.AudioTrack? = null
    private var loggedAudio = false

    /** Cameras send G.711 sound, 8000 samples per second (A-law; codec byte 0x0A = μ-law). */
    private fun playAudio(frame: Frame) {
        if (!loggedAudio) { loggedAudio = true; Log.i(TAG, "audio arriving, codec byte ${frame.audioCodec}, ${frame.data.size} bytes") }
        val t = track ?: try {
            val min = android.media.AudioTrack.getMinBufferSize(8000,
                android.media.AudioFormat.CHANNEL_OUT_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
            android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(android.media.AudioFormat.Builder()
                    .setSampleRate(8000)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min, 4000))
                .build().also { it.play(); track = it }
        } catch (e: Exception) {
            Log.w(TAG, "cannot play sound: ${e.message}"); soundOn = false; return
        }
        val ulaw = frame.audioCodec == 0x0A
        val pcm = ShortArray(frame.data.size) { i ->
            val b = frame.data[i].toInt() and 0xFF
            if (ulaw) ulawToPcm(b) else alawToPcm(b)
        }
        // non-blocking: if the buffer is full, drop sound rather than delay the picture
        if (android.os.Build.VERSION.SDK_INT >= 23) t.write(pcm, 0, pcm.size, android.media.AudioTrack.WRITE_NON_BLOCKING)
        else t.write(pcm, 0, pcm.size)
    }

    private fun releaseAudio() {
        track?.let { try { it.stop() } catch (e: Exception) { }; it.release() }
        track = null
    }

    private fun alawToPcm(v: Int): Short {
        val a = v xor 0x55
        var t = (a and 0x0F) shl 4
        val seg = (a and 0x70) shr 4
        t = when (seg) { 0 -> t + 8; 1 -> t + 0x108; else -> (t + 0x108) shl (seg - 1) }
        return (if (a and 0x80 != 0) t else -t).toShort()
    }

    private fun ulawToPcm(v: Int): Short {
        val u = v.inv() and 0xFF
        var t = ((u and 0x0F) shl 3) + 0x84
        t = t shl ((u and 0x70) shr 4)
        return (if (u and 0x80 != 0) 0x84 - t else t - 0x84).toShort()
    }

    private fun createDecoder(type: Int, width: Int, height: Int, keyFrame: ByteArray): MediaCodec {
        val mime = if (type == 3) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val nals = splitNals(keyFrame)
        // The camera's frame header stores the size in one byte (x8), which overflows for HD
        // pictures wider than 2040 pixels, so read the real size from the H.265 SPS when possible.
        val spsSize = if (type == 3) nals.firstOrNull { ((it[0].toInt() shr 1) and 0x3F) == 33 }?.let { hevcSpsSize(it) } else null
        val w = spsSize?.first ?: if (width > 0) width else 1920
        val h = spsSize?.second ?: if (height > 0) height else 1080
        Log.i(TAG, "decoder ${w}x$h (frame header said ${width}x$height)")
        val format = MediaFormat.createVideoFormat(mime, w, h)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
        if (android.os.Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        // parameter sets (VPS/SPS/PPS) from the key frame help the decoder start straight away
        if (type == 3) {
            val csd = ByteArrayOutputStream()
            nals.filter { ((it[0].toInt() shr 1) and 0x3F) in 32..34 }.forEach { csd.write(START); csd.write(it) }
            if (csd.size() > 0) format.setByteBuffer("csd-0", ByteBuffer.wrap(csd.toByteArray()))
        } else {
            nals.firstOrNull { (it[0].toInt() and 0x1F) == 7 }?.let { format.setByteBuffer("csd-0", ByteBuffer.wrap(START + it)) }
            nals.firstOrNull { (it[0].toInt() and 0x1F) == 8 }?.let { format.setByteBuffer("csd-1", ByteBuffer.wrap(START + it)) }
        }
        // The phone's fast (hardware) decoder only handles pictures up to its own size limit
        // (Voorhek's 2560x1440 HD is too big for it). Then try the slower software decoders.
        val names = mutableListOf<String?>(null)
        names += if (type == 3) listOf("c2.android.hevc.decoder", "OMX.google.hevc.decoder")
                 else listOf("c2.android.avc.decoder", "OMX.google.h264.decoder")
        var last: Exception? = null
        for (name in names) {
            var codec: MediaCodec? = null
            try {
                codec = if (name == null) MediaCodec.createDecoderByType(mime) else MediaCodec.createByCodecName(name)
                codec.configure(format, surface ?: throw Exception("no surface"), null, 0)
                codec.start()
                Log.i(TAG, "decoder in use: ${codec.name} for ${w}x$h")
                return codec
            } catch (e: Exception) {
                Log.w(TAG, "decoder ${name ?: "default"} cannot do ${w}x$h: ${e.message}")
                try { codec?.release() } catch (x: Exception) { }
                last = e
            }
        }
        throw TooLargeException("${w}x$h is too large for this phone (${last?.message})")
    }

    /** Reads pic_width/height_in_luma_samples from an H.265 SPS NAL unit (with its 2-byte header). */
    private fun hevcSpsSize(nal: ByteArray): Pair<Int, Int>? = try {
        // remove emulation-prevention bytes (00 00 03 -> 00 00)
        val rbsp = ByteArrayOutputStream()
        var zeros = 0
        for (i in 2 until nal.size) {
            val b = nal[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) { zeros = 0; continue }
            rbsp.write(b)
            zeros = if (b == 0) zeros + 1 else 0
        }
        val r = BitReader(rbsp.toByteArray())
        r.bits(4)                       // sps_video_parameter_set_id
        val maxSubLayersMinus1 = r.bits(3)
        r.bits(1)                       // temporal_id_nesting
        r.skip(96)                      // general profile_tier_level (88 bits) + general_level_idc (8)
        val profilePresent = BooleanArray(maxSubLayersMinus1)
        val levelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            profilePresent[i] = r.bits(1) == 1
            levelPresent[i] = r.bits(1) == 1
        }
        if (maxSubLayersMinus1 > 0) for (i in maxSubLayersMinus1 until 8) r.skip(2)
        for (i in 0 until maxSubLayersMinus1) {
            if (profilePresent[i]) r.skip(88)
            if (levelPresent[i]) r.skip(8)
        }
        r.ue()                          // sps_seq_parameter_set_id
        val chroma = r.ue()
        if (chroma == 3) r.bits(1)      // separate_colour_plane_flag
        val w = r.ue()
        val h = r.ue()
        if (w in 64..8192 && h in 64..8192) w to h else null
    } catch (e: Exception) {
        null
    }

    private class BitReader(private val data: ByteArray) {
        private var pos = 0
        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = data[pos / 8].toInt() and 0xFF
                v = (v shl 1) or ((byte shr (7 - pos % 8)) and 1)
                pos++
            }
            return v
        }
        fun skip(n: Int) { pos += n }
        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) { zeros++; if (zeros > 31) throw IllegalStateException() }
            return ((1 shl zeros) - 1) + if (zeros > 0) bits(zeros) else 0
        }
    }

    /** Splits Annex-B data (00 00 01 / 00 00 00 01 start codes) into NAL units. */
    private fun splitNals(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                starts.add(i + 3); i += 3
            } else i++
        }
        val out = mutableListOf<ByteArray>()
        for ((n, s) in starts.withIndex()) {
            var e = if (n + 1 < starts.size) starts[n + 1] - 3 else data.size
            if (e > s && n + 1 < starts.size && data[e - 1].toInt() == 0) e-- // 4-byte start code
            if (e > s) out.add(data.copyOfRange(s, e))
        }
        return out
    }

    private class Frame(
        val codec: Int, val key: Boolean, val width: Int, val height: Int, val fps: Int, val data: ByteArray,
        val audio: Boolean = false, val audioCodec: Int = 0,
    )

    /**
     * The camera sends frames with a small header: 00 00 01 FC (key frame, 16 bytes with codec,
     * fps, size), 00 00 01 FD (other video frame, 8 bytes), FA (audio) and F9 (info), each followed
     * by the frame data, which may be spread over several network packets.
     */
    private class FrameParser {
        /** Looks at the first NAL unit: an H.265 VPS/SPS (types 32-34) or an H.264 SPS (type 7). */
        private fun guessCodec(d: ByteArray): Int {
            var i = 0
            while (i + 4 < d.size) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                    val b = d[i + 3].toInt() and 0xFF
                    if (((b shr 1) and 0x3F) in 32..34) return 3
                    if ((b and 0x1F) == 7) return 2
                    i += 3
                } else i++
            }
            return 0
        }

        private var remaining = 0
        private var current: ByteArrayOutputStream? = null
        private var isVideo = false
        private var isAudio = false
        private var audioCodec = 0
        private var isKey = false
        private var codec = 0
        private var width = 0
        private var height = 0
        private var fps = 25

        /** Header bytes left over from the previous packet (a header can be split over two packets). */
        private var pending = ByteArray(0)
        /** True after data was lost: wait for the next key frame before decoding again. */
        var lostSync = false
            private set

        private fun isHeaderAt(p: ByteArray, i: Int): Boolean =
            i + 3 < p.size && p[i].toInt() == 0 && p[i + 1].toInt() == 0 && p[i + 2].toInt() == 1 &&
                (p[i + 3].toInt() and 0xFF) in listOf(0xFC, 0xFD, 0xFE, 0xFA, 0xF9)

        fun feed(input: ByteArray): List<Frame> {
            val frames = mutableListOf<Frame>()
            val p = if (pending.isEmpty()) input else pending + input
            pending = ByteArray(0)
            var off = 0
            while (off < p.size) {
                if (remaining == 0) {
                    if (!isHeaderAt(p, off)) {
                        // Out of step: look for the next frame header instead of throwing the packet away
                        var i = off + 1
                        while (i < p.size && !isHeaderAt(p, i)) i++
                        if (i >= p.size) {
                            // keep the last few bytes, a header may start there
                            pending = p.copyOfRange(maxOf(off, p.size - 3), p.size)
                            lostSync = true
                            break
                        }
                        lostSync = true
                        off = i
                    }
                    val type = p[off + 3].toInt() and 0xFF
                    val headerSize = if (type == 0xFC || type == 0xFE) 16 else 8
                    if (p.size - off < headerSize) {
                        pending = p.copyOfRange(off, p.size) // header split over two packets
                        break
                    }
                    when (type) {
                        0xFC, 0xFE -> {
                            codec = p[off + 4].toInt() and 0xFF
                            fps = p[off + 5].toInt() and 0xFF
                            width = (p[off + 6].toInt() and 0xFF) * 8
                            height = (p[off + 7].toInt() and 0xFF) * 8
                            remaining = le32(p, off + 12)
                            isVideo = true; isKey = true; isAudio = false
                        }
                        0xFD -> {
                            remaining = le32(p, off + 4)
                            isVideo = true; isKey = false; isAudio = false
                        }
                        else -> {
                            remaining = (p[off + 6].toInt() and 0xFF) or ((p[off + 7].toInt() and 0xFF) shl 8)
                            isVideo = false
                            isAudio = type == 0xFA
                            audioCodec = p[off + 4].toInt() and 0xFF
                        }
                    }
                    off += headerSize
                    if (remaining <= 0 || remaining > 4_000_000) { remaining = 0; lostSync = true; continue }
                    current = if (isVideo || isAudio) ByteArrayOutputStream(remaining) else null
                }
                val n = minOf(remaining, p.size - off)
                current?.write(p, off, n)
                off += n
                remaining -= n
                if (remaining == 0) {
                    if (isAudio) current?.let {
                        if (!lostSync) frames.add(Frame(0, false, 0, 0, 0, it.toByteArray(), audio = true, audioCodec = audioCodec))
                        current = null
                    }
                    current?.let {
                        val data = it.toByteArray()
                        // The low 4 bits hold the codec (2 = H.264, 3 = H.265); on large HD
                        // pictures the high bits carry extra size information, so mask them off.
                        var c = codec and 0x0F
                        if (c != 2 && c != 3 && isKey) c = guessCodec(data)
                        // after lost data, skip frames until a key frame so no broken picture is shown
                        if (lostSync && isKey) lostSync = false
                        if (!lostSync) frames.add(Frame(if (c == 2 || c == 3) c else 0, isKey, width, height, fps, data))
                    }
                    current = null
                }
            }
            return frames
        }
    }

    private class Conn(private val output: OutputStream) {
        var session = 0
        private var sequence = 0
        fun sessionHex() = String.format("0x%08X", session)
        @Synchronized
        fun send(msgId: Int, body: JSONObject) {
            val data = body.toString().toByteArray(Charsets.UTF_8) + byteArrayOf(0x0A, 0x00)
            val h = ByteArray(20)
            h[0] = 0xFF.toByte()
            putLe32(h, 4, session)
            putLe32(h, 8, sequence++)
            h[14] = (msgId and 0xFF).toByte()
            h[15] = ((msgId shr 8) and 0xFF).toByte()
            putLe32(h, 16, data.size)
            output.write(h + data)
            output.flush()
        }
    }

    /** Reads messages until a JSON one arrives (skips anything else). */
    private fun readJson(input: DataInputStream): JSONObject? {
        repeat(10) {
            val h = ByteArray(20)
            input.readFully(h)
            val len = le32(h, 16)
            if (len < 0 || len > 4_000_000) throw Exception("bad packet length")
            val body = ByteArray(len)
            input.readFully(body)
            val text = String(body, Charsets.UTF_8).trim('\u0000', '\n', '\r', ' ')
            if (text.startsWith("{")) return try { JSONObject(text) } catch (e: Exception) { null }
        }
        return null
    }

    private fun showStatus(text: String?) {
        val s = status ?: return
        if (text == null) s.visibility = View.GONE
        else { s.text = text; s.visibility = View.VISIBLE }
    }

    companion object {
        private const val TAG = "LocalCam"
        private const val PORT = 34567
        private val START = byteArrayOf(0, 0, 0, 1)
        /** About 1-2 seconds of HD video. */
        private const val BEHIND_BYTES = 300_000

        /** Remembers per camera that its own protocol has shown a picture at least once. */
        fun markWorks(c: android.content.Context, id: String) {
            val p = c.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
            if (!p.getBoolean("native_ok_$id", false)) p.edit().putBoolean("native_ok_$id", true).apply()
        }
        fun works(c: android.content.Context, id: String) =
            c.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getBoolean("native_ok_$id", false)

        fun le32(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

        fun putLe32(b: ByteArray, o: Int, v: Int) {
            b[o] = (v and 0xFF).toByte(); b[o + 1] = ((v shr 8) and 0xFF).toByte()
            b[o + 2] = ((v shr 16) and 0xFF).toByte(); b[o + 3] = ((v shr 24) and 0xFF).toByte()
        }
    }
}
