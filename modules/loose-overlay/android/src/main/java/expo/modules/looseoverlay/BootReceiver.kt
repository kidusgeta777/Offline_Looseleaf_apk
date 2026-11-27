package expo.modules.looseoverlay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/** Restarts the floating circle after a reboot or an app update, if it was turned on. */
class BootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val a = intent?.action ?: return
    if (a != Intent.ACTION_BOOT_COMPLETED && a != "android.intent.action.QUICKBOOT_POWERON" &&
      a != Intent.ACTION_MY_PACKAGE_REPLACED
    ) return
    if (!LoosePrefs.enabled(context) || !Settings.canDrawOverlays(context)) return
    val i = Intent(context, OverlayService::class.java)
    try {
      if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
    } catch (e: Exception) { /* system refused; the app's switch starts it manually */ }
  }
}
