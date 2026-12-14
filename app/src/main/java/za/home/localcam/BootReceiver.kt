package za.home.localcam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/** Re-arms the alarm after the phone restarts, if it was armed before. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && AlarmService.isArmed(context)) {
            ContextCompat.startForegroundService(context, Intent(context, AlarmService::class.java))
        }
    }
}
