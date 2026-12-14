package za.home.localcam

import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Short connection to a camera's control port (34567) to read or change its settings.
 * Blocking: use from a background thread.
 */
class DvripClient(private val camera: Camera) : AutoCloseable {
    private val socket = Socket()
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private var session = 0
    private var sequence = 0

    fun connect(): DvripClient {
        socket.connect(InetSocketAddress(camera.ip, 34567), 10000)
        socket.soTimeout = 20000
        input = DataInputStream(socket.getInputStream())
        output = socket.getOutputStream()
        val reply = request(1000, JSONObject()
            .put("EncryptType", "MD5")
            .put("LoginType", "DVRIP-Web")
            .put("PassWord", CameraWatcher.sofiaHash(camera.password))
            .put("UserName", camera.user))
        val ret = reply.optInt("Ret", -1)
        if (ret != 100 && ret != 515) throw Exception("login refused ($ret)")
        session = reply.optString("SessionID").removePrefix("0x").removePrefix("0X")
            .toLongOrNull(16)?.toInt() ?: 0
        return this
    }

    /** Reads a setting, e.g. "Simplify.Encode". Returns its value (object or array) or null. */
    fun getConfig(name: String): Any? {
        val reply = request(1042, JSONObject().put("Name", name).put("SessionID", sessionHex()))
        Log.i("LocalCam", "${camera.name} get $name: $reply")
        if (reply.optInt("Ret", -1) != 100) return null
        return reply.opt(name)
    }

    /** Changes a setting. Returns the camera's answer code (100 = OK, 603 = OK after restart). */
    fun setConfig(name: String, value: Any): Int {
        val reply = request(1040, JSONObject()
            .put("Name", name)
            .put("SessionID", sessionHex())
            .put(name, value))
        Log.i("LocalCam", "${camera.name} set $name: $reply")
        return reply.optInt("Ret", -1)
    }

    /** Sends an operation (e.g. OPPTZControl, message 1400) and returns the camera's answer code. */
    fun operation(name: String, value: JSONObject, msgId: Int): Int {
        val reply = request(msgId, JSONObject()
            .put("Name", name)
            .put("SessionID", sessionHex())
            .put(name, value))
        Log.i("LocalCam", "${camera.name} $name ${value.optString("Command")}: Ret ${reply.optInt("Ret", -1)}")
        return reply.optInt("Ret", -1)
    }

    /** Sends without waiting for the answer (answers are read by [readReplies]). */
    @Synchronized
    fun sendOnly(name: String, value: JSONObject, msgId: Int) {
        write(msgId, JSONObject().put("Name", name).put("SessionID", sessionHex()).put(name, value))
    }

    /** Reads and logs answers until the connection closes (run on its own thread). */
    fun readReplies() {
        try {
            while (true) {
                val rh = ByteArray(20)
                input.readFully(rh)
                val len = DvripPlayer.le32(rh, 16)
                if (len < 0 || len > 4_000_000) return
                val b = ByteArray(len)
                input.readFully(b)
                val text = String(b, Charsets.UTF_8).trim('\u0000', '\n', '\r', ' ')
                if (text.startsWith("{")) {
                    val o = try { JSONObject(text) } catch (e: Exception) { null }
                    if (o?.optString("Name") != "KeepAlive") Log.i("LocalCam", "${camera.name} answer: Ret ${o?.optInt("Ret", -1)}")
                }
            }
        } catch (e: Exception) { }
    }

    /** Sends raw (non-JSON) data, e.g. talk audio. */
    @Synchronized
    fun sendRaw(msgId: Int, data: ByteArray) {
        val h = ByteArray(20)
        h[0] = 0xFF.toByte()
        DvripPlayer.putLe32(h, 4, session)
        DvripPlayer.putLe32(h, 8, sequence++)
        h[14] = (msgId and 0xFF).toByte()
        h[15] = ((msgId shr 8) and 0xFF).toByte()
        DvripPlayer.putLe32(h, 16, data.size)
        output.write(h + data)
        output.flush()
    }

    fun keepAlive() {
        request(1006, JSONObject().put("Name", "KeepAlive").put("SessionID", sessionHex()))
    }

    /** Lists recordings between two times ("yyyy-MM-dd HH:mm:ss"). */
    fun listRecordings(begin: String, end: String): List<DvripPlayer.Recording> {
        val result = mutableListOf<DvripPlayer.Recording>()
        var from = begin
        repeat(20) { // the camera returns at most 64 files per question
            val reply = request(1440, JSONObject()
                .put("Name", "OPFileQuery")
                .put("SessionID", sessionHex())
                .put("OPFileQuery", JSONObject()
                    .put("BeginTime", from)
                    .put("EndTime", end)
                    .put("Channel", 0)
                    .put("DriverTypeMask", "0x0000FFFF")
                    .put("Event", "*")
                    .put("StreamType", "0x00000000")
                    .put("Type", "h264")))
            Log.i("LocalCam", "${camera.name} file query from $from: Ret ${reply.optInt("Ret", -1)}")
            val list = reply.optJSONArray("OPFileQuery") ?: return result
            var last: String? = null
            for (i in 0 until list.length()) {
                val f = list.optJSONObject(i) ?: continue
                val rec = DvripPlayer.Recording(f.optString("FileName"), f.optString("BeginTime"), f.optString("EndTime"))
                if (rec.fileName.isNotEmpty() && result.none { it.fileName == rec.fileName }) result.add(rec)
                last = rec.end
            }
            if (list.length() < 64 || last == null || last == from) return result
            from = last
        }
        return result
    }

    private fun sessionHex() = String.format("0x%08X", session)

    @Synchronized
    private fun write(msgId: Int, body: JSONObject) {
        val data = body.toString().toByteArray(Charsets.UTF_8) + byteArrayOf(0x0A, 0x00)
        val h = ByteArray(20)
        h[0] = 0xFF.toByte()
        DvripPlayer.putLe32(h, 4, session)
        DvripPlayer.putLe32(h, 8, sequence++)
        h[14] = (msgId and 0xFF).toByte()
        h[15] = ((msgId shr 8) and 0xFF).toByte()
        DvripPlayer.putLe32(h, 16, data.size)
        output.write(h + data)
        output.flush()
    }

    private fun request(msgId: Int, body: JSONObject): JSONObject {
        val data = body.toString().toByteArray(Charsets.UTF_8) + byteArrayOf(0x0A, 0x00)
        val h = ByteArray(20)
        h[0] = 0xFF.toByte()
        DvripPlayer.putLe32(h, 4, session)
        DvripPlayer.putLe32(h, 8, sequence++)
        h[14] = (msgId and 0xFF).toByte()
        h[15] = ((msgId shr 8) and 0xFF).toByte()
        DvripPlayer.putLe32(h, 16, data.size)
        output.write(h + data)
        output.flush()
        // read until a JSON reply arrives
        repeat(20) {
            val rh = ByteArray(20)
            input.readFully(rh)
            val len = DvripPlayer.le32(rh, 16)
            if (len < 0 || len > 4_000_000) throw Exception("bad reply")
            val b = ByteArray(len)
            input.readFully(b)
            val text = String(b, Charsets.UTF_8).trim('\u0000', '\n', '\r', ' ')
            if (text.startsWith("{")) return JSONObject(text)
        }
        throw Exception("no reply")
    }

    override fun close() {
        try { socket.close() } catch (e: Exception) { }
    }
}
