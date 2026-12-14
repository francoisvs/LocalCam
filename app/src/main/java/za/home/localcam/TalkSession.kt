package za.home.localcam

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import org.json.JSONObject

/**
 * Push-to-talk: records the phone's microphone and sends it to the camera's speaker
 * (G.711 A-law, 8000 samples per second), the way iCSee does it.
 */
class TalkSession(private val camera: Camera) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread({ run() }, "talk").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
    }

    @SuppressLint("MissingPermission")
    private fun run() {
        var client: DvripClient? = null
        var rec: AudioRecord? = null
        try {
            val c = DvripClient(camera).connect()
            client = c
            val format = JSONObject()
                .put("BitRate", 128)
                .put("EncodeType", "G711_ALAW")
                .put("SampleBit", 8)
                .put("SampleRate", 8)
            val claim = c.operation("OPTalk", JSONObject().put("Action", "Claim").put("AudioFormat", format), 1434)
            // After the claim the camera may start sending its own audio on this connection,
            // so don't wait for a reply to "Start": read everything in the background instead.
            Thread({ c.readReplies() }, "talk-replies").apply { isDaemon = true; start() }
            c.sendOnly("OPTalk", JSONObject().put("Action", "Start").put("AudioFormat", format), 1430)
            Log.i("LocalCam", "${camera.name}: talk claim Ret $claim, start sent")

            val min = AudioRecord.getMinBufferSize(8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 8000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 3200))
            rec = r
            r.startRecording()
            val pcm = ShortArray(320) // 40 ms
            var sent = 0
            while (running) {
                val n = r.read(pcm, 0, pcm.size)
                if (n <= 0) continue
                val packet = ByteArray(8 + n)
                packet[0] = 0; packet[1] = 0; packet[2] = 1; packet[3] = 0xFA.toByte()
                packet[4] = 0x0E; packet[5] = 0x02
                packet[6] = (n and 0xFF).toByte(); packet[7] = ((n shr 8) and 0xFF).toByte()
                for (i in 0 until n) packet[8 + i] = pcmToAlaw(pcm[i].toInt())
                c.sendRaw(1432, packet)
                if (sent++ == 0) Log.i("LocalCam", "${camera.name}: talking")
            }
            try { c.sendOnly("OPTalk", JSONObject().put("Action", "Stop").put("AudioFormat", format), 1430) } catch (e: Exception) { }
        } catch (e: Exception) {
            Log.w("LocalCam", "${camera.name}: talk failed: ${e.message}")
        } finally {
            rec?.let { try { it.stop() } catch (e: Exception) { }; it.release() }
            try { Thread.sleep(200) } catch (e: InterruptedException) { }
            client?.close()
        }
    }

    /** 16-bit sample to G.711 A-law. */
    private fun pcmToAlaw(sample: Int): Byte {
        var pcm = sample
        val mask: Int
        if (pcm >= 0) mask = 0xD5 else { mask = 0x55; pcm = -pcm - 1 }
        if (pcm > 32767) pcm = 32767
        val seg = when {
            pcm < 0x100 -> 0; pcm < 0x200 -> 1; pcm < 0x400 -> 2; pcm < 0x800 -> 3
            pcm < 0x1000 -> 4; pcm < 0x2000 -> 5; pcm < 0x4000 -> 6; else -> 7
        }
        val aval = if (seg < 2) (seg shl 4) or ((pcm shr 4) and 0x0F)
                   else (seg shl 4) or ((pcm shr (seg + 3)) and 0x0F)
        return (aval xor mask).toByte()
    }
}
