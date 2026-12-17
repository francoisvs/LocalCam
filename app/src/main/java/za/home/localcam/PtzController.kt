package za.home.localcam

import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Pan/tilt/zoom and presets through the camera's own protocol (OPPTZControl).
 * One control connection per camera, opened on first use; all commands run in order
 * on a background thread.
 */
class PtzController(private val camera: Camera) {
    companion object {
        /** Start/stop method 1..4 of the camera open now (each camera remembers its own). */
        var method = 1
        const val METHODS = 4
    }

    private val worker = Executors.newSingleThreadExecutor()
    private var client: DvripClient? = null

    /**
     * Cameras differ in how "start" and "stop" are marked (the Preset field), so there are
     * several methods to choose from; the chosen one is remembered (see [method]).
     * Each pair is (start preset, stop preset, stop step).
     */
    private val methods = listOf(
        Triple(-1, 65535, 5),    // 1: start -1, stop 65535
        Triple(65535, -1, 5),    // 2: start 65535, stop -1
        Triple(-1, -1, 0),       // 3: start -1, stop = same with step 0
        Triple(-1, 0, 0),        // 4: start -1, stop preset 0 step 0
    )

    fun startMove(command: String) {
        val m = methods[method - 1]
        send(command, preset = m.first, step = 5)
    }

    fun stopMove(command: String) {
        val m = methods[method - 1]
        send(command, preset = m.second, step = m.third)
    }

    /** Emergency stop: stop in every direction. */
    fun stopAll() = listOf("DirectionUp", "DirectionDown", "DirectionLeft", "DirectionRight")
        .forEach { stopMove(it) }

    /** Opens the control connection straight away and keeps it alive, so the first press is instant. */
    private var warmed = false

    fun warmUp() {
        if (warmed || worker.isShutdown) return
        warmed = true
        worker.execute {
            try { if (client == null) client = open() } catch (e: Exception) { }
        }
        keepAliveLoop()
    }

    private fun keepAliveLoop() {
        Thread({
            while (!worker.isShutdown) {
                try { Thread.sleep(15_000L) } catch (e: InterruptedException) { break }
                if (worker.isShutdown) break
                try {
                    worker.execute { try { client?.sendOnly("KeepAlive", JSONObject(), 1006) } catch (e: Exception) { client?.close(); client = null } }
                } catch (e: Exception) { break }
            }
        }, "ptz-keepalive").apply { isDaemon = true; start() }
    }

    fun gotoPreset(n: Int) = send("GotoPreset", preset = n, step = 5)

    fun savePreset(n: Int) = send("SetPreset", preset = n, step = 5)

    fun close() {
        worker.execute {
            client?.close()
            client = null
        }
        worker.shutdown()
    }

    /** Opens the control connection and starts reading its answers in the background. */
    private fun open(): DvripClient {
        val c = DvripClient(camera).connect()
        Thread({ c.readReplies() }, "ptz-replies").apply { isDaemon = true; start() }
        return c
    }

    private fun send(command: String, preset: Int, step: Int) {
        if (worker.isShutdown) return
        worker.execute {
            val body = JSONObject()
                .put("Command", command)
                .put("Parameter", JSONObject()
                    .put("AUX", JSONObject().put("Number", 0).put("Status", "On"))
                    .put("Channel", 0)
                    .put("MenuOpts", "Enter")
                    .put("POINT", JSONObject().put("bottom", 0).put("left", 0).put("right", 0).put("top", 0))
                    .put("Pattern", "SetBegin")
                    .put("Preset", preset)
                    .put("Step", step)
                    .put("Tour", 0))
            // one retry with a fresh connection (the camera closes idle connections)
            for (attempt in 0..1) {
                try {
                    val c = client ?: open().also { client = it }
                    // fire and forget: waiting for each answer made presses pile up and run late
                    c.sendOnly("OPPTZControl", body, 1400)
                    Log.i("LocalCam", "${camera.name} sent $command preset $preset step $step")
                    return@execute
                } catch (e: Exception) {
                    Log.w("LocalCam", "${camera.name} PTZ $command failed: ${e.message}")
                    client?.close()
                    client = null
                }
            }
        }
    }
}
