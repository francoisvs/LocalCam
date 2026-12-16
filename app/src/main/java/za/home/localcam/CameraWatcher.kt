package za.home.localcam

import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

/**
 * Keeps a connection to one camera on its control port (34567, the "DVRIP" protocol that iCSee
 * also uses) and reports the camera's own alarm events, such as human detection.
 * Runs on its own background threads and reconnects by itself.
 */
class CameraWatcher(
    private val camera: Camera,
    /** Called on a background thread with (event name, status), e.g. ("HumanDetect", "Start"). */
    private val onEvent: (Camera, String, String) -> Unit,
    /** Called on a background thread when the connection state changes (for the status text). */
    private val onState: (Camera, String) -> Unit = { _, _ -> },
) {
    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    private var thread: Thread? = null

    private var session = 0
    private var sequence = 0
    private val writeLock = Any()

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "watch-${camera.name}").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (e: Exception) { }
        thread?.interrupt()
    }

    /** Failed attempts in a row: the wait before retrying grows, so a camera is not pestered. */
    @Volatile private var failures = 0
    /** Set when the link is closed on purpose to renew it (not a failure). */
    @Volatile private var refreshing = false

    private fun loop() {
        while (running) {
            try {
                connectAndListen()
            } catch (e: Exception) {
                if (running && !refreshing) {
                    Log.w(TAG, "${camera.name}: connection lost (${e.message})")
                    onState(camera, "not connected (${e.message})")
                }
            } finally {
                try { socket?.close() } catch (e: Exception) { }
                socket = null
            }
            if (!running) break
            if (refreshing) { refreshing = false; continue }
            failures++
            val wait = minOf(RECONNECT_MS shl minOf(failures - 1, 5), 5 * 60_000L) // 10 s … 5 min
            try { Thread.sleep(wait) } catch (e: InterruptedException) { }
        }
    }

    private fun connectAndListen() {
        val s = Socket()
        socket = s
        s.connect(InetSocketAddress(camera.ip, PORT), 8000)
        s.soTimeout = 15000
        s.tcpNoDelay = true
        val input = DataInputStream(s.getInputStream())
        val output = s.getOutputStream()
        session = 0
        sequence = 0

        // 1) log in
        send(output, LOGIN_REQ, JSONObject()
            .put("EncryptType", "MD5")
            .put("LoginType", "DVRIP-Web")
            .put("PassWord", sofiaHash(camera.password))
            .put("UserName", camera.user))
        val login = readMessage(input) ?: throw Exception("no login reply")
        val loginJson = login.second ?: throw Exception("bad login reply")
        val ret = loginJson.optInt("Ret", -1)
        if (ret != 100 && ret != 515) {
            onState(camera, "login refused (code $ret) – check user name and password")
            throw Exception("login failed, Ret=$ret")
        }
        session = parseSession(loginJson.optString("SessionID"))
        val aliveSeconds = loginJson.optInt("AliveInterval", 20).coerceIn(5, 60)

        // 2) ask the camera to send us its alarms
        send(output, GUARD_REQ, JSONObject()
            .put("Name", "")
            .put("SessionID", sessionHex()))
        failures = 0
        Log.i(TAG, "${camera.name}: connected, listening for alarms")
        onState(camera, "listening")

        // 3) keep-alive in the background
        val keepAlive = Thread({
            try {
                while (running && socket === s) {
                    Thread.sleep(aliveSeconds * 1000L)
                    send(output, KEEPALIVE_REQ, JSONObject()
                        .put("Name", "KeepAlive")
                        .put("SessionID", sessionHex()))
                    // renew the alarm subscription regularly: the camera can stop sending
                    // alarms to a listener after a while
                    send(output, GUARD_REQ, JSONObject()
                        .put("Name", "")
                        .put("SessionID", sessionHex()))
                }
            } catch (e: Exception) {
                try { s.close() } catch (x: Exception) { }
            }
        }, "keepalive-${camera.name}").apply { isDaemon = true; start() }

        // 4) read messages until the connection drops
        s.soTimeout = (aliveSeconds * 3 + 10) * 1000
        val connectedAt = System.currentTimeMillis()
        try {
            while (running) {
                if (System.currentTimeMillis() - connectedAt > REFRESH_MS) {
                    Log.i(TAG, "${camera.name}: refreshing alarm link")
                    refreshing = true
                    return
                }
                val (msgId, json) = readMessage(input) ?: throw Exception("connection closed")
                // log everything the camera sends (except keep-alive answers), to see what it reports
                if (msgId != KEEPALIVE_REQ + 1) Log.i(TAG, "${camera.name} alarm link got message $msgId: $json")
                if (msgId == ALARM_REQ && json != null) {
                    val info = json.optJSONObject("AlarmInfo") ?: continue
                    val event = info.optString("Event")
                    val status = info.optString("Status")
                    Log.i(TAG, "${camera.name}: alarm event '$event' status '$status'  ($json)")
                    onEvent(camera, event, status)
                }
            }
        } finally {
            keepAlive.interrupt()
        }
    }

    private fun sessionHex() = String.format("0x%08X", session)

    private fun parseSession(text: String): Int =
        text.removePrefix("0x").removePrefix("0X").toLongOrNull(16)?.toInt() ?: 0

    /** 20-byte header (little-endian) + JSON + "\n\0". */
    private fun send(output: OutputStream, msgId: Int, body: JSONObject) {
        val data = body.toString().toByteArray(Charsets.UTF_8) + byteArrayOf(0x0A, 0x00)
        val header = ByteArray(20)
        header[0] = 0xFF.toByte()
        header[1] = 0x00
        putInt(header, 4, session)
        synchronized(writeLock) {
            putInt(header, 8, sequence++)
            header[14] = (msgId and 0xFF).toByte()
            header[15] = ((msgId shr 8) and 0xFF).toByte()
            putInt(header, 16, data.size)
            output.write(header + data)
            output.flush()
        }
    }

    /** Returns (message id, JSON body or null). Null when the connection is closed. */
    private fun readMessage(input: DataInputStream): Pair<Int, JSONObject?>? {
        val header = ByteArray(20)
        try {
            input.readFully(header)
        } catch (e: java.io.EOFException) {
            return null
        }
        if ((header[0].toInt() and 0xFF) != 0xFF) throw Exception("unexpected data from camera")
        val msgId = (header[14].toInt() and 0xFF) or ((header[15].toInt() and 0xFF) shl 8)
        val length = getInt(header, 16)
        if (length < 0 || length > 1_000_000) throw Exception("bad message length")
        val body = ByteArray(length)
        input.readFully(body)
        val text = String(body, Charsets.UTF_8).trim('\u0000', '\n', '\r', ' ')
        val json = try { if (text.startsWith("{")) JSONObject(text) else null } catch (e: Exception) { null }
        return msgId to json
    }

    private fun putInt(b: ByteArray, offset: Int, value: Int) {
        b[offset] = (value and 0xFF).toByte()
        b[offset + 1] = ((value shr 8) and 0xFF).toByte()
        b[offset + 2] = ((value shr 16) and 0xFF).toByte()
        b[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun getInt(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16) or ((b[offset + 3].toInt() and 0xFF) shl 24)

    companion object {
        private const val TAG = "LocalCam"
        private const val PORT = 34567
        private const val RECONNECT_MS = 10_000L
        /** Reconnect the alarm link this often, so the camera keeps sending alarms. */
        private const val REFRESH_MS = 3 * 60_000L

        private const val LOGIN_REQ = 1000
        private const val KEEPALIVE_REQ = 1006
        private const val GUARD_REQ = 1500
        private const val ALARM_REQ = 1504

        /** The cameras' own password hash: MD5, then pairs of bytes folded into 8 letters/digits. */
        fun sofiaHash(password: String): String {
            val md5 = MessageDigest.getInstance("MD5").digest(password.toByteArray(Charsets.UTF_8))
            val chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
            val sb = StringBuilder()
            for (i in 0 until 16 step 2) {
                val sum = (md5[i].toInt() and 0xFF) + (md5[i + 1].toInt() and 0xFF)
                sb.append(chars[sum % 62])
            }
            return sb.toString()
        }
    }
}
