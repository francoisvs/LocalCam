package za.home.localcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.TextureView
import java.io.File

/** Keeps each camera's last picture on the phone, so a tile can show it instantly. */
object Snapshots {
    private fun file(context: Context, id: String) = File(context.filesDir, "snap_$id.jpg")

    fun load(context: Context, id: String): Bitmap? = try {
        val f = file(context, id)
        if (f.exists()) BitmapFactory.decodeFile(f.path) else null
    } catch (e: Exception) { null }

    /** Grabs the current picture from a TextureView (main thread) and saves it in the background. */
    fun capture(context: Context, id: String, view: TextureView) {
        if (!view.isAvailable || view.width == 0) return
        val bitmap = try { view.getBitmap(640, 360) } catch (e: Exception) { null } ?: return
        val app = context.applicationContext
        Thread {
            try {
                val tmp = File(app.filesDir, "snap_$id.tmp")
                tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                tmp.renameTo(file(app, id))
            } catch (e: Exception) { }
        }.start()
    }
}
