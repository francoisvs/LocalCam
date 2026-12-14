package za.home.localcam

/**
 * One camera on the local network.
 * stream 0 = main (HD) stream, stream 1 = sub (lower resolution) stream.
 */
data class Camera(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int = 554,
    val user: String = "admin",
    val password: String = "",
    /** The camera's network card ID; never changes, so the app can follow the camera if its IP changes. */
    val mac: String = "",
    /** Whether this camera can set off the alarm. */
    val alarm: Boolean = true,
    /** Camera is mounted so that left/right (or up/down) move the wrong way. */
    val swapPan: Boolean = false,
    val swapTilt: Boolean = false,
) {
    fun rtspUrl(stream: Int): String =
        "rtsp://$ip:$port/user=$user&password=$password&channel=1&stream=$stream.sdp"
}
