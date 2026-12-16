package za.home.localcam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/** Re-arms the alarm after the phone restarts or LocalCam is updated, if it was armed before. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val restart = intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            intent.action == "android.intent.action.QUICKBOOT_POWERON"
        if (restart && AlarmService.isArmed(context)) {
            AlarmService.log(context, if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED)
                "LocalCam updated, restarting the alarm" else "Phone restarted, restarting the alarm")
            ContextCompat.startForegroundService(context, Intent(context, AlarmService::class.java))
        }
    }
}
