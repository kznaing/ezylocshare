package app.ezylocshare.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Resume always-on sharing after a reboot (best effort; opening the app also resumes it). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        Engine.init(context)
        if (Engine.sharing) {
            try {
                LocationService.start(context)
            } catch (_: Exception) {
                // Background-start restrictions may block this; sharing
                // resumes next time the app is opened.
            }
        }
    }
}
