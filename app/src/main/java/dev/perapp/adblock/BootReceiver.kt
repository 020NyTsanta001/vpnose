package dev.perapp.adblock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.autoStart(context) || Prefs.load(context).isEmpty()) return
        if (VpnService.prepare(context) != null) return // autorisation VPN pas encore accordée
        context.startService(Intent(context, AdVpnService::class.java))
    }
}
